// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.policy;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;

/**
 * Everything a host process does with policy tables, minus the platform: the Android adapter (A2) or a test only
 * forwards file events and implements {@link Io}. One instance per process, one {@link PolicySlot} per port.
 *
 * <p>Directory (names are relative to the host's {@code live_policy/}; {@link Io} resolves them):
 * <pre>
 *   &lt;id&gt;.json                the inbox table (the bus renames it into place)
 *   .last_good/&lt;id&gt;.json     the last table this host committed
 *   .status/&lt;id&gt;.json        the receipt, haipro.policy-status/1
 *   .trace/&lt;id&gt;.ring         the dispatch trace ({@link PolicyTrace})
 *   .quarantine              one digest per line: tables this host rolled back
 * </pre>
 *
 * <p>Lifecycle of a table (spec §1.5):
 * <ol>
 *   <li>{@link #onFileEvent} for {@code <id>.json}: bounded read, {@link PolicyParser#parse}; a refusal writes a
 *       {@code rejected} receipt and leaves the active table alone.</li>
 *   <li>A quarantined digest is refused ({@code POLICY_QUARANTINED}) unless the table is {@code pin}.</li>
 *   <li>The same digest as the active table is ignored; so is a stamped table ({@code bus.seq > 0}) whose seq is not
 *       above the active one's (a repeated delivery). An unstamped table (no {@code bus}, seq 0) is applied whenever
 *       its content differs, so a table dropped in by hand still works.</li>
 *   <li>The slot switches atomically; the old table is kept as {@link PolicySlot#previous}; the receipt says
 *       {@code applied} with {@code applyMicros} (file event to switch).</li>
 *   <li>Trial: the clock starts at the table's first dispatch ({@link #noteUse}); {@code trial.ms} later with no
 *       fault it is committed: written to {@code .last_good/}, receipt {@code committed}.</li>
 *   <li>Self-heal: one fault while on trial, or two once committed, switches back to the previous committed table,
 *       else {@code .last_good}, else the built-in table, quarantines the digest and writes {@code reverted} with
 *       the fault code. A {@code pin} table is never switched back; faults are only counted.</li>
 *   <li>Deleting {@code <id>.json} ({@code policy/reset}) returns the port to its built-in table and drops
 *       {@code .last_good}.</li>
 * </ol>
 * Start-up ({@link #register}) takes the first usable of: inbox (valid, not quarantined), {@code .last_good}
 * (valid, not quarantined), built in. Any read or parse failure falls through; the built-in table always works.
 *
 * <p>Threads: file events, faults (often from the UI thread, through an {@link FsmObserver}) and scheduled commits
 * may arrive concurrently. State changes happen under this object's lock and never do I/O there; a fault switches
 * the slot immediately and leaves the file writes to {@link Io#schedule}. Writes are serialized by a second lock so
 * a receipt is never overwritten by an older one.
 */
public final class PolicyHost {
    public interface Io {
        /** Reads at most {@code max + 1} bytes; refuses symbolic links; {@link FileNotFoundException} if absent. */
        byte[] readBounded(String name, int max) throws IOException;
        /** Temporary file + rename. */
        void writeAtomic(String name, byte[] bytes) throws IOException;
        void delete(String name);
        long nowNanos();
        void log(String line);
        /**
         * Runs {@code task} after {@code delayMs} on any thread. The host never calls this (or any Io method) while
         * holding its own lock; an implementation must not hold a lock of its own around running the task either.
         */
        void schedule(long delayMs, Runnable task);
        /** Wall clock for receipts (same clock as the file mtimes the bus compares against). */
        default long nowWallMs() { return System.currentTimeMillis(); }
        /** The trace ring for {@code name}; the Android adapter maps the file, the default keeps it in memory. */
        default PolicyTrace openTrace(String name, int capacity) throws IOException { return PolicyTrace.inMemory(capacity); }
    }

    public static final String STATUS_SCHEMA = "haipro.policy-status/1";
    public static final String LAST_GOOD_DIR = ".last_good/", STATUS_DIR = ".status/", TRACE_DIR = ".trace/";
    public static final String QUARANTINE_FILE = ".quarantine";
    public static final String STATE_TRIAL = "trial", STATE_COMMITTED = "committed";
    public static final String APPLIED = "applied", COMMITTED = "committed", REJECTED = "rejected", IGNORED = "ignored",
        REVERTED = "reverted", RESET = "reset";
    public static final int COMMITTED_FAULT_LIMIT = 2, QUARANTINE_MAX = 256;

    private final String hostId;
    private final Io io;
    private final long pid;
    private final Object ioLock = new Object();
    private final Map<String, Port> ports = new LinkedHashMap<>();
    private final LinkedHashSet<String> quarantine = new LinkedHashSet<>();
    private boolean quarantineLoaded;

    public PolicyHost(String hostId, Io io) {
        this(hostId, io, -1);
    }

    /** {@code pid} goes into receipts so the bus can tell a restarted host; -1 leaves it out. */
    public PolicyHost(String hostId, Io io, long pid) {
        this.hostId = hostId;
        this.io = io;
        this.pid = pid;
    }

    private final class Port implements PolicySlot.Hooks {
        final PortSpec spec;
        final PolicySlot slot;
        final PolicyTable builtin;
        final PolicyTrace trace;
        PolicyTable lastGood, previous;
        String previousSource;
        boolean previousCommitted;
        String state = STATE_COMMITTED;
        int faults;
        long faultsTotal, epoch, appliedAtMs, applyMicros;
        boolean trialStarted;
        Map<String, Object> lastOffer;

        Port(PortSpec spec, PolicySlot slot, PolicyTable builtin, PolicyTrace trace) {
            this.spec = spec;
            this.slot = slot;
            this.builtin = builtin;
            this.trace = trace;
        }

        @Override public void used(PolicySlot s, PolicyTable table) {
            onUse(this, table);
        }

        @Override public void fault(PolicySlot s, PolicyTable table, String code) {
            onFault(this, table, code);
        }
    }

    // ---- start-up -------------------------------------------------------------------------------------------------

    /**
     * Registers a port and resolves its starting table. {@code builtinTable} is compiled into the host and must
     * parse; a built-in that does not is a build error ({@link IllegalArgumentException}). Idempotent per port id.
     */
    public PolicySlot register(PortSpec port, byte[] builtinTable) {
        PolicyTable builtin;
        try {
            builtin = PolicyParser.parse(builtinTable, port);
        } catch (PolicyRejected r) {
            throw new IllegalArgumentException("built-in table for " + port.id + " is invalid: " + r.getMessage());
        }
        Port p;
        synchronized (this) {
            Port existing = ports.get(port.id);
            if (existing != null) return existing.slot;
            loadQuarantine();
            Map<String, Object> rejectedInbox = null;
            PolicyTable inbox = null, lastGood = null;
            try {
                inbox = readTable(port, port.id + ".json");
                if (inbox != null && quarantined(inbox)) {
                    rejectedInbox = offer(inbox.seq, inbox.digest, REJECTED, PolicyRejected.QUARANTINED, null);
                    inbox = null;
                }
            } catch (PolicyRejected r) {
                rejectedInbox = offer(-1, null, REJECTED, r.code, r.detail);
            }
            try {
                lastGood = readTable(port, LAST_GOOD_DIR + port.id + ".json");
                if (lastGood != null && quarantine.contains(lastGood.digest)) lastGood = null;
            } catch (PolicyRejected r) {
                io.log("policy " + port.id + ": .last_good unusable: " + r.getMessage());
            }
            PolicyTrace trace = null;
            try {
                trace = io.openTrace(TRACE_DIR + port.id + ".ring", PolicyTrace.DEFAULT_CAPACITY);
            } catch (IOException | RuntimeException e) {
                io.log("policy " + port.id + ": no trace: " + e);
            }
            PolicyTable start;
            String source;
            if (inbox != null) {
                start = inbox;
                source = PolicySlot.SOURCE_INBOX;
            } else if (lastGood != null) {
                start = lastGood;
                source = PolicySlot.SOURCE_LAST_GOOD;
            } else {
                start = builtin;
                source = PolicySlot.SOURCE_BUILTIN;
            }
            PolicySlot slot = new PolicySlot(port, start, source);
            p = new Port(port, slot, builtin, trace);
            p.lastGood = lastGood;
            if (inbox != null && (lastGood == null || !lastGood.digest.equals(inbox.digest))) {
                p.state = STATE_TRIAL;
                p.previous = lastGood != null ? lastGood : builtin;
                p.previousSource = lastGood != null ? PolicySlot.SOURCE_LAST_GOOD : PolicySlot.SOURCE_BUILTIN;
                p.previousCommitted = true;
                slot.publish(start, p.previous, source);
            }
            p.appliedAtMs = io.nowWallMs();
            p.lastOffer = rejectedInbox;
            slot.hooks = p;
            ports.put(port.id, p);
        }
        writeStatus(p);
        return p.slot;
    }

    /** Reads and parses a table file; null when the file does not exist. */
    private PolicyTable readTable(PortSpec port, String name) throws PolicyRejected {
        byte[] bytes;
        try {
            bytes = io.readBounded(name, PolicyParser.MAX_BYTES);
        } catch (FileNotFoundException | NoSuchFileException e) {
            return null;
        } catch (IOException | RuntimeException e) {
            throw new PolicyRejected(PolicyRejected.JSON_INVALID, "read failed: " + e.getMessage());
        }
        if (bytes == null) return null;
        return PolicyParser.parse(bytes, port);
    }

    private void loadQuarantine() {
        if (quarantineLoaded) return;
        quarantineLoaded = true;
        try {
            byte[] b = io.readBounded(QUARANTINE_FILE, QUARANTINE_MAX * 65);
            if (b == null) return;
            for (String line : new String(b, StandardCharsets.UTF_8).split("\n")) {
                String d = line.trim();
                if (d.length() == 64) quarantine.add(d);
            }
        } catch (IOException | RuntimeException e) {
            // absent or unreadable: nothing quarantined
        }
    }

    // ---- inbox ----------------------------------------------------------------------------------------------------

    /** A file in the host directory was created, renamed in, closed after writing, or deleted. */
    public void onFileEvent(String name) {
        if (name == null || name.startsWith(".") || !name.endsWith(".json") || name.indexOf('/') >= 0) return;
        String id = name.substring(0, name.length() - 5);
        Port p;
        synchronized (this) {
            p = ports.get(id);
        }
        if (p == null) {
            io.log("policy: no port " + id + " in host " + hostId + "; ignored " + name);
            return;
        }
        long t0 = io.nowNanos();
        byte[] bytes;
        try {
            bytes = io.readBounded(name, PolicyParser.MAX_BYTES);
        } catch (FileNotFoundException | NoSuchFileException e) {
            reset(p);
            return;
        } catch (IOException | RuntimeException e) {
            synchronized (this) {
                p.lastOffer = offer(-1, null, REJECTED, PolicyRejected.JSON_INVALID, "read failed: " + e.getMessage());
            }
            writeStatus(p);
            return;
        }
        if (bytes == null) {
            reset(p);
            return;
        }
        PolicyTable t;
        try {
            t = PolicyParser.parse(bytes, p.spec);
        } catch (PolicyRejected r) {
            synchronized (this) {
                p.lastOffer = offer(-1, null, REJECTED, r.code, r.detail);
            }
            io.log("policy " + id + ": rejected " + r.getMessage());
            writeStatus(p);
            return;
        }
        synchronized (this) {
            PolicyTable cur = p.slot.current();
            if (quarantined(t)) {
                p.lastOffer = offer(t.seq, t.digest, REJECTED, PolicyRejected.QUARANTINED, null);
            } else if (t.digest.equals(cur.digest)) {
                p.lastOffer = offer(t.seq, t.digest, IGNORED, null, "same digest as the active table");
            } else if (t.seq > 0 && t.seq <= cur.seq) {
                p.lastOffer = offer(t.seq, t.digest, IGNORED, null, "seq " + t.seq + " not above " + cur.seq);
            } else {
                p.previous = cur;
                p.previousSource = p.slot.source();
                p.previousCommitted = STATE_COMMITTED.equals(p.state);
                p.slot.publish(t, cur, PolicySlot.SOURCE_INBOX);
                p.state = STATE_TRIAL;
                p.faults = 0;
                p.trialStarted = false;
                p.epoch++;
                p.applyMicros = Math.max(0, (io.nowNanos() - t0) / 1000);
                p.appliedAtMs = io.nowWallMs();
                p.lastOffer = offer(t.seq, t.digest, APPLIED, null, null);
            }
        }
        writeStatus(p);
    }

    private void reset(Port p) {
        boolean changed;
        synchronized (this) {
            changed = p.slot.current() != p.builtin;
            p.slot.publish(p.builtin, null, PolicySlot.SOURCE_BUILTIN);
            p.state = STATE_COMMITTED;
            p.previous = null;
            p.lastGood = null;
            p.faults = 0;
            p.epoch++;
            p.appliedAtMs = io.nowWallMs();
            p.applyMicros = 0;
            p.lastOffer = offer(0, p.builtin.digest, RESET, null, changed ? null : "already built in");
        }
        synchronized (ioLock) {
            io.delete(LAST_GOOD_DIR + p.spec.id + ".json");
        }
        writeStatus(p);
    }

    private boolean quarantined(PolicyTable t) {
        return !t.pinned() && quarantine.contains(t.digest);
    }

    // ---- trial / faults -------------------------------------------------------------------------------------------

    /** The port's active table was used for the first time (FsmMachine calls this through the slot). */
    public void noteUse(String portId) {
        Port p;
        synchronized (this) {
            p = ports.get(portId);
        }
        if (p != null) onUse(p, p.slot.current());
    }

    private void onUse(Port p, PolicyTable t) {
        long epoch;
        synchronized (this) {
            if (t != p.slot.current() || !STATE_TRIAL.equals(p.state) || p.trialStarted) return;
            p.trialStarted = true;
            epoch = p.epoch;
        }
        io.schedule(t.trialMs, () -> commit(p, t, epoch));
    }

    private void commit(Port p, PolicyTable t, long epoch) {
        synchronized (this) {
            if (p.epoch != epoch || p.slot.current() != t || !STATE_TRIAL.equals(p.state)) return;
            p.state = STATE_COMMITTED;
            p.previous = null;
            p.lastGood = t;
            p.slot.publish(t, null, p.slot.source());
            p.lastOffer = offer(t.seq, t.digest, COMMITTED, null, null);
        }
        synchronized (ioLock) {
            try {
                io.writeAtomic(LAST_GOOD_DIR + p.spec.id + ".json", t.bytes());
            } catch (IOException | RuntimeException e) {
                io.log("policy " + p.spec.id + ": cannot write .last_good: " + e);
            }
        }
        writeStatus(p);
    }

    /** A host invariant failed for the port's active table ({@code code} is the host's, e.g. {@code IME_FLAP}). */
    public void reportFault(String portId, String code) {
        Port p;
        synchronized (this) {
            p = ports.get(portId);
        }
        if (p != null) onFault(p, null, code);
    }

    private void onFault(Port p, PolicyTable t, String code) {
        final boolean dropLastGood;
        synchronized (this) {
            PolicyTable cur = p.slot.current();
            if (t != null && t != cur) return; // a machine still finishing on a table that is already gone
            p.faults++;
            p.faultsTotal++;
            boolean revert = !cur.pinned()
                && (STATE_TRIAL.equals(p.state) || p.faults >= COMMITTED_FAULT_LIMIT);
            PolicyTable target = null;
            String source = null;
            if (revert) {
                if (p.previous != null && p.previousCommitted && !p.previous.digest.equals(cur.digest)) {
                    target = p.previous;
                    source = p.previousSource;
                } else if (p.lastGood != null && !p.lastGood.digest.equals(cur.digest)) {
                    target = p.lastGood;
                    source = PolicySlot.SOURCE_LAST_GOOD;
                } else if (cur != p.builtin && !p.builtin.digest.equals(cur.digest)) {
                    target = p.builtin;
                    source = PolicySlot.SOURCE_BUILTIN;
                }
            }
            if (target == null) {
                dropLastGood = false;
                p.lastOffer = offer(cur.seq, cur.digest, p.lastOffer == null ? APPLIED : (String) p.lastOffer.get("result"), code,
                    cur.pinned() ? "pin: fault counted, table kept" : "fault counted");
            } else {
                p.slot.publish(target, null, source);
                p.state = STATE_COMMITTED;
                p.previous = null;
                p.faults = 0;
                p.trialStarted = false;
                p.epoch++;
                p.appliedAtMs = io.nowWallMs();
                quarantine.add(cur.digest);
                while (quarantine.size() > QUARANTINE_MAX) {
                    Iterator<String> it = quarantine.iterator();
                    it.next();
                    it.remove();
                }
                dropLastGood = p.lastGood != null && p.lastGood.digest.equals(cur.digest);
                if (dropLastGood) p.lastGood = null;
                p.lastOffer = offer(cur.seq, cur.digest, REVERTED, code, "now " + source + " seq " + target.seq);
            }
        }
        io.schedule(0, () -> {
            synchronized (ioLock) {
                if (dropLastGood) io.delete(LAST_GOOD_DIR + p.spec.id + ".json");
                persistQuarantine();
            }
            writeStatus(p);
        });
    }

    private void persistQuarantine() {
        String body;
        synchronized (this) {
            StringBuilder sb = new StringBuilder();
            for (String d : quarantine) sb.append(d).append('\n');
            body = sb.toString();
        }
        try {
            io.writeAtomic(QUARANTINE_FILE, body.getBytes(StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            io.log("policy: cannot write .quarantine: " + e);
        }
    }

    // ---- receipts ---------------------------------------------------------------------------------------------------

    private Map<String, Object> offer(long seq, String digest, String result, String code, String detail) {
        LinkedHashMap<String, Object> m = new LinkedHashMap<>();
        if (seq >= 0) m.put("seq", seq);
        if (digest != null) m.put("digest", digest);
        m.put("result", result);
        if (code != null) m.put("code", code);
        if (detail != null) m.put("detail", detail);
        m.put("atMs", io.nowWallMs());
        return m;
    }

    /** The receipt for {@code portId} ({@code haipro.policy-status/1}); null for an unknown port. */
    public byte[] statusJson(String portId) {
        synchronized (this) {
            Port p = ports.get(portId);
            return p == null ? null : statusLocked(p);
        }
    }

    private byte[] statusLocked(Port p) {
        PolicyTable cur = p.slot.current();
        LinkedHashMap<String, Object> active = new LinkedHashMap<>();
        active.put("seq", cur.seq);
        active.put("digest", cur.digest);
        active.put("source", p.slot.source());
        active.put("state", p.state);
        active.put("trial", cur.trialMode);
        active.put("appliedAtMs", p.appliedAtMs);
        active.put("applyMicros", p.applyMicros);
        LinkedHashMap<String, Object> m = new LinkedHashMap<>();
        m.put("schema", STATUS_SCHEMA);
        m.put("host", hostId);
        if (pid >= 0) m.put("pid", pid);
        m.put("id", p.spec.id);
        m.put("abi", (long) p.spec.abi);
        m.put("active", active);
        if (p.lastOffer != null) m.put("lastOffer", p.lastOffer);
        m.put("faults", p.faultsTotal);
        m.put("dispatches", p.slot.dispatches());
        m.put("quarantined", (long) quarantine.size());
        return MiniJson.write(m, 2).concat("\n").getBytes(StandardCharsets.UTF_8);
    }

    private void writeStatus(Port p) {
        synchronized (ioLock) {
            byte[] b;
            synchronized (this) {
                b = statusLocked(p);
            }
            try {
                io.writeAtomic(STATUS_DIR + p.spec.id + ".json", b);
            } catch (IOException | RuntimeException e) {
                io.log("policy " + p.spec.id + ": cannot write receipt: " + e);
            }
        }
    }

    // ---- accessors ----------------------------------------------------------------------------------------------------

    public synchronized PolicySlot slot(String portId) {
        Port p = ports.get(portId);
        return p == null ? null : p.slot;
    }

    /** The port's trace ring, for {@link FsmMachine}'s constructor; null if it could not be opened. */
    public synchronized PolicyTrace trace(String portId) {
        Port p = ports.get(portId);
        return p == null ? null : p.trace;
    }

    /** {@link #STATE_TRIAL} or {@link #STATE_COMMITTED}; null for an unknown port. */
    public synchronized String state(String portId) {
        Port p = ports.get(portId);
        return p == null ? null : p.state;
    }

    public synchronized java.util.List<String> quarantined() {
        return new ArrayList<>(quarantine);
    }

    public String hostId() {
        return hostId;
    }
}
