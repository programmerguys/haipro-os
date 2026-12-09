// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.policy;

/**
 * Sees every dispatch after its ops ran: the hook for a host's frozen invariants (spec §1.8, INV-1/INV-2). Called
 * for unmatched events too ({@code ruleIndex == -1}, {@code opsMask == 0}), so an invariant can check the state
 * after any event. {@code opsMask} has bit {@code i} set when port op {@code i} ran.
 *
 * <p>Runs on the dispatching thread before queued re-entrant events. It may call
 * {@link PolicyHost#reportFault}; an exception thrown here is a kernel fault
 * ({@link FsmMachine#FAULT_OBSERVER_THREW}).
 */
public interface FsmObserver {
    void onTransition(String event, long arg, String before, String after, int ruleIndex, long opsMask);
}
