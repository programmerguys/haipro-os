// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.json.JSONObject;

/** All archives built here, except the explicit real APK argument, are disposable negative fixtures. */
public final class LiveBaseArchiveTest {
    private static final String PREFIX = "assets/liveos-base/";
    private static final String ID = "factory-" + "a".repeat(48);
    private static int checks;

    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }

    private interface Operation { void run() throws Exception; }

    private static void rejects(String code, Operation operation) throws Exception {
        try { operation.run(); }
        catch (HotPatchRejected refusal) {
            check(code.equals(refusal.code), "expected " + code + ", got " + refusal);
            return;
        }
        throw new AssertionError("unexpected acceptance, wanted " + code);
    }

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    private static byte[] zip(Map<String, byte[]> contents) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bytes)) {
            for (var entry : contents.entrySet()) {
                out.putNextEntry(new ZipEntry(entry.getKey()));
                out.write(entry.getValue());
                out.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static byte[] identicalNames(Map<String, byte[]> contents, String from, String to) throws Exception {
        check(from.length() == to.length(), "equal name size");
        byte[] zip = zip(contents);
        int replacements = 0;
        for (int i = 0; i <= zip.length - from.length(); i++) {
            if (zip[i] == from.charAt(0) && from.equals(new String(zip, i, from.length(), StandardCharsets.US_ASCII))) {
                System.arraycopy(bytes(to), 0, zip, i, to.length());
                replacements++;
            }
        }
        check(replacements == 2, "changed both the local header and central directory");
        return zip;
    }

    private static JSONObject info(byte[] payload) throws Exception {
        return new JSONObject().put("size", payload.length).put("sha256", HotPatchSigner.sha256Hex(payload));
    }

    private static JSONObject describe(Map<String, byte[]> parts) throws Exception {
        JSONObject files = new JSONObject();
        for (var item : parts.entrySet()) files.put(item.getKey(), info(item.getValue()));
        return new JSONObject().put("schema", "haipro.liveos-base/1").put("hostAbi", 1)
                .put("baseBuildId", ID).put("files", files);
    }

    private static Map<String, byte[]> assets(Map<String, byte[]> parts, String descriptor) {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("AndroidManifest.xml", bytes("test only"));
        for (var item : parts.entrySet()) entries.put(PREFIX + item.getKey(), item.getValue());
        entries.put(PREFIX + "base.json", bytes(descriptor));
        return entries;
    }

    private static void concurrentReads(File apk, String expected) throws Exception {
        var pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<String>> replies = new ArrayList<>();
            for (int n = 0; n < 12; n++) replies.add(pool.submit(() -> LiveBaseArchive.readBaseId(apk)));
            for (var reply : replies) check(reply.get().equals(expected), "concurrent id");
        } finally {
            pool.shutdownNow();
        }
    }

    private static void remainsClean(File work) throws Exception {
        check(List.of(work.list()).equals(List.of("keep")), "removed only the temporary subtree");
        check("unchanged".equals(Files.readString(work.toPath().resolve("keep"))), "unrelated file untouched");
    }

    private static void checkFailures(Path test, File work) throws Exception {
        File apk = test.resolve("negative.apk").toFile();
        byte[] vendor = bytes("vendor"), app = bytes("app");
        Map<String, byte[]> parts = new LinkedHashMap<>();
        parts.put("vendor.hbc", vendor);
        parts.put("app.hbc", app);
        parts.put("evolve.zip", bytes("placeholder"));
        parts.put("liveui.zip", zip(Map.of("liveui-kit.json", bytes("{}"))));
        String correct = describe(parts).toString();
        Files.write(apk.toPath(), zip(assets(parts, correct)));
        concurrentReads(apk, ID);
        rejects("LIVE_BASE_INVALID", () -> LiveBaseArchive.open(apk, work));
        remainsClean(work);

        Files.write(apk.toPath(), zip(Map.of("AndroidManifest.xml", bytes("ordinary APK"))));
        rejects("LIVE_BASE_MISSING", () -> LiveBaseArchive.readBaseId(apk));
        for (String bad : List.of(correct + "{}", correct + " trailing", correct.replace(ID, "factory-abcdef"),
                correct.replace(ID, "factory-" + "A".repeat(48)), correct.replace("haipro.liveos-base/1", "other"),
                correct.replace("\"hostAbi\":1", "\"hostAbi\":\"1\""),
                correct.replace("\"hostAbi\":1", "\"hostAbi\":1.0"),
                correct.replace("\"hostAbi\":1", "\"hostAbi\":1,\"hostAbi\":1"),
                correct.replaceFirst("\\{", "{\"extra\":1,"), correct.replaceFirst("\"size\"", "\"x\""),
                correct.replaceFirst("\"sha256\":", "\"size\":1,\"sha256\":"),
                correct.replaceFirst("\"size\":[0-9]+", "\"size\":1000000000"), " ".repeat(4097),
                correct.replaceFirst("\"size\":", "\"size\":-"), correct.replaceFirst("\"size\":", "\"size\": 0"),
                correct.replaceFirst("\"files\":", "\"files\":{{{{{{"), correct.replaceFirst("\"size\"", "size"))) {
            Files.write(apk.toPath(), zip(assets(parts, bad)));
            rejects("LIVE_BASE_INVALID", () -> LiveBaseArchive.readBaseId(apk));
        }
        Files.write(apk.toPath(), zip(assets(parts, describe(parts).put("hostAbi", 2).toString())));
        rejects("LIVE_BASE_MISMATCH", () -> LiveBaseArchive.readBaseId(apk));

        for (String name : parts.keySet()) {
            Map<String, byte[]> content = assets(parts, correct);
            byte[] original = content.remove(PREFIX + name);
            Files.write(apk.toPath(), zip(content));
            rejects("LIVE_BASE_INVALID", () -> LiveBaseArchive.readBaseId(apk));
            content.put(PREFIX + name, new byte[original.length + 1]);
            Files.write(apk.toPath(), zip(content));
            rejects("LIVE_BASE_MISMATCH", () -> LiveBaseArchive.readBaseId(apk));
            content.put(PREFIX + name, new byte[original.length]);
            Files.write(apk.toPath(), zip(content));
            rejects("LIVE_BASE_MISMATCH", () -> LiveBaseArchive.open(apk, work));
            remainsClean(work);
        }

        Map<String, byte[]> extra = assets(parts, correct);
        extra.put(PREFIX + "../escape", bytes("blocked"));
        Files.write(apk.toPath(), zip(extra));
        rejects("LIVE_BASE_INVALID", () -> LiveBaseArchive.open(apk, work));
        extra = assets(parts, correct);
        extra.put(PREFIX + "else.json", bytes(correct));
        Files.write(apk.toPath(), identicalNames(extra, PREFIX + "else.json", PREFIX + "base.json"));
        rejects("LIVE_BASE_INVALID", () -> LiveBaseArchive.readBaseId(apk));

        JSONObject base = new JSONObject().put("hostAbi", 1).put("buildId", ID)
                .put("vendor", info(vendor)).put("app", info(app));
        JSONObject kit = new JSONObject().put("schema", "haipro.evolve-kit/1").put("modules", 1).put("base", base);
        JSONObject ids = new JSONObject().put("src/app.ts", MicroLinker.APP_BASE + 1).put("dep", 2);
        JSONObject links = new JSONObject().put("schema", "haipro.linktable/1").put("ids", ids);
        Map<String, byte[]> evolve = new HashMap<>();
        evolve.put("modules/src%2Fapp.ts.module.js", bytes("// @module src/app.ts\n"));
        class Kit {
            void verify(String code) throws Exception {
                evolve.put("kit.json", bytes(kit.toString()));
                evolve.put("linktable.json", bytes(links.toString()));
                parts.put("evolve.zip", zip(evolve));
                Files.write(apk.toPath(), zip(assets(parts, describe(parts).toString())));
                rejects(code, () -> LiveBaseArchive.open(apk, work));
                remainsClean(work);
            }
        }
        Kit probe = new Kit();
        base.put("hostAbi", 2);
        probe.verify("LIVE_BASE_MISMATCH");
        base.put("hostAbi", 1).put("buildId", ID + "1");
        probe.verify("LIVE_BASE_MISMATCH");
        base.put("buildId", ID).put("app", info(bytes("different")));
        probe.verify("LIVE_BASE_MISMATCH");
        base.put("app", info(app)).getJSONObject("vendor").put("size", vendor.length + 1);
        probe.verify("LIVE_BASE_MISMATCH");
        base.put("vendor", info(vendor));
        ids.put("dep", MicroLinker.APP_BASE + 1);
        probe.verify("LIVE_BASE_INVALID");
        ids.put("dep", 2).put("src/other.ts", MicroLinker.APP_BASE + 2);
        probe.verify("LIVE_BASE_MISMATCH");
        ids.remove("src/other.ts");
        evolve.put("modules/../../evil", bytes("x"));
        probe.verify("LIVE_BASE_INVALID");
        evolve.remove("modules/../../evil");
        evolve.put("dup.json", bytes("{}"));
        parts.put("evolve.zip", identicalNames(evolve, "dup.json", "kit.json"));
        Files.write(apk.toPath(), zip(assets(parts, describe(parts).toString())));
        rejects("LIVE_BASE_INVALID", () -> LiveBaseArchive.open(apk, work));
        remainsClean(work);

        Path link = Files.createSymbolicLink(test.resolve("work-link"), work.toPath());
        rejects("LIVE_BASE_INVALID", () -> LiveBaseArchive.open(apk, link.toFile()));
        rejects("LIVE_BASE_IO", () -> LiveBaseArchive.open(apk, work.toPath().resolve("keep").toFile()));
        Path apkLink = Files.createSymbolicLink(test.resolve("apk-link"), apk.toPath());
        rejects("LIVE_BASE_INVALID", () -> LiveBaseArchive.readBaseId(apkLink.toFile()));
        remainsClean(work);
    }

    private static void realApk(File apk, Path test, File work) throws Exception {
        String id = LiveBaseArchive.readBaseId(apk);
        concurrentReads(apk, id);
        Map<String, byte[]> parts = new LinkedHashMap<>();
        String manifestDigest;
        try (ZipFile signed = new ZipFile(apk)) {
            for (String name : List.of("vendor.hbc", "app.hbc", "evolve.zip", "liveui.zip"))
                parts.put(name, signed.getInputStream(signed.getEntry(PREFIX + name)).readAllBytes());
            manifestDigest = HotPatchSigner.sha256Hex(signed.getInputStream(signed.getEntry(PREFIX + "base.json")).readAllBytes());
        }
        try (LiveBaseArchive base = LiveBaseArchive.open(apk, work)) {
            check(id.equals(base.baseBuildId) && manifestDigest.equals(base.archiveDigest), "same descriptor");
            check(base.vendorSha.equals(HotPatchSigner.sha256Hex(parts.get("vendor.hbc"))), "vendor digest");
            check(base.appSha.equals(HotPatchSigner.sha256Hex(parts.get("app.hbc"))), "app digest");
            for (File file : List.of(base.app, base.vendor, base.evolve, base.liveui)) {
                check(file.toPath().startsWith(work.toPath()), "inside private working directory");
                check(java.util.Arrays.equals(Files.readAllBytes(file.toPath()), parts.get(file.getName())), "exact payload");
            }
        }
        remainsClean(work);

        // Recalculate the outer size and digest so rejection must come from a nested mismatch.
        Files.write(test.resolve("liveui.zip"), parts.get("liveui.zip"));
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipFile nested = new ZipFile(test.resolve("liveui.zip").toFile())) {
            for (var n = nested.entries(); n.hasMoreElements();) {
                ZipEntry e = n.nextElement();
                entries.put(e.getName(), nested.getInputStream(e).readAllBytes());
            }
        }
        JSONObject rewritten = new JSONObject(new String(entries.get("liveui-kit.json"), StandardCharsets.UTF_8));
        rewritten.put("baseBuildId", id.substring(0, id.length() - 1) + (id.endsWith("0") ? "1" : "0"));
        entries.put("liveui-kit.json", bytes(rewritten.toString()));
        parts.put("liveui.zip", zip(entries));
        File modified = test.resolve("other.apk").toFile();
        Files.write(modified.toPath(), zip(assets(parts, describe(parts).put("baseBuildId", id).toString())));
        rejects("LIVE_BASE_MISMATCH", () -> LiveBaseArchive.open(modified, work));
        remainsClean(work);
        System.out.println("Real factory archive and cross-kit mismatch checked for " + id);
    }

    public static void main(String[] args) throws Exception {
        Path test = Files.createTempDirectory("archive-");
        File work = Files.createDirectory(test.resolve("work")).toFile();
        Files.writeString(work.toPath().resolve("keep"), "unchanged");
        try {
            checkFailures(test, work);
            if (args.length == 1) realApk(new File(args[0]), test, work);
            else if (args.length > 1) throw new IllegalArgumentException("expected at most one APK path");
            else System.out.println("Real APK not supplied. Run with a TAKU_LIVEOS_BASE=1 APK for integration verification.");
            System.out.println("LiveBaseArchiveTest: " + checks + " checks passed");
        } finally {
            EvolveKit.deleteTree(test.toFile());
        }
    }
}
