// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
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

    Result materialize(JSONObject from, JSONObject to, Mode mode, long waitMs) throws Exception {
        long started = System.nanoTime();
        Result result = new Result();
        result.state = EvolveLedger.normalize(from);
        List<String> changing = new ArrayList<>();
        for (String lane : EvolveLane.ORDER) {
            if (!EvolveLane.differing(lane, from.optJSONObject(lane), to.optJSONObject(lane)).isEmpty()) changing.add(lane);
        }
        result.changed.addAll(changing);
        // Pre-flight: who is there? (A family class absent, or the guard not installed.)
        Map<String, EvolveLane> ready = new LinkedHashMap<>();
        for (String id : changing) {
            EvolveLane lane = lanes.get(id);
            if (lane == null) { result.unavailable.add(id); continue; }
            try {
                lane.current();
                ready.put(id, lane);
            } catch (Exception gone) {
                if (EvolveLane.isUnavailable(gone)) result.unavailable.add(id);
                else {
                    if (mode == Mode.ATOMIC) {
                        result.micros = micros(started);
                        throw new IllegalStateException("EVOLVE_LANE_FAILED:" + id + ":" + EvolveLane.codeOf(gone, "CURRENT"));
                    }
                    result.health.put(id, new JSONObject().put("status", "failed").put("code", EvolveLane.codeOf(gone, "EVOLVE_LANE_CURRENT")));
                }
            }
        }
        if (mode == Mode.ATOMIC && !result.unavailable.isEmpty()) {
            throw new IllegalStateException(EvolveLane.UNAVAILABLE + ":" + String.join(",", result.unavailable));
        }
        for (String id : result.unavailable) result.health.put(id, new JSONObject().put("status", "unavailable"));

        List<String> applied = new ArrayList<>();
        String failedLane = null;
        for (Map.Entry<String, EvolveLane> entry : ready.entrySet()) {
            String id = entry.getKey();
            EvolveLane.Outcome outcome = apply(entry.getValue(), to.optJSONObject(id), waitMs);
            result.health.put(id, outcome.json());
            if (outcome.ok()) {
                applied.add(id);
                result.state.put(id, laneState(id, to));
                continue;
            }
            if (result.code == null) result.code = outcome.code;
            if (mode == Mode.ATOMIC) { failedLane = id; break; }
            result.state.put(id, actualOr(entry.getValue(), from.optJSONObject(id), id));
        }

        if (mode == Mode.BEST_EFFORT) {
            int wanted = changing.size();
            if (applied.size() == wanted) result.outcome = "committed";
            else result.outcome = applied.isEmpty() ? "failed" : "partial";
            result.micros = micros(started);
            return result;
        }
        if (failedLane == null) {
            result.outcome = "committed";
            result.micros = micros(started);
            return result;
        }
        // Compensation, LIFO: the failing lane first, then every applied lane newest first.
        List<String> unwind = new ArrayList<>(applied);
        Collections.reverse(unwind);
        unwind.add(0, failedLane);
        boolean clean = true;
        for (String id : unwind) {
            EvolveLane lane = ready.get(id);
            EvolveLane.Outcome back = apply(lane, from.optJSONObject(id), waitMs);
            result.health.getJSONObject(id).put("compensation", back.json());
            if (back.ok()) {
                result.state.put(id, laneState(id, from));
            } else {
                clean = false;
                result.state.put(id, actualOr(lane, to.optJSONObject(id), id));
            }
        }
        result.outcome = clean ? "reverted" : "partial";
        result.micros = micros(started);
        return result;
    }

    private static EvolveLane.Outcome apply(EvolveLane lane, JSONObject desired, long waitMs) {
        try {
            return lane.apply(desired == null ? EvolveLane.emptyState(lane.id()) : desired, waitMs);
        } catch (Exception error) {
            try {
                return EvolveLane.Outcome.failed(EvolveLane.isUnavailable(error) ? EvolveLane.UNAVAILABLE + ":" + lane.id()
                        : EvolveLane.codeOf(error, "EVOLVE_LANE_ERROR:" + lane.id()), new JSONObject());
            } catch (Exception impossible) {
                throw new IllegalStateException(impossible);
            }
        }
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
