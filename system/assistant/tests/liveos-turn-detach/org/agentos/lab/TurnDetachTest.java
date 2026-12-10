package org.agentos.lab;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * PR B2: agent children that outlive the broker. Unit parts (journal tail, intent log, session members,
 * cgroup escape, adoption sweep, fallbacks, FIFO write blocking) run in-process; the restart scenarios
 * run a real stand-in broker JVM ({@link TurnDetachBroker}) over a real detached child
 * ({@code fake_acp_child.py}) and kill the broker with SIGKILL mid-turn, then compare the saved
 * projection and the turn's reply with the uninterrupted text, character for character.
 */
public final class TurnDetachTest {
    private static int checks;
    private static void check(boolean ok, String what) { checks++; if (!ok) throw new AssertionError(what); }
    private static File scratch;
    private static final String T1 = "a1b2c3d4-0000-4000-8000-000000000b21", T2 = "b2c3d4e5-0000-4000-8000-000000000b22";

    public static void main(String[] args) throws Exception {
        scratch = new File(args[0]);
        scratch.mkdirs();
        journalTail();
        intentLog();
        sessionMembers();
        cgroupEscape();
        orphanReaperKeepsAdopted();
        pidReuseAndSweep();
        fallbacks();
        fifoWriteNeverWedges();
        liveChildAdoptAndReap();
        failedReattachRollsBack();
        rotationAndCursor();
        controlMatchesExpected();
        restartsMidStream();
        childFinishedWhileDown();
        childCrashedWhileDown();
        permissionPendingIsAskedAgain();
        answeredPermissionIsNotRepeated();
        interruptedPhoneTools();
        concurrentTurns();
        System.out.println("TurnDetachTest: " + checks + " checks passed (detached children, journal cursor, re-attach across SIGKILLed brokers)");
    }

    // ---- unit parts --------------------------------------------------------------------------

    static void journalTail() throws Exception {
        File f = new File(scratch, "tail.ndjson");
        Files.write(f.toPath(), "one\ntwo\npart".getBytes(StandardCharsets.UTF_8));
        JournalTail tail = new JournalTail(f, 0);
        check("one".equals(tail.nextLine(0)) && tail.offset() == 4, "first line and its boundary");
        check("two".equals(tail.nextLine(0)) && tail.offset() == 8, "second line");
        check(tail.nextLine(20) == null && tail.offset() == 8, "a torn tail is not a line and the offset stays at the boundary");
        byte[] multi = "ial 中é\n".getBytes(StandardCharsets.UTF_8);
        try (OutputStream o = new FileOutputStream(f, true)) { o.write(multi, 0, 6); }
        check(tail.nextLine(5) == null, "half a multi-byte character waits");
        try (OutputStream o = new FileOutputStream(f, true)) { o.write(multi, 6, multi.length - 6); }
        check("partial 中é".equals(tail.nextLine(100)), "bytes are cut on newlines only: the character decodes whole");
        long boundary = tail.offset();
        JournalTail again = new JournalTail(f, 4);
        check("two".equals(again.nextLine(0)), "a saved cursor resumes exactly at the next line");
        again.seek(boundary);
        check(again.nextLine(0) == null, "seek to the end reads nothing yet");
        // Oversized lines are skipped whole, never returned in pieces.
        File big = new File(scratch, "big.ndjson");
        try (OutputStream o = new FileOutputStream(big)) {
            byte[] x = new byte[JournalTail.MAX_LINE_BYTES + 10];
            java.util.Arrays.fill(x, (byte) 'x');
            o.write(x); o.write('\n'); o.write("after\n".getBytes(StandardCharsets.UTF_8));
        }
        JournalTail skip = new JournalTail(big, 0);
        check("after".equals(skip.nextLine(0)) && skip.skipped() == 1, "an oversized frame is skipped and counted");
        Files.write(f.toPath(), "x\n".getBytes(StandardCharsets.UTF_8));
        boolean truncated = false;
        try { tail.nextLine(0); } catch (IOException e) { truncated = "JOURNAL_TRUNCATED".equals(e.getMessage()); }
        check(truncated, "a journal truncated under the reader is reported");
        tail.close(); again.close(); skip.close();
    }

    static void intentLog() throws Exception {
        File f = new File(scratch, "intents.ndjson");
        ToolIntentLog log = new ToolIntentLog(f);
        log.intent("phone:1", "taku_phone.tap", true, new JSONObject().put("turn", "t"));
        log.intent("phone:2", "taku_phone.observe_background", false);
        log.result("phone:2");
        List<ToolIntentLog.Pending> open = new ToolIntentLog(f).unresolved();
        check(open.size() == 1 && open.get(0).callId.equals("phone:1") && open.get(0).mutating && "t".equals(open.get(0).context.optString("turn")),
                "an intent without its result survives a new reader: " + open.size());
        try (OutputStream o = new FileOutputStream(f, true)) { o.write("{\"t\":\"result\",\"id\":\"phone:1\"".getBytes(StandardCharsets.UTF_8)); }
        check(new ToolIntentLog(f).unresolved().size() == 1, "a torn result line does not resolve anything");
        check(!log.resolved("phone:1") && log.resolved("phone:2") && log.resolved("never"), "resolved()");
        Files.write(f.toPath(), new byte[0]);
        log.compactBytes = 10;
        log.intent("a", "x", false); log.result("a");
        check(f.length() == 0, "compacted once nothing is open");
    }

    static void sessionMembers() throws Exception {
        File proc = new File(scratch, "proc");
        TurnChildren.deleteTree(proc);
        stat(proc, 500, 500, 1, 1000, 'S');   // leader (setsid: sid == pid)
        stat(proc, 501, 500, 500, 1001, 'S'); // relay
        stat(proc, 502, 500, 1, 1002, 'S');   // reparented grandchild
        stat(proc, 503, 500, 1, 900, 'S');    // started before the leader: not ours
        stat(proc, 504, 500, 1, 1003, 'Z');   // zombie
        stat(proc, 505, 777, 1, 1004, 'S');   // another session
        check(TurnProcesses.sessionMembers(proc, 500, 1000).equals(List.of(501, 502)) || sortedEq(TurnProcesses.sessionMembers(proc, 500, 1000), List.of(501, 502)),
                "members: same session, started after the leader, alive: " + TurnProcesses.sessionMembers(proc, 500, 1000));
        check(TurnProcesses.sessionMembers(proc, 500, 999).isEmpty(), "a reused leader pid (other start time) yields nobody");
        TurnChildren.deleteTree(new File(proc, "500"));
        check(TurnProcesses.sessionMembers(proc, 500, 1000).isEmpty(), "a gone leader yields nobody: no guessing");
    }

    static boolean sortedEq(List<Integer> a, List<Integer> b) { List<Integer> x = new ArrayList<>(a); java.util.Collections.sort(x); return x.equals(b); }

    static void stat(File proc, int pid, int sid, int ppid, long start, char state) throws IOException {
        File dir = new File(proc, Integer.toString(pid));
        dir.mkdirs();
        StringBuilder s = new StringBuilder(pid + " (agy acp) " + state + " " + ppid + " " + sid + " " + sid);
        for (int i = 4; i < 19; i++) s.append(" 0");
        s.append(" ").append(start).append(" 0 0\n");
        Files.write(new File(dir, "stat").toPath(), s.toString().getBytes(StandardCharsets.UTF_8));
    }

    static void cgroupEscape() throws Exception {
        File v2 = new File(scratch, "cg2"), v1 = new File(scratch, "acct");
        TurnChildren.deleteTree(v2); TurnChildren.deleteTree(v1);
        String moved = TurnChildren.escapeCgroup("0::/uid_0/pid_1234\n2:cpuacct:/uid_0/pid_1234\n1:cpuset:/foreground\n", 4321, v2, v1);
        File a = new File(v2, "uid_0/pid_4321/cgroup.procs"), b = new File(v1, "uid_0/pid_4321/cgroup.procs");
        check(a.isFile() && b.isFile() && TurnChild.read(a).trim().equals("4321"), "the child gets a process cgroup of its own in both hierarchies");
        check(moved.equals(a.getParentFile().getAbsolutePath() + ":" + b.getParentFile().getAbsolutePath()), "both paths recorded: " + moved);
        check(TurnChildren.escapeCgroup("0::/system.slice\n", 1, v2, v1).isEmpty(), "outside a service's process cgroup nothing moves");

        // Android 17 (Pixel 9): services live under /system/uid_<uid>/pid_<pid>; the child goes beside the broker there.
        TurnChildren.deleteTree(v2); TurnChildren.deleteTree(v1);
        String a17 = TurnChildren.escapeCgroup("0::/system/uid_0/pid_1717\n", 5151, v2, v1);
        File c = new File(v2, "system/uid_0/pid_5151/cgroup.procs");
        check(c.isFile() && TurnChild.read(c).trim().equals("5151"), "Android 17: the child gets system/uid_0/pid_<child> in the unified hierarchy");
        check(a17.equals(c.getParentFile().getAbsolutePath()), "Android 17 path recorded: " + a17);
        check(!new File(v2, "uid_0").exists(), "Android 17: nothing is made under the old top-level uid_0");
        String mixed = TurnChildren.escapeCgroup("0::/system/uid_1000/pid_9\n3:cpuacct:/uid_1000/pid_9\n", 77, v2, v1);
        File d = new File(v2, "system/uid_1000/pid_77"), e = new File(v1, "uid_1000/pid_77");
        check(mixed.equals(d.getAbsolutePath() + ":" + e.getAbsolutePath()), "each hierarchy keeps the broker's own parent: " + mixed);
        for (String outside : new String[] {"0::/system/uid_0\n", "0::/system/uid_0/pid_x\n", "0::/../uid_0/pid_1\n", "0::/a/../uid_0/pid_1\n", "0::/system/uid_0/pid_1/extra\n"})
            check(TurnChildren.escapeCgroup(outside, 1, v2, v1).isEmpty(), "not a service's process cgroup: " + outside.trim());
    }

    static void orphanReaperKeepsAdopted() throws Exception {
        File proc = new File(scratch, "proc-orphans");
        TurnChildren.deleteTree(proc);
        for (int pid : new int[] {610, 611}) {
            File dir = new File(proc, Integer.toString(pid));
            dir.mkdirs();
            Files.write(new File(dir, "cmdline").toPath(), (AgyAcpPolicy.SYSTEM_BINARY + "\0acp\0").getBytes(StandardCharsets.UTF_8));
            Files.write(new File(dir, "stat").toPath(), (pid + " (agy) S 1 " + pid + " " + pid).getBytes(StandardCharsets.UTF_8));
        }
        List<Integer> killed = new ArrayList<>();
        List<Integer> ended = AgyAcpRuntime.reapOrphans(proc, killed::add, java.util.Set.of(611));
        check(ended.equals(List.of(610)) && killed.equals(List.of(610)), "the re-attached child is spared, the other orphan ended: " + ended);
    }

    /** A platform whose processes are a map: pid → start; kills are recorded, never sent. */
    static final class FakePlatform implements TurnChildren.Platform {
        final Map<Integer, Long> live = new java.util.concurrent.ConcurrentHashMap<>();
        final List<String> kills = new java.util.concurrent.CopyOnWriteArrayList<>();
        boolean noFifo;
        long space = Long.MAX_VALUE;
        @Override public void mkfifo(File fifo) throws IOException { if (noFifo) throw new IOException("TURN_CHILD_NO_FIFO"); }
        @Override public List<String> detach() { return List.of(); }
        @Override public String shell() { return "/bin/sh"; }
        @Override public TurnChildren.Identity identity(int pid) { Long s = live.get(pid); return s == null ? null : new TurnChildren.Identity(pid, pid, s, 'S'); }
        @Override public List<Integer> sessionMembers(int sid, long leaderStart) { return List.of(); }
        @Override public void kill(int pid, int signal) { kills.add(pid + "/" + signal); }
        @Override public long usableSpace(File dir) { return space; }
    }

    static File childDir(File root, String id, int pid, long start, boolean withRecord) throws Exception {
        File dir = new File(root, id);
        new File(dir, "records").mkdirs();
        Files.write(new File(dir, TurnChild.JOURNAL).toPath(), new byte[0]);
        Files.write(new File(dir, TurnChild.META).toPath(), new JSONObject().put("schema", TurnChildren.SCHEMA).put("childId", id)
                .put("pid", pid).put("startTicks", start).put("sid", pid).toString().getBytes(StandardCharsets.UTF_8));
        if (withRecord) Files.write(new File(dir, "records/turn-x.json").toPath(), "{}".getBytes(StandardCharsets.UTF_8));
        return dir;
    }

    static void pidReuseAndSweep() throws Exception {
        File root = new File(scratch, "sweep");
        TurnChildren.deleteTree(root);
        root.mkdirs();
        FakePlatform platform = new FakePlatform();
        platform.live.put(700, 5000L);   // pid 700 now belongs to a process that started later: reused
        platform.live.put(701, 6000L);   // the real child, alive
        File reused = childDir(root, "a-reused", 700, 4000, false);
        File alive = childDir(root, "b-alive", 701, 6000, false);
        File dead = childDir(root, "c-dead-with-turn", 702, 7000, true);
        File broken = new File(root, "d-no-meta");
        broken.mkdirs();
        TurnChildren children = new TurnChildren(root, platform, null);
        List<TurnChild> found = children.adoptable();
        List<String> ids = new ArrayList<>();
        for (TurnChild c : found) ids.add(c.id);
        check(ids.equals(List.of("b-alive", "c-dead-with-turn")), "live child and dead child with a turn are kept: " + ids);
        check(!reused.exists() && !broken.exists() && alive.exists() && dead.exists(), "a reused pid is never taken for the child; its directory and a half-started one go");
        check(platform.kills.isEmpty(), "nothing was signalled while sweeping (least of all the process that reused pid 700)");
        TurnChild deadChild = found.get(1);
        children.reap(deadChild, "test");
        waitFor(() -> !dead.exists(), "a dead child's directory goes once reaped");
        check(platform.kills.isEmpty(), "a dead child is not signalled (its pid may be someone else's)");
        TurnChild live = found.get(0);
        platform.live.remove(701);   // dies right as it is signalled
        children.reap(live, "test");
        waitFor(() -> !alive.exists(), "reaped live child's directory goes");
    }

    static void fallbacks() throws Exception {
        File root = new File(scratch, "fallback");
        TurnChildren.deleteTree(root);
        FakePlatform platform = new FakePlatform();
        List<List<String>> piped = new ArrayList<>();
        AgyAcpRuntime.Launcher pipes = (command, env, cwd) -> { piped.add(command); return null; };
        TurnChildren children = new TurnChildren(root, platform, pipes);
        platform.noFifo = true;
        children.start(List.of("/bin/true"), Map.of(), null);
        check(piped.size() == 1 && children.lastFallback.equals("TURN_CHILD_NO_FIFO"), "no FIFO: started over pipes, logged");
        File[] left = root.listFiles();
        check(left == null || left.length == 0, "the half-made child directory is removed");
        platform.noFifo = false;
        platform.space = 1024;
        children.start(List.of("/bin/true"), Map.of(), null);
        check(piped.size() == 2 && children.lastFallback.equals("TURN_CHILD_LOW_SPACE"), "too little space for a journal: pipes, never a journal that loses frames");
    }

    static void fifoWriteNeverWedges() throws Exception {
        File root = new File(scratch, "fifo");
        TurnChildren.deleteTree(root);
        TurnChildren children = new TurnChildren(root, new HostPlatform(), null);
        TurnChild child = children.spawn("test", List.of("/bin/sleep", "30"), Map.of("PATH", "/bin:/usr/bin"));
        check(child.alive() && child.sid == child.pid, "detached: the child leads its own session");
        AtomicBoolean done = new AtomicBoolean();
        Thread writer = new Thread(() -> {
            try { child.stdin().write(new byte[1024 * 1024]); } catch (IOException expected) { }
            done.set(true);
        });
        writer.setDaemon(true);
        writer.start();
        Thread.sleep(300);
        check(!done.get(), "a child that never reads blocks the write (the FIFO is full)");
        child.kill();
        waitFor(done::get, "once the child is gone the stuck write is released");
        child.stdin().close();
        waitFor(() -> !child.dir.exists(), "the gone child's directory is removed");
    }

    static void liveChildAdoptAndReap() throws Exception {
        File root = new File(scratch, "orphan");
        TurnChildren.deleteTree(root);
        TurnChild child = new TurnChildren(root, new HostPlatform(), null).spawn("test", List.of("/bin/sleep", "30"), Map.of("PATH", "/bin:/usr/bin"));
        int pid = child.pid;
        TurnChildren next = new TurnChildren(root, new HostPlatform(), null);
        List<TurnChild> found = next.adoptable();
        check(found.size() == 1 && found.get(0).pid == pid && found.get(0).alive(), "a new broker finds the live child by pid and start time");
        AgyAcpRuntime runtime = new AgyAcpRuntime((c, e, w) -> null, AgyAcpPolicy.SYSTEM_BINARY, new TurnDetachBroker.Bindings(), new TurnDetachBroker.Host(new File(root, "e"), "hold"), Map.of());
        check(runtime.reattach(found.get(0), r -> true).isEmpty(), "no turn records: nothing to re-attach");
        next.reap(found.get(0), "no turn to resume");
        waitFor(() -> ProcessHandle.of(pid).map(h -> !h.isAlive()).orElse(true), "an orphan without turns is ended");
        waitFor(() -> !child.dir.exists(), "and its directory removed");
    }

    static void failedReattachRollsBack() throws Exception {
        File root = new File(scratch, "rollback");
        TurnChildren.deleteTree(root);
        FakePlatform platform = new FakePlatform();
        platform.live.put(720, 1L);
        File dir = childDir(root, "a-child", 720, 1L, false);
        // A record pointing past the end of the journal (the journal was replaced): the replay cannot start.
        Files.write(new File(dir, "records/turn-turn-x.json").toPath(), new JSONObject().put("schema", AgyAcpRuntime.RECORD_SCHEMA)
                .put("thread", T1).put("turnId", "turn-x").put("taskId", "").put("session", "s-1").put("requestId", 7)
                .put("fromOffset", 999).put("permissionMode", "full").put("deadlineAtMs", System.currentTimeMillis() + 60_000).toString().getBytes(StandardCharsets.UTF_8));
        TurnChild child = new TurnChildren(root, platform, null).adoptable().get(0);
        AgyAcpRuntime runtime = new AgyAcpRuntime((c, e, w) -> null, AgyAcpPolicy.SYSTEM_BINARY, new TurnDetachBroker.Bindings(), new TurnDetachBroker.Host(new File(root, "e"), "hold"), Map.of());
        boolean refused = false;
        try { runtime.reattach(child, r -> true); } catch (IOException e) { refused = "JOURNAL_TRUNCATED".equals(e.getMessage()); }
        check(refused, "a replay that cannot start fails the re-attach");
        check(!runtime.running(T1) && !runtime.anyRunning() && !runtime.agentRunning(), "and leaves no half re-attached turn holding the conversation");
        check(runtime.reattach(child, r -> false).isEmpty() && !new File(dir, "records/turn-turn-x.json").exists(), "a record the broker does not want is deleted");
    }

    static void rotationAndCursor() throws Exception {
        File work = new File(scratch, "rotation");
        TurnChildren.deleteTree(work);
        work.mkdirs();
        TurnChildren children = TurnDetachBroker.children(work);
        TurnDetachBroker.Host host = new TurnDetachBroker.Host(new File(work, "events.ndjson"), "accept");
        AgyAcpRuntime runtime = new AgyAcpRuntime(TurnDetachBroker.launcher(children, work), AgyAcpPolicy.SYSTEM_BINARY, new TurnDetachBroker.Bindings(), host, Map.of());
        AgyAcpRuntime.Outcome first = runtime.prompt(turn(T1, "turn-r1", "stream 5 2"));
        check("completed".equals(first.status) && first.reply.equals(expected(5)), "a detached turn streams like one over pipes: " + first.reply);
        File[] dirs = new File(work, "turns").listFiles();
        check(dirs != null && dirs.length == 1, "one child directory");
        File journal = new File(dirs[0], TurnChild.JOURNAL);
        JSONObject cursor = new JSONObject(TurnChild.read(new File(dirs[0], TurnChild.CURSOR)));
        check(cursor.getLong("offset") == journal.length() && cursor.getLong("frameSeq") > 5, "the cursor reaches the journal's end once every frame is handled: " + cursor);
        check(new File(dirs[0], "records/init.json").isFile() && !new File(dirs[0], "records/turn-turn-r1.json").exists(), "initialize recorded; a settled turn leaves no record");
        String firstChild = dirs[0].getName();
        children.rotateBytes = 1;
        runtime.prompt(turn(T1, "turn-r2", "stream 2 1"));
        waitFor(() -> !runtime.agentRunning(), "a journal past its limit is rotated: the child is retired right after the turn");
        waitFor(() -> !new File(new File(work, "turns"), firstChild).exists(), "the rotated child's directory goes");
        children.rotateBytes = 64L * 1024 * 1024;
        AgyAcpRuntime.Outcome third = runtime.prompt(turn(T1, "turn-r3", "stream 3 1"));
        File[] now = new File(work, "turns").listFiles();
        check("completed".equals(third.status) && now != null && now.length == 1 && !now[0].getName().equals(firstChild), "the next turn starts a fresh child with a fresh journal");
        runtime.close();
        waitFor(() -> { File[] d = new File(work, "turns").listFiles(); return d == null || d.length == 0; }, "closed: no child left");
    }

    static AgyAcpRuntime.TurnRequest turn(String thread, String turnId, String script) throws Exception {
        return new AgyAcpRuntime.TurnRequest(thread, turnId, new JSONArray().put(new JSONObject().put("type", "text").put("text", script)), new JSONArray(), "", "", "full");
    }

    // ---- restart scenarios: a real broker JVM killed with SIGKILL ------------------------------

    static String expected(int n) {
        StringBuilder s = new StringBuilder();
        for (int k = 1; k <= n; k++) s.append(String.format("w%03d%s ", k, k % 7 == 0 ? "é中" : ""));
        return s.toString();
    }

    static File work(String name) {
        File work = new File(scratch, name);
        TurnChildren.deleteTree(work);
        work.mkdirs();
        return work;
    }

    static Process broker(File work, String... args) throws IOException {
        List<String> command = new ArrayList<>(List.of(System.getProperty("java.home") + "/bin/java", "-Xshare:auto", "-XX:TieredStopAtLevel=1",
                "-cp", System.getProperty("java.class.path"), "-Dfake.child=" + System.getProperty("fake.child")));
        if (args[0].equals("control")) { command.add("-Dclose.after=true"); args[0] = "start"; }
        command.add("org.agentos.lab.TurnDetachBroker");
        command.addAll(List.of(args));
        return new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(new File(work, "broker.log"))).start();
    }

    static int deltas(File work) throws IOException {
        File events = new File(work, "events.ndjson");
        if (!events.isFile()) return 0;
        int n = 0;
        for (String line : TurnChild.read(events).split("\n")) if (line.contains("item/agentMessage/delta")) n++;
        return n;
    }

    static void sigkill(Process broker) throws Exception {
        broker.destroyForcibly();   // SIGKILL: no shutdown hook, no finally, no close
        check(broker.waitFor(10, TimeUnit.SECONDS), "broker killed");
    }

    static void finish(Process broker) throws Exception {
        check(broker.waitFor(60, TimeUnit.SECONDS), "broker finished");
        check(broker.exitValue() == 0, "broker exit 0");
    }

    static JSONObject outcome(File work, String turnId) throws Exception { return new JSONObject(TurnChild.read(new File(work, "out/" + turnId + ".json"))); }

    /** The turn's whole reply as the saved projection shows it: its agentMessage items in order. */
    static String shown(File work, String thread, String turnId) throws Exception {
        JSONArray turns = TurnDetachBroker.reduce(new File(work, "events.ndjson"), thread).getJSONArray("turns");
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < turns.length(); i++) {
            JSONObject t = turns.getJSONObject(i);
            if (!turnId.equals(t.optString("id"))) continue;
            JSONArray items = t.getJSONArray("items");
            for (int j = 0; j < items.length(); j++) if ("agentMessage".equals(items.getJSONObject(j).optString("type"))) text.append(items.getJSONObject(j).optString("text"));
        }
        return text.toString();
    }

    static String status(File work, String thread, String turnId) throws Exception {
        JSONArray turns = TurnDetachBroker.reduce(new File(work, "events.ndjson"), thread).getJSONArray("turns");
        for (int i = 0; i < turns.length(); i++) if (turnId.equals(turns.getJSONObject(i).optString("id"))) return turns.getJSONObject(i).optString("status");
        return "";
    }

    static void noChildLeft(File work) {
        waitFor(() -> { File[] d = new File(work, "turns").listFiles(); return d == null || d.length == 0; }, "every child ended and its directory removed");
    }

    static String id(String thread) { return "turn-" + thread.substring(0, 8); }

    static void controlMatchesExpected() throws Exception {
        File work = work("control");
        finish(broker(work, "control", work.getPath(), "full", T1 + "=stream 40 5"));
        check(outcome(work, id(T1)).getString("reply").equals(expected(40)) && shown(work, T1, id(T1)).equals(expected(40)), "uninterrupted control: reply and projection are the expected text");
        noChildLeft(work);
    }

    static void restartsMidStream() throws Exception {
        File work = work("restarts");
        Process b = broker(work, "start", work.getPath(), "full", T1 + "=stream 90 20");
        int[] killAt = {10, 35, 60};
        for (int at : killAt) {
            final Process running = b;
            waitFor(() -> deltasSafe(work) >= at || !running.isAlive(), "stream reached " + at);
            sigkill(b);
            b = broker(work, "resume", work.getPath(), "accept");
            final Process resumed = b;
            waitFor(() -> new File(work, "adopted.txt").isFile() || !resumed.isAlive(), "resumed broker re-attached");
            new File(work, "adopted.txt").delete();
        }
        finish(b);
        JSONObject o = outcome(work, id(T1));
        check("completed".equals(o.getString("status")), "the turn completed across three SIGKILLed brokers: " + o);
        check(o.getString("reply").equals(expected(90)), "reply: no gap, no duplicate\n" + o.getString("reply"));
        check(shown(work, T1, id(T1)).equals(expected(90)), "projection equals the uninterrupted text, character for character\n" + shown(work, T1, id(T1)));
        check("completed".equals(status(work, T1, id(T1))), "projection turn completed");
        noChildLeft(work);
    }

    static int deltasSafe(File work) { try { return deltas(work); } catch (IOException e) { return 0; } }

    static File onlyChild(File work) {
        File[] dirs = new File(work, "turns").listFiles(File::isDirectory);
        check(dirs != null && dirs.length == 1, "one detached child");
        return dirs[0];
    }

    static void childFinishedWhileDown() throws Exception {
        File work = work("finished-while-down");
        Process b = broker(work, "start", work.getPath(), "full", T1 + "=stream 30 10");
        waitFor(() -> deltasSafe(work) >= 5, "stream started");
        sigkill(b);
        File journal = new File(onlyChild(work), TurnChild.JOURNAL);
        waitFor(() -> { try { return TurnChild.read(journal).contains("end_turn"); } catch (IOException e) { return false; } }, "the child finished on its own while no broker ran");
        finish(broker(work, "resume", work.getPath(), "accept"));
        JSONObject o = outcome(work, id(T1));
        check("completed".equals(o.getString("status")) && o.getString("reply").equals(expected(30)), "the residual journal is read and the turn ends normally: " + o);
        check(shown(work, T1, id(T1)).equals(expected(30)), "projection complete and exact");
        noChildLeft(work);
    }

    static void childCrashedWhileDown() throws Exception {
        File work = work("crashed-while-down");
        Process b = broker(work, "start", work.getPath(), "full", T1 + "=stream 30 20 exit 15");
        waitFor(() -> deltasSafe(work) >= 4, "stream started");
        sigkill(b);
        int pid = new JSONObject(TurnChild.read(new File(onlyChild(work), TurnChild.META))).getInt("pid");
        waitFor(() -> ProcessHandle.of(pid).map(h -> !h.isAlive()).orElse(true), "the child crashed while no broker ran");
        finish(broker(work, "resume", work.getPath(), "accept"));
        JSONObject o = outcome(work, id(T1));
        check("failed".equals(o.getString("status")) && "AGY_AGENT_EXITED".equals(o.getString("error")), "no final frame: the turn ends as interrupted by the crash: " + o);
        check(o.getString("reply").equals(expected(14)) && shown(work, T1, id(T1)).equals(expected(14)), "what it wrote before crashing is kept exactly: " + shown(work, T1, id(T1)));
        check("failed".equals(status(work, T1, id(T1))), "projection: turn failed, nothing left in progress");
        noChildLeft(work);
    }

    static int permissionAnswers(File work) throws IOException {
        File log = new File(work, "fake.log");
        if (!log.isFile()) return 0;
        int n = 0;
        for (String line : TurnChild.read(log).split("\n")) if (!line.isEmpty()) n++;
        return n;
    }

    static void permissionPendingIsAskedAgain() throws Exception {
        File work = work("permission-pending");
        Process b = broker(work, "start", work.getPath(), "ask", T1 + "=stream 20 10 permission 8");
        File[] journal = new File[1];
        waitFor(() -> {
            File[] d = new File(work, "turns").listFiles(File::isDirectory);
            if (d == null || d.length == 0) return false;
            journal[0] = new File(d[0], TurnChild.JOURNAL);
            try { return TurnChild.read(journal[0]).contains("request_permission"); } catch (IOException e) { return false; }
        }, "the agent asked; this broker's user never answers");
        Thread.sleep(100);
        sigkill(b);
        check(permissionAnswers(work) == 0, "no answer reached the agent before the kill");
        finish(broker(work, "resume", work.getPath(), "accept"));
        String log = TurnChild.read(new File(work, "fake.log"));
        check(permissionAnswers(work) == 1 && log.contains("\"optionId\": \"yes\""), "the unanswered (read-only) request is run again and answered once: " + log);
        JSONObject o = outcome(work, id(T1));
        check("completed".equals(o.getString("status")) && o.getString("reply").equals(expected(20)), "the turn completes: " + o);
        noChildLeft(work);
    }

    static void answeredPermissionIsNotRepeated() throws Exception {
        File work = work("permission-answered");
        Process b = broker(work, "start", work.getPath(), "full", T1 + "=stream 40 15 permission 4");
        waitFor(() -> deltasSafe(work) >= 12, "past the answered permission");
        sigkill(b);
        finish(broker(work, "resume", work.getPath(), "accept"));
        check(permissionAnswers(work) == 1, "an answered request (intent resolved) is never answered again");
        check(outcome(work, id(T1)).getString("reply").equals(expected(40)) && shown(work, T1, id(T1)).equals(expected(40)), "exact text");
        noChildLeft(work);
    }

    static void interruptedPhoneTools() throws Exception {
        File work = work("interrupted-tools");
        Process b = broker(work, "start", work.getPath(), "full", T1 + "=stream 40 15");
        waitFor(() -> deltasSafe(work) >= 5, "stream started");
        sigkill(b);
        // Two phone calls were in flight when the broker died: one that changes things, one that only reads.
        ToolIntentLog intents = new ToolIntentLog(new File(onlyChild(work), TurnChild.INTENTS));
        JSONObject context = new JSONObject().put("thread", T1).put("turn", id(T1));
        intents.intent("phone:tap-1", "taku_phone.tap", true, context);
        intents.intent("phone:look-1", "taku_phone.observe_background", false, context);
        finish(broker(work, "resume", work.getPath(), "accept"));
        String events = TurnChild.read(new File(work, "events.ndjson"));
        check(events.contains(AgyAcpRuntime.INTERRUPTED_UNKNOWN) && events.contains("taku_phone.tap"), "the mutating call is reported INTERRUPTED_UNKNOWN, not repeated");
        check(!events.contains("taku_phone.observe_background"), "the read-only one is not reported (the agent already got its error and may simply call again)");
        check(outcome(work, id(T1)).getString("reply").equals(expected(40)), "the reply is unaffected");
        noChildLeft(work);
    }

    static void concurrentTurns() throws Exception {
        File work = work("concurrent");
        Process b = broker(work, "start", work.getPath(), "full", T1 + "=stream 60 15 thought 20", T2 + "=stream 45 20 tool 10");
        waitFor(() -> deltasSafe(work) >= 14, "both streaming");
        sigkill(b);
        Process r = broker(work, "resume", work.getPath(), "accept");
        waitFor(() -> deltasSafe(work) >= 50 || !r.isAlive(), "both streaming again");
        sigkill(r);
        finish(broker(work, "resume", work.getPath(), "accept"));
        check(outcome(work, id(T1)).getString("reply").equals(expected(60)) && shown(work, T1, id(T1)).equals(expected(60)), "turn one exact across two kills");
        check(outcome(work, id(T2)).getString("reply").equals(expected(45)) && shown(work, T2, id(T2)).equals(expected(45)), "turn two exact across two kills");
        check("completed".equals(status(work, T2, id(T2))) && TurnChild.read(new File(work, "events.ndjson")).contains("Read file"), "the tool item survives in the projection");
        noChildLeft(work);
    }

    static void waitFor(BooleanSupplier condition, String what) {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > until) throw new AssertionError("timed out: " + what);
            try { Thread.sleep(10); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(what); }
        }
        checks++;
    }
}
