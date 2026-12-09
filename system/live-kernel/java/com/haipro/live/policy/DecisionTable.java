// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.policy;

import java.util.Map;

/**
 * Evaluates a {@code decision} port: ordered rows, first match wins, else the table's {@code default}. A row's
 * {@code if} holds conditions that must all be true; a key is an input name (equality) or an input name with a
 * suffix: {@code Not} (inequality), {@code Below} / {@code AtLeast} (int {@code <} / {@code >=}), {@code In} (one of
 * a list). An input missing from {@code inputs}, or of the wrong Java type ({@link Boolean}, {@link Number},
 * {@link String}), makes its condition false; {@link #decide} never throws for input values.
 */
public final class DecisionTable {
    private final PolicySlot slot;

    public DecisionTable(PolicySlot slot) {
        if (slot.current().decision == null) throw new IllegalArgumentException(slot.port().id + " is not a decision port");
        this.slot = slot;
    }

    public String decide(Map<String, Object> inputs) {
        PolicyTable.Decision d = slot.current().decision;
        rows:
        for (PolicyTable.Row row : d.rows) {
            for (PolicyTable.Cond c : row.conds) {
                if (!holds(c, inputs == null ? null : inputs.get(c.input))) continue rows;
            }
            return row.out;
        }
        return d.fallback;
    }

    private static boolean holds(PolicyTable.Cond c, Object v) {
        if (v == null) return false;
        switch (c.op) {
            case PolicyTable.Cond.EQ: return same(v, c.value);
            case PolicyTable.Cond.NOT: return comparable(v, c.value) && !same(v, c.value);
            case PolicyTable.Cond.BELOW: return isInt(v) && ((Number) v).longValue() < (Long) c.value;
            case PolicyTable.Cond.AT_LEAST: return isInt(v) && ((Number) v).longValue() >= (Long) c.value;
            default:
                for (Object x : c.values) if (same(v, x)) return true;
                return false;
        }
    }

    private static boolean isInt(Object v) {
        return v instanceof Long || v instanceof Integer || v instanceof Short || v instanceof Byte;
    }

    private static boolean comparable(Object v, Object want) {
        return (want instanceof Long && isInt(v)) || (want instanceof Boolean && v instanceof Boolean)
            || (want instanceof String && v instanceof String);
    }

    private static boolean same(Object v, Object want) {
        if (want instanceof Long) return isInt(v) && ((Number) v).longValue() == (Long) want;
        return want.equals(v);
    }
}
