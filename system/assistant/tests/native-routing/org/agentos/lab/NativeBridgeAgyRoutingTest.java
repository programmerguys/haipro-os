package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.CompletableFuture;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Per-conversation runtime routing in the production NativeBridge: agy-owned conversations reach the
 * agy lane, Codex conversations never do, the default connection only affects new conversations, and
 * the binding survives a broker restart.
 */
public final class NativeBridgeAgyRoutingTest {
    private static int checks;
    private static void check(boolean ok, String what) { checks++; if (!ok) throw new AssertionError(what); }
    private static JSONObject rpc(String method, String thread) throws Exception {
        JSONObject params = new JSONObject();
        if (thread != null) params.put("threadId", thread);
        return new JSONObject().put("op", "rpc").put("method", method).put("params", params);
    }

    public static void main(String[] args) throws Exception {
        File file = new File(Files.createTempDirectory("agy-routing").toFile(), "agy-acp/sessions.json");
        NativeBridge.agySessions = new AgyAcpSessions(file);
        String agy = "2b8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4a5b", codex = "3b8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4a5b";
        NativeBridge.agySessions.registerAgy(agy);
        NativeBridge.agySessions.bindAcpSession(agy, "acp-session-7");

        check(NativeBridge.runtimeFor(agy).equals("agy_acp") && NativeBridge.runtimeFor(codex).equals("codex"), "runtime per conversation");
        for (String method : new String[]{"turn/interrupt", "thread/read", "thread/resume", "thread/turns/list", "thread/goal/get", "turn/start"}) {
            AgyAcpChat.calls.clear();
            JSONObject routed = NativeBridge.routeAgy("rpc", rpc(method, agy));
            check(routed != null && routed.getString("runtime").equals("agy_acp") && AgyAcpChat.calls.equals(java.util.List.of("rpc " + method + " " + agy)), method + " for an agy conversation reaches the agy lane");
            AgyAcpChat.calls.clear();
            check(NativeBridge.routeAgy("rpc", rpc(method, codex)) == null && AgyAcpChat.calls.isEmpty(), method + " for a Codex conversation stays on Codex");
        }

        // Switching the default connection never moves an existing conversation.
        for (boolean agyDefault : new boolean[]{true, false, true}) {
            ModelConnection.agyDefault = agyDefault;
            AgyAcpChat.calls.clear();
            check(NativeBridge.routeAgy("rpc", rpc("turn/interrupt", codex)) == null, "Codex conversation stays on Codex with agy default=" + agyDefault);
            check(NativeBridge.routeAgy("rpc", rpc("turn/interrupt", agy)) != null, "agy conversation stays on agy with agy default=" + agyDefault);
        }
        // The composer catalog (no thread) follows the default connection.
        ModelConnection.agyDefault = true;
        AgyAcpChat.calls.clear();
        JSONObject models = NativeBridge.routeAgy("rpc", rpc("model/list", null));
        check(models != null && models.getJSONArray("data").getJSONObject(0).getString("model").equals("gemini-3.8-flash") && AgyAcpChat.calls.contains("models"), "agy default lists agy models");
        ModelConnection.agyDefault = false;
        check(NativeBridge.routeAgy("rpc", rpc("model/list", null)) == null, "Codex default lists Codex models");
        check(NativeBridge.routeAgy("rpc", rpc("plugin/list", null)) == null, "unrelated calls stay on Codex");
        check(NativeBridge.routeAgy("protocol", new JSONObject().put("op", "protocol")) == null, "other ops are not routed");

        // State and turn bookkeeping for agy turns.
        check(NativeBridge.routeAgy("state", new JSONObject().put("op", "state").put("threadId", codex)) == null, "Codex state stays on Codex");
        JSONObject started = new JSONObject().put("method", "turn/started").put("params", new JSONObject().put("threadId", agy)
                .put("turn", new JSONObject().put("id", "turn-1").put("status", "inProgress")));
        NativeBridge.agyEvent(started);
        JSONObject state = NativeBridge.routeAgy("state", new JSONObject().put("op", "state").put("threadId", agy));
        check(state.getBoolean("ready") && state.getString("activeTurnId").equals("turn-1") && state.getString("runtime").equals("agy_acp"), "agy state is ready without Codex");
        check(!NativeBridge.state(codex).has("activeTurnId"), "agy turn does not mark the Codex conversation active");
        check("queue".equals(state.optString("followUps")), "agy state says a follow-up is queued as the next turn");
        check("boundary".equals(state.optString("steer")), "agy state says a steer yields the turn at a safe boundary: " + state);

        // Steer while agy runs a turn: refused at once as provably not sent (never an unknown delivery), so
        // the Assistant queues the message as the conversation's next turn. agy itself is never asked.
        AgyAcpChat.calls.clear();
        try { NativeBridge.routeAgy("rpc", rpc("turn/steer", agy)); throw new AssertionError("agy steer reached a runtime"); }
        catch (NativeBridge.SteerNotSubmitted expected) { check(AgyAcpChat.calls.isEmpty(), "agy steer is refused before the agy lane"); }
        check(NativeBridge.routeAgy("rpc", rpc("turn/steer", codex)) == null, "Codex steers natively");
        // The live half of an agy steer reaches the agy lane (which checks the continuation and the turn).
        JSONObject yielded = NativeBridge.routeAgy("rpc", new JSONObject().put("op", "rpc").put("method", "turn/yield")
                .put("params", new JSONObject().put("threadId", agy).put("expectedTurnId", "turn-1").put("taskId", "123")));
        check(yielded != null && "boundary".equals(yielded.getString("steerMode")) && AgyAcpChat.calls.contains("yield " + agy + " turn-1 123"), "turn/yield reaches the agy lane");

        // A T3 turn (it streams into the projection, not through this bridge): state names it and steer queues.
        String t3 = "4b8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4a5b";
        T3EngineManager.Chat previousChat = T3EngineManager.chat;
        T3EngineManager.chat = new T3EngineManager.Chat() {
            @Override public JSONObject control(String method, JSONObject params) { return null; }
            @Override public JSONObject rpc(String method, JSONObject params) { throw new AssertionError("steer reached T3: " + method); }
            @Override public void restoreViews() {}
            @Override public String activeTurn(String thread) { return t3.equals(thread) ? "t3-turn-1" : ""; }
        };
        try {
            JSONObject t3State = NativeBridge.routeAgy("state", new JSONObject().put("op", "state").put("threadId", t3));
            check(t3State != null && t3State.getString("activeTurnId").equals("t3-turn-1") && t3State.getBoolean("ready")
                    && "queue".equals(t3State.optString("followUps")) && t3State.getString("runtime").equals(T3EngineBackend.RUNTIME), "T3 turn reported as the active turn: " + t3State);
            try { NativeBridge.routeAgy("rpc", rpc("turn/steer", t3)); throw new AssertionError("T3 steer not refused"); }
            catch (NativeBridge.SteerNotSubmitted expected) { check(true, "T3 steer queues"); }
            check("queue".equals(t3State.optString("steer")), "T3 reports queue-only steering (no observable tool boundary)");
            // Nothing on T3 is ever stopped for a steer: turn/yield is refused before reaching T3 (whose rpc would throw).
            try {
                NativeBridge.routeAgy("rpc", new JSONObject().put("op", "rpc").put("method", "turn/yield")
                        .put("params", new JSONObject().put("threadId", t3).put("expectedTurnId", "t3-turn-1").put("taskId", "124")));
                throw new AssertionError("T3 yield not refused");
            } catch (java.io.IOException refused) { check("STEER_QUEUE_ONLY".equals(refused.getMessage()), "T3 yield refused as STEER_QUEUE_ONLY: " + refused.getMessage()); }
            check(NativeBridge.routeAgy("state", new JSONObject().put("op", "state").put("threadId", codex)) == null, "an idle Codex conversation is not T3's");
        } finally { T3EngineManager.chat = previousChat; }

        // Permission requests use the existing approval card and are answered through respond.
        CompletableFuture<String> answer = NativeBridge.agyPermission(agy, "turn-1", new JSONObject().put("toolCall", new JSONObject().put("title", "Edit notes.md")));
        JSONArray pending = NativeBridge.state(agy).getJSONArray("requests");
        check(pending.length() == 1, "one pending request for the agy conversation");
        JSONObject card = pending.getJSONObject(0);
        check(card.getString("method").equals("phone/action/requestApproval") && card.getJSONObject("params").getString("reason").contains("Edit notes.md")
                && card.getJSONObject("params").getString("turnId").equals("turn-1"), "approval card shape: " + card);
        check(NativeBridge.state(codex).getJSONArray("requests").length() == 0, "the card is not shown in another conversation");
        String key = card.getString("key");
        try { NativeBridge.routeAgy("respond", new JSONObject().put("op", "respond").put("key", key).put("response", new JSONObject().put("decision", "always"))); throw new AssertionError("invalid decision"); }
        catch (IOException expected) { check(!answer.isDone(), "an undisplayed decision is refused and the question stays"); }
        check(NativeBridge.routeAgy("respond", new JSONObject().put("op", "respond").put("key", "unknown-key").put("response", new JSONObject())) == null, "unknown keys go to the Codex path");
        NativeBridge.routeAgy("respond", new JSONObject().put("op", "respond").put("key", key).put("response", new JSONObject().put("decision", "accept")));
        check("accept".equals(answer.getNow("")) && NativeBridge.state(agy).getJSONArray("requests").length() == 0, "answer delivered once and consumed");

        CompletableFuture<String> rejected = NativeBridge.agyPermission(agy, "turn-1", new JSONObject());
        String rejectKey = NativeBridge.state(agy).getJSONArray("requests").getJSONObject(0).getString("key");
        NativeBridge.routeAgy("reject", new JSONObject().put("op", "reject").put("key", rejectKey));
        check("cancel".equals(rejected.getNow("")), "reject cancels the agy question");

        // A Codex restart leaves agy turns and questions alone, and clears Codex state.
        CompletableFuture<String> survives = NativeBridge.agyPermission(agy, "turn-1", new JSONObject());
        NativeBridge.state.computeIfAbsent(codex, k -> new JSONObject()).put("activeTurnId", "codex-turn");
        NativeBridge.closed();
        check(!NativeBridge.state.containsKey(codex), "Codex state cleared on Codex restart");
        check(NativeBridge.state(agy).optString("activeTurnId").equals("turn-1") && NativeBridge.state(agy).getJSONArray("requests").length() == 1, "agy turn and question survive a Codex restart");

        // turn/completed ends the turn and cancels its unanswered questions.
        NativeBridge.agyEvent(new JSONObject().put("method", "turn/completed").put("params", new JSONObject().put("threadId", agy)
                .put("turn", new JSONObject().put("id", "turn-1").put("status", "failed").put("error", new JSONObject().put("message", "AGY_SIGN_IN_REQUIRED")))));
        JSONObject ended = NativeBridge.state(agy);
        check(!ended.has("activeTurnId") && ended.getJSONObject("completedTurn").getString("status").equals("failed") && ended.getString("error").equals("AGY_SIGN_IN_REQUIRED"), "completed turn recorded");
        check("cancel".equals(survives.getNow("")) && ended.getJSONArray("requests").length() == 0, "unanswered questions of the ended turn are cancelled");

        // P2: a question withdrawn by the runtime (turn stopped as it was shown) takes its card with it.
        CompletableFuture<String> withdrawn = NativeBridge.agyPermission(agy, "turn-2", new JSONObject());
        check(NativeBridge.state(agy).getJSONArray("requests").length() == 1, "card shown");
        withdrawn.complete("cancel");
        check(NativeBridge.state(agy).getJSONArray("requests").length() == 0 && NativeBridge.agyAnswers.isEmpty(), "a withdrawn question leaves no card behind");

        // P1: unreadable ownership never routes a conversation to Codex (fail-closed).
        File damaged = new File(file.getParentFile(), "damaged.json");
        Files.write(damaged.toPath(), "{broken".getBytes("UTF-8"));
        AgyAcpSessions good = NativeBridge.agySessions;
        NativeBridge.agySessions = new AgyAcpSessions(damaged);
        for (String thread : new String[]{agy, codex}) {
            try { NativeBridge.routeAgy("rpc", rpc("turn/interrupt", thread)); throw new AssertionError("routed while unreadable"); }
            catch (IOException expected) { check("AGY_SESSIONS_UNREADABLE".equals(expected.getMessage()), "rpc refused, not sent to Codex: " + expected.getMessage()); }
            try { NativeBridge.routeAgy("state", new JSONObject().put("op", "state").put("threadId", thread)); throw new AssertionError("state while unreadable"); }
            catch (IOException expected) { check("AGY_SESSIONS_UNREADABLE".equals(expected.getMessage()), "state refused while unreadable"); }
            try { NativeBridge.runtimeFor(thread); throw new AssertionError("runtimeFor while unreadable"); }
            catch (IOException expected) { check(true, "runtimeFor fails closed"); }
        }
        check(NativeBridge.routeAgy("rpc", rpc("plugin/list", null)) == null, "calls without a conversation still work");
        NativeBridge.state.computeIfAbsent(codex, k -> new JSONObject()).put("activeTurnId", "maybe-agy");
        NativeBridge.closed();
        check(NativeBridge.state.containsKey(codex), "a Codex restart keeps state whose owner cannot be read");
        NativeBridge.state.remove(codex);
        NativeBridge.agySessions = good;

        // A broker restart reads the same bindings.
        NativeBridge.agySessions = new AgyAcpSessions(file);
        check(NativeBridge.runtimeFor(agy).equals("agy_acp") && NativeBridge.agySessions.acpSession(agy).equals("acp-session-7"), "Taku ↔ ACP session binding persisted");
        check(NativeBridge.routeAgy("rpc", rpc("turn/interrupt", agy)) != null && NativeBridge.routeAgy("rpc", rpc("turn/interrupt", codex)) == null, "routing after restart");
        NativeBridge.closed();
        NativeBridge.state.clear();
        NativeBridge.requests.clear();
        NativeBridge.agySessions = new AgyAcpSessions(new File(file.getParentFile(), "unused.json"));
        System.out.println("NativeBridgeAgyRoutingTest: " + checks + " checks passed (production routing; agy lane recorded)");
    }
}
