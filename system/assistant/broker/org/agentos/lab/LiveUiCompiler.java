// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Turns edited live-UI sources ({@code .tsx}/{@code .ts}/…) into evolve-kit module sources on the phone
 * ({@code liveui/apply}, {@link LiveUiActions}): one run of the pinned esbuild over the changed files (TypeScript and
 * JSX stripped, CommonJS out), then made safe for the app's Hermes ({@link LiveUiHermes}: it has no block scoping, so
 * esbuild's {@code __copyProps} helper is rewritten and a loop whose {@code let}/{@code const} a closure captures
 * gets a scope per iteration, the Babel way; the few loops that cannot be lowered are refused), then each output's {@code require("<specifier>")} resolved the way Metro resolved it
 * for the base and rewritten into the dependency form {@link MicroLinker} links:
 * <pre>
 * // @module src/livehome/LiveHomeRoot.tsx
 * // @factory function(global,require,_$$_IMPORT_DEFAULT,_$$_IMPORT_ALL,module,exports,_$$_DEPS)
 * // @deps ["node_modules/react/jsx-runtime.js","node_modules/react/index.js",…]
 * "use strict";var import_react=__toESM(require(_$$_DEPS[1]));…
 * </pre>
 * The factory is Metro's own seven parameters named the way esbuild's CommonJS output uses them, so the body runs
 * unchanged inside Metro's module system; esbuild marks the exports {@code __esModule}, which is what Metro's
 * interop in the untouched base modules expects. No Node, Metro, Babel or computer is involved.
 *
 * <p>Resolution ({@link #resolve}), kept identical to {@code build-liveui-kit.cjs}, which proves it against the
 * dependencies Metro recorded for every editable file before the kit is made: a relative specifier tries the path
 * as written, then for each of {@link #SOURCE_EXTENSIONS} {@code .android.ext}, {@code .native.ext}, {@code .ext},
 * then the same under {@code /index}; a bare one is looked up in the kit's {@code resolve} map (every package the
 * base already bundles). Anything else is {@code LIVE_UI_IMPORT_UNRESOLVED}: a new package needs a full build.
 */
final class LiveUiCompiler {
    static final String ESBUILD_VERSION = "0.25.10";
    /** {@code @esbuild/android-arm64@0.25.10} {@code package/bin/esbuild} (tarball sha512-LSQa7eDa…kffg==). */
    static final String ESBUILD_SHA256 = "f6e7738194929b8c5dff60ca43d9f6749a13ca66b04c4471301f4c29b010e058";
    static final List<String> SOURCE_EXTENSIONS = List.of("ts", "tsx", "mjs", "js", "jsx", "json", "cjs");
    static final String PLATFORM = "android";
    static final String REQUIRE = "require";
    static final String DEP_MAP = "_$$_DEPS";
    static final String FACTORY = "function(global," + REQUIRE + ",_$$_IMPORT_DEFAULT,_$$_IMPORT_ALL,module,exports," + DEP_MAP + ")";
    /**
     * The esbuild flags; build-liveui-kit.cjs COMPILE records the same in the kit. {@code dynamic-import=false}: an
     * {@code import('x')} (src/native/voice.ts) becomes {@code Promise.resolve().then(() => require('x'))}, which the
     * dependency rewrite resolves; Hermes cannot parse {@code import()} at all.
     */
    static final List<String> ARGS = List.of("--format=cjs", "--platform=neutral", "--target=es2020", "--supported:dynamic-import=false", "--jsx=automatic",
            "--loader:.js=jsx", "--tsconfig-raw={}", "--log-level=error", "--log-limit=50", "--color=false");
    static final long TIMEOUT_MS = 30_000;
    private static final char LINE_SEPARATOR = (char) 0x2028;
    private static final int MAX_OUTPUT_BYTES = 1024 * 1024;
    private static final Pattern ERROR_LINE = Pattern.compile("^(?:✘|X) \\[ERROR\\] (.*)$");
    private static final Pattern LOCATION = Pattern.compile("^ {4}(\\S.*?):(\\d+):(\\d+):$");

    /** Is there a module at this path key (the workspace for keys under the roots, else the base's link table)? */
    interface Exists { boolean has(String key); }

    /** One compile problem: a syntax error (with its place) or an import that resolves to nothing. */
    static final class Problem {
        final String code;
        final String file;
        final int line;
        final int column;
        final String message;

        Problem(String code, String file, int line, int column, String message) {
            this.code = code; this.file = file; this.line = line; this.column = column; this.message = message;
        }

        JSONObject toJson() throws Exception {
            JSONObject out = new JSONObject().put("code", code).put("message", message);
            if (file != null) out.put("file", file);
            if (line > 0) out.put("line", line).put("column", column);
            return out;
        }
    }

    static final class Result {
        /** key → evolve-kit module source, in the order asked. */
        final Map<String, String> modules = new LinkedHashMap<>();
        final List<Problem> problems = new ArrayList<>();
        long esbuildMicros;
        long totalMicros;
        /** Loops given a scope per iteration ({@link LiveUiHermes#lowerLoops}). */
        int loopsLowered;

        boolean ok() { return problems.isEmpty(); }

        JSONArray problemsJson() throws Exception {
            JSONArray out = new JSONArray();
            for (Problem p : problems) out.put(p.toJson());
            return out;
        }
    }

    private LiveUiCompiler() {}

    /**
     * Compiles {@code keys} (files of {@code workspace}) with {@code esbuild}; scratch output goes to a fresh
     * directory under {@code scratchRoot} that is removed afterwards.
     */
    static Result compile(File esbuild, File workspace, List<String> keys, Map<String, String> bare, Exists exists, File scratchRoot) throws Exception {
        long t0 = System.nanoTime();
        Result result = new Result();
        if (keys.isEmpty()) return result;
        for (String key : keys) LiveUiWorkspace.checkPath(key);
        if (!scratchRoot.isDirectory() && !scratchRoot.mkdirs()) throw new IOException("cannot create " + scratchRoot);
        File out = new File(scratchRoot, "esbuild-" + System.nanoTime());
        try {
            List<String> command = new ArrayList<>();
            // --charset stays ascii: non-ASCII text (and any U+2028) comes out escaped, which moduleSource relies on.
            command.add(esbuild.getAbsolutePath());
            command.addAll(keys);
            command.add("--outdir=" + out.getAbsolutePath());
            command.add("--outbase=.");
            command.addAll(ARGS);
            long e0 = System.nanoTime();
            Run run = run(command, workspace);
            result.esbuildMicros = (System.nanoTime() - e0) / 1000;
            if (run.timedOut) {
                result.problems.add(new Problem("LIVE_UI_COMPILE_TIMEOUT", null, 0, 0, "esbuild did not finish in " + TIMEOUT_MS + " ms"));
                return result;
            }
            if (run.exit != 0) {
                result.problems.addAll(parseErrors(run.output));
                if (result.problems.isEmpty()) {
                    result.problems.add(new Problem("LIVE_UI_COMPILE_FAILED", null, 0, 0, "esbuild exited " + run.exit + ": " + tail(run.output)));
                }
                return result;
            }
            for (String key : keys) {
                File js = new File(out, stripExtension(key) + ".js");
                if (!js.isFile()) {
                    result.problems.add(new Problem("LIVE_UI_COMPILE_FAILED", key, 0, 0, "esbuild wrote no output for it"));
                    continue;
                }
                LiveUiHermes.Lowered lowered = LiveUiHermes.lowerLoops(LiveUiHermes.lowerHelpers(new String(Files.readAllBytes(js.toPath()), StandardCharsets.UTF_8)));
                String code = lowered.code;
                result.loopsLowered += lowered.loops;
                List<LiveUiHermes.Capture> captures = LiveUiHermes.loopCaptures(code);
                if (!captures.isEmpty()) {
                    result.problems.add(new Problem("LIVE_UI_HERMES_LOOP_CAPTURE", key, 0, 0, loopCaptureMessage(captures, lowered.refused)));
                    continue;
                }
                try {
                    result.modules.put(key, moduleSource(key, code, bare, exists));
                } catch (HotPatchRejected rejected) {
                    result.problems.add(new Problem(rejected.code, key, 0, 0, rejected.getMessage()));
                }
            }
            return result;
        } finally {
            EvolveKit.deleteTree(out);
            result.totalMicros = (System.nanoTime() - t0) / 1000;
        }
    }

    /** What a {@code LIVE_UI_HERMES_LOOP_CAPTURE} says: the names, why the loop could not be lowered, and the fix. */
    static String loopCaptureMessage(List<LiveUiHermes.Capture> captures, String whyNotLowered) {
        List<String> names = new ArrayList<>();
        for (LiveUiHermes.Capture c : captures) names.add("'" + c.name + "'");
        LiveUiHermes.Capture first = captures.get(0);
        return "a function made inside a loop reads " + String.join(", ", names) + ", declared with let/const in that loop"
                + " (compiled line " + first.loopLine + "); the phone's Hermes keeps one binding for the whole loop, not one per"
                + " iteration, so the function would see the last iteration's value"
                + (whyNotLowered == null ? "" : ", and the loop cannot be given a scope per iteration automatically because " + whyNotLowered)
                + ". Write the loop as a callback"
                + " (items.forEach((item) => …), .map, .filter) or pass the value in as a parameter";
    }

    /** esbuild's CommonJS output for {@code key} → an evolve-kit module source (see the class comment). */
    static String moduleSource(String key, String compiled, Map<String, String> bare, Exists exists) throws HotPatchRejected {
        List<String> deps = new ArrayList<>();
        Map<String, Integer> index = new HashMap<>();
        MicroLinker.Rewrite rewrite = new MicroLinker.Rewrite(REQUIRE, DEP_MAP, MicroLinker.Mode.LINK);
        rewrite.linkKey = specifier -> {
            String target = resolve(key, specifier, bare, exists);
            if (target == null) {
                throw new HotPatchRejected("LIVE_UI_IMPORT_UNRESOLVED", key + " imports '" + specifier + "', which is neither a file next to it nor a package the base bundles");
            }
            Integer at = index.get(target);
            if (at == null) {
                at = deps.size();
                index.put(target, at);
                deps.add(target);
            }
            return at;
        };
        // The rewrite keeps a module on one line by writing line ends as U+2028; MicroLinker parses this text again
        // (its line comments end at '\n' only), so give the line ends back. esbuild's ASCII output escapes any U+2028
        // of the source, so every one here is a line end the rewrite made.
        String body = rewrite.run(compiled).replace(LINE_SEPARATOR, '\n');
        while (body.endsWith("\n")) body = body.substring(0, body.length() - 1);
        return "// @module " + key + "\n// @factory " + factoryFor(compiled) + "\n// @deps " + new JSONArray(deps) + "\n" + body + "\n";
    }

    /** Parameters of {@link #FACTORY} a module may declare itself at its top level (esbuild renames the CommonJS ones). */
    static final List<String> SHADOWABLE = List.of("global", "_$$_IMPORT_DEFAULT", "_$$_IMPORT_ALL");

    /**
     * {@link #FACTORY}, with a parameter the module declares itself ({@code const global = globalThis;} in
     * src/model/genuiCompose.ts) renamed: Hermes refuses to redeclare a parameter with {@code const}/{@code let},
     * and the module's own declaration shadows the parameter everywhere in it anyway, so nothing reads the parameter.
     * (Metro's Babel turns that {@code const} into a {@code var}, which may redeclare it.)
     */
    static String factoryFor(String compiled) {
        Set<String> own = LiveUiHermes.topLevelNames(compiled);
        String factory = FACTORY;
        for (String p : SHADOWABLE) {
            if (own.contains(p)) factory = factory.replace("(" + p + ",", "(_$$_SHADOWED_" + p.replace("_$$_", "") + ",").replace("," + p + ",", ",_$$_SHADOWED_" + p.replace("_$$_", "") + ",");
        }
        return factory;
    }

    /** A specifier imported by {@code importer} → path key, or null (Metro's rules for this base; see the class comment). */
    static String resolve(String importer, String specifier, Map<String, String> bare, Exists exists) {
        if (specifier == null || specifier.isEmpty() || specifier.startsWith("/")) return null;
        boolean relative = specifier.equals(".") || specifier.equals("..") || specifier.startsWith("./") || specifier.startsWith("../");
        if (!relative) {
            String key = bare.get(specifier);
            return key != null && exists.has(key) ? key : null;
        }
        int slash = importer.lastIndexOf('/');
        String prefix = normalize((slash < 0 ? "" : importer.substring(0, slash + 1)) + specifier);
        if (prefix == null) return null;
        for (String candidate : candidates(prefix)) if (exists.has(candidate)) return candidate;
        return null;
    }

    static List<String> candidates(String prefix) {
        List<String> out = new ArrayList<>();
        out.add(prefix);
        for (String ext : SOURCE_EXTENSIONS) {
            out.add(prefix + "." + PLATFORM + "." + ext);
            out.add(prefix + ".native." + ext);
            out.add(prefix + "." + ext);
        }
        for (String ext : SOURCE_EXTENSIONS) {
            out.add(prefix + "/index." + PLATFORM + "." + ext);
            out.add(prefix + "/index.native." + ext);
            out.add(prefix + "/index." + ext);
        }
        return out;
    }

    /**
     * POSIX normalisation of a project-relative path ({@code path.posix.normalize}); a leading {@code ..} is kept (the
     * design-system tokens live at {@code ../assistant/…}), a trailing slash dropped. Null for an empty result.
     */
    static String normalize(String path) {
        List<String> parts = new ArrayList<>();
        for (String segment : path.split("/")) {
            if (segment.isEmpty() || segment.equals(".")) continue;
            if (segment.equals("..")) {
                if (!parts.isEmpty() && !parts.get(parts.size() - 1).equals("..")) parts.remove(parts.size() - 1);
                else parts.add(segment);
                continue;
            }
            parts.add(segment);
        }
        return parts.isEmpty() ? null : String.join("/", parts);
    }

    private static String stripExtension(String key) {
        int slash = key.lastIndexOf('/');
        int dot = key.lastIndexOf('.');
        return dot > slash ? key.substring(0, dot) : key;
    }

    /** esbuild's {@code ✘ [ERROR] message} blocks, each with its first {@code file:line:column:} location. */
    static List<Problem> parseErrors(String output) {
        List<Problem> out = new ArrayList<>();
        String message = null;
        for (String raw : output.split("\n")) {
            String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
            Matcher error = ERROR_LINE.matcher(line);
            if (error.matches()) {
                if (message != null) out.add(new Problem("LIVE_UI_SYNTAX_ERROR", null, 0, 0, message));
                message = error.group(1);
                continue;
            }
            Matcher at = LOCATION.matcher(line);
            if (message != null && at.matches()) {
                out.add(new Problem("LIVE_UI_SYNTAX_ERROR", at.group(1), Integer.parseInt(at.group(2)), Integer.parseInt(at.group(3)), message));
                message = null;
            }
        }
        if (message != null) out.add(new Problem("LIVE_UI_SYNTAX_ERROR", null, 0, 0, message));
        return out;
    }

    private static String tail(String text) {
        String t = text.trim();
        return t.length() <= 400 ? t : t.substring(t.length() - 400);
    }

    static final class Run {
        int exit;
        boolean timedOut;
        String output;
    }

    /** Runs the compiler with its output (stdout + stderr) captured, bounded and timed out. */
    static Run run(List<String> command, File cwd) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(command).directory(cwd).redirectErrorStream(true);
        builder.environment().put("NO_COLOR", "1");
        Process process = builder.start();
        process.getOutputStream().close();
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            byte[] buf = new byte[8192];
            try (InputStream in = process.getInputStream()) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    synchronized (captured) { if (captured.size() < MAX_OUTPUT_BYTES) captured.write(buf, 0, Math.min(n, MAX_OUTPUT_BYTES - captured.size())); }
                }
            } catch (IOException ignored) { }
        }, "live-ui-esbuild-output");
        reader.setDaemon(true);
        reader.start();
        Run run = new Run();
        if (!process.waitFor(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly();
            run.timedOut = true;
        }
        reader.join(2_000);
        run.exit = run.timedOut ? -1 : process.exitValue();
        synchronized (captured) { run.output = new String(captured.toByteArray(), StandardCharsets.UTF_8); }
        return run;
    }

    /** The default pins: only the Android binary. Host tests add their platform's. */
    static Set<String> defaultPins() { return Set.of(ESBUILD_SHA256); }
}
