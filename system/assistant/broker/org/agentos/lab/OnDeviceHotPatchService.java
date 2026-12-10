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
 * app's watchdog rolls back anything that does not reach its first frame within 3 s.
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
    private OverlaySet pendingSet;
    private String pendingBuildId;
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

    JSONObject status() throws Exception {
        if (!lock.tryLock(50, TimeUnit.MILLISECONDS)) return new JSONObject(snapshot.toString()).put("busy", true);
        try {
            load();
            reconcile();
            return publish();
        } finally {
            lock.unlock();
        }
    }

    JSONObject enable() throws Exception {
        lock.lock();
        try {
            load();
            signer = HotPatchSigner.loadOrCreate(keysDir(), true);
            boolean changed = mergeTrust();
            boolean autoCutCreated = delivery.ensureAutoCut();
            publish();
            return new JSONObject().put("keyId", signer.keyId()).put("trustInstalled", true).put("trustFile", config.trustFile.getPath())
                    .put("autoCut", true).put("autoCutCreated", autoCutCreated).put("appRestartNeeded", changed);
        } finally {
            lock.unlock();
        }
    }

    JSONObject installKit(String path) throws Exception {
        if (path == null || path.isEmpty()) throw new HotPatchRejected("HOTPATCH_ARG_INVALID", "path is required");
        lock.lock();
        try {
            load();
            EvolveKit installed = EvolveKit.install(new File(path), kitsDir(), staged -> {
                if (delivery.findBase(staged.vendor.sha256, staged.app.sha256) == null) {
                    throw new HotPatchRejected("HOTPATCH_KIT_BASE_MISMATCH", "no TakuAgent slot holds base " + staged.baseBuildId
                            + " (vendor " + staged.vendor.sha256.substring(0, 12) + ", app " + staged.app.sha256.substring(0, 12) + "); ship that base first");
                }
            });
            kit = installed;
            if (committed != null && !committed.baseBuildId.equals(kit.baseBuildId)) committed = null;
            if (pendingSet != null && !pendingSet.baseBuildId.equals(kit.baseBuildId)) { pendingSet = null; pendingBuildId = null; }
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
        long t0 = System.nanoTime();
        if ((modules == null || modules.length() == 0) && (remove == null || remove.length() == 0)) {
            throw new HotPatchRejected("HOTPATCH_ARG_INVALID", "modules or remove is required");
        }
        lock.lock();
        try {
            load();
            HotPatchSigner s = requireSigner();
            EvolveKit k = requireKit();
            reconcile();
            HotInboxDelivery.BaseSlot base = requireBase(k);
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
            return ship(s, k, base, candidate, overlay, linkMicros, note, waitMs, actor, t0, candidate.isEmpty() ? "apply-to-base" : "apply");
        } finally {
            lock.unlock();
        }
    }

    JSONObject reset(long waitMs, String actor) throws Exception {
        long t0 = System.nanoTime();
        lock.lock();
        try {
            load();
            HotPatchSigner s = requireSigner();
            EvolveKit k = requireKit();
            reconcile();
            HotInboxDelivery.BaseSlot base = requireBase(k);
            return ship(s, k, base, new OverlaySet(k.baseBuildId), null, 0, "reset", waitMs, actor, t0, "reset");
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
                            long linkMicros, String note, long waitMs, String actor, long t0, String kind) throws Exception {
        long wait = waitMs < 0 ? DEFAULT_WAIT_MS : Math.min(waitMs, MAX_WAIT_MS);
        HotInboxDelivery.AppState app = delivery.appState();
        long ri = Math.max(rollbackIndex, app == null ? 0 : app.maxRollbackIndex()) + 1;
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
        HotInboxDelivery.Result result;
        try {
            result = delivery.deliver(overlay, overlay == null ? base.appLayer : null, manifest, wait);
        } catch (Exception failed) {
            save();
            throw failed;
        }
        switch (result.outcome) {
            case "committed":
                committed = candidate;
                pendingSet = null;
                pendingBuildId = null;
                break;
            case "pending":
                pendingSet = candidate;
                pendingBuildId = buildId;
                break;
            default: // rolled_back, rejected: the candidate never becomes anyone's base
                pendingSet = null;
                pendingBuildId = null;
                // Only the watchdog's verdict is poison; a staging refusal (signature, floor, same build) is not about the bytes.
                if ("rolled_back".equals(result.outcome) && quarantine.ban(buildId)) saveQuarantine();
        }
        JSONObject out = new JSONObject().put("buildId", buildId).put("baseBuildId", base.lineage).put("rollbackIndex", ri)
                .put("overlayBytes", overlay == null ? 0 : overlay.length).put("modules", new JSONArray(candidate.keys()))
                .put("linkMicros", linkMicros).put("signMicros", signMicros).put("deliverMs", result.deliverMicros / 1000.0)
                .put("outcome", result.outcome).put("phase", result.phase);
        if (result.committedAtNanos > 0) out.put("commitMs", (result.committedAtNanos - t0) / 1_000_000.0);
        if (result.code != null) out.put("code", result.code);
        if (overlay != null && overlay.length > COMPACT_SUGGESTED_BYTES) out.put("compactSuggested", true);
        last = new JSONObject(out.toString()).put("kind", kind).put("atMs", System.currentTimeMillis())
                .put("note", note == null ? "" : note).put("actor", actor == null ? JSONObject.NULL : actor);
        save();
        journal(last);
        publish();
        return out;
    }

    /** A pending build the app has since committed, rolled back or dropped. */
    private void reconcile() throws Exception {
        HotInboxDelivery.AppState app = delivery.appState();
        if (app == null) return;
        // Any build of ours the watchdog has rolled back since (pending or not): its overlay bytes are poison from now on.
        boolean banned = false;
        for (String id : app.quarantined) banned |= quarantine.ban(id);
        if (banned) saveQuarantine();
        if (pendingBuildId == null) return;
        JSONObject active = app.activeRecord();
        boolean waiting = delivery.inboxWaiting();
        String outcome = null;
        if (app.quarantined.contains(pendingBuildId)) outcome = "rolled_back";
        else if (active != null && pendingBuildId.equals(active.optString("buildId")) && "COMMITTED".equals(app.status)) outcome = "committed";
        else if (!waiting && !app.holds(pendingBuildId) && !"TRIAL".equals(app.status)) outcome = "dropped";
        if (outcome == null) return;
        if (outcome.equals("committed")) committed = pendingSet;
        if (last != null && pendingBuildId.equals(last.optString("buildId"))) last.put("outcome", outcome).put("reconciled", true);
        pendingSet = null;
        pendingBuildId = null;
        try { save(); } catch (Exception e) { System.err.println("hotpatch: state not saved: " + e); }
    }

    // ---------------------------------------------------------------------------------------------- trust

    /** Adds this device key to the system trust file, keeping every key already there. True when it changed. */
    private boolean mergeTrust() throws Exception {
        File file = config.trustFile;
        if (Files.isSymbolicLink(file.toPath())) throw new HotPatchRejected("HOTPATCH_TRUST_INVALID", file + " is a symbolic link");
        JSONObject doc;
        if (file.isFile()) {
            try {
                doc = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            } catch (Exception malformed) {
                throw new HotPatchRejected("HOTPATCH_TRUST_MALFORMED", file + " is not JSON; left untouched");
            }
            if (!HotPatchSigner.TRUST_SCHEMA.equals(doc.optString("schema")) || doc.optJSONArray("keys") == null) {
                throw new HotPatchRejected("HOTPATCH_TRUST_MALFORMED", file + " is not a " + HotPatchSigner.TRUST_SCHEMA + " document; left untouched");
            }
        } else {
            doc = new JSONObject().put("schema", HotPatchSigner.TRUST_SCHEMA).put("keys", new JSONArray());
        }
        if (HotPatchSigner.keyIds(doc).contains(signer.keyId())) return false;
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

    private HotPatchSigner requireSigner() throws Exception {
        if (signer == null) signer = HotPatchSigner.loadOrCreate(keysDir(), false);
        if (signer == null) throw new HotPatchRejected("HOTPATCH_NOT_ENABLED", "run hotpatch/enable once (creates the device key and trusts it)");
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
            JSONObject pending = json.optJSONObject("pending");
            if (pending != null) {
                pendingBuildId = pending.getString("buildId");
                pendingSet = OverlaySet.fromJson(pending.getJSONObject("overlay"));
            }
            last = json.optJSONObject("last");
        }
        quarantine = Quarantine.load(new File(workDir(), Quarantine.FILE));
        signer = HotPatchSigner.loadOrCreate(keysDir(), false);
        loaded = true;
    }

    private void save() throws Exception {
        File dir = workDir();
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
        JSONObject json = new JSONObject().put("schema", STATE_SCHEMA).put("rollbackIndex", rollbackIndex)
                .put("kit", kit == null ? "" : kit.baseBuildId)
                .put("committed", committed == null ? JSONObject.NULL : committed.toJson())
                .put("pending", pendingBuildId == null ? JSONObject.NULL : new JSONObject().put("buildId", pendingBuildId).put("overlay", pendingSet.toJson()))
                .put("last", last == null ? JSONObject.NULL : last);
        HotPatchSigner.writeAtomic(new File(dir, "state.json"), json.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void saveQuarantine() {
        try {
            File dir = workDir();
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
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
        JSONObject status = new JSONObject()
                .put("enabled", signer != null)
                .put("key", signer == null ? JSONObject.NULL : new JSONObject().put("keyId", signer.keyId()))
                .put("kit", kit == null ? JSONObject.NULL : new JSONObject().put("baseBuildId", kit.baseBuildId).put("modules", kit.modules))
                .put("overlay", current == null ? JSONObject.NULL : new JSONObject().put("keys", new JSONArray(current.keys()))
                        .put("bytes", current.isEmpty() ? 0 : current.render().length).put("pending", pendingBuildId != null))
                .put("rollbackIndex", rollbackIndex)
                .put("quarantined", quarantine == null ? 0 : quarantine.size())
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
