// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.policy;

import java.util.concurrent.atomic.AtomicLong;

/**
 * The RCU holder of one port's active table. Readers ({@link FsmMachine}, {@link ParamsView}, {@link DecisionTable})
 * do one volatile read per dispatch and keep using that table for the whole dispatch; the writer ({@link PolicyHost})
 * publishes a new immutable entry. A table therefore never changes under a running rule.
 *
 * <p>{@link #fixed} makes a slot that never changes (tests, replay, a host that has not installed
 * {@link PolicyHost}).
 */
public final class PolicySlot {
    public static final String SOURCE_INBOX = "inbox";
    public static final String SOURCE_LAST_GOOD = "last_good";
    public static final String SOURCE_BUILTIN = "builtin";

    /** Callbacks from readers to the host that owns the slot. */
    interface Hooks {
        /** A reader dispatched with {@code table} for the first time (the trial clock starts here). */
        void used(PolicySlot slot, PolicyTable table);
        /** A reader hit a kernel fault while running {@code table}. */
        void fault(PolicySlot slot, PolicyTable table, String code);
    }

    private static final class Entry {
        final PolicyTable current, previous;
        final String source;

        Entry(PolicyTable current, PolicyTable previous, String source) {
            this.current = current;
            this.previous = previous;
            this.source = source;
        }
    }

    private final PortSpec port;
    private volatile Entry entry;
    volatile Hooks hooks;
    final AtomicLong dispatches = new AtomicLong();

    PolicySlot(PortSpec port, PolicyTable table, String source) {
        if (table.port != port && !table.id.equals(port.id)) throw new IllegalArgumentException("table for another port");
        this.port = port;
        this.entry = new Entry(table, null, source);
    }

    /** A slot that always holds {@code table}. */
    public static PolicySlot fixed(PolicyTable table) {
        return new PolicySlot(table.port, table, SOURCE_BUILTIN);
    }

    /** Parses {@code table} against {@code port} and returns a fixed slot for it. */
    public static PolicySlot fixed(PortSpec port, byte[] table) throws PolicyRejected {
        return fixed(PolicyParser.parse(table, port));
    }

    public PortSpec port() {
        return port;
    }

    public PolicyTable current() {
        return entry.current;
    }

    /** The table the current one replaced, kept while the current one is on trial; null otherwise. */
    public PolicyTable previous() {
        return entry.previous;
    }

    /** Where the current table came from: {@code "inbox"}, {@code "last_good"} or {@code "builtin"}. */
    public String source() {
        return entry.source;
    }

    /** Dispatches seen by every reader of this slot. */
    public long dispatches() {
        return dispatches.get();
    }

    void publish(PolicyTable current, PolicyTable previous, String source) {
        entry = new Entry(current, previous, source);
    }

    void used(PolicyTable table) {
        Hooks h = hooks;
        if (h != null) h.used(this, table);
    }

    void fault(PolicyTable table, String code) {
        Hooks h = hooks;
        if (h != null) h.fault(this, table, code);
    }
}
