// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Keeps the ledger true to the device (spec §4.5 对账): compares HEAD's state with what each lane reports it runs
 * and, when they differ, <em>records</em> the difference as a new commit. It never pushes HEAD back onto the device.
 *
 * <p>That one-way rule is the whole defence against the classic reconciler failure, overwriting the owner's own
 * change as "drift" again and again: a table the owner pushed with {@code policy/put}, an APK cut with
 * {@code shell/cut}, a bundle edited over adb are adopted once and become the new HEAD; nothing fights them. Undoing
 * them is an explicit {@code evolve/undo}.
 *
 * <p>The record's {@code actor} says what most likely happened: {@code auto-revert} when every drifted unit went back
 * to a value the ledger already knew for it (a built-in / golden state, or a value from the recent history), which
 * is what the lanes' watchdogs do; {@code external} otherwise (someone changed the lane outside the ledger). Either
 * way {@code kind} is {@code auto}. A lane that is unavailable, or whose {@code current()} fails, is left out: no
 * reading is not a drift.
 *
 * <p>Built in is null on both sides: lanes report a unit on its built-in content as null, and a HEAD value the lane
 * calls {@link EvolveLane#builtin} (an older ledger's copy of a built-in table) is compared as null too, so neither
 * the first boot nor {@code evolve/clean} records a phantom commit.
 */
final class EvolveReconciler {
    /** How far back a unit's earlier values count as "known" for the auto-revert label. */
    static final int KNOWN_DEPTH = 32;

    final EvolveLedger ledger;
    final Map<String, EvolveLane> lanes;

    EvolveReconciler(EvolveLedger ledger, Map<String, EvolveLane> lanes) { this.ledger = ledger; this.lanes = lanes; }

    /** HEAD vs device, lane by lane. Read-only. {@code actual} is HEAD's state with every readable lane replaced. */
    JSONObject compare(JSONObject headState) throws Exception {
        JSONObject actual = EvolveLedger.normalize(headState);
        JSONObject report = new JSONObject();
        boolean inSync = true;
        for (String id : EvolveLane.ORDER) {
            EvolveLane lane = lanes.get(id);
            JSONObject row = new JSONObject();
            report.put(id, row);
            if (lane == null) { row.put("available", false); continue; }
            JSONObject current;
            try { current = lane.current(); }
            catch (Exception unreadable) {
                boolean gone = EvolveLane.isUnavailable(unreadable);
                row.put("available", !gone);
                if (!gone) {
                    inSync = false;
                    row.put("error", EvolveLane.codeOf(unreadable, "EVOLVE_LANE_CURRENT"));
                }
                continue;
            }
            row.put("available", true);
            JSONObject head = EvolveLane.builtinAsNull(lane, headState.optJSONObject(id));
            List<String> drift = EvolveLane.differing(id, head, current);
            row.put("drift", new JSONArray(drift));
            if (!drift.isEmpty()) inSync = false;
            JSONObject adopted = EvolveLane.withUnits(id, head, EvolveLane.units(id, current));
            if (EvolveLane.OVERLAY.equals(id) && current.has("baseBuildId")) adopted.put("baseBuildId", current.get("baseBuildId"));
            actual.put(id, adopted);
        }
        return new JSONObject().put("inSync", inSync).put("lanes", report).put("actual", actual);
    }

    /**
     * Records the device's actual state as a new {@code auto} commit when it differs from HEAD. Caller holds the
     * ledger lock. Returns the new commit, or null when HEAD already matches (or the ledger is read-only).
     */
    JSONObject reconcile(String trigger) throws Exception {
        if (ledger.readOnly() || ledger.pending()) return null;
        JSONObject head = ledger.headCommit();
        JSONObject headState = head.getJSONObject("state");
        JSONObject report = compare(headState);
        if (report.getBoolean("inSync")) return null;
        JSONObject actual = report.getJSONObject("actual");
        if (EvolveLedger.sameState(actual, headState)) return null;
        JSONArray drifted = EvolveLedger.changes(headState, actual);
        boolean known = true;
        for (int i = 0; i < drifted.length(); i++) {
            JSONObject change = drifted.getJSONObject(i);
            Object after = change.opt("after");
            if (after == null || after == JSONObject.NULL) continue; // back to built in / golden
            if (!knownValues(change.getString("lane"), change.getString("unit")).contains((String) after)) { known = false; break; }
        }
        String actor = known ? "auto-revert" : "external";
        StringBuilder message = new StringBuilder(known ? "lanes rolled back on their own: " : "changed outside the ledger: ");
        for (int i = 0; i < drifted.length() && i < 8; i++) {
            JSONObject change = drifted.getJSONObject(i);
            if (i > 0) message.append(", ");
            message.append(change.getString("lane")).append('/').append(change.getString("unit"));
        }
        if (drifted.length() > 8) message.append(", …");
        JSONObject commit = ledger.append(new JSONObject().put("kind", "auto").put("actor", actor)
                .put("message", message.toString()).put("trigger", trigger).put("state", actual).put("outcome", "committed"));
        ledger.journal(new JSONObject().put("op", "reconcile").put("trigger", trigger).put("commit", commit.getString("id"))
                .put("actor", actor).put("drift", drifted.length()));
        return commit;
    }

    /** Values a unit held in the last {@link #KNOWN_DEPTH} commits before HEAD (and their changes' before/after). */
    private Set<String> knownValues(String lane, String unit) throws Exception {
        Set<String> out = new HashSet<>();
        List<JSONObject> log = ledger.log(KNOWN_DEPTH + 1);
        for (int i = 0; i < log.size(); i++) {
            JSONObject commit = log.get(i);
            JSONObject state = commit.optJSONObject("state");
            if (state == null) continue;
            if (i > 0) {
                String value = EvolveLane.value(EvolveLane.units(lane, state.optJSONObject(lane)), unit);
                if (value != null) out.add(value);
            }
            JSONArray changes = commit.optJSONArray("changes");
            if (changes == null) continue;
            for (int c = 0; c < changes.length(); c++) {
                JSONObject change = changes.optJSONObject(c);
                if (change == null || !lane.equals(change.optString("lane")) || !unit.equals(change.optString("unit"))) continue;
                Object before = change.opt("before");
                if (before instanceof String s) out.add(s);
            }
        }
        return out;
    }
}
