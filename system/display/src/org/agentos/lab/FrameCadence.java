// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.util.concurrent.Executor;
import java.util.function.IntSupplier;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

/**
 * One per virtual display. All mutation is on the frame handler; only a bounded, immutable
 * decision goes back to the handler. No frame or identifier is sent to an extension.
 */
final class FrameCadence implements AutoCloseable {
    static final int DEFAULT_MS = 200;
    static final int MIN_MS = 80;
    static final int MAX_MS = 400;
    static final long VIEWER_MS = 1000;
    static final long TIMEOUT_MS = 3000;
    static final long LEASE_MS = 30000;

    interface Owner {
        Decision evaluate(boolean viewing, int encodedBytes) throws Exception;
    }
    record Decision(String revision, int intervalMs) {
        Decision {
            if (revision == null || !revision.matches("[a-f0-9]{64}")
                    || intervalMs < MIN_MS || intervalMs > MAX_MS)
                throw new IllegalArgumentException("INVALID_DECISION");
        }
    }
    record State(long epoch, boolean enabled, boolean viewing, String revision,
                 int intervalMs, String status) {
        int viewerInterval() { return Math.min(DEFAULT_MS, intervalMs); }
    }
    private final LongSupplier clock;
    private final Executor worker, handler;
    private final Owner owner;
    private final LongConsumer apply;
    private final IntSupplier bytes;
    private volatile State state = new State(0, false, false, "builtin", DEFAULT_MS, "OFF");
    private long lastRead = -VIEWER_MS, lastAttempt, published, epoch;
    private boolean busy, enabled, viewing, closed, dirty;

    FrameCadence(LongSupplier clock, Executor handler, Executor worker, Owner owner,
                 IntSupplier bytes, LongConsumer apply) {
        this.clock=clock;
        this.handler=handler;
        this.worker=worker;
        this.owner=owner;
        this.bytes=bytes;
        this.apply=apply;
    }

    State status() { return state; }

    void configure(boolean on) {
        if (closed) return;
        enabled=on;
        invalidate(on ? "PENDING" : "OFF");
        tick();
    }

    void viewed() {
        if (closed) return;
        lastRead=clock.getAsLong();
        if (enabled && !viewing) tick();
    }

    private void invalidate(String reason) {
        epoch++;
        dirty=enabled;
        apply.accept(DEFAULT_MS);
        state=new State(epoch,enabled,viewing,"builtin",DEFAULT_MS,reason);
    }

    /** Use the host's existing heartbeat, not a second timer or a per-frame RPC. */
    void tick() {
        if (closed || !enabled) return;
        long now=clock.getAsLong();
        boolean watched=now-lastRead<VIEWER_MS;
        if (watched!=viewing) {
            viewing=watched;
            invalidate("PENDING");
        }
        if (busy) {
            if (now-lastAttempt>=TIMEOUT_MS) fail("TIMEOUT");
            return;
        }
        if (!dirty && now-published<LEASE_MS) return;
        if (!dirty) invalidate("PENDING");
        final long ticket=epoch;
        final int size=bytes.getAsInt();
        lastAttempt=now;
        dirty=false;
        busy=true;
        try {
            worker.execute(() -> {
                Decision result=null;
                try { result=owner.evaluate(watched,size); }
                catch (Exception ignored) { /* An absent, rejected or invalid owner means builtin. */ }
                final Decision value=result;
                handler.execute(() -> accept(ticket,value));
            });
        } catch (RuntimeException rejected) {
            busy=false;
            fail("UNAVAILABLE");
        }
    }

    private void fail(String status) {
        enabled=false;
        invalidate(status);
    }

    private void accept(long ticket, Decision value) {
        busy=false;
        if (closed || !enabled) return;
        long now=clock.getAsLong();
        if (ticket!=epoch || (now-lastRead<VIEWER_MS)!=viewing) { tick(); return; }
        if (now-lastAttempt>=TIMEOUT_MS) { fail("TIMEOUT"); return; }
        if (value==null || (viewing && value.intervalMs()>DEFAULT_MS)
                || (!viewing && value.intervalMs()<DEFAULT_MS)) { fail("INVALID_OR_UNAVAILABLE"); return; }
        published=now;
        apply.accept(value.intervalMs());
        state=new State(epoch,true,viewing,value.revision(),value.intervalMs(),"ACTIVE");
    }

    @Override public void close() { closed=true; enabled=false; epoch++; }
}
