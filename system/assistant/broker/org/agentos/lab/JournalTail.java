package org.agentos.lab;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Reads a detached child's append-only {@code out.ndjson} one complete line at a time, from a byte
 * offset (the cursor) onward, while the child keeps appending to it.
 *
 * <p>Only whole lines are returned: bytes after the last {@code '\n'} are a frame still being written
 * (or the torn tail of a child that crashed mid-write) and stay unread until their newline arrives.
 * {@link #offset} is always a line boundary, so it can be saved as a cursor and handed to a later
 * reader. Lines are cut on bytes, never on characters, so a multi-byte UTF-8 character split across
 * two appends is decoded whole. A line longer than {@link #MAX_LINE_BYTES} is skipped (consumed up
 * to its newline and counted in {@link #skipped}); it is never returned in pieces.
 *
 * <p>Waiting polls the file: about every millisecond right after data arrived, backing off to
 * {@link #IDLE_POLL_MILLIS} once the child has been quiet for a while, so a streaming reply is
 * forwarded within a few milliseconds while an idle child costs almost nothing.
 */
final class JournalTail implements Closeable {
    static final int MAX_LINE_BYTES = 8 * 1024 * 1024;
    static final long IDLE_POLL_MILLIS = 20;
    private static final int CHUNK = 64 * 1024;

    private final File file;
    private RandomAccessFile in;
    /** Offset just after the last returned (or skipped) line. */
    private long offset;
    /** File position the buffer's first byte was read from. */
    private long bufferStart;
    private byte[] buffer = new byte[CHUNK];
    private int length;
    /** Buffer bytes already searched for a newline. */
    private int scanned;
    /** Discarding an oversized line until its newline. */
    private boolean skipping;
    private long skipped;
    private long lastDataNanos = System.nanoTime();

    JournalTail(File file, long offset) throws IOException {
        this.file = file;
        this.in = new RandomAccessFile(file, "r");
        seek(offset);
    }

    /** Restarts reading at [offset], which must be a line boundary (a saved cursor). */
    synchronized void seek(long offset) throws IOException {
        if (offset < 0) throw new IOException("JOURNAL_BAD_OFFSET");
        if (offset > in.length()) throw new IOException("JOURNAL_TRUNCATED");
        this.offset = offset;
        this.bufferStart = offset;
        this.length = 0;
        this.scanned = 0;
        this.skipping = false;
    }

    /** Byte offset just after the last line returned: a safe cursor. */
    synchronized long offset() { return offset; }

    /** Oversized lines skipped so far. */
    synchronized long skipped() { return skipped; }

    /** The journal's current size in bytes. */
    long size() { return file.length(); }

    /**
     * The next complete line (without its newline), waiting up to [waitMillis] for one; null when
     * none arrived in time. A journal shorter than what was already read was truncated under the
     * reader, which is reported, never papered over.
     */
    synchronized String nextLine(long waitMillis) throws IOException {
        long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0, waitMillis));
        while (true) {
            String line = takeLine();
            if (line != null) return line;
            if (fill() > 0) continue;
            long now = System.nanoTime();
            if (now >= until) return null;
            long quiet = TimeUnit.NANOSECONDS.toMillis(now - lastDataNanos);
            long pause = quiet < 100 ? 1 : quiet < 5_000 ? 5 : IDLE_POLL_MILLIS;
            pause = Math.min(pause, Math.max(1, TimeUnit.NANOSECONDS.toMillis(until - now)));
            try { wait(pause); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return null; }
        }
    }

    /** A whole line from the buffer, or null. Advances {@link #offset} past it. */
    private String takeLine() {
        while (true) {
            int newline = -1;
            for (int i = scanned; i < length; i++) if (buffer[i] == '\n') { newline = i; break; }
            if (newline < 0) {
                scanned = length;
                if (skipping || length >= MAX_LINE_BYTES) {
                    // No newline within the limit: drop what is buffered and keep discarding to the newline.
                    // The offset stays at the line's start until its newline is consumed.
                    skipping = true;
                    consume(length, false);
                }
                return null;
            }
            String line = skipping ? null : new String(buffer, 0, newline, StandardCharsets.UTF_8);
            consume(newline + 1, true);
            if (!skipping) return line;
            skipping = false;
            skipped++;
        }
    }

    private void consume(int bytes, boolean lineEnd) {
        System.arraycopy(buffer, bytes, buffer, 0, length - bytes);
        length -= bytes;
        bufferStart += bytes;
        if (lineEnd) offset = bufferStart;
        scanned = 0;
    }

    /** Reads what the child appended since; returns the number of bytes added. */
    private int fill() throws IOException {
        long end = in.length();
        long position = bufferStart + length;
        if (end < bufferStart) throw new IOException("JOURNAL_TRUNCATED");
        if (end <= position) return 0;
        if (buffer.length - length < CHUNK && buffer.length < MAX_LINE_BYTES + CHUNK) {
            byte[] grown = new byte[Math.min(MAX_LINE_BYTES + CHUNK, Math.max(buffer.length * 2, length + CHUNK))];
            System.arraycopy(buffer, 0, grown, 0, length);
            buffer = grown;
        }
        int room = buffer.length - length;
        if (room <= 0) return 0;
        in.seek(position);
        int read = in.read(buffer, length, (int) Math.min(room, end - position));
        if (read <= 0) return 0;
        length += read;
        lastDataNanos = System.nanoTime();
        return read;
    }

    @Override public synchronized void close() throws IOException { in.close(); }
}
