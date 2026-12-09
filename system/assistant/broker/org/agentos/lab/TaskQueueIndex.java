package org.agentos.lab;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The live part of the task queue ({@code runtime/tasks}): directories that are {@code ready} and not
 * {@code done}, oldest first. The scan loop asks for it every pass (as often as every 150 ms) and its control
 * pumps every 100 ms while a turn runs on the loop, so its cost must not grow with history.
 *
 * <p>{@code done} is final: nothing removes it, so a directory seen with it is remembered in {@link #terminal}
 * and costs a set lookup on later passes instead of two {@code stat}s and the {@link File} objects behind
 * them. Before this, every pass built a {@code File} per directory, stat-ed each one two or three times and
 * sorted them all by {@link File#getName()} (a fresh substring per comparison): with ~4,000 finished
 * directories that was megabytes of garbage per pass and a large GC every few seconds on the device.
 *
 * <p>Task names are millisecond clock values and are never reused once a task is gone, so a name stays
 * terminal; {@link TaskRetention} calls {@link #forget} for what it removes, and names that disappeared any
 * other way are dropped once the set outgrows the listing.
 */
final class TaskQueueIndex {
    private final File tasks;
    private final Set<String> terminal = ConcurrentHashMap.newKeySet();

    TaskQueueIndex(File tasks) { this.tasks = tasks; }

    /**
     * The directories that are {@code ready} and not {@code done}, sorted by name (oldest first). A snapshot:
     * callers that run work between entries re-check {@code done} before each one, as the scan always did.
     */
    List<File> pending() {
        String[] names = tasks.list();
        if (names == null) return List.of();
        if (terminal.size() > names.length) terminal.retainAll(new HashSet<>(Arrays.asList(names)));
        ArrayList<String> open = new ArrayList<>();
        for (String name : names) {
            if (terminal.contains(name)) continue;
            File directory = new File(tasks, name);
            if (new File(directory, "done").exists()) { terminal.add(name); continue; }
            if (new File(directory, "ready").exists()) open.add(name);
        }
        open.sort(null);
        ArrayList<File> out = new ArrayList<>(open.size());
        for (String name : open) out.add(new File(tasks, name));
        return out;
    }

    /** True when [name] is known to be finished (test and diagnostics helper). */
    boolean knownTerminal(String name) { return terminal.contains(name); }

    /** Number of finished names remembered (bounded by the directory listing). */
    int terminalCount() { return terminal.size(); }

    /** [name] no longer exists in the queue (removed by {@link TaskRetention}). */
    void forget(String name) { terminal.remove(name); }
}
