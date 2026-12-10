// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * {@code fusion/entry/oneshot}: translate or explain selected text with one bounded model call that belongs to no
 * conversation (contract §3.5): {@link AgyOneShot} opens a fresh, tool-free session and keeps nothing, so the
 * answer is never in {@code sessions/list} and nothing reaches a chat. The answer goes back to the caller only.
 *
 * <ul>
 *   <li>At most {@link #MAX_CONCURRENT} calls run at once; one more answers {@code ENTRY_BUSY} at once.</li>
 *   <li>A caller may name a {@code requestId}; {@code {kind: "cancel", requestId}} then ends the wait of that call
 *       with {@code ENTRY_CANCELLED} (the user closed the action bar). The model's late reply is discarded.</li>
 *   <li>The instructions are the built-in ones unless the caller passes {@code prompt} (Home passes the
 *       {@code fusion.entry.params} {@code translatePrompt} / {@code explainPrompt}, ≤ 512 chars).</li>
 *   <li>Each slot is a {@link Permit} released exactly once: by the call when its body ran, or by the caller when
 *       the call was cancelled (cancel, a repeated {@code requestId}, timeout) before its body ever started — a
 *       cancelled {@code FutureTask} never runs its body, so a {@code finally} there alone would leak the slot.</li>
 * </ul>
 */
final class FusionEntryOneShot {
    static final int MAX_CONCURRENT = 2, MAX_TEXT_CHARS = 8000, MAX_PROMPT_CHARS = 512;
    static final long TIMEOUT_MS = 30_000;
    static final String BUSY = "ENTRY_BUSY", CANCELLED = "ENTRY_CANCELLED", TIMEOUT = "ENTRY_ONESHOT_TIMEOUT",
            FAILED = "ENTRY_ONESHOT_FAILED", UNAVAILABLE = "ENTRY_MODEL_UNAVAILABLE";
    static final Map<String, String> DEFAULT_PROMPTS = Map.of(
            "translate", "Translate the selected text into the user's language. Reply with the translation only.",
            "explain", "Explain the selected text briefly in the user's language.");
    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    /** The model: the phone's is {@link #AGY}. */
    interface Model {
        boolean ready();
        String complete(String instructions, String text, long timeoutMs) throws Exception;
    }

    static final Model AGY = new Model() {
        public boolean ready() { return AgyOneShot.ready(); }
        public String complete(String instructions, String text, long timeoutMs) throws Exception {
            return AgyOneShot.complete("", instructions,
                    new JSONArray().put(new JSONObject().put("type", "text").put("text", text)), timeoutMs);
        }
    };

    private final Model model;
    private final long timeoutMs;
    private final Semaphore slots = new Semaphore(MAX_CONCURRENT);
    private final Map<String, Future<String>> running = new ConcurrentHashMap<>();
    private final ExecutorService worker;

    /**
     * One acquired slot. {@code started} is claimed once, by the body (it runs and releases in its {@code finally})
     * or by the caller after a cancel (the body will never run, so the caller releases); {@code released} makes the
     * release happen at most once whatever the order.
     */
    private final class Permit {
        private final AtomicBoolean started = new AtomicBoolean(), released = new AtomicBoolean();
        boolean claimStart() { return started.compareAndSet(false, true); }
        void release() { if (released.compareAndSet(false, true)) slots.release(); }
        /** After a cancel: free the slot if the body never started (and now never will). */
        void releaseIfNeverStarted() { if (claimStart()) release(); }
    }

    FusionEntryOneShot(Model model, long timeoutMs) {
        this(model, timeoutMs, Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "fusion-entry-oneshot");
            t.setDaemon(true);
            return t;
        }));
    }

    /** With [worker] as the executor (tests pass a queued one so a call can be cancelled before it starts). */
    FusionEntryOneShot(Model model, long timeoutMs, ExecutorService worker) {
        this.model = model;
        this.timeoutMs = timeoutMs;
        this.worker = worker;
    }

    JSONObject control(JSONObject spec) throws Exception {
        String kind = FusionSavedStore.string(spec, "kind", 16, true);
        if (kind.equals("cancel")) {
            for (String key : keys(spec)) if (!Set.of("kind", "requestId").contains(key)) throw new IllegalArgumentException(FusionSavedStore.INVALID);
            String id = requestId(spec, true);
            Future<String> call = running.get(id);
            boolean cancelled = call != null && call.cancel(true);
            return new JSONObject().put("requestId", id).put("cancelled", cancelled);
        }
        if (!DEFAULT_PROMPTS.containsKey(kind)) throw new IllegalArgumentException(FusionSavedStore.INVALID);
        for (String key : keys(spec)) if (!Set.of("kind", "text", "prompt", "requestId").contains(key)) throw new IllegalArgumentException(FusionSavedStore.INVALID);
        String text = FusionSavedStore.string(spec, "text", MAX_TEXT_CHARS, true);
        if (text.isBlank()) throw new IllegalArgumentException(FusionSavedStore.INVALID);
        String prompt = FusionSavedStore.string(spec, "prompt", MAX_PROMPT_CHARS, false);
        String instructions = prompt == null || prompt.isBlank() ? DEFAULT_PROMPTS.get(kind) : prompt;
        String id = requestId(spec, false);
        if (id == null) id = "r" + Long.toHexString(System.nanoTime());
        if (!model.ready()) throw new IllegalStateException(UNAVAILABLE);
        if (!slots.tryAcquire()) throw new IllegalStateException(BUSY);
        Permit permit = new Permit();
        Future<String> call;
        try {
            call = worker.submit(() -> {
                if (!permit.claimStart()) throw new CancellationException();
                try { return model.complete(instructions, text, timeoutMs); }
                finally { permit.release(); }
            });
        } catch (RuntimeException rejected) {
            permit.release();
            throw new IllegalStateException(FAILED);
        }
        if (running.putIfAbsent(id, call) != null) {
            call.cancel(true);
            permit.releaseIfNeverStarted();
            throw new IllegalArgumentException(FusionSavedStore.INVALID);
        }
        try {
            String result = call.get(timeoutMs + 1_000, TimeUnit.MILLISECONDS);
            return new JSONObject().put("kind", kind).put("requestId", id).put("result", result)
                    .put("chars", result.codePointCount(0, result.length()));
        } catch (CancellationException cancelled) {
            throw new IllegalStateException(CANCELLED);
        } catch (TimeoutException late) {
            call.cancel(true);
            throw new IllegalStateException(TIMEOUT);
        } catch (InterruptedException interrupted) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException(CANCELLED);
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof java.net.SocketTimeoutException) throw new IllegalStateException(TIMEOUT);
            if (cause instanceof InterruptedException) throw new IllegalStateException(CANCELLED);
            System.err.println("HaiPro Fusion one-shot " + kind + " failed: " + cause);
            throw new IllegalStateException(FAILED);
        } finally {
            running.remove(id, call);
            // Every way out: a call cancelled before its body ran never reaches the body's finally.
            if (call.isCancelled()) permit.releaseIfNeverStarted();
        }
    }

    int inFlight() { return MAX_CONCURRENT - slots.availablePermits(); }

    /** Whether a call named [id] is waiting or running (tests). */
    boolean pending(String id) { return running.containsKey(id); }

    private static String requestId(JSONObject spec, boolean required) {
        String id = FusionSavedStore.string(spec, "requestId", 64, required);
        if (id != null && !REQUEST_ID.matcher(id).matches()) throw new IllegalArgumentException(FusionSavedStore.INVALID);
        return id;
    }

    private static java.util.List<String> keys(JSONObject spec) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (java.util.Iterator<String> it = spec.keys(); it.hasNext(); ) out.add(it.next());
        return out;
    }

    void close() { worker.shutdownNow(); }
}
