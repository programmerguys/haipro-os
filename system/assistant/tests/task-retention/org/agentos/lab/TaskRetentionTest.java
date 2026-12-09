package org.agentos.lab;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.json.JSONObject;

/**
 * runtime/tasks with thousands of finished directories beside live ones: the retention policy removes only
 * what it should (never a live, protected, unreadable or held task, never anything outside the queue through a
 * link), the queue index lists exactly the live tasks in order, and a scan pass no longer allocates in
 * proportion to history.
 */
public final class TaskRetentionTest {
    static final long NOW = 1_800_000_000_000L;
    static final long DAY = 24 * 60 * 60_000L;
    static int checks;

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("task-retention");
        try {
            policy(root.resolve("policy"));
            index(root.resolve("index"));
            allocation(root.resolve("allocation"));
            trash(root.resolve("trash"));
            System.out.println("TaskRetentionTest: " + checks + " checks passed");
        } finally {
            TaskRetention.deleteTree(root);
        }
    }

    // ---- fixtures -------------------------------------------------------------------------------

    static long id = 1_700_000_000_000L;

    static Path task(Path tasks, JSONObject request, boolean ready, String done, long doneAt) throws Exception {
        String name = Long.toString(id++);
        Path dir = Files.createDirectories(tasks.resolve(name));
        request.put("id", name);
        Files.writeString(dir.resolve("request.json"), request.toString());
        Files.writeString(dir.resolve("state.json"), new JSONObject().put("id", name).put("state", done == null ? "queued" : done).toString());
        if (ready) Files.writeString(dir.resolve("ready"), "1");
        if (done != null) {
            Files.writeString(dir.resolve("response.json"), "{\"ok\":true}");
            Files.writeString(dir.resolve("done"), done);
            Files.setLastModifiedTime(dir.resolve("done"), FileTime.fromMillis(doneAt));
        }
        return dir;
    }

    static JSONObject control() throws Exception { return new JSONObject().put("kind", "agent_control").put("method", "thread/list").put("prompt", ""); }
    static JSONObject turn() throws Exception { return new JSONObject().put("prompt", "hi").put("conversationId", "00000000-0000-0000-0000-000000000001"); }

    static void check(boolean condition, String what) {
        if (!condition) throw new AssertionError(what);
        checks++;
    }

    static Set<String> names(Path tasks) {
        String[] list = tasks.toFile().list();
        return list == null ? Set.of() : new HashSet<>(Arrays.asList(list));
    }

    // ---- the policy -----------------------------------------------------------------------------

    static void policy(Path base) throws Exception {
        Path tasks = Files.createDirectories(base.resolve("tasks")), trash = base.resolve("tasks-pruned");
        Path outside = Files.createDirectories(base.resolve("outside"));
        Files.writeString(outside.resolve("precious.txt"), "keep me");

        List<Path> oldControls = new ArrayList<>();
        for (int i = 0; i < 3000; i++) oldControls.add(task(tasks, control(), true, "control", NOW - DAY));
        List<Path> oldTurns = new ArrayList<>();
        for (int i = 0; i < 1200; i++) oldTurns.add(task(tasks, turn(), true, "completed", NOW - 40 * DAY));
        Path oldDining = task(tasks, turn().put("diningRideKey", "r1"), true, "completed", NOW - 90 * DAY);
        Path oldBooking = task(tasks, turn().put("diningBookingKey", "b1"), true, "completed", NOW - 90 * DAY);
        Path oldPanel = task(tasks, turn().put("panelUpdate", new JSONObject().put("panelId", "p")), true, "completed", NOW - 90 * DAY);
        Path unreadable = task(tasks, control(), true, "invalid-record", NOW - 90 * DAY);
        Files.writeString(unreadable.resolve("request.json"), "{not json");
        Path freshControl = task(tasks, control(), true, "control", NOW - 5 * 60_000L);
        Path heldControl = task(tasks, control(), true, "control", NOW - DAY);
        List<Path> recentTurns = new ArrayList<>();
        for (int i = 0; i < 50; i++) recentTurns.add(task(tasks, turn(), true, "completed", NOW - DAY));
        // Live: queued, running (no done), an unconfirmed event proposal (neither ready nor done), a cancelled-queued.
        Path queued = task(tasks, turn(), true, null, 0);
        Path running = task(tasks, turn(), true, null, 0);
        Files.writeString(running.resolve("state.json"), "{\"state\":\"running\"}");
        Path proposal = task(tasks, turn().put("eventWake", new JSONObject()), false, null, 0);
        Path queuedControl = task(tasks, control(), true, null, 0);
        // A finished control task holding links out of the queue: removing it must not touch their targets.
        Path linked = task(tasks, control(), true, "control", NOW - DAY);
        Files.createSymbolicLink(linked.resolve("escape-dir"), outside);
        Files.createSymbolicLink(linked.resolve("escape-file"), outside.resolve("precious.txt"));
        // A task-named link to a directory outside, with a done marker behind it: never followed, never removed.
        Path outsideTask = Files.createDirectories(base.resolve("outside-task"));
        Files.writeString(outsideTask.resolve("request.json"), control().toString());
        Files.writeString(outsideTask.resolve("done"), "control");
        Files.setLastModifiedTime(outsideTask.resolve("done"), FileTime.fromMillis(NOW - DAY));
        Path linkTask = tasks.resolve(Long.toString(id++));
        Files.createSymbolicLink(linkTask, outsideTask);
        // done as a link to a regular file: not trusted as a marker.
        Path linkedDone = task(tasks, control(), true, null, 0);
        Files.writeString(base.resolve("fake-done"), "control");
        Files.setLastModifiedTime(base.resolve("fake-done"), FileTime.fromMillis(NOW - DAY));
        Files.createSymbolicLink(linkedDone.resolve("done"), base.resolve("fake-done"));
        // Not a task ID.
        Path stray = Files.createDirectories(tasks.resolve("notes"));
        Files.writeString(stray.resolve("done"), "x");

        Set<String> forgotten = new HashSet<>();
        String held = heldControl.getFileName().toString();
        TaskRetention retention = new TaskRetention(tasks, trash, () -> NOW, held::equals, forgotten::add);
        TaskRetention.Result result = retention.prune();

        int expectedRemoved = oldControls.size() + 1 /* linked */ + (oldTurns.size() + recentTurns.size() - TaskRetention.KEEP_NEWEST_TURNS);
        check(result.removed == expectedRemoved, "removed " + result.removed + " expected " + expectedRemoved + " (" + result + ")");
        check(forgotten.size() == expectedRemoved, "every removal is reported to the queue index");
        for (Path p : oldControls) check(!Files.exists(p), "old control removed");
        // The 1000 newest turns stay: all 50 recent and the 950 newest of the old ones.
        for (Path p : recentTurns) check(Files.isDirectory(p), "recent turn kept");
        int oldKept = TaskRetention.KEEP_NEWEST_TURNS - recentTurns.size();
        for (int i = 0; i < oldTurns.size(); i++) {
            boolean shouldStay = i >= oldTurns.size() - oldKept;
            check(Files.isDirectory(oldTurns.get(i)) == shouldStay, "old turn " + i + (shouldStay ? " kept (newest 1000)" : " removed"));
        }
        for (Path p : List.of(oldDining, oldBooking, oldPanel, unreadable, freshControl, heldControl, queued, running, proposal, queuedControl, linkedDone))
            check(Files.isDirectory(p), "kept " + p.getFileName());
        check(Files.isSymbolicLink(linkTask) && Files.isDirectory(outsideTask), "task-named link kept, target untouched");
        check(Files.isDirectory(stray), "non-task name kept");
        check(Files.readString(outside.resolve("precious.txt"), StandardCharsets.UTF_8).equals("keep me"), "link target outside the queue untouched");
        check(Files.isRegularFile(base.resolve("fake-done")), "linked done target untouched");
        check(names(trash).isEmpty(), "trash emptied after the run");

        // Idempotent; the held task goes once its lane lets go, the fresh control once its grace passes.
        check(retention.prune().removed == 0, "second run removes nothing");
        TaskRetention later = new TaskRetention(tasks, trash, () -> NOW + TaskRetention.CONTROL_GRACE_MS, name -> false, name -> {});
        TaskRetention.Result second = later.prune();
        check(second.removed == 2 && !Files.exists(heldControl) && !Files.exists(freshControl), "held and fresh controls removed later: " + second);
        check(Files.isDirectory(queuedControl) && Files.isDirectory(queued), "live tasks still kept");
    }

    // ---- the scan's view ------------------------------------------------------------------------

    static void index(Path base) throws Exception {
        Path tasks = Files.createDirectories(base.resolve("tasks"));
        for (int i = 0; i < 2000; i++) task(tasks, control(), true, "control", NOW - DAY);
        Path proposal = task(tasks, turn(), false, null, 0);
        Path first = task(tasks, turn(), true, null, 0);
        Path second = task(tasks, control(), true, null, 0);
        TaskQueueIndex queue = new TaskQueueIndex(tasks.toFile());
        List<File> pending = queue.pending();
        check(pending.size() == 2 && pending.get(0).getName().equals(first.getFileName().toString())
                && pending.get(1).getName().equals(second.getFileName().toString()), "only ready-not-done tasks, oldest first: " + pending);
        check(queue.terminalCount() == 2000, "finished tasks remembered: " + queue.terminalCount());
        check(!pending.contains(proposal.toFile()), "a proposal without ready is not queued");

        // A task ends: gone from the next pass and remembered. A new one arrives: listed.
        Files.writeString(first.resolve("done"), "completed");
        Path third = task(tasks, turn(), true, null, 0);
        pending = queue.pending();
        check(pending.size() == 2 && pending.get(0).getName().equals(second.getFileName().toString())
                && pending.get(1).getName().equals(third.getFileName().toString()), "finished drops out, new arrives: " + pending);
        check(queue.knownTerminal(first.getFileName().toString()), "finished task remembered");

        // Retention removes most history; the index forgets it (no unbounded set).
        TaskRetention retention = new TaskRetention(tasks, base.resolve("tasks-pruned"), () -> NOW, name -> false, queue::forget);
        TaskRetention.Result result = retention.prune();
        check(result.removed == 2000, "history pruned: " + result);
        check(queue.terminalCount() == 1, "index forgot pruned names, keeps the finished turn: " + queue.terminalCount());
        check(queue.pending().size() == 2, "live tasks unaffected by pruning");

        // Names removed some other way are dropped once the set outgrows the listing.
        for (int i = 0; i < 10; i++) task(tasks, control(), true, "control", NOW);
        queue.pending();
        int remembered = queue.terminalCount();
        check(remembered == 11, "remembered after new history: " + remembered);
        for (String name : names(tasks)) {
            Path dir = tasks.resolve(name);
            if (Files.exists(dir.resolve("done"))) TaskRetention.deleteTree(dir);
        }
        queue.pending();
        check(queue.terminalCount() == 0, "externally removed names dropped: " + queue.terminalCount());
    }

    // ---- why the device thrashed ----------------------------------------------------------------

    /** The scan as it was: every directory, stat-ed, sorted by File::getName. */
    static List<File> legacyPending(File tasks) {
        List<File> out = new ArrayList<>();
        File[] dirs = tasks.listFiles();
        if (dirs == null) return out;
        Arrays.sort(dirs, Comparator.comparing(File::getName));
        for (File dir : dirs) {
            if (!dir.isDirectory() || !new File(dir, "ready").exists() || new File(dir, "done").exists()) continue;
            out.add(dir);
        }
        return out;
    }

    static void allocation(Path base) throws Exception {
        Path tasks = Files.createDirectories(base.resolve("tasks"));
        for (int i = 0; i < 4000; i++) task(tasks, i % 4 == 0 ? turn() : control(), true, "completed", NOW - DAY);
        for (int i = 0; i < 3; i++) task(tasks, turn(), true, null, 0);
        TaskQueueIndex queue = new TaskQueueIndex(tasks.toFile());
        check(queue.pending().size() == 3, "warm-up pass finds the live tasks");
        com.sun.management.ThreadMXBean threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long thread = Thread.currentThread().getId();
        int passes = 50;
        for (int i = 0; i < 5; i++) { legacyPending(tasks.toFile()); queue.pending(); }
        long before = threads.getThreadAllocatedBytes(thread);
        for (int i = 0; i < passes; i++) check(legacyPending(tasks.toFile()).size() == 3, "legacy finds the live tasks");
        long legacy = (threads.getThreadAllocatedBytes(thread) - before) / passes;
        before = threads.getThreadAllocatedBytes(thread);
        long started = System.nanoTime();
        for (int i = 0; i < passes; i++) check(queue.pending().size() == 3, "index finds the live tasks");
        long indexed = (threads.getThreadAllocatedBytes(thread) - before) / passes;
        long micros = (System.nanoTime() - started) / passes / 1000;
        System.out.println("scan pass over 4000 finished + 3 live: legacy " + legacy / 1024 + " KiB, index " + indexed / 1024 + " KiB, index " + micros + " us");
        check(indexed * 4 < legacy, "index allocates far less per pass than the legacy scan (" + indexed + " vs " + legacy + ")");

        // After retention the listing itself is bounded too.
        new TaskRetention(tasks, base.resolve("tasks-pruned"), () -> NOW + TaskRetention.CONTROL_GRACE_MS, name -> false, queue::forget).prune();
        check(names(tasks).size() == 1000 + 3, "4000 finished -> newest 1000 turns kept at most (" + names(tasks).size() + ")");
        check(queue.pending().size() == 3, "live tasks survive");
    }

    // ---- interrupted deletes --------------------------------------------------------------------

    static void trash(Path base) throws Exception {
        Path tasks = Files.createDirectories(base.resolve("tasks")), trash = Files.createDirectories(base.resolve("tasks-pruned"));
        Path outside = Files.createDirectories(base.resolve("outside"));
        Files.writeString(outside.resolve("precious.txt"), "keep me");
        Path leftover = Files.createDirectories(trash.resolve("123"));
        Files.writeString(leftover.resolve("state.json"), "{}");
        Files.createSymbolicLink(leftover.resolve("escape"), outside);
        Files.createSymbolicLink(trash.resolve("456"), outside);
        new TaskRetention(tasks, trash, () -> NOW, name -> false, name -> {}).prune();
        check(names(trash).isEmpty(), "leftovers of an interrupted delete finished");
        check(Files.isRegularFile(outside.resolve("precious.txt")), "links in the trash never followed");
    }
}
