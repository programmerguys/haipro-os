// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.json.JSONObject;

import static org.agentos.lab.LiveUiHostTest.*;

/** Factory source recovery uses the real Broker methods but no actual device, model or active slot. */
final class LiveBaseProvisionTest {
    private LiveBaseProvisionTest() {}

    /** Prove the Binder-derived UID is checked before entering either branch, even with a valid body. */
    static final class Probe implements LiveOsFamilies.Family, LiveOsFamilies.InstalledBase {
        int calls;
        Probe(File ignored) {}
        public JSONObject control(String action, JSONObject spec, String caller) {
            throw new AssertionError("factory provisioning must not be reachable through ordinary family dispatch");
        }
        public JSONObject installedBase(File apk, String mode, JSONObject runtime) throws Exception {
            calls++;
            return new JSONObject().put("mode", mode);
        }
    }

    static void run() throws Exception {
        Path root = Files.createTempDirectory("live-ui-provision-");
        try {
            identity(root.toFile());
            String path = System.getenv("HAIPRO_REAL_BASE_APK");
            if (path == null || path.isEmpty()) {
                System.out.println("Set HAIPRO_REAL_BASE_APK to exercise source recovery with a factory APK");
                return;
            }
            try (LiveBaseArchive base = LiveBaseArchive.open(new File(path), root.resolve("verified").toFile())) {
                resume(root.resolve("source"), base);
                System.out.println("LiveBaseProvisionTest: source recovery and integrity passed for " + base.baseBuildId);
            }
        } finally {
            EvolveKit.deleteTree(root.toFile());
        }
    }

    private static void identity(File root) throws Exception {
        LiveOsFamilies.resetForTest();
        try {
            LiveOsFamilies.resolver = name -> {
                if ("LiveUiActions".equals(name)) return Probe.class;
                throw new ClassNotFoundException(name);
            };
            LiveOsFamilies.install(root);
            Probe target = (Probe) LiveOsFamilies.installedFamily("liveui/");
            for (String mode : List.of("bootstrap", "trust")) {
                JSONObject input = new JSONObject().put("mode", mode).put("apk", "unit.apk")
                        .put("runtime", new JSONObject()).put("uid", 1000);
                int before = target.calls;
                for (int uid : new int[]{-1, 0, 2000, 10000, 10001, 101000}) {
                    try {
                        LiveOsFamilies.installedBase(uid, input);
                        throw new AssertionError("non-system uid reached factory " + uid);
                    } catch (SecurityException denied) {
                        eq("PERMISSION_DENIED", denied.getMessage(), "only system can vouch for the installed APK");
                    }
                }
                eq(before, target.calls, "non-system requests never reached the installer");
                eq(mode, LiveOsFamilies.installedBase(1000, input).getString("mode"), "trusted request routed");
                eq(before + 1, target.calls, "trusted request ran once");
            }
        } finally {
            LiveOsFamilies.resetForTest();
        }
    }

    private static void resume(Path root, LiveBaseArchive base) throws Exception {
        LiveUiActions.Config config = new LiveUiActions.Config();
        config.root = Files.createDirectory(root).toFile();
        Path intent = root.resolve("factory.pending");
        LiveUiActions first = new LiveUiActions(config);

        // Foreign intent survives even if no workspace or state has been created.
        String other = "f".repeat(64);
        Files.writeString(intent, other);
        rejects("LIVE_BASE_CONFLICT", () -> first.installFactorySource(base, intent.toFile()));
        eq(other, Files.readString(intent), "foreign intent retained");
        check(!first.stateFile().exists() && !first.workspaceDir().exists(), "foreign intent published nothing");

        // A failure before unpack finishes can be retried without touching another workspace.
        Files.writeString(intent, base.archiveDigest);
        Path unavailable = base.liveui.toPath().resolveSibling("quarantined-by-test.zip");
        Files.move(base.liveui.toPath(), unavailable);
        try {
            rejects("LIVE_UI_ARG_INVALID", () -> first.installFactorySource(base, intent.toFile()));
            check(!first.stateFile().exists() && !first.workspaceDir().exists(), "missing kit published nothing");
            eq(base.archiveDigest, Files.readString(intent), "failed attempt retains intent");
        } finally {
            Files.move(unavailable, base.liveui.toPath());
        }
        first.installFactorySource(base, intent.toFile());
        check(!Files.exists(intent), "success clears intent");
        JSONObject before = new JSONObject(read(first.stateFile()));
        eq(base.baseBuildId, before.getString("kit"), "persisted correct factory id");
        Path installed = first.kitsDir().toPath().resolve(base.baseBuildId);
        Path manifest = installed.resolve(LiveUiKit.MANIFEST);
        byte[] original = Files.readAllBytes(manifest);
        eq(base.sourceManifestSha, HotPatchSigner.sha256Hex(original), "installed manifest equals verified APK bytes");
        String sourcePath = new JSONObject(Files.readString(manifest)).getJSONArray("files").getJSONObject(0).getString("path");
        Path workspaceSource = first.workspaceDir().toPath().resolve(sourcePath);
        byte[] baseline = Files.readAllBytes(workspaceSource);

        // Cut between publishing the clean tree and writing state.json. A modified tree blocks
        // adoption and stays intact, while the exact factory copy can resume.
        Files.delete(first.stateFile().toPath());
        Files.writeString(intent, base.archiveDigest);
        Files.writeString(workspaceSource, "owner draft");
        LiveUiActions interrupted = new LiveUiActions(config);
        rejects("LIVE_BASE_CONFLICT", () -> interrupted.installFactorySource(base, intent.toFile()));
        eq("owner draft", Files.readString(workspaceSource), "preserved interrupted local edit");
        check(!interrupted.stateFile().exists() && Files.exists(intent), "unverified workspace is still unpublished");
        Files.write(workspaceSource, baseline);
        new LiveUiActions(config).installFactorySource(base, intent.toFile());
        check(first.stateFile().isFile() && !Files.exists(intent), "exact previous working tree resumed");

        // Cut after state.json but before clearing the marker. This is already an owner's workspace.
        Files.writeString(intent, base.archiveDigest);
        Files.writeString(workspaceSource, "new local draft");
        String saved = read(first.stateFile());
        LiveUiActions reloaded = new LiveUiActions(config);
        eq(base.baseBuildId, reloaded.list("", true).getString("baseBuildId"), "reopened persisted kit");
        reloaded.installFactorySource(base, intent.toFile());
        check(!Files.exists(intent), "old pending marker reconciled");
        eq(saved, read(reloaded.stateFile()), "repeat provisioning did not rewrite state");
        eq("new local draft", Files.readString(workspaceSource), "repeat provisioning preserved user changes");

        // Corrupt stored baseline and substitute an otherwise parseable manifest for the same build.
        Path installedSource = installed.resolve(sourcePath);
        Files.writeString(installedSource, "corrupt");
        rejects("LIVE_UI_KIT_INVALID", () -> reloaded.installFactorySource(base, intent.toFile()));
        Files.write(installedSource, baseline);
        JSONObject wrong = new JSONObject(Files.readString(manifest));
        wrong.put("generatedAtMs", wrong.getLong("generatedAtMs") + 1);
        Files.writeString(manifest, wrong.toString());
        rejects("LIVE_BASE_MISMATCH", () -> reloaded.installFactorySource(base, intent.toFile()));
        Files.write(manifest, original);
        eq("new local draft", Files.readString(workspaceSource), "failed validation retained user source");
        eq(saved, read(first.stateFile()), "failed validation retained published state");
        check(!root.resolve("archive").toFile().exists(), "factory path never archives existing edits");

        // A power loss can leave zero-length extractor files with a durable, different owner draft.
        // Only the matching installed signed base may supply new immutable tool bytes.
        Files.write(manifest, new byte[0]);
        JSONObject repair = new JSONObject();
        reloaded.repairSource(base, repair);
        check(!repair.getBoolean("workspaceReplaced") && !repair.getBoolean("workspaceMatchesHead"), "draft not adopted");
        eq(base.sourceManifestSha, HotPatchSigner.sha256Hex(Files.readAllBytes(manifest)), "authenticated metadata restored");
        eq("new local draft", Files.readString(workspaceSource), "repair retained local draft");
        eq(saved, read(first.stateFile()), "repair preserved source head metadata");
        Files.writeString(first.stateFile().toPath(), new JSONObject(saved).put("kit", "unrelated").toString());
        rejects("LIVE_BASE_MISMATCH", () -> reloaded.repairSource(base, new JSONObject()));
        eq("new local draft", Files.readString(workspaceSource), "refused repair kept local draft");
        Files.writeString(first.stateFile().toPath(), saved);
    }
}
