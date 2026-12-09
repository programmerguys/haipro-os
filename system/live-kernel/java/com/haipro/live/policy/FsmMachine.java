// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.policy;

import java.util.Map;

/**
 * Runs an {@code fsm} table for one port instance. Thread-confined to its caller (the host's UI thread, say): only
 * {@link #dispatch} mutates it, and it reads the slot once per event, so a table swapped in by another thread takes
 * effect at the next event and never in the middle of one.
 *
 * <p>One event: pick up a new table if the slot changed ({@link #refresh}); normalize the argument to the event's
 * type ({@code bool} → 0/1, {@code none} → 0); take the first matching rule of that event, if any; apply its
 * {@code set} and {@code goto} together, then run its {@code do} ops in order; record the trace; tell the observer.
 * Events dispatched re-entrantly from an op or the observer wait in a queue of {@link #QUEUE_CAPACITY} and run
 * after the current event (run-to-completion). A full queue drops the new event and reports
 * {@link #FAULT_QUEUE_OVERFLOW}; the machine is still consistent because nothing was half-applied.
 *
 * <p>A table switch keeps the state if the new table has a state of the same name; otherwise it runs the new
 * table's {@code resetOps} and enters the new table's {@code initial}. Flags are kept by name either way; flags the
 * new table adds start at their default. The new table's {@code resetOps} are used because every op is a port op,
 * so either table's would be safe, and the new table is the one in charge from here on.
 *
 * <p>No allocation on the dispatch path.
 */
public final class FsmMachine {
    public static final int QUEUE_CAPACITY = 16;
    public static final String FAULT_QUEUE_OVERFLOW = "POLICY_QUEUE_OVERFLOW";
    public static final String FAULT_OP_THREW = "POLICY_OP_THREW";
    public static final String FAULT_OBSERVER_THREW = "POLICY_OBSERVER_THREW";

    private final PolicySlot slot;
    private final FsmPort port;
    private final FsmObserver observer;
    private final PolicyTrace trace;
    private final byte[] eventTypes;

    private PolicyTable table;
    private PolicyTable.Fsm fsm;
    private PolicyTable usedTable;
    private int state;
    private long flags;

    private boolean running;
    private final int[] queueEvent = new int[QUEUE_CAPACITY];
    private final long[] queueArg = new long[QUEUE_CAPACITY];
    private int queueHead, queueSize;
    private long faults, dropped;

    public FsmMachine(PolicySlot slot, FsmPort port, FsmObserver observer, PolicyTrace trace) {
        if (slot == null || port == null) throw new IllegalArgumentException("slot and port are required");
        PolicyTable t = slot.current();
        if (t.fsm == null) throw new IllegalArgumentException(t.id + " is a " + t.kind + " table, not fsm");
        this.slot = slot;
        this.port = port;
        this.observer = observer;
        this.trace = trace;
        this.eventTypes = slot.port().eventTypes;
        this.table = t;
        this.fsm = t.fsm;
        this.state = fsm.initial;
        this.flags = fsm.flagDefaults;
    }

    /** Dispatches a port event by name. Names the port does not declare are ignored. */
    public void dispatch(String event, long arg) {
        int e = slot.port().eventIndex(event);
        if (e >= 0) dispatch(e, arg);
    }

    /** Dispatches a port event by index ({@link PortSpec#eventIndex}). Out-of-range indexes are ignored. */
    public void dispatch(int event, long arg) {
        if (event < 0 || event >= eventTypes.length) return;
        if (running) {
            if (queueSize == QUEUE_CAPACITY) {
                dropped++;
                fault(FAULT_QUEUE_OVERFLOW);
                return;
            }
            int tail = (queueHead + queueSize) % QUEUE_CAPACITY;
            queueEvent[tail] = event;
            queueArg[tail] = arg;
            queueSize++;
            return;
        }
        running = true;
        try {
            step(event, arg);
            while (queueSize > 0) {
                int e = queueEvent[queueHead];
                long a = queueArg[queueHead];
                queueHead = (queueHead + 1) % QUEUE_CAPACITY;
                queueSize--;
                step(e, a);
            }
        } finally {
            running = false;
            queueHead = 0;
            queueSize = 0;
        }
    }

    /** Picks up the slot's current table now instead of at the next event (may run {@code resetOps}). */
    public void refresh() {
        if (running) return;
        running = true;
        try {
            PolicyTable t = slot.current();
            if (t != table) migrate(t);
        } finally {
            running = false;
        }
    }

    private void step(int event, long arg) {
        PolicyTable t = slot.current();
        if (t != table) migrate(t);
        if (usedTable != table) {
            usedTable = table;
            slot.used(table);
        }
        byte type = eventTypes[event];
        long a = type == PortSpec.T_BOOL ? (arg != 0 ? 1 : 0) : type == PortSpec.T_NONE ? 0 : (int) arg;
        int before = state;
        PolicyTable.Rule hit = null;
        PolicyTable.Rule[] rules = fsm.byEvent[event];
        for (PolicyTable.Rule r : rules) {
            if (r.matches(state, a, flags)) {
                hit = r;
                break;
            }
        }
        int ruleIndex = -1;
        long opsMask = 0;
        if (hit != null) {
            flags = (flags & ~hit.setMask) | hit.setValue;
            if (hit.setArgMask != 0) flags = a != 0 ? flags | hit.setArgMask : flags & ~hit.setArgMask;
            if (hit.gotoState >= 0) state = hit.gotoState;
            ruleIndex = hit.index;
            opsMask = hit.opsMask;
            perform(hit.ops, hit.opArgs);
        }
        slot.dispatches.incrementAndGet();
        if (trace != null) trace.record(System.nanoTime(), table.seq, event, a, before, state, ruleIndex, opsMask, flags);
        if (observer != null) {
            try {
                observer.onTransition(slot.port().events[event], a, fsm.states[before], fsm.states[state], ruleIndex, opsMask);
            } catch (RuntimeException ex) {
                fault(FAULT_OBSERVER_THREW);
            }
        }
    }

    private void perform(int[] ops, long[] args) {
        String[] names = slot.port().ops;
        boolean threw = false;
        for (int i = 0; i < ops.length; i++) {
            try {
                port.perform(names[ops[i]], args[i]);
            } catch (RuntimeException ex) {
                threw = true;
            }
        }
        if (threw) fault(FAULT_OP_THREW);
    }

    private void migrate(PolicyTable next) {
        PolicyTable.Fsm old = fsm;
        PolicyTable.Fsm nf = next.fsm;
        int before = state;
        long kept = nf.flagDefaults;
        for (int i = 0; i < old.flagNames.length; i++) {
            Integer j = nf.flagIndex.get(old.flagNames[i]);
            if (j == null) continue;
            if ((flags & (1L << i)) != 0) kept |= 1L << j;
            else kept &= ~(1L << j);
        }
        Integer same = nf.stateIndex.get(old.states[state]);
        table = next;
        fsm = nf;
        flags = kept;
        long opsMask = 0;
        if (same != null) {
            state = same;
        } else {
            state = nf.initial;
            opsMask = nf.resetMask;
            perform(nf.resetOps, nf.resetArgs);
        }
        if (trace != null) {
            trace.record(System.nanoTime(), next.seq, PolicyTrace.EVENT_SWITCH, 0, same != null ? state : PolicyTrace.STATE_GONE,
                state, -1, opsMask, flags);
        }
    }

    private void fault(String code) {
        faults++;
        slot.fault(table, code);
    }

    /** Current state name (of the table this machine last ran). */
    public String state() {
        return fsm.states[state];
    }

    /** A flag by name; false if the current table has no such flag. */
    public boolean flag(String name) {
        Integer i = fsm.flagIndex.get(name);
        return i != null && (flags & (1L << i)) != 0;
    }

    public long tableSeq() {
        return table.seq;
    }

    /** The table this machine last ran (the slot may already hold a newer one). */
    public PolicyTable table() {
        return table;
    }

    /** Kernel faults seen by this machine (queue overflow, op or observer exceptions). */
    public long faults() {
        return faults;
    }

    /** Re-entrant events dropped because the queue was full. */
    public long dropped() {
        return dropped;
    }

    /** Raw flag bits in the current table's flag order. */
    long flagBits() {
        return flags;
    }

    /** Replay: start from a recorded state and flags instead of the table's initial ones. */
    void seed(String stateName, Map<String, Boolean> flagValues) {
        Integer s = fsm.stateIndex.get(stateName);
        if (s != null) state = s;
        if (flagValues != null) {
            for (Map.Entry<String, Boolean> e : flagValues.entrySet()) {
                Integer i = fsm.flagIndex.get(e.getKey());
                if (i == null) continue;
                if (Boolean.TRUE.equals(e.getValue())) flags |= 1L << i;
                else flags &= ~(1L << i);
            }
        }
    }
}
