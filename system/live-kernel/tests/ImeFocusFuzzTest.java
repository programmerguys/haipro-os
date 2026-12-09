// SPDX-License-Identifier: Apache-2.0
import com.haipro.live.policy.FsmMachine;
import com.haipro.live.policy.FsmPort;
import com.haipro.live.policy.PolicySlot;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

/**
 * DoD ③: 100,000 random event sequences. For each event: no exception, at most 8 ops per dispatch, state always in
 * {IDLE, REQUESTED, SHOWN}. On top of the DoD, every step is compared with the transliterated Kotlin
 * ({@link ImeFocusReference}): the built-in table against a1b4bdd1, the pre143 fixture against 0357a667^ (same log,
 * same state after every event). A second pass uses a host port that re-enters the machine from inside ops (up to
 * 24 events per op) to drive the 16-slot queue into overflow: still no exception, still a valid state, and every
 * dropped event is reported as a fault.
 */
public final class ImeFocusFuzzTest {
    static final int SEQUENCES = Integer.getInteger("fuzz.sequences", 100_000);
    static final Set<String> STATES = new HashSet<>(Arrays.asList("IDLE", "REQUESTED", "SHOWN"));

    static void apply(ImeModel m, int event, boolean b) {
        switch (event) {
            case 0: m.onRemoteImeRequest(b); break;
            case 1: m.onImeInsets(b); break;
            case 2: m.onHostWindowFocus(b); break;
            case 3: m.onHostAttached(b); break;
            case 4: m.onHostDetached(); break;
            case 5: m.onHostActive(b); break;
            case 6: m.onShellVisible(b); break;
            default: m.onSurfaceLost(); break;
        }
    }

    static long differential(boolean post143, long seed) {
        Random rnd = new Random(seed);
        PolicySlot slot = post143 ? Check.newSlot() : Check.oldSlot();
        long events = 0;
        for (int s = 0; s < SEQUENCES; s++) {
            ImeHarness k = new ImeHarness(slot);
            ImeFocusReference r = new ImeFocusReference(post143);
            int len = 1 + rnd.nextInt(48);
            for (int i = 0; i < len; i++) {
                int ev = rnd.nextInt(8);
                boolean b = rnd.nextBoolean();
                int before = k.log.size();
                apply(k, ev, b);
                apply(r, ev, b);
                events++;
                int ops = k.log.size() - before;
                if (ops > 8) throw new AssertionError("seq " + s + " step " + i + ": " + ops + " ops in one dispatch");
                if (!STATES.contains(k.state())) throw new AssertionError("seq " + s + ": state " + k.state());
                if (!k.state().equals(r.state()) || !k.log.equals(r.log)) {
                    throw new AssertionError("seq " + s + " step " + i + " (event " + ev + "," + b + "): kernel " + k.state()
                        + " " + k.log + " vs reference " + r.state() + " " + r.log);
                }
            }
        }
        return events;
    }

    public static void main(String[] args) {
        Check.test(SEQUENCES + " random sequences: built-in table == ImeFocusProxy.kt @ a1b4bdd1", () -> {
            long t0 = System.nanoTime();
            long n = differential(true, 0x1A1B4BDD1L);
            System.out.printf("       %d events in %.0f ms%n", n, (System.nanoTime() - t0) / 1e6);
        });
        Check.test(SEQUENCES + " random sequences: pre143 fixture == ImeFocusProxy.kt @ 0357a667^", () -> {
            long n = differential(false, 0x0357A667L);
            System.out.printf("       %d events%n", n);
        });
        Check.test("arbitrary long arguments are normalized, never thrown on", () -> {
            Random rnd = new Random(7);
            List<String> sink = new java.util.ArrayList<>();
            FsmMachine m = new FsmMachine(Check.newSlot(), (op, arg) -> sink.add(op), null, null);
            for (int i = 0; i < 200_000; i++) {
                m.dispatch(rnd.nextInt(10) - 1, rnd.nextLong());
                m.dispatch(i % 3 == 0 ? "noSuchEvent" : "shellVisible", rnd.nextLong());
                Check.ok(STATES.contains(m.state()), "state");
            }
        });
        Check.test("re-entrant ops past the 16-slot queue: consistent state, drops reported as faults", () -> {
            Random rnd = new Random(42);
            final FsmMachine[] box = new FsmMachine[1];
            final int[] reentries = {0};
            FsmPort port = (op, arg) -> {
                int burst = rnd.nextInt(25);
                for (int i = 0; i < burst; i++) {
                    reentries[0]++;
                    box[0].dispatch(rnd.nextInt(8), rnd.nextInt(2));
                }
            };
            FsmMachine m = new FsmMachine(Check.newSlot(), port, (e, a, b, af, r, ops) -> {
                if (Long.bitCount(ops) > 8) throw new AssertionError("ops " + ops);
            }, null);
            box[0] = m;
            for (int s = 0; s < 20_000; s++) {
                m.dispatch(rnd.nextInt(8), rnd.nextInt(2));
                Check.ok(STATES.contains(m.state()), "state " + m.state());
            }
            Check.ok(m.dropped() > 0, "the queue overflowed at least once");
            Check.eq(m.dropped(), m.faults(), "every drop is a fault");
            System.out.printf("       %d re-entrant events, %d dropped%n", reentries[0], m.dropped());
        });
        Check.test("ops that throw: remaining ops still run, one fault per dispatch", () -> {
            List<String> ran = new java.util.ArrayList<>();
            FsmMachine m = new FsmMachine(Check.newSlot(), (op, arg) -> {
                ran.add(op);
                if (op.equals("revokeEmbeddedFocus")) throw new IllegalStateException("boom");
            }, null, null);
            m.dispatch("shellVisible", 1);
            m.dispatch("remoteImeRequest", 1);
            m.dispatch("shellVisible", 0);
            Check.eq(Arrays.asList("grantEmbeddedFocus", "revokeEmbeddedFocus", "hideIme", "reportImeShown"), ran, "ops");
            Check.eq("IDLE", m.state(), "state");
            Check.eq(1L, m.faults(), "faults");
        });
        Check.finish("ImeFocusFuzzTest");
    }
}
