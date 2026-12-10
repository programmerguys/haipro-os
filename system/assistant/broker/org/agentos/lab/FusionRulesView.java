// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * "Who may interrupt me" as the Fusion -1 page's Settings tab reads and changes it (Fusion contract §3.6): a view
 * over the ambient perception hub's configuration ({@link AmbientEventHub}, {@code ambient/config}), today's counts
 * of what was let through and what was kept quiet, and the notch's two user settings. It owns no rule: rules stay the
 * hub's, written by the owner through Taku. It only switches one on or off, sets one of three presets for everything
 * no rule names, and passes the notch's budget and long-task switch on to the group that keeps them.
 *
 * <p><b>Presets.</b> A preset is exactly a pair of hub settings, {@code defaultMode} and {@code priorityThreshold}
 * ({@link #PRESETS}): {@code silent} records everything, {@code context} lets what matters ride along with the next
 * turn (the hub's own default), {@code wake} lets what matters wake Taku. Any other pair is the owner's own
 * configuration and reads as {@code custom}. Writing a preset is one {@code ambient/config} call with that pair, so
 * the result is the same configuration a hand-written call gives.
 *
 * <p><b>Counts.</b> The hub keeps its recent decisions only in memory, 200 at most, and forgets them on a restart.
 * Today's counts would be wrong after either, so this view keeps a small tally of its own
 * ({@code <runtime>/haipro/fusion-rules.json}): each decision is counted once, by its id, the first time
 * {@link #tally} sees it. A wake is "let through"; an event recorded, injected silently or muted is "kept quiet".
 * Not counted: the result of work the owner delegated (they asked for it), an event the hub ignored because the hub
 * or its source is switched off, and a repeat the hub merged into an earlier event. The tally holds no event
 * content, only two numbers, the local day they belong to and the ids at its watermark; a new local day starts both
 * at zero.
 *
 * <p><b>The notch's settings</b> (hourly budget, long tasks on the notch) belong to the notch, another group. This
 * view shows what the notch reports and never keeps a copy:
 * <ol>
 *   <li>A group that keeps them as user settings registers {@value #LEDGER_GET} and {@value #LEDGER_SET}
 *       ({@link FusionActions#callHook}); then both can be changed here. No group does yet.</li>
 *   <li>Otherwise the feed's {@code budget} section ({@link #attach}) says what the notch uses now: the hourly limit
 *       Home last reported from its policy ({@code fusion.notch.params hourLimit}) and today's two notch counts. The
 *       settings are then shown and cannot be written ({@value #SETTING_UNAVAILABLE}); long tasks are always on.</li>
 *   <li>With neither (no notch on this phone) the limit reads as the shipped default.</li>
 * </ol>
 * There is no wake word in this build: that setting always reads off and cannot be written.
 *
 * <p>Thread-safe: every public method takes this object's lock; the hub has its own.
 */
final class FusionRulesView {
    static final int VERSION = 1;
    static final String SCHEMA = "haipro.fusion-rules/1";
    static final String SETTING_UNAVAILABLE = "FUSION_SETTING_UNAVAILABLE", RULE_NOT_FOUND = "FUSION_RULE_NOT_FOUND";
    static final String LEDGER_GET = "ledger.settings.get", LEDGER_SET = "ledger.settings.set";
    static final int MAX_HOUR_LIMIT = 12, MAX_RECENT = 50, MAX_SEEN = 256;
    /** fusion.notch.params {@code hourLimit} as shipped; read from the built-in table when it can be. */
    static final int DEFAULT_HOUR_LIMIT = 2;

    /** Preset name → {defaultMode, priorityThreshold}. The same table as src/fusion/rules.ts PRESET_CONFIG. */
    static final Map<String, String[]> PRESETS = presets();

    private static Map<String, String[]> presets() {
        Map<String, String[]> m = new LinkedHashMap<>();
        m.put("silent", new String[]{AmbientEventStore.MODE_RECORD, "urgent"});
        m.put("context", new String[]{AmbientEventStore.MODE_INJECT, "high"});
        m.put("wake", new String[]{AmbientEventStore.MODE_WAKE, "high"});
        return java.util.Collections.unmodifiableMap(m);
    }

    /** What this view needs from the perception hub. */
    interface Hub {
        /** {@code ambient/config} read: {@code {revision, config, …}}. */
        JSONObject status() throws Exception;
        /** {@code ambient/config} write. */
        JSONObject configure(JSONObject patch) throws Exception;
        /** The remembered decisions received at or after [since], newest first. */
        JSONArray recent(long since) throws Exception;
    }

    /** The hub now, or null while the phone has none. */
    interface HubSource { Hub hub(); }

    /** The feed's latest snapshot ({@code haipro.fusion-feed/1}), or null while there is none. */
    interface Snapshots { JSONObject latest() throws Exception; }

    static Hub over(AmbientEventHub hub) {
        return new Hub() {
            @Override public JSONObject status() throws Exception { return hub.status(); }
            @Override public JSONObject configure(JSONObject patch) throws Exception { return hub.configure(patch); }
            @Override public JSONArray recent(long since) throws Exception {
                return hub.store.recent(AmbientEventStore.MAX_RECENT, "", "", since);
            }
        };
    }

    private final ProactiveEventBus.Persistence persistence;
    private final HubSource hubs;
    private final LongSupplier clock;
    private final ZoneId zone;
    /** {day, released, silenced, seenAt, seen[]}; loaded on first use. */
    private JSONObject tally;
    private volatile Snapshots snapshots = () -> null;

    FusionRulesView(ProactiveEventBus.Persistence persistence, HubSource hubs, LongSupplier clock, ZoneId zone) {
        this.persistence = persistence;
        this.hubs = hubs;
        this.clock = clock;
        this.zone = zone;
    }

    /** Where the notch's own numbers are read from when no group keeps them as settings: the feed this group joined. */
    void attach(Snapshots source) { snapshots = source == null ? () -> null : source; }

    // ---------------------------------------------------------------- fusion/rules/get

    synchronized JSONObject read() throws Exception {
        Hub hub = hubs.hub();
        JSONObject out = new JSONObject().put("schema", SCHEMA).put("available", hub != null);
        JSONArray rules = new JSONArray();
        long revision = 0;
        JSONObject rest = new JSONObject().put("preset", "custom");
        if (hub != null) {
            JSONObject status = hub.status();
            JSONObject config = status.getJSONObject("config");
            revision = status.optLong("revision");
            JSONArray stored = config.getJSONArray("rules");
            for (int i = 0; i < stored.length(); i++) rules.put(row(stored.getJSONObject(i)));
            String mode = config.getString("defaultMode"), threshold = config.getString("priorityThreshold");
            rest = new JSONObject().put("preset", presetOf(mode, threshold)).put("defaultMode", mode).put("priorityThreshold", threshold);
        }
        JSONObject counted = tally(hub);
        String day = counted.getString("day");
        // The notch's numbers: a group's user settings when one keeps them, else what the feed's budget section reports.
        JSONObject ledger = ledger();
        boolean writable = ledger != null;
        JSONObject notch = writable ? ledger : reported(day);
        int ambientReleased = counted.getInt("released"), ambientSilenced = counted.getInt("silenced");
        int notchGrown = whole(notch, "dayGrown"), notchSilenced = whole(notch, "daySilenced");
        JSONObject today = new JSONObject().put("day", day)
                .put("released", ambientReleased + notchGrown).put("silenced", ambientSilenced + notchSilenced)
                .put("ambient", new JSONObject().put("released", ambientReleased).put("silenced", ambientSilenced))
                .put("notch", notch == null ? JSONObject.NULL : new JSONObject().put("grown", notchGrown).put("silenced", notchSilenced));
        boolean limitKnown = notch != null && notch.opt("hourLimit") instanceof Integer;
        int hourLimit = limitKnown ? clampLimit(notch.getInt("hourLimit")) : builtinHourLimit();
        JSONObject longTasks = new JSONObject().put("enabled", !writable || ledger.optBoolean("longTasks", true)).put("writable", writable);
        long afterMs = writable && ledger.opt("longTaskAfterMs") instanceof Number n ? n.longValue() : builtinLongTaskAfterMs();
        if (afterMs > 0) longTasks.put("afterMs", afterMs);
        return out.put("revision", revision).put("rules", rules).put("rest", rest).put("today", today)
                .put("budget", new JSONObject().put("hourLimit", hourLimit).put("writable", writable)
                        .put("source", writable ? "settings" : limitKnown ? "notch" : "default"))
                .put("longTasks", longTasks)
                .put("wakeWord", new JSONObject().put("enabled", false).put("writable", false));
    }

    /** One rule as the tab lists it: what it is called, whether it is on, what it does, and what it matches. */
    static JSONObject row(JSONObject rule) throws Exception {
        String id = rule.getString("id"), label = rule.optString("label");
        return new JSONObject().put("id", id).put("label", label.isEmpty() ? id : label).put("enabled", rule.optBoolean("enabled", true))
                .put("mode", rule.getString("mode")).put("match", match(rule));
    }

    /** {@code 微信 · 老板 · "@我"}: the rule's criteria in one line, for the Agent and for a screen reader. */
    static String match(JSONObject rule) throws Exception {
        List<String> parts = new ArrayList<>();
        if (rule.has("source")) parts.add(AmbientEventHub.TAGS.getOrDefault(rule.getString("source"), rule.getString("source")));
        if (rule.has("packageName")) parts.add(rule.getString("packageName"));
        if (rule.has("origin")) parts.add(rule.getString("origin"));
        for (String field : new String[]{"senders", "channels"}) {
            JSONArray values = rule.optJSONArray(field);
            for (int i = 0; values != null && i < Math.min(2, values.length()); i++) parts.add(values.getString(i));
        }
        JSONArray keywords = rule.optJSONArray("keywords");
        for (int i = 0; keywords != null && i < Math.min(2, keywords.length()); i++) parts.add("\"" + keywords.getString(i) + "\"");
        if (rule.has("minPriority")) parts.add("≥ " + rule.getString("minPriority"));
        String joined = String.join(" · ", parts);
        return joined.codePointCount(0, joined.length()) <= 120 ? joined : joined.substring(0, joined.offsetByCodePoints(0, 120));
    }

    static String presetOf(String defaultMode, String priorityThreshold) {
        for (Map.Entry<String, String[]> preset : PRESETS.entrySet())
            if (preset.getValue()[0].equals(defaultMode) && preset.getValue()[1].equals(priorityThreshold)) return preset.getKey();
        return "custom";
    }

    // ---------------------------------------------------------------- fusion/rules/set

    /**
     * One change: {@code {rule, enabled}}, {@code {rest}}, {@code {hourLimit}}, {@code {longTasks}} or
     * {@code {wakeWord}}; a rule or preset change may carry {@code expectedRevision} (the revision the caller last
     * read: a stale one is refused with the hub's {@code AMBIENT_CONFIG_STALE}). Answers the view after the change.
     */
    synchronized JSONObject write(JSONObject spec) throws Exception {
        Set<String> changes = Set.of("rule", "rest", "hourLimit", "longTasks", "wakeWord");
        String change = null;
        for (Iterator<String> it = spec.keys(); it.hasNext(); ) {
            String key = it.next();
            if (changes.contains(key)) {
                if (change != null) throw new IllegalArgumentException(FusionActions.INVALID);
                change = key;
            } else if (!key.equals("enabled") && !key.equals("expectedRevision")) throw new IllegalArgumentException(FusionActions.INVALID);
        }
        if (change == null || spec.has("enabled") != change.equals("rule")) throw new IllegalArgumentException(FusionActions.INVALID);
        long expected = 0;
        if (spec.has("expectedRevision")) {
            if (!(spec.get("expectedRevision") instanceof Integer || spec.get("expectedRevision") instanceof Long) || spec.getLong("expectedRevision") < 1
                    || !(change.equals("rule") || change.equals("rest"))) throw new IllegalArgumentException(FusionActions.INVALID);
            expected = spec.getLong("expectedRevision");
        }
        switch (change) {
            case "rule": {
                if (!(spec.get("rule") instanceof String id) || !(spec.get("enabled") instanceof Boolean enabled)) throw new IllegalArgumentException(FusionActions.INVALID);
                Hub hub = requireHub();
                JSONArray rules = hub.status().getJSONObject("config").getJSONArray("rules");
                JSONObject found = null;
                for (int i = 0; i < rules.length() && found == null; i++) if (rules.getJSONObject(i).getString("id").equals(id)) found = rules.getJSONObject(i);
                if (found == null) throw new IllegalArgumentException(RULE_NOT_FOUND);
                // The whole rule goes back with only its switch changed: the hub replaces a rule by id, in place.
                JSONObject patch = new JSONObject().put("rule", new JSONObject(found.toString()).put("enabled", enabled));
                if (expected > 0) patch.put("expectedRevision", expected);
                hub.configure(patch);
                break;
            }
            case "rest": {
                if (!(spec.get("rest") instanceof String name) || !PRESETS.containsKey(name)) throw new IllegalArgumentException(FusionActions.INVALID);
                String[] pair = PRESETS.get(name);
                JSONObject patch = new JSONObject().put("defaultMode", pair[0]).put("priorityThreshold", pair[1]);
                if (expected > 0) patch.put("expectedRevision", expected);
                requireHub().configure(patch);
                break;
            }
            case "hourLimit": {
                Object raw = spec.get("hourLimit");
                if (!(raw instanceof Integer limit) || limit < 0 || limit > MAX_HOUR_LIMIT) throw new IllegalArgumentException(FusionActions.INVALID);
                setLedger(new JSONObject().put("hourLimit", limit));
                break;
            }
            case "longTasks": {
                if (!(spec.get("longTasks") instanceof Boolean on)) throw new IllegalArgumentException(FusionActions.INVALID);
                setLedger(new JSONObject().put("longTasks", on));
                break;
            }
            default: // wakeWord
                if (!(spec.get("wakeWord") instanceof Boolean)) throw new IllegalArgumentException(FusionActions.INVALID);
                throw new IllegalStateException(SETTING_UNAVAILABLE);
        }
        return read();
    }

    private Hub requireHub() {
        Hub hub = hubs.hub();
        if (hub == null) throw new IllegalStateException("AMBIENT_UNAVAILABLE");
        return hub;
    }

    // ---------------------------------------------------------------- the notch's ledger, by name

    /** The ledger's settings and today's notch counts, or null while no group keeps them. A failing hook reads as absent. */
    private static JSONObject ledger() {
        try { return FusionActions.callHook(LEDGER_GET, new JSONObject()); }
        catch (Exception failed) {
            System.err.println("HaiPro Fusion rules: " + LEDGER_GET + " failed: " + failed.getMessage());
            return null;
        }
    }

    private static void setLedger(JSONObject change) throws Exception {
        if (FusionActions.callHook(LEDGER_SET, change) == null) throw new IllegalStateException(SETTING_UNAVAILABLE);
    }

    /**
     * What the notch reports in the feed's {@code budget} section ({@code hourLimit}, {@code dayGrown},
     * {@code daySilenced}), or null while no group publishes one. The section's day counts are as of the snapshot:
     * one published before today's local midnight still carries yesterday's, which are not today's.
     */
    private JSONObject reported(String today) {
        try {
            JSONObject snapshot = snapshots.latest();
            JSONObject budget = snapshot == null ? null : snapshot.optJSONObject("budget");
            if (budget == null) return null;
            JSONObject out = new JSONObject();
            if (budget.opt("hourLimit") instanceof Integer limit) out.put("hourLimit", limit);
            if (today.equals(day(snapshot.optLong("at")))) {
                out.put("dayGrown", whole(budget, "dayGrown")).put("daySilenced", whole(budget, "daySilenced"));
            }
            return out;
        } catch (Exception unreadable) {
            System.err.println("HaiPro Fusion rules: feed budget unreadable: " + unreadable.getMessage());
            return null;
        }
    }

    private static int whole(JSONObject source, String key) {
        return source != null && source.opt(key) instanceof Integer value && value >= 0 ? value : 0;
    }

    private static int clampLimit(int limit) { return Math.max(0, Math.min(999, limit)); }

    /** {@code hourLimit} of the built-in {@code fusion.notch.params} table. */
    static int builtinHourLimit() {
        try {
            JSONObject table = new JSONObject(new String(com.haipro.live.policy.Builtins.table("fusion.notch.params"), StandardCharsets.UTF_8));
            return clampLimit(table.getJSONObject("params").getInt("hourLimit"));
        } catch (Exception | LinkageError unreadable) {
            return DEFAULT_HOUR_LIMIT;
        }
    }

    /** How long a task runs before the built-in admission table lets it onto the notch (its {@code ageMsBelow} row), or 0. */
    static long builtinLongTaskAfterMs() {
        try {
            JSONObject table = new JSONObject(new String(com.haipro.live.policy.Builtins.table("fusion.notch.admission"), StandardCharsets.UTF_8));
            JSONArray rows = table.getJSONObject("decision").getJSONArray("rows");
            for (int i = 0; i < rows.length(); i++) {
                JSONObject when = rows.getJSONObject(i).optJSONObject("if");
                if (when != null && "running".equals(when.optString("kind")) && when.has("ageMsBelow")) return when.getLong("ageMsBelow");
            }
        } catch (Exception | LinkageError unreadable) { /* no number to show */ }
        return 0;
    }

    // ---------------------------------------------------------------- today's counts

    /** The local day of [millis], {@code 2026-12-10}. */
    String day(long millis) { return LocalDate.ofInstant(Instant.ofEpochMilli(millis), zone).toString(); }

    private long dayStart(long millis) {
        return LocalDate.ofInstant(Instant.ofEpochMilli(millis), zone).atStartOfDay(zone).toInstant().toEpochMilli();
    }

    /** {@code released}, {@code silenced} or null (not counted) for one remembered decision. */
    static String kindOf(JSONObject record) {
        JSONObject decision = record.optJSONObject("decision");
        if (decision == null || "delegate_result".equals(decision.optString("reason"))) return null;
        switch (decision.optString("action")) {
            case "wake": return "released";
            case "inject": case "recorded": case "muted": return "silenced";
            default: return null;
        }
    }

    /** Counts what the hub decided since the last look, and answers today's tally. Called on every read and by the timer. */
    synchronized JSONObject tally() throws Exception { return tally(hubs.hub()); }

    private JSONObject tally(Hub hub) throws Exception {
        long now = clock.getAsLong();
        String today = day(now);
        if (tally == null) {
            JSONObject loaded = persistence.load();
            tally = loaded != null && loaded.optInt("version") == VERSION && loaded.optJSONObject("tally") != null ? loaded.getJSONObject("tally") : new JSONObject();
        }
        boolean changed = false;
        if (!today.equals(tally.optString("day"))) {
            // A new local day: both counts start again. The watermark stays, so yesterday's events are not counted today.
            tally = new JSONObject().put("day", today).put("released", 0).put("silenced", 0)
                    .put("seenAt", tally.optLong("seenAt")).put("seen", tally.optJSONArray("seen") == null ? new JSONArray() : tally.getJSONArray("seen"));
            changed = true;
        }
        if (hub != null) {
            long start = dayStart(now), seenAt = tally.optLong("seenAt");
            JSONArray seen = tally.optJSONArray("seen") == null ? new JSONArray() : tally.getJSONArray("seen");
            JSONArray records = hub.recent(Math.max(start, seenAt));
            int released = tally.optInt("released"), silenced = tally.optInt("silenced");
            // Oldest first, so the watermark only moves forward.
            for (int i = records.length() - 1; i >= 0; i--) {
                JSONObject record = records.getJSONObject(i);
                long at = record.optLong("receivedAt");
                String id = record.optString("id");
                if (at < start || at < seenAt || id.isEmpty() || (at == seenAt && contains(seen, id))) continue;
                if (at > seenAt) { seenAt = at; seen = new JSONArray(); }
                if (seen.length() < MAX_SEEN) seen.put(id);
                String kind = kindOf(record);
                if ("released".equals(kind)) released++;
                else if ("silenced".equals(kind)) silenced++;
                changed = true;
            }
            tally.put("released", released).put("silenced", silenced).put("seenAt", seenAt).put("seen", seen);
        }
        if (changed) {
            try { persistence.save(new JSONObject().put("version", VERSION).put("tally", tally)); }
            catch (Exception unsaved) { System.err.println("HaiPro Fusion rules: tally not saved: " + unsaved.getMessage()); }
        }
        return new JSONObject().put("day", tally.getString("day")).put("released", tally.getInt("released")).put("silenced", tally.getInt("silenced"));
    }

    private static boolean contains(JSONArray ids, String id) {
        for (int i = 0; i < ids.length(); i++) if (id.equals(ids.optString(i))) return true;
        return false;
    }

    // ---------------------------------------------------------------- fusion/rules/recent

    /**
     * Today's decisions, newest first, without their content: which source and sender, what happened, and the rule
     * that decided it. {@code limit} ≤ 50 (default 20); {@code kind}: {@code released} or {@code silenced}.
     */
    synchronized JSONObject recent(JSONObject spec) throws Exception {
        for (Iterator<String> it = spec.keys(); it.hasNext(); ) {
            String key = it.next();
            if (!key.equals("limit") && !key.equals("kind")) throw new IllegalArgumentException(FusionActions.INVALID);
        }
        int limit = 20;
        if (spec.has("limit")) {
            if (!(spec.get("limit") instanceof Integer n) || n < 1 || n > MAX_RECENT) throw new IllegalArgumentException(FusionActions.INVALID);
            limit = n;
        }
        String want = null;
        if (spec.has("kind")) {
            if (!(spec.get("kind") instanceof String kind) || !(kind.equals("released") || kind.equals("silenced"))) throw new IllegalArgumentException(FusionActions.INVALID);
            want = kind;
        }
        Hub hub = hubs.hub();
        JSONArray events = new JSONArray();
        long now = clock.getAsLong();
        if (hub != null) {
            JSONArray records = hub.recent(dayStart(now));
            for (int i = 0; i < records.length() && events.length() < limit; i++) {
                JSONObject record = records.getJSONObject(i);
                String kind = kindOf(record);
                if (kind == null || (want != null && !want.equals(kind))) continue;
                JSONObject decision = record.getJSONObject("decision");
                String source = record.optString("source");
                JSONObject event = new JSONObject().put("id", record.optString("id")).put("at", record.optLong("receivedAt")).put("kind", kind)
                        .put("source", source).put("tag", AmbientEventHub.TAGS.getOrDefault(source, source))
                        .put("sender", record.optString("sender")).put("channel", record.optString("channel"))
                        .put("action", decision.optString("action")).put("reason", decision.optString("reason"));
                for (String key : new String[]{"ruleId", "ruleLabel", "downgraded"}) if (decision.has(key)) event.put(key, decision.getString(key));
                events.put(event);
            }
        }
        return new JSONObject().put("schema", SCHEMA).put("day", day(now)).put("events", events)
                .put("note", "From the hub's in-memory record: at most its newest 200 events, and none from before the broker last started.");
    }
}
