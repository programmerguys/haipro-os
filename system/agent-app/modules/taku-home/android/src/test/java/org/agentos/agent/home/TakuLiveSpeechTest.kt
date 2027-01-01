package org.agentos.agent.home

import org.agentos.agent.home.assistant.SpeechFlow
import org.agentos.agent.home.assistant.SpeechText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TakuLiveSpeechTest {
  private class FakeEngine : SpeechFlow.Engine {
    val log = mutableListOf<String>()
    var wake: Long? = null
    override fun connect() { log += "connect" }
    override fun disconnect() { log += "disconnect" }
    override fun probe() { log += "probe" }
    override fun open(language: String, bilingual: Boolean) { log += if (bilingual) "open bilingual" else "open $language" }
    override fun append(index: Long, text: String) { log += "append $index $text" }
    override fun finish() { log += "finish" }
    override fun cancel() { log += "cancel" }
    override fun speaking(active: Boolean) { log += "speaking $active" }
    override fun wake(delayMs: Long?) { wake = delayMs }
    fun take() = log.toList().also { log.clear() }
  }

  private val engine = FakeEngine()
  private val flow = SpeechFlow(false, engine)

  private fun ready() {
    flow.warm()
    flow.connected()
    flow.probed(null)
    engine.take()
  }

  private fun talking(text: String = "好的。") {
    ready()
    assertNull(flow.say(text))
    flow.opened(1.0)
    flow.running()
    assertTrue(flow.speaking)
    engine.take()
  }

  private fun clean(text: String) = SpeechText.of(text)?.text

  @Test fun betweenRepliesAnEngineThatAlsoListensIsFreeAgainAtOnce() {
    val flow = SpeechFlow(true, engine, shared = true)
    flow.warm()
    flow.connected()
    // It is the session's own microphone, which makes way for the reply.
    flow.probed("RESOURCE_BUSY")
    engine.take()
    assertNull(flow.say("好的。"))
    flow.opened(1.0)
    flow.running()
    flow.played(0)
    assertEquals(SpeechFlow.TAIL_MS, engine.wake)
    flow.timeout()
    assertEquals(SpeechFlow.SHARED_LINGER_MS, engine.wake)
    engine.take()
    flow.timeout()
    assertEquals(listOf("finish"), engine.take())
    flow.closed("completed")
    flow.probed("POLICY_DISABLED")
    assertNotNull("the user's switch still counts", flow.say("好的。"))
  }

  // Order of one reply

  @Test fun theMicrophoneIsMutedBeforeTheTextReachesTheEngineAndOnlyAfterTheModelLoaded() {
    ready()
    assertNull(flow.say("好的。"))
    assertEquals(listOf("open zh-CN"), engine.take())
    flow.opened(1.0)
    assertFalse(flow.speaking)
    flow.running()
    assertEquals(listOf("speaking true", "append 0 好的。"), engine.take())
  }

  @Test fun theMicrophoneReturnsAfterTheSpeakerTailAndTheStreamClosesAfterTheLinger() {
    talking()
    flow.played(0)
    assertEquals(SpeechFlow.TAIL_MS, engine.wake)
    assertTrue(flow.speaking)
    flow.timeout()
    assertEquals(listOf("speaking false"), engine.take())
    assertEquals(SpeechFlow.LINGER_MS, engine.wake)
    flow.timeout()
    assertEquals(listOf("finish"), engine.take())
    flow.closed("completed")
    assertEquals(emptyList<String>(), engine.take())
    assertNull(engine.wake)
  }

  @Test fun aQueuedReplyFollowsWithoutOpeningTheMicrophoneInBetween() {
    talking("第一句。")
    assertNull(flow.say("第二句。"))
    flow.played(0)
    assertEquals(listOf("append 1 第二句。"), engine.take())
    flow.played(0)
    assertTrue("a stale event must not end the second reply", flow.speaking)
    flow.played(1)
    flow.timeout()
    assertEquals(listOf("speaking false"), engine.take())
  }

  @Test fun aReplyDuringTheLingerReusesTheLoadedModel() {
    talking()
    flow.played(0)
    flow.timeout()
    engine.take()
    assertNull(flow.say("还有一件事。"))
    assertEquals(listOf("speaking true", "append 1 还有一件事。"), engine.take())
  }

  @Test fun repliesWaitForTheConnectionAndForTheClosingSession() {
    assertNull(flow.say("早。"))
    assertEquals(listOf("connect"), engine.take())
    flow.connected()
    assertEquals(listOf("open zh-CN"), engine.take())
    flow.opened(1.0)
    flow.running()
    flow.played(0)
    flow.timeout()
    flow.timeout()
    engine.take()
    assertNull(flow.say("又来了。"))
    assertEquals(emptyList<String>(), engine.take())
    flow.closed("completed")
    assertEquals(listOf("open zh-CN"), engine.take())
  }

  @Test fun aChineseStreamReadsEnglishButAnEnglishOneIsReplacedForChinese() {
    talking("好的。")
    assertNull(flow.say("Done."))
    flow.played(0)
    assertEquals(listOf("append 1 Done."), engine.take())
    flow.stop()
    flow.closed("canceled")
    engine.take()

    assertNull(flow.say("Done."))
    assertEquals(listOf("open en-US"), engine.take())
    flow.opened(1.0)
    flow.running()
    assertNull(flow.say("好的。"))
    engine.take()
    flow.played(0)
    assertEquals(emptyList<String>(), engine.take())
    flow.timeout()
    assertEquals(listOf("speaking false", "finish"), engine.take())
    flow.closed("completed")
    assertEquals(listOf("open zh-CN"), engine.take())
  }

  // The user must never stay muted

  @Test fun stopSilencesTheEngineAndReturnsTheMicrophoneEvenWithoutAnAnswer() {
    talking()
    assertNull(flow.say("不该再说。"))
    flow.stop()
    assertEquals(listOf("cancel"), engine.take())
    assertEquals(SpeechFlow.TAIL_MS, engine.wake)
    flow.timeout()
    assertEquals(listOf("speaking false"), engine.take())
    flow.closed("canceled")
    assertEquals("the queue was dropped", emptyList<String>(), engine.take())
  }

  @Test fun stopBeforeTheSessionHasAnIdCancelsItOnceItDoes() {
    ready()
    flow.say("好的。")
    flow.stop()
    assertEquals(listOf("open zh-CN"), engine.take())
    flow.opened(1.0)
    assertEquals(listOf("cancel"), engine.take())
    flow.running()
    assertEquals(emptyList<String>(), engine.take())
    flow.closed("canceled")
    assertFalse(flow.speaking)
    assertNull(flow.say("再来。"))
    assertEquals(listOf("open zh-CN"), engine.take())
  }

  @Test fun everyWayASessionCanEndReturnsTheMicrophoneOnce() {
    val endings = mapOf<String, (SpeechFlow) -> Unit>(
      "engine death" to { it.lost() },
      "focus loss" to { it.closed("AUDIO_FOCUS_LOST") },
      "notification stop" to { it.closed("canceled") },
      "playback failure" to { it.closed("PLAYBACK_FAILED") },
      "policy" to { it.closed("POLICY_REVOKED") },
      "refused text" to { it.failed("QUEUE_BACKLOG"); it.timeout() },
      "silent engine" to { it.timeout() },
      "stop, silent engine" to { it.stop(); it.timeout(); it.timeout() },
      "played, silent engine" to { it.played(0); it.timeout(); it.timeout(); it.timeout() },
      "close" to { it.close() },
    )
    for ((name, end) in endings) {
      val engine = FakeEngine()
      val flow = SpeechFlow(false, engine)
      flow.say("好的。")
      flow.connected()
      flow.opened(1.0)
      flow.running()
      assertTrue(name, flow.speaking)
      end(flow)
      assertFalse(name, flow.speaking)
      assertEquals(name, 1, engine.log.count { it == "speaking false" })
    }
  }

  @Test fun theWatchdogOutlastsTheReplyAndFollowsTheSavedSpeed() {
    ready()
    val text = "这是一句不长不短的回答。"
    flow.say(text)
    flow.opened(0.5)
    flow.running()
    val spoken = SpeechText.of(text)!!.estimateMs * 2
    assertTrue(engine.wake!! > spoken)
    assertTrue(engine.wake!! < SpeechFlow.STALL_MS + spoken * 3)
  }

  @Test fun nothingHappensAfterClose() {
    talking()
    flow.close()
    assertEquals(listOf("disconnect", "speaking false"), engine.take())
    assertNull(engine.wake)
    assertNotNull(flow.say("好的。"))
    flow.connected()
    flow.running()
    flow.played(0)
    flow.closed("canceled")
    flow.lost()
    flow.timeout()
    flow.close()
    assertEquals(emptyList<String>(), engine.take())
  }

  // A missing, busy or disabled engine

  @Test fun aBusyEngineIsReportedUntilAProbeFindsItFree() {
    ready()
    assertNull(flow.say("好的。"))
    flow.failed("RESOURCE_BUSY")
    assertFalse(flow.speaking)
    assertEquals(listOf("open zh-CN", "probe"), engine.take())
    flow.probed("RESOURCE_BUSY")
    assertEquals(SpeechFlow.problem("RESOURCE_BUSY"), flow.say("好的。"))
    assertEquals(listOf("probe"), engine.take())
    flow.probed(null)
    assertNull(flow.say("好的。"))
    assertEquals(listOf("open zh-CN"), engine.take())
  }

  @Test fun aDisabledEngineIsKnownBeforeTheFirstReply() {
    flow.warm()
    flow.connected()
    assertEquals(listOf("connect", "probe"), engine.take())
    flow.probed("POLICY_DISABLED")
    assertEquals(SpeechFlow.problem("POLICY_DISABLED"), flow.say("好的。"))
  }

  @Test fun focusLossAndTheUsersOwnStopAreNotFailures() {
    for (reason in listOf("canceled", "AUDIO_FOCUS_LOST")) {
      ready()
      flow.say("好的。")
      flow.opened(1.0)
      flow.running()
      flow.closed(reason)
      engine.take()
      assertNull(reason, flow.say("下一句。"))
      assertEquals(listOf("open zh-CN"), engine.take())
      flow.lost()
    }
  }

  @Test fun aDeadEngineIsReconnectedOnceAndThenOnlyOnDemand() {
    talking()
    flow.lost()
    assertEquals(listOf("disconnect", "speaking false"), engine.take())
    assertEquals(SpeechFlow.RECONNECT_MS, engine.wake)
    flow.timeout()
    assertEquals(listOf("connect"), engine.take())
    flow.lost()
    assertEquals(listOf("disconnect"), engine.take())
    assertNull("no retry loop", engine.wake)
    assertEquals(SpeechFlow.problem("ENGINE_LOST"), flow.say("好的。"))
    assertEquals(listOf("connect"), engine.take())
    flow.connected()
    flow.probed(null)
    assertNull(flow.say("好的。"))
  }

  // Bounds

  @Test fun theQueueIsBoundedByCountAndByLength() {
    talking()
    repeat(SpeechFlow.MAX_WAITING) { assertNull(flow.say("第${it}句。")) }
    assertNotNull(flow.say("太多了。"))
    flow.stop()
    flow.closed("canceled")

    val long = "字".repeat(160) + "。"
    assertNull(flow.say(long))
    assertNotNull("two long replies wait too long", flow.say(long))
  }

  @Test fun aLongReplyIsCutAtASentence() {
    val text = SpeechText.of("这是第一句话。".repeat(60))!!
    assertTrue(text.estimateMs <= SpeechText.MAX_MS)
    assertTrue(text.text.endsWith("。"))
    val words = SpeechText.of("word ".repeat(500))!!
    assertTrue(words.text.length <= 700 && words.text.endsWith("word"))
    assertTrue(SpeechText.of("😀字".repeat(400))!!.estimateMs <= SpeechText.MAX_MS)
  }

  // Text

  @Test fun markupIsNotRead() {
    assertEquals("好的，设置已打开。", clean("**好的**，`设置`已打开。"))
    assertEquals("结果。第一项。第二项。", clean("## 结果\n- 第一项\n- [x] 第二项"))
    assertEquals("看这里。", clean("看[这里](https://example.com/a_b?c=1)。"))
    assertEquals("完成。", clean("完成。\n```kotlin\nval x = 1\n```"))
    assertEquals("名称 电量。手机 百分之四十五。", clean("| 名称 | 电量 |\n|---|---|\n| 手机 | 45% |"))
  }

  @Test fun addressesAndEmojiAreLeftOut() {
    assertEquals("打开了 网页。", clean("打开了 https://example.com/path?q=1 网页。"))
    assertEquals("打开了，请看。", clean("打开了https://example.com/x，请看。"))
    assertEquals("好的，完成了。", clean("好的👍🏽，完成了。"))
    assertEquals("按一键。", clean("按 1️⃣ 键。"))
    assertNull(clean("👍🎉"))
    assertNull(clean("https://example.com"))
    assertNull(clean(" \n "))
  }

  @Test fun numbersAreWrittenTheWayTheChineseVoiceReadsThem() {
    assertEquals("电量还剩百分之四十五。", clean("电量还剩45%。"))
    assertEquals("现在十五点三十分。", clean("现在15:30。"))
    assertEquals("闹钟七点零五分。", clean("闹钟07:05。"))
    assertEquals("会议十点，共一比二比三。", clean("会议10:00，共1:2:3。"))
    assertEquals("今天二十五度，晴。", clean("今天25°C，晴。"))
    assertEquals("共三十五点五元，二十美元，一千二百元。", clean("共¥35.5，$20，￥1,200。"))
    assertEquals("二零二六年十二月十六日见。", clean("2026-12-16见。"))
    assertEquals("设置，网络。", clean("设置 → 网络。"))
    assertEquals("WiFi、蓝牙都开了。", clean("WiFi/蓝牙都开了。"))
  }

  @Test fun englishKeepsItsSymbols() {
    assertEquals("Battery 25%, at 15:30.", clean("Battery 25%, at 15:30."))
    assertEquals("It is 20 degrees.", clean("It is 20°C."))
    assertEquals("snake case is fine.", clean("snake_case is fine."))
  }

  @Test fun theVoiceFollowsTheText() {
    assertEquals("zh-CN", SpeechText.of("已打开 Google Maps。")?.language)
    assertEquals("en-US", SpeechText.of("Opened Google Maps.")?.language)
    assertNull("Kokoro zh+en cannot read it", SpeechText.of("안녕하세요, 열었습니다"))
  }

  @Test fun theBilingualVoiceKeepsOneStreamAcrossLanguages() {
    val flow = SpeechFlow(true, engine)
    flow.warm()
    flow.connected()
    flow.probed(null)
    engine.take()
    assertNull(flow.say("Done, the message is sent."))
    assertEquals(listOf("open bilingual"), engine.take())
    flow.opened(1.0)
    flow.running()
    assertNull(flow.say("好的。"))
    flow.played(0)
    assertEquals(listOf("speaking true", "append 0 Done, the message is sent.", "append 1 好的。"), engine.take())
  }
}
