package org.agentos.lab;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro durable work-item board: the owner's open matters, what the next concrete step is, which
 * delegated task (a sub-agent or a remote node) is still working on it, and how many heartbeat rounds
 * passed without real progress.
 *
 * <p>Same commit discipline as {@link ProactiveEventBus}: every mutation is applied to a copy, persisted,
 * and only then published, so a failed save leaves the previous board in force and a broker restart
 * resumes exactly the committed state. The heartbeat evaluator keeps its own bookkeeping in the same
 * document ({@code heartbeat}), so a pick and the stall counter it changes commit together.
 *
 * <p>"Progress" is anything the owner or the agent writes that moves the item: a new next step, a note,
 * a status change, a delegate attached or closed, or an explicit {@code progress:true}. Progress resets
 * {@code stallCount} and stamps {@code lastProgressAt}; the heartbeat alone never counts as progress.
 */
final class WorkItemStore {
    static final int VERSION = 1;
    static final String ACTIVE = "active", WAITING_USER = "waiting_user", BLOCKED = "blocked", DONE = "done";
    static final Set<String> STATUSES = Set.of(ACTIVE, WAITING_USER, BLOCKED, DONE);
    static final int MAX_OPEN = 200, MAX_DONE_KEPT = 200, MAX_NOTES = 50;
    static final int MAX_TITLE = 200, MAX_STEP = 1000, MAX_NOTE = 1000, MAX_REF = 160;
    static final int MIN_PRIORITY = -100, MAX_PRIORITY = 100;
    static final Set<String> ADD_FIELDS = Set.of("title", "status", "nextStep", "delegateRef", "priority", "notes", "note");
    static final Set<String> UPDATE_FIELDS = Set.of("id", "title", "status", "nextStep", "delegateRef", "priority", "note", "progress", "expectedUpdatedAt");

    interface Change<T> { T apply(JSONObject next) throws Exception; }

    private final ProactiveEventBus.Persistence persistence;
    private final LongSupplier clock;
    private JSONObject state;

    WorkItemStore(ProactiveEventBus.Persistence persistence, LongSupplier clock) throws Exception {
        this.persistence = persistence;
        this.clock = clock;
        JSONObject loaded = persistence.load();
        state = loaded == null ? empty() : validate(loaded);
    }

    private static JSONObject empty() throws Exception {
        return new JSONObject().put("version", VERSION).put("nextSeq", 1).put("items", new JSONObject()).put("heartbeat", new JSONObject());
    }

    private static JSONObject validate(JSONObject loaded) throws Exception {
        if (loaded.optInt("version") != VERSION) throw new IllegalStateException("WORKITEM_STORE_UNSUPPORTED_VERSION");
        loaded.getJSONObject("items");
        loaded.getLong("nextSeq");
        if (!loaded.has("heartbeat")) loaded.put("heartbeat", new JSONObject());
        return loaded;
    }

    long now() { return clock.getAsLong(); }

    /** Mutate a copy, persist it, then publish it. */
    synchronized <T> T change(Change<T> operation) throws Exception {
        JSONObject next = new JSONObject(state.toString());
        T result = operation.apply(next);
        prune(next);
        persistence.save(next);
        state = next;
        return result;
    }

    /** A detached copy of the committed document (for dry runs and status reads). */
    synchronized JSONObject snapshot() throws Exception { return new JSONObject(state.toString()); }

    // ---------------------------------------------------------------- validation helpers

    static String id(String value) {
        if (value == null || !value.matches("wi_[1-9][0-9]{0,17}")) throw new IllegalArgumentException("WORKITEM_ID_INVALID");
        return value;
    }

    static String status(String value) {
        if (!STATUSES.contains(value)) throw new IllegalArgumentException("WORKITEM_STATUS_INVALID");
        return value;
    }

    static String delegateRef(Object raw) {
        if (raw == null || raw == JSONObject.NULL) return "";
        if (!(raw instanceof String text)) throw new IllegalArgumentException("WORKITEM_DELEGATE_INVALID");
        if (text.isEmpty()) return "";
        if (text.length() > MAX_REF || !text.matches("[A-Za-z0-9_.:@/+=-]+")) throw new IllegalArgumentException("WORKITEM_DELEGATE_INVALID");
        return text;
    }

    static int priority(Object raw) {
        if (raw == null || raw == JSONObject.NULL) return 0;
        if (!(raw instanceof Number n) || n.doubleValue() != n.intValue()) throw new IllegalArgumentException("WORKITEM_PRIORITY_INVALID");
        int value = n.intValue();
        if (value < MIN_PRIORITY || value > MAX_PRIORITY) throw new IllegalArgumentException("WORKITEM_PRIORITY_INVALID");
        return value;
    }

    static String text(Object raw, int max, boolean required, String code) {
        if (raw == null || raw == JSONObject.NULL) {
            if (required) throw new IllegalArgumentException(code);
            return "";
        }
        if (!(raw instanceof String value)) throw new IllegalArgumentException(code);
        String clean = ProactiveEventBus.line(value, Integer.MAX_VALUE);
        if (clean.length() > max) throw new IllegalArgumentException("WORKITEM_TEXT_TOO_LONG");
        if (required && clean.isEmpty()) throw new IllegalArgumentException(code);
        return clean;
    }

    static void only(JSONObject input, Set<String> allowed, String... ignored) {
        Set<String> skip = Set.of(ignored);
        for (Iterator<String> it = input.keys(); it.hasNext(); ) {
            String key = it.next();
            if (!allowed.contains(key) && !skip.contains(key)) throw new IllegalArgumentException("UNSUPPORTED_PARAMETER");
        }
    }

    private static int openCount(JSONObject next) {
        int count = 0;
        JSONObject items = next.optJSONObject("items");
        for (Iterator<String> it = items.keys(); it.hasNext(); )
            if (!DONE.equals(items.optJSONObject(it.next()).optString("status"))) count++;
        return count;
    }

    private static JSONObject item(JSONObject next, String rawId) throws Exception {
        JSONObject found = next.getJSONObject("items").optJSONObject(id(rawId));
        if (found == null) throw new IllegalArgumentException("WORKITEM_NOT_FOUND");
        return found;
    }

    private static void note(JSONObject item, String text, long now) throws Exception {
        if (text.isEmpty()) return;
        JSONArray notes = item.optJSONArray("notes");
        if (notes == null) notes = new JSONArray();
        notes.put(new JSONObject().put("at", now).put("text", text));
        while (notes.length() > MAX_NOTES) notes.remove(0);
        item.put("notes", notes);
    }

    private static void progressed(JSONObject item, long now) throws Exception {
        item.put("lastProgressAt", now).put("stallCount", 0);
    }

    /** Settled history is bounded: only the most recent finished items stay. */
    private static void prune(JSONObject next) throws Exception {
        JSONObject items = next.getJSONObject("items");
        List<JSONObject> done = new ArrayList<>();
        for (Iterator<String> it = items.keys(); it.hasNext(); ) {
            JSONObject item = items.getJSONObject(it.next());
            if (DONE.equals(item.optString("status"))) done.add(item);
        }
        if (done.size() <= MAX_DONE_KEPT) return;
        done.sort(Comparator.comparingLong(i -> i.optLong("updatedAt")));
        for (int i = 0; i < done.size() - MAX_DONE_KEPT; i++) items.remove(done.get(i).getString("id"));
    }

    // ---------------------------------------------------------------- operations

    synchronized JSONArray list(String statusFilter) throws Exception {
        if (statusFilter != null && !statusFilter.isEmpty()) status(statusFilter);
        List<JSONObject> rows = new ArrayList<>();
        JSONObject items = state.getJSONObject("items");
        for (Iterator<String> it = items.keys(); it.hasNext(); ) {
            JSONObject item = items.getJSONObject(it.next());
            if (statusFilter != null && !statusFilter.isEmpty() && !statusFilter.equals(item.getString("status"))) continue;
            rows.add(new JSONObject(item.toString()));
        }
        rows.sort(order());
        return new JSONArray(rows);
    }

    /** Open items first, then priority (high first), then the item that waited longest for progress. */
    static Comparator<JSONObject> order() {
        return Comparator.<JSONObject>comparingInt(i -> DONE.equals(i.optString("status")) ? 1 : 0)
                .thenComparing(Comparator.<JSONObject>comparingInt(i -> i.optInt("priority")).reversed())
                .thenComparingLong(i -> i.optLong("lastProgressAt"))
                .thenComparingLong(i -> Long.parseLong(i.optString("id", "wi_0").substring(3)));
    }

    synchronized JSONObject get(String rawId) throws Exception {
        return new JSONObject(item(state, rawId).toString());
    }

    JSONObject add(JSONObject spec) throws Exception {
        only(spec, ADD_FIELDS, "op", "action");
        return change(next -> {
            if (openCount(next) >= MAX_OPEN) throw new IllegalStateException("WORKITEM_CAPACITY");
            long now = now();
            String status = spec.has("status") ? status(spec.optString("status")) : ACTIVE;
            if (DONE.equals(status)) throw new IllegalArgumentException("WORKITEM_STATUS_INVALID");
            long seq = next.getLong("nextSeq");
            next.put("nextSeq", seq + 1);
            String id = "wi_" + seq;
            JSONObject item = new JSONObject().put("id", id)
                    .put("title", text(spec.opt("title"), MAX_TITLE, true, "WORKITEM_TITLE_REQUIRED"))
                    .put("status", status)
                    .put("nextStep", text(spec.opt("nextStep"), MAX_STEP, false, "WORKITEM_FIELD_INVALID"))
                    .put("delegateRef", delegateRef(spec.opt("delegateRef")))
                    .put("priority", priority(spec.opt("priority")))
                    .put("stallCount", 0).put("lastProgressAt", now).put("lastNudgedAt", 0)
                    .put("createdAt", now).put("updatedAt", now).put("notes", new JSONArray());
            Object notes = spec.has("notes") ? spec.opt("notes") : spec.opt("note");
            if (notes instanceof JSONArray array) {
                for (int i = 0; i < array.length(); i++) note(item, text(array.opt(i), MAX_NOTE, false, "WORKITEM_FIELD_INVALID"), now);
            } else note(item, text(notes, MAX_NOTE, false, "WORKITEM_FIELD_INVALID"), now);
            next.getJSONObject("items").put(id, item);
            return new JSONObject(item.toString());
        });
    }

    JSONObject update(JSONObject spec) throws Exception {
        only(spec, UPDATE_FIELDS, "op", "action");
        return change(next -> {
            long now = now();
            JSONObject item = item(next, spec.optString("id"));
            if (spec.has("expectedUpdatedAt") && spec.optLong("expectedUpdatedAt") != item.getLong("updatedAt"))
                throw new IllegalStateException("WORKITEM_STALE");
            boolean progress = spec.optBoolean("progress");
            if (spec.has("title")) item.put("title", text(spec.opt("title"), MAX_TITLE, true, "WORKITEM_TITLE_REQUIRED"));
            if (spec.has("priority")) item.put("priority", priority(spec.opt("priority")));
            if (spec.has("nextStep")) {
                String step = text(spec.opt("nextStep"), MAX_STEP, false, "WORKITEM_FIELD_INVALID");
                progress |= !step.equals(item.optString("nextStep"));
                item.put("nextStep", step);
            }
            if (spec.has("delegateRef")) {
                String ref = delegateRef(spec.opt("delegateRef"));
                progress |= !ref.equals(item.optString("delegateRef"));
                item.put("delegateRef", ref);
            }
            if (spec.has("status")) {
                String status = status(spec.optString("status"));
                if (DONE.equals(status)) throw new IllegalArgumentException("WORKITEM_USE_DONE");
                progress |= !status.equals(item.getString("status"));
                item.put("status", status);
            }
            String text = text(spec.opt("note"), MAX_NOTE, false, "WORKITEM_FIELD_INVALID");
            if (!text.isEmpty()) { note(item, text, now); progress = true; }
            if (progress) progressed(item, now);
            item.put("updatedAt", now);
            return new JSONObject(item.toString());
        });
    }

    JSONObject done(JSONObject spec) throws Exception {
        only(spec, Set.of("id", "note"), "op", "action");
        return change(next -> {
            long now = now();
            JSONObject item = item(next, spec.optString("id"));
            if (DONE.equals(item.getString("status"))) return new JSONObject(item.toString()).put("alreadyDone", true);
            note(item, text(spec.opt("note"), MAX_NOTE, false, "WORKITEM_FIELD_INVALID"), now);
            String ref = item.optString("delegateRef");
            if (!ref.isEmpty()) note(item, "Delegate " + ref + " closed with the item.", now);
            item.put("status", DONE).put("delegateRef", "").put("doneAt", now).put("updatedAt", now);
            progressed(item, now);
            return new JSONObject(item.toString());
        });
    }

    /**
     * A delegated task reached a terminal state (a remote receipt or a sub-agent finishing): clear the
     * reference on every open item that waits for it and record the outcome. Returns the updated IDs.
     */
    JSONArray closeDelegate(String rawRef, String outcome, String summary) throws Exception {
        String ref = delegateRef(rawRef);
        if (ref.isEmpty()) throw new IllegalArgumentException("WORKITEM_DELEGATE_INVALID");
        return change(next -> {
            long now = now();
            JSONArray closed = new JSONArray();
            JSONObject items = next.getJSONObject("items");
            for (Iterator<String> it = items.keys(); it.hasNext(); ) {
                JSONObject item = items.getJSONObject(it.next());
                if (DONE.equals(item.getString("status")) || !ref.equals(item.optString("delegateRef"))) continue;
                String line = "Delegate " + ref + " " + ProactiveEventBus.line(outcome, 40)
                        + (summary == null || summary.isEmpty() ? "" : ": " + summary);
                note(item, line.length() > MAX_NOTE ? line.substring(0, MAX_NOTE) : line, now);
                item.put("delegateRef", "").put("updatedAt", now);
                progressed(item, now);
                closed.put(item.getString("id"));
            }
            return closed;
        });
    }

    /** Whether an open item exists; used before a remote dispatch attaches its delegate. */
    synchronized boolean open(String rawId) throws Exception {
        JSONObject found = state.getJSONObject("items").optJSONObject(id(rawId));
        return found != null && !DONE.equals(found.optString("status"));
    }

    synchronized JSONObject counts() throws Exception {
        JSONObject counts = new JSONObject();
        for (String status : new String[]{ACTIVE, WAITING_USER, BLOCKED, DONE}) counts.put(status, 0);
        JSONObject items = state.getJSONObject("items");
        for (Iterator<String> it = items.keys(); it.hasNext(); ) {
            String status = items.getJSONObject(it.next()).getString("status");
            counts.put(status, counts.getInt(status) + 1);
        }
        return counts;
    }
}
