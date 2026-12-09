// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.policy;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * A ring of the last {@code capacity} dispatches of one port, 32 bytes each after a 64-byte header, in a heap
 * buffer or a memory-mapped file ({@code .trace/<id>.ring}) that another process can read while the host writes.
 *
 * <pre>
 * header  0 magic "HPTRACE1" | 8 int version (1) | 12 int record size (32) | 16 int capacity | 20 int 0
 *        24 long records written | 32 long last table seq | 40..63 zero
 * record  0 long tNanos | 8 long opsMask | 16 int flagsAfter | 20 int arg | 24 short rule (-1 none)
 *        26 byte event (255 = table switch) | 27 byte before (255 = state gone) | 28 byte after
 *        29 byte lap tag | 30 short low 16 bits of the table seq
 * </pre>
 * Little-endian. Record {@code n} lives in slot {@code n % capacity} and carries the lap tag
 * {@code (n / capacity) % 255}. The writer sets the tag to 255 (invalid) first, writes the fields, then writes the
 * real tag and only then bumps "records written". A reader ({@link #decode}) keeps a slot only if its tag is the lap
 * it expects for that record number, so a record being written, or overwritten by a newer lap while the reader
 * copied the ring, is skipped instead of being read torn. Writers are serialized by the object lock; in-process
 * readers use {@link #snapshot}, which takes the same lock.
 */
public final class PolicyTrace {
    public static final int HEADER_BYTES = 64, RECORD_BYTES = 32, DEFAULT_CAPACITY = 256, MAX_CAPACITY = 65536;
    public static final int EVENT_SWITCH = 255, STATE_GONE = 255;
    private static final byte[] MAGIC = "HPTRACE1".getBytes(StandardCharsets.US_ASCII);
    private static final int VERSION = 1, TAG_INVALID = 255;

    private final ByteBuffer buf;
    private final int capacity;

    private PolicyTrace(ByteBuffer buf, int capacity, boolean init) {
        this.buf = buf.order(ByteOrder.LITTLE_ENDIAN);
        this.capacity = capacity;
        if (init) {
            for (int i = 0; i < HEADER_BYTES; i++) buf.put(i, (byte) 0);
            for (int i = 0; i < MAGIC.length; i++) buf.put(i, MAGIC[i]);
            buf.putInt(8, VERSION);
            buf.putInt(12, RECORD_BYTES);
            buf.putInt(16, capacity);
            for (int s = 0; s < capacity; s++) buf.put(HEADER_BYTES + s * RECORD_BYTES + 29, (byte) TAG_INVALID);
        }
    }

    public static PolicyTrace inMemory(int capacity) {
        checkCapacity(capacity);
        return new PolicyTrace(ByteBuffer.allocate(HEADER_BYTES + capacity * RECORD_BYTES), capacity, true);
    }

    /** Maps {@code file} (created or resized as needed); an existing ring of the same capacity keeps its records. */
    public static PolicyTrace map(File file, int capacity) throws IOException {
        checkCapacity(capacity);
        int size = HEADER_BYTES + capacity * RECORD_BYTES;
        try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            boolean reuse = raf.length() == size;
            if (!reuse) raf.setLength(size);
            ByteBuffer mapped = raf.getChannel().map(FileChannel.MapMode.READ_WRITE, 0, size);
            if (reuse) {
                mapped.order(ByteOrder.LITTLE_ENDIAN);
                reuse = header(mapped) && mapped.getInt(16) == capacity && mapped.getLong(24) >= 0;
            }
            return new PolicyTrace(mapped, capacity, !reuse);
        }
    }

    private static void checkCapacity(int capacity) {
        if (capacity < 1 || capacity > MAX_CAPACITY) throw new IllegalArgumentException("capacity 1.." + MAX_CAPACITY);
    }

    private static boolean header(ByteBuffer b) {
        if (b.limit() < HEADER_BYTES) return false;
        for (int i = 0; i < MAGIC.length; i++) if (b.get(i) != MAGIC[i]) return false;
        return b.getInt(8) == VERSION && b.getInt(12) == RECORD_BYTES;
    }

    public synchronized void record(long tNanos, long tableSeq, int event, long arg, int before, int after, int rule,
                                    long opsMask, long flagsAfter) {
        long n = buf.getLong(24);
        int off = HEADER_BYTES + (int) (n % capacity) * RECORD_BYTES;
        buf.put(off + 29, (byte) TAG_INVALID);
        buf.putLong(off, tNanos);
        buf.putLong(off + 8, opsMask);
        buf.putInt(off + 16, (int) flagsAfter);
        buf.putInt(off + 20, (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, arg)));
        buf.putShort(off + 24, (short) Math.max(-1, Math.min(Short.MAX_VALUE, rule)));
        buf.put(off + 26, (byte) event);
        buf.put(off + 27, (byte) before);
        buf.put(off + 28, (byte) after);
        buf.putShort(off + 30, (short) tableSeq);
        buf.put(off + 29, (byte) lap(n, capacity));
        buf.putLong(24, n + 1);
        buf.putLong(32, tableSeq);
    }

    private static int lap(long n, int capacity) {
        return (int) ((n / capacity) % 255);
    }

    public synchronized long written() {
        return buf.getLong(24);
    }

    public int capacity() {
        return capacity;
    }

    /** A consistent copy of the whole ring (header included), for {@link #decode} or for writing out. */
    public synchronized byte[] snapshot() {
        byte[] out = new byte[HEADER_BYTES + capacity * RECORD_BYTES];
        for (int i = 0; i < out.length; i++) out[i] = buf.get(i);
        return out;
    }

    /** One decoded record. {@code index} is its number since the ring was created. */
    public static final class Record {
        public final long index, tNanos, opsMask;
        public final int flags, arg, rule, event, before, after, tableSeqLow;

        Record(long index, long tNanos, long opsMask, int flags, int arg, int rule, int event, int before, int after, int tableSeqLow) {
            this.index = index; this.tNanos = tNanos; this.opsMask = opsMask; this.flags = flags; this.arg = arg;
            this.rule = rule; this.event = event; this.before = before; this.after = after; this.tableSeqLow = tableSeqLow;
        }

        public boolean isSwitch() {
            return event == EVENT_SWITCH;
        }
    }

    /** Is {@code bytes} a trace ring (magic and version)? */
    public static boolean isRing(byte[] bytes) {
        return bytes != null && bytes.length >= HEADER_BYTES && header(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN));
    }

    /** Decodes a ring copy, oldest record first, skipping torn or overwritten slots. */
    public static List<Record> decode(byte[] bytes) throws PolicyRejected {
        if (!isRing(bytes)) throw new PolicyRejected(PolicyRejected.JSON_INVALID, "not a haipro trace ring");
        ByteBuffer b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int capacity = b.getInt(16);
        if (capacity < 1 || capacity > MAX_CAPACITY || bytes.length < HEADER_BYTES + (long) capacity * RECORD_BYTES) {
            throw new PolicyRejected(PolicyRejected.JSON_INVALID, "trace ring truncated");
        }
        long written = b.getLong(24);
        if (written < 0) throw new PolicyRejected(PolicyRejected.JSON_INVALID, "trace ring header corrupt");
        ArrayList<Record> out = new ArrayList<>();
        for (long n = Math.max(0, written - capacity); n < written; n++) {
            int off = HEADER_BYTES + (int) (n % capacity) * RECORD_BYTES;
            if ((b.get(off + 29) & 0xff) != lap(n, capacity)) continue;
            out.add(new Record(n, b.getLong(off), b.getLong(off + 8), b.getInt(off + 16), b.getInt(off + 20),
                b.getShort(off + 24), b.get(off + 26) & 0xff, b.get(off + 27) & 0xff, b.get(off + 28) & 0xff,
                b.getShort(off + 30) & 0xffff));
        }
        return out;
    }
}
