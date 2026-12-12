// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Drives the device from one ledger state to another, lane by lane in {@link EvolveLane#ORDER}, and says what
 * actually happened (spec §4.5 {@code evolve/commit}).
 *
 * <p>Two modes:
 * <ul>
 *   <li>{@link Mode#ATOMIC} ({@code evolve/commit}): all lanes or none. A lane that is unavailable stops the commit
 *       before anything is touched. When a lane fails or its self-healing reverts it, compensation runs LIFO: first
 *       the failing lane itself (it may have applied some of its units before the failure), then every lane that
 *       had applied, newest first, each driven back to the {@code from} state. Outcome {@code reverted} when every
 *       compensation succeeded (the device is back at {@code from}), {@code partial} when one did not (the result
 *       state then carries what that lane reports it runs, and the reconciler keeps the ledger honest).</li>
 *   <li>{@link Mode#BEST_EFFORT} ({@code evolve/undo|checkout|clean}, the rescue paths): every lane is moved
 *       independently; an unavailable or failing lane is skipped and reported, the others still move. Outcome
 *       {@code committed} when every lane arrived, {@code partial} when some did, {@code failed} when none did.</li>
 * </ul>
 *
 * <p>Lanes whose state does not change are not touched at all (not even asked for {@link EvolveLane#current}).
 */
final class EvolveMaterializer {
    enum Mode { ATOMIC, BEST_EFFORT }

    /** What a materialization did. {@code state} is the best-known device state afterwards, in ledger form. */
    static final class Result {
        String outcome;
        String code;
        JSONObject state;
        final JSONObject health = new JSONObject();
        final List<String> unavailable = new ArrayList<>();
        final List<String> changed = new ArrayList<>();
        long micros;

        JSONObject json() throws Exception {
            JSONObject out = new JSONObject().put("outcome", outcome).put("health", health).put("micros", micros)
                    .put("lanes", new JSONArray(changed));
            if (code != null) out.put("code", code);
            if (!unavailable.isEmpty()) out.put("unavailable", new JSONArray(unavailable));
            return out;
        }
    }

    final Map<String, EvolveLane> lanes;

    EvolveMaterializer(Map<String, EvolveLane> lanes) { this.lanes = lanes; }

    interface Checkpoint { void save(JSONObject health) throws Exception; }

    Result materialize(JSONObject from, JSONObject to, Mode mode, long waitMs) throws Exception {
        return materialize(from, to, mode, waitMs, null, health -> {});
    }

    /**
     * The persisted health map is the cursor. A started step with no returned receipt after a crash is never
     * re-issued. Pending steps are resolved by their own receipt only. Completed steps are not replayed.
     */
    Result materialize(JSONObject from, JSONObject to, Mode mode, long waitMs, JSONObject cursor, Checkpoint checkpoint) throws Exception {
        long started = System.nanoTime();
        Result result = new Result();
        result.state = EvolveLedger.normalize(from);
        for (String id : EvolveLane.ORDER) {
            if (!EvolveLane.differing(id, from.optJSONObject(id), to.optJSONObject(id)).isEmpty()) result.changed.add(id);
        }
        if (cursor == null) {
            for (String id : result.changed) {
                EvolveLane lane = lanes.get(id);
                try {
                    if (lane == null) throw new EvolveLane.Unavailable(id, "absent");
                    lane.current();
                } catch (Exception gone) {
                    if (EvolveLane.isUnavailable(gone)) {
                        result.health.put(id, new JSONObject().put("status", "unavailable"));
                        result.unavailable.add(id);
                    } else {
                        if (mode == Mode.ATOMIC)
                            throw new IllegalStateException("EVOLVE_LANE_FAILED:" + id + ":" + EvolveLane.codeOf(gone, "CURRENT"));
                        result.health.put(id, new JSONObject().put("status", "failed").put("code", EvolveLane.codeOf(gone, "EVOLVE_LANE_CURRENT")));
                    }
                }
            }
            if (mode == Mode.ATOMIC && !result.unavailable.isEmpty())
                throw new IllegalStateException(EvolveLane.UNAVAILABLE + ":" + String.join(",", result.unavailable));
        } else {
            for (String id : result.changed) {
                JSONObject saved = cursor.optJSONObject(id);
                if (saved == null) continue;
                result.health.put(id, saved);
                if ("unavailable".equals(saved.optString("status"))) result.unavailable.add(id);
            }
        }

        int applied = 0;
        for (String id : result.changed) {
            JSONObject step = runStep(result, id, from, to, waitMs, false, checkpoint);
            String status = step.getString("status");
            if ("pending".equals(status)) return pending(result, step, started);
            if ("applied".equals(status)) {
                applied++;
                result.state.put(id, laneState(id, to));
                continue;
            }
            if (result.code == null && step.has("code")) result.code = step.getString("code");
            if (mode == Mode.BEST_EFFORT) {
                result.state.put(id, actualOr(lanes.get(id), from.optJSONObject(id), id));
                continue;
            }
            // LIFO, including the lane that may have made a partial write.
            boolean restored = true;
            for (int i = applied; i >= 0; i--) {
                String undo = result.changed.get(i);
                JSONObject back = runStep(result, undo, to, from, waitMs, true, checkpoint);
                if ("pending".equals(back.getString("status"))) return pending(result, back, started);
                if ("applied".equals(back.getString("status"))) result.state.put(undo, laneState(undo, from));
                else {
                    restored = false;
                    result.state.put(undo, actualOr(lanes.get(undo), from.optJSONObject(undo), undo));
                }
            }
            result.outcome = restored ? "reverted" : "partial";
            result.micros = micros(started);
            return result;
        }
        result.outcome = applied == result.changed.size() ? "committed" : applied == 0 ? "failed" : "partial";
        result.micros = micros(started);
        return result;
    }

    private static Result pending(Result result, JSONObject step, long started) {
        result.outcome = "pending";
        result.code = step.optString("code", "EVOLVE_PENDING");
        result.micros = micros(started);
        return result;
    }

    private JSONObject runStep(Result result, String id, JSONObject from, JSONObject to, long waitMs, boolean undo,
                               Checkpoint checkpoint) throws Exception {
        JSONObject parent = undo ? result.health.getJSONObject(id) : result.health;
        String key = undo ? "compensation" : id;
        JSONObject saved = parent.optJSONObject(key);
        String status = saved == null ? "new" : saved.getString("status");
        EvolveLane lane = lanes.get(id);
        EvolveLane.Outcome answer;
        if ("pending".equals(status)) {
            JSONObject receipt = new JSONObject(saved.toString());
            receipt.remove("status");
            receipt.remove("code");
            try { answer = lane.settle(laneState(id, to), receipt); }
            catch (Exception unreadable) { return saved; }
            if (answer.status == EvolveLane.Outcome.Status.PENDING) return saved;
        } else if ("started".equals(status)) {
            // We lost the response between apply and the next checkpoint. Never issue that action again.
            answer = EvolveLane.Outcome.failed("EVOLVE_UNCONFIRMED:" + id, new JSONObject().put("uncorrelated", true));
        } else if (saved != null) {
            return saved;
        } else {
            parent.put(key, new JSONObject().put("status", "started"));
            checkpoint.save(result.health);
            try {
                if (undo && parent.optBoolean("uncorrelated")) {
                    answer = EvolveLane.Outcome.failed("EVOLVE_UNCONFIRMED:" + id, new JSONObject());
                } else {
                    JSONObject expected = laneState(id, from), desired = laneState(id, to);
                    // A late receipt must not overwrite unrelated work that arrived while we waited.
                    JSONObject actual = lane.current();
                    boolean conflict = false;
                    for (String unit : EvolveLane.differing(id, expected, actual)) {
                        if (!undo || EvolveLane.differing(id, desired, actual).contains(unit)) {
                            conflict = true;
                            break;
                        }
                    }
                    if (conflict) answer = EvolveLane.Outcome.failed("EVOLVE_LANE_CHANGED:" + id, new JSONObject().put("uncorrelated", true));
                    else answer = lane.apply(desired, waitMs);
                }
            } catch (Exception error) {
                answer = EvolveLane.Outcome.failed(EvolveLane.isUnavailable(error) ? EvolveLane.UNAVAILABLE + ":" + id
                        : EvolveLane.codeOf(error, "EVOLVE_LANE_ERROR:" + id), new JSONObject());
            }
        }
        JSONObject row = answer.json();
        parent.put(key, row);
        checkpoint.save(result.health);
        return row;
    }

    private static JSONObject laneState(String id, JSONObject state) throws Exception {
        JSONObject lane = state.optJSONObject(id);
        return lane == null ? EvolveLane.emptyState(id) : new JSONObject(lane.toString());
    }

    /** What the lane says it runs now, or {@code fallback} when it cannot say. */
    private static JSONObject actualOr(EvolveLane lane, JSONObject fallback, String id) throws Exception {
        try { return lane.current(); }
        catch (Exception unknown) { return fallback == null ? EvolveLane.emptyState(id) : new JSONObject(fallback.toString()); }
    }

    private static long micros(long started) { return (System.nanoTime() - started) / 1000; }
}
