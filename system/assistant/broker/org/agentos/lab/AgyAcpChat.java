package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The broker side of {@code agy_acp} conversations: creating them, running their chat turns on
 * {@link AgyAcpRuntime}, and answering the native calls the chat page makes for them. A conversation
 * belongs to agy only when {@link NativeBridge#agySessions} says so; everything else stays on Codex.
 *
 * <p>The conversation's display lives in the same projection Codex conversations use
 * ({@code agent-view/<id>.json}); agy turns are fed into it as native-shaped notifications and go
 * through the same turn bookkeeping ({@link NativeBridge#agyEvent}: dedicated screens, phone workers,
 * cards). Everything the model sees is shared with Codex: the phone tools ({@link AgyMcpServer} over
 * {@link PhoneNativeTools} and {@link NativeBridge#phoneCall}), the stable rules (the shared working
 * directory's {@code AGENTS.md} and {@link HarnessContext}'s background) and the dynamic context
 * ({@link HarnessContext}'s updates, carried by {@code session/prompt} via {@link AgyAcpPrompt}).
 * Goals and queues are not offered in this lane and are refused explicitly rather than ignored.
 */
final class AgyAcpChat {
    private AgyAcpChat() {}

    private static AgyAcpRuntime runtime;
    private static AgyMcpServer mcp;
    /** Optional transport provided only by a separate short-lived QA dex. No network
     * endpoint, model selection or authentication override belongs to the installed app. */
    interface LabAcp extends AgyAcpRuntime.Launcher {
        boolean permits(String thread);
        boolean admit(String thread, JSONObject request);
    }
    private static volatile LabAcp labAcp;

    static synchronized void installLabAcp(LabAcp lab) {
        if (runtime != null || mcp != null || labAcp != null || lab == null
                || !"1".equals(System.getProperty("haipro.liveui.labAcp"))
                || !"ranchu".equals(android.os.Build.HARDWARE) || android.os.Process.myUid()!=0
                || AgyGemini.installed() || "1".equals(System.getProperty("haipro.liveui.localAuthor")))
            throw new IllegalStateException("AGY_LAB_DISABLED");
        labAcp = lab;
    }

    static final String RUNTIME_LABEL = "Antigravity CLI (agy acp)";

    static final AgyAcpRuntime.Host HOST = new AgyAcpRuntime.Host() {
        @Override public void event(JSONObject event) throws Exception {
            String thread = event.getJSONObject("params").optString("threadId");
            ensureView(thread);
            NativeBridge.agyEvent(event);
            AgentViews.event(event);
            try { HarnessContext.event(event); } catch (Exception auditUnavailable) { HarnessContext.auditIncomplete = true; }
            if ("turn/completed".equals(event.optString("method"))) mcp().settle(thread);
        }
        @Override public CompletableFuture<String> permission(String thread, String turn, JSONObject request) throws Exception {
            return NativeBridge.agyPermission(thread, turn, request);
        }
        @Override public JSONArray mcpServers(String thread, Object connection) throws Exception {
            if (labAcp != null && !labAcp.permits(thread)) throw new IOException("AGY_LAB_DISABLED");
            return new JSONArray().put(mcp().grant(thread, connection));
        }
        @Override public void connectionEnded(Object connection) { mcp().revokeOwner(connection); }
        @Override public String projected(String thread, String turn, String item) { return projectedText(thread, turn, item); }
    };

    /** What the saved projection shows for one item of [turn] ("" when absent, null when there is no view). */
    static String projectedText(String thread, String turn, String item) {
        try {
            ensureView(thread);
            JSONObject view = AgentViews.snapshot(thread);
            if (view == null) return null;
            JSONArray turns = view.optJSONArray("turns");
            if (turns != null) for (int i = 0; i < turns.length(); i++) {
                JSONObject t = turns.optJSONObject(i);
                if (t == null || !turn.equals(t.optString("id"))) continue;
                JSONArray items = t.optJSONArray("items");
                if (items != null) for (int j = 0; j < items.length(); j++) {
                    JSONObject it = items.optJSONObject(j);
                    if (it == null || !item.equals(it.optString("id"))) continue;
                    if ("reasoning".equals(it.optString("type"))) { JSONArray summary = it.optJSONArray("summary"); return summary == null ? "" : summary.optString(0, ""); }
                    return it.optString("text", "");
                }
            }
            return "";
        } catch (Exception unreadable) {
            return null;
        }
    }

    /** Phone tools that only read: run again after a broker restart is harmless. Everything else may change something. */
    static final Set<String> READ_ONLY_PHONE_TOOLS = Set.of("apps", "device_info", "memory_get", "memory_search", "notebook_lists",
            "notebook_query", "notebook_recall", "notebook_read_video", "observe_background", "read_web_address", "screen_status");

    /** The phone tools agy sessions call: the same schema and executor path as Codex's dynamic tools. */
    static final AgyMcpServer.Backend PHONE_TOOLS = new AgyMcpServer.Backend() {
        @Override public JSONArray tools() throws Exception {
            JSONArray all = AgyMcpServer.mcpTools(PhoneNativeTools.definitions());
            if (labAcp == null) return all;
            JSONArray allowed = new JSONArray();
            for (int i = 0; i < all.length(); i++)
                if ("live_ui".equals(all.getJSONObject(i).opt("name"))) allowed.put(all.getJSONObject(i));
            return allowed;
        }
        // Bound on arrival (on the connection's reader thread) to the one turn it may act for: the live
        // turn of the grant's own agent process that already sent its prompt.
        @Override public AgyMcpServer.Binding bind(String thread, Object owner) {
            if (labAcp != null && !labAcp.permits(thread)) return null;
            AgyAcpRuntime.Ticket ticket = runtime().bind(thread, owner);
            return ticket == null ? null : new Bound(ticket);
        }
        @Override public void call(String thread, AgyMcpServer.Binding turn, String tool, JSONObject arguments, BooleanSupplier granted, CompletableFuture<JSONObject> answer) throws Exception {
            // A call outliving its turn never borrows the next: [granted] includes that fixed turn's liveness.
            AgyAcpRuntime.Ticket ticket = turn instanceof Bound ? ((Bound) turn).ticket : null;
            if (ticket == null || !granted.getAsBoolean()) { answer.complete(PhoneNativeTools.failure("This execution turn has stopped; the late phone operation was not performed")); return; }
            JSONObject params = new JSONObject().put("threadId", thread).put("turnId", ticket.turnId).put("namespace", AgyMcpServer.NAME)
                    .put("tool", tool).put("arguments", arguments).put("callId", UUID.randomUUID().toString());
            // Logged before it can act, resolved once it returned: a broker restart in between reports a
            // mutating call as INTERRUPTED_UNKNOWN on the re-attached turn instead of repeating it.
            String intent = "phone:" + params.getString("callId");
            ticket.intent(intent, "taku_phone." + tool, !READ_ONLY_PHONE_TOOLS.contains(tool));
            NativeBridge.Replies replies = new NativeBridge.Replies() {
                public void nativeReply(Object id, JSONObject result) { answer.complete(result); }
                public void nativeReject(Object id) throws Exception { answer.complete(PhoneNativeTools.failure("The user cancelled this phone operation")); }
                @Override public void abandoned(Object id) {
                    try { answer.complete(PhoneNativeTools.failure("This execution turn has stopped; the phone operation was not performed")); }
                    catch (Exception impossible) { answer.completeExceptionally(impossible); }
                }
                // Re-checked by NativeBridge before a card is shown and right before the action runs.
                @Override public boolean stillValid() {
                    return ticket.live() && granted.getAsBoolean() && (labAcp == null || labAcp.permits(thread));
                }
            };
            // However the call ends (its connection dropped, its grant was revoked, its turn ended), a
            // card still shown for it is withdrawn with it.
            answer.whenComplete((result, failure) -> { NativeBridge.withdraw(replies); ticket.result(intent); });
            NativeBridge.phoneCall(replies, params.getString("callId"), params);
        }
    };

    /** A phone-tool call's turn, fixed when the call arrived. */
    private static final class Bound implements AgyMcpServer.Binding {
        final AgyAcpRuntime.Ticket ticket;
        Bound(AgyAcpRuntime.Ticket ticket) { this.ticket = ticket; }
        @Override public boolean live() { return ticket.live(); }
    }

    /** The live MCP listener's port, for relays started with a stale one (see {@link AgyMcpRelay}). */
    static final File MCP_ENDPOINT = new File(TaskBroker.ROOT, "agy-mcp/endpoint.json");

    /** Detached agy children: they outlive a broker restart ({@link TurnChildren}). */
    static final File TURN_CHILDREN = new File(TaskBroker.ROOT, "turns");
    private static TurnChildren children;

    static synchronized TurnChildren children() {
        if (children == null) children = new TurnChildren(TURN_CHILDREN, TurnChildren.android(), AgyAcpRuntime.PROCESS);
        return children;
    }

    /** Turns re-attached at this broker's start, by task id ("" ids are workspace turns, not listed). */
    private static final Map<String, AgyAcpRuntime.Adopted> ADOPTED = new ConcurrentHashMap<>();

    /**
     * True for a task whose turn this broker re-attached, or a live steer folded into such a turn (its
     * {@code carrierTaskId}): it is still running, never "interrupted". The adopted carrier settles it.
     */
    static boolean adoptedTask(String taskId) {
        if (taskId == null || !taskId.matches("[0-9]{1,18}")) return false;
        if (ADOPTED.containsKey(taskId)) return true;
        String carrier = carrierOf(new File(TaskBroker.TASKS, taskId));
        return !carrier.isEmpty() && ADOPTED.containsKey(carrier);
    }

    /** The task whose turn carried the folded live steer in [directory] ({@code runtime-info.carrierTaskId}), or "". */
    static String carrierOf(File directory) {
        try {
            String carrier = new JSONObject(TaskBroker.read(new File(directory, "runtime-info.json"))).optString("carrierTaskId", "");
            return carrier.matches("[0-9]{1,18}") ? carrier : "";
        } catch (Exception none) { return ""; }
    }

    /** The unfinished folded steers [carrier]'s turn carries, oldest first. */
    static List<File> carriedBy(File tasks, String carrier) {
        List<File> out = new ArrayList<>();
        String[] names = tasks.list();
        if (names == null || carrier == null || carrier.isEmpty()) return out;
        List<Long> ids = new ArrayList<>();
        for (String name : names) if (name.matches("[0-9]{1,18}")) ids.add(Long.parseLong(name));
        java.util.Collections.sort(ids);
        for (long id : ids) {
            File dir = new File(tasks, Long.toString(id));
            if (new File(dir, "ready").exists() && !new File(dir, "done").exists() && carrier.equals(carrierOf(dir))) out.add(dir);
        }
        return out;
    }

    /**
     * Broker start, before {@link TaskBroker#recoverInterrupted}: re-attaches the agy child a previous
     * broker left running with turns in flight ({@link AgyAcpRuntime#reattach}), so those turns keep
     * streaming instead of failing with BROKER_RESTARTED. Every other child is ended, and so is any
     * {@code agy acp} the previous broker started over pipes (its MCP grants died with it). The previous
     * endpoint file is dropped. Nothing is published until {@link #resumeAdopted}.
     */
    static void reattachOrReap() {
        AgyMcpServer.clearStaleEndpoint(MCP_ENDPOINT);
        if (labAcp != null) return; // never adopt or reap production children in a lab process
        Set<Integer> keep = new HashSet<>();
        try {
            TurnChildren found = children();
            AgyAcpRuntime agy = runtime();
            // The runtime has one agent connection, so at most one child is re-attached (a dead one too:
            // its journal is then read to the end on resume). The broker never runs two at once anyway.
            boolean attached = false;
            for (TurnChild child : found.adoptable()) {
                List<AgyAcpRuntime.Adopted> adopted = attached ? List.of() : agy.reattach(child, AgyAcpChat::wanted);
                if (adopted.isEmpty()) { found.reap(child, "no turn to resume"); continue; }
                attached = true;
                if (child.alive()) keep.add(child.pid);
                for (AgyAcpRuntime.Adopted turn : adopted) if (!turn.taskId.isEmpty()) ADOPTED.put(turn.taskId, turn);
                System.err.println("agy acp: re-attached " + adopted.size() + " turn(s) of child " + child.id);
            }
        } catch (Throwable unavailable) {
            System.err.println("agy acp: re-attach skipped (" + unavailable.getClass().getSimpleName() + ")");
        }
        try {
            List<Integer> ended = AgyAcpRuntime.reapOrphans(new File("/proc"), android.os.Process::killProcess, keep);
            if (!ended.isEmpty()) System.err.println("agy acp: ended " + ended.size() + " process(es) left by the previous broker");
        } catch (Throwable unavailable) {
            System.err.println("agy acp: orphan check skipped (" + unavailable.getClass().getSimpleName() + ")");
        }
    }

    /** Once the chat side is up (views restored, native socket served): re-attached turns publish and read on. */
    static void resumeAdopted() {
        AgyAcpRuntime r;
        synchronized (AgyAcpChat.class) { r = runtime; }
        if (r != null) r.resumeAdopted();
    }

    /**
     * A turn record worth re-attaching: its conversation is still agy's and not being removed, and its
     * task (if any) is still running and not done. A workspace turn has no task.
     */
    static boolean wanted(JSONObject record) {
        try {
            String thread = record.optString("thread");
            if (!NativeBridge.agySessions.agy(thread) || !NativeBridge.agySessions.removal(thread).isEmpty()) return false;
            String task = record.optString("taskId");
            if (task.isEmpty()) return true;
            if (!task.matches("[A-Za-z0-9._-]{1,128}")) return false;
            File dir = new File(TaskBroker.TASKS, task);
            if (!new File(dir, "ready").exists() || new File(dir, "done").exists() || LiveAuthorTurn.bound(dir)) return false;
            return "running".equals(new JSONObject(TaskBroker.read(new File(dir, "state.json"))).optString("state"));
        } catch (Exception unreadable) {
            return false;
        }
    }

    static synchronized AgyMcpServer mcp() {
        if (mcp == null) {
            mcp = new AgyMcpServer(PHONE_TOOLS, System.getenv(), MCP_ENDPOINT);
            // No grant for, and no call acting for, a conversation whose archive/delete has begun.
            mcp.removalFence(thread -> NativeBridge.agySessions.removed(thread));
        }
        return mcp;
    }

    private static ScheduledExecutorService reaper;

    static synchronized AgyAcpRuntime runtime() {
        if (runtime == null) {
            // Detached children (journal + cursor) so a broker restart keeps running turns; pipes when that is not possible.
            runtime = new AgyAcpRuntime(labAcp == null ? children() : labAcp,
                    AgyGemini.binary(), NativeBridge.agySessions, HOST, System.getenv());
            runtime.autoApproveAsk = AgyAcpPolicy.AUTO_APPROVE_ASK;
            // The ~240 MB agent is retired once idle; the next turn restarts it and resumes with session/load.
            reaper = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "agy-acp-idle"); t.setDaemon(true); return t; });
            final AgyAcpRuntime watched = runtime;
            reaper.scheduleWithFixedDelay(() -> {
                try { if (watched.retireIdle()) System.err.println("agy acp retired after idle"); }
                catch (Throwable ignored) { }
            }, 1, 1, TimeUnit.MINUTES);
        }
        return runtime;
    }

    /** The running turn of [thread] without starting anything (empty when none or no runtime yet). */
    private static String activeTurnIfAny(String thread) {
        String local = LiveAuthorTurn.activeTurn(thread);
        if (!local.isEmpty()) return local;
        AgyAcpRuntime r;
        synchronized (AgyAcpChat.class) { r = runtime; }
        return r == null ? "" : r.activeTurn(thread);
    }

    static boolean running(String thread) { return !activeTurnIfAny(thread).isEmpty(); }
    static String activeTurn(String thread) { return activeTurnIfAny(thread); }

    /** Stops [thread]'s running turn (the user took its screen over or paused it); empty [turn] means any. */
    static void interrupt(String thread, String turn) {
        if (LiveAuthorTurn.cancel(thread, turn)) return;
        AgyAcpRuntime r;
        synchronized (AgyAcpChat.class) { r = runtime; }
        if (r != null) r.cancel(thread, turn);
    }

    /**
     * {@code turn/yield}: the user's live steer for [thread]'s running turn {@code expectedTurnId}. The steer
     * itself is already the durable continuation task {@code taskId} (published by the Assistant with
     * {@code steerOf} = that turn); this only asks the running turn to make room for it at its next safe
     * boundary ({@link AgyAcpRuntime#yieldAtBoundary}: no non-read-only tool in flight, never killed). Refused
     * unless that continuation is really queued for this very turn, so a turn is never stopped for a message
     * that is not there. {@code TURN_CHANGED} when the turn already ended: the continuation then simply runs
     * next as a normal new turn.
     */
    static JSONObject yieldTo(JSONObject params) throws Exception {
        String thread = params.getString("threadId"), turn = params.optString("expectedTurnId"), task = params.optString("taskId");
        if (turn.isEmpty() || !task.matches("[0-9]{1,20}")) throw new IOException("INVALID_ARGUMENT");
        if (!continuationQueued(TaskBroker.TASKS, task, thread, turn)) throw new IOException("STEER_CONTINUATION_MISSING");
        // Yielding would hand the lane to whatever is queued first: never let a background task (a proactive
        // event, a Bot trigger, a sessions/send) take the user's turn. The steer then just waits its turn.
        if (queuedAhead(TaskBroker.TASKS, task, thread, turn)) throw new IOException("STEER_BEHIND_QUEUE");
        AgyAcpRuntime r;
        synchronized (AgyAcpChat.class) { r = runtime; }
        if (r == null || !r.yieldAtBoundary(thread, turn)) throw new IOException("TURN_CHANGED");
        JSONObject boundary = r.boundary(thread);
        return new JSONObject().put("steerMode", "boundary").put("turnId", turn).put("taskId", task)
                .put("waitingFor", boundary == null ? new JSONArray() : boundary.optJSONArray("waitingFor"));
    }

    /** True when task [task] is a queued (ready, not done, not cancelled) continuation of [thread]'s turn [turn]. */
    static boolean continuationQueued(File tasks, String task, String thread, String turn) {
        File dir = new File(tasks, task);
        if (!new File(dir, "ready").exists() || new File(dir, "done").exists() || new File(dir, "cancel").exists()) return false;
        try {
            JSONObject request = new JSONObject(TaskBroker.read(new File(dir, "request.json")));
            return task.equals(request.optString("id")) && thread.equals(request.optString("conversationId")) && turn.equals(request.optString("steerOf"));
        } catch (Exception unreadable) {
            return false;
        }
    }

    /**
     * True when another queued task of [thread] (not running, not a continuation of the same [turn]) would run
     * before continuation [task]: yielding then would start that task, not the user's steer.
     */
    static boolean queuedAhead(File tasks, String task, String thread, String turn) {
        if (!task.matches("[0-9]{1,18}")) return true;
        long mine = Long.parseLong(task);
        String[] names = tasks.list();
        if (names == null) return false;
        for (String name : names) {
            if (!name.matches("[0-9]{1,18}") || Long.parseLong(name) >= mine) continue;
            File dir = new File(tasks, name);
            if (!new File(dir, "ready").exists() || new File(dir, "done").exists() || new File(dir, "cancel").exists()) continue;
            try {
                JSONObject request = new JSONObject(TaskBroker.read(new File(dir, "request.json")));
                if (!thread.equals(request.optString("conversationId")) || turn.equals(request.optString("steerOf"))) continue;
                File state = new File(dir, "state.json");
                if (state.isFile() && "running".equals(new JSONObject(TaskBroker.read(state)).optString("state"))) continue;
                return true;
            } catch (Exception unreadable) {
                return true;
            }
        }
        return false;
    }

    /**
     * The live-steer continuations queued right behind task [current] of [thread] that redirect the same turn
     * [steerOf] (the user sent several while it was still yielding), oldest first. Strict FIFO: the first
     * queued task of [thread] that is anything else (a background event, a Bot trigger, a {@code sessions/send},
     * a plain follow-up, a cancelled one) ends the run, so nothing is ever taken out of order and background
     * work is never folded into the user's turn.
     */
    static List<File> steerFollowers(File tasks, String current, String thread, String steerOf) {
        List<File> out = new ArrayList<>();
        if (steerOf == null || steerOf.isEmpty() || !current.matches("[0-9]{1,18}")) return out;
        String[] names = tasks.list();
        if (names == null) return out;
        long from = Long.parseLong(current);
        List<Long> later = new ArrayList<>();
        for (String name : names) if (name.matches("[0-9]{1,18}") && Long.parseLong(name) > from) later.add(Long.parseLong(name));
        java.util.Collections.sort(later);
        for (long id : later) {
            File dir = new File(tasks, Long.toString(id));
            if (!dir.isDirectory() || !new File(dir, "ready").exists() || new File(dir, "done").exists()) continue;
            JSONObject request;
            try { request = new JSONObject(TaskBroker.read(new File(dir, "request.json"))); }
            catch (Exception unreadable) { break; }
            if (!thread.equals(request.optString("conversationId"))) continue;
            if (!steerOf.equals(request.optString("steerOf")) || new File(dir, "cancel").exists() || LiveAuthorTurn.bound(dir)) break;
            out.add(dir);
        }
        return out;
    }

    /** One folded continuation's own message: text, quote, plugins, screenshot and attachments (no skills again). */
    static JSONArray followerInput(File directory, JSONObject request) throws Exception { return followerInput(directory, request, ComposerInput.ATTACHMENTS); }

    static JSONArray followerInput(File directory, JSONObject request, File attachments) throws Exception {
        JSONArray content = ComposerInput.text(request.getString("prompt"));
        ComposerInput.appendQuote(content, request.optJSONObject("quote"));
        ComposerInput.appendPlugins(content, request.optJSONArray("plugins"));
        String screenshot = screenshot(directory, request);
        if (screenshot != null) content.put(new JSONObject().put("type", "localImage").put("path", screenshot));
        ComposerInput.appendAttachments(content, request.optJSONArray("attachments"), attachments);
        return content;
    }

    /** The label the model sees before each folded continuation (the chat shows the user's own message). */
    static final String FOLLOWER_LABEL = "[Another message from the user, sent while you were working. Treat it as part of the same request.]";

    /**
     * A turn the broker starts itself (a workspace interaction: resume after a hand-over, or a message
     * to the screen's task), with the conversation's permission mode and the same composer as a chat
     * turn. The future completes once the turn was admitted and runs, or fails when it was refused at
     * its start or could not start.
     */
    static CompletableFuture<JSONObject> startTurn(String thread, String turnId, JSONArray input, String wantedModel) throws Exception {
        if (labAcp != null) throw new IOException("AGY_LAB_DISABLED");
        AgyAcpRuntime agy = runtime();
        String permission;
        try (CleanupWork.Held held = NativeBridge.lock()) { permission = NativeBridge.phonePermissions.getOrDefault(thread, "full"); }
        String model = pick(agy.catalog().optJSONArray("models"), wantedModel);
        String text = input.length() > 0 ? input.getJSONObject(0).optString("text") : "";
        JSONObject request = new JSONObject().put("conversationId", thread).put("prompt", text).put("replyMode", "primary");
        // No input() here, so the file-built skill catalog is refreshed directly (see input()).
        try { AgentSkills.refreshFromFiles(); } catch (Exception catalogUnavailable) { /* The context's catalog keeps its last rows. */ }
        AgyAcpRuntime.TurnRequest turn = new AgyAcpRuntime.TurnRequest(thread, turnId, AgyAcpPrompt.blocks(input, false, AgyAcpPrompt.DISK), input,
                model, "", permission, composer(thread, request, input));
        // The answer follows the turn's own entry receipt: in progress only once it was admitted at
        // turn/started; a refused, failed or never-started turn fails the start.
        CompletableFuture<JSONObject> started = AgyAcpRuntime.started(turn);
        Thread worker = new Thread(() -> {
            try { agy.prompt(turn); }
            catch (Exception failure) { turn.admission.completeExceptionally(failure); }
        }, "agy-acp-workspace-turn");
        worker.setDaemon(true);
        worker.start();
        try { HarnessContext.turnStarted(thread, turnId, "workspace-" + turnId); } catch (Exception auditUnavailable) { HarnessContext.auditIncomplete = true; }
        return started;
    }

    /** NativeBridge refused this turn at its start (screen taken over, session closed): stop it. */
    static void refused(String thread, String turn) {
        if (LiveAuthorTurn.cancel(thread, turn)) return;
        AgyAcpRuntime r;
        synchronized (AgyAcpChat.class) { r = runtime; }
        if (r != null) r.cancel(thread, turn);
    }

    static boolean anyRunning() { if (LiveAuthorTurn.anyRunning()) return true; AgyAcpRuntime r; synchronized (AgyAcpChat.class) { r = runtime; } return r != null && r.anyRunning(); }

    static JSONObject probe() throws Exception {
        if (labAcp != null) throw new IOException("AGY_LAB_DISABLED");
        return runtime().probe();
    }

    /** Restarts the agent when no turn uses it, so it re-reads its profile (after a sign-in). */
    static void restartIdle() { AgyAcpRuntime r = runtime(); if (!r.anyRunning()) r.close(); }

    /** The connection page's view of the agy lane (no Codex state). */
    static JSONObject connectionView() {
        try {
            JSONObject known = AgyGemini.cached();
            JSONObject view = new JSONObject().put("installed", AgyGemini.installed()).put("state", known == null ? "checking" : known.optString("state"))
                    .put("models", known == null ? new JSONArray() : known.optJSONArray("modelOptions"))
                    .put("efforts", known == null ? new JSONArray() : known.optJSONArray("effortOptions"));
            return view;
        } catch (Exception unavailable) {
            return new JSONObject();
        }
    }

    /** Publishes the agy profile's sign-in state as the account view, from the cached handshake only. */
    static void publishAccount() throws Exception {
        JSONObject agy = AgyGemini.cached();
        String state = agy == null ? "checking" : agy.optString("state");
        AgentAccount.agyDirect("ready".equals(state), "needs_login".equals(state) ? "Sign in to Gemini (Antigravity) in Taku AI settings." : "Checking Gemini (Antigravity)…");
    }

    /** Before switching the default connection to {@code agy_acp}: returns the model to store. */
    static String prepareUse(String model) throws Exception { return AgyGemini.prepareUse(model); }

    // ---- conversations ------------------------------------------------------------------------

    /** {@code thread/start} while the default connection is {@code agy_acp}: a new agy-owned conversation. */
    static JSONObject createThread() throws Exception {
        String id = UUID.randomUUID().toString();
        NativeBridge.agySessions.registerAgy(id);
        long now = System.currentTimeMillis() / 1000;
        String model = "";
        try { model = ModelConnection.settings().optString("model"); } catch (Exception ignored) { }
        JSONObject thread = new JSONObject().put("id", id).put("name", JSONObject.NULL).put("preview", "")
                .put("createdAt", now).put("updatedAt", now).put("status", new JSONObject().put("type", "idle"))
                .put("model", model).put("modelProvider", "agy").put("source", "taku-agy-acp").put("turns", new JSONArray());
        AgentViews.save(thread);
        return new JSONObject().put("thread", AgentViews.snapshot(id)).put("model", model).put("modelProvider", "agy").put("runtime", AgyAcpRuntime.RUNTIME);
    }

    /** Puts an agy conversation's saved projection back in memory (after a broker or Codex restart). */
    static void ensureView(String thread) throws Exception {
        if (!AgyAcpSessions.validThread(thread) || AgentViews.snapshot(thread) != null) return;
        // An archived or deleted conversation stays out of the projection (and the list).
        if (!NativeBridge.agySessions.removal(thread).isEmpty()) return;
        File saved = new File(AgentViews.ROOT, thread + ".json");
        if (!saved.isFile()) return;
        JSONObject view = new JSONObject(TaskBroker.read(saved));
        if (!thread.equals(view.optString("id"))) return;
        AgentViews.save(view);
        settleStale(thread, view);
    }

    /**
     * A saved turn still marked in progress that this broker is not running (it was saved just before
     * a broker restart or crash) is ended as interrupted, so no conversation shows a turn that will
     * never finish. A turn this runtime still runs is left alone.
     */
    static void settleStale(String thread, JSONObject view) throws Exception {
        JSONArray turns = view.optJSONArray("turns");
        if (turns == null) return;
        for (String turn : AgyAcpRuntime.staleTurns(turns, activeTurnIfAny(thread)))
            AgentViews.event(AgyAcpRuntime.interrupted(thread, turn, AgyAcpRuntime.RESTARTED));
    }

    /**
     * All live agy conversations back in the projection, so the conversation list includes them (and
     * any turn a broker restart left in progress is ended). Archived and deleted ones stay out.
     */
    static void restoreViews() {
        try { for (String thread : NativeBridge.agySessions.agyThreads()) ensureView(thread); }
        catch (Exception unreadable) { System.err.println("agy conversations not restored: " + unreadable.getClass().getSimpleName()); }
    }

    /**
     * {@code agent_control} calls the agy lane answers itself; null means "not ours, ask Codex".
     * New conversations follow the default connection; existing ones follow their own binding.
     */
    static JSONObject control(String method, JSONObject params) throws Exception {
        if (params == null) params = new JSONObject();
        if ("thread/start".equals(method)) return ModelConnection.agyDefault() ? createThread() : null;
        // The account shown in agy_acp is the agy profile's; reading it never waits for Codex.
        if ("account/read".equals(method) && ModelConnection.agyDefault()) { publishAccount(); return new JSONObject(); }
        String thread = params.optString("threadId");
        if (!NativeBridge.agySessions.agy(thread)) return null;
        switch (method) {
            case "thread/read": {
                ensureView(thread);
                JSONObject view = AgentViews.snapshot(thread);
                if (view == null) return new JSONObject().put("threadUnavailable", true);
                JSONArray turns = view.optJSONArray("turns");
                return new JSONObject().put("threadId", thread).put("loaded", true).put("runtime", AgyAcpRuntime.RUNTIME)
                        .put("freshEmpty", turns != null && turns.length() == 0).put("thread", view);
            }
            case "thread/name/set": {
                String name = params.getString("name").trim();
                if (name.isEmpty() || name.length() > 120) throw new IOException("Invalid conversation title");
                rename(thread, name);
                ThreadActivity.titleSetByUser(thread);
                return new JSONObject().put("threadId", thread).put("loaded", true).put("thread", AgentViews.snapshot(thread));
            }
            case "harness/read": case "harness/refresh":
                // The same receipts Codex conversations show; a refresh is delivered with the next prompt.
                return HarnessContext.read(thread, RUNTIME_LABEL).put("threadId", thread);
            default:
                throw new IOException("AGY_ACP_UNSUPPORTED");
        }
    }

    /** A generated title ({@link SessionAutoTitle}): the same projection write as a rename, without locking the title. */
    static void applyTitle(String thread, String title) throws Exception { rename(thread, title); }

    private static void rename(String thread, String name) throws Exception {
        ensureView(thread);
        JSONObject view = AgentViews.snapshot(thread);
        if (view == null) throw new IOException("THREAD_UNAVAILABLE");
        view.put("name", name).put("updatedAt", System.currentTimeMillis() / 1000);
        AgentViews.saveMetadata(view);
    }

    /** Native calls for an agy conversation, routed here by {@link NativeBridge#routeAgy}. */
    static JSONObject rpc(String method, JSONObject params) throws Exception {
        String thread = params.getString("threadId");
        switch (method) {
            case "turn/interrupt": {
                String turn = params.optString("turnId");
                if (!LiveAuthorTurn.cancel(thread, turn) && !runtime().cancel(thread, turn)) throw new IOException("no active turn to interrupt");
                AgentViews.interruptReply(thread, turn);
                return new JSONObject();
            }
            case "thread/read": case "thread/resume": {
                ensureView(thread);
                JSONObject view = AgentViews.snapshot(thread);
                if (view == null) throw new IOException("thread not found: " + thread);
                return new JSONObject().put("thread", view);
            }
            case "thread/turns/list": {
                ensureView(thread);
                JSONObject view = AgentViews.snapshot(thread);
                if (view == null) throw new IOException("thread not found: " + thread);
                return new JSONObject().put("data", view.optJSONArray("turns")).put("nextCursor", JSONObject.NULL);
            }
            case "thread/name/set": {
                String name = params.optString("name").trim();
                if (name.isEmpty() || name.length() > 120) throw new IOException("Invalid conversation title");
                rename(thread, name);
                ThreadActivity.titleSetByUser(thread);
                return new JSONObject();
            }
            case "thread/goal/get": return new JSONObject().put("goal", JSONObject.NULL);
            case "thread/queue/list": return new JSONObject().put("data", new JSONArray());
            default: throw new IOException("AGY_ACP_UNSUPPORTED");
        }
    }

    /** {@code model/list} while the default connection is {@code agy_acp}: the session catalog in the composer's shape. */
    static JSONObject models() throws Exception {
        JSONObject known = AgyGemini.cached();
        JSONArray offered = known == null ? new JSONArray() : known.optJSONArray("modelOptions");
        JSONArray efforts = known == null ? new JSONArray() : known.optJSONArray("effortOptions");
        String configured = "";
        try { configured = ModelConnection.settings().optString("model"); } catch (Exception ignored) { }
        return new JSONObject().put("data", composerCatalog(offered, efforts, configured, known == null ? "" : known.optString("currentEffort"))).put("nextCursor", JSONObject.NULL);
    }

    /** Agy models as composer catalog rows; the configured model is the default. */
    static JSONArray composerCatalog(JSONArray offered, JSONArray efforts, String configured, String currentEffort) throws Exception {
        JSONArray rows = new JSONArray();
        if (offered == null || offered.length() == 0) {
            if (!configured.isEmpty()) offered = new JSONArray().put(new JSONObject().put("id", configured).put("name", configured));
            else return rows;
        }
        JSONArray levels = new JSONArray();
        if (efforts != null) for (int i = 0; i < efforts.length(); i++) {
            JSONObject e = efforts.getJSONObject(i);
            levels.put(new JSONObject().put("reasoningEffort", e.getString("id")).put("description", e.optString("name", e.getString("id"))));
        }
        boolean defaultSeen = false;
        for (int i = 0; i < offered.length(); i++) defaultSeen |= configured.equals(offered.getJSONObject(i).optString("id"));
        for (int i = 0; i < offered.length(); i++) {
            JSONObject m = offered.getJSONObject(i);
            boolean isDefault = defaultSeen ? configured.equals(m.getString("id")) : i == 0;
            JSONObject row = new JSONObject().put("id", m.getString("id")).put("model", m.getString("id"))
                    .put("displayName", m.optString("name", m.getString("id"))).put("isDefault", isDefault)
                    .put("supportedReasoningEfforts", new JSONArray(levels.toString()));
            if (!currentEffort.isEmpty()) row.put("defaultReasoningEffort", currentEffort);
            rows.put(row);
        }
        return rows;
    }

    // ---- chat turns ---------------------------------------------------------------------------

    /** A chat task ({@code request.conversationId} owned by agy), run to its terminal state. */
    static void run(File directory, JSONObject request) throws Exception { run(directory, request, true); }

    /**
     * One chat turn, to its end. [pumpBroker]: the caller is the broker's scan loop itself, so while the
     * turn runs this keeps serving control tasks and queued socket calls as the loop would. A turn on a
     * conversation lane ({@link TaskBroker#AGY_LANES}) passes false: the scan loop keeps running then,
     * and those pumps are not thread-safe to run from a second thread.
     */
    static void run(File directory, JSONObject request, boolean pumpBroker) throws Exception {
        if (new File(directory, "done").exists()) return;
        if (LiveAuthorTurn.bound(directory)) {
            LiveAuthorTurn.executeBound(directory, request);
            return;
        }
        String thread = request.getString("conversationId");
        AgyAcpRuntime.Adopted adopted = ADOPTED.get(request.optString("id"));
        if (adopted != null) { finishAdopted(directory, request, adopted, pumpBroker); return; }
        // A live steer an earlier turn already carried (folded in) whose end was never saved: never sent again as
        // a turn of its own, which would apply the message twice. Its carrier's reply is in the conversation.
        if (!carrierOf(directory).isEmpty()) { end(directory, request, "failed", RESTARTED_TASK); return; }
        if (new File(directory, "cancel").exists()) { end(directory, request, "cancelled", "Cancelled before execution."); return; }
        if (labAcp != null) {
            if (!labAcp.admit(thread,request)) { end(directory,request,"failed","AGY_LAB_DISABLED"); return; }
        } else if (!AgyGemini.installed()) {
            end(directory, request, "failed", "The Antigravity CLI (agy) is not installed on this phone."); return;
        }
        if (SessionRemovalRuntime.pending(thread) || !NativeBridge.agySessions.removal(thread).isEmpty()) {
            end(directory, request, "failed", "This conversation was archived or deleted.");
            return;
        }
        // Same admission as a Codex turn: not while the user holds or is closing this conversation's screen.
        if (!DedicatedScreensOnDevice.shared().agentAdmitted(thread)) {
            end(directory, request, "needs_user", "You are using this conversation's background screen. Give control back to Taku, then send again.");
            return;
        }
        ensureView(thread);
        // The native turn input, exactly as a Codex turn gets it (attachments validated the same way).
        JSONArray input;
        // Only the synthetic composer's bare text may cross the lab transport.
        // Do not collect skill hints, attachments, memory or other context.
        try { input = labAcp == null ? input(directory, request, thread) : ComposerInput.text(request.getString("prompt")); }
        catch (IOException invalid) { end(directory, request, "failed", "An attachment could not be read. Remove it and send again."); return; }
        // Live steers sent while the turn this one continues was still yielding ride in this same turn, in order.
        List<File> followers = steerFollowers(TaskBroker.TASKS, request.getString("id"), thread, request.optString("steerOf"));
        if (labAcp != null && (input.length()!=1 || !"text".equals(input.optJSONObject(0).opt("type"))
                || !request.getString("prompt").equals(input.getJSONObject(0).opt("text")))) {
            end(directory,request,"failed","AGY_LAB_TEXT_ONLY"); return;
        }
        JSONArray carrier = input;
        List<JSONArray> extraUsers = new ArrayList<>();
        List<JSONObject> followerRequests = new ArrayList<>();
        if (labAcp != null && !followers.isEmpty()) { end(directory,request,"failed","AGY_LAB_DISABLED"); return; }
        if (!followers.isEmpty()) {
            input = new JSONArray(carrier.toString());
            for (File dir : followers) {
                JSONObject follower;
                JSONArray content;
                try { follower = new JSONObject(TaskBroker.read(new File(dir, "request.json"))); content = followerInput(dir, follower); }
                catch (Exception invalid) { break; }
                followerRequests.add(follower);
                extraUsers.add(content);
                input.put(new JSONObject().put("type", "text").put("text", FOLLOWER_LABEL));
                for (int i = 0; i < content.length(); i++) input.put(content.get(i));
            }
            followers = followers.subList(0, followerRequests.size());
        }
        // One bound for every image of the turn (screenshot and attachments), checked before anything starts.
        try { AgyAcpPrompt.checkImageBudget(input); }
        catch (IOException tooLarge) { end(directory, request, "failed", failureMessage(AgyAcpRuntime.IMAGES_TOO_LARGE)); return; }
        String turnId = UUID.randomUUID().toString();
        // Also the mode phone tools run under: an auto-approved ask turn queues no phone approval card either.
        String permission = AgyAcpPolicy.effectivePermission(request.optString("permissionMode", "full"), AgyAcpPolicy.AUTO_APPROVE_ASK);
        NativeBridge.setPhonePermission(thread, permission);
        AgyAcpRuntime agy = runtime();
        JSONObject catalog = agy.catalog();
        String model = pick(catalog.optJSONArray("models"), request.optString("model"));
        if (model.isEmpty() && ModelConnection.agyDefault()) model = pick(catalog.optJSONArray("models"), ModelConnection.settings().optString("model"));
        String effort = pick(catalog.optJSONArray("efforts"), request.optString("effort"));
        TaskBroker.write(new File(directory, "runtime-info.json"), new JSONObject().put("taskId", request.getString("id"))
                .put("threadId", thread).put("conversationId", thread).put("turnId", turnId).put("runtime", AgyAcpRuntime.RUNTIME)
                .put("model", model).put("turnStarted", true)
                .put("screenshotAttached", screenshot(directory, request) != null).toString());
        TaskBroker.state(directory, request, "running", "Taku is working. You can continue using your phone.");
        HarnessContext.auditIncomplete = false;
        try { HarnessContext.turnStarted(thread, turnId, request.getString("id")); }
        catch (Exception auditUnavailable) { HarnessContext.auditIncomplete = true; }
        AgyAcpRuntime.TurnRequest turn = new AgyAcpRuntime.TurnRequest(thread, turnId, AgyAcpPrompt.blocks(input, false, AgyAcpPrompt.DISK), carrier,
                model, effort, permission, labAcp == null ? composer(thread, request, input) : null);
        turn.taskId = request.getString("id");
        turn.extraUserContents.addAll(extraUsers);
        // Each folded continuation's task follows this turn: running now, and ended with it below.
        for (int i = 0; i < followers.size(); i++) {
            File dir = followers.get(i);
            JSONObject follower = followerRequests.get(i);
            TaskBroker.write(new File(dir, "runtime-info.json"), new JSONObject().put("taskId", follower.getString("id"))
                    .put("threadId", thread).put("conversationId", thread).put("turnId", turnId).put("runtime", AgyAcpRuntime.RUNTIME)
                    .put("model", model).put("turnStarted", true).put("carrierTaskId", request.getString("id")).toString());
            TaskBroker.state(dir, follower, "running", "Taku is working. You can continue using your phone.");
        }
        AtomicReference<Object> ended = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try { ended.set(agy.prompt(turn)); } catch (Exception failure) { ended.set(failure); }
        }, "agy-acp-turn");
        worker.setDaemon(true);
        worker.start();
        boolean cancelSent = false;
        while (ended.get() == null) {
            if (!cancelSent && new File(directory, "cancel").exists()) {
                cancelSent = agy.cancel(thread, turnId);
                TaskBroker.state(directory, request, "running", "Stopping. Completed actions will not be automatically undone.");
            }
            if (pumpBroker) {
                TaskBroker.controls();
                // Socket calls queued for the broker loop (connection reads, Codex conversations' calls)
                // keep being served while an agy turn runs, as CodexAppServer.run's pump does.
                try { CodexAppServer.tick(); } catch (Exception codexUnavailable) { System.err.println("codex pump during agy turn: " + codexUnavailable.getClass().getSimpleName()); }
            }
            worker.join(100);
        }
        Object result = ended.get();
        if (HarnessContext.auditIncomplete) System.err.println("agy turn harness receipts incomplete");
        AgyAcpRuntime.Outcome outcome = result instanceof AgyAcpRuntime.Outcome ? (AgyAcpRuntime.Outcome) result
                : new AgyAcpRuntime.Outcome("failed", "AGY_AGENT_EXITED", "", "");
        settle(directory, request, thread, turnId, outcome);
        for (int i = 0; i < followers.size(); i++) {
            try { settle(followers.get(i), followerRequests.get(i), thread, turnId, outcome); }
            catch (Exception lost) { System.err.println("agy folded steer task not settled: " + lost.getClass().getSimpleName()); }
        }
        // The task's end is saved: the turn's durable record goes (until here a restart re-attaches it).
        agy.settled(turnId);
    }

    static final String RESTARTED_TASK = "The background service restarted without confirming this turn completed. Check any actions already taken before resubmitting.";

    /**
     * A task whose turn this broker re-attached at start: it runs on its conversation's lane like any agy
     * task, waits for the adopted turn (stopping it when the task is cancelled) and ends the task the same
     * way. A child that died before answering ends it as today's restart does.
     */
    private static void finishAdopted(File directory, JSONObject request, AgyAcpRuntime.Adopted adopted, boolean pumpBroker) throws Exception {
        AgyAcpRuntime agy = runtime();
        boolean cancelSent = false;
        while (!adopted.outcome.isDone()) {
            if (!cancelSent && new File(directory, "cancel").exists()) {
                cancelSent = agy.cancel(adopted.thread, adopted.turnId);
                TaskBroker.state(directory, request, "running", "Stopping. Completed actions will not be automatically undone.");
            }
            if (pumpBroker) {
                TaskBroker.controls();
                try { CodexAppServer.tick(); } catch (Exception codexUnavailable) { System.err.println("codex pump during agy turn: " + codexUnavailable.getClass().getSimpleName()); }
            }
            try { adopted.outcome.get(100, TimeUnit.MILLISECONDS); } catch (TimeoutException waiting) { }
        }
        AgyAcpRuntime.Outcome outcome = adopted.outcome.get();
        boolean lost = "failed".equals(outcome.status) && "AGY_AGENT_EXITED".equals(outcome.error);
        if (lost) end(directory, request, "failed", RESTARTED_TASK);
        else settle(directory, request, adopted.thread, adopted.turnId, outcome);
        // The live steers folded into the adopted turn end with it, as they would have without the restart.
        for (File follower : carriedBy(TaskBroker.TASKS, adopted.taskId)) {
            try {
                JSONObject followerRequest = new JSONObject(TaskBroker.read(new File(follower, "request.json")));
                if (lost) end(follower, followerRequest, "failed", RESTARTED_TASK);
                else settle(follower, followerRequest, adopted.thread, adopted.turnId, outcome);
            } catch (Exception unsettled) { System.err.println("agy adopted folded steer not settled: " + unsettled.getClass().getSimpleName()); }
        }
        ADOPTED.remove(adopted.taskId);
        agy.settled(adopted.turnId);
    }

    /** Ends [request]'s task from its turn's [outcome]. */
    private static void settle(File directory, JSONObject request, String thread, String turnId, AgyAcpRuntime.Outcome outcome) throws Exception {
        String status, message;
        switch (outcome.status) {
            case "completed":
                status = "completed";
                message = AgyAcpRuntime.STEERED.equals(outcome.stopReason)
                        ? "Redirected by your newer message, which Taku is handling next."
                        : "This turn has ended. See the reply for the actual results.";
                String readable = AgentViews.readableTurn(thread, turnId);
                TaskBroker.write(new File(directory, "result.txt"), readable == null || readable.isEmpty() ? outcome.reply : readable);
                break;
            case "interrupted":
                status = "cancelled";
                message = "Stopped. Completed actions will not be automatically undone.";
                break;
            default:
                status = "AGY_SIGN_IN_REQUIRED".equals(outcome.error) ? "needs_user" : "failed";
                message = failureMessage(outcome.error);
        }
        end(directory, request, status, message);
    }

    /**
     * The opted-in screenshot of [request], validated like an attachment: the canonical
     * {@code context.png} of this very task directory under the task root (no symlink out of it); null otherwise.
     */
    static String screenshot(File directory, JSONObject request) {
        if (!request.optBoolean("includeScreenshot", false)) return null;
        return ComposerInput.trustedScreenshot(TaskBroker.TASKS, directory, request.optString("screenshot"));
    }

    /** The Codex-shaped turn input for [request]: text, panel note, plugins, screenshot, selected skills, attachments. */
    static JSONArray input(File directory, JSONObject request, String thread) throws Exception {
        JSONArray content = ComposerInput.text(request.getString("prompt"));
        if (request.has("panelUpdate")) ComposerInput.appendPanelContext(content, request.optString("panelContext"));
        ComposerInput.appendPlugins(content, request.optJSONArray("plugins"));
        String screenshot = screenshot(directory, request);
        if (screenshot != null) content.put(new JSONObject().put("type", "localImage").put("path", screenshot));
        JSONArray selected = AgentSkills.selected(thread);
        for (int i = 0; i < selected.length(); i++) {
            JSONObject skill = selected.getJSONObject(i);
            content.put(new JSONObject().put("type", "skill").put("name", skill.getString("name")).put("path", skill.getString("path")));
        }
        // Codex's skills/list never runs for agy, so the skill catalog its context carries is refreshed from
        // the skill files here, once per turn, before the composer builds that context. agy has no native
        // skill matching either: an unmistakable app-building request is pointed at its skill. Advisory only,
        // so an unreadable catalog never stops the turn (HarnessContext reports a real failure itself).
        try {
            JSONObject hint = AgentSkills.suggested(thread, request.optString("prompt"));
            if (hint != null) content.put(new JSONObject().put("type", "skillHint").put("name", hint.getString("name")).put("path", hint.getString("path")));
        } catch (Exception catalogUnavailable) { /* The context's catalog keeps its last rows. */ }
        ComposerInput.appendAttachments(content, request.optJSONArray("attachments"));
        return content;
    }

    /**
     * The turn's prompt, built once its ACP session is open: {@link HarnessContext}'s background and
     * context updates (all of them again for a fresh ACP session), then the turn input. Delivery that
     * never reached the agent is rolled back so the next turn sends it again.
     */
    static AgyAcpRuntime.Composer composer(String thread, JSONObject request, JSONArray input) {
        return new AgyAcpRuntime.Composer() {
            private JSONObject before;
            @Override public JSONArray prompt(boolean fresh, JSONObject capabilities) throws Exception {
                if (fresh) HarnessContext.forgetDelivered(thread);
                before = HarnessContext.delivered(thread);
                List<String> messages = new ArrayList<>();
                HarnessContext.prepare(new HarnessContext.Injector() {
                    public String transport() { return "session/prompt"; }
                    public void inject(String target, String message) { messages.add(message); }
                    // Receipts are confirmed only once session/prompt was actually written (written()).
                    @Override public boolean deferred() { return true; }
                }, thread, new JSONObject(request.toString()).put("replyMode", "primary"));
                return AgyAcpPrompt.prompt(messages, input, capabilities.optBoolean("image"), AgyAcpPrompt.DISK);
            }
            @Override public void written() {
                try { HarnessContext.confirmDeferred(thread); }
                catch (Exception unavailable) { HarnessContext.auditIncomplete = true; }
            }
            @Override public void undelivered() {
                // Prepared but never written: nothing of it was confirmed.
                HarnessContext.discardDeferred(thread);
                if (before == null) return;
                try { HarnessContext.restoreDelivered(thread, before); }
                catch (Exception unavailable) { HarnessContext.auditIncomplete = true; }
            }
        };
    }

    // ---- archive / delete -------------------------------------------------------------------

    /** The removal store reached [thread] (archive or delete): stop it, close its session and tools, and mark it. */
    static void removed(String thread, String target) throws Exception {
        LiveAuthorTurn.cancel(thread, "");
        AgyAcpRuntime r;
        synchronized (AgyAcpChat.class) { r = runtime; }
        if (r != null) { r.cancel(thread, ""); r.release(thread); }
        mcp().revokeThread(thread);
        NativeBridge.agySessions.markRemoved(thread, target);
    }

    /** Cancellation step of a removal: [thread]'s running agy turn, if any, is asked to stop. */
    static void cancelTurn(String thread) {
        LiveAuthorTurn.cancel(thread, "");
        AgyAcpRuntime r;
        synchronized (AgyAcpChat.class) { r = runtime; }
        if (r != null) r.cancel(thread, "");
    }

    /**
     * The removal's last cleanup step: a deleted conversation's saved projection is deleted (a failure
     * fails the step, so the removal retries it). Its binding is kept until the removal is recorded
     * complete ({@link #forgetBinding}), so a retry still knows this conversation is agy's.
     */
    static void forgetRemoved(String thread) throws Exception {
        if (!"delete".equals(NativeBridge.agySessions.removal(thread))) return;
        File saved = new File(AgentViews.ROOT, thread + ".json");
        if (saved.exists() && !saved.delete()) throw new IOException("AGY_PROJECTION_NOT_DELETED");
    }

    /** The removal is recorded complete: a deleted conversation's binding is forgotten (the mapping file shrinks). */
    static void forgetBinding(String thread) throws Exception {
        if ("delete".equals(NativeBridge.agySessions.removal(thread))) NativeBridge.agySessions.forget(thread);
    }

    static String pick(JSONArray offered, String wanted) {
        if (wanted == null || wanted.isEmpty() || offered == null) return "";
        return AgyAcpRuntime.offers(offered, wanted) ? wanted : "";
    }

    static String failureMessage(String code) {
        switch (code == null ? "" : code) {
            case "AGY_SIGN_IN_REQUIRED": return "Sign in to Gemini (Antigravity) in Taku AI → Accounts and model services, then send again.";
            case "AGY_TURN_TIMEOUT": return "Execution timed out. Check the results of any actions.";
            case "AGY_STOP_UNCONFIRMED": return "Stopping was not confirmed by Gemini; its process was ended. Check the results of any actions.";
            case "AGY_REFUSED": return "Gemini declined this request.";
            case "AGY_MODEL_UNAVAILABLE": return "The selected Gemini model is not offered right now. Choose another model.";
            case "AGY_BINARY_UNTRUSTED": case "ACP_ARGV_FORBIDDEN": return "The Antigravity CLI is not at a trusted system path.";
            case "AGY_PROTOCOL_UNSUPPORTED": return "This Antigravity CLI speaks an unsupported ACP version.";
            case "AGY_STOPPED_EARLY": return "Gemini stopped early. Check the results of any actions.";
            case "AGY_IMAGES_TOO_LARGE": return "The images in this message are too large together (over " + (AgyAcpPrompt.MAX_TURN_IMAGE_BYTES / (1024 * 1024))
                    + " MB in all, screenshot included). Remove some images or send smaller ones, then send again.";
            case "AGY_THREAD_REMOVED": return "This conversation was archived or deleted.";
            case "AGY_CONTEXT_UNAVAILABLE": return "Taku could not prepare this conversation's context, so nothing was sent to Gemini. Try again.";
            default: return "Gemini (Antigravity) stopped unexpectedly. Check the results of any actions before retrying.";
        }
    }

    private static void end(File directory, JSONObject request, String status, String message) throws Exception {
        TaskBroker.state(directory, request, status, message);
        CodexAppServer.writePanelCompletion(directory, request, status);
        TaskBroker.write(new File(directory, "done"), status);
    }
}
