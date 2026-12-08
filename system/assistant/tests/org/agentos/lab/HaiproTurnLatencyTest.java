package org.agentos.lab;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;

/**
 * Time to first token on the phone: the bounded, cached reads a turn's context needs
 * ({@link PrepareCache}, {@link MemoryContext}), the conversation lanes that keep one conversation's
 * turn from queueing behind another's ({@link ConversationLanes}), and the stage timing line
 * ({@link TurnTimings}).
 */
public final class HaiproTurnLatencyTest {
    static int checks;
    static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }

    static final ExecutorService LOADERS = Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "test-loader"); t.setDaemon(true); return t; });

    static void waitFor(java.util.function.BooleanSupplier condition, String message) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > until) throw new AssertionError("timed out: " + message);
            Thread.sleep(5);
        }
        checks++;
    }

    static long millisSince(long start) { return (System.nanoTime() - start) / 1_000_000L; }

    public static void main(String[] args) throws Exception {
        cache();
        hopelessWait();
        memory();
        lanes();
        timings();
        System.out.println("HaiproTurnLatencyTest: " + checks + " checks passed");
    }

    // ---- PrepareCache -------------------------------------------------------------------------

    /** A load that, by the last load times, cannot land within the budget is not waited for. */
    static void hopelessWait() throws Exception {
        long[] loadMillis = {600};
        PrepareCache.Loader<String> slow = () -> { Thread.sleep(loadMillis[0]); return "v" + loadMillis[0]; };
        PrepareCache<String> cache = new PrepareCache<>("H", 60_000, LOADERS, System::nanoTime);
        check(cache.get("a", slow, 5_000, true).source == PrepareCache.Source.LOADED, "cold load is waited for");
        check(cache.get("b", slow, 5_000, true).source == PrepareCache.Source.LOADED, "a load within budget is waited for");

        // Both known loads took ~600 ms; a 300 ms budget cannot be met, so the last value comes at once.
        long start = System.nanoTime();
        PrepareCache.Result<String> quick = cache.get("c", slow, 300, true);
        long waited = millisSince(start);
        check(quick.source == PrepareCache.Source.STALE && "v600".equals(quick.value), "hopeless wait falls back to the last value");
        check(waited < 150, "and does not sit out the budget: " + waited + " ms");
        waitFor(() -> { try { return cache.get("c", slow, 0, false).source == PrepareCache.Source.FRESH; } catch (Exception e) { return false; } }, "the load still lands for the next turn");

        // One fast load among slow ones: the shorter estimate keeps waiting worthwhile.
        loadMillis[0] = 20;
        check(cache.get("d", slow, 300, true).source == PrepareCache.Source.STALE, "the first fast load is not expected yet");
        waitFor(() -> { try { return cache.get("d", slow, 0, false).source == PrepareCache.Source.FRESH; } catch (Exception e) { return false; } }, "fast load landed");
        loadMillis[0] = 200;
        check(cache.get("e", slow, 300, true).source == PrepareCache.Source.LOADED, "a 20 ms load among 600 ms ones: still waited for");

        // An invalidated value is never served without waiting for the reload.
        loadMillis[0] = 600;
        cache.get("f", slow, 5_000, true);
        cache.get("g", slow, 5_000, true);
        cache.invalidate();
        start = System.nanoTime();
        PrepareCache.Result<String> after = cache.get("g", slow, 300, true);
        check(after.source == PrepareCache.Source.STALE && millisSince(start) >= 250, "after a write the turn waits its budget: " + millisSince(start) + " ms");
    }


    static void cache() throws Exception {
        long[] now = {0};
        AtomicInteger calls = new AtomicInteger();
        PrepareCache<String> cache = new PrepareCache<>("T", 1_000, LOADERS, () -> now[0]);
        PrepareCache.Loader<String> loader = () -> "v" + calls.incrementAndGet();
        PrepareCache.Result<String> first = cache.get("k", loader, 1_000, true);
        check("v1".equals(first.value) && first.source == PrepareCache.Source.LOADED, "first read loads");
        for (int i = 0; i < 10; i++) check("v1".equals(cache.get("k", loader, 1_000, true).value), "fresh hit");
        check(calls.get() == 1 && cache.loads() == 1, "fresh hits start no load");
        check(cache.get("k", loader, 1_000, true).source == PrepareCache.Source.FRESH, "fresh hit is labelled");

        // Another key is never fresh for this one.
        check("v2".equals(cache.get("other", loader, 1_000, true).value), "a different key loads");

        // Expired, waitWhenStale=false: the old value at once, the refresh lands for the next read.
        now[0] += TimeUnit.MILLISECONDS.toNanos(2_000);
        PrepareCache.Result<String> stale = cache.get("other", loader, 1_000, false);
        check("v2".equals(stale.value) && stale.source == PrepareCache.Source.STALE, "expired value served without waiting");
        waitFor(() -> calls.get() == 3, "background refresh after an expired read");
        waitFor(() -> { try { return "v3".equals(cache.get("other", loader, 0, false).value); } catch (Exception e) { return false; } }, "refreshed value serves the next read");

        // Invalidation: the next read waits for a new load even with waitWhenStale=false.
        cache.invalidate();
        PrepareCache.Result<String> after = cache.get("other", loader, 1_000, false);
        check("v4".equals(after.value) && after.source == PrepareCache.Source.LOADED, "an invalidated value is not served while the reload is in budget");

        // Single flight: concurrent readers of one key share one load.
        CountDownLatch gate = new CountDownLatch(1);
        AtomicInteger slowCalls = new AtomicInteger();
        PrepareCache<String> shared = new PrepareCache<>("S", 60_000, LOADERS, System::nanoTime);
        PrepareCache.Loader<String> slow = () -> { slowCalls.incrementAndGet(); gate.await(); return "shared"; };
        List<Thread> readers = new ArrayList<>();
        List<String> seen = Collections.synchronizedList(new ArrayList<>());
        for (int i = 0; i < 6; i++) {
            Thread t = new Thread(() -> { try { seen.add(shared.get("k", slow, 5_000, true).value); } catch (Exception e) { seen.add("error"); } });
            t.start(); readers.add(t);
        }
        Thread.sleep(100);
        gate.countDown();
        for (Thread t : readers) t.join(5_000);
        check(slowCalls.get() == 1 && seen.size() == 6 && seen.stream().allMatch("shared"::equals), "concurrent readers share one load: " + slowCalls.get() + " " + seen);

        // Budget: a slow reload falls back to the last value; with none the read times out.
        CountDownLatch hold = new CountDownLatch(1);
        PrepareCache<String> budget = new PrepareCache<>("B", 0, LOADERS, System::nanoTime);
        long start = System.nanoTime();
        try { budget.get("k", () -> { hold.await(); return "late"; }, 100, true); throw new AssertionError("expected a budget timeout"); }
        catch (TimeoutException expected) { check(expected.getMessage().contains("B_BUDGET_EXCEEDED"), "cold timeout names its cache"); }
        check(millisSince(start) < 1_000, "cold read waits only its budget");
        hold.countDown();
        waitFor(budget::hasValue, "the late load still fills the cache");
        CountDownLatch hold2 = new CountDownLatch(1);
        start = System.nanoTime();
        PrepareCache.Result<String> fallback = budget.get("k2", () -> { hold2.await(); return "newer"; }, 100, true);
        check("late".equals(fallback.value) && fallback.source == PrepareCache.Source.STALE && millisSince(start) < 1_000, "a slow reload falls back to the last value within the budget");
        hold2.countDown();
        waitFor(() -> { try { return "newer".equals(budget.get("x", () -> { throw new java.io.IOException("down"); }, 500, true).value); } catch (Exception e) { return false; } }, "a failed reload falls back too");

        // A load started before an invalidation never replaces a value loaded after it.
        CountDownLatch oldGate = new CountDownLatch(1);
        PrepareCache<String> order = new PrepareCache<>("O", 60_000, LOADERS, System::nanoTime);
        order.refresh("k", () -> { oldGate.await(); return "old"; });
        order.invalidate();
        check("new".equals(order.get("k", () -> "new", 1_000, true).value), "post-invalidation load");
        oldGate.countDown();
        Thread.sleep(50);
        check("new".equals(order.get("k", () -> "unused", 1_000, true).value), "an older load does not overwrite a newer value");
    }

    // ---- MemoryContext ------------------------------------------------------------------------

    static final class FakeMemory implements MemoryContext.Provider {
        final AtomicInteger board = new AtomicInteger(), profile = new AtomicInteger(), concurrent = new AtomicInteger(), peak = new AtomicInteger();
        volatile long delayMillis = 300;
        volatile String boardText = "board-1";
        volatile boolean refuse;
        volatile String lastProfileText = "";
        @Override public JSONObject call(String method, JSONObject params) throws Exception {
            int now = concurrent.incrementAndGet();
            peak.accumulateAndGet(now, Math::max);
            try {
                Thread.sleep(delayMillis);
                if (refuse) throw new java.io.IOException("Agent memory queries are off");
                if (method.equals("board")) { board.incrementAndGet(); return new JSONObject().put("updated", 1).put("text", boardText).put("revokedAt", 0); }
                if (method.equals("profile")) { profile.incrementAndGet(); lastProfileText = params.optString("text"); return new JSONObject().put("updated", 1).put("text", "card for " + params.optString("text")); }
                throw new AssertionError("unexpected memory method " + method);
            } finally { concurrent.decrementAndGet(); }
        }
    }

    static void memory() throws Exception {
        FakeMemory fake = new FakeMemory();
        MemoryContext memory = new MemoryContext(fake, LOADERS, System::nanoTime);

        // Cold: both reads run side by side, not one after the other.
        long start = System.nanoTime();
        MemoryContext.Snapshot first = memory.read("hello");
        long cold = millisSince(start);
        check(first.board != null && "board-1".equals(first.board.optString("text")) && first.profile != null, "cold read returns board and card");
        check(fake.peak.get() == 2, "board and card are read in parallel");
        check(cold < 550, "two 300 ms reads take ~300 ms, not 600: " + cold + " ms");
        check(MemoryContext.key("x".repeat(900)).length() == MemoryContext.PROMPT_CHARS, "card query is bounded like before");

        // Warm: the board is reused within its TTL; the card is read for the new message.
        MemoryContext.Snapshot second = memory.read("second message");
        check(fake.board.get() == 1 && fake.profile.get() == 2, "board reused, card re-read per message: board=" + fake.board.get() + " profile=" + fake.profile.get());
        check("fresh".equals(second.boardSource) && "loaded".equals(second.profileSource), "sources are reported: " + second.boardSource + "/" + second.profileSource);
        check("card for second message".equals(second.profile.optString("text")), "card follows the message");

        // Prefetch at dispatch: the read in preparation finds the card already loaded.
        memory.prefetch("prefetched");
        Thread.sleep(400);
        start = System.nanoTime();
        MemoryContext.Snapshot prefetched = memory.read("prefetched");
        check(millisSince(start) < 100 && "card for prefetched".equals(prefetched.profile.optString("text")), "prefetched card costs the turn nothing: " + millisSince(start) + " ms");

        // A slow service: the turn waits the warm budget, then uses the last answers; the reads still land.
        fake.delayMillis = 2_000;
        int profilesBefore = fake.profile.get();
        start = System.nanoTime();
        MemoryContext.Snapshot late = memory.read("slow message");
        long waited = millisSince(start);
        check(waited < MemoryContext.WARM_BUDGET_MS + 400, "warm budget bounds the wait: " + waited + " ms");
        check(late.profile != null && "card for prefetched".equals(late.profile.optString("text")) && "stale".equals(late.profileSource), "late card falls back to the last one");
        waitFor(() -> fake.profile.get() == profilesBefore + 1, "the late card read completes in the background");
        fake.delayMillis = 50;
        check("card for slow message".equals(memory.read("slow message").profile.optString("text")), "the next turn gets the answer that landed late");

        // A memory write through the broker makes the board stale at once.
        fake.boardText = "board-2";
        MemoryContext.Snapshot cached = memory.read("after organize");
        check("board-1".equals(cached.board.optString("text")), "board still within its TTL before the write");
        check(MemoryContext.invalidates("genResult") && MemoryContext.invalidates("deleteBoardItem"), "organization results and deletions invalidate");
        check(!MemoryContext.invalidates("chat") && !MemoryContext.invalidates("search") && !MemoryContext.invalidates("task"), "chat records and reads do not invalidate");
        memory.invalidate();
        check("board-2".equals(memory.read("after organize").board.optString("text")), "the next turn reads the board written just now");
        int boards = fake.board.get();
        memory.read("again");
        check(fake.board.get() == boards, "after the reload the board is cached again");

        // Shared hook: MemoryBridge.provider reports writes through MemoryContext.written.
        FakeMemory hooked = new FakeMemory();
        hooked.delayMillis = 10;
        MemoryContext.Snapshot before = MemoryContextTestHook.install(hooked).read("p");
        hooked.boardText = "board-hooked";
        MemoryContext.written("chat");
        check(before.board.optString("text").equals(MemoryContext.shared().read("p").board.optString("text")), "a chat record keeps the board cached");
        MemoryContext.written("genResult");
        check("board-hooked".equals(MemoryContext.shared().read("p").board.optString("text")), "an organize result invalidates the shared cache");

        // Refused (Agent memory queries off): no board, no card, and later turns wait only the warm budget.
        FakeMemory refusing = new FakeMemory();
        refusing.refuse = true;
        refusing.delayMillis = 10;
        MemoryContext off = new MemoryContext(refusing, LOADERS, System::nanoTime);
        MemoryContext.Snapshot none = off.read("x");
        check(none.board != null && none.board.optLong("updated") == 0 && none.profile.optLong("updated") == 0, "a refusal carries no board or card");
        check(off.board.hasValue() && off.profile.hasValue(), "a refusal is remembered so the next turn is warm");
    }

    // ---- ConversationLanes --------------------------------------------------------------------

    /** No cap (what the broker uses): many conversations, background or not, all run at once. */
    static void unlimitedLanes() throws Exception {
        ConversationLanes lanes = new ConversationLanes("test-unlimited-lane", ConversationLanes.UNLIMITED, 0, null);
        CountDownLatch hold = new CountDownLatch(1);
        int many = 12;
        CountDownLatch started = new CountDownLatch(many);
        Runnable blocked = () -> { started.countDown(); try { hold.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } };
        for (int i = 0; i < many; i++)
            check(lanes.submit("L" + i, "t" + i, i % 2 == 0, blocked), "conversation " + i + " starts without waiting for a slot");
        check(started.await(5, TimeUnit.SECONDS) && lanes.active() == many, "all twelve conversations run at once");
        check(!lanes.submit("L0", "t0-next", false, () -> {}), "one conversation still runs strictly one turn at a time");
        hold.countDown();
        waitFor(() -> lanes.active() == 0, "all unlimited lanes drain");
        check(lanes.shutdown(2000), "the unlimited pool shuts down");
        boolean refused = false;
        try { new ConversationLanes("bad", -1, 0, null); } catch (IllegalArgumentException expected) { refused = true; }
        check(refused, "a negative worker count is refused");
    }

    static void lanes() throws Exception {
        unlimitedLanes();
        AtomicInteger idle = new AtomicInteger();
        ConversationLanes lanes = new ConversationLanes("test-lane", 3, 2, idle::incrementAndGet);

        // A long turn in conversation A does not hold conversation B.
        CountDownLatch releaseA = new CountDownLatch(1);
        CountDownLatch bDone = new CountDownLatch(1);
        check(lanes.submit("A", "a1", true, () -> { try { releaseA.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }), "A starts");
        long start = System.nanoTime();
        check(lanes.submit("B", "b1", false, bDone::countDown), "B starts while A runs");
        check(bDone.await(2, TimeUnit.SECONDS) && millisSince(start) < 1_000, "B finishes while A is still running");

        // Same conversation: strictly one at a time.
        check(lanes.busy("A") && lanes.running("a1"), "A is busy");
        check(!lanes.submit("A", "a2", false, () -> {}), "A's next turn waits for its first");
        check(!lanes.submit("A", "a1", false, () -> {}), "a running task is never started twice");
        releaseA.countDown();
        waitFor(() -> !lanes.busy("A"), "A frees its lane");
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        check(lanes.submit("A", "a2", false, () -> order.add("a2")), "A's next turn starts after the first ended");
        waitFor(() -> !lanes.busy("A"), "a2 ends");

        // Background share: at most two proactive wakes; the third worker stays free for the user.
        CountDownLatch hold = new CountDownLatch(1);
        Runnable blocked = () -> { try { hold.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } };
        check(lanes.submit("W1", "w1", true, blocked) && lanes.submit("W2", "w2", true, blocked), "two background wakes run");
        check(!lanes.submit("W3", "w3", true, blocked), "a third background wake waits");
        check(lanes.submit("USER", "u1", false, blocked), "the user's conversation still gets a worker");
        check(!lanes.submit("OTHER", "o1", false, blocked), "never more turns than workers");
        check(lanes.active() == 3, "three workers busy");
        hold.countDown();
        waitFor(() -> lanes.active() == 0, "all lanes drain");
        check(idle.get() >= 6, "every finished turn wakes the scan loop");

        // A scan pass keeps a conversation's order: once one task of a lane waits, its later ones wait too.
        CountDownLatch holdC = new CountDownLatch(1);
        check(lanes.submit("C", "c1", false, () -> { try { holdC.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }), "C runs");
        ConversationLanes.Scan scan = lanes.scan();
        check(!scan.offer("C", "c1", false, () -> {}), "the running task is skipped");
        check(!scan.offer("C", "c2", false, () -> order.add("c2-early")), "C's queued turn waits behind the running one");
        AtomicLong dStarted = new AtomicLong();
        check(scan.offer("D", "d1", false, () -> dStarted.set(1)), "another conversation starts in the same pass");
        holdC.countDown();
        waitFor(() -> !lanes.busy("C"), "C ends");
        check(!scan.offer("C", "c3", false, () -> order.add("c3-early")), "within one pass a held conversation stays held");
        check(lanes.scan().offer("C", "c2", false, () -> order.add("c2")), "the next pass starts C's next turn");
        waitFor(() -> order.contains("c2"), "c2 ran");
        check(!order.contains("c2-early") && !order.contains("c3-early"), "no turn of C overtook another");
        waitFor(() -> dStarted.get() == 1, "D ran");

        // A failing turn still frees its lane.
        check(lanes.submit("E", "e1", false, () -> { throw new IllegalStateException("boom"); }), "E starts");
        waitFor(() -> !lanes.busy("E"), "a failed turn frees its lane");

        // The scan loop's wake signal: an early post ends the idle wait, otherwise it times out.
        ConversationLanes.Signal signal = new ConversationLanes.Signal();
        start = System.nanoTime();
        check(!signal.await(60) && millisSince(start) >= 50, "idle wait times out without a post");
        new Thread(() -> { try { Thread.sleep(20); } catch (InterruptedException ignored) { } signal.post(); }).start();
        start = System.nanoTime();
        check(signal.await(2_000) && millisSince(start) < 1_000, "a post wakes the scan early");
        signal.post();
        check(signal.await(0), "a post before the wait is not lost");
        check(lanes.shutdown(2_000), "lanes shut down");
    }

    // ---- TurnTimings --------------------------------------------------------------------------

    static void timings() {
        long[] now = {0};
        TurnTimings timings = new TurnTimings(() -> now[0]);
        now[0] = 120_000_000L; timings.sessionReady();
        timings.prepared(35);
        now[0] = 180_000_000L; timings.promptWritten();
        now[0] = 1_500_000_000L; timings.firstChunk();
        now[0] = 1_600_000_000L; timings.firstChunk(); // only the first counts
        now[0] = 4_000_000_000L;
        String line = timings.line("6f1c2d3e-aaaa-bbbb-cccc-1234567890ab", "turn-1234567890", "completed", "");
        check(line.equals("agy ttft thread=6f1c2d3e turn=turn-123 prepareMs=35 sessionMs=120 promptWriteMs=180 firstChunkMs=1500 totalMs=4000 status=completed"), line);
        TurnTimings early = new TurnTimings(() -> 0L);
        String failed = early.line(null, "t\nprompt text", "failed", "AGY_CONTEXT_UNAVAILABLE");
        check(failed.contains("prepareMs=-1 sessionMs=-1 promptWriteMs=-1 firstChunkMs=-1") && failed.endsWith("error=AGY_CONTEXT_UNAVAILABLE"), failed);
        check(failed.contains("thread=- turn=tprompt") && !failed.contains("\n"), "ids are shortened and sanitized: " + failed);
        TurnTimings.emit(line); // host JVM: stderr only, the logcat path is skipped without failing
        TurnTimings.emit(line);
        check(TurnTimings.TAG.equals("TakuTtft"), "logcat tag is stable for adb logcat -s");
    }
}

/** Test seam: installs a provider behind {@link MemoryContext#shared()} the way MemoryBridge would. */
final class MemoryContextTestHook {
    static MemoryContext install(MemoryContext.Provider provider) throws Exception {
        java.lang.reflect.Field field = MemoryContext.class.getDeclaredField("shared");
        field.setAccessible(true);
        MemoryContext context = new MemoryContext(provider, HaiproTurnLatencyTest.LOADERS, System::nanoTime);
        field.set(null, context);
        return context;
    }
}

/** MemoryContext's production provider; never reached here (the hook installs a fake first). */
final class MemoryBridge {
    static JSONObject provider(String method, JSONObject params) throws Exception { throw new AssertionError("no memory service in host tests"); }
}
