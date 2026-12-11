// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The compiled module under the app's Hermes ({@link LiveUiHermes}), checked with the app's own hermesc
 * ({@code -Dliveui.hermesc}, the {@code hermes-compiler} the base build uses), not with Node, whose block scoping
 * hides the bug: on the Pixel 9 every export of an overlay module read the module's last export ({@code tone} read
 * {@code type}) because esbuild's {@code __copyProps} captured a {@code for (let key …)} binding.
 *
 * <p>The oracle ({@link #loopCaptures}) reads {@code hermesc -Xes6-block-scoping -dump-ir}: a block scope created in
 * a block of a CFG cycle is a per-iteration binding, and a frame access to it from another function is a closure
 * that relies on it, which the app's Hermes (block scoping off) compiles to one shared slot. The checks: the oracle
 * sees the shipped bug in esbuild's raw output; the compiler's output for a module with several named exports (plus
 * {@code export *} and a default import, the other two {@code __copyProps} users) has no {@code for (let}/{@code
 * for (const}, nothing for the oracle, and, in the app's no-block-scoping IR, no {@code key} slot in
 * {@code __copyProps}' frame; run with Hermes' scoping in Node (let/const as var) its exports are each their own; and
 * {@link LiveUiHermes#loopCaptures} agrees with the oracle on a set of loops that capture or do not.
 */
final class LiveUiHermesHostTest {
    private static final Pattern FRAME = Pattern.compile("\\[%VS(\\d+)\\.([^\\]]+)\\]");
    private static final Pattern CREATE_SCOPE = Pattern.compile("CreateScopeInst \\(:environment\\) %VS(\\d+):");
    private static final Pattern BLOCK = Pattern.compile("^%BB(\\d+):");
    private static final Pattern TARGET = Pattern.compile("%BB(\\d+)");
    /** A function header: {@code function f(…): any}, {@code arrow g(…): any}, {@code method …}, … (not indented). */
    private static final Pattern FUNCTION = Pattern.compile("^(?!scope )[a-z][a-z ]* \\S.*\\(.*\\).*$");
    private static final Pattern SCOPE_DECL = Pattern.compile("^scope %VS(\\d+) \\[(.*)\\]$");

    private LiveUiHermesHostTest() {}

    static File hermesc() {
        String bin = System.getProperty("liveui.hermesc", "");
        if (bin.isEmpty() || !new File(bin).canExecute()) throw new AssertionError("-Dliveui.hermesc=<the app's hermesc> is required");
        return new File(bin);
    }

    /** {@code hermesc -dump-ir -O0} of {@code js} wrapped as a Metro factory, with or without ES6 block scoping. */
    static String ir(String js, boolean blockScoping) throws Exception {
        File dir = Files.createTempDirectory("liveui-hermes").toFile();
        try {
            File file = new File(dir, "m.js");
            Files.write(file.toPath(), ("(function(global,require,_$$_IMPORT_DEFAULT,_$$_IMPORT_ALL,module,exports,_$$_DEPS){\n" + js
                    + "\n});\n").getBytes(StandardCharsets.UTF_8));
            List<String> command = new ArrayList<>(List.of(hermesc().getAbsolutePath(), "-dump-ir", "-O0"));
            if (blockScoping) command.add("-Xes6-block-scoping");
            command.add(file.getAbsolutePath());
            LiveUiCompiler.Run run = LiveUiCompiler.run(command, dir);
            if (run.exit != 0) throw new AssertionError("hermesc failed (" + run.exit + "): " + run.output);
            return run.output;
        } finally {
            EvolveKit.deleteTree(dir);
        }
    }

    /** The per-iteration bindings that closures read, per hermesc (see the class comment): variable names. */
    static Set<String> loopCaptures(String js) throws Exception {
        String ir = ir(js, true);
        Map<Integer, String[]> scopeVars = new HashMap<>();
        Set<Integer> loopScopes = new HashSet<>();
        Map<Integer, Integer> scopeOwner = new HashMap<>();
        List<List<String>> functions = new ArrayList<>();
        List<String> current = null;
        for (String line : ir.split("\n")) {
            Matcher decl = SCOPE_DECL.matcher(line);
            if (decl.matches()) { scopeVars.put(Integer.parseInt(decl.group(1)), decl.group(2).split(", ")); continue; }
            if (FUNCTION.matcher(line).matches()) { current = new ArrayList<>(); functions.add(current); continue; }
            if (line.equals("function_end")) { current = null; continue; }
            if (current != null) current.add(line);
        }
        for (int f = 0; f < functions.size(); f++) {
            Map<Integer, Set<Integer>> edges = new HashMap<>();
            Map<Integer, List<Integer>> creates = new HashMap<>();
            int block = -1;
            for (String line : functions.get(f)) {
                Matcher b = BLOCK.matcher(line);
                if (b.find()) { block = Integer.parseInt(b.group(1)); edges.putIfAbsent(block, new HashSet<>()); continue; }
                Matcher c = CREATE_SCOPE.matcher(line);
                if (c.find()) {
                    int scope = Integer.parseInt(c.group(1));
                    creates.computeIfAbsent(block, k -> new ArrayList<>()).add(scope);
                    scopeOwner.putIfAbsent(scope, f);
                    continue;
                }
                // Every block a terminator names is a successor (branches, TryStart/TryEnd, switches); a phi names
                // its predecessors instead.
                if (line.contains("PhiInst")) continue;
                Matcher t = TARGET.matcher(line);
                while (t.find()) edges.computeIfAbsent(block, k -> new HashSet<>()).add(Integer.parseInt(t.group(1)));
            }
            for (Map.Entry<Integer, List<Integer>> e : creates.entrySet()) {
                if (reachesItself(edges, e.getKey())) loopScopes.addAll(e.getValue());
            }
        }
        Set<String> out = new TreeSet<>();
        for (int f = 0; f < functions.size(); f++) {
            for (String line : functions.get(f)) {
                Matcher m = FRAME.matcher(line);
                while (m.find()) {
                    int scope = Integer.parseInt(m.group(1));
                    Integer owner = scopeOwner.get(scope);
                    if (loopScopes.contains(scope) && owner != null && owner != f) out.add(m.group(2).replaceAll("#\\d+$", ""));
                }
            }
        }
        check(!scopeVars.isEmpty(), "hermesc printed scopes");
        return out;
    }

    private static boolean reachesItself(Map<Integer, Set<Integer>> edges, int start) {
        Deque<Integer> todo = new ArrayDeque<>(edges.getOrDefault(start, Set.of()));
        Set<Integer> seen = new HashSet<>();
        while (!todo.isEmpty()) {
            int b = todo.pop();
            if (b == start) return true;
            if (seen.add(b)) todo.addAll(edges.getOrDefault(b, Set.of()));
        }
        return false;
    }

    /** {@link LiveUiHermes#loopCaptures} as a set of names. */
    static Set<String> scanner(String js) {
        Set<String> out = new TreeSet<>();
        for (LiveUiHermes.Capture c : LiveUiHermes.loopCaptures(js)) out.add(c.name);
        return out;
    }

    private static void check(boolean value, String reason) { LiveUiHostTest.check(value, reason); }

    static void run(File esbuild) throws Exception {
        File work = Files.createTempDirectory("liveui-hermes-src").toFile();
        try {
            exports(esbuild, work);
            loops(esbuild, work);
        } finally {
            EvolveKit.deleteTree(work);
        }
    }

    /** esbuild's raw CommonJS for {@code key} under {@code work}, with the flags LiveUiCompiler uses. */
    static String esbuildRaw(File esbuild, File work, String key) throws Exception {
        File out = new File(work, "raw-" + System.nanoTime());
        List<String> command = new ArrayList<>(List.of(esbuild.getAbsolutePath(), key, "--outdir=" + out.getAbsolutePath(), "--outbase=."));
        command.addAll(LiveUiCompiler.ARGS);
        LiveUiCompiler.Run run = LiveUiCompiler.run(command, work);
        if (run.exit != 0) throw new AssertionError("esbuild: " + run.output);
        String js = key.replaceAll("\\.[a-z]+$", ".js");
        return new String(Files.readAllBytes(new File(out, js).toPath()), StandardCharsets.UTF_8);
    }

    static void write(File work, String key, String text) throws Exception {
        File f = new File(work, key);
        f.getParentFile().mkdirs();
        Files.write(f.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    static void exports(File esbuild, File work) throws Exception {
        String key = "src/livehome/tones.ts";
        write(work, key, "import legacy from 'legacy';\nexport * from './more';\n"
                + "export const tone = {plate: '#202020', rim: '#000000'};\nexport const copy = {title: 'Home'};\n"
                + "export function motion() { return 'motion'; }\nexport const LONG_PRESS_MS = 420;\n"
                + "export const shadow = legacy;\nexport type Tone = typeof tone;\nexport const type = 'type';\n");
        write(work, "src/livehome/more.ts", "export const more = 'more';\nexport const extra = 'extra';\n");
        String raw = esbuildRaw(esbuild, work, key);
        check(raw.contains(LiveUiHermes.COPY_PROPS_LOOP), "esbuild 0.25.10 still prints the __copyProps loop the rewrite matches");
        check(loopCaptures(raw).contains("key"), "hermesc: esbuild's raw __copyProps getters share one 'key' (the P9 bug)");
        check(scanner(raw).equals(Set.of("key")), "the on-device scan sees the raw helper too: " + scanner(raw));

        Set<String> present = Set.of(key, "src/livehome/more.ts", "node_modules/legacy/index.js");
        LiveUiCompiler.Result result = LiveUiCompiler.compile(esbuild, work, List.of(key), Map.of("legacy", "node_modules/legacy/index.js"),
                present::contains, new File(work, "scratch"));
        check(result.ok(), "multi-export module compiles: " + result.problems);
        String module = result.modules.get(key);
        String body = module.substring(module.indexOf("\n", module.indexOf("// @deps")) + 1);
        check(!body.contains("for (let ") && !body.contains("for (const "), "no for (let/const in the shipped module");
        check(body.contains(LiveUiHermes.COPY_PROPS_LOOP_HERMES), "__copyProps rewritten");
        check(loopCaptures(body).isEmpty(), "hermesc: no closure of the shipped module reads a per-iteration binding " + loopCaptures(body));
        String plain = ir(body, false);
        Matcher frame = Pattern.compile("scope %VS\\d+ \\[to: any, from: any, except: any, desc: any([^\\]]*)\\]").matcher(plain);
        check(frame.find() && !frame.group(1).contains("key"), "hermesc (app scoping): 'key' is no longer a slot of __copyProps' frame");
        check(Pattern.compile("scope %VS\\d+ \\[key: any\\]").matcher(plain).find(), "hermesc (app scoping): each key is its callback's own");

        // Hermes' scoping (function-wide let/const) in Node: each export reads its own value.
        String probe = "const exported = {};\n"
                + "const req = (dep) => String(dep).includes('more') ? {more: 'more', extra: 'extra'} : {__esModule: true, default: 'legacy-default'};\n"
                + "const hermesScoped = (src) => src.replace(/\\b(let|const) /g, 'var ');\n"
                + "for (const [name, src] of [['raw', @RAW@], ['shipped', @SHIPPED@]]) {\n"
                + "  const module = {exports: {}};\n"
                + "  new Function('global', 'require', '_$$_IMPORT_DEFAULT', '_$$_IMPORT_ALL', 'module', 'exports', '_$$_DEPS',"
                + " hermesScoped(src))({}, req, null, null, module, module.exports, @DEPS@);\n"
                + "  const e = module.exports;\n"
                + "  exported[name] = {tone: e.tone, copy: e.copy, motion: typeof e.motion === 'function' ? e.motion() : e.motion,"
                + " LONG_PRESS_MS: e.LONG_PRESS_MS, shadow: e.shadow, type: e.type, more: e.more, extra: e.extra};\n"
                + "}\nprocess.stdout.write(JSON.stringify(exported));\n";
        File script = new File(work, "probe.js");
        Files.write(script.toPath(), probe.replace("@RAW@", jsString(raw)).replace("@SHIPPED@", jsString(body))
                .replace("@DEPS@", new org.json.JSONArray(MicroLinker.parse(module).deps).toString()).getBytes(StandardCharsets.UTF_8));
        LiveUiCompiler.Run node = LiveUiCompiler.run(List.of("node", script.getAbsolutePath()), work);
        check(node.exit == 0, "node probe: " + node.output);
        org.json.JSONObject seen = new org.json.JSONObject(node.output);
        org.json.JSONObject shipped = seen.getJSONObject("shipped");
        org.json.JSONObject rawSeen = seen.getJSONObject("raw");
        check("type".equals(rawSeen.opt("tone")) && "type".equals(rawSeen.opt("copy")), "Hermes scoping reproduces the bug on the raw output " + rawSeen);
        LiveUiHostTest.eq("#202020", shipped.getJSONObject("tone").getString("plate"), "tone");
        LiveUiHostTest.eq("Home", shipped.getJSONObject("copy").getString("title"), "copy");
        LiveUiHostTest.eq("motion", shipped.getString("motion"), "motion");
        LiveUiHostTest.eq(420, shipped.getInt("LONG_PRESS_MS"), "LONG_PRESS_MS");
        LiveUiHostTest.eq("legacy-default", shipped.getString("shadow"), "default import (__toESM)");
        LiveUiHostTest.eq("type", shipped.getString("type"), "type");
        LiveUiHostTest.eq("more", shipped.getString("more"), "export * (__reExport)");
        LiveUiHostTest.eq("extra", shipped.getString("extra"), "export * second name");
    }

    private static String jsString(String s) { return org.json.JSONObject.quote(s); }

    /** Loops that capture (refused) and loops that do not (shipped): the scan and hermesc agree on each. */
    static void loops(File esbuild, File work) throws Exception {
        String[][] cases = {
            // {source, captured names (comma separated), what}
            {"export const f = (xs: number[]) => { const out = []; for (const x of xs) out.push(() => x); return out; };", "x", "for-of arrow"},
            {"export function f(n: number) { const out = []; for (let i = 0; i < n; i++) { setTimeout(() => out.push(i)); } return out; }", "i", "counter in a timer"},
            {"export function f(xs: string[]) { const out = []; for (const x of xs) { const y = x + '!'; out.push(function () { return y; }); } return out; }", "y", "body const, function"},
            {"export function f(xs: string[]) { let n = 0; const out = []; while (n < xs.length) { const v = xs[n++]; out.push({ get value() { return v; } }); } return out; }", "v", "while, getter"},
            {"export function f(xs: string[]) { const out = []; for (const x of xs) out.push(class { name() { return `${x}!`; } }); return out; }", "x", "class in a loop, template"},
            {"export const f = (items: {id: string}[], pick: (id: string) => void) => { const rows = []; for (const item of items) rows.push(<button onClick={() => pick(item.id)} />); return rows; };", "item", "JSX handler"},
            {"export function f(xs: string[], key: string) { return xs.map((x) => () => x + key); }", "", "map callback"},
            {"export function f(xs: string[]) { const out = []; xs.forEach((x) => out.push(() => x)); return out; }", "", "forEach callback"},
            {"export function f(xs: string[], ys: string[]) { let hits = 0; for (const name of xs) if (ys.find((name) => name === 'a')) hits++; return hits; }", "", "parameter shadows the loop's name"},
            {"export function f(xs: string[]) { const seen = new Set(); for (var x of xs) seen.add(() => x); return seen; }", "", "var loop (function-scoped in the language too)"},
            {"export function f(xs: string[]) { let total = 0; for (const x of xs) total += x.length; const g = () => total; return g; }", "", "closure after the loop"},
            {"export function f(xs: string[]) { const out = []; for (const x of xs) out.push(() => { const t = 'for (let k of y) () => k'; return /for \\(let/.test(t); }); return out.length; }", "", "loop text in strings and regexes"},
            {"export function f(xs: string[]) { const out = []; for (const x of xs) out.push(() => { for (let k = 0; k < 1; k++) {} return 1; }); return out; }", "", "a closure's own loop"},
            {"export function f(xs: string[]) { const out = []; for (const x of xs) { const o = { x: 1, y: x }; out.push(o); } return out; }", "", "object keys"},
        };
        int n = 0;
        for (String[] c : cases) {
            String key = "src/livehome/loop" + (n++) + ".tsx";
            write(work, key, c[0] + "\n");
            String raw = esbuildRaw(esbuild, work, key);
            String safe = LiveUiHermes.lowerHelpers(raw);
            Set<String> expected = c[1].isEmpty() ? Set.of() : new TreeSet<>(List.of(c[1].split(",")));
            Set<String> oracle = loopCaptures(safe);
            Set<String> scan = scanner(safe);
            LiveUiHostTest.eq(expected, oracle, "hermesc oracle, " + c[2]);
            LiveUiHostTest.eq(oracle, scan, "on-device scan agrees with hermesc, " + c[2]);
            Set<String> present = Set.of(key, "node_modules/react/jsx-runtime.js");
            LiveUiCompiler.Result result = LiveUiCompiler.compile(esbuild, work, List.of(key), Map.of("react/jsx-runtime", "node_modules/react/jsx-runtime.js"),
                    present::contains, new File(work, "scratch"));
            if (expected.isEmpty()) {
                check(result.ok(), c[2] + " compiles: " + result.problems);
            } else {
                check(!result.ok() && result.problems.get(0).code.equals("LIVE_UI_HERMES_LOOP_CAPTURE")
                        && result.problems.get(0).message.contains("'" + expected.iterator().next() + "'")
                        && result.problems.get(0).message.contains("forEach"), c[2] + " refused with the name and the fix: " + result.problems);
            }
        }
    }
}
