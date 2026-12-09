// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.policy;

/**
 * Reads a {@code params} port. Each call does one volatile read of the slot, so a value read after a table swap
 * is the new one; read a value once per frame or gesture if several reads must agree. Keys the table leaves out
 * read as the port's default. Asking for a key the port does not declare, or with the wrong type, is a programming
 * error ({@link IllegalArgumentException}); a table can never cause one, because the parser already checked it.
 */
public final class ParamsView {
    private final PolicySlot slot;

    public ParamsView(PolicySlot slot) {
        if (slot.current().params == null) throw new IllegalArgumentException(slot.port().id + " is not a params port");
        this.slot = slot;
    }

    public double number(String key) {
        Object v = value(key);
        if (!(v instanceof Number)) throw new IllegalArgumentException(key + " is not a number");
        return ((Number) v).doubleValue();
    }

    public boolean bool(String key) {
        Object v = value(key);
        if (!(v instanceof Boolean)) throw new IllegalArgumentException(key + " is not a bool");
        return (Boolean) v;
    }

    public String text(String key) {
        Object v = value(key);
        if (!(v instanceof String)) throw new IllegalArgumentException(key + " is not a string");
        return (String) v;
    }

    /** Sequence number of the table the values come from. */
    public long tableSeq() {
        return slot.current().seq;
    }

    private Object value(String key) {
        Object v = slot.current().params.get(key);
        if (v == null) throw new IllegalArgumentException(slot.port().id + " has no parameter " + key);
        return v;
    }
}
