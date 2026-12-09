// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.shell;

import android.os.FileObserver;
import com.haipro.live.policy.PolicyHost;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * {@link PolicyHost.Io} over one shell process's {@code live_policy/} directory, plus the {@link FileObserver} that
 * feeds the host (spec §1.5). The Java twin of TakuAgent's {@code AndroidPolicyDirectory} (A2), kept in Java so the
 * same file builds in SystemUI and Launcher3 and in the JDK host tests. Same hardening:
 *
 * <ul>
 *   <li>Names are relative ({@code <id>.json}, {@code .last_good/…}, {@code .status/…}, {@code .quarantine}): at most
 *       two segments of {@code [A-Za-z0-9._-]}, never {@code .}/{@code ..}; anything else is an {@link IOException}.</li>
 *   <li>No symbolic links anywhere: every component from the root down is checked on every call (a directory
 *       swapped for a link after start-up is refused too) and the final open uses {@code NOFOLLOW_LINKS}. Only
 *       regular files are read.</li>
 *   <li>Reads are bounded to {@code max + 1} bytes.</li>
 *   <li>Writes are atomic: {@code .<name>.tmp} created exclusively (a planted link is deleted, never followed), fsync,
 *       rename over the target.</li>
 * </ul>
 *
 * Traces stay in memory ({@link PolicyHost.Io#openTrace}'s default): the shell ports are {@code decision} and
 * {@code params} tables, which never dispatch, so nothing is mapped. {@link #schedule} runs on one daemon thread;
 * file events arrive on the platform's FileObserver thread. Neither is a UI thread.
 */
public final class ShellPolicyDirectory implements PolicyHost.Io {
    public static final List<String> SUBDIRS = Arrays.asList(".last_good", ".status", ".trace");
    /** Renamed in (the bus), written in place (by hand), renamed away or deleted ({@code policy/reset}). */
    public static final int WATCH_MASK =
        FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO | FileObserver.MOVED_FROM | FileObserver.DELETE;
    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9._-]{1,128}");

    public final File root;
    private final Path rootPath;
    private final ScheduledExecutorService scheduler;
    private final Consumer<String> logger;

    public ShellPolicyDirectory(File root, Consumer<String> logger) {
        this(root, defaultScheduler(), logger);
    }

    public ShellPolicyDirectory(File root, ScheduledExecutorService scheduler, Consumer<String> logger) {
        this.root = root;
        this.rootPath = root.toPath();
        this.scheduler = scheduler;
        this.logger = logger;
    }

    public static ScheduledExecutorService defaultScheduler() {
        return Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "live-policy");
            t.setDaemon(true);
            return t;
        });
    }

    /** Creates the directory and its sub-directories. Refuses a root that is a symbolic link. */
    public void prepare() throws IOException {
        if (Files.isSymbolicLink(rootPath)) throw new IOException(rootPath + " is a symbolic link");
        if (!Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(rootPath);
        for (String dir : SUBDIRS) ensureDir(rootPath.resolve(dir));
    }

    @Override
    public byte[] readBounded(String name, int max) throws IOException {
        Path path = resolve(name);
        refuseLinks(path);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) throw new FileNotFoundException(name);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException(name + " is not a regular file");
        HashSet<OpenOption> options = new HashSet<>(Arrays.asList(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
        SeekableByteChannel channel;
        try {
            channel = Files.newByteChannel(path, options);
        } catch (NoSuchFileException e) {
            throw new FileNotFoundException(name);
        }
        try (SeekableByteChannel c = channel; InputStream input = Channels.newInputStream(c)) {
            long limit = (long) max + 1;
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(limit, 8192L));
            byte[] chunk = new byte[8192];
            long total = 0;
            while (total < limit) {
                int n = input.read(chunk, 0, (int) Math.min(chunk.length, limit - total));
                if (n < 0) break;
                out.write(chunk, 0, n);
                total += n;
            }
            return out.toByteArray();
        }
    }

    @Override
    public void writeAtomic(String name, byte[] bytes) throws IOException {
        Path target = resolve(name);
        Path parent = target.getParent();
        if (!parent.equals(rootPath)) ensureDir(parent);
        refuseLinks(parent);
        Path tmp = parent.resolve("." + target.getFileName() + ".tmp");
        Files.deleteIfExists(tmp); // removes a stale file or a planted link itself, never what it points to
        try {
            try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // the original failure is the one that matters
            }
            throw e;
        }
    }

    @Override
    public void delete(String name) {
        try {
            Path path = resolve(name);
            refuseLinks(path.getParent());
            Files.deleteIfExists(path);
        } catch (IOException e) {
            log("cannot delete " + name + ": " + e);
        }
    }

    @Override
    public long nowNanos() {
        return System.nanoTime();
    }

    @Override
    public void log(String line) {
        logger.accept(line);
    }

    @Override
    public void schedule(long delayMs, Runnable task) {
        scheduler.schedule(() -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                log("scheduled policy task failed: " + e);
            }
        }, Math.max(0L, delayMs), TimeUnit.MILLISECONDS);
    }

    /** Runs {@code task} on the scheduler thread now. */
    public void execute(Runnable task) {
        schedule(0, task);
    }

    /**
     * Starts watching the root and forwards each file name to {@code onName}. The caller keeps the returned observer
     * referenced: a collected FileObserver stops watching.
     */
    @SuppressWarnings("deprecation") // the File constructor needs API 29; this one works everywhere
    public FileObserver watch(Consumer<String> onName) {
        FileObserver observer = new FileObserver(root.getPath(), WATCH_MASK) {
            @Override
            public void onEvent(int event, String path) {
                if (path == null) return;
                try {
                    onName.accept(path);
                } catch (RuntimeException e) {
                    log("policy file event " + path + " failed: " + e);
                }
            }
        };
        observer.startWatching();
        return observer;
    }

    Path resolve(String name) throws IOException {
        if (name == null || name.isEmpty()) throw new IOException("bad policy file name: " + name);
        String[] parts = name.split("/", -1);
        if (parts.length > 2) throw new IOException("bad policy file name: " + name);
        for (String part : parts) {
            if (!SEGMENT.matcher(part).matches() || part.equals(".") || part.equals("..")) {
                throw new IOException("bad policy file name: " + name);
            }
        }
        return rootPath.resolve(name);
    }

    /** Every component from the root down to {@code path} (inclusive) must not be a symbolic link. */
    private void refuseLinks(Path path) throws IOException {
        for (Path p = path; p != null; p = p.getParent()) {
            if (Files.isSymbolicLink(p)) {
                String rel = rootPath.relativize(p).toString();
                throw new IOException("symbolic link refused: " + (rel.isEmpty() ? "." : rel));
            }
            if (p.equals(rootPath)) return;
        }
        throw new IOException(path + " is outside " + rootPath);
    }

    private void ensureDir(Path dir) throws IOException {
        refuseLinks(dir);
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) throw new IOException(dir + " is not a directory");
            Files.createDirectory(dir);
        }
    }
}
