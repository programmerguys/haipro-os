package org.agentos.lab;

import java.util.Locale;
import java.util.function.LongSupplier;

/**
 * Where one agy turn's time to first token went, as a single log line at its end:
 * {@code sessionMs} (agent process and ACP session ready, model selected), {@code prepareMs} (the
 * harness context composed), {@code promptWriteMs} ({@code session/prompt} written to the agent),
 * {@code firstChunkMs} (first streamed text or thought) and {@code totalMs}, each measured from the
 * turn's start; -1 for a stage the turn never reached. Only ids, durations and status codes are
 * logged: never the prompt, the context or the reply.
 */
final class TurnTimings {
    private final LongSupplier nanos;
    private final long start;
    private volatile long session = -1, prepare = -1, written = -1, firstChunk = -1;

    TurnTimings(LongSupplier nanos) { this.nanos = nanos; this.start = nanos.getAsLong(); }
    TurnTimings() { this(System::nanoTime); }

    private long since() { return Math.max(0, (nanos.getAsLong() - start) / 1_000_000L); }

    void sessionReady() { if (session < 0) session = since(); }
    /** The composer ran for [millis]. */
    void prepared(long millis) { if (prepare < 0) prepare = Math.max(0, millis); }
    void promptWritten() { if (written < 0) written = since(); }
    void firstChunk() { if (firstChunk < 0) firstChunk = since(); }
    long now() { return nanos.getAsLong(); }

    String line(String thread, String turn, String status, String error) {
        return String.format(Locale.ROOT, "agy ttft thread=%s turn=%s prepareMs=%d sessionMs=%d promptWriteMs=%d firstChunkMs=%d totalMs=%d status=%s%s",
                shortId(thread), shortId(turn), prepare, session, written, firstChunk, since(), status,
                error == null || error.isEmpty() ? "" : " error=" + error);
    }

    /**
     * Writes [line] to stderr and, on the phone (where the broker's stderr is discarded), to logcat
     * under {@link #TAG}: {@code adb logcat -s TakuTtft}. Reflection keeps this class free of
     * Android imports for the host tests.
     */
    static final String TAG = "TakuTtft";
    private static volatile java.lang.reflect.Method logInfo;
    private static volatile boolean logUnavailable;

    static void emit(String line) {
        System.err.println(line);
        if (logUnavailable) return;
        try {
            java.lang.reflect.Method method = logInfo;
            if (method == null) logInfo = method = Class.forName("android.util.Log").getMethod("i", String.class, String.class);
            method.invoke(null, TAG, line);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException unavailable) {
            logUnavailable = true;
        }
    }

    /** First 8 characters of an id: enough to match log lines, nothing else. */
    static String shortId(String id) {
        if (id == null) return "-";
        String clean = id.replaceAll("[^A-Za-z0-9-]", "");
        return clean.isEmpty() ? "-" : clean.substring(0, Math.min(8, clean.length()));
    }
}
