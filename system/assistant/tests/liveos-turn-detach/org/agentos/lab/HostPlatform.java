package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * {@link TurnChildren.Platform} on a development host (macOS or Linux): real processes, a real FIFO,
 * perl's {@code POSIX::setsid} for the new session, {@link ProcessHandle} for identity (its start
 * instant is the "start ticks") and {@code ps} for the process group (equal to the session after setsid).
 */
final class HostPlatform implements TurnChildren.Platform {
    long usable = -1;

    @Override public void mkfifo(File fifo) throws IOException {
        if (run("mkfifo", "-m", "600", fifo.getAbsolutePath()) != 0) throw new IOException("TURN_CHILD_NO_FIFO");
    }

    @Override public List<String> detach() {
        return List.of("/usr/bin/perl", "-e", "use POSIX (); POSIX::setsid() or exit 96; exec @ARGV or exit 97;");
    }

    @Override public String shell() { return "/bin/sh"; }

    @Override public TurnChildren.Identity identity(int pid) throws IOException {
        Optional<ProcessHandle> handle = ProcessHandle.of(pid);
        if (handle.isEmpty() || !handle.get().isAlive()) return null;
        long start = handle.get().info().startInstant().map(java.time.Instant::toEpochMilli).orElse(-1L);
        int pgid = -1;
        String out = output("ps", "-o", "pgid=", "-p", Integer.toString(pid)).trim();
        if (!out.isEmpty()) pgid = Integer.parseInt(out);
        return new TurnChildren.Identity(pid, pgid, start, 'S');
    }

    @Override public boolean same(int pid, long start) {
        return ProcessHandle.of(pid).map(h -> h.isAlive() && h.info().startInstant().map(java.time.Instant::toEpochMilli).orElse(-2L) == start).orElse(false);
    }

    @Override public List<Integer> sessionMembers(int sid, long leaderStart) {
        List<Integer> members = new ArrayList<>();
        if (!same(sid, leaderStart)) return members;
        try {
            for (String line : output("ps", "-A", "-o", "pid=,pgid=").split("\n")) {
                String[] f = line.trim().split("\\s+");
                if (f.length == 2 && Integer.parseInt(f[1]) == sid && Integer.parseInt(f[0]) != sid) members.add(Integer.parseInt(f[0]));
            }
        } catch (Exception unreadable) { members.clear(); }
        return members;
    }

    @Override public void kill(int pid, int signal) {
        try { run("/bin/kill", "-" + signal, "--", Integer.toString(pid)); } catch (IOException gone) { }
    }

    @Override public long usableSpace(File dir) { return usable >= 0 ? usable : dir.getUsableSpace(); }

    static int run(String... command) throws IOException {
        Process p = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        try { return p.waitFor(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(e); }
    }

    static String output(String... command) throws IOException {
        Process p = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        byte[] out = p.getInputStream().readAllBytes();
        try { p.waitFor(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return new String(out, StandardCharsets.UTF_8);
    }
}
