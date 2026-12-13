// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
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
 *   <tr><td>{@code liveui/search}</td><td>{@code query}, {@code prefix?}, {@code limit?}, {@code maxBytes?}</td></tr>
 *   <tr><td>{@code liveui/slice}</td><td>{@code path}, {@code start?}, {@code count?}, {@code offset?}, {@code maxBytes?}</td></tr>
 *   <tr><td>{@code liveui/edit}</td><td>{@code path}, {@code expectSha256}, {@code edits} (unique literals)</td></tr>
 *   <tr><td>{@code liveui/read}</td><td>{@code path}, {@code baseline?}</td></tr>
 *   <tr><td>{@code liveui/write}</td><td>{@code path}, {@code content} | {@code delete: true}, {@code expectSha256?}</td></tr>
 *   <tr><td>{@code liveui/apply}</td><td>{@code summary?} (alias {@code note}), {@code waitMs?}, {@code dryRun?}, {@code force?}, {@code expectedPlanDigest?}</td></tr>
 *   <tr><td>{@code liveui/revert}</td><td>{@code paths?} (default: every file), {@code waitMs?}</td></tr>
 *   <tr><td>{@code liveui/history}</td><td>{@code limit?}</td></tr>
 *   <tr><td>{@code liveui/undo}</td><td>{@code steps?} (1), {@code waitMs?}</td></tr>
 *   <tr><td>{@code liveui/checkout}</td><td>{@code revId} | {@code tag} ({@code "factory"}: the factory UI), {@code rebase?}, {@code waitMs?}</td></tr>
 *   <tr><td>{@code liveui/tag}</td><td>{@code name}, {@code revId?} (default: the current version), {@code delete?}</td></tr>
 *   <tr><td>{@code liveui/export}</td><td>{@code revId?} | {@code tag?} (default: the current version), {@code content?} (true)</td></tr>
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
final class LiveUiActions implements LiveOsFamilies.Family, LiveOsFamilies.InstalledBase {
    static final String STATE_SCHEMA = "haipro.liveui-state/1";
    private static final String APPLY_PLAN_SCHEMA = "haipro.liveui-plan/1";
    private static final Set<String> APPLY_FIELDS = Set.of("waitMs", "summary", "note", "dryRun", "force", "expectedPlanDigest");
    static final long DEFAULT_WAIT_MS = 5_000;
    private static final int MAX_ARCHIVES = 3;

    /** The resident hot patcher ({@code hotpatch/*}); tests stand in their own. */
    interface HotPatch {
        JSONObject status(String caller) throws Exception;
        JSONObject moduleGet(String key, String caller) throws Exception;
        JSONObject apply(JSONObject spec, String caller) throws Exception;
        default JSONObject applyAuthor(JSONObject spec, String caller, HotInboxDelivery.AuthorFence fence) throws Exception {
            throw new HotPatchRejected("LIVE_AUTHOR_NOT_READY", "no guarded delivery path");
        }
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
            public JSONObject applyAuthor(JSONObject spec, String caller, HotInboxDelivery.AuthorFence fence) throws Exception {
                LiveOsFamilies.Family backend = LiveOsFamilies.installedFamily("hotpatch/");
                if (!(backend instanceof HotPatchActions patcher))
                    throw new HotPatchRejected("LIVE_AUTHOR_NOT_READY", "hotpatch service missing");
                return patcher.service().applyAuthor(spec, caller, fence);
            }
        };
    }

    private final Config config;
    private final ReentrantLock lock = new ReentrantLock();
    private LiveUiKit kit;
    private String kitError;
    private boolean loaded;
    /** key → {src: sha256 of the file applied, module: sha256 of the module source sent}. */
    private final Map<String, JSONObject> applied = new TreeMap<>();
    /** Keep the ownership map of the prior effective deployment while its replacement may roll back. */
    private final Map<String, JSONObject> priorApplied = new TreeMap<>();
    private String priorBuildId;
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

    @Override public JSONObject installedBase(File apk, String mode, JSONObject runtime) throws Exception {
        LiveOsFamilies.Family backend = LiveOsFamilies.installedFamily("hotpatch/");
        if (!(backend instanceof HotPatchActions))
            throw new HotPatchRejected("LIVE_BASE_UNAVAILABLE", "hotpatch service missing");
        OnDeviceHotPatchService service = ((HotPatchActions) backend).service();
        if ("trust".equals(mode)) return service.deviceTrust(LiveBaseArchive.readBaseId(apk));
        boolean repair = "repair".equals(mode);
        if ((!repair && !"bootstrap".equals(mode)) || runtime == null)
            throw new HotPatchRejected("LIVE_BASE_INVALID", "unsupported operation");
        if (!lock.tryLock()) throw new HotPatchRejected("LIVE_BASE_BUSY", "editing in progress");
        try {
            load();
            ensureRoot();
            if (!repair && (kitError != null || (kit == null && stateFile().exists())))
                throw new HotPatchRejected("LIVE_BASE_CONFLICT", "existing state must be preserved");
            try (LiveBaseArchive base = LiveBaseArchive.open(apk, new File(config.root, "base-check"))) {
                if (kit != null && !base.baseBuildId.equals(kit.baseBuildId))
                    throw new HotPatchRejected("LIVE_BASE_CONFLICT", "existing edits belong to another base");
                File intent = new File(config.root, "factory.pending");
                if (!repair && kit == null && (intent.exists() || workspaceDir().exists())
                        && !sameIntent(intent, base.archiveDigest))
                    throw new HotPatchRejected("LIVE_BASE_CONFLICT", "unowned working tree");
                if (repair) verifyRepairState(base.baseBuildId);
                JSONObject recovered = new JSONObject();
                JSONObject result = service.bootstrap(apk, runtime, base.baseBuildId, base.vendor, base.app, base.evolve,
                        base.vendorSha, base.appSha, base.linkDigest, repair, () -> {
                            if (repair) repairSource(base, recovered);
                            else installFactorySource(base, intent);
                        });
                if (repair && recovered.length() > 0) result.put("repair", recovered);
                return result;
            }
        } finally {
            lock.unlock();
        }
    }

    private void verifyRepairState(String baseId) throws Exception {
        if (!Files.isRegularFile(stateFile().toPath(), LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(workspaceDir().toPath(), LinkOption.NOFOLLOW_LINKS))
            throw new HotPatchRejected("LIVE_BASE_CONFLICT", "no source state or workspace");
        JSONObject previous = new JSONObject(new String(Files.readAllBytes(stateFile().toPath()), StandardCharsets.UTF_8));
        if (!STATE_SCHEMA.equals(previous.opt("schema")) || !baseId.equals(previous.opt("kit")))
            throw new HotPatchRejected("LIVE_BASE_MISMATCH", "persisted workspace belongs to a different base");
    }

    /** Repair only content-addressed data, never infer the intention behind a mutable draft.
     * In particular, a legitimate empty file is indistinguishable from one lost on power-off. */
    void repairSource(LiveBaseArchive base, JSONObject result) throws Exception {
        verifyRepairState(base.baseBuildId);
        Map<String, byte[]> edits = new LiveUiWorkspace(workspaceDir()).snapshot();
        LiveUiKit fresh = LiveUiKit.install(base.liveui, kitsDir(), config.esbuildPins);
        fresh.baselineFiles();
        if (!fresh.baseBuildId.equals(base.baseBuildId)
                || !base.sourceManifestSha.equals(HotPatchSigner.sha256Hex(
                        Files.readAllBytes(new File(fresh.dir, LiveUiKit.MANIFEST).toPath()))))
            throw new HotPatchRejected("LIVE_BASE_MISMATCH", "unexpected source metadata");
        int count = history.recoverVerifiedHead(base.baseBuildId, edits);
        kit = fresh;
        kitError = null;
        result.put("historyObjects", count).put("workspaceReplaced", false)
                .put("workspaceMatchesHead", shas(changedFiles(fresh, edits)).equals(history.headTree()));
    }

    private static boolean sameIntent(File file, String digest) throws Exception {
        return Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) && file.length() == 64
                && digest.equals(new String(Files.readAllBytes(file.toPath()), StandardCharsets.US_ASCII));
    }

    /** The only resumable unpublished tree is our exact, still-unedited factory copy.
     * Never run the ordinary kit replacement/archiving path on a user's workspace. */
    void installFactorySource(LiveBaseArchive base, File intent) throws Exception {
        File work = workspaceDir();
        if (kit == null) {
            if (!intent.exists()) HotPatchSigner.writeAtomic(intent, base.archiveDigest.getBytes(StandardCharsets.US_ASCII));
            if (!sameIntent(intent, base.archiveDigest)) throw new HotPatchRejected("LIVE_BASE_CONFLICT", "different source intent");
            LiveUiKit installed = LiveUiKit.install(base.liveui, kitsDir(), config.esbuildPins);
            if (!Files.exists(work.toPath(), LinkOption.NOFOLLOW_LINKS))
                LiveUiWorkspace.replaceTree(work, installed.baselineFiles());
            if (!Files.isDirectory(work.toPath(), LinkOption.NOFOLLOW_LINKS)
                    || !shas(new LiveUiWorkspace(work).snapshot()).equals(installed.files))
                throw new HotPatchRejected("LIVE_BASE_CONFLICT", "do not overwrite local changes");
            saveWithKit(installed.baseBuildId);
        }
        JSONObject disk = new JSONObject(new String(Files.readAllBytes(stateFile().toPath()), StandardCharsets.UTF_8));
        if (!STATE_SCHEMA.equals(disk.optString("schema")) || !base.baseBuildId.equals(disk.optString("kit"))
                || !Files.isDirectory(work.toPath(), LinkOption.NOFOLLOW_LINKS))
            throw new HotPatchRejected("LIVE_BASE_STATE_UNKNOWN", "cannot confirm workspace and source kit");
        File sourceRoot = new File(kitsDir(), base.baseBuildId);
        File manifest = new File(sourceRoot, LiveUiKit.MANIFEST);
        if (!Files.isRegularFile(manifest.toPath(), LinkOption.NOFOLLOW_LINKS) || manifest.length() > 2 * 1024 * 1024
                || !base.sourceManifestSha.equals(HotPatchSigner.sha256Hex(Files.readAllBytes(manifest.toPath()))))
            throw new HotPatchRejected("LIVE_BASE_MISMATCH", "source manifest differs from authenticated package");
        LiveUiKit verified = LiveUiKit.open(sourceRoot, config.esbuildPins);
        if (!base.baseBuildId.equals(verified.baseBuildId))
            throw new HotPatchRejected("LIVE_BASE_MISMATCH", "source base differs from authenticated package");
        verified.baselineFiles();
        new LiveUiWorkspace(work).snapshot();
        kit = verified;
        if (sameIntent(intent, base.archiveDigest)) Files.deleteIfExists(intent.toPath());
    }

    @Override
    public JSONObject control(String action, JSONObject spec, String callerConversationId) throws Exception {
        JSONObject args = spec == null ? new JSONObject() : spec;
        String caller = callerConversationId;
        switch (action) {
            case "liveui/status": return status(caller);
            case "liveui/kit/install": return installKit(args.optString("path", ""));
            case "liveui/list": return list(args.optString("prefix", ""), args.optBoolean("changed", false));
            case "liveui/read": return read(args.optString("path", ""), args.optBoolean("baseline", false));
            case "liveui/search":
            case "liveui/slice":
            case "liveui/edit":
                return sourceOperation(action, args);
            case "liveui/write": return write(args);
            case "liveui/apply":
                validateApplyArgs(args);
                return apply(args.optLong("waitMs", DEFAULT_WAIT_MS), args.optString("summary", args.optString("note", "")), args.optBoolean("dryRun", false),
                        args.optBoolean("force", false), caller, null, Record.APPLY, false, expectedPlan(args));
            case "liveui/revert": return revert(args.optJSONArray("paths"), args.optLong("waitMs", DEFAULT_WAIT_MS), caller);
            case "liveui/history": return history(args.optInt("limit", 50), caller);
            case "liveui/undo": return undo(args.optInt("steps", 1), args.optLong("waitMs", DEFAULT_WAIT_MS), caller);
            case "liveui/checkout":
                return checkout(args.optString("revId", args.optString("tag", "")), args.optBoolean("rebase", false), args.optLong("waitMs", DEFAULT_WAIT_MS), caller);
            case "liveui/tag":
                return tag(args.optString("name", args.optString("tag", "")), args.optString("revId", ""), args.optBoolean("delete", false));
            case "liveui/export": return export(args.optString("revId", args.optString("tag", "")), args.optBoolean("content", true));
            default: throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        }
    }

    // ---------------------------------------------------------------------------------------------- actions

    static volatile java.util.function.Supplier<JSONObject> localAuthorStatus;

    JSONObject status(String caller) throws Exception {
        lock.lock();
        try {
            load();
            JSONObject out = new JSONObject();
            List<String> problems = new ArrayList<>();
            if (kit == null) {
                out.put("kit", JSONObject.NULL);
                problems.add(kitError != null ? kitError : "LIVE_UI_NO_KIT: check liveui/bootstrap support, or provision matching kits for a legacy host");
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
                out.put("hotpatch", new JSONObject().put("enabled", hp.optBoolean("enabled"))
                        .put("signerPresent", hp.opt("signerPresent")).put("trustInstalled", hp.opt("trustInstalled"))
                        .put("autoCut", hp.opt("autoCut")).put("activationProblem", hp.opt("activationProblem"))
                        .put("kitBaseBuildId", hpBase == null ? JSONObject.NULL : hpBase)
                        .put("overlay", new JSONArray(liveKeys(hp))).put("rollbackIndex", hp.optLong("rollbackIndex"))
                        .put("last", hp.has("last") ? hp.get("last") : JSONObject.NULL));
                if (hp.optBoolean("busy")) problems.add("LIVE_UI_BUSY: hotpatch is busy");
                if (!hp.isNull("pendingBuildId")) problems.add("HOTPATCH_PENDING: " + hp.optString("pendingBuildId"));
                JSONObject effective = hp.optJSONObject("effective");
                if (effective != null && !effective.optBoolean("available")) problems.add("HOTPATCH_EFFECTIVE_UNKNOWN: cannot confirm the current slot");
                if (!hp.optBoolean("enabled")) problems.add(hp.optString("activationProblem", "HOTPATCH_NOT_ENABLED")
                        + ": inspect hotpatch/status before attempting a live edit");
                if (hpBase == null) problems.add("HOTPATCH_NO_KIT: install the evolve kit of the running base");
                else if (kit != null && !hpBase.equals(kit.baseBuildId)) problems.add("LIVE_UI_KIT_BASE_MISMATCH: live-UI kit " + kit.baseBuildId + ", evolve kit " + hpBase);
            }
            if (localAuthorStatus != null) out.put("localAuthor", localAuthorStatus.get());
            out.put("applyPlanSchema", APPLY_PLAN_SCHEMA);
            out.put("history", historyBrief(hp));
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
                priorApplied.clear();
                priorBuildId = null;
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
            save(); // Delete prior kits only after the new durable state references this one.
            for (File other : listOrEmpty(kitsDir())) {
                if (!other.getName().equals(installed.baseBuildId)) EvolveKit.deleteTree(other);
            }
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

    List<String> authorControls(List<String> ids) throws Exception {
        if (ids.isEmpty() || !lock.tryLock()) return List.of();
        try {
            load();
            requireKit();
            return LiveUiSource.locate(workspace(), ids);
        } finally { lock.unlock(); }
    }

    /** Cheap negative path for follow-ups. Never load or restore missing state for a hint.
     * Only a unique hit warrants checking the entire owner workspace for pending edits. */
    LiveAuthorFocus authorFocus(String caller, String request) throws Exception {
        if (request == null || request.isBlank() || request.length() > 3200 || !lock.tryLock()) return null;
        try {
            if (!loaded || kit == null || kitError != null || history.head() == null) return null;
            Map<String, String> tree = history.headTree();
            LiveUiWorkspace ws = workspace();
            LiveAuthorFocus hit = LiveAuthorFocus.find(ws, kit, tree, request);
            if (hit == null) return null;
            // Validation is separate from the bounded label scan. Hash one file at a time
            // so large workspaces do not need a second full in-memory copy.
            Map<String, String> expected = new TreeMap<>(kit.files);
            expected.putAll(tree);
            if (!ws.paths("").equals(expected.keySet())) return null;
            for (Map.Entry<String, String> entry : expected.entrySet()) {
                byte[] data = ws.read(entry.getKey());
                if (data == null || !entry.getValue().equals(HotPatchSigner.sha256Hex(data))) return null;
            }
            JSONObject hp = config.hotPatch.status(caller);
            requireIdle(hp);
            if (!hp.optBoolean("enabled")) return null;
            confirmedAuthorHead(hp);
            String active = hp.getJSONObject("effective").getString("buildId");
            Map<String, JSONObject> owners = active.equals(priorBuildId) ? priorApplied : applied;
            return upToDate(hit.path(), hit.hash(), caller, owners.get(hit.path())) ? hit : null;
        } catch (HotPatchRejected | IOException unavailable) {
            return null;
        } finally {
            lock.unlock();
        }
    }

    /** A late rollback, external reset or unrecorded overlay leaves the editing HEAD alone.
     * Never infer that HEAD was accepted just because the workspace still matches it. */
    private String confirmedAuthorHead(JSONObject hp) throws Exception {
        String head = history.head();
        String revision = head == null ? LiveUiHistory.FACTORY : head;
        if (!revision.equals(versionState(new JSONObject(), hp).opt("effectiveRev")))
            throw new HotPatchRejected("LIVE_UI_PLAN_STALE", "editing head differs from the confirmed deployment");
        return revision;
    }

    /** The generative editor does not own other writers' pending changes. Capture the whole
     * committed workspace before inference, release the lock, then revalidate before any write.
     * The token is a consistency check only. Authority comes from the accepted owner turn. */
    String authorStamp(String caller) throws Exception {
        lock.lock();
        try {
            load();
            LiveUiKit k = requireKit();
            JSONObject hp = config.hotPatch.status(caller);
            requireIdle(hp);
            return authorStamp(caller, k, hp, workspace().snapshot());
        } finally { lock.unlock(); }
    }

    private String authorStamp(String caller, LiveUiKit k, JSONObject hp, Map<String, byte[]> files) throws Exception {
        JSONObject live = hp.getJSONObject("effective");
        if (!hp.optBoolean("enabled") || !live.optBoolean("available") || live.isNull("buildId")
                || !k.baseBuildId.equals(live.opt("baseBuildId")))
            throw new HotPatchRejected("LIVE_AUTHOR_NOT_READY", "no confirmed base");
        String revision = confirmedAuthorHead(hp);
        if (!files.keySet().containsAll(k.files.keySet()) || !shas(changedFiles(k, files)).equals(history.headTree()))
            throw new HotPatchRejected("LIVE_AUTHOR_DRAFT_EXISTS", "preserve unpublished changes");
        return HotPatchSigner.sha256Hex(HotPatchSigner.PyJson.compact(List.of(
                caller == null ? "" : caller, k.baseBuildId, k.esbuildSha256, k.files, k.resolve,
                linkKit(k).linkDigest(), shas(files), revision, live.getString("buildId"),
                live.getLong("rollbackIndex"))).getBytes(StandardCharsets.UTF_8));
    }

    /** Only used by the private dry run. Each invocation owns a stable copy of the proposal
     * and captures the exact original bytes for compare-and-swap on a subsequent publication. */
    private static final class AuthorDraft {
        final String stamp;
        final Map<String, String> edits;
        final Map<String, byte[]> originals = new TreeMap<>();
        final Set<String> unreferenced = new TreeSet<>();

        AuthorDraft(String stamp, Map<String, String> proposal) throws HotPatchRejected {
            if (proposal.isEmpty() || proposal.size() > 8)
                throw new HotPatchRejected("LIVE_UI_ARG_INVALID", "empty or large proposal");
            this.stamp = stamp;
            edits = Map.copyOf(proposal);
        }

        /** Every path from the installed graph to a new key has to cross a recompiled
         * baseline module. Unchanged base bytecode has fixed dependency IDs and cannot
         * discover new files by name. Walk all changed sources, including earlier overlays
         * which will be omitted from this delivery if their compiled hashes still match.
         * This establishes static attachment, not whether a runtime branch will execute. */
        void checkDependencies(LiveUiKit kit, EvolveKit link, Map<String, String> modules) throws HotPatchRejected {
            for (String key : edits.keySet()) {
                if (!kit.files.containsKey(key) && modules.containsKey(key)) unreferenced.add(key);
            }
            if (unreferenced.isEmpty()) return;
            Set<String> reached = new HashSet<>();
            ArrayDeque<String> queue = new ArrayDeque<>();
            for (String key : modules.keySet()) {
                if (kit.files.containsKey(key) && link.table.has(key)) {
                    reached.add(key);
                    queue.add(key);
                }
            }
            while (!queue.isEmpty() && !unreferenced.isEmpty()) {
                // The compiler emits resolved @deps after type erasure, platform selection
                // and lowering literal dynamic imports. Source text matches are not edges.
                MicroLinker.Source source = MicroLinker.parse(modules.get(queue.removeFirst()));
                if (source.deps == null) continue;
                for (String dependency : source.deps) {
                    if (modules.containsKey(dependency) && reached.add(dependency)) {
                        unreferenced.remove(dependency);
                        queue.addLast(dependency);
                    }
                }
            }
        }

        void overlay(Map<String, byte[]> files, HotInboxDelivery.AuthorFence fence) throws Exception {
            for (Map.Entry<String, String> edit : edits.entrySet()) {
                fence.check();
                String path = LiveUiWorkspace.checkPath(edit.getKey());
                if (!StandardCharsets.UTF_8.newEncoder().canEncode(edit.getValue()))
                    throw new HotPatchRejected("LIVE_UI_ARG_INVALID", "invalid source encoding");
                byte[] data = edit.getValue().getBytes(StandardCharsets.UTF_8);
                if (data.length > LiveUiWorkspace.MAX_FILE_BYTES)
                    throw new HotPatchRejected("LIVE_UI_FILE_TOO_LARGE", path);
                originals.put(path, files.put(path, data));
                if (files.size() > LiveUiWorkspace.MAX_FILES)
                    throw new HotPatchRejected("LIVE_UI_TOO_MANY_FILES", "proposal exceeds the workspace limit");
            }
        }
    }

    /** Compile the in-memory overlay via the checked compiler's scratch tree. The live source
     * tree, ownership, history and signer remain untouched. Never expose this as a public tool. */
    JSONObject previewAuthor(String caller, String stamp, Map<String, String> proposal,
                             java.util.function.BooleanSupplier cancelled) throws Exception {
        return previewAuthor(caller, new AuthorDraft(stamp, proposal), new HotInboxDelivery.AuthorFence(cancelled));
    }

    /** Bound to exactly the same snapshot that yielded the digest. A later read of the
     * workspace, even between two identical stamps, could see another writer's transient edit. */
    record AuthorPreview(JSONObject receipt, Map<String, String> originals) {}

    AuthorPreview previewAuthorSources(String caller, String stamp, Map<String, String> proposal,
                                       java.util.function.BooleanSupplier cancelled) throws Exception {
        AuthorDraft draft = new AuthorDraft(stamp, proposal);
        JSONObject receipt = previewAuthor(caller, draft, new HotInboxDelivery.AuthorFence(cancelled));
        if (!"checked".equals(receipt.opt("outcome"))) return new AuthorPreview(receipt, Map.of());
        Map<String, String> originals = new TreeMap<>();
        for (var row : draft.originals.entrySet()) {
            byte[] bytes = row.getValue();
            originals.put(row.getKey(), bytes == null ? "" : utf8(row.getKey(), bytes));
        }
        return new AuthorPreview(receipt, Map.copyOf(originals));
    }

    private JSONObject previewAuthor(String caller, AuthorDraft draft, HotInboxDelivery.AuthorFence fence) throws Exception {
        fence.check();
        JSONObject checked = apply(DEFAULT_WAIT_MS, "", true, false, caller, null, Record.NONE, false, null, fence, draft);
        fence.check();
        if (!"checked".equals(checked.opt("outcome"))) return checked;
        Set<String> touched = new HashSet<>();
        for (String field : List.of("plannedModules", "removed")) {
            JSONArray keys = checked.getJSONArray(field);
            for (int i = 0; i < keys.length(); i++) touched.add(keys.getString(i));
        }
        if (touched.isEmpty()) throw new HotPatchRejected("LIVE_AUTHOR_NO_CHANGE", "nothing to apply");
        if (!draft.edits.keySet().containsAll(touched))
            throw new HotPatchRejected("LIVE_AUTHOR_SCOPE_CHANGED", "preview would replace another module");
        draft.unreferenced.retainAll(touched);
        if (!draft.unreferenced.isEmpty()) {
            JSONArray errors = new JSONArray();
            for (String key : draft.unreferenced) {
                errors.put(new LiveUiCompiler.Problem("LIVE_AUTHOR_UNREFERENCED_MODULE", key, 0, 0,
                        "No compiled dependency path from an installed module. Read an existing entry and import and use "
                        + key + " from it in this proposal, or stop.").toJson());
            }
            checked.remove("planDigest");
            checked.remove("plannedModules");
            checked.remove("removed");
            return checked.put("outcome", "compile_failed").put("errors", errors)
                    .put("hint", "Nothing shipped. Connect the new module to existing behavior before publishing.");
        }
        return checked;
    }

    JSONObject publishAuthor(String caller, String stamp, Map<String, String> proposal, String note,
                             java.util.function.BooleanSupplier cancelled) throws Exception {
        return publishAuthor(caller, stamp, proposal, note, cancelled, null);
    }

    /** A prior plan digest can narrow this request but never skips validation or dry run.
     * Undo only our own writes before a handoff. Never replay an uncertain publication. */
    JSONObject publishAuthor(String caller, String stamp, Map<String, String> proposal, String note,
                             java.util.function.BooleanSupplier cancelled, String expectedDigest) throws Exception {
        lock.lock();
        try {
            HotInboxDelivery.AuthorFence fence = new HotInboxDelivery.AuthorFence(cancelled);
            AuthorDraft draft = new AuthorDraft(stamp, proposal);
            JSONObject checked = previewAuthor(caller, draft, fence);
            if (expectedDigest != null && !expectedDigest.equals(checked.opt("planDigest")))
                throw new HotPatchRejected("LIVE_UI_PLAN_STALE", "author proposal no longer matches its checked preview");
            if (!"checked".equals(checked.opt("outcome"))) return checked;
            Map<String, byte[]> old = new TreeMap<>();
            LiveUiWorkspace ws = workspace();
            try {
                for (Map.Entry<String, String> edit : draft.edits.entrySet()) {
                    fence.check();
                    String path = edit.getKey();
                    byte[] previous = draft.originals.get(path);
                    // Capture before writing. A failure after rename (e.g. during sync)
                    // still needs its original bytes restored.
                    old.put(path, previous);
                    write(new JSONObject().put("path", path).put("content", edit.getValue())
                            .put("expectSha256", previous == null ? "absent" : HotPatchSigner.sha256Hex(previous)));
                }
                fence.check();
                JSONObject result = apply(10000, note, false, false, caller, null, Record.APPLY, false,
                        checked.getString("planDigest"), fence, null);
                // Private author receipt only. The two compiler runs are independent.
                JSONObject preview = new JSONObject();
                for (String key : List.of("totalMs", "compileMs", "esbuildMs")) {
                    if (checked.opt(key) instanceof Number value) preview.put(key, value);
                }
                return result.put("checkedPlanDigest", checked.get("planDigest")).put("previewTiming", preview);
            } finally {
                if (!fence.published() && !old.isEmpty()) restoreAuthor(ws,old);
            }
        } finally { lock.unlock(); }
    }


    /** Keep the caller's workspace lock until rollback completes. Cancellation
     * may interrupt the caller repeatedly. FileChannel closes on interrupt, so
     * perform only the bounded file restoration on a separate, unregistered thread.
     * It must not call back into the broker or acquire the caller's lock. */
    private static void restoreAuthor(LiveUiWorkspace ws, Map<String,byte[]> old) throws Exception {
        var restore = new java.util.concurrent.FutureTask<Void>(() -> {
            Exception first = null;
            for (var file : old.entrySet()) {
                try {
                    if (file.getValue() == null) ws.delete(file.getKey());
                    else ws.write(file.getKey(),file.getValue());
                } catch (Exception failure) {
                    if (first == null) first = failure;
                    else first.addSuppressed(failure);
                }
            }
            if (first != null) throw first;
            return null;
        });
        new Thread(restore,"liveui-restore").start();
        boolean interrupted = false;
        try {
            for (;;) {
                try { restore.get(); return; }
                catch (InterruptedException cancel) { interrupted = true; }
                catch (java.util.concurrent.ExecutionException failed) {
                    if (failed.getCause() instanceof Exception cause) throw cause;
                    throw failed;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** Same lock as kit replacement, direct writes and checked builds. Editing never applies. */
    private JSONObject sourceOperation(String action, JSONObject args) throws Exception {
        lock.lock();
        try {
            load();
            requireKit();
            LiveUiWorkspace ws = workspace();
            if (action.equals("liveui/search")) return LiveUiSource.search(ws, args);
            String key = LiveUiSource.path(args);
            byte[] data = ws.read(key);
            if (data == null) throw new HotPatchRejected("LIVE_UI_FILE_MISSING", key);
            String sha = HotPatchSigner.sha256Hex(data);
            String text = utf8(key, data);
            if (action.equals("liveui/slice")) return LiveUiSource.slice(key, text, sha, args);
            String updated = LiveUiSource.edit(text, sha, args);
            return write(new JSONObject().put("path", key).put("expectSha256", sha).put("content", updated));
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
            requireIdle(config.hotPatch.status(caller));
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
            return apply(waitMs, summary, false, false, caller, reverted, Record.REVERT, paths == null, null);
        } finally {
            lock.unlock();
        }
    }

    /** HaiproControl has already removed transport and caller fields. A misspelled or malformed
     * preview flag must never silently fall through to the historical no-argument publish. */
    private static void validateApplyArgs(JSONObject args) throws HotPatchRejected {
        for (Iterator<String> keys = args.keys(); keys.hasNext(); ) {
            String key = keys.next();
            if (!APPLY_FIELDS.contains(key)) throw new HotPatchRejected("LIVE_UI_ARG_INVALID", "unknown apply parameter: " + key);
            if ((key.equals("dryRun") || key.equals("force")) && !(args.opt(key) instanceof Boolean)) {
                throw new HotPatchRejected("LIVE_UI_ARG_INVALID", key + " must be a JSON boolean");
            }
        }
    }

    private static String expectedPlan(JSONObject args) throws Exception {
        if (!args.has("expectedPlanDigest")) return null;
        Object value = args.opt("expectedPlanDigest");
        if (!(value instanceof String) || !((String) value).matches("[0-9a-f]{64}")
                || (args.has("dryRun") && !Boolean.FALSE.equals(args.opt("dryRun")))) {
            throw new HotPatchRejected("LIVE_UI_ARG_INVALID", "expectedPlanDigest requires a non-preview apply and the 64 lowercase hex digits returned by dryRun");
        }
        return (String) value;
    }

    /** A compare-and-swap on the entire build input. Caller scope is a consistency check, never a grant.
     * Sorted canonical maps cover replaced kits even if a deployment reuses its base id. */
    private String planDigest(LiveUiKit k, EvolveKit link, Map<String, String> workspace, Map<String, String> resolved, JSONObject effective,
                              String caller, boolean force, List<String> send, List<String> remove) throws Exception {
        String head = history.head();
        String canonical = HotPatchSigner.PyJson.compact(List.of(
                APPLY_PLAN_SCHEMA, caller == null ? "" : caller, force, head == null ? LiveUiHistory.FACTORY : head,
                k.baseBuildId, k.esbuildSha256, LiveUiCompiler.ARGS, k.files, k.resolve,
                link.linkDigest(),
                effective.getString("buildId"), effective.getLong("rollbackIndex"), effective.optString("overlaySha256", ""),
                workspace, resolved, send, remove));
        return HotPatchSigner.sha256Hex(canonical.getBytes(StandardCharsets.UTF_8));
    }

    /** Compile only the snapshotted bytes. esbuild reads paths, so a checked build must not reopen the
     * editable tree after hashing. Imports resolve separately against the complete snapshot. */
    private LiveUiCompiler.Result compileSnapshot(LiveUiKit k, Map<String, byte[]> files, List<String> keys,
                                                  LiveUiCompiler.Exists exists) throws Exception {
        File input = Files.createTempDirectory(config.root.toPath(), ".checked-").toFile();
        try {
            LiveUiWorkspace tree = LiveUiWorkspace.scratch(input);
            for (String key : keys) tree.write(key, files.get(key));
            return LiveUiCompiler.compile(k.esbuild(), input, keys, k.resolve, exists, new File(config.root, "tmp"));
        } finally {
            EvolveKit.deleteTree(input);
        }
    }

    /**
     * Compiles what changed and ships it. {@code reverted} is set when called by {@link #revert} (reported back).
     * A refused or rolled-back build changes nothing here: the workspace keeps the edit so it can be fixed. A build
     * that goes live is recorded as a version ({@code record}, see the class comment). {@code claimAll}: every source
     * module in the overlay that is not an edit leaves it, not only the ones this family shipped (back to factory).
     */
    private JSONObject apply(long waitMs, String note, boolean dryRun, boolean force, String caller, List<String> reverted, Record record,
                             boolean claimAll, String expected) throws Exception {
        return apply(waitMs, note, dryRun, force, caller, reverted, record, claimAll, expected, null, null);
    }

    private JSONObject apply(long waitMs, String note, boolean dryRun, boolean force, String caller, List<String> reverted, Record record,
                             boolean claimAll, String expected, HotInboxDelivery.AuthorFence fence, AuthorDraft draft) throws Exception {
        if (draft != null && (!dryRun || fence == null)) throw new IllegalArgumentException("author drafts are private previews");
        long t0 = System.nanoTime();
        lock.lock();
        try {
            load();
            LiveUiKit k = requireKit();
            JSONObject hp = config.hotPatch.status(caller);
            // A busy hot patcher answers with its last snapshot, which may predate this broker's first status.
            requireIdle(hp);
            if (!hp.optBoolean("enabled")) throw new HotPatchRejected(
                    hp.optString("activationProblem", "HOTPATCH_NOT_ENABLED"), "inspect hotpatch/status before retrying");
            JSONObject hpKit = hp.optJSONObject("kit");
            String hpBase = hpKit == null ? null : hpKit.optString("baseBuildId", null);
            if (hpBase == null) throw new HotPatchRejected("HOTPATCH_NO_KIT", "install the evolve kit of base " + k.baseBuildId + " (haipro live liveui deploy)");
            if (!hpBase.equals(k.baseBuildId)) {
                throw new HotPatchRejected("LIVE_UI_KIT_BASE_MISMATCH", "live-UI kit is for " + k.baseBuildId + " but the evolve kit is for " + hpBase + "; deploy both for the running base");
            }
            JSONObject effective = hp.optJSONObject("effective");
            if (effective == null || !effective.optBoolean("available") || effective.isNull("buildId")
                    || !k.baseBuildId.equals(effective.optString("baseBuildId"))) {
                throw new HotPatchRejected("HOTPATCH_EFFECTIVE_UNKNOWN", "cannot confirm the current slot");
            }
            String effectiveBuildId = effective.getString("buildId");
            if (fence != null) fence.check();
            Set<String> inOverlay = new TreeSet<>(liveKeys(hp));
            LiveUiWorkspace ws = workspace();
            Map<String, byte[]> files = ws.snapshot();
            if (draft != null) {
                if (!authorStamp(caller, k, hp, files).equals(draft.stamp))
                    throw new HotPatchRejected("LIVE_UI_PLAN_STALE", "workspace or host changed during inference");
                draft.overlay(files, fence);
            } else if (fence != null) confirmedAuthorHead(hp);
            Map<String, JSONObject> ownership = applied;
            if (effectiveBuildId.equals(priorBuildId)) {
                if (dryRun) ownership = priorApplied;
                else {
                    applied.clear();
                    applied.putAll(priorApplied);
                }
            }
            Map<String, String> workspace = dryRun || expected != null ? new TreeMap<>() : null;
            Map<String, String> changed = new TreeMap<>();
            for (Map.Entry<String, byte[]> e : files.entrySet()) {
                String sha = HotPatchSigner.sha256Hex(e.getValue());
                if (workspace != null) workspace.put(e.getKey(), sha);
                if (!sha.equals(k.files.get(e.getKey()))) changed.put(e.getKey(), sha);
            }
            List<String> remove = new ArrayList<>();
            for (String key : inOverlay) {
                JSONObject owned = ownership.get(key);
                if (!changed.containsKey(key) && (claimAll || (owned != null && upToDate(key, owned.optString("src"), caller, owned)))) remove.add(key);
            }
            List<String> send = new ArrayList<>();
            if (workspace == null) for (Map.Entry<String, String> e : changed.entrySet()) {
                String key = e.getKey();
                if (force || !inOverlay.contains(key) || !upToDate(key, e.getValue(), caller, ownership.get(key))) send.add(key);
            }
            EvolveKit link = linkKit(k);
            LiveUiCompiler.Exists exists = key -> LiveUiWorkspace.isSourceKey(key) ? files.containsKey(key) : link.table.has(key);
            JSONObject out = new JSONObject().put("baseBuildId", k.baseBuildId).put("changed", new JSONArray(changed.keySet()));
            if (reverted != null) out.put("reverted", new JSONArray(reverted));
            // Both halves of a checked apply must resolve the same complete set. A new platform file
            // can change the import target of an overlay whose own TypeScript stayed byte-identical.
            List<String> compile = workspace == null ? send : new ArrayList<>(changed.keySet());
            LiveUiCompiler.Result compiled = compile.isEmpty() ? new LiveUiCompiler.Result()
                    : workspace == null ? LiveUiCompiler.compile(k.esbuild(), ws.dir, compile, k.resolve, exists, new File(config.root, "tmp"))
                    : compileSnapshot(k, files, compile, exists);
            out.put("compileMs", compiled.totalMicros / 1000.0).put("esbuildMs", compiled.esbuildMicros / 1000.0);
            if (!compiled.ok()) {
                if (expected != null) throw new HotPatchRejected("LIVE_UI_PLAN_STALE", "cannot reproduce the checked build. Run dryRun again for diagnostics");
                return out.put("outcome", "compile_failed").put("errors", compiled.problemsJson()).put("modules", new JSONArray(compile))
                        .put("totalMs", ms(System.nanoTime() - t0))
                        .put("hint", "nothing was shipped; the app still runs what it ran. Fix the file(s) and apply again, or liveui/revert.");
            }
            if (workspace != null) {
                if (draft != null) draft.checkDependencies(k, link, compiled.modules);
                Map<String, String> resolved = new TreeMap<>();
                for (String key : compile) {
                    String hash = HotPatchSigner.sha256Hex(compiled.modules.get(key).getBytes(StandardCharsets.UTF_8));
                    resolved.put(key, hash);
                    if (inOverlay.contains(key)) {
                        JSONObject owned = ownership.get(key);
                        if (owned == null || !upToDate(key, owned.optString("src"), caller, owned)) {
                            throw new HotPatchRejected("LIVE_UI_OVERLAY_CONFLICT", "cannot verify ownership of " + key + " in the current overlay");
                        }
                        if (!force && hash.equals(owned.optString("module")) && changed.get(key).equals(owned.optString("src"))) {
                            compiled.modules.remove(key);
                            continue;
                        }
                    }
                    send.add(key);
                }
                String digest = planDigest(k, link, workspace, resolved, effective, caller, force, send, remove);
                if (expected != null && !expected.equals(digest)) {
                    throw new HotPatchRejected("LIVE_UI_PLAN_STALE", "the preview no longer matches. Review the workspace and run dryRun again");
                }
                if (dryRun) {
                    return out.put("outcome", compile.isEmpty() && remove.isEmpty() ? "noop" : "checked")
                            .put("planDigest", digest).put("plannedModules", new JSONArray(send))
                            .put("modules", new JSONArray(compile)).put("removed", new JSONArray(remove))
                            .put("totalMs", ms(System.nanoTime() - t0));
                }
            }
            if (send.isEmpty() && remove.isEmpty()) {
                out.put("outcome", "noop").put("modules", new JSONArray()).put("removed", new JSONArray());
                remember(record, note, k, files, changed, null, "noop", out);
                return out.put("totalMs", ms(System.nanoTime() - t0));
            }
            JSONArray modules = new JSONArray();
            for (Map.Entry<String, String> m : compiled.modules.entrySet()) modules.put(new JSONObject().put("key", m.getKey()).put("source", m.getValue()));
            JSONObject request = new JSONObject().put("waitMs", waitMs).put("note", note == null || note.isEmpty() ? "liveui" : "liveui: " + clip(note, 200));
            request.put("expectedEffectiveBuildId", effectiveBuildId).put("expectedRollbackIndex", effective.getLong("rollbackIndex"));
            if (expected != null) request.put("expectedLinkDigest", link.linkDigest());
            if (modules.length() > 0) request.put("modules", modules);
            if (!remove.isEmpty()) request.put("remove", new JSONArray(remove));
            if (fence != null) fence.check();
            JSONObject shipped = fence == null ? config.hotPatch.apply(request, caller)
                    : config.hotPatch.applyAuthor(request, caller, fence);
            String outcome = shipped.optString("outcome");
            if (outcome.equals("committed") || outcome.equals("pending")) {
                priorBuildId = effectiveBuildId;
                priorApplied.clear();
                priorApplied.putAll(applied);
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
                // Legacy derived timing includes verification and observation, never a measured display frame.
                double before = shipped.optLong("linkMicros") / 1000.0 + shipped.optLong("signMicros") / 1000.0 + shipped.optDouble("deliverMs", 0);
                out.put("firstFrameSource", "derived_commit_proxy");
                out.put("firstFrameMs", Math.max(0, Math.round((shipped.getDouble("commitMs") - before) * 10) / 10.0));
            }
            out.put("rolledBack", outcome.equals("rolled_back"));
            if (outcome.equals("rolled_back")) {
                out.put("hint", "the app did not reach its first frame with this build and went back to the previous one by itself; "
                        + "the workspace still holds the edit: fix it and apply again, or liveui/revert.");
            } else if (outcome.equals("pending")) {
                out.put("hint", "the app has not confirmed this build. Check liveui/status before applying another edit.");
            } else if (outcome.equals("rejected")) {
                out.put("hint", "the app refused to stage the build (" + shipped.optString("code") + "); nothing changed.");
            }
            out.put("totalMs", ms(System.nanoTime() - t0));
            return out;
        } finally {
            lock.unlock();
        }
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
                if (buildId != null) history.setHead(head, buildId);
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

    JSONObject history(int limit, String caller) throws Exception {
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
            JSONObject hp = null;
            try { hp = config.hotPatch.status(caller); } catch (Exception unavailable) { /* editing history still readable */ }
            return versionState(new JSONObject(), hp).put("head", head == null ? LiveUiHistory.FACTORY : head)
                    .put("factory", new JSONObject().put("baseBuildId", k.baseBuildId).put("files", k.files.size()).put("isCurrent", head == null))
                    .put("revisions", list).put("total", revs.size()).put("tags", tags)
                    .put("workspace", new JSONObject().put("matchesHead", uncommitted.isEmpty()).put("unapplied", new JSONArray(uncommitted)))
                    .put("limits", new JSONObject().put("maxUntagged", history.maxUntagged).put("taggedKeptForever", true));
        } finally {
            lock.unlock();
        }
    }

    /** Return deployment identity and short history without exporting any source. */
    JSONObject phoneHistory(String caller) throws Exception {
        lock.lock();
        try {
            JSONObject out = history(10, caller);
            LiveUiHistory.Rev head = history.head() == null ? null : history.get(history.head());
            out.put("parentRevId", head == null ? JSONObject.NULL :
                    head.parentRevId == null ? LiveUiHistory.FACTORY : head.parentRevId);
            out.remove("factory");
            out.remove("limits");
            out.remove("tags");
            JSONArray rows = out.getJSONArray("revisions");
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.getJSONObject(i);
                row.remove("files");
                row.remove("tags");
                row.remove("baseBuildId");
            }
            return out;
        } finally { lock.unlock(); }
    }

    /** A native tool undo can only move from the confirmed head to its direct parent.
     * The shell checkout path deliberately accepts drafts and arbitrary versions. */
    JSONObject undoAuthor(String caller, String expectedRev, String expectedBuildId,
                          java.util.function.BooleanSupplier cancelled) throws Exception {
        lock.lock();
        try {
            HotInboxDelivery.AuthorFence fence = new HotInboxDelivery.AuthorFence(cancelled);
            fence.check();
            load();
            LiveUiKit k = requireKit();
            JSONObject hp = config.hotPatch.status(caller);
            requireIdle(hp);
            LiveUiWorkspace ws = workspace();
            Map<String, byte[]> before = ws.snapshot();
            authorStamp(caller, k, hp, before);
            if (!expectedRev.equals(history.head()) ||
                    !expectedBuildId.equals(hp.getJSONObject("effective").opt("buildId")))
                throw new HotPatchRejected("LIVE_UI_PLAN_STALE", "re-read the current version before undo");
            LiveUiHistory.Rev from = history.get(expectedRev);
            if (from == null || !k.baseBuildId.equals(from.baseBuildId))
                throw new HotPatchRejected("LIVE_UI_HISTORY_OTHER_BASE", expectedRev);
            LiveUiHistory.Rev target = from.parentRevId == null ? null : history.resolve(from.parentRevId);
            if (target != null && !k.baseBuildId.equals(target.baseBuildId))
                throw new HotPatchRejected("LIVE_UI_HISTORY_OTHER_BASE", target.revId);
            String to = target == null ? LiveUiHistory.FACTORY : target.revId;
            Map<String, String> wanted = target == null ? Map.of() : target.tree;
            Map<String, byte[]> old = new TreeMap<>();
            boolean restore = false;
            try {
                for (String key : LiveUiHistory.diff(from.tree, wanted)) {
                    fence.check();
                    byte[] data = null;
                    if (wanted.containsKey(key)) data = history.readObject(wanted.get(key));
                    else if (k.files.containsKey(key)) {
                        data = k.baseline().read(key);
                        if (data == null || !k.files.get(key).equals(HotPatchSigner.sha256Hex(data)))
                            throw new HotPatchRejected("LIVE_UI_KIT_INVALID", "baseline damaged: " + key);
                    }
                    old.put(key, before.get(key));
                    if (data == null) ws.delete(key);
                    else ws.write(key, data);
                }
                // Reuse checked compilation to bind the complete workspace, linker
                // and deployment. Do not claim other writers' overlay modules.
                JSONObject plan = apply(0, "", true, false, caller, null, Record.NONE, false, null, fence, null);
                if (!"checked".equals(plan.opt("outcome")))
                    throw new HotPatchRejected("LIVE_UI_PLAN_STALE", "cannot compile the parent version");
                // A missing ownership proof normally leaves a foreign module alone.
                // If that was a member of this revision, partial undo is unsafe.
                JSONArray removed = plan.getJSONArray("removed");
                Set<String> planned = new HashSet<>();
                for (int i = 0; i < removed.length(); i++) planned.add(removed.getString(i));
                for (String key : old.keySet()) if (!wanted.containsKey(key) && !planned.contains(key))
                    throw new HotPatchRejected("LIVE_UI_OVERLAY_CONFLICT", "cannot confirm removal of " + key);
                JSONObject current = config.hotPatch.status(caller);
                requireIdle(current);
                if (!expectedBuildId.equals(current.getJSONObject("effective").opt("buildId")))
                    throw new HotPatchRejected("LIVE_UI_PLAN_STALE", "deployment changed while undoing");
                fence.check();
                JSONObject out = apply(10000, "undo → " + to, false, false, caller, null,
                        Record.NONE, false, plan.getString("planDigest"), fence, null);
                String outcome = out.getString("outcome");
                boolean live = outcome.equals("committed") || outcome.equals("pending");
                if (live) {
                    history.setHead(target == null ? null : target.revId, out.getString("buildId"));
                } else {
                    restore = true;
                }
                out.put("from", expectedRev).put("to", to).put("head", live ? to : expectedRev)
                        .put("draft", JSONObject.NULL).put("restored", restore);
                JSONObject after = null;
                try { after = config.hotPatch.status(caller); } catch (Exception unavailable) { /* re-read history */ }
                return versionState(out, after);
            } finally {
                if ((restore || !fence.published()) && !old.isEmpty()) restoreAuthor(ws, old);
            }
        } finally { lock.unlock(); }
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
                    Record.NONE, target == null || target.tree.isEmpty(), null);
        } catch (Exception refused) {
            LiveUiWorkspace.replaceTree(workspaceDir(), before);
            throw refused;
        }
        String outcome = out.optString("outcome");
        boolean live = outcome.equals("committed") || outcome.equals("pending") || outcome.equals("noop");
        if (live) {
            history.setHead(target == null ? null : target.revId, out.optString("buildId", null));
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

    private static void requireIdle(JSONObject hp) throws Exception {
        if (hp.optBoolean("busy")) throw new HotPatchRejected("LIVE_UI_BUSY", "the hot patcher is shipping another build");
        if (!hp.isNull("pendingBuildId")) throw new HotPatchRejected("HOTPATCH_PENDING",
                "waiting for " + hp.getString("pendingBuildId") + "; your draft can still be edited");
    }

    /** The personal HEAD is an editing choice. Only the app's confirmed slot can establish effectiveRev.
     * A foreign overlay or a pruned deployment has no known revision. No workspace write occurs here. */
    private JSONObject versionState(JSONObject out, JSONObject hp) throws Exception {
        String effectiveBuild = null, pendingBuild = null, effectiveRev = null, pendingRev = null;
        if (kit != null && hp != null && !hp.optBoolean("busy")) {
            JSONObject base = hp.optJSONObject("kit");
            JSONObject current = hp.optJSONObject("effective");
            if (base != null && kit.baseBuildId.equals(base.optString("baseBuildId"))) {
                if (current != null && current.optBoolean("available") && !current.isNull("buildId")
                        && kit.baseBuildId.equals(current.optString("baseBuildId"))) {
                    effectiveBuild = current.getString("buildId");
                    effectiveRev = history.revisionForBuild(effectiveBuild);
                    if (effectiveRev == null && current.has("overlaySha256") && current.isNull("overlaySha256")) effectiveRev = LiveUiHistory.FACTORY;
                }
                if (!hp.isNull("pendingBuildId")) {
                    pendingBuild = hp.getString("pendingBuildId");
                    pendingRev = history.revisionForBuild(pendingBuild);
                }
            }
        }
        return out.put("effectiveRev", effectiveRev == null ? JSONObject.NULL : effectiveRev)
                .put("pendingRev", pendingRev == null ? JSONObject.NULL : pendingRev)
                .put("effectiveBuildId", effectiveBuild == null ? JSONObject.NULL : effectiveBuild)
                .put("pendingBuildId", pendingBuild == null ? JSONObject.NULL : pendingBuild);
    }

    private JSONObject historyBrief(JSONObject hp) throws Exception { // JSONException is checked on Android
        try {
            String head = history.head();
            return versionState(new JSONObject(), hp).put("head", head == null ? LiveUiHistory.FACTORY : head).put("revisions", history.revs().size()).put("tags", history.tags().size());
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
    private boolean upToDate(String key, String fileSha, String caller, JSONObject a) {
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
    private EvolveKit linkKit(LiveUiKit k) throws Exception {
        File evolveKit = new File(new File(config.root.getParentFile(), "kits"), k.baseBuildId);
        return EvolveKit.open(evolveKit);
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
        HotPatchSigner.ensureDirectory(archive.toPath());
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
        HotPatchSigner.ensureDirectory(root.toPath());
        LiveUiWorkspace.ownerOnly(root.toPath(), true);
    }

    static String utf8(String key, byte[] data) throws HotPatchRejected {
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
        try {
            if (EvolveKit.recoverTree(workspaceDir())) new LiveUiWorkspace(workspaceDir()).snapshot();
        } catch (Exception damaged) {
            kitError = "LIVE_UI_KIT_INVALID: cannot recover prior workspace";
            return;
        }
        String kitId = null;
        File file = stateFile();
        if (file.isFile()) {
            try {
                JSONObject json = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
                if (!STATE_SCHEMA.equals(json.optString("schema"))) throw new IOException("schema " + json.optString("schema"));
                kitId = json.optString("kit", "");
                priorBuildId = json.isNull("priorBuildId") ? null : json.getString("priorBuildId");
                JSONObject prior = json.optJSONObject("priorApplied");
                if (prior != null) for (Iterator<String> it = prior.keys(); it.hasNext(); ) {
                    String key = it.next();
                    priorApplied.put(key, prior.getJSONObject(key));
                }
                JSONObject a = json.optJSONObject("applied");
                if (a != null) for (Iterator<String> it = a.keys(); it.hasNext(); ) {
                    String key = it.next();
                    applied.put(key, a.getJSONObject(key));
                }
            } catch (Exception unreadable) {
                // Only an optimisation is lost: every changed file is sent again on the next apply.
                System.err.println("liveui: " + file + " unreadable (" + unreadable + "); starting fresh");
                applied.clear();
                priorApplied.clear();
                priorBuildId = null;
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
        saveWithKit(kit == null ? "" : kit.baseBuildId);
    }

    private void saveWithKit(String id) throws Exception {
        ensureRoot();
        JSONObject a = new JSONObject();
        for (Map.Entry<String, JSONObject> e : applied.entrySet()) a.put(e.getKey(), e.getValue());
        JSONObject prior = new JSONObject();
        for (Map.Entry<String, JSONObject> e : priorApplied.entrySet()) prior.put(e.getKey(), e.getValue());
        JSONObject json = new JSONObject().put("schema", STATE_SCHEMA).put("kit", id).put("applied", a)
                .put("priorBuildId", priorBuildId).put("priorApplied", prior);
        HotPatchSigner.writeAtomic(stateFile(), json.toString().getBytes(StandardCharsets.UTF_8));
        LiveUiWorkspace.ownerOnly(stateFile().toPath(), false);
    }
}
