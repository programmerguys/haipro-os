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
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The {@code liveui/*} family of the {@code haipro} op: the phone changes its own UI from TypeScript source and
 * hot-cuts it in, with no computer. Every hot-reloadable screen is in reach: the whole React Native tree under
 * {@code src/} (the live desktop {@code src/livehome}, the system apps {@code src/liveapps}, the control center
 * {@code src/liveshell}, the -1 page and chat, components, screens, hooks, theme, …; {@link LiveUiWorkspace}). Each
 * version that goes live is kept on the owner's personal branch ({@link LiveUiHistory}): undo, checkout, tag,
 * export. Loaded by {@link LiveOsFamilies}.
 *
 * <table>
 *   <tr><td>{@code liveui/status}</td><td>— (kit, workspace changes, hot patcher readiness)</td></tr>
 *   <tr><td>{@code liveui/kit/install}</td><td>{@code path} (a liveui-kit.zip on the phone)</td></tr>
 *   <tr><td>{@code liveui/list}</td><td>{@code prefix?}, {@code changed?}</td></tr>
 *   <tr><td>{@code liveui/read}</td><td>{@code path}, {@code baseline?}</td></tr>
 *   <tr><td>{@code liveui/write}</td><td>{@code path}, {@code content} | {@code delete: true}, {@code expectSha256?}</td></tr>
 *   <tr><td>{@code liveui/apply}</td><td>{@code summary?} (alias {@code note}), {@code waitMs?}, {@code dryRun?}, {@code force?}</td></tr>
 *   <tr><td>{@code liveui/revert}</td><td>{@code paths?} (default: every file), {@code waitMs?}</td></tr>
 *   <tr><td>{@code liveui/history}</td><td>{@code limit?}</td></tr>
 *   <tr><td>{@code liveui/undo}</td><td>{@code steps?} (1), {@code waitMs?}</td></tr>
 *   <tr><td>{@code liveui/checkout}</td><td>{@code revId} | {@code tag} ({@code "factory"}: the factory UI), {@code rebase?}, {@code waitMs?}</td></tr>
 *   <tr><td>{@code liveui/tag}</td><td>{@code name}, {@code revId?} (default: the current version), {@code delete?}</td></tr>
 *   <tr><td>{@code liveui/export}</td><td>{@code revId?} | {@code tag?} (default: the current version), {@code content?} (true)</td></tr>
 *   <tr><td>{@code liveui/stream/apply}</td><td>{@code blocks: [{id, target?, action?, content?}]}, {@code turn?}, {@code waitMs?}
 *       (streaming Live UI: {@link LiveUiStreamQueue} sends each block of a reply as it closes)</td></tr>
 *   <tr><td>{@code liveui/stream/commit}</td><td>{@code summary?}, {@code turn?} (the round becomes one version)</td></tr>
 * </table>
 *
 * <p>Layering: this class owns only the source side. {@code liveui/apply} compiles every workspace file that
 * differs from the kit's baseline with the pinned esbuild ({@link LiveUiCompiler}) and hands the module sources to
 * {@code hotpatch/apply} of the resident {@link OnDeviceHotPatchService} (through {@link LiveOsFamilies}, so there is
 * one hot patcher, one lock and one rollback index): it links them against the base, signs with the device key
 * (created by {@code hotpatch/enable}, 0600, added to {@code hot-bundle-trust.json} beside the keys already there),
 * takes the next rollback index above the app's {@code rollbackFloor} and both slots, delivers to {@code hot_inbox}
 * and waits for the app's verdict. A file put back to its baseline leaves the overlay ({@code remove}) when this
 * family put it there ({@code applied}); a module another lane ({@code hotpatch/apply}) put in the overlay is left
 * alone, except by a full {@code liveui/revert} or a return to the factory version, which clear every source module.
 * When nothing is left the app goes back to its base build. Paths are confined by {@link LiveUiWorkspace}.
 *
 * <p>History: a {@code liveui/apply} or {@code liveui/revert} that goes live ({@code committed}, or {@code pending}
 * for an app that takes it on its next start) records a version: the files that differ from the baseline, with a
 * {@code summary}. {@code undo} and {@code checkout} write a recorded version back into the workspace and apply it
 * (no new version; the head moves); if it does not go live, the workspace is put back as it was. Edits that were never
 * applied are kept as a {@code draft} version before the workspace is replaced, so nothing typed is lost.
 *
 * <p>Storage, all root 0700 under {@code <evolveRoot>/liveui/}: {@code kits/<baseBuildId>/} (baseline + esbuild),
 * {@code workspace/} (the editable copy), {@code state.json} (kit, and what each file was when last applied),
 * {@code history/} (the personal branch, {@link LiveUiHistory}), {@code archive/} (a workspace a new kit replaced),
 * {@code tmp/} (compiler scratch).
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
        int maxUntaggedVersions = LiveUiHistory.DEFAULT_MAX_UNTAGGED;
        LongSupplier clock = System::currentTimeMillis;
    }

    /** What an {@link #apply} that goes live adds to the history. */
    enum Record { NONE, APPLY, REVERT }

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
    private final LiveUiHistory history;

    LiveUiActions(File haiproDirectory) {
        this(defaultConfig());
    }

    LiveUiActions(Config config) {
        this.config = config;
        this.history = new LiveUiHistory(new File(config.root, "history"), config.maxUntaggedVersions);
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
                return apply(args.optLong("waitMs", DEFAULT_WAIT_MS), args.optString("summary", args.optString("note", "")), args.optBoolean("dryRun", false),
                        args.optBoolean("force", false), caller, null, Record.APPLY, false);
            case "liveui/revert": return revert(args.optJSONArray("paths"), args.optLong("waitMs", DEFAULT_WAIT_MS), caller);
            case "liveui/history": return history(args.optInt("limit", 50));
            case "liveui/undo": return undo(args.optInt("steps", 1), args.optLong("waitMs", DEFAULT_WAIT_MS), caller);
            case "liveui/checkout":
                return checkout(args.optString("revId", args.optString("tag", "")), args.optBoolean("rebase", false), args.optLong("waitMs", DEFAULT_WAIT_MS), caller);
            case "liveui/tag":
                return tag(args.optString("name", args.optString("tag", "")), args.optString("revId", ""), args.optBoolean("delete", false));
            case "liveui/export": return export(args.optString("revId", args.optString("tag", "")), args.optBoolean("content", true));
            case "liveui/stream/apply": return streamApply(args.optJSONArray("blocks"), args.optLong("waitMs", DEFAULT_WAIT_MS), caller);
            case "liveui/stream/commit":
                return apply(args.optLong("waitMs", DEFAULT_WAIT_MS), args.optString("summary", "streamed UI"), false, false, caller, null, Record.APPLY, false);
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
            out.put("history", historyBrief());
            if (kit != null) out.put("stream", streamBrief());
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
            List<String> filled = new ArrayList<>();
            if (!installed.baseBuildId.equals(previous) || !Files.isDirectory(workspaceDir().toPath(), LinkOption.NOFOLLOW_LINKS)) {
                archived = archiveIfChanged(previous);
                LiveUiWorkspace.replaceTree(workspaceDir(), installed.baselineFiles());
                applied.clear();
                reset = true;
                // The new base is the factory state; versions of the old base stay listed (checkout with rebase).
                history.setHead(null);
            } else {
                // Same base, a kit that covers more (the whole of src/ after the three live folders): every baseline
                // file the workspace lacks is added, so imports of it resolve; edits are kept.
                LiveUiWorkspace ws = workspace();
                Map<String, byte[]> have = ws.snapshot();
                LiveUiWorkspace base = installed.baseline();
                for (String key : installed.files.keySet()) {
                    if (have.containsKey(key)) continue;
                    ws.write(key, base.read(key));
                    filled.add(key);
                }
            }
            out.put("filled", filled.size());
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
            String summary = paths == null ? "revert: back to the factory UI" : "revert " + brief(reverted);
            return apply(waitMs, summary, false, false, caller, reverted, Record.REVERT, paths == null);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Compiles what changed and ships it. {@code reverted} is set when called by {@link #revert} (reported back).
     * A refused or rolled-back build changes nothing here: the workspace keeps the edit so it can be fixed. A build
     * that goes live is recorded as a version ({@code record}, see the class comment). {@code claimAll}: every source
     * module in the overlay that is not an edit leaves it, not only the ones this family shipped (back to factory).
     */
    JSONObject apply(long waitMs, String note, boolean dryRun, boolean force, String caller, List<String> reverted, Record record,
                     boolean claimAll) throws Exception {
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
            for (String key : inOverlay) if (!changed.containsKey(key) && (claimAll || applied.containsKey(key))) remove.add(key);
            List<String> send = new ArrayList<>();
            for (Map.Entry<String, String> e : changed.entrySet()) {
                String key = e.getKey();
                if (force || dryRun || !inOverlay.contains(key) || !upToDate(key, e.getValue(), caller)) send.add(key);
            }
            Set<String> tableKeys = linkTableKeys(k);
            LiveUiCompiler.Exists exists = key -> LiveUiWorkspace.isSourceKey(key) ? files.containsKey(key) : tableKeys.contains(key);
            JSONObject out = new JSONObject().put("baseBuildId", k.baseBuildId).put("changed", new JSONArray(changed.keySet()));
            if (reverted != null) out.put("reverted", new JSONArray(reverted));
            if (send.isEmpty() && remove.isEmpty()) {
                out.put("outcome", "noop").put("modules", new JSONArray()).put("removed", new JSONArray());
                // Already live (e.g. edits applied before this broker kept a history): record them once.
                if (!dryRun) remember(record, note, k, files, changed, null, "noop", out);
                return out.put("totalMs", ms(System.nanoTime() - t0));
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
            JSONObject request = new JSONObject().put("waitMs", waitMs).put("note", note == null || note.isEmpty() ? "liveui" : "liveui: " + clip(note, 200));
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
                remember(record, note, k, files, changed, shipped.optString("buildId", null), outcome, out);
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

    // ---------------------------------------------------------------------------------------------- streaming

    /** The streaming board's folder (src/livehome/streamBlocks/, StreamingBlocksHost.tsx). */
    static final String STREAM_DIR = "src/livehome/streamBlocks/";
    static final String STREAM_REGISTRY = STREAM_DIR + "registry.ts";
    static final String STREAM_BLOCKS = STREAM_DIR + "blocks/";
    static final String STREAM_ORDER = "// @stream-order:";
    /** Targets a block may name; each is a board in the app (only the live desktop's for now). */
    static final Set<String> STREAM_TARGETS = Set.of("home");
    static final int MAX_STREAM_BLOCKS = LiveUiStreamParser.MAX_BLOCKS_PER_TURN;
    static final int MAX_STREAM_SOURCE_BYTES = 128 * 1024;

    /** One streamed block, checked. */
    private static final class StreamBlock {
        final String id, target, action;
        final byte[] source;
        StreamBlock(String id, String target, String action, byte[] source) { this.id = id; this.target = target; this.action = action; this.source = source; }
    }

    /**
     * Streaming Live UI ({@link LiveUiStreamParser}): puts the given blocks on the streaming board and hot-cuts them in,
     * as one build. Each upsert is written to {@code streamBlocks/blocks/<id>.tsx} and listed in
     * {@code streamBlocks/registry.ts} (first appearance fixes its place; an upsert of a known id replaces it in place);
     * {@code remove} takes one out, {@code reset} all of them. No version is recorded here: {@code liveui/stream/commit}
     * records the whole round once, so one {@code liveui/undo} takes it back.
     *
     * <p>A block never costs the stream: one that fails its checks is skipped; when the build does not go live
     * (compile_failed, rolled_back, rejected) the board's files are put back exactly as they were and, for more than one
     * block, each is tried alone, so only the bad one is left out. What was live stays live.
     */
    JSONObject streamApply(JSONArray blocks, long waitMs, String caller) throws Exception {
        if (blocks == null || blocks.length() == 0) throw new HotPatchRejected("LIVE_UI_ARG_INVALID", "blocks: [{id, action, content}] is required");
        if (blocks.length() > MAX_STREAM_BLOCKS) throw new HotPatchRejected("LIVE_UI_ARG_INVALID", "at most " + MAX_STREAM_BLOCKS + " blocks per call");
        long t0 = System.nanoTime();
        lock.lock();
        try {
            load();
            LiveUiKit k = requireKit();
            LiveUiWorkspace ws = workspace();
            JSONArray results = new JSONArray();
            List<StreamBlock> valid = new ArrayList<>();
            for (int n = 0; n < blocks.length(); n++) {
                JSONObject b = blocks.optJSONObject(n);
                try {
                    valid.add(checkBlock(b));
                } catch (HotPatchRejected bad) {
                    results.put(new JSONObject().put("id", b == null ? "" : b.optString("id")).put("action", b == null ? "" : b.optString("action", "upsert"))
                            .put("status", "failed").put("code", bad.code).put("detail", bad.getMessage()));
                }
            }
            JSONObject out = new JSONObject().put("baseBuildId", k.baseBuildId);
            if (valid.isEmpty()) return out.put("outcome", "skipped").put("results", results).put("totalMs", ms(System.nanoTime() - t0));
            Map<String, byte[]> before = streamFiles(ws);
            JSONObject shipped = null;
            String failure = null;
            try {
                stage(ws, k, valid);
                shipped = apply(waitMs, "stream: " + streamNote(valid), false, false, caller, null, Record.NONE, false);
                if (!goesLive(shipped)) failure = shipped.optString("outcome");
            } catch (HotPatchRejected bad) {
                restoreStream(ws, before);
                if (laneLevel(bad.code)) throw bad; // busy, no kit, hot patcher off: the lane decides
                failure = bad.code;
                shipped = new JSONObject().put("outcome", "skipped").put("code", bad.code).put("detail", bad.getMessage());
            }
            if (failure == null) {
                for (StreamBlock b : valid) results.put(streamResult(b, "applied", null, null));
                return out.put("outcome", shipped.optString("outcome")).put("results", results).put("batch", valid.size())
                        .put("firstFrameMs", shipped.opt("firstFrameMs")).put("compileMs", shipped.opt("compileMs"))
                        .put("totalMs", ms(System.nanoTime() - t0));
            }
            restoreStream(ws, before);
            if (valid.size() == 1) {
                results.put(streamResult(valid.get(0), "failed", streamCode(shipped), shipped));
                return out.put("outcome", failure).put("results", results).put("totalMs", ms(System.nanoTime() - t0));
            }
            // One at a time, in order: only the block(s) that break the build are left out.
            String last = failure;
            for (StreamBlock b : valid) {
                Map<String, byte[]> step = streamFiles(ws);
                JSONObject one;
                try {
                    stage(ws, k, List.of(b));
                    one = apply(waitMs, "stream: " + streamNote(List.of(b)), false, false, caller, null, Record.NONE, false);
                } catch (HotPatchRejected bad) {
                    restoreStream(ws, step);
                    if (laneLevel(bad.code)) throw bad;
                    one = new JSONObject().put("outcome", "skipped").put("code", bad.code).put("detail", bad.getMessage());
                }
                if (goesLive(one)) { results.put(streamResult(b, "applied", null, null)); last = one.optString("outcome"); }
                else { restoreStream(ws, step); results.put(streamResult(b, "failed", streamCode(one), one)); }
            }
            return out.put("outcome", last).put("results", results).put("batch", 1).put("totalMs", ms(System.nanoTime() - t0));
        } finally {
            lock.unlock();
        }
    }

    /**
     * A refusal about the lane, not the block (the hot patcher is busy, off, or has no kit for this base): no block
     * could go live now, so the caller ({@link LiveUiStreamQueue}) hears it and waits or gives up. Any other refusal
     * (a dependency the overlay cannot close, a board limit, …) is that block's alone.
     */
    static boolean laneLevel(String code) {
        return Set.of("LIVE_UI_BUSY", "LIVE_UI_NO_KIT", "HOTPATCH_NOT_ENABLED", "HOTPATCH_NO_KIT", "LIVE_UI_KIT_BASE_MISMATCH").contains(code);
    }

    private static boolean goesLive(JSONObject shipped) {
        String o = shipped.optString("outcome");
        return o.equals("committed") || o.equals("pending") || o.equals("noop");
    }

    private static String streamCode(JSONObject shipped) {
        if (shipped.has("code")) return shipped.optString("code");
        String o = shipped.optString("outcome");
        return o.equals("compile_failed") ? "LIVE_UI_COMPILE_FAILED" : o.equals("rolled_back") ? "LIVE_UI_ROLLED_BACK"
                : o.equals("rejected") ? "LIVE_UI_REJECTED" : "LIVE_UI_" + o.toUpperCase(java.util.Locale.ROOT);
    }

    private static JSONObject streamResult(StreamBlock b, String status, String code, JSONObject shipped) throws Exception {
        String s = status.equals("applied") && b.action.equals("remove") ? "removed" : status.equals("applied") && b.action.equals("reset") ? "reset" : status;
        JSONObject r = new JSONObject().put("id", b.id).put("action", b.action).put("target", b.target).put("status", s);
        if (code != null) r.put("code", code);
        if (shipped != null) {
            if (shipped.has("errors")) r.put("errors", shipped.get("errors"));
            String detail = shipped.optString("detail", shipped.optString("hint", ""));
            if (!detail.isEmpty()) r.put("detail", detail);
        }
        return r;
    }

    private static StreamBlock checkBlock(JSONObject b) throws Exception {
        if (b == null) throw new HotPatchRejected("LIVE_UI_STREAM_BLOCK", "a block is an object {id, action, content}");
        String action = b.optString("action", "upsert");
        if (!action.equals("upsert") && !action.equals("remove") && !action.equals("reset")) {
            throw new HotPatchRejected("LIVE_UI_STREAM_BLOCK", "action must be upsert, remove or reset");
        }
        String target = b.optString("target", "home");
        if (!STREAM_TARGETS.contains(target)) throw new HotPatchRejected("LIVE_UI_STREAM_TARGET", "target '" + clip(target, 24) + "' is not a board; use home");
        if (action.equals("reset")) return new StreamBlock("", target, action, null);
        String id = LiveUiStreamParser.normalizeId(b.optString("id", ""));
        if (!LiveUiStreamParser.ID.matcher(id).matches()) throw new HotPatchRejected("LIVE_UI_STREAM_ID", "id must match [a-z][a-z0-9-]{0,39}");
        if (action.equals("remove")) return new StreamBlock(id, target, action, null);
        Object content = b.opt("content");
        if (!(content instanceof String) || ((String) content).trim().isEmpty()) {
            throw new HotPatchRejected("LIVE_UI_STREAM_BLOCK", id + ": content (the block's whole TSX module) is required");
        }
        String text = (String) content;
        byte[] source = text.getBytes(StandardCharsets.UTF_8);
        if (source.length > MAX_STREAM_SOURCE_BYTES) throw new HotPatchRejected("LIVE_UI_STREAM_TOO_LARGE", id + " is over " + MAX_STREAM_SOURCE_BYTES + " bytes");
        if (!java.util.regex.Pattern.compile("\\bexport\\s+default\\b").matcher(text).find()) {
            throw new HotPatchRejected("LIVE_UI_STREAM_NO_DEFAULT", id + " has no `export default` component");
        }
        return new StreamBlock(id, target, action, source);
    }

    /** Writes the blocks and the registry they leave behind into the workspace (nothing is shipped here). */
    private void stage(LiveUiWorkspace ws, LiveUiKit k, List<StreamBlock> blocks) throws Exception {
        List<String[]> order = streamOrder(ws);
        for (StreamBlock b : blocks) {
            if (b.action.equals("reset")) {
                for (String key : ws.snapshot().keySet()) if (key.startsWith(STREAM_BLOCKS)) ws.delete(key);
                order.clear();
                continue;
            }
            String key = STREAM_BLOCKS + b.id + ".tsx";
            int at = -1;
            for (int n = 0; n < order.size(); n++) if (order.get(n)[0].equals(b.id)) at = n;
            if (b.action.equals("remove")) {
                ws.delete(key);
                if (at >= 0) order.remove(at);
                continue;
            }
            if (at < 0 && order.size() >= MAX_STREAM_BLOCKS) {
                throw new HotPatchRejected("LIVE_UI_STREAM_LIMIT", "the board holds at most " + MAX_STREAM_BLOCKS + " blocks; remove or reset first");
            }
            ws.write(key, b.source);
            if (at < 0) order.add(new String[]{b.id, b.target});
            else order.set(at, new String[]{b.id, b.target});
        }
        byte[] baseline = k.files.containsKey(STREAM_REGISTRY) ? k.baseline().read(STREAM_REGISTRY) : null;
        ws.write(STREAM_REGISTRY, order.isEmpty() && baseline != null ? baseline : renderStreamRegistry(order).getBytes(StandardCharsets.UTF_8));
    }

    /** The registry's block order, read back from its {@value #STREAM_ORDER} line: [id, target] pairs. */
    private static List<String[]> streamOrder(LiveUiWorkspace ws) throws Exception {
        byte[] data = ws.read(STREAM_REGISTRY);
        if (data == null) {
            throw new HotPatchRejected("LIVE_UI_STREAM_REGISTRY", STREAM_REGISTRY + " is missing: this base has no streaming board (deploy a newer base)");
        }
        return parseStreamOrder(new String(data, StandardCharsets.UTF_8));
    }

    static List<String[]> parseStreamOrder(String registry) throws HotPatchRejected {
        List<String[]> order = new ArrayList<>();
        for (String line : registry.split("\n", -1)) {
            if (!line.startsWith(STREAM_ORDER)) continue;
            for (String entry : line.substring(STREAM_ORDER.length()).trim().split("\\s+")) {
                if (entry.isEmpty()) continue;
                int at = entry.indexOf('@');
                String id = at < 0 ? entry : entry.substring(0, at), target = at < 0 ? "home" : entry.substring(at + 1);
                if (!LiveUiStreamParser.ID.matcher(id).matches() || !STREAM_TARGETS.contains(target)) {
                    throw new HotPatchRejected("LIVE_UI_STREAM_REGISTRY", STREAM_REGISTRY + " has a bad entry '" + clip(entry, 60) + "'; liveui/revert it");
                }
                order.add(new String[]{id, target});
            }
            return order;
        }
        throw new HotPatchRejected("LIVE_UI_STREAM_REGISTRY", STREAM_REGISTRY + " lost its " + STREAM_ORDER + " line; liveui/revert it");
    }

    /** registry.ts for this order (the empty order is the shipped file itself, see {@link #stage}). */
    static String renderStreamRegistry(List<String[]> order) {
        StringBuilder s = new StringBuilder();
        s.append("/**\n")
                .append(" * Streaming Live UI blocks (./streamModel.ts), written by the broker (liveui/stream/apply) as an agent's reply\n")
                .append(" * streams them. Keep the `").append(STREAM_ORDER).append("` line: the broker reads the order back from it.\n")
                .append(" */\n")
                .append("import type {StreamBlock} from './streamModel';\n");
        for (int n = 0; n < order.size(); n++) s.append("import Block").append(n).append(" from './blocks/").append(order.get(n)[0]).append("';\n");
        s.append('\n').append(STREAM_ORDER);
        for (String[] e : order) s.append(' ').append(e[0]).append('@').append(e[1]);
        s.append('\n').append("export const streamBlocks: readonly StreamBlock[] = [");
        if (order.isEmpty()) return s.append("];\n").toString();
        s.append('\n');
        for (int n = 0; n < order.size(); n++) {
            s.append("  {id: '").append(order.get(n)[0]).append("', target: '").append(order.get(n)[1]).append("', component: Block").append(n).append("},\n");
        }
        return s.append("];\n").toString();
    }

    /** The streaming board's files (registry + blocks) as they are now; null for a file that is not there. */
    private static Map<String, byte[]> streamFiles(LiveUiWorkspace ws) throws Exception {
        Map<String, byte[]> out = new TreeMap<>();
        for (Map.Entry<String, byte[]> e : ws.snapshot().entrySet()) if (e.getKey().startsWith(STREAM_BLOCKS)) out.put(e.getKey(), e.getValue());
        out.put(STREAM_REGISTRY, ws.read(STREAM_REGISTRY));
        return out;
    }

    /** Puts the board back exactly as {@code before} (blocks added since are deleted). */
    private static void restoreStream(LiveUiWorkspace ws, Map<String, byte[]> before) throws Exception {
        for (String key : ws.snapshot().keySet()) if (key.startsWith(STREAM_BLOCKS) && !before.containsKey(key)) ws.delete(key);
        for (Map.Entry<String, byte[]> e : before.entrySet()) {
            if (e.getValue() == null) ws.delete(e.getKey()); else ws.write(e.getKey(), e.getValue());
        }
    }

    private static String streamNote(List<StreamBlock> blocks) {
        List<String> names = new ArrayList<>();
        for (StreamBlock b : blocks) names.add(b.action.equals("upsert") ? b.id : b.action + (b.id.isEmpty() ? "" : " " + b.id));
        return brief(names);
    }

    // ---------------------------------------------------------------------------------------------- history

    /**
     * Records the workspace's difference from the baseline ({@code changed}: key → sha256, contents in {@code files})
     * as a version, unless it is the head already. Puts {@code revId}/{@code parentRevId}/{@code recorded} in {@code out}.
     */
    private void remember(Record record, String summary, LiveUiKit k, Map<String, byte[]> files, Map<String, String> changed, String buildId,
                          String outcome, JSONObject out) throws Exception {
        if (record == Record.NONE) return;
        try {
            String head = history.head();
            if (changed.equals(history.headTree())) {
                out.put("revId", head == null ? JSONObject.NULL : head).put("recorded", false);
                return;
            }
            Map<String, byte[]> contents = new TreeMap<>();
            for (String key : changed.keySet()) contents.put(key, files.get(key));
            String text = summary == null || summary.trim().isEmpty() || summary.equals("revert")
                    ? (record == Record.REVERT ? "revert" : "edit " + brief(LiveUiHistory.diff(history.headTree(), changed))) : summary;
            LiveUiHistory.Rev rev = history.record(record == Record.REVERT ? "revert" : "apply", text, k.baseBuildId, buildId, outcome, contents, true,
                    config.clock.getAsLong());
            out.put("revId", rev.revId).put("parentRevId", rev.parentRevId == null ? JSONObject.NULL : rev.parentRevId).put("summary", rev.summary)
                    .put("recorded", true);
        } catch (Exception unrecorded) {
            // The build is live either way: say the version was not kept instead of failing a call that changed the app.
            out.put("recorded", false).put("historyError", (unrecorded instanceof HotPatchRejected ? ((HotPatchRejected) unrecorded).code + ": " : "")
                    + unrecorded.getMessage());
        }
    }

    JSONObject history(int limit) throws Exception {
        lock.lock();
        try {
            load();
            LiveUiKit k = requireKit();
            String head = history.head();
            List<LiveUiHistory.Rev> revs = history.revs();
            JSONArray list = new JSONArray();
            for (int n = revs.size() - 1, shown = 0; n >= 0 && shown < Math.max(1, limit); n--, shown++) list.put(revJson(revs.get(n), head, k));
            Map<String, String> now = shas(changedFiles(k, workspace().snapshot()));
            List<String> uncommitted = LiveUiHistory.diff(history.headTree(), now);
            JSONObject tags = new JSONObject();
            for (Map.Entry<String, String> e : history.tags().entrySet()) tags.put(e.getKey(), e.getValue());
            return new JSONObject().put("head", head == null ? LiveUiHistory.FACTORY : head)
                    .put("factory", new JSONObject().put("baseBuildId", k.baseBuildId).put("files", k.files.size()).put("isCurrent", head == null))
                    .put("revisions", list).put("total", revs.size()).put("tags", tags)
                    .put("workspace", new JSONObject().put("matchesHead", uncommitted.isEmpty()).put("unapplied", new JSONArray(uncommitted)))
                    .put("limits", new JSONObject().put("maxUntagged", history.maxUntagged).put("taggedKeptForever", true));
        } finally {
            lock.unlock();
        }
    }

    JSONObject undo(int steps, long waitMs, String caller) throws Exception {
        if (steps < 1 || steps > 1000) throw new HotPatchRejected("LIVE_UI_ARG_INVALID", "steps must be 1…1000");
        lock.lock();
        try {
            load();
            requireKit();
            String head = history.head();
            if (head == null) throw new HotPatchRejected("LIVE_UI_HISTORY_AT_FACTORY", "this is already the factory UI; nothing to undo (liveui/history lists versions to checkout)");
            LiveUiHistory.Rev target = history.get(head);
            for (int n = 0; n < steps && target != null; n++) target = target.parentRevId == null ? null : history.get(target.parentRevId);
            return switchTo(target, false, waitMs, caller, "undo");
        } finally {
            lock.unlock();
        }
    }

    JSONObject checkout(String ref, boolean rebase, long waitMs, String caller) throws Exception {
        lock.lock();
        try {
            load();
            requireKit();
            return switchTo(history.resolve(ref), rebase, waitMs, caller, "checkout");
        } finally {
            lock.unlock();
        }
    }

    /**
     * Writes {@code target} (null: the factory state) into the workspace and applies it; the head moves when it goes
     * live, else the workspace is put back. Unapplied edits are kept first as a draft version.
     */
    private JSONObject switchTo(LiveUiHistory.Rev target, boolean rebase, long waitMs, String caller, String verb) throws Exception {
        LiveUiKit k = requireKit();
        if (target != null && !target.baseBuildId.equals(k.baseBuildId) && !rebase) {
            throw new HotPatchRejected("LIVE_UI_HISTORY_OTHER_BASE", target.revId + " was made on base " + target.baseBuildId + " and this phone runs "
                    + k.baseBuildId + "; pass rebase: true to write its files over the new base (changes the new base made to those files are lost)");
        }
        String from = history.head();
        Map<String, byte[]> before = workspace().snapshot();
        Map<String, byte[]> current = changedFiles(k, before);
        Object draft = JSONObject.NULL;
        if (!shas(current).equals(history.headTree())) {
            draft = history.record("draft", "unapplied edits put aside by " + verb, k.baseBuildId, null, "unapplied", current, false,
                    config.clock.getAsLong()).revId;
        }
        Map<String, byte[]> wanted = new TreeMap<>(k.baselineFiles());
        wanted.putAll(history.contents(target));
        String to = target == null ? LiveUiHistory.FACTORY : target.revId;
        LiveUiWorkspace.replaceTree(workspaceDir(), wanted);
        JSONObject out;
        try {
            out = apply(waitMs, verb + " → " + to + (target == null ? "" : " (" + clip(target.summary, 120) + ")"), false, false, caller, null,
                    Record.NONE, target == null || target.tree.isEmpty());
        } catch (Exception refused) {
            LiveUiWorkspace.replaceTree(workspaceDir(), before);
            throw refused;
        }
        String outcome = out.optString("outcome");
        boolean live = outcome.equals("committed") || outcome.equals("pending") || outcome.equals("noop");
        if (live) {
            history.setHead(target == null ? null : target.revId);
        } else {
            LiveUiWorkspace.replaceTree(workspaceDir(), before);
            out.put("restored", true).put("hint", "the version did not go live (" + outcome + "); the workspace and the app are as they were. "
                    + (out.has("hint") ? out.getString("hint") : ""));
        }
        out.put("from", from == null ? LiveUiHistory.FACTORY : from).put("to", to).put("head", live ? to : (from == null ? LiveUiHistory.FACTORY : from))
                .put("draft", draft);
        if (target != null) out.put("summary", target.summary).put("tags", new JSONArray(history.tagsOf(target.revId)));
        return out;
    }

    JSONObject tag(String name, String ref, boolean delete) throws Exception {
        lock.lock();
        try {
            load();
            requireKit();
            if (delete) {
                String was = history.untag(name);
                if (was == null) throw new HotPatchRejected("LIVE_UI_HISTORY_UNKNOWN", "no tag '" + name + "'");
                return new JSONObject().put("tag", name).put("deleted", true).put("revId", was);
            }
            LiveUiHistory.checkTag(name);
            LiveUiHistory.Rev rev;
            if (ref.isEmpty()) {
                String head = history.head();
                if (head == null) throw new HotPatchRejected("LIVE_UI_HISTORY_EMPTY", "the factory UI is current and needs no tag (checkout \"factory\"); apply a change first");
                rev = history.get(head);
            } else {
                rev = history.resolve(ref);
                if (rev == null) throw new HotPatchRejected("LIVE_UI_TAG_INVALID", "the factory UI needs no tag: checkout \"factory\"");
            }
            String movedFrom = history.tag(name, rev.revId);
            return new JSONObject().put("tag", name).put("revId", rev.revId).put("summary", rev.summary)
                    .put("movedFrom", movedFrom == null || movedFrom.equals(rev.revId) ? JSONObject.NULL : movedFrom)
                    .put("tags", new JSONArray(history.tagsOf(rev.revId)));
        } finally {
            lock.unlock();
        }
    }

    /** The personal branch as one portable manifest: base, the version's lineage and its files (with content). */
    JSONObject export(String ref, boolean withContent) throws Exception {
        lock.lock();
        try {
            load();
            LiveUiKit k = requireKit();
            LiveUiHistory.Rev rev = ref.isEmpty() ? (history.head() == null ? null : history.get(history.head())) : history.resolve(ref);
            JSONArray lineage = new JSONArray();
            List<LiveUiHistory.Rev> chain = new ArrayList<>();
            for (LiveUiHistory.Rev at = rev; at != null && chain.size() < 1000; at = at.parentRevId == null ? null : history.get(at.parentRevId)) chain.add(at);
            for (int n = chain.size() - 1; n >= 0; n--) {
                LiveUiHistory.Rev r = chain.get(n);
                lineage.put(new JSONObject().put("revId", r.revId).put("summary", r.summary).put("createdAtMs", r.createdAtMs).put("kind", r.kind)
                        .put("tags", new JSONArray(history.tagsOf(r.revId))));
            }
            JSONArray files = new JSONArray();
            long bytes = 0;
            Map<String, byte[]> contents = history.contents(rev);
            for (Map.Entry<String, byte[]> e : contents.entrySet()) {
                String baseSha = k.files.get(e.getKey());
                JSONObject f = new JSONObject().put("path", e.getKey()).put("state", baseSha == null ? "new" : "modified")
                        .put("sha256", HotPatchSigner.sha256Hex(e.getValue())).put("size", e.getValue().length)
                        .put("baselineSha256", baseSha == null ? JSONObject.NULL : baseSha);
                if (withContent) f.put("content", utf8(e.getKey(), e.getValue()));
                bytes += e.getValue().length;
                files.put(f);
            }
            return new JSONObject().put("schema", "haipro.liveui-fork/1").put("baseBuildId", rev == null ? k.baseBuildId : rev.baseBuildId)
                    .put("revId", rev == null ? LiveUiHistory.FACTORY : rev.revId).put("summary", rev == null ? "factory UI" : rev.summary)
                    .put("tags", new JSONArray(rev == null ? List.of() : history.tagsOf(rev.revId))).put("isCurrent", java.util.Objects.equals(history.head(), rev == null ? null : rev.revId))
                    .put("exportedAtMs", config.clock.getAsLong()).put("lineage", lineage).put("files", files).put("bytes", bytes)
                    .put("roots", new JSONArray(LiveUiWorkspace.ROOTS));
        } finally {
            lock.unlock();
        }
    }

    /** The streaming board as it is in the workspace: its blocks in order, or why it cannot be read. */
    private JSONObject streamBrief() throws Exception {
        try {
            JSONArray ids = new JSONArray();
            for (String[] e : streamOrder(workspace())) ids.put(e[0]);
            return new JSONObject().put("blocks", ids).put("registry", STREAM_REGISTRY);
        } catch (Exception unreadable) {
            return new JSONObject().put("error", String.valueOf(unreadable.getMessage()));
        }
    }

    private JSONObject historyBrief() throws Exception { // JSONException is checked on Android
        try {
            String head = history.head();
            return new JSONObject().put("head", head == null ? LiveUiHistory.FACTORY : head).put("revisions", history.revs().size()).put("tags", history.tags().size());
        } catch (Exception unreadable) {
            return new JSONObject().put("error", String.valueOf(unreadable.getMessage()));
        }
    }

    private JSONObject revJson(LiveUiHistory.Rev r, String head, LiveUiKit k) throws Exception {
        return new JSONObject().put("revId", r.revId).put("parentRevId", r.parentRevId == null ? LiveUiHistory.FACTORY : r.parentRevId)
                .put("createdAtMs", r.createdAtMs).put("kind", r.kind).put("summary", r.summary).put("tags", new JSONArray(history.tagsOf(r.revId)))
                .put("isCurrent", r.revId.equals(head)).put("changedFiles", new JSONArray(r.changedFiles)).put("files", new JSONArray(r.tree.keySet()))
                .put("buildId", r.buildId == null ? JSONObject.NULL : r.buildId).put("outcome", r.outcome == null ? JSONObject.NULL : r.outcome)
                .put("baseBuildId", r.baseBuildId).put("sameBase", r.baseBuildId.equals(k.baseBuildId));
    }

    /** The files of a snapshot that differ from the kit's baseline: key → bytes. */
    private static Map<String, byte[]> changedFiles(LiveUiKit k, Map<String, byte[]> snapshot) throws Exception {
        Map<String, byte[]> out = new TreeMap<>();
        for (Map.Entry<String, byte[]> e : snapshot.entrySet()) {
            if (!HotPatchSigner.sha256Hex(e.getValue()).equals(k.files.get(e.getKey()))) out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    private static Map<String, String> shas(Map<String, byte[]> files) throws Exception {
        Map<String, String> out = new TreeMap<>();
        for (Map.Entry<String, byte[]> e : files.entrySet()) out.put(e.getKey(), HotPatchSigner.sha256Hex(e.getValue()));
        return out;
    }

    /** "a.tsx, b.ts (+3)": file names for a summary. */
    private static String brief(List<String> keys) {
        if (keys.isEmpty()) return "(no files)";
        List<String> names = new ArrayList<>();
        for (int n = 0; n < Math.min(3, keys.size()); n++) names.add(keys.get(n).substring(keys.get(n).lastIndexOf('/') + 1));
        return String.join(", ", names) + (keys.size() > 3 ? " (+" + (keys.size() - 3) + ")" : "");
    }

    private static String clip(String text, int max) {
        return text == null || text.length() <= max ? (text == null ? "" : text) : text.substring(0, max) + "…";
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

    /** Overlay modules of the hot patcher that are editable sources ({@link LiveUiWorkspace#isSourceKey}). */
    private static List<String> liveKeys(JSONObject hotpatchStatus) throws Exception {
        List<String> out = new ArrayList<>();
        JSONObject overlay = hotpatchStatus.optJSONObject("overlay");
        JSONArray keys = overlay == null ? null : overlay.optJSONArray("keys");
        if (keys != null) for (int n = 0; n < keys.length(); n++) if (LiveUiWorkspace.isSourceKey(keys.getString(n))) out.add(keys.getString(n));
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
