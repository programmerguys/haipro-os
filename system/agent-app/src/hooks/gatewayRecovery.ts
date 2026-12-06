/**
 * Recovery after the Agent gateway comes back: the Assistant was updated or restarted (its provider
 * calls failed for a while), or the broker restarted (the session stream reports a new broker epoch).
 * The chat then re-reads the conversation, finishes restoring a draft that could not load, and asks
 * again whether an unconfirmed send was delivered, without the user having to find a refresh control.
 * Free of React and native imports.
 */

export interface RecoveryTracker {
  /** A gateway read finished; true when it is the first success after failures (the gateway is back). */
  read(ok: boolean): boolean;
  /** The session stream reports [epoch]; true when it differs from an earlier one (the broker restarted). */
  epoch(epoch: string | undefined): boolean;
}

export function createRecoveryTracker(): RecoveryTracker {
  let failing = false, known = '';
  return {
    read(ok) {
      if (!ok) { failing = true; return false; }
      const recovered = failing;
      failing = false;
      return recovered;
    },
    epoch(epoch) {
      if (!epoch) return false;
      const changed = !!known && known !== epoch;
      known = epoch;
      return changed;
    },
  };
}

export interface RecoveryState {
  /** The open conversation's unconfirmed send, if any. */
  pendingRequestId: string | null;
  /** The saved draft (and with it the pending-send check) failed to load. */
  draftFailed: boolean;
}

export interface RecoveryPlan {
  /** Re-open the conversation: restores the draft, which also re-checks any pending send. */
  reopen: boolean;
  /** Ask the gateway again whether the pending send was delivered. */
  recheckDelivery: boolean;
}

/** What to do once the gateway is back. Re-reading the conversation itself always happens. */
export function recoveryPlan(state: RecoveryState): RecoveryPlan {
  if (state.draftFailed) return {reopen: true, recheckDelivery: false};
  return {reopen: false, recheckDelivery: !!state.pendingRequestId};
}

/** Gateway codes after which a send's fate is unknown and its request stays pending. */
export const UNCONFIRMED_DELIVERY = 'UNKNOWN_DELIVERY';

/**
 * Where a failed send is reported. While its request stays pending, the pending-send card (with
 * Check delivery / Continue editing) is the one place: no banner, no error under the message. A send
 * the gateway refused (or never reached) has no card, so its error shows as before.
 */
export function failurePlacement(failure: {deliveryAttempted: boolean; notSubmitted: boolean}): 'pendingCard' | 'banner' {
  return failure.deliveryAttempted && !failure.notSubmitted ? 'pendingCard' : 'banner';
}

/** Retries of a recovery check that found another action running (it waits for that one). */
export const RECOVERY_RETRY_MS = 1500;
export const RECOVERY_ATTEMPTS = 4;
