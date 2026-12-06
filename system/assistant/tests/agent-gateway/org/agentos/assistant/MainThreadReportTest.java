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
        MainThread.resetReports();
        MemoryPreferences prefs = new MemoryPreferences();

        MainThread.announce(prefs);
        check(sent.isEmpty() && MainThread.read(prefs).isNull("threadId"), "Never recorded: nothing to report");
        prefs.edit().putString(MainThread.KEY, "").commit();
        MainThread.announce(prefs);
        check(sent.isEmpty(), "TAKU without a thread yet: start reports nothing (writes do)");

        // A device that already has TAKU's conversation: the Assistant's start tells the hub.
        prefs.edit().putString(MainThread.KEY, MAIN).commit();
        MainThread.announce(prefs);
        check(sent.equals(List.of(MAIN)), "Start reports the recorded main conversation");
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

        // The thread list failing (broker not up at boot) never escapes announce.
        MainThread.listThreadIds = () -> { throw new IllegalStateException("task service down"); };
        MainThread.announce(prefs);
        check(sent.size() == before, "Announce swallows an unavailable task service");
        System.out.println("MainThreadReportTest passed (" + assertions + " assertions)");
    }
}
