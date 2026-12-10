// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The one Fusion snapshot, {@code haipro.fusion-feed/1} (spec/fusion/feed.schema.json, Fusion contract §1.3). The
 * broker is its single writer: groups {@link #register} a named section and {@link #touch} it when it changed; one
 * daemon thread ({@code fusion-feed}) rebuilds the whole snapshot, gives it the next {@code seq} and delivers it.
 *
 * <ul>
 *   <li><b>Coalescing.</b> Touches within 50 ms become one snapshot; a touch of {@code sidekey} is published at once
 *       (the side key's release decides text vs. voice within 300 ms).</li>
 *   <li><b>No re-entry.</b> Sections are read on the publisher thread with no lock held, so a section that touches
 *       another (or itself) only marks the feed dirty again; it can never deadlock it.</li>
 *   <li><b>One bad section.</b> A section that throws keeps the value it gave last time; the others are published.</li>
 *   <li><b>Delivery.</b> {@code feed.json} in TakuAgent's {@code files/fusion/} with the Live Policy Bus file
 *       primitives ({@link LivePolicyHosts.FileTransport}: temporary dot-file with the directory's owner and SELinux
 *       label, then one rename). Until the app has created that directory the snapshot is held and re-sent when the
 *       directory appears (checked every {@link #RETRY_MS}).</li>
 *   <li><b>Readers.</b> {@link #await} is the {@code fusion/status} long poll: it returns as soon as {@code seq}
 *       passes {@code afterSeq}, or at the deadline with the current snapshot. {@code boot} is new for every broker
 *       start; a reader that sees it change drops its {@code seq}.</li>
 * </ul>
 */
final class FusionFeed {
    static final String SCHEMA = "haipro.fusion-feed/1";
    static final String DELIVERY_DIR = "/data/user/0/org.agentos.agent/files/fusion";
    static final String FILE_ID = "feed";
    static final long COALESCE_MS = 50, RETRY_MS = 2_000, MAX_WAIT_MS = 25_000;
    static final String SIDEKEY = "sidekey";

    /** One section's value: a JSONObject, a JSONArray or {@link JSONObject#NULL}. */
    interface Section { Object snapshot() throws Exception; }

    /** Where a snapshot goes; the file transport on the phone, a recorder in host tests. */
    interface Sink {
        /** Delivers once; returns false to be retried later (the directory is not there yet, or it failed). */
        boolean deliver(byte[] utf8) throws Exception;
    }

    private final Object lock = new Object();
    private final String boot;
    private final Sink sink;
    private final Map<String, Section> sections = new LinkedHashMap<>();
    private final Map<String, Object> lastGood = new LinkedHashMap<>();
    private long seq;
    private JSONObject current;
    private String currentJson;
    private boolean dirty = true, urgent, closed, undelivered;
    private long lastPublishNanos = Long.MIN_VALUE / 2;
    private final Thread publisher;

    FusionFeed() { this(fileSink(DELIVERY_DIR)); }

    FusionFeed(Sink sink) {
        this.sink = sink;
        this.boot = Long.toHexString(ThreadLocalRandom.current().nextLong() | Long.MIN_VALUE);
        this.current = header(0, System.currentTimeMillis());
        this.currentJson = current.toString();
        publisher = new Thread(this::run, "fusion-feed");
        publisher.setDaemon(true);
        publisher.start();
    }

    /** TakuAgent's {@code files/fusion/feed.json} through the Live Policy Bus file transport. */
    static Sink fileSink(String directory) {
        LivePolicyHosts.FileTransport transport = new LivePolicyHosts.FileTransport(
                new LivePolicyHosts.Config("fusion", LivePolicyHosts.FILE, "org.agentos.agent", directory, null),
                LivePolicyHosts.platform(), id -> null);
        return bytes -> LivePolicyHosts.DELIVERED.equals(transport.deliver(FILE_ID, bytes).state);
    }

    String boot() { return boot; }

    /** Registers (or replaces) a section. Names: tasks counts budget field fleet saved sidekey. */
    void register(String name, Section section) {
        if (name == null || !name.matches("[a-z]{1,16}") || "schema".equals(name) || "seq".equals(name)
                || "at".equals(name) || "boot".equals(name)) throw new IllegalArgumentException("FUSION_SECTION_INVALID");
        synchronized (lock) {
            sections.put(name, section);
            dirty = true;
            lock.notifyAll();
        }
    }

    /** The section changed: publish soon (at most every 50 ms; {@code sidekey} at once). Never blocks. */
    void touch(String section) {
        synchronized (lock) {
            dirty = true;
            if (SIDEKEY.equals(section)) urgent = true;
            lock.notifyAll();
        }
    }

    /** A copy of the latest published snapshot. */
    JSONObject current() {
        String json;
        synchronized (lock) { json = currentJson; }
        return copy(json);
    }

    long seq() {
        synchronized (lock) { return seq; }
    }

    /** The {@code fusion/status} long poll: returns once {@code seq > afterSeq}, or after {@code waitMs}. */
    JSONObject await(long afterSeq, long waitMs) throws InterruptedException {
        long deadline = System.nanoTime() + Math.max(0, Math.min(waitMs, MAX_WAIT_MS)) * 1_000_000L;
        String json;
        synchronized (lock) {
            while (seq <= afterSeq && !closed) {
                long left = (deadline - System.nanoTime()) / 1_000_000L;
                if (left <= 0) break;
                lock.wait(left);
            }
            json = currentJson;
        }
        return copy(json);
    }

    /** Stops the publisher (host tests; the broker keeps its feed for its lifetime). Wakes every waiter. */
    void close() {
        synchronized (lock) {
            closed = true;
            lock.notifyAll();
        }
        publisher.interrupt();
        try { publisher.join(2_000); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }

    boolean closed() {
        synchronized (lock) { return closed; }
    }

    /** Whether the latest snapshot still waits for its directory (diagnostics and tests). */
    boolean undelivered() {
        synchronized (lock) { return undelivered; }
    }

    private void run() {
        while (true) {
            Map<String, Section> reading;
            synchronized (lock) {
                try {
                    while (!closed) {
                        long now = System.nanoTime();
                        if (dirty) {
                            long due = lastPublishNanos + COALESCE_MS * 1_000_000L - now;
                            if (urgent || due <= 0) break;
                            lock.wait(Math.max(1, due / 1_000_000L));
                        } else if (undelivered) {
                            lock.wait(RETRY_MS);
                            if (!dirty) break; // retry the same snapshot
                        } else {
                            lock.wait();
                        }
                    }
                } catch (InterruptedException stopped) {
                    if (closed) return;
                    continue;
                }
                if (closed) return;
                reading = dirty ? new LinkedHashMap<>(sections) : null;
                if (dirty) { dirty = false; urgent = false; lastPublishNanos = System.nanoTime(); }
            }
            String json;
            if (reading != null) {
                JSONObject next = header(0, System.currentTimeMillis());
                for (Map.Entry<String, Section> entry : reading.entrySet()) {
                    Object value = read(entry.getKey(), entry.getValue());
                    if (value != null) put(next, entry.getKey(), value);
                }
                synchronized (lock) {
                    put(next, "seq", ++seq);
                    current = next;
                    currentJson = next.toString();
                    json = currentJson;
                    lock.notifyAll();
                }
            } else {
                synchronized (lock) { json = currentJson; }
            }
            boolean delivered;
            try {
                delivered = sink.deliver(json.getBytes(StandardCharsets.UTF_8));
            } catch (InterruptedException stopped) {
                if (closed()) return;
                delivered = false;
            } catch (Exception failed) {
                System.err.println("HaiPro Fusion feed delivery failed: " + failed);
                delivered = false;
            }
            synchronized (lock) { undelivered = !delivered; }
        }
    }

    /** A section's value now, or its last good one when it throws or answers something that is not JSON. */
    private Object read(String name, Section section) {
        Object value;
        try {
            value = section.snapshot();
            if (!(value instanceof JSONObject || value instanceof JSONArray || value == JSONObject.NULL)) {
                throw new IllegalStateException("section answered " + (value == null ? "null" : value.getClass().getSimpleName()));
            }
            // Detached from the section's own object, so a later mutation there cannot change a published snapshot.
            value = value == JSONObject.NULL ? value : value instanceof JSONObject
                    ? copy(value.toString()) : new JSONArray(value.toString());
        } catch (Throwable failed) {
            if (failed instanceof VirtualMachineError) throw (VirtualMachineError) failed;
            System.err.println("HaiPro Fusion section " + name + " failed; keeping its last value: " + failed);
            synchronized (lock) { return lastGood.get(name); }
        }
        synchronized (lock) { lastGood.put(name, value); }
        return value;
    }

    private JSONObject header(long sequence, long at) {
        JSONObject out = new JSONObject();
        put(out, "schema", SCHEMA);
        put(out, "seq", sequence);
        put(out, "at", at);
        put(out, "boot", boot);
        return out;
    }

    /** JSONObject.put without the checked JSONException of android.jar (keys and values here are always valid). */
    private static void put(JSONObject target, String key, Object value) {
        try { target.put(key, value); }
        catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }

    private static JSONObject copy(String json) {
        try { return new JSONObject(json); }
        catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }
}
