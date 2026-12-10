// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Fusion FM-1's durable book (contract §1.3, red lines R8 and R10), kept in {@code <haipro>/fusion-ledger.json}
 * through {@code HaiproStateFile} ({@code FusionTaskWiring.store}) so it survives a broker restart:
 *
 * <ul>
 *   <li><b>Interrupt budget.</b> Each system-caused "grown" surface (a needs card, a failure hint outside the chat) is
 *       one stamp, recorded once per task and kind, so a Home restart that shows the same card again costs nothing.
 *       {@code hourUsed} counts stamps of the last rolling hour. {@code hourLimit} is the value Home last reported
 *       from its policy ({@code fusion.notch.params}; 0 = unlimited), 2 until it reports one.</li>
 *   <li><b>Day counts.</b> {@code dayGrown} and {@code daySilenced} (a needs held back as a solid line) restart at local
 *       midnight.</li>
 *   <li><b>Hidden tasks</b> (R10): a task the user swiped away stays off the notch whatever it does next.</li>
 *   <li><b>Answered asks</b>: an ask is answered once; the second answer is {@code FUSION_ASK_CLOSED}.</li>
 *   <li><b>Tracked and ack</b>: "do it in the background" lifts the 20 s wait; an answer just given lets a short
 *       result become a hint. Ack lasts {@link #ACK_WINDOW_MS}, the default of {@code fusion.notch.params ackWindowMs}
 *       (the broker cannot read Home's policy; Home applies its own window on top).</li>
 * </ul>
 *
 * Thread-safe (every method synchronized); time from the injected clock and zone, so the hour edge, midnight and a
 * clock change are host-tested.
 */
final class FusionLedger {
    static final int VERSION = 1;
    static final long HOUR_MS = 3_600_000L, ACK_WINDOW_MS = 15_000L, KEEP_MS = 7L * 24 * HOUR_MS;
    static final int MAX_HIDDEN = 256, MAX_ANSWERED = 512, MAX_STAMPS = 256, MAX_TRACKED = 256;
    static final int DEFAULT_HOUR_LIMIT = 2;
    static final java.util.Set<String> KINDS = java.util.Set.of("needs", "hint", "silenced");

    /** Where the book lives; {@link HaiproStateFile} on the phone, a map in tests. */
    interface Store {
        JSONObject load() throws Exception;
        void save(JSONObject state) throws Exception;
    }

    private final Store store;
    private final LongSupplier clock;
    private final ZoneId zone;
    /** "taskId kind" → wall ms, oldest first. */
    private final LinkedHashMap<String, Long> stamps = new LinkedHashMap<>();
    private final LinkedHashMap<String, Long> hidden = new LinkedHashMap<>();
    private final LinkedHashMap<String, Long> answered = new LinkedHashMap<>();
    private final LinkedHashMap<String, Long> tracked = new LinkedHashMap<>();
    private final Map<String, Long> acks = new LinkedHashMap<>();
    private int hourLimit = DEFAULT_HOUR_LIMIT, dayGrown, daySilenced;
    private String day = "";

    FusionLedger(Store store, LongSupplier clock, ZoneId zone) {
        this.store = store;
        this.clock = clock;
        this.zone = zone;
        JSONObject saved = null;
        try { saved = store.load(); }
        catch (Exception unreadable) { System.err.println("HaiPro Fusion ledger unreadable; starting empty: " + unreadable); }
        if (saved != null) restore(saved);
    }

    /** A book kept only in memory (host tests, or a jar without FusionTaskWiring). */
    static Store memory() {
        return new Store() {
            private String saved;
            @Override public synchronized JSONObject load() throws Exception { return saved == null ? null : new JSONObject(saved); }
            @Override public synchronized void save(JSONObject state) { saved = state.toString(); }
        };
    }

    // ------------------------------------------------------------------ budget and day counts

    /**
     * Records that the notch showed a system-caused surface for [taskId] ([kind] needs / hint) or held one back
     * (silenced). Returns false when this task and kind were already recorded (nothing changes).
     */
    synchronized boolean shown(String taskId, String kind, Integer reportedHourLimit) {
        if (!KINDS.contains(kind) || taskId == null || taskId.isEmpty()) throw new IllegalArgumentException(FusionActions.INVALID);
        long now = clock.getAsLong();
        rollDay(now);
        boolean limitChanged = false;
        if (reportedHourLimit != null && reportedHourLimit >= 0 && reportedHourLimit != hourLimit) {
            hourLimit = reportedHourLimit;
            limitChanged = true;
        }
        String key = taskId + " " + kind;
        if (stamps.containsKey(key)) {
            if (limitChanged) save();
            return false;
        }
        stamps.put(key, now);
        trim(stamps, MAX_STAMPS);
        if ("silenced".equals(kind)) daySilenced++;
        else dayGrown++;
        save();
        return true;
    }

    /** {@code budget} of the snapshot. Only grown stamps (needs, hint) spend the hour; silenced ones do not. */
    synchronized JSONObject budget() throws Exception {
        long now = clock.getAsLong();
        rollDay(now);
        return new JSONObject().put("hourLimit", hourLimit).put("hourUsed", hourUsed(now))
                .put("dayGrown", dayGrown).put("daySilenced", daySilenced);
    }

    private int hourUsed(long now) {
        int used = 0;
        for (Map.Entry<String, Long> stamp : stamps.entrySet()) {
            if (stamp.getKey().endsWith(" silenced")) continue;
            long at = stamp.getValue();
            // A stamp "from the future" (the clock was set back) still counts for at most an hour from now.
            if (at > now) { if (at - now <= HOUR_MS) used++; continue; }
            if (now - at < HOUR_MS) used++;
        }
        return used;
    }

    private void rollDay(long now) {
        String today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString();
        if (today.equals(day)) return;
        if (!day.isEmpty()) { dayGrown = 0; daySilenced = 0; }
        day = today;
    }

    // ------------------------------------------------------------------ hidden, answered, tracked, ack

    synchronized boolean hide(String taskId) {
        long now = clock.getAsLong();
        boolean added = hidden.put(taskId, now) == null;
        trim(hidden, MAX_HIDDEN);
        save();
        return added;
    }

    synchronized boolean unhide(String taskId) {
        boolean removed = hidden.remove(taskId) != null;
        if (removed) save();
        return removed;
    }

    synchronized boolean hidden(String taskId) { return hidden.containsKey(taskId); }

    /** Marks [askId] answered; false when it already was (the caller answers FUSION_ASK_CLOSED). */
    synchronized boolean answer(String askId, String taskId) {
        if (answered.containsKey(askId)) return false;
        long now = clock.getAsLong();
        answered.put(askId, now);
        trim(answered, MAX_ANSWERED);
        acks.put(taskId, now);
        save();
        return true;
    }

    synchronized boolean answered(String askId) { return answered.containsKey(askId); }

    /**
     * Claims [askId] before its answer is delivered (claim first, deliver second): false when it is already answered
     * or claimed. The claim is written to the store before this returns, so a replayed button after a broker restart
     * still finds the ask closed; once delivered, the claim simply is the answer. Delivery that throws gives the claim
     * back ([release]): a source that refused the answer did nothing outside. A store that cannot be written keeps
     * the claim in memory (one-answer still holds in this process) — never a second delivery for a failed write.
     */
    synchronized boolean claim(String askId, String taskId) {
        return answer(askId, taskId);
    }

    /** Gives back a [claim] whose delivery failed before anything left the broker. */
    synchronized void release(String askId) {
        if (answered.remove(askId) != null) save();
    }

    synchronized void track(String taskId) {
        tracked.put(taskId, clock.getAsLong());
        trim(tracked, MAX_TRACKED);
        save();
    }

    synchronized boolean tracked(String taskId) { return tracked.containsKey(taskId); }

    /** The user acted on [taskId] just now (an answer, an action-bar request: FM-2 / FM-4 through a hook). */
    synchronized void ack(String taskId) { acks.put(taskId, clock.getAsLong()); }

    synchronized boolean ack(String taskId, long now) {
        Long at = acks.get(taskId);
        if (at == null) return false;
        if (now - at > ACK_WINDOW_MS || now < at) { acks.remove(taskId); return false; }
        return true;
    }

    /** Whether some ack is still inside its window (the poller keeps running until it expires). */
    synchronized boolean anyAck(long now) {
        acks.values().removeIf(at -> now - at > ACK_WINDOW_MS || now < at);
        return !acks.isEmpty();
    }

    // ------------------------------------------------------------------ the Agent's view and reset

    synchronized JSONObject describe() throws Exception {
        long now = clock.getAsLong();
        rollDay(now);
        JSONArray grown = new JSONArray();
        for (Map.Entry<String, Long> stamp : stamps.entrySet()) {
            int space = stamp.getKey().lastIndexOf(' ');
            grown.put(new JSONObject().put("taskId", stamp.getKey().substring(0, space))
                    .put("kind", stamp.getKey().substring(space + 1)).put("at", stamp.getValue()));
        }
        return new JSONObject().put("budget", budget()).put("day", day).put("stamps", grown)
                .put("hidden", new JSONArray(hidden.keySet())).put("tracked", new JSONArray(tracked.keySet()))
                .put("answered", answered.size());
    }

    /** {@code fusion/ledger/reset}: [what] budget (stamps and day counts), hidden, or all. */
    synchronized void reset(String what) {
        switch (what) {
            case "budget": stamps.clear(); dayGrown = 0; daySilenced = 0; break;
            case "hidden": hidden.clear(); break;
            case "all":
                stamps.clear(); hidden.clear(); answered.clear(); tracked.clear(); acks.clear();
                dayGrown = 0; daySilenced = 0; hourLimit = DEFAULT_HOUR_LIMIT;
                break;
            default: throw new IllegalArgumentException(FusionActions.INVALID);
        }
        save();
    }

    // ------------------------------------------------------------------ persistence

    private void save() {
        try {
            long now = clock.getAsLong();
            prune(now);
            JSONObject out = new JSONObject().put("version", VERSION).put("hourLimit", hourLimit).put("day", day)
                    .put("dayGrown", dayGrown).put("daySilenced", daySilenced)
                    .put("stamps", map(stamps)).put("hidden", map(hidden)).put("answered", map(answered)).put("tracked", map(tracked));
            store.save(out);
        } catch (Exception failed) {
            System.err.println("HaiPro Fusion ledger not saved: " + failed);
        }
    }

    private void restore(JSONObject saved) {
        hourLimit = Math.max(0, saved.optInt("hourLimit", DEFAULT_HOUR_LIMIT));
        day = saved.optString("day", "");
        dayGrown = Math.max(0, saved.optInt("dayGrown"));
        daySilenced = Math.max(0, saved.optInt("daySilenced"));
        read(saved.optJSONObject("stamps"), stamps);
        read(saved.optJSONObject("hidden"), hidden);
        read(saved.optJSONObject("answered"), answered);
        read(saved.optJSONObject("tracked"), tracked);
    }

    /** Drops entries older than a week (stamps older than an hour no longer matter but stay for the dedupe). */
    private void prune(long now) {
        for (LinkedHashMap<String, Long> m : List.of(stamps, hidden, answered, tracked)) {
            for (Iterator<Map.Entry<String, Long>> it = m.entrySet().iterator(); it.hasNext(); ) {
                long at = it.next().getValue();
                if (now - at > KEEP_MS) it.remove();
            }
        }
    }

    private static JSONObject map(LinkedHashMap<String, Long> m) throws Exception {
        JSONObject out = new JSONObject();
        for (Map.Entry<String, Long> e : m.entrySet()) out.put(e.getKey(), e.getValue());
        return out;
    }

    private static void read(JSONObject in, LinkedHashMap<String, Long> into) {
        if (in == null) return;
        List<Map.Entry<String, Long>> entries = new ArrayList<>();
        for (Iterator<String> keys = in.keys(); keys.hasNext(); ) {
            String key = keys.next();
            long at = in.optLong(key, -1);
            if (at >= 0 && !key.isEmpty() && key.length() <= 200) entries.add(Map.entry(key, at));
        }
        entries.sort(Map.Entry.comparingByValue());
        for (Map.Entry<String, Long> e : entries) into.put(e.getKey(), e.getValue());
    }

    private static void trim(LinkedHashMap<String, Long> m, int max) {
        Iterator<String> oldest = m.keySet().iterator();
        while (m.size() > max && oldest.hasNext()) { oldest.next(); oldest.remove(); }
    }
}
