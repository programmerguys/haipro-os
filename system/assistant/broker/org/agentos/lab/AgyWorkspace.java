package org.agentos.lab;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The direct agy lane's side of background-screen control, so a direct agy conversation's screen
 * behaves like a Codex one: stopping its turn when the user takes over or pauses
 * ({@link WorkspaceControl#stopExecution}), the "no process still acting" proof, and the turn a
 * workspace interaction starts (returnAndResume after a hand-over, or a message to the screen's task).
 * That turn takes the same admission ticket a Codex {@code turn/start} gets, so the dedicated-screen
 * ledger admits it (a handback included) exactly as it would a Codex one. Codex is never asked.
 */
final class AgyWorkspace {
    private AgyWorkspace() {}

    /** Ids for admission tickets that never collide with Codex request ids (positive). */
    private static final AtomicInteger IDS = new AtomicInteger();

    /** True for a direct agy conversation. Throws when ownership cannot be read (never guesses Codex). */
    static boolean owns(String thread) throws IOException { return NativeBridge.agySessions.agy(thread); }

    /** Stops [thread]'s running agy turn (the user took the screen over or paused it). */
    static void interrupt(String thread, String turn) { AgyAcpChat.interrupt(thread, turn); }

    /**
     * The process proof {@link WorkspaceControl#requireQuiescent} needs: agy runs phone actions only
     * through the broker (tracked as phone workers), so with no agy turn running nothing else acts.
     */
    static JSONObject proof(String thread) throws Exception {
        boolean running = AgyAcpChat.running(thread);
        return new JSONObject().put("verified", true).put("complete", !running)
                .put("reason", running ? "agy-turn-running" : "agy-acp-idle").put("observedAt", System.currentTimeMillis());
    }

    /** The model readiness a workspace interaction checks first (no Codex): the agy lane and its model. */
    static JSONObject preflight(String thread) throws Exception {
        SystemAi.requireEnabled();
        if (!AgyGemini.installed()) throw new IOException("WORKSPACE_MODEL_UNAVAILABLE");
        String model = "";
        try { model = ModelConnection.settings().optString("model"); } catch (Exception unavailable) { }
        return new JSONObject().put("model", model).put("provider", "agy").put("systemRevision", SystemAi.config().getLong("revision"));
    }

    /**
     * Starts the workspace interaction's turn on agy. A running turn cannot be steered over ACP, so a
     * message while one runs is refused ({@code WORKSPACE_RUNTIME_BUSY}). The future completes with
     * {@code {turn:{id}}} once the turn started, as a Codex {@code turn/start} answer does.
     */
    static WorkspaceExecution.Dispatch dispatch(String requestId, JSONObject params, boolean handback, NativeBridge.Call.Guard guard) throws Exception {
        String thread = params.getString("threadId");
        if (params.has("expectedTurnId") || AgyAcpChat.running(thread)) throw new IOException("WORKSPACE_RUNTIME_BUSY");
        guard.check();
        WorkspaceAdmissions.Ticket ticket = NativeBridge.admissions.queue("turn/start", thread, requestId);
        if (ticket != null) ticket.handback = handback;
        int id = -IDS.incrementAndGet();
        NativeBridge.admissions.beforeSend(id, ticket);
        String turnId = UUID.randomUUID().toString();
        JSONArray input = new JSONArray(params.getJSONArray("input").toString());
        JSONObject context = params.optJSONObject("additionalContext");
        JSONObject guidance = context == null ? null : context.optJSONObject("taku-workspace-interaction");
        if (guidance != null) input.put(new JSONObject().put("type", "text").put("text", guidance.optString("value")));
        CompletableFuture<JSONObject> started = AgyAcpChat.startTurn(thread, turnId, input, params.optString("model"));
        boolean[] answered = {false};
        CompletableFuture<JSONObject> result = started.whenComplete((value, failure) -> {
            synchronized (answered) { if (answered[0]) return; answered[0] = true; }
            NativeBridge.admissions.response(id, failure == null);
        });
        return new WorkspaceExecution.Dispatch() {
            public CompletableFuture<JSONObject> result() { return result; }
            public boolean definitelyRejected() { return result.isCompletedExceptionally(); }
        };
    }
}
