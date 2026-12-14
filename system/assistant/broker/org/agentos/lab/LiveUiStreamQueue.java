// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * One turn's streaming Live UI lane: takes the blocks {@link LiveUiStreamParser} finds in the reply and applies them on
 * one worker thread, strictly in stream order, through {@code liveui/stream/apply} ({@link LiveUiActions}); when the
 * turn ends, {@code liveui/stream/commit} records the round as one version of the personal branch, so one
 * {@code liveui/undo} takes the whole round back.
 *
 * <p>Never on the reader thread: the parser's callbacks only queue. Blocks that arrive while a hot cut is in flight
 * are applied together in the next one (each cut reloads the app's React runtime, so a fast stream does not become a
 * train of reloads). A failure costs one block, never the stream: the broker keeps the workspace as it was before that
 * block, and the next block goes on. A busy hot patcher ({@code LIVE_UI_BUSY}) is waited out a few times.
 *
 * <p>Progress is published on the live data bus as {@value #TOPIC} ({@code livedata/set}, no hot cut): the app's
 * streaming board shows a breathing placeholder for the block being written ({@code pending}) and knows when the round
 * is over. Every published value has a short ttl, so a broker that dies mid-stream leaves no spinner behind.
 */
final class LiveUiStreamQueue implements LiveUiStreamParser.Sink {
    static final String TOPIC = "liveui.stream";
    static final long STREAMING_TTL_MS = 120_000;
    static final long DONE_TTL_MS = 60_000;
    static final int BUSY_RETRIES = 6;
    static final long BUSY_BACKOFF_MS = 500;

    /** {@link LiveOsFamilies#dispatch} on the phone; tests stand in. */
    interface Dispatch { JSONObject call(String action, JSONObject spec, String caller) throws Exception; }

    private final Dispatch dispatch;
    private final String thread, turn;
    private final long waitMs;
    private final long busyBackoffMs;
    private final ExecutorService work, status;
    private final Deque<LiveUiStreamParser.Block> queue = new ArrayDeque<>();
    /** id → last result ({@code status}: streaming, applied, failed, removed; {@code code} when failed). */
    private final Map<String, JSONObject> results = new LinkedHashMap<>();
    private final List<JSONObject> log = new ArrayList<>();
    private String pending;
    private String state = "streaming";
    private int applied;
    private boolean anyLive;
    private JSONObject committed;
    /** A block marker was seen: only then does the lane run at all (a turn without blocks starts no thread). */
    private boolean touched;

    LiveUiStreamQueue(Dispatch dispatch, String thread, String turn) { this(dispatch, thread, turn, LiveUiActions.DEFAULT_WAIT_MS, BUSY_BACKOFF_MS); }

    LiveUiStreamQueue(Dispatch dispatch, String thread, String turn, long waitMs, long busyBackoffMs) {
        this.dispatch = dispatch;
        this.thread = thread;
        this.turn = turn;
        this.waitMs = waitMs;
        this.busyBackoffMs = busyBackoffMs;
        this.work = Executors.newSingleThreadExecutor(r -> daemon(r, "liveui-stream-" + turn));
        this.status = Executors.newSingleThreadExecutor(r -> daemon(r, "liveui-stream-status-" + turn));
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    // ------------------------------------------------------------------------------------------------- sink

    @Override public synchronized void opened(LiveUiStreamParser.Header header) {
        touched = true;
        pending = header.id;
        put(header.id, result(header.id, "upsert", "streaming", null, null));
        publish();
    }

    @Override public void block(LiveUiStreamParser.Block block) {
        synchronized (this) { queue.add(block); touched = true; }
        submit(this::drain);
    }

    @Override public synchronized void rejected(String id, String code, String detail) {
        touched = true;
        if (id.equals(pending)) pending = null;
        JSONObject r = result(id, "upsert", "failed", code, detail);
        if (!id.isEmpty()) put(id, r);
        log.add(r);
        System.err.println("liveui stream " + turn + ": block '" + id + "' skipped: " + code + " " + detail);
        publish();
    }

    @Override public void finished(String outcome) {
        boolean any;
        synchronized (this) { any = touched; }
        if (any) submit(() -> commit(outcome));
        else status.shutdown(); // nothing was ever published: no status thread to keep
        work.shutdown();
    }

    /** Waits until every queued block and the commit ran (tests; a finished turn's lane ends by itself). */
    boolean awaitDone(long millis) throws InterruptedException {
        boolean done = work.awaitTermination(millis, TimeUnit.MILLISECONDS);
        status.shutdown();
        return done && status.awaitTermination(millis, TimeUnit.MILLISECONDS);
    }

    synchronized List<JSONObject> log() { return new ArrayList<>(log); }
    synchronized JSONObject committed() { return committed; }

    // ------------------------------------------------------------------------------------------------- worker

    private void submit(Runnable task) {
        try { work.execute(task); }
        catch (java.util.concurrent.RejectedExecutionException late) { System.err.println("liveui stream " + turn + ": block after the turn ended, dropped"); }
    }

    /** Applies everything queued so far as one hot cut (the broker falls back to one block at a time on failure). */
    private void drain() {
        List<LiveUiStreamParser.Block> batch = new ArrayList<>();
        synchronized (this) { while (!queue.isEmpty()) batch.add(queue.poll()); }
        if (batch.isEmpty()) return;
        try {
            JSONArray blocks = new JSONArray();
            for (LiveUiStreamParser.Block b : batch) {
                JSONObject one = new JSONObject().put("seq", b.seq).put("id", b.id()).put("target", b.target()).put("action", b.action());
                if (b.source != null) one.put("content", b.source);
                blocks.put(one);
            }
            JSONObject answer = call("liveui/stream/apply", new JSONObject().put("turn", turn).put("blocks", blocks).put("waitMs", waitMs));
            JSONArray each = answer.optJSONArray("results");
            synchronized (this) {
                if (each != null) for (int n = 0; n < each.length(); n++) {
                    JSONObject r = each.getJSONObject(n);
                    String id = r.optString("id");
                    String s = r.optString("status");
                    if (s.equals("applied") || s.equals("removed") || s.equals("reset")) { applied++; anyLive = true; }
                    if (s.equals("reset")) results.clear();
                    if (!id.isEmpty()) put(id, r);
                    log.add(r);
                    if (id.equals(pending) && !s.equals("streaming")) pending = null;
                    System.err.println("liveui stream " + turn + ": " + r.optString("action", "upsert") + " '" + id + "' " + s
                            + (r.has("code") ? " " + r.optString("code") : "") + " (" + answer.optString("outcome") + ", " + answer.optDouble("totalMs", 0) + " ms)");
                }
                publish();
            }
        } catch (Exception failed) {
            String code = failed instanceof HotPatchRejected ? ((HotPatchRejected) failed).code : failed.getClass().getSimpleName();
            synchronized (this) {
                for (LiveUiStreamParser.Block b : batch) {
                    JSONObject r = result(b.id(), b.action(), "failed", code, String.valueOf(failed.getMessage()));
                    if (!b.id().isEmpty()) put(b.id(), r);
                    log.add(r);
                    if (b.id().equals(pending)) pending = null;
                }
                System.err.println("liveui stream " + turn + ": " + batch.size() + " block(s) not applied: " + code + " " + failed.getMessage());
                publish();
            }
        }
    }

    /** The round is over: one version for all of it (when anything went live), then the board stops breathing. */
    private void commit(String outcome) {
        drain();
        JSONObject out = null;
        if (anyLive()) {
            try {
                out = call("liveui/stream/commit", new JSONObject().put("turn", turn).put("summary", summary()));
            } catch (Exception unrecorded) {
                out = result("", "commit", "failed", "LIVE_UI_STREAM_UNRECORDED", String.valueOf(unrecorded.getMessage()));
                System.err.println("liveui stream " + turn + ": round not recorded: " + unrecorded.getMessage());
            }
        }
        synchronized (this) {
            committed = out;
            state = "done";
            pending = null;
            publish();
        }
        // The last value is queued; the status thread ends once it is sent (no idle thread per finished turn).
        status.shutdown();
    }

    private synchronized boolean anyLive() { return anyLive; }

    /** One dispatch, waiting out a busy hot patcher (another lane shipping) a few times. */
    private JSONObject call(String action, JSONObject spec) throws Exception {
        for (int attempt = 0; ; attempt++) {
            try {
                return dispatch.call(action, spec, thread);
            } catch (HotPatchRejected busy) {
                if (!"LIVE_UI_BUSY".equals(busy.code) || attempt >= BUSY_RETRIES) throw busy;
                Thread.sleep(busyBackoffMs * (attempt + 1));
            }
        }
    }

    private synchronized String summary() {
        List<String> ids = new ArrayList<>();
        for (JSONObject r : results.values()) {
            String s = r.optString("status");
            if (s.equals("applied") || s.equals("removed")) ids.add(r.optString("id"));
        }
        if (ids.isEmpty()) return "streamed UI";
        List<String> head = ids.subList(0, Math.min(4, ids.size()));
        return "streamed UI: " + String.join(", ", head) + (ids.size() > 4 ? " (+" + (ids.size() - 4) + ")" : "");
    }

    private void put(String id, JSONObject r) {
        results.remove(id); // last word wins, and moves to the end
        results.put(id, r);
        while (results.size() > LiveUiStreamParser.MAX_BLOCKS_PER_TURN) results.remove(results.keySet().iterator().next());
    }

    /** One result row; JSONException is checked on Android, and a row is never worth failing a lane for. */
    private static JSONObject result(String id, String action, String status, String code, String detail) {
        JSONObject r = new JSONObject();
        try {
            r.put("id", id).put("action", action).put("status", status);
            if (code != null) r.put("code", code);
            if (detail != null) r.put("detail", detail);
        } catch (Exception impossible) {
            // Only non-finite numbers are refused; there are none here.
        }
        return r;
    }

    /** The {@value #TOPIC} value, off the worker (livedata is a small file write, but never in a hot cut's way). */
    private void publish() {
        try { publishOrThrow(); }
        catch (Exception unavailable) { System.err.println("liveui stream " + turn + ": progress not built: " + unavailable.getMessage()); }
    }

    private void publishOrThrow() throws Exception {
        JSONArray blocks = new JSONArray();
        for (JSONObject r : results.values()) {
            JSONObject brief = new JSONObject().put("id", r.optString("id")).put("status", r.optString("status"));
            if (r.has("code")) brief.put("code", r.optString("code"));
            blocks.put(brief);
        }
        JSONObject value = new JSONObject().put("state", state).put("turn", turn).put("pending", pending == null ? JSONObject.NULL : pending)
                .put("applied", applied).put("blocks", blocks).put("atMs", System.currentTimeMillis());
        JSONObject spec = new JSONObject().put("topic", TOPIC).put("value", value).put("ttlMs", state.equals("done") ? DONE_TTL_MS : STREAMING_TTL_MS);
        try {
            status.execute(() -> {
                try { dispatch.call("livedata/set", spec, thread); }
                catch (Exception unavailable) { System.err.println("liveui stream " + turn + ": progress not published: " + unavailable.getMessage()); }
            });
        } catch (java.util.concurrent.RejectedExecutionException late) {
            // The lane already ended.
        }
    }
}
