package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro OS hot update engine: one executor behind two triggers. The owner's phone pulls a signed manifest
 * ({@code ota/check}, {@code ota/apply}), or a trusted remote node pushes an {@code ota.apply} event through
 * the remote-node bridge; both run the same {@link #apply} pipeline.
 *
 * <p>The pipeline is two-phase. Nothing live is touched until every artifact has been downloaded into the
 * staging directory and has matched the signed manifest's size and SHA-256, and a staged Broker has booted
 * in a separate {@code app_process} self-test ({@link OtaSelfTest}). Only then are the Assistant and Agent
 * APKs installed with {@code pm install -r} (user data kept; nothing is ever uninstalled or cleared) and,
 * last, the Broker jar is replaced: backed up with its owner, mode and SELinux context, copied next to the
 * live file, relabelled, and renamed over it in one atomic step.
 *
 * <p>Replacing the Broker means restarting the process that runs this code, and init kills a service's
 * whole process group when it restarts it, so the watchdog cannot be a helper process. The update is
 * committed like an A/B slot instead: a {@code pending} record (old and new jar SHA-256, backup location)
 * is written before the swap, the Broker exits, init starts the new jar, and the new Broker must prove
 * within {@code watchdogSeconds} (default 15) that it serves a real request on its native socket. If it
 * hangs, fails the self-check or keeps crashing ({@link #MAX_BOOT_ATTEMPTS} starts), it puts the backup
 * back and exits, and init starts the old jar again. Which jar is running is decided by the live file's
 * SHA-256, never by assumption, so an interrupted swap or a manual restore is also recognised.
 *
 * <p>Trust: the manifest is a signed envelope ({@code haipro.ota-signed/1}); the signature covers the exact
 * payload text. Ed25519 (the phone holds only the public key) or HMAC-SHA256 (an owner-only secret file);
 * the configured algorithm and key fingerprint must match, so a manifest cannot pick a weaker check. A
 * manifest older than the last applied one is refused unless the owner asks for a downgrade by hand. Every
 * URL must be {@code https://}, or {@code http://} to a host the owner listed in {@code trustedHosts}.
 * Remote push is off until the owner enables it and names the nodes allowed to push.
 */
final class OtaUpdateManager {
    static final int VERSION = 1;
    static final String MANIFEST_SCHEMA = "haipro.ota-manifest/1", ENVELOPE_SCHEMA = "haipro.ota-signed/1";
    static final String ALG_HMAC = "hmac-sha256", ALG_ED25519 = "ed25519", FLAVOR = "haipro";
    static final String TOPIC = "ota.apply", REPORT_TASK = "ota.report", SELFTEST_OK = "HAIPRO_OTA_SELFTEST_OK";
    static final String DEFAULT_BROKER = "/system_ext/framework/agentos-task-broker.jar";
    static final String DEFAULT_STAGING = "/data/local/tmp/haipro-ota-staging", DEFAULT_BACKUP = "/data/local/tmp/haipro-backup";
    static final Set<String> ACTIONS = Set.of("ota/config", "ota/check", "ota/apply", "ota/status");
    /** Install order: the APKs first, the Broker last (it restarts the process running this code). */
    static final List<String> COMPONENTS = List.of("assistant", "agent", "broker");
    static final Map<String, String> PACKAGES = Map.of("assistant", "org.agentos.assistant", "agent", "org.agentos.agent");
    static final Set<String> CONFIG_FIELDS = Set.of("manifestUrl", "alg", "publicKey", "hmacSecretFile", "trustedHosts",
            "allowRemotePush", "pushNodes", "brokerPath", "stagingRoot", "backupRoot", "watchdogSeconds");
    static final Set<String> INLINE_SECRETS = Set.of("secret", "hmacSecret", "key", "privateKey", "token");
    static final int WATCHDOG_SECONDS = 15, MIN_WATCHDOG = 5, MAX_WATCHDOG = 120, MAX_BOOT_ATTEMPTS = 3, HISTORY = 10, MAX_REPORT_ATTEMPTS = 20;
    static final int MAX_MANIFEST_BYTES = 65_536, MAX_PAYLOAD_CHARS = 48_000, CONNECT_TIMEOUT_MS = 15_000, READ_TIMEOUT_MS = 60_000;
    static final long MAX_ARTIFACT_BYTES = 1L << 30, PM_TIMEOUT_MS = 300_000, TOOL_TIMEOUT_MS = 20_000;
    static final String PATH = "(/[A-Za-z0-9_.-]+)+", FILE = "[A-Za-z0-9][A-Za-z0-9_.-]{0,127}", SHA256 = "[0-9a-f]{64}";
    static final String GIT_SHA = "[0-9a-f]{7,40}", NODE_ID = "[a-z0-9][a-z0-9_-]{0,31}", REQUEST_ID = "[A-Za-z0-9_.:-]{8,128}";
    static final String SH = "/system/bin/";

    /** Opens one artifact or manifest URL; production refuses redirects and anything but 200. */
    interface Fetcher { InputStream open(URI url) throws IOException; }
    record Result(int exit, String output) {}
    /** Everything privileged or process-level, so host tests can run the whole pipeline against temp files. */
    interface Device {
        Result exec(List<String> argv, Map<String, String> env, long timeoutMs) throws Exception;
        /** Leave so init restarts the service; production exits after the answer had time to go out. */
        void restartBroker();
        /** Stop now (after a rollback) so init starts the restored jar. */
        void halt(int status);
    }
    /** One end-to-end request through the native socket; true only when the Broker really served it. */
    interface HealthProbe { boolean healthy() throws Exception; }
    /** Sends a push result back to the node that asked (`remote/dispatch` of {@link #REPORT_TASK}). */
    interface Reporter { JSONObject report(String nodeId, JSONObject result) throws Exception; }

    private static OtaUpdateManager shared;
    private final HaiproStateFile configFile, stateFile;
    private final File directory;
    private final Fetcher fetcher;
    private final Device device;
    private final LongSupplier clock;
    private final Executor executor;
    private final boolean threads;
    private final SecureRandom random = new SecureRandom();
    private volatile HealthProbe health = () -> false;
    private volatile Reporter reporter;
    private volatile boolean served, armed;
    private JSONObject state;

    OtaUpdateManager(File directory, Fetcher fetcher, Device device, LongSupplier clock, Executor executor, boolean threads) throws Exception {
        this.directory = directory;
        this.configFile = new HaiproStateFile(directory, "ota-config", VERSION);
        this.stateFile = new HaiproStateFile(directory, "ota-state", VERSION);
        this.fetcher = fetcher;
        this.device = device;
        this.clock = clock;
        this.executor = executor;
        this.threads = threads;
        JSONObject loaded = stateFile.load();
        state = loaded == null ? new JSONObject().put("version", VERSION) : loaded;
        // A job cannot outlive its process: a running one the previous Broker left behind ended with it.
        JSONObject job = state.optJSONObject("job");
        if (job != null && state.optJSONObject("pending") == null) {
            job.put("state", "failed").put("error", "OTA_INTERRUPTED").put("finishedAt", clock.getAsLong());
            remember(state, job);
            state.remove("job");
            stateFile.save(state);
        }
    }

    /** The Broker's one instance (boot guard, RPCs and remote push share the state file). */
    static synchronized OtaUpdateManager obtain(File haiproDirectory) throws Exception {
        if (shared == null) {
            Executor worker = Executors.newSingleThreadExecutor(task -> {
                Thread thread = new Thread(task, "haipro-ota");
                thread.setDaemon(true);
                return thread;
            });
            shared = new OtaUpdateManager(new File(haiproDirectory, "ota"), HTTP, PRODUCTION, System::currentTimeMillis, worker, true);
        }
        return shared;
    }

    void setReporter(Reporter value) { reporter = value; }

    // ---------------------------------------------------------------- Broker start (TaskBroker wiring)

    /** First call after the Broker owns its lock: count the start of a freshly swapped jar and arm the watchdog. Never throws. */
    static void bootGuard(File haiproDirectory, HealthProbe probe) {
        try {
            OtaUpdateManager manager = obtain(haiproDirectory);
            manager.health = probe;
            manager.guard();
        } catch (Throwable failure) { System.err.println("HaiPro OTA boot guard: " + failure.getMessage()); }
    }

    /** After the native socket serves: prove it end to end, then commit (or roll back). Never throws. */
    static void brokerServing() {
        OtaUpdateManager manager;
        synchronized (OtaUpdateManager.class) { manager = shared; }
        if (manager == null || !manager.armed) return;
        Thread thread = new Thread(() -> {
            try { manager.selfCheck(); }
            catch (Throwable failure) { System.err.println("HaiPro OTA self-check: " + failure.getMessage()); }
        }, "haipro-ota-selfcheck");
        thread.setDaemon(true);
        thread.start();
    }

    /** Decide which jar is running by its SHA-256 and act on a pending swap. Returns what happened (tests). */
    synchronized String guard() throws Exception {
        JSONObject pending = state.optJSONObject("pending");
        if (pending == null) return "none";
        String live = sha256(new File(pending.getString("brokerPath")));
        String oldSha = pending.getString("oldSha"), newSha = pending.getString("newSha");
        String phase = pending.optString("state");
        if (live.equals(newSha) && !"rolled_back".equals(phase)) {
            int attempts = pending.optInt("attempts") + 1;
            pending.put("attempts", attempts).put("state", "booting").put("bootedAt", clock.getAsLong());
            stateFile.save(state);
            if (attempts > MAX_BOOT_ATTEMPTS) {
                rollback("OTA_CRASH_LOOP");
                return "rolled_back";
            }
            armed = true;
            served = false;
            if (threads) {
                long wait = pending.optInt("watchdogSeconds", WATCHDOG_SECONDS) * 1000L;
                Thread watchdog = new Thread(() -> {
                    try { Thread.sleep(wait); watchdogExpired(); }
                    catch (Throwable ignored) { /* Interrupted: the self-check committed. */ }
                }, "haipro-ota-watchdog");
                watchdog.setDaemon(true);
                watchdog.start();
            }
            return "armed";
        }
        if (live.equals(oldSha)) {
            // The old jar runs again: after our own rollback, an interrupted swap, or a manual restore.
            boolean ours = "rolled_back".equals(phase);
            String reason = ours ? pending.optString("reason", "OTA_ROLLED_BACK") : "swapping".equals(phase) ? "OTA_INTERRUPTED" : "OTA_RESTORED_EXTERNALLY";
            finishPending(ours || !"swapping".equals(phase) ? "rolled_back" : "failed", reason, true);
            return "finalized";
        }
        finishPending("failed", "OTA_UNKNOWN_BROKER", false);
        return "unknown";
    }

    /** The watchdog fired: the new Broker did not prove itself in time. */
    synchronized void watchdogExpired() throws Exception {
        if (served || !armed) return;
        rollback("OTA_WATCHDOG_TIMEOUT");
    }

    /** Ask the running Broker for `ota/status` over its own socket; commit on success, roll back otherwise. */
    void selfCheck() throws Exception {
        boolean ok = false;
        long deadline = clock.getAsLong() + 10_000;
        for (int attempt = 0; attempt < 5 && !ok; attempt++) {
            try { ok = health.healthy(); }
            catch (Exception notYet) { ok = false; }
            if (!ok && threads && clock.getAsLong() < deadline) Thread.sleep(1000);
        }
        synchronized (this) {
            if (!armed || served) return;
            if (!ok) { rollback("OTA_SELF_CHECK_FAILED"); return; }
            served = true;
            armed = false;
            finishPending("succeeded", "", false);
        }
        sendReportAsync();
    }

    /** Put the backup jar (and any backed-up APKs) back and exit so init starts the restored jar. */
    private void rollback(String reason) throws Exception {
        JSONObject pending = state.getJSONObject("pending");
        armed = false;
        try {
            File backup = new File(pending.getString("backupJar"));
            if (!backup.isFile() || !sha256(backup).equals(pending.getString("oldSha"))) throw new IOException("OTA_BACKUP_MISMATCH");
            install(backup, new File(pending.getString("brokerPath")), pending.getJSONObject("attributes"), pending.getString("oldSha"));
            restoreApks(pending.optJSONObject("apkBackups"), null);
        } catch (Exception failed) {
            // Leave the new jar running rather than loop: the backup stays where pending says for a manual restore.
            pending.put("rollbackError", String.valueOf(failed.getMessage()));
            finishPending("rollback_failed", reason, false);
            return;
        }
        pending.put("state", "rolled_back").put("reason", reason).put("rolledBackAt", clock.getAsLong());
        stateFile.save(state);
        device.halt(1);
    }

    /** Close the pending swap into `last` and history; queue the push report. */
    private void finishPending(String outcome, String reason, boolean rolledBack) throws Exception {
        JSONObject pending = state.getJSONObject("pending");
        JSONObject job = pending.getJSONObject("job");
        long now = clock.getAsLong();
        job.put("state", outcome).put("finishedAt", now).put("durationMs", now - job.optLong("startedAt", now))
                .put("rolledBack", rolledBack || "rolled_back".equals(outcome)).put("bootAttempts", pending.optInt("attempts"));
        if (!reason.isEmpty()) job.put("error", reason);
        if (pending.has("rollbackError")) job.put("rollbackError", pending.getString("rollbackError")).put("backupJar", pending.getString("backupJar"));
        if ("succeeded".equals(outcome)) markInstalled(job, pending.getJSONObject("manifest"));
        state.remove("pending");
        state.remove("job");
        remember(state, job);
        queueReport(job);
        stateFile.save(state);
    }

    // ---------------------------------------------------------------- RPCs

    JSONObject control(String action, JSONObject spec) throws Exception {
        switch (action) {
            case "ota/config": return config(spec);
            case "ota/check": return check(spec);
            case "ota/apply": return apply(spec, new JSONObject().put("kind", "pull"));
            default:
                WorkItemStore.only(spec, Set.of());
                return status();
        }
    }

    /** `ota/config`: read, or merge and save, the owner's OTA settings. Never returns a secret. */
    synchronized JSONObject config(JSONObject spec) throws Exception {
        for (String field : INLINE_SECRETS) if (spec.has(field)) throw new SecurityException("OTA_SECRET_INLINE_FORBIDDEN");
        WorkItemStore.only(spec, CONFIG_FIELDS);
        JSONObject current = configFile.load();
        if (spec.length() > 0) {
            JSONObject next = current == null ? new JSONObject().put("version", VERSION) : new JSONObject(current.toString());
            for (Iterator<String> it = spec.keys(); it.hasNext(); ) {
                String key = it.next();
                if (spec.isNull(key)) next.remove(key);
                else next.put(key, spec.get(key));
            }
            if (ALG_ED25519.equals(spec.optString("alg"))) next.remove("hmacSecretFile");
            if (ALG_HMAC.equals(spec.optString("alg"))) next.remove("publicKey");
            current = validate(next);
            current.put("updatedAt", clock.getAsLong());
            configFile.save(current);
        }
        return view(current);
    }

    /** `ota/check` (pull): fetch and verify the manifest, compare it with what is installed. */
    JSONObject check(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("manifestUrl", "manifest", "allowDowngrade"));
        JSONObject cfg = requireConfig();
        Source source = source(cfg, spec);
        JSONObject payload = verify(source.envelope, cfg);
        boolean stale;
        JSONObject installed;
        synchronized (this) {
            stale = stale(payload) && !spec.optBoolean("allowDowngrade");
            installed = state.optJSONObject("installed");
        }
        JSONArray updates = new JSONArray(), components = new JSONArray();
        for (String name : COMPONENTS) {
            JSONObject artifact = payload.getJSONObject("artifacts").optJSONObject(name);
            if (artifact == null) continue;
            String current = currentSha(cfg, name);
            JSONObject row = new JSONObject().put("component", name).put("current", current).put("available", artifact.getString("sha256"))
                    .put("size", artifact.getLong("size")).put("upToDate", current.equals(artifact.getString("sha256")));
            components.put(row);
            if (!row.getBoolean("upToDate")) updates.put(name);
        }
        return new JSONObject().put("gitSha", payload.getString("gitSha")).put("version", payload.optString("version"))
                .put("createdAt", payload.getLong("createdAt")).put("keyId", source.envelope.getJSONObject("signature").getString("keyId"))
                .put("installedGitSha", installed == null ? "" : installed.optString("gitSha"))
                .put("components", components).put("updates", updates)
                .put("hasUpdate", updates.length() > 0 && !stale).put("stale", stale);
    }

    /** `ota/status`: the running job or pending swap, the last result, what is installed and the push report. */
    synchronized JSONObject status() throws Exception {
        JSONObject out = new JSONObject();
        JSONObject job = state.optJSONObject("job"), pending = state.optJSONObject("pending");
        String phase = job != null ? job.optString("state") : pending != null ? ("booting".equals(pending.optString("state")) ? "verifying" : "restarting") : "idle";
        out.put("state", phase);
        if (job != null) out.put("job", job);
        if (pending != null) out.put("pending", new JSONObject().put("job", pending.getJSONObject("job")).put("state", pending.optString("state"))
                .put("attempts", pending.optInt("attempts")).put("oldSha", pending.optString("oldSha")).put("newSha", pending.optString("newSha"))
                .put("backupJar", pending.optString("backupJar")));
        for (String key : new String[]{"last", "installed", "report", "lastPush", "history"}) if (state.has(key)) out.put(key, state.get(key));
        JSONObject cfg = configFile.load();
        out.put("configured", cfg != null && cfg.has("alg")).put("allowRemotePush", cfg != null && cfg.optBoolean("allowRemotePush"));
        return out;
    }

    /**
     * `ota/apply`: the one executor for pull and push. Starts a job (async unless {@code wait}); options
     * {@code manifestUrl} or inline {@code manifest}, {@code components} (subset), {@code dryRun} (verify,
     * download and self-test only), {@code allowDowngrade} (pull only).
     */
    JSONObject apply(JSONObject spec, JSONObject origin) throws Exception {
        WorkItemStore.only(spec, Set.of("manifestUrl", "manifest", "components", "dryRun", "allowDowngrade", "wait"));
        Set<String> wanted = components(spec);
        JSONObject job = startJob(origin, spec.optBoolean("dryRun"));
        JSONObject request = new JSONObject(spec.toString());
        Runnable work = () -> run(request, wanted);
        if (spec.optBoolean("wait")) {
            work.run();
            return status();
        }
        executor.execute(work);
        return new JSONObject().put("started", true).put("jobId", job.getString("id")).put("state", "running");
    }

    private static Set<String> components(JSONObject spec) {
        Set<String> wanted = new HashSet<>(COMPONENTS);
        if (spec.has("components")) {
            if (!(spec.opt("components") instanceof JSONArray raw) || raw.length() == 0) throw new IllegalArgumentException("OTA_COMPONENTS_INVALID");
            wanted.clear();
            for (int i = 0; i < raw.length(); i++) {
                if (!COMPONENTS.contains(raw.optString(i))) throw new IllegalArgumentException("OTA_COMPONENTS_INVALID");
                wanted.add(raw.optString(i));
            }
        }
        return wanted;
    }

    /** One job at a time, and none while a swapped Broker still has to prove itself. */
    private synchronized JSONObject startJob(JSONObject origin, boolean dryRun) throws Exception {
        if (state.has("job") || state.has("pending")) throw new IllegalStateException("OTA_BUSY");
        requireConfig();
        byte[] id = new byte[6];
        random.nextBytes(id);
        JSONObject job = new JSONObject().put("id", "ota_" + hex(id)).put("origin", origin).put("state", "running")
                .put("startedAt", clock.getAsLong()).put("dryRun", dryRun).put("steps", new JSONArray());
        state.put("job", job);
        stateFile.save(state);
        return job;
    }

    /** One job, start to finish (or to the Broker restart). Every failure before the swap leaves the device as it was. */
    private void run(JSONObject spec, Set<String> wanted) {
        File staging = null;
        try {
            JSONObject cfg = requireConfig();
            step("verify", "");
            Source source = source(cfg, spec);
            JSONObject payload = verify(source.envelope, cfg);
            synchronized (this) {
                if (stale(payload) && !(spec.optBoolean("allowDowngrade") && "pull".equals(job().getJSONObject("origin").optString("kind"))))
                    throw new SecurityException("OTA_MANIFEST_ROLLBACK");
                job().put("gitSha", payload.getString("gitSha")).put("version", payload.optString("version"));
            }
            Map<String, JSONObject> plan = new LinkedHashMap<>();
            for (String name : COMPONENTS) {
                JSONObject artifact = payload.getJSONObject("artifacts").optJSONObject(name);
                if (artifact == null || !wanted.contains(name)) continue;
                String current = currentSha(cfg, name);
                if (!current.equals(artifact.getString("sha256"))) plan.put(name, new JSONObject(artifact.toString()).put("current", current));
            }
            if (plan.isEmpty()) { finishJob("up_to_date", null, payload); return; }
            // Preflight everything that could stop a later step, before the first download.
            File live = new File(cfg.optString("brokerPath", DEFAULT_BROKER));
            if (plan.containsKey("broker")) {
                writable(live.getParentFile());
                ensureRoot(new File(cfg.optString("backupRoot", DEFAULT_BACKUP)), "OTA_BACKUP_UNAVAILABLE");
            }
            File stagingRoot = new File(cfg.optString("stagingRoot", DEFAULT_STAGING));
            ensureRoot(stagingRoot, "OTA_STAGING_UNAVAILABLE");
            staging = new File(stagingRoot, payload.getString("gitSha"));
            freshDirectory(staging);
            for (Map.Entry<String, JSONObject> entry : plan.entrySet()) {
                step("download", entry.getKey());
                File target = new File(staging, entry.getValue().getString("file"));
                download(artifactUrl(cfg, source, payload, entry.getValue()), target, entry.getValue().getLong("size"), entry.getValue().getString("sha256"));
                entry.getValue().put("staged", target.getPath());
            }
            if (plan.containsKey("broker")) {
                step("selftest", "broker");
                probe(new File(plan.get("broker").getString("staged")), new File(staging, "selftest"), watchdog(cfg));
            }
            if (spec.optBoolean("dryRun")) { finishJob("verified", null, payload); return; }
            File backupDir = null;
            JSONObject apkBackups = new JSONObject();
            List<String> installedApks = new ArrayList<>();
            boolean hasApks = plan.containsKey("assistant") || plan.containsKey("agent");
            if (hasApks) {
                ensureRoot(new File(cfg.optString("backupRoot", DEFAULT_BACKUP)), "OTA_BACKUP_UNAVAILABLE");
                for (String name : List.of("assistant", "agent")) {
                    if (!plan.containsKey(name)) continue;
                    File currentApk = currentApkFile(name);
                    if (currentApk == null || !currentApk.isFile()) continue;
                    if (backupDir == null) backupDir = createBackupDir(cfg, payload);
                    String oldApkSha = sha256(currentApk);
                    File backupApk = new File(backupDir, name + ".apk");
                    Files.copy(currentApk.toPath(), backupApk.toPath(), StandardCopyOption.COPY_ATTRIBUTES);
                    owner(backupApk, "rw-------");
                    if (!sha256(backupApk).equals(oldApkSha)) throw new IOException("OTA_BACKUP_MISMATCH");
                    apkBackups.put(name, new JSONObject().put("path", backupApk.getPath()).put("sha256", oldApkSha));
                }
                if (apkBackups.length() > 0) {
                    synchronized (this) { job().put("apkBackups", apkBackups); stateFile.save(state); }
                }
            }
            JSONArray done = new JSONArray();
            try {
                for (String name : List.of("assistant", "agent")) {
                    if (!plan.containsKey(name)) continue;
                    step("install", name);
                    installApk(name, new File(plan.get(name).getString("staged")), plan.get(name).getString("sha256"));
                    installedApks.add(name);
                    done.put(name);
                    synchronized (this) { job().put("installed", done); stateFile.save(state); }
                }
                if (!plan.containsKey("broker")) { finishJob("succeeded", null, payload); return; }
                swapBroker(cfg, live, plan.get("broker"), payload, backupDir, apkBackups);
            } catch (Exception failed) {
                if (!installedApks.isEmpty() && apkBackups.length() > 0) {
                    try {
                        restoreApks(apkBackups, installedApks);
                        synchronized (this) { if (state.has("job")) job().put("rolledBack", true); }
                    } catch (Exception rollbackFailed) {
                        synchronized (this) {
                            if (state.has("job")) {
                                String existing = job().optString("rollbackError");
                                job().put("rollbackError", existing.isEmpty()
                                        ? String.valueOf(rollbackFailed.getMessage())
                                        : existing + "; " + rollbackFailed.getMessage());
                            }
                        }
                    }
                }
                throw failed;
            }
        } catch (Exception failed) {
            try { finishJob("failed", String.valueOf(failed.getMessage()), null); }
            catch (Exception unsaved) { System.err.println("HaiPro OTA: " + unsaved.getMessage()); }
        } finally {
            // A staged copy is only needed until the swap; the backup keeps the old jar for a rollback.
            deleteTree(staging);
        }
    }

    private File createBackupDir(JSONObject cfg, JSONObject payload) throws IOException {
        File backupDir = new File(new File(cfg.optString("backupRoot", DEFAULT_BACKUP), payload.getString("gitSha")), "ota-" + clock.getAsLong());
        File shaDir = backupDir.getParentFile();
        boolean created = !shaDir.exists();
        if (!backupDir.mkdirs()) throw new IOException("OTA_BACKUP_UNAVAILABLE");
        if (created) owner(shaDir, "rwx------");
        owner(backupDir, "rwx------");
        return backupDir;
    }

    /** Back up, write `pending`, replace atomically, then hand over to the new jar. */
    private void swapBroker(JSONObject cfg, File live, JSONObject artifact, JSONObject payload, File existingBackupDir, JSONObject apkBackups) throws Exception {
        step("backup", "broker");
        String oldSha = sha256(live), newSha = artifact.getString("sha256");
        JSONObject attributes = attributes(live);
        File backupDir = existingBackupDir != null ? existingBackupDir : createBackupDir(cfg, payload);
        File backupJar = new File(backupDir, live.getName());
        Files.copy(live.toPath(), backupJar.toPath(), StandardCopyOption.COPY_ATTRIBUTES);
        if (!sha256(backupJar).equals(oldSha)) throw new IOException("OTA_BACKUP_MISMATCH");
        write(new File(backupDir, "selinux.txt"), attributes.getString("context") + " " + live.getPath() + "\n");
        write(new File(backupDir, "permissions.txt"), attributes.getInt("uid") + " " + attributes.getInt("gid") + " " + attributes.getString("mode") + "\n");
        write(new File(backupDir, "ota-backup.json"), new JSONObject().put("path", live.getPath()).put("sha256", oldSha)
                .put("attributes", attributes).put("replacedBy", newSha).put("gitSha", payload.getString("gitSha")).toString());
        synchronized (this) {
            JSONObject pending = new JSONObject().put("state", "swapping").put("brokerPath", live.getPath()).put("oldSha", oldSha).put("newSha", newSha)
                    .put("backupJar", backupJar.getPath()).put("attributes", attributes).put("attempts", 0).put("watchdogSeconds", watchdog(cfg))
                    .put("manifest", manifestRecord(payload)).put("job", job());
            if (apkBackups != null && apkBackups.length() > 0) pending.put("apkBackups", apkBackups);
            job().put("brokerBackup", backupJar.getPath()).put("oldBrokerSha", oldSha).put("newBrokerSha", newSha);
            state.put("pending", pending);
            stateFile.save(state);
        }
        step("swap", "broker");
        try {
            install(new File(artifact.getString("staged")), live, attributes, newSha);
        } catch (Exception failed) {
            // The rename never happened or the new file is wrong: put the old jar back if needed, then report.
            synchronized (this) {
                String currentLive = "";
                try { currentLive = live.isFile() ? sha256(live) : ""; }
                catch (Exception unreadable) { currentLive = ""; }
                if (!currentLive.equals(oldSha)) {
                    try {
                        install(backupJar, live, attributes, oldSha);
                        job().put("rolledBack", true);
                    } catch (Exception rollbackFailed) {
                        job().put("rollbackError", String.valueOf(rollbackFailed.getMessage()))
                                .put("backupJar", backupJar.getPath());
                    }
                }
                state.remove("pending");
                stateFile.save(state);
            }
            throw failed;
        }
        synchronized (this) {
            state.getJSONObject("pending").put("state", "swapped").put("swappedAt", clock.getAsLong());
            JSONObject job = job();
            job.put("state", "restarting");
            state.getJSONObject("pending").put("job", job);
            state.remove("job");
            stateFile.save(state);
        }
        device.restartBroker();
    }

    /** Copy next to the target, set owner/mode/context, check the bytes, then rename over the target in one step. */
    private void install(File source, File target, JSONObject attributes, String expectedSha) throws Exception {
        File temp = new File(target.getParentFile(), ".haipro-ota-" + expectedSha.substring(0, 12) + ".jar");
        Files.copy(source.toPath(), temp.toPath(), StandardCopyOption.REPLACE_EXISTING);
        try {
            tool("chown", attributes.getInt("uid") + ":" + attributes.getInt("gid"), temp.getPath());
            tool("chmod", attributes.getString("mode"), temp.getPath());
            tool("chcon", attributes.getString("context"), temp.getPath());
            if (!sha256(temp).equals(expectedSha)) throw new IOException("OTA_SHA256_MISMATCH:broker");
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp.toPath());
        }
        if (!sha256(target).equals(expectedSha)) throw new IOException("OTA_SWAP_VERIFY_FAILED");
    }

    // ---------------------------------------------------------------- remote push

    /** {@link RemoteNodeBridge} hook: a verified, first-seen event from a configured node. Never throws. */
    void onRemoteEvent(String nodeId, JSONObject event) {
        if (!TOPIC.equals(event.optString("topic"))) return;
        JSONObject data = event.optJSONObject("data") == null ? new JSONObject() : event.optJSONObject("data");
        String given = data.optString("requestId");
        String requestId = given.matches(REQUEST_ID) ? given : event.optString("eventId");
        JSONObject origin;
        try { origin = new JSONObject().put("kind", "push").put("nodeId", nodeId).put("requestId", requestId).put("eventId", event.optString("eventId")); }
        catch (Exception invalid) { return; }
        try {
            JSONObject cfg;
            synchronized (this) { cfg = configFile.load(); }
            if (cfg == null || !cfg.optBoolean("allowRemotePush")) throw new SecurityException("OTA_PUSH_DISABLED");
            if (!contains(cfg.optJSONArray("pushNodes"), nodeId)) throw new SecurityException("OTA_PUSH_NODE_NOT_TRUSTED");
            JSONObject spec = new JSONObject();
            for (String key : new String[]{"manifestUrl", "manifest", "dryRun", "components"}) if (data.has(key)) spec.put(key, data.get(key));
            JSONObject started = apply(spec, origin);
            synchronized (this) { state.put("lastPush", new JSONObject(origin.toString()).put("at", clock.getAsLong()).put("jobId", started.optString("jobId"))); stateFile.save(state); }
        } catch (Exception refused) {
            try {
                synchronized (this) {
                    JSONObject rejected = new JSONObject(origin.toString()).put("state", "rejected").put("error", String.valueOf(refused.getMessage()))
                            .put("finishedAt", clock.getAsLong());
                    state.put("lastPush", new JSONObject(rejected.toString()).put("at", clock.getAsLong()));
                    queueReport(new JSONObject().put("origin", origin).put("state", "rejected").put("error", rejected.getString("error")));
                    stateFile.save(state);
                }
                sendReportAsync();
            } catch (Exception unsaved) { System.err.println("HaiPro OTA push: " + unsaved.getMessage()); }
        }
    }

    private void queueReport(JSONObject job) throws Exception {
        JSONObject origin = job.optJSONObject("origin");
        if (origin == null || !"push".equals(origin.optString("kind"))) return;
        JSONObject result = new JSONObject().put("requestId", origin.optString("requestId")).put("state", job.optString("state"))
                .put("jobId", job.optString("id")).put("gitSha", job.optString("gitSha")).put("rolledBack", job.optBoolean("rolledBack"))
                .put("durationMs", job.optLong("durationMs")).put("error", job.optString("error"))
                .put("oldBrokerSha", job.optString("oldBrokerSha")).put("newBrokerSha", job.optString("newBrokerSha"));
        if (job.has("installed")) result.put("installed", job.get("installed"));
        state.put("report", new JSONObject().put("nodeId", origin.getString("nodeId")).put("result", result).put("attempts", 0).put("sent", false));
    }

    /** Try to deliver the queued push report once; the HaiPro poll timer calls this again until it lands. */
    synchronized JSONObject retryReport() throws Exception {
        JSONObject report = state.optJSONObject("report");
        Reporter send = reporter;
        if (report == null || report.optBoolean("sent") || send == null || report.optInt("attempts") >= MAX_REPORT_ATTEMPTS) return report;
        report.put("attempts", report.optInt("attempts") + 1).put("lastAttemptAt", clock.getAsLong());
        try {
            JSONObject dispatched = send.report(report.getString("nodeId"), report.getJSONObject("result"));
            report.put("sent", true).put("taskId", dispatched.optString("taskId")).remove("lastError");
        } catch (Exception failed) { report.put("lastError", String.valueOf(failed.getMessage())); }
        stateFile.save(state);
        return report;
    }

    private void sendReportAsync() {
        executor.execute(() -> {
            try { retryReport(); }
            catch (Exception failed) { System.err.println("HaiPro OTA report: " + failed.getMessage()); }
        });
    }

    // ---------------------------------------------------------------- configuration and trust

    JSONObject validate(JSONObject raw) throws Exception {
        JSONObject out = new JSONObject().put("version", VERSION);
        String alg = raw.optString("alg");
        if (!alg.equals(ALG_HMAC) && !alg.equals(ALG_ED25519)) throw new IllegalArgumentException("OTA_ALG_INVALID");
        out.put("alg", alg);
        if (alg.equals(ALG_HMAC)) {
            String path = raw.optString("hmacSecretFile");
            if (!path.matches(PATH) || path.contains("/../") || path.length() > 256) throw new IllegalArgumentException("OTA_SECRET_FILE_INVALID");
            out.put("hmacSecretFile", path);
        } else {
            out.put("publicKey", raw.optString("publicKey"));
            ed25519Key(out.getString("publicKey"));
        }
        JSONArray hosts = new JSONArray();
        JSONArray rawHosts = raw.optJSONArray("trustedHosts");
        if (raw.has("trustedHosts") && rawHosts == null) throw new IllegalArgumentException("OTA_TRUSTED_HOST_INVALID");
        if (rawHosts != null) for (int i = 0; i < rawHosts.length(); i++) {
            String host = rawHosts.optString(i).toLowerCase(Locale.ROOT);
            if (!host.matches("[a-z0-9]([a-z0-9-]{0,62})(\\.[a-z0-9]([a-z0-9-]{0,62}))*") || i >= 16) throw new IllegalArgumentException("OTA_TRUSTED_HOST_INVALID");
            hosts.put(host);
        }
        out.put("trustedHosts", hosts);
        if (raw.has("manifestUrl")) {
            String url = raw.optString("manifestUrl");
            manifestUrl(url, out);
            out.put("manifestUrl", url);
        }
        if (raw.has("allowRemotePush") && !(raw.opt("allowRemotePush") instanceof Boolean)) throw new IllegalArgumentException("OTA_FIELD_INVALID");
        out.put("allowRemotePush", raw.optBoolean("allowRemotePush"));
        JSONArray nodes = new JSONArray(), rawNodes = raw.optJSONArray("pushNodes");
        if (raw.has("pushNodes") && rawNodes == null) throw new IllegalArgumentException("OTA_PUSH_NODES_INVALID");
        if (rawNodes != null) for (int i = 0; i < rawNodes.length(); i++) {
            if (!rawNodes.optString(i).matches(NODE_ID) || i >= 16) throw new IllegalArgumentException("OTA_PUSH_NODES_INVALID");
            nodes.put(rawNodes.optString(i));
        }
        out.put("pushNodes", nodes);
        for (String key : new String[]{"brokerPath", "stagingRoot", "backupRoot"}) {
            if (!raw.has(key)) continue;
            String path = raw.optString(key);
            if (!path.matches(PATH) || path.contains("/../") || path.endsWith("/..") || path.length() > 256) throw new IllegalArgumentException("OTA_PATH_INVALID");
            if (key.equals("brokerPath") && !path.endsWith(".jar")) throw new IllegalArgumentException("OTA_PATH_INVALID");
            out.put(key, path);
        }
        if (raw.has("watchdogSeconds")) {
            if (!(raw.opt("watchdogSeconds") instanceof Number n) || n.doubleValue() != n.intValue() || n.intValue() < MIN_WATCHDOG || n.intValue() > MAX_WATCHDOG)
                throw new IllegalArgumentException("OTA_WATCHDOG_INVALID");
            out.put("watchdogSeconds", n.intValue());
        }
        return out;
    }

    private JSONObject view(JSONObject cfg) throws Exception {
        JSONObject out = new JSONObject().put("configured", cfg != null);
        if (cfg == null) return out;
        for (String key : CONFIG_FIELDS) if (cfg.has(key)) out.put(key, cfg.get(key));
        out.put("brokerPath", cfg.optString("brokerPath", DEFAULT_BROKER)).put("stagingRoot", cfg.optString("stagingRoot", DEFAULT_STAGING))
                .put("backupRoot", cfg.optString("backupRoot", DEFAULT_BACKUP)).put("watchdogSeconds", watchdog(cfg));
        try { out.put("keyId", keyId(cfg)); }
        catch (Exception unreadable) { out.put("keyError", String.valueOf(unreadable.getMessage())); }
        return out;
    }

    private JSONObject requireConfig() throws Exception {
        JSONObject cfg = configFile.load();
        if (cfg == null || !cfg.has("alg")) throw new IllegalStateException("OTA_NOT_CONFIGURED");
        return cfg;
    }

    static int watchdog(JSONObject cfg) { return cfg.optInt("watchdogSeconds", WATCHDOG_SECONDS); }

    static Set<String> hosts(JSONObject cfg) {
        Set<String> out = new HashSet<>();
        JSONArray raw = cfg.optJSONArray("trustedHosts");
        if (raw != null) for (int i = 0; i < raw.length(); i++) out.add(raw.optString(i));
        return out;
    }

    /** A base URL under the bridge's trust rules (https, or http to a listed host; no credentials or query). */
    static String trustedBase(String raw, JSONObject cfg) {
        try { return RemoteNodeBridge.baseUrl(raw, hosts(cfg)); }
        catch (RuntimeException refused) {
            String code = String.valueOf(refused.getMessage()).replace("REMOTE_", "OTA_");
            throw refused instanceof SecurityException ? new SecurityException(code) : new IllegalArgumentException(code);
        }
    }

    /** A manifest URL: a trusted directory plus a `.json` file name. Returns the directory (base for artifacts). */
    static String manifestUrl(String raw, JSONObject cfg) {
        int slash = raw == null ? -1 : raw.lastIndexOf('/');
        if (slash < 0 || !raw.substring(slash + 1).matches("[A-Za-z0-9_.-]{1,64}\\.json")) throw new IllegalArgumentException("OTA_URL_INVALID");
        return trustedBase(raw.substring(0, slash), cfg);
    }

    record Source(JSONObject envelope, String base) {}

    private Source source(JSONObject cfg, JSONObject spec) throws Exception {
        if (spec.has("manifest") && spec.has("manifestUrl")) throw new IllegalArgumentException("OTA_SOURCE_AMBIGUOUS");
        if (spec.has("manifest")) {
            Object raw = spec.get("manifest");
            JSONObject envelope;
            try { envelope = raw instanceof JSONObject o ? o : new JSONObject(String.valueOf(raw)); }
            catch (Exception invalid) { throw new IllegalArgumentException("OTA_MANIFEST_INVALID"); }
            // Inline (pushed or pasted) manifests without their own baseUrl fetch artifacts next to the configured manifest.
            String configured = cfg.optString("manifestUrl");
            return new Source(envelope, configured.isEmpty() ? "" : manifestUrl(configured, cfg));
        }
        String url = spec.has("manifestUrl") ? spec.optString("manifestUrl") : cfg.optString("manifestUrl");
        if (url.isEmpty()) throw new IllegalStateException("OTA_MANIFEST_URL_REQUIRED");
        String base = manifestUrl(url, cfg);
        String text = new String(fetchBounded(URI.create(base + url.substring(url.lastIndexOf('/'))), MAX_MANIFEST_BYTES), StandardCharsets.UTF_8);
        try { return new Source(new JSONObject(text), base); }
        catch (Exception invalid) { throw new IllegalArgumentException("OTA_MANIFEST_INVALID"); }
    }

    /** Verify the signed envelope with the configured key; returns the validated payload. */
    JSONObject verify(JSONObject envelope, JSONObject cfg) throws Exception {
        if (!ENVELOPE_SCHEMA.equals(envelope.optString("schema"))) throw new IllegalArgumentException("OTA_MANIFEST_INVALID");
        String payloadText = envelope.optString("payload");
        JSONObject signature = envelope.optJSONObject("signature");
        if (payloadText.isEmpty() || payloadText.length() > MAX_PAYLOAD_CHARS || signature == null) throw new IllegalArgumentException("OTA_MANIFEST_INVALID");
        String alg = cfg.getString("alg");
        if (!alg.equals(signature.optString("alg"))) throw new SecurityException("OTA_SIGNATURE_ALG_MISMATCH");
        if (!keyId(cfg).equals(signature.optString("keyId"))) throw new SecurityException("OTA_KEY_MISMATCH");
        byte[] payload = payloadText.getBytes(StandardCharsets.UTF_8);
        String value = signature.optString("value");
        boolean ok;
        if (alg.equals(ALG_HMAC)) {
            ok = MessageDigest.isEqual(hmac(hmacSecret(cfg), payload).getBytes(StandardCharsets.UTF_8), value.getBytes(StandardCharsets.UTF_8));
        } else {
            byte[] raw;
            try { raw = Base64.getDecoder().decode(value); }
            catch (IllegalArgumentException invalid) { throw new SecurityException("OTA_SIGNATURE_INVALID"); }
            Signature verifier = ed25519Signature();
            verifier.initVerify(ed25519Key(cfg.getString("publicKey")));
            verifier.update(payload);
            ok = raw.length == 64 && verifier.verify(raw);
        }
        if (!ok) throw new SecurityException("OTA_SIGNATURE_INVALID");
        return payload(payloadText);
    }

    /** The payload's shape: schema, flavor, git SHA, creation time, artifacts with file name, size and SHA-256. */
    static JSONObject payload(String text) {
        JSONObject p;
        try { p = new JSONObject(text); }
        catch (Exception invalid) { throw new IllegalArgumentException("OTA_MANIFEST_INVALID"); }
        if (!MANIFEST_SCHEMA.equals(p.optString("schema")) || !FLAVOR.equals(p.optString("flavor"))) throw new IllegalArgumentException("OTA_MANIFEST_INVALID");
        if (!p.optString("gitSha").matches(GIT_SHA) || !(p.opt("createdAt") instanceof Number) || p.optLong("createdAt") <= 0
                || p.optString("version").length() > 64) throw new IllegalArgumentException("OTA_MANIFEST_INVALID");
        JSONObject artifacts = p.optJSONObject("artifacts");
        if (artifacts == null || artifacts.length() == 0) throw new IllegalArgumentException("OTA_MANIFEST_EMPTY");
        for (Iterator<String> it = artifacts.keys(); it.hasNext(); ) {
            String name = it.next();
            JSONObject a = artifacts.optJSONObject(name);
            if (!COMPONENTS.contains(name) || a == null) throw new IllegalArgumentException("OTA_MANIFEST_COMPONENT_INVALID");
            if (!a.optString("file").matches(FILE) || !a.optString("sha256").matches(SHA256)
                    || !(a.opt("size") instanceof Number) || a.optLong("size") <= 0 || a.optLong("size") > MAX_ARTIFACT_BYTES)
                throw new IllegalArgumentException("OTA_MANIFEST_ARTIFACT_INVALID");
            if (a.has("url")) throw new IllegalArgumentException("OTA_MANIFEST_ARTIFACT_INVALID");
            if (PACKAGES.containsKey(name) && a.has("package") && !PACKAGES.get(name).equals(a.optString("package")))
                throw new SecurityException("OTA_MANIFEST_PACKAGE_INVALID");
        }
        return p;
    }

    /** Older than what was last applied? (Replaying an old, validly signed manifest would be a downgrade.) */
    private boolean stale(JSONObject payload) throws Exception {
        JSONObject installed = state.optJSONObject("installed");
        return installed != null && payload.getLong("createdAt") < installed.optLong("createdAt");
    }

    private URI artifactUrl(JSONObject cfg, Source source, JSONObject payload, JSONObject artifact) throws Exception {
        String base = payload.has("baseUrl") ? trustedBase(payload.optString("baseUrl"), cfg) : source.base;
        if (base.isEmpty()) throw new IllegalArgumentException("OTA_BASE_URL_REQUIRED");
        return URI.create(base + "/" + artifact.getString("file"));
    }

    static String keyId(JSONObject cfg) throws Exception {
        if (ALG_HMAC.equals(cfg.optString("alg"))) return "hmac:" + sha256(hmacSecret(cfg)).substring(0, 16);
        return "ed25519:" + sha256(Base64.getDecoder().decode(cfg.optString("publicKey"))).substring(0, 16);
    }

    /** Owner-only file, 32 to 4096 characters, read at use time; the value never leaves this method's callers. */
    static byte[] hmacSecret(JSONObject cfg) throws Exception {
        File file = new File(cfg.optString("hmacSecretFile"));
        if (!file.isFile()) throw new IllegalStateException("OTA_SECRET_MISSING");
        try {
            for (PosixFilePermission bit : Files.getPosixFilePermissions(file.toPath()))
                if (bit.name().startsWith("GROUP_") || bit.name().startsWith("OTHERS_")) throw new SecurityException("OTA_SECRET_PERMISSIONS");
        } catch (UnsupportedOperationException nonPosix) { /* Test filesystems without POSIX modes. */ }
        if (file.length() > 4096) throw new IllegalStateException("OTA_SECRET_INVALID");
        String value = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).trim();
        if (value.length() < 32) throw new IllegalStateException("OTA_SECRET_WEAK");
        return value.getBytes(StandardCharsets.UTF_8);
    }

    static PublicKey ed25519Key(String base64) throws Exception {
        byte[] der;
        try { der = Base64.getDecoder().decode(base64 == null ? "" : base64); }
        catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("OTA_PUBLIC_KEY_INVALID"); }
        if (der.length != 44) throw new IllegalArgumentException("OTA_PUBLIC_KEY_INVALID");
        try { return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(der)); }
        catch (NoSuchAlgorithmException missing) { throw new IllegalStateException("OTA_ED25519_UNAVAILABLE"); }
        catch (java.security.spec.InvalidKeySpecException invalid) { throw new IllegalArgumentException("OTA_PUBLIC_KEY_INVALID"); }
    }

    private static Signature ed25519Signature() {
        try { return Signature.getInstance("Ed25519"); }
        catch (NoSuchAlgorithmException missing) { throw new IllegalStateException("OTA_ED25519_UNAVAILABLE"); }
    }

    // ---------------------------------------------------------------- device steps

    /** The installed `base.apk` file for an APK component, or null when not installed or unreadable. */
    private File currentApkFile(String component) {
        try {
            Result path = device.exec(List.of(SH + "pm", "path", PACKAGES.get(component)), Map.of(), TOOL_TIMEOUT_MS);
            for (String line : path.output().split("\n")) {
                line = line.trim();
                if (line.startsWith("package:") && line.endsWith("/base.apk")) {
                    File apk = new File(line.substring(8));
                    if (apk.isFile()) return apk;
                }
            }
        } catch (Exception unreadable) { /* Unknown counts as missing. */ }
        return null;
    }

    /** SHA-256 of what is installed now: the live Broker jar, or the package's base.apk from `pm path`. */
    private String currentSha(JSONObject cfg, String component) {
        try {
            if (component.equals("broker")) {
                File live = new File(cfg.optString("brokerPath", DEFAULT_BROKER));
                return live.isFile() ? sha256(live) : "";
            }
            File apk = currentApkFile(component);
            return apk != null ? sha256(apk) : "";
        } catch (Exception unreadable) { /* Unknown counts as different: the update installs it. */ }
        return "";
    }

    private void installApk(String component, File apk, String expectedSha) throws Exception {
        // `-r` replaces in place and keeps the app's data; never uninstall, never clear.
        Result result = device.exec(List.of(SH + "pm", "install", "-r", apk.getPath()), Map.of(), PM_TIMEOUT_MS);
        if (result.exit() != 0 || !result.output().contains("Success"))
            throw new IOException("OTA_PM_INSTALL_FAILED:" + component + ":" + ProactiveEventSources.clip(result.output().trim(), 160, false));
        if (!expectedSha.equals(currentSha(new JSONObject(), component))) throw new IOException("OTA_PM_VERIFY_FAILED:" + component);
    }

    /** Restore backed-up APKs (`pm install -r -d`, keeping user data) so APK and Broker versions stay consistent. */
    private void restoreApks(JSONObject apkBackups, List<String> onlyComponents) throws Exception {
        if (apkBackups == null || apkBackups.length() == 0) return;
        List<String> targets = new ArrayList<>();
        if (onlyComponents != null) {
            for (int i = onlyComponents.size() - 1; i >= 0; i--) targets.add(onlyComponents.get(i));
        } else {
            targets.add("agent");
            targets.add("assistant");
        }
        List<String> failures = new ArrayList<>();
        for (String component : targets) {
            JSONObject record = apkBackups.optJSONObject(component);
            if (record == null) continue;
            try {
                File backup = new File(record.getString("path"));
                String expectedSha = record.getString("sha256");
                if (!backup.isFile() || !sha256(backup).equals(expectedSha)) throw new IOException("OTA_APK_BACKUP_MISMATCH:" + component);
                Result result = device.exec(List.of(SH + "pm", "install", "-r", "-d", backup.getPath()), Map.of(), PM_TIMEOUT_MS);
                if (result.exit() != 0 || !result.output().contains("Success"))
                    throw new IOException("OTA_PM_ROLLBACK_FAILED:" + component + ":" + ProactiveEventSources.clip(result.output().trim(), 160, false));
                if (!expectedSha.equals(currentSha(new JSONObject(), component))) throw new IOException("OTA_PM_ROLLBACK_VERIFY_FAILED:" + component);
            } catch (Exception failed) {
                failures.add(String.valueOf(failed.getMessage()));
            }
        }
        if (!failures.isEmpty()) throw new IOException(String.join("; ", failures));
    }

    /** Boot the staged jar in its own app_process (OtaSelfTest) before anything live changes. */
    private void probe(File jar, File work, int seconds) throws Exception {
        freshDirectory(work);
        Result result = device.exec(List.of(SH + "app_process", SH, "org.agentos.lab.OtaSelfTest", work.getPath()),
                Map.of("CLASSPATH", jar.getPath()), seconds * 1000L);
        deleteTree(work);
        if (result.exit() != 0 || !result.output().contains(SELFTEST_OK))
            throw new IOException("OTA_SELFTEST_FAILED:" + ProactiveEventSources.clip(result.output().trim(), 160, false));
    }

    /** Owner, group, mode and SELinux context of the live jar; refuse to go on without all four. */
    private JSONObject attributes(File live) throws Exception {
        Result context = device.exec(List.of(SH + "ls", "-Zd", live.getPath()), Map.of(), TOOL_TIMEOUT_MS);
        String label = context.output().trim().split("\\s+")[0];
        if (context.exit() != 0 || !label.matches("[a-z_]+:[a-z_]+:[a-z0-9_]+:s0(:[a-z0-9,.]+)?")) throw new IOException("OTA_SELINUX_CONTEXT_UNREADABLE");
        Result stat = device.exec(List.of(SH + "stat", "-c", "%u %g %a", live.getPath()), Map.of(), TOOL_TIMEOUT_MS);
        String[] parts = stat.output().trim().split("\\s+");
        if (stat.exit() != 0 || parts.length != 3 || !parts[0].matches("[0-9]{1,6}") || !parts[1].matches("[0-9]{1,6}") || !parts[2].matches("[0-7]{3,4}"))
            throw new IOException("OTA_PERMISSIONS_UNREADABLE");
        return new JSONObject().put("context", label).put("uid", Integer.parseInt(parts[0])).put("gid", Integer.parseInt(parts[1])).put("mode", parts[2]);
    }

    private void tool(String name, String... args) throws Exception {
        List<String> argv = new ArrayList<>();
        argv.add(SH + name);
        argv.addAll(List.of(args));
        Result result = device.exec(argv, Map.of(), TOOL_TIMEOUT_MS);
        if (result.exit() != 0) throw new IOException("OTA_" + name.toUpperCase(Locale.ROOT) + "_FAILED");
    }

    /** The live jar's directory must be writable now (an overlay remount happens once, outside OTA). */
    private void writable(File directory) throws IOException {
        if (directory == null || !directory.isDirectory() || !Files.isWritable(directory.toPath())) throw new IOException("OTA_BROKER_READONLY");
    }

    private void download(URI url, File target, long size, String sha) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long total = 0;
        try (InputStream in = fetcher.open(url); FileOutputStream out = new FileOutputStream(target)) {
            owner(target, "rw-------");
            byte[] buffer = new byte[65_536];
            for (int n; (n = in.read(buffer)) > 0; ) {
                total += n;
                if (total > size) throw new IOException("OTA_SIZE_MISMATCH:" + target.getName());
                digest.update(buffer, 0, n);
                out.write(buffer, 0, n);
            }
            out.getFD().sync();
        } catch (IOException failed) {
            Files.deleteIfExists(target.toPath());
            String message = String.valueOf(failed.getMessage());
            throw message.startsWith("OTA_") ? failed : new IOException("OTA_DOWNLOAD_FAILED:" + target.getName());
        }
        if (total != size) { Files.deleteIfExists(target.toPath()); throw new IOException("OTA_SIZE_MISMATCH:" + target.getName()); }
        if (!hex(digest.digest()).equals(sha)) { Files.deleteIfExists(target.toPath()); throw new IOException("OTA_SHA256_MISMATCH:" + target.getName()); }
    }

    private byte[] fetchBounded(URI url, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = fetcher.open(url)) {
            byte[] buffer = new byte[8192];
            for (int n; (n = in.read(buffer)) > 0; ) {
                if (out.size() + n > limit) throw new IOException("OTA_MANIFEST_TOO_LARGE");
                out.write(buffer, 0, n);
            }
        } catch (IOException failed) {
            String message = String.valueOf(failed.getMessage());
            throw message.startsWith("OTA_") ? failed : new IOException("OTA_MANIFEST_UNREACHABLE");
        }
        return out.toByteArray();
    }

    // ---------------------------------------------------------------- job bookkeeping

    private JSONObject job() throws Exception { return state.getJSONObject("job"); }

    private synchronized void step(String name, String component) throws Exception {
        JSONObject job = state.optJSONObject("job");
        if (job == null) return;
        job.getJSONArray("steps").put(new JSONObject().put("step", name).put("component", component).put("at", clock.getAsLong()));
        job.put("step", name);
        stateFile.save(state);
    }

    private synchronized void finishJob(String outcome, String error, JSONObject payload) throws Exception {
        JSONObject job = state.optJSONObject("job");
        if (job == null) return;
        long now = clock.getAsLong();
        job.put("state", outcome).put("finishedAt", now).put("durationMs", now - job.optLong("startedAt", now))
                .put("rolledBack", job.optBoolean("rolledBack", false));
        if (error != null) job.put("error", error);
        if ("succeeded".equals(outcome) && payload != null) markInstalled(job, manifestRecord(payload));
        state.remove("job");
        remember(state, job);
        queueReport(job);
        stateFile.save(state);
        if (state.has("report") && !state.getJSONObject("report").optBoolean("sent")) sendReportAsync();
    }

    private void markInstalled(JSONObject job, JSONObject manifest) throws Exception {
        state.put("installed", new JSONObject(manifest.toString()).put("appliedAt", clock.getAsLong()).put("jobId", job.optString("id")));
    }

    private static JSONObject manifestRecord(JSONObject payload) throws Exception {
        return new JSONObject().put("gitSha", payload.getString("gitSha")).put("version", payload.optString("version"))
                .put("createdAt", payload.getLong("createdAt"));
    }

    private static void remember(JSONObject state, JSONObject job) throws Exception {
        JSONObject last = new JSONObject(job.toString());
        last.remove("steps");
        state.put("last", job);
        JSONArray history = state.optJSONArray("history") == null ? new JSONArray() : state.getJSONArray("history");
        history.put(last);
        while (history.length() > HISTORY) history.remove(0);
        state.put("history", history);
    }

    // ---------------------------------------------------------------- small helpers

    static boolean contains(JSONArray array, String value) {
        if (array == null) return false;
        for (int i = 0; i < array.length(); i++) if (value.equals(array.optString(i))) return true;
        return false;
    }

    static String sha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[65_536];
            for (int n; (n = in.read(buffer)) > 0; ) digest.update(buffer, 0, n);
        }
        return hex(digest.digest());
    }

    static String sha256(byte[] data) throws Exception { return hex(MessageDigest.getInstance("SHA-256").digest(data)); }

    static String hmac(byte[] secret, byte[] data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        return hex(mac.doFinal(data));
    }

    static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
        return out.toString();
    }

    private static void owner(File path, String mode) { HaiproStateFile.owner(path, mode); }

    private static void write(File file, String text) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            owner(file, "rw-------");
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
    }

    /** A per-update directory, emptied first; only it is made owner-only, never the configured root above it. */
    private static void freshDirectory(File directory) throws IOException {
        deleteTree(directory);
        if (!directory.mkdirs()) throw new IOException("OTA_STAGING_UNAVAILABLE");
        owner(directory, "rwx------");
    }

    /** A configured root: created owner-only when missing; an existing one (e.g. /data/local/tmp) keeps its mode. */
    private static void ensureRoot(File root, String code) throws IOException {
        if (root.isDirectory()) return;
        if (!root.mkdirs()) throw new IOException(code);
        owner(root, "rwx------");
    }

    static void deleteTree(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory() && !Files.isSymbolicLink(file.toPath())) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) deleteTree(child);
        }
        if (!file.delete()) System.err.println("HaiPro OTA: could not delete " + file.getName());
    }

    // ---------------------------------------------------------------- production implementations

    /** HttpURLConnection: no redirects (a redirect could leave the trusted host), 200 only, bounded waits. */
    static final Fetcher HTTP = url -> {
        HttpURLConnection connection = (HttpURLConnection) url.toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(READ_TIMEOUT_MS);
        int status = connection.getResponseCode();
        if (status != 200) {
            connection.disconnect();
            throw new IOException("OTA_HTTP_" + status);
        }
        InputStream body = connection.getInputStream();
        return new InputStream() {
            @Override public int read() throws IOException { return body.read(); }
            @Override public int read(byte[] b, int off, int len) throws IOException { return body.read(b, off, len); }
            @Override public void close() throws IOException { try { body.close(); } finally { connection.disconnect(); } }
        };
    };

    static final Device PRODUCTION = new Device() {
        @Override public Result exec(List<String> argv, Map<String, String> env, long timeoutMs) throws Exception {
            ProcessBuilder builder = new ProcessBuilder(argv).redirectErrorStream(true);
            builder.environment().putAll(env);
            java.lang.Process process = builder.start();
            process.getOutputStream().close();
            ByteArrayOutputStream collected = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                byte[] buffer = new byte[4096];
                try (InputStream in = process.getInputStream()) {
                    for (int n; (n = in.read(buffer)) > 0; ) synchronized (collected) { if (collected.size() < 65_536) collected.write(buffer, 0, n); }
                } catch (IOException ignored) { /* Process ended. */ }
            }, "haipro-ota-exec");
            reader.setDaemon(true);
            reader.start();
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return new Result(-1, "TIMEOUT");
            }
            reader.join(2000);
            synchronized (collected) { return new Result(process.exitValue(), collected.toString("UTF-8")); }
        }

        @Override public void restartBroker() {
            Thread exit = new Thread(() -> {
                try { Thread.sleep(1500); } catch (InterruptedException ignored) { /* Exit anyway. */ }
                System.exit(0);
            }, "haipro-ota-restart");
            exit.setDaemon(false);
            exit.start();
        }

        @Override public void halt(int status) { Runtime.getRuntime().halt(status); }
    };
}
