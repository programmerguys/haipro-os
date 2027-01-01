// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;
import static org.agentos.lab.LiveAuthorTiming.Stage.*;

/** Explicit, local-only AVD development engine. The normal composer owns the turn and its history. */
final class LiveAuthor implements LiveAuthorSession.Port {
    private static final ReentrantLock LANE = new ReentrantLock();
    private static volatile String last = "{}";
    private static final Map<String, String> RECENT = new ConcurrentHashMap<>();
    private final File directory;
    private final String thread;
    private final BooleanSupplier cancelled;
    private final LiveUiActions live;
    private final LiveAuthorModel engine;
    private final JSONObject record;
    private final LiveAuthorTiming timing;
    private String stamp;
    private String previewDigest;
    private String proposalId;
    private boolean nativeTarget;
    private String scannedStamp;

    static boolean enabled() {
        if (!LiveAuthorModel.available()) return false;
        LiveUiActions.localAuthorStatus = () -> {
            try {
                return LiveAuthorModel.status(LiveAuthorTurn.installed()).put("busy", LANE.isLocked()).put("last", new JSONObject(last));
            } catch (Exception e) { return new JSONObject(); }
        };
        return true;
    }

    static String run(File directory, JSONObject request, String thread, String turnId, BooleanSupplier cancelled) throws Exception {
        if (!LANE.tryLock()) throw new IOException("LIVE_AUTHOR_BUSY");
        try {
            LiveAuthorTiming timing = new LiveAuthorTiming(System::nanoTime);
            JSONObject record = new JSONObject().put("schema", "haipro.live-author/1")
                    .put("taskId", directory.getName()).put("turnId", turnId).put("model", LiveAuthorModel.NAME)
                    .put("steps", new JSONArray());
            try {
                if (cancelled.getAsBoolean() || !LiveAuthorTurn.mayWork(thread))
                    throw new IOException("LIVE_AUTHOR_NOT_ADMITTED");
                String answer;
                try (LiveAuthorModel model = timing.time(MODEL_SETUP, () -> new LiveAuthorModel(cancelled))) {
                    LiveAuthor agent = new LiveAuthor(directory, thread, cancelled, model, record, timing);
                    agent.phase("thinking");
                    answer = new LiveAuthorSession(agent).execute(request.getString("prompt"), RECENT.getOrDefault(thread,""));
                }
                writePhase(directory, record, timing, "finished");
                return answer;
            } catch (Exception failure) {
                String code = failure instanceof HotPatchRejected r ? r.code : failure.getMessage();
                if (code == null || !code.matches("[A-Z0-9_]{2,90}")) code = "LIVE_AUTHOR_FAILED";
                record.put("code", code);
                if (cancelled.getAsBoolean() || failure instanceof InterruptedException || "LIVE_AUTHOR_CANCELLED".equals(code))
                    record.put("cancelled", true);
                writePhase(directory, record, timing, "failed");
                throw new IOException(code);
            }
        } finally {
            LiveUiPhoneTool.discardTurn(thread,turnId);
            LANE.unlock();
        }
    }

    private LiveAuthor(File directory, String thread, BooleanSupplier cancelled, LiveAuthorModel model,
                       JSONObject record, LiveAuthorTiming timing) throws Exception {
        this.directory = directory;
        this.thread = thread;
        this.cancelled = cancelled;
        this.live = (LiveUiActions)LiveOsFamilies.installedFamily("liveui/");
        this.engine = model;
        this.record = record;
        this.timing = timing;
    }

    private void phase(String name) throws Exception { writePhase(directory, record, timing, name); }

    private static void writePhase(File directory, JSONObject record, LiveAuthorTiming timing, String name) throws Exception {
        record.put("phase", name).put("timings", timing.snapshot());
        TaskBroker.write(new File(directory, "live-author.json"), record.toString());
        // Public diagnostics never expose another thread's paths, task ids or source hashes.
        JSONObject summary = new JSONObject().put("phase", name).put("steps", record.getJSONArray("steps").length());
        if (record.has("code")) summary.put("code", record.getString("code"));
        last = summary.toString();
    }

    private void check() throws IOException {
        engine.check();
        if (!LiveAuthorTurn.mayWork(thread)) throw new IOException("LIVE_AUTHOR_NOT_ADMITTED");
    }

    private JSONObject content(String authority, String method) throws Exception {
        String raw = BoundedCommand.run(directory, 45_000, "/system/bin/content", "call",
                "--uri", "content://org.agentos." + authority, "--method", method, "--arg", "{}").trim();
        int start = raw.indexOf("result=");
        if (start < 0 || !raw.endsWith("}]")) throw new IOException("LIVE_AUTHOR_NO_PROVIDER");
        JSONObject data = new JSONObject(raw.substring(start + 7, raw.length() - 2));
        if (!data.optBoolean("ok")) throw new IOException(data.optString("code", "LIVE_AUTHOR_PROVIDER_FAILED"));
        return data.getJSONObject("result");
    }

    private boolean loaded(String id) throws Exception {
        JSONObject host = content("agent.home-assistant", "livecap/runtime");
        JSONObject plan = host.optJSONObject("plan");
        return plan != null && host.optBoolean("autoCutReady") && plan.optBoolean("delivered")
                && plan.optBoolean("committed") && !id.isEmpty() && id.equals(plan.opt("buildId"));
    }

    private void prepare() throws Exception {
        if (stamp != null) return;
        stamp = timing.time(PREPARE, this::prepareBase);
    }

    private String prepareBase() throws Exception {
        JSONObject status = live.status(thread);
        if (!status.optBoolean("ready")) {
            String fault = status.optJSONObject("hotpatch") == null ? "" :
                    status.getJSONObject("hotpatch").optString("activationProblem");
            if ("HOTPATCH_DISABLED".equals(fault) || "HOTPATCH_AUTO_CUT_MISSING".equals(fault))
                throw new IOException(fault);
            phase("bootstrap");
            check();
            JSONObject result = content("assistant.open-access", "liveui/bootstrap");
            record.put("bootstrap", result.optString("outcome"));
            if (!result.optBoolean("ready")) throw new IOException("LIVE_AUTHOR_BASE_UNCONFIRMED");
            check();
            status = live.status(thread);
        }
        String current = status.getJSONObject("history").optString("effectiveBuildId", "");
        if (!status.optBoolean("ready") || !loaded(current)) throw new IOException("LIVE_AUTHOR_HOST_UNCONFIRMED");
        record.put("beforeBuildId", current);
        return live.authorStamp(thread);
    }

    @Override public LiveAuthorFocus focus(String request) throws Exception {
        check();
        try {
            LiveAuthorFocus found = timing.time(LOCATE, () -> live.authorFocus(thread, request));
            if (found != null) record.put("focusedSource", true);
            return found;
        } finally { check(); }
    }

    @Override public java.util.List<String> controls() throws Exception {
        check();
        try {
            var hints = timing.time(LOCATE, () -> live.authorControls(LiveAuthorWindow.controlIds()));
            record.put("visibleSourceMatches", hints.size());
            return hints;
        } catch (Exception unavailable) {
            // Optional navigation. Never bootstrap or change the UI to locate a control.
            return java.util.List.of();
        } finally { check(); }
    }

    @Override public java.util.List<LiveAuthorTarget> targets(java.util.List<String> controls) throws Exception {
        if (!testsCallbacks() || !LiveAuthorModel.CHECK_TYPES || controls.isEmpty()) return java.util.List.of();
        check();
        try {
            return timing.time(LOCATE, () -> {
                // Hints only: snapshot existing files without bootstrapping,
                // writing or granting later edit rights on an unrelated request.
                var files = new java.util.LinkedHashMap<String,java.util.List<String>>();
                for (String hint : controls) {
                    int space=hint.indexOf(' '), colon=hint.lastIndexOf(':');
                    if (space<=0 || colon<=space) continue;
                    String path = hint.substring(space+1,colon);
                    if (path.endsWith(".tsx"))
                        files.computeIfAbsent(path,key->new java.util.ArrayList<>()).add(hint.substring(0,space));
                }
                if (files.isEmpty()) return java.util.List.of();
                var snapshot = live.targetSources(thread,files.keySet());
                if (snapshot == null) return java.util.List.of();
                scannedStamp = snapshot.stamp();
                File worker = engine.typeChecker();
                var choices = new java.util.ArrayList<LiveAuthorTarget>();
                for (var row : files.entrySet()) {
                    check();
                    String path = row.getKey();
                    String source = snapshot.files().get(path);
                    String hash = HotPatchSigner.sha256Hex(source.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    JSONObject found = LiveAuthorTypes.targets(worker,this::check,path,source,row.getValue());
                    choices.addAll(LiveAuthorTarget.resolve(path,hash,source,controls,found));
                    if (choices.size() >= 12) break;
                }
                record.put("visibleHandlers",Math.min(choices.size(),12));
                return java.util.List.copyOf(choices.subList(0,Math.min(choices.size(),12)));
            });
        } catch (InterruptedException stopped) {
            throw stopped;
        } catch (Exception unavailable) {
            check();
            return java.util.List.of();
        } finally { check(); }
    }

    @Override public void step(JSONObject item) throws Exception {
        record.getJSONArray("steps").put(item);
        phase(item.optString("tool"));
    }

    @Override public JSONObject predict(String prompt, String grammar) throws Exception {
        check();
        return timing.time(MODEL_REQUEST, () -> engine.predict(prompt, grammar, 1600));
    }

    @Override public boolean testsCallbacks() { return LiveAuthorProbe.configured(); }

    @Override public JSONObject exercise(byte[] input) throws Exception {
        check();
        if (previewDigest == null) throw new IOException("LIVE_AUTHOR_REPAIR_NOT_CONFIRMED");
        phase("exercising");
        record.put("probeApkSha256", LiveAuthorProbe.SHA);
        try {
            return timing.time(CALLBACK_TEST, () -> LiveAuthorProbe.run(directory, input));
        } finally { check(); }
    }

    @Override public JSONObject tool(String action, JSONObject args) throws Exception {
        check();
        if (!java.util.Set.of("list", "search", "read", "slice").contains(action))
            throw new IOException("LIVE_AUTHOR_TOOL_INVALID");
        prepare();
        return timing.time(TOOL, () -> live.control("liveui/" + action, args, thread));
    }

    private JSONObject inspectTypes(Map<String, String> files, Map<String,String> originals, LiveAuthorTypes.Span span, JSONObject preview) throws Exception {
        if (!files.keySet().equals(originals.keySet())) throw new IOException("LIVE_UI_PLAN_STALE");
        if (span != null && (!files.containsKey(span.path()) || files.get(span.path()).equals(originals.get(span.path()))
                || !(span.path().endsWith(".ts") || span.path().endsWith(".tsx"))))
            throw new IOException("LIVE_AUTHOR_INVALID_REPAIR");
        File worker = engine.typeChecker();
        return LiveAuthorTypes.inspect(files, originals::get, (path, old, next) -> {
            boolean scoped = span != null && span.path().equals(path);
            JSONObject checked = LiveAuthorTypes.invoke(worker, this::check, path, old, next, scoped ? span : null);
            if (scoped && testsCallbacks() && !Boolean.TRUE.equals(checked.opt("probeReady")))
                throw new IOException("LIVE_AUTHOR_PROBE_UNSUPPORTED");
            if (scoped && testsCallbacks() && checked.has("effectCalls"))
                preview.put("effectCalls", checked.getJSONArray("effectCalls"));
            return checked;
        });
    }

    @Override public JSONObject preview(Map<String, String> files) throws Exception {
        return preview(files, null);
    }

    @Override public JSONObject preview(Map<String, String> files, LiveAuthorTypes.Span span) throws Exception {
        if (span != null && !LiveAuthorModel.CHECK_TYPES) throw new IOException("LIVE_AUTHOR_INVALID_REPAIR");
        check();
        prepare();
        phase("preview");
        previewDigest = null;
        var inspected = timing.time(REPAIR_PREVIEW, () -> live.previewAuthorSources(thread, stamp, files,
                () -> cancelled.getAsBoolean() || !LiveAuthorTurn.mayWork(thread)));
        JSONObject result = inspected.receipt();
        check();
        if ("checked".equals(result.opt("outcome"))) {
            if (LiveAuthorModel.CHECK_TYPES) {
                phase("typechecking");
                JSONObject checked = timing.time(TYPE_CHECK, () -> inspectTypes(files, inspected.originals(), span, result));
                check();
                record.put("typeCheckedFiles", checked.getInt("typeCheckedFiles"));
                if ("compile_failed".equals(checked.opt("outcome"))) return checked;
            }
            previewDigest = result.getString("planDigest");
        }
        return result;
    }

    @Override public JSONObject verifyTarget(LiveAuthorTarget target,String body,String setup,String assertion,
                                             String digest) throws Exception {
        nativeTarget = true;
        proposalId = null;
        check();
        if (!testsCallbacks() || !digest.equals(previewDigest) || stamp == null || !stamp.equals(scannedStamp))
            throw new IOException("LIVE_AUTHOR_PHONE_UNCONFIRMED");
        JSONObject edit = new JSONObject().put("before",target.body()).put("after",body);
        JSONObject test = new JSONObject().put("setup",setup).put("check",assertion);
        JSONObject file = new JSONObject().put("path",target.path()).put("expectSha256",target.hash())
                .put("edits",new JSONArray().put(edit)).put("test",test);
        JSONObject args = new JSONObject().put("action","preview").put("files",new JSONArray().put(file));
        phase("testing");
        record.put("probeApkSha256",LiveAuthorProbe.SHA);
        JSONObject result = timing.time(CALLBACK_TEST, () -> LiveAuthorPhone.call(thread,record.getString("turnId"),
                args,cancelled,this::check));
        check();
        boolean passed = "checked".equals(result.opt("outcome"));
        if (!passed && !"test_failed".equals(result.opt("outcome")))
            throw new IOException("LIVE_AUTHOR_PHONE_UNCONFIRMED");
        JSONObject checks = passed ? result.getJSONObject("checks") : result;
        JSONArray tests = checks.getJSONArray("tests");
        JSONObject report = tests.getJSONObject(0);
        if (tests.length()!=1 || !target.path().equals(report.opt("path"))
                || passed != "passed".equals(report.opt("status")))
            throw new IOException("LIVE_AUTHOR_PHONE_UNCONFIRMED");
        if (passed) {
            if (!digest.equals(result.opt("planDigest")) || !"verified".equals(checks.opt("outcome"))
                    || checks.optInt("typeCheckedFiles")!=1)
                throw new IOException("LIVE_UI_PLAN_STALE");
            proposalId = result.getString("proposalId");
        }
        return report;
    }

    private JSONObject deliver(Map<String,String> files) throws Exception {
        String note = "Local author: " + String.join(", ",files.keySet());
        if (!nativeTarget) {
            return live.publishAuthor(thread, stamp, files, note,
                    () -> cancelled.getAsBoolean() || !LiveAuthorTurn.mayWork(thread),previewDigest);
        }
        String turn = record.getString("turnId");
        String id = proposalId;
        proposalId = null;
        if (id == null || !LiveUiPhoneTool.matches(live,thread,turn,id,stamp,previewDigest,files))
            throw new IOException("LIVE_UI_PLAN_STALE");
        JSONObject args = new JSONObject().put("action","publish").put("proposalId",id)
                .put("expectedPlanDigest",previewDigest).put("summary",note.substring(0,Math.min(240,note.length())));
        record.put("publishTool","taku_phone.live_ui");
        JSONObject result = LiveAuthorPhone.call(thread,turn,args,cancelled,this::check);
        if (!previewDigest.equals(result.opt("checkedPlanDigest")))
            throw new IOException("LIVE_AUTHOR_PHONE_UNCONFIRMED");
        return result;
    }

    @Override public JSONObject publish(Map<String, String> files, String expect) throws Exception {
        check();
        prepare();
        // Check syntax first: semantic diagnostics are meaningful only for a parseable
        // candidate. The subsequent publication must reproduce this same plan digest.
        if (LiveAuthorModel.CHECK_TYPES && previewDigest == null) {
            JSONObject checked = preview(files);
            if (!"checked".equals(checked.opt("outcome"))) {
                if ("compile_failed".equals(checked.opt("outcome"))) checked.put("privateRejection", true);
                return checked;
            }
        }
        boolean checkText = !expect.isBlank() && files.values().stream().anyMatch(text -> text.contains(expect));
        Boolean prior = checkText ? timing.time(BEFORE_CONTROL, () -> LiveAuthorWindow.observe(expect)) : null;
        phase("checking");
        check();
        JSONObject receipt = timing.time(PUBLISH, () -> deliver(files));
        if (!"committed".equals(receipt.opt("outcome"))) return receipt;
        String build = receipt.getString("buildId");
        record.put("committedBuildId", build);
        phase("verifying");
        check();
        boolean verified = timing.time(HOST_CHECK, () -> loaded(build));
        for (Map.Entry<String,String> f : files.entrySet()) {
            verified &= timing.time(SOURCE_CHECK, () -> f.getValue().equals(live.read(f.getKey(), false).getString("content")));
        }
        Boolean present = verified && checkText ? timing.time(AFTER_CONTROL, () -> LiveAuthorWindow.observe(expect)) : null;
        boolean visible = Boolean.FALSE.equals(prior) && Boolean.TRUE.equals(present);
        receipt.put("priorVisible", prior == null ? JSONObject.NULL : prior)
                .put("nowVisible", present == null ? JSONObject.NULL : present);
        if (checkText) receipt.put("expectSha256",
                HotPatchSigner.sha256Hex(expect.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        if (verified) verified = timing.time(HOST_CHECK, () -> loaded(build));
        if (verified) {
            if (RECENT.size() >= 32) RECENT.clear();
            RECENT.put(thread, String.join(", ", files.keySet()));
        }
        return receipt.put("verified", verified).put("targetEvidence", verified && visible);
    }
}
