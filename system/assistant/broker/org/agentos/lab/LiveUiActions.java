// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.locks.ReentrantLock;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The {@code liveui/*} family of the {@code haipro} op: the phone changes its own live desktop and system apps
 * ({@code src/livehome}, {@code src/liveapps}, {@code src/liveshell}) from TypeScript source and hot-cuts them in,
 * with no computer. Loaded by {@link LiveOsFamilies}.
 *
 * <table>
 *   <tr><td>{@code liveui/status}</td><td>— (kit, workspace changes, hot patcher readiness)</td></tr>
 *   <tr><td>{@code liveui/kit/install}</td><td>{@code path} (a liveui-kit.zip on the phone)</td></tr>
 *   <tr><td>{@code liveui/list}</td><td>{@code prefix?}, {@code changed?}</td></tr>
 *   <tr><td>{@code liveui/read}</td><td>{@code path}, {@code baseline?}</td></tr>
 *   <tr><td>{@code liveui/write}</td><td>{@code path}, {@code content} | {@code delete: true}, {@code expectSha256?}</td></tr>
 *   <tr><td>{@code liveui/apply}</td><td>{@code waitMs?}, {@code note?}, {@code dryRun?}, {@code force?}</td></tr>
 *   <tr><td>{@code liveui/revert}</td><td>{@code paths?} (default: every file), {@code waitMs?}</td></tr>
 * </table>
 *
 * <p>Layering: this class owns only the source side. {@code liveui/apply} compiles every workspace file that
 * differs from the kit's baseline with the pinned esbuild ({@link LiveUiCompiler}) and hands the module sources to
 * {@code hotpatch/apply} of the resident {@link OnDeviceHotPatchService} (through {@link LiveOsFamilies}, so there is
 * one hot patcher, one lock and one rollback index): it links them against the base, signs with the device key
 * (created by {@code hotpatch/enable}, 0600, added to {@code hot-bundle-trust.json} beside the keys already there),
 * takes the next rollback index above the app's {@code rollbackFloor} and both slots, delivers to {@code hot_inbox}
 * and waits for the app's verdict. A file put back to its baseline leaves the overlay ({@code remove}); when nothing
 * is left the app goes back to its base build. Paths are confined by {@link LiveUiWorkspace}.
 *
 * <p>Storage, all root 0700 under {@code <evolveRoot>/liveui/}: {@code kits/<baseBuildId>/} (baseline + esbuild),
 * {@code workspace/} (the editable copy), {@code state.json} (kit, and what each file was when last applied),
 * {@code archive/} (a workspace a new kit replaced), {@code tmp/} (compiler scratch).
 */
final class LiveUiActions implements LiveOsFamilies.Family {
    static final String STATE_SCHEMA = "haipro.liveui-state/1";
    static final long DEFAULT_WAIT_MS = 5_000;
    private static final int MAX_ARCHIVES = 3;

    /** The resident hot patcher ({@code hotpatch/*}); tests stand in their own. */
    interface HotPatch {
        JSONObject status(String caller) throws Exception;
        JSONObject moduleGet(String key, String caller) throws Exception;
        JSONObject apply(JSONObject spec, String caller) throws Exception;
    }

    static final class Config {
        File root = new File("/data/haipro/evolve/liveui");
        Set<String> esbuildPins = LiveUiCompiler.defaultPins();
        HotPatch hotPatch = viaFamilies();
    }

    static HotPatch viaFamilies() {
        return new HotPatch() {
            public JSONObject status(String caller) throws Exception { return LiveOsFamilies.dispatch("hotpatch/status", new JSONObject(), caller); }
            public JSONObject moduleGet(String key, String caller) throws Exception {
                return LiveOsFamilies.dispatch("hotpatch/module/get", new JSONObject().put("key", key), caller);
            }
            public JSONObject apply(JSONObject spec, String caller) throws Exception { return LiveOsFamilies.dispatch("hotpatch/apply", spec, caller); }
        };
    }

    private final Config config;
    private final ReentrantLock lock = new ReentrantLock();
    private LiveUiKit kit;
    private String kitError;
    private boolean loaded;
    /** key → {src: sha256 of the file applied, module: sha256 of the module source sent}. */
    private final Map<String, JSONObject> applied = new TreeMap<>();

    LiveUiActions(File haiproDirectory) {
        this(defaultConfig());
    }

    LiveUiActions(Config config) {
        this.config = config;
    }

    static Config defaultConfig() {
        Config config = new Config();
        config.root = new File(HotPatchActions.defaultConfig().evolveRoot, "liveui");
        return config;
    }

    File kitsDir() { return new File(config.root, "kits"); }
    File workspaceDir() { return new File(config.root, "workspace"); }
    File stateFile() { return new File(config.root, "state.json"); }

    @Override
    public JSONObject control(String action, JSONObject spec, String callerConversationId) throws Exception {
        JSONObject args = spec == null ? new JSONObject() : spec;
        String caller = callerConversationId;
        switch (action) {
            case "liveui/status": return status(caller);
            case "liveui/kit/install": return installKit(args.optString("path", ""));
            case "liveui/list": return list(args.optString("prefix", ""), args.optBoolean("changed", false));
            case "liveui/read": return read(args.optString("path", ""), args.optBoolean("baseline", false));
            case "liveui/write": return write(args);
            case "liveui/apply":
                return apply(args.optLong("waitMs", DEFAULT_WAIT_MS), args.optString("note", ""), args.optBoolean("dryRun", false),
                        args.optBoolean("force", false), caller, null);
            case "liveui/revert": return revert(args.optJSONArray("paths"), args.optLong("waitMs", DEFAULT_WAIT_MS), caller);
            default: throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        }
    }

    // ---------------------------------------------------------------------------------------------- actions

    JSONObject status(String caller) throws Exception {
        lock.lock();
        try {
            load();
            JSONObject out = new JSONObject();
            List<String> problems = new ArrayList<>();
            if (kit == null) {
                out.put("kit", JSONObject.NULL);
                problems.add(kitError != null ? kitError : "LIVE_UI_NO_KIT: install a live-UI kit (haipro live liveui deploy --serial …)");
            } else {
                out.put("kit", new JSONObject().put("baseBuildId", kit.baseBuildId).put("files", kit.files.size())
                        .put("esbuild", new JSONObject().put("version", kit.esbuildVersion).put("sha256", kit.esbuildSha256)));
                Changes changes = changes(kit);
                out.put("workspace", new JSONObject().put("modified", new JSONArray(changes.modified)).put("new", new JSONArray(changes.added))
                        .put("clean", changes.modified.isEmpty() && changes.added.isEmpty()));
            }
            JSONObject hp;
            try {
                hp = config.hotPatch.status(caller);
            } catch (Exception unavailable) {
                hp = null;
                problems.add("hotpatch: " + unavailable.getMessage());
            }
            if (hp != null) {
                JSONObject hpKit = hp.optJSONObject("kit");
                String hpBase = hpKit == null ? null : hpKit.optString("baseBuildId", null);
                out.put("hotpatch", new JSONObject().put("enabled", hp.optBoolean("enabled")).put("kitBaseBuildId", hpBase == null ? JSONObject.NULL : hpBase)
                        .put("overlay", new JSONArray(liveKeys(hp))).put("rollbackIndex", hp.optLong("rollbackIndex"))
                        .put("last", hp.has("last") ? hp.get("last") : JSONObject.NULL));
                if (!hp.optBoolean("enabled")) problems.add("HOTPATCH_NOT_ENABLED: run hotpatch/enable once");
                if (hpBase == null) problems.add("HOTPATCH_NO_KIT: install the evolve kit of the running base");
                else if (kit != null && !hpBase.equals(kit.baseBuildId)) problems.add("LIVE_UI_KIT_BASE_MISMATCH: live-UI kit " + kit.baseBuildId + ", evolve kit " + hpBase);
            }
            out.put("ready", problems.isEmpty()).put("problems", new JSONArray(problems)).put("roots", new JSONArray(LiveUiWorkspace.ROOTS));
            return out;
        } finally {
            lock.unlock();
        }
    }

    JSONObject installKit(String path) throws Exception {
        if (path.isEmpty()) throw new HotPatchRejected("LIVE_UI_ARG_INVALID", "path is required");
        lock.lock();
        try {
            load();
            ensureRoot();
            long t0 = System.nanoTime();
            LiveUiKit installed = LiveUiKit.install(new File(path), kitsDir(), config.esbuildPins);
            String previous = kit == null ? null : kit.baseBuildId;
            kit = installed;
            kitError = null;
            JSONObject out = new JSONObject().put("baseBuildId", installed.baseBuildId).put("files", installed.files.size())
                    .put("esbuild", installed.esbuildVersion).put("installMs", (System.nanoTime() - t0) / 1_000_000.0);
            String archived = null;
            boolean reset = false;
            if (!installed.baseBuildId.equals(previous) || !Files.isDirectory(workspaceDir().toPath(), LinkOption.NOFOLLOW_LINKS)) {
                archived = archiveIfChanged(previous);
                LiveUiWorkspace.replaceTree(workspaceDir(), installed.baselineFiles());
                applied.clear();
                reset = true;
            }
            for (File other : listOrEmpty(kitsDir())) {
                if (!other.getName().equals(installed.baseBuildId)) EvolveKit.deleteTree(other);
            }
            save();
            return out.put("workspaceReset", reset).put("archived", archived == null ? JSONObject.NULL : archived);
        } finally {
            lock.unlock();
        }
    }

    JSONObject list(String prefix, boolean changedOnly) throws Exception {
        String dir = LiveUiWorkspace.checkPrefix(prefix);
        lock.lock();
        try {
            load();
            LiveUiKit k = requireKit();
            Map<String, byte[]> files = workspace().snapshot();
            JSONArray out = new JSONArray();
            for (Map.Entry<String, byte[]> e : files.entrySet()) {
                if (!e.getKey().startsWith(dir)) continue;
                String state = stateOf(k, e.getKey(), e.getValue());
                if (changedOnly && state.equals("same")) continue;
                out.put(new JSONObject().put("path", e.getKey()).put("size", e.getValue().length).put("state", state));
            }
            return new JSONObject().put("files", out).put("baseBuildId", k.baseBuildId);
        } finally {
            lock.unlock();
        }
    }

    JSONObject read(String path, boolean baseline) throws Exception {
        String key = LiveUiWorkspace.checkPath(path);
        lock.lock();
        try {
            load();
            LiveUiKit k = requireKit();
            byte[] data = baseline ? (k.files.containsKey(key) ? k.baseline().read(key) : null) : workspace().read(key);
            if (data == null) throw new HotPatchRejected("LIVE_UI_FILE_MISSING", key + (baseline ? " is not in the baseline" : " is not in the workspace"));
            return new JSONObject().put("path", key).put("content", utf8(key, data)).put("sha256", HotPatchSigner.sha256Hex(data))
                    .put("size", data.length).put("state", baseline ? "baseline" : stateOf(k, key, data));
        } finally {
            lock.unlock();
        }
    }

    JSONObject write(JSONObject args) throws Exception {
        String key = LiveUiWorkspace.checkPath(args.optString("path", ""));
        boolean delete = args.optBoolean("delete", false);
        Object content = args.opt("content");
        if (!delete && !(content instanceof String)) throw new HotPatchRejected("LIVE_UI_ARG_INVALID", "content (the whole file as text) is required");
        lock.lock();
        try {
            load();
            LiveUiKit k = requireKit();
            LiveUiWorkspace ws = workspace();
            String expect = args.optString("expectSha256", "");
            if (!expect.isEmpty()) {
                byte[] now = ws.read(key);
                String actual = now == null ? "absent" : HotPatchSigner.sha256Hex(now);
                if (!expect.equals(actual)) throw new HotPatchRejected("LIVE_UI_WRITE_CONFLICT", key + " is now " + actual + ", not " + expect + "; read it again");
            }
            if (delete) {
                if (k.files.containsKey(key)) {
                    throw new HotPatchRejected("LIVE_UI_BASELINE_FILE", key + " is part of the base; put it back with liveui/revert instead of deleting it");
                }
                boolean existed = ws.delete(key);
                return new JSONObject().put("path", key).put("deleted", existed).put("applied", false);
            }
            byte[] data = ((String) content).getBytes(StandardCharsets.UTF_8);
            ws.write(key, data);
            return new JSONObject().put("path", key).put("sha256", HotPatchSigner.sha256Hex(data)).put("size", data.length)
                    .put("state", stateOf(k, key, data)).put("applied", false);
        } finally {
            lock.unlock();
        }
    }

    JSONObject revert(JSONArray paths, long waitMs, String caller) throws Exception {
        List<String> keys = new ArrayList<>();
        if (paths != null) for (int n = 0; n < paths.length(); n++) keys.add(LiveUiWorkspace.checkPath(paths.getString(n)));
        lock.lock();
        try {
            load();
            LiveUiKit k = requireKit();
            List<String> reverted = new ArrayList<>();
            if (paths == null) {
                Changes changes = changes(k);
                reverted.addAll(changes.modified);
                reverted.addAll(changes.added);
                LiveUiWorkspace.replaceTree(workspaceDir(), k.baselineFiles());
            } else {
                LiveUiWorkspace ws = workspace();
                LiveUiWorkspace base = k.baseline();
                for (String key : keys) {
                    byte[] original = k.files.containsKey(key) ? base.read(key) : null;
                    if (original != null) ws.write(key, original); else ws.delete(key);
                    reverted.add(key);
                }
            }
            return apply(waitMs, "revert", false, false, caller, reverted);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Compiles what changed and ships it. {@code reverted} is set when called by {@link #revert} (reported back).
     * A refused or rolled-back build changes nothing here: the workspace keeps the edit so it can be fixed.
     */
    JSONObject apply(long waitMs, String note, boolean dryRun, boolean force, String caller, List<String> reverted) throws Exception {
        long t0 = System.nanoTime();
        lock.lock();
        try {
            load();
            LiveUiKit k = requireKit();
            JSONObject hp = config.hotPatch.status(caller);
            // A busy hot patcher answers with its last snapshot, which may predate this broker's first status.
            if (hp.optBoolean("busy")) throw new HotPatchRejected("LIVE_UI_BUSY", "the hot patcher is shipping another build; retry in a few seconds");
            if (!hp.optBoolean("enabled")) throw new HotPatchRejected("HOTPATCH_NOT_ENABLED", "run hotpatch/enable once (device key + trust)");
            JSONObject hpKit = hp.optJSONObject("kit");
            String hpBase = hpKit == null ? null : hpKit.optString("baseBuildId", null);
            if (hpBase == null) throw new HotPatchRejected("HOTPATCH_NO_KIT", "install the evolve kit of base " + k.baseBuildId + " (haipro live liveui deploy)");
            if (!hpBase.equals(k.baseBuildId)) {
                throw new HotPatchRejected("LIVE_UI_KIT_BASE_MISMATCH", "live-UI kit is for " + k.baseBuildId + " but the evolve kit is for " + hpBase + "; deploy both for the running base");
            }
            Set<String> inOverlay = new TreeSet<>(liveKeys(hp));
            LiveUiWorkspace ws = workspace();
            Map<String, byte[]> files = ws.snapshot();
            Map<String, String> changed = new TreeMap<>(); // key → sha256 of the file
            for (Map.Entry<String, byte[]> e : files.entrySet()) {
                String sha = HotPatchSigner.sha256Hex(e.getValue());
                if (!sha.equals(k.files.get(e.getKey()))) changed.put(e.getKey(), sha);
            }
            List<String> remove = new ArrayList<>();
            for (String key : inOverlay) if (!changed.containsKey(key)) remove.add(key);
            List<String> send = new ArrayList<>();
            for (Map.Entry<String, String> e : changed.entrySet()) {
                String key = e.getKey();
                if (force || dryRun || !inOverlay.contains(key) || !upToDate(key, e.getValue(), caller)) send.add(key);
            }
            Set<String> tableKeys = linkTableKeys(k);
            LiveUiCompiler.Exists exists = key -> LiveUiWorkspace.underRoots(key) ? files.containsKey(key) : tableKeys.contains(key);
            JSONObject out = new JSONObject().put("baseBuildId", k.baseBuildId).put("changed", new JSONArray(changed.keySet()));
            if (reverted != null) out.put("reverted", new JSONArray(reverted));
            if (send.isEmpty() && remove.isEmpty()) {
                return out.put("outcome", "noop").put("modules", new JSONArray()).put("removed", new JSONArray())
                        .put("totalMs", ms(System.nanoTime() - t0));
            }
            LiveUiCompiler.Result compiled = LiveUiCompiler.compile(k.esbuild(), ws.dir, send, k.resolve, exists, new File(config.root, "tmp"));
            out.put("compileMs", compiled.totalMicros / 1000.0).put("esbuildMs", compiled.esbuildMicros / 1000.0);
            if (!compiled.ok()) {
                return out.put("outcome", "compile_failed").put("errors", compiled.problemsJson()).put("modules", new JSONArray(send))
                        .put("totalMs", ms(System.nanoTime() - t0))
                        .put("hint", "nothing was shipped; the app still runs what it ran. Fix the file(s) and apply again, or liveui/revert.");
            }
            if (dryRun) {
                return out.put("outcome", "checked").put("modules", new JSONArray(send)).put("removed", new JSONArray(remove))
                        .put("totalMs", ms(System.nanoTime() - t0));
            }
            JSONArray modules = new JSONArray();
            for (Map.Entry<String, String> m : compiled.modules.entrySet()) modules.put(new JSONObject().put("key", m.getKey()).put("source", m.getValue()));
            JSONObject request = new JSONObject().put("waitMs", waitMs).put("note", note == null || note.isEmpty() ? "liveui" : "liveui: " + note);
            if (modules.length() > 0) request.put("modules", modules);
            if (!remove.isEmpty()) request.put("remove", new JSONArray(remove));
            JSONObject shipped = config.hotPatch.apply(request, caller);
            String outcome = shipped.optString("outcome");
            if (outcome.equals("committed") || outcome.equals("pending")) {
                for (String key : remove) applied.remove(key);
                for (Map.Entry<String, String> m : compiled.modules.entrySet()) {
                    applied.put(m.getKey(), new JSONObject().put("src", changed.get(m.getKey())).put("module", HotPatchSigner.sha256Hex(m.getValue().getBytes(StandardCharsets.UTF_8))));
                }
                save();
            }
            for (Iterator<String> it = shipped.keys(); it.hasNext(); ) {
                String name = it.next();
                if (!out.has(name) && !name.equals("modules")) out.put(name, shipped.get(name));
            }
            out.put("modules", new JSONArray(send)).put("removed", new JSONArray(remove)).put("overlayModules", shipped.optJSONArray("modules"));
            if (shipped.has("commitMs")) {
                // The app commits a build on its first frame: delivery → COMMITTED is the cut plus that frame.
                double before = shipped.optLong("linkMicros") / 1000.0 + shipped.optLong("signMicros") / 1000.0 + shipped.optDouble("deliverMs", 0);
                out.put("firstFrameMs", Math.max(0, Math.round((shipped.getDouble("commitMs") - before) * 10) / 10.0));
            }
            out.put("rolledBack", outcome.equals("rolled_back"));
            if (outcome.equals("rolled_back")) {
                out.put("hint", "the app did not reach its first frame with this build and went back to the previous one by itself; "
                        + "the workspace still holds the edit: fix it and apply again, or liveui/revert.");
            } else if (outcome.equals("pending")) {
                out.put("hint", "the app was not running (or the screen is off); it takes the build on its next start. liveui/status shows the outcome later.");
            } else if (outcome.equals("rejected")) {
                out.put("hint", "the app refused to stage the build (" + shipped.optString("code") + "); nothing changed.");
            }
            out.put("totalMs", ms(System.nanoTime() - t0));
            return out;
        } finally {
            lock.unlock();
        }
    }

    // ---------------------------------------------------------------------------------------------- helpers

    private static final class Changes {
        final List<String> modified = new ArrayList<>();
        final List<String> added = new ArrayList<>();
    }

    private Changes changes(LiveUiKit k) throws Exception {
        Changes changes = new Changes();
        for (Map.Entry<String, byte[]> e : workspace().snapshot().entrySet()) {
            String state = stateOf(k, e.getKey(), e.getValue());
            if (state.equals("modified")) changes.modified.add(e.getKey());
            else if (state.equals("new")) changes.added.add(e.getKey());
        }
        return changes;
    }

    private static String stateOf(LiveUiKit k, String key, byte[] data) throws Exception {
        String base = k.files.get(key);
        if (base == null) return "new";
        return base.equals(HotPatchSigner.sha256Hex(data)) ? "same" : "modified";
    }

    /** Was this file applied as it is now, and does the hot patcher still hold exactly that module? */
    private boolean upToDate(String key, String fileSha, String caller) {
        JSONObject a = applied.get(key);
        if (a == null || !fileSha.equals(a.optString("src"))) return false;
        try {
            JSONObject got = config.hotPatch.moduleGet(key, caller);
            return "overlay".equals(got.optString("origin"))
                    && a.optString("module").equals(HotPatchSigner.sha256Hex(got.optString("source").getBytes(StandardCharsets.UTF_8)));
        } catch (Exception unknown) {
            return false;
        }
    }

    /** Overlay modules of the hot patcher under the live-UI roots. */
    private static List<String> liveKeys(JSONObject hotpatchStatus) throws Exception {
        List<String> out = new ArrayList<>();
        JSONObject overlay = hotpatchStatus.optJSONObject("overlay");
        JSONArray keys = overlay == null ? null : overlay.optJSONArray("keys");
        if (keys != null) for (int n = 0; n < keys.length(); n++) if (LiveUiWorkspace.underRoots(keys.getString(n))) out.add(keys.getString(n));
        return out;
    }

    /** The evolve kit's link table for this base (installed by {@code hotpatch/kit/install}). */
    private Set<String> linkTableKeys(LiveUiKit k) throws Exception {
        File evolveKit = new File(new File(config.root.getParentFile(), "kits"), k.baseBuildId);
        return EvolveKit.open(evolveKit).table.ids.keySet();
    }

    private LiveUiWorkspace workspace() throws Exception {
        File dir = workspaceDir();
        if (Files.isSymbolicLink(dir.toPath())) throw new HotPatchRejected("LIVE_UI_SYMLINK", dir + " is a symbolic link; refused");
        if (!dir.isDirectory()) throw new HotPatchRejected("LIVE_UI_NO_KIT", "no workspace; install a live-UI kit");
        return new LiveUiWorkspace(dir);
    }

    private LiveUiKit requireKit() throws HotPatchRejected {
        if (kit == null) throw new HotPatchRejected("LIVE_UI_NO_KIT", kitError != null ? kitError : "install a live-UI kit (haipro live liveui deploy --serial …)");
        return kit;
    }

    /** A workspace with edits for {@code previousBase} is kept under archive/ before a new base replaces it. */
    private String archiveIfChanged(String previousBase) throws Exception {
        File dir = workspaceDir();
        if (!Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(dir.toPath())) return null;
        boolean changed = true;
        if (kit != null && previousBase != null) {
            File previousKit = new File(kitsDir(), previousBase);
            try {
                LiveUiKit old = LiveUiKit.open(previousKit, config.esbuildPins);
                Changes c = changes(old);
                changed = !c.modified.isEmpty() || !c.added.isEmpty();
            } catch (Exception gone) {
                changed = true;
            }
        }
        if (!changed) return null;
        File archive = new File(config.root, "archive");
        if (!archive.isDirectory() && !archive.mkdirs()) throw new IOException("cannot create " + archive);
        LiveUiWorkspace.ownerOnly(archive.toPath(), true);
        String name = (previousBase == null ? "unknown" : previousBase) + "-" + System.currentTimeMillis();
        Files.move(dir.toPath(), new File(archive, name).toPath());
        File[] all = listOrEmpty(archive);
        Arrays.sort(all, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        for (int n = 0; n < all.length - MAX_ARCHIVES; n++) EvolveKit.deleteTree(all[n]);
        return "archive/" + name;
    }

    private static File[] listOrEmpty(File dir) {
        File[] files = dir.listFiles();
        return files == null ? new File[0] : files;
    }

    private void ensureRoot() throws IOException {
        File root = config.root;
        if (Files.isSymbolicLink(root.toPath())) throw new IOException(root + " is a symbolic link");
        if (!root.isDirectory() && !root.mkdirs()) throw new IOException("cannot create " + root);
        LiveUiWorkspace.ownerOnly(root.toPath(), true);
    }

    private static String utf8(String key, byte[] data) throws HotPatchRejected {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(data)).toString();
        } catch (CharacterCodingException binary) {
            throw new HotPatchRejected("LIVE_UI_NOT_TEXT", key + " is not UTF-8 text");
        }
    }

    private static double ms(long nanos) { return Math.round(nanos / 100_000.0) / 10.0; }

    private void load() {
        if (loaded) return;
        loaded = true;
        String kitId = null;
        File file = stateFile();
        if (file.isFile()) {
            try {
                JSONObject json = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
                if (!STATE_SCHEMA.equals(json.optString("schema"))) throw new IOException("schema " + json.optString("schema"));
                kitId = json.optString("kit", "");
                JSONObject a = json.optJSONObject("applied");
                if (a != null) for (Iterator<String> it = a.keys(); it.hasNext(); ) {
                    String key = it.next();
                    applied.put(key, a.getJSONObject(key));
                }
            } catch (Exception unreadable) {
                // Only an optimisation is lost: every changed file is sent again on the next apply.
                System.err.println("liveui: " + file + " unreadable (" + unreadable + "); starting fresh");
                applied.clear();
            }
        }
        if (kitId != null && !kitId.isEmpty()) {
            try {
                kit = LiveUiKit.open(new File(kitsDir(), kitId), config.esbuildPins);
            } catch (Exception unusable) {
                kitError = (unusable instanceof HotPatchRejected ? "" : "LIVE_UI_KIT_INVALID: ") + unusable.getMessage();
                System.err.println("liveui: kit " + kitId + " unusable: " + unusable.getMessage());
            }
        }
    }

    private void save() throws Exception {
        ensureRoot();
        JSONObject a = new JSONObject();
        for (Map.Entry<String, JSONObject> e : applied.entrySet()) a.put(e.getKey(), e.getValue());
        JSONObject json = new JSONObject().put("schema", STATE_SCHEMA).put("kit", kit == null ? "" : kit.baseBuildId).put("applied", a);
        HotPatchSigner.writeAtomic(stateFile(), json.toString().getBytes(StandardCharsets.UTF_8));
        LiveUiWorkspace.ownerOnly(stateFile().toPath(), false);
    }
}
