// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * PR B3 local DoD (Live-OS spec §5.8) against the golden vectors in flavors/haipro/tests/fixtures/liveos-hotpatch:
 * ① link equivalence, ② signature byte equivalence, ③ kit round trip, ④ path-hash ids and collisions, ⑤ the
 * cumulative overlay set; plus the delivery protocol (.part → owner/label → rename, .atomic last-but-one) and an
 * end-to-end run of the service against a simulated TakuAgent (commit, watchdog rollback, staging refusal,
 * pending → reconciled, reset and the lineage it leaves, persistence, the family seam). ⑥ (.atomic debounce) is
 * HotInboxAtomicDebounceTest on the app side.
 */
public final class HotPatchHostTest {
    private static int checks;
    private static final File FIXTURES = new File("flavors/haipro/tests/fixtures/liveos-hotpatch");
    private static final List<String> TIMINGS = new ArrayList<>();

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
    static byte[] bytes(File f) throws Exception { return Files.readAllBytes(f.toPath()); }
    static File fx(String rel) { return new File(FIXTURES, rel); }

    public static void main(String[] args) throws Exception {
        if (!FIXTURES.isDirectory()) throw new AssertionError("run from the repository root");
        if (args.length == 3 && "halt-author".equals(args[0])) {
            interruptAuthor(new File(args[1]), args[2]);
            throw new AssertionError("missed author halt " + args[2]);
        }
        goldenLink();
        rejections();
        pathHashAndCollision();
        kitRoundTrip();
        overlaySet();
        signerGolden();
        keyDerivationMatchesJca();
        deviceKeyFile();
        deliveryProtocol();
        factoryProtocol();
        incompleteActivation();
        endToEnd();
        receiptRecovery();
        authorRestart();
        familySeam();
        realBase();
        microBench();
        for (String t : TIMINGS) System.out.println("  " + t);
        System.out.println("liveos-hotpatch host test: " + checks + " checks passed");
    }

    // ------------------------------------------------------------------------------------------ ① link

    static MicroLinker.LinkTable fixtureTable() throws Exception { return EvolveKit.open(fx("kit")).table; }

    static void goldenLink() throws Exception {
        JSONObject vectors = new JSONObject(read(fx("vectors.json")));
        JSONArray expected = new JSONArray(read(fx("expected/linked.json")));
        MicroLinker.LinkTable table = fixtureTable();
        OverlaySet set = new OverlaySet("hp-fixture-base");
        JSONArray edits = vectors.getJSONArray("edits");
        for (int n = 0; n < edits.length(); n++) {
            String source = read(fx("edits/" + edits.getString(n)));
            MicroLinker.Linked linked = MicroLinker.link(source, table, set);
            JSONObject want = expected.getJSONObject(n);
            eq(want.getString("key"), linked.key, "key");
            eq(want.getLong("id"), linked.id, linked.key + " id");
            eq(want.getBoolean("isNew"), linked.isNew, linked.key + " isNew");
            JSONArray ids = want.getJSONArray("depIds");
            eq(ids.length(), linked.depIds.length, linked.key + " dep count");
            for (int k = 0; k < ids.length(); k++) eq(ids.getLong(k), linked.depIds[k], linked.key + " dep " + k);
            eq(want.getString("definition"), linked.definition, linked.key + " definition (Java == JavaScript)");
            set.put(linked.key, new OverlaySet.Entry(source, linked));
        }
        // overlayTextCheck rules: only __d( lines, one per module, newline-terminated.
        byte[] rendered = set.render();
        check(Arrays.equals(bytes(fx("expected/overlay.hbc")), rendered), "rendered overlay == expected/overlay.hbc");
        for (String line : new String(rendered, StandardCharsets.UTF_8).split("\n")) check(line.startsWith("__d("), "overlay line is a definition");
        // r("…") in strings, comments and template text is never linked; the multi-line edit stays one line.
        String app = set.get("src/App.tsx").linked.definition;
        check(app.contains("'r(\"src/never-linked.ts\") stays text'") && app.contains("// r(\"src/comment.ts\") too\u2028"), "text is not linked");
        check(app.contains("`line one\\nline two ${r(d[2]).label}`"), "template newline escaped, substitution linked");
    }

    static void rejections() throws Exception {
        JSONObject vectors = new JSONObject(read(fx("vectors.json")));
        MicroLinker.LinkTable table = fixtureTable();
        JSONArray rejects = vectors.getJSONArray("rejects");
        for (int n = 0; n < rejects.length(); n++) {
            JSONObject r = rejects.getJSONObject(n);
            rejects(r.getString("code"), () -> MicroLinker.link(r.getString("source"), table));
        }
        // A property named like the factory parameter is not a require; nor is r( "x" ) inside a regex class.
        MicroLinker.Linked prop = MicroLinker.link("// @module src/nodeps.ts\nvar q=x.r(\"src/missing.ts\"),w=/[r(\"src\\/missing.ts\")]/;\n", table);
        check(prop.depIds.length == 0, "property call / regex not linked");
        // Bare d["key"] (async import) links to d[i].
        MicroLinker.Linked lazy = MicroLinker.link("// @module src/lazy.ts\nr(\"node_modules/react/index.js\")(d[\"src/App.tsx\"],d.paths)\n", table);
        check(lazy.definition.contains("r(d[0])(d[1],d.paths)"), "bare map entry linked: " + lazy.definition);
    }

    // ------------------------------------------------------------------------------------------ ④ ids

    static void pathHashAndCollision() throws Exception {
        JSONObject vectors = new JSONObject(read(fx("vectors.json")));
        JSONArray hashes = vectors.getJSONArray("pathHash");
        for (int n = 0; n < hashes.length(); n++) {
            JSONObject v = hashes.getJSONObject(n);
            eq(v.getLong("id"), MicroLinker.pathHashId(v.getString("key")), "pathHashId " + v.getString("key"));
        }
        JSONObject collision = vectors.getJSONObject("collision");
        Map<String, Long> ids = new LinkedHashMap<>(fixtureTable().ids);
        JSONObject taken = collision.getJSONObject("taken");
        for (String key : taken.keySet()) ids.put(key, taken.getLong(key));
        MicroLinker.LinkTable squatted = new MicroLinker.LinkTable(ids);
        MicroLinker.Linked placed = MicroLinker.link("// @module " + collision.getString("key") + "\ne.x=1\n", squatted);
        eq(collision.getLong("expectId"), placed.id, "salted id after a collision (Mac rule key#1)");
        // Two new modules of one overlay never share an id either.
        OverlaySet set = new OverlaySet("b");
        set.put(placed.key, new OverlaySet.Entry("", placed));
        long other = MicroLinker.placeNewModule("src/other-new.ts", squatted, set);
        check(other != placed.id && squatted.owner(other) == null, "second new module placed apart");
    }

    // ------------------------------------------------------------------------------------------ ③ kit

    static void kitRoundTrip() throws Exception {
        EvolveKit kit = EvolveKit.open(fx("kit"));
        Map<Long, String> keyOfId = new HashMap<>();
        for (Map.Entry<String, Long> e : kit.table.ids.entrySet()) keyOfId.put(e.getValue(), e.getKey());
        int modules = 0;
        for (String line : read(fx("base/app.js")).split("\n")) {
            if (!line.startsWith("__d(")) continue;
            modules++;
            int head = line.indexOf("){");
            String params = line.substring("__d(function(".length(), head);
            int tail = line.lastIndexOf("},");
            String[] meta = line.substring(tail + 2, line.length() - 2).split(",\\[");
            long id = Long.parseLong(meta[0]);
            String depList = meta[1].substring(0, meta[1].length() - 1);
            List<String> deps = new ArrayList<>();
            if (!depList.isEmpty()) for (String d : depList.split(",")) deps.add(keyOfId.get(Long.parseLong(d)));
            String key = keyOfId.get(id);
            String kitSource = kit.moduleSource(key);
            check(kitSource != null, "kit has " + key);
            // r(d[N]) → r("key") in Java gives the kit's body byte for byte (JavaScript built it).
            String inverted = MicroLinker.invert("function(" + params + ")", line.substring(head + 2, tail), deps);
            check(kitSource.endsWith(inverted + "\n"), key + ": Java inversion == kit body");
            // …and linking the kit module gives the app.js line back.
            eq(line, MicroLinker.link(kitSource, kit.table).definition, key + " round trip");
        }
        eq(kit.modules, modules, "kit module count");
        // The zip installs to the same thing (allow-listed names, one rename).
        File root = Files.createTempDirectory("hotpatch-kits").toFile();
        EvolveKit installed = EvolveKit.install(fx("kit.zip"), root, k -> { });
        eq("hp-fixture-base", installed.baseBuildId, "installed kit base");
        eq(read(fx("kit/modules/src%2FApp.tsx.module.js")), installed.moduleSource("src/App.tsx"), "installed module");
        check(new File(root, "hp-fixture-base/modules/..%2Fassistant%2Fdesign-system%2Ftokens.json.module.js").isFile(), "dot-dot key stays inside modules/");
        rejects("HOTPATCH_KIT_BASE_MISMATCH", () -> EvolveKit.install(fx("kit.zip"), root, k -> { throw new HotPatchRejected("HOTPATCH_KIT_BASE_MISMATCH", "x"); }));
        eq(read(fx("kit/kit.json")), read(new File(root, "hp-fixture-base/kit.json")), "refused reinstall keeps the old kit");
        File evil = new File(root, "evil.zip");
        try (java.util.zip.ZipOutputStream z = new java.util.zip.ZipOutputStream(Files.newOutputStream(evil.toPath()))) {
            z.putNextEntry(new java.util.zip.ZipEntry("../escape.js"));
            z.write(1);
            z.closeEntry();
        }
        rejects("HOTPATCH_KIT_INVALID", () -> EvolveKit.install(evil, root, k -> { }));
        check(!new File(root.getParentFile(), "escape.js").exists(), "no traversal");
        eq("src%2Fa%20b%2F%E8%B7%AF.tsx", EvolveKit.escapeKey("src/a b/路.tsx"), "escapeKey");
        eq("src/a b/路.tsx", EvolveKit.unescapeKey("src%2Fa%20b%2F%E8%B7%AF.tsx"), "unescapeKey");
    }

    // ------------------------------------------------------------------------------------------ ⑤ overlay set

    static void overlaySet() throws Exception {
        MicroLinker.LinkTable table = fixtureTable();
        OverlaySet set = new OverlaySet("hp-fixture-base");
        String badge = read(fx("edits/badge-new.module.js"));
        String app = read(fx("edits/app-multiline.module.js"));
        set.put("src/minusone/Badge.tsx", new OverlaySet.Entry(badge, MicroLinker.link(badge, table, set)));
        set.put("src/App.tsx", new OverlaySet.Entry(app, MicroLinker.link(app, table, set)));
        set.put("index.ts", "__d(function(g,r,i,a,m,e,d){r(d[0])},1,[2]);");
        eq(List.of("index.ts", "src/App.tsx", "src/minusone/Badge.tsx"), set.keys(), "sorted by path key");
        set.checkClosed(table);
        OverlaySet copy = set.copy();
        copy.remove("src/minusone/Badge.tsx");
        rejects("HOTPATCH_DEP_UNKNOWN", () -> copy.checkClosed(table));
        eq(3, set.size(), "copy is independent");
        OverlaySet restored = OverlaySet.fromJson(new JSONObject(set.toJson().toString()));
        check(Arrays.equals(set.render(), restored.render()), "persisted set renders identically");
        eq(set.newModuleId("src/minusone/Badge.tsx"), restored.newModuleId("src/minusone/Badge.tsx"), "new id persisted");
        set.clear();
        check(set.isEmpty() && set.render().length == 0, "cleared");
        try { set.put("x", "console.log(1)"); throw new AssertionError("non-definition accepted"); }
        catch (IllegalArgumentException expected) { checks++; }
    }

    // ------------------------------------------------------------------------------------------ ② signer

    static HotPatchSigner testSigner() throws Exception {
        byte[] seed = MessageDigest.getInstance("SHA-256").digest("haipro.liveos-hotpatch.test-key/1".getBytes(StandardCharsets.US_ASCII));
        byte[] pkcs8 = new byte[48];
        System.arraycopy(HotPatchSigner.hexBytes("302e020100300506032b657004220420"), 0, pkcs8, 0, 16);
        System.arraycopy(seed, 0, pkcs8, 16, 32);
        PrivateKey key = KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
        return new HotPatchSigner(key, HotPatchSigner.publicFromPkcs8(pkcs8));
    }

    static void signerGolden() throws Exception {
        HotPatchSigner signer = testSigner();
        JSONObject trust = new JSONObject(read(fx("trust.json")));
        JSONObject anchor = trust.getJSONArray("keys").getJSONObject(0);
        eq(anchor.getString("spki"), Base64.getEncoder().encodeToString(signer.spki()), "RFC 8032 public key == openssl's");
        eq(anchor.getString("keyId"), signer.keyId(), "keyId");
        JSONObject vectors = new JSONObject(read(fx("vectors.json")));
        long createdAt = vectors.getLong("createdAt");
        EvolveKit kit = EvolveKit.open(fx("kit"));
        byte[] overlay = bytes(fx("expected/overlay.hbc"));
        JSONObject ov = vectors.getJSONObject("overlay"), rs = vectors.getJSONObject("reset");
        eq(read(fx("signed/overlay/payload.json")), HotPatchSigner.overlayPayload("hp-fixture-base", kit.vendor, kit.app, overlay,
                ov.getString("buildId"), ov.getLong("rollbackIndex"), createdAt), "v3 payload bytes == build_overlay_payload");
        eq(read(fx("signed/reset/payload.json")), HotPatchSigner.basePayload("hp-fixture-base", kit.vendor, kit.app, rs.getString("buildId"),
                rs.getLong("rollbackIndex"), createdAt), "v2 payload bytes == build_split_payload");
        check(Arrays.equals(bytes(fx("signed/overlay/manifest.json")), signer.signOverlayManifest("hp-fixture-base", kit.vendor, kit.app, overlay,
                ov.getString("buildId"), ov.getLong("rollbackIndex"), createdAt)), "v3 manifest bytes == hot-bundle-publish.py");
        check(Arrays.equals(bytes(fx("signed/reset/manifest.json")), signer.signBaseManifest("hp-fixture-base", kit.vendor, kit.app,
                rs.getString("buildId"), rs.getLong("rollbackIndex"), createdAt)), "v2 manifest bytes == hot-bundle-publish.py");
        rejects("HOTPATCH_BUILD_ID_INVALID", () -> HotPatchSigner.overlayPayload("hp-fixture-base", kit.vendor, kit.app, overlay, "hp-fixture-base", 2, 1));
        rejects("HOTPATCH_BUILD_ID_INVALID", () -> HotPatchSigner.overlayPayload("hp-fixture-base", kit.vendor, kit.app, overlay, "bad id", 2, 1));
        rejects("HOTPATCH_OVERLAY_TOO_LARGE", () -> HotPatchSigner.overlayPayload("hp-fixture-base", kit.vendor, kit.app, new byte[0], "x1", 2, 1));
        eq("\"a\\u00e9\\u007f\\n\\\"\"", HotPatchSigner.PyJson.quote("aé\u007f\n\""), "Python ensure_ascii quoting");
    }

    static void keyDerivationMatchesJca() throws Exception {
        for (int n = 0; n < 8; n++) {
            KeyPair pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            byte[] pkcs8 = pair.getPrivate().getEncoded();
            if (pkcs8.length != 48) continue;
            check(Arrays.equals(pair.getPublic().getEncoded(), HotPatchSigner.publicFromPkcs8(pkcs8)), "derived public key == JCA");
        }
        byte[][] generated = HotPatchSigner.generate();
        check(generated[1].length == 44, "SPKI length");
    }

    static void deviceKeyFile() throws Exception {
        File keys = new File(Files.createTempDirectory("hotpatch-keys").toFile(), "keys");
        check(HotPatchSigner.loadOrCreate(keys, false) == null, "no key without create");
        HotPatchSigner created = HotPatchSigner.loadOrCreate(keys, true);
        File pk8 = new File(keys, HotPatchSigner.KEY_FILE);
        eq("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(pk8.toPath())), "device key mode");
        eq("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(keys.toPath())), "keys dir mode");
        eq(created.keyId(), HotPatchSigner.loadOrCreate(keys, false).keyId(), "reload gives the same key");
        new File(keys, HotPatchSigner.PUBLIC_FILE).delete();
        eq(created.keyId(), HotPatchSigner.loadOrCreate(keys, false).keyId(), "public half re-derived when missing");
        File linked = new File(keys.getParentFile(), "linked");
        Files.createSymbolicLink(linked.toPath(), keys.toPath());
        rejects("HOTPATCH_KEY_INVALID", () -> HotPatchSigner.loadOrCreate(linked, false));
        check(!Files.readString(pk8.toPath(), StandardCharsets.ISO_8859_1).contains("PRIVATE"), "raw PKCS#8, never PEM text in logs");
    }

    // ------------------------------------------------------------------------------------------ delivery

    static final class RecordingFs extends HotInboxDelivery.NioFs {
        final List<String> adopted = new ArrayList<>();
        @Override public HotInboxDelivery.Owner owner(File path) throws Exception {
            super.owner(path);
            return new HotInboxDelivery.Owner(10123, 10123, "u:object_r:app_data_file:s0:c123,c256");
        }
        @Override synchronized void adopted(File file, HotInboxDelivery.Owner owner, int mode) {
            check(owner.uid == 10123 && owner.label.startsWith("u:object_r:app_data_file"), "owner and label of the inbox");
            adopted.add(file.getName() + ":" + Integer.toOctalString(mode));
        }
        @Override public byte[] readOwned(File file, HotInboxDelivery.Owner owner, int max) throws Exception {
            return super.readOwned(file, new HotInboxDelivery.Owner(-1, -1, null), max);
        }
    }

    static File fakeApp() throws Exception {
        File app = Files.createTempDirectory("hotpatch-app").toFile();
        new File(app, "files/hot_inbox").mkdirs();
        return app;
    }

    private static OnDeviceHotPatchService.Config authorConfig(File root) {
        var config = new OnDeviceHotPatchService.Config();
        config.evolveRoot = new File(root, "evolve");
        config.appData = new File(root, "app");
        config.trustFile = new File(root, "trust.json");
        config.fs = new HotInboxDelivery.NioFs();
        return config;
    }

    /** Terminate a separate JVM to ensure neither delivery nor caller finally blocks run. */
    private static void interruptAuthor(File root, String fault) throws Exception {
        var config = authorConfig(root);
        File inbox = new File(config.appData, "files/hot_inbox");
        config.fs = new HotInboxDelivery.NioFs() {
            @Override public void create(File f, byte[] data, HotInboxDelivery.Owner owner, int mode) throws Exception {
                if (f.getName().startsWith(".author-") && f.getName().endsWith("-" + fault)) Runtime.getRuntime().halt(73);
                super.create(f, data, owner, mode);
            }
        };
        var fence = new HotInboxDelivery.AuthorFence(() -> {
            if ("linked".equals(fault) && new File(inbox, ".atomic").exists()) Runtime.getRuntime().halt(73);
            return false;
        });
        new OnDeviceHotPatchService(config).applyAuthor(new JSONObject().put("waitMs", 0)
                .put("modules", modules(read(fx("edits/feed-color.module.js")))), "test-author", fence);
    }

    private static void authorRestart() throws Exception {
        for (String phase : List.of("overlay.hbc", ".atomic", "layer-only", "linked", "foreign", "modified",
                "legacy", "other-part", "manifest.json", "wake")) {
            File root = Files.createTempDirectory("author-restart").toFile();
            var config = authorConfig(root);
            File inbox = new File(config.appData, "files/hot_inbox");
            Files.createDirectories(inbox.toPath());
            new FakeTakuAgent(config.appData, config.trustFile);
            var first = new OnDeviceHotPatchService(config);
            first.enable();
            first.installKit(fx("kit.zip").getPath());
            String haltAt = List.of("overlay.hbc", ".atomic", "manifest.json", "wake").contains(phase) ? phase : "linked";
            Process child = new ProcessBuilder(new File(System.getProperty("java.home"), "bin/java").getPath(),
                    "-cp", System.getProperty("java.class.path"), HotPatchHostTest.class.getName(), "halt-author",
                    root.getPath(), haltAt).inheritIO().start();
            try {
                check(child.waitFor(20, java.util.concurrent.TimeUnit.SECONDS), "author process exited");
                eq(73, child.exitValue(), "fault point " + phase);
            } finally { child.destroyForcibly(); }
            JSONObject state = new JSONObject(read(new File(first.workDir(), "state.json")));
            String id = state.getJSONObject("pending").getString("buildId");
            JSONObject query = new JSONObject().put("receiptBuildId", id);
            File marker = new File(inbox, ".atomic"), layer = new File(inbox, "overlay.hbc");
            if ("layer-only".equals(phase)) Files.delete(marker.toPath()); // only the first hard link survives
            if ("modified".equals(phase)) Files.writeString(layer.toPath(), "changed bytes on the same inode");
            if ("other-part".equals(phase)) Files.writeString(inbox.toPath().resolve("external.part"), "in flight");
            if ("legacy".equals(phase)) {
                state.getJSONObject("pending").remove("authorStagingV1");
                Files.writeString(new File(first.workDir(), "state.json").toPath(), state.toString());
            }
            if ("foreign".equals(phase)) {
                byte[] identical = bytes(marker);
                Files.delete(marker.toPath());
                Files.write(marker.toPath(), identical);
            }
            if ("wake".equals(phase)) {
                // Android removes the envelope and layers before persisting its receipt.
                Files.delete(new File(inbox, "manifest.json").toPath());
                Files.delete(layer.toPath());
            }
            var restarted = new OnDeviceHotPatchService(config);
            JSONObject status = restarted.status(query);
            if (List.of("linked", "layer-only", ".atomic", "overlay.hbc").contains(phase)) {
                check(status.isNull("pendingBuildId"), "unpublished author intent recovered after " + phase);
                eq("rejected", status.getJSONObject("receipt").getString("outcome"), "unpublished is not committed");
                eq("HOTPATCH_NOT_PUBLISHED", status.getJSONObject("receipt").getString("code"), "interrupted before publish");
                eq("hp-fixture-base", status.getJSONObject("effective").getString("buildId"), "effective remains old");
                check(!layer.exists() && !marker.exists(), "no stranded public layer or marker");
                check(inbox.listFiles((dir, name) -> name.startsWith(".author-")).length == 0, "private staging retired");
                check(new OnDeviceHotPatchService(config).status(query).isNull("pendingBuildId"), "durable recovery");
            } else {
                eq(id, status.getString("pendingBuildId"), "cannot rule out delivery or foreign writer " + phase);
                eq("pending", status.getJSONObject("receipt").getString("outcome"), "no false refusal");
                check(marker.exists() && ("wake".equals(phase) || layer.exists()), "do not clear uncertain files");
                if ("modified".equals(phase)) eq("changed bytes on the same inode", read(layer), "tampered payload preserved");
                if ("other-part".equals(phase)) eq("in flight", read(new File(inbox, "external.part")), "foreign part preserved");
            }
            check(!new File(inbox, "manifest.json").exists(), "never republish");
            if ("linked".equals(phase)) {
                JSONObject retry = restarted.applyAuthor(new JSONObject().put("waitMs", 0)
                        .put("modules", modules(read(fx("edits/feed-color.module.js")))), "explicit-new-request",
                        new HotInboxDelivery.AuthorFence(() -> false));
                check(!id.equals(retry.getString("buildId")) && retry.getLong("rollbackIndex") > state.getLong("rollbackIndex"),
                        "explicit new attempt receives fresh build identity and index");
            }
        }
    }

    static void deliveryProtocol() throws Exception {
        File app = fakeApp();
        RecordingFs fs = new RecordingFs();
        HotInboxDelivery delivery = new HotInboxDelivery(app, fs);
        byte[] manifest = bytes(fx("signed/overlay/manifest.json"));
        byte[] overlay = bytes(fx("expected/overlay.hbc"));
        HotInboxDelivery.Result result = delivery.deliver(overlay, manifest, 0);
        eq("hp-2-fixture", result.buildId, "buildId read from the manifest");
        eq("pending", result.outcome, "no wait → pending");
        eq(List.of("overlay.hbc.part:600", ".atomic.part:600", "manifest.json.part:600"), fs.adopted, "layers, marker, manifest last; adopted before rename");
        File inbox = delivery.inbox();
        eq(HotPatchSigner.sha256Hex(manifest), read(new File(inbox, ".atomic")), ".atomic = SHA-256 of the manifest");
        check(Arrays.equals(overlay, bytes(new File(inbox, "overlay.hbc"))), "overlay delivered");
        String[] names = inbox.list();
        Arrays.sort(names);
        eq("[.atomic, manifest.json, overlay.hbc]", Arrays.toString(names), "no .part left behind");
        // An unconsumed atomic delivery is superseded; an adb push in progress is not touched.
        delivery.deliver(overlay, bytes(fx("signed/reset/manifest.json")).length > 0 ? manifest : manifest, 0);
        Files.delete(new File(inbox, ".atomic").toPath());
        rejects("HOTPATCH_INBOX_BUSY", () -> delivery.deliver(overlay, manifest, 0));
        check(new File(inbox, "manifest.json").isFile(), "foreign push left alone");
        for (File f : inbox.listFiles()) f.delete();
        // Back to base: a copy of the app's own app.hbc triggers staging (an inbox with only a manifest is ignored);
        // never a hard link (root would then chown the slot's inode) and never read through a link.
        File slotApp = new File(app, "files/hot_slots/slot_a/app.hbc");
        slotApp.getParentFile().mkdirs();
        Files.write(slotApp.toPath(), bytes(fx("base/app.hbc")));
        delivery.deliver(null, slotApp, bytes(fx("signed/reset/manifest.json")), 0);
        check(Arrays.equals(bytes(slotApp), bytes(new File(inbox, "app.hbc"))) && !Files.isSameFile(slotApp.toPath(), new File(inbox, "app.hbc").toPath()),
                "reset trigger is a fresh copy");
        for (File f : inbox.listFiles()) f.delete();
        // Root-in-the-app's-directory attacks (the app's JS can write its files dir): a link planted at a .part name
        // or as the slot's app.hbc is never followed.
        File victim = new File(Files.createTempDirectory("hotpatch-victim").toFile(), "trust.json");
        Files.write(victim.toPath(), "root-only".getBytes(StandardCharsets.UTF_8));
        Files.createSymbolicLink(new File(inbox, "overlay.hbc.part").toPath(), victim.toPath());
        Files.createSymbolicLink(new File(inbox, "manifest.json.part").toPath(), victim.toPath());
        delivery.deliver(overlay, manifest, 0);
        eq("root-only", read(victim), "planted .part link not written through");
        check(!Files.isSymbolicLink(new File(inbox, "overlay.hbc").toPath()), "delivered file is a regular file");
        for (File f : inbox.listFiles()) f.delete();
        Files.delete(slotApp.toPath());
        Files.createSymbolicLink(slotApp.toPath(), victim.toPath());
        try { delivery.deliver(null, slotApp, bytes(fx("signed/reset/manifest.json")), 0); throw new AssertionError("linked app.hbc read"); }
        catch (java.io.IOException expected) { checks++; }
        check(!new File(inbox, "app.hbc").exists(), "nothing of the link target delivered");
        File linkedInbox = new File(fakeApp(), "files/hot_inbox");
        EvolveKit.deleteTree(linkedInbox);
        Files.createSymbolicLink(linkedInbox.toPath(), inbox.toPath());
        rejects("HOTPATCH_INBOX_INVALID", () -> new HotInboxDelivery(linkedInbox.getParentFile().getParentFile(), fs).deliver(overlay, manifest, 0));
        rejects("HOTPATCH_APP_MISSING", () -> new HotInboxDelivery(new File(app, "nope"), fs).deliver(overlay, manifest, 0));
    }

    private static final class Factory {
        final File app = fakeApp(), inbox = new File(app, "files/hot_inbox");
        final File vendor = fx("base/vendor.hbc"), layer = fx("base/app.hbc");
        final String id = "factory-" + "e".repeat(48);
        final HotPatchSigner signer = HotPatchSigner.loadOrCreate(Files.createTempDirectory("fixture-key").toFile(), true);
        final File state = new File(app, "files/hot_slots/active_slot.json");
        Factory() throws Exception {
            Files.createDirectories(state.getParentFile().toPath());
            Files.writeString(state.toPath(), new JSONObject().put("schema", "haipro.hot-slots/1").put("active", "builtin")
                    .put("status", "COMMITTED").put("rollbackFloor", 0).put("slots", new JSONObject()).toString());
        }
        File at(String file) { return new File(inbox, file); }
        HotPatchSigner.LayerRef ref(File file) throws Exception {
            return new HotPatchSigner.LayerRef(HotPatchSigner.sha256Hex(bytes(file)), file.length());
        }
        byte[] signed(long createdAt) throws Exception { return signer.signFactoryManifest(id, ref(vendor), ref(layer), 1, createdAt); }
        HotInboxDelivery.Result send(HotInboxDelivery.Fs fs, long createdAt) throws Exception {
            return new HotInboxDelivery(app, fs).deliverFactory(vendor, layer, signed(createdAt), 0);
        }
        void interruptBefore(String next) throws Exception {
            HotInboxDelivery.NioFs fs = new HotInboxDelivery.NioFs() {
                @Override public void create(File file, byte[] data, HotInboxDelivery.Owner owner, int mode) throws Exception {
                    super.create(file, data, owner, mode);
                    if (file.getName().endsWith(next + ".tmp")) throw new java.io.IOException("injected stop");
                }
            };
            try { send(fs, 100); throw new AssertionError("missed injection " + next); }
            catch (java.io.IOException injected) { eq("injected stop", injected.getMessage(), "fault point"); }
            check(!at("manifest.json").exists(), "no trigger on partial transfer");
        }
    }

    static void factoryProtocol() throws Exception {
        RecordingFs fs = new RecordingFs();
        for (String name : List.of("manifest.json.part", ".atomic.part", ".atomic", "app.hbc.part", "vendor.hbc", "app.hbc",
                "overlay.hbc", "third-party.part")) {
            Factory f = new Factory();
            Files.writeString(f.at(name).toPath(), "in flight");
            rejects("HOTPATCH_INBOX_BUSY", () -> f.send(fs, 100));
            eq("in flight", read(f.at(name)), "unrelated publisher preserved " + name);
            eq(1, f.inbox.list().length, "no writes before checking the entire inbox");
        }
        for (String next : List.of("vendor.hbc", "app.hbc", ".atomic", "manifest.json")) {
            Factory f = new Factory();
            f.interruptBefore(next);
            eq("pending", f.send(fs, 101).outcome, "restart resumes interrupted " + next);
            check(Arrays.equals(bytes(f.vendor), bytes(f.at("vendor.hbc"))) && Arrays.equals(bytes(f.layer), bytes(f.at("app.hbc"))),
                    "exact factory layers");
            check(Arrays.equals(f.signed(101), bytes(f.at("manifest.json"))), "new signature only");
            eq(HotPatchSigner.sha256Hex(f.signed(101)), read(f.at(".atomic")), "new atomic marker");
            rejects("HOTPATCH_INBOX_BUSY", () -> f.send(fs, 102));
            check(Arrays.equals(f.signed(101), bytes(f.at("manifest.json"))), "no replay before consumption");
        }
        Factory replaced = new Factory();
        replaced.interruptBefore("app.hbc");
        Files.delete(replaced.at("vendor.hbc").toPath());
        Files.copy(replaced.vendor.toPath(), replaced.at("vendor.hbc").toPath());
        rejects("HOTPATCH_INBOX_BUSY", () -> replaced.send(fs, 102));
        check(!replaced.at("app.hbc").exists(), "an identical layer from a different writer is not ours");
        Factory modified = new Factory();
        modified.interruptBefore(".atomic");
        Files.writeString(modified.at("app.hbc").toPath(), "other");
        rejects("HOTPATCH_INBOX_BUSY", () -> modified.send(fs, 103));
        eq("other", read(modified.at("app.hbc")), "partial ownership alone never authorizes modified bytes");
        Factory raced = new Factory();
        rejects("HOTPATCH_INBOX_BUSY", () -> raced.send(new HotInboxDelivery.NioFs() {
            @Override void adopted(File file, HotInboxDelivery.Owner owner, int mode) throws Exception {
                if (file.getName().endsWith("manifest.json.tmp")) Files.writeString(raced.at("manifest.json").toPath(), "other");
            }
        }, 105));
        eq("other", read(raced.at("manifest.json")), "a concurrently placed manifest is never replaced");
        Factory quarantined = new Factory();
        rejects("HOTPATCH_QUARANTINED", () -> quarantined.send(new HotInboxDelivery.NioFs() {
            @Override void adopted(File file, HotInboxDelivery.Owner owner, int mode) throws Exception {
                if (file.getName().endsWith("manifest.json.tmp"))
                    Files.writeString(new File(quarantined.state.getParentFile(), "quarantine.list").toPath(), quarantined.id);
            }
        }, 105));
        check(!quarantined.at("manifest.json").exists(), "new quarantine blocks the final publish");
        Factory linked = new Factory();
        Files.createSymbolicLink(linked.at("manifest.json.part").toPath(), linked.vendor.toPath().toAbsolutePath());
        rejects("HOTPATCH_INBOX_BUSY", () -> linked.send(fs, 106));
        check(Files.isSymbolicLink(linked.at("manifest.json.part").toPath()), "leave linked partial alone");
        Factory rejected = new Factory();
        rejected.send(fs, 105);
        for (String name : List.of("manifest.json", "vendor.hbc", "app.hbc")) Files.delete(rejected.at(name).toPath());
        rejects("HOTPATCH_INBOX_BUSY", () -> rejected.send(fs, 106));
        Files.writeString(rejected.at("last_result.json").toPath(), new JSONObject().put("result", "rejected")
                .put("manifestSha256", "0".repeat(64)).toString());
        rejects("HOTPATCH_INBOX_BUSY", () -> rejected.send(fs, 106));
        Files.writeString(rejected.at("last_result.json").toPath(), new JSONObject().put("result", "rejected")
                .put("manifestSha256", HotPatchSigner.sha256Hex(rejected.signed(105))).toString());
        eq("pending", rejected.send(fs, 106).outcome, "a late exact rejection permits a newly signed attempt");
        check(Arrays.equals(rejected.signed(106), bytes(rejected.at("manifest.json"))), "only use the new envelope");
        Factory committed = new Factory();
        Files.writeString(committed.state.toPath(), new JSONObject(read(committed.state)).put("rollbackFloor", 1).toString());
        rejects("LIVE_BASE_CONFLICT", () -> committed.send(fs, 106));
        eq(0, committed.inbox.list().length, "cannot replay the index of a completed build");
    }

    // ------------------------------------------------------------------------------------------ end to end

    /** TakuAgent stand-in: stages what the inbox gets the way HotBundleSlotManager would decide it. */
    static final class FakeTakuAgent extends Thread {
        final File app;
        final File trust;
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicBoolean paused = new AtomicBoolean(false);
        volatile String rejectNext;
        volatile int seen;
        volatile boolean sawAtomic = true;
        long floor = 1;
        String active = "a";
        final Map<String, JSONObject> records = new HashMap<>();

        FakeTakuAgent(File app, File trust) throws Exception {
            this.app = app;
            this.trust = trust;
            setDaemon(true);
            File slot = new File(app, "files/hot_slots/slot_a");
            slot.mkdirs();
            for (String n : new String[] {"manifest.json", "vendor.hbc", "app.hbc"}) Files.copy(fx("signed/base/" + n).toPath(), new File(slot, n).toPath());
            records.put("a", new JSONObject().put("buildId", "hp-fixture-base").put("rollbackIndex", 1).put("committed", true));
            writeState("COMMITTED");
        }

        File slots() { return new File(app, "files/hot_slots"); }

        void writeState(String status) throws Exception {
            JSONObject slotsJson = new JSONObject();
            for (Map.Entry<String, JSONObject> e : records.entrySet()) slotsJson.put(e.getKey(), e.getValue());
            JSONObject state = new JSONObject().put("schema", "haipro.hot-slots/1").put("seq", seen).put("active", active).put("status", status)
                    .put("lastGood", active).put("pending", JSONObject.NULL).put("rollbackFloor", floor).put("slots", slotsJson);
            HotPatchSigner.writeAtomic(new File(slots(), "active_slot.json"), state.toString().getBytes(StandardCharsets.UTF_8));
        }

        @Override public void run() {
            File inbox = new File(app, "files/hot_inbox");
            while (running.get()) {
                try {
                    File manifest = new File(inbox, "manifest.json");
                    if (!paused.get() && manifest.isFile()) stage(inbox, manifest);
                    Thread.sleep(2);
                } catch (Exception e) {
                    e.printStackTrace();
                    running.set(false);
                }
            }
        }

        void stage(File inbox, File manifestFile) throws Exception {
            byte[] manifest = bytes(manifestFile);
            sawAtomic &= HotPatchSigner.sha256Hex(manifest).equals(read(new File(inbox, ".atomic")).trim());
            JSONObject envelope = new JSONObject(new String(manifest, StandardCharsets.UTF_8));
            JSONObject anchor = new JSONObject(read(trust)).getJSONArray("keys").getJSONObject(new JSONObject(read(trust)).getJSONArray("keys").length() - 1);
            check(HotPatchSigner.verify(Base64.getDecoder().decode(anchor.getString("spki")), envelope.getString("payload").getBytes(StandardCharsets.UTF_8),
                    Base64.getDecoder().decode(envelope.getJSONObject("signature").getString("value"))), "app verifies the device signature");
            JSONObject payload = new JSONObject(envelope.getString("payload"));
            String buildId = payload.getString("buildId");
            long ri = payload.getLong("rollbackIndex");
            seen++;
            JSONObject last;
            File overlay = new File(inbox, "overlay.hbc");
            boolean poison = overlay.isFile() && read(overlay).contains("POISON");
            if (rejectNext != null) {
                last = new JSONObject().put("result", "rejected").put("code", rejectNext).put("detail", "test");
                rejectNext = null;
            } else if (ri < floor) {
                last = new JSONObject().put("result", "rejected").put("code", "ROLLBACK").put("detail", ri + " < " + floor);
            } else if (poison) {
                // Staged, cut, no first frame in 3 s: the watchdog quarantines it and stays on last_good.
                last = new JSONObject().put("result", "staged").put("buildId", buildId);
                Files.write(new File(slots(), "quarantine.list").toPath(), (buildId + "\n").getBytes(StandardCharsets.UTF_8),
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            } else {
                if ("split-hbc-overlay".equals(payload.getString("layout"))) {
                    check(payload.getString("baseBuildId").equals(lineage()), "overlay names the active lineage " + lineage());
                    check(overlay.isFile(), "overlay delivered");
                } else {
                    check(new File(inbox, "app.hbc").isFile(), "v2 back-to-base build carries its app.hbc trigger");
                }
                String target = active.equals("a") ? "b" : "a";
                File slot = new File(slots(), "slot_" + target);
                EvolveKit.deleteTree(slot);
                slot.mkdirs();
                Files.write(new File(slot, "manifest.json").toPath(), manifest);
                Files.copy(fx("base/app.hbc").toPath(), new File(slot, "app.hbc").toPath());
                records.put(target, new JSONObject().put("buildId", buildId).put("rollbackIndex", ri).put("committed", true));
                active = target;
                floor = Math.max(floor, ri);
                writeState("COMMITTED");
                last = new JSONObject().put("result", "staged").put("buildId", buildId);
            }
            last.put("manifestSha256", HotPatchSigner.sha256Hex(manifest));
            for (String n : HotInboxDelivery.LAYER_NAMES) new File(inbox, n).delete();
            manifestFile.delete();
            HotPatchSigner.writeAtomic(new File(inbox, "last_result.json"), last.toString().getBytes(StandardCharsets.UTF_8));
        }

        String lineage() throws Exception {
            JSONObject payload = new JSONObject(new JSONObject(read(new File(slots(), "slot_" + active + "/manifest.json"))).getString("payload"));
            return payload.has("baseBuildId") ? payload.getString("baseBuildId") : payload.getString("buildId");
        }
    }

    static JSONArray modules(String... sources) {
        JSONArray list = new JSONArray();
        for (String s : sources) list.put(new JSONObject().put("source", s));
        return list;
    }

    static void incompleteActivation() throws Exception {
        File dir = Files.createTempDirectory("hotpatch-activation").toFile();
        OnDeviceHotPatchService.Config config = new OnDeviceHotPatchService.Config();
        config.evolveRoot = new File(dir, "evolve");
        config.appData = fakeApp();
        config.fs = new RecordingFs();
        File trust = config.trustFile = new File(dir, "trust.json");
        Files.writeString(trust.toPath(), "not json");
        OnDeviceHotPatchService service = new OnDeviceHotPatchService(config);
        rejects("HOTPATCH_TRUST_MALFORMED", service::enable);
        check(!service.status().getBoolean("enabled"), "creation of a signer alone cannot enable a failed installation");
        OnDeviceHotPatchService restarted = new OnDeviceHotPatchService(config);
        JSONObject failed = restarted.status();
        check(!failed.getBoolean("enabled") && failed.getBoolean("signerPresent")
                && !failed.getBoolean("trustInstalled") && !failed.getBoolean("autoCut"), "incomplete across restart");
        eq("HOTPATCH_TRUST_MALFORMED", failed.getString("activationProblem"), "failure visible to agent");
        eq("not json", read(trust), "query does not repair trust");
        Files.delete(trust.toPath());
        eq("HOTPATCH_TRUST_MISSING", restarted.status().getString("activationProblem"), "missing trust");
        rejects("HOTPATCH_TRUST_MISSING", () -> restarted.reset(100, null));

        File flag = new File(config.appData, "files/hot_slots/auto_cut");
        Files.createDirectories(flag.toPath());
        rejects("HOTPATCH_INBOX_INVALID", restarted::enable);
        JSONObject partial = restarted.status();
        check(partial.getBoolean("trustInstalled") && !partial.getBoolean("autoCut")
                && !partial.getBoolean("enabled"), "directory is not an opt-in flag");
        Files.delete(flag.toPath());
        Files.createSymbolicLink(flag.toPath(), trust.toPath());
        rejects("HOTPATCH_INBOX_INVALID", restarted::enable);
        check(!restarted.status().getBoolean("enabled"), "symbolic link is not opt-in");
        Files.delete(flag.toPath());
        JSONObject repair = restarted.enable();
        check(repair.getBoolean("appRestartNeeded") && !repair.getBoolean("runtimeConfirmed"),
                "repair after trust-only setup cannot assume the running host has loaded it");
        check(restarted.status().getBoolean("enabled"), "repaired configuration");
        Files.delete(flag.toPath());
        eq("HOTPATCH_AUTO_CUT_MISSING", restarted.status().getString("activationProblem"), "opt-out observed without restart");
        check(!flag.exists(), "status must not re-enable auto cut");
        rejects("HOTPATCH_AUTO_CUT_MISSING", () -> restarted.reset(100, null));
        restarted.enable();
        File disabled = new File(flag.getParentFile(), "disabled");
        Files.createFile(disabled.toPath());
        JSONObject blocked = restarted.status();
        check(!blocked.getBoolean("enabled") && !blocked.getBoolean("autoCut"), "rescue overrides auto cut");
        eq("HOTPATCH_DISABLED", blocked.getString("activationProblem"), "report rescue");
        rejects("HOTPATCH_DISABLED", restarted::enable);
        rejects("HOTPATCH_DISABLED", () -> restarted.reset(100, null));
        rejects("HOTPATCH_DISABLED", () -> restarted.apply(modules(read(fx("edits/feed-color.module.js"))), null, "", 100, null));
        check(disabled.exists() && flag.exists(), "commands preserve the rescue switch");
        Files.delete(disabled.toPath());
        restarted.enable();
        JSONObject keys = new JSONObject(read(trust));
        JSONObject device = keys.getJSONArray("keys").getJSONObject(0);
        String saved = device.getString("spki");
        device.put("spki", "AA==");
        Files.writeString(trust.toPath(), keys.toString());
        check(!restarted.status().getBoolean("enabled"), "matching identifier cannot stand in for a usable key");
        rejects("HOTPATCH_TRUST_MALFORMED", restarted::enable);
        device.put("spki", saved);
        device.remove("keyId");
        Files.writeString(trust.toPath(), keys.toString());
        check(restarted.status().getBoolean("enabled"), "derive absent id just like Android");
        check(!restarted.enable().getBoolean("appRestartNeeded"), "no duplicate public key for missing id");
        Files.writeString(trust.toPath(), "{\"schema\":\"haipro.hot-bundle-trust/1\",\"keys\":[]}");
        check(!restarted.status().getBoolean("enabled"), "removed trust observed");
        rejects("HOTPATCH_TRUST_MISSING", () -> restarted.apply(modules(read(fx("edits/feed-color.module.js"))), null, "", 100, null));
    }

    static void endToEnd() throws Exception {
        File root = Files.createTempDirectory("hotpatch-e2e").toFile();
        File app = fakeApp();
        File trust = new File(root, "system_ext/etc/haipro/hot-bundle-trust.json");
        trust.getParentFile().mkdirs();
        String foreign = "{\"schema\":\"haipro.hot-bundle-trust/1\",\"keys\":[{\"keyId\":\"ed25519:def08a7025735c49\",\"spki\":\"MCowBQYDK2VwAyEAkdurnVE0demOF6Shlz0WiaiIu5+Ix/EoYEriy75QXJo=\",\"note\":\"demo\"}],\"comment\":\"kept\"}";
        Files.write(trust.toPath(), foreign.getBytes(StandardCharsets.UTF_8));
        OnDeviceHotPatchService.Config config = new OnDeviceHotPatchService.Config();
        config.evolveRoot = new File(root, "evolve");
        config.appData = app;
        config.trustFile = trust;
        config.fs = new RecordingFs();
        config.epochSeconds = () -> 1796840000L;
        OnDeviceHotPatchService service = new OnDeviceHotPatchService(config);
        FakeTakuAgent taku = new FakeTakuAgent(app, trust);
        taku.start();
        try {
            JSONObject status = service.status();
            check(!status.getBoolean("enabled"), "not enabled before enable");
            rejects("HOTPATCH_NOT_ENABLED", () -> service.apply(modules(read(fx("edits/feed-color.module.js"))), null, "", 2000, null));
            // enable: device key, trust merged (foreign key and fields kept), auto_cut.
            JSONObject enabled = service.enable();
            check(enabled.getBoolean("appRestartNeeded") && enabled.getBoolean("autoCut"), "first enable changes trust and opts in");
            JSONObject merged = new JSONObject(read(trust));
            eq(2, merged.getJSONArray("keys").length(), "foreign key kept + device key");
            eq("demo", merged.getJSONArray("keys").getJSONObject(0).getString("note"), "foreign key's fields kept");
            eq("kept", merged.getString("comment"), "top-level fields kept");
            eq(enabled.getString("keyId"), merged.getJSONArray("keys").getJSONObject(1).getString("keyId"), "device key trusted");
            check(new File(app, "files/hot_slots/auto_cut").isFile(), "auto_cut created");
            check(!service.enable().getBoolean("appRestartNeeded"), "second enable is a no-op");
            rejects("HOTPATCH_NO_KIT", () -> service.apply(modules(read(fx("edits/feed-color.module.js"))), null, "", 2000, null));
            // kit/install: base must be in an app slot.
            JSONObject kit = service.installKit(fx("kit.zip").getPath());
            eq("hp-fixture-base", kit.getString("baseBuildId"), "kit installed");
            eq(7, kit.getInt("modules"), "kit modules");
            JSONObject got = service.moduleGet(new JSONObject().put("key", "src/minusone/Feed.tsx"));
            eq("kit", got.getString("origin"), "origin kit");
            check(service.moduleGet(new JSONObject().put("query", "minusone")).getJSONArray("modules").toString().contains("Feed.tsx"), "module list");
            rejects("HOTPATCH_MODULE_UNKNOWN", () -> service.moduleGet(new JSONObject().put("key", "src/none.ts")));

            // Same base ID and HBC, different linker map between compilation and handoff.
            File alternate = Files.createTempDirectory("other-link-").toFile();
            Files.copy(fx("kit/kit.json").toPath(), new File(alternate, "kit.json").toPath());
            JSONObject remapped = new JSONObject(read(fx("kit/linktable.json")));
            remapped.getJSONObject("ids").put("src/new-lookup.ts", 81111);
            Files.writeString(new File(alternate, "linktable.json").toPath(), remapped.toString());
            String oldLink = EvolveKit.open(alternate).linkDigest();
            String currentLink = EvolveKit.open(fx("kit")).linkDigest();
            check(!oldLink.equals(currentLink), "same base, different link identity");
            JSONObject protectedApply = new JSONObject().put("expectedLinkDigest", oldLink);
            long beforeIndex = service.status().getLong("rollbackIndex");
            rejects("HOTPATCH_REV_CONFLICT", () -> service.apply(modules(read(fx("edits/feed-color.module.js"))),
                    null, "stale", 100, null, protectedApply));
            eq(beforeIndex, service.status().getLong("rollbackIndex"), "no signing/delivery on linker race");
            protectedApply.put("expectedLinkDigest", currentLink);

            // 1. single-module edit → committed.
            JSONObject a1 = service.apply(modules(got.getString("source").replace("'#1B1B1B'", "'#FF5A1F'")), null, "orange", 5000, "agent:t1", protectedApply);
            eq("committed", a1.getString("outcome"), "apply 1 outcome " + a1);
            check(a1.has("commitMs") && a1.getLong("linkMicros") >= 0 && a1.getLong("signMicros") > 0, "timings reported " + a1);
            eq("hp-fixture-base", a1.getString("baseBuildId"), "overlay names the base lineage");
            long ri1 = a1.getLong("rollbackIndex");
            check(ri1 >= 2, "rollbackIndex above the app's floor");
            eq("overlay", service.moduleGet(new JSONObject().put("key", "src/minusone/Feed.tsx")).getString("origin"), "origin overlay after apply");
            TIMINGS.add("e2e apply 1: " + a1);
            // 2. new module + multi-line edit in one batch (the edit requires the new module).
            JSONObject a2 = service.apply(modules(read(fx("edits/app-multiline.module.js")), read(fx("edits/badge-new.module.js"))), null, "badge", 5000, null);
            eq("committed", a2.getString("outcome"), "apply 2 outcome " + a2);
            eq(3, a2.getJSONArray("modules").length(), "cumulative overlay");
            eq(ri1 + 1, a2.getLong("rollbackIndex"), "rollbackIndex = last + 1");
            // 3. poison → rolled back, quarantined; the set stays what was committed.
            JSONObject a3 = service.apply(modules("// @module src/nodeps.ts\n// @factory function(g,r,i,a,m,e,_d)\nthrow new Error('POISON')\n"), null, "poison", 5000, null);
            eq("rolled_back", a3.getString("outcome"), "poison outcome " + a3);
            eq(3, service.status().getJSONObject("overlay").getJSONArray("keys").length(), "rolled-back module is not kept");
            // 3b. the same bytes again: re-signing would give a new buildId, so the broker refuses them by content.
            String poison = "// @module src/nodeps.ts\n// @factory function(g,r,i,a,m,e,_d)\nthrow new Error('POISON')\n";
            int stagedBefore = taku.seen;
            rejects("HOTPATCH_QUARANTINED", () -> service.apply(modules(poison), null, "poison again", 5000, null));
            eq(stagedBefore, taku.seen, "a quarantined overlay is never delivered");
            eq(1, service.status().getInt("quarantined"), "one overlay digest quarantined");
            JSONObject qfile = new JSONObject(read(new File(config.evolveRoot, "work/hotpatch/quarantine.json")));
            eq("haipro.hotpatch-quarantine/1", qfile.getString("schema"), "quarantine file schema");
            eq(a3.getString("buildId"), qfile.getJSONArray("banned").getJSONObject(0).getString("buildId"), "the ban names the rolled-back build");
            rejects("HOTPATCH_QUARANTINED", () -> new OnDeviceHotPatchService(config).apply(modules(poison), null, "", 5000, null));
            // 3c. a poison build that was still pending when apply returned is banned once the app's quarantine.list names it.
            taku.paused.set(true);
            String poison2 = poison.replace("POISON", "POISON two");
            JSONObject p2 = service.apply(modules(poison2), null, "late poison", 100, null);
            eq("pending", p2.getString("outcome"), "app paused → pending " + p2);
            taku.paused.set(false);
            long pdl = System.currentTimeMillis() + 3000;
            while (service.status().getJSONObject("overlay").getBoolean("pending") && System.currentTimeMillis() < pdl) Thread.sleep(5);
            eq("rolled_back", service.status().getJSONObject("last").getString("outcome"), "late poison reconciled as rolled back");
            eq(2, service.status().getInt("quarantined"), "late poison quarantined by content");
            rejects("HOTPATCH_QUARANTINED", () -> service.apply(modules(poison2), null, "", 5000, null));
            eq(3, service.status().getJSONObject("overlay").getJSONArray("keys").length(), "set still the committed one");
            // 4. staging refused → rejected, set unchanged.
            taku.rejectNext = "SAME_BUILD";
            JSONObject a4 = service.apply(modules(read(fx("kit/modules/src%2Funused.ts.module.js"))), null, "", 5000, null);
            eq("rejected", a4.getString("outcome"), "refused staging " + a4);
            eq("SAME_BUILD", a4.getString("code"), "refusal code");
            // 5. remove: unknown key, dependency still needed, then a valid removal.
            rejects("HOTPATCH_REMOVE_UNKNOWN", () -> service.apply(null, new JSONArray().put("src/lazy.ts"), "", 5000, null));
            rejects("HOTPATCH_DEP_UNKNOWN", () -> service.apply(null, new JSONArray().put("src/minusone/Badge.tsx"), "", 5000, null));
            JSONObject a5 = service.apply(null, new JSONArray().put("src/minusone/Feed.tsx"), "undo color", 5000, null);
            eq("committed", a5.getString("outcome"), "removal committed");
            eq(new JSONArray(List.of("src/App.tsx", "src/minusone/Badge.tsx")).toString(), a5.getJSONArray("modules").toString(), "set after removal");
            // 6. pending: the app is not running; the next status reconciles once it is.
            taku.paused.set(true);
            JSONObject a6 = service.apply(modules(read(fx("edits/feed-color.module.js"))), null, "", 150, null);
            eq("pending", a6.getString("outcome"), "app not running → pending");
            check(service.status().getJSONObject("overlay").getBoolean("pending"), "status shows the pending build");
            taku.paused.set(false);
            long deadline = System.currentTimeMillis() + 3000;
            while (service.status().getJSONObject("overlay").getBoolean("pending") && System.currentTimeMillis() < deadline) Thread.sleep(5);
            JSONObject reconciled = service.status();
            check(!reconciled.getJSONObject("overlay").getBoolean("pending"), "pending reconciled");
            eq("committed", reconciled.getJSONObject("last").getString("outcome"), "reconciled outcome");
            eq(3, reconciled.getJSONObject("overlay").getJSONArray("keys").length(), "reconciled set");
            // 7. reset: v2 back to base; the lineage moves to the reset build and the next overlay names it.
            JSONObject reset = service.reset(5000, null);
            eq("committed", reset.getString("outcome"), "reset " + reset);
            eq(0, reset.getInt("overlayBytes"), "reset carries no overlay");
            check(reset.getString("buildId").endsWith("-base"), "reset build id");
            JSONObject a8 = service.apply(modules(read(fx("edits/feed-color.module.js"))), null, "", 5000, null);
            eq("committed", a8.getString("outcome"), "overlay after reset");
            eq(reset.getString("buildId"), a8.getString("baseBuildId"), "overlay after reset names the reset build as its base");
            check(taku.sawAtomic, "every delivery carried a matching .atomic marker");
            // 8. persistence: a new broker process sees the same set, kit and index.
            OnDeviceHotPatchService again = new OnDeviceHotPatchService(config);
            JSONObject after = again.status();
            eq(service.status().getJSONObject("overlay").toString(), after.getJSONObject("overlay").toString(), "state survives a restart");
            eq(a8.getLong("rollbackIndex"), after.getLong("rollbackIndex"), "rollbackIndex survives");
            check(read(new File(config.evolveRoot, "work/hotpatch/journal.ndjson")).split("\n").length >= 7, "journal lines");
            // 9. a different base in the app → the kit no longer applies.
            taku.paused.set(true);
            Files.write(new File(app, "files/hot_slots/slot_a/manifest.json").toPath(), "{}".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(app, "files/hot_slots/slot_b/manifest.json").toPath(), "{}".getBytes(StandardCharsets.UTF_8));
            rejects("HOTPATCH_BASE_MISSING", () -> again.apply(modules(read(fx("edits/feed-color.module.js"))), null, "", 100, null));
            rejects("HOTPATCH_KIT_BASE_MISMATCH", () -> again.installKit(fx("kit.zip").getPath()));
            // Trust file malformed → left untouched.
            Files.write(trust.toPath(), "not json".getBytes(StandardCharsets.UTF_8));
            OnDeviceHotPatchService fresh = new OnDeviceHotPatchService(withRoot(config, new File(root, "evolve2")));
            rejects("HOTPATCH_TRUST_MALFORMED", fresh::enable);
            eq("not json", read(trust), "malformed trust file untouched");
        } finally {
            taku.running.set(false);
            taku.join(1000);
        }
    }

    static OnDeviceHotPatchService.Config withRoot(OnDeviceHotPatchService.Config base, File root) {
        OnDeviceHotPatchService.Config c = new OnDeviceHotPatchService.Config();
        c.evolveRoot = root; c.appData = base.appData; c.trustFile = base.trustFile; c.fs = base.fs; c.epochSeconds = base.epochSeconds;
        return c;
    }

    /** N1. Use the app's raw records to drive missing, late, mismatched and out-of-order verdicts
     * without relying on a race with the host thread scheduler. */
    static void receiptRecovery() throws Exception {
        File root = Files.createTempDirectory("hotpatch-receipts").toFile();
        OnDeviceHotPatchService.Config config = new OnDeviceHotPatchService.Config();
        config.evolveRoot = new File(root, "evolve");
        config.appData = fakeApp();
        config.trustFile = new File(root, "trust.json");
        final AtomicBoolean stopAtPublication = new AtomicBoolean();
        config.fs = new HotInboxDelivery.NioFs() {
            @Override public void rename(File from, File to) throws Exception {
                super.rename(from, to);
                if (to.getName().equals("manifest.json") && stopAtPublication.getAndSet(false)) throw new AssertionError("test process death");
            }
        };
        FakeTakuAgent app = new FakeTakuAgent(config.appData, config.trustFile);
        HotPatchActions family = new HotPatchActions(config);
        OnDeviceHotPatchService service = family.service();
        JSONObject request = new JSONObject().put("effectiveSnapshot", true);
        JSONObject empty = family.control("hotpatch/status", request, null).getJSONObject("effective");
        check(empty.getBoolean("available") && empty.getJSONObject("modules").length() == 0, "no kit and no overlay is the empty state");
        service.enable();
        service.installKit(fx("kit.zip").getPath());
        JSONObject first = service.status(request).getJSONObject("effective");
        eq("hp-fixture-base", first.getString("buildId"), "base committed on the phone");
        eq(1L, first.getLong("rollbackIndex"), "index from the app");
        rejects("HOTPATCH_REV_CONFLICT", () -> family.control("hotpatch/reset",
                new JSONObject().put("expectedEffectiveBuildId", "other"), null));
        JSONArray edit = modules(read(fx("edits/feed-color.module.js")));
        rejects("HOTPATCH_REV_CONFLICT", () -> family.control("hotpatch/apply",
                new JSONObject().put("expectedRollbackIndex", 99).put("modules", edit), null));

        File inbox = new File(config.appData, "files/hot_inbox");
        File manifest = new File(inbox, "manifest.json");
        File result = new File(inbox, "last_result.json");
        stopAtPublication.set(true);
        try {
            service.apply(edit, null, "crash", 0, null);
            throw new AssertionError("expected hook");
        } catch (AssertionError death) {
            eq("test process death", death.getMessage(), "crash between publication and observe");
        }
        String id = HotInboxDelivery.buildIdOf(bytes(manifest));
        request.put("receiptBuildId", id);
        OnDeviceHotPatchService restarted = new OnDeviceHotPatchService(config);
        JSONObject candidate = restarted.status(request);
        eq(id, candidate.getString("pendingBuildId"), "prepared build survived restart");
        eq("pending", candidate.getJSONObject("receipt").getString("outcome"), "pending is not committed");
        eq(0, candidate.getJSONObject("effective").getJSONObject("modules").length(), "pending source absent from effective");
        rejects("HOTPATCH_PENDING", () -> restarted.apply(edit, null, "another", 0, null));
        app.stage(inbox, manifest);
        JSONObject committed = restarted.status(request);
        eq("committed", committed.getJSONObject("receipt").getString("outcome"), "late valid commit");
        eq(id, committed.getJSONObject("effective").getString("buildId"), "observed the exact build");
        eq(edit.getJSONObject(0).getString("source"), committed.getJSONObject("effective").getJSONObject("modules")
                .getString("src/minusone/Feed.tsx"), "committed module content");
        check(!restarted.status().getJSONObject("effective").has("modules"), "ordinary status never includes module source");
        JSONObject oldSlot = app.records.get(app.active);
        String oldActive = app.active;
        JSONObject reset = restarted.reset(0, null);
        JSONObject resetRequest = new JSONObject().put("effectiveSnapshot", true).put("receiptBuildId", reset.getString("buildId"));
        // The app removed the manifest, but hasn't published this build's staging receipt yet.
        Files.delete(manifest.toPath());
        JSONObject rejection = new JSONObject().put("result", "rejected").put("code", "TEST_REJECT");
        for (JSONObject stale : List.of(rejection, new JSONObject(rejection.toString()).put("buildId", id),
                new JSONObject(rejection.toString()).put("buildId", reset.getString("buildId")).put("manifestSha256", "wrong"),
                new JSONObject(rejection.toString()).put("manifestSha256", "wrong"))) {
            Files.writeString(result.toPath(), stale.toString());
            JSONObject observed = restarted.status(resetRequest);
            eq("pending", observed.getJSONObject("receipt").getString("outcome"), "unrelated refusal ignored");
            eq(id, observed.getJSONObject("effective").getString("buildId"), "unconfirmed reset did not promote the empty set");
        }
        Files.writeString(result.toPath(), rejection.put("manifestSha256", reset.getString("manifestSha256")).toString());
        JSONObject refused = restarted.status(resetRequest);
        eq("rejected", refused.getJSONObject("receipt").getString("outcome"), "matched refusal via digest");
        eq("TEST_REJECT", refused.getJSONObject("receipt").getString("code"), "correlated refusal code");
        check(refused.isNull("pendingBuildId"), "rejected build cleared");
        eq("committed", restarted.status(request).getJSONObject("receipt").getString("outcome"), "prior receipt retained");

        JSONObject newer = restarted.apply(modules(read(fx("edits/badge-new.module.js"))), null, "second", 0, null);
        app.stage(inbox, manifest);
        eq(2, restarted.status(request).getJSONObject("effective").getJSONObject("modules").length(), "new module promoted");
        // A process failure well after commit restores the previous, nonempty slot.
        Files.writeString(new File(app.slots(), "quarantine.list").toPath(), newer.getString("buildId") + "\n");
        app.active = oldActive;
        app.writeState("COMMITTED");
        OnDeviceHotPatchService recovered = new OnDeviceHotPatchService(config);
        JSONObject late = recovered.status(new JSONObject().put("effectiveSnapshot", true).put("receiptBuildId", newer.getString("buildId")));
        eq("rolled_back", late.getJSONObject("receipt").getString("outcome"), "post-commit quarantine changes persisted verdict");
        eq(1, late.getJSONObject("effective").getJSONObject("modules").length(), "previous overlay source recovered");
        eq(id, late.getJSONObject("effective").getString("buildId"), "previous build recovered");
        eq(oldSlot.getLong("rollbackIndex"), late.getJSONObject("effective").getLong("rollbackIndex"), "prior slot index, not the higher floor");
        oldSlot.put("buildId", "different");
        app.writeState("COMMITTED");
        JSONObject unknown = recovered.status(request).getJSONObject("effective");
        check(!unknown.getBoolean("available") && !unknown.has("modules"), "slot/manifest mismatch is unknown, never empty");
    }

    static void familySeam() throws Exception {
        File root = Files.createTempDirectory("hotpatch-family").toFile();
        System.setProperty("haipro.evolve.root", new File(root, "evolve").getPath());
        System.setProperty("haipro.hotpatch.appData", fakeApp().getPath());
        System.setProperty("haipro.hotpatch.trustFile", new File(root, "trust.json").getPath());
        LiveOsFamilies.resetForTest();
        LiveOsFamilies.install(root);
        check(LiveOsFamilies.installed().contains("hotpatch/"), "HotPatchActions loads through the seam");
        JSONObject status = LiveOsFamilies.dispatch("hotpatch/status", new JSONObject(), "conv-1");
        check(!status.getBoolean("enabled") && status.isNull("kit"), "status through the family");
        try { LiveOsFamilies.dispatch("hotpatch/kit/install", new JSONObject(), null); throw new AssertionError("no path accepted"); }
        catch (HotPatchRejected expected) { eq("HOTPATCH_ARG_INVALID", expected.code, "missing path"); }
        try { LiveOsFamilies.dispatch("policy/list", new JSONObject(), null); throw new AssertionError("policy family should be absent"); }
        catch (IllegalStateException expected) { eq(LiveOsFamilies.UNAVAILABLE, expected.getMessage(), "other families unaffected"); }
        LiveOsFamilies.resetForTest();
    }

    /** Optional: HAIPRO_REAL_KIT + HAIPRO_REAL_APP_JS (a real split build) → every module links back to app.js. */
    static void realBase() throws Exception {
        String kitDir = System.getenv("HAIPRO_REAL_KIT"), appJs = System.getenv("HAIPRO_REAL_APP_JS");
        if (kitDir == null || appJs == null) return;
        EvolveKit kit = EvolveKit.open(new File(kitDir));
        Map<Long, String> lines = new HashMap<>();
        for (String line : read(new File(appJs)).split("\n")) if (line.startsWith("__d(")) {
            int tail = line.lastIndexOf("},");
            lines.put(Long.parseLong(line.substring(tail + 2, line.indexOf(",[", tail))), line);
        }
        int n = 0;
        long t0 = System.nanoTime();
        for (Map.Entry<String, Long> e : kit.table.ids.entrySet()) {
            String source = kit.moduleSource(e.getKey());
            if (source == null) continue;
            eq(lines.get(e.getValue()), MicroLinker.link(source, kit.table).definition, "real round trip " + e.getKey());
            n++;
        }
        eq(kit.modules, n, "real kit modules");
        TIMINGS.add("real base: " + n + " modules linked back byte-exact in " + (System.nanoTime() - t0) / 1_000_000 + " ms (Java)");
    }

    static void microBench() throws Exception {
        EvolveKit kit = EvolveKit.open(System.getenv("HAIPRO_REAL_KIT") != null ? new File(System.getenv("HAIPRO_REAL_KIT")) : fx("kit"));
        String key = kit.moduleSource("src/minusone/MinusOneChatRoot.tsx") != null ? "src/minusone/MinusOneChatRoot.tsx"
                : kit.moduleSource("src/minusone/MinusOneFeedRoot.tsx") != null ? "src/minusone/MinusOneFeedRoot.tsx" : "src/minusone/Feed.tsx";
        String source = kit.moduleSource(key);
        HotPatchSigner signer = testSigner();
        long[] link = new long[400], sign = new long[400];
        for (int n = 0; n < link.length; n++) {
            long t0 = System.nanoTime();
            OverlaySet set = new OverlaySet(kit.baseBuildId);
            MicroLinker.Linked linked = MicroLinker.link(source, kit.table, set);
            set.put(key, new OverlaySet.Entry(source, linked));
            byte[] overlay = set.render();
            long t1 = System.nanoTime();
            signer.signOverlayManifest(kit.baseBuildId, kit.vendor, kit.app, overlay, "hp-" + (n + 2) + "-bench", n + 2, 1796840000L);
            long t2 = System.nanoTime();
            link[n] = (t1 - t0) / 1000;
            sign[n] = (t2 - t1) / 1000;
        }
        long[] l = Arrays.copyOfRange(link, 100, 400), s = Arrays.copyOfRange(sign, 100, 400);
        Arrays.sort(l);
        Arrays.sort(s);
        TIMINGS.add("host JVM " + key + " (" + source.length() + " chars), n=300 after warm-up: link+render p50 " + l[150] + " µs p95 " + l[285]
                + " µs; sign p50 " + s[150] + " µs p95 " + s[285] + " µs");
    }
}
