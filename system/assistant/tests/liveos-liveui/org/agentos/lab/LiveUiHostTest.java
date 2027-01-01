// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * On-device self-evolve from source ({@code liveui/*}): path confinement (traversal, absolute paths, roots,
 * extensions, symbolic links at the file, at a directory and at the tree root), the Metro-compatible resolver, the
 * module source the compiler emits and its link through {@link MicroLinker}, esbuild error parsing, kit install
 * (digests, unlisted entries, zip-slip names, unpinned compilers), the family seam, and an end-to-end run with the
 * real esbuild ({@code -Dliveui.esbuild}), the real {@link OnDeviceHotPatchService} and the simulated TakuAgent of
 * {@link HotPatchHostTest}: device key and trust merge, edit → compile → link → sign → deliver → COMMITTED, the
 * rollback index above the app's floor and both slots, no-op re-apply, syntax and import errors that ship nothing,
 * a new module, a watchdog rollback that keeps the overlay, per-file and whole revert back to the base build.
 *
 * <p>Optional: {@code HAIPRO_REAL_LIVEUI_KIT} + {@code HAIPRO_REAL_EVOLVE_KIT} (unpacked kits of one real base)
 * compile every editable file of the real live desktop and link the whole set against the real link table;
 * {@code HAIPRO_REAL_OVERLAY_OUT} writes that overlay for a hermesc syntax check.
 */
public final class LiveUiHostTest {
    private static int checks;
    private static final List<String> TIMINGS = new ArrayList<>();
    private static File esbuild;
    private static String esbuildSha;

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }
    static void eq(Object expected, Object actual, String what) {
        check(expected == null ? actual == null : expected.equals(actual), what + ": expected <" + expected + "> but was <" + actual + ">");
    }
    interface Action { void run() throws Exception; }
    static void rejects(String code, Action action) throws Exception {
        try { action.run(); }
        catch (HotPatchRejected expected) { eq(code, expected.code, "rejection code (" + expected.getMessage() + ")"); return; }
        throw new AssertionError("expected " + code);
    }
    static String read(File f) throws Exception { return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8); }
    static byte[] utf8(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    public static void main(String[] args) throws Exception {
        if (!HotPatchHostTest.fx("kit").isDirectory()) throw new AssertionError("run from the repository root");
        String bin = System.getProperty("liveui.esbuild", "");
        if (bin.isEmpty() || !new File(bin).canExecute()) throw new AssertionError("-Dliveui.esbuild=<host esbuild 0.25.10> is required");
        esbuild = new File(bin);
        esbuildSha = HotPatchSigner.sha256Hex(Files.readAllBytes(esbuild.toPath()));
        LiveUiHermesHostTest.hermesc();
        paths();
        symlinks();
        resolver();
        moduleSource();
        LiveUiHermesHostTest.run(esbuild);
        errorParsing();
        kitInstall();
        familySeam();
        LiveAuthorSessionTest.run();
        LiveAuthorTargetTest.run();
        LiveAuthorTargetSessionTest.run();
        LiveAuthorRepairTest.run();
        LiveAuthorFocusTest.run(esbuild, esbuildSha);
        LiveAuthorSubstitutionTest.run();
        LiveAuthorTypesTest.run();
        LiveBaseProvisionTest.run();
        LiveUiSourceTest.run(esbuild, esbuildSha);
        LiveAuthorTransactionTest.run(esbuild, esbuildSha);
        LiveUiPhoneToolTest.run(esbuild, esbuildSha);
        checkedApply();
        checkedImportResolution();
        endToEnd();
        subpages();
        LiveUiHistoryHostTest.run(esbuild, esbuildSha);
        realSource();
        realBase();
        for (String t : TIMINGS) System.out.println("  " + t);
        System.out.println("liveos-liveui host test: " + checks + " checks passed");
    }

    // ------------------------------------------------------------------------------------------ paths

    static void paths() throws Exception {
        for (String ok : new String[] {"src/livehome/LiveHomeRoot.tsx", "src/liveapps/calcEngine.ts", "src/liveshell/a/b/c.json",
                "src/livehome/x.android.tsx", "src/liveapps/@x/y-z_1+2.js", "src/components/AgentChatScreen.tsx", "src/minusone/Feed.tsx",
                "src/theme/tokens.ts", "src/hooks/useAgentController.ts", "src/i18n/index.ts", "src/App.tsx", "src/testing.ts", "src/latest.ts"}) {
            eq(ok, LiveUiWorkspace.checkPath(ok), "accepted " + ok);
        }
        String[][] refused = {
                {"src/livehome/../../../etc/passwd.ts", "LIVE_UI_PATH_INVALID"},
                {"src/livehome/../minusone/Feed.tsx", "LIVE_UI_PATH_INVALID"},
                {"/data/haipro/evolve/keys/device.ts", "LIVE_UI_PATH_INVALID"},
                {"src/livehome/./a.ts", "LIVE_UI_PATH_INVALID"},
                {"src/livehome//a.ts", "LIVE_UI_PATH_INVALID"},
                {"src\\livehome\\a.ts", "LIVE_UI_PATH_INVALID"},
                {"src/livehome/.hidden.ts", "LIVE_UI_PATH_INVALID"},
                {"src/livehome/a.ts\u0000.png", "LIVE_UI_PATH_INVALID"},
                {"src/livehome/a b.ts", "LIVE_UI_PATH_INVALID"},
                {"src/livehome/a.ts/", "LIVE_UI_PATH_INVALID"},
                {"src/livehome/run.sh", "LIVE_UI_PATH_INVALID"},
                {"src/livehome/", "LIVE_UI_PATH_INVALID"},
                {"", "LIVE_UI_PATH_INVALID"},
                {"index.ts", "LIVE_UI_PATH_OUTSIDE"},
                {"srcX/a.ts", "LIVE_UI_PATH_OUTSIDE"},
                {"modules/taku-agent/index.ts", "LIVE_UI_PATH_OUTSIDE"},
                {"scripts/build.cjs", "LIVE_UI_PATH_OUTSIDE"},
                {"src", "LIVE_UI_PATH_OUTSIDE"},
                {"../assistant/design-system/tokens.json", "LIVE_UI_PATH_INVALID"},
                {"src/livehome/a.test.ts", "LIVE_UI_PATH_EXCLUDED"},
                {"src/feed/feed.test.tsx", "LIVE_UI_PATH_EXCLUDED"},
                {"src/a.spec.js", "LIVE_UI_PATH_EXCLUDED"},
                {"src/hooks/__tests__/x.ts", "LIVE_UI_PATH_EXCLUDED"},
                {"src/__mocks__/x.ts", "LIVE_UI_PATH_EXCLUDED"},
                {"src/node_modules/react/index.js", "LIVE_UI_PATH_EXCLUDED"},
                {"src/native/android/Bridge.ts", "LIVE_UI_PATH_EXCLUDED"},
                {"src/ios/x.ts", "LIVE_UI_PATH_EXCLUDED"},
                {"src/livehome/shots/LiveHomeShot.tsx", "LIVE_UI_PATH_EXCLUDED"},
                {"src/feed/feed.test.mjs", "LIVE_UI_PATH_INVALID"},
                {"src/theme/fonts/x.ttf", "LIVE_UI_PATH_INVALID"},
                {"src/a\u2028b.ts", "LIVE_UI_PATH_INVALID"},
                {"src/a\u007fb.ts", "LIVE_UI_PATH_INVALID"},
                {"src/livehome/" + "a".repeat(240) + ".ts", "LIVE_UI_PATH_INVALID"},
        };
        for (String[] r : refused) rejects(r[1], () -> LiveUiWorkspace.checkPath(r[0]));
        eq("src/livehome/", LiveUiWorkspace.checkPrefix("src/livehome"), "prefix");
        eq("src/", LiveUiWorkspace.checkPrefix("src/"), "the root");
        eq("src/minusone/", LiveUiWorkspace.checkPrefix("src/minusone"), "any folder of src/");
        rejects("LIVE_UI_PATH_OUTSIDE", () -> LiveUiWorkspace.checkPrefix("modules"));
        rejects("LIVE_UI_PATH_EXCLUDED", () -> LiveUiWorkspace.checkPrefix("src/hooks/__tests__"));
        check(LiveUiWorkspace.isSourceKey("src/components/AgentChatScreen.tsx") && !LiveUiWorkspace.isSourceKey("src/app?ctx=f5d9")
                && !LiveUiWorkspace.isSourceKey("node_modules/react/index.js") && !LiveUiWorkspace.isSourceKey("src/x.test.ts")
                && !LiveUiWorkspace.isSourceKey("src/theme/fonts/a.ttf"), "isSourceKey: what checkPath accepts, no exception");
        rejects("LIVE_UI_PATH_INVALID", () -> LiveUiWorkspace.checkPrefix("src/livehome/../../"));
    }

    static void symlinks() throws Exception {
        File root = Files.createTempDirectory("liveui-links").toFile();
        File victimDir = Files.createTempDirectory("liveui-victim").toFile();
        File victim = new File(victimDir, "secret.ts");
        Files.write(victim.toPath(), utf8("root-only"));
        LiveUiWorkspace ws = new LiveUiWorkspace(root);
        ws.write("src/livehome/ok.ts", utf8("export const a = 1;\n"));
        eq("export const a = 1;\n", new String(ws.read("src/livehome/ok.ts"), StandardCharsets.UTF_8), "round trip");
        eq("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(new File(root, "src/livehome/ok.ts").toPath())), "files 0600");
        // A link at the file.
        Files.createSymbolicLink(new File(root, "src/livehome/link.ts").toPath(), victim.toPath());
        rejects("LIVE_UI_SYMLINK", () -> ws.read("src/livehome/link.ts"));
        rejects("LIVE_UI_SYMLINK", () -> ws.write("src/livehome/link.ts", utf8("pwned")));
        rejects("LIVE_UI_SYMLINK", () -> ws.delete("src/livehome/link.ts"));
        rejects("LIVE_UI_SYMLINK", ws::snapshot);
        eq("root-only", read(victim), "a file link is never written through");
        Files.delete(new File(root, "src/livehome/link.ts").toPath());
        // A link at a directory.
        Files.createSymbolicLink(new File(root, "src/livehome/sub").toPath(), victimDir.toPath());
        rejects("LIVE_UI_SYMLINK", () -> ws.write("src/livehome/sub/secret.ts", utf8("pwned")));
        rejects("LIVE_UI_SYMLINK", () -> ws.write("src/livehome/sub/new.ts", utf8("pwned")));
        rejects("LIVE_UI_SYMLINK", () -> ws.read("src/livehome/sub/secret.ts"));
        eq("root-only", read(victim), "a directory link is never written through");
        check(!new File(victimDir, "new.ts").exists(), "nothing created behind a directory link");
        Files.delete(new File(root, "src/livehome/sub").toPath());
        // A root directory replaced by a link.
        File liveapps = new File(root, "src/liveapps");
        Files.createSymbolicLink(liveapps.toPath(), victimDir.toPath());
        rejects("LIVE_UI_SYMLINK", () -> ws.write("src/liveapps/secret.ts", utf8("pwned")));
        rejects("LIVE_UI_SYMLINK", ws::snapshot);
        Files.delete(liveapps.toPath());
        // The tree root itself.
        File linkedRoot = new File(Files.createTempDirectory("liveui-root").toFile(), "ws");
        Files.createSymbolicLink(linkedRoot.toPath(), root.toPath());
        rejects("LIVE_UI_SYMLINK", () -> new LiveUiWorkspace(linkedRoot).write("src/livehome/x.ts", utf8("x")));
        eq("root-only", read(victim), "victim intact");
        // Size cap.
        rejects("LIVE_UI_FILE_TOO_LARGE", () -> ws.write("src/livehome/big.ts", new byte[LiveUiWorkspace.MAX_FILE_BYTES + 1]));
        // Non-editable files in the tree are ignored by the snapshot, not refused; excluded folders are not walked.
        Files.write(new File(root, "src/livehome/notes.md").toPath(), utf8("x"));
        Files.write(new File(root, "src/livehome/a.test.ts").toPath(), utf8("x"));
        new File(root, "src/node_modules/x").mkdirs();
        Files.write(new File(root, "src/node_modules/x/index.js").toPath(), utf8("x"));
        Files.createSymbolicLink(new File(root, "src/node_modules/x/link.js").toPath(), victim.toPath());
        eq(Set.of("src/livehome/ok.ts"), ws.snapshot().keySet(), "snapshot lists editable files only");
        // Any folder of src/ is in reach now, and a link anywhere in it is still refused.
        ws.write("src/components/AgentChatScreen.tsx", utf8("export const s = 1;\n"));
        ws.write("src/minusone/deep/a/b/c.ts", utf8("export const c = 1;\n"));
        eq(Set.of("src/livehome/ok.ts", "src/components/AgentChatScreen.tsx", "src/minusone/deep/a/b/c.ts"), ws.snapshot().keySet(), "the whole src/ tree");
        Files.createSymbolicLink(new File(root, "src/theme").toPath(), victimDir.toPath());
        rejects("LIVE_UI_SYMLINK", () -> ws.write("src/theme/secret.ts", utf8("pwned")));
        rejects("LIVE_UI_SYMLINK", ws::snapshot);
        Files.delete(new File(root, "src/theme").toPath());
        File srcDir = new File(root, "src");
        File movedSrc = new File(root, "src-real");
        Files.move(srcDir.toPath(), movedSrc.toPath());
        Files.createSymbolicLink(srcDir.toPath(), victimDir.toPath());
        rejects("LIVE_UI_SYMLINK", () -> ws.write("src/x.ts", utf8("pwned")));
        rejects("LIVE_UI_SYMLINK", ws::snapshot);
        eq("root-only", read(victim), "victim intact after every attempt");
        check(!new File(victimDir, "x.ts").exists(), "nothing created behind a linked src/");
    }

    // ------------------------------------------------------------------------------------------ resolver

    static void resolver() throws Exception {
        Set<String> present = Set.of("src/livehome/a.tsx", "src/livehome/a.android.tsx", "src/livehome/b.ts", "src/livehome/b.tsx",
                "src/i18n/index.ts", "../assistant/design-system/tokens.json", "node_modules/react/index.js", "src/livehome/dir/index.native.ts");
        LiveUiCompiler.Exists exists = present::contains;
        Map<String, String> bare = Map.of("react", "node_modules/react/index.js", "zod", "node_modules/zod/index.js");
        eq("src/livehome/a.android.tsx", LiveUiCompiler.resolve("src/livehome/X.tsx", "./a", bare, exists), "platform file first (Metro)");
        eq("src/livehome/b.ts", LiveUiCompiler.resolve("src/livehome/X.tsx", "./b", bare, exists), ".ts before .tsx (sourceExts order)");
        eq("src/livehome/b.tsx", LiveUiCompiler.resolve("src/livehome/X.tsx", "./b.tsx", bare, exists), "explicit extension");
        eq("src/i18n/index.ts", LiveUiCompiler.resolve("src/livehome/X.tsx", "../i18n", bare, exists), "directory index");
        eq("src/livehome/dir/index.native.ts", LiveUiCompiler.resolve("src/livehome/X.tsx", "./dir/", bare, exists), "trailing slash");
        eq("../assistant/design-system/tokens.json", LiveUiCompiler.resolve("src/livehome/X.tsx", "../../../assistant/design-system/tokens.json", bare, exists),
                "watch-folder key above the app root");
        eq("node_modules/react/index.js", LiveUiCompiler.resolve("src/livehome/X.tsx", "react", bare, exists), "bare via the kit map");
        eq(null, LiveUiCompiler.resolve("src/livehome/X.tsx", "zod", bare, exists), "a mapped package the base lacks");
        eq(null, LiveUiCompiler.resolve("src/livehome/X.tsx", "lodash", bare, exists), "unknown package");
        eq(null, LiveUiCompiler.resolve("src/livehome/X.tsx", "/etc/passwd", bare, exists), "absolute");
        eq(null, LiveUiCompiler.resolve("src/livehome/X.tsx", "./missing", bare, exists), "missing file");
        eq("../x", LiveUiCompiler.normalize("a/../../x"), "normalize keeps a leading ..");
        eq("src/a", LiveUiCompiler.normalize("src/./b/../a/"), "normalize");
    }

    static void moduleSource() throws Exception {
        String compiled = "\"use strict\";\nvar import_react = __toESM(require(\"react\"));\nvar import_a = require('./a');\n"
                + "const s = \"require(\\\"./nope\\\")\"; const t = `require(\"./nope\")`; // require(\"./nope\")\n"
                + "x.require(\"./nope\");\nmodule.exports = {s: import_react.default, again: require(\"react\")};\n";
        Set<String> present = Set.of("src/livehome/a.tsx", "node_modules/react/index.js");
        String source = LiveUiCompiler.moduleSource("src/livehome/X.tsx", compiled, Map.of("react", "node_modules/react/index.js"), present::contains);
        MicroLinker.Source header = MicroLinker.parse(source);
        eq("src/livehome/X.tsx", header.key, "module key");
        eq(List.of("node_modules/react/index.js", "src/livehome/a.tsx"), header.deps, "deps in first-use order, deduplicated");
        eq("require", header.requireName(), "factory names require");
        eq("_$$_DEPS", header.depMapName(), "dependency map parameter");
        check(source.contains("require(_$$_DEPS[0])") && source.contains("require(_$$_DEPS[1])"), "calls rewritten to the dependency map");
        check(source.contains("`require(\"./nope\")`"), "template text untouched");
        check(source.contains("// require(\"./nope\")"), "comment untouched");
        check(source.contains("\"require(\\\"./nope\\\")\""), "string untouched");
        check(source.contains("x.require(\"./nope\")"), "a property call is not a dependency");
        Map<String, Long> ids = new LinkedHashMap<>();
        ids.put("node_modules/react/index.js", 7L);
        ids.put("src/livehome/a.tsx", (1L << 30) + 5);
        ids.put("src/livehome/X.tsx", (1L << 30) + 9);
        MicroLinker.Linked linked = MicroLinker.link(source, new MicroLinker.LinkTable(ids));
        check(linked.definition.startsWith("__d(" + LiveUiCompiler.FACTORY + "{"), "linked into Metro's module shape");
        check(linked.definition.endsWith("}," + ((1L << 30) + 9) + ",[7," + ((1L << 30) + 5) + "]);"), "ids and deps " + linked.definition);
        check(linked.definition.indexOf('\n') < 0, "one line");
        rejects("LIVE_UI_IMPORT_UNRESOLVED", () -> LiveUiCompiler.moduleSource("src/livehome/X.tsx", "require(\"./ghost\");", Map.of(), present::contains));
        // A module that declares Metro's `global` itself gets a factory whose parameter has another name.
        String own = LiveUiCompiler.moduleSource("src/model/genuiCompose.ts", "\"use strict\";\nconst global = globalThis;\nfunction f() { const global = 1; return global; }\n"
                + "module.exports = {g: global, f};\n", Map.of(), present::contains);
        MicroLinker.Source ownHeader = MicroLinker.parse(own);
        check(ownHeader.factory.startsWith("function(_$$_SHADOWED_global,require,") && ownHeader.depMapName().equals("_$$_DEPS"), "global renamed: " + ownHeader.factory);
        check(LiveUiCompiler.moduleSource("src/a.ts", "function f() { const global = 1; return global; }\n", Map.of(), present::contains)
                .contains("// @factory " + LiveUiCompiler.FACTORY + "\n"), "a nested `global` keeps Metro's factory");
        LiveUiHermesHostTest.ir(own, false); // the app's hermesc takes it (it refuses `const global` beside a `global` parameter)
        rejects("HOTPATCH_MODULE_UNBALANCED", () -> LiveUiCompiler.moduleSource("src/livehome/X.tsx", "var a = (1;", Map.of(), present::contains));
    }

    static void errorParsing() {
        String output = "✘ [ERROR] Unexpected end of file before a closing \"View\" tag\n\n    src/livehome/B.tsx:3:0:\n      3 │ \n        │ ^\n"
                + "        ╵ </View>\n\n  The opening \"View\" tag is here:\n\n    src/livehome/B.tsx:2:9:\n      2 │ let q = <View>\n\n"
                + "✘ [ERROR] Expected \";\" but found \"y\"\n\n    src/livehome/A.tsx:1:8:\n      1 │ const x y = 1;\n\nX [ERROR] Could not read from file: z\n";
        List<LiveUiCompiler.Problem> problems = LiveUiCompiler.parseErrors(output);
        eq(3, problems.size(), "three errors, notes skipped");
        eq("src/livehome/B.tsx", problems.get(0).file, "first location wins");
        eq(3, problems.get(0).line, "line");
        eq("src/livehome/A.tsx", problems.get(1).file, "second error file");
        eq(8, problems.get(1).column, "column");
        eq("Expected \";\" but found \"y\"", problems.get(1).message, "message");
        eq(null, problems.get(2).file, "error without a location");
    }

    // ------------------------------------------------------------------------------------------ kit

    static final String BASE = "hp-fixture-base";

    static byte[] zip(Map<String, byte[]> entries) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(e.getKey()));
                zip.write(e.getValue());
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }

    static Map<String, byte[]> kitEntries(String baseBuildId, Map<String, String> sources, byte[] compiler, String pinnedSha) throws Exception {
        JSONArray files = new JSONArray();
        Map<String, byte[]> entries = new LinkedHashMap<>();
        for (Map.Entry<String, String> s : sources.entrySet()) {
            byte[] data = utf8(s.getValue());
            files.put(new JSONObject().put("path", s.getKey()).put("sha256", HotPatchSigner.sha256Hex(data)).put("size", data.length));
        }
        JSONObject manifest = new JSONObject().put("schema", LiveUiKit.SCHEMA).put("baseBuildId", baseBuildId)
                .put("roots", new JSONArray(LiveUiWorkspace.ROOTS))
                .put("esbuild", new JSONObject().put("version", "0.25.10").put("platform", "host").put("sha256", pinnedSha).put("size", compiler.length))
                .put("files", files)
                .put("resolve", new JSONObject().put("react", "node_modules/react/index.js").put("react-native", "node_modules/react-native/index.js")
                        .put("react/jsx-runtime", "node_modules/react/jsx-runtime.js"));
        entries.put(LiveUiKit.MANIFEST, utf8(manifest.toString(2)));
        entries.put(LiveUiKit.ESBUILD, compiler);
        for (Map.Entry<String, String> s : sources.entrySet()) entries.put(s.getKey(), utf8(s.getValue()));
        return entries;
    }

    static File writeZip(Map<String, byte[]> entries) throws Exception {
        File file = File.createTempFile("liveui-kit", ".zip");
        Files.write(file.toPath(), zip(entries));
        return file;
    }

    static void kitInstall() throws Exception {
        byte[] fake = utf8("#!/bin/sh\nexit 1\n");
        String fakeSha = HotPatchSigner.sha256Hex(fake);
        Set<String> pins = Set.of(fakeSha);
        Map<String, String> sources = new TreeMap<>(Map.of("src/livehome/a.tsx", "export const a = 1;\n", "src/liveshell/b.ts", "export const b = 2;\n"));
        File kits = Files.createTempDirectory("liveui-kits").toFile();
        LiveUiKit kit = LiveUiKit.install(writeZip(kitEntries(BASE, sources, fake, fakeSha)), kits, pins);
        eq(BASE, kit.baseBuildId, "installed");
        eq(2, kit.files.size(), "files");
        eq("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(kit.esbuild().toPath())), "esbuild 0700, root only");
        eq("export const a = 1;\n", new String(kit.baselineFiles().get("src/livehome/a.tsx"), StandardCharsets.UTF_8), "baseline");
        eq("node_modules/react/jsx-runtime.js", kit.resolve.get("react/jsx-runtime"), "resolve map");
        // Every tampering is refused, and the installed kit stays as it was.
        Map<String, byte[]> e;
        e = kitEntries(BASE, sources, fake, fakeSha); e.put("src/livehome/a.tsx", utf8("export const a = 666;\n"));
        Map<String, byte[]> tampered = e;
        rejects("LIVE_UI_KIT_INVALID", () -> LiveUiKit.install(writeZip(tampered), kits, pins));
        e = kitEntries(BASE, sources, fake, fakeSha); e.put("src/livehome/extra.ts", utf8("x"));
        Map<String, byte[]> unlisted = e;
        rejects("LIVE_UI_KIT_INVALID", () -> LiveUiKit.install(writeZip(unlisted), kits, pins));
        e = kitEntries(BASE, sources, fake, fakeSha); e.remove("src/liveshell/b.ts");
        Map<String, byte[]> missing = e;
        rejects("LIVE_UI_KIT_INVALID", () -> LiveUiKit.install(writeZip(missing), kits, pins));
        e = kitEntries(BASE, sources, fake, fakeSha); e.put("../../evil.ts", utf8("x"));
        Map<String, byte[]> slip = e;
        rejects("LIVE_UI_PATH_INVALID", () -> LiveUiKit.install(writeZip(slip), kits, pins));
        e = kitEntries(BASE, sources, fake, fakeSha); e.put("modules/taku-agent/index.ts", utf8("x"));
        Map<String, byte[]> outside = e;
        rejects("LIVE_UI_PATH_OUTSIDE", () -> LiveUiKit.install(writeZip(outside), kits, pins));
        e = kitEntries(BASE, sources, fake, fakeSha); e.put("src/hooks/__tests__/x.ts", utf8("x"));
        Map<String, byte[]> test = e;
        rejects("LIVE_UI_PATH_EXCLUDED", () -> LiveUiKit.install(writeZip(test), kits, pins));
        // A kit built for the three live folders only (before the whole of src/) is refused with what to do.
        e = kitEntries(BASE, sources, fake, fakeSha); e.put(LiveUiKit.MANIFEST, utf8(new JSONObject(new String(e.get(LiveUiKit.MANIFEST), StandardCharsets.UTF_8))
                .put("roots", new JSONArray(List.of("src/livehome/", "src/liveapps/", "src/liveshell/"))).toString()));
        Map<String, byte[]> legacy = e;
        try { LiveUiKit.install(writeZip(legacy), kits, pins); throw new AssertionError("legacy kit installed"); }
        catch (HotPatchRejected r) { eq("LIVE_UI_KIT_INVALID", r.code, "legacy roots"); check(r.getMessage().contains("deploy again"), "says to deploy again: " + r.getMessage()); checks++; }
        byte[] other = utf8("#!/bin/sh\necho owned\n");
        rejects("LIVE_UI_ESBUILD_UNPINNED", () -> LiveUiKit.install(writeZip(kitEntries(BASE, sources, other, HotPatchSigner.sha256Hex(other))), kits, pins));
        rejects("LIVE_UI_ESBUILD_UNPINNED", () -> LiveUiKit.install(writeZip(kitEntries(BASE, sources, other, fakeSha)), kits, pins));
        rejects("LIVE_UI_ESBUILD_UNPINNED", () -> LiveUiKit.install(writeZip(kitEntries(BASE, sources, fake, fakeSha)), kits, LiveUiCompiler.defaultPins()));
        e = kitEntries(BASE, sources, fake, fakeSha); e.put(LiveUiKit.MANIFEST, utf8(new JSONObject(new String(e.get(LiveUiKit.MANIFEST), StandardCharsets.UTF_8))
                .put("schema", "haipro.liveui-kit/0").toString()));
        Map<String, byte[]> schema = e;
        rejects("LIVE_UI_KIT_INVALID", () -> LiveUiKit.install(writeZip(schema), kits, pins));
        eq("export const a = 1;\n", new String(LiveUiKit.open(new File(kits, BASE), pins).baselineFiles().get("src/livehome/a.tsx"), StandardCharsets.UTF_8),
                "refused installs leave the kit alone");
        // The binary is checked again when a broker opens the kit.
        Files.write(new File(kits, BASE + "/bin/esbuild").toPath(), other);
        rejects("LIVE_UI_ESBUILD_UNPINNED", () -> LiveUiKit.open(new File(kits, BASE), pins));
        check(LiveUiCompiler.defaultPins().equals(Set.of(LiveUiCompiler.ESBUILD_SHA256)), "the phone runs only the pinned android-arm64 esbuild");
    }

    // ------------------------------------------------------------------------------------------ seam

    static void familySeam() throws Exception {
        eq("LiveUiActions", LiveOsFamilies.FAMILIES.get("liveui/"), "family class");
        for (String a : List.of("liveui/status", "liveui/kit/install", "liveui/list", "liveui/read", "liveui/write", "liveui/apply", "liveui/revert",
                "liveui/history", "liveui/undo", "liveui/checkout", "liveui/tag", "liveui/export",
                "liveui/search", "liveui/slice", "liveui/edit")) {
            check(LiveOsFamilies.owns(a), "owned: " + a);
            eq("liveui/", LiveOsFamilies.prefixOf(a), "prefix of " + a);
        }
        check(!LiveOsFamilies.owns("liveui/exec") && !LiveOsFamilies.owns("liveui/") && !LiveOsFamilies.owns("live_ui/apply"), "nothing else routes here");
        File evolve = Files.createTempDirectory("liveui-seam").toFile();
        String before = System.getProperty("haipro.evolve.root");
        System.setProperty("haipro.evolve.root", evolve.getPath());
        System.setProperty("haipro.hotpatch.appData", new File(evolve, "no-app").getPath());
        System.setProperty("haipro.hotpatch.trustFile", new File(evolve, "trust.json").getPath());
        try {
            LiveOsFamilies.resetForTest();
            LiveOsFamilies.install(evolve);
            check(LiveOsFamilies.installed().contains("liveui/"), "loaded by name at install");
            JSONObject status = LiveOsFamilies.dispatch("liveui/status", new JSONObject(), "conv-1");
            check(!status.getBoolean("ready"), "not ready without kits");
            check(status.getJSONArray("problems").toString().contains("LIVE_UI_NO_KIT"), "says what is missing " + status);
            check(status.getJSONObject("hotpatch").has("enabled"), "reads the resident hot patcher through the seam");
            rejects("LIVE_UI_NO_KIT", () -> LiveOsFamilies.dispatch("liveui/apply", new JSONObject(), "conv-1"));
            rejects("LIVE_UI_PATH_INVALID", () -> LiveOsFamilies.dispatch("liveui/write", new JSONObject().put("path", "../../x.ts").put("content", "x"), "conv-1"));
            try { LiveOsFamilies.dispatch("liveui/exec", new JSONObject(), "c"); throw new AssertionError("unknown action routed"); }
            catch (IllegalArgumentException expected) { eq("HAIPRO_ACTION_INVALID", expected.getMessage(), "unknown liveui action"); checks++; }
            check(new File(evolve, "liveui").getPath().equals(LiveUiActions.defaultConfig().root.getPath()), "lives under the evolve root");
        } finally {
            LiveOsFamilies.resetForTest();
            if (before == null) System.clearProperty("haipro.evolve.root"); else System.setProperty("haipro.evolve.root", before);
            System.clearProperty("haipro.hotpatch.appData");
            System.clearProperty("haipro.hotpatch.trustFile");
        }
    }

    // ------------------------------------------------------------------------------------------ end to end

    static final String THEME = "export const tone = {plate: '#1B1B1B', ink: '#FFFFFF'} as const;\nexport type Tone = typeof tone;\n";
    static final String CARD = "import {View, Text} from 'react-native';\nimport type {Tone} from './theme';\nimport {tone} from './theme';\n\n"
            + "export function Card({title}: {title: string}) {\n  const t: Tone = tone;\n"
            + "  return <View style={{backgroundColor: t.plate}}><Text style={{color: t.ink}}>{title}</Text></View>;\n}\n\nexport default Card;\n";
    static final String FEED = "import React from 'react';\nimport {View} from 'react-native';\n\n"
            + "export function Feed({children}: {children?: React.ReactNode}) {\n  return <View style={{backgroundColor: '#1B1B1B'}}>{children}</View>;\n}\n";
    static final String NODEPS = "export const x = 1;\n";
    static final String PANEL = "import React from 'react';\nimport Card from '../livehome/Card';\nimport {Feed} from '../minusone/Feed';\n\n"
            + "export const Panel = () => React.createElement(Feed, null, <Card title=\"控制中心\" />);\n";

    /** The fixture evolve kit with react/jsx-runtime added to its link table (the real base has it). */
    static File evolveKitZip() throws Exception {
        File dir = HotPatchHostTest.fx("kit");
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("kit.json", Files.readAllBytes(new File(dir, "kit.json").toPath()));
        JSONObject table = new JSONObject(read(new File(dir, "linktable.json")));
        table.getJSONObject("ids").put("node_modules/react/jsx-runtime.js", 1015469986L);
        // The baseline files are modules of the base (build-liveui-kit.cjs refuses a kit where they are not).
        table.getJSONObject("ids").put("src/livehome/theme.ts", (1L << 30) + 101).put("src/livehome/Card.tsx", (1L << 30) + 102)
                .put("src/liveshell/Panel.tsx", (1L << 30) + 103).put("src/livehome/subpages/registry.ts", (1L << 30) + 104)
                .put("src/livehome/subpages/subpageModel.ts", (1L << 30) + 105);
        entries.put("linktable.json", utf8(table.toString()));
        File[] modules = new File(dir, "modules").listFiles();
        java.util.Arrays.sort(modules);
        for (File m : modules) entries.put("modules/" + m.getName(), Files.readAllBytes(m.toPath()));
        return writeZip(entries);
    }

    static final class Rig {
        final File root;
        final File app;
        final File trust;
        final OnDeviceHotPatchService service;
        final HotPatchHostTest.FakeTakuAgent taku;
        final LiveUiActions liveui;
        /** When set, the hot patcher answers {@code rejected} without shipping (the app refused to stage). */
        volatile boolean rejectApply;
        Action beforeShip;

        Rig() throws Exception { this(LiveUiHistory.DEFAULT_MAX_UNTAGGED); }

        Rig(int maxUntaggedVersions) throws Exception {
            root = Files.createTempDirectory("liveui-e2e").toFile();
            app = HotPatchHostTest.fakeApp();
            trust = new File(root, "system_ext/etc/haipro/hot-bundle-trust.json");
            trust.getParentFile().mkdirs();
            Files.write(trust.toPath(), utf8("{\"schema\":\"haipro.hot-bundle-trust/1\",\"keys\":[{\"keyId\":\"ed25519:def08a7025735c49\","
                    + "\"spki\":\"MCowBQYDK2VwAyEAkdurnVE0demOF6Shlz0WiaiIu5+Ix/EoYEriy75QXJo=\",\"note\":\"demo\"}]}"));
            OnDeviceHotPatchService.Config config = new OnDeviceHotPatchService.Config();
            config.evolveRoot = new File(root, "evolve");
            config.appData = app;
            config.trustFile = trust;
            config.fs = new HotPatchHostTest.RecordingFs();
            config.epochSeconds = () -> 1796840000L;
            service = new OnDeviceHotPatchService(config);
            taku = new HotPatchHostTest.FakeTakuAgent(app, trust);
            taku.floor = 9; // an app that already took builds up to rollback index 9
            taku.writeState("COMMITTED");
            taku.start();
            LiveUiActions.Config lc = new LiveUiActions.Config();
            lc.root = new File(config.evolveRoot, "liveui");
            lc.esbuildPins = Set.of(esbuildSha);
            lc.maxUntaggedVersions = maxUntaggedVersions;
            long[] now = {1_796_840_000_000L};
            lc.clock = () -> now[0] += 60_000;
            lc.hotPatch = new LiveUiActions.HotPatch() {
                public JSONObject status(String caller) throws Exception { return service.status(); }
                public JSONObject moduleGet(String key, String caller) throws Exception { return service.moduleGet(new JSONObject().put("key", key)); }
                public JSONObject apply(JSONObject spec, String caller) throws Exception {
                    if (rejectApply) return new JSONObject().put("outcome", "rejected").put("code", "TEST_REJECTED");
                    if (beforeShip != null) beforeShip.run();
                    return service.apply(spec.optJSONArray("modules"), spec.optJSONArray("remove"), spec.optString("note"), spec.optLong("waitMs", -1),
                            caller == null ? null : "agent:" + caller, spec);
                }
                public JSONObject applyAuthor(JSONObject spec, String caller, HotInboxDelivery.AuthorFence fence) throws Exception {
                    if (beforeShip != null) beforeShip.run();
                    return service.applyAuthor(spec, caller, fence);
                }
            };
            liveui = new LiveUiActions(lc);
        }

        JSONObject call(String action, JSONObject spec) throws Exception { return liveui.control(action, spec, "conv-e2e"); }

        JSONObject write(String path, String content) throws Exception {
            return call("liveui/write", new JSONObject().put("path", path).put("content", content));
        }

        JSONObject apply() throws Exception { return call("liveui/apply", new JSONObject().put("waitMs", 5000)); }

        List<String> overlayKeys() throws Exception {
            List<String> keys = new ArrayList<>();
            JSONArray a = service.status().getJSONObject("overlay").getJSONArray("keys");
            for (int n = 0; n < a.length(); n++) keys.add(a.getString(n));
            return keys;
        }

        /** The highest rollback index the app holds: its floor and both slots. */
        long appMaxIndex() throws Exception {
            JSONObject state = new JSONObject(read(new File(app, "files/hot_slots/active_slot.json")));
            long max = state.getLong("rollbackFloor");
            JSONObject slots = state.getJSONObject("slots");
            for (java.util.Iterator<String> it = slots.keys(); it.hasNext(); ) max = Math.max(max, slots.getJSONObject(it.next()).optLong("rollbackIndex"));
            return max;
        }

        void close() { taku.running.set(false); }
    }

    /** An edit made between two calls must never ride along with a checked build. */
    static void checkedApply() throws Exception {
        Rig rig = new Rig();
        try {
            LiveUiHistoryHostTest.deploy(rig, esbuild, esbuildSha);
            String theme = "src/livehome/theme.ts", panel = "src/liveshell/Panel.tsx";
            String key = "expectedPlanDigest";
            JSONObject dry = new JSONObject().put("dryRun", true);
            eq("haipro.liveui-plan/1", rig.call("liveui/status", new JSONObject()).getString("applyPlanSchema"), "guard discovery");
            JSONObject clean = rig.call("liveui/apply", dry);
            eq("noop", clean.getString("outcome"), "explicit clean preview");
            JSONObject cleanGuard = new JSONObject().put(key, clean.getString("planDigest"));
            eq("noop", rig.call("liveui/apply", cleanGuard).getString("outcome"), "guarded clean apply");
            rig.write(theme, LiveUiHistoryHostTest.ORANGE);
            long unsubmitted = rig.appMaxIndex();
            for (String flag : List.of("dryRun", "force")) {
                for (Object bad : List.of(1, 0, JSONObject.NULL, "true", "false", new JSONArray(), new JSONObject())) {
                    rejects("LIVE_UI_ARG_INVALID", () -> rig.call("liveui/apply", new JSONObject().put(flag, bad)));
                }
            }
            for (String typo : List.of("dry_run", "dryrun", "expectedPlanDigst", "planDigest", "Force")) {
                rejects("LIVE_UI_ARG_INVALID", () -> rig.call("liveui/apply", new JSONObject().put(typo, true)));
            }
            eq(unsubmitted, rig.appMaxIndex(), "a malformed apply must not ship");
            eq("factory", LiveUiHistoryHostTest.history(rig).getString("head"), "ignored preview flags must not move history");
            eq(List.of(), rig.overlayKeys(), "invalid arguments leave the active overlay unchanged");
            eq(LiveUiHistoryHostTest.ORANGE, LiveUiHistoryHostTest.content(rig, theme), "the draft is preserved");
            rejects("LIVE_UI_PLAN_STALE", () -> rig.call("liveui/apply", cleanGuard));
            JSONObject preview = rig.call("liveui/apply", dry);
            String digest = preview.getString("planDigest");
            check(digest.matches("[0-9a-f]{64}"), "opaque SHA-256");
            eq(digest, rig.call("liveui/apply", dry).getString("planDigest"), "same state, same preview");
            JSONObject guarded = new JSONObject().put(key, digest);
            for (Object invalid : List.of(JSONObject.NULL, true, 42, "", "b".repeat(63), "A".repeat(64))) {
                rejects("LIVE_UI_ARG_INVALID", () -> rig.call("liveui/apply", new JSONObject().put(key, invalid)));
            }
            rejects("LIVE_UI_ARG_INVALID", () -> rig.call("liveui/apply", new JSONObject().put(key, digest).put("dryRun", true)));
            rejects("LIVE_UI_PLAN_STALE", () -> rig.call("liveui/apply", new JSONObject().put(key, digest).put("force", true)));
            rejects("LIVE_UI_PLAN_STALE", () -> rig.liveui.control("liveui/apply", guarded, "other"));
            rig.liveui.control("liveui/write", new JSONObject().put("path", panel).put("content", PANEL + "// second writer\n"), "other");
            long before = rig.appMaxIndex();
            rejects("LIVE_UI_PLAN_STALE", () -> rig.call("liveui/apply", guarded));
            eq(List.of(theme, panel), toList(rig.call("liveui/apply", dry).getJSONArray("plannedModules")), "preview exposes pre-existing drafts");
            eq(PANEL + "// second writer\n", LiveUiHistoryHostTest.content(rig, panel), "unrelated draft retained");
            rig.write(panel, PANEL);
            rig.write(theme, LiveUiHistoryHostTest.GOLD);
            rejects("LIVE_UI_PLAN_STALE", () -> rig.call("liveui/apply", guarded));
            rig.write(theme, LiveUiHistoryHostTest.ORANGE);
            String added = "src/model/Extra.ts";
            rig.write(added, "export const n = 1;\n");
            rejects("LIVE_UI_PLAN_STALE", () -> rig.call("liveui/apply", guarded));
            JSONObject withNew = new JSONObject().put(key, rig.call("liveui/apply", dry).getString("planDigest"));
            rig.call("liveui/write", new JSONObject().put("path", added).put("delete", true));
            rejects("LIVE_UI_PLAN_STALE", () -> rig.call("liveui/apply", withNew));
            rig.write(panel, "export const broken = ;");
            rejects("LIVE_UI_PLAN_STALE", () -> rig.call("liveui/apply", guarded));
            JSONObject failed = rig.call("liveui/apply", dry);
            check(failed.getString("outcome").equals("compile_failed") && !failed.has("planDigest"), "failed compile gives no digest");
            rig.write(panel, PANEL);
            eq(before, rig.appMaxIndex(), "no shipping on a changed workspace");
            eq("factory", LiveUiHistoryHostTest.history(rig).getString("head"), "no history move on rejection");
            eq("committed", rig.call("liveui/apply", guarded.put("summary", "Reviewed theme")).getString("outcome"), "exact planned snapshot");
            rejects("LIVE_UI_PLAN_STALE", () -> rig.call("liveui/apply", guarded));
            JSONObject live = rig.call("liveui/apply", dry);
            eq(List.of(theme), toList(live.getJSONArray("modules")), "dry run checks every changed file");
            eq(List.of(), toList(live.getJSONArray("plannedModules")), "already applied modules will not be resent");
            eq("noop", rig.call("liveui/apply", new JSONObject().put(key, live.getString("planDigest"))).getString("outcome"), "guarded incremental no-op");

            rig.write(theme, THEME);
            JSONObject remove = rig.call("liveui/apply", dry);
            eq(List.of(theme), toList(remove.getJSONArray("removed")), "removal is previewed");
            eq("committed", rig.call("liveui/apply", new JSONObject().put(key, remove.getString("planDigest"))).getString("outcome"), "removal-only plan");
            rig.write(theme, LiveUiHistoryHostTest.GOLD);
            JSONObject oldSlot = new JSONObject().put(key, rig.call("liveui/apply", dry).getString("planDigest"));
            eq("committed", rig.service.reset(5000, null).getString("outcome"), "foreign slot change");
            rejects("LIVE_UI_PLAN_STALE", () -> rig.call("liveui/apply", oldSlot));
            JSONObject newSlot = new JSONObject().put(key, rig.call("liveui/apply", dry).getString("planDigest"));
            rig.beforeShip = () -> rig.service.reset(5000, null);
            rejects("HOTPATCH_REV_CONFLICT", () -> rig.call("liveui/apply", newSlot));
            eq(List.of(), rig.overlayKeys(), "hot patcher refused the racing candidate");
            check(new File(rig.root, "evolve/liveui").list((dir, name) -> name.startsWith(".checked-")).length == 0, "snapshot scratch released");
        } finally {
            rig.close();
        }
    }

    static void checkedImportResolution() throws Exception {
        Rig rig = new Rig();
        try {
            LiveUiHistoryHostTest.deploy(rig, esbuild, esbuildSha);
            String card = "src/livehome/Card.tsx", platform = "src/livehome/theme.android.ts";
            rig.write(card, CARD + "// edited card\n");
            eq("committed", rig.apply().getString("outcome"), "original importer shipped");
            JSONObject dry = new JSONObject().put("dryRun", true);
            rig.write(platform, LiveUiHistoryHostTest.GOLD);
            JSONObject p = rig.call("liveui/apply", dry);
            eq(List.of(card, platform), toList(p.getJSONArray("plannedModules")), "new platform file redirects an unchanged importer");
            JSONObject first = rig.call("liveui/apply", new JSONObject().put("expectedPlanDigest", p.getString("planDigest")));
            eq(toList(p.getJSONArray("plannedModules")), toList(first.getJSONArray("modules")), "planned modules match delivery");
            check(rig.service.moduleGet(new JSONObject().put("key", card)).getString("source").contains(platform), "platform import is effective");
            rig.call("liveui/write", new JSONObject().put("path", platform).put("delete", true));
            JSONObject back = rig.call("liveui/apply", dry);
            eq(List.of(card), toList(back.getJSONArray("plannedModules")), "fallback importer relinked");
            eq(List.of(platform), toList(back.getJSONArray("removed")), "platform module leaves overlay");
            eq("committed", rig.call("liveui/apply", new JSONObject().put("expectedPlanDigest", back.getString("planDigest"))).getString("outcome"), "fallback ships together");
            check(rig.service.moduleGet(new JSONObject().put("key", card)).getString("source").contains("src/livehome/theme.ts"), "base import restored");
            JSONObject old = rig.call("liveui/apply", dry);
            String foreign = "// @module " + card + "\n// @factory function(g,r,i,a,m,e,_d)\ne.x=42\n";
            eq("committed", rig.service.apply(HotPatchHostTest.modules(foreign), null, "foreign writer", 5000, null).getString("outcome"), "foreign owner");
            long afterForeign = rig.appMaxIndex();
            rejects("LIVE_UI_OVERLAY_CONFLICT", () -> rig.call("liveui/apply", new JSONObject().put("expectedPlanDigest", old.getString("planDigest"))));
            rejects("LIVE_UI_OVERLAY_CONFLICT", () -> rig.call("liveui/apply", new JSONObject().put("dryRun", true).put("force", true)));
            eq(afterForeign, rig.appMaxIndex(), "a forced preview cannot claim another lane's module");
            eq(foreign, rig.service.moduleGet(new JSONObject().put("key", card)).getString("source"), "foreign edit retained");
        } finally {
            rig.close();
        }
    }

    static void endToEnd() throws Exception {
        Rig rig = new Rig();
        try {
            JSONObject s0 = rig.call("liveui/status", new JSONObject());
            check(!s0.getBoolean("ready"), "not ready before setup");
            rejects("LIVE_UI_NO_KIT", rig::apply);

            // Deploy: device key + trust, evolve kit, live-UI kit (what `haipro live liveui deploy` does).
            JSONObject enabled = rig.service.enable();
            File keys = new File(rig.root, "evolve/keys");
            File[] keyFiles = keys.listFiles();
            check(keyFiles != null && keyFiles.length > 0, "device key created on the phone");
            for (File k : keyFiles) {
                if (k.getName().contains("private") || k.getName().endsWith(".pem") || k.getName().contains("signing")) {
                    eq("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(k.toPath())), "private key 0600: " + k.getName());
                }
            }
            JSONObject trusted = new JSONObject(read(rig.trust));
            eq(2, trusted.getJSONArray("keys").length(), "the existing trusted key is kept, the device key added");
            eq("demo", trusted.getJSONArray("keys").getJSONObject(0).getString("note"), "existing entry untouched");
            eq(enabled.getString("keyId"), trusted.getJSONArray("keys").getJSONObject(1).getString("keyId"), "device key trusted");
            rig.service.installKit(evolveKitZip().getPath());
            Map<String, String> sources = new TreeMap<>();
            sources.put("src/livehome/theme.ts", THEME);
            sources.put("src/livehome/Card.tsx", CARD);
            sources.put("src/liveshell/Panel.tsx", PANEL);
            sources.put("src/minusone/Feed.tsx", FEED);
            sources.put("src/nodeps.ts", NODEPS);
            byte[] compiler = Files.readAllBytes(esbuild.toPath());
            JSONObject installed = rig.call("liveui/kit/install", new JSONObject().put("path", writeZip(kitEntries(BASE, sources, compiler, esbuildSha)).getPath()));
            check(installed.getBoolean("workspaceReset"), "workspace created from the baseline");
            JSONObject s1 = rig.call("liveui/status", new JSONObject());
            check(s1.getBoolean("ready"), "ready after deploy " + s1);
            check(s1.getJSONObject("workspace").getBoolean("clean"), "clean workspace");
            eq(5, rig.call("liveui/list", new JSONObject()).getJSONArray("files").length(), "five editable files (the whole src/ of the fixture base)");
            eq(1, rig.call("liveui/list", new JSONObject().put("prefix", "src/liveshell")).getJSONArray("files").length(), "prefix filter");
            eq(CARD, rig.call("liveui/read", new JSONObject().put("path", "src/livehome/Card.tsx")).getString("content"), "read");
            eq("noop", rig.apply().getString("outcome"), "nothing to apply on a clean workspace");

            // 1. Edit one file → compiled, linked, signed, delivered, COMMITTED.
            JSONObject w = rig.write("src/livehome/theme.ts", THEME.replace("#1B1B1B", "#FF5A1F"));
            eq("modified", w.getString("state"), "write state");
            JSONObject check1 = rig.call("liveui/apply", new JSONObject().put("dryRun", true));
            eq("checked", check1.getString("outcome"), "dry run compiles and ships nothing " + check1);
            eq(9L, rig.appMaxIndex(), "dry run delivered nothing");
            long floorBefore = rig.appMaxIndex();
            JSONObject a1 = rig.apply();
            eq("committed", a1.getString("outcome"), "apply 1 " + a1);
            eq(List.of("src/livehome/theme.ts"), toList(a1.getJSONArray("modules")), "only the changed file was compiled");
            check(a1.getLong("rollbackIndex") > floorBefore, "rollback index " + a1.getLong("rollbackIndex") + " above the app's floor and slots " + floorBefore);
            check(a1.has("firstFrameMs") && a1.has("commitMs") && a1.getDouble("compileMs") >= 0, "timings " + a1);
            check(!a1.getBoolean("rolledBack"), "not rolled back");
            check(a1.getDouble("compileMs") < 500, "on-device compile under 500 ms (host: " + a1.getDouble("compileMs") + " ms)");
            TIMINGS.add("apply 1: compile " + a1.getDouble("compileMs") + " ms (esbuild " + a1.getDouble("esbuildMs") + "), link "
                    + a1.getLong("linkMicros") + " µs, sign " + a1.getLong("signMicros") + " µs, commit " + a1.getDouble("commitMs") + " ms, total " + a1.getDouble("totalMs") + " ms");
            eq(List.of("src/livehome/theme.ts"), rig.overlayKeys(), "overlay holds the compiled module");
            String linkedSource = rig.service.moduleGet(new JSONObject().put("key", "src/livehome/theme.ts")).getString("source");
            check(linkedSource.contains("#FF5A1F") && linkedSource.startsWith("// @module src/livehome/theme.ts\n// @factory " + LiveUiCompiler.FACTORY),
                    "the overlay holds esbuild's output in the module format");
            check(!linkedSource.contains("as const") && !linkedSource.contains("export type"), "types stripped");
            long ri1 = a1.getLong("rollbackIndex");
            eq("noop", rig.apply().getString("outcome"), "apply again without a change ships nothing");

            // 2. A syntax error ships nothing.
            rig.write("src/livehome/Card.tsx", CARD.replace("const t: Tone = tone;", "const t: Tone = = tone;"));
            JSONObject bad = rig.apply();
            eq("compile_failed", bad.getString("outcome"), "syntax error " + bad);
            JSONObject err = bad.getJSONArray("errors").getJSONObject(0);
            eq("src/livehome/Card.tsx", err.getString("file"), "error names the file");
            eq(6, err.getInt("line"), "and the line");
            eq("LIVE_UI_SYNTAX_ERROR", err.getString("code"), "code");
            eq(ri1, rig.service.status().getLong("rollbackIndex"), "nothing signed");
            // 3. An import of something the base does not have ships nothing.
            rig.write("src/livehome/Card.tsx", CARD.replace("import type {Tone}", "import {format} from 'date-fns';\nimport type {Tone}")
                    .replace("{title}</Text>", "{format(title)}</Text>"));
            JSONObject unresolved = rig.apply();
            eq("compile_failed", unresolved.getString("outcome"), "unresolved import " + unresolved);
            eq("LIVE_UI_IMPORT_UNRESOLVED", unresolved.getJSONArray("errors").getJSONObject(0).getString("code"), "unresolved code");

            // 4. A new module next to an edited one: both go in one build.
            rig.write("src/livehome/Badge.tsx", "import {Text} from 'react-native';\nexport const Badge = ({n}: {n: number}) => <Text>{n > 99 ? '99+' : String(n)}</Text>;\n");
            rig.write("src/livehome/Card.tsx", CARD.replace("{title}</Text>", "{title}</Text><Badge n={3} />").replace("import {tone} from './theme';",
                    "import {tone} from './theme';\nimport {Badge} from './Badge';"));
            JSONObject a2 = rig.apply();
            eq("committed", a2.getString("outcome"), "apply 2 " + a2);
            eq(List.of("src/livehome/Badge.tsx", "src/livehome/Card.tsx"), toList(a2.getJSONArray("modules")), "theme.ts is already applied: not compiled again");
            check(a2.getLong("rollbackIndex") > ri1, "rollback index grows");
            eq(List.of("src/livehome/Badge.tsx", "src/livehome/Card.tsx", "src/livehome/theme.ts"), sorted(rig.overlayKeys()), "cumulative overlay");
            eq("new", rig.call("liveui/read", new JSONObject().put("path", "src/livehome/Badge.tsx")).getString("state"), "new file state");

            // 5. A build that crashes at start: the app rolls back by itself; the overlay stays what was committed.
            rig.write("src/liveshell/Panel.tsx", PANEL.replace("控制中心", "POISON"));
            JSONObject a3 = rig.apply();
            eq("rolled_back", a3.getString("outcome"), "watchdog rollback " + a3);
            check(a3.getBoolean("rolledBack") && a3.getString("hint").contains("revert"), "says it rolled back and what to do");
            eq(3, rig.overlayKeys().size(), "rolled-back module not kept");
            eq("modified", rig.call("liveui/read", new JSONObject().put("path", "src/liveshell/Panel.tsx")).getString("state"), "the edit stays to be fixed");
            rejects("HOTPATCH_QUARANTINED", rig::apply);

            // 6. Revert one file: it leaves the overlay; the others are not recompiled.
            JSONObject r1 = rig.call("liveui/revert", new JSONObject().put("paths", new JSONArray(List.of("src/liveshell/Panel.tsx", "src/livehome/theme.ts"))));
            eq("committed", r1.getString("outcome"), "revert two files " + r1);
            eq(List.of(), toList(r1.getJSONArray("modules")), "nothing recompiled");
            eq(List.of("src/livehome/theme.ts"), toList(r1.getJSONArray("removed")), "theme.ts leaves the overlay");
            eq(List.of("src/livehome/Badge.tsx", "src/livehome/Card.tsx"), sorted(rig.overlayKeys()), "overlay after a partial revert");

            // 7. Revert all: workspace back to the baseline, app back to its base build in place.
            JSONObject r2 = rig.call("liveui/revert", new JSONObject());
            eq("committed", r2.getString("outcome"), "revert all " + r2);
            check(toList(r2.getJSONArray("reverted")).containsAll(List.of("src/livehome/Card.tsx", "src/livehome/Badge.tsx")), "reverted list");
            eq(List.of(), rig.overlayKeys(), "overlay empty");
            check(rig.call("liveui/status", new JSONObject()).getJSONObject("workspace").getBoolean("clean"), "workspace clean");
            check(!new File(rig.root, "evolve/liveui/workspace/src/livehome/Badge.tsx").exists(), "new file gone");
            eq("apply-to-base", rig.service.status().getJSONObject("last").getString("kind"), "the app went back to its base build");
            eq("noop", rig.call("liveui/revert", new JSONObject()).getString("outcome"), "revert when clean is a no-op");

            // 8. Guard rails through the action API.
            rejects("LIVE_UI_PATH_INVALID", () -> rig.write("src/livehome/../../../../system_ext/etc/haipro/hot-bundle-trust.json", "{}"));
            rejects("LIVE_UI_PATH_INVALID", () -> rig.write("/data/haipro/evolve/keys/x.ts", "x"));
            rejects("LIVE_UI_PATH_OUTSIDE", () -> rig.write("modules/taku-agent/index.ts", "x"));
            rejects("LIVE_UI_PATH_EXCLUDED", () -> rig.write("src/livehome/Card.test.tsx", "x"));
            rejects("LIVE_UI_BASELINE_FILE", () -> rig.call("liveui/write", new JSONObject().put("path", "src/livehome/Card.tsx").put("delete", true)));
            rejects("LIVE_UI_WRITE_CONFLICT", () -> rig.call("liveui/write", new JSONObject().put("path", "src/livehome/Card.tsx").put("content", "x").put("expectSha256", "0".repeat(64))));
            rejects("LIVE_UI_ARG_INVALID", () -> rig.call("liveui/write", new JSONObject().put("path", "src/livehome/Card.tsx")));
            File planted = new File(rig.root, "evolve/liveui/workspace/src/livehome/planted.ts");
            Files.createSymbolicLink(planted.toPath(), rig.trust.toPath());
            rejects("LIVE_UI_SYMLINK", rig::apply);
            rejects("LIVE_UI_SYMLINK", () -> rig.call("liveui/read", new JSONObject().put("path", "src/livehome/planted.ts")));
            Files.delete(planted.toPath());
            check(new JSONObject(read(rig.trust)).getJSONArray("keys").length() == 2, "trust file untouched by any of it");

            // 9. Kits for two different bases never mix.
            Map<String, String> otherBase = new TreeMap<>(Map.of("src/livehome/theme.ts", THEME));
            rig.call("liveui/kit/install", new JSONObject().put("path", writeZip(kitEntries("hp-other-base", otherBase, compiler, esbuildSha)).getPath()));
            rejects("LIVE_UI_KIT_BASE_MISMATCH", rig::apply);
            check(!rig.call("liveui/status", new JSONObject()).getBoolean("ready"), "status reports the mismatch");
            // A busy hot patcher is never mistaken for a disabled one.
            LiveUiActions.Config busy = rigConfig(rig);
            busy.hotPatch = new LiveUiActions.HotPatch() {
                public JSONObject status(String caller) { return new JSONObject().put("busy", true); }
                public JSONObject moduleGet(String key, String caller) { throw new AssertionError("not used"); }
                public JSONObject apply(JSONObject spec, String caller) { throw new AssertionError("not used"); }
            };
            rejects("LIVE_UI_BUSY", () -> new LiveUiActions(busy).control("liveui/apply", new JSONObject(), null));
            // A broker restart keeps the kit and the applied state.
            JSONObject reopened = new LiveUiActions(rigConfig(rig)).control("liveui/status", new JSONObject(), null);
            eq("hp-other-base", reopened.getJSONObject("kit").getString("baseBuildId"), "kit survives a restart");
        } finally {
            rig.close();
        }
    }

    // ------------------------------------------------------------------------------------------ live subpages

    /** The factory registry (src/livehome/subpages/registry.ts) and the model it names, as the base ships them. */
    static final String SUBPAGE_MODEL = "import type {ComponentType} from 'react';\n"
            + "export interface LiveSubpage {id: string; title: string; placement: 'before' | 'after'; component: ComponentType<{active: boolean}>}\n"
            + "export const SUBPAGE_ID = /^[a-z][a-z0-9-]{0,39}$/;\n";
    static final String REGISTRY = "import type {LiveSubpage} from './subpageModel';\n\nexport const liveSubpages: readonly LiveSubpage[] = [];\n";
    /** A board an agent writes from scratch: a brand-new file, with a loop whose binding a closure captures (Hermes lowering). */
    static final String FLIGHT_BOARD = "import React from 'react';\nimport {Pressable, Text, View} from 'react-native';\n\n"
            + "export default function FlightBoard({active}: {active: boolean}) {\n"
            + "  const rows: React.ReactNode[] = [];\n"
            + "  for (let i = 0; i < 3; i++) rows.push(<Pressable key={i} onPress={() => console.log('row', i)}><Text>{`NH968 · ${i}`}</Text></Pressable>);\n"
            + "  return <View style={{flex: 1, opacity: active ? 1 : 0.6}}>{rows}</View>;\n}\n";
    static final String REGISTRY_WITH_BOARD = "import type {LiveSubpage} from './subpageModel';\nimport FlightBoard from './FlightBoard';\n\n"
            + "export const liveSubpages: readonly LiveSubpage[] = [\n  {id: 'flight', title: '航班', placement: 'after', component: FlightBoard},\n];\n";

    /**
     * The live subpages flow end to end (src/livehome/subpages/): a brand-new .tsx file and the registry edit that
     * names it go live in one apply, both modules pass the app's hermesc, and undo, checkout (redo), delete and revert
     * take the new file away (off disk and out of the overlay) or bring it back, cleanly.
     */
    static void subpages() throws Exception {
        Rig rig = new Rig();
        try {
            rig.service.enable();
            rig.service.installKit(evolveKitZip().getPath());
            Map<String, String> sources = new TreeMap<>(LiveUiHistoryHostTest.sources());
            sources.put("src/livehome/subpages/registry.ts", REGISTRY);
            sources.put("src/livehome/subpages/subpageModel.ts", SUBPAGE_MODEL);
            rig.call("liveui/kit/install", new JSONObject().put("path",
                    writeZip(kitEntries(BASE, sources, Files.readAllBytes(esbuild.toPath()), esbuildSha)).getPath()));
            check(rig.call("liveui/status", new JSONObject()).getBoolean("ready"), "ready");
            File board = new File(rig.root, "evolve/liveui/workspace/src/livehome/subpages/FlightBoard.tsx");
            String boardKey = "src/livehome/subpages/FlightBoard.tsx";
            String registryKey = "src/livehome/subpages/registry.ts";

            // 1. A new file in the folder, and the registry naming it.
            check(!board.exists(), "no board in the factory workspace");
            JSONObject created = rig.write(boardKey, FLIGHT_BOARD);
            eq("new", created.getString("state"), "a file the base does not have is new");
            check(board.isFile(), "written to the workspace");
            eq("modified", rig.write(registryKey, REGISTRY_WITH_BOARD).getString("state"), "registry edited");
            eq(3, rig.call("liveui/list", new JSONObject().put("prefix", "src/livehome/subpages")).getJSONArray("files").length(), "the folder lists the new file");
            eq("checked", rig.call("liveui/apply", new JSONObject().put("dryRun", true)).getString("outcome"), "dry run compiles both");

            // 2. One apply: both compiled, linked, committed.
            JSONObject a1 = rig.call("liveui/apply", new JSONObject().put("waitMs", 5000).put("summary", "航班副屏"));
            eq("committed", a1.getString("outcome"), "apply " + a1);
            eq(List.of(boardKey, registryKey), toList(a1.getJSONArray("modules")), "the new file and the registry, nothing else");
            eq(List.of(boardKey, registryKey), sorted(rig.overlayKeys()), "both in the overlay");
            String boardModule = rig.service.moduleGet(new JSONObject().put("key", boardKey)).getString("source");
            String registryModule = rig.service.moduleGet(new JSONObject().put("key", registryKey)).getString("source");
            check(boardModule.startsWith("// @module " + boardKey + "\n") && registryModule.contains(boardKey), "registry depends on the new module " + registryModule);
            // 3. The app's own hermesc takes both, with no closure left on a per-iteration binding.
            for (String module : List.of(boardModule, registryModule)) {
                LiveUiHermesHostTest.ir(module, false);
                eq(Set.of(), LiveUiHermesHostTest.ownCaptures(module), "hermesc: no closure on a per-iteration binding");
            }
            eq("r1", a1.getString("revId"), "recorded as a version");

            // 4. undo: the new file leaves the disk and the overlay, the registry is the factory one again.
            JSONObject u1 = rig.call("liveui/undo", new JSONObject().put("waitMs", 5000));
            eq("committed", u1.getString("outcome"), "undo " + u1);
            eq("factory", u1.getString("head"), "back to the factory UI");
            check(!board.exists(), "undo deleted the new file from the workspace");
            eq(REGISTRY, rig.call("liveui/read", new JSONObject().put("path", registryKey)).getString("content"), "registry back to the factory one");
            eq(List.of(), rig.overlayKeys(), "overlay empty after undo");
            check(rig.call("liveui/status", new JSONObject()).getJSONObject("workspace").getBoolean("clean"), "clean after undo");

            // 5. checkout r1 (redo): the file comes back, byte for byte, and goes live again.
            JSONObject c1 = rig.call("liveui/checkout", new JSONObject().put("revId", "r1").put("waitMs", 5000));
            eq("committed", c1.getString("outcome"), "checkout " + c1);
            eq(FLIGHT_BOARD, read(board), "redo restored the new file");
            eq(List.of(boardKey, registryKey), sorted(rig.overlayKeys()), "both live again");

            // 6. Deleting the board while the registry still imports it ships nothing.
            rig.call("liveui/write", new JSONObject().put("path", boardKey).put("delete", true));
            check(!board.exists(), "deleted from the workspace");
            // The live registry still names it: the overlay closure check refuses before anything is signed.
            long indexBefore = rig.service.status().getLong("rollbackIndex");
            rejects("HOTPATCH_DEP_UNKNOWN", rig::apply);
            eq(indexBefore, rig.service.status().getLong("rollbackIndex"), "nothing signed");
            eq(List.of(boardKey, registryKey), sorted(rig.overlayKeys()), "the overlay is what was live");
            // Removing the entry too: one apply takes both away.
            rig.write(registryKey, REGISTRY);
            JSONObject removed = rig.apply();
            eq("committed", removed.getString("outcome"), "remove the board " + removed);
            eq(List.of(boardKey, registryKey), sorted(toList(removed.getJSONArray("removed"))), "both leave the overlay");
            eq(List.of(), rig.overlayKeys(), "overlay empty");

            // 7. revert (all) after a redo also deletes the new file.
            rig.call("liveui/checkout", new JSONObject().put("revId", "r1").put("waitMs", 5000));
            check(board.isFile(), "back once more");
            JSONObject r1 = rig.call("liveui/revert", new JSONObject().put("waitMs", 5000));
            eq("committed", r1.getString("outcome"), "revert " + r1);
            check(toList(r1.getJSONArray("reverted")).containsAll(List.of(boardKey, registryKey)), "both reverted");
            check(!board.exists(), "revert deleted the new file");
            eq(List.of(), rig.overlayKeys(), "overlay empty after revert");
            // 8. A new file can be reverted on its own too (revert {paths}), which deletes it.
            rig.write(boardKey, FLIGHT_BOARD);
            JSONObject rp = rig.call("liveui/revert", new JSONObject().put("paths", new JSONArray(List.of(boardKey))).put("waitMs", 5000));
            check(!board.exists() && toList(rp.getJSONArray("reverted")).equals(List.of(boardKey)), "revert {paths} deletes a new file " + rp);
        } finally {
            rig.close();
        }
    }

    static LiveUiActions.Config rigConfig(Rig rig) {
        LiveUiActions.Config c = new LiveUiActions.Config();
        c.root = new File(rig.root, "evolve/liveui");
        c.esbuildPins = Set.of(esbuildSha);
        c.hotPatch = new LiveUiActions.HotPatch() {
            public JSONObject status(String caller) throws Exception { return rig.service.status(); }
            public JSONObject moduleGet(String key, String caller) throws Exception { return rig.service.moduleGet(new JSONObject().put("key", key)); }
            public JSONObject apply(JSONObject spec, String caller) { throw new AssertionError("not used"); }
        };
        return c;
    }

    static List<String> toList(JSONArray array) throws Exception {
        List<String> out = new ArrayList<>();
        for (int n = 0; n < array.length(); n++) out.add(array.getString(n));
        return out;
    }

    static List<String> sorted(List<String> in) { List<String> out = new ArrayList<>(in); java.util.Collections.sort(out); return out; }

    // ------------------------------------------------------------------------------------------ real source

    /** esbuild's {@code __copyProps} loop is gone, or (locals renamed: {@code to2}) its body is a per-key arrow. */
    static boolean copyPropsSafe(String body) {
        int at = body.indexOf("for (let key of __getOwnPropNames");
        if (at < 0) return true;
        return java.util.regex.Pattern.compile("^for \\(let key of __getOwnPropNames\\(from\\)\\)\\s*\\{ \\(\\(key\\) => \\{").matcher(body.substring(at)).find();
    }

    /** Every key → "node_modules/<key>": for compiling real sources without a kit (packages exist, per {@code exists}). */
    static final class AnyPackage extends java.util.AbstractMap<String, String> {
        @Override public String get(Object key) { return "node_modules/" + key; }
        @Override public Set<Map.Entry<String, String>> entrySet() { return Set.of(); }
    }

    /**
     * The real TakuAgent source tree of this checkout (system/agent-app/src: the -1 page, chat, components, screens,
     * hooks, theme, live desktop, control center, system apps): every editable file compiles with the real esbuild,
     * every relative import resolves to a file of the tree, the Hermes lowering leaves no closure on a loop binding
     * (LiveUiHermes and the app's own hermesc, which also has to accept every module with the app's flags), and each
     * module keeps its exports. No base build or device needed.
     */
    static void realSource() throws Exception {
        File app = new File("system/agent-app");
        Map<String, byte[]> tree = new LiveUiWorkspace(app).snapshot();
        List<String> keys = new ArrayList<>(tree.keySet());
        check(keys.size() >= 300, "the whole src/ tree is editable: " + keys.size() + " files");
        for (String must : List.of("src/components/AgentChatScreen.tsx", "src/livehome/LiveHomeRoot.tsx", "src/liveshell/LiveControlCenterRoot.tsx",
                "src/liveshell/designTokens.ts", "src/liveshell/liveDataStore.ts",
                "src/i18n/index.ts")) check(tree.containsKey(must), "in reach: " + must);
        check(keys.stream().anyMatch(k -> k.startsWith("src/minusone/")) && keys.stream().anyMatch(k -> k.startsWith("src/liveapps/"))
                && keys.stream().anyMatch(k -> k.startsWith("src/theme/")) && keys.stream().anyMatch(k -> k.startsWith("src/hooks/"))
                && keys.stream().anyMatch(k -> k.startsWith("src/screens/")) && keys.stream().anyMatch(k -> k.startsWith("src/liveshell/")), "every folder");
        check(keys.stream().noneMatch(k -> k.contains(".test.") || k.contains("/shots/")), "no tests or screenshot harnesses");
        Set<String> present = tree.keySet();
        // Packages and files outside src/ (../assistant tokens, assets) are taken as present; source files must exist.
        LiveUiCompiler.Exists exists = key -> LiveUiWorkspace.isSourceKey(key) ? present.contains(key) : true;
        File scratch = Files.createTempDirectory("liveui-real-src").toFile();
        LiveUiCompiler.Result result = LiveUiCompiler.compile(esbuild, app, keys, new AnyPackage(), exists, scratch);
        check(result.ok(), "the real src/ compiles for the phone: " + result.problemsJson());
        eq(keys.size(), result.modules.size(), "every file compiled");
        int rewritten = 0;
        for (Map.Entry<String, String> m : result.modules.entrySet()) {
            MicroLinker.Source header = MicroLinker.parse(m.getValue());
            eq(m.getKey(), header.key, "module key");
            String body = m.getValue().substring(m.getValue().indexOf('\n', m.getValue().indexOf("// @deps")) + 1);
            check(copyPropsSafe(body), m.getKey() + ": esbuild's __copyProps loop is rewritten or gets a scope per key");
            if (body.contains(LiveUiHermes.COPY_PROPS_LOOP_HERMES)) rewritten++;
            check(LiveUiHermes.loopCaptures(body).isEmpty(), m.getKey() + ": no closure on a loop binding");
        }
        // The app's hermesc on every module (one process each, a few seconds in all): no per-iteration capture left,
        // the app's own flags take it, and esbuild's export list is unchanged.
        long h0 = System.nanoTime();
        List<String> oracle = keys;
        for (String k : oracle) {
            String source = result.modules.get(k);
            String body = source.substring(source.indexOf('\n', source.indexOf("// @deps")) + 1);
            eq(Set.of(), LiveUiHermesHostTest.ownCaptures(source), k + ": hermesc finds no closure on a per-iteration binding");
            LiveUiHermesHostTest.ir(source, false);
            String raw = esbuildRawTo(app, k, scratch);
            eq(exportNames(raw), exportNames(body), k + ": same exports");
        }
        TIMINGS.add("real src/: " + keys.size() + " files compiled in " + result.totalMicros / 1000.0 + " ms (esbuild " + result.esbuildMicros / 1000.0
                + " ms), __copyProps rewritten in " + rewritten + ", hermesc oracle on " + oracle.size() + " modules (" + (System.nanoTime() - h0) / 1_000_000 + " ms)");
        EvolveKit.deleteTree(scratch);
    }

    /** esbuild's plain output for one file of {@code work}, written under {@code scratch} (never into the checkout). */
    static String esbuildRawTo(File work, String key, File scratch) throws Exception {
        File out = new File(scratch, "raw-" + System.nanoTime());
        List<String> command = new ArrayList<>(List.of(esbuild.getAbsolutePath(), key, "--outdir=" + out.getAbsolutePath(), "--outbase=."));
        command.addAll(LiveUiCompiler.ARGS);
        LiveUiCompiler.Run run = LiveUiCompiler.run(command, work);
        if (run.exit != 0) throw new AssertionError("esbuild: " + run.output);
        try {
            return new String(Files.readAllBytes(new File(out, key.replaceAll("\\.[a-z]+$", ".js")).toPath()), StandardCharsets.UTF_8);
        } finally {
            EvolveKit.deleteTree(out);
        }
    }

    // ------------------------------------------------------------------------------------------ real base

    /** The names esbuild's {@code __export(x_exports, {…})} lists. */
    static List<String> exportNames(String js) {
        List<String> out = new ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("__export\\(\\w+, \\{\\n([^}]*)\\n\\}\\);").matcher(js);
        if (m.find()) for (String line : m.group(1).split("\n")) out.add(line.trim().replaceAll(":.*$", ""));
        return out;
    }

    /** Every editable file of a real base, compiled with the real esbuild and linked as one overlay set. */
    static void realBase() throws Exception {
        String liveKit = System.getenv("HAIPRO_REAL_LIVEUI_KIT");
        String evolveKit = System.getenv("HAIPRO_REAL_EVOLVE_KIT");
        if (liveKit == null || evolveKit == null) {
            System.out.println("  (real base skipped: set HAIPRO_REAL_LIVEUI_KIT and HAIPRO_REAL_EVOLVE_KIT)");
            return;
        }
        JSONObject manifest = new JSONObject(read(new File(liveKit, LiveUiKit.MANIFEST)));
        Map<String, String> bare = new TreeMap<>();
        JSONObject r = manifest.getJSONObject("resolve");
        for (java.util.Iterator<String> it = r.keys(); it.hasNext(); ) { String k = it.next(); bare.put(k, r.getString(k)); }
        List<String> keys = new ArrayList<>();
        JSONArray files = manifest.getJSONArray("files");
        for (int n = 0; n < files.length(); n++) keys.add(files.getJSONObject(n).getString("path"));
        EvolveKit kit = EvolveKit.open(new File(evolveKit));
        Set<String> workspace = Set.copyOf(keys);
        LiveUiCompiler.Exists exists = key -> LiveUiWorkspace.isSourceKey(key) ? workspace.contains(key) : kit.table.has(key);
        File scratch = Files.createTempDirectory("liveui-real").toFile();
        LiveUiCompiler.Result result = LiveUiCompiler.compile(esbuild, new File(liveKit), keys, bare, exists, scratch);
        check(result.ok(), "real base compiles: " + result.problemsJson());
        eq(keys.size(), result.modules.size(), "every editable file compiled");
        long h0 = System.nanoTime();
        int rewritten = 0;
        for (Map.Entry<String, String> m : result.modules.entrySet()) {
            String body = m.getValue().substring(m.getValue().indexOf('\n', m.getValue().indexOf("// @deps")) + 1);
            check(copyPropsSafe(body), m.getKey() + ": esbuild's __copyProps loop is rewritten or gets a scope per key");
            if (body.contains(LiveUiHermes.COPY_PROPS_LOOP_HERMES)) rewritten++;
            eq(Set.of(), LiveUiHermesHostTest.ownCaptures(m.getValue()), m.getKey() + ": hermesc finds no closure on a per-iteration binding");
            String raw = LiveUiHermesHostTest.esbuildRaw(esbuild, new File(liveKit), m.getKey());
            eq(LiveUiHermes.lowerHelpers(raw).replace(LiveUiHermes.COPY_PROPS_LOOP_HERMES, LiveUiHermes.COPY_PROPS_LOOP), raw,
                    m.getKey() + ": the rewrite touches only the helper");
            check(!raw.contains("__export(") || !exportNames(raw).isEmpty(), m.getKey() + ": export list read");
            eq(exportNames(raw), exportNames(body), m.getKey() + ": same exports");
        }
        TIMINGS.add("real base: __copyProps rewritten in " + rewritten + "/" + keys.size() + " modules, hermesc oracle clean ("
                + (System.nanoTime() - h0) / 1_000_000 + " ms)");
        // Every editable file of the whole src/ at once (an apply compiles only the changed ones): a few ms per file.
        check(result.totalMicros < 5_000L * keys.size(), "real base compiles in under 5 ms per file: " + result.totalMicros / 1000.0 + " ms for " + keys.size());
        long l0 = System.nanoTime();
        OverlaySet set = new OverlaySet(kit.baseBuildId);
        StringBuilder overlay = new StringBuilder();
        for (Map.Entry<String, String> m : result.modules.entrySet()) {
            MicroLinker.Linked linked = MicroLinker.link(m.getValue(), kit.table);
            check(!linked.isNew, m.getKey() + " is a base module");
            for (long id : linked.depIds) check(id >= 0, "dep id");
            overlay.append(linked.definition).append('\n');
        }
        long linkMicros = (System.nanoTime() - l0) / 1000;
        check(set.isEmpty(), "overlay set untouched");
        TIMINGS.add("real base " + kit.baseBuildId + ": " + keys.size() + " files compiled in " + result.totalMicros / 1000.0 + " ms (esbuild "
                + result.esbuildMicros / 1000.0 + " ms), linked in " + linkMicros / 1000.0 + " ms, overlay " + overlay.length() + " chars");
        String out = System.getenv("HAIPRO_REAL_OVERLAY_OUT");
        if (out != null && !out.isEmpty()) Files.write(new File(out).toPath(), overlay.toString().getBytes(StandardCharsets.UTF_8));
    }
}
