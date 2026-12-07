package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * The conversation runtime behind {@code sessions/create|send|stop|rename|archive|unarchive|delete}
 * ({@link SessionDirectory.Actuator}), on exactly the paths the conversation list and composer use:
 *
 * <ul>
 *   <li>create and rename: an {@code agent_control} task ({@code thread/start}, {@code thread/name/set}) answered by the
 *       broker's own control loop, which serves agy and Codex conversations alike and keeps serving while turns run;
 *   <li>send: an ordinary chat task ({@code request.json}, {@code state.json}, {@code ready}) in that conversation, run
 *       on its lane after its current turn: queued, never waited on, so a caller's own turn cannot block on it;
 *   <li>stop: the native {@code turn/interrupt} (agy's lane or Codex) plus the {@code cancel} marker on tasks that
 *       have not started, which both runtimes honour before a turn;
 *   <li>archive and delete: the shared removal store ({@link SessionRemovalRuntime}); unarchive: Codex's
 *       {@code thread/unarchive}, or clearing agy's archive mark, then the conversation is listed again.
 * </ul>
 */
final class BrokerSessionActuator implements SessionDirectory.Actuator {
    /** The open-access call waits 45 s for the whole answer. */
    static final long CONTROL_WAIT_MS = 35_000;
    /** Newest task directories looked at when counting or cancelling a conversation's waiting tasks. */
    static final int TASK_SCAN = 400;
    static final String FOREGROUND = "HaiPro Sessions";
    private long last;

    @Override public String create() throws Exception {
        JSONObject result = control("thread/start", new JSONObject());
        JSONObject thread = result.optJSONObject("thread");
        String id = thread == null ? "" : thread.optString("id");
        if (!id.matches("[a-f0-9-]{36}")) throw new IOException("SESSIONS_CREATE_FAILED");
        return id;
    }

    @Override public void rename(String sessionId, String title) throws Exception {
        control("thread/name/set", new JSONObject().put("threadId", sessionId).put("name", title));
        // The control loop locks it too; repeated here so the lock never depends on which runtime answered.
        ThreadActivity.titleSetByUser(sessionId);
    }

    @Override public JSONObject remove(String sessionId, String target) throws Exception {
        // T3-owned conversations are removed on their own engine (archived there, unrouted here).
        if (T3EngineManager.ownedByT3(sessionId)) {
            T3EngineManager.chatRpc("delete".equals(target) ? "thread/delete" : "thread/archive", new JSONObject().put("threadId", sessionId));
            return new JSONObject().put("threadId", sessionId).put("target", target).put("state", "completed").put("runtime", T3EngineBackend.RUNTIME);
        }
        return SessionRemovalRuntime.submit(sessionId, target);
    }

    @Override public void unarchive(String sessionId) throws Exception {
        if (SessionRemovalRuntime.pending(sessionId)) throw new IOException("SESSIONS_REMOVAL_PENDING");
        if (NativeBridge.agySessions.agy(sessionId)) {
            NativeBridge.agySessions.restoreArchived(sessionId);
            AgentViews.threadAvailability(sessionId, "current");
            AgyAcpChat.ensureView(sessionId);
        } else {
            nativeCall("thread/unarchive", new JSONObject().put("threadId", sessionId));
            AgentViews.threadAvailability(sessionId, "current");
        }
    }

    @Override public String activeTurn(String sessionId) throws Exception {
        if (T3EngineManager.ownedByT3(sessionId)) return T3EngineManager.chatActiveTurn(sessionId);
        return NativeBridge.state(sessionId).optString("activeTurnId");
    }

    @Override public void interrupt(String sessionId, String turnId) throws Exception {
        if (T3EngineManager.ownedByT3(sessionId)) {
            T3EngineManager.chatRpc("turn/interrupt", new JSONObject().put("threadId", sessionId).put("turnId", turnId));
            return;
        }
        if (NativeBridge.agySessions.agy(sessionId)) {
            AgyAcpChat.rpc("turn/interrupt", new JSONObject().put("threadId", sessionId).put("turnId", turnId));
            return;
        }
        // As the stop button does: an active goal pauses first, so it does not start the next turn by itself.
        JSONObject goal = NativeBridge.state(sessionId).optJSONObject("goal");
        if (goal != null && "active".equals(goal.optString("status")))
            nativeCall("thread/goal/set", new JSONObject().put("threadId", sessionId).put("status", "paused").put("origin", "user"));
        nativeCall("turn/interrupt", new JSONObject().put("threadId", sessionId).put("turnId", turnId));
    }

    @Override public String queue(String sessionId, String text, String model) throws Exception {
        File directory = allocate();
        String id = directory.getName();
        JSONObject request = new JSONObject().put("id", id).put("prompt", text).put("foreground", FOREGROUND).put("screenshot", "")
                .put("createdAt", System.currentTimeMillis()).put("conversationId", sessionId)
                .put("includeScreenshot", false).put("responseStyle", "concise").put("sessionSend", true);
        if (!model.isEmpty()) request.put("model", model);
        TaskBroker.write(new File(directory, "request.json"), request.toString());
        TaskBroker.state(directory, request, "queued", "Queued for background execution");
        TaskBroker.write(new File(directory, "ready"), "1");
        TaskBroker.WAKE.post();
        return id;
    }

    @Override public int cancelQueued(String sessionId) throws Exception {
        int cancelled = 0;
        for (File directory : recentTasks()) {
            JSONObject request = waiting(directory, sessionId);
            if (request == null || new File(directory, "cancel").exists()) continue;
            TaskBroker.write(new File(directory, "cancel"), "1");
            cancelled++;
        }
        return cancelled;
    }

    @Override public int pendingSends(String sessionId) throws Exception {
        int pending = 0;
        for (File directory : recentTasks()) {
            JSONObject request = waiting(directory, sessionId);
            if (request != null && request.optBoolean("sessionSend") && !new File(directory, "cancel").exists()) pending++;
        }
        return pending;
    }

    /** A chat task of [sessionId] that is ready but has neither started nor finished; null otherwise. */
    private static JSONObject waiting(File directory, String sessionId) {
        try {
            if (!new File(directory, "ready").exists() || new File(directory, "done").exists()) return null;
            JSONObject request = new JSONObject(TaskBroker.read(new File(directory, "request.json")));
            if (!sessionId.equals(request.optString("conversationId")) || request.has("kind")) return null;
            JSONObject state = new JSONObject(TaskBroker.read(new File(directory, "state.json")));
            return "queued".equals(state.optString("state")) ? request : null;
        } catch (Exception unreadable) {
            return null;
        }
    }

    private static File[] recentTasks() {
        File[] all = TaskBroker.TASKS.listFiles(File::isDirectory);
        if (all == null) return new File[0];
        Arrays.sort(all, Comparator.comparing(File::getName).reversed());
        return all.length > TASK_SCAN ? Arrays.copyOf(all, TASK_SCAN) : all;
    }

    /** A fresh task directory named like every other task (a millisecond clock value); mkdir is the reservation. */
    private synchronized File allocate() throws IOException {
        long candidate = Math.max(System.currentTimeMillis(), last + 1);
        for (int attempt = 0; attempt < 10_000; attempt++, candidate++) {
            File directory = new File(TaskBroker.TASKS, Long.toString(candidate));
            if (directory.mkdir()) { last = candidate; return directory; }
        }
        throw new IOException("Could not create a task in the existing queue");
    }

    /** One {@code agent_control} call through the broker's control loop, as the app's TaskRequests.control makes it. */
    private JSONObject control(String method, JSONObject params) throws Exception {
        File directory = allocate();
        String id = directory.getName();
        JSONObject request = new JSONObject().put("id", id).put("kind", "agent_control").put("prompt", "").put("method", method).put("params", params);
        TaskBroker.write(new File(directory, "request.json"), request.toString());
        TaskBroker.write(new File(directory, "state.json"), new JSONObject().put("id", id).put("state", "queued").put("prompt", "").put("message", "").toString());
        TaskBroker.write(new File(directory, "ready"), "1");
        TaskBroker.WAKE.post();
        File response = new File(directory, "response.json");
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CONTROL_WAIT_MS);
        while (!response.isFile() || !new File(directory, "done").exists()) {
            if (System.nanoTime() > deadline) throw new IOException("SESSIONS_CONTROL_TIMEOUT");
            Thread.sleep(60);
        }
        JSONObject answer = new JSONObject(TaskBroker.read(response));
        if (!answer.optBoolean("ok")) throw new IOException("SESSIONS_CONTROL_FAILED");
        JSONObject result = answer.optJSONObject("result");
        return result == null ? new JSONObject() : result;
    }

    /** One native call on the Codex connection, as the socket's {@code rpc} operation makes it. */
    private static JSONObject nativeCall(String method, JSONObject params) throws Exception {
        NativeBridge.Call call = new NativeBridge.Call(method, params);
        if (!NativeBridge.enqueue(call)) throw new IOException("SESSIONS_RUNTIME_BUSY");
        return call.result.get(40, TimeUnit.SECONDS);
    }
}
