/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island;

import com.haipro.live.state.CellSpec;
import com.haipro.live.state.Codec;
import com.haipro.live.state.StateCells;
import com.haipro.live.state.StateException;
import com.haipro.live.state.StateJson;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * SystemUI's restore contract (Live-OS spec §3.5) over one {@link StateCells} store,
 * {@code /data/user_de/0/com.android.systemui/files/live_state/systemui.kv}. Pure Java (host-tested with a real
 * StateLog); {@code IslandLiveState} opens the file and runs every call here on one background thread.
 *
 * <table>
 *   <tr><th>cell</th><th>value</th><th>restored</th></tr>
 *   <tr><td>{@code island/selection}</td><td>{key, explicit}</td><td>only an explicit choice, only while that
 *       activity is in the island again (its notification still exists)</td></tr>
 *   <tr><td>{@code island/expanded}</td><td>{key, seq}</td><td>the card the user opened (never an alert's), only
 *       while its activity is present</td></tr>
 *   <tr><td>{@code island/hidden/<h>}</td><td>{key, until}</td><td>{@code IslandStore.Entry.dismissed}; {@code <h>}
 *       is a hash of the notification key (keys are long and may hold any character)</td></tr>
 *   <tr><td>{@code island/alerts}</td><td>{boot, at: {key: elapsedRealtime}}</td><td>the alert cooldown, so a
 *       restart does not alert the same notification again; only entries of this boot inside the cooldown</td></tr>
 *   <tr><td>{@code island/fusion-lit}</td><td>{key, since, until}</td><td>FM-C1: the lit (done) Fusion line's deadline,
 *       so a restart neither flashes it again nor lights it for another 10 s; only while that activity is in the
 *       island again (its notification still exists) and the deadline has not passed</td></tr>
 *   <tr><td>{@code lockscreen/card-folded}</td><td>{keys}</td><td>while the keyguard still shows</td></tr>
 *   <tr><td>{@code lockscreen/ai-runs/<h>}</td><td>one run, at most {@link #MAX_AI_RUN_BYTES}</td><td>at most
 *       {@link #MAX_AI_RUNS}; adopted only by a card with the same notification and action</td></tr>
 * </table>
 *
 * The notification list, the lock state and Do Not Disturb are derived again from the system services after a
 * restart and are never stored. Every value has a lifetime (the island's 12 h ceiling at most), so a stale value
 * reads as absent and {@link #sweep} removes it.
 */
public final class IslandStateCells {
    public static final String UNIT = "systemui";
    /** Relative to SystemUI's device-protected files directory. */
    public static final String FILE = "live_state/systemui.kv";
    /** After the store opens, a saved selection or card waits this long for its activity to come back. */
    public static final long RESTORE_WINDOW_MS = 10_000L;
    public static final long LIFETIME_MS = IslandStore.MAX_LIFETIME_MS;
    public static final int MAX_AI_RUNS = 8;
    public static final int MAX_AI_RUN_BYTES = 4096;
    public static final int MAX_FOLDED = 64;

    public static final String SELECTION = "island/selection";
    public static final String EXPANDED = "island/expanded";
    public static final String HIDDEN_PREFIX = "island/hidden/";
    public static final String ALERTS = "island/alerts";
    public static final String CARD_FOLDED = "lockscreen.card_folded";
    public static final String AI_RUNS_PREFIX = "lockscreen/ai-runs/";
    public static final String FUSION_LIT = "island/fusion-lit";

    static final Codec<Map<String, Object>> JSON = Codec.<Map<String, Object>>builder(
            p -> StateJson.object(new String(p, StandardCharsets.UTF_8)),
            m -> StateJson.write(m).getBytes(StandardCharsets.UTF_8)).build();

    static final CellSpec<Map<String, Object>> SELECTION_SPEC = new CellSpec<>("island.selection", 1, 1, 1024, LIFETIME_MS, JSON);
    static final CellSpec<Map<String, Object>> EXPANDED_SPEC = new CellSpec<>("island.expanded", 1, 1, 1024, LIFETIME_MS, JSON);
    static final CellSpec<Map<String, Object>> HIDDEN_SPEC = new CellSpec<>("island.hidden", 1, 1, 2048, LIFETIME_MS, JSON);
    /** Entries older than the cooldown are useless, so the cell itself lives ten cooldowns. */
    static final CellSpec<Map<String, Object>> ALERTS_SPEC =
            new CellSpec<>("island.alerts", 1, 1, 12 * 1024, 10 * IslandStore.ALERT_COOLDOWN_MS, JSON);
    static final CellSpec<Map<String, Object>> FOLDED_SPEC = new CellSpec<>("lockscreen.card_folded", 1, 1, 8 * 1024, LIFETIME_MS, JSON);
    /** A lit line lasts {@code IslandFusionGeometry.LIT_MS}; the cell outlives it only to be read after a restart. */
    static final CellSpec<Map<String, Object>> FUSION_LIT_SPEC = new CellSpec<>("island.fusion_lit", 1, 1, 1024, 60_000L, JSON);
    static final CellSpec<Map<String, Object>> AI_RUN_SPEC = new CellSpec<>("lockscreen.ai_run", 1, 1, MAX_AI_RUN_BYTES, LIFETIME_MS, JSON);

    private final StateCells cells;

    public IslandStateCells(StateCells cells) {
        this.cells = cells;
    }

    public StateCells cells() {
        return cells;
    }

    /** Deletes expired values (see {@link StateCells#sweep}); returns how many. */
    public int sweep() {
        return cells.sweep(key -> key.equals(ALERTS) ? ALERTS_SPEC.ttlMs : key.equals(FUSION_LIT) ? FUSION_LIT_SPEC.ttlMs : LIFETIME_MS);
    }

    // ---------------------------------------------------------------------------------------------- selection

    public static final class Selection {
        public final String key;
        public final boolean explicit;

        Selection(String key, boolean explicit) {
            this.key = key;
            this.explicit = explicit;
        }
    }

    public void saveSelection(String key, boolean explicit) {
        if (key == null) {
            clearSelection();
            return;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("explicit", explicit);
        put(SELECTION, SELECTION_SPEC, m);
    }

    public void clearSelection() {
        cells.cell(SELECTION, SELECTION_SPEC).clear();
    }

    public Selection selection() {
        Map<String, Object> m = cells.cell(SELECTION, SELECTION_SPEC).get();
        String key = m == null ? null : string(m.get("key"));
        return key == null ? null : new Selection(key, Boolean.TRUE.equals(m.get("explicit")));
    }

    /**
     * Which key a restart may select again: the saved choice when it was the user's (an automatic head of the order
     * is chosen again by the order itself) and its activity is present, unless the island's head is alerting (a
     * live alert keeps the front, as it would have without the restart).
     */
    public static String restoreSelection(Selection saved, Collection<String> present, boolean headAlerting) {
        if (saved == null || !saved.explicit || headAlerting) return null;
        return present.contains(saved.key) ? saved.key : null;
    }

    // ---------------------------------------------------------------------------------------------- expanded

    public static final class Expanded {
        public final String key;
        public final long seq;

        Expanded(String key, long seq) {
            this.key = key;
            this.seq = seq;
        }
    }

    public void saveExpanded(String key, long seq) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("seq", seq);
        put(EXPANDED, EXPANDED_SPEC, m);
    }

    public void clearExpanded() {
        cells.cell(EXPANDED, EXPANDED_SPEC).clear();
    }

    public Expanded expanded() {
        Map<String, Object> m = cells.cell(EXPANDED, EXPANDED_SPEC).get();
        String key = m == null ? null : string(m.get("key"));
        return key == null ? null : new Expanded(key, m.get("seq") instanceof Long ? (Long) m.get("seq") : 0L);
    }

    // ---------------------------------------------------------------------------------------------- hidden

    /** The cell of a hidden activity: a hash, because notification keys are long and may hold any character. */
    public static String hiddenCell(String key) {
        return HIDDEN_PREFIX + hash(key);
    }

    /** {@code untilWallMs}: when the activity's lifetime ends at the latest (its 12 h ceiling). */
    public void hide(String key, long untilWallMs) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("until", untilWallMs);
        put(hiddenCell(key), HIDDEN_SPEC, m);
    }

    public void unhide(String key) {
        cells.cell(hiddenCell(key), HIDDEN_SPEC).clear();
    }

    /** Hidden keys whose {@code until} has not passed at {@code nowWallMs}. */
    public Set<String> hidden(long nowWallMs) {
        Set<String> out = new LinkedHashSet<>();
        for (String cell : cells.keys(HIDDEN_PREFIX)) {
            Map<String, Object> m = cells.cell(cell, HIDDEN_SPEC).get();
            String key = m == null ? null : string(m.get("key"));
            if (key == null || !cell.equals(hiddenCell(key))) continue;
            Object until = m.get("until");
            if (until instanceof Long && (Long) until > nowWallMs) out.add(key);
        }
        return out;
    }

    /** Forgets hidden keys that are not in {@code keep} (notifications removed while SystemUI was down). */
    public int retainHidden(Set<String> keep) {
        int removed = 0;
        for (String cell : cells.keys(HIDDEN_PREFIX)) {
            Map<String, Object> m = cells.cell(cell, HIDDEN_SPEC).get();
            String key = m == null ? null : string(m.get("key"));
            if (key == null || !keep.contains(key)) {
                cells.cell(cell, HIDDEN_SPEC).clear(); // a newer generation's value is parked, not deleted
                removed++;
            }
        }
        return removed;
    }

    // ---------------------------------------------------------------------------------------------- alerts

    /** The alert cooldown table of this boot ({@code at} is elapsedRealtime, meaningful only within one boot). */
    public void saveAlerts(long boot, Map<String, Long> at) {
        Map<String, Object> table = new LinkedHashMap<>();
        for (Map.Entry<String, Long> e : at.entrySet()) {
            if (table.size() >= IslandStore.MAX_ITEMS) break;
            table.put(e.getKey(), e.getValue());
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("boot", boot);
        m.put("at", table);
        try {
            put(ALERTS, ALERTS_SPEC, m);
        } catch (StateException e) {
            if (!StateException.VALUE_TOO_LARGE.equals(e.code)) throw e;
            cells.cell(ALERTS, ALERTS_SPEC).clear(); // long keys: losing the cooldown beats keeping a stale one
        }
    }

    /**
     * The saved cooldown entries still running at {@code nowElapsed}: same boot, and {@code 0 <= now - at < cooldown}.
     * Another boot (elapsedRealtime restarted) or a value from the future reads as nothing.
     */
    @SuppressWarnings("unchecked")
    public Map<String, Long> alerts(long boot, long nowElapsed) {
        Map<String, Object> m = cells.cell(ALERTS, ALERTS_SPEC).get();
        Map<String, Long> out = new LinkedHashMap<>();
        if (m == null || !(m.get("boot") instanceof Long) || (Long) m.get("boot") != boot || !(m.get("at") instanceof Map)) return out;
        for (Map.Entry<String, Object> e : ((Map<String, Object>) m.get("at")).entrySet()) {
            if (!(e.getValue() instanceof Long)) continue;
            long age = nowElapsed - (Long) e.getValue();
            if (age >= 0 && age < IslandStore.ALERT_COOLDOWN_MS) out.put(e.getKey(), (Long) e.getValue());
        }
        return out;
    }

    // ---------------------------------------------------------------------------------------------- fusion lit line

    /** The lit Fusion line of activity {@code key}: first drawn at {@code since}, dark at {@code until} (wall ms). */
    public static final class Lit {
        public final String key;
        public final long since;
        public final long until;

        Lit(String key, long since, long until) {
            this.key = key;
            this.since = since;
            this.until = until;
        }
    }

    /** One lit line at a time: a newer one replaces the cell. */
    public void saveLit(String key, long sinceWallMs, long untilWallMs) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("since", sinceWallMs);
        m.put("until", untilWallMs);
        put(FUSION_LIT, FUSION_LIT_SPEC, m);
    }

    public void clearLit() {
        cells.cell(FUSION_LIT, FUSION_LIT_SPEC).clear();
    }

    /** The saved lit line whose deadline is still ahead of {@code nowWallMs}; null otherwise. */
    public Lit lit(long nowWallMs) {
        Map<String, Object> m = cells.cell(FUSION_LIT, FUSION_LIT_SPEC).get();
        String key = m == null ? null : string(m.get("key"));
        if (key == null || !(m.get("since") instanceof Long) || !(m.get("until") instanceof Long)) return null;
        long since = (Long) m.get("since"), until = (Long) m.get("until");
        // A deadline over: dark. The wall clock moved back past the moment it was lit, or a window longer than the
        // cell itself lives: unreadable, so dark too rather than lit for longer than it should be.
        if (until <= nowWallMs || since > nowWallMs || until - since > FUSION_LIT_SPEC.ttlMs) return null;
        return new Lit(key, since, until);
    }

    /**
     * What a restart picks up again: the saved lit line while its activity is present (its notification was not
     * withdrawn while SystemUI was down) and still lit; else nothing, and the line, if any, starts afresh.
     */
    public static Lit restoreLit(Lit saved, Collection<String> present) {
        return saved != null && present.contains(saved.key) ? saved : null;
    }

    // ---------------------------------------------------------------------------------------------- lock screen

    public void saveFolded(Collection<String> keys) {
        if (keys.isEmpty()) {
            cells.cell(CARD_FOLDED, FOLDED_SPEC).clear();
            return;
        }
        List<Object> list = new ArrayList<>();
        for (String key : keys) {
            if (list.size() >= MAX_FOLDED) break;
            list.add(key);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("keys", list);
        try {
            put(CARD_FOLDED, FOLDED_SPEC, m);
        } catch (StateException e) {
            if (!StateException.VALUE_TOO_LARGE.equals(e.code)) throw e;
            cells.cell(CARD_FOLDED, FOLDED_SPEC).clear();
        }
    }

    public Set<String> folded() {
        Map<String, Object> m = cells.cell(CARD_FOLDED, FOLDED_SPEC).get();
        Set<String> out = new LinkedHashSet<>();
        if (m != null && m.get("keys") instanceof List) {
            for (Object o : (List<?>) m.get("keys")) if (o instanceof String) out.add((String) o);
        }
        return out;
    }

    /**
     * Replaces the saved AI runs with {@code runs} (each a JSON object with a string {@code key}). At most
     * {@link #MAX_AI_RUNS}; a run over {@link #MAX_AI_RUN_BYTES} has its {@code text} (the draft or result) cut until
     * it fits, else it is not saved. Returns how many were saved.
     */
    public int saveAiRuns(List<Map<String, Object>> runs) {
        Set<String> keep = new HashSet<>();
        int saved = 0;
        for (Map<String, Object> run : runs) {
            if (saved >= MAX_AI_RUNS) break;
            String key = string(run.get("key"));
            if (key == null) continue;
            Map<String, Object> fitted = fit(run);
            if (fitted == null) continue;
            put(AI_RUNS_PREFIX + hash(key), AI_RUN_SPEC, fitted);
            keep.add(AI_RUNS_PREFIX + hash(key));
            saved++;
        }
        for (String cell : cells.keys(AI_RUNS_PREFIX)) {
            if (!keep.contains(cell)) cells.cell(cell, AI_RUN_SPEC).clear();
        }
        return saved;
    }

    public void clearAiRuns() {
        saveAiRuns(Collections.emptyList());
    }

    public List<Map<String, Object>> aiRuns() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String cell : cells.keys(AI_RUNS_PREFIX)) {
            Map<String, Object> m = cells.cell(cell, AI_RUN_SPEC).get();
            String key = m == null ? null : string(m.get("key"));
            if (key != null && cell.equals(AI_RUNS_PREFIX + hash(key))) out.add(m);
            if (out.size() >= MAX_AI_RUNS) break;
        }
        return out;
    }

    /** {@code run} as stored: whole, or with its text cut to fit {@link #MAX_AI_RUN_BYTES}; null if it cannot fit. */
    static Map<String, Object> fit(Map<String, Object> run) {
        if (size(run) <= MAX_AI_RUN_BYTES) return run;
        if (!(run.get("text") instanceof String)) return null;
        Map<String, Object> copy = new LinkedHashMap<>(run);
        String text = (String) run.get("text");
        copy.put("text", "");
        int room = MAX_AI_RUN_BYTES - size(copy);
        if (room < 0) return null;
        // Cut by code points until the escaped JSON fits (escapes can grow a character to six bytes).
        int end = Math.min(text.length(), room);
        while (end > 0) {
            if (Character.isHighSurrogate(text.charAt(end - 1))) end--; // never split a pair
            if (end == 0) break;
            copy.put("text", text.substring(0, end));
            if (size(copy) <= MAX_AI_RUN_BYTES) return copy;
            end = end * 3 / 4;
        }
        copy.put("text", "");
        return copy;
    }

    // ---------------------------------------------------------------------------------------------- helpers

    private void put(String key, CellSpec<Map<String, Object>> spec, Map<String, Object> value) {
        cells.cell(key, spec).set(value);
    }

    private static int size(Map<String, Object> m) {
        return StateJson.write(m).getBytes(StandardCharsets.UTF_8).length;
    }

    private static String string(Object o) {
        return o instanceof String && !((String) o).isEmpty() ? (String) o : null;
    }

    static String hash(String key) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(32);
            for (int i = 0; i < 16; i++) sb.append(String.format("%02x", d[i] & 0xff));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
