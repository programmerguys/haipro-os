// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;

/** FM-0 host test, see test-fusion-core-host.sh. */
public final class FusionCoreTest {
    private static int checks;

    static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        checks++;
        System.out.println("  ok   " + message);
    }

    interface Body { void run() throws Exception; }

    static void rejects(Class<? extends Throwable> type, String code, Body body) {
        try {
            body.run();
        } catch (Throwable t) {
            check(type.isInstance(t) && code.equals(t.getMessage()), "refused with " + code + " (got " + t + ")");
            return;
        }
        throw new AssertionError("expected " + code);
    }

    static File tempDir() throws Exception {
        File dir = Files.createTempDirectory("fusion-core").toFile();
        dir.deleteOnExit();
        return dir;
    }

    // ---- stand-in groups ------------------------------------------------------------------------------------------

    /** Serves task/notch/ledger (one instance for three segments); registers a section and a hook. */
    static final class TaskGroup implements FusionActions.Group {
        static final AtomicInteger created = new AtomicInteger(), started = new AtomicInteger();
        TaskGroup(File dir) { created.incrementAndGet(); }
        @Override public void start(FusionFeed feed) {
            started.incrementAndGet();
            feed.register("tasks", () -> new JSONArray());
            FusionActions.hook("task.count", spec -> new JSONObject().put("count", 0));
        }
        @Override public JSONObject control(String action, JSONObject spec, String caller) throws Exception {
            return new JSONObject().put("served", action).put("by", "task");
        }
    }

    /** Serves field/tools with a no-argument constructor; calls the task group's hook by name. */
    static final class FieldGroup implements FusionActions.Group {
        FieldGroup() {}
        @Override public JSONObject control(String action, JSONObject spec, String caller) throws Exception {
            JSONObject other = FusionActions.callHook("task.count", null);
            return new JSONObject().put("served", action).put("hook", other == null ? JSONObject.NULL : other);
        }
    }

    static final class ThrowingConstructor implements FusionActions.Group {
        ThrowingConstructor(File dir) { throw new IllegalStateException("boom"); }
        @Override public JSONObject control(String a, JSONObject s, String c) { return new JSONObject(); }
    }

    static final class ThrowingStart implements FusionActions.Group {
        ThrowingStart() {}
        @Override public void start(FusionFeed feed) throws Exception { throw new IllegalStateException("no start"); }
        @Override public JSONObject control(String a, JSONObject s, String c) { return new JSONObject(); }
    }

    static final class NotAGroup { NotAGroup() {} }

    static final class Recorder implements FusionFeed.Sink {
        final List<String> delivered = Collections.synchronizedList(new ArrayList<>());
        final List<Long> at = Collections.synchronizedList(new ArrayList<>());
        @Override public boolean deliver(byte[] utf8) {
            delivered.add(new String(utf8, StandardCharsets.UTF_8));
            at.add(System.nanoTime());
            return true;
        }
        long lastSeq() throws Exception {
            synchronized (delivered) { return delivered.isEmpty() ? -1 : new JSONObject(delivered.get(delivered.size() - 1)).getLong("seq"); }
        }
    }

    /** The first snapshot can predate a registration; this waits for the one that carries [key]. */
    static JSONObject awaitWith(FusionFeed feed, String key) throws Exception {
        JSONObject now = feed.await(0, 2000);
        for (int i = 0; i < 20 && !now.has(key); i++) now = feed.await(now.getLong("seq"), 2000);
        check(now.has(key), "snapshot carries " + key);
        return now;
    }

    public static void main(String[] args) throws Exception {
        try {
            familyCases();
            groupCases();
            statusArguments();
            feedSeqAndCoalescing();
            feedSidekeyIsImmediate();
            feedFailingSectionKeepsItsValue();
            feedReentrantTouchDoesNotDeadlock();
            feedLongPoll();
            deliveryWaitsForTheDirectory();
            notifierListener();
            resetLeavesNothing();
        } finally {
            FusionActions.resetForTest();
            LiveOsFamilies.resetForTest();
        }
        System.out.println("FusionCoreTest: " + checks + " checks passed");
    }

    static void familyCases() throws Exception {
        LiveOsFamilies.resetForTest();
        FusionActions.resetForTest();
        check(LiveOsFamilies.FAMILIES.get("fusion/").equals("FusionActions"), "fusion/ is the sixth family");
        long fusion = LiveOsFamilies.ACTIONS.stream().filter(a -> a.startsWith("fusion/")).count();
        check(fusion == 35, "35 fusion actions registered once: " + fusion);
        for (String action : LiveOsFamilies.ACTIONS) if (action.startsWith("fusion/")) {
            check(action.equals("fusion/status") || FusionActions.GROUPS.containsKey(action.split("/")[1]), "every fusion action has a group: " + action);
        }
        // Unknown action.
        rejects(IllegalArgumentException.class, "HAIPRO_ACTION_INVALID", () -> LiveOsFamilies.dispatch("fusion/nope", new JSONObject(), null));
        // Class missing from the jar.
        LiveOsFamilies.resolver = name -> { if (name.equals("FusionActions")) throw new ClassNotFoundException(name); return Class.forName("org.agentos.lab." + name); };
        LiveOsFamilies.install(tempDir());
        rejects(IllegalStateException.class, LiveOsFamilies.UNAVAILABLE, () -> LiveOsFamilies.dispatch("fusion/status", new JSONObject(), null));
        // Class present (the real FusionActions; with no group in the classpath).
        LiveOsFamilies.resetForTest();
        LiveOsFamilies.install(tempDir());
        JSONObject status = LiveOsFamilies.dispatch("fusion/status", new JSONObject(), null);
        check(LiveOsFamilies.installed().contains("fusion/"), "fusion/ loads through the seam");
        List<String> keys = new ArrayList<>();
        status.keys().forEachRemaining(keys::add);
        Collections.sort(keys);
        check(keys.equals(List.of("at", "boot", "schema", "seq")), "no group: the snapshot is only its header " + keys);
        check(status.getString("schema").equals(FusionFeed.SCHEMA), "schema haipro.fusion-feed/1");
        for (String action : LiveOsFamilies.ACTIONS) if (action.startsWith("fusion/") && !action.equals("fusion/status"))
            rejects(IllegalStateException.class, FusionActions.GROUP_UNAVAILABLE, () -> LiveOsFamilies.dispatch(action, new JSONObject(), null));
        FusionActions.resetForTest();
        LiveOsFamilies.resetForTest();
    }

    static void groupCases() throws Exception {
        FusionActions.resetForTest();
        TaskGroup.created.set(0);
        TaskGroup.started.set(0);
        FusionActions.resolver = name -> switch (name) {
            case "FusionTaskActions" -> TaskGroup.class;
            case "FusionFieldActions" -> FieldGroup.class;
            case "FusionSavedActions" -> ThrowingConstructor.class;
            case "FusionPageActions" -> ThrowingStart.class;
            case "FusionWheelActions" -> NotAGroup.class;
            default -> throw new ClassNotFoundException(name);
        };
        Recorder sink = new Recorder();
        FusionActions actions = new FusionActions(tempDir(), new FusionFeed(sink));
        check(TaskGroup.created.get() == 1 && TaskGroup.started.get() == 1, "one instance and one start for three segments");
        check(actions.loadedGroups().equals(java.util.Set.of("task", "notch", "ledger", "field", "tools")), "loaded: " + actions.loadedGroups());
        check(actions.control("fusion/notch/shown", new JSONObject(), null).getString("by").equals("task"), "notch/* reaches the task group");
        check(actions.control("fusion/field/get", new JSONObject(), null).getJSONObject("hook").getInt("count") == 0, "groups call each other by hook name");
        for (String absent : new String[]{"fusion/saved/add", "fusion/entry/oneshot", "fusion/rules/get", "fusion/apps/list", "fusion/wheel/recommend",
                "fusion/fleet/status", "fusion/sidekey/state"})
            rejects(IllegalStateException.class, FusionActions.GROUP_UNAVAILABLE, () -> actions.control(absent, new JSONObject(), null));
        rejects(IllegalArgumentException.class, "HAIPRO_ACTION_INVALID", () -> actions.control("policy/list", new JSONObject(), null));
        check(FusionActions.callHook("nobody", null) == null, "an unregistered hook answers null");
        // The first snapshot may predate the group's start; the registration publishes the next one.
        JSONObject status = actions.feed().await(0, 2000);
        for (int i = 0; i < 5 && !status.has("tasks"); i++) status = actions.feed().await(status.getLong("seq"), 2000);
        check(status.has("tasks") && status.getJSONArray("tasks").length() == 0, "a group's section appears in the snapshot");
        actions.feed().close();
        FusionActions.resetForTest();
    }

    static void statusArguments() throws Exception {
        FusionActions.resetForTest();
        FusionActions.resolver = name -> { throw new ClassNotFoundException(name); };
        FusionActions actions = new FusionActions(tempDir(), new FusionFeed(new Recorder()));
        rejects(IllegalArgumentException.class, FusionActions.INVALID, () -> actions.control("fusion/status", new JSONObject().put("waitMs", 25_001), null));
        rejects(IllegalArgumentException.class, FusionActions.INVALID, () -> actions.control("fusion/status", new JSONObject().put("afterSeq", -1), null));
        rejects(IllegalArgumentException.class, FusionActions.INVALID, () -> actions.control("fusion/status", new JSONObject().put("afterSeq", "1"), null));
        rejects(IllegalArgumentException.class, FusionActions.INVALID, () -> actions.control("fusion/status", new JSONObject().put("boot", 7), null));
        long seq = actions.feed().await(0, 2000).getLong("seq");
        long t0 = System.nanoTime();
        JSONObject now = actions.control("fusion/status", new JSONObject().put("afterSeq", 999).put("waitMs", 5000).put("boot", "another-broker"), null);
        check((System.nanoTime() - t0) / 1_000_000 < 1000 && now.getLong("seq") == seq, "another boot answers at once with the current snapshot");
        t0 = System.nanoTime();
        JSONObject waited = actions.control("fusion/status", new JSONObject().put("afterSeq", seq).put("waitMs", 150).put("boot", actions.feed().boot()), null);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        check(ms >= 140 && ms < 3000 && waited.getLong("seq") == seq, "same boot, nothing new: waits waitMs then answers the current one (" + ms + " ms)");
        actions.feed().close();
        FusionActions.resetForTest();
    }

    static void feedSeqAndCoalescing() throws Exception {
        Recorder sink = new Recorder();
        FusionFeed feed = new FusionFeed(sink);
        AtomicInteger reads = new AtomicInteger();
        feed.register("counts", () -> new JSONObject().put("running", reads.incrementAndGet()).put("needs", 0).put("done", 0));
        awaitWith(feed, "counts");
        long before = feed.seq();
        for (int i = 0; i < 200; i++) feed.touch("counts");
        JSONObject after = feed.await(before, 2000);
        Thread.sleep(200);
        long published = feed.seq() - before;
        check(published >= 1 && published <= 3, "200 touches coalesce into " + published + " snapshot(s)");
        check(after.getLong("seq") > before, "seq increases");
        List<String> all;
        synchronized (sink.delivered) { all = new ArrayList<>(sink.delivered); }
        long last = -1;
        for (String json : all) {
            long s = new JSONObject(json).getLong("seq");
            check(s > last, "delivered seq strictly increasing: " + s);
            last = s;
        }
        // Two ordinary publishes are at least 50 ms apart.
        List<Long> at;
        synchronized (sink.at) { at = new ArrayList<>(sink.at); }
        for (int i = 2; i < at.size(); i++)
            check((at.get(i) - at.get(i - 1)) / 1_000_000 >= FusionFeed.COALESCE_MS - 5, "publishes ≥ 50 ms apart");
        feed.close();
        check(feed.closed(), "closed");
    }

    static void feedSidekeyIsImmediate() throws Exception {
        FusionFeed feed = new FusionFeed(new Recorder());
        feed.register("sidekey", () -> new JSONObject().put("down", true).put("downAt", 1).put("upAt", 0).put("edge", 1));
        long seq = awaitWith(feed, "sidekey").getLong("seq");
        Thread.sleep(80);                // past the last publish's window, then an ordinary touch opens a new one
        feed.touch("tasks");
        seq = feed.await(seq, 2000).getLong("seq");
        feed.touch("tasks");             // ordinary: waits out the 50 ms window
        feed.touch("sidekey");           // urgent: publishes now
        long t0 = System.nanoTime();
        feed.await(seq, 2000);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        check(ms < 45, "a sidekey touch publishes without the 50 ms window (" + ms + " ms)");
        feed.close();
    }

    static void feedFailingSectionKeepsItsValue() throws Exception {
        FusionFeed feed = new FusionFeed(new Recorder());
        AtomicInteger calls = new AtomicInteger();
        feed.register("saved", () -> {
            if (calls.incrementAndGet() > 1) throw new IllegalStateException("disk gone");
            return new JSONObject().put("count", 42).put("latestAt", 7);
        });
        feed.register("field", () -> calls.get() > 1 ? "not json" : JSONObject.NULL);
        feed.register("counts", () -> new JSONObject().put("running", calls.get()).put("needs", 0).put("done", 0));
        JSONObject first = awaitWith(feed, "saved");
        check(first.getJSONObject("saved").getInt("count") == 42, "first snapshot has the section");
        feed.touch("counts");
        JSONObject second = feed.await(first.getLong("seq"), 2000);
        check(second.getJSONObject("saved").getInt("count") == 42, "a throwing section keeps its last value");
        check(second.isNull("field"), "a section answering a non-JSON value keeps its last value");
        check(second.getJSONObject("counts").getInt("running") >= 2, "the other sections still publish");
        feed.close();
    }

    static void feedReentrantTouchDoesNotDeadlock() throws Exception {
        FusionFeed[] holder = new FusionFeed[1];
        AtomicInteger reads = new AtomicInteger();
        FusionFeed feed = new FusionFeed(new Recorder());
        holder[0] = feed;
        feed.register("budget", () -> {
            if (reads.incrementAndGet() < 3) holder[0].touch("budget"); // touches itself while being read
            holder[0].register("fleet", () -> JSONObject.NULL);       // and registers another section
            return new JSONObject().put("hourLimit", 2).put("hourUsed", 0).put("dayGrown", 0).put("daySilenced", 0);
        });
        long t0 = System.nanoTime();
        while (reads.get() < 3 && (System.nanoTime() - t0) < TimeUnit.SECONDS.toNanos(5)) Thread.sleep(10);
        check(reads.get() >= 3, "a section that touches the feed while it is read is read again, no deadlock");
        awaitWith(feed, "fleet");
        feed.close();
    }

    static void feedLongPoll() throws Exception {
        FusionFeed feed = new FusionFeed(new Recorder());
        long seq = feed.await(0, 2000).getLong("seq");
        int waiters = 8;
        CountDownLatch woke = new CountDownLatch(waiters);
        List<Long> seen = Collections.synchronizedList(new ArrayList<>());
        for (int i = 0; i < waiters; i++) {
            Thread t = new Thread(() -> {
                try { seen.add(feed.await(seq, 10_000).getLong("seq")); }
                catch (Exception e) { throw new RuntimeException(e); }
                woke.countDown();
            });
            t.setDaemon(true);
            t.start();
        }
        Thread.sleep(100);
        feed.touch("tasks");
        check(woke.await(5, TimeUnit.SECONDS), "every waiter wakes on the next publish (no lost wakeup)");
        check(seen.stream().allMatch(s -> s > seq), "waiters get the newer snapshot");
        long t0 = System.nanoTime();
        JSONObject timedOut = feed.await(feed.seq(), 100);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        check(ms >= 90 && timedOut.getLong("seq") == feed.seq(), "a quiet poll returns the current snapshot after waitMs");
        Thread closer = new Thread(feed::close);
        long c0 = System.nanoTime();
        closer.start();
        feed.await(Long.MAX_VALUE - 1, 20_000);
        check((System.nanoTime() - c0) / 1_000_000 < 5000, "close wakes a waiter");
    }

    static void deliveryWaitsForTheDirectory() throws Exception {
        File parent = tempDir();
        File dir = new File(parent, "fusion");
        FusionFeed feed = new FusionFeed(FusionFeed.fileSink(dir.getPath()));
        long t0 = System.nanoTime();
        while (!feed.undelivered() && (System.nanoTime() - t0) < TimeUnit.SECONDS.toNanos(3)) Thread.sleep(10);
        check(feed.undelivered() && !new File(dir, "feed.json").exists(), "no directory yet: the snapshot is held");
        feed.touch("tasks");
        feed.await(1, 2000);
        check(dir.mkdir(), "the app creates files/fusion");
        File file = new File(dir, "feed.json");
        t0 = System.nanoTime();
        while (!file.isFile() && (System.nanoTime() - t0) < TimeUnit.SECONDS.toNanos(FusionFeed.RETRY_MS / 1000 * 3)) Thread.sleep(20);
        check(file.isFile(), "delivered once the directory exists");
        JSONObject delivered = new JSONObject(Files.readString(file.toPath()));
        check(delivered.getLong("seq") == feed.seq() && delivered.getString("boot").equals(feed.boot()), "the latest snapshot was delivered");
        String[] names = dir.list();
        check(names != null && names.length == 1, "no temporary file left behind: " + java.util.Arrays.toString(names));
        feed.touch("tasks");
        long seq = feed.seq();
        feed.await(seq, 2000);
        t0 = System.nanoTime();
        while (new JSONObject(Files.readString(file.toPath())).getLong("seq") <= seq && (System.nanoTime() - t0) < TimeUnit.SECONDS.toNanos(3)) Thread.sleep(10);
        check(new JSONObject(Files.readString(file.toPath())).getLong("seq") > seq, "later snapshots replace the file");
        feed.close();
    }

    static void notifierListener() throws Exception {
        List<String[]> sent = Collections.synchronizedList(new ArrayList<>());
        BroadcastNotifier notifier = new BroadcastNotifier(sent::add);
        List<String> heard = new ArrayList<>();
        notifier.addTaskListener(id -> { throw new IllegalStateException("listener bug"); });
        notifier.addTaskListener(heard::add);
        notifier.notifyTask("17");
        check(heard.equals(List.of("17")), "listeners hear the task id, after a failing one");
        check(notifier.backlog() == 1, "the broadcast is still posted when a listener throws");
        rejects(IllegalArgumentException.class, "listener", () -> notifier.addTaskListener(null));
    }

    static void resetLeavesNothing() throws Exception {
        FusionActions.resolver = name -> { throw new ClassNotFoundException(name); };
        FusionActions actions = new FusionActions(tempDir(), new FusionFeed(new Recorder()));
        FusionActions.hook("x", spec -> new JSONObject());
        check(FusionActions.runningFeed() == actions.feed(), "the running instance's feed");
        FusionActions.resetForTest();
        check(actions.feed().closed(), "reset closes the running feed");
        check(FusionActions.runningFeed() == null && FusionActions.callHook("x", null) == null, "reset forgets the instance and hooks");
        long alive = Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().equals("fusion-feed") && t.isAlive()).count();
        check(alive <= 1, "no stray publisher threads (" + alive + "; the family case's default feed may linger as a daemon)");
    }
}
