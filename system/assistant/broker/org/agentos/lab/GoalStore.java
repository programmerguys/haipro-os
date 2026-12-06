package org.agentos.lab;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro long-term goals: what the owner is working toward over weeks or months, in their own words, with a
 * progress figure and the current milestone. Modelled on Renma's proactive goals (one plain-language text, a
 * lifecycle the owner or Agent moves by explicit calls, never by reading the text): the store keeps
 * {@code active}, {@code paused} and {@code completed}; whether a goal is reached is the owner's (or the
 * Agent's) call through {@code goals/complete}.
 *
 * <p>Transitions: {@code pause} active → paused (a completed goal is refused, a paused one is a no-op);
 * {@code resume} paused or completed → active (completion is undone); {@code complete} active or paused →
 * completed with progress 100 and an optional summary. {@code expectedUpdatedAt} guards edits against a change
 * made elsewhere. Same commit discipline as {@link WorkItemStore}.
 */
final class GoalStore {
    static final int VERSION = 1;
    static final String ACTIVE = "active", PAUSED = "paused", COMPLETED = "completed";
    static final Set<String> STATES = Set.of(ACTIVE, PAUSED, COMPLETED);
    static final int MAX_OPEN = 100, MAX_COMPLETED_KEPT = 200;
    static final int MAX_TITLE = 120, MAX_DETAIL = 1000, MAX_MILESTONE = 200, MAX_SUMMARY = 1000;
    static final Set<String> ACTIONS = Set.of("goals/list", "goals/get", "goals/add", "goals/update", "goals/pause", "goals/resume",
            "goals/complete", "goals/delete");
    private static final Map<String, Set<String>> FIELDS = Map.of(
            "goals/list", Set.of("state"),
            "goals/get", Set.of("id"),
            "goals/add", Set.of("title", "detail", "milestone", "progress"),
            "goals/update", Set.of("id", "title", "detail", "milestone", "progress", "expectedUpdatedAt"),
            "goals/pause", Set.of("id", "expectedUpdatedAt"),
            "goals/resume", Set.of("id", "expectedUpdatedAt"),
            "goals/complete", Set.of("id", "summary", "expectedUpdatedAt"),
            "goals/delete", Set.of("id", "expectedUpdatedAt"));

    interface Change<T> { T apply(JSONObject next) throws Exception; }

    private final ProactiveEventBus.Persistence persistence;
    private final LongSupplier clock;
    private JSONObject state;

    GoalStore(ProactiveEventBus.Persistence persistence, LongSupplier clock) throws Exception {
        this.persistence = persistence;
        this.clock = clock;
        JSONObject loaded = persistence.load();
        if (loaded != null && loaded.optInt("version") != VERSION) throw new IllegalStateException("GOAL_STORE_UNSUPPORTED_VERSION");
        state = loaded == null ? new JSONObject().put("version", VERSION).put("nextSeq", 1).put("goals", new JSONObject()) : loaded;
        state.getJSONObject("goals");
    }

    private synchronized <T> T change(Change<T> operation) throws Exception {
        JSONObject next = new JSONObject(state.toString());
        T result = operation.apply(next);
        prune(next);
        persistence.save(next);
        state = next;
        return result;
    }

    JSONObject control(String action, JSONObject spec) throws Exception {
        Set<String> fields = FIELDS.get(action);
        if (fields == null) throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        WorkItemStore.only(spec, fields);
        switch (action) {
            case "goals/list": return list(spec.optString("state"));
            case "goals/get": synchronized (this) { return new JSONObject().put("goal", new JSONObject(goal(state, spec.opt("id")).toString())); }
            case "goals/add": return new JSONObject().put("goal", add(spec));
            case "goals/update": return new JSONObject().put("goal", edit(spec));
            case "goals/pause": return new JSONObject().put("goal", move(spec, PAUSED));
            case "goals/resume": return new JSONObject().put("goal", move(spec, ACTIVE));
            case "goals/complete": return new JSONObject().put("goal", move(spec, COMPLETED));
            default: return delete(spec);
        }
    }

    // ---------------------------------------------------------------- validation

    static String id(Object raw) {
        if (!(raw instanceof String value) || !value.matches("goal_[1-9][0-9]{0,17}")) throw new IllegalArgumentException("GOAL_ID_INVALID");
        return value;
    }

    static String text(Object raw, int max, boolean required, String code) {
        if (raw == null || raw == JSONObject.NULL) {
            if (required) throw new IllegalArgumentException(code);
            return "";
        }
        if (!(raw instanceof String value)) throw new IllegalArgumentException(code);
        String clean;
        try { clean = ProactiveEventBus.line(value, max); }
        catch (IllegalArgumentException tooLong) { throw new IllegalArgumentException("GOAL_TEXT_TOO_LONG"); }
        if (required && clean.isEmpty()) throw new IllegalArgumentException(code);
        return clean;
    }

    static int progress(Object raw) {
        if (raw == null || raw == JSONObject.NULL) return 0;
        if (!(raw instanceof Number n) || n.doubleValue() != n.intValue() || n.intValue() < 0 || n.intValue() > 100)
            throw new IllegalArgumentException("GOAL_PROGRESS_INVALID");
        return n.intValue();
    }

    private static JSONObject goal(JSONObject doc, Object rawId) throws Exception {
        JSONObject found = doc.getJSONObject("goals").optJSONObject(id(rawId));
        if (found == null) throw new IllegalArgumentException("GOAL_NOT_FOUND");
        return found;
    }

    private static void expect(JSONObject spec, JSONObject goal) {
        if (!spec.has("expectedUpdatedAt")) return;
        Object raw = spec.opt("expectedUpdatedAt");
        if (!(raw instanceof Number n) || n.doubleValue() != n.longValue()) throw new IllegalArgumentException("GOAL_FIELD_INVALID");
        if (n.longValue() != goal.optLong("updatedAt")) throw new IllegalStateException("GOAL_STALE");
    }

    private static void prune(JSONObject next) throws Exception {
        JSONObject goals = next.getJSONObject("goals");
        List<JSONObject> done = new ArrayList<>();
        for (Iterator<String> it = goals.keys(); it.hasNext(); ) {
            JSONObject g = goals.getJSONObject(it.next());
            if (COMPLETED.equals(g.optString("state"))) done.add(g);
        }
        if (done.size() <= MAX_COMPLETED_KEPT) return;
        done.sort(Comparator.comparingLong(g -> g.optLong("completedAt")));
        for (int i = 0; i < done.size() - MAX_COMPLETED_KEPT; i++) goals.remove(done.get(i).getString("id"));
    }

    // ---------------------------------------------------------------- operations

    /**
     * {@code goals/list {state?}}: active goals first (most recently touched first), then paused, then completed
     * (most recently completed first), with counts per state.
     */
    synchronized JSONObject list(String filter) throws Exception {
        if (!filter.isEmpty() && !STATES.contains(filter)) throw new IllegalArgumentException("GOAL_STATE_INVALID");
        List<JSONObject> rows = new ArrayList<>();
        JSONObject counts = new JSONObject().put(ACTIVE, 0).put(PAUSED, 0).put(COMPLETED, 0);
        JSONObject goals = state.getJSONObject("goals");
        for (Iterator<String> it = goals.keys(); it.hasNext(); ) {
            JSONObject g = goals.getJSONObject(it.next());
            String s = g.getString("state");
            counts.put(s, counts.getInt(s) + 1);
            if (filter.isEmpty() || filter.equals(s)) rows.add(new JSONObject(g.toString()));
        }
        List<String> order = List.of(ACTIVE, PAUSED, COMPLETED);
        // opt* only: Android's JSONException is checked, and a comparator cannot throw it.
        rows.sort(Comparator.<JSONObject>comparingInt(g -> order.indexOf(g.optString("state")))
                .thenComparing(Comparator.<JSONObject>comparingLong(g -> COMPLETED.equals(g.optString("state")) ? g.optLong("completedAt") : g.optLong("updatedAt")).reversed())
                .thenComparing(g -> g.optString("id")));
        return new JSONObject().put("goals", new JSONArray(rows)).put("counts", counts);
    }

    JSONObject add(JSONObject spec) throws Exception {
        String title = text(spec.opt("title"), MAX_TITLE, true, "GOAL_TITLE_INVALID");
        String detail = text(spec.opt("detail"), MAX_DETAIL, false, "GOAL_FIELD_INVALID");
        String milestone = text(spec.opt("milestone"), MAX_MILESTONE, false, "GOAL_FIELD_INVALID");
        int progress = progress(spec.opt("progress"));
        return change(next -> {
            int open = 0;
            for (Iterator<String> it = next.getJSONObject("goals").keys(); it.hasNext(); )
                if (!COMPLETED.equals(next.getJSONObject("goals").getJSONObject(it.next()).getString("state"))) open++;
            if (open >= MAX_OPEN) throw new IllegalStateException("GOAL_CAPACITY");
            long now = clock.getAsLong(), seq = next.getLong("nextSeq");
            next.put("nextSeq", seq + 1);
            JSONObject g = new JSONObject().put("id", "goal_" + seq).put("title", title).put("detail", detail).put("milestone", milestone)
                    .put("progress", progress).put("state", ACTIVE).put("summary", "").put("createdAt", now).put("updatedAt", now)
                    .put("pausedAt", 0).put("completedAt", 0);
            next.getJSONObject("goals").put(g.getString("id"), g);
            return new JSONObject(g.toString());
        });
    }

    JSONObject edit(JSONObject spec) throws Exception {
        boolean any = spec.has("title") || spec.has("detail") || spec.has("milestone") || spec.has("progress");
        if (!any) throw new IllegalArgumentException("GOAL_EMPTY_UPDATE");
        return change(next -> {
            JSONObject g = goal(next, spec.opt("id"));
            expect(spec, g);
            if (spec.has("title")) g.put("title", text(spec.opt("title"), MAX_TITLE, true, "GOAL_TITLE_INVALID"));
            if (spec.has("detail")) g.put("detail", text(spec.opt("detail"), MAX_DETAIL, false, "GOAL_FIELD_INVALID"));
            if (spec.has("milestone")) g.put("milestone", text(spec.opt("milestone"), MAX_MILESTONE, false, "GOAL_FIELD_INVALID"));
            if (spec.has("progress")) g.put("progress", progress(spec.opt("progress")));
            g.put("updatedAt", clock.getAsLong());
            return new JSONObject(g.toString());
        });
    }

    JSONObject move(JSONObject spec, String to) throws Exception {
        String summary = COMPLETED.equals(to) ? text(spec.opt("summary"), MAX_SUMMARY, false, "GOAL_FIELD_INVALID") : null;
        return change(next -> {
            JSONObject g = goal(next, spec.opt("id"));
            expect(spec, g);
            String from = g.getString("state");
            long now = clock.getAsLong();
            if (PAUSED.equals(to)) {
                if (COMPLETED.equals(from)) throw new IllegalStateException("GOAL_ALREADY_COMPLETED");
                if (PAUSED.equals(from)) return new JSONObject(g.toString());
                g.put("state", PAUSED).put("pausedAt", now);
            } else if (ACTIVE.equals(to)) {
                if (ACTIVE.equals(from)) return new JSONObject(g.toString());
                g.put("state", ACTIVE).put("pausedAt", 0).put("completedAt", 0);
            } else {
                if (COMPLETED.equals(from)) return new JSONObject(g.toString());
                g.put("state", COMPLETED).put("progress", 100).put("completedAt", now).put("pausedAt", 0);
                if (summary != null && !summary.isEmpty()) g.put("summary", summary);
            }
            g.put("updatedAt", now);
            return new JSONObject(g.toString());
        });
    }

    JSONObject delete(JSONObject spec) throws Exception {
        return change(next -> {
            JSONObject g = goal(next, spec.opt("id"));
            expect(spec, g);
            next.getJSONObject("goals").remove(g.getString("id"));
            return new JSONObject().put("deleted", g.getString("id"));
        });
    }
}
