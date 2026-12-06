package org.agentos.lab;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro delegated agent work on the owner's machines (a Mac mini, a MacBook Air): the phone hands a prompt to a
 * local agent CLI on one machine ({@code delegate/start}), lets go, and hears back when it ends.
 *
 * <p>Every call to a machine is a synchronous signed {@code delegate.*} task over {@link RemoteNodeBridge#call}
 * (direct or through the Connect relay), so each answer is signed by that machine. This class keeps the phone's
 * own record of every delegated run ({@code <runtime>/haipro/delegates.json}, owner-only) so listing and status
 * work while a machine is asleep.
 *
 * <p>When a run ends the machine queues a signed {@code delegate.result} connector event; the phone pulls it with
 * {@code remote/events/poll} (in the background for nodes with {@code pollSeconds}), {@link RemoteNodeBridge#ingest}
 * verifies it and hands it to {@link #onRemoteEvent}. The first terminal state for a task is applied once (later
 * copies, a status refresh that saw the same end, or a replayed event change nothing) and published on the
 * first-party {@code remote_delegate} source. With {@code notifyThreadId} (the Single Chat thread), start also arms
 * a one-shot event wait for that conversation on {@code remote_delegate}, the same mechanism as the agent's own
 * {@code events/wait}, so the result wakes Single Chat by itself; the wait is re-armed while other runs for that
 * thread are still going.
 */
final class RemoteDelegateManager {
    static final int VERSION = 1;
    static final String START = "delegate.start", STATUS = "delegate.status", LIST = "delegate.list", CANCEL = "delegate.cancel",
            RESULT_TOPIC = "delegate.result";
    static final Set<String> ACTIONS = Set.of("delegate/nodes", "delegate/start", "delegate/status", "delegate/list", "delegate/cancel");
    static final Set<String> STATES = Set.of("running", "completed", "failed", "cancelled");
    static final Set<String> TERMINAL = Set.of("completed", "failed", "cancelled");
    static final int MAX_TASKS = 300, MAX_PROMPT = 16_000, MAX_TITLE = 120, MAX_SUMMARY = 1000;
    static final long DEFAULT_TIMEOUT_SEC = 1800, WAIT_MARGIN_MS = 10 * 60_000L;
    static final int MAX_DELIVERY_ATTEMPTS = 10;

    /** Arms the Single Chat wake for one conversation; production uses {@link #busWaker}. Returns {armed, via, reason?}. */
    interface Waker { JSONObject arm(String threadId, long timeoutMs, String note) throws Exception; }

    private final ProactiveEventBus.Persistence persistence;
    private final RemoteNodeBridge remote;
    private final RemoteNodeBridge.Publisher publisher;
    private final Waker waker;
    private final LongSupplier clock;
    private final SecureRandom random = new SecureRandom();
    private JSONObject state;

    RemoteDelegateManager(ProactiveEventBus.Persistence persistence, RemoteNodeBridge remote, RemoteNodeBridge.Publisher publisher,
                          Waker waker, LongSupplier clock) throws Exception {
        this.persistence = persistence;
        this.remote = remote;
        this.publisher = publisher;
        this.waker = waker;
        this.clock = clock;
        JSONObject loaded = persistence.load();
        if (loaded != null && loaded.optInt("version") != VERSION) throw new IllegalStateException("DELEGATE_STORE_UNSUPPORTED_VERSION");
        state = loaded == null ? new JSONObject().put("version", VERSION).put("tasks", new JSONObject()) : loaded;
    }

    // ---------------------------------------------------------------- state

    private interface Change<T> { T apply(JSONObject next) throws Exception; }

    private synchronized <T> T change(Change<T> operation) throws Exception {
        JSONObject next = new JSONObject(state.toString());
        T result = operation.apply(next);
        prune(next);
        persistence.save(next);
        state = next;
        return result;
    }

    private static void prune(JSONObject next) throws Exception {
        JSONObject tasks = next.getJSONObject("tasks");
        if (tasks.length() <= MAX_TASKS) return;
        List<JSONObject> closed = new ArrayList<>();
        for (Iterator<String> it = tasks.keys(); it.hasNext(); ) {
            JSONObject row = tasks.getJSONObject(it.next());
            if (TERMINAL.contains(row.optString("status")) || "start_failed".equals(row.optString("status"))) closed.add(row);
        }
        closed.sort(Comparator.comparingLong(r -> r.optLong("updatedAt")));
        for (int i = 0; i < closed.size() && tasks.length() > MAX_TASKS; i++) tasks.remove(closed.get(i).getString("taskId"));
    }

    /** Creation order, so tasks started in the same millisecond still list newest first. */
    private static long seq(JSONObject next) throws Exception {
        long value = next.optLong("nextSeq", 1);
        next.put("nextSeq", value + 1);
        return value;
    }

    synchronized JSONObject snapshot() throws Exception { return new JSONObject(state.toString()); }

    private synchronized JSONObject row(String taskId) throws Exception {
        JSONObject row = state.getJSONObject("tasks").optJSONObject(taskId == null ? "" : taskId);
        return row == null ? null : new JSONObject(row.toString());
    }

    private JSONObject requireRow(String taskId) throws Exception {
        if (taskId == null || !taskId.matches("dg_[0-9a-f]{8,32}")) throw new IllegalArgumentException("DELEGATE_ID_INVALID");
        JSONObject row = row(taskId);
        if (row == null) throw new IllegalArgumentException("DELEGATE_NOT_FOUND");
        return row;
    }

    // ---------------------------------------------------------------- dispatch

    JSONObject control(String action, JSONObject spec) throws Exception {
        switch (action) {
            case "delegate/nodes": return nodes(spec);
            case "delegate/start": return start(spec);
            case "delegate/status": return status(spec);
            case "delegate/list": return list(spec);
            case "delegate/cancel": return cancel(spec);
            default: throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        }
    }

    private static boolean lists(JSONObject node, String task) {
        JSONArray tasks = node.optJSONArray("tasks");
        for (int i = 0; tasks != null && i < tasks.length(); i++) if (task.equals(tasks.optString(i))) return true;
        return false;
    }

    /** The node delegated work goes to: the requested one, else {@code delegateDefaultNode}, else the first that can run it. */
    private JSONObject pickNode(String requested) throws Exception {
        if (requested != null && !requested.isEmpty()) {
            JSONObject node = remote.configuredNode(requested);
            if (!lists(node, START)) throw new SecurityException("DELEGATE_NODE_NOT_ENABLED");
            return node;
        }
        String preferred = remote.delegateDefaultNode();
        JSONObject first = null;
        for (JSONObject node : remote.configuredNodes()) {
            if (!lists(node, START)) continue;
            if (node.getString("id").equals(preferred)) return node;
            if (first == null) first = node;
        }
        if (first == null) throw new IllegalStateException("DELEGATE_NO_NODE");
        return first;
    }

    // ---------------------------------------------------------------- operations

    /** `delegate/nodes`: the machines that accept delegated work, with labels, readiness, last pull and local load. */
    JSONObject nodes(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of());
        JSONObject all = remote.nodes(new JSONObject());
        String preferred = remote.delegateDefaultNode(), fallback = "";
        JSONArray rows = new JSONArray(), source = all.getJSONArray("nodes");
        for (int i = 0; i < source.length(); i++) {
            JSONObject node = source.getJSONObject(i);
            if (!lists(node, START)) continue;
            String id = node.getString("id");
            if (fallback.isEmpty()) fallback = id;
            JSONArray delegateTasks = new JSONArray();
            for (String task : List.of(START, STATUS, LIST, CANCEL)) if (lists(node, task)) delegateTasks.put(task);
            JSONObject row = new JSONObject().put("id", id).put("label", node.optString("label", id))
                    .put("labels", node.optJSONArray("labels") == null ? new JSONArray() : node.getJSONArray("labels"))
                    .put("transport", node.optString("transport", "direct")).put("tasks", delegateTasks)
                    .put("secretReady", node.optBoolean("secretReady")).put("pollSeconds", node.optInt("pollSeconds", 0));
            if (node.has("poll")) row.put("lastPoll", node.getJSONObject("poll"));
            if (node.has("connect")) row.put("connect", node.getJSONObject("connect"));
            int running = 0;
            long lastSeen = 0;
            synchronized (this) {
                JSONObject tasks = state.getJSONObject("tasks");
                for (Iterator<String> it = tasks.keys(); it.hasNext(); ) {
                    JSONObject t = tasks.getJSONObject(it.next());
                    if (!id.equals(t.optString("nodeId"))) continue;
                    if ("running".equals(t.optString("status"))) running++;
                    lastSeen = Math.max(lastSeen, t.optLong("lastHeardAt"));
                }
            }
            rows.put(row.put("running", running).put("lastHeardAt", lastSeen));
        }
        String chosen = "";
        for (int i = 0; i < rows.length(); i++) if (rows.getJSONObject(i).getString("id").equals(preferred)) chosen = preferred;
        if (chosen.isEmpty()) chosen = fallback;
        for (int i = 0; i < rows.length(); i++) rows.getJSONObject(i).put("default", rows.getJSONObject(i).getString("id").equals(chosen));
        return new JSONObject().put("nodes", rows).put("defaultNode", chosen).put("errors", all.getJSONArray("errors"));
    }

    /**
     * `delegate/start`: hand one prompt to a runner on one machine. Returns at once with the task ID; the outcome
     * arrives later as a `remote_delegate` event (and wakes {@code notifyThreadId} when given).
     */
    JSONObject start(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("nodeId", "title", "prompt", "runner", "model", "cwd", "timeoutSec", "notifyThreadId"));
        String title = ProactiveEventSources.clip(spec.optString("title"), MAX_TITLE + 1, false);
        if (title.isEmpty() || title.length() > MAX_TITLE) throw new IllegalArgumentException("DELEGATE_TITLE_INVALID");
        String prompt = spec.optString("prompt");
        if (prompt.trim().isEmpty() || prompt.length() > MAX_PROMPT) throw new IllegalArgumentException("DELEGATE_PROMPT_INVALID");
        String runner = spec.optString("runner");
        if (!runner.matches("[a-z][a-z0-9_.-]{0,63}")) throw new IllegalArgumentException("DELEGATE_RUNNER_INVALID");
        String model = spec.optString("model");
        if (!model.isEmpty() && !model.matches("[A-Za-z0-9][A-Za-z0-9_.:/@-]{0,79}")) throw new IllegalArgumentException("DELEGATE_MODEL_INVALID");
        String cwd = spec.optString("cwd");
        if (!cwd.isEmpty() && (!cwd.startsWith("/") || cwd.length() > 1024)) throw new IllegalArgumentException("DELEGATE_CWD_INVALID");
        long timeoutSec = 0;
        if (spec.has("timeoutSec")) {
            Object raw = spec.opt("timeoutSec");
            if (!(raw instanceof Number n) || n.doubleValue() != n.longValue() || n.longValue() < 30 || n.longValue() > 4 * 3600)
                throw new IllegalArgumentException("DELEGATE_TIMEOUT_INVALID");
            timeoutSec = n.longValue();
        }
        String thread = spec.optString("notifyThreadId");
        if (!thread.isEmpty() && !thread.matches("[a-f0-9-]{36}")) throw new IllegalArgumentException("DELEGATE_THREAD_INVALID");
        JSONObject node = pickNode(spec.optString("nodeId"));
        String nodeId = node.getString("id"), label = node.optString("label", nodeId);
        byte[] nonce = new byte[12];
        random.nextBytes(nonce);
        String taskId = "dg_" + RemoteNodeBridge.hex(nonce);
        JSONObject input = new JSONObject().put("taskId", taskId).put("title", title).put("prompt", prompt).put("runner", runner);
        if (!model.isEmpty()) input.put("model", model);
        if (!cwd.isEmpty()) input.put("cwd", cwd);
        if (timeoutSec > 0) input.put("timeoutSec", timeoutSec);
        long now = clock.getAsLong();
        JSONObject answer;
        try {
            answer = remote.call(nodeId, START, input);
        } catch (Exception refused) {
            String error = String.valueOf(refused.getMessage());
            change(next -> next.getJSONObject("tasks").put(taskId, new JSONObject().put("taskId", taskId).put("seq", seq(next)).put("nodeId", nodeId)
                    .put("nodeLabel", label).put("title", title).put("runner", runner).put("status", "start_failed").put("error", error)
                    .put("threadId", thread).put("createdAt", now).put("updatedAt", now)));
            throw refused;
        }
        if (!taskId.equals(answer.optString("taskId"))) throw new SecurityException("DELEGATE_ANSWER_MISMATCH");
        String status = STATES.contains(answer.optString("status")) ? answer.getString("status") : "running";
        long timeout = timeoutSec > 0 ? timeoutSec : DEFAULT_TIMEOUT_SEC;
        JSONObject record = change(next -> {
            JSONObject row = new JSONObject().put("taskId", taskId).put("seq", seq(next)).put("nodeId", nodeId).put("nodeLabel", label)
                    .put("title", title).put("runner", runner).put("model", model).put("cwd", answer.optString("cwd", cwd)).put("status", "running")
                    .put("timeoutSec", timeout).put("threadId", thread).put("promptChars", prompt.length())
                    .put("createdAt", now).put("updatedAt", now).put("lastHeardAt", now);
            next.getJSONObject("tasks").put(taskId, row);
            return new JSONObject(row.toString());
        });
        if (TERMINAL.contains(status)) apply(nodeId, answer, "start");  // A run that ended before the answer left the machine.
        JSONObject out = new JSONObject().put("taskId", taskId).put("status", "running").put("nodeId", nodeId).put("nodeLabel", label)
                .put("title", title).put("runner", runner).put("cwd", record.optString("cwd"));
        if (!thread.isEmpty()) out.put("notify", TERMINAL.contains(status)
                ? new JSONObject().put("threadId", thread).put("armed", false).put("reason", "already_finished") : arm(thread, waitTimeout(thread)));
        return out;
    }

    /** `delegate/status`: the phone's record, refreshed from the machine while the run is open (unless {@code refresh:false}). */
    JSONObject status(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("taskId", "refresh"));
        JSONObject row = requireRow(spec.optString("taskId"));
        JSONObject live = null;
        String refreshError = null;
        if (spec.optBoolean("refresh", true) && "running".equals(row.optString("status"))) {
            try {
                live = remote.call(row.getString("nodeId"), STATUS, new JSONObject().put("taskId", row.getString("taskId")));
                heard(row.getString("taskId"), live);
                if (TERMINAL.contains(live.optString("status"))) apply(row.getString("nodeId"), live, "status");
            } catch (Exception unreachable) { refreshError = String.valueOf(unreachable.getMessage()); }
        }
        JSONObject out = new JSONObject().put("task", row(row.getString("taskId")));
        if (live != null) out.put("live", new JSONObject().put("status", live.optString("status")).put("elapsedMs", live.optLong("elapsedMs"))
                .put("summary", ProactiveEventSources.clip(live.optString("summary"), MAX_SUMMARY, true))
                .put("outputTail", ProactiveEventSources.clip(live.optString("outputTail"), 1000, true)));
        if (refreshError != null) out.put("refreshError", refreshError);
        return out;
    }

    /** `delegate/list`: the phone's records, newest first; {@code refresh:true} also asks each machine with open runs. */
    JSONObject list(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("nodeId", "status", "limit", "refresh"));
        String nodeFilter = spec.optString("nodeId"), statusFilter = spec.optString("status");
        if (!statusFilter.isEmpty() && !STATES.contains(statusFilter) && !"start_failed".equals(statusFilter))
            throw new IllegalArgumentException("DELEGATE_STATUS_INVALID");
        int limit = Math.max(1, Math.min(100, spec.optInt("limit", 20)));
        JSONArray refreshErrors = new JSONArray();
        if (spec.optBoolean("refresh")) {
            Set<String> open = new LinkedHashSet<>();
            synchronized (this) {
                JSONObject tasks = state.getJSONObject("tasks");
                for (Iterator<String> it = tasks.keys(); it.hasNext(); ) {
                    JSONObject t = tasks.getJSONObject(it.next());
                    if ("running".equals(t.optString("status")) && (nodeFilter.isEmpty() || nodeFilter.equals(t.optString("nodeId")))) open.add(t.getString("nodeId"));
                }
            }
            for (String nodeId : open) {
                try {
                    JSONArray rows = remote.call(nodeId, LIST, new JSONObject().put("limit", 50)).optJSONArray("tasks");
                    for (int i = 0; rows != null && i < rows.length(); i++) {
                        JSONObject live = rows.getJSONObject(i);
                        JSONObject mine = row(live.optString("taskId"));
                        if (mine == null || !nodeId.equals(mine.optString("nodeId"))) continue;
                        heard(mine.getString("taskId"), live);
                        if (TERMINAL.contains(live.optString("status"))) apply(nodeId, live, "list");
                    }
                } catch (Exception unreachable) {
                    refreshErrors.put(new JSONObject().put("nodeId", nodeId).put("error", String.valueOf(unreachable.getMessage())));
                }
            }
        }
        List<JSONObject> rows = new ArrayList<>();
        int running = 0;
        synchronized (this) {
            JSONObject tasks = state.getJSONObject("tasks");
            for (Iterator<String> it = tasks.keys(); it.hasNext(); ) {
                JSONObject t = tasks.getJSONObject(it.next());
                if (!nodeFilter.isEmpty() && !nodeFilter.equals(t.optString("nodeId"))) continue;
                if ("running".equals(t.optString("status"))) running++;
                if (!statusFilter.isEmpty() && !statusFilter.equals(t.optString("status"))) continue;
                rows.add(new JSONObject(t.toString()));
            }
        }
        rows.sort(Comparator.<JSONObject>comparingLong(t -> t.optLong("createdAt")).thenComparingLong(t -> t.optLong("seq")).reversed());
        JSONObject out = new JSONObject().put("tasks", new JSONArray(rows.subList(0, Math.min(limit, rows.size())))).put("running", running)
                .put("total", rows.size());
        if (refreshErrors.length() > 0) out.put("refreshErrors", refreshErrors);
        return out;
    }

    /** `delegate/cancel`: stop an open run on its machine (SIGTERM, then SIGKILL, to its whole process group). */
    JSONObject cancel(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("taskId"));
        JSONObject row = requireRow(spec.optString("taskId"));
        if (!"running".equals(row.optString("status"))) return new JSONObject().put("task", row).put("alreadyFinished", true);
        JSONObject answer = remote.call(row.getString("nodeId"), CANCEL, new JSONObject().put("taskId", row.getString("taskId")));
        heard(row.getString("taskId"), answer);
        if (TERMINAL.contains(answer.optString("status"))) apply(row.getString("nodeId"), answer, "cancel");
        return new JSONObject().put("task", row(row.getString("taskId"))).put("alreadyFinished", answer.optBoolean("alreadyFinished"));
    }

    // ---------------------------------------------------------------- results

    /**
     * Event hook for accepted connector events: a `delegate.result` from the machine that runs the task closes the
     * phone's record once and wakes the requesting conversation. Must not throw (it runs on the ingesting thread).
     */
    void onRemoteEvent(String nodeId, JSONObject event) {
        if (!RESULT_TOPIC.equals(event.optString("topic"))) return;
        try {
            JSONObject data = event.optJSONObject("data");
            if (data == null) return;
            apply(nodeId, data, "event");
        } catch (Exception failed) {
            System.err.println("HaiPro delegate result: " + failed.getMessage());
        }
    }

    /** Last contact with the machine about a task, and its live summary; never changes the status. */
    private void heard(String taskId, JSONObject live) throws Exception {
        long now = clock.getAsLong();
        change(next -> {
            JSONObject row = next.getJSONObject("tasks").optJSONObject(taskId);
            if (row == null) return null;
            row.put("lastHeardAt", now);
            if ("running".equals(row.optString("status")) && live.has("summary"))
                row.put("summary", ProactiveEventSources.clip(live.optString("summary"), MAX_SUMMARY, true));
            return null;
        });
    }

    /**
     * Apply a terminal state reported by the machine (event, status, list or cancel answer). Returns the
     * published notification, or null when the task is unknown, belongs to another machine, or already ended.
     */
    JSONObject apply(String nodeId, JSONObject data, String via) throws Exception {
        String taskId = data.optString("taskId"), status = data.optString("status");
        if (!TERMINAL.contains(status)) return null;
        long now = clock.getAsLong();
        JSONObject closed = change(next -> {
            JSONObject row = next.getJSONObject("tasks").optJSONObject(taskId);
            // Only the machine that runs the task may close it, and only once.
            if (row == null || !nodeId.equals(row.optString("nodeId")) || TERMINAL.contains(row.optString("status"))) return null;
            row.put("status", status).put("summary", ProactiveEventSources.clip(data.optString("summary"), MAX_SUMMARY, true))
                    .put("elapsedMs", Math.max(0, data.optLong("elapsedMs"))).put("finishedAt", now).put("updatedAt", now)
                    .put("lastHeardAt", now).put("resultVia", via);
            if (data.has("exitCode") && !data.isNull("exitCode")) row.put("exitCode", data.optInt("exitCode"));
            if (data.optBoolean("timedOut")) row.put("timedOut", true);
            return new JSONObject(row.toString());
        });
        if (closed == null) return null;
        return deliver(taskId);
    }

    /**
     * Publish one closed task's outcome on `remote_delegate`. For a task with a conversation to wake, a live wait is
     * made sure of first; when the event still reached nobody (two results in one pull consumed the one-shot wait),
     * {@link #tick} delivers it again later, so every result reaches Single Chat once.
     */
    private JSONObject deliver(String taskId) throws Exception {
        JSONObject closed = row(taskId);
        String thread = closed.optString("threadId"), status = closed.optString("status"), notice = notice(closed);
        long now = clock.getAsLong();
        if (!thread.isEmpty()) arm(thread, waitTimeout(thread));
        JSONObject published;
        try {
            published = publisher == null ? new JSONObject().put("skipped", true).put("reason", "no_publisher")
                    : publisher.publish(ProactiveEventSources.REMOTE_DELEGATE, new JSONObject().put("taskId", taskId)
                    .put("nodeId", closed.optString("nodeId")).put("nodeLabel", closed.optString("nodeLabel")).put("title", closed.optString("title"))
                    .put("status", status).put("summary", closed.optString("summary")).put("notice", notice)
                    .put("elapsedMs", closed.optLong("elapsedMs")).put("runner", closed.optString("runner")).put("threadId", thread)
                    .put("finishedAt", closed.optLong("finishedAt")));
        } catch (Exception unavailable) {
            published = new JSONObject().put("error", String.valueOf(unavailable.getMessage()));
        }
        JSONObject delivered = published;
        change(next -> {
            JSONObject row = next.getJSONObject("tasks").optJSONObject(taskId);
            if (row == null) return null;
            JSONObject before = row.optJSONObject("notified");
            int attempts = (before == null ? 0 : before.optInt("attempts")) + 1;
            boolean reached = delivered.optInt("deliveries") > 0 || delivered.optBoolean("duplicate");
            row.put("notice", notice).put("notified", new JSONObject().put("at", now).put("attempts", attempts)
                    .put("deliveries", delivered.optInt("deliveries")).put("reached", reached).put("error", delivered.optString("error")));
            return null;
        });
        return new JSONObject().put("taskId", taskId).put("status", status).put("notice", notice).put("event", published);
    }

    /**
     * Poll-timer step: keep a wait armed for every conversation with open runs, and deliver again any result that
     * reached nobody yet (at most {@link #MAX_DELIVERY_ATTEMPTS} times, within a day of the result).
     */
    void tick() {
        try {
            long now = clock.getAsLong();
            Set<String> waiting = new LinkedHashSet<>();
            List<String> undelivered = new ArrayList<>();
            synchronized (this) {
                JSONObject tasks = state.getJSONObject("tasks");
                for (Iterator<String> it = tasks.keys(); it.hasNext(); ) {
                    JSONObject t = tasks.getJSONObject(it.next());
                    String thread = t.optString("threadId");
                    if (thread.isEmpty()) continue;
                    if ("running".equals(t.optString("status"))) waiting.add(thread);
                    JSONObject notified = t.optJSONObject("notified");
                    if (TERMINAL.contains(t.optString("status")) && notified != null && !notified.optBoolean("reached")
                            && notified.optInt("attempts") < MAX_DELIVERY_ATTEMPTS && now - t.optLong("finishedAt") < 86_400_000L)
                        undelivered.add(t.getString("taskId"));
                }
            }
            for (String taskId : undelivered) deliver(taskId);
            for (String thread : waiting) arm(thread, waitTimeout(thread));
        } catch (Exception failed) {
            System.err.println("HaiPro delegate tick: " + failed.getMessage());
        }
    }

    /** How long a conversation's wait should last: the longest remaining run time of its open runs, plus a margin. */
    private synchronized long waitTimeout(String thread) throws Exception {
        long longest = 0, now = clock.getAsLong();
        JSONObject tasks = state.getJSONObject("tasks");
        for (Iterator<String> it = tasks.keys(); it.hasNext(); ) {
            JSONObject t = tasks.getJSONObject(it.next());
            if (!thread.equals(t.optString("threadId")) || !"running".equals(t.optString("status"))) continue;
            longest = Math.max(longest, t.optLong("createdAt") + t.optLong("timeoutSec", DEFAULT_TIMEOUT_SEC) * 1000L - now);
        }
        return longest + WAIT_MARGIN_MS;
    }

    /** One line for the conversation, conclusion first: who, what, how it ended, how long. */
    static String notice(JSONObject row) {
        String who = row.optString("nodeLabel", row.optString("nodeId")), title = row.optString("title");
        String verb = switch (row.optString("status")) {
            case "completed" -> "finished";
            case "cancelled" -> "cancelled";
            default -> row.optBoolean("timedOut") ? "timed out on" : "failed";
        };
        return ProactiveEventSources.clip(who + " " + verb + " “" + title + "” after " + duration(row.optLong("elapsedMs")), 300, false);
    }

    static String duration(long ms) {
        long seconds = Math.max(0, ms / 1000);
        if (seconds < 60) return seconds + "s";
        long minutes = seconds / 60;
        if (minutes < 60) return minutes + "m " + (seconds % 60) + "s";
        return (minutes / 60) + "h " + (minutes % 60) + "m";
    }

    // ---------------------------------------------------------------- waking Single Chat

    private JSONObject arm(String thread, long timeoutMs) throws Exception {
        if (waker == null) return new JSONObject().put("threadId", thread).put("armed", false).put("reason", "no_waker");
        long bounded = Math.max(ProactiveEventBus.MIN_WAIT_MS, Math.min(ProactiveEventBus.MAX_WAIT_MS, timeoutMs));
        try {
            return waker.arm(thread, bounded, "Delegated work on your machines").put("threadId", thread);
        } catch (Exception failed) {
            return new JSONObject().put("threadId", thread).put("armed", false).put("reason", String.valueOf(failed.getMessage()));
        }
    }

    /**
     * The production waker: a one-shot `remote_delegate` wait for the conversation, made on its behalf exactly as
     * its own `events/wait` would be (same limits, same daily wake budget). A conversation that already waits on
     * this source, or holds a standing binding for it, is covered and left as it is.
     */
    static Waker busWaker(ProactiveEventBus bus) {
        return (thread, timeoutMs, note) -> {
            ProactiveEventBus.Caller caller = ProactiveEventBus.Caller.agent(thread);
            try {
                JSONObject wait = bus.waitFor(caller, ProactiveEventSources.REMOTE_DELEGATE, ProactiveEventBus.ANY_KEY, timeoutMs, note);
                return new JSONObject().put("armed", true).put("via", "wait").put("waitId", wait.getString("id"));
            } catch (IllegalStateException busy) {
                String code = String.valueOf(busy.getMessage());
                JSONArray bindings = bus.listBindings(caller, thread);
                for (int i = 0; i < bindings.length(); i++) {
                    JSONObject b = bindings.getJSONObject(i);
                    if (!ProactiveEventSources.REMOTE_DELEGATE.equals(b.optString("source")) || !b.optBoolean("enabled", true)) continue;
                    if (b.optBoolean("once") && !b.optBoolean("consumed")) return new JSONObject().put("armed", true).put("via", "existing_wait").put("waitId", b.getString("id"));
                    if (!b.optBoolean("once")) return new JSONObject().put("armed", true).put("via", "binding").put("bindingId", b.getString("id"))
                            .put("authorization", b.optString("authorization"));
                }
                // Another wait (on a different source) holds the conversation's one wait slot.
                return new JSONObject().put("armed", false).put("reason", code.toLowerCase(Locale.ROOT));
            }
        };
    }
}
