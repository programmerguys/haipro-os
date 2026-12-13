package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Phase 2 of the direct agy lane in the production NativeBridge: an agy MCP tool call goes through
 * exactly the Codex decision path (NativeBridge.phoneCall: active turn, read-only/ask modes, cards,
 * workers, PhoneNativeTools), only the reply transport differs; agy turns drive the same dedicated
 * screen lifecycle; a refused start cancels the agy turn instead of asking Codex; a Codex restart leaves
 * agy turns, cards, modes and screens alone; and archive/delete use the shared removal store without
 * Codex, forgetting a deleted conversation's binding.
 */
public final class NativeBridgeAgyPhoneTest {
    private static int checks;
    private static void check(boolean ok, String what) { checks++; if (!ok) throw new AssertionError(what); }

    /** What agy's MCP adapter gives NativeBridge: one transport per call. */
    static final class Sink implements NativeBridge.Replies {
        volatile boolean valid=true;
        @Override public boolean stillValid(){return valid;}
        final CompletableFuture<JSONObject> answer = new CompletableFuture<>();
        final List<String> events = new CopyOnWriteArrayList<>();
        public void nativeReply(Object id, JSONObject result) { events.add("reply"); answer.complete(result); }
        public void nativeReject(Object id) { events.add("reject"); answer.complete(new JSONObject().put("rejected", true)); }
        @Override public void abandoned(Object id) { events.add("abandoned"); answer.complete(new JSONObject().put("abandoned", true)); }
        JSONObject get() throws Exception { return answer.get(5, TimeUnit.SECONDS); }
    }

    static final String A = "2b8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4aa1", B = "2b8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4ab1", CODEX = "3b8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4ac1";

    static void started(String thread, String turn) throws Exception {
        NativeBridge.agyEvent(new JSONObject().put("method", "turn/started").put("params", new JSONObject().put("threadId", thread)
                .put("turn", new JSONObject().put("id", turn).put("status", "inProgress"))));
    }
    static void completed(String thread, String turn, String status) throws Exception {
        NativeBridge.agyEvent(new JSONObject().put("method", "turn/completed").put("params", new JSONObject().put("threadId", thread)
                .put("turn", new JSONObject().put("id", turn).put("status", status))));
    }
    static JSONObject params(String thread, String turn, String tool, JSONObject args) throws Exception {
        return new JSONObject().put("threadId", thread).put("turnId", turn).put("namespace", "taku_phone").put("tool", tool).put("arguments", args);
    }
    static Sink call(String thread, String turn, String tool, JSONObject args) throws Exception {
        Sink sink = new Sink();
        NativeBridge.phoneCall(sink, "mcp-" + System.nanoTime(), params(thread, turn, tool, args));
        return sink;
    }
    static String onlyKey(String thread) throws Exception {
        JSONArray pending = NativeBridge.state(thread).getJSONArray("requests");
        check(pending.length() == 1, "exactly one card for " + thread + ": " + pending);
        return pending.getJSONObject(0).getString("key");
    }

    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("agy-phone").toFile();
        NativeBridge.agySessions = new AgyAcpSessions(new File(dir, "sessions.json"));
        for (String t : new String[]{A, B}) NativeBridge.agySessions.registerAgy(t);
        DedicatedScreens screens = DedicatedScreensOnDevice.shared();

        started(A, "ui-1");
        JSONObject preview = new JSONObject().put("action","preview");
        NativeBridge.setPhonePermission(A,"readOnly");
        check(!call(A,"ui-1","live_ui",new JSONObject().put("action","status")).get().getBoolean("success"),
                "even live UI status requires write permission");
        NativeBridge.setPhonePermission(A,"ask");
        Sink gated = call(A,"ui-1","live_ui",preview);
        check(!gated.answer.isDone() && LiveUiPhoneTool.count.get()==0,"live UI needs ask-mode approval");
        NativeBridge.respond(onlyKey(A),new JSONObject().put("decision","accept"));
        JSONObject receipt = new JSONObject(gated.get().getString("text"));
        check(A.equals(receipt.getString("thread")) && "ui-1".equals(receipt.getString("turn")),
                "UI call receives the original MCP ticket");
        String defaults = HarnessCatalog.asset("assets/skills/haipro-live-os/references/design.md").trim();
        String review = HarnessCatalog.asset("assets/skills/haipro-live-os/references/design-review.md").trim();
        check(defaults.equals(receipt.getString("designDefaults")) && review.equals(receipt.getString("designReview")),
                "a direct checked preview supplies design and review before publishing");
        check("compile_only".equals(receipt.getJSONObject("checks").getString("outcome"))
                && "opaque".equals(receipt.getString("planDigest")), "advice does not upgrade verification");
        NativeBridge.setPhonePermission(A,"full");
        check(!call(A,"ui-1","live_ui",new JSONObject().put("action","status").put("threadId",B)).get().getBoolean("success")
                && LiveUiPhoneTool.count.get()==1,"model cannot select another thread");
        check(!call(A,"ui-1","live_ui",new JSONObject().put("action","publish").put("turnId","ui-2")).get().getBoolean("success")
                && LiveUiPhoneTool.count.get()==1,"model cannot select another turn");
        check(!call(A,"ui-1","unregistered__live_ui",preview).get().getBoolean("success")
                && LiveUiPhoneTool.count.get()==1,"foreign alias cannot borrow the built-in");
        Sink revoked = call(A,"ui-1","live_ui",preview);
        check(revoked.get().getBoolean("success") && !LiveUiPhoneTool.last.getAsBoolean(),"UI fence is active");
        revoked.valid=false;
        check(LiveUiPhoneTool.last.getAsBoolean(),"MCP grant revocation reaches the UI fence");
        check(call(A,"ui-1","live_ui",preview).get().getBoolean("success"),"fresh MCP call in same turn");
        var fence=LiveUiPhoneTool.last;
        NativeBridge.setPhonePermission(A,"readOnly");
        check(fence.getAsBoolean(),"permission downgrade cancels admitted UI work");
        NativeBridge.setPhonePermission(A,"full");
        check(fence.getAsBoolean(),"permission restoration never reopens an old fence");
        check(call(A,"ui-1","live_ui",preview).get().getBoolean("success"),"new UI request after permission restoration");
        fence=LiveUiPhoneTool.last;
        completed(A,"ui-1","completed");
        check(fence.getAsBoolean() && (A+"/ui-1").equals(LiveUiPhoneTool.discarded),"turn end discards UI proposals");
        check(!call(A,"ui-1","live_ui",preview).get().getBoolean("success"),"late UI operation denied");

        for (String first : new String[]{"status","search","slice"}) {
            String id="design-"+first;
            started(A,id);
            JSONObject firstRead = new JSONObject().put("action",first);
            JSONObject info = new JSONObject(call(A,id,"live_ui",firstRead).get().getString("text"));
            check(defaults.equals(info.getString("designDefaults")) && !info.has("designReview"), "first "+first);
            JSONObject repeat = new JSONObject(call(A,id,"live_ui",firstRead).get().getString("text"));
            check(!repeat.has("designDefaults"),"once per turn");
            JSONObject checked = new JSONObject(call(A,id,"live_ui",preview).get().getString("text"));
            check(review.equals(checked.getString("designReview")) && !checked.has("designDefaults"),"review after read");
            completed(A,id,"completed");
        }
        LiveUiTurn visual = new LiveUiTurn();
        for (String action : new String[]{"history","undo","discard","publish","preview"}) {
            check(visual.annotate(action,new JSONObject()).length()==0,"no extra output for "+action);
        }
        HarnessCatalog.unavailable=true;
        try {
            check(visual.annotate("slice",new JSONObject()).length()==0,"missing assets do not block source access");
        } finally { HarnessCatalog.unavailable=false; }
        check(defaults.equals(visual.annotate("slice",new JSONObject()).getString("designDefaults")),"retry on recovery");
        visual.stopped=true;
        check(!visual.annotate("preview",new JSONObject().put("outcome","checked")).has("designReview"),"revoked turn");

        // ---- the same screen lifecycle as a Codex turn ----
        started(A, "a-1");
        check("a-1".equals(screens.nativeTurns.get(A)) && NativeBridge.state(A).getString("activeTurnId").equals("a-1"), "agy turn start reaches the dedicated screens");

        // ---- the same tool decisions ----
        PhoneNativeTools.executions.set(0);
        JSONObject done = call(A, "a-1", "tap", new JSONObject().put("x", 1).put("y", 2)).get();
        check(done.getBoolean("success") && "executed".equals(done.getString("text")) && PhoneNativeTools.executions.get() == 1, "a live turn's call runs the shared executor: " + done);
        JSONObject wrongTurn = call(A, "a-0", "tap", new JSONObject()).get();
        check(!wrongTurn.getBoolean("success") && wrongTurn.getString("text").contains("turn has stopped"), "a call for another turn is refused");
        JSONObject otherThread = call(B, "a-1", "tap", new JSONObject()).get();
        check(!otherThread.getBoolean("success") && PhoneNativeTools.executions.get() == 1, "another conversation's call with this turn is refused (no cross-session authority)");

        NativeBridge.setPhonePermission(A, "readOnly");
        JSONObject blocked = call(A, "a-1", "tap", new JSONObject()).get();
        check(!blocked.getBoolean("success") && blocked.getString("text").contains("read-only"), "read-only mode blocks actions for agy too");
        JSONObject looked = call(A, "a-1", "observe_background", new JSONObject()).get();
        check(looked.getBoolean("success"), "observation still allowed in read-only mode");

        // ask mode: the same approval card; the answer goes back through the call's own transport.
        NativeBridge.setPhonePermission(A, "ask");
        Sink approval = call(A, "a-1", "tap", new JSONObject());
        String key = onlyKey(A);
        check(NativeBridge.state(A).getJSONArray("requests").getJSONObject(0).getString("method").equals("phone/action/requestApproval")
                && NativeBridge.replySinks.get(key) == approval && !approval.answer.isDone(), "approval card shown, call waiting on its own transport");
        NativeBridge.respond(key, new JSONObject().put("decision", "accept"));
        check(approval.get().getBoolean("success") && !NativeBridge.replySinks.containsKey(key), "accepted: executed and answered through the MCP transport");
        Sink declined = call(A, "a-1", "tap", new JSONObject());
        NativeBridge.respond(onlyKey(A), new JSONObject().put("decision", "decline"));
        check(!declined.get().getBoolean("success"), "declined: answered as cancelled");
        Sink rejected = call(A, "a-1", "tap", new JSONObject());
        NativeBridge.reject(onlyKey(A));
        check(rejected.events.equals(List.of("reject")), "a rejected card rejects through the call's transport, never Codex's");
        NativeBridge.setPhonePermission(A, "full");

        // ask_user: the system question card; the user's choice is the tool result.
        Sink question = call(A, "a-1", "ask_user", new JSONObject().put("question", "Which one?").put("options", new JSONArray().put("First").put("Second")));
        String questionKey = onlyKey(A);
        check(NativeBridge.pendingPhoneQuestions().getJSONArray("requests").length() == 1, "the question shows on the system surface");
        JSONObject busy = call(A, "a-1", "tap", new JSONObject()).get();
        check(!busy.getBoolean("success") && busy.getString("text").contains("confirmation"), "no actions while the user decides");
        NativeBridge.respond(questionKey, new JSONObject().put("optionIndex", 1));
        check(question.get().getBoolean("success"), "the answer is delivered as the tool result");

        // The turn ends with a card open and a worker running: both are told the turn stopped.
        Sink waiting = call(A, "a-1", "confirm_action", new JSONObject().put("title", "Confirm actual action").put("summary", "Review the actual details")
                .put("confirmLabel", "Confirm").put("fields", new JSONArray().put(new JSONObject().put("label", "Target").put("value", "Verified").put("style", "field"))));
        onlyKey(A);
        PhoneNativeTools.nextBlockingCall();
        started(B, "b-1");
        Sink working = call(B, "b-1", "tap", new JSONObject().put("block", true));
        check(PhoneNativeTools.entered.await(5, TimeUnit.SECONDS), "worker running");
        completed(A, "a-1", "completed");
        check(waiting.get().has("abandoned") && NativeBridge.state(A).getJSONArray("requests").length() == 0 && NativeBridge.replySinks.isEmpty(),
                "the open card of the ended turn is withdrawn and its call answered as stopped");
        check(screens.nativeCompletions.contains(A + " a-1 true"), "agy turn end reaches the dedicated screens (keep/release decided there)");
        completed(B, "b-1", "interrupted");
        check(PhoneNativeTools.interrupted.await(5, TimeUnit.SECONDS) && working.get().has("abandoned"), "an interrupted worker abandons its call instead of leaving it hanging");
        check(screens.nativeCompletions.contains(B + " b-1 false"), "a stopped agy turn is not successful for the screen lifecycle");
        JSONObject cleanup = NativeBridge.state(B).getJSONObject("cancellationCleanup");
        check(cleanup.getBoolean("complete") && cleanup.getString("turnId").equals("b-1") && !NativeBridge.state(B).has("error"),
                "a stopped agy turn carries the stop proof the screen hand-over needs (no Codex process inspection)");
        JSONObject late = call(A, "a-1", "tap", new JSONObject()).get();
        check(!late.getBoolean("success") && late.getString("text").contains("turn has stopped"), "a late call after the turn is refused");

        // ---- a refused start cancels the agy turn, never asks Codex ----
        screens.allowed = false;
        NativeBridge.inbox.clear();
        AgyAcpChat.calls.clear();
        started(A, "a-2");
        check(AgyAcpChat.calls.contains("refused " + A + " a-2") && NativeBridge.inbox.isEmpty(), "screen held by the user: the agy turn is cancelled, no Codex interrupt queued");
        JSONObject refusedCall = call(A, "a-2", "tap", new JSONObject()).get();
        check(!refusedCall.getBoolean("success"), "and its calls are refused");
        screens.allowed = true;
        completed(A, "a-2", "interrupted");

        // ---- a Codex restart leaves agy alone ----
        started(A, "a-3");
        NativeBridge.setPhonePermission(A, "ask");
        NativeBridge.setPhonePermission(CODEX, "ask");
        Sink survives = call(A, "a-3", "tap", new JSONObject());
        NativeBridge.event(new JSONObject().put("method", "turn/started").put("params", new JSONObject().put("threadId", CODEX).put("turn", new JSONObject().put("id", "c-1"))));
        CodexAppServer codex = new CodexAppServer();
        NativeBridge.phoneCall(codex, 77, params(CODEX, "c-1", "tap", new JSONObject()));
        check(NativeBridge.state(CODEX).getJSONArray("requests").length() == 1, "Codex card shown");
        // A hand-back admission ticket of an agy conversation in flight, and one of a Codex conversation.
        WorkspaceAdmissions.Ticket agyTicket = NativeBridge.admissions.queue("turn/start", B);
        agyTicket.handback = true;
        NativeBridge.admissions.beforeSend(-90, agyTicket);
        NativeBridge.admissions.beforeSend(90, NativeBridge.admissions.queue("turn/start", CODEX));
        NativeBridge.closed();
        check(NativeBridge.admissions.pending(B) == 1 && NativeBridge.admissions.pending(CODEX) == 0,
                "a Codex restart clears only Codex admission tickets; the agy hand-back ticket survives");
        NativeBridge.admissions.response(-90, false);
        check(NativeBridge.state(A).getString("activeTurnId").equals("a-3") && NativeBridge.state(A).getJSONArray("requests").length() == 1 && !survives.answer.isDone(),
                "the agy turn and its card survive a Codex restart");
        check(NativeBridge.phonePermissions.get(A).equals("ask") && !NativeBridge.phonePermissions.containsKey(CODEX), "agy permission mode kept, Codex's cleared");
        check(NativeBridge.state(CODEX).getJSONArray("requests").length() == 0, "Codex cards cleared");
        check(screens.lastKeep != null && screens.lastKeep.test(A) && !screens.lastKeep.test(CODEX), "Codex going away keeps agy screens, frees Codex ones");
        NativeBridge.respond(onlyKey(A), new JSONObject().put("decision", "accept"));
        check(survives.get().getBoolean("success"), "the agy card still answers after the Codex restart");
        completed(A, "a-3", "completed");

        // ---- archive / delete through the shared removal store, without Codex ----
        SessionRemovals.Backend backend = SessionRemovalRuntime.backend(screens);
        AgyAcpChat.calls.clear();
        NativeBridge.inbox.clear();
        check(backend.state(A) == SessionRemovals.State.ACTIVE, "live agy conversation is active");
        check(backend.family(A).contains(A) && NativeBridge.inbox.isEmpty(), "family read without Codex");
        backend.apply(A, "archive");
        check(backend.state(A) == SessionRemovals.State.ARCHIVED && AgyAcpChat.calls.contains("removed " + A + " archive"), "archived in the agy lane");
        backend.cancel(A);
        check(AgyAcpChat.calls.contains("cancelTurn " + A), "cancellation step stops the agy turn");
        backend.forget(Set.of(A));
        check(NativeBridge.agySessions.agy(A) && NativeBridge.agySessions.removal(A).equals("archive"), "an archived conversation keeps its (marked) binding");
        backend.apply(B, "delete");
        check(backend.state(B) == SessionRemovals.State.ABSENT, "deleted in the agy lane");
        backend.forget(Set.of(B));
        check(NativeBridge.agySessions.agy(B) && backend.state(B) == SessionRemovals.State.ABSENT,
                "the cleanup step keeps a deleted conversation's binding: a retry still routes it to agy, never to Codex");
        backend.finished(Set.of(B));
        check(!NativeBridge.agySessions.agy(B) && NativeBridge.agySessions.removal(B).isEmpty(), "once the removal is recorded complete the binding is forgotten (AgyAcpSessions.forget)");
        check(NativeBridge.inbox.isEmpty(), "no Codex call was queued for any agy removal step");
        check(NativeBridge.routeAgy("rpc", new JSONObject().put("op", "rpc").put("method", "thread/delete").put("params", new JSONObject().put("threadId", CODEX))) == null,
                "a Codex conversation's delete stays on the Codex path");

        NativeBridge.closed();
        NativeBridge.state.clear();
        NativeBridge.requests.clear();
        NativeBridge.phonePermissions.clear();
        System.out.println("NativeBridgeAgyPhoneTest: " + checks + " checks passed (agy MCP calls on the shared phone path, screens, restart, removal)");
    }
}
