// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.state;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;

/**
 * HCS1 in pure Java: one mmap'd file holding an append-only log of CRC-checked {@code key → value} records,
 * last write wins, compaction when it fills. Byte for byte the format of TakuAgent's
 * {@code HotCutStateSnapshot.kt}, so either implementation opens a file the other wrote (the host test and the
 * Gradle interop test check both directions against one golden file):
 *
 * <pre>
 *   "HCS1" · u32 used bytes · records { u32 crc · u16 keyLen · i32 valueLen (-1 = deleted) · key · value }
 * </pre>
 *
 * little-endian; the CRC covers everything after itself.
 *
 * <p>Crash behaviour. A record is written before the header's {@code used} moves past it, so a process killed
 * mid-append leaves the old {@code used} and the half record is ignored. A torn record that the header already
 * covers (the page cache flushed out of order before a power cut) fails its CRC: it and everything after it are
 * dropped on open, never the records before it, and the header is rewound. Compaction builds the new log in
 * {@code <file>.compact}, forces it, renames it over the old file and fsyncs the directory, so a power cut
 * mid-compaction leaves either the complete old log or the complete new one; a leftover {@code .compact} is
 * deleted on open. Nothing of this object changes until the rename succeeded.
 *
 * <p>Directory fsync. Without it the rename's directory entry may not be on storage, and a power cut can bring
 * the old log back after writes already went to the new one. So no record is written before the entry of the
 * file it lands in is durable: open fsyncs the directory, and so does compaction after the rename. When that
 * fsync fails with a real I/O error the log fails closed: open throws {@code STATE_IO}; compaction throws
 * {@code STATE_IO} and drops its mapping, so every later write fails with {@code STATE_CLOSED} until the owner
 * reopens (either file holds the same live values, so memory and whichever log survives agree). A failed fsync
 * is never retried in place: after one, the kernel may already have dropped the dirty state it reported on.
 * Only a filesystem that does not support directory fsync at all ({@code EINVAL}, {@code ENOTSUP}, a platform
 * that cannot open a directory) is skipped, as on such a filesystem the rename is all the durability there is.
 *
 * <p>Writes land in the shared page-cache mapping, so they survive the process being killed; {@link #flush}
 * (msync) is for the moment before a planned cut. One writer per file and per process: the in-memory index is
 * not re-read when another writer appends.
 */
public final class StateLog {
    static final int MAGIC = 0x31534348; // "HCS1" little-endian
    static final int HEADER = 8;
    static final int RECORD_HEADER = 4 + 2 + 4;
    public static final int INITIAL_CAPACITY = 64 * 1024;
    public static final int MAX_KEY_BYTES = 256;
    /** One value: an id, an offset, a short list. Never a transcript. */
    public static final int MAX_VALUE_BYTES = 16 * 1024;
    public static final int MAX_FILE_BYTES = 4 * 1024 * 1024;

    /** {@code temp.renameTo(target)}; tests inject a failing rename to stand in for a crash mid-compaction. */
    public interface Renamer {
        boolean rename(File temp, File target) throws IOException;
    }

    /**
     * Makes a directory's entries durable (fsync of the directory). Throws on a real I/O error; returns quietly
     * only where directory fsync is unsupported. Tests inject a failing one to stand in for a bad disk.
     */
    public interface DirectorySync {
        void sync(File dir) throws IOException;
    }

    /** The real one: {@code FileChannel.open(dir, READ).force(true)}. */
    public static final DirectorySync FSYNC_DIRECTORY = StateLog::fsyncDirectory;

    private final File file;
    private final int initialCapacity;
    private final Renamer renamer;
    private final DirectorySync directorySync;
    private FileChannel channel;
    private MappedByteBuffer map;
    private int used = HEADER;
    private final LinkedHashMap<String, byte[]> values = new LinkedHashMap<>();
    private int droppedOnOpen;
    private int compactions;

    public StateLog(File file, int initialCapacity) {
        this(file, initialCapacity, File::renameTo);
    }

    public StateLog(File file, int initialCapacity, Renamer renamer) {
        this(file, initialCapacity, renamer, FSYNC_DIRECTORY);
    }

    public StateLog(File file, int initialCapacity, Renamer renamer, DirectorySync directorySync) {
        if (initialCapacity < HEADER + RECORD_HEADER + 1 || initialCapacity > MAX_FILE_BYTES) {
            throw new IllegalArgumentException("initialCapacity " + initialCapacity);
        }
        this.file = file;
        this.initialCapacity = initialCapacity;
        this.renamer = renamer;
        this.directorySync = directorySync;
        File stale = compactFile();
        if (stale.exists() && !stale.delete()) throw new StateException(StateException.IO);
        try {
            open();
            // The entry of the file every later write lands in (new, or renamed in by a compaction whose own
            // directory fsync failed) is durable before the first write.
            directorySync.sync(file.getAbsoluteFile().getParentFile());
        } catch (IOException | RuntimeException e) {
            closeChannel();
            map = null;
            throw e instanceof StateException ? (StateException) e : new StateException(StateException.IO, e);
        }
    }

    public synchronized void put(String key, byte[] value) {
        byte[] keyBytes = checkKey(key);
        if (value.length > MAX_VALUE_BYTES) throw new StateException(StateException.VALUE_TOO_LARGE);
        byte[] current = values.get(key);
        if (current != null && Arrays.equals(current, value)) return;
        append(keyBytes, value);
        values.put(key, value.clone());
    }

    /** A copy of the value, or null. */
    public synchronized byte[] get(String key) {
        byte[] value = values.get(key);
        return value == null ? null : value.clone();
    }

    public synchronized void remove(String key) {
        if (!values.containsKey(key)) return;
        // Tombstone first: if the log cannot take it, memory still matches the disk.
        append(checkKey(key), null);
        values.remove(key);
    }

    /** Live keys that start with {@code prefix}, in first-write order. */
    public synchronized List<String> keys(String prefix) {
        List<String> out = new ArrayList<>();
        for (String key : values.keySet()) if (key.startsWith(prefix)) out.add(key);
        return out;
    }

    /** Forces the mapping to storage (msync). Per-key writes never do. */
    public synchronized void flush() {
        if (map != null) map.force();
    }

    public synchronized void close() {
        if (map != null) map.force();
        closeChannel();
        map = null;
    }

    /** Records dropped on open because their CRC failed (a torn tail after a crash). */
    public synchronized int droppedOnOpen() {
        return droppedOnOpen;
    }

    /** Bytes of the log in use: header plus records, live or superseded. */
    public synchronized int usedBytes() {
        return used;
    }

    public synchronized int capacity() {
        return map == null ? 0 : map.capacity();
    }

    public synchronized int compactions() {
        return compactions;
    }

    public File file() {
        return file;
    }

    // ------------------------------------------------------------------------------------------------ storage

    private File compactFile() {
        return new File(file.getParentFile(), file.getName() + ".compact");
    }

    private void open() throws IOException {
        File parent = file.getAbsoluteFile().getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("cannot create " + parent);
        }
        RandomAccessFile raf = new RandomAccessFile(file, "rw");
        try {
            long existing = raf.length();
            int capacity = (int) Math.min(MAX_FILE_BYTES, Math.max(existing, initialCapacity));
            if (existing < capacity) raf.setLength(capacity);
            channel = raf.getChannel();
            map = channel.map(FileChannel.MapMode.READ_WRITE, 0, capacity);
            map.order(ByteOrder.LITTLE_ENDIAN);
        } catch (IOException | RuntimeException e) {
            raf.close();
            channel = null;
            map = null;
            throw e;
        }
        load();
    }

    private void load() {
        MappedByteBuffer buf = map;
        values.clear();
        droppedOnOpen = 0;
        boolean magicOk = buf.capacity() >= HEADER && buf.getInt(0) == MAGIC;
        int declared = magicOk ? buf.getInt(4) : HEADER;
        if (!magicOk || declared < HEADER || declared > buf.capacity()) {
            if (magicOk) droppedOnOpen = 1;
            initHeader();
            return;
        }
        int pos = HEADER;
        while (pos < declared) {
            int next = readRecord(buf, pos, declared);
            if (next < 0) {
                droppedOnOpen += 1;
                break;
            }
            pos = next;
        }
        used = pos;
        if (pos != declared) buf.putInt(4, used);
    }

    /** Applies the record at {@code pos} to {@link #values}; returns the next position or -1 if it is torn. */
    private int readRecord(MappedByteBuffer buf, int pos, int limit) {
        if (pos + RECORD_HEADER > limit) return -1;
        int crc = buf.getInt(pos);
        int keyLen = buf.getShort(pos + 4) & 0xFFFF;
        int valueLen = buf.getInt(pos + 6);
        if (keyLen == 0 || keyLen > MAX_KEY_BYTES || valueLen < -1 || valueLen > MAX_VALUE_BYTES) return -1;
        int end = pos + RECORD_HEADER + keyLen + Math.max(valueLen, 0);
        if (end > limit) return -1;
        byte[] body = new byte[end - pos - 4];
        ByteBuffer view = at(buf, pos + 4);
        view.get(body);
        if (crc32(body) != crc) return -1;
        String key = new String(body, 6, keyLen, StandardCharsets.UTF_8);
        if (valueLen < 0) values.remove(key);
        else values.put(key, Arrays.copyOfRange(body, 6 + keyLen, 6 + keyLen + valueLen));
        return end;
    }

    private void append(byte[] key, byte[] value) {
        if (map == null) throw new StateException(StateException.CLOSED);
        int size = RECORD_HEADER + key.length + (value == null ? 0 : value.length);
        if (used + size > map.capacity()) compact(size);
        // Record first, header last: a crash in between leaves the old `used`, so the half record is ignored.
        used += writeRecord(map, used, key, value);
        map.putInt(4, used);
    }

    /** Writes one record at {@code at}; returns its size. Does not touch the header. */
    private static int writeRecord(ByteBuffer buf, int at, byte[] key, byte[] value) {
        int size = RECORD_HEADER + key.length + (value == null ? 0 : value.length);
        byte[] body = new byte[size - 4];
        ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
            .putShort((short) key.length)
            .putInt(value == null ? -1 : value.length)
            .put(key)
            .put(value == null ? new byte[0] : value);
        buf.putInt(at, crc32(body));
        at(buf, at + 4).put(body);
        return size;
    }

    /**
     * An independent view of {@code buf} positioned at {@code position}. Called through {@link ByteBuffer} and
     * {@link Buffer} on purpose: compiled with {@code --release 17}, {@code MappedByteBuffer.duplicate()} and
     * {@code ByteBuffer.position(int)} bind to covariant overrides ART does not have (NoSuchMethodError on the
     * phone; {@code system/assistant/scripts/check-android-api.py} catches it).
     */
    private static ByteBuffer at(ByteBuffer buf, int position) {
        ByteBuffer view = buf.duplicate();
        Buffer plain = view;
        plain.position(position);
        return view;
    }

    /** Rewrites only the live values; doubles the file while they would fill more than half of it. */
    private void compact(int incoming) {
        long live = HEADER;
        for (Map.Entry<String, byte[]> e : values.entrySet()) {
            live += RECORD_HEADER + e.getKey().getBytes(StandardCharsets.UTF_8).length + e.getValue().length;
        }
        long capacity = map.capacity();
        while (live + incoming > capacity / 2) capacity *= 2;
        if (capacity > MAX_FILE_BYTES) throw new StateException(StateException.LOG_FULL);
        rewrite((int) capacity);
    }

    private void rewrite(int capacity) {
        File temp = compactFile();
        if (temp.exists() && !temp.delete()) throw new StateException(StateException.IO);
        try {
            try (RandomAccessFile raf = new RandomAccessFile(temp, "rw")) {
                raf.setLength(capacity);
                MappedByteBuffer out = raf.getChannel().map(FileChannel.MapMode.READ_WRITE, 0, capacity);
                out.order(ByteOrder.LITTLE_ENDIAN);
                int at = HEADER;
                for (Map.Entry<String, byte[]> e : values.entrySet()) {
                    at += writeRecord(out, at, e.getKey().getBytes(StandardCharsets.UTF_8), e.getValue());
                }
                out.putInt(0, MAGIC);
                out.putInt(4, at);
                out.force();
            }
            if (!renamer.rename(temp, file)) throw new IOException("cannot replace " + file);
        } catch (IOException | RuntimeException e) {
            temp.delete();
            throw e instanceof StateException ? (StateException) e : new StateException(StateException.IO, e);
        }
        // The old mapping now points at an unlinked inode; it goes either way.
        closeChannel();
        map = null;
        try {
            directorySync.sync(file.getAbsoluteFile().getParentFile());
        } catch (IOException | RuntimeException e) {
            // The rename may not be durable: a power cut can bring back the old log. Writing on into the new one
            // could lose those writes, so fail closed (STATE_CLOSED from here) and let the owner reopen.
            throw new StateException(StateException.IO, e);
        }
        try {
            open();
        } catch (IOException e) {
            // The new log is the file now; without a mapping every later write fails loudly (STATE_CLOSED).
            throw new StateException(StateException.IO, e);
        }
        compactions += 1;
    }

    private void closeChannel() {
        if (channel == null) return;
        try {
            channel.close();
        } catch (IOException ignored) {
            // The mapping was forced; nothing else to save.
        }
        channel = null;
    }

    private static void fsyncDirectory(File dir) throws IOException {
        if (dir == null) return;
        FileChannel ch;
        try {
            ch = FileChannel.open(dir.toPath(), StandardOpenOption.READ);
        } catch (UnsupportedOperationException e) {
            return; // a filesystem provider with no directory channels
        } catch (IOException e) {
            if (WINDOWS) return; // cannot open a directory at all; the rename itself is still atomic
            throw e;
        }
        try (FileChannel c = ch) {
            c.force(true);
        } catch (IOException e) {
            if (!directorySyncUnsupported(e)) throw e;
        }
    }

    private static final boolean WINDOWS =
            System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows");

    /**
     * True for the errno texts of a filesystem that does not implement directory fsync (EINVAL, ENOTSUP /
     * EOPNOTSUPP, ENOSYS), never for EIO, ENOSPC and the like. The JDK reports errno only as strerror text, the
     * same strings on Linux, Android (bionic) and macOS.
     */
    static boolean directorySyncUnsupported(IOException e) {
        String m = e.getMessage();
        if (m == null) return false;
        return m.contains("Invalid argument") || m.contains("not supported") || m.contains("Function not implemented");
    }

    private void initHeader() {
        map.putInt(0, MAGIC);
        used = HEADER;
        map.putInt(4, used);
    }

    /** A key must be 1–256 bytes of UTF-8 and survive the round trip (no unpaired surrogates). */
    static byte[] checkKey(String key) {
        if (key == null) throw new StateException(StateException.KEY_INVALID);
        byte[] bytes = key.getBytes(StandardCharsets.UTF_8);
        if (bytes.length == 0 || bytes.length > MAX_KEY_BYTES) throw new StateException(StateException.KEY_INVALID);
        if (!new String(bytes, StandardCharsets.UTF_8).equals(key)) throw new StateException(StateException.KEY_INVALID);
        return bytes;
    }

    private static int crc32(byte[] bytes) {
        CRC32 crc = new CRC32();
        crc.update(bytes, 0, bytes.length);
        return (int) crc.getValue();
    }
}
