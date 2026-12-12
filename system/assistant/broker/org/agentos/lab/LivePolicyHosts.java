// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import com.haipro.live.policy.MiniJson;
import com.haipro.live.policy.ParamsView;
import com.haipro.live.policy.PolicyHost;
import com.haipro.live.policy.PolicyParser;
import com.haipro.live.policy.PolicyRejected;
import com.haipro.live.policy.PolicyReplay;
import com.haipro.live.policy.PolicySlot;
import com.haipro.live.policy.PolicyTable;
import com.haipro.live.policy.PolicyTrace;
import com.haipro.live.policy.PortSpec;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * The hosts the Live Policy Bus delivers to (spec §1.6), and how: {@code haipro.policy-hosts/1} registry parsing,
 * the three transports and the file primitives under them.
 *
 * <ul>
 *   <li>{@code file}: the table lands in an app's own {@code live_policy/} directory as a temporary dot-file that
 *       gets the directory's owner and SELinux label, then one rename. The host's {@code FileObserver} sees one
 *       {@code MOVED_TO} and runs {@link PolicyHost#onFileEvent}; its receipt comes back through
 *       {@code .status/<id>.json}. Before writing, the directory must be a real directory (not a symbolic link),
 *       owned by the same non-root uid as its parent; after the rename it must still be the same inode, or the file
 *       is removed again ({@code POLICY_HOST_DIR_CHANGED}). On the phone the writes go through
 *       {@code android.system.Os} in this process (no child process); on a JVM through {@code java.nio}.</li>
 *   <li>{@code sysprop}: a {@code params} table becomes {@code <prefix><id without "system.">.<param>} properties,
 *       written, read back and restored on any mismatch. The bus keeps what it wrote in {@code sysprop/<id>.json}
 *       next to its truth; that file is the receipt.</li>
 *   <li>{@code inproc}: a {@link PolicyHost} inside the broker over {@code <policy>/inproc/}; delivery is a file
 *       write plus a direct {@link PolicyHost#onFileEvent}, so the receipt is there when delivery returns.</li>
 * </ul>
 *
 * Every transport answers with plain maps (the kernel's {@link MiniJson} shapes), never {@code org.json}: under
 * {@code android.jar} {@code JSONException} is a checked exception, and nothing here needs it.
 */
final class LivePolicyHosts {
    static final String SCHEMA = "haipro.policy-hosts/1";
    static final String FILE = "file", SYSPROP = "sysprop", INPROC = "inproc";
    static final int MAX_HOSTS = 16, MAX_RECEIPT_BYTES = 64 * 1024;
    static final int MAX_TRACE_BYTES = PolicyTrace.HEADER_BYTES + PolicyTrace.MAX_CAPACITY * PolicyTrace.RECORD_BYTES;
    static final Pattern HOST_ID = Pattern.compile("[a-z][a-z0-9_]{0,31}");
    static final Pattern PACKAGE = Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+");
    static final Pattern PROP_PREFIX = Pattern.compile("persist\\.haipro\\.[a-z0-9_.]*\\.");
    static final Pattern PROP_VALUE = Pattern.compile("[\\x20-\\x7e]{0,91}");

    // Delivery states a caller sees per host.
    static final String DELIVERED = "delivered", PENDING = "pending", FAILED = "failed", APPLIED = PolicyHost.APPLIED,
        REJECTED = PolicyHost.REJECTED, RESET = PolicyHost.RESET;
    // Bus codes for transport problems (never thrown at the caller of policy/put; they go in hosts.<id>.code).
    static final String DIR_MISSING = "POLICY_HOST_DIR_MISSING", DIR_UNSAFE = "POLICY_HOST_DIR_UNSAFE",
        DIR_CHANGED = "POLICY_HOST_DIR_CHANGED", DELIVERY_FAILED = "POLICY_DELIVERY_FAILED",
        RECEIPT_UNREADABLE = "POLICY_RECEIPT_UNREADABLE", SYSPROP_READBACK = "POLICY_SYSPROP_READBACK",
        SYSPROP_VALUE = "POLICY_SYSPROP_VALUE", TRANSPORT_UNSUPPORTED = "POLICY_TRANSPORT_UNSUPPORTED",
        TRACE_UNAVAILABLE = "POLICY_TRACE_UNAVAILABLE";

    private LivePolicyHosts() {}

    // ---- registry -------------------------------------------------------------------------------------------------

    /** One {@code hosts[]} entry. */
    static final class Config {
        final String id, transport, packageName, dir, prefix;

        Config(String id, String transport, String packageName, String dir, String prefix) {
            this.id = id; this.transport = transport; this.packageName = packageName; this.dir = dir; this.prefix = prefix;
        }
    }

    /** The registry the spec writes down; used when {@code hosts.json} is absent or unusable. */
    static List<Config> defaults() {
        List<Config> out = new ArrayList<>();
        out.add(new Config("agent", FILE, "org.agentos.agent", "/data/user/0/org.agentos.agent/files/live_policy", null));
        out.add(new Config("systemui", FILE, "com.android.systemui", "/data/user_de/0/com.android.systemui/files/live_policy", null));
        out.add(new Config("launcher", FILE, "com.android.launcher3", "/data/user/0/com.android.launcher3/files/live_policy", null));
        out.add(new Config("system_server", SYSPROP, null, null, "persist.haipro.policy."));
        out.add(new Config("broker", INPROC, null, null, null));
        return out;
    }

    /** Parses {@code haipro.policy-hosts/1} strictly (unknown keys refused). */
    @SuppressWarnings("unchecked")
    static List<Config> parse(byte[] utf8) throws PolicyRejected {
        Object parsed = MiniJson.parse(utf8, MAX_RECEIPT_BYTES);
        if (!(parsed instanceof Map)) throw new PolicyRejected(PolicyRejected.JSON_INVALID, "hosts.json is not an object");
        Map<String, Object> root = (Map<String, Object>) parsed;
        if (!SCHEMA.equals(root.get("schema"))) throw new PolicyRejected(PolicyRejected.SCHEMA_UNSUPPORTED, "schema must be " + SCHEMA);
        for (String k : root.keySet()) if (!k.equals("schema") && !k.equals("hosts")) throw new PolicyRejected(PolicyRejected.FIELD_UNKNOWN, "$." + k);
        if (!(root.get("hosts") instanceof List)) throw new PolicyRejected(PolicyRejected.JSON_INVALID, "$.hosts must be a list");
        List<Object> hosts = (List<Object>) root.get("hosts");
        if (hosts.size() > MAX_HOSTS) throw new PolicyRejected(PolicyRejected.LIMIT, "more than " + MAX_HOSTS + " hosts");
        List<Config> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int i = 0; i < hosts.size(); i++) {
            String path = "$.hosts[" + i + "]";
            if (!(hosts.get(i) instanceof Map)) throw new PolicyRejected(PolicyRejected.JSON_INVALID, path + " must be an object");
            Map<String, Object> h = (Map<String, Object>) hosts.get(i);
            String id = text(h, "id", path), transport = text(h, "transport", path);
            if (id == null || !HOST_ID.matcher(id).matches()) throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + ".id");
            if (!seen.add(id)) throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + ".id repeats " + id);
            String pkg = null, dir = null, prefix = null;
            if (FILE.equals(transport)) {
                only(h, path, "id", "transport", "package", "dir");
                pkg = text(h, "package", path);
                if (pkg != null && !PACKAGE.matcher(pkg).matches()) throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + ".package");
                dir = text(h, "dir", path);
                if (!safeAbsolute(dir)) throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + ".dir must be an absolute, normalized path");
            } else if (SYSPROP.equals(transport)) {
                only(h, path, "id", "transport", "prefix");
                prefix = text(h, "prefix", path);
                if (prefix == null || !PROP_PREFIX.matcher(prefix).matches() || prefix.length() > 64) {
                    throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + ".prefix must look like persist.haipro.policy.");
                }
            } else if (INPROC.equals(transport)) {
                only(h, path, "id", "transport");
            } else {
                throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + ".transport must be file, sysprop or inproc (provider is D2)");
            }
            out.add(new Config(id, transport, pkg, dir, prefix));
        }
        return out;
    }

    private static String text(Map<String, Object> m, String key, String path) throws PolicyRejected {
        Object v = m.get(key);
        if (v == null) return null;
        if (!(v instanceof String)) throw new PolicyRejected(PolicyRejected.JSON_INVALID, path + "." + key + " must be a string");
        return (String) v;
    }

    private static void only(Map<String, Object> m, String path, String... keys) throws PolicyRejected {
        java.util.Set<String> allowed = new java.util.HashSet<>(java.util.Arrays.asList(keys));
        for (String k : m.keySet()) if (!allowed.contains(k)) throw new PolicyRejected(PolicyRejected.FIELD_UNKNOWN, path + "." + k);
    }

    static boolean safeAbsolute(String p) {
        if (p == null || p.length() < 2 || p.length() > 512 || !p.startsWith("/") || p.endsWith("/")) return false;
        for (String part : p.substring(1).split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) return false;
            for (int i = 0; i < part.length(); i++) {
                char c = part.charAt(i);
                if (!(Character.isLetterOrDigit(c) && c < 128) && c != '.' && c != '_' && c != '-' && c != '@' && c != '+') return false;
            }
        }
        return true;
    }

    // ---- file primitives ------------------------------------------------------------------------------------------

    /** What {@link FileOps#lstat} reports; never follows a final symbolic link. */
    static final class Stat {
        final boolean dir, link, regular;
        final int uid, gid, mode;
        final long dev, ino, size;

        Stat(boolean dir, boolean link, boolean regular, int uid, int gid, int mode, long dev, long ino, long size) {
            this.dir = dir; this.link = link; this.regular = regular; this.uid = uid; this.gid = gid; this.mode = mode;
            this.dev = dev; this.ino = ino; this.size = size;
        }

        boolean sameInode(Stat o) {
            return o != null && dev == o.dev && ino == o.ino;
        }
    }

    /**
     * The file operations the bus needs. {@link Jvm} is the host-test and fallback implementation; {@link Android}
     * adds owner and SELinux label through {@code android.system.Os}. Tests subclass {@link Jvm} to fake owners or to
     * swap a directory in the middle of a delivery.
     */
    interface FileOps {
        /** null when absent. */
        Stat lstat(String path) throws IOException;
        /** The SELinux label ({@code security.selinux}), or null where there is none. */
        String label(String path);
        /** Creates {@code path} exclusively without following links, writes {@code bytes}, then owner/mode/label. */
        void createExclusive(String path, byte[] bytes, int uid, int gid, int mode, String label) throws IOException;
        void rename(String from, String to) throws IOException;
        /** Deletes a file or an empty directory; a symbolic link itself, never its target. False when absent. */
        boolean delete(String path);
        /** Reads at most {@code max + 1} bytes; null when absent; refuses a symbolic link (IOException). */
        byte[] readNoFollow(String path, int max) throws IOException;
        /** Names in a directory (no "." / ".."), empty when absent. */
        List<String> list(String dir);
        void mkdirs(String dir) throws IOException;
        /** Temporary file + fsync + rename + directory fsync: survives power loss once it returns. */
        void writeDurable(String path, byte[] bytes) throws IOException;
        /** Temporary file + rename, no fsync (survives a killed process, not power loss). */
        void writeAtomic(String path, byte[] bytes) throws IOException;
        /** Makes a rename or delete in {@code dir} durable. */
        void syncDir(String dir);
        /**
         * Opens {@code dir} without following a final symbolic link (refused with IOException) and pins it: until the
         * handle is closed, {@link DirHandle#path} names that very directory inode, even if the name is swapped for
         * a link or another directory. On Linux that is {@code /proc/self/fd/N}; the JVM fallback returns the path.
         */
        DirHandle openDir(String dir) throws IOException;
    }

    /** A directory pinned by {@link FileOps#openDir}. */
    interface DirHandle extends java.io.Closeable {
        String path();
        Stat stat();
        @Override void close();
    }

    /** The platform's file operations: {@link Android} on ART, {@link Jvm} elsewhere. */
    static FileOps platform() {
        return "Dalvik".equals(System.getProperty("java.vm.name")) ? new Android() : new Jvm();
    }

    static class Jvm implements FileOps {
        @Override public Stat lstat(String path) throws IOException {
            Path p = new File(path).toPath();
            Map<String, Object> a;
            try {
                a = Files.readAttributes(p, "unix:mode,uid,gid,dev,ino,size,isDirectory,isSymbolicLink,isRegularFile", LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException e) {
                return null;
            } catch (UnsupportedOperationException e) {
                java.nio.file.attribute.BasicFileAttributes b;
                try {
                    b = Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                } catch (NoSuchFileException absent) {
                    return null;
                }
                return new Stat(b.isDirectory(), b.isSymbolicLink(), b.isRegularFile(), -1, -1, 0, 0, String.valueOf(b.fileKey()).hashCode(), b.size());
            }
            return new Stat((Boolean) a.get("isDirectory"), (Boolean) a.get("isSymbolicLink"), (Boolean) a.get("isRegularFile"),
                ((Number) a.get("uid")).intValue(), ((Number) a.get("gid")).intValue(), ((Number) a.get("mode")).intValue(),
                ((Number) a.get("dev")).longValue(), ((Number) a.get("ino")).longValue(), ((Number) a.get("size")).longValue());
        }

        @Override public String label(String path) {
            return null;
        }

        @Override public void createExclusive(String path, byte[] bytes, int uid, int gid, int mode, String label) throws IOException {
            Path p = new File(path).toPath();
            try (SeekableByteChannel c = Files.newByteChannel(p, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer b = ByteBuffer.wrap(bytes);
                while (b.hasRemaining()) c.write(b);
            }
            // A non-root test process cannot chown; only change what differs, so a matching owner is a no-op.
            Stat s = lstat(path);
            if (s != null && uid >= 0 && (s.uid != uid || s.gid != gid)) {
                Files.setAttribute(p, "unix:uid", uid, LinkOption.NOFOLLOW_LINKS);
                Files.setAttribute(p, "unix:gid", gid, LinkOption.NOFOLLOW_LINKS);
            }
        }

        @Override public void rename(String from, String to) throws IOException {
            Files.move(new File(from).toPath(), new File(to).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }

        @Override public boolean delete(String path) {
            try {
                return Files.deleteIfExists(new File(path).toPath());
            } catch (IOException e) {
                return false;
            }
        }

        @Override public byte[] readNoFollow(String path, int max) throws IOException {
            Path p = new File(path).toPath();
            Stat s = lstat(path);
            if (s == null) return null;
            if (s.link) throw new IOException("symbolic link: " + path);
            if (!s.regular) throw new IOException("not a regular file: " + path);
            try (SeekableByteChannel c = Files.newByteChannel(p, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer b = ByteBuffer.allocate((int) Math.min((long) max + 1, Math.max(0, c.size()) + 1));
                while (b.hasRemaining()) {
                    if (c.read(b) < 0) break;
                }
                // No flip(): JDK 17 binds it to ByteBuffer's covariant override, which ART lacks.
                return java.util.Arrays.copyOf(b.array(), b.position());
            } catch (NoSuchFileException e) {
                return null;
            }
        }

        @Override public List<String> list(String dir) {
            String[] names = new File(dir).list();
            if (names == null) return Collections.emptyList();
            List<String> out = new ArrayList<>(java.util.Arrays.asList(names));
            Collections.sort(out);
            return out;
        }

        @Override public void mkdirs(String dir) throws IOException {
            Files.createDirectories(new File(dir).toPath());
        }

        @Override public void writeDurable(String path, byte[] bytes) throws IOException {
            write(path, bytes, true);
        }

        @Override public void writeAtomic(String path, byte[] bytes) throws IOException {
            write(path, bytes, false);
        }

        private void write(String path, byte[] bytes, boolean sync) throws IOException {
            File target = new File(path);
            File tmp = new File(target.getParentFile(), "." + target.getName() + "." + nonce() + ".tmp");
            try (FileChannel c = FileChannel.open(tmp.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer b = ByteBuffer.wrap(bytes);
                while (b.hasRemaining()) c.write(b);
                if (sync) c.force(true);
            } catch (IOException | RuntimeException e) {
                delete(tmp.getPath());
                throw e;
            }
            try {
                rename(tmp.getPath(), path);
            } catch (IOException | RuntimeException e) {
                delete(tmp.getPath());
                throw e;
            }
            if (sync) syncDir(target.getParent());
        }

        @Override public void syncDir(String dir) {
            try (FileChannel c = FileChannel.open(new File(dir).toPath(), StandardOpenOption.READ)) {
                c.force(true);
            } catch (IOException | RuntimeException ignored) {
                // Some file systems refuse to open a directory; the rename is still atomic.
            }
        }

        @Override public DirHandle openDir(String dir) throws IOException {
            Stat s = lstat(dir);
            if (s == null) throw new NoSuchFileException(dir);
            if (s.link) throw new IOException(dir + " is a symbolic link");
            if (!s.dir) throw new IOException(dir + " is not a directory");
            return new DirHandle() {
                @Override public String path() { return dir; }
                @Override public Stat stat() { return s; }
                @Override public void close() {}
            };
        }
    }

    /** ART: owner, mode and SELinux label through {@code android.system.Os}, in this process. */
    static final class Android extends Jvm {
        @Override public Stat lstat(String path) throws IOException {
            try {
                android.system.StructStat s = android.system.Os.lstat(path);
                int fmt = s.st_mode & android.system.OsConstants.S_IFMT;
                return new Stat(fmt == android.system.OsConstants.S_IFDIR, fmt == android.system.OsConstants.S_IFLNK,
                    fmt == android.system.OsConstants.S_IFREG, s.st_uid, s.st_gid, s.st_mode & 07777, s.st_dev, s.st_ino, s.st_size);
            } catch (android.system.ErrnoException e) {
                if (e.errno == android.system.OsConstants.ENOENT || e.errno == android.system.OsConstants.ENOTDIR) return null;
                throw new IOException("lstat " + path + ": " + e.getMessage());
            }
        }

        @Override public String label(String path) {
            try {
                byte[] raw = android.system.Os.getxattr(path, "security.selinux");
                int n = raw.length;
                while (n > 0 && raw[n - 1] == 0) n--;
                return n == 0 ? null : new String(raw, 0, n, StandardCharsets.US_ASCII);
            } catch (android.system.ErrnoException | RuntimeException e) {
                return null;
            }
        }

        @Override public void createExclusive(String path, byte[] bytes, int uid, int gid, int mode, String label) throws IOException {
            java.io.FileDescriptor fd;
            int flags = android.system.OsConstants.O_WRONLY | android.system.OsConstants.O_CREAT | android.system.OsConstants.O_EXCL
                | android.system.OsConstants.O_NOFOLLOW | android.system.OsConstants.O_CLOEXEC;
            try {
                fd = android.system.Os.open(path, flags, mode);
            } catch (android.system.ErrnoException e) {
                throw new IOException("open " + path + ": " + e.getMessage());
            }
            try {
                int off = 0;
                while (off < bytes.length) off += android.system.Os.write(fd, bytes, off, bytes.length - off);
                if (uid >= 0) android.system.Os.fchown(fd, uid, gid);
                android.system.Os.fchmod(fd, mode);
                if (label != null) {
                    // Label the open file, not the path: /proc/self/fd/N names this inode even if the name moves.
                    try (android.os.ParcelFileDescriptor dup = android.os.ParcelFileDescriptor.dup(fd)) {
                        android.system.Os.setxattr("/proc/self/fd/" + dup.getFd(), "security.selinux",
                            (label + "\0").getBytes(StandardCharsets.US_ASCII), 0);
                    }
                }
            } catch (android.system.ErrnoException | IOException e) {
                try { android.system.Os.close(fd); } catch (android.system.ErrnoException ignored) { /* closing anyway */ }
                delete(path);
                throw new IOException("write " + path + ": " + e.getMessage());
            }
            try {
                android.system.Os.close(fd);
            } catch (android.system.ErrnoException e) {
                delete(path);
                throw new IOException("close " + path + ": " + e.getMessage());
            }
        }

        @Override public void rename(String from, String to) throws IOException {
            try {
                android.system.Os.rename(from, to);
            } catch (android.system.ErrnoException e) {
                throw new IOException("rename " + from + ": " + e.getMessage());
            }
        }

        @Override public void syncDir(String dir) {
            try {
                java.io.FileDescriptor fd = android.system.Os.open(dir, android.system.OsConstants.O_RDONLY | android.system.OsConstants.O_CLOEXEC, 0);
                try { android.system.Os.fsync(fd); } finally { android.system.Os.close(fd); }
            } catch (android.system.ErrnoException | RuntimeException ignored) {
                // best effort, as on the JVM
            }
        }

        @Override public DirHandle openDir(String dir) throws IOException {
            java.io.FileDescriptor fd;
            try {
                // OsConstants has no O_DIRECTORY: O_NOFOLLOW refuses a link (ELOOP), fstat below refuses a non-directory.
                fd = android.system.Os.open(dir, android.system.OsConstants.O_RDONLY | android.system.OsConstants.O_NOFOLLOW
                    | android.system.OsConstants.O_CLOEXEC, 0);
            } catch (android.system.ErrnoException e) {
                if (e.errno == android.system.OsConstants.ENOENT) throw new NoSuchFileException(dir);
                throw new IOException("open " + dir + ": " + e.getMessage()); // ELOOP: a symbolic link; ENOTDIR
            }
            android.os.ParcelFileDescriptor pinned = null;
            try {
                android.system.StructStat st = android.system.Os.fstat(fd);
                if ((st.st_mode & android.system.OsConstants.S_IFMT) != android.system.OsConstants.S_IFDIR) {
                    throw new IOException(dir + " is not a directory");
                }
                pinned = android.os.ParcelFileDescriptor.dup(fd);
                Stat s = new Stat(true, false, false, st.st_uid, st.st_gid, st.st_mode & 07777, st.st_dev, st.st_ino, st.st_size);
                String path = "/proc/self/fd/" + pinned.getFd();
                android.os.ParcelFileDescriptor keep = pinned;
                return new DirHandle() {
                    @Override public String path() { return path; }
                    @Override public Stat stat() { return s; }
                    @Override public void close() {
                        try { keep.close(); } catch (IOException ignored) { /* closing */ }
                    }
                };
            } catch (android.system.ErrnoException | IOException e) {
                if (pinned != null) try { pinned.close(); } catch (IOException ignored) { /* closing */ }
                throw new IOException("pin " + dir + ": " + e.getMessage());
            } finally {
                try { android.system.Os.close(fd); } catch (android.system.ErrnoException ignored) { /* the dup stays open */ }
            }
        }
    }

    static String nonce() {
        return Long.toHexString(ThreadLocalRandom.current().nextLong() & Long.MAX_VALUE);
    }

    // ---- transports -----------------------------------------------------------------------------------------------

    /** What one delivery did. {@code nanos}/{@code wallMs} mark the moment the table became visible to the host. */
    static final class Delivery {
        final String state, code, detail;
        final long nanos, wallMs;
        /** A receipt the transport already has (sysprop, inproc); null for a file host. */
        final Map<String, Object> receipt;

        Delivery(String state, String code, String detail, long nanos, long wallMs, Map<String, Object> receipt) {
            this.state = state; this.code = code; this.detail = detail; this.nanos = nanos; this.wallMs = wallMs; this.receipt = receipt;
        }

        static Delivery of(String state, String code, String detail) {
            return new Delivery(state, code, detail, System.nanoTime(), System.currentTimeMillis(), null);
        }
    }

    /** A delivered table as the host's inbox holds it now. */
    static final class Inbox {
        final long seq;
        final String digest;
        final boolean unreadable;

        Inbox(long seq, String digest, boolean unreadable) {
            this.seq = seq; this.digest = digest; this.unreadable = unreadable;
        }
    }

    /** One host's delivery channel (spec §5.4). Maps, not JSONObject: see the class comment. */
    interface HostTransport {
        String id();
        String kind();
        /** Temporary file → owner and label → rename (or the transport's equivalent). Never throws for host trouble. */
        Delivery deliver(String tableId, byte[] bytes) throws Exception;
        /** The host's receipt for {@code tableId}: null when there is none; {@code {"state":"unreadable"...}} when torn. */
        Map<String, Object> status(String tableId) throws Exception;
        /** The trace ring's bytes; {@link IOException} with {@link #TRACE_UNAVAILABLE} when the host has none. */
        byte[] trace(String tableId) throws Exception;
        /** Removes the delivered table so the host returns to its built-in one. */
        Delivery reset(String tableId) throws Exception;
        /** What the host's inbox holds for {@code tableId} now, null when nothing; used to reconcile after a crash. */
        Inbox inbox(String tableId);
        /** False while the host has nowhere to receive (its app never ran): the delivery stays pending. */
        boolean reachable();
    }

    /** {@code file}: an app's {@code live_policy/} directory. */
    static class FileTransport implements HostTransport {
        static final int FILE_MODE = 0600;
        final Config config;
        final FileOps ops;
        final Function<String, PortSpec> ports;

        FileTransport(Config config, FileOps ops, Function<String, PortSpec> ports) {
            this.config = config; this.ops = ops; this.ports = ports;
        }

        @Override public String id() { return config.id; }
        @Override public String kind() { return FILE; }

        String dir() { return config.dir; }

        /** Null when the directory is safe to write into; else a Delivery saying why not. */
        Delivery check(Stat dir) throws IOException {
            if (dir == null) return Delivery.of(PENDING, DIR_MISSING, "no " + dir() + " yet (the app has not run)");
            if (dir.link) return Delivery.of(FAILED, DIR_UNSAFE, dir() + " is a symbolic link");
            if (!dir.dir) return Delivery.of(FAILED, DIR_UNSAFE, dir() + " is not a directory");
            Stat parent = ops.lstat(new File(dir()).getParent());
            if (parent == null || !parent.dir) return Delivery.of(FAILED, DIR_UNSAFE, "parent of " + dir() + " is not a directory");
            if (dir.uid == 0 || dir.uid != parent.uid) {
                return Delivery.of(FAILED, DIR_UNSAFE, dir() + " is owned by uid " + dir.uid + ", its parent by " + parent.uid);
            }
            return null;
        }

        @Override public boolean reachable() {
            try {
                return check(ops.lstat(dir())) == null;
            } catch (IOException e) {
                return false;
            }
        }

        /**
         * Pins the host directory and checks it; null with {@code refusal[0]} set when it cannot be used. Everything
         * this transport touches goes through the pinned handle, so a directory swapped after the check (for a link
         * into a system directory, say) never receives a root-written file or loses one to a root delete.
         */
        DirHandle pin(Delivery[] refusal) throws IOException {
            DirHandle h;
            try {
                h = ops.openDir(dir());
            } catch (NoSuchFileException | FileNotFoundException absent) {
                refusal[0] = check(null);
                return null;
            } catch (IOException notPlain) {
                Stat s = safeStat();
                refusal[0] = s == null ? check(null) : Delivery.of(FAILED, DIR_UNSAFE, String.valueOf(notPlain.getMessage()));
                return null;
            }
            Delivery refused = check(h.stat());
            if (refused != null) {
                h.close();
                refusal[0] = refused;
                return null;
            }
            return h;
        }

        @Override public Delivery deliver(String tableId, byte[] bytes) throws Exception {
            Delivery[] refusal = new Delivery[1];
            try (DirHandle h = pin(refusal)) {
                if (h == null) return refusal[0];
                Stat before = h.stat();
                String label = ops.label(h.path());
                String target = h.path() + "/" + tableId + ".json";
                String tmp = h.path() + "/." + tableId + ".json." + nonce() + ".tmp";
                try {
                    ops.createExclusive(tmp, bytes, before.uid, before.gid, FILE_MODE, label);
                    beforeRename(tmp);
                    ops.rename(tmp, target);
                } catch (IOException | RuntimeException e) {
                    ops.delete(tmp);
                    Stat now = safeStat();
                    if (now == null || now.link || !before.sameInode(now)) return Delivery.of(FAILED, DIR_CHANGED, dir() + " changed during delivery");
                    return Delivery.of(FAILED, DELIVERY_FAILED, String.valueOf(e.getMessage()));
                }
                long nanos = System.nanoTime(), wall = System.currentTimeMillis();
                Stat after = safeStat();
                if (after == null || after.link || !before.sameInode(after)) {
                    // The file is in the directory we checked, but that directory is no longer the host's: the host
                    // will not see it. Report it (the next reconcile delivers again); never delete by name here, the
                    // name now points somewhere else.
                    return Delivery.of(FAILED, DIR_CHANGED, dir() + " was replaced during delivery");
                }
                return new Delivery(DELIVERED, null, null, nanos, wall, null);
            }
        }

        /** Test seam: runs between the write and the rename. */
        void beforeRename(String tmp) throws IOException {}

        private Stat safeStat() {
            try {
                return ops.lstat(dir());
            } catch (IOException e) {
                return null;
            }
        }

        @Override public Map<String, Object> status(String tableId) throws Exception {
            Delivery[] refusal = new Delivery[1];
            try (DirHandle h = pin(refusal)) {
                if (h == null) return DIR_MISSING.equals(refusal[0].code) ? null : unreadable("host directory unsafe: " + refusal[0].detail);
                return readReceipt(ops, h.path() + "/" + PolicyHost.STATUS_DIR + tableId + ".json", tableId);
            }
        }

        @Override public byte[] trace(String tableId) throws Exception {
            Delivery[] refusal = new Delivery[1];
            try (DirHandle h = pin(refusal)) {
                if (h == null) throw new IOException(TRACE_UNAVAILABLE + ": " + refusal[0].detail);
                byte[] b;
                try {
                    String suffix = PolicyReplay.Decisions.NOTCH.equals(tableId) ? ".decisions.json" : ".ring";
                    b = ops.readNoFollow(h.path() + "/" + PolicyHost.TRACE_DIR + tableId + suffix, MAX_TRACE_BYTES);
                } catch (IOException e) {
                    throw new IOException(TRACE_UNAVAILABLE + ": " + e.getMessage());
                }
                if (b == null) throw new IOException(TRACE_UNAVAILABLE + ": host " + config.id + " has no trace for " + tableId);
                if (b.length > MAX_TRACE_BYTES) throw new IOException(TRACE_UNAVAILABLE + ": trace larger than " + MAX_TRACE_BYTES);
                return b;
            }
        }

        @Override public Delivery reset(String tableId) throws Exception {
            Delivery[] refusal = new Delivery[1];
            try (DirHandle h = pin(refusal)) {
                if (h == null) return refusal[0];
                String target = h.path() + "/" + tableId + ".json";
                Stat f = ops.lstat(target);
                if (f != null && f.dir) return Delivery.of(FAILED, DIR_UNSAFE, dir() + "/" + tableId + ".json is a directory");
                long nanos = System.nanoTime(), wall = System.currentTimeMillis();
                ops.delete(target);
                return new Delivery(DELIVERED, null, f == null ? "nothing delivered" : null, nanos, wall, null);
            }
        }

        @Override public Inbox inbox(String tableId) {
            Delivery[] refusal = new Delivery[1];
            try (DirHandle h = pin(refusal)) {
                if (h == null) return null;
                byte[] b = ops.readNoFollow(h.path() + "/" + tableId + ".json", PolicyParser.MAX_BYTES);
                if (b == null) return null;
                PortSpec port = ports.apply(tableId);
                if (port == null) return new Inbox(0, null, true);
                PolicyTable t = PolicyParser.parse(b, port);
                return new Inbox(t.seq, t.digest, false);
            } catch (IOException | PolicyRejected | RuntimeException e) {
                return new Inbox(0, null, true);
            }
        }
    }

    /**
     * Reads a host receipt without ever throwing for its content: absent → null; torn, oversize, not JSON, another
     * schema or another id → {@code {"state":"unreadable","code":POLICY_RECEIPT_UNREADABLE}}. A host writes its
     * receipt by rename, so a torn read means a foreign writer or a damaged file; one quick re-read covers a writer
     * that was mid-way.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> readReceipt(FileOps ops, String path, String tableId) {
        String why = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            if (attempt > 0) {
                try { Thread.sleep(1); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
            byte[] b;
            try {
                b = ops.readNoFollow(path, MAX_RECEIPT_BYTES);
            } catch (IOException e) {
                why = "read: " + e.getMessage();
                continue;
            }
            if (b == null) return null;
            if (b.length > MAX_RECEIPT_BYTES) {
                why = "larger than " + MAX_RECEIPT_BYTES + " bytes";
                continue;
            }
            Object parsed;
            try {
                parsed = MiniJson.parse(b, MAX_RECEIPT_BYTES);
            } catch (PolicyRejected r) {
                why = r.code + " " + r.detail;
                continue;
            }
            if (!(parsed instanceof Map)) { why = "not an object"; continue; }
            Map<String, Object> m = (Map<String, Object>) parsed;
            if (!PolicyHost.STATUS_SCHEMA.equals(m.get("schema"))) { why = "schema is not " + PolicyHost.STATUS_SCHEMA; continue; }
            if (!tableId.equals(m.get("id"))) { why = "receipt is for another id"; continue; }
            if (!(m.get("active") instanceof Map)) { why = "no active section"; continue; }
            return m;
        }
        return unreadable(why);
    }

    static Map<String, Object> unreadable(String why) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("state", "unreadable");
        m.put("code", RECEIPT_UNREADABLE);
        if (why != null) m.put("detail", why.length() > 200 ? why.substring(0, 200) : why);
        return m;
    }

    /** {@code inproc}: a {@link PolicyHost} inside the broker, over a directory the broker owns. */
    static final class InprocTransport extends FileTransport {
        final PolicyHost host;
        final ScheduledExecutorService timers;
        final Function<String, byte[]> builtins;

        InprocTransport(Config config, String dir, FileOps ops, Function<String, PortSpec> ports, Function<String, byte[]> builtins) {
            super(new Config(config.id, INPROC, null, dir, null), ops, ports);
            this.builtins = builtins;
            ScheduledThreadPoolExecutor t = new ScheduledThreadPoolExecutor(1, r -> {
                Thread th = new Thread(r, "HaiPro policy inproc");
                th.setDaemon(true);
                return th;
            });
            t.setRemoveOnCancelPolicy(true);
            this.timers = t;
            this.host = new PolicyHost(config.id, new HostIo(ops, dir, timers), ProcessHandleCompat.pid());
        }

        @Override Delivery check(Stat dir) {
            if (dir == null) return Delivery.of(PENDING, DIR_MISSING, "no " + dir() + " yet");
            if (dir.link || !dir.dir) return Delivery.of(FAILED, DIR_UNSAFE, dir() + " is not a plain directory");
            return null;
        }

        @Override public String kind() { return INPROC; }

        /** Registers the port with its built-in table on first use; false when there is none. */
        synchronized boolean ensure(String tableId) {
            if (host.slot(tableId) != null) return true;
            PortSpec port = ports.apply(tableId);
            byte[] builtin = builtins.apply(tableId);
            if (port == null || builtin == null) return false;
            host.register(port, builtin);
            return true;
        }

        PolicySlot slot(String tableId) {
            return ensure(tableId) ? host.slot(tableId) : null;
        }

        @Override public Delivery deliver(String tableId, byte[] bytes) throws Exception {
            ops.mkdirs(dir());
            if (!ensure(tableId)) return Delivery.of(FAILED, TRANSPORT_UNSUPPORTED, "broker has no built-in table for " + tableId);
            Delivery d = super.deliver(tableId, bytes);
            if (!DELIVERED.equals(d.state)) return d;
            host.onFileEvent(tableId + ".json");
            return new Delivery(DELIVERED, null, null, d.nanos, d.wallMs, status(tableId));
        }

        @Override public Delivery reset(String tableId) throws Exception {
            ops.mkdirs(dir());
            Delivery d = super.reset(tableId);
            if (ensure(tableId)) host.onFileEvent(tableId + ".json");
            return new Delivery(d.state, d.code, d.detail, d.nanos, d.wallMs, status(tableId));
        }

        @Override public byte[] trace(String tableId) throws Exception {
            PolicyTrace t = ensure(tableId) ? host.trace(tableId) : null;
            if (t == null) throw new IOException(TRACE_UNAVAILABLE + ": broker host has no trace for " + tableId);
            return t.snapshot();
        }

        @Override public boolean reachable() { return true; }
    }

    /** {@link PolicyHost.Io} over a directory, for the in-process host. */
    static final class HostIo implements PolicyHost.Io {
        final FileOps ops;
        final String dir;
        final ScheduledExecutorService timers;

        HostIo(FileOps ops, String dir, ScheduledExecutorService timers) {
            this.ops = ops; this.dir = dir; this.timers = timers;
        }

        @Override public byte[] readBounded(String name, int max) throws IOException {
            byte[] b = ops.readNoFollow(dir + "/" + name, max);
            if (b == null) throw new FileNotFoundException(name);
            return b;
        }

        @Override public void writeAtomic(String name, byte[] bytes) throws IOException {
            File f = new File(dir, name);
            ops.mkdirs(f.getParent());
            ops.writeAtomic(f.getPath(), bytes);
        }

        @Override public void delete(String name) { ops.delete(dir + "/" + name); }
        @Override public long nowNanos() { return System.nanoTime(); }
        @Override public void log(String line) { System.err.println("HaiPro policy (broker host): " + line); }
        @Override public void schedule(long delayMs, Runnable task) { timers.schedule(task, Math.max(0, delayMs), TimeUnit.MILLISECONDS); }
    }

    /** {@code ProcessHandle} is Java 9+ and absent from ART: read our pid from /proc, else leave it out. */
    static final class ProcessHandleCompat {
        static long pid() {
            try {
                return Long.parseLong(new File("/proc/self").getCanonicalFile().getName());
            } catch (IOException | NumberFormatException | SecurityException e) {
                return -1;
            }
        }
    }

    // ---- sysprop --------------------------------------------------------------------------------------------------

    /** System properties; {@link #platform} uses {@code android.os.SystemProperties} by reflection. */
    interface Props {
        String get(String key);
        void set(String key, String value) throws Exception;

        static Props platform() {
            return new Props() {
                @Override public String get(String key) {
                    try {
                        Object v = Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, key);
                        return v == null ? "" : (String) v;
                    } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                        return "";
                    }
                }

                @Override public void set(String key, String value) throws Exception {
                    Class.forName("android.os.SystemProperties").getMethod("set", String.class, String.class).invoke(null, key, value);
                }
            };
        }
    }

    /**
     * {@code sysprop} (spec §1.7, the bus side of D2): a {@code params} table whose id starts with {@code system.}
     * becomes one property per declared parameter, all of them every time (so a parameter the table leaves out is
     * written as the port default). Write, read back, and on any mismatch put every old value back and report
     * {@code POLICY_SYSPROP_READBACK}. Reset clears every property the last table wrote.
     */
    static final class SyspropTransport implements HostTransport {
        static final String ID_PREFIX = "system.";
        final Config config;
        final Props props;
        final FileOps ops;
        final String stateDir;
        final Function<String, PortSpec> ports;

        SyspropTransport(Config config, Props props, FileOps ops, String stateDir, Function<String, PortSpec> ports) {
            this.config = config; this.props = props; this.ops = ops; this.stateDir = stateDir; this.ports = ports;
        }

        @Override public String id() { return config.id; }
        @Override public String kind() { return SYSPROP; }
        @Override public boolean reachable() { return true; }

        /** key → value for {@code table}; PolicyRejected when it cannot be expressed as properties. */
        @SuppressWarnings("unchecked")
        Map<String, String> plan(String tableId, PolicyTable table) throws PolicyRejected {
            if (!tableId.startsWith(ID_PREFIX) || tableId.length() == ID_PREFIX.length()) {
                throw new PolicyRejected(TRANSPORT_UNSUPPORTED, "sysprop tables are named system.*");
            }
            if (!"params".equals(table.kind)) throw new PolicyRejected(TRANSPORT_UNSUPPORTED, "sysprop takes params tables only");
            Map<String, Object> port = (Map<String, Object>) MiniJson.parse(table.port().canonicalBytes(), PolicyParser.MAX_BYTES);
            Map<String, Object> declared = (Map<String, Object>) port.get("params");
            ParamsView view = new ParamsView(PolicySlot.fixed(table));
            Map<String, String> out = new LinkedHashMap<>();
            String base = config.prefix + tableId.substring(ID_PREFIX.length()) + ".";
            for (Map.Entry<String, Object> e : declared.entrySet()) {
                String name = e.getKey(), type = (String) ((Map<String, Object>) e.getValue()).get("type");
                String value;
                switch (type) {
                    case "bool": value = view.bool(name) ? "true" : "false"; break;
                    case "int": value = Long.toString((long) view.number(name)); break;
                    case "float": value = new java.math.BigDecimal(view.number(name)).stripTrailingZeros().toPlainString(); break;
                    default: value = view.text(name); break;
                }
                String key = base + name;
                if (key.length() > 255 || !key.matches("[A-Za-z0-9._-]+")) throw new PolicyRejected(SYSPROP_VALUE, "property name " + key);
                if (!PROP_VALUE.matcher(value).matches()) throw new PolicyRejected(SYSPROP_VALUE, name + ": property values are printable ASCII, at most 91 chars");
                out.put(key, value);
            }
            return out;
        }

        String sidecar(String tableId) { return stateDir + "/" + tableId + ".json"; }

        @Override public Delivery deliver(String tableId, byte[] bytes) throws Exception {
            PortSpec port = ports.apply(tableId);
            PolicyTable table;
            Map<String, String> plan;
            try {
                table = PolicyParser.parse(bytes, port);
                plan = plan(tableId, table);
            } catch (PolicyRejected r) {
                return Delivery.of(REJECTED, r.code, r.detail);
            }
            Map<String, String> old = new LinkedHashMap<>();
            for (String k : plan.keySet()) old.put(k, props.get(k));
            long nanos = System.nanoTime(), wall = System.currentTimeMillis();
            String failure = null;
            for (Map.Entry<String, String> e : plan.entrySet()) {
                try {
                    props.set(e.getKey(), e.getValue());
                } catch (Exception ex) {
                    failure = e.getKey() + ": " + ex;
                    break;
                }
            }
            if (failure == null) {
                for (Map.Entry<String, String> e : plan.entrySet()) {
                    String back = props.get(e.getKey());
                    if (!e.getValue().equals(back)) { failure = e.getKey() + " reads back \"" + back + "\""; break; }
                }
            }
            Map<String, Object> receipt;
            if (failure != null) {
                for (Map.Entry<String, String> e : old.entrySet()) {
                    try { props.set(e.getKey(), e.getValue()); } catch (Exception ignored) { /* best effort restore */ }
                }
                receipt = sidecarReceipt(tableId, readSidecar(tableId), offer(table, REJECTED, SYSPROP_READBACK, failure, wall));
                writeSidecar(tableId, receipt);
                return new Delivery(REJECTED, SYSPROP_READBACK, failure, nanos, wall, receipt);
            }
            Map<String, Object> active = new LinkedHashMap<>();
            active.put("seq", table.seq);
            active.put("digest", table.digest);
            active.put("source", "sysprop");
            active.put("state", PolicyHost.STATE_COMMITTED);
            active.put("appliedAtMs", wall);
            active.put("applyMicros", Math.max(0, (System.nanoTime() - nanos) / 1000));
            active.put("props", new LinkedHashMap<String, Object>(plan));
            receipt = sidecarReceipt(tableId, active, offer(table, APPLIED, null, null, wall));
            writeSidecar(tableId, receipt);
            return new Delivery(APPLIED, null, null, nanos, wall, receipt);
        }

        private Map<String, Object> offer(PolicyTable t, String result, String code, String detail, long wall) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("seq", t.seq);
            m.put("digest", t.digest);
            m.put("result", result);
            if (code != null) m.put("code", code);
            if (detail != null) m.put("detail", detail);
            m.put("atMs", wall);
            return m;
        }

        @SuppressWarnings("unchecked")
        private Map<String, Object> readSidecar(String tableId) {
            Map<String, Object> r = readReceipt(ops, sidecar(tableId), tableId);
            return r == null || !(r.get("active") instanceof Map) ? null : (Map<String, Object>) r.get("active");
        }

        private Map<String, Object> sidecarReceipt(String tableId, Map<String, Object> active, Map<String, Object> lastOffer) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("schema", PolicyHost.STATUS_SCHEMA);
            m.put("host", config.id);
            m.put("id", tableId);
            Map<String, Object> a = active;
            if (a == null) {
                a = new LinkedHashMap<>();
                a.put("seq", 0L);
                a.put("source", "builtin");
                a.put("state", PolicyHost.STATE_COMMITTED);
            }
            m.put("active", a);
            if (lastOffer != null) m.put("lastOffer", lastOffer);
            return m;
        }

        private void writeSidecar(String tableId, Map<String, Object> receipt) throws IOException {
            ops.mkdirs(stateDir);
            ops.writeDurable(sidecar(tableId), MiniJson.write(receipt, 2).concat("\n").getBytes(StandardCharsets.UTF_8));
        }

        @SuppressWarnings("unchecked")
        @Override public Map<String, Object> status(String tableId) {
            Map<String, Object> read = readReceipt(ops, sidecar(tableId), tableId);
            if (read == null || !(read.get("active") instanceof Map)) return read;
            Map<String, Object> r = new LinkedHashMap<>(read); // MiniJson maps are read-only
            Map<String, Object> active = (Map<String, Object>) r.get("active");
            if (active.get("props") instanceof Map) {
                // What the properties hold right now, so drift (someone ran setprop) shows up in policy/status.
                Map<String, Object> live = new LinkedHashMap<>();
                boolean drift = false;
                for (Map.Entry<String, Object> e : ((Map<String, Object>) active.get("props")).entrySet()) {
                    String v = props.get(e.getKey());
                    live.put(e.getKey(), v);
                    drift |= !String.valueOf(e.getValue()).equals(v);
                }
                r.put("live", live);
                r.put("drift", drift);
            }
            return r;
        }

        @Override public byte[] trace(String tableId) throws IOException {
            throw new IOException(TRACE_UNAVAILABLE + ": system_server keeps no trace (sysprop host)");
        }

        @SuppressWarnings("unchecked")
        @Override public Delivery reset(String tableId) throws Exception {
            Map<String, Object> active = readSidecar(tableId);
            long wall = System.currentTimeMillis();
            String failure = null;
            if (active != null && active.get("props") instanceof Map) {
                for (String key : ((Map<String, Object>) active.get("props")).keySet()) {
                    try { props.set(key, ""); } catch (Exception e) { failure = key + ": " + e; }
                }
            }
            Map<String, Object> offer = new LinkedHashMap<>();
            offer.put("seq", 0L);
            offer.put("result", failure == null ? RESET : REJECTED);
            if (failure != null) { offer.put("code", DELIVERY_FAILED); offer.put("detail", failure); }
            offer.put("atMs", wall);
            Map<String, Object> receipt = sidecarReceipt(tableId, null, offer);
            if (active != null) writeSidecar(tableId, receipt);
            else ops.delete(sidecar(tableId));
            return new Delivery(failure == null ? RESET : FAILED, failure == null ? null : DELIVERY_FAILED, failure,
                System.nanoTime(), wall, active == null ? null : receipt);
        }

        @SuppressWarnings("unchecked")
        @Override public Inbox inbox(String tableId) {
            Map<String, Object> r = readReceipt(ops, sidecar(tableId), tableId);
            if (r == null) return null;
            if (!(r.get("active") instanceof Map)) return new Inbox(0, null, true);
            Map<String, Object> a = (Map<String, Object>) r.get("active");
            if (!(a.get("seq") instanceof Number) || ((Number) a.get("seq")).longValue() == 0) return null;
            return new Inbox(((Number) a.get("seq")).longValue(), (String) a.get("digest"), false);
        }
    }
}
