// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The resident on-phone hot patcher (Live-OS spec §4.3, PR B3): read a module from the evolve kit, let the Agent
 * edit it, then {@code hotpatch/apply} links it ({@link MicroLinker}), folds it into the cumulative
 * {@link OverlaySet}, signs a v3 overlay manifest with the device key ({@link HotPatchSigner}) and drops both
 * into TakuAgent's inbox ({@link HotInboxDelivery}). No process is started and no computer is involved; the
 * app's watchdog rolls back anything that misses the trial deadline.
 *
 * <p>State lives in {@code <evolveRoot>/work/hotpatch/state.json}: the installed kit, the last rollback index,
 * the committed overlay set and at most one pending one (a build the app has not committed yet). A rolled-back or
 * refused build never becomes the base of the next apply. Each apply is appended to {@code journal.ndjson}.
 *
 * <p>Poison is remembered by content, not by build id: every rollback index re-signs the same overlay under a new
 * {@code buildId}, so the app's {@code quarantine.list} alone would let a verbatim re-push crash it again.
 * {@code <evolveRoot>/work/hotpatch/quarantine.json} ({@link Quarantine}) keeps the SHA-256 of every overlay the
 * watchdog rolled back (per kit base), and an apply that renders the same bytes is refused with
 * {@code HOTPATCH_QUARANTINED} before anything is signed or delivered.
 */
final class OnDeviceHotPatchService {
    static final String STATE_SCHEMA = "haipro.hotpatch-state/1";
    static final long DEFAULT_WAIT_MS = 5_000;
    static final long MAX_WAIT_MS = 30_000;
    static final int MAX_OVERLAY_BYTES = 8 * 1024 * 1024;
    static final int COMPACT_SUGGESTED_BYTES = 256 * 1024;
    private static final long MAX_JOURNAL_BYTES = 1024 * 1024;

    static final class Config {
        File evolveRoot = new File("/data/haipro/evolve");
        File appData = new File("/data/user/0/org.agentos.agent");
        File trustFile = new File("/system_ext/etc/haipro/hot-bundle-trust.json");
        HotInboxDelivery.Fs fs = HotInboxDelivery.platformFs();
        /** Seconds for the manifest's {@code createdAt}; overridable so tests are deterministic. */
        java.util.function.LongSupplier epochSeconds = () -> System.currentTimeMillis() / 1000;
    }

    private final Config config;
    private final HotInboxDelivery delivery;
    private final ReentrantLock lock = new ReentrantLock();
    private HotPatchSigner signer;
    private EvolveKit kit;
    private boolean loaded;
    private long rollbackIndex;
    private OverlaySet committed;
    /** The two committed source sets let a later watchdog rollback recover the previous slot after restart. */
    private OverlaySet previous;
    private HotInboxDelivery.BaseSlot effectiveBase;
    private final java.util.LinkedHashMap<String, JSONObject> receipts = new java.util.LinkedHashMap<>();
    private OverlaySet pendingSet;
    private String pendingBuildId;
    /** Only populated on restart. Never infer non-publication from phase or missing app files. */
    private String interruptedAuthor;
    private JSONObject last;
    private Quarantine quarantine;
    private volatile JSONObject snapshot = new JSONObject();

    OnDeviceHotPatchService(Config config) {
        this.config = config;
        this.delivery = new HotInboxDelivery(config.appData, config.fs);
    }

    File workDir() { return new File(new File(config.evolveRoot, "work"), "hotpatch"); }
    File keysDir() { return new File(config.evolveRoot, "keys"); }
    File kitsDir() { return new File(config.evolveRoot, "kits"); }

    // ---------------------------------------------------------------------------------------------- actions

    JSONObject status() throws Exception { return status(new JSONObject()); }

    JSONObject status(JSONObject args) throws Exception {
        if (!lock.tryLock(50, TimeUnit.MILLISECONDS)) {
            JSONObject busy = new JSONObject(snapshot.toString());
            busy.remove("effective");
            return busy.put("busy", true);
        }
        try {
            load();
            reconcile();
            JSONObject result = publish();
            JSONObject effective = result.getJSONObject("effective");
            if (args.optBoolean("effectiveSnapshot") && effective.optBoolean("available")) {
                JSONObject modules = new JSONObject();
                if (committed != null) {
                    for (String key : committed.keys()) {
                        String source = committed.get(key).source;
                        if (source == null) throw new HotPatchRejected("HOTPATCH_STATE_INVALID", "missing source for " + key);
                        modules.put(key, source);
                    }
                }
                effective.put("modules", modules);
            }
            if (args.has("receiptBuildId")) {
                JSONObject receipt = receipts.get(args.getString("receiptBuildId"));
                result.put("receipt", receipt == null ? JSONObject.NULL : new JSONObject(receipt.toString()));
            }
            return result;
        } finally {
            lock.unlock();
        }
    }

    // Only the Assistant's system-UID gateway can call this on behalf of the signed owner UI.
    // Never expose signing operations or key paths to that client. The device key is generated
    // in the Broker's private directory. Merely reading its public half cannot activate a base.
    JSONObject deviceTrust(String baseId) throws Exception {
        if (!lock.tryLock(200, TimeUnit.MILLISECONDS)) throw new HotPatchRejected("LIVE_BASE_BUSY", "retry later");
        try {
            requireNotDisabled();
            signer = HotPatchSigner.loadOrCreate(keysDir(), true);
            JSONObject trust = new JSONObject().put("schema", HotPatchSigner.TRUST_SCHEMA)
                    .put("keys", new JSONArray().put(new JSONObject(signer.trustEntry())));
            return new JSONObject().put("baseBuildId", baseId).put("trust", trust);
        } finally {
            lock.unlock();
        }
    }

    // Process-local attestation that the installed, platform-signed host has actually loaded
    // this public key. Never read a second trust file from a writable directory.
    private File delegatedApk;
    private String delegatedKey;
    private long delegatedLength;
    private long delegatedModified;

    private boolean delegated() {
        return delegatedApk != null && signer != null && signer.keyId().equals(delegatedKey)
                && delegatedApk.isFile() && delegatedLength == delegatedApk.length()
                && delegatedModified == delegatedApk.lastModified();
    }

    interface InstallSource { void install() throws Exception; }

    /** Call with the liveui lock held. The regular kit/apply paths serialize under these same locks. */
    JSONObject bootstrap(File apk, JSONObject runtime, String id, File vendor, File app, File evolve,
                         String vendorSha, String appSha, String linkDigest, boolean repair, InstallSource installSource) throws Exception {
        if (!lock.tryLock()) throw new HotPatchRejected("LIVE_BASE_BUSY", "another update is in progress");
        try {
            load();
            requireNotDisabled();
            requireSettled(new JSONObject(), false);
            if (kit != null && !id.equals(kit.baseBuildId))
                throw new HotPatchRejected("LIVE_BASE_CONFLICT", "keep installed kit");
            if (signer == null) signer = HotPatchSigner.loadOrCreate(keysDir(), false);
            JSONArray trusted = runtime.optJSONArray("trustedKeys");
            boolean found = false;
            if (signer != null && trusted != null) {
                for (int i = 0; i < trusted.length(); i++) found |= signer.keyId().equals(trusted.opt(i));
            }
            if (!found || !runtime.optBoolean("enabled") || runtime.optInt("hostAbi") != 1)
                throw new HotPatchRejected("LIVE_BASE_HOST_UNTRUSTED", "host has not loaded the local signer");
            JSONObject plan = runtime.optJSONObject("plan");
            if (plan == null || !plan.optBoolean("delivered"))
                throw new HotPatchRejected("LIVE_BASE_HOST_NOT_STARTED", "open the host and try again");
            HotInboxDelivery.AppState state = delivery.appState();
            if (state == null || !state.json.isNull("goldenLock"))
                throw new HotPatchRejected("LIVE_BASE_STATE_UNKNOWN", "cannot confirm a safe launch");
            if (state.quarantined.contains(id))
                throw new HotPatchRejected("HOTPATCH_QUARANTINED", "factory build failed its trial");
            if (!state.json.isNull("pending") || !"COMMITTED".equals(state.status) || delivery.inboxWaiting())
                return new JSONObject().put("baseBuildId", id).put("outcome", "pending").put("ready", false);

            HotInboxDelivery.BaseSlot active = delivery.committedBase(state, vendorSha, appSha);
            boolean initializing = active == null;
            if (repair) {
                File record = new File(workDir(), "state.json");
                if (initializing || !Files.isRegularFile(record.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        || !id.equals(new JSONObject(new String(Files.readAllBytes(record.toPath()), StandardCharsets.UTF_8)).opt("kit"))
                        || !active.buildId.equals(plan.opt("buildId")) || !plan.optBoolean("committed")
                        || !matches(committed, active))
                    throw new HotPatchRejected("LIVE_BASE_MISMATCH", "repair requires the exact, running, committed lineage");
            } else if (initializing) {
                if (!"builtin".equals(state.active) || !plan.isNull("buildId")
                        || state.record("a") != null || state.record("b") != null || kit != null || committed != null)
                    throw new HotPatchRejected("LIVE_BASE_CONFLICT", "existing slot or kit must be preserved");
            } else if (!id.equals(active.buildId) || active.overlaySha != null) {
                if (kit == null || !id.equals(kit.baseBuildId) || !active.buildId.equals(plan.opt("buildId"))
                        || !plan.optBoolean("committed"))
                    throw new HotPatchRejected("LIVE_BASE_CONFLICT", "existing hot update must be preserved");
            } else if (!active.buildId.equals(plan.opt("buildId")) || !plan.optBoolean("committed")) {
                return new JSONObject().put("baseBuildId", id).put("outcome", "pending").put("ready", false);
            }
            if (!apk.isFile()) throw new HotPatchRejected("LIVE_BASE_HOST_CHANGED", "installed package changed");
            if (kit != null && !kit.linkDigest().equals(linkDigest))
                throw new HotPatchRejected("LIVE_BASE_MISMATCH", "another link table is installed");

            if (initializing) {
                long index = Math.addExact(Math.max(rollbackIndex, state.maxRollbackIndex()), 1L);
                byte[] manifest = signer.signFactoryManifest(id,
                        new HotPatchSigner.LayerRef(vendorSha, vendor.length()), new HotPatchSigner.LayerRef(appSha, app.length()),
                        index, config.epochSeconds.getAsLong());
                delivery.ensureAutoCut();
                requireNotDisabled();
                HotInboxDelivery.Result result = delivery.deliverFactory(vendor, app, manifest, 10_000);
                JSONObject out = new JSONObject().put("baseBuildId", id).put("outcome", result.outcome)
                        .put("phase", result.phase).put("code", result.code).put("ready", false);
                if (!"committed".equals(result.outcome)) return out;
                state = delivery.appState();
                active = delivery.committedBase(state, vendorSha, appSha);
                if (active == null || !id.equals(active.buildId) || active.rollbackIndex != index
                        || !"COMMITTED".equals(state.status))
                    throw new HotPatchRejected("LIVE_BASE_STATE_UNKNOWN", "cannot confirm exact factory commit");
            }
            // A kill after commitment can resume here. Never advance an editor before the host.
            if (kit == null || repair) {
                try {
                    installKit(evolve.getPath());
                } catch (Exception failed) {
                    kit = null;
                    throw failed;
                }
            }
            if (!linkDigest.equals(EvolveKit.open(new File(kitsDir(), id)).linkDigest()))
                throw new HotPatchRejected("LIVE_BASE_MISMATCH", "link table differs from authenticated package");
            installSource.install();
            requireNotDisabled();
            delegatedApk = apk;
            delegatedKey = signer.keyId();
            delegatedLength = apk.length();
            delegatedModified = apk.lastModified();
            reconcile();
            JSONObject status = publish();
            boolean ready = status.getBoolean("enabled") && effectiveBase != null
                    && effectiveBase.buildId.equals(active.buildId);
            return new JSONObject().put("baseBuildId", id).put("effectiveBuildId", active.buildId)
                    .put("outcome", initializing ? "committed" : "existing")
                    .put("ready", ready).put("keyId", signer.keyId()).put("rollbackIndex", active.rollbackIndex);
        } finally {
            lock.unlock();
        }
    }

    JSONObject enable() throws Exception {
        lock.lock();
        try {
            load();
            requireNotDisabled();
            signer = HotPatchSigner.loadOrCreate(keysDir(), true);
            boolean changed = !delegated() && mergeTrust();
            boolean autoCutCreated = delivery.ensureAutoCut();
            JSONObject state = publish();
            if (!state.getBoolean("enabled")) throw new HotPatchRejected(
                    state.getString("activationProblem"), "incomplete hot patch configuration");
            return new JSONObject().put("keyId", signer.keyId()).put("trustInstalled", true).put("trustFile", config.trustFile.getPath())
                    .put("autoCut", true).put("autoCutCreated", autoCutCreated).put("appRestartNeeded", changed || autoCutCreated)
                    .put("runtimeConfirmed", false);
        } finally {
            lock.unlock();
        }
    }

    JSONObject installKit(String path) throws Exception {
        if (path == null || path.isEmpty()) throw new HotPatchRejected("HOTPATCH_ARG_INVALID", "path is required");
        lock.lock();
        try {
            load();
            reconcile();
            requireSettled(new JSONObject(), false);
            EvolveKit installed = EvolveKit.install(new File(path), kitsDir(), staged -> {
                if (delivery.findBase(staged.vendor.sha256, staged.app.sha256) == null) {
                    throw new HotPatchRejected("HOTPATCH_KIT_BASE_MISMATCH", "no TakuAgent slot holds base " + staged.baseBuildId
                            + " (vendor " + staged.vendor.sha256.substring(0, 12) + ", app " + staged.app.sha256.substring(0, 12) + "); ship that base first");
                }
            });
            kit = installed;
            effectiveBase = null;
            if (committed != null && !committed.baseBuildId.equals(kit.baseBuildId)) committed = null;
            if (previous != null && !previous.baseBuildId.equals(kit.baseBuildId)) previous = null;
            save();
            publish();
            return new JSONObject().put("baseBuildId", kit.baseBuildId).put("modules", kit.modules).put("linkTable", kit.table.size());
        } finally {
            lock.unlock();
        }
    }

    /** {@code key}: one module's source (overlay first, then kit). Without {@code key}: module keys matching {@code query}. */
    JSONObject moduleGet(JSONObject spec) throws Exception {
        lock.lock();
        try {
            load();
            EvolveKit k = requireKit();
            reconcile();
            String key = spec.optString("key", "");
            OverlaySet current = currentSet();
            if (key.isEmpty()) {
                String query = spec.optString("query", "");
                int limit = Math.max(1, Math.min(500, spec.optInt("limit", 200)));
                JSONArray keys = new JSONArray();
                int total = 0;
                Set<String> seen = new HashSet<>();
                List<String> candidates = new ArrayList<>(current.keys());
                for (String id : k.table.ids.keySet()) if (!MicroLinker.isVendorKey(id)) candidates.add(id);
                for (String candidate : candidates) {
                    if (!seen.add(candidate) || (!query.isEmpty() && !candidate.contains(query))) continue;
                    if (++total <= limit) keys.put(candidate);
                }
                return new JSONObject().put("modules", keys).put("total", total).put("baseBuildId", k.baseBuildId);
            }
            OverlaySet.Entry entry = current.get(key);
            if (entry != null && entry.source != null) {
                return new JSONObject().put("key", key).put("source", entry.source).put("origin", "overlay");
            }
            String source = k.moduleSource(key);
            if (source == null) throw new HotPatchRejected("HOTPATCH_MODULE_UNKNOWN", key + " is not a first-party module of base " + k.baseBuildId);
            return new JSONObject().put("key", key).put("source", source).put("origin", "kit");
        } finally {
            lock.unlock();
        }
    }

    JSONObject apply(JSONArray modules, JSONArray remove, String note, long waitMs, String actor) throws Exception {
        return apply(modules, remove, note, waitMs, actor, new JSONObject());
    }

    JSONObject apply(JSONArray modules, JSONArray remove, String note, long waitMs, String actor, JSONObject guards) throws Exception {
        return apply(modules, remove, note, waitMs, actor, guards, null);
    }

    /** Direct in-process call only. Do not accept an author privilege flag from hotpatch/apply.
     * Release the writer while the app loads, then reconcile this exact receipt, never 'last'. */
    JSONObject applyAuthor(JSONObject spec, String caller, HotInboxDelivery.AuthorFence fence) throws Exception {
        long start = System.nanoTime();
        long wait = Math.max(0, Math.min(MAX_WAIT_MS, spec.optLong("waitMs", DEFAULT_WAIT_MS)));
        JSONObject out = apply(spec.optJSONArray("modules"), spec.optJSONArray("remove"), spec.optString("note"),
                0, caller == null || caller.isEmpty() ? null : "agent:" + caller, spec, java.util.Objects.requireNonNull(fence));
        if (wait == 0 || !"pending".equals(out.opt("outcome"))) return out;
        String id = out.getString("buildId");
        HotInboxDelivery.Result observed = delivery.awaitAuthor(id, out.getString("manifestSha256"), start + wait * 1_000_000L);
        JSONObject current = status(new JSONObject().put("receiptBuildId", id));
        JSONObject receipt = current.optJSONObject("receipt");
        if (receipt == null || !id.equals(receipt.opt("buildId"))
                || receipt.optLong("rollbackIndex") != out.getLong("rollbackIndex")) return out;
        String outcome = receipt.getString("outcome");
        if ("committed".equals(outcome)) {
            JSONObject effective = current.optJSONObject("effective");
            if (effective == null || !effective.optBoolean("available") || !id.equals(effective.opt("buildId"))
                    || effective.optLong("rollbackIndex") != out.getLong("rollbackIndex")) return out;
            if (observed.committedAtNanos > 0) out.put("commitMs", (observed.committedAtNanos - start) / 1_000_000.0);
        }
        if (receipt.has("code")) out.put("code", receipt.get("code"));
        return out.put("outcome", outcome).put("phase", observed.outcome.equals(outcome) ? observed.phase : "reconciled");
    }

    private JSONObject apply(JSONArray modules, JSONArray remove, String note, long waitMs, String actor, JSONObject guards,
                             HotInboxDelivery.AuthorFence fence) throws Exception {
        long t0 = System.nanoTime();
        if ((modules == null || modules.length() == 0) && (remove == null || remove.length() == 0)) {
            throw new HotPatchRejected("HOTPATCH_ARG_INVALID", "modules or remove is required");
        }
        if (fence == null) lock.lock();
        else if (!lock.tryLock(50, TimeUnit.MILLISECONDS)) throw new HotPatchRejected("LIVE_UI_BUSY", "patcher busy");
        try {
            if (fence != null) fence.check();
            load();
            HotPatchSigner s = requireSigner();
            EvolveKit k = requireKit();
            reconcile();
            requireSettled(guards, false);
            HotInboxDelivery.BaseSlot base = requireBase(k);
            checkExpected(guards);
            if (effectiveBase == null) throw new HotPatchRejected("HOTPATCH_EFFECTIVE_UNKNOWN", "cannot determine the active base and overlay; check hotpatch/status or reset explicitly");
            OverlaySet candidate = currentSet().copy();
            long linkStart = System.nanoTime();
            if (remove != null) for (int n = 0; n < remove.length(); n++) {
                String key = remove.getString(n);
                if (!candidate.contains(key)) throw new HotPatchRejected("HOTPATCH_REMOVE_UNKNOWN", key + " is not in the overlay set");
                candidate.remove(key);
            }
            if (modules != null) linkBatch(modules, k.table, candidate);
            candidate.checkClosed(k.table);
            byte[] overlay = candidate.isEmpty() ? null : candidate.render();
            long linkMicros = (System.nanoTime() - linkStart) / 1000;
            if (overlay != null && overlay.length > MAX_OVERLAY_BYTES) throw new HotPatchRejected("HOTPATCH_OVERLAY_TOO_LARGE", overlay.length + " bytes");
            if (overlay != null) {
                String sha = HotPatchSigner.sha256Hex(overlay);
                JSONObject banned = quarantine.find(k.baseBuildId, sha);
                if (banned != null) {
                    throw new HotPatchRejected("HOTPATCH_QUARANTINED", "this overlay (sha256 " + sha.substring(0, 12) + ") was rolled back as "
                            + banned.optString("buildId") + "; change the modules before applying again");
                }
            }
            return ship(s, k, base, candidate, overlay, linkMicros, note, waitMs, actor, t0, candidate.isEmpty() ? "apply-to-base" : "apply", fence);
        } finally {
            lock.unlock();
        }
    }

    JSONObject reset(long waitMs, String actor) throws Exception {
        return reset(waitMs, actor, new JSONObject());
    }

    JSONObject reset(long waitMs, String actor, JSONObject guards) throws Exception {
        long t0 = System.nanoTime();
        lock.lock();
        try {
            load();
            HotPatchSigner s = requireSigner();
            EvolveKit k = requireKit();
            reconcile();
            requireSettled(guards, true);
            HotInboxDelivery.BaseSlot base = requireBase(k);
            checkExpected(guards);
            return ship(s, k, base, new OverlaySet(k.baseBuildId), null, 0, "reset", waitMs, actor, t0, "reset", null);
        } finally {
            lock.unlock();
        }
    }

    // ---------------------------------------------------------------------------------------------- pipeline

    /** Places every new module of the batch first (so modules of one batch may require each other), then links. */
    private static void linkBatch(JSONArray modules, MicroLinker.LinkTable table, OverlaySet candidate) throws Exception {
        List<MicroLinker.Source> parsed = new ArrayList<>();
        List<String> sources = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        for (int n = 0; n < modules.length(); n++) {
            JSONObject m = modules.getJSONObject(n);
            String source = m.getString("source");
            MicroLinker.Source header = MicroLinker.parse(source);
            if (m.has("key") && !m.getString("key").equals(header.key)) {
                throw new HotPatchRejected("HOTPATCH_MODULE_HEADER", "key " + m.getString("key") + " does not match // @module " + header.key);
            }
            if (!keys.add(header.key)) throw new HotPatchRejected("HOTPATCH_ARG_INVALID", header.key + " appears twice in one apply");
            parsed.add(header);
            sources.add(source);
        }
        Map<String, Long> placed = new HashMap<>();
        MicroLinker.Overlay view = new MicroLinker.Overlay() {
            public Long newModuleId(String key) {
                Long id = placed.get(key);
                return id != null ? id : keys.contains(key) ? null : candidate.newModuleId(key);
            }
            public String newModuleOwner(long id) {
                for (Map.Entry<String, Long> e : placed.entrySet()) if (e.getValue() == id) return e.getKey();
                String owner = candidate.newModuleOwner(id);
                return owner != null && !keys.contains(owner) ? owner : null;
            }
        };
        for (MicroLinker.Source header : parsed) {
            if (table.has(header.key)) continue;
            if (MicroLinker.isVendorKey(header.key)) {
                throw new HotPatchRejected("HOTPATCH_NEW_VENDOR_MODULE", header.key + " is a third-party module the base does not have: that needs a full build");
            }
            Long kept = candidate.newModuleId(header.key);
            placed.put(header.key, kept != null ? kept : MicroLinker.placeNewModule(header.key, table, view));
        }
        for (int n = 0; n < parsed.size(); n++) {
            MicroLinker.Linked linked = MicroLinker.link(sources.get(n), table, view);
            candidate.put(linked.key, new OverlaySet.Entry(sources.get(n), linked));
        }
    }

    private JSONObject ship(HotPatchSigner s, EvolveKit k, HotInboxDelivery.BaseSlot base, OverlaySet candidate, byte[] overlay,
                            long linkMicros, String note, long waitMs, String actor, long t0, String kind,
                            HotInboxDelivery.AuthorFence fence) throws Exception {
        long wait = waitMs < 0 ? DEFAULT_WAIT_MS : Math.min(waitMs, MAX_WAIT_MS);
        HotInboxDelivery.AppState app = delivery.appState();
        long ri = Math.max(rollbackIndex, app == null ? 0 : app.maxRollbackIndex()) + 1;
        if (fence != null) fence.check();
        long signStart = System.nanoTime();
        String buildId;
        byte[] manifest;
        if (overlay != null) {
            buildId = "hp-" + ri + "-" + HotPatchSigner.sha256Hex(overlay).substring(0, 6);
            manifest = s.signOverlayManifest(base.lineage, k.vendor, k.app, overlay, buildId, ri, config.epochSeconds.getAsLong());
        } else {
            buildId = "hp-" + ri + "-base";
            manifest = s.signBaseManifest(base.lineage, k.vendor, k.app, buildId, ri, config.epochSeconds.getAsLong());
        }
        long signMicros = (System.nanoTime() - signStart) / 1000;
        rollbackIndex = ri;
        String overlaySha = overlay == null ? null : HotPatchSigner.sha256Hex(overlay);
        if (overlaySha != null) {
            quarantine.shipped(buildId, k.baseBuildId, overlaySha);
            saveQuarantine();
        }
        // Persist the exact candidate before the manifest becomes visible. A restart can then identify
        // a successful staging even if the broker died before observe() returned.
        JSONObject out = new JSONObject().put("buildId", buildId).put("baseBuildId", base.lineage).put("rollbackIndex", ri)
                .put("overlayBytes", overlay == null ? 0 : overlay.length).put("modules", new JSONArray(candidate.keys()))
                .put("linkMicros", linkMicros).put("signMicros", signMicros)
                .put("manifestSha256", HotPatchSigner.sha256Hex(manifest))
                .put("outcome", "pending").put("phase", "preparing");
        if (overlay != null && overlay.length > COMPACT_SUGGESTED_BYTES) out.put("compactSuggested", true);
        JSONObject priorLast = last;
        last = new JSONObject(out.toString()).put("kind", kind).put("atMs", System.currentTimeMillis())
                .put("note", note == null ? "" : note).put("actor", actor == null ? JSONObject.NULL : actor);
        pendingSet = candidate;
        pendingBuildId = buildId;
        track(last);
        try {
            // A second durable write removes this one-shot proof before the first signed
            // envelope byte can reach the app. Legacy and non-author deliveries have no proof.
            save(fence == null ? null : fence.attempt);
        } catch (Exception failed) {
            pendingSet = null;
            pendingBuildId = null;
            receipts.remove(buildId);
            last = priorLast;
            throw failed;
        }
        HotInboxDelivery.Result result;
        try {
            result = delivery.deliver(overlay, overlay == null ? base.appLayer : null, manifest, wait, fence, this::save);
        } catch (Exception failed) {
            if (fence != null && fence.published()) throw failed; // only a host verdict may settle it
            // Delivery failures before the manifest is published are definitive. Keep the
            // operator-visible cancellation distinct from an I/O fault.
            String code = "HOTPATCH_DELIVERY_FAILED";
            if (fence != null && failed instanceof IOException && "LIVE_AUTHOR_CANCELLED".equals(failed.getMessage()))
                code = "LIVE_AUTHOR_CANCELLED";
            settle("rejected", "delivery", code);
            save();
            throw failed;
        }
        last.put("deliverMs", result.deliverMicros / 1000.0).put("phase", result.phase);
        if (result.committedAtNanos > 0) last.put("commitMs", (result.committedAtNanos - t0) / 1_000_000.0);
        if ("rejected".equals(result.outcome) || "rolled_back".equals(result.outcome)) {
            settle(result.outcome, result.phase, result.code);
        } else if ("committed".equals(result.outcome)) {
            // The slot may already have rolled back between the poll and this point.
            reconcile();
            if (pendingBuildId != null) last.remove("commitMs");
        }
        for (String key : List.of("deliverMs", "commitMs", "outcome", "phase", "code")) {
            if (last.has(key)) out.put(key, last.get(key));
        }
        save();
        journal(last);
        publish();
        return out;
    }

    /** One durable verdict per shipment. The app may quarantine a previously committed build much later. */
    private void track(JSONObject shipment) throws Exception {
        String id = shipment.getString("buildId");
        JSONObject receipt = new JSONObject().put("buildId", id).put("outcome", shipment.getString("outcome"))
                .put("rollbackIndex", shipment.optLong("rollbackIndex")).put("baseBuildId", shipment.optString("baseBuildId"));
        receipts.put(id, receipt);
        while (receipts.size() > Quarantine.MAX_SHIPPED) receipts.remove(receipts.keySet().iterator().next());
    }

    private void settle(String outcome, String phase, String code) throws Exception {
        String id = pendingBuildId;
        if (id == null) return;
        if ("committed".equals(outcome)) {
            previous = committed;
            committed = pendingSet;
        }
        if ("rolled_back".equals(outcome) && quarantine.ban(id)) saveQuarantine();
        if (last != null && id.equals(last.optString("buildId"))) {
            last.put("outcome", outcome).put("phase", phase);
            if (code != null) last.put("code", code);
        }
        JSONObject receipt = receipts.get(id);
        if (receipt != null) {
            receipt.put("outcome", outcome);
            if (code != null) receipt.put("code", code);
        }
        pendingSet = null;
        pendingBuildId = null;
        interruptedAuthor = null;
    }

    private void checkExpected(JSONObject guards) throws Exception {
        // installKit uses this same lock. Recheck the exact compiler input before linking or signing.
        if (guards.has("expectedLinkDigest") && !requireKit().linkDigest().equals(guards.opt("expectedLinkDigest")))
            throw new HotPatchRejected("HOTPATCH_REV_CONFLICT", "link table changed since preview");
        if (!guards.has("expectedEffectiveBuildId") && !guards.has("expectedRollbackIndex")) return;
        if (effectiveBase == null
                || guards.has("expectedEffectiveBuildId") && !effectiveBase.buildId.equals(guards.getString("expectedEffectiveBuildId"))
                || guards.has("expectedRollbackIndex") && effectiveBase.rollbackIndex != guards.getLong("expectedRollbackIndex")) {
            throw new HotPatchRejected("HOTPATCH_REV_CONFLICT", "the committed build changed; re-read hotpatch/status");
        }
    }

    private void requireSettled(JSONObject args, boolean reset) throws Exception {
        if (pendingBuildId == null) return;
        if (reset && pendingBuildId.equals(args.optString("supersedePendingBuildId"))) {
            checkExpected(args);
            HotInboxDelivery.AppState state = delivery.appState();
            if (state != null && "COMMITTED".equals(state.status) && !delivery.inboxWaiting() && !state.holds(pendingBuildId)) {
                settle("dropped", "superseded", null);
                save();
                return;
            }
        }
        throw new HotPatchRejected("HOTPATCH_PENDING", "waiting for " + pendingBuildId + "; check hotpatch/status before retrying");
    }

    private JSONObject effectiveStatus() throws Exception {
        JSONObject out = new JSONObject().put("baseBuildId", kit == null ? JSONObject.NULL : kit.baseBuildId);
        if (kit == null && committed == null && pendingSet == null) {
            return out.put("available", true).put("buildId", JSONObject.NULL).put("rollbackIndex", 0);
        }
        if (effectiveBase == null) return out.put("available", false).put("reason", "HOTPATCH_EFFECTIVE_UNKNOWN");
        return out.put("available", true).put("buildId", effectiveBase.buildId).put("rollbackIndex", effectiveBase.rollbackIndex)
                .put("overlaySha256", effectiveBase.overlaySha == null ? JSONObject.NULL : effectiveBase.overlaySha);
    }

    private static boolean matches(OverlaySet set, HotInboxDelivery.BaseSlot base) throws Exception {
        return base.overlaySha == null ? set == null || set.isEmpty()
                : set != null && !set.isEmpty() && base.overlaySha.equals(HotPatchSigner.sha256Hex(set.render()));
    }

    private boolean withdrawInterruptedAuthor(String id) throws Exception {
        JSONObject receipt = receipts.get(id);
        if (interruptedAuthor == null || last == null || receipt == null || kit == null
                || !id.equals(last.opt("buildId")) || !"preparing".equals(last.opt("phase"))
                || !"pending".equals(last.opt("outcome")) || !"pending".equals(receipt.opt("outcome"))
                || last.optLong("rollbackIndex", -1) != rollbackIndex
                || receipt.optLong("rollbackIndex", -1) != rollbackIndex) return false;
        boolean reset = pendingSet.isEmpty();
        return delivery.withdrawUnpublished(interruptedAuthor, last.optString("manifestSha256", ""),
                reset ? HotInboxDelivery.APP_LAYER : HotInboxDelivery.OVERLAY,
                reset ? kit.app.sha256 : HotPatchSigner.sha256Hex(pendingSet.render()));
    }

    /** Reconcile against one slot-state snapshot. Only a matching committed slot may advance effective. */
    private void reconcile() throws Exception {
        HotInboxDelivery.AppState app = delivery.appState();
        HotInboxDelivery.BaseSlot before = effectiveBase;
        effectiveBase = null;
        if (app == null) return;
        boolean dirty = false, banned = false;
        for (String id : app.quarantined) {
            banned |= quarantine.ban(id);
            JSONObject receipt = receipts.get(id);
            if (receipt != null && !"rolled_back".equals(receipt.optString("outcome"))) {
                receipt.put("outcome", "rolled_back");
                dirty = true;
                if (last != null && id.equals(last.optString("buildId"))) {
                    last.put("outcome", "rolled_back").put("phase", "quarantined").put("reconciled", true);
                }
            }
        }
        if (banned) saveQuarantine();
        HotInboxDelivery.BaseSlot base = kit == null ? null : delivery.committedBase(app, kit.vendor.sha256, kit.app.sha256);
        if (pendingBuildId != null) {
            String id = pendingBuildId;
            if (app.quarantined.contains(id)) {
                settle("rolled_back", "quarantined", null);
            } else if (base != null && "COMMITTED".equals(app.status) && id.equals(base.buildId)
                    && base.rollbackIndex == rollbackIndex && matches(pendingSet, base)) {
                settle("committed", "committed", null);
            } else if (!delivery.inboxWaiting() && !app.holds(id)) {
                JSONObject latest = delivery.resultFor(id, last == null ? "" : last.optString("manifestSha256"));
                if (latest != null && "rejected".equals(latest.optString("result"))) {
                    settle("rejected", "staging", latest.optString("code", "REJECTED"));
                } else if ("COMMITTED".equals(app.status) && app.rollbackFloor > rollbackIndex) {
                    settle("dropped", "superseded", null);
                } else if (latest == null && base != null && "COMMITTED".equals(app.status)
                        && app.maxRollbackIndex() < rollbackIndex && withdrawInterruptedAuthor(id)) {
                    settle("rejected", "interrupted", "HOTPATCH_NOT_PUBLISHED");
                }
                // Legacy unkeyed refusals or an inbox consumed just before the app wrote its receipt
                // cannot establish rejection. Leave the intent pending until evidence arrives.
            }
            if (pendingBuildId == null) {
                if (last != null) last.put("reconciled", true);
                dirty = true;
            }
        }
        if (base != null) {
            boolean unchanged = before != null && before.buildId.equals(base.buildId) && before.rollbackIndex == base.rollbackIndex
                    && java.util.Objects.equals(before.overlaySha, base.overlaySha);
            if (unchanged || matches(committed, base)) {
                effectiveBase = base;
            } else if (base.overlaySha == null || matches(previous, base)) {
                OverlaySet recovered = base.overlaySha == null ? new OverlaySet(kit.baseBuildId) : previous;
                previous = committed;
                committed = recovered;
                effectiveBase = base;
                dirty = true;
            }
        }
        if (dirty) save();
    }

    // ---------------------------------------------------------------------------------------------- trust

    private JSONObject trustDocument() throws HotPatchRejected {
        File file = config.trustFile;
        if (Files.isSymbolicLink(file.toPath())) throw new HotPatchRejected("HOTPATCH_TRUST_INVALID", "trust file is a symbolic link");
        if (Files.notExists(file.toPath())) return null;
        if (!file.isFile()) throw new HotPatchRejected("HOTPATCH_TRUST_INVALID", "expected regular trust file");
        try {
            return new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        } catch (IOException unreadable) {
            throw new HotPatchRejected("HOTPATCH_TRUST_UNAVAILABLE", "cannot read trust file");
        } catch (org.json.JSONException malformed) {
            throw new HotPatchRejected("HOTPATCH_TRUST_MALFORMED", "invalid trust document");
        }
    }

    private void requireTrust() throws HotPatchRejected {
        if (delegated()) return;
        JSONObject doc = trustDocument();
        if (doc == null || !signer.trustedBy(doc))
            throw new HotPatchRejected("HOTPATCH_TRUST_MISSING", "device key missing from the configured trust file");
    }

    /** Adds this device key to the system trust file, keeping every key already there. True when it changed. */
    private boolean mergeTrust() throws Exception {
        File file = config.trustFile;
        JSONObject doc = trustDocument();
        if (doc == null) doc = new JSONObject().put("schema", HotPatchSigner.TRUST_SCHEMA).put("keys", new JSONArray());
        else if (signer.trustedBy(doc)) return false;
        JSONArray keys = doc.getJSONArray("keys");
        keys.put(new JSONObject(signer.trustEntry()));
        StringBuilder text = new StringBuilder("{\n  \"schema\": ").append(HotPatchSigner.PyJson.quote(HotPatchSigner.TRUST_SCHEMA)).append(",\n  \"keys\": [");
        for (int n = 0; n < keys.length(); n++) {
            JSONObject entry = keys.getJSONObject(n);
            text.append(n == 0 ? "\n    {" : ",\n    {");
            List<String> names = new ArrayList<>();
            names.add("keyId");
            names.add("spki");
            for (String name : sortedKeys(entry)) if (!names.contains(name)) names.add(name);
            boolean first = true;
            for (String name : names) {
                if (!entry.has(name)) continue;
                text.append(first ? "" : ", ").append(JSONObject.quote(name)).append(": ").append(jsonValue(entry.get(name)));
                first = false;
            }
            text.append('}');
        }
        text.append("\n  ]");
        for (String name : sortedKeys(doc)) {
            if (name.equals("schema") || name.equals("keys")) continue;
            text.append(",\n  ").append(JSONObject.quote(name)).append(": ").append(jsonValue(doc.get(name)));
        }
        text.append("\n}\n");
        File dir = file.getParentFile();
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
            HotInboxDelivery.Owner owner = config.fs.owner(file.isFile() ? file : dir);
            File temp = new File(dir, "." + file.getName() + ".tmp-" + System.nanoTime());
            try {
                config.fs.create(temp, text.toString().getBytes(StandardCharsets.UTF_8), owner, 0644);
                config.fs.rename(temp, file);
            } finally {
                Files.deleteIfExists(temp.toPath());
            }
        } catch (HotPatchRejected rejected) {
            throw rejected;
        } catch (Exception failed) {
            throw new HotPatchRejected("HOTPATCH_TRUST_WRITE_FAILED", file + ": " + failed.getMessage());
        }
        return true;
    }

    /** Keys in sorted order (Android's org.json has keys() only). */
    private static List<String> sortedKeys(JSONObject json) {
        List<String> keys = new ArrayList<>();
        for (java.util.Iterator<String> it = json.keys(); it.hasNext(); ) keys.add(it.next());
        java.util.Collections.sort(keys);
        return keys;
    }

    /** A JSON value as text, the same on Android's org.json and the desktop one. */
    private static String jsonValue(Object value) {
        if (value instanceof String) return JSONObject.quote((String) value);
        if (value == null || value == JSONObject.NULL) return "null";
        return value.toString();
    }

    // ---------------------------------------------------------------------------------------------- state

    private void requireNotDisabled() throws HotPatchRejected {
        if (delivery.disabled()) throw new HotPatchRejected("HOTPATCH_DISABLED", "host recovery switch is active");
    }

    private HotPatchSigner requireSigner() throws Exception {
        requireNotDisabled();
        if (signer == null) signer = HotPatchSigner.loadOrCreate(keysDir(), false);
        if (signer == null) throw new HotPatchRejected("HOTPATCH_NOT_ENABLED", "run hotpatch/enable once (creates the device key and trusts it)");
        requireTrust();
        if (!delivery.autoCutConfigured())
            throw new HotPatchRejected("HOTPATCH_AUTO_CUT_MISSING", "host has not opted in");
        return signer;
    }

    private EvolveKit requireKit() throws HotPatchRejected {
        if (kit == null) throw new HotPatchRejected("HOTPATCH_NO_KIT", "install an evolve kit first (hotpatch/kit/install)");
        return kit;
    }

    private HotInboxDelivery.BaseSlot requireBase(EvolveKit k) throws HotPatchRejected {
        HotInboxDelivery.BaseSlot base = delivery.findBase(k.vendor.sha256, k.app.sha256);
        if (base == null) {
            throw new HotPatchRejected("HOTPATCH_BASE_MISSING", "no TakuAgent slot holds the kit's base " + k.baseBuildId + " any more; install the kit of the build the app runs");
        }
        return base;
    }

    private OverlaySet currentSet() {
        if (pendingSet != null) return pendingSet;
        if (committed != null) return committed;
        return new OverlaySet(kit.baseBuildId);
    }

    private void load() throws Exception {
        if (loaded) return;
        File file = new File(workDir(), "state.json");
        if (file.isFile()) {
            JSONObject json = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            if (!STATE_SCHEMA.equals(json.optString("schema"))) throw new HotPatchRejected("HOTPATCH_STATE_INVALID", file.getPath());
            rollbackIndex = json.optLong("rollbackIndex", 0);
            String kitId = json.optString("kit", "");
            if (!kitId.isEmpty()) {
                File dir = new File(kitsDir(), kitId);
                try { kit = EvolveKit.open(dir); } catch (HotPatchRejected gone) { System.err.println("hotpatch: kit " + kitId + " unusable: " + gone.getMessage()); }
            }
            if (json.optJSONObject("committed") != null) committed = OverlaySet.fromJson(json.getJSONObject("committed"));
            if (json.optJSONObject("previous") != null) previous = OverlaySet.fromJson(json.getJSONObject("previous"));
            JSONArray saved = json.optJSONArray("receipts");
            for (int i = 0; saved != null && i < saved.length(); i++) {
                JSONObject entry = saved.getJSONObject(i);
                receipts.put(entry.getString("buildId"), entry);
            }
            JSONObject pending = json.optJSONObject("pending");
            if (pending != null) {
                pendingBuildId = pending.getString("buildId");
                pendingSet = OverlaySet.fromJson(pending.getJSONObject("overlay"));
                if (pending.opt("authorStagingV1") instanceof String) interruptedAuthor = pending.getString("authorStagingV1");
            }
            last = json.optJSONObject("last");
            if (last != null && last.has("buildId") && !receipts.containsKey(last.getString("buildId"))) track(last);
        }
        quarantine = Quarantine.load(new File(workDir(), Quarantine.FILE));
        signer = HotPatchSigner.loadOrCreate(keysDir(), false);
        loaded = true;
    }

    private void save() throws Exception { save(interruptedAuthor); }

    private void save(String staging) throws Exception {
        File dir = workDir();
        HotPatchSigner.ensureDirectory(dir.toPath());
        JSONObject json = new JSONObject().put("schema", STATE_SCHEMA).put("rollbackIndex", rollbackIndex)
                .put("kit", kit == null ? "" : kit.baseBuildId)
                .put("committed", committed == null ? JSONObject.NULL : committed.toJson())
                .put("previous", previous == null ? JSONObject.NULL : previous.toJson())
                .put("receipts", new JSONArray(receipts.values()))
                .put("pending", pendingBuildId == null ? JSONObject.NULL : new JSONObject().put("buildId", pendingBuildId)
                        .put("overlay", pendingSet.toJson()).put("authorStagingV1", staging))
                .put("last", last == null ? JSONObject.NULL : last);
        HotPatchSigner.writeAtomic(new File(dir, "state.json"), json.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void saveQuarantine() {
        try {
            File dir = workDir();
            HotPatchSigner.ensureDirectory(dir.toPath());
            HotPatchSigner.writeAtomic(new File(dir, Quarantine.FILE), quarantine.toJson().toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            System.err.println("hotpatch: quarantine not saved: " + e);
        }
    }

    private void journal(JSONObject entry) {
        try {
            File dir = workDir();
            File file = new File(dir, "journal.ndjson");
            if (file.length() > MAX_JOURNAL_BYTES) Files.move(file.toPath(), new File(dir, "journal.1.ndjson").toPath(), StandardCopyOption.REPLACE_EXISTING);
            try (FileOutputStream out = new FileOutputStream(file, true)) {
                out.write((entry.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            System.err.println("hotpatch: journal not written: " + e);
        }
    }

    private JSONObject publish() throws Exception {
        OverlaySet current = kit == null ? null : currentSet();
        // Creating the signing key is only the first step of enable(). Trust installation or
        // auto-cut setup may have failed, or an owner might have subsequently opted out.
        String problem = null;
        if (signer == null) problem = "HOTPATCH_NOT_ENABLED";
        else try { requireTrust(); } catch (HotPatchRejected e) { problem = e.code; }
        boolean trusted = problem == null;
        boolean disabled = delivery.disabled();
        boolean autoCut = !disabled && delivery.autoCutConfigured();
        if (disabled) problem = "HOTPATCH_DISABLED";
        else if (trusted && !autoCut) problem = "HOTPATCH_AUTO_CUT_MISSING";
        JSONObject status = new JSONObject()
                .put("enabled", trusted && autoCut)
                .put("signerPresent", signer != null)
                .put("trustInstalled", trusted)
                .put("trustSource", delegated() ? "signed-host" : "system")
                .put("autoCut", autoCut)
                .put("activationProblem", problem == null ? JSONObject.NULL : problem)
                .put("key", signer == null ? JSONObject.NULL : new JSONObject().put("keyId", signer.keyId()))
                .put("kit", kit == null ? JSONObject.NULL : new JSONObject().put("baseBuildId", kit.baseBuildId).put("modules", kit.modules))
                .put("overlay", current == null ? JSONObject.NULL : new JSONObject().put("keys", new JSONArray(current.keys()))
                        .put("bytes", current.isEmpty() ? 0 : current.render().length).put("pending", pendingBuildId != null))
                .put("rollbackIndex", rollbackIndex)
                .put("quarantined", quarantine == null ? 0 : quarantine.size())
                .put("effective", effectiveStatus())
                .put("pendingBuildId", pendingBuildId)
                .put("last", last == null ? JSONObject.NULL : last);
        snapshot = status;
        return new JSONObject(status.toString());
    }

    // ---------------------------------------------------------------------------------------------- quarantine

    /**
     * Overlay contents the app's watchdog rolled back, by SHA-256 and kit base ({@code haipro.hotpatch-quarantine/1}):
     * {@code banned} is the poison list; {@code shipped} maps the last {@link #MAX_SHIPPED} build ids this broker
     * signed to their overlay digest, so a build id found later in the app's {@code quarantine.list} (a pending build
     * that crashed after the apply returned, or one rolled back after a broker restart) still names its bytes.
     */
    static final class Quarantine {
        static final String FILE = "quarantine.json";
        static final String SCHEMA = "haipro.hotpatch-quarantine/1";
        static final int MAX_SHIPPED = 64;
        static final int MAX_BANNED = 512;
        /** key "<baseBuildId>:<sha256>" → {sha256, baseBuildId, buildId, atMs}; oldest first. */
        private final java.util.LinkedHashMap<String, JSONObject> banned = new java.util.LinkedHashMap<>();
        /** buildId → {sha256, baseBuildId}; oldest first. */
        private final java.util.LinkedHashMap<String, JSONObject> shipped = new java.util.LinkedHashMap<>();

        static Quarantine load(File file) {
            Quarantine q = new Quarantine();
            if (!file.isFile()) return q;
            try {
                JSONObject json = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
                if (!SCHEMA.equals(json.optString("schema"))) throw new IOException("schema " + json.optString("schema"));
                JSONArray b = json.optJSONArray("banned");
                if (b != null) for (int n = 0; n < b.length(); n++) {
                    JSONObject e = b.getJSONObject(n);
                    q.banned.put(key(e.getString("baseBuildId"), e.getString("sha256")), e);
                }
                JSONArray s = json.optJSONArray("shipped");
                if (s != null) for (int n = 0; n < s.length(); n++) {
                    JSONObject e = s.getJSONObject(n);
                    q.shipped.put(e.getString("buildId"), e);
                }
            } catch (Exception unreadable) {
                // A damaged list must not stop hot patching; the app's own quarantine.list still blocks the exact builds.
                System.err.println("hotpatch: " + file + " unreadable (" + unreadable + "); starting an empty quarantine");
            }
            return q;
        }

        private static String key(String baseBuildId, String sha256) { return baseBuildId + ":" + sha256; }

        int size() { return banned.size(); }

        JSONObject find(String baseBuildId, String sha256) { return banned.get(key(baseBuildId, sha256)); }

        void shipped(String buildId, String baseBuildId, String sha256) throws Exception {
            shipped.remove(buildId);
            shipped.put(buildId, new JSONObject().put("buildId", buildId).put("baseBuildId", baseBuildId).put("sha256", sha256));
            trim(shipped, MAX_SHIPPED);
        }

        /** Bans the overlay of [buildId] if this broker shipped it; true when the list changed. */
        boolean ban(String buildId) throws Exception {
            JSONObject s = shipped.get(buildId);
            if (s == null) return false;
            String key = key(s.getString("baseBuildId"), s.getString("sha256"));
            if (banned.containsKey(key)) return false;
            banned.put(key, new JSONObject().put("sha256", s.getString("sha256")).put("baseBuildId", s.getString("baseBuildId"))
                    .put("buildId", buildId).put("atMs", System.currentTimeMillis()));
            trim(banned, MAX_BANNED);
            return true;
        }

        private static void trim(java.util.LinkedHashMap<String, JSONObject> map, int max) {
            java.util.Iterator<String> it = map.keySet().iterator();
            while (map.size() > max && it.hasNext()) { it.next(); it.remove(); }
        }

        JSONObject toJson() throws Exception {
            return new JSONObject().put("schema", SCHEMA).put("banned", new JSONArray(banned.values())).put("shipped", new JSONArray(shipped.values()));
        }
    }
}
