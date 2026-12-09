package org.agentos.lab;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Removes finished task directories from {@code runtime/tasks}, so the queue holds what is live plus a bounded
 * history instead of every task the phone ever ran.
 *
 * <p>Most directories are {@code agent_control} calls: every conversation list refresh, {@code account/read},
 * {@code thread/read}, mark-read and HaiPro {@code sessions/*} call is a task whose caller reads
 * {@code response.json} within 40 s and never looks again. Nothing removed them, so a phone in daily use
 * collected thousands, and every scan pass, control pump and broker start (recursive {@code chown} and
 * {@code restorecon} over the runtime tree) paid for all of them.
 *
 * <p>The policy, applied only to directories whose {@code done} marker is a regular file:
 * <ul>
 *   <li>{@code agent_control}: removed once {@code done} is {@link #CONTROL_GRACE_MS} old;
 *   <li>other tasks (chat turns, event wakes, sends): the newest {@link #KEEP_NEWEST_TURNS} always stay, older
 *       ones are removed once {@code done} is {@link #TURN_RETENTION_MS} old;
 *   <li>never removed: tasks without {@code done} (queued, running, proposals waiting for the user), dining
 *       ride/booking tasks and panel updates (other components audit them by task ID long after), records that
 *       cannot be read, names that are not task IDs, symbolic links, and tasks a lane still holds.
 * </ul>
 *
 * <p>Removal is a {@code rename} of the directory into {@code tasks-pruned} (same file system, atomic), then a
 * delete there that never follows links: a reader sees the whole task or no task, and a link inside a task can
 * never point the delete outside it. Leftovers of an interrupted delete are finished on the next run.
 */
final class TaskRetention {
    static final long CONTROL_GRACE_MS = 10 * 60_000L;
    static final long TURN_RETENTION_MS = 30L * 24 * 60 * 60_000L;
    static final int KEEP_NEWEST_TURNS = 1000;
    /** How often the broker prunes after its start-up run. */
    static final long INTERVAL_MS = 10 * 60_000L;
    static final Pattern TASK_ID = Pattern.compile("[0-9]{1,19}");
    /** Request fields of tasks that other components audit by task ID long after they end. */
    static final Set<String> PROTECTED_FIELDS = Set.of("diningRideKey", "diningBookingKey", "panelUpdate");
    private static final int MAX_REQUEST_BYTES = 2_097_152;

    enum Kind { CONTROL, TURN, KEEP }

    static final class Result {
        int scanned, removed, kept, active;
        @Override public String toString() { return "scanned=" + scanned + " removed=" + removed + " kept=" + kept + " active=" + active; }
    }

    private final Path tasks, trash;
    private final LongSupplier clock;
    private final Predicate<String> inUse;
    private final Consumer<String> removed;
    /** Kinds of finished tasks (a finished request never changes), only for names still present. */
    private final Map<String, Kind> kinds = new HashMap<>();

    TaskRetention(Path tasks, Path trash, LongSupplier clock, Predicate<String> inUse, Consumer<String> removed) {
        this.tasks = tasks;
        this.trash = trash;
        this.clock = clock;
        this.inUse = inUse == null ? name -> false : inUse;
        this.removed = removed == null ? name -> {} : removed;
    }

    /** One pass over the queue. Never throws for a single task; an unreadable queue directory is an error. */
    synchronized Result prune() throws IOException {
        Result result = new Result();
        sweepTrash();
        if (!Files.isDirectory(tasks, LinkOption.NOFOLLOW_LINKS)) return result;
        List<String> names = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(tasks)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (TASK_ID.matcher(name).matches()) names.add(name);
            }
        }
        // Newest first, by numeric value (IDs are clock values; a shorter ID is older).
        names.sort((a, b) -> a.length() != b.length() ? Integer.compare(b.length(), a.length()) : b.compareTo(a));
        kinds.keySet().retainAll(names);
        long now = clock.getAsLong();
        int turns = 0;
        for (String name : names) {
            result.scanned++;
            Path directory = tasks.resolve(name);
            try {
                if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) { result.kept++; continue; }
                Path done = directory.resolve("done");
                BasicFileAttributes marker;
                try { marker = Files.readAttributes(done, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
                catch (NoSuchFileException live) { result.active++; continue; }
                if (!marker.isRegularFile()) { result.kept++; continue; }
                Kind kind = kinds.get(name);
                if (kind == null) { kind = classify(directory); kinds.put(name, kind); }
                long age = now - marker.lastModifiedTime().toMillis();
                boolean expired;
                switch (kind) {
                    case CONTROL: expired = age >= CONTROL_GRACE_MS; break;
                    case TURN: expired = turns++ >= KEEP_NEWEST_TURNS && age >= TURN_RETENTION_MS; break;
                    default: expired = false;
                }
                if (!expired || inUse.test(name)) { result.kept++; continue; }
                remove(name, directory);
                kinds.remove(name);
                removed.accept(name);
                result.removed++;
            } catch (IOException | RuntimeException failure) {
                result.kept++;
                System.err.println("task retention kept " + name + ": " + failure.getClass().getSimpleName());
            }
        }
        return result;
    }

    /** CONTROL for an {@code agent_control} call, TURN for any other task, KEEP when it must stay or cannot be read. */
    static Kind classify(Path directory) {
        try {
            JSONObject request = new JSONObject(readNoFollow(directory.resolve("request.json")));
            for (String field : PROTECTED_FIELDS) if (request.has(field)) return Kind.KEEP;
            return "agent_control".equals(request.optString("kind")) ? Kind.CONTROL : Kind.TURN;
        } catch (Exception unreadable) {
            return Kind.KEEP;
        }
    }

    private static String readNoFollow(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) > 0) {
                out.write(buffer, 0, n);
                if (out.size() > MAX_REQUEST_BYTES) throw new IOException("record too large");
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    private void remove(String name, Path directory) throws IOException {
        Files.createDirectories(trash);
        Path target = trash.resolve(name);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) deleteTree(target);
        // The rename is the removal readers see; the delete below works on a directory nobody looks up any more.
        Files.move(directory, target, StandardCopyOption.ATOMIC_MOVE);
        deleteTree(target);
    }

    /** Finishes deletes a previous run (or broker) left behind. */
    private void sweepTrash() {
        if (!Files.isDirectory(trash, LinkOption.NOFOLLOW_LINKS)) return;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(trash)) {
            for (Path entry : entries) {
                try { deleteTree(entry); }
                catch (IOException failure) { System.err.println("task retention trash: " + failure.getClass().getSimpleName()); }
            }
        } catch (IOException failure) {
            System.err.println("task retention trash: " + failure.getClass().getSimpleName());
        }
    }

    /** Deletes [root] without following any link: a link is removed itself, never what it points to. */
    static void deleteTree(Path root) throws IOException {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) { Files.deleteIfExists(root); return; }
        // walkFileTree does not follow links by default: a link to a directory is visited as a file and unlinked.
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                if (error != null) throw error;
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
