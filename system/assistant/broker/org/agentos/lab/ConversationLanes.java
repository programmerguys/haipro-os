package org.agentos.lab;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Runs whole turns off the broker's scan loop: one conversation's tasks strictly one after another,
 * different conversations side by side on daemon threads. With {@code workers} 0 ({@link #UNLIMITED}, what
 * the broker uses) there is no cap: every conversation with a queued turn runs at once, so many Bots work in
 * parallel. A positive {@code workers} is an optional cap; then background work (a proactive event wake, a
 * memory hand-over) may hold at most {@code backgroundLimit} of them, so a conversation the user is typing in
 * always finds a free worker. Without a cap that reservation is moot and {@code backgroundLimit} is ignored.
 *
 * <p>Only the scan loop submits; ordering inside a conversation is the scan's job: it offers a
 * conversation's tasks oldest first and stops offering that conversation's later tasks in the same
 * scan once one was refused ({@link Scan}).
 */
final class ConversationLanes {
    /** {@code workers} value for no cap on conversations running at once. */
    static final int UNLIMITED = 0;
    private final int workers, backgroundLimit;
    private final ExecutorService executor;
    private final Runnable onIdle;
    // Guarded by this.
    private final Map<String, String> running = new HashMap<>(); // lane -> task
    private final Set<String> tasks = new HashSet<>();
    private int background;

    ConversationLanes(String name, int workers, int backgroundLimit, Runnable onIdle) {
        if (workers < 0 || backgroundLimit < 0 || workers > 0 && backgroundLimit > workers) throw new IllegalArgumentException("lanes");
        this.workers = workers;
        this.backgroundLimit = backgroundLimit;
        this.onIdle = onIdle == null ? () -> {} : onIdle;
        java.util.concurrent.ThreadFactory daemon = r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        };
        // No cap: idle threads are reused and end after a minute, so the pool holds only what is running.
        this.executor = workers == UNLIMITED ? Executors.newCachedThreadPool(daemon) : Executors.newFixedThreadPool(workers, daemon);
    }

    /** True while [task] runs (or was accepted to run) on a worker. */
    synchronized boolean running(String task) { return tasks.contains(task); }

    /** True while some task of [lane] runs. */
    synchronized boolean busy(String lane) { return running.containsKey(lane); }

    synchronized int active() { return running.size(); }

    /**
     * Starts [work] for [task] of [lane] when the lane is idle and a worker is free (and, for
     * [isBackground] work, the background share is not used up). False when it must wait.
     */
    boolean submit(String lane, String task, boolean isBackground, Runnable work) {
        synchronized (this) {
            if (running.containsKey(lane) || tasks.contains(task)) return false;
            if (workers != UNLIMITED && running.size() >= workers) return false;
            if (workers != UNLIMITED && isBackground && background >= backgroundLimit) return false;
            running.put(lane, task);
            tasks.add(task);
            if (isBackground) background++;
        }
        try {
            executor.execute(() -> {
                try { work.run(); }
                catch (Throwable failure) { System.err.println("conversation lane task failed: " + failure.getClass().getSimpleName()); }
                finally { release(lane, task, isBackground); }
            });
        } catch (RuntimeException rejected) {
            release(lane, task, isBackground);
            return false;
        }
        return true;
    }

    private void release(String lane, String task, boolean isBackground) {
        synchronized (this) {
            running.remove(lane, task);
            tasks.remove(task);
            if (isBackground) background--;
        }
        onIdle.run();
    }

    /** Test and shutdown helper: waits for the running tasks to end. */
    boolean shutdown(long millis) throws InterruptedException {
        executor.shutdown();
        return executor.awaitTermination(millis, TimeUnit.MILLISECONDS);
    }

    /**
     * One pass of the scan loop over the queue: a conversation whose earlier task is running or was
     * refused in this pass gets none of its later tasks started, so its turns keep their order.
     */
    final class Scan {
        private final Set<String> held = new HashSet<>();

        /** Offers [task]; false when it must wait (its lane is busy or held, or no worker is free). */
        boolean offer(String lane, String task, boolean isBackground, Runnable work) {
            if (running(task)) { held.add(lane); return false; }
            if (held.contains(lane) || !submit(lane, task, isBackground, work)) { held.add(lane); return false; }
            return true;
        }
    }

    Scan scan() { return new Scan(); }

    /** Wakes the scan loop early when a task is added or ends, instead of its fixed idle sleep. */
    static final class Signal {
        private boolean pending;

        synchronized void post() { pending = true; notifyAll(); }

        /** Waits up to [millis] for a {@link #post} (returns at once if one is pending) and consumes it. */
        synchronized boolean await(long millis) throws InterruptedException {
            long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
            while (!pending) {
                long left = TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime());
                if (left <= 0) return false;
                wait(left);
            }
            pending = false;
            return true;
        }
    }
}
