// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.policy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Parses and fully validates a {@code haipro.policy/1} table against its {@link PortSpec}, then compiles it into a
 * {@link PolicyTable}. Everything a table can get wrong is caught here, once, off the dispatch path; a compiled
 * table cannot fail at dispatch time except through the host's own {@link FsmPort}.
 *
 * <p>Semantics the checks pin down (spec §1.3):
 * <ul>
 *   <li>Unknown keys are refused everywhere except under {@code meta} ({@code POLICY_FIELD_UNKNOWN}).</li>
 *   <li>{@code if.state} and {@code if.stateNot} may both appear; they combine as "in {@code state} and not in
 *       {@code stateNot}". A rule whose state set comes out empty can never fire and is refused
 *       ({@code POLICY_STATE_UNKNOWN}); so is an {@code arg} equal to its own {@code argNot}
 *       ({@code POLICY_ARG_INVALID}).</li>
 *   <li>Arguments follow the event's type: {@code none} events take no {@code arg}/{@code argNot}/{@code "$arg"},
 *       {@code bool} events take 0 or 1, {@code int} events any 32-bit value. Ops the same way: {@code "op"} for
 *       {@code none}, {@code "op:0"}/{@code "op:1"} for {@code bool}, {@code "op:N"} for {@code int}.</li>
 *   <li>{@code resetOps} and every rule's {@code do} reference port ops only, at most
 *       {@link PortSpec#MAX_OPS_PER_RULE} (or the port's lower limit) each; so a table switch can never run an op
 *       the host does not implement.</li>
 * </ul>
 *
 * <p>{@link #parse} never throws anything but {@link PolicyRejected}: a host feeds it whatever arrived in its
 * inbox.
 */
public final class PolicyParser {
    public static final String SCHEMA = "haipro.policy/1";
    /** Largest table (or port) the kernel reads. */
    public static final int MAX_BYTES = 64 * 1024;
    public static final int MIN_TRIAL_MS = 100, MAX_TRIAL_MS = 600_000;
    static final int MAX_NAME = 64, MAX_ID = 96, MAX_ORIGIN = 256;

    private PolicyParser() {}

    public static PolicyTable parse(byte[] utf8, PortSpec port) throws PolicyRejected {
        if (port == null) throw new PolicyRejected(PolicyRejected.ID_MISMATCH, "no port spec");
        try {
            return parseUnchecked(utf8, port);
        } catch (PolicyRejected r) {
            throw r;
        } catch (RuntimeException | StackOverflowError e) {
            throw new PolicyRejected(PolicyRejected.JSON_INVALID, "internal: " + e.getClass().getSimpleName());
        }
    }

    private static PolicyTable parseUnchecked(byte[] utf8, PortSpec port) throws PolicyRejected {
        Object parsed = MiniJson.parse(utf8, MAX_BYTES);
        Map<String, Object> root = obj(parsed, "$");
        if (!SCHEMA.equals(root.get("schema"))) {
            throw new PolicyRejected(PolicyRejected.SCHEMA_UNSUPPORTED, "$.schema must be \"" + SCHEMA + "\"");
        }
        only(root, "$", "schema", "id", "kind", "port", "meta", "fsm", "params", "decision", "bus");
        Object id = root.get("id");
        if (!port.id.equals(id)) throw new PolicyRejected(PolicyRejected.ID_MISMATCH, "$.id is not \"" + port.id + "\"");
        Map<String, Object> portRef = obj(req(root, "port", "$"), "$.port");
        only(portRef, "$.port", "id", "abi");
        if (!port.id.equals(portRef.get("id"))) {
            throw new PolicyRejected(PolicyRejected.ID_MISMATCH, "$.port.id is not \"" + port.id + "\"");
        }
        long abi = integer(portRef, "abi", "$.port");
        if (abi != port.abi) throw new PolicyRejected(PolicyRejected.PORT_ABI, "table abi " + abi + ", port abi " + port.abi);
        String kind = str(root, "kind", "$");
        if (!kind.equals(port.kind)) {
            throw new PolicyRejected(PolicyRejected.SCHEMA_UNSUPPORTED, "$.kind \"" + clip(kind) + "\" on a " + port.kind + " port");
        }
        String title = "";
        if (root.containsKey("meta")) {
            Map<String, Object> meta = obj(root.get("meta"), "$.meta");
            if (meta.get("title") instanceof String) title = (String) meta.get("title");
        }

        PolicyTable.Fsm fsm = null;
        Map<String, Object> params = null;
        PolicyTable.Decision decision = null;
        switch (kind) {
            case "fsm":
                absent(root, "$", "params", "decision");
                fsm = fsm(obj(req(root, "fsm", "$"), "$.fsm"), port);
                break;
            case "params":
                absent(root, "$", "fsm", "decision");
                params = params(obj(req(root, "params", "$"), "$.params"), port);
                break;
            default:
                absent(root, "$", "fsm", "params");
                decision = decision(obj(req(root, "decision", "$"), "$.decision"), port);
                break;
        }

        long seq = 0, atMs = 0;
        String trialMode = PolicyTable.TRIAL_AUTO, origin = "", busDigest = null;
        int trialMs = PolicyTable.DEFAULT_TRIAL_MS;
        if (root.containsKey("bus")) {
            Map<String, Object> bus = obj(root.get("bus"), "$.bus");
            only(bus, "$.bus", "seq", "digest", "atMs", "origin", "trial", "note");
            if (bus.containsKey("seq")) seq = nonNegative(bus, "seq", "$.bus");
            if (bus.containsKey("atMs")) atMs = nonNegative(bus, "atMs", "$.bus");
            if (bus.containsKey("origin")) {
                origin = str(bus, "origin", "$.bus");
                if (origin.length() > MAX_ORIGIN) throw new PolicyRejected(PolicyRejected.LIMIT, "$.bus.origin too long");
            }
            if (bus.containsKey("note")) str(bus, "note", "$.bus");
            if (bus.containsKey("digest")) {
                busDigest = str(bus, "digest", "$.bus");
                if (!isHex64(busDigest)) throw new PolicyRejected(PolicyRejected.ARG_INVALID, "$.bus.digest must be 64 lower-case hex digits");
            }
            if (bus.containsKey("trial")) {
                Map<String, Object> trial = obj(bus.get("trial"), "$.bus.trial");
                only(trial, "$.bus.trial", "mode", "ms");
                if (trial.containsKey("mode")) {
                    trialMode = str(trial, "mode", "$.bus.trial");
                    if (!trialMode.equals(PolicyTable.TRIAL_AUTO) && !trialMode.equals(PolicyTable.TRIAL_PIN)) {
                        throw new PolicyRejected(PolicyRejected.ARG_INVALID, "$.bus.trial.mode must be auto or pin");
                    }
                    trialMode = trialMode.equals(PolicyTable.TRIAL_PIN) ? PolicyTable.TRIAL_PIN : PolicyTable.TRIAL_AUTO;
                }
                if (trial.containsKey("ms")) {
                    long ms = integer(trial, "ms", "$.bus.trial");
                    if (ms < MIN_TRIAL_MS || ms > MAX_TRIAL_MS) {
                        throw new PolicyRejected(PolicyRejected.ARG_INVALID, "$.bus.trial.ms must be " + MIN_TRIAL_MS + ".." + MAX_TRIAL_MS);
                    }
                    trialMs = (int) ms;
                }
            }
        }

        LinkedHashMap<String, Object> body = new LinkedHashMap<>(root);
        body.remove("bus");
        byte[] canonical = MiniJson.canonical(body);
        String digest = sha256(canonical);
        if (busDigest != null && !busDigest.equals(digest)) {
            throw new PolicyRejected(PolicyRejected.JSON_INVALID, "$.bus.digest does not match the table");
        }
        return new PolicyTable(port, kind, digest, seq, trialMode, trialMs, atMs, origin, title, utf8.clone(),
            canonical, fsm, params, decision);
    }

    // ---- fsm ----------------------------------------------------------------------------------------------------

    private static PolicyTable.Fsm fsm(Map<String, Object> f, PortSpec port) throws PolicyRejected {
        only(f, "$.fsm", "states", "initial", "flags", "resetOps", "rules");
        List<Object> st = list(req(f, "states", "$.fsm"), "$.fsm.states");
        if (st.isEmpty()) throw new PolicyRejected(PolicyRejected.ARG_INVALID, "$.fsm.states is empty");
        if (st.size() > PortSpec.MAX_STATES) throw new PolicyRejected(PolicyRejected.LIMIT, "more than " + PortSpec.MAX_STATES + " states");
        String[] states = new String[st.size()];
        HashMap<String, Integer> stateIndex = new HashMap<>();
        for (int i = 0; i < states.length; i++) {
            Object v = st.get(i);
            if (!(v instanceof String)) throw new PolicyRejected(PolicyRejected.JSON_INVALID, "$.fsm.states[" + i + "] must be a string");
            String s = (String) v;
            if (port.stateIndex(s) < 0) {
                throw new PolicyRejected(PolicyRejected.STATE_UNKNOWN, "$.fsm.states[" + i + "] \"" + clip(s) + "\" is not a port state");
            }
            if (stateIndex.put(s, i) != null) throw new PolicyRejected(PolicyRejected.ARG_INVALID, "$.fsm.states repeats \"" + s + "\"");
            states[i] = s;
        }
        String initialName = str(f, "initial", "$.fsm");
        Integer initial = stateIndex.get(initialName);
        if (initial == null) throw new PolicyRejected(PolicyRejected.STATE_UNKNOWN, "$.fsm.initial \"" + clip(initialName) + "\" is not in states");

        Map<String, Object> flags = f.containsKey("flags") ? obj(f.get("flags"), "$.fsm.flags") : Collections.emptyMap();
        int maxFlags = Math.min(port.maxFlags, PortSpec.MAX_FLAGS);
        if (flags.size() > maxFlags) throw new PolicyRejected(PolicyRejected.LIMIT, "more than " + maxFlags + " flags");
        String[] flagNames = new String[flags.size()];
        HashMap<String, Integer> flagIndex = new HashMap<>();
        long flagDefaults = 0;
        int fi = 0;
        for (Map.Entry<String, Object> e : PortSpec.sorted(flags)) {
            String n = name(e.getKey(), "$.fsm.flags");
            if (!(e.getValue() instanceof Boolean)) throw new PolicyRejected(PolicyRejected.JSON_INVALID, "$.fsm.flags." + n + " must be true or false");
            if ((Boolean) e.getValue()) flagDefaults |= 1L << fi;
            flagNames[fi] = n;
            flagIndex.put(n, fi++);
        }

        int maxOps = Math.min(port.maxOpsPerRule, PortSpec.MAX_OPS_PER_RULE);
        List<Object> reset = f.containsKey("resetOps") ? list(f.get("resetOps"), "$.fsm.resetOps") : Collections.emptyList();
        if (reset.size() > maxOps) throw new PolicyRejected(PolicyRejected.LIMIT, "$.fsm.resetOps has more than " + maxOps + " ops");
        int[] resetOps = new int[reset.size()];
        long[] resetArgs = new long[reset.size()];
        long resetMask = 0;
        for (int i = 0; i < resetOps.length; i++) {
            long[] op = opRef(reset.get(i), port, "$.fsm.resetOps[" + i + "]");
            resetOps[i] = (int) op[0];
            resetArgs[i] = op[1];
            resetMask |= 1L << op[0];
        }

        List<Object> rl = list(req(f, "rules", "$.fsm"), "$.fsm.rules");
        int maxRules = Math.min(port.maxRules, PortSpec.MAX_RULES);
        if (rl.size() > maxRules) throw new PolicyRejected(PolicyRejected.LIMIT, "more than " + maxRules + " rules");
        PolicyTable.Rule[] rules = new PolicyTable.Rule[rl.size()];
        int[] perEvent = new int[port.eventCount()];
        int allStates = states.length == 32 ? -1 : (1 << states.length) - 1;
        for (int i = 0; i < rules.length; i++) {
            rules[i] = rule(i, obj(rl.get(i), "$.fsm.rules[" + i + "]"), port, stateIndex, flagIndex, allStates, maxOps);
            perEvent[rules[i].event]++;
        }
        PolicyTable.Rule[][] byEvent = new PolicyTable.Rule[port.eventCount()][];
        for (int e = 0; e < byEvent.length; e++) byEvent[e] = new PolicyTable.Rule[perEvent[e]];
        int[] fill = new int[port.eventCount()];
        for (PolicyTable.Rule r : rules) byEvent[r.event][fill[r.event]++] = r;
        return new PolicyTable.Fsm(states, initial, flagNames, flagDefaults, resetOps, resetArgs, resetMask, rules,
            byEvent, Collections.unmodifiableMap(stateIndex), Collections.unmodifiableMap(flagIndex));
    }

    private static PolicyTable.Rule rule(int index, Map<String, Object> r, PortSpec port, Map<String, Integer> stateIndex,
                                         Map<String, Integer> flagIndex, int allStates, int maxOps) throws PolicyRejected {
        String path = "$.fsm.rules[" + index + "]";
        only(r, path, "on", "if", "set", "goto", "do");
        String on = str(r, "on", path);
        int event = port.eventIndex(on);
        if (event < 0) throw new PolicyRejected(PolicyRejected.EVENT_UNKNOWN, path + ".on \"" + clip(on) + "\" is not a port event");
        byte type = port.eventTypes[event];

        int stateMask = allStates;
        boolean hasArg = false, hasArgNot = false;
        long arg = 0, argNot = 0, flagMask = 0, flagValue = 0;
        if (r.containsKey("if")) {
            String ip = path + ".if";
            Map<String, Object> c = obj(r.get("if"), ip);
            only(c, ip, "state", "stateNot", "arg", "argNot", "flags");
            if (c.containsKey("state")) stateMask = states(c.get("state"), stateIndex, ip + ".state");
            if (c.containsKey("stateNot")) stateMask &= ~states(c.get("stateNot"), stateIndex, ip + ".stateNot");
            if (stateMask == 0) throw new PolicyRejected(PolicyRejected.STATE_UNKNOWN, ip + ": no state satisfies state and stateNot");
            if (c.containsKey("arg")) { hasArg = true; arg = eventArg(c, "arg", type, ip); }
            if (c.containsKey("argNot")) { hasArgNot = true; argNot = eventArg(c, "argNot", type, ip); }
            if (hasArg && hasArgNot && arg == argNot) throw new PolicyRejected(PolicyRejected.ARG_INVALID, ip + ": arg equals argNot");
            if (c.containsKey("flags")) {
                Map<String, Object> fl = obj(c.get("flags"), ip + ".flags");
                for (Map.Entry<String, Object> e : fl.entrySet()) {
                    Integer b = flagIndex.get(e.getKey());
                    if (b == null) throw new PolicyRejected(PolicyRejected.FLAG_UNKNOWN, ip + ".flags." + clip(e.getKey()) + " is not declared");
                    if (!(e.getValue() instanceof Boolean)) throw new PolicyRejected(PolicyRejected.JSON_INVALID, ip + ".flags." + e.getKey() + " must be true or false");
                    flagMask |= 1L << b;
                    if ((Boolean) e.getValue()) flagValue |= 1L << b;
                }
            }
        }

        long setMask = 0, setValue = 0, setArgMask = 0;
        if (r.containsKey("set")) {
            Map<String, Object> s = obj(r.get("set"), path + ".set");
            for (Map.Entry<String, Object> e : s.entrySet()) {
                Integer b = flagIndex.get(e.getKey());
                if (b == null) throw new PolicyRejected(PolicyRejected.FLAG_UNKNOWN, path + ".set." + clip(e.getKey()) + " is not declared");
                Object v = e.getValue();
                if (v instanceof Boolean) {
                    setMask |= 1L << b;
                    if ((Boolean) v) setValue |= 1L << b;
                } else if ("$arg".equals(v)) {
                    if (type == PortSpec.T_NONE) throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + ".set." + e.getKey() + ": \"" + on + "\" has no argument");
                    setArgMask |= 1L << b;
                } else if (v instanceof String) {
                    throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + ".set." + e.getKey() + " must be true, false or \"$arg\"");
                } else {
                    throw new PolicyRejected(PolicyRejected.JSON_INVALID, path + ".set." + e.getKey() + " must be true, false or \"$arg\"");
                }
            }
        }

        int gotoState = -1;
        if (r.containsKey("goto")) {
            String g = str(r, "goto", path);
            Integer gi = stateIndex.get(g);
            if (gi == null) throw new PolicyRejected(PolicyRejected.STATE_UNKNOWN, path + ".goto \"" + clip(g) + "\" is not in states");
            gotoState = gi;
        }

        List<Object> d = r.containsKey("do") ? list(r.get("do"), path + ".do") : Collections.emptyList();
        if (d.size() > maxOps) throw new PolicyRejected(PolicyRejected.LIMIT, path + ".do has more than " + maxOps + " ops");
        int[] ops = new int[d.size()];
        long[] opArgs = new long[d.size()];
        long opsMask = 0;
        for (int i = 0; i < ops.length; i++) {
            long[] op = opRef(d.get(i), port, path + ".do[" + i + "]");
            ops[i] = (int) op[0];
            opArgs[i] = op[1];
            opsMask |= 1L << op[0];
        }
        return new PolicyTable.Rule(index, event, stateMask, hasArg, arg, hasArgNot, argNot, flagMask, flagValue,
            setMask, setValue, setArgMask, gotoState, ops, opArgs, opsMask, r);
    }

    private static int states(Object v, Map<String, Integer> stateIndex, String path) throws PolicyRejected {
        List<Object> names;
        if (v instanceof String) {
            names = Collections.singletonList(v);
        } else if (v instanceof List) {
            names = list(v, path);
            if (names.isEmpty()) throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + " is empty");
        } else {
            throw new PolicyRejected(PolicyRejected.JSON_INVALID, path + " must be a state name or a list of them");
        }
        int mask = 0;
        for (Object n : names) {
            if (!(n instanceof String)) throw new PolicyRejected(PolicyRejected.JSON_INVALID, path + " must hold strings");
            Integer i = stateIndex.get(n);
            if (i == null) throw new PolicyRejected(PolicyRejected.STATE_UNKNOWN, path + " \"" + clip((String) n) + "\" is not in states");
            mask |= 1 << i;
        }
        return mask;
    }

    private static long eventArg(Map<String, Object> c, String key, byte type, String path) throws PolicyRejected {
        if (type == PortSpec.T_NONE) throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + "." + key + ": the event has no argument");
        long v = integer(c, key, path);
        if (type == PortSpec.T_BOOL && v != 0 && v != 1) throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + "." + key + " must be 0 or 1");
        if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + "." + key + " outside 32 bits");
        return v;
    }

    /** {@code "op"} or {@code "op:N"} → {op index, argument}. */
    private static long[] opRef(Object v, PortSpec port, String path) throws PolicyRejected {
        if (!(v instanceof String)) throw new PolicyRejected(PolicyRejected.JSON_INVALID, path + " must be a string");
        String s = (String) v;
        int colon = s.indexOf(':');
        String name = colon < 0 ? s : s.substring(0, colon);
        int op = port.opIndex(name);
        if (op < 0) throw new PolicyRejected(PolicyRejected.OP_UNKNOWN, path + " \"" + clip(name) + "\" is not a port op");
        byte type = port.opTypes[op];
        if (colon < 0) {
            if (type != PortSpec.T_NONE) throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + " \"" + name + "\" needs an argument (" + name + ":N)");
            return new long[] {op, 0};
        }
        if (type == PortSpec.T_NONE) throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + " \"" + name + "\" takes no argument");
        String num = s.substring(colon + 1);
        if (!isInt(num)) throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + " argument must be a 32-bit integer");
        long a = Long.parseLong(num);
        if (a < Integer.MIN_VALUE || a > Integer.MAX_VALUE) throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + " argument outside 32 bits");
        if (type == PortSpec.T_BOOL && a != 0 && a != 1) throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + " argument must be 0 or 1");
        return new long[] {op, a};
    }

    private static boolean isInt(String s) {
        int i = s.startsWith("-") ? 1 : 0;
        if (s.length() == i || s.length() - i > 10) return false;
        for (; i < s.length(); i++) if (s.charAt(i) < '0' || s.charAt(i) > '9') return false;
        return true;
    }

    // ---- params / decision ----------------------------------------------------------------------------------------

    private static Map<String, Object> params(Map<String, Object> p, PortSpec port) throws PolicyRejected {
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        for (PortSpec.Param d : port.params.values()) out.put(d.name, d.def);
        for (Map.Entry<String, Object> e : p.entrySet()) {
            String k = e.getKey();
            PortSpec.Param d = port.params.get(k);
            if (d == null) throw new PolicyRejected(PolicyRejected.FIELD_UNKNOWN, "$.params." + clip(k) + " is not a port parameter");
            out.put(k, paramValue(d, e.getValue(), "$.params." + k));
        }
        return Collections.unmodifiableMap(out);
    }

    private static Object paramValue(PortSpec.Param d, Object v, String path) throws PolicyRejected {
        switch (d.type) {
            case PortSpec.T_FLOAT: {
                if (!(v instanceof Long) && !(v instanceof Double)) throw new PolicyRejected(PolicyRejected.PARAM_RANGE, path + " must be a number");
                double x = ((Number) v).doubleValue();
                if (x < d.min || x > d.max) throw new PolicyRejected(PolicyRejected.PARAM_RANGE, path + " outside " + d.min + ".." + d.max);
                return x;
            }
            case PortSpec.T_INT: {
                if (!(v instanceof Long)) throw new PolicyRejected(PolicyRejected.PARAM_RANGE, path + " must be an integer");
                long x = (Long) v;
                if (x < d.min || x > d.max) throw new PolicyRejected(PolicyRejected.PARAM_RANGE, path + " outside " + (long) d.min + ".." + (long) d.max);
                return x;
            }
            case PortSpec.T_BOOL:
                if (!(v instanceof Boolean)) throw new PolicyRejected(PolicyRejected.PARAM_RANGE, path + " must be true or false");
                return v;
            default: {
                if (!(v instanceof String)) throw new PolicyRejected(PolicyRejected.PARAM_RANGE, path + " must be a string");
                String s = (String) v;
                if (s.length() > d.maxLength || (d.values != null && !d.values.contains(s))) {
                    throw new PolicyRejected(PolicyRejected.PARAM_RANGE, path + " outside the declared values");
                }
                return s;
            }
        }
    }

    private static PolicyTable.Decision decision(Map<String, Object> d, PortSpec port) throws PolicyRejected {
        only(d, "$.decision", "rows", "default");
        List<Object> rows = list(req(d, "rows", "$.decision"), "$.decision.rows");
        if (rows.size() > PortSpec.MAX_RULES) throw new PolicyRejected(PolicyRejected.LIMIT, "more than " + PortSpec.MAX_RULES + " rows");
        PolicyTable.Row[] out = new PolicyTable.Row[rows.size()];
        for (int i = 0; i < out.length; i++) {
            String path = "$.decision.rows[" + i + "]";
            Map<String, Object> row = obj(rows.get(i), path);
            only(row, path, "if", "out");
            Map<String, Object> cond = row.containsKey("if") ? obj(row.get("if"), path + ".if") : Collections.emptyMap();
            ArrayList<PolicyTable.Cond> conds = new ArrayList<>();
            for (Map.Entry<String, Object> e : cond.entrySet()) conds.add(cond(e.getKey(), e.getValue(), port, path + ".if." + e.getKey()));
            out[i] = new PolicyTable.Row(conds.toArray(new PolicyTable.Cond[0]), output(row.get("out"), port, path + ".out"));
        }
        return new PolicyTable.Decision(out, output(d.get("default"), port, "$.decision.default"));
    }

    private static PolicyTable.Cond cond(String key, Object v, PortSpec port, String path) throws PolicyRejected {
        String input = key;
        int op = PolicyTable.Cond.EQ;
        if (!port.inputs.containsKey(key)) {
            String[] suffixes = {"Not", "Below", "AtLeast", "In"};
            int[] ops = {PolicyTable.Cond.NOT, PolicyTable.Cond.BELOW, PolicyTable.Cond.AT_LEAST, PolicyTable.Cond.IN};
            input = null;
            for (int i = 0; i < suffixes.length; i++) {
                if (key.endsWith(suffixes[i]) && port.inputs.containsKey(key.substring(0, key.length() - suffixes[i].length()))) {
                    input = key.substring(0, key.length() - suffixes[i].length());
                    op = ops[i];
                    break;
                }
            }
            if (input == null) throw new PolicyRejected(PolicyRejected.FIELD_UNKNOWN, path + " names no port input");
        }
        byte type = port.inputs.get(input);
        if (op == PolicyTable.Cond.IN) {
            List<Object> vs = list(v, path);
            if (vs.isEmpty()) throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + " is empty");
            for (Object x : vs) checkInput(x, type, path);
            return new PolicyTable.Cond(input, op, null, vs);
        }
        if ((op == PolicyTable.Cond.BELOW || op == PolicyTable.Cond.AT_LEAST) && type != PortSpec.T_INT) {
            throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + ": " + input + " is not an int input");
        }
        checkInput(v, type, path);
        return new PolicyTable.Cond(input, op, v, null);
    }

    private static void checkInput(Object v, byte type, String path) throws PolicyRejected {
        boolean ok = (type == PortSpec.T_BOOL && v instanceof Boolean) || (type == PortSpec.T_INT && v instanceof Long)
            || (type == PortSpec.T_STRING && v instanceof String);
        if (!ok) throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + " has the wrong type for its input");
    }

    private static String output(Object v, PortSpec port, String path) throws PolicyRejected {
        if (!(v instanceof String)) throw new PolicyRejected(PolicyRejected.JSON_INVALID, path + " must be a string");
        if (!port.outputs.contains(v)) throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + " \"" + clip((String) v) + "\" is not a port output");
        return (String) v;
    }

    // ---- shared helpers (also used by PortSpec, PolicyReplay, PolicyCli) -------------------------------------------

    @SuppressWarnings("unchecked")
    static Map<String, Object> obj(Object v, String path) throws PolicyRejected {
        if (!(v instanceof Map)) throw new PolicyRejected(PolicyRejected.JSON_INVALID, path + " must be an object");
        return (Map<String, Object>) v;
    }

    @SuppressWarnings("unchecked")
    static List<Object> list(Object v, String path) throws PolicyRejected {
        if (!(v instanceof List)) throw new PolicyRejected(PolicyRejected.JSON_INVALID, path + " must be an array");
        return (List<Object>) v;
    }

    static Object req(Map<String, Object> m, String key, String path) throws PolicyRejected {
        Object v = m.get(key);
        if (v == null) throw new PolicyRejected(PolicyRejected.JSON_INVALID, path + "." + key + " is required");
        return v;
    }

    static String str(Map<String, Object> m, String key, String path) throws PolicyRejected {
        Object v = req(m, key, path);
        if (!(v instanceof String)) throw new PolicyRejected(PolicyRejected.JSON_INVALID, path + "." + key + " must be a string");
        return (String) v;
    }

    static boolean bool(Map<String, Object> m, String key, String path) throws PolicyRejected {
        Object v = req(m, key, path);
        if (!(v instanceof Boolean)) throw new PolicyRejected(PolicyRejected.JSON_INVALID, path + "." + key + " must be true or false");
        return (Boolean) v;
    }

    static long integer(Map<String, Object> m, String key, String path) throws PolicyRejected {
        Object v = req(m, key, path);
        if (!(v instanceof Long)) throw new PolicyRejected(PolicyRejected.JSON_INVALID, path + "." + key + " must be an integer");
        return (Long) v;
    }

    private static long nonNegative(Map<String, Object> m, String key, String path) throws PolicyRejected {
        long v = integer(m, key, path);
        if (v < 0) throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + "." + key + " must not be negative");
        return v;
    }

    /** Refuses any key not in {@code allowed}. */
    static void only(Map<String, Object> m, String path, String... allowed) throws PolicyRejected {
        outer:
        for (String k : m.keySet()) {
            for (String a : allowed) if (a.equals(k)) continue outer;
            throw new PolicyRejected(PolicyRejected.FIELD_UNKNOWN, path + "." + clip(k) + " is not a known field");
        }
    }

    /** Refuses any of {@code keys} that is present (fields that belong to another kind). */
    static void absent(Map<String, Object> m, String path, String... keys) throws PolicyRejected {
        for (String k : keys) {
            if (m.containsKey(k)) throw new PolicyRejected(PolicyRejected.FIELD_UNKNOWN, path + "." + k + " does not belong to this kind");
        }
    }

    /** {@code [A-Za-z][A-Za-z0-9_]{0,63}}. */
    static String name(String s, String path) throws PolicyRejected {
        boolean ok = !s.isEmpty() && s.length() <= MAX_NAME && isAlpha(s.charAt(0));
        for (int i = 1; ok && i < s.length(); i++) {
            char c = s.charAt(i);
            ok = isAlpha(c) || (c >= '0' && c <= '9') || c == '_';
        }
        if (!ok) throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + ": \"" + clip(s) + "\" is not a valid name");
        return s;
    }

    /** Dotted port id: {@code [a-z][a-z0-9-]*} segments joined by {@code .}, at most 96 characters. */
    static String portId(String s, String path) throws PolicyRejected {
        boolean ok = !s.isEmpty() && s.length() <= MAX_ID;
        boolean segStart = true;
        for (int i = 0; ok && i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '.') {
                ok = !segStart;
                segStart = true;
            } else if (segStart) {
                ok = c >= 'a' && c <= 'z';
                segStart = false;
            } else {
                ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-';
            }
        }
        if (!ok || segStart) throw new PolicyRejected(PolicyRejected.ARG_INVALID, path + ": \"" + clip(s) + "\" is not a valid port id");
        return s;
    }

    private static boolean isAlpha(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static boolean isHex64(String s) {
        if (s.length() != 64) return false;
        for (int i = 0; i < 64; i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    static String clip(String s) {
        return s.length() <= 48 ? s : s.substring(0, 48) + "…";
    }

    /** Lower-case hex SHA-256. */
    public static String sha256(byte[] bytes) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder sb = new StringBuilder(64);
            for (byte b : h) {
                sb.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 missing", e);
        }
    }

    static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
