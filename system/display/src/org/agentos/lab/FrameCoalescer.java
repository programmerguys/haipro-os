package org.agentos.lab;

import java.util.function.LongSupplier;

/** Runs on one handler. Acquire frames only when the scheduled consumer runs. */
final class FrameCoalescer implements AutoCloseable {
    interface Scheduler {
        void postDelayed(Runnable task, long delayMs);
        void remove(Runnable task);
    }

    private final LongSupplier clock;
    private final Scheduler scheduler;
    private final Runnable consume;
    private long intervalMs;
    private final Runnable delivery = this::deliver;
    private boolean pending, closed, delivered;
    private long lastDelivery;

    FrameCoalescer(LongSupplier clock, Scheduler scheduler, long intervalMs, Runnable consume) {
        if (intervalMs < 0) throw new IllegalArgumentException("Negative frame interval");
        this.clock = clock;
        this.scheduler = scheduler;
        this.intervalMs = intervalMs;
        this.consume = consume;
    }

    void onFrameAvailable() {
        if (closed || pending) return;
        pending = true;
        long delay = delivered ? Math.max(0, intervalMs - (clock.getAsLong() - lastDelivery)) : 0;
        scheduler.postDelayed(delivery, delay);
    }

    // Must run on the frame handler. Keep the last delivery time and never discard
    // the final queued frame, even when a policy changes halfway through a wait.
    void setIntervalMs(long value) {
        if (value < 0) throw new IllegalArgumentException("Negative frame interval");
        if (closed || value == intervalMs) return;
        intervalMs = value;
        if (pending && delivered) {
            scheduler.remove(delivery);
            long elapsed = clock.getAsLong() - lastDelivery;
            scheduler.postDelayed(delivery, Math.max(0, intervalMs - elapsed));
        }
    }

    boolean hasPendingFrame() { return pending; }

    private void deliver() {
        if (closed) return;
        pending = false;
        delivered = true;
        lastDelivery = clock.getAsLong();
        consume.run();
    }

    @Override public void close() {
        closed = true;
        pending = false;
        scheduler.remove(delivery);
    }
}
