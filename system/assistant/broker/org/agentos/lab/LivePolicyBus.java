// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import com.haipro.live.policy.Builtins;
import com.haipro.live.policy.MiniJson;
import com.haipro.live.policy.PolicyHost;
import com.haipro.live.policy.PolicyParser;
import com.haipro.live.policy.PolicyRejected;
import com.haipro.live.policy.PolicyReplay;
import com.haipro.live.policy.PolicyTable;
import com.haipro.live.policy.PolicyTrace;
import com.haipro.live.policy.PortSpec;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Pattern;

/**
 * The Live Policy Bus (spec §1.6): the one writer of policy tables on the phone. It validates a table with the
 * same kernel the hosts run, stamps it with a global sequence number, delivers it to the host that owns its port,
 * waits up to {@link #ACK_WAIT_MS} for that host's receipt, and only then makes it the durable truth and a history
 * entry.
 *
 * <pre>
 *   &lt;policy&gt;/tables/&lt;id&gt;.json          truth: each table's current stamped content (fsync)
 *   &lt;policy&gt;/history/&lt;id&gt;/&lt;seq&gt;.json   the last 16 versions ({@link LivePolicyHistory})
 *   &lt;policy&gt;/inbox/                     drop a .json here (by rename) = policy/put; answers in inbox/.results/
 *   &lt;policy&gt;/hosts.json                 haipro.policy-hosts/1; absent = the spec's five hosts
 *   &lt;policy&gt;/seq                        the global sequence, reserved durably before any delivery
 *   &lt;policy&gt;/staged/&lt;id&gt;.json          the put in flight (written before delivery, removed after the truth)
 *   &lt;policy&gt;/sysprop/&lt;id&gt;.json         what the sysprop transport wrote (its receipt)
 *   &lt;policy&gt;/inproc/                    live_policy/ of the broker's own PolicyHost
 * </pre>
 *
 * <p><b>Delivery first, truth second, and the crash in between</b> (spec §5.12, A3). The order buys a few
 * milliseconds of latency; it is made safe by three rules:
 * <ol>
 *   <li>The sequence number is reserved durably ({@code seq}, fsync) before anything leaves the bus, so a restarted
 *       bus never hands out a number a host has already seen (a host ignores a seq not above its own).</li>
 *   <li>The stamped table is written to {@code staged/} before delivery. {@link #recover} rolls a staged table
 *       forward into truth and history; so a put whose caller lost the answer still happened, everywhere.</li>
 *   <li>{@link #recover} then reconciles every host with the truth: a host missing the truth gets it, a host holding
 *       a newer-numbered but different table (power loss ate staged/) gets the truth again under a fresh number, a
 *       host holding a stamped table the truth no longer has (reset interrupted) has it removed.</li>
 * </ol>
 * The truth never comes from a host directory: an app owns its directory, and what it holds is evidence for the
 * reconcile, never a source.
 *
 * <p>Same-content puts are idempotent: when digest and trial settings equal the truth's, nothing is stamped or
 * delivered (hosts that were pending are still caught up). {@code revert} re-sends old content under a new number;
 * there is no going "down" in sequence. {@code reset} deletes the truth first, then the hosts' files.
 *
 * <p>Threads: mutations (put, revert, reset, inbox, reconcile) serialize on one lock; reads (status, list, get,
 * trace, replay) read files written by rename and take no lock. Errors reach the caller as {@link Failure}, whose
 * message is a stable code (plus a bounded detail), never a stack trace.
 */
final class LivePolicyBus {
    static final long ACK_WAIT_MS = 50;
    static final int MAX_INBOX_PER_SCAN = 16, MAX_RESULTS = 32, MAX_NOTE = 512, MAX_ORIGIN = 200;
    static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,95}");

    // Bus codes (the kernel's POLICY_* table codes pass through unchanged).
    static final String PORT_UNKNOWN = "POLICY_PORT_UNKNOWN", HOST_UNKNOWN = "POLICY_HOST_UNKNOWN",
        SEQ_UNKNOWN = "POLICY_SEQ_UNKNOWN", TABLE_UNKNOWN = "POLICY_TABLE_UNKNOWN", BUS_FAILED = "POLICY_BUS_FAILED";

    /** A refusal for the caller: message = {@code CODE} or {@code CODE: detail}. */
    static final class Failure extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
        final String code, detail;

        Failure(String code, String detail) {
            super(detail == null || detail.isEmpty() ? code : code + ": " + clip(detail, 300));
            this.code = code;
            this.detail = detail;
        }

        static Failure of(PolicyRejected r) {
            return new Failure(r.code, r.detail);
        }
    }

    /** The compiled-in ports and built-in tables ({@link Builtins} in production; tests add their own). */
    interface Ports {
        List<String> ids();
        PortSpec port(String id);
        byte[] builtin(String id);

        static Ports builtins() {
            Map<String, PortSpec> cache = new ConcurrentHashMap<>();
            return new Ports() {
                @Override public List<String> ids() { return java.util.Arrays.asList(Builtins.IDS); }
                @Override public PortSpec port(String id) {
                    if (id == null) return null;
                    PortSpec cached = cache.get(id);
                    if (cached != null) return cached;
                    byte[] b = Builtins.port(id);
                    if (b == null) return null;
                    try {
                        PortSpec p = PortSpec.parse(b);
                        cache.put(id, p);
                        return p;
                    } catch (PolicyRejected r) {
                        throw new IllegalStateException("compiled port " + id + " is invalid: " + r.getMessage());
                    }
                }
                @Override public byte[] builtin(String id) { return id == null ? null : Builtins.table(id); }
            };
        }
    }

    /** Test seam: called at named points of a mutation; a test throws an {@link Error} there to "kill" the bus. */
    interface Crash {
        void at(String point) throws Exception;
    }

    final String root;
    final LivePolicyHosts.FileOps ops;
    final Ports ports;
    final Map<String, LivePolicyHosts.HostTransport> hosts = new LinkedHashMap<>();
    final String hostsError;
    final LivePolicyHistory history;
    private final Object lock = new Object();
    private long seq;
    private boolean recovered;
    /** "host\nid" pairs waiting for the host's directory to appear. */
    final Set<String> pending = ConcurrentHashMap.newKeySet();
    volatile Crash crash = point -> {};
    volatile long ackWaitMs = ACK_WAIT_MS;

    LivePolicyBus(File root, LivePolicyHosts.FileOps ops, Ports ports, LivePolicyHosts.Props props) {
        this.root = root.getPath();
        this.ops = ops;
        this.ports = ports;
        this.history = new LivePolicyHistory(path("history"), ops);
        List<LivePolicyHosts.Config> configs = LivePolicyHosts.defaults();
        String error = null;
        try {
            byte[] b = ops.readNoFollow(path("hosts.json"), PolicyParser.MAX_BYTES);
            if (b != null) configs = LivePolicyHosts.parse(b);
        } catch (PolicyRejected r) {
            error = r.code + ": " + r.detail;
        } catch (IOException e) {
            error = "hosts.json: " + e.getMessage();
        }
        hostsError = error;
        if (error != null) System.err.println("HaiPro policy bus: " + error + "; using the built-in host list");
        for (LivePolicyHosts.Config c : configs) {
            LivePolicyHosts.HostTransport t;
            switch (c.transport) {
                case LivePolicyHosts.FILE: t = new LivePolicyHosts.FileTransport(c, ops, ports::port); break;
                case LivePolicyHosts.SYSPROP: t = new LivePolicyHosts.SyspropTransport(c, props, ops, path("sysprop"), ports::port); break;
                default: t = new LivePolicyHosts.InprocTransport(c, path("inproc"), ops, ports::port, ports::builtin); break;
            }
            hosts.put(c.id, t);
        }
    }

    String path(String name) {
        return root + "/" + name;
    }

    private String truthPath(String id) { return path("tables/" + id + ".json"); }
    private String stagedPath(String id) { return path("staged/" + id + ".json"); }

    // ---- recovery -------------------------------------------------------------------------------------------------

    /** Broker start: directories, the sequence, staged puts rolled forward, every host reconciled. Idempotent. */
    void recover() throws Exception {
        synchronized (lock) {
            for (String d : new String[] {"tables", "history", "inbox", "staged"}) ops.mkdirs(path(d));
            seq = recoverSeq();
            for (String name : ops.list(path("staged"))) {
                if (!name.endsWith(".json") || name.startsWith(".")) {
                    if (name.startsWith(".")) ops.delete(path("staged/" + name)); // a killed writer's temporary file
                    continue;
                }
                rollForward(name.substring(0, name.length() - 5));
            }
            recovered = true;
            for (String id : ports.ids()) reconcileLocked(id);
        }
    }

    boolean recovered() {
        synchronized (lock) { return recovered; }
    }

    private long recoverSeq() {
        long s = 0;
        try {
            byte[] b = ops.readNoFollow(path("seq"), 64);
            if (b != null) s = Long.parseLong(new String(b, StandardCharsets.US_ASCII).trim());
        } catch (IOException | NumberFormatException e) {
            System.err.println("HaiPro policy bus: seq unreadable (" + e.getMessage() + "); recomputing");
        }
        for (String id : ports.ids()) {
            Truth t = readTruthFile(id);
            if (t != null) s = Math.max(s, t.table.seq);
            List<Long> h = history.seqs(id);
            if (!h.isEmpty()) s = Math.max(s, h.get(0));
            Truth staged = readStamped(id, stagedPath(id));
            if (staged != null) s = Math.max(s, staged.table.seq);
        }
        return Math.max(0, s);
    }

    /** A staged put whose truth or history write did not happen: finish it. Idempotent. */
    private void rollForward(String id) throws Exception {
        Truth staged = ID.matcher(id).matches() ? readStamped(id, stagedPath(id)) : null;
        if (staged != null) {
            Truth cur = readTruthFile(id);
            if (cur == null || staged.table.seq >= cur.table.seq) {
                if (cur == null || cur.table.seq != staged.table.seq) writeTruth(id, staged.bytes);
                history.record(id, staged.table.seq, staged.bytes);
                System.err.println("HaiPro policy bus: rolled " + id + " seq " + staged.table.seq + " forward after a restart");
            }
        }
        ops.delete(stagedPath(id));
    }

    // ---- truth ----------------------------------------------------------------------------------------------------

    static final class Truth {
        final PolicyTable table;
        final byte[] bytes;

        Truth(PolicyTable table, byte[] bytes) {
            this.table = table;
            this.bytes = bytes;
        }
    }

    private Truth readStamped(String id, String file) {
        PortSpec port = ports.port(id);
        if (port == null) return null;
        try {
            byte[] b = ops.readNoFollow(file, PolicyParser.MAX_BYTES);
            if (b == null || b.length > PolicyParser.MAX_BYTES) return null;
            PolicyTable t = PolicyParser.parse(b, port);
            return t.seq > 0 ? new Truth(t, b) : null;
        } catch (IOException | PolicyRejected e) {
            System.err.println("HaiPro policy bus: " + file + " unusable: " + e.getMessage());
            return null;
        }
    }

    private Truth readTruthFile(String id) {
        return readStamped(id, truthPath(id));
    }

    /**
     * The truth for {@code id}; when the file is damaged, the newest history entry that parses (and the truth is
     * rewritten from it under the lock by the next mutation's reconcile). Null when the table was never put or was
     * reset.
     */
    Truth truth(String id) {
        Truth t = readTruthFile(id);
        if (t != null) return t;
        try {
            if (ops.lstat(truthPath(id)) == null) return null;
        } catch (IOException e) {
            return null;
        }
        for (long s : history.seqs(id)) {
            Truth h = readStamped(id, history.dir(id) + "/" + s + ".json");
            if (h != null) return h;
        }
        return null;
    }

    private void writeTruth(String id, byte[] stamped) throws IOException {
        ops.mkdirs(path("tables"));
        ops.writeDurable(truthPath(id), stamped);
    }

    private void persistSeq(long s) throws IOException {
        ops.writeDurable(path("seq"), (s + "\n").getBytes(StandardCharsets.US_ASCII));
    }

    // ---- lookups --------------------------------------------------------------------------------------------------

    PortSpec port(String id) {
        if (id == null || !ID.matcher(id).matches() || id.contains("..")) throw new Failure(PolicyRejected.ARG_INVALID, "id");
        PortSpec p = ports.port(id);
        if (p == null) throw new Failure(PORT_UNKNOWN, "no compiled port " + id);
        return p;
    }

    LivePolicyHosts.HostTransport hostFor(PortSpec port) {
        LivePolicyHosts.HostTransport t = hosts.get(port.host);
        if (t == null) throw new Failure(HOST_UNKNOWN, "port " + port.id + " lives in host " + port.host + ", which hosts.json does not list");
        return t;
    }

    LivePolicyHosts.HostTransport host(String id) {
        LivePolicyHosts.HostTransport t = id == null ? null : hosts.get(id);
        if (t == null) throw new Failure(HOST_UNKNOWN, String.valueOf(id));
        return t;
    }

    /** Parses a table whatever its port: the port comes from its {@code id}. */
    @SuppressWarnings("unchecked")
    PolicyTable parse(byte[] raw) {
        if (raw == null) throw new Failure(PolicyRejected.JSON_INVALID, "no table");
        Object root;
        try {
            root = MiniJson.parse(raw, PolicyParser.MAX_BYTES);
        } catch (PolicyRejected r) {
            throw Failure.of(r);
        }
        if (!(root instanceof Map) || !(((Map<String, Object>) root).get("id") instanceof String)) {
            throw new Failure(PolicyRejected.ID_MISMATCH, "the table has no id");
        }
        PortSpec port = port((String) ((Map<String, Object>) root).get("id"));
        try {
            return PolicyParser.parse(raw, port);
        } catch (PolicyRejected r) {
            throw Failure.of(r);
        }
    }

    // ---- put / revert / reset -------------------------------------------------------------------------------------

    /** {@code policy/put}. {@code trialMode}/{@code trialMs} null = keep what the table's own bus section says. */
    Map<String, Object> put(byte[] raw, String trialMode, Integer trialMs, String note, String origin) throws Exception {
        PolicyTable t = parse(raw);
        synchronized (lock) {
            return putLocked(t, trialMode, trialMs, note, origin, false);
        }
    }

    private Map<String, Object> putLocked(PolicyTable t, String trialMode, Integer trialMs, String note, String origin,
                                          boolean force) throws Exception {
        long t0 = System.nanoTime();
        PortSpec port = t.port();
        LivePolicyHosts.HostTransport host = hostFor(port);
        String mode = trialMode != null ? trialMode : t.trialMode;
        int ms = trialMs != null ? trialMs : t.trialMs;
        if (!PolicyTable.TRIAL_AUTO.equals(mode) && !PolicyTable.TRIAL_PIN.equals(mode)) throw new Failure(PolicyRejected.ARG_INVALID, "trialMode must be auto or pin");
        if (ms < PolicyParser.MIN_TRIAL_MS || ms > PolicyParser.MAX_TRIAL_MS) {
            throw new Failure(PolicyRejected.ARG_INVALID, "trialMs must be " + PolicyParser.MIN_TRIAL_MS + ".." + PolicyParser.MAX_TRIAL_MS);
        }
        if (host instanceof LivePolicyHosts.SyspropTransport) {
            // A table the properties cannot express is refused before it becomes truth.
            try {
                ((LivePolicyHosts.SyspropTransport) host).plan(t.id, t);
            } catch (PolicyRejected r) {
                throw Failure.of(r);
            }
        }
        Truth cur = truth(t.id);
        if (!force && cur != null && cur.table.digest.equals(t.digest) && cur.table.trialMode.equals(mode) && cur.table.trialMs == ms) {
            reconcileLocked(t.id);
            reconcilePendingLocked();
            Map<String, Object> out = result(cur.table);
            out.put("unchanged", true);
            Map<String, Object> hs = new LinkedHashMap<>();
            hs.put(host.id(), summary(safeStatus(host, t.id), cur.table.digest, isPending(host.id(), t.id)));
            out.put("hosts", hs);
            return out;
        }

        long next = seq + 1;
        persistSeq(next);
        seq = next;
        crash.at("seq");
        byte[] stamped = stamp(t, next, mode, ms, note, origin);
        PolicyTable st;
        try {
            st = PolicyParser.parse(stamped, port);
        } catch (PolicyRejected r) {
            throw Failure.of(r); // e.g. POLICY_TOO_LARGE once the bus section is added
        }
        if (!st.digest.equals(t.digest)) throw new Failure(BUS_FAILED, "stamping changed the digest");
        ops.mkdirs(path("staged"));
        ops.writeAtomic(stagedPath(t.id), stamped);
        crash.at("staged");
        long t1 = System.nanoTime();
        LivePolicyHosts.Delivery d = deliver(host, t.id, stamped);
        long t2 = System.nanoTime();
        crash.at("delivered");
        Map<String, Object> hostResult = awaitAck(host, t.id, next, d);
        long t3 = System.nanoTime();
        writeTruth(t.id, stamped);
        crash.at("truth");
        history.record(t.id, next, stamped);
        crash.at("history");
        ops.delete(stagedPath(t.id));
        long t4 = System.nanoTime();
        reconcilePendingLocked();

        Map<String, Object> out = result(st);
        Map<String, Object> hs = new LinkedHashMap<>();
        hs.put(host.id(), hostResult);
        out.put("hosts", hs);
        Map<String, Object> micros = new LinkedHashMap<>();
        micros.put("stamp", (t1 - t0) / 1000);
        micros.put("deliver", (t2 - t1) / 1000);
        micros.put("ack", (t3 - t2) / 1000);
        micros.put("durable", (t4 - t3) / 1000);
        out.put("micros", micros);
        return out;
    }

    private static Map<String, Object> result(PolicyTable t) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", t.id);
        out.put("kind", t.kind);
        out.put("seq", t.seq);
        out.put("digest", t.digest);
        Map<String, Object> trial = new LinkedHashMap<>();
        trial.put("mode", t.trialMode);
        trial.put("ms", (long) t.trialMs);
        out.put("trial", trial);
        return out;
    }

    /** The table's own content with a fresh {@code bus} section (any section the author wrote is replaced). */
    @SuppressWarnings("unchecked")
    private byte[] stamp(PolicyTable t, long s, String mode, int ms, String note, String origin) {
        Map<String, Object> root;
        try {
            root = new LinkedHashMap<>((Map<String, Object>) MiniJson.parse(t.bytes(), PolicyParser.MAX_BYTES));
        } catch (PolicyRejected r) {
            throw Failure.of(r);
        }
        root.remove("bus");
        Map<String, Object> bus = new LinkedHashMap<>();
        bus.put("seq", s);
        bus.put("digest", t.digest);
        bus.put("atMs", System.currentTimeMillis());
        bus.put("origin", clip(origin == null || origin.isEmpty() ? "broker" : origin, MAX_ORIGIN));
        Map<String, Object> trial = new LinkedHashMap<>();
        trial.put("mode", mode);
        trial.put("ms", (long) ms);
        bus.put("trial", trial);
        if (note != null && !note.isEmpty()) bus.put("note", clip(note, MAX_NOTE));
        root.put("bus", bus);
        byte[] pretty = MiniJson.write(root, 2).concat("\n").getBytes(StandardCharsets.UTF_8);
        return pretty.length <= PolicyParser.MAX_BYTES ? pretty : MiniJson.write(root, -1).getBytes(StandardCharsets.UTF_8);
    }

    private LivePolicyHosts.Delivery deliver(LivePolicyHosts.HostTransport host, String id, byte[] bytes) {
        LivePolicyHosts.Delivery d;
        try {
            d = host.deliver(id, bytes);
        } catch (Exception e) {
            d = LivePolicyHosts.Delivery.of(LivePolicyHosts.FAILED, LivePolicyHosts.DELIVERY_FAILED, String.valueOf(e.getMessage()));
        }
        String key = host.id() + "\n" + id;
        if (LivePolicyHosts.PENDING.equals(d.state)) pending.add(key);
        else if (!LivePolicyHosts.FAILED.equals(d.state)) pending.remove(key);
        return d;
    }

    /** Waits for the host's receipt naming {@code s}, at most {@link #ackWaitMs}; never throws for the host's sake. */
    private Map<String, Object> awaitAck(LivePolicyHosts.HostTransport host, String id, long s, LivePolicyHosts.Delivery d) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!LivePolicyHosts.DELIVERED.equals(d.state) && d.receipt == null) {
            out.put("state", d.state);
            if (d.code != null) out.put("code", d.code);
            if (d.detail != null) out.put("detail", clip(d.detail, 300));
            return out;
        }
        long deadline = d.nanos + ackWaitMs * 1_000_000L;
        Map<String, Object> receipt = d.receipt;
        long sleep = 100_000;
        while (true) {
            if (receipt == null) receipt = safeStatus(host, id);
            Map<String, Object> ack = ackOf(receipt, s, d.wallMs, false);
            if (ack != null) {
                ack.put("ackMicros", Math.max(0, (System.nanoTime() - d.nanos) / 1000));
                return ack;
            }
            receipt = null;
            long left = deadline - System.nanoTime();
            if (left <= 0) break;
            LockSupport.parkNanos(Math.min(sleep, left));
            sleep = Math.min(sleep * 2, 1_000_000);
        }
        out.put("state", LivePolicyHosts.DELIVERED);
        out.put("receipt", "timeout");
        out.put("detail", "no receipt within " + ackWaitMs + " ms; policy/status shows it when it comes");
        return out;
    }

    /** The host's answer to delivery {@code s} (or to a reset when {@code reset}), or null when it has not answered. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> ackOf(Map<String, Object> receipt, long s, long deliveredWallMs, boolean reset) {
        if (receipt == null || !(receipt.get("active") instanceof Map)) return null;
        Map<String, Object> active = (Map<String, Object>) receipt.get("active");
        Map<String, Object> offer = receipt.get("lastOffer") instanceof Map ? (Map<String, Object>) receipt.get("lastOffer") : null;
        long offerAt = offer != null && offer.get("atMs") instanceof Number ? ((Number) offer.get("atMs")).longValue() : -1;
        Object result = offer == null ? null : offer.get("result");
        boolean answered;
        if (reset) {
            answered = PolicyHost.RESET.equals(result) && offerAt >= deliveredWallMs - 1;
        } else {
            boolean offerNamesSeq = offer != null && offer.get("seq") instanceof Number && ((Number) offer.get("seq")).longValue() == s;
            boolean activeIsSeq = active.get("seq") instanceof Number && ((Number) active.get("seq")).longValue() == s;
            boolean unnamedRefusal = offer != null && !offer.containsKey("seq") && PolicyHost.REJECTED.equals(result) && offerAt >= deliveredWallMs - 1;
            answered = offerNamesSeq || activeIsSeq || unnamedRefusal;
            if (activeIsSeq && !offerNamesSeq) result = active.get("state");
        }
        if (!answered) return null;
        Map<String, Object> ack = new LinkedHashMap<>();
        ack.put("state", result == null ? active.get("state") : result);
        if (offer != null && offer.get("code") != null) ack.put("code", offer.get("code"));
        if (offer != null && offer.get("detail") != null) ack.put("detail", offer.get("detail"));
        if (!reset && active.get("seq") instanceof Number && ((Number) active.get("seq")).longValue() == s && active.get("applyMicros") != null) {
            ack.put("applyMicros", active.get("applyMicros"));
        }
        return ack;
    }

    /** {@code policy/revert}: old content as a new seq. {@code to} null = the newest version unlike the truth. */
    Map<String, Object> revert(String id, Long to, String origin) throws Exception {
        PortSpec port = port(id);
        synchronized (lock) {
            Truth cur = truth(id);
            Long target = to;
            if (target == null) {
                for (long s : history.seqs(id)) {
                    Truth h = readStamped(id, history.dir(id) + "/" + s + ".json");
                    if (h != null && (cur == null || !h.table.digest.equals(cur.table.digest))) { target = s; break; }
                }
                if (target == null) throw new Failure(SEQ_UNKNOWN, "no earlier version of " + id + " on record");
            }
            if (target <= 0) throw new Failure(PolicyRejected.ARG_INVALID, "to");
            byte[] b = history.read(id, target, PolicyParser.MAX_BYTES);
            if (b == null) throw new Failure(SEQ_UNKNOWN, id + " seq " + target + " is not on record (the last " + LivePolicyHistory.KEEP + " are kept)");
            PolicyTable old;
            try {
                old = PolicyParser.parse(b, port);
            } catch (PolicyRejected r) {
                throw Failure.of(r);
            }
            Map<String, Object> out = putLocked(old, old.trialMode, old.trialMs, "revert to seq " + target, origin, false);
            out.put("revertedTo", target);
            return out;
        }
    }

    /** {@code policy/reset}: truth deleted (durably) first, then the host's file, so a crash in between converges. */
    Map<String, Object> reset(String id) throws Exception {
        PortSpec port = port(id);
        LivePolicyHosts.HostTransport host = hostFor(port);
        synchronized (lock) {
            boolean had = ops.delete(truthPath(id));
            ops.delete(stagedPath(id));
            ops.syncDir(path("tables"));
            crash.at("reset-truth");
            pending.remove(host.id() + "\n" + id);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", id);
            out.put("hadTable", had);
            Map<String, Object> hs = new LinkedHashMap<>();
            hs.put(host.id(), resetHost(host, id));
            out.put("hosts", hs);
            return out;
        }
    }

    private Map<String, Object> resetHost(LivePolicyHosts.HostTransport host, String id) {
        LivePolicyHosts.Delivery d;
        try {
            d = host.reset(id);
        } catch (Exception e) {
            d = LivePolicyHosts.Delivery.of(LivePolicyHosts.FAILED, LivePolicyHosts.DELIVERY_FAILED, String.valueOf(e.getMessage()));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (LivePolicyHosts.DIR_MISSING.equals(d.code)) {
            out.put("state", LivePolicyHosts.RESET);
            out.put("detail", "host has no directory: nothing delivered there");
            return out;
        }
        if (LivePolicyHosts.FAILED.equals(d.state)) {
            out.put("state", d.state);
            if (d.code != null) out.put("code", d.code);
            if (d.detail != null) out.put("detail", clip(d.detail, 300));
            return out;
        }
        long deadline = d.nanos + ackWaitMs * 1_000_000L;
        Map<String, Object> receipt = d.receipt;
        while (true) {
            if (receipt == null) receipt = safeStatus(host, id);
            Map<String, Object> ack = ackOf(receipt, 0, d.wallMs, true);
            if (ack == null && d.receipt != null) ack = new LinkedHashMap<>(Map.of("state", (Object) d.state));
            if (ack != null) {
                ack.put("ackMicros", Math.max(0, (System.nanoTime() - d.nanos) / 1000));
                return ack;
            }
            receipt = null;
            long left = deadline - System.nanoTime();
            if (left <= 0) break;
            LockSupport.parkNanos(Math.min(250_000, left));
        }
        out.put("state", LivePolicyHosts.DELIVERED);
        out.put("receipt", "timeout");
        if (d.detail != null) out.put("detail", d.detail);
        return out;
    }

    // ---- reconcile ------------------------------------------------------------------------------------------------

    /** Catches up hosts that were pending (directory now there). Called by put and by the broker's timer. */
    void reconcilePending() throws Exception {
        synchronized (lock) { reconcilePendingLocked(); }
    }

    private void reconcilePendingLocked() throws Exception {
        if (pending.isEmpty()) return;
        for (String key : new ArrayList<>(pending)) {
            int nl = key.indexOf('\n');
            LivePolicyHosts.HostTransport h = hosts.get(key.substring(0, nl));
            if (h == null) { pending.remove(key); continue; }
            if (h.reachable()) reconcileLocked(key.substring(nl + 1));
        }
    }

    /** Brings the host of {@code id} in line with the truth (see the class comment). */
    void reconcile(String id) throws Exception {
        synchronized (lock) { reconcileLocked(id); }
    }

    private void reconcileLocked(String id) throws Exception {
        PortSpec port = ports.port(id);
        if (port == null) return;
        LivePolicyHosts.HostTransport host = hosts.get(port.host);
        if (host == null) return;
        String key = host.id() + "\n" + id;
        Truth truth = readTruthFile(id);
        if (truth == null) {
            Truth fallback = truth(id); // damaged truth file: rewrite it from history
            if (fallback != null) {
                writeTruth(id, fallback.bytes);
                truth = fallback;
            }
        }
        if (!host.reachable()) {
            if (truth != null) pending.add(key);
            else pending.remove(key);
            return;
        }
        LivePolicyHosts.Inbox inbox = host.inbox(id);
        if (truth == null) {
            pending.remove(key);
            if (inbox != null && !inbox.unreadable && inbox.seq > 0) resetHost(host, id); // an interrupted reset
            return;
        }
        if (inbox != null && !inbox.unreadable && inbox.seq == truth.table.seq && truth.table.digest.equals(inbox.digest)) {
            pending.remove(key);
            return;
        }
        if (inbox != null && !inbox.unreadable && inbox.seq >= truth.table.seq) {
            // The host holds a number at or above the truth's with other content: only a fresh number gets through.
            putLocked(truth.table, truth.table.trialMode, truth.table.trialMs, "resync after restart", "broker:reconcile", true);
            return;
        }
        deliver(host, id, truth.bytes);
    }

    private boolean isPending(String host, String id) {
        return pending.contains(host + "\n" + id);
    }

    // ---- inbox ----------------------------------------------------------------------------------------------------

    /** Processes up to {@link #MAX_INBOX_PER_SCAN} files dropped into {@code inbox/}; returns how many. */
    int scanInbox() {
        int done = 0;
        String inbox = path("inbox");
        for (String name : ops.list(inbox)) {
            if (done >= MAX_INBOX_PER_SCAN) break;
            if (name.startsWith(".") || !name.endsWith(".json") || name.length() > 128) continue;
            String file = inbox + "/" + name;
            Map<String, Object> result;
            try {
                byte[] raw = ops.readNoFollow(file, PolicyParser.MAX_BYTES);
                if (raw == null) continue;
                if (raw.length > PolicyParser.MAX_BYTES) throw new Failure(PolicyRejected.TOO_LARGE, raw.length + " bytes");
                result = put(raw, null, null, "inbox " + name, "inbox");
                result.put("ok", true);
            } catch (Failure f) {
                result = error(f.code, f.detail);
            } catch (IOException e) {
                result = error(PolicyRejected.JSON_INVALID, "read: " + e.getMessage());
            } catch (Exception | LinkageError e) {
                result = error(BUS_FAILED, e.getClass().getSimpleName());
            }
            result.put("file", name);
            result.put("atMs", System.currentTimeMillis());
            ops.delete(file);
            writeResult(name, result);
            done++;
        }
        return done;
    }

    private void writeResult(String name, Map<String, Object> result) {
        String dir = path("inbox/.results");
        try {
            ops.mkdirs(dir);
            ops.writeAtomic(dir + "/" + name, MiniJson.write(result, 2).concat("\n").getBytes(StandardCharsets.UTF_8));
            List<String> names = new ArrayList<>();
            for (String n : ops.list(dir)) if (n.endsWith(".json") && !n.startsWith(".")) names.add(n);
            if (names.size() > MAX_RESULTS) {
                names.sort((a, b) -> Long.compare(new File(dir, a).lastModified(), new File(dir, b).lastModified()));
                for (int i = 0; i < names.size() - MAX_RESULTS; i++) ops.delete(dir + "/" + names.get(i));
            }
        } catch (IOException e) {
            System.err.println("HaiPro policy bus: cannot write inbox result " + name + ": " + e.getMessage());
        }
    }

    static Map<String, Object> error(String code, String detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("code", code);
        if (detail != null) m.put("detail", clip(detail, 300));
        return m;
    }

    // ---- reads ----------------------------------------------------------------------------------------------------

    private static Map<String, Object> safeStatus(LivePolicyHosts.HostTransport host, String id) {
        try {
            return host.status(id);
        } catch (Exception e) {
            return LivePolicyHosts.unreadable(String.valueOf(e.getMessage()));
        }
    }

    /** A receipt boiled down for status/list; {@code expected} is the digest the bus wants the host to run. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> summary(Map<String, Object> receipt, String expected, boolean pending) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (receipt == null) {
            out.put("state", pending ? LivePolicyHosts.PENDING : "none");
        } else if (!(receipt.get("active") instanceof Map)) {
            out.putAll(receipt);
        } else {
            Map<String, Object> active = (Map<String, Object>) receipt.get("active");
            out.put("state", active.get("state"));
            out.put("seq", active.get("seq"));
            out.put("digest", active.get("digest"));
            out.put("source", active.get("source"));
            out.put("inSync", expected != null && expected.equals(active.get("digest")));
            if (receipt.get("lastOffer") != null) out.put("lastOffer", receipt.get("lastOffer"));
            for (String k : new String[] {"pid", "faults", "dispatches", "quarantined", "drift", "live"}) {
                if (receipt.containsKey(k)) out.put(k, receipt.get(k));
            }
        }
        if (pending) out.put("pending", true);
        return out;
    }

    private String builtinDigest(String id) {
        byte[] b = ports.builtin(id);
        PortSpec p = ports.port(id);
        if (b == null || p == null) return null;
        try {
            return PolicyParser.parse(b, p).digest;
        } catch (PolicyRejected r) {
            return null;
        }
    }

    /** {@code policy/ports}. */
    Map<String, Object> portsList() {
        List<Object> out = new ArrayList<>();
        for (String id : ports.ids()) {
            PortSpec p = ports.port(id);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.id);
            m.put("host", p.host);
            m.put("kind", p.kind);
            m.put("abi", (long) p.abi);
            out.add(m);
        }
        return Collections.singletonMap("ports", out);
    }

    /** {@code policy/status}: every port, or {@code id}'s; per host the receipt summary. */
    Map<String, Object> status(String id) {
        List<String> ids = id == null ? ports.ids() : Collections.singletonList(port(id).id);
        List<Object> tables = new ArrayList<>();
        for (String i : ids) {
            PortSpec p = ports.port(i);
            Truth t = truth(i);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", i);
            m.put("kind", p.kind);
            m.put("host", p.host);
            if (t != null) {
                Map<String, Object> truth = result(t.table);
                truth.remove("id");
                truth.remove("kind");
                truth.put("atMs", t.table.atMs);
                truth.put("origin", t.table.origin);
                m.put("truth", truth);
            } else {
                m.put("truth", MiniJson.NULL);
            }
            String builtin = builtinDigest(i);
            if (builtin != null) m.put("builtinDigest", builtin);
            Map<String, Object> hs = new LinkedHashMap<>();
            LivePolicyHosts.HostTransport h = hosts.get(p.host);
            if (h != null) hs.put(h.id(), summary(safeStatus(h, i), t != null ? t.table.digest : builtin, isPending(h.id(), i)));
            m.put("hosts", hs);
            tables.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tables", tables);
        if (hostsError != null) out.put("hostsError", hostsError);
        return out;
    }

    /** {@code policy/list}: one line per port. */
    @SuppressWarnings("unchecked")
    Map<String, Object> list() {
        List<Object> rows = new ArrayList<>();
        for (Object o : (List<Object>) status(null).get("tables")) {
            Map<String, Object> s = (Map<String, Object>) o;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", s.get("id"));
            m.put("kind", s.get("kind"));
            Object truth = s.get("truth");
            m.put("seq", truth instanceof Map ? ((Map<String, Object>) truth).get("seq") : 0L);
            m.put("digest", truth instanceof Map ? ((Map<String, Object>) truth).get("digest") : s.get("builtinDigest"));
            Map<String, Object> hs = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : ((Map<String, Object>) s.get("hosts")).entrySet()) {
                Map<String, Object> h = (Map<String, Object>) e.getValue(), line = new LinkedHashMap<>();
                for (String k : new String[] {"state", "seq", "inSync", "pending", "code"}) if (h.containsKey(k)) line.put(k, h.get(k));
                hs.put(e.getKey(), line);
            }
            m.put("hosts", hs);
            rows.add(m);
        }
        return Collections.singletonMap("tables", rows);
    }

    /** {@code policy/get}: the truth (or {@code seq} from history, or the built-in table) and the seqs on record. */
    Map<String, Object> get(String id, Long s) throws Exception {
        PortSpec p = port(id);
        byte[] bytes;
        String source;
        if (s != null) {
            if (s <= 0) throw new Failure(PolicyRejected.ARG_INVALID, "seq");
            bytes = history.read(id, s, PolicyParser.MAX_BYTES);
            if (bytes == null) throw new Failure(SEQ_UNKNOWN, id + " seq " + s);
            source = "history";
        } else {
            Truth t = truth(id);
            if (t != null) {
                bytes = t.bytes;
                source = "bus";
            } else {
                bytes = ports.builtin(id);
                if (bytes == null) throw new Failure(TABLE_UNKNOWN, id + " has neither a table on the bus nor a built-in one");
                source = "builtin";
            }
        }
        PolicyTable table;
        Object json;
        try {
            table = PolicyParser.parse(bytes, p);
            json = MiniJson.parse(bytes, PolicyParser.MAX_BYTES);
        } catch (PolicyRejected r) {
            throw Failure.of(r);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("source", source);
        out.put("seq", table.seq);
        out.put("digest", table.digest);
        out.put("table", json);
        out.put("history", new ArrayList<Object>(history.seqs(id)));
        return out;
    }

    /** {@code policy/lint}: validation only. */
    Map<String, Object> lint(byte[] raw) {
        try {
            PolicyTable t = parse(raw);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("id", t.id);
            out.put("kind", t.kind);
            out.put("digest", t.digest);
            if ("fsm".equals(t.kind)) out.put("rules", (long) t.ruleCount());
            return out;
        } catch (Failure f) {
            return error(f.code, f.detail);
        }
    }

    /** {@code policy/trace}: the host's ring decoded, newest {@code limit} records. */
    Map<String, Object> trace(String id, String hostId, int limit) throws Exception {
        PortSpec p = port(id);
        LivePolicyHosts.HostTransport h = host(hostId);
        if (!h.id().equals(p.host)) throw new Failure(LivePolicyHosts.TRACE_UNAVAILABLE, "not the port host");
        if ("decision".equals(p.kind)) {
            List<Map<String, Object>> events = decisionTrace(p, h);
            Map<String, Object> answer = PolicyReplay.Decisions.document(p, events.subList(Math.max(0, events.size() - limit), events.size()));
            answer.put("total", (long) events.size());
            return answer;
        }
        byte[] ring = readTrace(h, id);
        List<PolicyTrace.Record> records;
        try {
            records = PolicyTrace.decode(ring);
        } catch (PolicyRejected r) {
            throw new Failure(LivePolicyHosts.TRACE_UNAVAILABLE, r.detail);
        }
        List<String> states = p.states();
        List<Object> out = new ArrayList<>();
        for (int i = Math.max(0, records.size() - limit); i < records.size(); i++) {
            PolicyTrace.Record r = records.get(i);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("index", r.index);
            m.put("tMs", r.tNanos / 1_000_000.0);
            m.put("tableSeq", (long) r.tableSeqLow);
            if (r.isSwitch()) {
                m.put("event", "(table switch)");
            } else {
                m.put("event", r.event < p.eventCount() ? p.eventName(r.event) : "#" + r.event);
                m.put("arg", (long) r.arg);
                m.put("before", stateName(states, r.before));
                m.put("after", stateName(states, r.after));
                m.put("rule", (long) r.rule);
                List<Object> ops = new ArrayList<>();
                for (int b = 0; b < Math.min(64, p.opCount()); b++) if ((r.opsMask >>> b & 1) != 0) ops.add(p.opName(b));
                m.put("ops", ops);
            }
            out.add(m);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id);
        result.put("host", h.id());
        result.put("total", (long) records.size());
        result.put("records", out);
        return result;
    }

    private static String stateName(List<String> states, int i) {
        return i >= 0 && i < states.size() ? states.get(i) : (i == PolicyTrace.STATE_GONE ? "(gone)" : "#" + i);
    }

    private static byte[] readTrace(LivePolicyHosts.HostTransport h, String id) {
        try {
            return h.trace(id);
        } catch (Exception e) {
            String m = String.valueOf(e.getMessage());
            String prefix = LivePolicyHosts.TRACE_UNAVAILABLE + ": ";
            throw new Failure(LivePolicyHosts.TRACE_UNAVAILABLE, m.startsWith(prefix) ? m.substring(prefix.length()) : m);
        }
    }

    /**
     * {@code policy/replay}: the host's ring through the table it was recorded with (the one its receipt names:
     * built-in, truth or a history entry with that digest) and through the candidate.
     */
    Map<String, Object> replay(String id, String hostId, byte[] candidateRaw) throws Exception {
        return replay(id, hostId, candidateRaw, null);
    }

    private static List<Map<String, Object>> decisionTrace(PortSpec p, LivePolicyHosts.HostTransport h) {
        if (!PolicyReplay.Decisions.NOTCH.equals(p.id))
            throw new Failure(LivePolicyHosts.TRACE_UNAVAILABLE, "this decision port has no input recorder");
        try { return PolicyReplay.Decisions.read(h.trace(p.id), p); }
        catch (Exception missing) { throw new Failure(PolicyReplay.Decisions.INCOMPLETE, "no complete trace for " + p.id); }
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> replay(String id, String hostId, byte[] candidateRaw, String traceId) throws Exception {
        PortSpec p = port(id);
        LivePolicyHosts.HostTransport h = host(hostId);
        PolicyTable candidate = parse(candidateRaw);
        if (!candidate.id.equals(id)) throw new Failure(PolicyRejected.ID_MISMATCH, "candidate is for " + candidate.id);
        if (!h.id().equals(p.host)) throw new Failure(LivePolicyHosts.TRACE_UNAVAILABLE, "not the port host");
        if ("decision".equals(p.kind)) {
            List<Map<String, Object>> events = decisionTrace(p, h);
            Map<String, PolicyTable> versions = new LinkedHashMap<>();
            for (Map<String, Object> event : events) {
                if (traceId != null && !traceId.equals(event.get("traceId"))) continue;
                String digest = (String) event.get("digest");
                if (versions.containsKey(digest)) continue;
                PolicyTable recorded = recordedTable(id, p, digest);
                if (!digest.equals(recorded.digest))
                    throw new Failure(PolicyReplay.Decisions.INCOMPLETE, "recorded table is no longer available");
                versions.put(digest, recorded);
            }
            try { return PolicyReplay.Decisions.replay(events, versions, candidate, traceId); }
            catch (PolicyRejected invalid) { throw Failure.of(invalid); }
        }
        if (traceId != null) throw new Failure(PolicyRejected.ARG_INVALID, "traceId requires a decision table");
        byte[] ring = readTrace(h, id);
        Map<String, Object> receipt = safeStatus(h, id);
        String activeDigest = null;
        if (receipt != null && receipt.get("active") instanceof Map) activeDigest = (String) ((Map<String, Object>) receipt.get("active")).get("digest");
        PolicyTable recorded = recordedTable(id, p, activeDigest);
        try {
            Map<String, Object> out = new LinkedHashMap<>(PolicyReplay.run(ring, p, recorded, candidate).toMap());
            out.put("recordedSeq", recorded.seq);
            return out;
        } catch (PolicyRejected r) {
            throw Failure.of(r);
        }
    }

    private PolicyTable recordedTable(String id, PortSpec p, String digest) throws Exception {
        List<byte[]> candidates = new ArrayList<>();
        Truth t = truth(id);
        if (t != null) candidates.add(t.bytes);
        for (long s : history.seqs(id)) {
            byte[] b = history.read(id, s, PolicyParser.MAX_BYTES);
            if (b != null) candidates.add(b);
        }
        byte[] builtin = ports.builtin(id);
        if (builtin != null) candidates.add(builtin);
        PolicyTable first = null;
        for (byte[] b : candidates) {
            try {
                PolicyTable c = PolicyParser.parse(b, p);
                if (first == null) first = c;
                if (digest == null || c.digest.equals(digest)) return c;
            } catch (PolicyRejected ignored) {
                // a damaged history entry is skipped
            }
        }
        if (first == null) throw new Failure(TABLE_UNKNOWN, "no table to replay " + id + " against");
        return first;
    }

    static String clip(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
