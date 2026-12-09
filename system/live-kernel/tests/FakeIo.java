// SPDX-License-Identifier: Apache-2.0
import com.haipro.live.policy.PolicyHost;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** In-memory {@link PolicyHost.Io} with a manual clock and a manual scheduler. */
class FakeIo implements PolicyHost.Io {
    final Map<String, byte[]> files = new LinkedHashMap<>();
    final Set<String> unreadable = new HashSet<>();
    final List<String> logs = new ArrayList<>();
    private final List<Object[]> tasks = new ArrayList<>();
    long nowMs = 1_796_840_000_000L;
    long nanos = 1_000_000_000L;
    int writes;

    void put(String name, byte[] bytes) { files.put(name, bytes.clone()); }
    String text(String name) { byte[] b = files.get(name); return b == null ? null : new String(b, java.nio.charset.StandardCharsets.UTF_8); }

    @Override public byte[] readBounded(String name, int max) throws IOException {
        if (unreadable.contains(name)) throw new IOException("symlink refused: " + name);
        byte[] b = files.get(name);
        if (b == null) throw new FileNotFoundException(name);
        return b.length > max + 1 ? Arrays.copyOf(b, max + 1) : b.clone();
    }

    @Override public void writeAtomic(String name, byte[] bytes) { writes++; files.put(name, bytes.clone()); }
    @Override public void delete(String name) { files.remove(name); }
    @Override public long nowNanos() { return nanos += 137_000; }
    @Override public long nowWallMs() { return nowMs; }
    @Override public void log(String line) { logs.add(line); }
    @Override public void schedule(long delayMs, Runnable task) { tasks.add(new Object[] {nowMs + delayMs, task}); }

    /** Advances the clock, running every task that falls due, in due order. */
    void advance(long ms) {
        long end = nowMs + ms;
        while (true) {
            Object[] next = null;
            for (Object[] t : tasks) if ((Long) t[0] <= end && (next == null || (Long) t[0] < (Long) next[0])) next = t;
            if (next == null) break;
            tasks.remove(next);
            nowMs = Math.max(nowMs, (Long) next[0]);
            ((Runnable) next[1]).run();
        }
        nowMs = end;
    }

    int pending() { return tasks.size(); }
}
