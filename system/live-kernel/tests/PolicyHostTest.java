// SPDX-License-Identifier: Apache-2.0
import com.haipro.live.policy.FsmMachine;
import com.haipro.live.policy.PolicyHost;
import com.haipro.live.policy.PolicySlot;
import com.haipro.live.policy.PolicyTable;
import com.haipro.live.policy.PortSpec;

/**
 * DoD ⑥: PolicyHost: duplicate seq ignored, quarantine, trial then commit, fault rollback, three-level start-up,
 * the built-in table always available; plus reset, pin, receipts and kernel faults.
 */
public final class PolicyHostTest {
    static final String ID = "home.minusone.ime-focus";
    static final String INBOX = ID + ".json", LAST_GOOD = ".last_good/" + ID + ".json", STATUS = ".status/" + ID + ".json";
    static PortSpec port;
    static PolicyTable newT, oldT;

    /** {@code table} with a bus section stamped on it. */
    static byte[] stamped(PolicyTable table, long seq, String mode) {
        String t = new String(table.bytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
        String bus = ",\n  \"bus\": { \"seq\": " + seq + ", \"atMs\": 1796840000000, \"origin\": \"test\""
            + (mode == null ? "" : ", \"trial\": { \"mode\": \"" + mode + "\", \"ms\": 3000 }") + " }\n}";
        return Check.utf8(t.substring(0, t.length() - 1).replaceAll("\\s+$", "") + bus);
    }

    static String status(FakeIo io) {
        return io.text(STATUS);
    }

    public static void main(String[] args) {
        port = Check.imePort();
        newT = Check.newTable(port);
        oldT = Check.oldTable(port);

        Check.test("start-up with no files: built-in table", () -> {
            FakeIo io = new FakeIo();
            PolicySlot slot = new PolicyHost("agent", io, 10291).register(port, newT.bytes());
            Check.eq(PolicySlot.SOURCE_BUILTIN, slot.source(), "source");
            Check.eq(newT.digest, slot.current().digest, "digest");
            String s = status(io);
            Check.ok(s.contains("\"schema\": \"haipro.policy-status/1\"") && s.contains("\"pid\": 10291") && s.contains("\"source\": \"builtin\""), s);
        });
        Check.test("start-up order: inbox -> last_good -> built in", () -> {
            FakeIo io = new FakeIo();
            io.put(INBOX, stamped(oldT, 5, null));
            io.put(LAST_GOOD, stamped(newT, 4, null));
            PolicyHost host = new PolicyHost("agent", io);
            PolicySlot slot = host.register(port, newT.bytes());
            Check.eq(PolicySlot.SOURCE_INBOX, slot.source(), "inbox wins");
            Check.eq(PolicyHost.STATE_TRIAL, host.state(ID), "an inbox table that is not last_good restarts its trial");
            Check.eq(newT.digest, slot.previous().digest, "previous = last_good");

            FakeIo io2 = new FakeIo();
            io2.put(INBOX, Check.utf8("{ not json"));
            io2.put(LAST_GOOD, stamped(oldT, 4, null));
            PolicyHost h2 = new PolicyHost("agent", io2);
            PolicySlot s2 = h2.register(port, newT.bytes());
            Check.eq(PolicySlot.SOURCE_LAST_GOOD, s2.source(), "corrupt inbox -> last_good");
            Check.eq(PolicyHost.STATE_COMMITTED, h2.state(ID), "last_good is committed");
            Check.ok(status(io2).contains("POLICY_JSON_INVALID"), "receipt names the inbox refusal");

            FakeIo io3 = new FakeIo();
            io3.put(INBOX, Check.utf8("[]"));
            io3.put(LAST_GOOD, Check.utf8("{\"schema\":\"haipro.policy/1\"}"));
            PolicySlot s3 = new PolicyHost("agent", io3).register(port, newT.bytes());
            Check.eq(PolicySlot.SOURCE_BUILTIN, s3.source(), "both corrupt -> built in");

            FakeIo io4 = new FakeIo();
            io4.put(INBOX, stamped(oldT, 5, null));
            io4.unreadable.add(INBOX);
            PolicySlot s4 = new PolicyHost("agent", io4).register(port, newT.bytes());
            Check.eq(PolicySlot.SOURCE_BUILTIN, s4.source(), "unreadable (symlink) inbox -> built in");

            FakeIo io5 = new FakeIo();
            io5.put(INBOX, stamped(oldT, 5, null));
            io5.put(LAST_GOOD, stamped(oldT, 5, null));
            PolicyHost h5 = new PolicyHost("agent", io5);
            h5.register(port, newT.bytes());
            Check.eq(PolicyHost.STATE_COMMITTED, h5.state(ID), "inbox == last_good is committed");
        });
        Check.test("quarantined inbox and last_good are skipped at start-up", () -> {
            FakeIo io = new FakeIo();
            io.put(INBOX, stamped(oldT, 5, null));
            io.put(LAST_GOOD, stamped(oldT, 5, null));
            io.put(".quarantine", Check.utf8(oldT.digest + "\n"));
            PolicySlot slot = new PolicyHost("agent", io).register(port, newT.bytes());
            Check.eq(PolicySlot.SOURCE_BUILTIN, slot.source(), "source");
            Check.ok(status(io).contains("POLICY_QUARANTINED"), status(io));
        });
        Check.test("a built-in table that does not parse is a build error", () -> {
            try {
                new PolicyHost("agent", new FakeIo()).register(port, Check.utf8("{}"));
                throw new AssertionError("accepted");
            } catch (IllegalArgumentException expected) {
                // ok
            }
        });
        Check.test("apply, duplicate seq ignored, same digest ignored, malformed rejected and active unchanged", () -> {
            FakeIo io = new FakeIo();
            PolicyHost host = new PolicyHost("agent", io);
            PolicySlot slot = host.register(port, newT.bytes());
            io.put(INBOX, stamped(oldT, 42, null));
            host.onFileEvent(INBOX);
            Check.eq(42L, slot.current().seq, "applied");
            Check.eq(PolicyHost.STATE_TRIAL, host.state(ID), "trial");
            Check.ok(status(io).contains("\"result\": \"applied\"") && status(io).contains("\"applyMicros\""), status(io));
            io.put(INBOX, stamped(newT, 41, null));
            host.onFileEvent(INBOX);
            Check.eq(42L, slot.current().seq, "lower seq ignored");
            io.put(INBOX, stamped(newT, 42, null));
            host.onFileEvent(INBOX);
            Check.eq(oldT.digest, slot.current().digest, "equal seq ignored");
            Check.ok(status(io).contains("\"result\": \"ignored\""), status(io));
            io.put(INBOX, stamped(oldT, 43, null));
            host.onFileEvent(INBOX);
            Check.eq(42L, slot.current().seq, "same digest at a higher seq is still the same table");
            io.put(INBOX, Check.utf8("{\"schema\":\"haipro.policy/1\",\"id\":\"home.minusone.ime-focus\",\"bogus\":1}"));
            host.onFileEvent(INBOX);
            Check.eq(42L, slot.current().seq, "rejected: active unchanged");
            Check.ok(status(io).contains("POLICY_FIELD_UNKNOWN"), status(io));
            host.onFileEvent(".home.minusone.ime-focus.json.tmp");
            host.onFileEvent("other.port.json");
            host.onFileEvent("home.minusone.ime-focus.txt");
            Check.eq(42L, slot.current().seq, "dot files, other ports and non-json are ignored");
        });
        Check.test("trial: clock starts at first use; committed after trial.ms; last_good written", () -> {
            FakeIo io = new FakeIo();
            PolicyHost host = new PolicyHost("agent", io);
            PolicySlot slot = host.register(port, newT.bytes());
            io.put(INBOX, stamped(oldT, 7, null));
            host.onFileEvent(INBOX);
            io.advance(10_000);
            Check.eq(PolicyHost.STATE_TRIAL, host.state(ID), "an unused table stays on trial");
            FsmMachine m = new FsmMachine(slot, (op, arg) -> {}, null, host.trace(ID));
            m.dispatch("shellVisible", 1);
            io.advance(2_999);
            Check.eq(PolicyHost.STATE_TRIAL, host.state(ID), "still on trial at 2999 ms");
            io.advance(1);
            Check.eq(PolicyHost.STATE_COMMITTED, host.state(ID), "committed at 3000 ms");
            Check.ok(io.files.containsKey(LAST_GOOD), "last_good written");
            Check.eq(oldT.digest, Check.table(port, io.files.get(LAST_GOOD)).digest, "last_good content");
            Check.ok(status(io).contains("\"result\": \"committed\""), status(io));
            Check.ok(host.trace(ID).written() >= 1, "trace recorded");
        });
        Check.test("fault on trial: back to the previous table, quarantined, re-offer refused", () -> {
            FakeIo io = new FakeIo();
            PolicyHost host = new PolicyHost("agent", io);
            PolicySlot slot = host.register(port, newT.bytes());
            io.put(INBOX, stamped(oldT, 8, null));
            host.onFileEvent(INBOX);
            host.reportFault(ID, "IME_FLAP");
            Check.eq(newT.digest, slot.current().digest, "switched back synchronously");
            Check.eq(PolicySlot.SOURCE_BUILTIN, slot.source(), "previous was the built-in");
            Check.ok(host.quarantined().contains(oldT.digest), "quarantined in memory");
            io.advance(0);
            Check.ok(io.text(".quarantine").contains(oldT.digest), "quarantine persisted by the scheduled write");
            String s = status(io);
            Check.ok(s.contains("\"result\": \"reverted\"") && s.contains("\"code\": \"IME_FLAP\""), s);
            io.put(INBOX, stamped(oldT, 9, null));
            host.onFileEvent(INBOX);
            Check.eq(newT.digest, slot.current().digest, "re-offer refused");
            Check.ok(status(io).contains("POLICY_QUARANTINED"), status(io));
            io.put(INBOX, stamped(oldT, 10, "pin"));
            host.onFileEvent(INBOX);
            Check.eq(oldT.digest, slot.current().digest, "pin overrides the quarantine");
            host.reportFault(ID, "IME_FLAP");
            host.reportFault(ID, "IME_FLAP");
            host.reportFault(ID, "IME_FLAP");
            Check.eq(oldT.digest, slot.current().digest, "pin: never switched back");
            io.advance(0);
            Check.ok(status(io).contains("\"faults\": 4"), status(io));
        });
        Check.test("fault after commit: the second fault switches back; committed table dropped from last_good", () -> {
            FakeIo io = new FakeIo();
            PolicyHost host = new PolicyHost("agent", io);
            PolicySlot slot = host.register(port, newT.bytes());
            io.put(INBOX, stamped(oldT, 11, null));
            host.onFileEvent(INBOX);
            host.noteUse(ID);
            io.advance(3_000);
            Check.eq(PolicyHost.STATE_COMMITTED, host.state(ID), "committed");
            host.reportFault(ID, "IME_FLAP");
            Check.eq(oldT.digest, slot.current().digest, "one fault after commit is tolerated");
            host.reportFault(ID, "IME_FLAP");
            Check.eq(newT.digest, slot.current().digest, "second fault switches back");
            Check.eq(PolicySlot.SOURCE_BUILTIN, slot.source(), "to the built-in (last_good was the faulting table)");
            io.advance(0);
            Check.ok(!io.files.containsKey(LAST_GOOD), "last_good removed");
        });
        Check.test("fault on trial with a committed previous inbox table returns to it", () -> {
            FakeIo io = new FakeIo();
            PolicyHost host = new PolicyHost("agent", io);
            PolicySlot slot = host.register(port, newT.bytes());
            io.put(INBOX, stamped(oldT, 1, null));
            host.onFileEvent(INBOX);
            host.noteUse(ID);
            io.advance(3_000);
            String patched = new String(stamped(newT, 2, null), java.nio.charset.StandardCharsets.UTF_8).replace("(#143)", "(#143) variant");
            io.put(INBOX, Check.utf8(patched));
            host.onFileEvent(INBOX);
            Check.eq(2L, slot.current().seq, "variant on trial");
            host.reportFault(ID, "IME_STUCK_GRANT");
            Check.eq(oldT.digest, slot.current().digest, "back to the committed seq 1");
            Check.eq(PolicySlot.SOURCE_INBOX, slot.source(), "source of that table");
        });
        Check.test("kernel fault (op throws) during trial reverts", () -> {
            FakeIo io = new FakeIo();
            PolicyHost host = new PolicyHost("agent", io);
            PolicySlot slot = host.register(port, newT.bytes());
            io.put(INBOX, stamped(oldT, 3, null));
            host.onFileEvent(INBOX);
            FsmMachine m = new FsmMachine(slot, (op, arg) -> { throw new IllegalStateException("host bug"); }, null, null);
            m.dispatch("shellVisible", 1);
            m.dispatch("remoteImeRequest", 1);
            Check.eq(newT.digest, slot.current().digest, "reverted on POLICY_OP_THREW");
            io.advance(0);
            Check.ok(status(io).contains(FsmMachine.FAULT_OP_THREW), status(io));
        });
        Check.test("the built-in table is never switched away from by faults", () -> {
            FakeIo io = new FakeIo();
            PolicyHost host = new PolicyHost("agent", io);
            PolicySlot slot = host.register(port, newT.bytes());
            for (int i = 0; i < 10; i++) host.reportFault(ID, "IME_FLAP");
            Check.eq(newT.digest, slot.current().digest, "built-in stays");
            Check.ok(host.quarantined().isEmpty(), "nothing quarantined");
        });
        Check.test("deleting the inbox file (policy/reset) returns to the built-in table", () -> {
            FakeIo io = new FakeIo();
            PolicyHost host = new PolicyHost("agent", io);
            PolicySlot slot = host.register(port, newT.bytes());
            io.put(INBOX, stamped(oldT, 12, null));
            host.onFileEvent(INBOX);
            host.noteUse(ID);
            io.advance(3_000);
            Check.ok(io.files.containsKey(LAST_GOOD), "committed");
            io.files.remove(INBOX);
            host.onFileEvent(INBOX);
            Check.eq(newT.digest, slot.current().digest, "built in");
            Check.ok(!io.files.containsKey(LAST_GOOD), "last_good dropped so a restart stays built in");
            Check.ok(status(io).contains("\"result\": \"reset\""), status(io));
            Check.eq(PolicySlot.SOURCE_BUILTIN, new PolicyHost("agent", io).register(port, newT.bytes()).source(), "restart");
        });
        Check.test("a commit timer from a replaced table does nothing", () -> {
            FakeIo io = new FakeIo();
            PolicyHost host = new PolicyHost("agent", io);
            PolicySlot slot = host.register(port, newT.bytes());
            io.put(INBOX, stamped(oldT, 20, null));
            host.onFileEvent(INBOX);
            host.noteUse(ID);
            io.advance(1_000);
            io.put(INBOX, stamped(newT, 21, null));
            host.onFileEvent(INBOX);
            io.advance(2_500); // the first timer fires here
            Check.eq(PolicyHost.STATE_TRIAL, host.state(ID), "seq 21 not committed by seq 20's timer");
            Check.ok(!io.files.containsKey(LAST_GOOD), "nothing committed");
            Check.eq(21L, slot.current().seq, "seq 21 active");
        });
        Check.test("register is idempotent", () -> {
            PolicyHost host = new PolicyHost("agent", new FakeIo());
            Check.ok(host.register(port, newT.bytes()) == host.register(port, newT.bytes()), "same slot");
        });
        Check.test("concurrent file events, faults and dispatches: no exception, slot always a valid table", () -> {
            FakeIo io = new FakeIo() {
                @Override public synchronized byte[] readBounded(String name, int max) throws java.io.IOException { return super.readBounded(name, max); }
                @Override public synchronized void writeAtomic(String name, byte[] bytes) { super.writeAtomic(name, bytes); }
                @Override public synchronized void delete(String name) { super.delete(name); }
                @Override public void schedule(long d, Runnable t) { t.run(); } // inline, without holding the Io monitor
            };
            PolicyHost host = new PolicyHost("agent", io);
            PolicySlot slot = host.register(port, newT.bytes());
            java.util.concurrent.atomic.AtomicReference<Throwable> err = new java.util.concurrent.atomic.AtomicReference<>();
            Thread writer = new Thread(() -> {
                try {
                    for (int i = 1; i <= 2_000; i++) {
                        synchronized (io) { io.put(INBOX, stamped(i % 2 == 0 ? oldT : newT, i, "pin")); }
                        host.onFileEvent(INBOX);
                        if (i % 7 == 0) host.reportFault(ID, "IME_FLAP");
                    }
                } catch (Throwable t) { err.set(t); }
            });
            writer.start();
            FsmMachine m = new FsmMachine(slot, (op, arg) -> {}, null, null);
            java.util.Random rnd = new java.util.Random(3);
            while (writer.isAlive()) {
                m.dispatch(rnd.nextInt(8), rnd.nextInt(2));
                Check.ok(slot.current() != null, "slot");
            }
            writer.join();
            if (err.get() != null) throw new AssertionError(err.get());
            Check.eq(2_000L, slot.current().seq, "last delivery wins");
        });
        Check.finish("PolicyHostTest");
    }
}
