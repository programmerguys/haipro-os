package org.agentos.assistant;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** TAKU's conversation reaches the ambient hub on start and on every load, not only when it changes. */
public final class MainThreadReportTest {
    private static final String MAIN = "00000000-0000-4000-8000-0000000000a1";
    private static final String OTHER = "00000000-0000-4000-8000-0000000000a2";
    private static int assertions;
    private static void check(boolean value, String reason) { assertions++; if (!value) throw new AssertionError(reason); }

    public static void main(String[] args) throws Exception {
        List<String> sent = new ArrayList<>();
        AtomicBoolean brokerUp = new AtomicBoolean(true);
        AtomicLong now = new AtomicLong(1_000_000L);
        MainThread.listThreadIds = () -> Set.of(MAIN, OTHER);
        MainThread.runAsync = Runnable::run;
        MainThread.clock = now::get;
        MainThread.sendToAmbient = thread -> {
            if (!brokerUp.get()) throw new java.io.UncheckedIOException(new java.io.IOException("broker down"));
            sent.add(thread);
            return true;
        };
        List<Long> pauses = new ArrayList<>();
        MainThread.pause = pauses::add;
        MainThread.resetReports();
        MemoryPreferences prefs = new MemoryPreferences();

        MainThread.announce(prefs);
        check(sent.isEmpty() && MainThread.read(prefs).isNull("threadId"), "Never recorded: nothing to report");
        prefs.edit().putString(MainThread.KEY, "").commit();
        MainThread.announce(prefs);
        check(sent.isEmpty(), "TAKU without a thread yet: start reports nothing (writes do)");

        // Start reports the record even when the thread list is unreadable (an image whose runtime
        // directory the Assistant cannot write), and retries while the broker is still coming up.
        prefs.edit().putString(MainThread.KEY, MAIN).commit();
        MainThread.listThreadIds = () -> { throw new IllegalStateException("task service unavailable"); };
        java.util.concurrent.atomic.AtomicInteger refusals = new java.util.concurrent.atomic.AtomicInteger(2);
        java.util.function.Predicate<String> deliver = MainThread.sendToAmbient;
        MainThread.sendToAmbient = thread -> {
            if (refusals.getAndDecrement() > 0) throw new java.io.UncheckedIOException(new java.io.IOException("broker starting"));
            return deliver.test(thread);
        };
        MainThread.announce(prefs);
        check(sent.equals(List.of(MAIN)) && pauses.equals(List.of(MainThread.ANNOUNCE_RETRY_MS, MainThread.ANNOUNCE_RETRY_MS)),
                "Start reports the recorded main conversation after the broker comes up, without the thread list");
        MainThread.sendToAmbient = deliver;
        brokerUp.set(false);
        pauses.clear();
        MainThread.announce(prefs);
        check(sent.size() == 1 && pauses.size() == MainThread.ANNOUNCE_ATTEMPTS - 1, "A broker that never comes up: bounded retries");
        brokerUp.set(true);
        MainThread.listThreadIds = () -> Set.of(MAIN, OTHER);
        MainThread.resetReports();
        MainThread.announce(prefs);
        check(sent.size() == 2, "Start report");
        sent.remove(1);
        // Loads repeat quietly, then refresh after a while.
        MainThread.read(prefs);
        MainThread.read(prefs);
        check(sent.size() == 1, "Repeated loads are deduplicated");
        now.addAndGet(MainThread.REPORT_REFRESH_MS);
        check(MainThread.read(prefs).getString("threadId").equals(MAIN) && sent.size() == 2, "Refreshed after the interval");

        // A broker that is down is retried on the next load instead of being marked done.
        MainThread.resetReports();
        brokerUp.set(false);
        MainThread.read(prefs);
        brokerUp.set(true);
        MainThread.read(prefs);
        check(sent.size() == 3 && sent.get(2).equals(MAIN), "Failed report retried on the next load");

        // A change is always reported at once, including "" (TAKU started afresh).
        MainThread.write(prefs, OTHER);
        MainThread.write(prefs, "");
        check(sent.subList(3, 5).equals(List.of(OTHER, "")), "Writes report immediately");

        // A recorded conversation that left the list is not reported.
        prefs.edit().putString(MainThread.KEY, "00000000-0000-4000-8000-0000000000ff").commit();
        int before = sent.size();
        check(MainThread.read(prefs).isNull("threadId") && sent.size() == before, "Gone conversation is not reported");

        // A read whose thread list fails throws (the chat treats it as unreadable) and reports nothing.
        MainThread.listThreadIds = () -> { throw new IllegalStateException("task service down"); };
        try { MainThread.read(prefs); check(false, "read must fail without a thread list"); } catch (IllegalStateException expected) { }
        check(sent.size() == before, "Unreadable list: no report from a read");
        System.out.println("MainThreadReportTest passed (" + assertions + " assertions)");
    }
}
