// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.policy;

/**
 * The host side of an {@code fsm} port: performs one op the table asked for. {@code op} is one of the port's op
 * names (the same {@link String} instance every time, so hosts may switch on it or compare by identity);
 * {@code arg} is the op's argument (0 for {@code none} ops, 0/1 for {@code bool}).
 *
 * <p>Called on the dispatching thread while a rule runs. It may call {@link FsmMachine#dispatch} again; that event
 * is queued and handled after the current rule (run-to-completion). An exception thrown here is a kernel fault
 * ({@link FsmMachine#FAULT_OP_THREW}): the remaining ops of the rule still run.
 */
public interface FsmPort {
    void perform(String op, long arg);
}
