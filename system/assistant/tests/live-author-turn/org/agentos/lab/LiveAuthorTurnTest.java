// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONArray;
import org.json.JSONObject;

/** The production TaskBroker, lanes and local author with controlled backend boundaries. No model code. */
public final class LiveAuthorTurnTest {
    private static int checks;
    private static void check(boolean ok, String msg) {
        checks++;
        if (!ok) throw new AssertionError(msg);
    }
    private static final String THREAD = UUID.randomUUID().toString();
    private static int sequence = 123;
    private static File TASK = new File(TaskBroker.TASKS, "" + sequence);
    private static final File POLICY = new File(new File(TaskBroker.ROOT, "local-author-policy"), THREAD);
    private static void advance() throws IOException {
        TASK = new File(TaskBroker.TASKS, "" + ++sequence);
        Files.createDirectory(TASK.toPath());
        AgentViews.events.clear();
    }
    private static JSONObject request() throws Exception {
        return new JSONObject().put("conversationId", THREAD).put("id", TASK.getName()).put("createdAt", 1L)
                .put("foreground", "Taku Agent").put("prompt", "Owner request").put("permissionMode", "full")
                .put("responseStyle", "concise").put("includeScreenshot", false)
                .put("composerRequestId", UUID.randomUUID().toString()).put("screenshot", "")
                .put("attachments", new JSONArray());
    }
    private static void attest(JSONObject request) throws Exception {
        byte[] key = Files.readAllBytes(new File(TaskBroker.ROOT, "local-author.epoch").toPath());
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        Files.createDirectories(POLICY.getParentFile().toPath());
        if (!POLICY.exists()) TaskBroker.write(POLICY, UUID.randomUUID().toString());
        mac.update(Files.readAllBytes(POLICY.toPath()));
        TaskBroker.write(new File(TASK, "state.json"), new JSONObject().put("state", "queued")
                .put("prompt", request.getString("prompt")).put("id", request.getString("id")).toString());
        TaskBroker.write(new File(TASK, "ready"), "1");
        byte[] data = request.toString().getBytes(StandardCharsets.UTF_8);
        Files.write(new File(TASK, "request.json").toPath(), data);
        TaskBroker.write(new File(TASK, "local-author.origin"), Base64.getEncoder().encodeToString(mac.doFinal(data)));
    }
    private static void begin(LiveAuthorTurn.Runner runner) throws Exception {
        advance();
        NativeBridge.phonePermissions.clear();
        LiveAuthorTurn.install(() -> true, runner);
        JSONObject r = request();
        attest(r);
        check(LiveAuthorTurn.eligible(TASK, r), "eligible");
        LiveAuthorTurn.run(TASK, r, THREAD);
        check(!LiveAuthorTurn.anyRunning() && !LiveAuthorTurn.mayWork(THREAD), "settlement always revokes authority");
        check(!NativeBridge.localAuthorRunning.test(THREAD), "active route released");
        check(AgentViews.events.get(0).getString("method").equals("turn/started"), "turn started");
        check(AgentViews.events.get(AgentViews.events.size()-1).getString("method").equals("turn/completed"), "turn ended");
    }
    private static JSONObject terminalError() throws Exception {
        return AgentViews.events.get(AgentViews.events.size()-1).getJSONObject("params").getJSONObject("turn")
                .getJSONObject("error");
    }

    private static String notice(String scenario, String code, boolean cancel) throws Exception {
        begin((dir, req, thread, turn, stop) -> {
            JSONArray calls = new JSONArray(), steps = new JSONArray();
            JSONObject stages = new JSONObject();
            JSONObject trace = new JSONObject().put("schema", "haipro.live-author/1").put("turnId", turn)
                    .put("taskId", dir.getName()).put("phase", "failed").put("steps", steps).put("code", code)
                    .put("timings", new JSONObject().put("calls", calls).put("stagesMs", stages));
            steps.put(new JSONObject().put("tool", "edit").put("state", "ok").put("path", "private-path"));
            calls.put(new JSONObject().put("stage", "MODEL_REQUEST").put("returned", true));
            if (!"unsent".equals(scenario)) {
                JSONObject call = new JSONObject().put("stage", "PUBLISH").put("returned", true)
                        .put("preview", new JSONObject().put("compileMs", 2));
                JSONObject step = new JSONObject().put("tool", "publish").put("state", "compile_failed")
                        .put("diagnostic", "private-compiler-output");
                calls.put(call);
                stages.put("PUBLISH", 10);
                steps.put(step);
                switch (scenario) {
                    case "pending", "rolled_back", "committed" -> {
                        call.put("apply", new JSONObject().put("deliverMs", 1));
                        step.put("state", scenario).put("buildId", "private-build-id");
                        if (scenario.equals("committed")) trace.put("committedBuildId", "private-build-id");
                    }
                    case "preview" -> { }
                    case "retryThrew" -> calls.put(new JSONObject().put("stage", "PUBLISH").put("returned", false));
                    case "wrongTurn" -> trace.put("turnId", UUID.randomUUID().toString());
                    case "wrongTask" -> trace.put("taskId", "0");
                    case "partial" -> trace.put("phase", "checking");
                    case "truncated" -> trace.remove("timings");
                    case "conflict" -> trace.put("committedBuildId", "private-conflict");
                    case "unexpected" -> step.put("state", "pending");
                    default -> throw new AssertionError(scenario);
                }
            }
            TaskBroker.write(new File(dir, "live-author.json"), trace.toString());
            if (cancel) LiveAuthorTurn.cancel(thread, turn);
            throw new IOException(code);
        });
        JSONObject error = terminalError();
        String message = error.getString("message");
        check(!error.toString().contains("private-") && !message.contains(code), "no raw diagnostic on banner");
        check(error.getString("code").equals(cancel ? "LIVE_AUTHOR_CANCELLED" : code), "typed event code");
        JSONObject state = new JSONObject(TaskBroker.read(new File(TASK, "state.json")));
        JSONObject runtime = new JSONObject(TaskBroker.read(new File(TASK, "runtime-info.json")));
        if (cancel) {
            check(state.getString("state").equals("cancelled") && message.startsWith("已停止"), "cancelled");
            check(!runtime.has("localFailure"), "cancelled task has no failed card");
        } else {
            check(code.equals(state.getString("message")), "preserve machine-readable task error");
            JSONObject notice = runtime.getJSONObject("localFailure");
            check(notice.getString("turnId").equals(runtime.getString("turnId"))
                    && THREAD.equals(notice.getString("threadId")) && TASK.getName().equals(notice.getString("taskId")),
                    "notice bound to the runtime task and turn");
            check(notice.getString("message").equals(message) && notice.getString("code").equals(code)
                    && !notice.toString().contains("private-"), "same sanitized notice for chat and card");
        }
        return message;
    }

    private static void noticeTests() throws Exception {
        String code = "LIVE_AUTHOR_STEP_LIMIT";
        String unsent = notice("unsent", code, false);
        check(unsent.contains("步骤上限") && unsent.contains("尚未发布"), "before publish");
        check(notice("preview", code, false).contains("未通过编译"), "rejected preview");
        check(notice("pending", code, false).contains("已发出"), "same failure with a pending receipt");
        check(notice("pending", "LIVE_AUTHOR_PENDING", true).contains("尚未确认"), "cancel after handoff");
        check(notice("committed", "LIVE_AUTHOR_UNCONFIRMED", true).contains("已接收新版"), "cancel after commit");
        check(notice("rolled_back", "LIVE_AUTHOR_ROLLED_BACK", false).contains("已撤回"), "receipt proves rollback");
        for (String type : List.of("retryThrew", "wrongTurn", "wrongTask", "partial", "truncated", "conflict", "unexpected"))
            check(notice(type, code, false).contains("无法确认"), "no inference from incomplete evidence: " + type);
        check(notice("unsent", "LIVE_AUTHOR_GENERATION_LIMIT", false).contains("生成未完成"), "generation");
        check(notice("unsent", "LIVE_AUTHOR_CONTEXT_LIMIT", false).contains("太长"), "context");
        check(notice("unsent", "LIVE_AUTHOR_REPEATED_CALL", false).contains("重复"), "repeated tool");
        check(notice("retryThrew", "LIVE_UI_PLAN_STALE", false).contains("版本发生冲突"), "stale plan");
        begin((dir, req, thread, turn, stop) -> { throw new IOException("PRIVATE_SENSITIVE"); });
        check(!terminalError().toString().contains("PRIVATE_SENSITIVE")
                && terminalError().getString("message").contains("无法确认"), "unknown exception is private");
    }

    private static void dispatch() throws Exception {
        TaskBroker.dispatch(TASK, TaskBroker.AGY_LANES.scan(), TaskBroker.T3_LANES.scan());
        long limit = System.nanoTime() + 5_000_000_000L;
        while (TaskBroker.AGY_LANES.running(TASK.getName()) || TaskBroker.T3_LANES.running(TASK.getName())) {
            if (System.nanoTime() >= limit) throw new AssertionError("lane did not settle");
            Thread.sleep(1);
        }
    }

    private static void dispatchTests() throws Exception {
        int[] local = {0};
        LiveAuthorTurn.Runner model = (dir, r, thread, turn, stop) -> { local[0]++; return "ok"; };
        for (String change : List.of("t3", "installed", "restart", "disabled", "codex", "claim", "corrupt", "control", "valid")) {
            NativeBridge.agySessions.owned = true;
            T3EngineManager.routed = AgyGemini.available = false;
            NativeBridge.phonePermissions.clear();
            LiveAuthorTurn.install(() -> true, model);
            advance();
            JSONObject queued = request();
            attest(queued);
            check(NativeBridge.localAuthorTarget.test(THREAD) && LiveAuthorTurn.eligible(TASK, queued), "initial local route");
            switch (change) {
                case "t3" -> T3EngineManager.routed = true;
                case "installed" -> AgyGemini.available = true;
                case "restart" -> LiveAuthorTurn.install(() -> true, model);
                case "disabled" -> LiveAuthorTurn.install(() -> false, model);
                case "codex" -> NativeBridge.agySessions.owned = false;
                case "claim" -> {
                    Files.delete(new File(TASK, "local-author.origin").toPath());
                    Files.createFile(new File(TASK, "local-author.claim").toPath());
                    T3EngineManager.routed = true;
                }
                case "corrupt" -> TaskBroker.write(new File(TASK, "local-author.origin"), "invalid");
                case "control" -> {
                    TaskBroker.write(new File(TASK, "request.json"), queued.put("kind","agent_control").toString());
                    TaskBroker.controls();
                }
                default -> {}
            }
            if (List.of("t3","installed","disabled","codex").contains(change))
                check(!NativeBridge.localAuthorTarget.test(THREAD), "no fresh local target after " + change);
            check(LiveAuthorTurn.bound(TASK), "binding persists after " + change);
            dispatch();
            boolean valid = "valid".equals(change);
            String result = valid ? "completed" : "failed";
            check(TaskBroker.read(new File(TASK,"done")).equals(result), "terminal state after " + change);
            check(new JSONObject(TaskBroker.read(new File(TASK,"state.json"))).getString("state").equals(result),
                    "same visible state after " + change);
            check(local[0] == (valid ? 1 : 0), "model only on current authorization");
            check(T3EngineChat.lookups == 0 && T3EngineChat.calls == 0 && AgyAcpChat.calls == 0 &&
                    TurnPrefetch.calls == 0 && CodexAppServer.calls == 0, "no forwarding or prefetch after " + change);
        }

        advance();
        attest(request());
        T3EngineManager.routed = true;
        TaskBroker.run(TASK);
        check(TaskBroker.read(new File(TASK, "done")).equals("failed") && T3EngineChat.calls == 0,
                "synchronous route cannot hand a bound task to T3");

        // Positive controls prove the actual dispatch counters detect external traffic.
        for (boolean t3 : new boolean[]{true, false}) {
            advance();
            attest(request());
            Files.delete(new File(TASK, "local-author.origin").toPath());
            check(!LiveAuthorTurn.bound(TASK), "ordinary unmarked task");
            T3EngineManager.routed = t3;
            dispatch();
        }
        check(T3EngineChat.calls == 1 && AgyAcpChat.calls == 1 && TurnPrefetch.calls == 1,
                "ordinary T3 and agy retain routing and prefetch");
    }

    public static void main(String[] args) throws Exception {
        check(TASK.mkdirs(), "task fixture");
        JSONObject r = request();
        LiveAuthorTurn.Runner never = (dir, req, thread, turn, stop) -> { throw new AssertionError("unexpected run"); };
        LiveAuthorTurn.install(() -> true, never);
        check(!LiveAuthorTurn.eligible(TASK, r), "default off");
        System.setProperty("haipro.liveui.localAuthor", "1");
        LiveAuthorTurn.install(() -> false, never);
        check(!LiveAuthorTurn.eligible(TASK, r), "runtime missing");
        LiveAuthorTurn.install(() -> true, never);
        check(!LiveAuthorTurn.eligible(TASK, r), "no proof");
        attest(r);
        check(LiveAuthorTurn.eligible(TASK, r), "direct owner task");
        LiveAuthorTurn.install(() -> true, never);
        check(!LiveAuthorTurn.eligible(TASK, r), "cannot reuse proof after restart");
        attest(r);
        File ready = new File(TASK, "ready");
        Files.delete(ready.toPath());
        check(!LiveAuthorTurn.eligible(TASK, r), "no unpublished work");
        TaskBroker.write(ready, "0");
        check(!LiveAuthorTurn.eligible(TASK, r), "malformed ready marker");
        TaskBroker.write(ready, "1");
        for (String block : List.of("cancel", "done", "local-author.claim", "runtime-info.json", "result.txt")) {
            File marker = new File(TASK, block);
            TaskBroker.write(marker, "1");
            check(!LiveAuthorTurn.eligible(TASK, r), "refuse " + block);
            Files.delete(marker.toPath());
        }
        File state = new File(TASK, "state.json");
        String queued = TaskBroker.read(state);
        for (String key : List.of("id", "state", "prompt")) {
            TaskBroker.write(state, new JSONObject(queued).put(key, "running").toString());
            check(!LiveAuthorTurn.eligible(TASK, r), "refuse stale queue " + key);
        }
        TaskBroker.write(state, queued);
        NativeBridge.phonePolicyChanges.put(THREAD + "\nold-turn", "pending");
        check(!LiveAuthorTurn.eligible(TASK, r), "a pending policy change fences new execution");
        NativeBridge.phonePolicyChanges.clear();
        NativeBridge.state.put(THREAD, new JSONObject().put("activeTurnId", "old"));
        check(!LiveAuthorTurn.eligible(TASK, r), "active conversation");
        NativeBridge.state.clear();
        for (String mode : List.of("ask", "readOnly")) {
            NativeBridge.phonePermissions.put(THREAD, mode);
            check(!LiveAuthorTurn.eligible(TASK, r), "existing " + mode);
            try { LiveAuthorTurn.run(TASK, r, THREAD); throw new AssertionError("admitted after revocation"); }
            catch (IOException expected) { check("LOCAL_AUTHOR_NOT_AUTHORIZED".equals(expected.getMessage()), "auth error"); }
            check(mode.equals(NativeBridge.phonePermissions.get(THREAD)), "must not restore full");
        }
        NativeBridge.phonePermissions.clear();
        check(LiveAuthorTurn.eligible(TASK, r), "allow normal full default only with proof");
        NativeBridge.setPhonePermission(THREAD, "ask");
        NativeBridge.setPhonePermission(THREAD, "full");
        check(!LiveAuthorTurn.eligible(TASK, r), "restoring full cannot revive queued work");
        TaskBroker.write(POLICY, UUID.randomUUID().toString());
        check(!LiveAuthorTurn.eligible(TASK, r), "fresh version cannot revive old signature");
        attest(r);
        AgyGemini.available = true;
        check(!LiveAuthorTurn.eligible(TASK, r), "existing AGY always wins");
        AgyGemini.available = false;
        PhoneSurf.user = 10;
        check(!LiveAuthorTurn.eligible(TASK, r), "wrong foreground user");
        PhoneSurf.user = 0;
        NativeBridge.agySessions.owned = false;
        check(!LiveAuthorTurn.eligible(TASK, r), "wrong owner");
        NativeBridge.agySessions.owned = true;
        NativeBridge.agySessions.bound = true;
        check(!LiveAuthorTurn.eligible(TASK, r), "existing AGY conversation is not handed to another provider");
        NativeBridge.agySessions.bound = false;
        T3EngineManager.routed = true;
        check(!LiveAuthorTurn.eligible(TASK, r), "T3 route");
        T3EngineManager.routed = false;
        r.put("prompt", "Changed");
        check(!LiveAuthorTurn.eligible(TASK, r), "mutated in memory");
        TaskBroker.write(new File(TASK, "request.json"), r.toString());
        check(!LiveAuthorTurn.eligible(TASK, r), "mutated request bytes");
        for (String field : List.of("kind", "eventWake", "panelContext", "invocationFusion", "steerOf", "quote",
                "plugins", "attachments", "foreground", "permissionMode", "screenshot", "unknown")) {
            JSONObject altered = request().put(field, field.equals("attachments") ? new JSONArray().put(new JSONObject()) : "readOnly");
            attest(altered);
            check(!LiveAuthorTurn.eligible(TASK, altered), "refuse " + field);
        }
        JSONObject ask = request().put("permissionMode", "ask");
        attest(ask);
        check(!LiveAuthorTurn.eligible(TASK, ask), "ask is not full access");
        begin((dir, req, thread, turn, stop) -> {
            check(thread.equals(THREAD) && turn.equals(LiveAuthorTurn.activeTurn(thread)), "bound thread and turn");
            check(!stop.getAsBoolean() && LiveAuthorTurn.mayWork(thread), "authorized");
            NativeBridge.setPhonePermission(thread, "full");
            NativeBridge.setPhonePermission(thread, "full");
            check(LiveAuthorTurn.mayWork(thread), "same permission preserves in-flight work");
            check(!LiveAuthorTurn.cancel(thread,"stale"), "stale cancellation refused");
            return "Original reply";
        });
        check(TaskBroker.read(new File(TASK, "result.txt")).equals("Original reply"), "published original");
        check(TaskBroker.read(new File(TASK, "done")).equals("completed"), "success terminal");
        String info = TaskBroker.read(new File(TASK, "runtime-info.json"));
        check(new JSONObject(info).getString("runtime").equals("liveos-local"), "runtime attribution");
        check(new JSONObject(info).getString("modelSha256").equals(LiveAuthorModel.MODEL_SHA), "pinned model recorded");
        check(!info.contains(TaskBroker.read(new File(TaskBroker.ROOT, "local-author.epoch"))), "no secret");
        check(AgentViews.events.toString().contains("Original reply") && AgentViews.events.toString().contains("Owner request"), "projected text");
        JSONObject previous = new JSONObject(TaskBroker.read(new File(TASK, "request.json")));
        int emitted = AgentViews.events.size();
        check(!LiveAuthorTurn.eligible(TASK, previous), "completed cannot be re-run");
        LiveAuthorTurn.run(TASK, previous, THREAD);
        check(AgentViews.events.size() == emitted && TaskBroker.read(new File(TASK, "result.txt")).equals("Original reply"),
                "replay emits nothing and preserves the original");
        for (String item : List.of("result.txt", "done", "runtime-info.json")) Files.delete(new File(TASK, item).toPath());
        attest(previous);
        check(!LiveAuthorTurn.eligible(TASK, previous), "one-shot claim survives partial result loss");
        advance();
        JSONObject second = request();
        attest(second);
        check(LiveAuthorTurn.eligible(TASK, second), "next owner message on same thread and epoch");
        LiveAuthorTurn.run(TASK, second, THREAD);
        check(TaskBroker.read(new File(TASK, "done")).equals("completed"), "second turn succeeds");
        begin((dir, req, thread, turn, stop) -> {
            check(LiveAuthorTurn.cancel(thread, turn), "cancel accepted");
            check(stop.getAsBoolean() && !LiveAuthorTurn.mayWork(thread), "stop fences side effects");
            return "late";
        });
        check(TaskBroker.read(new File(TASK, "done")).equals("cancelled"), "late reply cancellation");
        check(!new File(TASK, "result.txt").exists(), "discard late reply");
        begin((dir, req, thread, turn, stop) -> {
            NativeBridge.phonePermissions.put(thread,"readOnly");
            check(!LiveAuthorTurn.mayWork(thread), "permission revoked");
            return "late";
        });
        check(TaskBroker.read(new File(TASK, "done")).equals("cancelled"), "revocation terminal");
        begin((dir, req, thread, turn, stop) -> {
            NativeBridge.setPhonePermission(thread, "ask");
            NativeBridge.setPhonePermission(thread, "full");
            check(stop.getAsBoolean() && !LiveAuthorTurn.mayWork(thread), "native permission ABA");
            return "late";
        });
        check(TaskBroker.read(new File(TASK, "done")).equals("cancelled"), "native ABA terminal");
        begin((dir, req, thread, turn, stop) -> {
            TaskBroker.write(POLICY, UUID.randomUUID().toString());
            check(!LiveAuthorTurn.mayWork(thread), "composer permission ABA");
            return "late";
        });
        check(TaskBroker.read(new File(TASK, "done")).equals("cancelled"), "composer ABA terminal");
        begin((dir, req, thread, turn, stop) -> { throw new IOException("private data"); });
        check(TaskBroker.read(new File(TASK, "done")).equals("failed"), "failure terminal");
        check(!AgentViews.events.toString().contains("private data"), "no raw exception");
        noticeTests();
        dispatchTests();
        System.out.println("LiveAuthorTurnTest: " + checks + " checks passed (host only)");
    }
}

final class AgyGemini { static boolean available; static boolean installed() { return available; } }
final class AgyAcpSessions {
    static final String AGY = "agy";
    String runtime(String thread) throws IOException { return owned ? AGY : "codex"; }
    boolean owned = true, bound;
    String acpSession(String thread) { return bound ? "nonempty" : ""; }
    static boolean validThread(String id) { return id != null && id.matches("[0-9a-f-]{36}"); }
    boolean agy(String thread) { return owned; }
    String removal(String thread) { return ""; }
}
final class NativeBridge {
    static final AgyAcpSessions agySessions = new AgyAcpSessions();
    static final Map<String,JSONObject> state = new HashMap<>();
    static java.util.function.Consumer<String> localAuthorRevoke = thread -> {};
    static Predicate<String> localAuthorRunning = thread -> false;
    static Predicate<String> localAuthorTarget = thread -> false;
    static void bindEarly() {}
    static void start() {}
    static final Map<String,String> phonePermissions = new HashMap<>();
    static final Map<String,String> phonePolicyChanges = new HashMap<>();
    static void setPhonePermission(String thread, String mode) {
        String previous = phonePermissions.put(thread, mode);
        if (!mode.equals(previous) && !"full".equals(mode)) localAuthorRevoke.accept(thread);
    }
    static boolean phoneTurnActive(JSONObject params) { return LiveAuthorTurn.activeTurn(params.optString("threadId")).equals(params.optString("turnId")); }
    static void agyEvent(JSONObject event) {}
    static AutoCloseable lock() { return () -> {}; }
}
final class T3EngineManager {
    static boolean routed;
    static boolean routedToT3(String thread) { return routed; }
    static Object chat;
    static void warmUpInBackground() {}
}
final class PhoneSurf { static int user; static int currentUser() { return user; } }
final class DedicatedScreensOnDevice {
    static DedicatedScreensOnDevice shared() { return new DedicatedScreensOnDevice(); }
    boolean agentAdmitted(String thread) { return true; }
}
final class SessionRemovalRuntime { static boolean pending(String thread) { return false; } }
final class AgentViews { static final List<JSONObject> events = new ArrayList<>(); static void event(JSONObject event) { events.add(event); } }
final class ComposerInput { static JSONArray text(String text) { return new JSONArray().put(text); } }
final class CodexAppServer {
    static int calls;
    static void control(File dir, JSONObject request) { calls++; }
    static void run(File dir, JSONObject request) { calls++; }
    static void tick() {}
    static void writePanelCompletion(File dir, JSONObject request, String result) {}
}
final class LiveAuthorModel { static final String NAME = "test", MODEL_SHA = "test record"; }
