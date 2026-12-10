package org.agentos.lab;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.json.JSONArray;
import org.json.JSONObject;

/** Records which socket/control calls reached the agy lane; the production glue needs a device. */
final class AgyAcpChat {
    static final List<String> calls = new CopyOnWriteArrayList<>();
    static JSONObject yieldTo(JSONObject params) throws Exception {
        calls.add("yield " + params.optString("threadId") + " " + params.optString("expectedTurnId") + " " + params.optString("taskId"));
        return new JSONObject().put("steerMode", "boundary").put("turnId", params.optString("expectedTurnId"));
    }
    static JSONObject rpc(String method, JSONObject params) throws Exception {
        calls.add("rpc " + method + " " + params.optString("threadId"));
        return new JSONObject().put("runtime", "agy_acp").put("method", method);
    }
    static JSONObject models() throws Exception {
        calls.add("models");
        return new JSONObject().put("data", new JSONArray().put(new JSONObject().put("model", "gemini-3.8-flash")));
    }
    static void ensureView(String thread) { calls.add("ensureView " + thread); }
    static JSONObject control(String method, JSONObject params) { return null; }
    static void restoreViews() { calls.add("restoreViews"); }
    static void publishAccount() { calls.add("publishAccount"); }
    static void restartIdle() {}
    static JSONObject probe() throws Exception { throw new java.io.IOException("AGY_UNAVAILABLE"); }
    static boolean anyRunning() { return anyRunning; }
    static volatile boolean anyRunning;
    static void refused(String thread, String turn) { calls.add("refused " + thread + " " + turn); }
    static void removed(String thread, String target) throws Exception { calls.add("removed " + thread + " " + target); NativeBridge.agySessions.markRemoved(thread, target); }
    static void cancelTurn(String thread) { calls.add("cancelTurn " + thread); }
    /** Cleanup step: the projection goes; the binding stays so a retry still routes the session to agy. */
    static void forgetRemoved(String thread) throws Exception { calls.add("forgetRemoved " + thread); }
    /** After the removal is recorded complete: a deleted conversation's binding is forgotten. */
    static void forgetBinding(String thread) throws Exception {
        calls.add("forgetBinding " + thread);
        if ("delete".equals(NativeBridge.agySessions.removal(thread))) NativeBridge.agySessions.forget(thread);
    }
}
