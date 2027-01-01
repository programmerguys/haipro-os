package org.agentos.agent.home

import org.agentos.agent.home.assistant.HearingFlow
import org.agentos.agent.live.skydive.Ears
import org.junit.Assert.assertEquals
import org.junit.Test

class TakuLiveEarsTest {
  private var clock = 0L
  private var wakeAt: Long? = null
  private var speaking = false
  private val log = mutableListOf<String>()
  private val flow = HearingFlow(
    object : HearingFlow.Engine {
      override fun connect() { log += "connect" }
      override fun disconnect() { log += "disconnect" }
      override fun open() { log += "open" }
      override fun cancel() { log += "cancel" }
      override fun rested() { log += "rested" }
      override fun wake(delayMs: Long?) { wakeAt = delayMs?.let { clock + it } }
    },
    object : Ears.Listener {
      override fun started() { log += "started" }
      override fun said(text: String, silentFor: Long) { log += "said $text $silentFor" }
      override fun dropped() { log += "dropped" }
      override fun failed(broken: Boolean) { log += "failed $broken" }
      override fun level(loudness: Float) = Unit
    },
    { speaking },
    { clock },
  )

  private fun take() = log.toList().also { log.clear() }

  /** Lets the timer ring as often as it wants to. */
  private fun pass(ms: Long) {
    val end = clock + ms
    while (true) {
      val at = wakeAt?.takeIf { it <= end } ?: break
      clock = at
      wakeAt = null
      flow.timeout()
    }
    clock = end
  }

  private fun opened() {
    flow.opened()
    flow.running()
  }

  private fun hearing() {
    flow.listen(true)
    flow.connected()
    opened()
    assertEquals(listOf("connect", "open"), take())
  }

  @Test fun aSentenceIsAnnouncedAndThenPassedOnAfterAPause() {
    hearing()
    flow.heard("打开", false)
    assertEquals(listOf("started"), take())
    flow.heard("打开设置", false)
    pass(1_000)
    flow.heard("打开设置", true)
    pass(HearingFlow.PAUSE_MS - 1)
    assertEquals(emptyList<String>(), take())
    pass(1)
    assertEquals(listOf("said 打开设置 ${HearingFlow.ENDPOINT_MS + HearingFlow.PAUSE_MS}"), take())
    pass(60_000)
    assertEquals(emptyList<String>(), take())
  }

  @Test fun whoPausesInTheMiddleIsHeardToTheEnd() {
    hearing()
    flow.heard("打开设置", true)
    pass(300)
    flow.heard("然后", false)
    pass(2_000)
    flow.heard("然后进入电池", true)
    pass(HearingFlow.PAUSE_MS)
    assertEquals(listOf("started", "said 打开设置然后进入电池 ${HearingFlow.ENDPOINT_MS + HearingFlow.PAUSE_MS}"), take())
  }

  @Test fun noisesAreNoRequests() {
    hearing()
    flow.heard("嗯", false)
    flow.heard("嗯啊", true)
    flow.heard("打", false)
    flow.heard("。", true)
    pass(30_000)
    assertEquals(emptyList<String>(), take())
    flow.heard("停", true)
    pass(HearingFlow.PAUSE_MS)
    assertEquals("one syllable can be one", listOf("started", "said 停 ${HearingFlow.ENDPOINT_MS + HearingFlow.PAUSE_MS}"), take())
  }

  @Test fun whatTurnsOutToBeNothingIsTakenBack() {
    hearing()
    flow.heard("那个", false)
    flow.heard("嗯", true)
    pass(HearingFlow.PAUSE_MS)
    assertEquals(listOf("started", "dropped"), take())
  }

  @Test fun theMicrophoneIsClosedWhenItIsTurnedOff() {
    hearing()
    flow.heard("打开设置", true)
    flow.listen(false)
    assertEquals("what was complete counts", listOf("started", "said 打开设置 450", "cancel"), take())
    flow.heard("再见", true)
    flow.closed("canceled")
    pass(60_000)
    assertEquals(listOf("rested"), take())
    flow.listen(true)
    assertEquals(listOf("open"), take())
  }

  @Test fun turnedOffBeforeItWasOpen() {
    flow.listen(true)
    flow.connected()
    flow.listen(false)
    assertEquals(listOf("connect", "open"), take())
    flow.opened()
    assertEquals(listOf("cancel"), take())
    flow.closed("canceled")
    assertEquals(listOf("rested"), take())
  }

  @Test fun theVoiceGetsTheEngineAndGivesItBack() {
    hearing()
    flow.rest()
    assertEquals(listOf("cancel"), take())
    flow.closed("canceled")
    assertEquals(listOf("rested"), take())
    pass(600)
    speaking = true
    pass(20_000)
    assertEquals("nobody listens to the phone itself", emptyList<String>(), take())
    speaking = false
    pass(HearingFlow.LOOK_MS)
    assertEquals(listOf("open"), take())
    // The voice lets go a moment later.
    flow.failed("RESOURCE_BUSY")
    pass(HearingFlow.RETRY_MS)
    opened()
    assertEquals(listOf("open"), take())
  }

  @Test fun aReplyThatNeverSoundsDoesNotDeafen() {
    hearing()
    flow.rest()
    flow.closed("canceled")
    take()
    pass(HearingFlow.SPEAKS_WITHIN_MS + HearingFlow.LOOK_MS)
    assertEquals(listOf("open"), take())
  }

  @Test fun theVoiceNeverWaitsForNothing() {
    flow.rest()
    assertEquals(listOf("rested"), take())
    flow.close()
    flow.rest()
    assertEquals(listOf("disconnect", "rested", "rested"), take())
  }

  @Test fun itDoesNotBeginWhileThePhoneSpeaks() {
    speaking = true
    flow.listen(true)
    pass(2_000)
    assertEquals(listOf("rested"), take())
    speaking = false
    pass(HearingFlow.LOOK_MS)
    assertEquals(listOf("connect"), take())
  }

  @Test fun aShortBusyTimeIsNotReportedAndALongOneIs() {
    flow.listen(true)
    flow.connected()
    take()
    repeat(3) {
      flow.failed("RESOURCE_BUSY")
      pass(HearingFlow.RETRY_MS)
    }
    assertEquals(listOf("open", "open", "open"), take())
    pass(HearingFlow.PATIENCE_MS)
    flow.failed("RESOURCE_BUSY")
    assertEquals(listOf("failed true"), take())
    // The session turns it off then, and on again when it may work.
    flow.listen(false)
    pass(HearingFlow.REPAIR_MS)
    assertEquals(listOf("failed false"), take())
    flow.listen(true)
    opened()
    assertEquals(listOf("open"), take())
  }

  @Test fun aMissingModelIsReportedAtOnce() {
    flow.listen(true)
    flow.connected()
    flow.failed("MODEL_MISSING")
    assertEquals(listOf("connect", "open", "failed true"), take())
  }

  @Test fun theEngineMayDie() {
    hearing()
    flow.heard("打开", false)
    flow.lost()
    assertEquals(listOf("started", "disconnect", "rested", "dropped"), take())
    pass(HearingFlow.RETRY_MS)
    flow.connected()
    opened()
    assertEquals(listOf("connect", "open"), take())
  }

  @Test fun anEngineThatDoesNotAnswerIsConnectedAgain() {
    flow.listen(true)
    flow.connected()
    take()
    pass(HearingFlow.OPEN_MS)
    assertEquals(listOf("disconnect", "rested"), take())
    pass(HearingFlow.RETRY_MS)
    assertEquals(listOf("connect"), take())
  }
}
