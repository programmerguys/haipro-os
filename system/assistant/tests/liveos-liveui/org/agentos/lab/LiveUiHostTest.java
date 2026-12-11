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
        endToEnd();
        realBase();
        for (String t : TIMINGS) System.out.println("  " + t);
        System.out.println("liveos-liveui host test: " + checks + " checks passed");
    }

    // ------------------------------------------------------------------------------------------ paths

    static void paths() throws Exception {
        for (String ok : new String[] {"src/livehome/LiveHomeRoot.tsx", "src/liveapps/calcEngine.ts", "src/liveshell/a/b/c.json",
                "src/livehome/x.android.tsx", "src/liveapps/@x/y-z_1+2.js"}) {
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
                {"src/minusone/Feed.tsx", "LIVE_UI_PATH_OUTSIDE"},
                {"src/livehomeX/a.ts", "LIVE_UI_PATH_OUTSIDE"},
                {"index.ts", "LIVE_UI_PATH_OUTSIDE"},
                {"src/livehome/" + "a".repeat(240) + ".ts", "LIVE_UI_PATH_INVALID"},
        };
        for (String[] r : refused) rejects(r[1], () -> LiveUiWorkspace.checkPath(r[0]));
        eq("src/livehome/", LiveUiWorkspace.checkPrefix("src/livehome"), "prefix");
        eq("src/", LiveUiWorkspace.checkPrefix("src/"), "a parent of the roots lists them all");
        rejects("LIVE_UI_PATH_OUTSIDE", () -> LiveUiWorkspace.checkPrefix("src/minusone"));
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
        // Non-editable files in the tree are ignored by the snapshot, not refused.
        Files.write(new File(root, "src/livehome/notes.md").toPath(), utf8("x"));
        eq(Set.of("src/livehome/ok.ts"), ws.snapshot().keySet(), "snapshot lists editable files only");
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
        e = kitEntries(BASE, sources, fake, fakeSha); e.put("src/minusone/Feed.tsx", utf8("x"));
        Map<String, byte[]> outside = e;
        rejects("LIVE_UI_PATH_OUTSIDE", () -> LiveUiKit.install(writeZip(outside), kits, pins));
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
        for (String a : List.of("liveui/status", "liveui/kit/install", "liveui/list", "liveui/read", "liveui/write", "liveui/apply", "liveui/revert")) {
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
                .put("src/liveshell/Panel.tsx", (1L << 30) + 103);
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

        Rig() throws Exception {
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
            lc.hotPatch = new LiveUiActions.HotPatch() {
                public JSONObject status(String caller) throws Exception { return service.status(); }
                public JSONObject moduleGet(String key, String caller) throws Exception { return service.moduleGet(new JSONObject().put("key", key)); }
                public JSONObject apply(JSONObject spec, String caller) throws Exception {
                    return service.apply(spec.optJSONArray("modules"), spec.optJSONArray("remove"), spec.optString("note"), spec.optLong("waitMs", -1),
                            caller == null ? null : "agent:" + caller);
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
            byte[] compiler = Files.readAllBytes(esbuild.toPath());
            JSONObject installed = rig.call("liveui/kit/install", new JSONObject().put("path", writeZip(kitEntries(BASE, sources, compiler, esbuildSha)).getPath()));
            check(installed.getBoolean("workspaceReset"), "workspace created from the baseline");
            JSONObject s1 = rig.call("liveui/status", new JSONObject());
            check(s1.getBoolean("ready"), "ready after deploy " + s1);
            check(s1.getJSONObject("workspace").getBoolean("clean"), "clean workspace");
            eq(3, rig.call("liveui/list", new JSONObject()).getJSONArray("files").length(), "three editable files");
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
            rejects("LIVE_UI_PATH_OUTSIDE", () -> rig.write("src/minusone/Feed.tsx", "x"));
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
        LiveUiCompiler.Exists exists = key -> LiveUiWorkspace.underRoots(key) ? workspace.contains(key) : kit.table.has(key);
        File scratch = Files.createTempDirectory("liveui-real").toFile();
        LiveUiCompiler.Result result = LiveUiCompiler.compile(esbuild, new File(liveKit), keys, bare, exists, scratch);
        check(result.ok(), "real base compiles: " + result.problemsJson());
        eq(keys.size(), result.modules.size(), "every editable file compiled");
        long h0 = System.nanoTime();
        int rewritten = 0;
        for (Map.Entry<String, String> m : result.modules.entrySet()) {
            String body = m.getValue().substring(m.getValue().indexOf('\n', m.getValue().indexOf("// @deps")) + 1);
            check(!body.contains("for (let key of __getOwnPropNames"), m.getKey() + ": esbuild's __copyProps loop is gone");
            if (body.contains(LiveUiHermes.COPY_PROPS_LOOP_HERMES)) rewritten++;
            eq(Set.of(), LiveUiHermesHostTest.loopCaptures(body), m.getKey() + ": hermesc finds no closure on a per-iteration binding");
            String raw = LiveUiHermesHostTest.esbuildRaw(esbuild, new File(liveKit), m.getKey());
            eq(LiveUiHermes.lowerHelpers(raw).replace(LiveUiHermes.COPY_PROPS_LOOP_HERMES, LiveUiHermes.COPY_PROPS_LOOP), raw,
                    m.getKey() + ": the rewrite touches only the helper");
            check(!raw.contains("__export(") || !exportNames(raw).isEmpty(), m.getKey() + ": export list read");
            eq(exportNames(raw), exportNames(body), m.getKey() + ": same exports");
        }
        TIMINGS.add("real base: __copyProps rewritten in " + rewritten + "/" + keys.size() + " modules, hermesc oracle clean ("
                + (System.nanoTime() - h0) / 1_000_000 + " ms)");
        check(result.totalMicros < 200_000, "real base compiles in under 200 ms: " + result.totalMicros / 1000.0 + " ms");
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
