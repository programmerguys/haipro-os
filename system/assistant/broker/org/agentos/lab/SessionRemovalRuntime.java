package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.*;
import org.json.*;

/** GUI, content calls and native callers share this removal store and its result semantics. */
final class SessionRemovalRuntime {
    private static volatile SessionRemovals store;

    static synchronized void initialize() throws Exception {
        if (store != null) return;
        DedicatedScreens screens = DedicatedScreensOnDevice.shared();
        SessionRemovals value = new SessionRemovals(new File("/data/local/agentos/session-removals"), backend(screens),
                message -> android.util.Log.w("TakuSessionRemovals", message));
        screens.removalFence(value::pending);
        NativeBridge.agySessions.removalFence(value::pending);
        store = value;
    }
    /** The removal steps for Codex and direct agy conversations (package-visible for host tests). */
    static SessionRemovals.Backend backend(DedicatedScreens screens) {
        return new SessionRemovals.Backend() {
            // Direct agy conversations take the same steps without Codex: no Codex sub-agents,
            // their archive/delete state is kept in AgyAcpSessions, and their agy session,
            // turn and tool grants are ended by the agy lane. Unreadable ownership fails the
            // attempt (retried later) instead of asking Codex about an agy conversation.
            public Set<String> family(String root) throws Exception {
                Set<String> result = screens.removalFamily(root);
                if (agy(root)) return result;
                result.addAll(PhoneSubAgents.gone(NativeBridge::askCleanupCodex, root));
                result.addAll(screens.removalFamily(root));
                return result;
            }
            public JSONArray resources(Set<String> sessions) throws Exception { return screens.removalResources(sessions); }
            public SessionRemovals.State state(String root) throws Exception {
                SessionRemovals.State result = agy(root) ? agyState(root) : PhoneSubAgents.removalState(NativeBridge::askCleanupCodex, root);
                if (result == SessionRemovals.State.ARCHIVED) NativeBridge.threadAvailability(root, "archived");
                return result;
            }
            public void apply(String root, String target) throws Exception {
                if (agy(root)) AgyAcpChat.removed(root, target);
                else NativeBridge.askCleanupCodex("thread/" + target, new JSONObject().put("threadId", root));
                NativeBridge.threadAvailability(root, target.equals("delete") ? "deleted" : "archived");
                ProactiveEvents.purgeShared(root);
            }
            public void cancel(String session) throws Exception {
                if (agy(session)) AgyAcpChat.cancelTurn(session);
                screens.removalCancelled(session); NativeBridge.cancelRemovedSession(session); AgentViews.remove(session);
            }
            public void cleanup(JSONObject resource) throws Exception { screens.cleanupRemoval(resource); }
            public void forget(Set<String> sessions) throws Exception {
                screens.forgetRemoved(sessions);
                // Projections first; the agy binding stays so a retry still routes these sessions to agy.
                for (String session : sessions) if (agy(session)) AgyAcpChat.forgetRemoved(session);
            }
            public void finished(Set<String> sessions) throws Exception {
                // Only once the removal is recorded complete: a deleted conversation's binding is dropped.
                for (String session : sessions) if (agy(session)) AgyAcpChat.forgetBinding(session);
            }
        };
    }

    private static boolean agy(String session) throws Exception { return NativeBridge.agySessions.agy(session); }
    static SessionRemovals.State agyState(String root) throws Exception {
        String removal = NativeBridge.agySessions.removal(root);
        return removal.equals("delete") ? SessionRemovals.State.ABSENT
                : removal.equals("archive") ? SessionRemovals.State.ARCHIVED : SessionRemovals.State.ACTIVE;
    }
    private static SessionRemovals shared() throws Exception {
        SessionRemovals value = store;
        if (value == null) { initialize(); value = store; }
        return value;
    }
    static boolean pending(String session) { SessionRemovals value = store; return value != null && value.pending(session); }
    static JSONObject submit(String root, String target) throws Exception { return shared().submit(root, target); }
    static JSONObject control(JSONObject input) throws Exception {
        String action = input.optString("action", "list");
        if (action.equals("list")) return shared().list();
        if (action.equals("get")) return shared().query(input.getString("threadId"), input.optString("requestId"));
        if (action.equals("submit")) return submit(input.getString("threadId"), input.getString("target"));
        throw new IOException("UNKNOWN_SESSION_REMOVAL_ACTION");
    }
    static void filter(JSONObject result) throws Exception {
        JSONArray source = result.optJSONArray("data"); if (source == null) return;
        JSONArray visible = new JSONArray();
        for (int i = 0; i < source.length(); i++) {
            JSONObject thread = source.getJSONObject(i);
            if (!pending(thread.getString("id"))) visible.put(thread);
        }
        result.put("data", visible);
    }
}
