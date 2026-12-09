package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The broker's app broadcasts must never hold the thread that posts them: on a Pixel 9 a wedged system_server
 * kept a synchronous `am broadcast` (and the stdout pipe it handed to system_server) open forever, freezing a
 * conversation lane, and at startup freezing the broker before its native socket was served.
 *
 * Args: the TaskBroker.java and WorkspaceControl.java sources, and a scratch directory.
 */
public final class BroadcastNotifierTest {
    private static int checks;

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        checks++;
    }

    public static void main(String[] args) throws Exception {
        String broker = Files.readString(new File(args[0]).toPath());
        String workspace = Files.readString(new File(args[1]).toPath());
        File scratch = new File(args[2]);
        asyncArguments(broker, workspace);
        wedgedChild(scratch);
        exitedChildLeakedPipe(scratch);
        interruptedCaller(scratch);
        heldUntilOpen();
        posterNeverBlocks(scratch);
        startupOrder(broker);
        System.out.println("BroadcastNotifierTest: " + checks + " checks passed");
    }

    /** ① Every broker broadcast is `am broadcast --async`, and none still goes through the reading command(). */
    static void asyncArguments(String broker, String workspace) {
        List<String> task = Arrays.asList(BroadcastNotifier.taskUpdate("t-1"));
        check(task.subList(0, 3).equals(List.of("/system/bin/am", "broadcast", "--async")), "task update is async: " + task);
        check(task.contains("org.agentos.assistant.TASK_UPDATE") && task.get(task.size() - 1).equals("t-1"), "task update target and id");
        List<String> revoked = Arrays.asList(BroadcastNotifier.revocation(10, "{}"));
        check(revoked.subList(0, 3).equals(List.of("/system/bin/am", "broadcast", "--async")), "revocation is async: " + revoked);
        check(revoked.containsAll(List.of("--user", "10", "org.agentos.assistant.WORKSPACE_REVOKED", "{}")), "revocation target");
        String notify = body(broker, "static void notifyUser(String id)");
        check(notify.contains("BroadcastNotifier.SHARED.notifyTask(id)") && !notify.contains("command("),
                "notifyUser queues instead of running am inline: " + notify);
        check(!broker.contains("\"broadcast\"") && !workspace.contains("\"broadcast\""),
                "no synchronous am broadcast left in TaskBroker or WorkspaceControl");
    }

    /** ② A child that never exits, with a grandchild that keeps its stdout too: back within the bound. */
    static void wedgedChild(File scratch) throws Exception {
        File pid = new File(scratch, "wedged.pid");
        long started = System.nanoTime();
        boolean ok = BroadcastNotifier.deliver(300, "/bin/sh", "-c", "sleep 30 & echo $! > " + pid + "; echo started; exec sleep 30");
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        check(!ok, "a wedged broadcast reports failure");
        check(ms < 2_000, "a wedged broadcast returns within its bound, took " + ms + " ms");
        killRecorded(pid);
    }

    /** ② am exits but a descendant (system_server, here a grandchild) still holds the output: no wait at all. */
    static void exitedChildLeakedPipe(File scratch) throws Exception {
        File pid = new File(scratch, "leaked.pid");
        long started = System.nanoTime();
        boolean ok = BroadcastNotifier.deliver(5_000, "/bin/sh", "-c", "sleep 30 & echo $! > " + pid + "; echo queued; exit 0");
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        check(ok, "an exited broadcast with a leaked fd still succeeds");
        check(ms < 2_000, "a leaked output fd does not hold the caller, took " + ms + " ms");
        killRecorded(pid);
        check(!BroadcastNotifier.deliver(2_000, "/bin/sh", "-c", "exit 3"), "a failing broadcast reports failure");
        check(!BroadcastNotifier.deliver(2_000, new File(scratch, "missing-am").getPath()), "a missing binary reports failure");
    }

    static void interruptedCaller(File scratch) {
        Thread.currentThread().interrupt();
        long started = System.nanoTime();
        boolean ok = BroadcastNotifier.deliver(5_000, "/bin/sh", "-c", "exec sleep 30");
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        check(!ok && Thread.interrupted(), "an interrupted caller returns at once and keeps its interrupt");
        check(ms < 2_000, "interrupt is honoured, took " + ms + " ms");
    }

    /** ③ Posts before open() (recoverInterrupted, before the native socket) send nothing and return at once. */
    static void heldUntilOpen() throws Exception {
        List<String> sent = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch two = new CountDownLatch(2);
        BroadcastNotifier notifier = new BroadcastNotifier(arguments -> { sent.add(arguments[arguments.length - 1]); two.countDown(); });
        notifier.notifyTask("a");
        notifier.notifyTask("b");
        notifier.notifyTask("a");
        Thread.sleep(100);
        check(sent.isEmpty() && notifier.backlog() == 2, "nothing is sent before open, repeats coalesce: " + sent);
        notifier.open();
        notifier.open();
        check(two.await(2, TimeUnit.SECONDS), "held posts go out after open");
        Thread.sleep(50);
        check(sent.equals(List.of("a", "b")), "in posting order, once each: " + sent);
    }

    /** ② ③ Real wedged children behind the queue: posting stays instant and the backlog still drains in bounded time. */
    static void posterNeverBlocks(File scratch) throws Exception {
        File pids = new File(scratch, "queue.pids");
        BroadcastNotifier notifier = new BroadcastNotifier(arguments ->
                BroadcastNotifier.deliver(200, "/bin/sh", "-c", "sleep 30 & echo $! >> " + pids + "; exec sleep 30"));
        notifier.open();
        long started = System.nanoTime();
        for (int i = 0; i < 50; i++) notifier.notifyTask("task-" + (i % 3));
        long postMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        check(postMs < 200, "50 posts against a wedged system_server return at once, took " + postMs + " ms");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (notifier.backlog() > 0 && System.nanoTime() < deadline) Thread.sleep(20);
        check(notifier.backlog() == 0, "the coalesced backlog drains in bounded time");
        for (String line : Files.readAllLines(pids.toPath())) kill(line);
    }

    /** ③ The broker opens the queue only after the native socket, and recovery posts before it. */
    static void startupOrder(String broker) {
        String main = body(broker, "public static void main(String[] args)");
        int recover = main.indexOf("recoverInterrupted();");
        int nativeStart = main.indexOf("NativeBridge.start();");
        int open = main.indexOf("BroadcastNotifier.SHARED.open();");
        check(recover > 0 && nativeStart > recover && open > nativeStart,
                "recover, then NativeBridge.start, then open: " + recover + "/" + nativeStart + "/" + open);
    }

    private static String body(String source, String signature) {
        int start = source.indexOf(signature);
        check(start >= 0, "found " + signature);
        int depth = 0;
        for (int i = source.indexOf('{', start); i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '{') depth++;
            else if (c == '}' && --depth == 0) return source.substring(start, i + 1);
        }
        throw new AssertionError("unterminated " + signature);
    }

    private static void killRecorded(File pid) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!pid.exists() && System.nanoTime() < deadline) Thread.sleep(10);
        if (pid.exists()) for (String line : Files.readAllLines(pid.toPath())) kill(line);
    }

    private static void kill(String pid) {
        if (pid.isBlank()) return;
        ProcessHandle.of(Long.parseLong(pid.trim())).ifPresent(ProcessHandle::destroyForcibly);
    }
}
