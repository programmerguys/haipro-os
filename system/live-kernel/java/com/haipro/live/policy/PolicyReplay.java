// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.policy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Replays a recorded event sequence through two tables and compares them step by step: the table that was active
 * when the trace was recorded, and a candidate. It answers "would this table have done the same thing on what the
 * phone actually saw?" before the candidate goes anywhere near the phone.
 *
 * <p>Input is either a trace ring ({@link PolicyTrace}, as read from {@code .trace/<id>.ring}) or a JSON trace,
 * {@code haipro.policy-trace/1}:
 * <pre>
 * { "schema": "haipro.policy-trace/1", "port": "&lt;port id&gt;", "note": "…",
 *   "start": { "state": "IDLE", "flags": { "windowFocused": true } },          (optional)
 *   "records": [ { "tNanos": 0, "event": "shellVisible", "arg": 1,            (event and arg are inputs)
 *                  "before": "IDLE", "after": "IDLE", "rule": 13, "ops": ["grantEmbeddedFocus"],
 *                  "flags": { "shellVisible": true } } ] }                     (the rest: what was recorded)
 * </pre>
 *
 * <p>The report says whether the recorded table reproduces what the trace recorded ({@code consistent}; a trace
 * from another table, or a wrapped ring that starts mid-session, can make it false) and lists every step where the
 * candidate's resulting state or its ops (names, arguments, order) differ from the recorded table's
 * ({@code diverged}; rule indexes and flag sets are table-specific, so they are reported but not compared). Replay only uses the
 * events: it cannot know what the phone would have reported next had the candidate acted differently, so steps
 * after the first divergence are what the candidate would do with the same inputs, not a prediction.
 */
public final class PolicyReplay {
    public static final String TRACE_SCHEMA = "haipro.policy-trace/1";
    /** JSON traces may be larger than tables. */
    public static final int MAX_TRACE_BYTES = 4 * 1024 * 1024;

    private PolicyReplay() {}

    /** What one table did on one step. */
    public static final class Step {
        public final String event, before, after;
        public final long arg;
        public final int rule;
        public final List<String> ops;
        public final Map<String, Boolean> flags;

        Step(String event, long arg, String before, String after, int rule, List<String> ops, Map<String, Boolean> flags) {
            this.event = event; this.arg = arg; this.before = before; this.after = after; this.rule = rule;
            this.ops = ops; this.flags = flags;
        }

        Map<String, Object> json() {
            LinkedHashMap<String, Object> m = new LinkedHashMap<>();
            m.put("before", before);
            m.put("after", after);
            m.put("rule", (long) rule);
            m.put("ops", new ArrayList<Object>(ops));
            m.put("flags", new LinkedHashMap<String, Object>(flags));
            return m;
        }
    }

    public static final class Report {
        public final String port, recordedDigest, candidateDigest;
        public final int steps;
        public final boolean consistent;
        /** Index of the first diverging step, or -1. */
        public final int firstDivergence;
        public final List<Map<String, Object>> mismatches, diverged, faults;
        public final List<Step> recorded, candidate;
        public final String seeded;

        Report(String port, String recordedDigest, String candidateDigest, int steps, List<Map<String, Object>> mismatches,
               List<Map<String, Object>> diverged, List<Map<String, Object>> faults, List<Step> recorded,
               List<Step> candidate, String seeded) {
            this.port = port; this.recordedDigest = recordedDigest; this.candidateDigest = candidateDigest;
            this.steps = steps; this.consistent = mismatches.isEmpty(); this.mismatches = mismatches;
            this.diverged = diverged; this.faults = faults; this.recorded = recorded; this.candidate = candidate;
            this.firstDivergence = diverged.isEmpty() ? -1 : ((Long) diverged.get(0).get("index")).intValue();
            this.seeded = seeded;
        }

        public String finalRecorded() { return recorded.isEmpty() ? null : recorded.get(recorded.size() - 1).after; }
        public String finalCandidate() { return candidate.isEmpty() ? null : candidate.get(candidate.size() - 1).after; }

        public Map<String, Object> toMap() {
            LinkedHashMap<String, Object> m = new LinkedHashMap<>();
            m.put("schema", "haipro.policy-replay/1");
            m.put("port", port);
            m.put("recorded", recordedDigest);
            m.put("candidate", candidateDigest);
            m.put("steps", (long) steps);
            m.put("seeded", seeded);
            m.put("consistent", consistent);
            m.put("firstDivergence", (long) firstDivergence);
            m.put("final", map("recorded", finalRecorded(), "candidate", finalCandidate()));
            m.put("mismatches", new ArrayList<Object>(mismatches));
            m.put("diverged", new ArrayList<Object>(diverged));
            m.put("faults", new ArrayList<Object>(faults));
            return m;
        }

        public String toJson() {
            return MiniJson.write(toMap(), 2);
        }
    }

    /**
     * Replay a bounded slice of typed decisions. The host never sends messages, task identifiers or free-form
     * text. Validate the allowlist again before returning a trace from a host-owned file. Table history is keyed
     * by exact digest; never substitute the latest table when an old one is missing.
     */
    public static final class Decisions {
        public static final String SCHEMA = "haipro.decision-trace/1";
        public static final String INCOMPLETE = "TRACE_INCOMPLETE";
        public static final String NOTCH = "fusion.notch.admission";
        public static final int CAPACITY = 64;
        private static final List<String> ORIGINS = List.of("admission", "retention", "immersive", "reveal");
        private static final List<String> KINDS = List.of("running", "needs", "done", "failed", "stopped");
        private Decisions() {}

        /** A pure record with only ABI inputs. Callers append it to the host's bounded buffer. */
        public static Map<String, Object> record(DecisionTable.Match hit, Map<String, Object> inputs, String origin,
                                                  String traceId, long elapsedMs, boolean deferred) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("traceId", traceId);
            r.put("elapsedMs", elapsedMs);
            r.put("origin", origin);
            r.put("tableSeq", hit.table.seq);
            r.put("digest", hit.table.digest);
            r.put("inputs", new LinkedHashMap<>(inputs));
            r.put("row", (long) hit.row);
            r.put("out", hit.out);
            r.put("deferDone", deferred);
            return r;
        }

        public static Map<String, Object> document(PortSpec port, List<?> records) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("schema", SCHEMA);
            out.put("id", port.id);
            out.put("host", port.host);
            out.put("abi", (long) port.abi);
            out.put("records", records);
            return out;
        }

        private static void require(boolean ok) throws PolicyRejected {
            if (!ok) throw new PolicyRejected(INCOMPLETE, "missing or invalid decision trace, field or table version");
        }

        public static List<Map<String, Object>> read(byte[] raw, PortSpec port) throws PolicyRejected {
            try {
                require(NOTCH.equals(port.id) && "decision".equals(port.kind));
                Map<String, Object> trace = PolicyParser.obj(MiniJson.parse(raw, 128 * 1024), "$");
                require(SCHEMA.equals(trace.get("schema")) && port.id.equals(trace.get("id"))
                        && port.host.equals(trace.get("host")) && Long.valueOf(port.abi).equals(trace.get("abi")));
                List<Object> rows = PolicyParser.list(trace.get("records"), "records");
                require(rows.size() <= CAPACITY && !rows.isEmpty());
                List<Map<String, Object>> records = new ArrayList<>();
                java.util.Set<String> seen = new java.util.HashSet<>();
                for (Object value : rows) {
                    Map<String, Object> row = PolicyParser.obj(value, "record");
                    PolicyParser.only(row, "record", "traceId", "elapsedMs", "origin", "tableSeq", "digest", "inputs", "row", "out", "deferDone");
                    String key = PolicyParser.str(row, "traceId", "record");
                    require(key.matches("[0-9a-f]{16}-[0-9]{1,19}") && seen.add(key));
                    require(PolicyParser.integer(row, "elapsedMs", "record") >= 0);
                    require(PolicyParser.integer(row, "tableSeq", "record") >= 0);
                    require(PolicyParser.str(row, "digest", "record").matches("[0-9a-f]{64}"));
                    long index = PolicyParser.integer(row, "row", "record");
                    require(index >= -1 && index < PortSpec.MAX_RULES);
                    require(ORIGINS.contains(PolicyParser.str(row, "origin", "record")));
                    require(port.outputs.contains(PolicyParser.str(row, "out", "record")));
                    Map<String, Object> inputs = PolicyParser.obj(row.get("inputs"), "inputs");
                    require(inputs.keySet().equals(port.inputs.keySet()));
                    require(KINDS.contains(PolicyParser.str(inputs, "kind", "inputs")));
                    for (Map.Entry<String, Byte> e : port.inputs.entrySet()) {
                        Object v = inputs.get(e.getKey());
                        if (e.getKey().equals("kind")) continue;
                        require(e.getValue() == PortSpec.T_BOOL ? v instanceof Boolean
                                : e.getValue() == PortSpec.T_INT && v instanceof Long);
                    }
                    require(!PolicyParser.bool(row, "deferDone", "record") || "done".equals(inputs.get("kind")));
                    records.add(row);
                }
                return records;
            } catch (PolicyRejected invalid) {
                // Do not include text or unknown keys from a damaged file in the response.
                throw new PolicyRejected(INCOMPLETE, "no valid records for " + port.id);
            }
        }

        public static Map<String, Object> replay(List<Map<String, Object>> records, Map<String, PolicyTable> history,
                                                  PolicyTable candidate, String traceId) throws PolicyRejected {
            require(candidate.decision != null && NOTCH.equals(candidate.id));
            List<Object> differences = new ArrayList<>(), mismatches = new ArrayList<>(), steps = new ArrayList<>();
            DecisionTable next = new DecisionTable(PolicySlot.fixed(candidate));
            int first = -1;
            for (Map<String, Object> record : records) {
                String key = PolicyParser.str(record, "traceId", "record");
                if (traceId != null && !key.equals(traceId)) continue;
                String digest = PolicyParser.str(record, "digest", "record");
                PolicyTable table = history.get(digest);
                require(table != null && digest.equals(table.digest) && candidate.id.equals(table.id));
                Map<String, Object> inputs = PolicyParser.obj(record.get("inputs"), "inputs");
                DecisionTable.Match before = new DecisionTable(PolicySlot.fixed(table)).decideWithTrace(inputs);
                DecisionTable.Match after = next.decideWithTrace(inputs);
                if (before.row != PolicyParser.integer(record, "row", "record") || !before.out.equals(record.get("out")))
                    mismatches.add(key);
                Map<String, Object> step = new LinkedHashMap<>();
                step.put("traceId", key);
                step.put("origin", record.get("origin"));
                step.put("digest", digest);
                step.put("tableSeq", record.get("tableSeq"));
                step.put("recorded", before.out);
                step.put("recordedRow", (long) before.row);
                step.put("candidate", after.out);
                step.put("candidateRow", (long) after.row);
                step.put("deferDone", record.get("deferDone"));
                if (!before.out.equals(after.out)) {
                    if (first < 0) first = steps.size();
                    differences.add(step);
                }
                steps.add(step);
            }
            require(!steps.isEmpty());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("schema", "haipro.decision-replay/1");
            out.put("port", candidate.id);
            out.put("candidate", candidate.digest);
            out.put("steps", (long) steps.size());
            out.put("consistent", mismatches.isEmpty());
            out.put("firstDivergence", (long) first);
            out.put("mismatches", mismatches);
            out.put("diverged", differences);
            out.put("records", steps);
            return out;
        }
    }

    private static final class Input {
        final int event;
        final long arg, tNanos;
        final Map<String, Object> expected; // recorded outcome, in names; null when not recorded
        final boolean otherTable;

        Input(int event, long arg, long tNanos, Map<String, Object> expected, boolean otherTable) {
            this.event = event; this.arg = arg; this.tNanos = tNanos; this.expected = expected; this.otherTable = otherTable;
        }
    }

    public static Report run(byte[] trace, PortSpec port, PolicyTable recorded, PolicyTable candidate) throws PolicyRejected {
        if (recorded.fsm == null || candidate.fsm == null) throw new PolicyRejected(PolicyRejected.SCHEMA_UNSUPPORTED, "replay needs fsm tables");
        if (!recorded.id.equals(port.id) || !candidate.id.equals(port.id)) throw new PolicyRejected(PolicyRejected.ID_MISMATCH, "tables are for another port");
        List<Input> inputs = new ArrayList<>();
        String[] seedState = {null};
        Map<String, Boolean> seedFlags = new LinkedHashMap<>();
        String seeded;
        try {
            seeded = PolicyTrace.isRing(trace)
                ? fromRing(trace, port, recorded, inputs, seedState)
                : fromJson(trace, port, inputs, seedState, seedFlags);
        } catch (RuntimeException | StackOverflowError e) {
            throw new PolicyRejected(PolicyRejected.JSON_INVALID, "trace: internal " + e.getClass().getSimpleName());
        }

        Recorder recPort = new Recorder(), candPort = new Recorder();
        FsmMachine rec = new FsmMachine(PolicySlot.fixed(recorded), recPort, recPort, null);
        FsmMachine cand = new FsmMachine(PolicySlot.fixed(candidate), candPort, candPort, null);
        if (seedState[0] != null) {
            rec.seed(seedState[0], seedFlags);
            cand.seed(seedState[0], seedFlags);
        }
        List<Step> recSteps = new ArrayList<>(), candSteps = new ArrayList<>();
        List<Map<String, Object>> mismatches = new ArrayList<>(), diverged = new ArrayList<>(), faults = new ArrayList<>();
        for (int i = 0; i < inputs.size(); i++) {
            Input in = inputs.get(i);
            Step r = recPort.run(rec, in.event, in.arg, recorded);
            Step c = candPort.run(cand, in.event, in.arg, candidate);
            recSteps.add(r);
            candSteps.add(c);
            if (in.expected != null && !in.otherTable) {
                List<String> why = new ArrayList<>();
                Object after = in.expected.get("after");
                if (after != null && !after.equals(r.after)) why.add("after");
                Object rule = in.expected.get("rule");
                if (rule != null && ((Long) rule).intValue() != r.rule) why.add("rule");
                Object ops = in.expected.get("ops");
                if (ops != null && !ops.equals(r.ops)) why.add("ops");
                Object opsMask = in.expected.get("opsMask");
                if (opsMask != null && (Long) opsMask != mask(r.ops, port)) why.add("ops");
                Object flags = in.expected.get("flags");
                if (flags != null && !subsetEquals(flags, r.flags)) why.add("flags");
                if (!why.isEmpty()) {
                    LinkedHashMap<String, Object> m = new LinkedHashMap<>();
                    m.put("index", (long) i);
                    m.put("event", r.event);
                    m.put("arg", r.arg);
                    m.put("fields", new ArrayList<Object>(why));
                    m.put("trace", in.expected);
                    m.put("replayed", r.json());
                    mismatches.add(m);
                }
            }
            if (!r.after.equals(c.after) || !r.ops.equals(c.ops)) {
                LinkedHashMap<String, Object> m = new LinkedHashMap<>();
                m.put("index", (long) i);
                m.put("tMs", in.tNanos / 1_000_000.0);
                m.put("event", r.event);
                m.put("arg", r.arg);
                m.put("recorded", r.json());
                m.put("candidate", c.json());
                diverged.add(m);
            }
        }
        if (rec.faults() > 0) faults.add(map("table", "recorded", "count", rec.faults()));
        if (cand.faults() > 0) faults.add(map("table", "candidate", "count", cand.faults()));
        return new Report(port.id, recorded.digest, candidate.digest, inputs.size(), mismatches, diverged, faults,
            recSteps, candSteps, seeded);
    }

    private static boolean subsetEquals(Object expected, Map<String, Boolean> actual) {
        if (!(expected instanceof Map)) return false;
        for (Map.Entry<?, ?> e : ((Map<?, ?>) expected).entrySet()) {
            if (!e.getValue().equals(actual.get(e.getKey()))) return false;
        }
        return true;
    }

    private static long mask(List<String> ops, PortSpec port) {
        long m = 0;
        for (String op : ops) {
            int colon = op.indexOf(':');
            m |= 1L << port.opIndex(colon < 0 ? op : op.substring(0, colon));
        }
        return m;
    }

    private static String fromRing(byte[] trace, PortSpec port, PolicyTable recorded, List<Input> inputs, String[] seedState) throws PolicyRejected {
        List<PolicyTrace.Record> records = PolicyTrace.decode(trace);
        String seeded = "initial";
        boolean first = true;
        for (PolicyTrace.Record r : records) {
            if (r.isSwitch()) continue;
            if (r.event >= port.eventCount()) throw new PolicyRejected(PolicyRejected.EVENT_UNKNOWN, "trace record " + r.index + ": event " + r.event);
            if (first) {
                first = false;
                if (r.index > 0 && r.before < recorded.fsm.states.length) {
                    seedState[0] = recorded.fsm.states[r.before];
                    seeded = "ring-wrapped: state from the first record, flags at their defaults";
                }
            }
            boolean other = r.tableSeqLow != (int) (recorded.seq & 0xffff);
            LinkedHashMap<String, Object> exp = new LinkedHashMap<>();
            if (r.after < recorded.fsm.states.length) exp.put("after", recorded.fsm.states[r.after]);
            exp.put("rule", (long) r.rule);
            exp.put("opsMask", r.opsMask);
            exp.put("flags", flagNames(recorded.fsm, r.flags));
            inputs.add(new Input(r.event, r.arg, r.tNanos, exp, other));
        }
        return seeded;
    }

    private static Map<String, Object> flagNames(PolicyTable.Fsm fsm, long bits) {
        LinkedHashMap<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < fsm.flagNames.length; i++) m.put(fsm.flagNames[i], (bits & (1L << i)) != 0);
        return m;
    }

    private static String fromJson(byte[] trace, PortSpec port, List<Input> inputs, String[] seedState,
                                   Map<String, Boolean> seedFlags) throws PolicyRejected {
        Map<String, Object> root = PolicyParser.obj(MiniJson.parse(trace, MAX_TRACE_BYTES), "$");
        if (!TRACE_SCHEMA.equals(root.get("schema"))) {
            throw new PolicyRejected(PolicyRejected.SCHEMA_UNSUPPORTED, "$.schema must be \"" + TRACE_SCHEMA + "\"");
        }
        PolicyParser.only(root, "$", "schema", "port", "note", "table", "start", "records");
        if (!port.id.equals(root.get("port"))) throw new PolicyRejected(PolicyRejected.ID_MISMATCH, "$.port is not \"" + port.id + "\"");
        String seeded = "initial";
        if (root.containsKey("start")) {
            Map<String, Object> start = PolicyParser.obj(root.get("start"), "$.start");
            PolicyParser.only(start, "$.start", "state", "flags");
            if (start.containsKey("state")) seedState[0] = PolicyParser.str(start, "state", "$.start");
            if (start.containsKey("flags")) {
                for (Map.Entry<String, Object> e : PolicyParser.obj(start.get("flags"), "$.start.flags").entrySet()) {
                    if (!(e.getValue() instanceof Boolean)) throw new PolicyRejected(PolicyRejected.JSON_INVALID, "$.start.flags values must be booleans");
                    seedFlags.put(e.getKey(), (Boolean) e.getValue());
                }
            }
            seeded = "start";
        }
        List<Object> records = PolicyParser.list(PolicyParser.req(root, "records", "$"), "$.records");
        for (int i = 0; i < records.size(); i++) {
            String p = "$.records[" + i + "]";
            Map<String, Object> r = PolicyParser.obj(records.get(i), p);
            PolicyParser.only(r, p, "tNanos", "tMs", "event", "arg", "before", "after", "rule", "ops", "flags", "note");
            String ev = PolicyParser.str(r, "event", p);
            int e = port.eventIndex(ev);
            if (e < 0) throw new PolicyRejected(PolicyRejected.EVENT_UNKNOWN, p + ".event \"" + PolicyParser.clip(ev) + "\"");
            long arg = r.containsKey("arg") ? PolicyParser.integer(r, "arg", p) : 0;
            long t = r.containsKey("tNanos") ? PolicyParser.integer(r, "tNanos", p) : 0;
            LinkedHashMap<String, Object> exp = null;
            for (String k : new String[] {"after", "rule", "ops", "flags"}) {
                if (!r.containsKey(k)) continue;
                if (exp == null) exp = new LinkedHashMap<>();
                exp.put(k, r.get(k));
            }
            if (exp != null && exp.containsKey("rule") && !(exp.get("rule") instanceof Long)) {
                throw new PolicyRejected(PolicyRejected.JSON_INVALID, p + ".rule must be an integer");
            }
            if (exp != null && exp.containsKey("ops")) PolicyParser.list(exp.get("ops"), p + ".ops");
            if (exp != null && exp.containsKey("flags")) PolicyParser.obj(exp.get("flags"), p + ".flags");
            inputs.add(new Input(e, arg, t, exp, false));
        }
        return seeded;
    }

    private static Map<String, Object> map(Object... kv) {
        LinkedHashMap<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    /** Port and observer for one replay machine: collects the ops of a step and what the observer saw. */
    private static final class Recorder implements FsmPort, FsmObserver {
        private final ArrayList<String> ops = new ArrayList<>();
        private String before, after;
        private int rule;

        @Override public void perform(String op, long arg) {
            ops.add(op + "\u0000" + arg);
        }

        @Override public void onTransition(String event, long arg, String b, String a, int ruleIndex, long opsMask) {
            before = b;
            after = a;
            rule = ruleIndex;
        }

        Step run(FsmMachine m, int event, long arg, PolicyTable table) {
            ops.clear();
            m.dispatch(event, arg);
            ArrayList<String> named = new ArrayList<>();
            PortSpec port = table.port;
            for (String raw : ops) {
                int z = raw.indexOf('\u0000');
                String op = raw.substring(0, z);
                byte type = port.opTypes[port.opIndex(op)];
                named.add(type == PortSpec.T_NONE ? op : op + ":" + raw.substring(z + 1));
            }
            LinkedHashMap<String, Boolean> flags = new LinkedHashMap<>();
            for (String f : table.fsm.flagNames) flags.put(f, m.flag(f));
            byte type = port.eventTypes[event];
            long a = type == PortSpec.T_BOOL ? (arg != 0 ? 1 : 0) : type == PortSpec.T_NONE ? 0 : arg;
            return new Step(port.events[event], a, before, after, rule, Collections.unmodifiableList(named), flags);
        }
    }
}
