package org.agentos.lab;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro hot update: trust settings, signed manifests (HMAC vector shared with flavors/haipro/tests/test_ota.py,
 * Ed25519), tamper / SHA-256 / size / self-test refusals that leave everything untouched, the APK-then-Broker
 * pipeline with backup and atomic swap, the post-restart commit, watchdog / self-check / crash-loop rollback,
 * downgrade protection, and remote push through {@link RemoteNodeBridge} with the result reported back.
 */
public final class HaiproOtaTest {
    private static int checks;
    static final String HEX = "0123456789abcdef";
    /** Test-only secret, the same one test_ota.py uses for the shared vector. */
    static final String SECRET = HEX + HEX;
    static final String VECTOR_PAYLOAD = "{\"schema\":\"haipro.ota-manifest/1\",\"vector\":1}";
    static final String VECTOR_HMAC = "d268fced64cc11bc2af0aeb50bac1ae1b746706f3ebbf13140093a25ba5899f7";
    static final String VECTOR_KEY_ID = "hmac:3eb1bd439947eb76";
    static final String BASE = "https://ota.example.org/haipro";
    static final AtomicLong clock = new AtomicLong(1_800_000_000_000L);

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }
    interface Action { void run() throws Exception; }
    static void rejects(String code, Action action) throws Exception {
        try { action.run(); }
        catch (IllegalArgumentException | IllegalStateException | SecurityException | IOException expected) {
            check(String.valueOf(expected.getMessage()).startsWith(code), "Expected " + code + " but got " + expected.getMessage());
            return;
        }
        throw new AssertionError("Expected rejection " + code);
    }

    /** URL -> bytes. */
    static final class Server implements OtaUpdateManager.Fetcher {
        final Map<String, byte[]> files = new HashMap<>();
        final List<String> fetched = new ArrayList<>();
        public InputStream open(URI url) throws IOException {
            fetched.add(url.toString());
            byte[] body = files.get(url.toString());
            if (body == null) throw new IOException("OTA_HTTP_404");
            return new ByteArrayInputStream(body);
        }
    }

    /** pm, ls -Z, stat, chown/chmod/chcon and app_process against temp files; records every command. */
    static final class Phone implements OtaUpdateManager.Device {
        final File apps;
        final List<List<String>> commands = new ArrayList<>();
        int restarts, halts = -1;
        boolean pmFails, chconFails;
        String pmFailOnContains;
        Phone(File apps) { this.apps = apps; }
        File apk(String pkg) { return new File(new File(apps, pkg), "base.apk"); }
        public OtaUpdateManager.Result exec(List<String> argv, Map<String, String> env, long timeoutMs) throws Exception {
            commands.add(argv);
            String tool = argv.get(0).substring(argv.get(0).lastIndexOf('/') + 1);
            switch (tool) {
                case "pm":
                    if (argv.get(1).equals("path")) return new OtaUpdateManager.Result(0, "package:" + apk(argv.get(2)).getPath() + "\n");
                    String apkPath = argv.get(argv.size() - 1);
                    if (pmFails || (pmFailOnContains != null && apkPath.contains(pmFailOnContains)))
                        return new OtaUpdateManager.Result(1, "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]");
                    byte[] bytes = Files.readAllBytes(new File(apkPath).toPath());
                    String pkg = new String(bytes, StandardCharsets.UTF_8).split("\\|")[0];
                    apk(pkg).getParentFile().mkdirs();
                    Files.write(apk(pkg).toPath(), bytes);
                    return new OtaUpdateManager.Result(0, "Success\n");
                case "ls": return new OtaUpdateManager.Result(0, "u:object_r:system_file:s0 " + argv.get(2) + "\n");
                case "stat": return new OtaUpdateManager.Result(0, "0 0 644\n");
                case "chown": case "chmod": return new OtaUpdateManager.Result(0, "");
                case "chcon": return chconFails ? new OtaUpdateManager.Result(1, "chcon failed") : new OtaUpdateManager.Result(0, "");
                case "app_process": {
                    String jar = new String(Files.readAllBytes(new File(env.get("CLASSPATH")).toPath()), StandardCharsets.UTF_8);
                    return jar.contains("broken") ? new OtaUpdateManager.Result(1, "java.lang.NoClassDefFoundError")
                            : new OtaUpdateManager.Result(0, OtaUpdateManager.SELFTEST_OK + " v1\n");
                }
                default: return new OtaUpdateManager.Result(127, "unknown " + tool);
            }
        }
        public void restartBroker() { restarts++; }
        public void halt(int status) { halts = status; }
    }

    static File root, haipro, live, secretFile;
    static Server server;
    static Phone phone;

    public static void main(String[] args) throws Exception {
        root = Files.createTempDirectory("haipro-ota").toFile();
        try {
            haipro = new File(root, "haipro");
            File framework = new File(root, "system_ext/framework");
            framework.mkdirs();
            live = new File(framework, "agentos-task-broker.jar");
            Files.write(live.toPath(), "broker-v1".getBytes(StandardCharsets.UTF_8));
            secretFile = new File(root, "ota.key");
            Files.write(secretFile.toPath(), (SECRET + "\n").getBytes(StandardCharsets.UTF_8));
            Files.setPosixFilePermissions(secretFile.toPath(), PosixFilePermissions.fromString("rw-------"));
            server = new Server();
            phone = new Phone(new File(root, "apps"));
            sharedVector();
            config();
            refusals();
            fullUpdateAndCommit();
            watchdogRollback();
            selfCheckAndCrashLoop();
            downgrade();
            remotePush();
            ed25519();
            ce04CrashRecoveryNoPermanentBusy();
            ce05AtomicRollbackConsistency();
        } finally {
            HaiproWorkItemsTest.deleteTree(root);
        }
        System.out.println("HaiproOtaTest passed (" + checks + " checks)");
    }

    static OtaUpdateManager manager() throws Exception {
        return new OtaUpdateManager(new File(haipro, "ota"), server, phone, clock::get, Runnable::run, false);
    }

    static JSONObject cfg() throws Exception {
        return new JSONObject().put("alg", "hmac-sha256").put("hmacSecretFile", secretFile.getPath()).put("manifestUrl", BASE + "/manifest.json")
                .put("brokerPath", live.getPath()).put("stagingRoot", new File(root, "staging").getPath())
                .put("backupRoot", new File(root, "backup").getPath());
    }

    /** Publish files and a signed manifest on the fake server, like ota-publish.py does. */
    static JSONObject publish(String gitSha, long createdAt, Map<String, String> contents) throws Exception {
        JSONObject artifacts = new JSONObject();
        for (Map.Entry<String, String> entry : contents.entrySet()) {
            byte[] bytes = entry.getValue().getBytes(StandardCharsets.UTF_8);
            String file = entry.getKey().equals("broker") ? "agentos-task-broker.jar" : entry.getKey() + ".apk";
            server.files.put(BASE + "/" + file, bytes);
            JSONObject a = new JSONObject().put("file", file).put("sha256", OtaUpdateManager.sha256(bytes)).put("size", bytes.length);
            if (OtaUpdateManager.PACKAGES.containsKey(entry.getKey())) a.put("package", OtaUpdateManager.PACKAGES.get(entry.getKey()));
            artifacts.put(entry.getKey(), a);
        }
        String payload = new JSONObject().put("schema", OtaUpdateManager.MANIFEST_SCHEMA).put("flavor", "haipro").put("channel", "haipro")
                .put("gitSha", gitSha).put("version", "test-" + gitSha).put("createdAt", createdAt).put("artifacts", artifacts).toString();
        JSONObject envelope = sign(payload);
        server.files.put(BASE + "/manifest.json", envelope.toString().getBytes(StandardCharsets.UTF_8));
        return envelope;
    }

    static JSONObject sign(String payload) throws Exception {
        return new JSONObject().put("schema", OtaUpdateManager.ENVELOPE_SCHEMA).put("payload", payload)
                .put("signature", new JSONObject().put("alg", "hmac-sha256").put("keyId", VECTOR_KEY_ID)
                        .put("value", OtaUpdateManager.hmac(SECRET.getBytes(StandardCharsets.UTF_8), payload.getBytes(StandardCharsets.UTF_8))));
    }

    static String text(File file) throws Exception { return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8); }

    static void sharedVector() throws Exception {
        check(OtaUpdateManager.hmac(SECRET.getBytes(StandardCharsets.UTF_8), VECTOR_PAYLOAD.getBytes(StandardCharsets.UTF_8)).equals(VECTOR_HMAC),
                "HMAC vector matches test_ota.py");
        check(OtaUpdateManager.keyId(new JSONObject().put("alg", "hmac-sha256").put("hmacSecretFile", secretFile.getPath())).equals(VECTOR_KEY_ID),
                "Key fingerprint matches ota-publish.py");
    }

    static void config() throws Exception {
        OtaUpdateManager ota = manager();
        rejects("OTA_NOT_CONFIGURED", () -> ota.control("ota/check", new JSONObject()));
        check(!ota.control("ota/config", new JSONObject()).getBoolean("configured"), "Unconfigured at first");
        rejects("OTA_SECRET_INLINE_FORBIDDEN", () -> ota.control("ota/config", cfg().put("secret", SECRET)));
        rejects("OTA_ALG_INVALID", () -> ota.control("ota/config", cfg().put("alg", "md5")));
        rejects("OTA_URL_UNTRUSTED", () -> ota.control("ota/config", cfg().put("manifestUrl", "http://mac-mini.example.net:8080/manifest.json")));
        rejects("OTA_URL_INVALID", () -> ota.control("ota/config", cfg().put("manifestUrl", BASE + "/manifest.txt")));
        rejects("OTA_PATH_INVALID", () -> ota.control("ota/config", cfg().put("brokerPath", "/system_ext/../x.jar")));
        rejects("OTA_WATCHDOG_INVALID", () -> ota.control("ota/config", cfg().put("watchdogSeconds", 1)));
        rejects("OTA_PUSH_NODES_INVALID", () -> ota.control("ota/config", cfg().put("pushNodes", new JSONArray().put("Bad Node"))));
        rejects("UNSUPPORTED_PARAMETER", () -> ota.control("ota/config", cfg().put("url", BASE)));
        JSONObject saved = ota.control("ota/config", cfg().put("trustedHosts", new JSONArray().put("mac-mini.example.net")));
        check(saved.getString("keyId").equals(VECTOR_KEY_ID) && !saved.toString().contains(SECRET), "Config shows the fingerprint, never the secret");
        check(!saved.getBoolean("allowRemotePush") && saved.getInt("watchdogSeconds") == 15, "Push off and 15 s watchdog by default");
        check(ota.control("ota/config", new JSONObject().put("manifestUrl", "http://mac-mini.example.net:8080/manifest.json"))
                .getString("manifestUrl").startsWith("http://mac-mini"), "http allowed for a trusted host");
        ota.control("ota/config", new JSONObject().put("manifestUrl", BASE + "/manifest.json"));
        check(ota.control("ota/status", new JSONObject()).getString("state").equals("idle"), "Idle status");
        rejects("UNSUPPORTED_PARAMETER", () -> ota.control("ota/status", new JSONObject().put("x", 1)));
    }

    static void refusals() throws Exception {
        OtaUpdateManager ota = manager();
        JSONObject envelope = publish("aaaaaaa1", 1_000, Map.of("broker", "broker-v2", "assistant", "org.agentos.assistant|v2"));
        JSONObject checked = ota.control("ota/check", new JSONObject());
        check(checked.getBoolean("hasUpdate") && checked.getJSONArray("updates").length() == 2, "Check sees Broker and Assistant updates");
        check(checked.getString("keyId").equals(VECTOR_KEY_ID), "Check names the signing key");

        // Tampered payload, foreign key, other algorithm, unsigned fields.
        JSONObject tampered = new JSONObject(envelope.toString()).put("payload", envelope.getString("payload").replace("broker-v2", "x").replace("aaaaaaa1", "bbbbbbb1"));
        rejects("OTA_SIGNATURE_INVALID", () -> ota.control("ota/check", new JSONObject().put("manifest", tampered)));
        JSONObject foreign = new JSONObject(envelope.toString());
        foreign.getJSONObject("signature").put("keyId", "hmac:0000000000000000");
        rejects("OTA_KEY_MISMATCH", () -> ota.control("ota/check", new JSONObject().put("manifest", foreign)));
        JSONObject otherAlg = new JSONObject(envelope.toString());
        otherAlg.getJSONObject("signature").put("alg", "ed25519");
        rejects("OTA_SIGNATURE_ALG_MISMATCH", () -> ota.control("ota/check", new JSONObject().put("manifest", otherAlg)));
        JSONObject payload = new JSONObject(envelope.getString("payload"));
        payload.getJSONObject("artifacts").getJSONObject("assistant").put("package", "com.example.evil");
        rejects("OTA_MANIFEST_PACKAGE_INVALID", () -> ota.control("ota/check", new JSONObject().put("manifest", sign(payload.toString()))));
        JSONObject traversal = new JSONObject(envelope.getString("payload"));
        traversal.getJSONObject("artifacts").getJSONObject("broker").put("file", "../etc/x");
        rejects("OTA_MANIFEST_ARTIFACT_INVALID", () -> ota.control("ota/check", new JSONObject().put("manifest", sign(traversal.toString()))));
        rejects("OTA_SOURCE_AMBIGUOUS", () -> ota.control("ota/check", new JSONObject().put("manifest", envelope).put("manifestUrl", BASE + "/manifest.json")));
        rejects("OTA_URL_UNTRUSTED", () -> ota.control("ota/check", new JSONObject().put("manifestUrl", "http://evil.example.com/manifest.json")));

        // SHA-256 mismatch on a download: refused, nothing installed, Broker untouched, no restart.
        server.files.put(BASE + "/agentos-task-broker.jar", "broker-vX".getBytes(StandardCharsets.UTF_8));
        JSONObject failed = ota.control("ota/apply", new JSONObject().put("wait", true)).getJSONObject("last");
        check(failed.getString("state").equals("failed") && failed.getString("error").startsWith("OTA_SHA256_MISMATCH:agentos-task-broker.jar"), "SHA-256 mismatch refused: " + failed);
        check(text(live).equals("broker-v1") && phone.restarts == 0, "Nothing touched after a SHA-256 mismatch");
        check(phone.commands.stream().noneMatch(c -> c.contains("install")), "No install after a SHA-256 mismatch");
        check(!new File(root, "staging/aaaaaaa1").exists(), "Staging cleaned after a refusal");

        // Size mismatch (longer than declared).
        server.files.put(BASE + "/agentos-task-broker.jar", "broker-v2-and-more".getBytes(StandardCharsets.UTF_8));
        check(ota.control("ota/apply", new JSONObject().put("wait", true)).getJSONObject("last").getString("error").startsWith("OTA_SIZE_MISMATCH"), "Size mismatch refused");

        // A staged Broker that fails its own boot test is never installed.
        publish("aaaaaaa2", 1_001, Map.of("broker", "broker-broken", "assistant", "org.agentos.assistant|v2"));
        JSONObject probe = ota.control("ota/apply", new JSONObject().put("wait", true)).getJSONObject("last");
        check(probe.getString("error").startsWith("OTA_SELFTEST_FAILED"), "Self-test failure refused: " + probe);
        check(text(live).equals("broker-v1") && phone.commands.stream().noneMatch(c -> c.contains("install")), "Nothing installed after a failed self-test");

        // A read-only Broker directory stops the job before any download.
        live.getParentFile().setWritable(false);
        try {
            int before = server.fetched.size();
            check(ota.control("ota/apply", new JSONObject().put("wait", true)).getJSONObject("last").getString("error").equals("OTA_BROKER_READONLY"), "Read-only Broker refused");
            check(server.fetched.size() == before + 1, "Only the manifest was fetched before the read-only refusal");
        } finally { live.getParentFile().setWritable(true); }

        // pm failure: Broker untouched.
        publish("aaaaaaa3", 1_002, Map.of("broker", "broker-v2", "assistant", "org.agentos.assistant|v2"));
        phone.pmFails = true;
        JSONObject pm = ota.control("ota/apply", new JSONObject().put("wait", true)).getJSONObject("last");
        phone.pmFails = false;
        check(pm.getString("error").startsWith("OTA_PM_INSTALL_FAILED:assistant") && text(live).equals("broker-v1") && phone.restarts == 0, "pm failure leaves the Broker alone");

        // Dry run: verified and self-tested, nothing installed.
        JSONObject dry = ota.control("ota/apply", new JSONObject().put("wait", true).put("dryRun", true)).getJSONObject("last");
        check(dry.getString("state").equals("verified") && text(live).equals("broker-v1") && !phone.apk("org.agentos.assistant").exists(), "Dry run changes nothing");
        check(ota.control("ota/status", new JSONObject()).getJSONArray("history").length() == 6, "History keeps each attempt");
    }

    static void fullUpdateAndCommit() throws Exception {
        OtaUpdateManager ota = manager();
        phone.commands.clear();
        publish("bbbbbbb1", 2_000, Map.of("broker", "broker-v2", "assistant", "org.agentos.assistant|v2", "agent", "org.agentos.agent|v2"));
        JSONObject status = ota.control("ota/apply", new JSONObject().put("wait", true));
        check(status.getString("state").equals("restarting"), "Swapped Broker waits for its restart: " + status);
        check(text(live).equals("broker-v2") && phone.restarts == 1, "Broker replaced and restart requested");
        check(text(phone.apk("org.agentos.assistant")).endsWith("v2") && text(phone.apk("org.agentos.agent")).endsWith("v2"), "Both APKs installed");
        List<String> installs = new ArrayList<>();
        for (List<String> c : phone.commands) {
            check(!c.contains("uninstall") && !c.contains("clear"), "Never uninstall or clear: " + c);
            if (c.get(0).endsWith("/pm") && c.get(1).equals("install")) { check(c.get(2).equals("-r"), "pm install -r only"); installs.add(c.get(3)); }
        }
        check(installs.size() == 2 && installs.get(0).endsWith("assistant.apk") && installs.get(1).endsWith("agent.apk"), "APKs first, in order");
        check(phone.commands.stream().anyMatch(c -> c.get(0).endsWith("/chcon") && c.get(1).equals("u:object_r:system_file:s0")), "Original SELinux context applied");
        check(phone.commands.stream().anyMatch(c -> c.get(0).endsWith("/chown") && c.get(1).equals("0:0")), "root:root kept");
        check(phone.commands.stream().anyMatch(c -> c.get(0).endsWith("/chmod") && c.get(1).equals("644")), "0644 kept");
        String backup = status.getJSONObject("pending").getString("backupJar");
        check(backup.startsWith(new File(root, "backup/bbbbbbb1").getPath()) && text(new File(backup)).equals("broker-v1"), "Old Broker backed up under the git SHA");
        check(text(new File(new File(backup).getParentFile(), "selinux.txt")).startsWith("u:object_r:system_file:s0"), "Context recorded with the backup");
        check(!new File(root, "staging/bbbbbbb1").exists(), "Staging removed after the swap");
        File sharedTmp = new File(root, "shared-tmp");
        sharedTmp.mkdirs();
        Files.setPosixFilePermissions(sharedTmp.toPath(), PosixFilePermissions.fromString("rwxrwx--x"));
        OtaUpdateManager probeRoot = new OtaUpdateManager(new File(root, "probe-ota"), server, phone, clock::get, Runnable::run, false);
        probeRoot.control("ota/config", cfg().put("stagingRoot", sharedTmp.getPath()).put("brokerPath", new File(root, "probe/x.jar").getPath()));
        probeRoot.control("ota/apply", new JSONObject().put("wait", true).put("components", new JSONArray().put("assistant")).put("dryRun", true));
        check(PosixFilePermissions.toString(Files.getPosixFilePermissions(sharedTmp.toPath())).equals("rwxrwx--x"), "An existing shared staging root keeps its mode");
        rejects("OTA_BUSY", () -> ota.control("ota/apply", new JSONObject()));

        // The process restarts: a fresh instance on the same state, as the new jar would start it.
        OtaUpdateManager next = manager();
        check(next.guard().equals("armed"), "New jar arms the watchdog");
        check(next.control("ota/status", new JSONObject()).getString("state").equals("verifying"), "Verifying while the new Broker proves itself");
        setHealth(next, () -> true);
        next.selfCheck();
        JSONObject done = next.control("ota/status", new JSONObject());
        JSONObject last = done.getJSONObject("last");
        check(done.getString("state").equals("idle") && last.getString("state").equals("succeeded") && !last.getBoolean("rolledBack"), "Committed: " + last);
        check(last.getString("oldBrokerSha").equals(OtaUpdateManager.sha256("broker-v1".getBytes(StandardCharsets.UTF_8)))
                && last.getString("newBrokerSha").equals(OtaUpdateManager.sha256("broker-v2".getBytes(StandardCharsets.UTF_8))), "Old and new SHA recorded");
        check(done.getJSONObject("installed").getString("gitSha").equals("bbbbbbb1") && last.has("durationMs"), "Installed version and duration recorded");
        next.watchdogExpired();
        check(phone.halts == -1 && text(live).equals("broker-v2"), "A late watchdog does nothing after the commit");
        check(next.control("ota/check", new JSONObject()).getJSONArray("updates").length() == 0, "Up to date afterwards");
        check(next.control("ota/apply", new JSONObject().put("wait", true)).getJSONObject("last").getString("state").equals("up_to_date"), "Nothing to do twice");
    }

    static void setHealth(OtaUpdateManager manager, OtaUpdateManager.HealthProbe probe) throws Exception {
        java.lang.reflect.Field field = OtaUpdateManager.class.getDeclaredField("health");
        field.setAccessible(true);
        field.set(manager, probe);
    }

    static void watchdogRollback() throws Exception {
        publish("ccccccc1", 3_000, Map.of("broker", "broker-v3"));
        manager().control("ota/apply", new JSONObject().put("wait", true));
        check(text(live).equals("broker-v3"), "v3 swapped in");
        OtaUpdateManager booted = manager();
        check(booted.guard().equals("armed"), "v3 armed");
        booted.watchdogExpired();
        check(phone.halts == 1 && text(live).equals("broker-v2"), "Watchdog restored v2 and stopped the process");
        phone.halts = -1;
        OtaUpdateManager old = manager();
        check(old.guard().equals("finalized"), "Old jar finalizes the rollback");
        JSONObject last = old.control("ota/status", new JSONObject()).getJSONObject("last");
        check(last.getString("state").equals("rolled_back") && last.getBoolean("rolledBack") && last.getString("error").equals("OTA_WATCHDOG_TIMEOUT"), "Rollback recorded: " + last);
        check(old.control("ota/status", new JSONObject()).getJSONObject("installed").getString("gitSha").equals("bbbbbbb1"), "Installed version unchanged by a rollback");
    }

    static void selfCheckAndCrashLoop() throws Exception {
        publish("ddddddd1", 4_000, Map.of("broker", "broker-v4"));
        manager().control("ota/apply", new JSONObject().put("wait", true));
        OtaUpdateManager booted = manager();
        booted.guard();
        setHealth(booted, () -> false);
        booted.selfCheck();
        check(phone.halts == 1 && text(live).equals("broker-v2"), "Failed self-check rolls back");
        phone.halts = -1;
        manager().guard();
        check(manager().control("ota/status", new JSONObject()).getJSONObject("last").getString("error").equals("OTA_SELF_CHECK_FAILED"), "Self-check failure recorded");

        publish("ddddddd2", 4_001, Map.of("broker", "broker-v5"));
        manager().control("ota/apply", new JSONObject().put("wait", true));
        for (int start = 1; start <= OtaUpdateManager.MAX_BOOT_ATTEMPTS; start++) check(manager().guard().equals("armed"), "Start " + start + " armed");
        check(manager().guard().equals("rolled_back") && phone.halts == 1 && text(live).equals("broker-v2"), "Crash loop rolls back");
        phone.halts = -1;
        manager().guard();
        check(manager().control("ota/status", new JSONObject()).getJSONObject("last").getString("error").equals("OTA_CRASH_LOOP"), "Crash loop recorded");

        // A swap the old jar survived (interrupted before the rename) is closed as failed, not retried.
        publish("ddddddd3", 4_002, Map.of("broker", "broker-v6"));
        manager().control("ota/apply", new JSONObject().put("wait", true));
        Files.write(live.toPath(), "broker-v2".getBytes(StandardCharsets.UTF_8));
        check(manager().guard().equals("finalized"), "Manual restore recognised by content");
        check(manager().control("ota/status", new JSONObject()).getJSONObject("last").getString("error").equals("OTA_RESTORED_EXTERNALLY"), "External restore recorded");
    }

    static void downgrade() throws Exception {
        OtaUpdateManager ota = manager();
        publish("eeeeeee1", 1_500, Map.of("broker", "broker-old"));
        check(ota.control("ota/check", new JSONObject()).getBoolean("stale"), "Older manifest marked stale");
        check(ota.control("ota/apply", new JSONObject().put("wait", true)).getJSONObject("last").getString("error").equals("OTA_MANIFEST_ROLLBACK"), "Replayed old manifest refused");
        check(text(live).equals("broker-v2"), "No downgrade");
        check(!ota.control("ota/check", new JSONObject().put("allowDowngrade", true)).getBoolean("stale"), "Owner may ask for a downgrade by hand");
    }

    static final class FakeNode implements RemoteNodeBridge.Transport {
        final List<JSONObject> dispatched = new ArrayList<>();
        public RemoteNodeBridge.Response send(String method, URI url, Map<String, String> headers, byte[] body) {
            dispatched.add(new JSONObject(new String(body, StandardCharsets.UTF_8)));
            return new RemoteNodeBridge.Response(202, "{\"accepted\":true}");
        }
    }

    static void remotePush() throws Exception {
        JSONObject nodes = new JSONObject().put("schema", RemoteNodeBridge.CONFIG_SCHEMA).put("nodes", new JSONArray()
                .put(new JSONObject().put("id", "mac-mini").put("url", "https://bridge.example.org").put("secretEnv", "HAIPRO_NODE_MAC_SECRET")
                        .put("tasks", new JSONArray().put("echo").put("ota.report")))
                .put(new JSONObject().put("id", "linux-box").put("url", "https://box.example.org").put("secretEnv", "HAIPRO_NODE_MAC_SECRET")
                        .put("tasks", new JSONArray().put("ota.report"))));
        FakeNode node = new FakeNode();
        HaiproRemoteBridgeTest.Memory memory = new HaiproRemoteBridgeTest.Memory();
        RemoteNodeBridge remote = new RemoteNodeBridge(() -> nodes, Map.of("HAIPRO_NODE_MAC_SECRET", SECRET)::get, memory, node, clock::get, null);
        WorkItemStore items = new WorkItemStore(new HaiproRemoteBridgeTest.Memory(), clock::get);
        HaiproControl control = new HaiproControl(items, new HeartbeatEvaluator(items, ZoneId.of("UTC")), remote, (source, fields) -> new JSONObject().put("deliveries", 1));
        OtaUpdateManager ota = manager();
        control.attachOta(ota);
        JSONObject envelope = publish("fffffff1", 5_000, Map.of("assistant", "org.agentos.assistant|v6"));

        // Push is off by default: refused, and the refusal goes back to the node.
        control.control(ingest("mac-mini", "evt-ota-0001", new JSONObject().put("requestId", "req-00000001").put("manifest", envelope)));
        JSONObject status = control.control(new JSONObject().put("action", "ota/status"));
        check(status.getJSONObject("lastPush").getString("error").equals("OTA_PUSH_DISABLED"), "Push disabled by default");
        check(node.dispatched.size() == 1 && node.dispatched.get(0).getString("task").equals("ota.report")
                && node.dispatched.get(0).getJSONObject("input").getString("state").equals("rejected"), "Refusal reported to the node");
        check(!text(phone.apk("org.agentos.assistant")).endsWith("v6"), "Nothing installed while push is off");

        control.control(new JSONObject().put("action", "ota/config").put("allowRemotePush", true).put("pushNodes", new JSONArray().put("mac-mini")));
        control.control(ingest("linux-box", "evt-ota-0002", new JSONObject().put("requestId", "req-00000002").put("manifest", envelope)));
        check(control.control(new JSONObject().put("action", "ota/status")).getJSONObject("lastPush").getString("error").equals("OTA_PUSH_NODE_NOT_TRUSTED"), "Unlisted node refused");

        // A forged event (wrong secret) never reaches the executor.
        JSONObject forged = ingest("mac-mini", "evt-ota-0003", new JSONObject().put("requestId", "req-00000003").put("manifest", envelope));
        forged.put("signature", "v1=" + "0".repeat(64));
        rejects("REMOTE_SIGNATURE_INVALID", () -> control.control(forged));

        // Trusted node, push on: the same executor runs and the result goes back.
        int before = node.dispatched.size();
        JSONObject accepted = ingest("mac-mini", "evt-ota-0004", new JSONObject().put("requestId", "req-00000004").put("manifest", envelope));
        control.control(accepted);
        check(text(phone.apk("org.agentos.assistant")).endsWith("v6"), "Pushed update installed: " + control.control(new JSONObject().put("action", "ota/status")));
        JSONObject report = node.dispatched.get(node.dispatched.size() - 1);
        check(node.dispatched.size() == before + 1 && report.getJSONObject("input").getString("state").equals("succeeded")
                && report.getJSONObject("input").getString("requestId").equals("req-00000004"), "Success reported: " + report);
        JSONObject after = control.control(new JSONObject().put("action", "ota/status"));
        check(after.getJSONObject("report").getBoolean("sent") && after.getJSONObject("last").getJSONObject("origin").getString("kind").equals("push"), "Report marked sent");

        // The same event replayed is dropped by the bridge's replay guard: no second run.
        control.control(accepted);
        check(node.dispatched.size() == before + 1, "Replayed push ignored");

        // A tampered inline manifest from a trusted node is refused by the OTA signature check.
        JSONObject tampered = new JSONObject(envelope.toString()).put("payload", envelope.getString("payload").replace("fffffff1", "fffffff2"));
        control.control(ingest("mac-mini", "evt-ota-0005", new JSONObject().put("requestId", "req-00000005").put("manifest", tampered)));
        JSONObject refused = node.dispatched.get(node.dispatched.size() - 1).getJSONObject("input");
        check(refused.getString("state").equals("failed") && refused.getString("error").equals("OTA_SIGNATURE_INVALID"), "Tampered push refused: " + refused);
    }

    static JSONObject ingest(String nodeId, String eventId, JSONObject data) throws Exception {
        String body = new JSONObject().put("eventId", eventId).put("kind", "event").put("node", nodeId).put("topic", "ota.apply")
                .put("summary", "HaiPro OS update").put("data", data).toString();
        String timestamp = Long.toString(clock.get() / 1000);
        return new JSONObject().put("action", "remote/ingest").put("nodeId", nodeId).put("timestamp", timestamp).put("body", body)
                .put("signature", RemoteNodeBridge.signature(SECRET.getBytes(StandardCharsets.UTF_8), timestamp, "POST", RemoteNodeBridge.INGEST_PATH,
                        body.getBytes(StandardCharsets.UTF_8)));
    }

    static void ed25519() throws Exception {
        KeyPair pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        String publicKey = Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
        OtaUpdateManager ota = manager();
        JSONObject cfg = ota.control("ota/config", new JSONObject().put("alg", "ed25519").put("publicKey", publicKey));
        check(cfg.getString("keyId").startsWith("ed25519:") && !cfg.has("hmacSecretFile"), "Ed25519 configured, HMAC file dropped");
        rejects("OTA_PUBLIC_KEY_INVALID", () -> ota.control("ota/config", new JSONObject().put("publicKey", "AAAA")));
        String payload = new JSONObject(publish("abcdef12", 9_000, Map.of("broker", "broker-v9")).getString("payload")).toString();
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(pair.getPrivate());
        signer.update(payload.getBytes(StandardCharsets.UTF_8));
        JSONObject envelope = new JSONObject().put("schema", OtaUpdateManager.ENVELOPE_SCHEMA).put("payload", payload)
                .put("signature", new JSONObject().put("alg", "ed25519").put("keyId", cfg.getString("keyId")).put("value", Base64.getEncoder().encodeToString(signer.sign())));
        check(ota.control("ota/check", new JSONObject().put("manifest", envelope)).getString("gitSha").equals("abcdef12"), "Ed25519 manifest verified");
        rejects("OTA_SIGNATURE_INVALID", () -> ota.control("ota/check", new JSONObject().put("manifest", new JSONObject(envelope.toString()).put("payload", payload.replace("abcdef12", "abcdef13")))));
        rejects("OTA_SIGNATURE_ALG_MISMATCH", () -> ota.control("ota/check", new JSONObject().put("manifest", sign(payload))));
    }

    /** CE-04: Crash during swapping (both state.job and state.pending present) must not permanently deadlock OTA_BUSY. */
    static void ce04CrashRecoveryNoPermanentBusy() throws Exception {
        // Re-configure HMAC after ed25519() changed config.
        manager().control("ota/config", cfg());
        String oldBroker = text(live);
        String oldSha = OtaUpdateManager.sha256(oldBroker.getBytes(StandardCharsets.UTF_8));
        String newSha = OtaUpdateManager.sha256("broker-ce04-new".getBytes(StandardCharsets.UTF_8));
        HaiproStateFile stateFile = new HaiproStateFile(new File(haipro, "ota"), "ota-state", OtaUpdateManager.VERSION);
        JSONObject state = stateFile.load();
        JSONObject leakedJob = new JSONObject().put("id", "ota_ce04dead").put("origin", new JSONObject().put("kind", "pull"))
                .put("state", "running").put("startedAt", clock.get()).put("dryRun", false).put("steps", new JSONArray());
        JSONObject pending = new JSONObject().put("state", "swapping").put("brokerPath", live.getPath())
                .put("oldSha", oldSha).put("newSha", newSha).put("backupJar", live.getPath())
                .put("attributes", new JSONObject().put("context", "u:object_r:system_file:s0").put("uid", 0).put("gid", 0).put("mode", "644"))
                .put("attempts", 0).put("watchdogSeconds", 15)
                .put("manifest", new JSONObject().put("gitSha", "ce040001").put("version", "test-ce04").put("createdAt", 10_000L))
                .put("job", new JSONObject(leakedJob.toString()));
        state.put("job", leakedJob).put("pending", pending);
        stateFile.save(state);

        // Fresh Broker starts after crash before state.remove("job") ran; old jar is still live -> finishPending() must clear both pending and job.
        OtaUpdateManager recovered = manager();
        check(recovered.guard().equals("finalized"), "CE-04: interrupted swap finalized");
        JSONObject status = recovered.control("ota/status", new JSONObject());
        check("idle".equals(status.getString("state")) && !status.has("job") && !status.has("pending"),
                "CE-04: finishPending clears state.job so status returns to idle: " + status);
        // Subsequent OTA apply must NOT fail with OTA_BUSY.
        publish("ce040002", 10_001, Map.of("broker", oldBroker));
        JSONObject next = recovered.control("ota/apply", new JSONObject().put("wait", true));
        check("idle".equals(next.getString("state")) && "up_to_date".equals(next.getJSONObject("last").getString("state")),
                "CE-04: subsequent ota/apply succeeds instead of OTA_BUSY: " + next);
    }

    /** CE-05: Atomic rollback restores both Broker jar and APKs consistently on post-boot rollback and mid-apply failures. */
    static void ce05AtomicRollbackConsistency() throws Exception {
        OtaUpdateManager ota = manager();
        // Establish known baseline for broker + both APKs.
        Files.write(live.toPath(), "broker-base".getBytes(StandardCharsets.UTF_8));
        Files.write(phone.apk("org.agentos.assistant").toPath(), "org.agentos.assistant|base".getBytes(StandardCharsets.UTF_8));
        Files.write(phone.apk("org.agentos.agent").toPath(), "org.agentos.agent|base".getBytes(StandardCharsets.UTF_8));

        // 1. Full update (assistant + agent + broker), then watchdog rollback -> broker AND both APKs roll back to base!
        publish("ce050001", 11_000, Map.of("broker", "broker-bad", "assistant", "org.agentos.assistant|bad", "agent", "org.agentos.agent|bad"));
        ota.control("ota/apply", new JSONObject().put("wait", true));
        check(text(live).equals("broker-bad") && text(phone.apk("org.agentos.assistant")).endsWith("|bad")
                && text(phone.apk("org.agentos.agent")).endsWith("|bad"), "CE-05: new broker and APKs installed before boot");
        OtaUpdateManager booted = manager();
        check(booted.guard().equals("armed"), "CE-05: new broker armed");
        booted.watchdogExpired();
        check(phone.halts == 1 && text(live).equals("broker-base"), "CE-05: watchdog rolled back broker jar");
        check(text(phone.apk("org.agentos.assistant")).endsWith("|base") && text(phone.apk("org.agentos.agent")).endsWith("|base"),
                "CE-05: watchdog also rolled back both APKs to match broker");
        phone.halts = -1;
        check(manager().guard().equals("finalized"), "CE-05: old broker finalizes rollback");
        check("idle".equals(manager().control("ota/status", new JSONObject()).getString("state")), "CE-05: idle after rollback");

        // 2. Partial APK install failure: assistant succeeds, agent fails -> assistant is rolled back to base!
        publish("ce050002", 11_001, Map.of("broker", "broker-v2b", "assistant", "org.agentos.assistant|v2b", "agent", "org.agentos.agent|v2b"));
        phone.pmFailOnContains = "agent.apk";
        try {
            JSONObject res = manager().control("ota/apply", new JSONObject().put("wait", true));
            check("idle".equals(res.getString("state")) && "failed".equals(res.getJSONObject("last").getString("state"))
                    && res.getJSONObject("last").getBoolean("rolledBack"), "CE-05: partial APK failure records rolledBack=true: " + res);
        } finally {
            phone.pmFailOnContains = null;
        }
        check(text(phone.apk("org.agentos.assistant")).endsWith("|base") && text(phone.apk("org.agentos.agent")).endsWith("|base")
                && text(live).equals("broker-base"), "CE-05: assistant rolled back to base when agent install failed");

        // 3. Broker swap failure (chcon fails) after both APKs installed -> both APKs rolled back, broker untouched, pending cleared!
        publish("ce050003", 11_002, Map.of("broker", "broker-v2c", "assistant", "org.agentos.assistant|v2c", "agent", "org.agentos.agent|v2c"));
        phone.chconFails = true;
        try {
            JSONObject res = manager().control("ota/apply", new JSONObject().put("wait", true));
            check("idle".equals(res.getString("state")) && !res.has("pending") && !res.has("job")
                    && "failed".equals(res.getJSONObject("last").getString("state"))
                    && res.getJSONObject("last").getBoolean("rolledBack"), "CE-05: swap failure clears pending/job and rolls back APKs: " + res);
        } finally {
            phone.chconFails = false;
        }
        check(text(live).equals("broker-base") && text(phone.apk("org.agentos.assistant")).endsWith("|base")
                && text(phone.apk("org.agentos.agent")).endsWith("|base"), "CE-05: broker and both APKs consistent at base after swap failure");
    }
}
