package org.agentos.lab;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro heartbeat: decides, once per round, whether the assistant should push one open work item
 * forward by itself. Rounds come from a five-field {@link ProactiveCron} schedule (ticked by the broker
 * timer) or from an explicit {@code heartbeat/evaluate} call.
 *
 * <p>Rules, in order:
 * <ol>
 *   <li>If any open item still has a delegated task ({@code delegateRef}) or waits for the user
 *       ({@code waiting_user}), the round is skipped silently: the assistant is already waiting for
 *       someone and must not nag.</li>
 *   <li>Otherwise the highest-priority {@code active} item (ties: the one that waited longest for
 *       progress) becomes the round's {@code advance} trigger.</li>
 *   <li>If that item was already picked and nothing moved it since, its {@code stallCount} grows; when
 *       it reaches {@code stallLimit} (default 3) the item becomes {@code blocked} and the round emits a
 *       {@code blocked} attention event that asks the user to step in, instead of another nudge.</li>
 * </ol>
 *
 * <p>The evaluator is mechanical like the event bus: it never reads what an item says. Its result is a
 * payload the broker publishes on the first-party {@code heartbeat} source, so delivery, deduplication,
 * do-not-disturb and the proposal/confirm flow are the bus's, unchanged.
 */
final class HeartbeatEvaluator {
    static final int DEFAULT_STALL_LIMIT = 3, MAX_STALL_LIMIT = 20;
    static final String SKIP = "skip", IDLE = "idle", ADVANCE = "advance", BLOCKED = "blocked";
    static final Set<String> CONFIGURE_FIELDS = Set.of("enabled", "cron", "stallLimit");

    private final WorkItemStore store;
    private final ZoneId defaultZone;

    HeartbeatEvaluator(WorkItemStore store, ZoneId defaultZone) {
        this.store = store;
        this.defaultZone = defaultZone;
    }

    static int stallLimit(JSONObject heartbeat) {
        int value = heartbeat.optInt("stallLimit", DEFAULT_STALL_LIMIT);
        return value < 1 || value > MAX_STALL_LIMIT ? DEFAULT_STALL_LIMIT : value;
    }

    /** User surface: switch the schedule on or off, change its cron or the stall limit. */
    JSONObject configure(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, CONFIGURE_FIELDS, "op", "action");
        return store.change(next -> {
            JSONObject heartbeat = next.getJSONObject("heartbeat");
            long now = store.now();
            if (spec.has("stallLimit")) {
                Object raw = spec.get("stallLimit");
                if (!(raw instanceof Number n) || n.doubleValue() != n.intValue() || n.intValue() < 1 || n.intValue() > MAX_STALL_LIMIT)
                    throw new IllegalArgumentException("HEARTBEAT_STALL_LIMIT_INVALID");
                heartbeat.put("stallLimit", n.intValue());
            }
            if (spec.has("cron")) {
                Object raw = spec.get("cron");
                if (raw == JSONObject.NULL) heartbeat.remove("cron");
                else if (raw instanceof JSONObject cron) {
                    ProactiveCron schedule = ProactiveCron.parse(cron.optString("expr"), cron.optString("timeZone", defaultZone.getId()));
                    heartbeat.put("cron", new JSONObject().put("expr", schedule.expression).put("timeZone", schedule.zone.getId())
                            .put("nextFireAt", schedule.next(now)));
                } else throw new IllegalArgumentException("EVENT_CRON_INVALID");
            }
            if (spec.has("enabled")) {
                Object raw = spec.get("enabled");
                if (!(raw instanceof Boolean on)) throw new IllegalArgumentException("HEARTBEAT_FIELD_INVALID");
                heartbeat.put("enabled", on);
            }
            if (heartbeat.optBoolean("enabled") && !heartbeat.has("cron")) throw new IllegalArgumentException("HEARTBEAT_CRON_REQUIRED");
            heartbeat.put("updatedAt", now);
            return describe(heartbeat);
        });
    }

    private static JSONObject describe(JSONObject heartbeat) throws Exception {
        JSONObject out = new JSONObject().put("enabled", heartbeat.optBoolean("enabled")).put("stallLimit", stallLimit(heartbeat))
                .put("round", heartbeat.optLong("round")).put("lastEvaluatedAt", heartbeat.optLong("lastEvaluatedAt"));
        JSONObject cron = heartbeat.optJSONObject("cron");
        out.put("cron", cron == null ? JSONObject.NULL : new JSONObject(cron.toString()));
        JSONObject last = heartbeat.optJSONObject("lastResult");
        out.put("lastResult", last == null ? JSONObject.NULL : new JSONObject(last.toString()));
        return out;
    }

    JSONObject status() throws Exception {
        JSONObject snapshot = store.snapshot();
        JSONObject out = describe(snapshot.getJSONObject("heartbeat")).put("counts", store.counts());
        // What the next round would do, without committing anything.
        out.put("preview", evaluateOn(snapshot, store.now(), "preview"));
        return out;
    }

    /** One round now. {@code dryRun} reports the decision without changing any item. */
    JSONObject evaluate(String trigger, boolean dryRun) throws Exception {
        if (dryRun) return evaluateOn(store.snapshot(), store.now(), trigger).put("dryRun", true);
        return store.change(next -> evaluateOn(next, store.now(), trigger));
    }

    /**
     * The scheduled round, if one is due: advances {@code nextFireAt} and evaluates. A schedule that
     * fell far behind (the device was off) runs once, not once per missed slot. Returns null when idle.
     */
    JSONObject tick() throws Exception {
        long now = store.now();
        JSONObject heartbeat = store.snapshot().getJSONObject("heartbeat");
        JSONObject cron = heartbeat.optJSONObject("cron");
        if (!heartbeat.optBoolean("enabled") || cron == null || cron.optLong("nextFireAt") <= 0 || cron.optLong("nextFireAt") > now) return null;
        return store.change(next -> {
            JSONObject live = next.getJSONObject("heartbeat").getJSONObject("cron");
            ProactiveCron schedule = ProactiveCron.parse(live.getString("expr"), live.getString("timeZone"));
            live.put("nextFireAt", schedule.next(now)).put("lastFiredAt", now);
            return evaluateOn(next, now, "cron");
        });
    }

    /** The decision procedure on a mutable board document. */
    static JSONObject evaluateOn(JSONObject board, long now, String trigger) throws Exception {
        JSONObject heartbeat = board.getJSONObject("heartbeat");
        int limit = stallLimit(heartbeat);
        long round = heartbeat.optLong("round") + 1;
        JSONObject items = board.getJSONObject("items");
        JSONArray delegates = new JSONArray(), waiting = new JSONArray();
        List<JSONObject> active = new ArrayList<>();
        for (Iterator<String> it = items.keys(); it.hasNext(); ) {
            JSONObject item = items.getJSONObject(it.next());
            String status = item.getString("status");
            if (WorkItemStore.DONE.equals(status)) continue;
            if (!item.optString("delegateRef").isEmpty())
                delegates.put(new JSONObject().put("itemId", item.getString("id")).put("delegateRef", item.getString("delegateRef")));
            if (WorkItemStore.WAITING_USER.equals(status)) waiting.put(item.getString("id"));
            if (WorkItemStore.ACTIVE.equals(status)) active.add(item);
        }
        JSONObject result = new JSONObject().put("round", round).put("trigger", trigger).put("evaluatedAt", now).put("stallLimit", limit);
        if (delegates.length() > 0 || waiting.length() > 0) {
            result.put("action", SKIP).put("reason", delegates.length() > 0 ? "delegate_open" : "waiting_user")
                    .put("openDelegates", delegates).put("waitingUser", waiting);
        } else if (active.isEmpty()) {
            result.put("action", IDLE).put("reason", "no_active_items");
        } else {
            active.sort(WorkItemStore.order());
            JSONObject item = active.get(0);
            boolean nudgedBefore = item.optLong("lastNudgedAt") > 0;
            boolean moved = item.optLong("lastProgressAt") > item.optLong("lastNudgedAt");
            int stalls = nudgedBefore && !moved ? item.optInt("stallCount") + 1 : item.optInt("stallCount");
            item.put("stallCount", stalls);
            if (stalls >= limit) {
                JSONArray notes = item.optJSONArray("notes") == null ? new JSONArray() : item.getJSONArray("notes");
                notes.put(new JSONObject().put("at", now).put("text", "Heartbeat marked this item blocked after " + stalls + " rounds without progress."));
                while (notes.length() > WorkItemStore.MAX_NOTES) notes.remove(0);
                item.put("notes", notes).put("status", WorkItemStore.BLOCKED).put("blockedAt", now).put("updatedAt", now);
                result.put("action", BLOCKED).put("reason", "stalled");
            } else {
                item.put("lastNudgedAt", now);
                result.put("action", ADVANCE).put("reason", stalls == 0 ? "highest_priority" : "retry_after_stall");
            }
            result.put("item", summary(item)).put("payload", payload(result.getString("action"), item, round, limit));
        }
        heartbeat.put("round", round).put("lastEvaluatedAt", now)
                .put("lastResult", new JSONObject().put("action", result.getString("action")).put("reason", result.getString("reason"))
                        .put("round", round).put("at", now).put("itemId", result.has("item") ? result.getJSONObject("item").getString("id") : ""));
        return result;
    }

    private static JSONObject summary(JSONObject item) throws Exception {
        return new JSONObject().put("id", item.getString("id")).put("title", item.getString("title")).put("status", item.getString("status"))
                .put("nextStep", item.optString("nextStep")).put("priority", item.optInt("priority")).put("stallCount", item.optInt("stallCount"))
                .put("lastProgressAt", item.optLong("lastProgressAt"));
    }

    /** The event fields for the `heartbeat` source; {@link #normalize} is the only reader. */
    static JSONObject payload(String action, JSONObject item, long round, int limit) throws Exception {
        return new JSONObject().put("kind", action).put("round", round).put("itemId", item.getString("id"))
                .put("title", item.getString("title")).put("nextStep", item.optString("nextStep")).put("priority", item.optInt("priority"))
                .put("stallCount", item.optInt("stallCount")).put("stallLimit", limit)
                .put("needsUser", BLOCKED.equals(action));
    }

    /** Producer fields -> bounded bus event. Match key is the event kind so bindings can pick nudges or attention only. */
    static ProactiveEventSources.Normalized normalize(JSONObject in) throws Exception {
        String kind = in.optString("kind");
        if (!ADVANCE.equals(kind) && !BLOCKED.equals(kind)) throw new IllegalArgumentException("EVENT_FIELD_INVALID");
        String itemId = WorkItemStore.id(in.optString("itemId"));
        long round = in.optLong("round");
        if (round <= 0) throw new IllegalArgumentException("EVENT_FIELD_INVALID");
        JSONObject payload = new JSONObject().put("kind", kind).put("round", round).put("itemId", itemId)
                .put("title", ProactiveEventSources.clip(in.optString("title"), WorkItemStore.MAX_TITLE, false))
                .put("nextStep", ProactiveEventSources.clip(in.optString("nextStep"), WorkItemStore.MAX_STEP, true))
                .put("priority", in.optInt("priority")).put("stallCount", in.optInt("stallCount")).put("stallLimit", in.optInt("stallLimit"))
                .put("needsUser", BLOCKED.equals(kind));
        return new ProactiveEventSources.Normalized(kind, "hb:" + round + ":" + itemId, payload, null, null);
    }
}
