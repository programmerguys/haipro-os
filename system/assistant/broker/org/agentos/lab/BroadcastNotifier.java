package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * The broker's broadcasts to the assistant app (task updates, workspace revocations).
 *
 * <p>A plain {@code am broadcast} waits until every receiver has run. When system_server's broadcast dispatch
 * is wedged it never returns, and {@code cmd} hands its stdout to system_server, so a caller reading that pipe
 * to EOF stays blocked even after {@code am} itself is gone. On a Pixel 9 that froze the conversation lane that
 * sent the update, and at startup (recoverInterrupted) it froze the broker before the native socket was served.
 *
 * <p>So every broadcast here: is {@code --async} (am returns once the intent is queued); runs with stdin and
 * output on /dev/null, so there is no pipe anyone can hold open; gets a bounded wait, after which the child is
 * killed and abandoned; and runs on one daemon thread, so the lane or startup thread that posts it never waits
 * on Android at all. Posts made before {@link #open()} (crash recovery runs before the native socket exists)
 * are held and sent once the broker is serving.
 */
final class BroadcastNotifier {
    static final long TIMEOUT_MS = 5_000;
    private static final File NULL = new File("/dev/null");

    interface Sender { void send(String[] arguments); }

    static final BroadcastNotifier SHARED = new BroadcastNotifier(arguments -> deliver(TIMEOUT_MS, arguments));

    static String[] taskUpdate(String id) {
        return new String[] {
            "/system/bin/am", "broadcast", "--async",
            "-a", "org.agentos.assistant.TASK_UPDATE",
            "-n", "org.agentos.assistant/.TaskNotificationReceiver",
            "--es", "task_id", id,
        };
    }

    static String[] revocation(int userId, String receipt) {
        return new String[] {
            "/system/bin/am", "broadcast", "--async",
            "--user", Integer.toString(userId),
            "-a", "org.agentos.assistant.WORKSPACE_REVOKED",
            "-n", "org.agentos.assistant/.TaskNotificationReceiver",
            "--es", "revocation", receipt,
        };
    }

    /**
     * Runs one command with no pipe attached and waits at most {@code timeoutMs}. A child still running then is
     * killed and not waited for again (the JVM reaps it); descendants holding its fds cannot delay the caller,
     * since the caller reads nothing. Returns whether it exited 0 in time.
     */
    static boolean deliver(long timeoutMs, String... arguments) {
        java.lang.Process process;
        try {
            process = new ProcessBuilder(arguments)
                    .redirectInput(ProcessBuilder.Redirect.from(NULL))
                    .redirectOutput(ProcessBuilder.Redirect.to(NULL))
                    .redirectErrorStream(true)
                    .start();
        } catch (IOException unavailable) {
            System.err.println("notification: " + unavailable);
            return false;
        }
        try {
            if (process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                int code = process.exitValue();
                if (code != 0) System.err.println("notification: exit=" + code);
                return code == 0;
            }
            System.err.println("notification: no exit within " + timeoutMs + " ms; abandoned");
            return false;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private final Sender sender;
    /** In-process observers of task changes (Fusion FM-0 seam: how FusionTasks learns a phone task changed). */
    private final java.util.List<java.util.function.Consumer<String>> taskListeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** Keyed so repeated updates for one task coalesce: the app re-reads the task's state on each one anyway. */
    private final LinkedHashMap<String, String[]> pending = new LinkedHashMap<>();
    private boolean open;
    private boolean sending;

    BroadcastNotifier(Sender sender) { this.sender = sender; }

    void notifyTask(String id) {
        // Listeners run on the caller's thread and must stay quick; a failing one is logged and never stops the broadcast.
        for (java.util.function.Consumer<String> listener : taskListeners) {
            try { listener.accept(id); }
            catch (RuntimeException | LinkageError failed) { System.err.println("notification: task listener failed: " + failed); }
        }
        post("task:" + id, taskUpdate(id));
    }

    /** Adds an in-process observer of {@link #notifyTask}; the broadcast itself is unchanged. */
    void addTaskListener(java.util.function.Consumer<String> listener) {
        if (listener == null) throw new IllegalArgumentException("listener");
        taskListeners.add(listener);
    }

    /** Never blocks on the send; a key already waiting keeps its place and is sent once. */
    void post(String key, String[] arguments) {
        synchronized (pending) {
            pending.putIfAbsent(key, arguments);
            pending.notifyAll();
        }
    }

    /** Starts sending (once); called when the broker serves its native socket. */
    void open() {
        synchronized (pending) {
            if (open) return;
            open = true;
        }
        Thread worker = new Thread(this::drain, "taku-broadcasts");
        worker.setDaemon(true);
        worker.start();
    }

    /** Waiting posts plus the one being sent, for tests and diagnostics. */
    int backlog() {
        synchronized (pending) { return pending.size() + (sending ? 1 : 0); }
    }

    private void drain() {
        while (true) {
            String[] next;
            synchronized (pending) {
                sending = false;
                while (pending.isEmpty()) {
                    try { pending.wait(); }
                    catch (InterruptedException stopped) { return; }
                }
                Iterator<Map.Entry<String, String[]>> first = pending.entrySet().iterator();
                next = first.next().getValue();
                first.remove();
                sending = true;
            }
            try { sender.send(next); }
            catch (RuntimeException failed) { System.err.println("notification: " + failed); }
        }
    }
}
