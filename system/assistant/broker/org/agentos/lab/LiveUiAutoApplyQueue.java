// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Live UI auto hot reload for one agent turn: every time a source file of the live-UI workspace lands on disk, the
 * phone hot-cuts to it. No protocol of its own: the triggers are the agent's ordinary file edits,
 * <ul>
 *   <li>agy's own edit tools ({@code tool_call_update} with an editing kind, {@code completed}: {@link #edited} with
 *       the absolute path, from AgyAcpRuntime through AgyAcpChat), and</li>
 *   <li>{@code liveui/write} ({@link LiveUiActions#write}: {@link #written} with the path key).</li>
 * </ul>
 *
 * <p>Each trigger asks for one {@code liveui/apply} with {@code record: false} on this turn's single worker thread,
 * so the cuts never run side by side and the personal branch is not flooded with intermediate versions. Edits that land
 * while a cut is in flight are merged into the next one (each cut reloads the app's React runtime: a fast run of edits
 * does not become a train of reloads). A cut that does not go live (compile error, rolled back, refused) is logged
 * and dropped quietly: the screen keeps what it showed, the agent's turn goes on, and the next edit (often the missing
 * second file of a pair) simply tries again. A busy hot patcher ({@code LIVE_UI_BUSY}) is waited out a few times.
 *
 * <p>When the turn ends ({@link #finished}), one last {@code liveui/apply} records the round as one version of the
 * personal branch, so one {@code liveui/undo} takes all of it back; it ships whatever is still not live and records
 * nothing when the round left the app as it was. Then both worker threads end: a turn that never touched the workspace
 * never starts one, and a finished one keeps none.
 *
 * <p>Progress is on the live data bus as {@value #TOPIC} ({@code livedata/set}, no hot cut): {@code applying} while
 * a cut is queued or running (the desktop shows a small "updating" pill), {@code live} between cuts, {@code done} at
 * the end. Every value has a short ttl, so a broker that dies mid-turn leaves no pill behind.
 */
final class LiveUiAutoApplyQueue {
    static final String TOPIC = "liveui.applying";
    static final long APPLYING_TTL_MS = 120_000;
    static final long SETTLED_TTL_MS = 15_000;
    static final int BUSY_RETRIES = 6;
    static final long BUSY_BACKOFF_MS = 500;
    /** Paths named in a round's version summary (the rest are counted). */
    static final int SUMMARY_PATHS = 3;
    static final int MAX_TRACKED_PATHS = 256;

    /** {@link LiveOsFamilies#dispatch} on the phone; tests stand in. */
    interface Dispatch { JSONObject call(String action, JSONObject spec, String caller) throws Exception; }

    /** Open turns' queues by thread, so a {@code liveui/write} of that conversation reaches its own turn's queue. */
    private static final Map<String, LiveUiAutoApplyQueue> OPEN = new ConcurrentHashMap<>();

    private final Dispatch dispatch;
    /** The workspace directory with a trailing separator: an edited path must start with it. */
    private final String root;
    private final String thread, turn;
    private final long waitMs, busyBackoffMs;
    private final Object lanes = new Object();
    private ExecutorService work, status;

    /** Keys edited this turn, in first-edit order. */
    private final Set<String> paths = new LinkedHashSet<>();
    private final List<JSONObject> log = new ArrayList<>();
    /** An edit landed after the running (or no) cut began: one more cut is owed. */
    private boolean dirty;
    /** A drain is queued or running on the worker. */
    private boolean draining;
    private boolean touched, closed;
    private int cuts, skipped;
    private String state = "live";
    private JSONObject committed;

    LiveUiAutoApplyQueue(Dispatch dispatch, File workspaceDir, String thread, String turn) {
        this(dispatch, workspaceDir, thread, turn, LiveUiActions.DEFAULT_WAIT_MS, BUSY_BACKOFF_MS);
    }

    LiveUiAutoApplyQueue(Dispatch dispatch, File workspaceDir, String thread, String turn, long waitMs, long busyBackoffMs) {
        this.dispatch = dispatch;
        String dir = workspaceDir.getPath();
        this.root = dir.endsWith("/") ? dir : dir + "/";
        this.thread = thread == null ? "" : thread;
        this.turn = turn == null ? "" : turn;
        this.waitMs = waitMs;
        this.busyBackoffMs = busyBackoffMs;
        if (!this.thread.isEmpty()) OPEN.put(this.thread, this);
    }

    // ------------------------------------------------------------------------------------------------ triggers

    /**
     * The path key of an absolute [path] inside the workspace's editable sources, else null. Nothing is resolved or
     * followed: a {@code file://} prefix is dropped, and anything with {@code .}/{@code ..} segments, a backslash, a
     * control character or a key {@link LiveUiWorkspace#checkPath} refuses (outside {@code src/}, a test, a native
     * folder…) is not a live-UI source.
     */
    String keyOf(String path) {
        if (path == null) return null;
        String p = path.startsWith("file://") ? path.substring("file://".length()) : path;
        if (!p.startsWith("/") || p.indexOf('\\') >= 0) return null;
        for (int i = 0; i < p.length(); i++) if (p.charAt(i) < 0x20 || p.charAt(i) == 0x7f) return null;
        for (String segment : p.split("/", -1)) if (segment.equals("..") || segment.equals(".")) return null;
        if (!p.startsWith(root)) return null;
        String key = p.substring(root.length());
        return LiveUiWorkspace.isSourceKey(key) ? key : null;
    }

    /** agy's edit tool finished writing [path] (absolute). True when it is a live-UI source and a cut is owed. */
    boolean edited(String path) {
        String key = keyOf(path);
        if (key == null) return false;
        return enqueue(key);
    }

    /**
     * {@code liveui/write} wrote (or deleted) [key] for [caller]: the caller's open turn hot-cuts it; with no turn of
     * that conversation open, the only open turn does (the workspace is one for the whole phone). False when no turn
     * is open: a write outside an agent turn keeps its old meaning (nothing goes live before {@code liveui/apply}).
     */
    static boolean written(String caller, String key) {
        LiveUiAutoApplyQueue queue = caller == null ? null : OPEN.get(caller);
        if (queue == null && OPEN.size() == 1) {
            for (LiveUiAutoApplyQueue only : OPEN.values()) queue = only;
        }
        return queue != null && LiveUiWorkspace.isSourceKey(key) && queue.enqueue(key);
    }

    /** Open turns (tests: none is left behind). */
    static int openTurns() { return OPEN.size(); }

    private boolean enqueue(String key) {
        synchronized (this) {
            if (closed) return false;
            touched = true;
            dirty = true;
            if (paths.size() < MAX_TRACKED_PATHS) paths.add(key);
            state = "applying";
            publish(key);
            if (draining) return true; // the running drain owes one more cut and takes this edit with it
            draining = true;
        }
        submit(this::drain);
        return true;
    }

    /** The turn ended: one version for the round (when anything changed), then the threads end. */
    void finished(String outcome) {
        boolean any;
        synchronized (this) {
            if (closed) return;
            closed = true;
            any = touched;
        }
        OPEN.remove(thread, this);
        if (any) submit(() -> commit(outcome));
        synchronized (lanes) {
            if (work != null) work.shutdown();
            if (!any && status != null) status.shutdown();
        }
    }

    /** Waits until every queued cut, the commit and the last status ran (tests; a finished turn's lane ends by itself). */
    boolean awaitDone(long millis) throws InterruptedException {
        ExecutorService w, s;
        synchronized (lanes) { w = work; s = status; }
        boolean done = w == null || w.awaitTermination(millis, TimeUnit.MILLISECONDS);
        if (s != null) {
            s.shutdown();
            done &= s.awaitTermination(millis, TimeUnit.MILLISECONDS);
        }
        return done;
    }

    /** True once neither worker thread is alive any more (or none was ever started). */
    boolean threadsEnded() {
        synchronized (lanes) { return (work == null || work.isTerminated()) && (status == null || status.isTerminated()); }
    }

    /** True when the turn started a worker at all (a turn without live-UI edits starts none). */
    boolean startedThreads() { synchronized (lanes) { return work != null || status != null; } }

    synchronized List<JSONObject> log() { return new ArrayList<>(log); }
    synchronized JSONObject committed() { return committed; }
    synchronized int cuts() { return cuts; }
    synchronized int skipped() { return skipped; }

    // ------------------------------------------------------------------------------------------------ worker

    private void submit(Runnable task) {
        try {
            synchronized (lanes) {
                if (work == null) work = Executors.newSingleThreadExecutor(r -> daemon(r, "liveui-auto-" + turn));
                work.execute(task);
            }
        } catch (RejectedExecutionException late) {
            System.err.println("liveui auto " + turn + ": edit after the turn ended, not hot-cut");
        }
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    /** Cuts until no edit is owed: edits that land during a cut are taken by the next one, together. */
    private void drain() {
        while (true) {
            List<String> batch;
            synchronized (this) {
                if (!dirty) {
                    draining = false;
                    if (!closed && state.equals("applying")) { state = "live"; publish(null); }
                    return;
                }
                dirty = false;
                batch = new ArrayList<>(paths);
            }
            cut(batch);
        }
    }

    /** One {@code liveui/apply} without a version. Never throws: a cut that does not go live is only logged. */
    private void cut(List<String> batch) {
        JSONObject row = new JSONObject();
        try {
            JSONObject answer = call("liveui/apply", new JSONObject().put("record", false).put("waitMs", waitMs)
                    .put("summary", "auto: " + brief(batch)));
            String outcome = answer.optString("outcome");
            boolean live = outcome.equals("committed") || outcome.equals("pending");
            row.put("outcome", outcome).put("live", live).put("totalMs", answer.optDouble("totalMs", 0));
            if (answer.has("errors")) row.put("errors", answer.get("errors"));
            if (answer.has("code")) row.put("code", answer.optString("code"));
            synchronized (this) {
                if (live) cuts++;
                else if (!outcome.equals("noop")) skipped++;
                log.add(row);
            }
            System.err.println("liveui auto " + turn + ": " + outcome + " (" + answer.optDouble("totalMs", 0) + " ms)"
                    + (live || outcome.equals("noop") ? "" : "; the screen keeps what it showed, the next edit tries again"));
        } catch (Exception failed) {
            String code = failed instanceof HotPatchRejected ? ((HotPatchRejected) failed).code : failed.getClass().getSimpleName();
            try { row.put("outcome", "error").put("live", false).put("code", code).put("detail", String.valueOf(failed.getMessage())); }
            catch (Exception impossible) { /* only non-finite numbers are refused */ }
            synchronized (this) { skipped++; log.add(row); }
            System.err.println("liveui auto " + turn + ": cut skipped: " + code + " " + failed.getMessage());
        }
    }

    /** The round as one version: whatever is not live yet is shipped, then recorded (nothing when nothing changed). */
    private void commit(String outcome) {
        JSONObject out;
        List<String> all;
        synchronized (this) { all = new ArrayList<>(paths); }
        try {
            out = call("liveui/apply", new JSONObject().put("waitMs", waitMs).put("summary", summary(all)));
        } catch (Exception unrecorded) {
            out = new JSONObject();
            String code = unrecorded instanceof HotPatchRejected ? ((HotPatchRejected) unrecorded).code : unrecorded.getClass().getSimpleName();
            try { out.put("outcome", "error").put("code", code).put("detail", String.valueOf(unrecorded.getMessage())); }
            catch (Exception impossible) { /* only non-finite numbers are refused */ }
        }
        System.err.println("liveui auto " + turn + " (" + outcome + "): round " + (out.optBoolean("recorded") ? "recorded as " + out.optString("revId") : "not recorded")
                + " (" + out.optString("outcome") + ")");
        synchronized (this) {
            committed = out;
            state = "done";
            publish(null);
        }
        // The last value is queued; the status thread ends once it is sent.
        synchronized (lanes) { if (status != null) status.shutdown(); }
    }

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

    static String summary(List<String> keys) { return keys.isEmpty() ? "agent edit" : "agent edit: " + brief(keys); }

    private static String brief(List<String> keys) {
        List<String> names = new ArrayList<>();
        for (String key : keys.subList(0, Math.min(SUMMARY_PATHS, keys.size()))) names.add(key.startsWith("src/") ? key.substring(4) : key);
        return String.join(", ", names) + (keys.size() > SUMMARY_PATHS ? " (+" + (keys.size() - SUMMARY_PATHS) + ")" : "");
    }

    /** The {@value #TOPIC} value, sent off the worker on its own thread (in order; never in a hot cut's way). */
    private void publish(String path) {
        JSONObject spec;
        try {
            JSONObject value = new JSONObject().put("state", state).put("turn", turn).put("cuts", cuts).put("skipped", skipped)
                    .put("atMs", System.currentTimeMillis());
            if (path != null) value.put("path", path);
            spec = new JSONObject().put("topic", TOPIC).put("value", value).put("ttlMs", state.equals("applying") ? APPLYING_TTL_MS : SETTLED_TTL_MS);
        } catch (Exception unbuilt) {
            return;
        }
        try {
            synchronized (lanes) {
                if (status == null) status = Executors.newSingleThreadExecutor(r -> daemon(r, "liveui-auto-status-" + turn));
                status.execute(() -> {
                    try { dispatch.call("livedata/set", spec, thread); }
                    catch (Exception unavailable) { System.err.println("liveui auto " + turn + ": progress not published: " + unavailable.getMessage()); }
                });
            }
        } catch (RejectedExecutionException late) {
            // The lane already ended.
        }
    }

    /** For tests and logs. */
    @Override public synchronized String toString() {
        return "LiveUiAutoApplyQueue{" + turn + " " + state + " cuts=" + cuts + " skipped=" + skipped + " paths=" + new JSONArray(paths) + "}";
    }
}
