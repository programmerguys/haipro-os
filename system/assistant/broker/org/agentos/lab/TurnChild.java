package org.agentos.lab;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * One detached agent child ({@link TurnChildren}) as the ACP runtime sees it: an
 * {@link AgyAcpRuntime.Agent} whose stdin is {@code in.fifo} and whose stdout is the append-only
 * {@code out.ndjson} journal, plus the {@link AgyAcpRuntime.Durable} side a later broker needs to pick
 * it up again (cursor, turn records, intents).
 *
 * <p>Identity is {@code pid} plus the start time from {@code /proc/<pid>/stat}, compared as a pair, so a
 * reused pid is never taken for this child. Signals go to the child's whole session (it leads one), and
 * only after that identity was confirmed.
 */
final class TurnChild implements AgyAcpRuntime.Agent, AgyAcpRuntime.Durable {
    static final String JOURNAL = "out.ndjson", FIFO = "in.fifo", ERRORS = "err.log", META = "meta.json",
            CURSOR = "cursor.json", INTENTS = "intents.ndjson", RECORDS = "records";
    static final int SIGTERM = 15, SIGKILL = 9;

    final String id;
    final File dir;
    final int pid, sid;
    final long startTicks;
    private final TurnChildren owner;
    private final JournalTail tail;
    private final ToolIntentLog intents;
    private final long cursorAtAttach;
    private final Object fifoLock = new Object();
    private RandomAccessFile fifo;
    private volatile boolean stdinClosed, ending;
    private final OutputStream stdin = new OutputStream() {
        @Override public void write(int b) throws IOException { write(new byte[] {(byte) b}, 0, 1); }
        @Override public void write(byte[] b, int off, int len) throws IOException { writer().write(b, off, len); }
        @Override public void close() throws IOException { closeStdin(); }
    };

    TurnChild(TurnChildren owner, File dir, JSONObject meta) throws IOException {
        this.owner = owner;
        this.dir = dir;
        this.id = meta.optString("childId", dir.getName());
        this.pid = meta.optInt("pid", -1);
        this.sid = meta.optInt("sid", -1);
        this.startTicks = meta.optLong("startTicks", -1);
        if (pid <= 1 || startTicks < 0) throw new IOException("TURN_CHILD_META_INVALID");
        this.intents = new ToolIntentLog(new File(dir, INTENTS));
        long cursor = 0;
        try { cursor = new JSONObject(read(new File(dir, CURSOR))).optLong("offset", 0); } catch (Exception none) { cursor = 0; }
        File journal = new File(dir, JOURNAL);
        if (!journal.isFile()) throw new IOException("TURN_CHILD_JOURNAL_MISSING");
        // A cursor past the end (journal replaced) restarts at the beginning rather than skipping frames.
        if (cursor < 0 || cursor > journal.length()) cursor = 0;
        this.cursorAtAttach = cursor;
        this.tail = new JournalTail(journal, cursor);
    }

    // ---- the spec's surface ------------------------------------------------------------------

    /** Writes one JSON line to the child's stdin ({@code in.fifo}). */
    void send(String jsonLine) throws IOException {
        byte[] bytes = (jsonLine + "\n").getBytes(StandardCharsets.UTF_8);
        stdin.write(bytes, 0, bytes.length);
    }

    /** The journal reader, positioned at the cursor this child was attached with. */
    JournalTail tail() { return tail; }

    @Override public boolean alive() { return owner.same(pid, startTicks); }

    @Override public void checkpoint(long offset, long frameSeq) throws IOException {
        try {
            writeAtomically(new File(dir, CURSOR), new JSONObject().put("offset", offset).put("frameSeq", frameSeq)
                    .put("updatedAtMs", System.currentTimeMillis()).toString());
        } catch (IOException e) { throw e; } catch (Exception e) { throw new IOException("CURSOR_NOT_WRITTEN", e); }
    }

    // ---- Agent ---------------------------------------------------------------------------------

    @Override public OutputStream stdin() { return stdin; }
    /** Never read: the runtime reads the journal through {@link #durable}. */
    @Override public InputStream stdout() { return new ByteArrayInputStream(new byte[0]); }
    @Override public InputStream stderr() { return null; }
    @Override public AgyAcpRuntime.Durable durable() { return this; }

    @Override public void kill() { end(false); }
    @Override public void destroy() { end(true); }

    /**
     * Ends the child's session: SIGTERM and a short wait when [graceful], then SIGKILL. Once the child is
     * confirmed gone its directory is removed (in the background, so a caller ending a connection never
     * waits on it); a child that cannot be confirmed gone keeps its directory for the next start's sweep.
     */
    private void end(boolean graceful) {
        ending = true;
        if (graceful) {
            owner.signal(this, SIGTERM);
            if (!awaitExit(2_000)) owner.signal(this, SIGKILL);
        } else {
            owner.signal(this, SIGKILL);
        }
        Thread reap = new Thread(() -> {
            if (awaitExit(3_000)) { unblockWriter(); owner.discard(this); }
            else System.err.println("turn child " + id + " did not exit; kept for the next sweep");
        }, "turn-child-reap");
        reap.setDaemon(true);
        reap.start();
    }

    boolean ending() { return ending; }

    // ---- stdin over the FIFO ---------------------------------------------------------------------

    /**
     * Opened read-write: opening a FIFO that way never blocks (a write-only open would wait for a reader
     * forever once the child is gone), and the child, which opened it read-write too, never sees EOF
     * when a broker goes away.
     */
    private RandomAccessFile writer() throws IOException {
        synchronized (fifoLock) {
            if (stdinClosed) throw new IOException("AGY_AGENT_EXITED");
            if (fifo == null) fifo = new RandomAccessFile(new File(dir, FIFO), "rw");
            return fifo;
        }
    }

    private void closeStdin() throws IOException {
        RandomAccessFile open;
        synchronized (fifoLock) { stdinClosed = true; open = fifo; fifo = null; }
        if (open != null) open.close();
    }

    /**
     * A write can block on a full FIFO once the child stopped reading, and this broker's own read-write
     * descriptor keeps the pipe "read" so it never fails with EPIPE. With the child confirmed gone, a
     * drainer reads the pipe empty until the writer's descriptor is closed, then pokes itself awake.
     */
    private void unblockWriter() {
        if (stdinClosed) return;
        Thread drain = new Thread(() -> {
            try (RandomAccessFile pipe = new RandomAccessFile(new File(dir, FIFO), "rw")) {
                Thread poke = new Thread(() -> {
                    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (!stdinClosed && System.nanoTime() < until) {
                        try { Thread.sleep(20); } catch (InterruptedException e) { return; }
                    }
                    try { pipe.write('\n'); } catch (IOException ignored) { }
                }, "turn-child-fifo-poke");
                poke.setDaemon(true);
                poke.start();
                byte[] sink = new byte[64 * 1024];
                while (!stdinClosed && pipe.read(sink) > 0) { }
                poke.join(6_000);
            } catch (Exception ignored) {
                // The directory is going away; nothing left to unblock.
            }
        }, "turn-child-fifo-drain");
        drain.setDaemon(true);
        drain.start();
    }

    // ---- Durable -------------------------------------------------------------------------------

    @Override public String nextLine(long waitMillis) throws IOException { return tail.nextLine(waitMillis); }
    @Override public long offset() { return tail.offset(); }
    @Override public void seek(long offset) throws IOException { tail.seek(offset); }
    @Override public long cursor() { return cursorAtAttach; }
    @Override public boolean rotationDue() { return new File(dir, JOURNAL).length() > owner.rotateBytes; }

    @Override public void put(String name, JSONObject value) throws IOException {
        File records = new File(dir, RECORDS);
        if (!records.isDirectory() && !records.mkdirs()) throw new IOException("RECORD_NOT_WRITTEN");
        writeAtomically(record(name), value.toString());
    }

    @Override public JSONObject get(String name) {
        try { return new JSONObject(read(record(name))); } catch (Exception missing) { return null; }
    }

    @Override public void remove(String name) {
        try { Files.deleteIfExists(record(name).toPath()); } catch (Exception ignored) { }
    }

    @Override public List<JSONObject> records(String prefix) {
        List<JSONObject> found = new ArrayList<>();
        File[] files = new File(dir, RECORDS).listFiles();
        if (files == null) return found;
        java.util.Arrays.sort(files);
        for (File file : files) {
            String name = file.getName();
            if (!name.endsWith(".json") || !name.startsWith(prefix)) continue;
            try { found.add(new JSONObject(read(file))); } catch (Exception damaged) { /* a torn record is not a turn */ }
        }
        return found;
    }

    boolean hasRecords(String prefix) { return !records(prefix).isEmpty(); }

    @Override public void intent(String callId, String tool, boolean mutating, JSONObject context) throws IOException { intents.intent(callId, tool, mutating, context); }
    @Override public void result(String callId) throws IOException { intents.result(callId); }
    @Override public boolean resolved(String callId) throws IOException { return intents.resolved(callId); }

    @Override public List<JSONObject> unresolved() throws IOException {
        List<JSONObject> open = new ArrayList<>();
        try {
            for (ToolIntentLog.Pending p : intents.unresolved())
                open.add(new JSONObject().put("callId", p.callId).put("tool", p.tool).put("mutating", p.mutating).put("context", p.context));
        } catch (IOException e) { throw e; } catch (Exception e) { throw new IOException("INTENTS_UNREADABLE", e); }
        return open;
    }

    private File record(String name) throws IOException {
        if (name == null || !name.matches("[A-Za-z0-9._-]{1,160}")) throw new IOException("RECORD_BAD_NAME");
        return new File(new File(dir, RECORDS), name + ".json");
    }

    static String read(File file) throws IOException { return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8); }

    static void writeAtomically(File file, String text) throws IOException {
        File next = new File(file.getParentFile(), "." + file.getName() + ".next");
        Files.write(next.toPath(), text.getBytes(StandardCharsets.UTF_8));
        Files.move(next.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
