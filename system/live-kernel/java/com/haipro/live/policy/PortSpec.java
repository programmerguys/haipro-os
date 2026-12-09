// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.policy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A policy port, {@code haipro.policy-port/1}: the frozen half of a policy. The host compiles it in and declares
 * what a table may use: for {@code fsm} the state names, events (facts the host reports) and ops (actions the host
 * performs); for {@code params} the typed, bounded parameters; for {@code decision} the inputs and output enum.
 * The set is locked by {@link #abi}; a table names the abi it was written for and is refused on any other.
 *
 * <p>Events and ops are indexed in name order, whatever the file's key order.
 *
 * <p>Types: an event or op is {@code "none"} (no argument), {@code "bool"} (0 or 1) or {@code "int"} (32-bit).
 * A parameter is {@code float}, {@code int}, {@code bool} or {@code string}. A decision input is {@code bool},
 * {@code int} or {@code string}.
 */
public final class PortSpec {
    public static final String SCHEMA = "haipro.policy-port/1";
    /** Kernel ceilings; a port may declare lower limits, never higher. */
    public static final int MAX_STATES = 32, MAX_EVENTS = 64, MAX_OPS = 64, MAX_FLAGS = 32, MAX_RULES = 256,
        MAX_OPS_PER_RULE = 8, MAX_PARAMS = 64, MAX_INPUTS = 32, MAX_OUTPUTS = 32;

    static final byte T_NONE = 0, T_BOOL = 1, T_INT = 2, T_FLOAT = 3, T_STRING = 4;

    public final String id, host, kind;
    public final int abi;

    final String[] states, events, ops;
    final byte[] eventTypes, opTypes;
    final int maxFlags, maxRules, maxOpsPerRule;
    private final Map<String, Integer> stateIdx, eventIdx, opIdx;
    final Map<String, Param> params;
    final Map<String, Byte> inputs;
    final List<String> outputs;
    private final byte[] canonical;

    static final class Param {
        final String name;
        final byte type;
        final double min, max;
        final Object def;
        final int maxLength;
        final List<String> values;

        Param(String name, byte type, double min, double max, Object def, int maxLength, List<String> values) {
            this.name = name; this.type = type; this.min = min; this.max = max; this.def = def;
            this.maxLength = maxLength; this.values = values;
        }
    }

    private PortSpec(Map<String, Object> root, String id, String host, String kind, int abi, String[] states,
                     String[] events, byte[] eventTypes, String[] ops, byte[] opTypes, int maxFlags, int maxRules,
                     int maxOpsPerRule, Map<String, Param> params, Map<String, Byte> inputs, List<String> outputs) {
        this.id = id; this.host = host; this.kind = kind; this.abi = abi;
        this.states = states; this.events = events; this.eventTypes = eventTypes; this.ops = ops; this.opTypes = opTypes;
        this.maxFlags = maxFlags; this.maxRules = maxRules; this.maxOpsPerRule = maxOpsPerRule;
        this.params = params; this.inputs = inputs; this.outputs = outputs;
        this.stateIdx = index(states);
        this.eventIdx = index(events);
        this.opIdx = index(ops);
        this.canonical = MiniJson.canonical(root);
    }

    private static Map<String, Integer> index(String[] names) {
        HashMap<String, Integer> m = new HashMap<>();
        for (int i = 0; i < names.length; i++) m.put(names[i], i);
        return m;
    }

    /** Parses and validates a port spec; refuses with the same codes as tables. Never throws anything else. */
    public static PortSpec parse(byte[] utf8) throws PolicyRejected {
        try {
            return parseUnchecked(utf8);
        } catch (PolicyRejected r) {
            throw r;
        } catch (RuntimeException | StackOverflowError e) {
            throw new PolicyRejected(PolicyRejected.JSON_INVALID, "internal: " + e.getClass().getSimpleName());
        }
    }

    private static PortSpec parseUnchecked(byte[] utf8) throws PolicyRejected {
        Object parsed = MiniJson.parse(utf8, PolicyParser.MAX_BYTES);
        Map<String, Object> root = PolicyParser.obj(parsed, "$");
        PolicyParser.only(root, "$", "schema", "id", "abi", "host", "kind", "meta", "states", "events", "ops",
            "limits", "params", "decision");
        Object schema = root.get("schema");
        if (!SCHEMA.equals(schema)) {
            throw new PolicyRejected(PolicyRejected.SCHEMA_UNSUPPORTED, "$.schema must be \"" + SCHEMA + "\"");
        }
        String id = PolicyParser.portId(PolicyParser.str(root, "id", "$"), "$.id");
        long abiL = PolicyParser.integer(root, "abi", "$");
        if (abiL < 1 || abiL > 65535) throw new PolicyRejected(PolicyRejected.ARG_INVALID, "$.abi must be 1..65535");
        String host = PolicyParser.name(PolicyParser.str(root, "host", "$"), "$.host");
        String kind = PolicyParser.str(root, "kind", "$");
        if (root.containsKey("meta")) PolicyParser.obj(root.get("meta"), "$.meta");

        String[] states = new String[0], events = new String[0], ops = new String[0];
        byte[] eventTypes = new byte[0], opTypes = new byte[0];
        int maxFlags = MAX_FLAGS, maxRules = MAX_RULES, maxOpsPerRule = MAX_OPS_PER_RULE;
        Map<String, Param> params = Collections.emptyMap();
        Map<String, Byte> inputs = Collections.emptyMap();
        List<String> outputs = Collections.emptyList();

        switch (kind) {
            case "fsm": {
                PolicyParser.absent(root, "$", "params", "decision");
                List<Object> st = PolicyParser.list(PolicyParser.req(root, "states", "$"), "$.states");
                if (st.isEmpty()) throw new PolicyRejected(PolicyRejected.ARG_INVALID, "$.states is empty");
                if (st.size() > MAX_STATES) throw new PolicyRejected(PolicyRejected.LIMIT, "more than " + MAX_STATES + " states");
                states = names(st, "$.states");
                Map<String, Object> ev = PolicyParser.obj(PolicyParser.req(root, "events", "$"), "$.events");
                if (ev.isEmpty()) throw new PolicyRejected(PolicyRejected.ARG_INVALID, "$.events is empty");
                if (ev.size() > MAX_EVENTS) throw new PolicyRejected(PolicyRejected.LIMIT, "more than " + MAX_EVENTS + " events");
                events = new String[ev.size()];
                eventTypes = new byte[ev.size()];
                int i = 0;
                for (Map.Entry<String, Object> e : sorted(ev)) {
                    events[i] = PolicyParser.name(e.getKey(), "$.events");
                    eventTypes[i++] = argType(e.getValue(), "$.events." + e.getKey());
                }
                Map<String, Object> op = PolicyParser.obj(PolicyParser.req(root, "ops", "$"), "$.ops");
                if (op.size() > MAX_OPS) throw new PolicyRejected(PolicyRejected.LIMIT, "more than " + MAX_OPS + " ops");
                ops = new String[op.size()];
                opTypes = new byte[op.size()];
                i = 0;
                for (Map.Entry<String, Object> e : sorted(op)) {
                    ops[i] = PolicyParser.name(e.getKey(), "$.ops");
                    opTypes[i++] = argType(e.getValue(), "$.ops." + e.getKey());
                }
                if (root.containsKey("limits")) {
                    Map<String, Object> lim = PolicyParser.obj(root.get("limits"), "$.limits");
                    PolicyParser.only(lim, "$.limits", "flags", "rules", "opsPerRule");
                    if (lim.containsKey("flags")) maxFlags = limit(lim, "flags", MAX_FLAGS);
                    if (lim.containsKey("rules")) maxRules = limit(lim, "rules", MAX_RULES);
                    if (lim.containsKey("opsPerRule")) maxOpsPerRule = limit(lim, "opsPerRule", MAX_OPS_PER_RULE);
                }
                break;
            }
            case "params": {
                PolicyParser.absent(root, "$", "states", "events", "ops", "limits", "decision");
                Map<String, Object> ps = PolicyParser.obj(PolicyParser.req(root, "params", "$"), "$.params");
                if (ps.size() > MAX_PARAMS) throw new PolicyRejected(PolicyRejected.LIMIT, "more than " + MAX_PARAMS + " params");
                LinkedHashMap<String, Param> out = new LinkedHashMap<>();
                for (Map.Entry<String, Object> e : ps.entrySet()) {
                    String n = PolicyParser.name(e.getKey(), "$.params");
                    out.put(n, param(n, PolicyParser.obj(e.getValue(), "$.params." + n)));
                }
                params = Collections.unmodifiableMap(out);
                break;
            }
            case "decision": {
                PolicyParser.absent(root, "$", "states", "events", "ops", "limits", "params");
                Map<String, Object> d = PolicyParser.obj(PolicyParser.req(root, "decision", "$"), "$.decision");
                PolicyParser.only(d, "$.decision", "inputs", "outputs");
                Map<String, Object> in = PolicyParser.obj(PolicyParser.req(d, "inputs", "$.decision"), "$.decision.inputs");
                if (in.size() > MAX_INPUTS) throw new PolicyRejected(PolicyRejected.LIMIT, "more than " + MAX_INPUTS + " inputs");
                LinkedHashMap<String, Byte> inMap = new LinkedHashMap<>();
                for (Map.Entry<String, Object> e : in.entrySet()) {
                    String n = PolicyParser.name(e.getKey(), "$.decision.inputs");
                    Object t = e.getValue();
                    byte type;
                    if ("bool".equals(t)) type = T_BOOL;
                    else if ("int".equals(t)) type = T_INT;
                    else if ("string".equals(t)) type = T_STRING;
                    else throw new PolicyRejected(PolicyRejected.ARG_INVALID, "$.decision.inputs." + n + " must be bool, int or string");
                    inMap.put(n, type);
                }
                List<Object> outs = PolicyParser.list(PolicyParser.req(d, "outputs", "$.decision"), "$.decision.outputs");
                if (outs.isEmpty()) throw new PolicyRejected(PolicyRejected.ARG_INVALID, "$.decision.outputs is empty");
                if (outs.size() > MAX_OUTPUTS) throw new PolicyRejected(PolicyRejected.LIMIT, "more than " + MAX_OUTPUTS + " outputs");
                ArrayList<String> o = new ArrayList<>();
                for (String n : names(outs, "$.decision.outputs")) o.add(n);
                inputs = Collections.unmodifiableMap(inMap);
                outputs = Collections.unmodifiableList(o);
                break;
            }
            default:
                throw new PolicyRejected(PolicyRejected.SCHEMA_UNSUPPORTED, "$.kind must be fsm, params or decision");
        }
        return new PortSpec(root, id, host, kind, (int) abiL, states, events, eventTypes, ops, opTypes, maxFlags,
            maxRules, maxOpsPerRule, params, inputs, outputs);
    }

    /**
     * Object members by key ({@link String#compareTo}). Event, op and flag indexes (trace records, op masks) must not
     * depend on how a file orders its keys, because {@link Builtins} embeds the canonical, key-sorted form.
     */
    static java.util.List<Map.Entry<String, Object>> sorted(Map<String, Object> m) {
        java.util.ArrayList<Map.Entry<String, Object>> l = new java.util.ArrayList<>(m.entrySet());
        l.sort(Map.Entry.comparingByKey());
        return l;
    }

    private static String[] names(List<Object> list, String path) throws PolicyRejected {
        String[] out = new String[list.size()];
        HashMap<String, Boolean> seen = new HashMap<>();
        for (int i = 0; i < out.length; i++) {
            Object v = list.get(i);
            if (!(v instanceof String)) throw new PolicyRejected(PolicyRejected.JSON_INVALID, path + "[" + i + "] must be a string");
            out[i] = PolicyParser.name((String) v, path + "[" + i + "]");
            if (seen.put(out[i], Boolean.TRUE) != null) {
                throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + " repeats \"" + out[i] + "\"");
            }
        }
        return out;
    }

    private static byte argType(Object v, String path) throws PolicyRejected {
        if ("none".equals(v)) return T_NONE;
        if ("bool".equals(v)) return T_BOOL;
        if ("int".equals(v)) return T_INT;
        throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + " must be none, bool or int");
    }

    private static int limit(Map<String, Object> lim, String key, int ceiling) throws PolicyRejected {
        long v = PolicyParser.integer(lim, key, "$.limits");
        if (v < 1 || v > ceiling) throw new PolicyRejected(PolicyRejected.LIMIT, "$.limits." + key + " must be 1.." + ceiling);
        return (int) v;
    }

    private static Param param(String n, Map<String, Object> p) throws PolicyRejected {
        String path = "$.params." + n;
        PolicyParser.only(p, path, "type", "min", "max", "default", "maxLength", "values");
        String type = PolicyParser.str(p, "type", path);
        switch (type) {
            case "float":
            case "int": {
                boolean isInt = type.equals("int");
                double min = number(PolicyParser.req(p, "min", path), path + ".min", isInt);
                double max = number(PolicyParser.req(p, "max", path), path + ".max", isInt);
                if (!(min <= max)) throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + ": min > max");
                double def = number(PolicyParser.req(p, "default", path), path + ".default", isInt);
                if (def < min || def > max) throw new PolicyRejected(PolicyRejected.PARAM_RANGE, path + ".default outside min..max");
                PolicyParser.absent(p, path, "maxLength", "values");
                return new Param(n, isInt ? T_INT : T_FLOAT, min, max, isInt ? (Object) (long) def : (Object) def, 0, null);
            }
            case "bool": {
                PolicyParser.absent(p, path, "min", "max", "maxLength", "values");
                return new Param(n, T_BOOL, 0, 0, PolicyParser.bool(p, "default", path), 0, null);
            }
            case "string": {
                PolicyParser.absent(p, path, "min", "max");
                long maxLength = p.containsKey("maxLength") ? PolicyParser.integer(p, "maxLength", path) : 256;
                if (maxLength < 0 || maxLength > MiniJson.MAX_STRING_CHARS) {
                    throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + ".maxLength must be 0.." + MiniJson.MAX_STRING_CHARS);
                }
                List<String> values = null;
                if (p.containsKey("values")) {
                    List<Object> vs = PolicyParser.list(p.get("values"), path + ".values");
                    ArrayList<String> out = new ArrayList<>();
                    for (Object v : vs) {
                        if (!(v instanceof String)) throw new PolicyRejected(PolicyRejected.JSON_INVALID, path + ".values must be strings");
                        out.add((String) v);
                    }
                    values = Collections.unmodifiableList(out);
                }
                String def = PolicyParser.str(p, "default", path);
                if (def.length() > maxLength || (values != null && !values.contains(def))) {
                    throw new PolicyRejected(PolicyRejected.PARAM_RANGE, path + ".default outside the declared values");
                }
                return new Param(n, T_STRING, 0, 0, def, (int) maxLength, values);
            }
            default:
                throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + ".type must be float, int, bool or string");
        }
    }

    private static double number(Object v, String path, boolean integral) throws PolicyRejected {
        if (v instanceof Long) return (Long) v;
        if (!integral && v instanceof Double) return (Double) v;
        throw new PolicyRejected(PolicyRejected.JSON_INVALID, path + " must be " + (integral ? "an integer" : "a number"));
    }

    public int eventIndex(String name) {
        Integer i = eventIdx.get(name);
        return i == null ? -1 : i;
    }

    public int opIndex(String name) {
        Integer i = opIdx.get(name);
        return i == null ? -1 : i;
    }

    public int stateIndex(String name) {
        Integer i = stateIdx.get(name);
        return i == null ? -1 : i;
    }

    public int eventCount() { return events.length; }
    public int opCount() { return ops.length; }
    public String eventName(int i) { return events[i]; }
    public String opName(int i) { return ops[i]; }
    public List<String> states() { return Collections.unmodifiableList(java.util.Arrays.asList(states.clone())); }

    /** Canonical bytes of the port ({@link MiniJson#canonical}); what {@link Builtins} embeds. */
    public byte[] canonicalBytes() {
        return canonical.clone();
    }
}
