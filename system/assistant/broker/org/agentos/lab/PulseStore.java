package org.agentos.lab;

import java.util.Set;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro life pulse: how the owner is right now (mood, energy, scene, focus and a free note) and the short
 * history of how that changed. The owner sets it by hand from HaiPro Pulse; the Agent may set it too when the
 * owner tells it ({@code source: "agent"}). Nothing here interprets the words: they are the owner's own.
 *
 * <p>Same commit discipline as {@link WorkItemStore}: a change is applied to a copy, persisted, then published,
 * so a failed save leaves the previous pulse in force. {@code pulse/set} is a partial update: omitted fields
 * keep their value, {@code ""} (or energy {@code 0}) clears one. Every accepted change appends the whole new
 * state to the history (newest kept, at most {@link #MAX_HISTORY}). {@code expectedUpdatedAt} guards against
 * overwriting a change made on another surface meanwhile.
 */
final class PulseStore {
    static final int VERSION = 1;
    static final int MAX_HISTORY = 200, DEFAULT_HISTORY = 20, MAX_HISTORY_READ = 50;
    static final int MAX_MOOD = 24, MAX_SCENE = 40, MAX_FOCUS = 120, MAX_NOTE = 500, MAX_ENERGY = 5;
    static final Set<String> SOURCES = Set.of("manual", "agent");
    static final Set<String> TEXT_FIELDS = Set.of("mood", "scene", "focus", "note");
    static final Set<String> SET_FIELDS = Set.of("mood", "energy", "scene", "focus", "note", "source", "expectedUpdatedAt");

    private final ProactiveEventBus.Persistence persistence;
    private final LongSupplier clock;
    private JSONObject state;

    PulseStore(ProactiveEventBus.Persistence persistence, LongSupplier clock) throws Exception {
        this.persistence = persistence;
        this.clock = clock;
        JSONObject loaded = persistence.load();
        if (loaded != null && loaded.optInt("version") != VERSION) throw new IllegalStateException("PULSE_STORE_UNSUPPORTED_VERSION");
        state = loaded == null ? new JSONObject().put("version", VERSION).put("current", JSONObject.NULL).put("history", new JSONArray()) : loaded;
        if (!state.has("history")) state.put("history", new JSONArray());
    }

    JSONObject control(String action, JSONObject spec) throws Exception {
        switch (action) {
            case "pulse/get": return get(spec);
            case "pulse/set": return set(spec);
            default: throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        }
    }

    /** {@code pulse/get {historyLimit?}}: the current pulse (null until first set) and the newest history first. */
    synchronized JSONObject get(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("historyLimit"));
        int limit = DEFAULT_HISTORY;
        if (spec.has("historyLimit")) {
            Object raw = spec.opt("historyLimit");
            if (!(raw instanceof Number n) || n.doubleValue() != n.intValue() || n.intValue() < 0 || n.intValue() > MAX_HISTORY_READ)
                throw new IllegalArgumentException("PULSE_FIELD_INVALID");
            limit = n.intValue();
        }
        JSONArray history = state.getJSONArray("history"), newest = new JSONArray();
        for (int i = history.length() - 1; i >= 0 && newest.length() < limit; i--) newest.put(new JSONObject(history.getJSONObject(i).toString()));
        Object current = state.opt("current");
        return new JSONObject().put("current", current instanceof JSONObject c ? new JSONObject(c.toString()) : JSONObject.NULL)
                .put("history", newest).put("historyCount", history.length());
    }

    /** {@code pulse/set}: a partial update; returns the new pulse and which fields actually changed. */
    synchronized JSONObject set(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, SET_FIELDS);
        boolean any = false;
        for (String field : new String[]{"mood", "energy", "scene", "focus", "note"}) any |= spec.has(field);
        if (!any) throw new IllegalArgumentException("PULSE_EMPTY_UPDATE");
        String source = spec.has("source") ? spec.opt("source") instanceof String s ? s : "" : "manual";
        if (!SOURCES.contains(source)) throw new IllegalArgumentException("PULSE_SOURCE_INVALID");
        Object before = state.opt("current");
        JSONObject base = before instanceof JSONObject b ? b : new JSONObject();
        if (spec.has("expectedUpdatedAt")) {
            Object raw = spec.opt("expectedUpdatedAt");
            if (!(raw instanceof Number n) || n.doubleValue() != n.longValue()) throw new IllegalArgumentException("PULSE_FIELD_INVALID");
            if (n.longValue() != base.optLong("updatedAt")) throw new IllegalStateException("PULSE_STALE");
        }
        long now = clock.getAsLong();
        JSONObject next = new JSONObject();
        JSONArray changed = new JSONArray();
        for (String field : new String[]{"mood", "scene", "focus", "note"}) {
            String value = spec.has(field) ? text(spec.opt(field), max(field)) : base.optString(field);
            if (!value.equals(base.optString(field))) changed.put(field);
            next.put(field, value);
        }
        int energy = spec.has("energy") ? energy(spec.opt("energy")) : base.optInt("energy");
        if (energy != base.optInt("energy")) changed.put("energy");
        next.put("energy", energy).put("source", source).put("updatedAt", now);
        JSONObject copy = new JSONObject(state.toString());
        JSONArray history = copy.getJSONArray("history");
        history.put(new JSONObject(next.toString()).put("changed", changed));
        while (history.length() > MAX_HISTORY) history.remove(0);
        copy.put("current", next);
        persistence.save(copy);
        state = copy;
        return new JSONObject().put("pulse", new JSONObject(next.toString())).put("changed", changed);
    }

    private static int max(String field) {
        switch (field) {
            case "mood": return MAX_MOOD;
            case "scene": return MAX_SCENE;
            case "focus": return MAX_FOCUS;
            default: return MAX_NOTE;
        }
    }

    static String text(Object raw, int max) {
        if (raw == null || raw == JSONObject.NULL) return "";
        if (!(raw instanceof String value)) throw new IllegalArgumentException("PULSE_FIELD_INVALID");
        String clean;
        try { clean = ProactiveEventBus.line(value, max); }
        catch (IllegalArgumentException tooLong) { throw new IllegalArgumentException("PULSE_TEXT_TOO_LONG"); }
        return clean;
    }

    static int energy(Object raw) {
        if (raw == null || raw == JSONObject.NULL) return 0;
        if (!(raw instanceof Number n) || n.doubleValue() != n.intValue() || n.intValue() < 0 || n.intValue() > MAX_ENERGY)
            throw new IllegalArgumentException("PULSE_ENERGY_INVALID");
        return n.intValue();
    }
}
