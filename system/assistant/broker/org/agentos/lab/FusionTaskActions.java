// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Fusion FM-1's broker group {@code task} / {@code notch} / {@code ledger} (contract §3.2, loaded by name by
 * {@link FusionActions}). It owns the snapshot sections {@code tasks}, {@code counts} and {@code budget}.
 *
 * <p><b>Where changes come from.</b> Phone tasks: {@link BroadcastNotifier}'s task listener (FM-0's seam). Mac
 * delegates: {@code RemoteNodeBridge}'s event hook (wired by {@code FusionTaskWiring}). Everything else (event
 * proposals, an ack expiring, a hidden task): a re-read every {@link #POLL_MS} while some task is open, a probe
 * exists or an ack is inside its window. With none of those the thread sleeps until the next signal, so an idle
 * phone pays nothing. Each re-read touches the feed only when the published value changed.
 *
 * <p><b>Actions</b> (docs: {@code assets/skills/haipro-fusion/references/notch.md}):
 * {@code fusion/task/list get answer hide unhide open track inject clear}, {@code fusion/notch/shown},
 * {@code fusion/ledger/get reset}. Error codes: {@code FUSION_TASK_NOT_FOUND}, {@code FUSION_ASK_CLOSED} (already
 * answered), {@code FUSION_ASK_STALE} (the task no longer asks that), {@code FUSION_OPTION_INVALID},
 * {@code FUSION_ANSWER_UNSUPPORTED}, {@code FUSION_ARGUMENT_INVALID}.
 *
 * <p><b>Hooks</b> for other groups (they never reference this class): {@code task.ack {taskId}} (the user just
 * acted on it: a short result may become a hint), {@code task.track {taskId}}, {@code task.refresh {}}.
 */
final class FusionTaskActions implements FusionActions.Group {
    static final long POLL_MS = 2_000;
    static final String NOT_FOUND = "FUSION_TASK_NOT_FOUND", ASK_CLOSED = "FUSION_ASK_CLOSED", ASK_STALE = "FUSION_ASK_STALE";
    static final String OPTION_INVALID = "FUSION_OPTION_INVALID";
    static final int MAX_PROBES = 32;
    static final Set<String> STATES = Set.of("running", "needs", "done", "failed", "stopped");

    private final FusionLedger ledger;
    private final LongSupplier clock;
    private final List<FusionTaskSources.Source> sources = new CopyOnWriteArrayList<>();
    private final Object lock = new Object();
    /** Probe tasks ({@code fusion/task/inject}), in memory only. */
    private final LinkedHashMap<String, FusionTasks.Raw> probes = new LinkedHashMap<>();
    private final Map<String, JSONObject> answers = new LinkedHashMap<>();
    /** Published values and the source of each listed task. */
    private JSONArray tasks = new JSONArray();
    private JSONObject counts;
    private String tasksJson = "", budgetJson = "";
    private Map<String, String> owners = Map.of();
    private boolean signalled = true, closed, keepPolling;
    private long probeSequence;
    private volatile FusionFeed feed;
    private LiveGroupAlerts.Projection groups;

    void groupSource(LiveGroupAlerts.Projection source) { groups = source; }
    private Thread worker;
    /** One answer at a time, so a replayed button cannot answer an ask twice between check and record. */
    private final Object answering = new Object();
    private final Object refreshing = new Object();
    /** The last failure of each source (guarded by {@link #refreshing}). */
    private final Map<String, String> failures = new java.util.HashMap<>();

    /**
     * The broker's instance. The live sources and the ledger file ({@code <haipro>/fusion-ledger.json} through
     * HaiproStateFile) reference the rest of the broker, so they are wired by name ({@code FusionTaskWiring}): this
     * group and its host test never need those classes on the classpath.
     */
    FusionTaskActions(File haiproDirectory) throws Exception {
        this(new FusionLedger(wiredStore(haiproDirectory), System::currentTimeMillis, ZoneId.systemDefault()), System::currentTimeMillis);
        Class<?> wiring = wiring();
        if (wiring != null) wiring.getDeclaredMethod("install", FusionTaskActions.class).invoke(null, this);
    }

    private static Class<?> wiring() {
        try { return Class.forName("org.agentos.lab.FusionTaskWiring"); }
        catch (ClassNotFoundException noWiring) {
            System.err.println("HaiPro Fusion tasks: no live sources in this jar");
            return null;
        }
    }

    private static FusionLedger.Store wiredStore(File haiproDirectory) throws Exception {
        Class<?> wiring = wiring();
        if (wiring == null) return FusionLedger.memory();
        return (FusionLedger.Store) wiring.getDeclaredMethod("store", File.class).invoke(null, haiproDirectory);
    }

    FusionTaskActions(FusionLedger ledger, LongSupplier clock) {
        this.ledger = ledger;
        this.clock = clock;
        try { this.counts = FusionTasks.counts(new JSONArray()); } catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }

    void addSource(FusionTaskSources.Source source) {
        sources.add(source);
        wake();
    }

    FusionLedger ledger() { return ledger; }

    @Override
    public void start(FusionFeed feed) {
        this.feed = feed;
        feed.register("tasks", () -> { synchronized (lock) { return new JSONArray(tasks.toString()); } });
        feed.register("counts", () -> { synchronized (lock) { return new JSONObject(counts.toString()); } });
        feed.register("budget", ledger::budget);
        BroadcastNotifier.SHARED.addTaskListener(id -> wake());
        FusionActions.hook("task.ack", spec -> { ledger.ack(taskId(spec)); wake(); return new JSONObject(); });
        FusionActions.hook("task.track", spec -> { ledger.track(taskId(spec)); wake(); return new JSONObject(); });
        FusionActions.hook("task.refresh", spec -> { wake(); return new JSONObject(); });
        Thread thread = new Thread(this::run, "fusion-tasks");
        thread.setDaemon(true);
        synchronized (lock) { worker = thread; }
        thread.start();
    }

    /** Something changed: re-read soon (never blocks). */
    void wake() {
        synchronized (lock) { signalled = true; lock.notifyAll(); }
    }

    /** Host tests: stop the worker. */
    void close() {
        Thread thread;
        synchronized (lock) { closed = true; lock.notifyAll(); thread = worker; }
        if (thread != null) {
            thread.interrupt();
            try { thread.join(2_000); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }
    }

    private void run() {
        while (true) {
            synchronized (lock) {
                try {
                    while (!closed && !signalled) {
                        if (keepPolling) { lock.wait(POLL_MS); break; }
                        lock.wait();
                    }
                } catch (InterruptedException stopped) {
                    if (closed) return;
                }
                if (closed) return;
                signalled = false;
            }
            try { refresh(); }
            catch (Exception failed) { System.err.println("HaiPro Fusion tasks refresh failed: " + failed); }
        }
    }

    /** Re-reads every source; publishes when the tasks or the budget changed. Returns the tasks now. */
    JSONArray refresh() throws Exception {
        // One re-read at a time: two interleaved ones could publish the older result last.
        synchronized (refreshing) { return refreshLocked(); }
    }

    private JSONArray refreshLocked() throws Exception {
        JSONObject projection = null;
        if (groups != null) {
            try { projection = groups.read(); }
            catch (Exception | LinkageError unavailable) { /* keep native task delivery */ }
        }
        long now = clock.getAsLong();
        Set<String> groupMembers = LiveGroupAlerts.memberIds(projection);
        List<JSONObject> rows = new ArrayList<>();
        Map<String, String> owner = new LinkedHashMap<>();
        for (FusionTaskSources.Source source : sources) {
            List<FusionTasks.Raw> read;
            try { read = source.read(now); }
            catch (Exception | LinkageError failed) {
                // Logged when the failure changes, not every poll.
                if (!String.valueOf(failed).equals(failures.put(source.name(), String.valueOf(failed))))
                    System.err.println("HaiPro Fusion source " + source.name() + " left out: " + failed);
                continue;
            }
            failures.remove(source.name());
            for (FusionTasks.Raw raw : read) {
                if (owner.containsKey(raw.id)) continue;
                owner.put(raw.id, source.name());
                if ("task".equals(raw.source) && groupMembers.contains(raw.id)) raw.turnId = source.turnId(raw.id, raw.threadId);
                rows.add(row(raw, now));
            }
        }
        boolean probing;
        synchronized (lock) {
            for (FusionTasks.Raw raw : probes.values()) {
                if (owner.containsKey(raw.id)) continue;
                owner.put(raw.id, "probe");
                rows.add(row(raw, now));
            }
            probing = !probes.isEmpty();
        }
        JSONArray ordered = FusionTasks.order(rows);
        if (groups != null) {
            try {
                ordered = LiveGroupAlerts.merge(ordered, projection, ledger, now);
            } catch (Exception | LinkageError unavailable) {
                // A missing group service cannot suppress any native task.
            }
            LiveGroupAlerts.published(ordered);
        }
        JSONObject nextCounts = FusionTasks.counts(ordered);
        boolean open = false;
        for (int i = 0; i < ordered.length(); i++) open |= FusionTasks.open(ordered.getJSONObject(i).optString("state"));
        String json = ordered.toString(), budget = ledger.budget().toString();
        boolean changedTasks, changedBudget;
        synchronized (lock) {
            changedTasks = !json.equals(tasksJson);
            changedBudget = !budget.equals(budgetJson);
            tasks = ordered;
            counts = nextCounts;
            tasksJson = json;
            budgetJson = budget;
            owners = owner;
            keepPolling = open || probing || ledger.anyAck(now);
        }
        FusionFeed f = feed;
        if (f != null) {
            if (changedTasks) f.touch("tasks");
            else if (changedBudget) f.touch("budget");
        }
        return new JSONArray(json);
    }

    private JSONObject row(FusionTasks.Raw raw, long now) throws Exception {
        return FusionTasks.task(raw, ledger.ack(raw.id, now), ledger.tracked(raw.id), ledger.hidden(raw.id) || raw.shownElsewhere);
    }

    /** Whether the worker would keep polling now (host tests). */
    boolean polling() { synchronized (lock) { return keepPolling; } }

    // ------------------------------------------------------------------ actions

    @Override
    public JSONObject control(String action, JSONObject spec, String callerConversationId) throws Exception {
        switch (action) {
            case "fusion/task/list": {
                JSONArray listed = refresh();
                return new JSONObject().put("tasks", listed).put("counts", FusionTasks.counts(listed));
            }
            case "fusion/task/get": return get(taskId(spec));
            case "fusion/task/answer": return answer(spec);
            case "fusion/task/hide": {
                String id = taskId(spec);
                boolean changed = ledger.hide(id);
                refresh();
                return new JSONObject().put("taskId", id).put("hidden", true).put("changed", changed);
            }
            case "fusion/task/unhide": {
                String id = taskId(spec);
                boolean changed = ledger.unhide(id);
                refresh();
                return new JSONObject().put("taskId", id).put("hidden", false).put("changed", changed);
            }
            case "fusion/task/track": {
                String id = taskId(spec);
                find(id);
                ledger.track(id);
                refresh();
                return new JSONObject().put("taskId", id).put("tracked", true);
            }
            case "fusion/task/open": {
                JSONObject task = find(taskId(spec));
                // Opening an ended task is seeing it: the notch never lights it again (it stays in -1).
                if (!FusionTasks.open(task.optString("state"))) ledger.hide(task.getString("id"));
                refresh();
                return new JSONObject().put("taskId", task.getString("id")).put("threadId", task.opt("threadId"))
                        .put("state", task.getString("state"));
            }
            case "fusion/task/inject": return inject(spec);
            case "fusion/task/clear": {
                int removed;
                synchronized (lock) {
                    if (spec.has("taskId")) {
                        String id = taskId(spec);
                        removed = probes.remove(id) == null ? 0 : 1;
                        answers.remove(id);
                    } else {
                        removed = probes.size();
                        for (String id : probes.keySet()) answers.remove(id);
                        probes.clear();
                    }
                }
                refresh();
                return new JSONObject().put("removed", removed);
            }
            case "fusion/notch/shown": {
                String id = taskId(spec);
                Object limit = spec.opt("hourLimit");
                if (limit != null && !(limit instanceof Integer)) throw new IllegalArgumentException(FusionActions.INVALID);
                boolean recorded = ledger.shown(id, text(spec, "kind", 16), (Integer) limit);
                FusionFeed f = feed;
                if (recorded && f != null) f.touch("budget");
                refresh();
                return new JSONObject().put("recorded", recorded).put("budget", ledger.budget());
            }
            case "fusion/ledger/get": return ledger.describe();
            case "fusion/ledger/reset": {
                ledger.reset(spec.has("what") ? text(spec, "what", 16) : "budget");
                FusionFeed f = feed;
                if (f != null) f.touch("budget");
                refresh();
                return ledger.describe();
            }
            default: throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        }
    }

    private JSONObject get(String id) throws Exception {
        JSONObject out = new JSONObject().put("task", find(id));
        synchronized (lock) {
            JSONObject answer = answers.get(id);
            if (answer != null) out.put("answer", new JSONObject(answer.toString()));
        }
        return out;
    }

    /** The listed task [id] (after a fresh read), or FUSION_TASK_NOT_FOUND. */
    private JSONObject find(String id) throws Exception {
        JSONArray listed = refresh();
        for (int i = 0; i < listed.length(); i++) if (id.equals(listed.getJSONObject(i).optString("id"))) return listed.getJSONObject(i);
        throw new IllegalArgumentException(NOT_FOUND);
    }

    private JSONObject answer(JSONObject spec) throws Exception {
        String id = taskId(spec), askId = text(spec, "askId", 128), optionId = text(spec, "optionId", 64);
        synchronized (answering) {
            if (ledger.answered(askId)) throw new IllegalStateException(ASK_CLOSED);
            JSONObject task = find(id);
            JSONObject needs = task.optJSONObject("needs");
            if (!"needs".equals(task.optString("state")) || needs == null || !askId.equals(needs.optString("askId")))
                throw new IllegalStateException(ASK_STALE);
            if (!needs.optBoolean("answerable")) throw new IllegalStateException(FusionTaskSources.ANSWER_UNSUPPORTED);
            boolean offered = false;
            JSONArray options = needs.optJSONArray("options");
            for (int i = 0; options != null && i < options.length(); i++) offered |= optionId.equals(options.getJSONObject(i).optString("id"));
            if (!offered) throw new IllegalArgumentException(OPTION_INVALID);
            String owner;
            synchronized (lock) { owner = owners.get(id); }
            FusionTaskSources.Source source = null;
            if (!"probe".equals(owner)) {
                for (FusionTaskSources.Source s : sources) if (s.name().equals(owner)) { source = s; break; }
                if (source == null) throw new IllegalStateException(FusionTaskSources.ANSWER_UNSUPPORTED);
            }
            // Claim first, deliver second: once the source has acted outside the broker, nothing after it (a ledger
            // write, the record, a refresh) can leave the ask open for a retry to deliver again.
            if (!ledger.claim(askId, id)) throw new IllegalStateException(ASK_CLOSED);
            JSONObject delivered;
            try {
                if (source == null) {
                    synchronized (lock) {
                        FusionTasks.Raw probe = probes.get(id);
                        if (probe == null) throw new IllegalArgumentException(NOT_FOUND);
                        probe.state = FusionTasks.RUNNING;
                        probe.needs = null;
                        probe.updatedAt = clock.getAsLong();
                    }
                    delivered = new JSONObject();
                } else {
                    delivered = source.answer(id, askId, optionId);
                }
            } catch (Exception refused) {
                // The source refused (it threw before acting): the ask is open again for a real answer.
                ledger.release(askId);
                throw refused;
            }
            JSONObject record = new JSONObject().put("askId", askId).put("optionId", optionId).put("at", clock.getAsLong());
            synchronized (lock) { answers.put(id, record); trimAnswers(); }
            try { refresh(); } catch (Exception late) { System.err.println("HaiPro Fusion refresh after answer failed: " + late); }
            return new JSONObject().put("taskId", id).put("answer", record).put("delivered", delivered == null ? new JSONObject() : delivered);
        }
    }

    /**
     * {@code fusion/task/inject}: a probe task ({@code source: "probe"}) for tests and the device scripts. Fields:
     * {@code state} (required), {@code title}, {@code id} (a probe with that id is replaced), {@code ageMs},
     * {@code threadId}, {@code progress {done,total}}, {@code needs {text, options: [label…]}}, {@code result},
     * {@code nodeLabel}, {@code agent}, {@code tracked}.
     */
    private JSONObject inject(JSONObject spec) throws Exception {
        String state = text(spec, "state", 16);
        if (!STATES.contains(state)) throw new IllegalArgumentException(FusionActions.INVALID);
        long now = clock.getAsLong();
        String id;
        FusionTasks.Raw probe;
        synchronized (lock) {
            id = spec.has("id") ? text(spec, "id", 64) : "probe-" + (++probeSequence);
            if (!id.matches("probe-[A-Za-z0-9_.-]{1,58}")) throw new IllegalArgumentException(FusionActions.INVALID);
            FusionTasks.Raw previous = probes.get(id);
            if (previous == null && probes.size() >= MAX_PROBES) throw new IllegalStateException("FUSION_PROBES_FULL");
            probe = new FusionTasks.Raw(id, "probe", state);
            probe.title = spec.optString("title", previous == null ? "" : previous.title);
            probe.node = "probe";
            probe.nodeLabel = spec.optString("nodeLabel", previous == null ? "" : previous.nodeLabel);
            probe.agent = spec.optString("agent", previous == null ? "Taku" : previous.agent);
            probe.threadId = spec.has("threadId") ? (spec.isNull("threadId") ? null : text(spec, "threadId", 128))
                    : previous == null ? null : previous.threadId;
            long age = spec.has("ageMs") ? whole(spec.get("ageMs")) : -1;
            probe.startedAt = age >= 0 ? Math.max(0, now - age) : previous == null ? now : previous.startedAt;
            probe.updatedAt = now;
            JSONObject progress = spec.optJSONObject("progress");
            if (progress != null) {
                probe.progressDone = (int) whole(progress.opt("done"));
                probe.progressTotal = (int) whole(progress.opt("total"));
                if (probe.progressTotal < 1) throw new IllegalArgumentException(FusionActions.INVALID);
            }
            JSONObject needs = spec.optJSONObject("needs");
            if ("needs".equals(state)) {
                JSONArray labels = needs == null ? null : needs.optJSONArray("options");
                JSONArray options = new JSONArray();
                for (int i = 0; labels != null && i < labels.length() && i < 3; i++) {
                    JSONObject option = new JSONObject().put("id", "o" + i).put("label", FusionTasks.cut(labels.optString(i), 80));
                    if (i == 0) option.put("primary", true);
                    options.put(option);
                }
                long n = ++probeSequence;
                probe.needs = new JSONObject().put("askId", "probe:" + id + ":" + n)
                        .put("text", FusionTasks.cut(needs == null ? probe.title : needs.optString("text", probe.title), FusionTasks.NEEDS_TEXT_CHARS))
                        .put("options", options).put("answerable", needs == null || needs.optBoolean("answerable", true) && options.length() > 0);
            }
            probe.result = spec.optString("result", null);
            probes.put(id, probe);
        }
        if (spec.optBoolean("tracked")) ledger.track(id);
        refresh();
        return get(id);
    }

    private void trimAnswers() {
        java.util.Iterator<String> oldest = answers.keySet().iterator();
        while (answers.size() > 128 && oldest.hasNext()) { oldest.next(); oldest.remove(); }
    }

    private static String taskId(JSONObject spec) { return text(spec, "taskId", 128); }

    private static String text(JSONObject spec, String key, int max) {
        Object value = spec == null ? null : spec.opt(key);
        if (!(value instanceof String) || ((String) value).isEmpty() || ((String) value).length() > max)
            throw new IllegalArgumentException(FusionActions.INVALID);
        return (String) value;
    }

    private static long whole(Object value) {
        if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() < 0)
            throw new IllegalArgumentException(FusionActions.INVALID);
        return ((Number) value).longValue();
    }
}
