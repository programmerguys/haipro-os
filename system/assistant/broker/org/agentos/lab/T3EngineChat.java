package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The broker side of T3-owned conversations: the same three routing points agy uses, asked first and
 * answering only for conversations {@link T3EngineManager} owns (or, for {@code thread/start}, while the
 * engine switch is {@code t3}). With the switch at its {@code agy} default and no T3-owned conversation,
 * every entry point here returns null / false at once and the existing agy and Codex paths run unchanged.
 *
 * <ul>
 *   <li>{@link #turn} + {@link #run}: a chat task of a T3 conversation, on its own lane
 *       ({@link TaskBroker#T3_LANES}), streamed into the conversation projection ({@link AgentViews}) as the
 *       native {@code turn/started}, {@code item/agentMessage/delta}, {@code item/completed} and
 *       {@code turn/completed} notifications the chat page and the Task view already render.</li>
 *   <li>{@link #control}: {@code agent_control} calls ({@code thread/start}, {@code thread/read},
 *       {@code thread/name/set}, {@code harness/read}).</li>
 *   <li>{@link #rpc}: the chat page's native calls ({@code turn/interrupt}, {@code thread/read|resume},
 *       {@code thread/turns/list}, {@code thread/name/set}, {@code thread/archive|delete}).</li>
 * </ul>
 *
 * Anything else on a T3 conversation answers {@code T3_ENGINE_UNSUPPORTED}: it never falls through to Codex.
 *
 * <p>The main single chat ({@link T3EngineManager#mirrors}) is not a T3 conversation: it stays the agy (or
 * Codex) conversation it was created as, and only its chat turns come here while the switch is {@code t3}.
 * Its reads, renames and removal keep going to that runtime, which serves the same projection these turns
 * stream into; only a running T3 turn's interrupt is answered here.
 */
final class T3EngineChat {
    private T3EngineChat() {}

    /** What TaskBroker installs as {@link T3EngineManager#chat}. */
    static final T3EngineManager.Chat HOOK = new T3EngineManager.Chat() {
        @Override public JSONObject control(String method, JSONObject params) throws Exception { return T3EngineChat.control(method, params); }
        @Override public JSONObject rpc(String method, JSONObject params) throws Exception { return T3EngineChat.rpc(method, params); }
        @Override public void restoreViews() { T3EngineChat.restoreViews(); }
        @Override public String activeTurn(String thread) { return T3EngineChat.activeTurn(thread); }
        @Override public JSONObject handback(String thread) { return T3EngineChat.handback(thread); }
    };

    static final String RUNTIME_LABEL = "Local T3 Engine";
    /** Per conversation: the stop flag of its running turn. */
    private static final Map<String, AtomicBoolean> ACTIVE = new ConcurrentHashMap<>();
    /** Per conversation: the id of its running turn. */
    private static final Map<String, String> TURNS = new ConcurrentHashMap<>();

    /** The running turn of a T3 conversation, or empty. */
    static String activeTurn(String thread) { return TURNS.getOrDefault(thread, ""); }

    private static T3EngineManager manager() throws IOException {
        T3EngineManager value = T3EngineManager.shared();
        if (value == null) throw new IOException("ENGINE_UNAVAILABLE");
        return value;
    }

    // ---- routing points ---------------------------------------------------------------------------

    /** True while a T3 turn of [thread] runs (the main chat may already be routed back to agy). */
    static boolean busy(String thread) { return ACTIVE.containsKey(thread); }

    static boolean anyBusy() { return !ACTIVE.isEmpty(); }

    /**
     * The request of [dir] when it is a chat turn that runs on T3: a T3-owned conversation, or the main single
     * chat while it is mirrored to T3. Null for everything else.
     */
    static JSONObject turn(File dir) {
        if (T3EngineManager.shared() == null) return null;
        try {
            JSONObject r = new JSONObject(TaskBroker.read(new File(dir, "request.json")));
            if ("agent_control".equals(r.optString("kind")) || !r.has("conversationId")) return null;
            return T3EngineManager.routedToT3(r.optString("conversationId")) ? r : null;
        } catch (Exception unreadable) {
            return null;
        }
    }

    /** {@code agent_control}: null means "not a T3 call". */
    static JSONObject control(String method, JSONObject params) throws Exception {
        if (params == null) params = new JSONObject();
        if ("thread/start".equals(method)) return T3EngineManager.t3Active() ? createThread() : null;
        String thread = params.optString("threadId");
        if (!T3EngineManager.ownedByT3(thread)) return null;
        switch (method) {
            case "thread/read": {
                JSONObject view = view(thread);
                if (view == null) return new JSONObject().put("threadUnavailable", true);
                JSONArray turns = view.optJSONArray("turns");
                return new JSONObject().put("threadId", thread).put("loaded", true).put("runtime", T3EngineBackend.RUNTIME)
                        .put("freshEmpty", turns != null && turns.length() == 0).put("thread", view);
            }
            case "thread/name/set": {
                rename(thread, params.optString("name"));
                ThreadActivity.titleSetByUser(thread);
                return new JSONObject().put("threadId", thread).put("loaded", true).put("thread", AgentViews.snapshot(thread));
            }
            case "harness/read": case "harness/refresh":
                return HarnessContext.read(thread, RUNTIME_LABEL).put("threadId", thread);
            default:
                throw new IOException("T3_ENGINE_UNSUPPORTED");
        }
    }

    /** Native calls on a T3-owned conversation; null when [params] names none. */
    static JSONObject rpc(String method, JSONObject params) throws Exception {
        String thread = params == null ? "" : params.optString("threadId");
        if (!T3EngineManager.ownedByT3(thread)) {
            // The main chat's running T3 turn (even after a switch back to agy): only its stop is ours.
            AtomicBoolean running = "turn/interrupt".equals(method) && !thread.isEmpty() ? ACTIVE.get(thread) : null;
            if (running == null) return null;
            running.set(true);
            AgentViews.interruptReply(thread, params.optString("turnId"));
            return new JSONObject();
        }
        switch (method) {
            case "turn/interrupt": {
                AtomicBoolean stop = ACTIVE.get(thread);
                if (stop == null) throw new IOException("no active turn to interrupt");
                stop.set(true);
                AgentViews.interruptReply(thread, params.optString("turnId"));
                return new JSONObject();
            }
            case "thread/read": case "thread/resume": {
                JSONObject view = view(thread);
                if (view == null) throw new IOException("thread not found: " + thread);
                return new JSONObject().put("thread", view);
            }
            case "thread/turns/list": {
                JSONObject view = view(thread);
                if (view == null) throw new IOException("thread not found: " + thread);
                return new JSONObject().put("data", view.optJSONArray("turns")).put("nextCursor", JSONObject.NULL);
            }
            case "thread/name/set": {
                rename(thread, params.optString("name"));
                ThreadActivity.titleSetByUser(thread);
                return new JSONObject();
            }
            case "thread/archive": case "thread/delete":
                remove(thread, method.equals("thread/delete") ? "delete" : "archive");
                return new JSONObject();
            case "thread/goal/get": return new JSONObject().put("goal", JSONObject.NULL);
            case "thread/queue/list": return new JSONObject().put("data", new JSONArray());
            default: throw new IOException("T3_ENGINE_UNSUPPORTED");
        }
    }

    /** What T3 said on the mirrored main chat that the engine running it now has not seen; null when nothing. */
    static JSONObject handback(String thread) {
        T3EngineManager value = T3EngineManager.shared();
        if (value == null || value.mirrorTurns(thread).isEmpty()) return null;
        try {
            JSONObject view = AgentViews.snapshot(thread);
            return view == null ? null : value.handback(thread, view.optJSONArray("turns"));
        } catch (Exception unreadable) {
            System.err.println("t3 handback unavailable: " + unreadable.getClass().getSimpleName());
            return null;
        }
    }

    /** All live T3 conversations back in the projection, so the conversation list includes them. */
    static void restoreViews() {
        T3EngineManager value = T3EngineManager.shared();
        if (value == null) return;
        for (String thread : value.ownedThreads()) {
            try { view(thread); } catch (Exception unreadable) { System.err.println("t3 conversation not restored: " + unreadable.getClass().getSimpleName()); }
        }
    }

    // ---- conversations ------------------------------------------------------------------------------

    /** {@code thread/start} while the switch is {@code t3}: a T3-owned conversation; its T3 thread is made by the first turn. */
    static JSONObject createThread() throws Exception {
        String id = UUID.randomUUID().toString();
        manager().register(id);
        long now = System.currentTimeMillis() / 1000;
        JSONObject thread = new JSONObject().put("id", id).put("name", JSONObject.NULL).put("preview", "")
                .put("createdAt", now).put("updatedAt", now).put("status", new JSONObject().put("type", "idle"))
                .put("model", "").put("modelProvider", "t3").put("source", "haipro-t3-engine").put("turns", new JSONArray());
        AgentViews.save(thread);
        return new JSONObject().put("thread", AgentViews.snapshot(id)).put("model", "").put("modelProvider", "t3").put("runtime", T3EngineBackend.RUNTIME);
    }

    /** The conversation's projection, restored from its saved file after a broker restart; null when gone. */
    static JSONObject view(String thread) throws Exception {
        JSONObject live = AgentViews.snapshot(thread);
        if (live != null) return live;
        File saved = new File(AgentViews.ROOT, thread + ".json");
        if (!saved.isFile()) return null;
        JSONObject view = new JSONObject(TaskBroker.read(saved));
        if (!thread.equals(view.optString("id"))) return null;
        AgentViews.save(view);
        // A turn a broker restart left in progress will never finish here: end it as interrupted.
        JSONArray turns = view.optJSONArray("turns");
        if (turns != null && !ACTIVE.containsKey(thread)) for (int i = 0; i < turns.length(); i++) {
            JSONObject turn = turns.optJSONObject(i);
            if (turn != null && "inProgress".equals(turn.optString("status")))
                AgentViews.event(AgyAcpRuntime.interrupted(thread, turn.optString("id"), AgyAcpRuntime.RESTARTED));
        }
        return AgentViews.snapshot(thread);
    }

    private static void rename(String thread, String name) throws Exception {
        String title = name == null ? "" : name.trim();
        if (title.isEmpty() || title.length() > 120) throw new IOException("Invalid conversation title");
        JSONObject view = view(thread);
        if (view == null) throw new IOException("THREAD_UNAVAILABLE");
        view.put("name", title).put("updatedAt", System.currentTimeMillis() / 1000);
        AgentViews.saveMetadata(view);
        String bound = manager().t3Thread(thread);
        // The local title is the user's; the T3 copy follows it when that CLI can rename.
        if (!bound.isEmpty()) {
            try { manager().backend.rename(bound, title); }
            catch (IOException notMirrored) { System.err.println("t3 rename not mirrored: " + notMirrored.getMessage()); }
        }
    }

    private static void remove(String thread, String target) throws Exception {
        AtomicBoolean stop = ACTIVE.get(thread);
        if (stop != null) stop.set(true);
        String bound = manager().t3Thread(thread);
        if (!bound.isEmpty()) {
            try { manager().backend.archive(bound); }
            catch (IOException notMirrored) { System.err.println("t3 archive not mirrored: " + notMirrored.getMessage()); }
        }
        manager().markRemoved(thread, target);
        AgentViews.remove(thread);
    }

    // ---- one chat turn ------------------------------------------------------------------------------

    /** A chat task of a T3-owned conversation or the mirrored main chat, run to its terminal state (state.json, result.txt, done). */
    static void run(File directory, JSONObject request) throws Exception {
        String thread = request.getString("conversationId");
        if (new File(directory, "cancel").exists()) { end(directory, request, "cancelled", "Cancelled before execution."); return; }
        T3EngineManager engine = manager();
        String turnId = UUID.randomUUID().toString();
        String prompt = request.optString("prompt");
        JSONObject before = view(thread);
        // The conversation as it stood before this turn: the main chat's recap of what agy said comes from it.
        JSONArray turns = before == null ? null : before.optJSONArray("turns");
        JSONArray history = turns == null ? new JSONArray() : new JSONArray(turns.toString());
        TaskBroker.write(new File(directory, "runtime-info.json"), new JSONObject().put("taskId", request.getString("id"))
                .put("threadId", thread).put("conversationId", thread).put("turnId", turnId).put("runtime", T3EngineBackend.RUNTIME)
                .put("turnStarted", true).toString());
        TaskBroker.state(directory, request, "running", "Taku is working. You can continue using your phone.");
        // The conversation shows the message's images (a picked photo, the side-key screenshot) like any other
        // runtime's: the projection keeps them, so the chat renders them now and after a reload.
        JSONArray images = ComposerInput.imageItems(request.optJSONArray("attachments"));
        JSONArray content = ComposerInput.text(prompt);
        for (int i = 0; i < images.length(); i++) content.put(images.get(i));
        JSONObject user = new JSONObject().put("id", turnId + "-user").put("type", "userMessage").put("content", content);
        // T3 takes text only: it is told where the user was and, honestly, that it cannot see the attached images.
        // (Only after words of the user's own: the T3 thread's title is the message's first line.)
        String sent = prompt.isBlank() ? prompt : prompt + ComposerInput.textOnlyContext(request, images.length());
        emit(thread, turnId, "turn/started", new JSONObject().put("turn", new JSONObject().put("id", turnId).put("status", "inProgress").put("items", new JSONArray().put(user))));
        String messageItem = turnId + "-agent-1";
        AtomicBoolean stop = new AtomicBoolean(false);
        ACTIVE.put(thread, stop);
        TURNS.put(thread, turnId);
        boolean[] opened = {false};
        T3EngineBackend.Outcome outcome;
        try {
            outcome = engine.runTurn(thread, turnId, sent, history, ProactiveEvents.contextShared(request), glassesContextQuietly(), HaiproControl.recentGlassesCallsShared(), new T3EngineBackend.Listener() {
                @Override public void reply(String delta, String full, boolean replace) throws Exception {
                    if (!opened[0]) {
                        opened[0] = true;
                        emit(thread, turnId, "item/started", new JSONObject().put("item", new JSONObject().put("id", messageItem).put("type", "agentMessage").put("text", "").put("phase", JSONObject.NULL)));
                    }
                    // A rewritten reply is shown whole at completion; deltas carry only appended text.
                    if (!replace && !delta.isEmpty()) emit(thread, turnId, "item/agentMessage/delta", new JSONObject().put("itemId", messageItem).put("delta", delta));
                }
            }, () -> stop.get() || new File(directory, "cancel").exists());
        } catch (Exception failure) {
            outcome = new T3EngineBackend.Outcome("failed", engine.t3Thread(thread), "",
                    failure instanceof IOException ? T3EngineBackend.code((IOException) failure) : "T3_ENGINE_FAILED");
        } finally {
            ACTIVE.remove(thread, stop);
            TURNS.remove(thread, turnId);
        }
        if (opened[0] || !outcome.reply.isEmpty()) {
            if (!opened[0]) emit(thread, turnId, "item/started", new JSONObject().put("item", new JSONObject().put("id", messageItem).put("type", "agentMessage").put("text", "").put("phase", JSONObject.NULL)));
            emit(thread, turnId, "item/completed", new JSONObject().put("item", new JSONObject().put("id", messageItem).put("type", "agentMessage").put("text", outcome.reply).put("phase", JSONObject.NULL)));
        }
        JSONObject turn = new JSONObject().put("id", turnId).put("status", outcome.status).put("items", new JSONArray());
        if (!outcome.error.isEmpty() && !"completed".equals(outcome.status)) turn.put("error", new JSONObject().put("message", failureMessage(outcome.error)));
        emit(thread, turnId, "turn/completed", new JSONObject().put("turn", turn));
        switch (outcome.status) {
            case "completed":
                TaskBroker.write(new File(directory, "result.txt"), outcome.reply);
                end(directory, request, "completed", "This turn has ended. See the reply for the actual results.");
                break;
            case "interrupted":
                end(directory, request, "cancelled", "Stopped. Completed actions will not be automatically undone.");
                break;
            default:
                end(directory, request, "failed", failureMessage(outcome.error));
        }
    }

    /** The first line of [prompt], clipped, as the new T3 thread's title. */
    static String titleOf(String prompt) { return T3EngineManager.titleOf(prompt); }

    static String failureMessage(String code) {
        switch (code == null ? "" : code) {
            case "T3_ENGINE_NOT_INSTALLED": return "The local T3 Engine is not installed on this phone.";
            case "T3_ENGINE_UNAVAILABLE": return "The local T3 Engine is not running. Start it, or switch the engine back to agy.";
            case "T3_ENGINE_TIMEOUT": return "Execution timed out. Check the results of any actions.";
            default: return "This turn failed. Please retry.";
        }
    }

    private static void emit(String thread, String turnId, String method, JSONObject params) throws Exception {
        params.put("threadId", thread);
        if (!params.has("turn")) params.put("turnId", turnId);
        AgentViews.event(new JSONObject().put("method", method).put("params", params));
    }

    private static JSONObject glassesContextQuietly() {
        JSONObject g = GlassesActions.statusQuietly();
        if (!g.optBoolean("connected")) return null;
        try {
            return new JSONObject()
                    .put("connected", true)
                    .put("worn", g.opt("worn"))
                    .put("liveAiPhase", g.optString("liveAiPhase", "OFF"))
                    .put("a2dpReady", g.optBoolean("a2dpReady"))
                    .put("batteryPercent", g.opt("batteryPercent"))
                    .put("proactiveState", g.optString("proactiveState", "IDLE"));
        } catch (Exception ignored) { return null; }
    }

    private static void end(File directory, JSONObject request, String status, String message) throws Exception {
        TaskBroker.state(directory, request, status, message);
        CodexAppServer.writePanelCompletion(directory, request, status);
        TaskBroker.finish(directory, status);
    }
}
