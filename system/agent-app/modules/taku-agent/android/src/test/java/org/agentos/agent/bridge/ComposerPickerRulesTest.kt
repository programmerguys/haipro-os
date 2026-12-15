package org.agentos.agent.bridge

import android.content.Intent
import org.agentos.agent.bridge.ComposerPickerRules.Arrival
import org.agentos.agent.bridge.ComposerPickerRules.Departure
import org.agentos.agent.bridge.ComposerPickerRules.Host
import org.junit.Assert.*
import org.junit.Test

/** The composer picker's trampoline: which host serves a pick, and every way it arrives and leaves. */
class ComposerPickerRulesTest {
  @Test fun onlyAResumedConversationActivityHostsThePickerItself() {
    assertEquals(Host.CONVERSATION, ComposerPickerRules.host(conversationResumed = true))
    // Anything else: the conversation Activity is absent, or stopped behind another window.
    assertEquals(Host.TRAMPOLINE, ComposerPickerRules.host(conversationResumed = false))
  }

  @Test fun aFirstArrivalStartsThePick() {
    assertEquals(Arrival.START, ComposerPickerRules.arrival(closed = false, hostedPending = true, transferring = false, asking = false, launched = false))
  }

  @Test fun aRecreatedTrampolineWaitsForTheParkedResult() {
    assertEquals(Arrival.AWAIT_RESULT, ComposerPickerRules.arrival(closed = false, hostedPending = true, transferring = false, asking = false, launched = true))
    assertEquals(Arrival.AWAIT_PERMISSION, ComposerPickerRules.arrival(closed = false, hostedPending = true, transferring = false, asking = true, launched = false))
  }

  @Test fun aTrampolineWithNothingToServeFinishesAtOnce() {
    // Picker closed (hot cut), no request (finished, timed out, a fresh process), or already attaching.
    assertEquals(Arrival.FINISH, ComposerPickerRules.arrival(closed = true, hostedPending = true, transferring = false, asking = false, launched = false))
    assertEquals(Arrival.FINISH, ComposerPickerRules.arrival(closed = false, hostedPending = false, transferring = false, asking = false, launched = false))
    assertEquals(Arrival.FINISH, ComposerPickerRules.arrival(closed = false, hostedPending = true, transferring = true, asking = false, launched = true))
  }

  @Test fun backOrASwipeAwayCancelsAConfigurationChangeWaits() {
    assertEquals(Departure.CANCEL, ComposerPickerRules.departure(ownsRequest = true, finishing = true, transferring = false))
    assertEquals(Departure.AWAIT_RECREATION, ComposerPickerRules.departure(ownsRequest = true, finishing = false, transferring = false))
  }

  @Test fun leavingWhileAttachingOrWithoutARequestChangesNothing() {
    // The picker finishes the trampoline itself once the selection is in hand.
    assertEquals(Departure.NONE, ComposerPickerRules.departure(ownsRequest = true, finishing = true, transferring = true))
    assertEquals(Departure.NONE, ComposerPickerRules.departure(ownsRequest = false, finishing = true, transferring = false))
    assertEquals(Departure.NONE, ComposerPickerRules.departure(ownsRequest = false, finishing = false, transferring = false))
  }

  @Test fun theTrampolineStartsInATaskOfItsOwnWithoutTouchingAnyOther() {
    val flags = ComposerPickerRules.START_FLAGS
    assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION, flags)
    for (forbidden in listOf(Intent.FLAG_ACTIVITY_CLEAR_TOP, Intent.FLAG_ACTIVITY_REORDER_TO_FRONT, Intent.FLAG_ACTIVITY_CLEAR_TASK,
      Intent.FLAG_ACTIVITY_SINGLE_TOP, Intent.FLAG_ACTIVITY_MULTIPLE_TASK, Intent.FLAG_ACTIVITY_NO_HISTORY, Intent.FLAG_ACTIVITY_BROUGHT_TO_FRONT)) {
      assertEquals("flag 0x${forbidden.toString(16)}", 0, flags and forbidden)
    }
  }

  @Test fun aDroppedStartFailsInsteadOfHoldingThePickerBusy() {
    assertTrue(ComposerPickerRules.ARRIVAL_TIMEOUT_MS in 1_000L..10_000L)
  }
}
