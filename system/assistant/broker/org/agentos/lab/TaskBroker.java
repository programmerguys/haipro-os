package org.agentos.lab;

import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

/** Device-local worker. UI never receives or reads the Codex login cache. */
public final class TaskBroker {
    static FileOutputStream guard;
    static java.nio.channels.FileLock guardLock;
    static final File ROOT = new File("/data/local/agentos/runtime"),
            TASKS = new File(ROOT, "tasks");
    /** The live tasks of {@link #TASKS}; finished ones cost the scan nothing after they are first seen. */
    static final TaskQueueIndex QUEUE = new TaskQueueIndex(TASKS);
    /** Posted when a task is queued or cancelled in this process, or a lane frees up: the scan runs at once. */
    static final ConversationLanes.Signal WAKE = new ConversationLanes.Signal();
    /**
     * Direct agy conversations run their turns here, off the scan loop: one conversation strictly in
     * order, and no cap on how many conversations (Bots) run at once, so a conversation the user is typing
     * in is never queued behind another conversation's turn and many Bots work in parallel.
     */
    static final int AGY_LANE_WORKERS = ConversationLanes.UNLIMITED, AGY_LANE_BACKGROUND = 0;
    static final ConversationLanes AGY_LANES = new ConversationLanes("agy-conversation-turn", AGY_LANE_WORKERS, AGY_LANE_BACKGROUND, WAKE::post);
    /**
     * Turns of conversations the phone's own T3 Engine owns ({@link T3EngineChat}), on lanes of their own so a
     * long T3 run never holds an agy worker. Empty unless the engine switch was set to t3.
     */
    static final ConversationLanes T3_LANES = new ConversationLanes("t3-conversation-turn", ConversationLanes.UNLIMITED, 0, WAKE::post);
    /** The scan loop's longest idle wait; task files other processes write are found within it. */
    static final long IDLE_SCAN_MS = 150;

    static void retirePanelCapabilities() {
        File markers = new File(ROOT, "panel-tools");
        if (!markers.isDirectory()) return;
        try { SkillUninstall.deleteTree(markers.toPath()); }
        catch (Exception interrupted) { System.err.println("Retired Panel capability cleanup failed: " + interrupted.getMessage()); }
    }

    static String read(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) > 0) {
                out.write(b, 0, n);
                if (out.size() > 2097152) throw new IOException("record too large");
            }
            return out.toString("UTF-8");
        }
    }

    static void write(File f, String t) throws Exception {
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(t.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } catch (Exception e) {
            tmp.delete();
            throw e;
        }
        try {
            restrictPrivateFile(tmp);
            if (!tmp.renameTo(f)) throw new IOException("atomic write failed");
        } catch (Exception e) {
            tmp.delete();
            throw e;
        }
        if ("ready".equals(f.getName()) || "cancel".equals(f.getName())) WAKE.post();
    }

    private static void restrictPrivateFile(File file) throws IOException {
        file.setReadable(false, false);
        file.setWritable(false, false);
        file.setExecutable(false, false);
        file.setReadable(true, true);
        file.setWritable(true, true);
        try {
            // While the broker still runs as root, TakuAssistant (UID 1000 system) reads
            // state/policy records directly; 0640 root:system blocks ordinary apps and shell.
            if (Os.getuid() == 0) {
                Os.chown(file.getPath(), -1, Process.SYSTEM_UID);
                Os.chmod(file.getPath(), 0640);
            } else {
                Os.chmod(file.getPath(), 0600);
            }
        } catch (ErrnoException error) {
            throw new IOException("failed to set private file permissions", error);
        } catch (RuntimeException stub) {
            if (!"Stub!".equals(stub.getMessage())) throw stub;
        }
    }

    /**
     * End a task: the `done` marker, then a `subagent` event for the proactive event bus once the marker
     * is durable. Every terminal path goes through here, so bindings on `subagent` see each outcome once.
     */
    static void finish(File dir, String outcome) throws Exception {
        write(new File(dir, "done"), outcome);
        ProactiveEvents.taskFinishedShared(dir, outcome);
    }

    static void state(File dir, JSONObject r, String s, String m) throws Exception {
        JSONObject value = new JSONObject()
                .put("id", r.getString("id"))
                .put("state", s)
                .put("prompt", r.getString("prompt"))
                .put("message", m)
                .put("updatedAt", System.currentTimeMillis());
        // Taku's own messages also carry a stable code, so the GUI shows them in the user's
        // language; `message` stays the English text the Agent and CLI read (BUG-0057).
        // Notes appended after the message (history not synced, Harness receipts) carry codes too.
        String base = m;
        LinkedList<String> notes = new LinkedList<>();
        for (boolean found = base != null; found; ) {
            found = false;
            for (Map.Entry<String, String> note : NOTE_CODES.entrySet()) if (base.endsWith(note.getKey())) {
                base = base.substring(0, base.length() - note.getKey().length());
                notes.addFirst(note.getValue());
                found = true;
            }
        }
        String code = messageCode(base);
        if (code != null) {
            value.put("messageCode", code);
            if (!notes.isEmpty()) value.put("messageNotes", new JSONArray(notes));
        }
        write(new File(dir, "state.json"), value.toString());
    }

    /** Appended to a finished chat turn's message when its history view could not refresh. */
    static final String HISTORY_UNSYNCED = " History has not fully synchronized. Reopen the conversation to refresh.";
    /** Appended when some Harness receipts of the turn could not be saved. */
    static final String HARNESS_INCOMPLETE = " Some Harness receipts have not been saved; native execution results are unchanged.";
    private static final Map<String, String> NOTE_CODES = Map.of(HISTORY_UNSYNCED, "HISTORY_UNSYNCED", HARNESS_INCOMPLETE, "HARNESS_INCOMPLETE");

    private static final Map<String, String> MESSAGE_CODES = Map.ofEntries(
            Map.entry("This turn failed. Please retry.", "TURN_FAILED"),
            Map.entry("Execution timed out. Check the results of any actions.", "TURN_TIMED_OUT"),
            Map.entry("Stopped. Completed actions will not be automatically undone.", "TURN_STOPPED"),
            Map.entry("The conversation was interrupted, but the underlying process has not confirmed stopping. Check the results of any actions.", "STOP_UNCONFIRMED"),
            Map.entry("This turn has ended. See the reply for the actual results.", "TURN_ENDED"),
            Map.entry("The background service restarted without confirming this turn completed. Check any actions already taken before resubmitting.", "BROKER_RESTARTED"),
            Map.entry("Background execution failed. Check the results before retrying.", "BACKGROUND_FAILED"),
            Map.entry("Assistant network connection failed. Check the phone network and local proxy.", "NETWORK_FAILED"),
            Map.entry("Cancelled before execution.", "CANCELLED_BEFORE_START"),
            Map.entry("Taku is working. You can continue using your phone.", "WORKING"),
            Map.entry("Stopping. Completed actions will not be automatically undone.", "STOPPING"),
            Map.entry("Preparing the independent execution screen…", "PREPARING_SCREEN"),
            Map.entry("This device has no connected account. Connect an account to start a conversation; your message draft remains on the phone.", "NO_ACCOUNT"),
            Map.entry("The local task record is damaged. It was preserved and this turn was stopped. Check the results before resubmitting.", "RECORD_DAMAGED"));

    /** The code of one of Taku's own task messages, or null for any other text (a model's own result). */
    static String messageCode(String message) {
        return message == null ? null : MESSAGE_CODES.get(message);
    }

    private interface Binding { void bind() throws IOException; }

    private static void bindEarly(String name, Binding binding) throws IOException {
        try { binding.bind(); }
        catch (IOException taken) { throw new IOException(name + " is held by another process; retrying on restart", taken); }
    }

    private static void waitForUnlock() throws InterruptedException {
        while (true) {
            try {
                if (command("/system/bin/am", "get-started-user-state", "0").contains("RUNNING_UNLOCKED")) return;
            } catch (Exception notReady) {
                // Activity manager not ready yet.
            }
            Thread.sleep(3000);
        }
    }

    static String command(String... a) throws Exception {
        if (CleanupWork.active())
            return BoundedCommand.run(new File("/data/local/agentos/cleanup-output"), CleanupWork.timeout(), a);
        java.lang.Process p = new ProcessBuilder(a).redirectErrorStream(true).start();
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try (InputStream in = p.getInputStream()) {
            byte[] x = new byte[4096];
            int n;
            while ((n = in.read(x)) > 0) b.write(x, 0, n);
        }
        int c = p.waitFor();
        if (c != 0) throw new IOException("command exit=" + c + ": " + b.toString("UTF-8"));
        return b.toString("UTF-8");
    }

    /**
     * Queues an async TASK_UPDATE broadcast and returns at once: a wedged system_server must never hold the
     * lane, the scan loop or startup that changed the task (see BroadcastNotifier).
     */
    static void notifyUser(String id) {
        BroadcastNotifier.SHARED.notifyTask(id);
    }

    static void recoverInterrupted() throws Exception {
        for (File directory : QUEUE.pending()) {
            if (!directory.isDirectory()
                    || !new File(directory, "ready").exists()
                    || new File(directory, "done").exists()) continue;
            // Its turn was re-attached on a detached agy child (AgyAcpChat.reattachOrReap): still running.
            if (AgyAcpChat.adoptedTask(directory.getName())) continue;
            try {
                JSONObject status = new JSONObject(read(new File(directory, "state.json")));
                if ("running".equals(status.optString("state"))) {
                    JSONObject request = new JSONObject(read(new File(directory, "request.json")));
                    state(directory, request, "failed", "The background service restarted without confirming this turn completed. Check any actions already taken before resubmitting.");
                    finish(directory, "failed");
                    notifyUser(request.getString("id"));
                }
            } catch (Exception invalidRecord) {
                quarantine(directory);
            }
        }
    }

    /** Preserve unreadable records in place; one interrupted write must not stop the queue. */
    static void quarantine(File directory) throws Exception {
        File status = new File(directory, "state.json");
        File preserved = new File(directory, "state.invalid.json");
        if (status.exists() && !preserved.exists() && !status.renameTo(preserved)) {
            throw new IOException("cannot preserve invalid state");
        }
        String message = "The local task record is damaged. It was preserved and this turn was stopped. Check the results before resubmitting.";
        write(
                new File(directory, "response.json"),
                new JSONObject().put("ok", false).put("message", message).toString());
        write(
                new File(directory, "state.json"),
                new JSONObject()
                        .put("id", directory.getName())
                        .put("state", "failed")
                        .put("prompt", "")
                        .put("message", message)
                        .put("messageCode", messageCode(message))
                        .toString());
        write(new File(directory, "done"), "invalid-record");
    }

    public static void main(String[] args) throws Exception {
        // Any app can bind an abstract socket name, and apps can run before the user unlocks. Take
        // the broker's names first, then wait for credential-encrypted storage.
        bindEarly("taku-agent-account", AccountBridge::bindEarly);
        bindEarly("taku-agent-native", NativeBridge::bindEarly);
        try { AudioConfigBridge.bindEarly(); } catch (IOException unavailable) { System.err.println("audio config socket unavailable: " + unavailable); }
        waitForUnlock();
        try { command("/system_ext/bin/taku-runtime-start", "broker-setup"); }
        catch (Exception setup) { System.err.println("broker setup failed: " + setup.getMessage()); }
        ROOT.mkdirs();
        TASKS.mkdirs();
        guard = new FileOutputStream(new File(ROOT, "broker.lock"));
        guardLock = guard.getChannel().tryLock();
        if (guardLock == null) return;
        // Before the recursive chown/restorecon below and the first scan: both walk every task directory.
        TaskRetention retention = startRetention();
        if (Process.myUid() == Process.ROOT_UID) {
            command("/system/bin/chown", "system:system", ROOT.getParent());
            command("/system/bin/chown", "-R", "system:system", ROOT.getPath());
            command("/system/bin/restorecon", "-R", ROOT.getPath());
        }
        write(new File(ROOT, "broker.pid"), Integer.toString(Process.myPid()));
        // HaiPro hot update: count this start if a freshly swapped jar is booting and arm its 15 s watchdog.
        OtaUpdateManager.bootGuard(new File(ROOT, "haipro"), OtaNativeHealth::check);
        // Before the native socket: agent tools and the user surface may use the bus as soon as they are served.
        // The bus runs its own one-second timer, since this loop is blocked while a task runs. Before
        // recoverInterrupted, so a turn the restart ends as failed still reaches `subagent` bindings.
        ProactiveEvents.install(new File(ROOT, "events"), TASKS, TaskBroker::notifyUser);
        HaiproControl.install(new File(ROOT, "haipro"));
        BroadcastNotifier.SHARED.addTaskListener(HaiproControl::onTaskFinished);
        // T3-owned conversations (engine switch `t3`): their chat side, asked first by the routing points.
        T3EngineManager.chat = T3EngineChat.HOOK;
        // Switch at t3: bring the local T3 server up in the background (never delays the broker or touches agy).
        T3EngineManager.warmUpInBackground();
        // `sessions/*` is the single chat's conversation desk: these conversations stay out of sight and out of reach.
        HaiproControl.hideSessions(id -> SessionRemovalRuntime.pending(id) || MemoryGen.owns(id));
        // ...and its writes (create, send, stop, rename, archive, unarchive, delete) take the conversation list's own paths.
        HaiproControl.controlSessions(new BrokerSessionActuator());
        // `screen/*` target local:bg: the existing background screen, behind its own user-takeover gate.
        HaiproControl.attachLocalScreen(new ScreenHubLocalDriver());
        // Completed glasses Live AI call summaries appear directly in Single Chat without waking a turn.
        HaiproControl.attachGlassesBubblePublisher(TaskBroker::publishGlassesCallBubble);
        // agy turns the previous broker left running on a detached child are re-attached (their tasks stay
        // running); every other agy process it left behind holds its dead MCP grants and is ended.
        AgyAcpChat.reattachOrReap();
        recoverInterrupted();
        // Direct agy turns the previous broker left in progress end as interrupted (no dangling inProgress),
        // except the re-attached ones, which this runtime is running again.
        AgyAcpChat.restoreViews();
        retirePanelCapabilities();
        AccountBridge.start();
        NativeBridge.start();
        // Re-attached turns bring their conversations up to date and stream on from the journal.
        AgyAcpChat.resumeAdopted();
        // Task updates queued so far (recoverInterrupted's failures) go out now that the app can reach the broker.
        BroadcastNotifier.SHARED.open();
        // Build properties and the app catalog load in the background, not in the first turn.
        TurnPrefetch.device();
        // Serving: a swapped jar now proves itself over the native socket, then commits (or restores the old jar).
        OtaUpdateManager.brokerServing();
        scheduleRetention(retention);
        for (; ; ) {
            List<File> dirs = QUEUE.pending();
            if (!dirs.isEmpty()) {
                ConversationLanes.Scan scan = AGY_LANES.scan(), t3Scan = T3_LANES.scan();
                for (File dir : dirs) {
                    // Re-checked per entry: work run earlier in this pass (controls pumped by a turn) may have ended it.
                    if (!dir.isDirectory()
                            || !new File(dir, "ready").exists()
                            || new File(dir, "done").exists()) continue;
                    // Already on its lane: that lane stays busy, so its later turns wait without a re-read.
                    if (AGY_LANES.running(dir.getName()) || T3_LANES.running(dir.getName())) continue;
                    JSONObject t3 = T3EngineChat.turn(dir);
                    if (t3 != null) {
                        // The main chat switched to T3 while its agy turn still runs: wait for that turn, never run both.
                        if (AGY_LANES.busy(t3.getString("conversationId"))) continue;
                        t3Scan.offer(t3.getString("conversationId"), dir.getName(), t3.has("eventWake"), () -> runT3(dir, t3));
                        continue;
                    }
                    JSONObject agy = agyTurn(dir);
                    if (agy != null) {
                        String thread = agy.getString("conversationId");
                        // ...and the other way round: switched back to agy while its T3 turn still runs.
                        if (T3_LANES.busy(thread) || T3EngineChat.busy(thread)) continue;
                        // Started early: the memory and device reads overlap the agent's session setup.
                        if (scan.offer(thread, dir.getName(), agy.has("eventWake"), () -> runAgy(dir, agy)))
                            TurnPrefetch.turn(agy.optString("prompt"));
                        continue;
                    }
                    if (waitsForT3(dir)) continue;
                    runOrFail(dir, () -> run(dir));
                }
            }
            CodexAppServer.tick();
            WAKE.await(IDLE_SCAN_MS);
        }
    }

    /**
     * Finished task directories are pruned once at start (synchronously, holding the broker lock, before
     * anything walks them) and then every {@link TaskRetention#INTERVAL_MS} on a daemon thread. A task a lane
     * still holds is never removed; {@link #QUEUE} forgets what is removed.
     */
    static TaskRetention startRetention() {
        TaskRetention retention = new TaskRetention(TASKS.toPath(), new File(ROOT, "tasks-pruned").toPath(),
                System::currentTimeMillis, name -> AGY_LANES.running(name) || T3_LANES.running(name), QUEUE::forget);
        pruneTasks(retention);
        return retention;
    }

    static void scheduleRetention(TaskRetention retention) {
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "task-retention");
            thread.setDaemon(true);
            thread.setPriority(Thread.MIN_PRIORITY);
            return thread;
        });
        timer.scheduleWithFixedDelay(() -> pruneTasks(retention), TaskRetention.INTERVAL_MS, TaskRetention.INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    private static void pruneTasks(TaskRetention retention) {
        try {
            TaskRetention.Result result = retention.prune();
            if (result.removed > 0) System.err.println("task retention: " + result);
        } catch (Throwable failure) {
            System.err.println("task retention failed: " + failure.getClass().getSimpleName());
        }
    }

    private interface Work { void run() throws Exception; }

    /** Runs one task; a failure ends it as failed (or quarantines a record that cannot be read). */
    private static void runOrFail(File dir, Work work) throws Exception {
        try {
            work.run();
        } catch (Exception e) {
            try {
                JSONObject r = new JSONObject(read(new File(dir, "request.json")));
                JSONObject diagnostic = new JSONObject().put("type", e.getClass().getName());
                if (e.getStackTrace().length > 0)
                    diagnostic.put("site", e.getStackTrace()[0].toString());
                String detail = e.getMessage() == null ? "" : e.getMessage();
                if (detail.startsWith("Assistant connection") || detail.startsWith("command exit="))
                    diagnostic.put("operationError", detail.substring(0, Math.min(detail.length(), 400)));
                write(new File(dir, "diagnostic.json"), diagnostic.toString());
                state(dir, r, "failed", detail.startsWith("Assistant network connection failed")
                        ? detail : "Background execution failed. Check the results before retrying.");
                CodexAppServer.writePanelCompletion(dir, r, "failed");
                notifyUser(r.getString("id"));
                finish(dir, "failed");
            } catch (Exception invalidRecord) {
                quarantine(dir);
            }
        }
    }

    /**
     * The request of [dir] when it is a chat turn of a conversation agy owns (it then runs on that
     * conversation's lane); null for everything else, which runs on the scan loop as before, including
     * records or ownership that cannot be read ({@link #run} reports those).
     */
    static JSONObject agyTurn(File dir) {
        try {
            JSONObject r = new JSONObject(read(new File(dir, "request.json")));
            if ("agent_control".equals(r.optString("kind")) || !r.has("conversationId")) return null;
            return AgyAcpSessions.AGY.equals(NativeBridge.agySessions.runtime(r.optString("conversationId"))) ? r : null;
        } catch (Exception unreadable) {
            return null;
        }
    }

    /**
     * True for a chat turn of a conversation whose T3 turn still runs (the main chat switched back from T3):
     * it waits on the queue instead of running beside it. Nothing T3 runs means false without a read.
     */
    static boolean waitsForT3(File dir) {
        if (T3_LANES.active() == 0 && !T3EngineChat.anyBusy()) return false;
        try {
            JSONObject r = new JSONObject(read(new File(dir, "request.json")));
            if ("agent_control".equals(r.optString("kind")) || !r.has("conversationId")) return false;
            String thread = r.optString("conversationId");
            return T3_LANES.busy(thread) || T3EngineChat.busy(thread);
        } catch (Exception unreadable) {
            return false;
        }
    }

    /** One agy turn on its conversation's lane: the scan loop keeps serving controls and Codex meanwhile. */
    private static void runAgy(File dir, JSONObject r) {
        try {
            runOrFail(dir, () -> {
                AgyAcpChat.run(dir, r, false);
                notifyUser(r.getString("id"));
            });
        } catch (Exception lost) {
            System.err.println("agy lane task not recorded: " + lost.getClass().getSimpleName());
        }
    }

    /** One T3 Engine turn on its conversation's lane. */
    private static void runT3(File dir, JSONObject r) {
        try {
            runOrFail(dir, () -> {
                T3EngineChat.run(dir, r);
                notifyUser(r.getString("id"));
            });
        } catch (Exception lost) {
            System.err.println("t3 lane task not recorded: " + lost.getClass().getSimpleName());
        }
    }

    static boolean handlingControls;

    static void controls() throws Exception {
        if (handlingControls) return;
        handlingControls = true;
        try {
            for (File directory : QUEUE.pending()) {
                if (!directory.isDirectory()
                        || !new File(directory, "ready").exists()
                        || new File(directory, "done").exists()) continue;
                JSONObject request;
                try {
                    request = new JSONObject(read(new File(directory, "request.json")));
                } catch (Exception invalidRecord) {
                    quarantine(directory);
                    continue;
                }
                if ("agent_control".equals(request.optString("kind")))
                    CodexAppServer.control(directory, request);
            }
        } finally {
            handlingControls = false;
        }
    }

    /** The task message when conversation ownership (agy-acp/sessions.json) cannot be read. */
    static String ownershipUnreadable() {
        return "This conversation's runtime record could not be read, so it was not sent to any model. Nothing was changed; the record is kept for recovery.";
    }

    static void run(File dir) throws Exception {
        JSONObject r = new JSONObject(read(new File(dir, "request.json")));
        if ("agent_control".equals(r.optString("kind"))) {
            CodexAppServer.control(dir, r);
            return;
        }
        // A conversation keeps the runtime it was created with: T3- and agy-owned chats never reach Codex.
        // The main chat mirrored to T3 (engine switch t3) runs there too until the switch goes back to agy.
        if (r.has("conversationId") && T3EngineManager.routedToT3(r.optString("conversationId"))) {
            T3EngineChat.run(dir, r);
            notifyUser(r.getString("id"));
            return;
        }
        if (r.has("conversationId")) {
            String owner;
            try { owner = NativeBridge.agySessions.runtime(r.optString("conversationId")); }
            catch (IOException unreadable) {
                // Ownership unknown: never guess Codex for what may be an agy conversation.
                state(dir, r, "failed", ownershipUnreadable());
                CodexAppServer.writePanelCompletion(dir, r, "failed");
                write(new File(dir, "done"), "failed");
                notifyUser(r.getString("id"));
                return;
            }
            if (AgyAcpSessions.AGY.equals(owner)) {
                AgyAcpChat.run(dir, r);
                notifyUser(r.getString("id"));
                return;
            }
        }
        // The composer's catalog follows the default connection; a Codex chat never receives an agy model.
        if (r.has("conversationId") && ModelConnection.agyDefault()) { r.remove("model"); r.remove("effort"); }
        if (new File(dir, "cancel").exists()) {
            state(dir, r, "cancelled", "Cancelled before execution.");
            CodexAppServer.writePanelCompletion(dir, r, "cancelled");
            finish(dir, "cancelled");
            notifyUser(r.getString("id"));
            return;
        }
        state(dir, r, "running", "Preparing the independent execution screen…");
        notifyUser(r.getString("id"));
        Thread.sleep(700);
        File contextImage = new File(dir, "context.png");
        if (!r.has("conversationId")) {
            command("/system/bin/screencap", "-p", contextImage.getPath());
            r.put("screenshot", contextImage.getPath());
        }
        command("/system_ext/bin/phone-display", "start");
        String id = command("/system_ext/bin/phone-display", "id").trim();
        if (!id.matches("[1-9][0-9]*")) throw new IOException("invalid virtual display ID");
        write(new File(dir, "display.id"), id);
        String primary = command("/system/bin/dumpsys", "activity", "activities");
        write(new File(dir, "activity-before.txt"), primary);
        r.put("displayId",id);
        CodexAppServer.run(dir, r);
        notifyUser(r.getString("id"));
    }

    /**
     * Emits a visible Markdown call-summary bubble directly into Single Chat (or [threadId]) via
     * {@link AgentViews} without starting an unsolicited LLM turn. Idempotent by turn ID.
     */
    static boolean publishGlassesCallBubble(String threadId, String callId, String markdown,
                                            long startedAtMs, long endedAtMs) {
        if (threadId == null || threadId.isEmpty() || markdown == null || markdown.isEmpty()) return false;
        try {
            if (T3EngineManager.ownedByT3(threadId)) {
                T3EngineChat.view(threadId);
            } else {
                try { AgyAcpChat.ensureView(threadId); }
                catch (Exception ignored) { /* Codex or preloaded view: snapshot check below */ }
            }
            JSONObject snap = AgentViews.snapshot(threadId);
            if (snap == null) return false;
            String turnId = GlassesCallStore.CALL_TURN_PREFIX + callId;
            JSONArray turns = snap.optJSONArray("turns");
            if (turns != null) {
                for (int i = 0; i < turns.length(); i++) {
                    JSONObject t = turns.optJSONObject(i);
                    if (t != null && turnId.equals(t.optString("id"))) return true;
                }
            }
            String itemId = turnId + "-summary";
            long startedSec = startedAtMs > 0L ? startedAtMs / 1000L : System.currentTimeMillis() / 1000L;
            AgentViews.event(new JSONObject()
                    .put("method", "turn/started")
                    .put("params", new JSONObject()
                            .put("threadId", threadId)
                            .put("turn", new JSONObject()
                                    .put("id", turnId)
                                    .put("status", "inProgress")
                                    .put("startedAt", startedSec)
                                    .put("items", new JSONArray()))));
            AgentViews.event(new JSONObject()
                    .put("method", "item/started")
                    .put("params", new JSONObject()
                            .put("threadId", threadId)
                            .put("turnId", turnId)
                            .put("item", new JSONObject()
                                    .put("id", itemId)
                                    .put("type", "agentMessage")
                                    .put("text", "")
                                    .put("phase", "final_answer"))));
            AgentViews.event(new JSONObject()
                    .put("method", "item/completed")
                    .put("params", new JSONObject()
                            .put("threadId", threadId)
                            .put("turnId", turnId)
                            .put("item", new JSONObject()
                                    .put("id", itemId)
                                    .put("type", "agentMessage")
                                    .put("text", markdown)
                                    .put("phase", "final_answer"))));
            AgentViews.event(new JSONObject()
                    .put("method", "turn/completed")
                    .put("params", new JSONObject()
                            .put("threadId", threadId)
                            .put("turn", new JSONObject()
                                    .put("id", turnId)
                                    .put("status", "completed")
                                    .put("items", new JSONArray()))));
            try { AgentViews.index(); } catch (Exception ignored) {}
            return true;
        } catch (Exception failure) {
            System.err.println("HaiPro glasses bubble publish error: " + failure.getMessage());
            return false;
        }
    }
}
