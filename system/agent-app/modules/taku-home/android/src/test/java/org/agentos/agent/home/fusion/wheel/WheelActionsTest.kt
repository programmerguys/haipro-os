// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.wheel

import org.agentos.agent.home.assistant.VoiceGesture
import org.agentos.agent.home.fusion.core.FusionPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** FM-6A local DoD: every key runs exactly one action, and Cancel wins over any key a hold still remembers. */
class WheelActionsTest {
  /** Records what a key did to the hold. */
  private class Recorder(private val said: String = "", private val accepts: Boolean = true) : WheelActions.Host {
    val calls = ArrayList<String>()
    override fun said(): String = said
    override fun sendSaid() { calls += "sendSaid" }
    override fun sendText(text: String): Boolean { calls += "sendText:$text"; return accepts }
    override fun stop() { calls += "stop" }
    override fun hint(text: String) { calls += "hint:$text" }
    /** The calls that end the hold: one release must make exactly one. */
    val endings: List<String> get() = calls.filter { it == "sendSaid" || it == "stop" || it.startsWith("sendText:") }
  }

  private val words = object : WheelActions.Words {
    override fun prompt(item: String): String? = mapOf("summary" to "Summarize this page.", "reply" to "Draft a reply to this.",
      "explain" to "Explain what is on this screen.")[item]
    override val saveUnavailable = "no-save"
    override val translateUnavailable = "no-translate"
    override val sendFailed = "no-send"
  }

  private val layout = WheelLayouts.resolve(WheelWhere("app"), FusionPolicy.builtin())!!
  private fun hold(item: String = "summary", id: String = "gesture-0001") =
    WheelHold(id, layout, RecSlot("summary", item, if (item == "summary") RecSlot.Phase.Default else RecSlot.Phase.Recommended, 0), WheelWhere("app"), 0)

  @Test fun everyKeyHasExactlyOneAction() {
    val slot = hold().slot
    assertEquals(WheelAction.Send(WheelKey.Ask), WheelActions.of(WheelKey.Ask, slot))
    assertEquals(WheelAction.Send(WheelKey.Shot), WheelActions.of(WheelKey.Shot, slot))
    assertEquals(WheelAction.Item("summary"), WheelActions.of(WheelKey.Rec, slot))
    assertEquals(WheelAction.Save, WheelActions.of(WheelKey.Save, slot))
    assertEquals(WheelAction.Translate, WheelActions.of(WheelKey.Translate, slot))
    // The action knows its key, and five keys give five different actions.
    val actions = WheelKey.values().map { WheelActions.of(it, slot) }
    assertEquals(WheelKey.values().toList(), actions.map { it.key })
    assertEquals(5, actions.toSet().size)
  }

  @Test fun everyActionEndsTheHoldExactlyOnce() {
    for (key in WheelKey.values()) for (said in listOf("", "把这篇存一下")) {
      val host = Recorder(said)
      WheelActions.run(WheelActions.of(key, hold().slot), host, words)
      assertEquals("$key said=\"$said\": ${host.calls}", 1, host.endings.size)
    }
  }

  @Test fun askAndShotSendWhatWasSaidAsAPlainReleaseDoes() {
    for (key in listOf(WheelKey.Ask, WheelKey.Shot)) {
      val host = Recorder("这篇讲了什么")
      assertEquals("sent", WheelActions.run(WheelActions.of(key, hold().slot), host, words))
      assertEquals(listOf("sendSaid"), host.calls)
    }
  }

  @Test fun theRecommendedKeyDoesWhatItShowsNow() {
    val silent = Recorder()
    assertEquals("sent", WheelActions.run(WheelActions.of(WheelKey.Rec, hold("summary").slot), silent, words))
    assertEquals(listOf("sendText:Summarize this page."), silent.calls)
    // After a recommendation arrived the key shows, and sends, that item; what was said goes along.
    val spoken = Recorder("  重点讲第二段 ")
    assertEquals("sent", WheelActions.run(WheelActions.of(WheelKey.Rec, hold("reply").slot), spoken, words))
    assertEquals(listOf("sendText:Draft a reply to this.\n重点讲第二段"), spoken.calls)
  }

  @Test fun saveAndTranslateStopTheRecordingSendNothingAndSaySo() {
    val save = Recorder("把这篇存一下")
    assertEquals("stopped", WheelActions.run(WheelAction.Save, save, words))
    assertEquals(listOf("stop", "hint:no-save"), save.calls)
    val translate = Recorder("翻译一下")
    assertEquals("stopped", WheelActions.run(WheelAction.Translate, translate, words))
    assertEquals(listOf("stop", "hint:no-translate"), translate.calls)
  }

  @Test fun aSendTheSessionRefusesAndAnItemWithoutWordsNeverTurnIntoAPlainSend() {
    val refused = Recorder(accepts = false)
    assertEquals("failed", WheelActions.run(WheelAction.Item("summary"), refused, words))
    assertEquals(listOf("sendText:Summarize this page.", "hint:no-send"), refused.calls)
    val unknown = Recorder("说了一句")
    assertEquals("failed", WheelActions.run(WheelAction.Item("schedule"), unknown, words))
    assertEquals(listOf("stop", "hint:no-send"), unknown.calls)
  }

  @Test fun cancelAlwaysWinsOverAKeyTheHoldStillRemembers() {
    val hold = hold()
    for (key in WheelKey.values()) {
      assertNull("$key under Cancel", WheelActions.decide(key.id, hold, hold.gestureId, VoiceGesture.Zone.Cancel))
      assertNull("$key under Keep talking", WheelActions.decide(key.id, hold, hold.gestureId, VoiceGesture.Zone.KeepTalking))
      assertEquals(WheelActions.of(key, hold.slot), WheelActions.decide(key.id, hold, hold.gestureId, VoiceGesture.Zone.None))
    }
  }

  @Test fun aReleaseIsTheWheelsOnlyForItsOwnGesturesKnownKey() {
    val hold = hold()
    assertNull(WheelActions.decide(null, hold, hold.gestureId, VoiceGesture.Zone.None))
    assertNull(WheelActions.decide("save", null, hold.gestureId, VoiceGesture.Zone.None))
    assertNull(WheelActions.decide("save", hold, "gesture-0002", VoiceGesture.Zone.None))
    assertNull(WheelActions.decide("pin", hold, hold.gestureId, VoiceGesture.Zone.None))
    assertNull(WheelActions.decide("", hold, hold.gestureId, VoiceGesture.Zone.None))
    // A key the table left out of this hold's layout is not a key of this hold.
    val four = hold.copy(layout = layout.copy(keys = layout.keys.filter { it != WheelKey.Save }))
    assertNull(WheelActions.decide("save", four, hold.gestureId, VoiceGesture.Zone.None))
  }

  @Test fun theMessageIsTheInstructionThenWhatWasSaidWithinTheSessionsLimit() {
    assertEquals("Summarize this page.", WheelActions.message("Summarize this page.", " \n "))
    assertEquals("总结这一页。\n重点讲第二段", WheelActions.message("总结这一页。", "重点讲第二段\n"))
    val long = WheelActions.message("p", "字".repeat(20_000))
    assertEquals(WheelActions.MAX_TEXT, long.length)
    // Never half a surrogate pair at the cut: "p\n" + 15 997 chars + a pair straddling the limit.
    val straddling = WheelActions.message("p", "字".repeat(WheelActions.MAX_TEXT - 3) + "😀😀")
    assertEquals(WheelActions.MAX_TEXT - 1, straddling.length)
    assertTrue(!Character.isHighSurrogate(straddling.last()))
  }
}
