package org.agentos.agent.home

import io.github.colonelpanic8.freefall.data.SettingsSnapshot
import io.github.colonelpanic8.freefall.data.SpeechVoice
import io.github.colonelpanic8.freefall.ui.speechVoiceStatus
import org.agentos.agent.home.assistant.SpeechFlow
import org.agentos.agent.home.assistant.SpeechText
import org.agentos.agent.home.assistant.SpeechTracks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which voice reads what: the online one, the bilingual local one, or the Engine's other local ones. */
class TakuLiveSpeechTracksTest {
  private val log = mutableListOf<String>()
  private val problems = mutableListOf<String?>()
  private var time = 100_000L

  private val engine = object : SpeechFlow.Engine {
    override fun connect() = Unit
    override fun disconnect() { log += "engine gone" }
    override fun probe() = Unit
    override fun open(language: String, bilingual: Boolean) { log += if (bilingual) "open matcha" else "open kokoro" }
    override fun append(index: Long, text: String) { log += "local $text" }
    override fun finish() = Unit
    override fun cancel() { log += "local cancel" }
    override fun speaking(active: Boolean) = tracks.localSpeaking(active)
    override fun wake(delayMs: Long?) = Unit
  }
  private val online = object : SpeechTracks.Online {
    override var account = 1L
    override fun start(text: String) { log += "online $text" }
    override fun stop() { log += "online stop" }
  }
  private val flow = SpeechFlow(true, engine)
  private val tracks: SpeechTracks = SpeechTracks(online, flow, { time }, { log += if (it) "muted" else "listening" }, { problems += it })

  init {
    flow.warm()
    flow.connected()
    flow.probed(null)
  }

  private fun take() = log.toList().also { log.clear() }

  /** The Engine loads its model and starts to read. */
  private fun loaded() {
    flow.opened(1.0)
    flow.running()
  }

  /** The local voice has read [count] replies to the end and closed its session. */
  private fun localDone(count: Int = 1) {
    repeat(count) { flow.played(it.toLong()) }
    flow.timeout()
    flow.timeout()
    flow.closed("completed")
  }

  private fun fail(reason: String, playedMs: Long = 0, account: Boolean = false) =
    tracks.ended(SpeechTracks.End.Failed(reason, playedMs, account))

  @Test fun withoutAKeyOrANetworkThePhoneReadsAndNothingGoesOnline() {
    online.account = 0
    assertNull(tracks.say("好的。"))
    loaded()
    assertEquals(listOf("open matcha", "muted", "local 好的。"), take())
    assertEquals("no key is not a problem worth reporting", emptyList<String?>(), problems)
  }

  @Test fun onlineRepliesPlayOneAfterTheOther() {
    assertNull(tracks.say("第一句。"))
    assertNull(tracks.say("第二句。"))
    assertEquals(listOf("online 第一句。"), take())
    tracks.ended(SpeechTracks.End.Played)
    assertEquals(listOf("online 第二句。"), take())
    tracks.ended(SpeechTracks.End.Played)
    assertEquals(emptyList<String>(), take())
    assertEquals(listOf(null, null), problems)
  }

  @Test fun everyFailureHandsTheReplyAndTheWaitingOnesToThePhoneInOrder() {
    for (reason in listOf("NO_CONNECTION", "TIMEOUT", "HTTP_429", "HTTP_500", "NOT_AUDIO", "EMPTY", "PLAYBACK_FAILED")) {
      assertNull(tracks.say("第一句。"))
      assertNull(tracks.say("第二句。"))
      fail(reason)
      loaded()
      assertEquals(reason, listOf("online 第一句。", "open matcha", "muted", "local 第一句。"), take())
      flow.played(0)
      assertEquals(reason, listOf("local 第二句。"), take())
      flow.played(1)
      flow.timeout()
      flow.timeout()
      flow.closed("completed")
      assertEquals(reason, problems.last())
      assertEquals(listOf("listening"), take())
      time += SpeechTracks.RETRY_MS
    }
  }

  @Test fun aReplyThatBrokeOffGoesOnAtTheClauseThatWasCut() {
    assertNull(tracks.say("会议改到周五下午三点，地点在二楼会议室。需要我提醒你吗？"))
    fail("STREAM_BROKEN", playedMs = 5_000)
    loaded()
    assertEquals("local 地点在二楼会议室。需要我提醒你吗？", take().last())
  }

  @Test fun aReplyThatWasHeardToTheEndIsNotReadAgain() {
    assertNull(tracks.say("好的。"))
    fail("STREAM_BROKEN", playedMs = 2_000)
    assertEquals(listOf("online 好的。"), take())
  }

  @Test fun afterAFailureTheNextRepliesDoNotWaitForTheSameTimeout() {
    assertNull(tracks.say("第一句。"))
    fail("TIMEOUT")
    loaded()
    localDone()
    take()
    time += SpeechTracks.RETRY_MS - 1
    assertNull(tracks.say("第二句。"))
    loaded()
    assertTrue("still local", take().contains("local 第二句。"))
    localDone()
    take()
    time += 1
    assertNull(tracks.say("第三句。"))
    assertEquals(listOf("online 第三句。"), take())
    tracks.ended(SpeechTracks.End.Played)
    assertNull("the settings page must stop showing the old failure", problems.last())
  }

  @Test fun aRefusedKeyIsNotTriedAgainUntilAnotherOneIsSaved() {
    assertNull(tracks.say("第一句。"))
    fail("HTTP_402", account = true)
    loaded()
    localDone()
    take()
    time += SpeechTracks.RETRY_MS * 100
    assertNull(tracks.say("第二句。"))
    loaded()
    assertTrue(take().contains("local 第二句。"))
    localDone()
    take()
    online.account = 2
    assertNull(tracks.say("第三句。"))
    assertEquals(listOf("online 第三句。"), take())
  }

  @Test fun aKeyThatTheFirstCheckFoundInvalidIsNeverUsedForAReply() {
    tracks.refused(1)
    assertNull(tracks.say("好的。"))
    loaded()
    assertEquals(listOf("open matcha", "muted", "local 好的。"), take())
    assertEquals(listOf<String?>("HTTP_401"), problems)
  }

  @Test fun anotherAppTakingTheSpeakerEndsTheRepliesInsteadOfMovingThem() {
    assertNull(tracks.say("第一句。"))
    assertNull(tracks.say("第二句。"))
    tracks.ended(SpeechTracks.End.Interrupted)
    assertEquals(listOf("online 第一句。"), take())
  }

  @Test fun theUserTalkingOverAReplyEndsItAndIsHeardAtOnce() {
    assertNull(tracks.say("第一句。"))
    assertNull(tracks.say("第二句。"))
    tracks.onlineSpeaking(true)
    take()
    assertTrue(tracks.interrupt())
    assertEquals(listOf("online stop", "listening"), take())
    // The old track reports its silence late, and the next reply must still mute.
    tracks.onlineSpeaking(false)
    assertNull(tracks.say("第三句。"))
    tracks.onlineSpeaking(true)
    assertEquals(listOf("online 第三句。", "muted"), take())
  }

  @Test fun thePhonesOwnVoiceFinishesEveryReplyBeforeTheNext() {
    online.account = 0
    assertNull(tracks.say("第一句。"))
    assertNull(tracks.say("第二句。"))
    loaded()
    assertEquals(listOf("open matcha", "muted", "local 第一句。"), take())
    assertFalse("its echo sounds like the user", tracks.interrupt())
    assertEquals(emptyList<String>(), take())
    flow.played(0)
    assertEquals(listOf("local 第二句。"), take())
    flow.played(1)
    flow.timeout()
    assertEquals(listOf("listening"), take())
  }

  @Test fun thePhonesOwnVoiceIsNotInterruptedAfterItTookOverEither() {
    assertNull(tracks.say("第一句。"))
    tracks.onlineSpeaking(true)
    fail("STREAM_BROKEN")
    loaded()
    assertFalse(tracks.interrupt())
    tracks.onlineSpeaking(false)
    assertFalse(tracks.interrupt())
    assertEquals(listOf("online 第一句。", "muted", "open matcha", "local 第一句。"), take())
  }

  @Test fun theMicrophoneStaysMutedWhileOneVoiceFollowsTheOther() {
    tracks.onlineSpeaking(true)
    tracks.localSpeaking(true)
    tracks.onlineSpeaking(false)
    assertEquals(listOf("muted"), take())
    tracks.localSpeaking(false)
    assertEquals(listOf("listening"), take())
  }

  @Test fun switchingVoiceFeaturesOffSilencesTheOnlineVoice() {
    assertNull(tracks.say("第一句。"))
    take()
    flow.probed("POLICY_DISABLED")
    tracks.checked()
    assertEquals(listOf("online stop"), take())
    assertNotNull(tracks.say("第二句。"))
    assertEquals(emptyList<String>(), take())
  }

  @Test fun aMissingLocalModelDoesNotSilenceTheOnlineVoice() {
    flow.probed("MODEL_MISSING")
    assertNull(tracks.say("好的。"))
    tracks.checked()
    assertEquals(listOf("online 好的。"), take())
  }

  @Test fun kokoroReadsWhatMatchaCannot() {
    for (reason in listOf("SYNTHESIS_FAILED", "MODEL_MISSING", "UNSUPPORTED_VOICE")) {
      val flow = SpeechFlow(true, engine)
      flow.warm()
      flow.connected()
      flow.probed(null)
      flow.resume(listOf(SpeechText.of("第一句。")!!, SpeechText.of("第二句。")!!))
      flow.opened(1.0)
      flow.running()
      take()
      flow.closed(reason)
      flow.opened(1.0)
      flow.running()
      flow.played(0)
      assertEquals(reason, listOf("open kokoro", "local 第一句。", "local 第二句。"), take().filter { it != "muted" && it != "listening" })
    }
  }

  @Test fun kokoroTakesOverWhenMatchaBringsTheEngineDown() {
    online.account = 0
    assertNull(tracks.say("好的。"))
    loaded()
    take()
    flow.lost()
    assertEquals(listOf("engine gone", "listening"), take())
    flow.timeout()
    flow.connected()
    loaded()
    assertEquals(listOf("open kokoro", "muted", "local 好的。"), take())
  }

  @Test fun aFailureOfEveryVoiceIsReportedInsteadOfLooping() {
    assertNull(tracks.say("好的。"))
    fail("HTTP_500")
    flow.closed("SYNTHESIS_FAILED")
    flow.closed("SYNTHESIS_FAILED")
    assertEquals(listOf("online 好的。", "open matcha", "open kokoro"), take())
    assertNotNull("the model hears about it and can draw the answer", tracks.say("再说一次。"))
  }

  @Test fun theSettingsPageSaysWhichVoiceReadsAndWhy() {
    val phone = SettingsSnapshot(fishKeySavedAt = 1)
    assertEquals("a saved key alone sends nothing online", SpeechVoice.PHONE, phone.speechVoice)
    assertTrue(speechVoiceStatus(phone).contains("不联网"))
    assertEquals(1.2f, phone.speechSpeed)
    val none = SettingsSnapshot(speechVoice = SpeechVoice.STUDENT)
    assertTrue(speechVoiceStatus(none).contains("还没有"))
    assertTrue(speechVoiceStatus(none.copy(fishKeySavedAt = 1)).contains("发送给 Fish Audio"))
    assertTrue(speechVoiceStatus(none.copy(fishKeySavedAt = 1, fishProblem = "HTTP_402")).contains("余额不足"))
    assertEquals("5c353fdb312f4888836a9a5680099ef0", SpeechVoice.STUDENT.fishId)
  }
}
