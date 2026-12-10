package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.json.JSONObject;

/**
 * Agent children that outlive the broker. Each one runs in its own session ({@code setsid}), reads its
 * stdin from a FIFO it opened read-write itself, and appends its stdout to a journal file, so a broker
 * that dies (crash, {@code kill -9}, {@code stop taku_broker}, a hot jar swap) takes nothing from it: the
 * child never sees EOF or SIGPIPE, and every frame it writes lands on disk. The next broker finds it
 * again by directory ({@link #adoptable}) and reads on from the saved cursor.
 *
 * <pre>
 * &lt;root&gt;/&lt;childId&gt;/
 *   meta.json       {schema:"haipro.turn-child/1", childId, kind, pid, startTicks, sid, argvDigest, createdAtMs, cgroup}
 *   in.fifo         the child's stdin
 *   out.ndjson      the child's stdout, append-only
 *   err.log         the child's stderr
 *   cursor.json     {offset, frameSeq, updatedAtMs}: how far a broker fully handled the journal
 *   intents.ndjson  {@link ToolIntentLog}
 *   records/        the runtime's per-turn records (turn-&lt;id&gt;.json) and the agent's initialize answer
 * </pre>
 *
 * <p>Start: {@code setsid sh -c 'D=$1; shift; echo $$ >"$D/pid"; exec "$@" <>"$D/in.fifo" >>"$D/out.ndjson" 2>>"$D/err.log"' sh <dir> <argv…>}.
 * After {@code exec} the pid is the agent itself; the directory travels as a positional argument so it never
 * enters the agent's environment (the runtime's fixed environment list stays exact). On Android, init stops
 * a service by killing its whole process cgroup, which {@code setsid} does not leave; the child is therefore
 * moved into a process cgroup of its own ({@link #escapeCgroup}) when the platform allows it.
 *
 * <p>When the detached start is not possible (no {@code setsid}, no FIFO, too little free space for a
 * journal) the child is started the old way, over pipes, through the fallback launcher, and that is logged.
 */
final class TurnChildren implements AgyAcpRuntime.Launcher {
    static final String SCHEMA = "haipro.turn-child/1";
    static final String SCRIPT = "D=$1; shift; echo $$ >\"$D/pid.next\" && mv \"$D/pid.next\" \"$D/pid\" || exit 97; "
            + "exec \"$@\" <>\"$D/in.fifo\" >>\"$D/out.ndjson\" 2>>\"$D/err.log\"";

    /** One process as {@code /proc/<pid>/stat} describes it. */
    static final class Identity {
        final int pid, sid;
        final long start;
        final char state;
        Identity(int pid, int sid, long start, char state) { this.pid = pid; this.sid = sid; this.start = start; this.state = state; }
    }

    /** The operating-system calls, so hosts without {@code /proc} or {@code setsid} can test the logic. */
    interface Platform {
        void mkfifo(File fifo) throws IOException;
        /** The command prefix that runs the rest of its arguments as the leader of a new session. */
        List<String> detach();
        String shell();
        /** The process now at [pid]; null once it is gone (a zombie counts as gone). */
        Identity identity(int pid) throws IOException;
        /** True while [pid] is still the process that started at [start]. */
        default boolean same(int pid, long start) {
            try { Identity now = identity(pid); return now != null && now.start == start && now.state != 'Z'; }
            catch (IOException unknown) { return true; } // unknown is not "gone": never discard a maybe-live child
        }
        /** Other live members of session [sid] whose leader started at [leaderStart]; see {@link TurnProcesses#sessionMembers}. */
        List<Integer> sessionMembers(int sid, long leaderStart);
        /** Signals [pid]; a negative pid is a process group. */
        void kill(int pid, int signal);
        long usableSpace(File dir);
        /** Moves [pid] out of the broker's process cgroup; the new cgroup path(s), or "" when not done. */
        default String escapeCgroup(int pid) { return ""; }
    }

    private final File root;
    private final Platform platform;
    private final AgyAcpRuntime.Launcher fallback;
    /** Below this much free space no journal is started (the child would lose frames on a full disk). */
    long minFreeBytes = 32L * 1024 * 1024;
    /** A journal past this size is rotated: the runtime retires the child once no turn uses it. */
    long rotateBytes = 64L * 1024 * 1024;
    /** How long a start waits for the child to report its pid. */
    long startWaitMillis = 3_000;
    /** The last start that fell back to pipes, for diagnostics; empty while detached starts work. */
    volatile String lastFallback = "";

    TurnChildren(File root, Platform platform, AgyAcpRuntime.Launcher fallback) {
        this.root = root;
        this.platform = platform;
        this.fallback = fallback;
    }

    File root() { return root; }

    /** The runtime's launcher: detached when possible, otherwise the fallback (pipes), logged. */
    @Override public AgyAcpRuntime.Agent start(List<String> command, Map<String, String> env, File cwd) throws IOException {
        try {
            return spawn("agy-acp", command, env, cwd);
        } catch (IOException detachedUnavailable) {
            lastFallback = detachedUnavailable.getMessage() == null ? detachedUnavailable.getClass().getSimpleName() : detachedUnavailable.getMessage();
            System.err.println("turn child: detached start unavailable (" + lastFallback + "); using pipes");
            if (fallback == null) throw detachedUnavailable;
            return fallback.start(command, env, cwd);
        }
    }

    TurnChild spawn(String kind, List<String> argv, Map<String, String> env) throws IOException { return spawn(kind, argv, env, null); }

    TurnChild spawn(String kind, List<String> argv, Map<String, String> env, File cwd) throws IOException {
        if (argv == null || argv.isEmpty()) throw new IOException("TURN_CHILD_NO_COMMAND");
        if (!root.isDirectory() && !root.mkdirs()) throw new IOException("TURN_CHILD_ROOT_UNAVAILABLE");
        if (platform.usableSpace(root) < minFreeBytes) throw new IOException("TURN_CHILD_LOW_SPACE");
        String id = Long.toString(System.currentTimeMillis(), 36) + "-" + UUID.randomUUID().toString().substring(0, 8);
        File dir = new File(root, id);
        if (!dir.mkdir()) throw new IOException("TURN_CHILD_DIR_UNAVAILABLE");
        ownerOnly(dir);
        Process starter = null;
        try {
            platform.mkfifo(new File(dir, TurnChild.FIFO));
            Files.write(new File(dir, TurnChild.JOURNAL).toPath(), new byte[0]);
            Files.write(new File(dir, TurnChild.ERRORS).toPath(), new byte[0]);
            List<String> command = new ArrayList<>(platform.detach());
            command.add(platform.shell());
            command.add("-c");
            command.add(SCRIPT);
            command.add("sh");
            command.add(dir.getAbsolutePath());
            command.addAll(argv);
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.environment().clear();
            if (env != null) builder.environment().putAll(env);
            if (cwd != null && cwd.isDirectory()) builder.directory(cwd);
            File nothing = new File("/dev/null");
            builder.redirectInput(ProcessBuilder.Redirect.from(nothing));
            builder.redirectOutput(ProcessBuilder.Redirect.appendTo(new File(dir, TurnChild.ERRORS)));
            builder.redirectError(ProcessBuilder.Redirect.appendTo(new File(dir, TurnChild.ERRORS)));
            starter = builder.start();
            int pid = awaitPid(dir, starter);
            Identity identity = platform.identity(pid);
            if (identity == null) throw new IOException("TURN_CHILD_EXITED_AT_START");
            // setsid that did not give the child its own session would leave it in the broker's.
            if (identity.sid != pid) { platform.kill(pid, TurnChild.SIGKILL); throw new IOException("TURN_CHILD_NOT_DETACHED"); }
            String cgroup = "";
            try { cgroup = platform.escapeCgroup(pid); } catch (Exception unavailable) { cgroup = ""; }
            JSONObject meta = new JSONObject().put("schema", SCHEMA).put("childId", id).put("kind", kind == null ? "" : kind)
                    .put("pid", pid).put("startTicks", identity.start).put("sid", identity.sid)
                    .put("argvDigest", digest(argv)).put("createdAtMs", System.currentTimeMillis()).put("cgroup", cgroup);
            TurnChild.writeAtomically(new File(dir, TurnChild.META), meta.toString());
            return new TurnChild(this, dir, meta);
        } catch (Exception failure) {
            if (starter != null) starter.destroyForcibly();
            File pidFile = new File(dir, "pid");
            try { if (pidFile.isFile()) platform.kill(Integer.parseInt(TurnChild.read(pidFile).trim()), TurnChild.SIGKILL); } catch (Exception ignored) { }
            deleteTree(dir);
            if (failure instanceof IOException) throw (IOException) failure;
            throw new IOException("TURN_CHILD_START_FAILED", failure);
        }
    }

    private int awaitPid(File dir, Process starter) throws IOException {
        File pidFile = new File(dir, "pid");
        long until = System.nanoTime() + startWaitMillis * 1_000_000L;
        while (System.nanoTime() < until) {
            if (pidFile.isFile()) {
                try { int pid = Integer.parseInt(TurnChild.read(pidFile).trim()); if (pid > 1) return pid; }
                catch (NumberFormatException partial) { /* mv is atomic; read again */ }
            }
            if (!starter.isAlive() && !pidFile.isFile()) throw new IOException("TURN_CHILD_START_FAILED");
            try { Thread.sleep(2); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException("TURN_CHILD_START_FAILED"); }
        }
        throw new IOException("TURN_CHILD_START_TIMEOUT");
    }

    /**
     * Broker start: the children a previous broker left. A live one (pid and start time both match) is
     * returned to be re-attached; a dead one is returned only while it still holds turn records, so its
     * journal can be read to the end and its turns closed; any other directory is removed. Called before
     * this broker starts any child.
     */
    List<TurnChild> adoptable() {
        List<TurnChild> found = new ArrayList<>();
        File[] dirs = root.listFiles(File::isDirectory);
        if (dirs == null) return found;
        java.util.Arrays.sort(dirs);
        for (File dir : dirs) {
            TurnChild child;
            try { child = new TurnChild(this, dir, new JSONObject(TurnChild.read(new File(dir, TurnChild.META)))); }
            catch (Exception unreadable) {
                // A start that never finished (no meta) or a damaged record: nothing can be resumed from it.
                deleteTree(dir);
                continue;
            }
            if (child.alive() || child.hasRecords("turn-")) found.add(child);
            else discard(child);
        }
        return found;
    }

    /** Ends [child] (its whole session) and removes its directory once it is gone. */
    void reap(TurnChild child, String reason) {
        System.err.println("turn child " + child.id + ": reaped (" + reason + ")");
        child.kill();
    }

    // ---- used by TurnChild -----------------------------------------------------------------------

    boolean same(int pid, long start) { return platform.same(pid, start); }

    /**
     * Signals [child]'s session, only while the child itself is confirmed to be that process: the group
     * (it leads one after setsid), then members that moved to a group of their own, then the child.
     */
    void signal(TurnChild child, int signal) {
        if (!platform.same(child.pid, child.startTicks)) return;
        if (child.sid == child.pid) {
            platform.kill(-child.pid, signal);
            for (int member : platform.sessionMembers(child.pid, child.startTicks)) platform.kill(member, signal);
        }
        platform.kill(child.pid, signal);
    }

    /** Removes a gone child's directory and its own process cgroup. */
    void discard(TurnChild child) {
        try {
            JSONObject meta = new JSONObject(TurnChild.read(new File(child.dir, TurnChild.META)));
            for (String cgroup : meta.optString("cgroup").split(":")) if (!cgroup.isEmpty()) new File(cgroup).delete();
        } catch (Exception ignored) { }
        deleteTree(child.dir);
    }

    // ---- helpers ---------------------------------------------------------------------------------

    static String digest(List<String> argv) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            for (String part : argv) { sha.update(part.getBytes(StandardCharsets.UTF_8)); sha.update((byte) 0); }
            StringBuilder hex = new StringBuilder();
            for (byte b : sha.digest()) hex.append(String.format("%02x", b & 0xff));
            return hex.toString();
        } catch (Exception unavailable) {
            return "";
        }
    }

    private static void ownerOnly(File dir) {
        dir.setReadable(false, false); dir.setWritable(false, false); dir.setExecutable(false, false);
        dir.setReadable(true, true); dir.setWritable(true, true); dir.setExecutable(true, true);
    }

    static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) {
            if (Files.isSymbolicLink(child.toPath())) child.delete(); else deleteTree(child);
        }
        file.delete();
    }

    /**
     * A service's process cgroup: {@code [<prefix>]/uid_<uid>/pid_<pid>}. The prefix is empty up to Android 16
     * ({@code /uid_0/pid_N}) and {@code /system} on Android 17 ({@code /system/uid_0/pid_N}); any prefix of
     * plain path segments is accepted, never one with "..". Groups: prefix (with its trailing '/'), uid, pid.
     */
    static final java.util.regex.Pattern SERVICE_CGROUP =
            java.util.regex.Pattern.compile("^/((?:(?!\\.\\.?/)[A-Za-z0-9_.@:-]+/)*)uid_([0-9]+)/pid_([0-9]+)$");

    /**
     * Moves [pid] into a process cgroup of its own beside the broker's. Android's init stops a service
     * (and reaps a crashed one) by killing every process in {@code [<prefix>/]uid_<uid>/pid_<servicePid>}
     * ({@link #SERVICE_CGROUP}); the child's {@code pid_<pid>} is made in the same {@code uid_<uid>}. A child
     * still in there would die with the broker no matter its session. [selfCgroup] is the broker's
     * {@code /proc/self/cgroup}; [v2Root] and [v1Root] are where the unified and the legacy hierarchies are
     * mounted ({@code /sys/fs/cgroup}, {@code /acct}). Returns the cgroup paths joined by ':' ("" when none).
     */
    static String escapeCgroup(String selfCgroup, int pid, File v2Root, File v1Root) {
        List<String> moved = new ArrayList<>();
        if (selfCgroup == null) return "";
        for (String line : selfCgroup.split("\n")) {
            String[] parts = line.trim().split(":", 3);
            if (parts.length != 3) continue;
            java.util.regex.Matcher m = SERVICE_CGROUP.matcher(parts[2]);
            if (!m.matches()) continue;
            File base = parts[0].equals("0") && parts[1].isEmpty() ? v2Root : v1Root;
            if (base == null) continue;
            // Same parent as the broker's own pid_ directory: "/uid_0" on Android ≤ 16, "/system/uid_0" on 17.
            File target = new File(base, m.group(1) + "uid_" + m.group(2) + "/pid_" + pid);
            String path = target.getAbsolutePath();
            if (moved.contains(path)) continue;
            try {
                if (!target.isDirectory() && !target.mkdirs()) continue;
                Files.write(new File(target, "cgroup.procs").toPath(), (pid + "\n").getBytes(StandardCharsets.UTF_8));
                moved.add(path);
            } catch (Exception refused) {
                target.delete();
            }
        }
        return String.join(":", moved);
    }

    // ---- Android ---------------------------------------------------------------------------------

    private static volatile Platform device;

    /** The device platform (loaded only on the device: it links android.system.Os). */
    static Platform android() {
        if (device == null) device = new AndroidPlatform();
        return device;
    }

    private static final class AndroidPlatform implements Platform {
        private final File proc = new File("/proc");
        @Override public void mkfifo(File fifo) throws IOException {
            try { android.system.Os.mkfifo(fifo.getAbsolutePath(), 0600); }
            catch (Exception e) { throw new IOException("TURN_CHILD_NO_FIFO", e); }
        }
        @Override public List<String> detach() {
            if (!new File("/system/bin/setsid").canExecute()) throw new IllegalStateException("TURN_CHILD_NO_SETSID");
            return List.of("/system/bin/setsid");
        }
        @Override public String shell() { return "/system/bin/sh"; }
        @Override public Identity identity(int pid) throws IOException {
            long[] stat = TurnProcesses.sessionStat(proc, pid);
            if (stat == null) {
                if (!new File(proc, Integer.toString(pid)).exists()) return null;
                throw new IOException("TURN_CHILD_IDENTITY_UNREADABLE");
            }
            if (stat[3] == 'Z') return null;
            return new Identity(pid, (int) stat[0], stat[2], (char) stat[3]);
        }
        @Override public List<Integer> sessionMembers(int sid, long leaderStart) { return TurnProcesses.sessionMembers(proc, sid, leaderStart); }
        @Override public void kill(int pid, int signal) {
            try { android.system.Os.kill(pid, signal); } catch (Exception gone) { }
        }
        @Override public long usableSpace(File dir) { return dir.getUsableSpace(); }
        @Override public String escapeCgroup(int pid) {
            try {
                String self = new String(Files.readAllBytes(new File(proc, "self/cgroup").toPath()), StandardCharsets.UTF_8);
                return TurnChildren.escapeCgroup(self, pid, new File("/sys/fs/cgroup"), new File("/acct"));
            } catch (Exception unavailable) {
                return "";
            }
        }
    }
}
