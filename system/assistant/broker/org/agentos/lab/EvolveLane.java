// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * One hot lane as the evolve ledger sees it (spec §5.9): read what the device actually runs, and drive it to a
 * desired state. Four lanes, materialized in {@link #ORDER} (cheapest first, so the slow shell cut goes last and a
 * failure there unwinds the fewest seconds of work):
 *
 * <ul>
 *   <li>{@code rules}: files in {@code <haipro>/bundles/} ({@link RulesLane}, direct file I/O + {@code bundles/reload}).</li>
 *   <li>{@code policy}: Live Policy Bus tables ({@link PolicyLane}, over the {@code policy/*} family of PR A3).</li>
 *   <li>{@code overlay}: TakuAgent JS modules ({@link OverlayLane}, over the {@code hotpatch/*} family of PR B3).</li>
 *   <li>{@code shell}: SystemUI / Launcher3 APKs ({@link ShellLane}, over the on-device guard of PR A4).</li>
 * </ul>
 *
 * <p>Binding is dynamic: the policy and overlay lanes reach their families through {@link LiveOsFamilies#dispatch},
 * which loads them by name, and the shell lane runs the guard binary. When a family is not in the jar (or the guard
 * is not installed) the lane throws {@link Unavailable} ({@code EVOLVE_LANE_UNAVAILABLE:<lane>}); the ledger keeps
 * serving the other lanes. No compile-time dependency on A3, A4 or B3 code.
 *
 * <p>Lane state, in ledger form (unit → blob id; null = built-in / golden / absent):
 * {@code policy: {tableId: blob}}, {@code rules: {file.json: blob}}, {@code shell: {unit: apkSha256|null}},
 * {@code overlay: {baseBuildId, modules: {pathKey: blob}}}. A shell APK's blob id is its SHA-256, the same value the
 * guard reports, so the two compare directly. A value that is not a blob id (e.g. {@code host:<digest>}, a policy
 * host running a table the ledger never saw) is recorded for the truth but cannot be restored; applying it leaves
 * that unit as it is.
 *
 * <p>{@link #apply} is idempotent: each lane diffs the desired state against {@link #current} and touches only the
 * units that differ. That is what makes compensation (apply the previous state again) safe.
 */
interface EvolveLane {
    String UNAVAILABLE = "EVOLVE_LANE_UNAVAILABLE";
    String POLICY = "policy", OVERLAY = "overlay", SHELL = "shell", RULES = "rules";
    List<String> ORDER = List.of(RULES, POLICY, OVERLAY, SHELL);
    Pattern POLICY_ID = Pattern.compile("[a-z0-9]+([._-][a-z0-9]+){0,15}");
    Pattern MODULE_KEY = Pattern.compile("[A-Za-z0-9_@+.-]+(/[A-Za-z0-9_@+.-]+){0,31}");
    Pattern SHELL_UNIT = Pattern.compile("[a-z][a-z0-9_]{0,31}");
    Pattern RULE_FILE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}\\.json");

    String id();

    /** What the device actually runs, in ledger form. */
    JSONObject current() throws Exception;

    /** Drives the device to {@code desiredState} (ledger form) and waits up to {@code waitMs} for the lane's verdict. */
    Outcome apply(JSONObject desiredState, long waitMs) throws Exception;

    /** Resolve only the original in-flight write. Never dispatch a second copy as a poll. */
    default Outcome settle(JSONObject desired, JSONObject receipt) throws Exception {
        return Outcome.failed("EVOLVE_UNCONFIRMED:" + id(), receipt);
    }

    /**
     * True when {@code value} is this lane's built-in content for {@code unit}, i.e. the same as null. Ledgers written
     * before the policy lane reported built-in tables as null hold such values; comparing through this keeps them from
     * reading as drift. Only meaningful after {@link #current} has run once.
     */
    default boolean builtin(String unit, String value) { return false; }

    /** A copy of {@code laneState} with every unit {@code lane} calls {@link #builtin} set to null (absent). */
    static JSONObject builtinAsNull(EvolveLane lane, JSONObject laneState) throws Exception {
        if (lane == null || laneState == null) return laneState;
        String id = lane.id();
        JSONObject units = new JSONObject(units(id, laneState).toString());
        boolean changed = false;
        for (Iterator<String> it = units(id, laneState).keys(); it.hasNext(); ) {
            String unit = it.next();
            if (lane.builtin(unit, value(units, unit))) { units.remove(unit); changed = true; }
        }
        return changed ? withUnits(id, laneState, units) : laneState;
    }

    /** A lane's verdict on one {@link #apply}. */
    final class Outcome {
        /** PENDING reserves the mutation until matching receipts arrive. APPLIED requires a positive verdict. */
        enum Status { APPLIED, REVERTED, FAILED, PENDING }
        final Status status;
        final String code;
        final JSONObject detail;
        private Outcome(Status status, String code, JSONObject detail) {
            this.status = status; this.code = code; this.detail = detail == null ? new JSONObject() : detail;
        }
        static Outcome applied(JSONObject detail) { return new Outcome(Status.APPLIED, null, detail); }
        static Outcome reverted(String code, JSONObject detail) { return new Outcome(Status.REVERTED, code, detail); }
        static Outcome failed(String code, JSONObject detail) { return new Outcome(Status.FAILED, code, detail); }
        static Outcome pending(String code, JSONObject detail) { return new Outcome(Status.PENDING, code, detail); }
        boolean ok() { return status == Status.APPLIED; }
        JSONObject json() throws Exception {
            JSONObject out = new JSONObject(detail.toString()).put("status", status.name().toLowerCase(java.util.Locale.ROOT));
            if (code != null) out.put("code", code);
            return out;
        }
    }

    /** The lane's family or tool is not on this device. */
    final class Unavailable extends Exception {
        private static final long serialVersionUID = 1L;
        final String lane;
        Unavailable(String lane, String why) { super(UNAVAILABLE + ":" + lane + (why == null ? "" : " (" + why + ")")); this.lane = lane; }
    }

    /** How a lane reaches the rest of the broker: a {@code haipro} action by name. */
    interface Broker {
        JSONObject call(String action, JSONObject spec) throws Exception;
    }

    // ------------------------------------------------------------------ state helpers

    static JSONObject emptyState(String lane) throws Exception {
        if (OVERLAY.equals(lane)) return new JSONObject().put("baseBuildId", JSONObject.NULL).put("modules", new JSONObject());
        return new JSONObject();
    }

    /** The unit → value map of a lane state (overlay: its {@code modules}). Never null. */
    static JSONObject units(String lane, JSONObject laneState) {
        if (laneState == null) return new JSONObject();
        if (OVERLAY.equals(lane)) {
            JSONObject modules = laneState.optJSONObject("modules");
            return modules == null ? new JSONObject() : modules;
        }
        return laneState;
    }

    /** A copy of {@code laneState} with its units replaced. */
    static JSONObject withUnits(String lane, JSONObject laneState, JSONObject units) throws Exception {
        if (OVERLAY.equals(lane)) {
            JSONObject out = laneState == null ? emptyState(OVERLAY) : new JSONObject(laneState.toString());
            return out.put("modules", units);
        }
        return new JSONObject(units.toString());
    }

    /** A unit's value: a blob id, another marker string, or null. */
    static String value(JSONObject units, String unit) {
        Object v = units.opt(unit);
        return v instanceof String s ? s : null;
    }

    static Set<String> unitNames(JSONObject a, JSONObject b) {
        Set<String> names = new TreeSet<>();
        for (Iterator<String> it = a.keys(); it.hasNext(); ) names.add(it.next());
        for (Iterator<String> it = b.keys(); it.hasNext(); ) names.add(it.next());
        return names;
    }

    /** Units whose values differ ({@code null} and absent are the same: built-in). */
    static List<String> differing(String lane, JSONObject from, JSONObject to) {
        JSONObject a = units(lane, from), b = units(lane, to);
        List<String> out = new ArrayList<>();
        for (String unit : unitNames(a, b)) if (!java.util.Objects.equals(value(a, unit), value(b, unit))) out.add(unit);
        return out;
    }

    static boolean validUnit(String lane, String unit) {
        if (unit == null || unit.length() > 256 || unit.contains("..")) return false;
        switch (lane) {
            case POLICY: return unit.length() <= 96 && POLICY_ID.matcher(unit).matches();
            case OVERLAY: return MODULE_KEY.matcher(unit).matches();
            case SHELL: return SHELL_UNIT.matcher(unit).matches();
            case RULES: return RULE_FILE.matcher(unit).matches();
            default: return false;
        }
    }

    static boolean isUnavailable(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof Unavailable) return true;
            String message = t.getMessage();
            if (message != null && (message.equals(LiveOsFamilies.UNAVAILABLE) || message.startsWith(UNAVAILABLE))) return true;
        }
        return false;
    }

    /** A stable error code from an exception message ({@code CODE} or {@code CODE:detail}), else {@code fallback}. */
    static String codeOf(Throwable error, String fallback) {
        String message = error == null ? null : error.getMessage();
        if (message == null) return fallback;
        int colon = message.indexOf(':');
        String head = colon < 0 ? message : message.substring(0, colon);
        return head.matches("[A-Z][A-Z0-9_]{2,63}") ? message.length() > 200 ? message.substring(0, 200) : message : fallback;
    }

    // ------------------------------------------------------------------ the live broker

    /**
     * The broker as it runs on the phone: Live-OS family actions through {@link LiveOsFamilies#dispatch} (its
     * {@code LIVE_FAMILY_UNAVAILABLE} becomes {@link Unavailable}); core {@code haipro} actions such as
     * {@code bundles/reload} through {@code HaiproControl.shared().control}, looked up by reflection so this class
     * (and its host test) does not pull the whole broker in at compile time.
     */
    static Broker live(String laneOfFamily) {
        return (action, spec) -> {
            JSONObject request = spec == null ? new JSONObject() : spec;
            if (LiveOsFamilies.owns(action)) {
                try { return LiveOsFamilies.dispatch(action, request, "evolve"); }
                catch (IllegalStateException unavailable) {
                    if (LiveOsFamilies.UNAVAILABLE.equals(unavailable.getMessage())) throw new Unavailable(laneOfFamily, action);
                    throw unavailable;
                }
            }
            try {
                Class<?> type = Class.forName("org.agentos.lab.HaiproControl");
                Method shared = type.getDeclaredMethod("shared");
                shared.setAccessible(true);
                Object control = shared.invoke(null);
                Method call = type.getDeclaredMethod("control", JSONObject.class);
                call.setAccessible(true);
                return (JSONObject) call.invoke(control, new JSONObject(request.toString()).put("action", action));
            } catch (ClassNotFoundException | NoSuchMethodException missing) {
                throw new Unavailable(laneOfFamily, action);
            } catch (InvocationTargetException failed) {
                Throwable cause = failed.getCause();
                if (cause instanceof Exception e) throw e;
                throw failed;
            }
        };
    }

    // ------------------------------------------------------------------ policy (A3)

    /**
     * Policy tables over {@code policy/list|get|put|reset}. Blob = the table's canonical JSON without its {@code bus} stamp.
     *
     * <p>A port running its built-in table is null in ledger form, the same as the genesis and clean states: the bus
     * lists every port and {@code policy/get} answers a port with no table on the bus with the built-in one
     * ({@code source: "builtin"}); a bus table whose digest is the port's built-in digest ({@code policy/status}'s
     * {@code builtinDigest}) is the built-in content too. Reporting those as blobs made the first boot record an
     * {@code external} commit and every {@code evolve/clean} an {@code auto-revert} one (Pixel 9 round, 2026-12-10).
     */
    final class PolicyLane implements EvolveLane {
        /** Host receipt states that mean "the host is not running the true-source table". */
        static final Set<String> HOST_FELL_BACK = Set.of("reverted", "rolled_back", "quarantined", "fallback", "builtin", "rejected");
        final EvolveObjects objects;
        final Broker broker;
        /** Bus digest → blob, learned from {@code put} answers, to name what a host fell back to. */
        final Map<String, String> digests = new LinkedHashMap<>();
        /** Port id → digest / blob of its built-in table (compiled into the broker: never changes while it runs). */
        final Map<String, String> builtinDigests = new java.util.concurrent.ConcurrentHashMap<>();
        final Map<String, String> builtinBlobs = new java.util.concurrent.ConcurrentHashMap<>();
        private volatile boolean builtinStatusRead;

        PolicyLane(EvolveObjects objects, Broker broker) { this.objects = objects; this.broker = broker; }

        public String id() { return POLICY; }

        public JSONObject current() throws Exception { return read(false); }

        private JSONObject read(boolean truthOnly) throws Exception {
            JSONObject listed = broker.call("policy/list", new JSONObject());
            JSONArray tables = listed.optJSONArray("tables");
            JSONObject out = new JSONObject();
            if (tables == null) throw new IllegalStateException("EVOLVE_POLICY_UNCONFIRMED");
            for (int i = 0; i < tables.length(); i++) {
                JSONObject row = tables.optJSONObject(i);
                if (row == null || !row.has("id")) continue;
                String id = row.getString("id");
                if (!validUnit(POLICY, id)) continue;
                long seq = row.optLong("seq", -1);
                JSONObject query = new JSONObject().put("id", id);
                if (!truthOnly) {
                    JSONObject hosts = row.optJSONObject("hosts");
                    if (hosts == null || hosts.length() != 1) throw new IllegalStateException("EVOLVE_POLICY_UNCONFIRMED:" + id);
                    JSONObject host = hosts.getJSONObject(hosts.keys().next());
                    String state = host.optString("state");
                    if ("none".equals(state) && seq == 0) { out.put(id, JSONObject.NULL); continue; }
                    if (!active(host, seq) || !host.optBoolean("inSync")) {
                        // Bus truth can name a pending or quarantined table. Do not adopt it on a delivery timeout.
                        JSONObject status = status(id);
                        JSONObject h = status.getJSONObject("hosts").getJSONObject(status.getString("host"));
                        String digest = h.optString("digest", "");
                        if (digest.isEmpty() || !active(h, h.optLong("seq", -1)))
                            throw new IllegalStateException("EVOLVE_POLICY_UNCONFIRMED:" + id);
                        if (digest.equals(status.optString("builtinDigest"))) { out.put(id, JSONObject.NULL); continue; }
                        String cached;
                        synchronized (digests) { cached = digests.get(digest); }
                        if (cached != null) { out.put(id, cached); continue; }
                        JSONObject prior = broker.call("policy/get", query.put("seq", h.getLong("seq")));
                        if (!digest.equals(prior.optString("digest"))) throw new IllegalStateException("EVOLVE_POLICY_DRIFT:" + id);
                        out.put(id, objects.putJson(strip(prior.getJSONObject("table"))));
                        continue;
                    }
                }
                JSONObject got = broker.call("policy/get", query);
                JSONObject table = got.optJSONObject("table");
                if (table == null || seq < 0 || got.optLong("seq", -1) != seq || !row.getString("digest").equals(got.optString("digest")))
                    throw new IllegalStateException("EVOLVE_POLICY_DRIFT:" + id);
                String blob = objects.putJson(strip(table));
                String digest = got.optString("digest", row.optString("digest", ""));
                if ("builtin".equals(got.optString("source")) || isBuiltinDigest(id, digest)) {
                    builtinBlobs.put(id, blob);
                    if (!digest.isEmpty()) builtinDigests.putIfAbsent(id, digest);
                    out.put(id, JSONObject.NULL);
                    continue;
                }
                if (row.optString("digest", "").length() > 0) remember(row.getString("digest"), blob);
                out.put(id, blob);
            }
            return out;
        }

        @Override public boolean builtin(String unit, String value) {
            return value != null && value.equals(builtinBlobs.get(unit));
        }

        /** True when [digest] is port [id]'s built-in table; reads {@code policy/status} once for the built-in digests. */
        private boolean isBuiltinDigest(String id, String digest) {
            if (digest == null || digest.isEmpty()) return false;
            if (!builtinDigests.containsKey(id) && !builtinStatusRead) {
                builtinStatusRead = true;
                try {
                    JSONArray rows = broker.call("policy/status", new JSONObject()).optJSONArray("tables");
                    for (int i = 0; rows != null && i < rows.length(); i++) {
                        JSONObject r = rows.optJSONObject(i);
                        if (r != null && r.optString("builtinDigest", "").length() > 0) builtinDigests.put(r.optString("id"), r.getString("builtinDigest"));
                    }
                } catch (Exception unknown) { /* no built-in digests: such a table stays a blob, as before */ }
            }
            return digest.equals(builtinDigests.get(id));
        }

        private static boolean active(JSONObject host, long seq) {
            return seq >= 0 && seq == host.optLong("seq", -1) && !host.optBoolean("pending")
                    && Set.of("applied", "committed", "trial", "builtin", "reset").contains(host.optString("state"));
        }

        private JSONObject status(String id) throws Exception {
            JSONArray rows = broker.call("policy/status", new JSONObject().put("id", id)).getJSONArray("tables");
            for (int i = 0; i < rows.length(); i++) if (id.equals(rows.getJSONObject(i).optString("id"))) return rows.getJSONObject(i);
            throw new IllegalStateException("EVOLVE_POLICY_UNCONFIRMED:" + id);
        }

        private void remember(String digest, String blob) {
            synchronized (digests) {
                digests.put(digest, blob);
                if (digests.size() > 256) digests.remove(digests.keySet().iterator().next());
            }
        }

        static JSONObject strip(JSONObject table) throws Exception {
            JSONObject copy = new JSONObject(table.toString());
            copy.remove("bus");
            return copy;
        }

        public Outcome apply(JSONObject desired, long waitMs) throws Exception {
            // Compensation must reset a *written* bus table even if its host never activated it.
            JSONObject have = read(true);
            JSONArray put = new JSONArray(), reset = new JSONArray(), receipts = new JSONArray();
            JSONObject detail = new JSONObject().put("put", put).put("reset", reset).put("receipts", receipts);
            long started = System.nanoTime();
            for (String id : unitNames(have, desired)) {
                String want = value(desired, id);
                if (builtin(id, want)) want = null;
                if (java.util.Objects.equals(want, value(have, id))) continue;
                try {
                    JSONObject answer;
                    JSONObject expected = new JSONObject().put("id", id);
                    if (want == null) {
                        expected.put("resetAt", System.currentTimeMillis());
                        answer = broker.call("policy/reset", new JSONObject().put("id", id));
                        reset.put(id);
                    } else {
                        if (!EvolveObjects.isId(want)) return Outcome.failed("EVOLVE_POLICY_UNRESTORABLE:" + id, detail);
                        answer = broker.call("policy/put", new JSONObject().put("table", objects.getJson(want)).put("note", "evolve"));
                        String digest = answer.optString("digest", "");
                        long seq = answer.optLong("seq", 0);
                        if (digest.isEmpty() || seq <= 0 || !id.equals(answer.optString("id")))
                            return Outcome.failed("EVOLVE_POLICY_UNCORRELATED:" + id, detail);
                        remember(digest, want);
                        put.put(id);
                        expected.put("seq", seq).put("digest", digest);
                    }
                    JSONObject hosts = answer.optJSONObject("hosts");
                    if (!id.equals(answer.optString("id")) || hosts == null || hosts.length() != 1)
                        return Outcome.failed("EVOLVE_POLICY_UNCORRELATED:" + id, detail);
                    String name = hosts.keys().next();
                    JSONObject host = hosts.getJSONObject(name);
                    String state = host.optString("state", "");
                    if (HOST_FELL_BACK.contains(state) && !"builtin".equals(state))
                        return Outcome.reverted("EVOLVE_POLICY_REVERTED:" + id, detail.put("host", name));
                    if ("failed".equals(state) || state.isEmpty()) return Outcome.failed("EVOLVE_POLICY_FAILED:" + id, detail);
                    receipts.put(expected.put("host", name).put("state", state));
                } catch (Unavailable gone) {
                    throw gone;
                } catch (Exception refused) {
                    return Outcome.failed(codeOf(refused, "EVOLVE_POLICY_FAILED"), detail.put("unit", id));
                }
            }
            detail.put("micros", (System.nanoTime() - started) / 1000);
            return settle(desired, detail);
        }

        /** Verify actual live host slots. Delivery and the bus's own truth are never an activation ACK. */
        public Outcome settle(JSONObject desired, JSONObject detail) throws Exception {
            JSONArray expected = detail.getJSONArray("receipts");
            String pending = null;
            for (int i = 0; i < expected.length(); i++) {
                JSONObject receipt = expected.getJSONObject(i);
                String id = receipt.getString("id"), name = receipt.getString("host");
                JSONObject row, host;
                try {
                    row = status(id);
                    host = row.getJSONObject("hosts").getJSONObject(name);
                } catch (Exception notYet) { pending = id; continue; }
                JSONObject truth = row.optJSONObject("truth");
                boolean reset = receipt.has("resetAt");
                long seq = reset ? 0 : receipt.getLong("seq");
                String digest = reset ? row.optString("builtinDigest", "") : receipt.getString("digest");
                if (reset ? truth != null : (truth == null || truth.optLong("seq", -1) != seq || !digest.equals(truth.optString("digest"))))
                    return Outcome.failed("EVOLVE_POLICY_SUPERSEDED:" + id, detail.put("uncorrelated", true));
                String state = host.optString("state");
                JSONObject offer = host.optJSONObject("lastOffer");
                if (offer != null && offer.optLong("seq", -1) == seq && HOST_FELL_BACK.contains(offer.optString("result")))
                    return Outcome.reverted("EVOLVE_POLICY_REVERTED:" + id, detail.put("host", name));
                if (HOST_FELL_BACK.contains(state) && !"builtin".equals(state))
                    return Outcome.reverted("EVOLVE_POLICY_REVERTED:" + id, detail.put("host", name));
                if (host.optLong("seq", -1) > seq && !reset) return Outcome.failed("EVOLVE_POLICY_SUPERSEDED:" + id, detail.put("uncorrelated", true));
                if (!active(host, seq) || digest.isEmpty() || !digest.equals(host.optString("digest"))) {
                    pending = id;
                    continue;
                }
                if (reset && !"reset".equals(receipt.optString("state"))
                        && (offer == null || !"reset".equals(offer.optString("result"))
                        || offer.optLong("atMs", 0) < receipt.getLong("resetAt") - 1)) {
                    pending = id;
                    continue;
                }
                receipt.put("active", state);
            }
            return pending == null ? Outcome.applied(detail) : Outcome.pending("EVOLVE_POLICY_PENDING:" + pending, detail);
        }
    }

    // ------------------------------------------------------------------ overlay (B3)

    /** TakuAgent modules over {@code hotpatch/status|apply|reset}, using one locked effective snapshot. Blob = the module source (UTF-8). */
    final class OverlayLane implements EvolveLane {
        final EvolveObjects objects;
        final Broker broker;

        OverlayLane(EvolveObjects objects, Broker broker) { this.objects = objects; this.broker = broker; }

        public String id() { return OVERLAY; }

        private JSONObject status(String build) throws Exception {
            JSONObject request = new JSONObject().put("effectiveSnapshot", true);
            if (build != null) request.put("receiptBuildId", build);
            return broker.call("hotpatch/status", request);
        }

        private static JSONObject effective(JSONObject status) {
            JSONObject e = status.optJSONObject("effective");
            if (status.optBoolean("busy") || e == null || !e.optBoolean("available") || e.optJSONObject("modules") == null)
                throw new IllegalStateException("EVOLVE_OVERLAY_UNCONFIRMED");
            return e;
        }

        private JSONObject state(JSONObject effective) throws Exception {
            JSONObject source = effective.getJSONObject("modules"), modules = new JSONObject();
            for (Iterator<String> it = source.keys(); it.hasNext();) {
                String key = it.next();
                if (!validUnit(OVERLAY, key) || !(source.opt(key) instanceof String))
                    throw new IllegalStateException("EVOLVE_OVERLAY_INVALID_SNAPSHOT");
                modules.put(key, objects.put(source.getString(key).getBytes(StandardCharsets.UTF_8)));
            }
            return new JSONObject().put("baseBuildId", effective.opt("baseBuildId")).put("modules", modules);
        }

        public JSONObject current() throws Exception { return state(effective(status(null))); }

        /** A staging verdict cannot promote a candidate: require the slot and the module snapshot to agree. */
        public Outcome settle(JSONObject desired, JSONObject receipt) throws Exception {
            String build = receipt.optString("buildId");
            if (build.isEmpty() || receipt.isNull("buildId") || receipt.optLong("rollbackIndex", -1) < 0)
                return Outcome.failed("EVOLVE_OVERLAY_UNCORRELATED", receipt);
            JSONObject status = status(build);
            JSONObject named = status.optJSONObject("receipt");
            if (named != null && build.equals(named.optString("buildId"))) {
                String observed = named.optString("outcome", "");
                receipt.put("outcome", observed);
                if ("rolled_back".equals(observed)) return Outcome.reverted("EVOLVE_OVERLAY_ROLLED_BACK", receipt);
                if ("rejected".equals(observed) || "dropped".equals(observed)) return Outcome.failed("EVOLVE_OVERLAY_REJECTED", receipt);
            }
            JSONObject e;
            try { e = effective(status); }
            catch (IllegalStateException busy) { return Outcome.pending("EVOLVE_OVERLAY_PENDING", receipt); }
            long index = receipt.getLong("rollbackIndex");
            if (build.equals(e.optString("buildId")) && e.optLong("rollbackIndex", -1) == index) {
                if (receipt.has("baseBuildId") && !receipt.getString("baseBuildId").equals(e.optString("baseBuildId")))
                    return Outcome.failed("EVOLVE_OVERLAY_DIVERGED", receipt.put("uncorrelated", true));
                if (!differing(OVERLAY, state(e), desired).isEmpty()) return Outcome.failed("EVOLVE_OVERLAY_DIVERGED", receipt.put("uncorrelated", true));
                return Outcome.applied(receipt.put("outcome", "committed"));
            }
            if (e.optLong("rollbackIndex", -1) >= index || ("committed".equals(receipt.optString("outcome"))
                    && !build.equals(status.optString("pendingBuildId"))))
                return Outcome.reverted("EVOLVE_OVERLAY_SUPERSEDED", receipt.put("uncorrelated", true));
            return Outcome.pending("EVOLVE_OVERLAY_PENDING", receipt);
        }

        public Outcome apply(JSONObject desired, long waitMs) throws Exception {
            JSONObject status = status(null);
            JSONObject e = effective(status);
            JSONObject have = state(e);
            JSONObject want = units(OVERLAY, desired), had = units(OVERLAY, have);
            if (differing(OVERLAY, have, desired).isEmpty()) return Outcome.applied(new JSONObject().put("noop", true));
            if (!status.isNull("pendingBuildId")) return Outcome.failed("EVOLVE_OVERLAY_BUSY", new JSONObject());
            JSONObject request = new JSONObject().put("waitMs", waitMs).put("expectedRollbackIndex", e.getLong("rollbackIndex"));
            if (!e.isNull("buildId")) request.put("expectedEffectiveBuildId", e.getString("buildId"));
            if (differing(OVERLAY, emptyState(OVERLAY), desired).isEmpty()) {
                return ship("hotpatch/reset", request, desired, e);
            }
            String wantBase = desired.optString("baseBuildId", ""), haveBase = have.optString("baseBuildId", "");
            if (!wantBase.isEmpty() && !"null".equals(wantBase) && !wantBase.equals(haveBase)) {
                return Outcome.failed("EVOLVE_OVERLAY_BASE_MISMATCH:" + wantBase + "!=" + haveBase, new JSONObject());
            }
            JSONArray modules = new JSONArray(), remove = new JSONArray();
            for (String key : unitNames(had, want)) {
                String w = value(want, key), h = value(had, key);
                if (java.util.Objects.equals(w, h)) continue;
                if (w == null) remove.put(key);
                else if (EvolveObjects.isId(w)) modules.put(new JSONObject().put("key", key).put("source", objects.getText(w)));
                else return Outcome.failed("EVOLVE_OVERLAY_INVALID_MODULE", new JSONObject());
            }
            request.put("modules", modules).put("note", "evolve");
            if (remove.length() > 0) request.put("remove", remove);
            return ship("hotpatch/apply", request, desired, e);
        }

        private Outcome ship(String action, JSONObject request, JSONObject desired, JSONObject previous) throws Exception {
            JSONObject answer;
            try { answer = broker.call(action, request); }
            catch (Unavailable gone) { throw gone; }
            catch (Exception refused) {
                String code = codeOf(refused, "EVOLVE_OVERLAY_FAILED");
                return Outcome.failed(code, new JSONObject().put("uncorrelated", code.startsWith("HOTPATCH_REV_CONFLICT")));
            }
            JSONObject detail = new JSONObject();
            if (!previous.isNull("baseBuildId")) detail.put("baseBuildId", previous.getString("baseBuildId"));
            for (String field : new String[] {"buildId", "rollbackIndex", "outcome", "commitMs", "deliverMs", "linkMicros", "signMicros"}) {
                if (answer.has(field)) detail.put(field, answer.get(field));
            }
            String outcome = answer.optString("outcome", "");
            if ("rolled_back".equals(outcome)) return Outcome.reverted("EVOLVE_OVERLAY_ROLLED_BACK", detail);
            if ("rejected".equals(outcome) || "dropped".equals(outcome)) return Outcome.failed("EVOLVE_OVERLAY_REJECTED", detail);
            if (!"committed".equals(outcome) && !"pending".equals(outcome)) return Outcome.failed("EVOLVE_OVERLAY_UNKNOWN", detail);
            if ("pending".equals(outcome) && !answer.isNull("buildId") && answer.optLong("rollbackIndex", -1) >= 0)
                return Outcome.pending("EVOLVE_OVERLAY_PENDING", detail);
            try { return settle(desired, detail); }
            catch (Exception unreadable) { return Outcome.pending("EVOLVE_OVERLAY_PENDING", detail); }
        }
    }

    // ------------------------------------------------------------------ shell (A4 guard)

    /** SystemUI / Launcher3 over the on-device guard. Value = the active APK's SHA-256, null = golden. */
    final class ShellLane implements EvolveLane {
        final EvolveObjects objects;
        final ShellLaneActions.Guard guard;

        ShellLane(EvolveObjects objects, ShellLaneActions.Guard guard) { this.objects = objects; this.guard = guard; }

        public String id() { return SHELL; }

        public JSONObject current() throws Exception {
            JSONObject status = statusOrUnavailable();
            JSONObject units = status.optJSONObject("units");
            JSONObject out = new JSONObject();
            if (units == null) return out;
            for (Iterator<String> it = units.keys(); it.hasNext(); ) {
                String unit = it.next();
                JSONObject state = units.optJSONObject(unit) == null ? null : units.getJSONObject(unit).optJSONObject("state");
                out.put(unit, activeSha(state));
            }
            return out;
        }

        private JSONObject statusOrUnavailable() throws Exception {
            if (!guard.installed()) throw new Unavailable(SHELL, "guard not installed");
            ShellLaneActions.Guard.Result result = guard.run(20_000, "status");
            if (!result.json.optBoolean("ok")) throw new IllegalStateException("EVOLVE_SHELL_STATUS:" + result.json.optString("code"));
            return result.json;
        }

        static Object activeSha(JSONObject state) {
            if (state == null) return JSONObject.NULL;
            String active = state.optString("active", "golden");
            if (active.isEmpty() || "golden".equals(active)) return JSONObject.NULL;
            String golden = state.optString("goldenSha", "");
            return active.equals(golden) ? JSONObject.NULL : active;
        }

        public Outcome apply(JSONObject desired, long waitMs) throws Exception {
            JSONObject status = statusOrUnavailable();
            JSONObject units = status.optJSONObject("units");
            JSONObject detail = new JSONObject();
            JSONObject have = current();
            for (String unit : unitNames(have, desired)) {
                String want = value(desired, unit);
                if (java.util.Objects.equals(want, value(have, unit))) continue;
                JSONObject state = units == null || units.optJSONObject(unit) == null ? null : units.getJSONObject(unit).optJSONObject("state");
                if (state == null) return Outcome.failed("EVOLVE_SHELL_UNIT_UNKNOWN:" + unit, detail);
                ShellLaneActions.Guard.Result result;
                if (want == null || want.equals(state.optString("goldenSha"))) {
                    result = guard.run(waitMs + 30_000, "rollback", unit, "golden");
                } else if (objects.has(want)) {
                    File apk = objects.verifiedFile(want);
                    String cert = ShellLaneActions.certificateMismatch(apk, state.optString("target", ""));
                    if (cert != null) return Outcome.failed(cert, detail.put("unit", unit));
                    ShellLaneActions.Guard.Result staged = guard.run(120_000, "stage", unit, apk.getPath(), want);
                    if (!staged.json.optBoolean("ok")) return Outcome.failed("EVOLVE_SHELL_STAGE:" + staged.json.optString("code"), detail.put("unit", unit));
                    result = guard.run(waitMs + 30_000, "cut", unit, "--pusher", "evolve");
                } else if (want.equals(state.optString("prevSha"))) {
                    result = guard.run(waitMs + 30_000, "rollback", unit, "prev");
                } else {
                    return Outcome.failed(EvolveObjects.MISSING + ":" + want, detail.put("unit", unit));
                }
                detail.put(unit, result.json.put("exit", result.exit));
                Object now = activeSha(unitState(unit));
                String nowSha = now instanceof String s ? s : null;
                if (java.util.Objects.equals(nowSha, want)) continue;
                if (result.exit == 10 || result.exit == 11 || result.exit == 12) return Outcome.reverted("EVOLVE_SHELL_ROLLED_BACK:" + unit, detail);
                return Outcome.failed("EVOLVE_SHELL_" + (result.json.optString("code", "FAILED").isEmpty() ? "FAILED" : result.json.optString("code", "FAILED")) + ":" + unit, detail);
            }
            return Outcome.applied(detail);
        }

        private JSONObject unitState(String unit) throws Exception {
            JSONObject units = statusOrUnavailable().optJSONObject("units");
            JSONObject row = units == null ? null : units.optJSONObject(unit);
            return row == null ? null : row.optJSONObject("state");
        }
    }

    // ------------------------------------------------------------------ rules (bundles/)

    /** Rule bundles: {@code <haipro>/bundles/*.json}, then {@code bundles/reload}; a refused set is put back. */
    final class RulesLane implements EvolveLane {
        final File directory;
        final EvolveObjects objects;
        final Broker broker;

        RulesLane(File directory, EvolveObjects objects, Broker broker) { this.directory = directory; this.objects = objects; this.broker = broker; }

        public String id() { return RULES; }

        public JSONObject current() throws Exception {
            JSONObject out = new JSONObject();
            File[] files = directory.listFiles((dir, name) -> name.endsWith(".json") && !name.startsWith("."));
            if (files == null) return out;
            for (File file : files) {
                if (!validUnit(RULES, file.getName()) || !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) continue;
                if (file.length() > EvolveObjects.MAX_INLINE) continue;
                out.put(file.getName(), objects.put(normalize(Files.readAllBytes(file.toPath()))));
            }
            return out;
        }

        /** A bundle's blob is its canonical JSON when it parses (so formatting is not a change), else its bytes. */
        static byte[] normalize(byte[] bytes) {
            try { return EvolveObjects.canonical(new JSONObject(new String(bytes, StandardCharsets.UTF_8))).getBytes(StandardCharsets.UTF_8); }
            catch (Exception notJson) { return bytes; }
        }

        public Outcome apply(JSONObject desired, long waitMs) throws Exception {
            JSONObject have = current();
            Map<String, byte[]> before = new LinkedHashMap<>();
            List<String> written = new ArrayList<>(), deleted = new ArrayList<>();
            if (!directory.isDirectory() && !directory.mkdirs()) return Outcome.failed("EVOLVE_RULES_DIR", new JSONObject());
            for (String name : unitNames(have, desired)) {
                String want = value(desired, name);
                if (java.util.Objects.equals(want, value(have, name))) continue;
                if (want != null && !EvolveObjects.isId(want)) continue;
                File file = new File(directory, name);
                before.put(name, file.isFile() ? Files.readAllBytes(file.toPath()) : null);
                if (want == null) { if (file.delete()) deleted.add(name); }
                else { EvolveObjects.writeAtomic(file, objects.get(want)); written.add(name); }
            }
            JSONObject detail = new JSONObject().put("written", new JSONArray(written)).put("deleted", new JSONArray(deleted));
            if (before.isEmpty()) return Outcome.applied(detail);
            JSONObject reload;
            try { reload = broker.call("bundles/reload", new JSONObject()); }
            catch (Unavailable noRegistry) { return Outcome.applied(detail.put("reload", "unavailable")); }
            JSONObject error = reload.optJSONObject("error");
            if (error == null) return Outcome.applied(detail.put("revision", reload.opt("revision")));
            for (Map.Entry<String, byte[]> entry : before.entrySet()) {
                File file = new File(directory, entry.getKey());
                if (entry.getValue() == null) file.delete();
                else EvolveObjects.writeAtomic(file, entry.getValue());
            }
            try { broker.call("bundles/reload", new JSONObject()); } catch (Exception ignored) { /* the watcher picks the restored set up */ }
            return Outcome.reverted("EVOLVE_RULES_REFUSED:" + error.optString("code") + ":" + error.optString("file"), detail);
        }
    }
}
