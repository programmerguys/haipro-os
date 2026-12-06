package org.agentos.lab;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * An agy turn streamed through the production AgentViews and NativeBridge bookkeeping: the chat
 * projection ends with the user's message, the agent's text, the tool item and a completed turn,
 * exactly what the chat page reads for a Codex turn.
 */
public final class AgyAcpProjectionTest {
    private static int checks;
    private static void check(boolean ok, String what) { checks++; if (!ok) throw new AssertionError(what); }

    public static void main(String[] args) throws Exception {
        String thread = "c3c3c3c3-0000-4000-8000-000000000001";
        long now = System.currentTimeMillis() / 1000;
        AgentViews.save(new JSONObject().put("id", thread).put("name", JSONObject.NULL).put("preview", "").put("createdAt", now).put("updatedAt", now)
                .put("status", new JSONObject().put("type", "idle")).put("modelProvider", "agy").put("turns", new JSONArray()));
        AtomicInteger counter = new AtomicInteger();
        AgyAcpRuntime.Launcher launcher = (command, env, cwd) -> new FakeAcpAgent(counter);
        AgyAcpRuntime.Host host = new AgyAcpRuntime.Host() {
            public void event(JSONObject event) throws Exception { NativeBridge.agyEvent(event); AgentViews.event(event); }
            public CompletableFuture<String> permission(String t, String turn, JSONObject request) throws Exception { return NativeBridge.agyPermission(t, turn, request); }
        };
        Map<String, String> bound = new java.util.concurrent.ConcurrentHashMap<>();
        AgyAcpRuntime.Bindings bindings = new AgyAcpRuntime.Bindings() {
            public String acpSession(String t) { return bound.getOrDefault(t, ""); }
            public void bindAcpSession(String t, String s) { bound.put(t, s); }
        };
        AgyAcpRuntime runtime = new AgyAcpRuntime(launcher, AgyAcpPolicy.SYSTEM_BINARY, bindings, host, Map.of());
        JSONArray prompt = new JSONArray().put(new JSONObject().put("type", "text").put("text", "stream"));
        AgyAcpRuntime.Outcome outcome = runtime.prompt(new AgyAcpRuntime.TurnRequest(thread, "turn-stream", prompt, ComposerInput.text("stream"), "", "", "full"));
        check("completed".equals(outcome.status), "turn completed");

        JSONObject view = AgentViews.snapshot(thread);
        JSONArray turns = view.getJSONArray("turns");
        check(turns.length() == 1, "one projected turn");
        JSONObject turn = turns.getJSONObject(0);
        check(turn.getString("id").equals("turn-stream") && turn.getString("status").equals("completed"), "turn status completed: " + turn.optString("status"));
        JSONArray items = turn.getJSONArray("items");
        StringBuilder types = new StringBuilder(), text = new StringBuilder();
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.getJSONObject(i);
            types.append(item.getString("type")).append(' ');
            if (item.getString("type").equals("agentMessage")) text.append(item.optString("text"));
        }
        check(types.toString().startsWith("userMessage "), "user message first: " + types);
        check(types.toString().contains("reasoning") && types.toString().contains("mcpToolCall"), "reasoning and tool items projected: " + types);
        check(text.toString().equals("Hello worldDone."), "agent text projected: " + text);
        check("Done.".equals(AgentViews.readableTurn(thread, "turn-stream")) || AgentViews.readableTurn(thread, "turn-stream").contains("Done."), "readable reply for result.txt: " + AgentViews.readableTurn(thread, "turn-stream"));
        JSONObject state = NativeBridge.state(thread);
        check(!state.has("activeTurnId") && state.getJSONObject("completedTurn").getString("status").equals("completed"), "bridge state records the completed turn");
        check(!bound.getOrDefault(thread, "").isEmpty(), "ACP session bound to the conversation");
        restartAndCodexRestart(runtime, thread);
        runtime.close();
        System.out.println("AgyAcpProjectionTest: " + checks + " checks passed (production AgentViews + NativeBridge)");
    }

    /**
     * A broker restart leaves a saved turn in progress: it is ended as interrupted unless the runtime
     * still runs it. A Codex restart drops Codex projections but keeps agy ones (live turns included).
     */
    static void restartAndCodexRestart(AgyAcpRuntime runtime, String thread) throws Exception {
        long now = System.currentTimeMillis() / 1000;
        JSONObject user = new JSONObject().put("id", "stale-user").put("type", "userMessage").put("content", ComposerInput.text("hi"));
        AgentViews.event(new JSONObject().put("method", "turn/started").put("params", new JSONObject().put("threadId", thread)
                .put("turn", new JSONObject().put("id", "stale-turn").put("status", "inProgress").put("items", new JSONArray().put(user)))));
        JSONArray saved = AgentViews.snapshot(thread).getJSONArray("turns");
        check(AgyAcpRuntime.staleTurns(saved, "").equals(java.util.List.of("stale-turn")), "a saved in-progress turn is stale after a restart");
        check(AgyAcpRuntime.staleTurns(saved, "stale-turn").isEmpty(), "the turn the runtime still runs is not stale");
        for (String turn : AgyAcpRuntime.staleTurns(saved, runtime.activeTurn(thread)))
            AgentViews.event(AgyAcpRuntime.interrupted(thread, turn, AgyAcpRuntime.RESTARTED));
        JSONArray after = AgentViews.snapshot(thread).getJSONArray("turns");
        JSONObject last = after.getJSONObject(after.length() - 1);
        check(last.getString("id").equals("stale-turn") && last.getString("status").equals("interrupted"), "the stale turn is ended as interrupted: " + last.optString("status"));
        check(AgyAcpRuntime.staleTurns(after, "").isEmpty(), "no in-progress turn left behind");

        String codex = "c3c3c3c3-0000-4000-8000-000000000002";
        AgentViews.save(new JSONObject().put("id", codex).put("name", JSONObject.NULL).put("preview", "").put("createdAt", now).put("updatedAt", now)
                .put("status", new JSONObject().put("type", "idle")).put("turns", new JSONArray()));
        AgentViews.runtimeClosed(id -> id.equals(thread));
        check(AgentViews.snapshot(thread) != null && AgentViews.snapshot(thread).getJSONArray("turns").length() == after.length(), "a Codex restart keeps the agy projection");
        check(AgentViews.snapshot(codex) == null, "and drops the Codex one");
    }
}
