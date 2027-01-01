package org.agentos.lab;

import java.time.DateTimeException;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * State of the HaiPro ambient (perception) hub: the owner's routing rules, persisted, and what the hub
 * saw recently, in memory only.
 *
 * <p>Persisted ({@code <runtime>/haipro/ambient.json}, owner-only, atomically replaced, see
 * {@link HaiproStateFile}): {@code config} (switches, target conversation, quiet hours, wake limits,
 * rules) with a {@code revision} for lost-update checks, the IDs of the two event-bus bindings the hub
 * keeps on the target conversation, and {@code mainThread}, the last conversation the Assistant reported as
 * TAKU's (kept even while the hub does not follow it, so turning following back on or a broker restart with
 * an empty target can bind it without waiting for the next report). Nothing in this file is private content: every name a rule matches
 * on comes from the owner's own {@code ambient/config} call, never from the repository.
 *
 * <p>Not persisted, by design: the ring buffer of recent events and routing decisions, the dedupe window
 * and the wake counters. They hold other apps' message text, so they live only as long as the broker
 * process; a restart forgets them and starts with fresh limits. The bus keeps its own durable copy of
 * whatever was actually delivered to the conversation.
 */
final class AmbientEventStore {
    static final int VERSION = 1;
    static final String MODE_WAKE = "wake_agent", MODE_INJECT = "inject_only", MODE_RECORD = "record", MODE_DROP = "drop";
    static final Set<String> RULE_MODES = Set.of(MODE_WAKE, MODE_INJECT, MODE_RECORD, MODE_DROP);
    static final Set<String> DEFAULT_MODES = Set.of(MODE_WAKE, MODE_INJECT, MODE_RECORD);
    static final Set<String> QUIET_MODES = Set.of(MODE_INJECT, MODE_RECORD);
    static final List<String> PRIORITIES = List.of("low", "normal", "high", "urgent");
    static final int MAX_PATTERN = 120, MAX_RECENT = 200, MAX_DEDUPE = 2048;
    /** The default that capped wakes per hour before {@code maxWakesPerHour} meant "0 = no cap"; see {@link #UNCAPPED_WAKES}. */
    static final long LEGACY_DEFAULT_WAKES_PER_HOUR = 6;
    /** Top-level state marker: a stored {@code maxWakesPerHour} of the legacy default was already lifted to 0 (no cap). */
    static final String UNCAPPED_WAKES = "wakeBudgetUncapped";
    static final long MAX_WINDOW_MS = 24 * 3_600_000L;
    static final String SOURCE_PATTERN = "[a-z][a-z0-9_]{1,31}", RULE_ID = "[a-z0-9][a-z0-9_.-]{0,63}";
    static final Set<String> CONFIG_FIELDS = Set.of("enabled", "targetThreadId", "followMainThread", "defaultMode", "priorityThreshold",
            "wakePermissionMode", "wakeDebounceMs", "dedupeWindowMs", "wakeCooldownMs", "maxWakesPerHour", "quietHours", "sources",
            "packageSources", "rules");
    static final Set<String> RULE_FIELDS = Set.of("id", "label", "enabled", "source", "packageName", "origin", "senders", "channels",
            "keywords", "minPriority", "mode", "bypassQuietHours");

    private final ProactiveEventBus.Persistence persistence;
    private final LongSupplier clock;
    private JSONObject state;
    /** Event IDs start from the clock (x10) so a restarted broker never reuses one the bus still remembers. */
    private long nextId;
    private final Deque<JSONObject> recent = new ArrayDeque<>();
    /** dedupeKey -> the record it merged into (same object as in {@link #recent}, or a detached copy once evicted). */
    private final LinkedHashMap<String, JSONObject> dedupe = new LinkedHashMap<>();
    private final Deque<Long> wakes = new ArrayDeque<>();
    private final Map<String, Long> lastWakeByChannel = new LinkedHashMap<>(64, 0.75f, true);

    AmbientEventStore(ProactiveEventBus.Persistence persistence, LongSupplier clock) throws Exception {
        this.persistence = persistence;
        this.clock = clock;
        this.nextId = Math.max(1, clock.getAsLong()) * 10;
        JSONObject loaded = persistence.load();
        if (loaded == null) state = empty();
        else {
            if (loaded.optInt("version") != VERSION) throw new IllegalStateException("AMBIENT_STORE_UNSUPPORTED_VERSION");
            JSONObject config = config(loaded.optJSONObject("config") == null ? new JSONObject() : loaded.getJSONObject("config"), defaults());
            // Configs saved while 6 wakes/hour was the default carry that 6 without the owner having chosen it: lift it once to 0 (no cap).
            if (!loaded.optBoolean(UNCAPPED_WAKES) && config.optLong("maxWakesPerHour") == LEGACY_DEFAULT_WAKES_PER_HOUR) config.put("maxWakesPerHour", 0);
            state = new JSONObject().put("version", VERSION).put("revision", loaded.optLong("revision", 1)).put("config", config)
                    .put("bindings", loaded.optJSONObject("bindings") == null ? new JSONObject() : loaded.getJSONObject("bindings"))
                    .put(UNCAPPED_WAKES, true);
            if (loaded.has("mainThread")) {
                try { state.put("mainThread", thread(loaded.opt("mainThread"))); }
                catch (IllegalArgumentException corrupt) { /* Forgotten: the next report records it again. */ }
            }
        }
    }

    private static JSONObject empty() throws Exception {
        return new JSONObject().put("version", VERSION).put("revision", 1).put("config", defaults()).put("bindings", new JSONObject()).put(UNCAPPED_WAKES, true);
    }

    long now() { return clock.getAsLong(); }

    /**
     * Defaults that keep the single chat quiet: everything is recorded, only events at or above
     * {@code high} reach the conversation, and they arrive as silent context until a rule asks for a wake.
     */
    static JSONObject defaults() throws Exception {
        return new JSONObject().put("enabled", true).put("targetThreadId", "").put("followMainThread", true)
                .put("defaultMode", MODE_INJECT).put("priorityThreshold", "high").put("wakePermissionMode", "readOnly")
                .put("wakeDebounceMs", 3_000).put("dedupeWindowMs", 120_000).put("wakeCooldownMs", 300_000).put("maxWakesPerHour", 0)
                .put("quietHours", JSONObject.NULL).put("sources", new JSONObject()).put("packageSources", new JSONObject())
                .put("rules", new JSONArray());
    }

    synchronized JSONObject config() throws Exception { return new JSONObject(state.getJSONObject("config").toString()); }

    synchronized long revision() throws Exception { return state.getLong("revision"); }

    synchronized JSONObject bindings() throws Exception { return new JSONObject(state.getJSONObject("bindings").toString()); }

    /** Replace the persisted config (already validated) and bump the revision. */
    synchronized JSONObject saveConfig(JSONObject config, long expectedRevision) throws Exception {
        if (expectedRevision > 0 && expectedRevision != state.getLong("revision")) throw new IllegalStateException("AMBIENT_CONFIG_STALE");
        JSONObject next = new JSONObject(state.toString()).put("config", config).put("revision", state.getLong("revision") + 1);
        persistence.save(next);
        state = next;
        return config();
    }

    /** The last conversation the Assistant reported as TAKU's: an ID, "" for none yet, or null when never reported. */
    synchronized String mainThread() throws Exception { return state.has("mainThread") ? state.getString("mainThread") : null; }

    /** Records the Assistant's report (already validated). Writes only on a change. */
    synchronized void saveMainThread(String threadId) throws Exception {
        if (threadId.equals(mainThread())) return;
        JSONObject next = new JSONObject(state.toString()).put("mainThread", threadId);
        persistence.save(next);
        state = next;
    }

    synchronized void saveBindings(JSONObject bindings) throws Exception {
        JSONObject next = new JSONObject(state.toString()).put("bindings", bindings);
        persistence.save(next);
        state = next;
    }

    // ---------------------------------------------------------------- validation

    /** {@code patch} applied over {@code base}, every field validated. Unknown fields are refused. */
    static JSONObject config(JSONObject patch, JSONObject base) throws Exception {
        JSONObject out = new JSONObject(base.toString());
        for (Iterator<String> it = patch.keys(); it.hasNext(); ) {
            String key = it.next();
            if (!CONFIG_FIELDS.contains(key)) throw new IllegalArgumentException("UNSUPPORTED_PARAMETER");
        }
        for (String flag : new String[]{"enabled", "followMainThread"}) {
            if (!patch.has(flag)) continue;
            if (!(patch.opt(flag) instanceof Boolean value)) throw new IllegalArgumentException("AMBIENT_FIELD_INVALID");
            out.put(flag, value);
        }
        if (patch.has("targetThreadId")) out.put("targetThreadId", thread(patch.opt("targetThreadId")));
        if (patch.has("defaultMode")) out.put("defaultMode", choice(patch.opt("defaultMode"), DEFAULT_MODES, "AMBIENT_MODE_INVALID"));
        if (patch.has("priorityThreshold")) out.put("priorityThreshold", priority(patch.opt("priorityThreshold")));
        if (patch.has("wakePermissionMode"))
            out.put("wakePermissionMode", choice(patch.opt("wakePermissionMode"), ProactiveEventBus.PERMISSION_MODES, "AMBIENT_FIELD_INVALID"));
        if (patch.has("wakeDebounceMs")) out.put("wakeDebounceMs", number(patch.opt("wakeDebounceMs"), 1, ProactiveEventBus.MAX_DEBOUNCE_MS));
        if (patch.has("dedupeWindowMs")) out.put("dedupeWindowMs", number(patch.opt("dedupeWindowMs"), 0, MAX_WINDOW_MS));
        if (patch.has("wakeCooldownMs")) out.put("wakeCooldownMs", number(patch.opt("wakeCooldownMs"), 0, MAX_WINDOW_MS));
        if (patch.has("maxWakesPerHour")) out.put("maxWakesPerHour", number(patch.opt("maxWakesPerHour"), 0, Integer.MAX_VALUE));
        if (patch.has("quietHours")) out.put("quietHours", quietHours(patch.opt("quietHours")));
        if (patch.has("sources")) out.put("sources", sourceSwitches(patch.opt("sources")));
        if (patch.has("packageSources")) out.put("packageSources", packageSources(patch.opt("packageSources")));
        if (patch.has("rules")) out.put("rules", rules(patch.opt("rules")));
        return out;
    }

    static String thread(Object raw) {
        if (raw == null || raw == JSONObject.NULL) return "";
        if (!(raw instanceof String value) || !value.isEmpty() && !value.matches("[a-f0-9-]{36}")) throw new IllegalArgumentException("AMBIENT_THREAD_INVALID");
        return value;
    }

    static String priority(Object raw) {
        if (!(raw instanceof String value) || !PRIORITIES.contains(value)) throw new IllegalArgumentException("AMBIENT_PRIORITY_INVALID");
        return value;
    }

    static int rank(String priority) { return Math.max(0, PRIORITIES.indexOf(priority)); }

    private static String choice(Object raw, Set<String> allowed, String code) {
        if (!(raw instanceof String value) || !allowed.contains(value)) throw new IllegalArgumentException(code);
        return value;
    }

    private static long number(Object raw, long min, long max) {
        if (!(raw instanceof Number n) || n.doubleValue() != n.longValue() || n.longValue() < min || n.longValue() > max)
            throw new IllegalArgumentException("AMBIENT_FIELD_INVALID");
        return n.longValue();
    }

    static String source(Object raw) {
        if (!(raw instanceof String value) || !value.matches(SOURCE_PATTERN) || ProactiveEventSources.AMBIENT.equals(value))
            throw new IllegalArgumentException("AMBIENT_SOURCE_INVALID");
        return value;
    }

    static Object quietHours(Object raw) throws Exception {
        if (raw == null || raw == JSONObject.NULL) return JSONObject.NULL;
        if (!(raw instanceof JSONObject spec)) throw new IllegalArgumentException("AMBIENT_QUIET_HOURS_INVALID");
        for (Iterator<String> it = spec.keys(); it.hasNext(); )
            if (!Set.of("start", "end", "timeZone", "mode").contains(it.next())) throw new IllegalArgumentException("AMBIENT_QUIET_HOURS_INVALID");
        LocalTime start = clock(spec.opt("start")), end = clock(spec.opt("end"));
        if (start.equals(end)) throw new IllegalArgumentException("AMBIENT_QUIET_HOURS_INVALID");
        JSONObject out = new JSONObject().put("start", spec.getString("start")).put("end", spec.getString("end"))
                .put("mode", spec.has("mode") ? choice(spec.opt("mode"), QUIET_MODES, "AMBIENT_QUIET_HOURS_INVALID") : MODE_INJECT);
        if (spec.has("timeZone")) {
            try { out.put("timeZone", ZoneId.of(spec.getString("timeZone")).getId()); }
            catch (DateTimeException | org.json.JSONException invalid) { throw new IllegalArgumentException("AMBIENT_QUIET_HOURS_INVALID"); }
        }
        return out;
    }

    private static LocalTime clock(Object raw) {
        if (!(raw instanceof String value) || !value.matches("([01][0-9]|2[0-3]):[0-5][0-9]")) throw new IllegalArgumentException("AMBIENT_QUIET_HOURS_INVALID");
        return LocalTime.parse(value);
    }

    private static JSONObject sourceSwitches(Object raw) throws Exception {
        if (!(raw instanceof JSONObject spec)) throw new IllegalArgumentException("AMBIENT_SOURCES_INVALID");
        JSONObject out = new JSONObject();
        for (Iterator<String> it = spec.keys(); it.hasNext(); ) {
            String name = it.next();
            if (!(spec.opt(name) instanceof Boolean on)) throw new IllegalArgumentException("AMBIENT_SOURCES_INVALID");
            out.put(source(name), on);
        }
        return out;
    }

    private static JSONObject packageSources(Object raw) throws Exception {
        if (!(raw instanceof JSONObject spec)) throw new IllegalArgumentException("AMBIENT_PACKAGE_SOURCES_INVALID");
        JSONObject out = new JSONObject();
        for (Iterator<String> it = spec.keys(); it.hasNext(); ) {
            String pkg = it.next();
            if (!ProactiveEventSources.validPackage(pkg) || ProactiveEventSources.takuPackage(pkg)) throw new IllegalArgumentException("AMBIENT_PACKAGE_SOURCES_INVALID");
            out.put(pkg, source(spec.opt(pkg)));
        }
        return out;
    }

    static JSONArray rules(Object raw) throws Exception {
        if (!(raw instanceof JSONArray list)) throw new IllegalArgumentException("AMBIENT_RULES_INVALID");
        JSONArray out = new JSONArray();
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < list.length(); i++) {
            if (!(list.opt(i) instanceof JSONObject spec)) throw new IllegalArgumentException("AMBIENT_RULE_INVALID");
            JSONObject rule = rule(spec);
            if (!ids.add(rule.getString("id"))) throw new IllegalArgumentException("AMBIENT_RULE_DUPLICATE");
            out.put(rule);
        }
        return out;
    }

    /**
     * One rule. Every criterion it names must match; a criterion it omits matches anything. Lists match
     * when any entry does: {@code senders}/{@code channels}/{@code origin} are case-insensitive globs
     * ({@code *}, {@code ?}; no wildcard means the whole value), {@code keywords} are case-insensitive
     * substrings of the title or summary. No regular expression is ever built from owner text.
     */
    static JSONObject rule(JSONObject spec) throws Exception {
        for (Iterator<String> it = spec.keys(); it.hasNext(); )
            if (!RULE_FIELDS.contains(it.next())) throw new IllegalArgumentException("AMBIENT_RULE_INVALID");
        if (!(spec.opt("id") instanceof String id) || !id.matches(RULE_ID)) throw new IllegalArgumentException("AMBIENT_RULE_ID_INVALID");
        JSONObject rule = new JSONObject().put("id", id)
                .put("mode", choice(spec.opt("mode"), RULE_MODES, "AMBIENT_MODE_INVALID"))
                .put("label", ProactiveEventBus.line(spec.optString("label"), 80))
                .put("enabled", !spec.has("enabled") || flag(spec.opt("enabled")))
                .put("bypassQuietHours", spec.has("bypassQuietHours") && flag(spec.opt("bypassQuietHours")));
        if (spec.has("source") && !"*".equals(spec.opt("source"))) rule.put("source", source(spec.opt("source")));
        if (spec.has("packageName")) {
            String pkg = spec.optString("packageName");
            if (!ProactiveEventSources.validPackage(pkg)) throw new IllegalArgumentException("AMBIENT_RULE_INVALID");
            rule.put("packageName", pkg);
        }
        if (spec.has("origin")) rule.put("origin", pattern(spec.opt("origin")));
        for (String field : new String[]{"senders", "channels", "keywords"}) if (spec.has(field)) rule.put(field, list(spec.opt(field)));
        if (spec.has("minPriority")) rule.put("minPriority", priority(spec.opt("minPriority")));
        boolean criteria = false;
        for (String field : new String[]{"source", "packageName", "origin", "senders", "channels", "keywords", "minPriority"}) criteria |= rule.has(field);
        if (!criteria) throw new IllegalArgumentException("AMBIENT_RULE_EMPTY");
        return rule;
    }

    private static boolean flag(Object raw) {
        if (!(raw instanceof Boolean value)) throw new IllegalArgumentException("AMBIENT_RULE_INVALID");
        return value;
    }

    private static String pattern(Object raw) {
        if (!(raw instanceof String text)) throw new IllegalArgumentException("AMBIENT_RULE_INVALID");
        String value = ProactiveEventBus.line(text, MAX_PATTERN).toLowerCase(Locale.ROOT);
        if (value.isEmpty() || value.replace("*", "").replace("?", "").isEmpty()) throw new IllegalArgumentException("AMBIENT_RULE_INVALID");
        return value;
    }

    private static JSONArray list(Object raw) {
        if (!(raw instanceof JSONArray entries) || entries.length() == 0) throw new IllegalArgumentException("AMBIENT_RULE_INVALID");
        JSONArray out = new JSONArray();
        for (int i = 0; i < entries.length(); i++) out.put(pattern(entries.opt(i)));
        return out;
    }

    // ---------------------------------------------------------------- recent buffer, dedupe and wake counters

    synchronized String nextId() { return "amb_" + nextId++; }

    /**
     * The earlier record of the same event inside the window, with its repeat count raised, or null.
     * Expired keys are pruned on the way.
     */
    synchronized JSONObject repeat(String dedupeKey, long windowMs, long now) throws Exception {
        for (Iterator<Map.Entry<String, JSONObject>> it = dedupe.entrySet().iterator(); it.hasNext(); ) {
            JSONObject earlier = it.next().getValue();
            if (now - earlier.optLong("lastSeenAt") >= windowMs) it.remove();
        }
        JSONObject earlier = windowMs <= 0 ? null : dedupe.get(dedupeKey);
        if (earlier == null) return null;
        earlier.put("repeats", earlier.optInt("repeats", 1) + 1).put("lastSeenAt", now);
        return new JSONObject(earlier.toString());
    }

    /** Remember a new record (newest first) and, unless it was muted, its dedupe key. */
    synchronized void remember(JSONObject record, String dedupeKey, boolean dedupable) throws Exception {
        recent.addFirst(record);
        while (recent.size() > MAX_RECENT) recent.removeLast();
        if (!dedupable) return;
        dedupe.put(dedupeKey, record);
        while (dedupe.size() > MAX_DEDUPE) dedupe.remove(dedupe.keySet().iterator().next());
    }

    synchronized JSONArray recent(int limit, String source, String action, long since) throws Exception {
        JSONArray out = new JSONArray();
        for (JSONObject record : recent) {
            if (out.length() >= limit) break;
            if (!source.isEmpty() && !source.equals(record.optString("source"))) continue;
            if (!action.isEmpty() && !action.equals(record.getJSONObject("decision").optString("action"))) continue;
            if (since > 0 && record.optLong("receivedAt") < since) continue;
            out.put(new JSONObject(record.toString()));
        }
        return out;
    }

    synchronized JSONObject counts() throws Exception {
        Map<String, Integer> byAction = new LinkedHashMap<>();
        for (JSONObject record : recent) byAction.merge(record.getJSONObject("decision").optString("action"), 1, Integer::sum);
        JSONObject out = new JSONObject().put("total", recent.size());
        for (Map.Entry<String, Integer> entry : byAction.entrySet()) out.put(entry.getKey(), (int) entry.getValue());
        return out;
    }

    synchronized int wakesInLastHour(long now) {
        while (!wakes.isEmpty() && now - wakes.peekFirst() >= 3_600_000L) wakes.removeFirst();
        return wakes.size();
    }

    synchronized long lastWake(String channelKey) { return lastWakeByChannel.getOrDefault(channelKey, Long.MIN_VALUE); }

    synchronized void woke(String channelKey, long now) {
        wakes.addLast(now);
        lastWakeByChannel.put(channelKey, now);
        while (lastWakeByChannel.size() > MAX_DEDUPE) lastWakeByChannel.remove(lastWakeByChannel.keySet().iterator().next());
    }

    /** Test and diagnostics helper: the remembered records, oldest first. */
    synchronized List<JSONObject> snapshot() { return new ArrayList<>(recent); }
}
