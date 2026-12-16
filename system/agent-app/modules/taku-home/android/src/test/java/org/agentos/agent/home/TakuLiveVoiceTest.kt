package org.agentos.agent.home

import org.agentos.agent.home.assistant.AssistantSession
import org.agentos.agent.home.assistant.LiveTalkSnapshot
import org.agentos.agent.home.assistant.VoiceGesture
import org.agentos.agent.home.assistant.VoiceOutcome
import org.agentos.agent.home.assistant.VoicePhase
import org.agentos.agent.home.assistant.VoiceState
import org.agentos.agent.home.assistant.VoiceTarget
import org.agentos.agent.home.assistant.assistantVoiceInUse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TakuLiveVoiceTest {
  private val gesture = VoiceGesture()

  private fun busy(
    live: LiveTalkSnapshot? = null,
    starting: Boolean = false,
    input: VoiceState = VoiceState(),
    chatBusy: Boolean = false,
  ) = assistantVoiceInUse(live, gesture, starting, input, chatBusy)

  @Test fun pendingHoldReservesAudioUntilCancelled() {
    assertFalse(busy())
    assertTrue(gesture.prepare("gesture-01", "system", 100, 100))
    assertTrue(busy())
    assertTrue(gesture.activate("gesture-01"))
    assertTrue(busy())
    gesture.end(cancel = true)
    assertFalse(busy())
  }

  @Test fun deferredStartAndChatAudioReserveTheSlotEvenWithIdleHomeInput() {
    assertTrue(busy(starting = true))
    assertTrue(busy(chatBusy = true))
    assertEquals("VOICE_BUSY", AssistantSession.voiceError("VOICE_BUSY"))
  }

  @Test fun recordingReservesAudioThroughFinalizationButKeepingTheTranscriptDoesNot() {
    for (target in VoiceTarget.entries) {
      val input = VoiceState(operationId = 1L, target = target, phase = VoicePhase.Preparing)
      assertTrue(busy(input = input))
      assertTrue(busy(input = input.copy(phase = VoicePhase.Capturing)))
      assertTrue(busy(input = input.copy(phase = VoicePhase.Finalizing)))
      assertFalse(busy(input = input.copy(phase = VoicePhase.Closed, outcome = VoiceOutcome.Success("draft"))))
    }
  }

  @Test fun liveTalkRetainsOwnershipWhenMutedAndReleasesOnClose() {
    val call = LiveTalkSnapshot("live-1", "thread-1")
    assertTrue(busy(live = call))
    assertTrue(busy(live = call.copy(lifecycle = "active", muted = true)))
    assertFalse(busy(live = call.copy(lifecycle = "closed")))
  }
}
