// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.policy;

import java.util.List;
import java.util.Map;

/**
 * One validated, compiled policy table ({@code haipro.policy/1}). Immutable; only {@link PolicyParser} builds one,
 * so holding a {@code PolicyTable} is proof that it passed every check against its {@link PortSpec}.
 *
 * <p>{@link #digest} is the SHA-256 (lower-case hex) of {@link #canonicalBytes()}: the table with its {@code bus}
 * section removed, written canonically. Two tables with the same rules have the same digest whatever their
 * whitespace, key order or bus stamp, which is what the host's quarantine list and duplicate check compare.
 */
public final class PolicyTable {
    public static final String TRIAL_AUTO = "auto";
    public static final String TRIAL_PIN = "pin";
    public static final int DEFAULT_TRIAL_MS = 3000;

    public final String id, kind, digest;
    /** {@code bus.seq}; 0 for a table the bus never stamped (hand-written, built in). */
    public final long seq;
    public final String trialMode;
    public final int trialMs;
    /** {@code bus.atMs} and {@code bus.origin}; 0 and "" when absent. */
    public final long atMs;
    public final String origin;
    /** {@code meta.title}, or "". */
    public final String title;

    final PortSpec port;
    private final byte[] raw;
    private final byte[] canonical;
    final Fsm fsm;
    final Map<String, Object> params;
    final Decision decision;

    PolicyTable(PortSpec port, String kind, String digest, long seq, String trialMode, int trialMs, long atMs,
                String origin, String title, byte[] raw, byte[] canonical, Fsm fsm, Map<String, Object> params,
                Decision decision) {
        this.port = port;
        this.id = port.id;
        this.kind = kind;
        this.digest = digest;
        this.seq = seq;
        this.trialMode = trialMode;
        this.trialMs = trialMs;
        this.atMs = atMs;
        this.origin = origin;
        this.title = title;
        this.raw = raw;
        this.canonical = canonical;
        this.fsm = fsm;
        this.params = params;
        this.decision = decision;
    }

    /** The table without its {@code bus} section, canonically written; the input of {@link #digest}. */
    public byte[] canonicalBytes() {
        return canonical.clone();
    }

    /** The bytes this table was parsed from, bus section included (what a host keeps as {@code .last_good}). */
    public byte[] bytes() {
        return raw.clone();
    }

    public boolean pinned() {
        return TRIAL_PIN.equals(trialMode);
    }

    public PortSpec port() {
        return port;
    }

    /** For {@code fsm} tables: the state names in table order; empty otherwise. */
    public List<String> states() {
        return fsm == null ? java.util.Collections.emptyList()
            : java.util.Collections.unmodifiableList(java.util.Arrays.asList(fsm.states.clone()));
    }

    /** For {@code fsm} tables: the number of rules. */
    public int ruleCount() {
        return fsm == null ? 0 : fsm.rules.length;
    }

    @Override public String toString() {
        return "PolicyTable{" + id + " seq=" + seq + " " + digest.substring(0, 12) + "}";
    }

    /** A compiled FSM. Rules are grouped by event so a dispatch only looks at its own event's rules. */
    static final class Fsm {
        final String[] states;
        final int initial;
        final String[] flagNames;
        final long flagDefaults;
        final int[] resetOps;
        final long[] resetArgs;
        final long resetMask;
        final Rule[] rules;
        final Rule[][] byEvent;
        final Map<String, Integer> stateIndex, flagIndex;

        Fsm(String[] states, int initial, String[] flagNames, long flagDefaults, int[] resetOps, long[] resetArgs,
            long resetMask, Rule[] rules, Rule[][] byEvent, Map<String, Integer> stateIndex, Map<String, Integer> flagIndex) {
            this.states = states; this.initial = initial; this.flagNames = flagNames; this.flagDefaults = flagDefaults;
            this.resetOps = resetOps; this.resetArgs = resetArgs; this.resetMask = resetMask; this.rules = rules;
            this.byEvent = byEvent; this.stateIndex = stateIndex; this.flagIndex = flagIndex;
        }
    }

    /**
     * One rule, compiled to integer tests. A rule matches when the current state's bit is in {@link #stateMask}
     * ({@code state} ∧ ¬{@code stateNot}), the argument test holds and {@code (flags & flagMask) == flagValue}.
     */
    static final class Rule {
        final int index, event;
        final int stateMask;
        final boolean hasArg, hasArgNot;
        final long arg, argNot;
        final long flagMask, flagValue;
        final long setMask, setValue, setArgMask;
        final int gotoState;
        final int[] ops;
        final long[] opArgs;
        final long opsMask;
        final Map<String, Object> source;

        Rule(int index, int event, int stateMask, boolean hasArg, long arg, boolean hasArgNot, long argNot,
             long flagMask, long flagValue, long setMask, long setValue, long setArgMask, int gotoState, int[] ops,
             long[] opArgs, long opsMask, Map<String, Object> source) {
            this.index = index; this.event = event; this.stateMask = stateMask; this.hasArg = hasArg; this.arg = arg;
            this.hasArgNot = hasArgNot; this.argNot = argNot; this.flagMask = flagMask; this.flagValue = flagValue;
            this.setMask = setMask; this.setValue = setValue; this.setArgMask = setArgMask; this.gotoState = gotoState;
            this.ops = ops; this.opArgs = opArgs; this.opsMask = opsMask; this.source = source;
        }

        boolean matches(int state, long a, long flags) {
            return ((stateMask >>> state) & 1) != 0
                && (!hasArg || a == arg)
                && (!hasArgNot || a != argNot)
                && (flags & flagMask) == flagValue;
        }
    }

    /** A compiled decision table: rows in order, first match wins, else {@link #fallback}. */
    static final class Decision {
        final Row[] rows;
        final String fallback;

        Decision(Row[] rows, String fallback) {
            this.rows = rows;
            this.fallback = fallback;
        }
    }

    static final class Row {
        final Cond[] conds;
        final String out;

        Row(Cond[] conds, String out) {
            this.conds = conds;
            this.out = out;
        }
    }

    static final class Cond {
        static final int EQ = 0, NOT = 1, BELOW = 2, AT_LEAST = 3, IN = 4;
        final String input;
        final int op;
        final Object value;
        final List<Object> values;

        Cond(String input, int op, Object value, List<Object> values) {
            this.input = input; this.op = op; this.value = value; this.values = values;
        }
    }
}
