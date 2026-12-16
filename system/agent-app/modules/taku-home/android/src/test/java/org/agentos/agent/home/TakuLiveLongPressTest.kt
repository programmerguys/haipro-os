package org.agentos.agent.home

import io.github.colonelpanic8.freefall.data.SettingsSnapshot
import io.github.colonelpanic8.freefall.service.LiveCue
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.agentos.agent.home.assistant.AssistantException
import org.agentos.agent.home.assistant.HomeAssistantAccess
import org.agentos.agent.home.assistant.TakuLiveLongPress
import org.agentos.agent.home.assistant.TakuLiveLongPress.Action
import org.agentos.agent.home.assistant.TakuLiveLongPress.Missing
import io.github.colonelpanic8.freefall.data.SpeechVoice
import org.agentos.agent.home.assistant.TakuLiveOptions
import org.agentos.agent.home.assistant.SystemAssistantEntry
import org.agentos.agent.home.assistant.allowsHomeAssistantCall
import org.agentos.agent.home.fusion.core.FusionSnapshot.SideKey
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TakuLiveLongPressTest {
  private val now = 1_000_000L
  private val power = SystemAssistantEntry.POWER_BUTTON_LONG_PRESS

  private fun held(ms: Long, releasedAgo: Long? = null): SideKey {
    val down = now - ms - (releasedAgo ?: 0)
    return SideKey(releasedAgo == null, down, if (releasedAgo == null) 0 else down + ms, 1)
  }

  private fun action(
    enabled: Boolean = true, physical: Boolean = true, usable: Boolean = true, busy: Boolean = false, missing: Missing? = null,
  ) = TakuLiveLongPress.action(enabled, physical, usable, { busy }, { missing })

  // Physical or not

  @Test fun androidsPowerLongPressIsPhysical() {
    assertTrue(TakuLiveLongPress.physical(null, power, null, now))
    assertTrue(TakuLiveLongPress.physical("", power, null, now))
  }

  @Test fun everyOtherNamedEntryIsNot() {
    // 1 gesture, 2 squeeze, 3 voice, 4 search bar, 5 the on-screen Home button, 7 assist button, 8 handle, 9-10 shortcuts.
    for (type in listOf(1, 2, 3, 4, SystemAssistantEntry.PHYSICAL_BUTTON, 7, 8, 9, 10))
      assertFalse("type $type", TakuLiveLongPress.physical(null, type, held(600), now))
    for (trigger in listOf("nav_handle_long_press", "nav_handle_double_tap", "something_new"))
      assertFalse(trigger, TakuLiveLongPress.physical(trigger, power, held(600), now))
  }

  @Test fun anUntypedInvocationNeedsTheKeyItself() {
    for (type in listOf(-1, 0)) {
      assertFalse("cmd voiceinteraction show", TakuLiveLongPress.physical(null, type, null, now))
      assertTrue("still down", TakuLiveLongPress.physical(null, type, held(500), now))
      assertTrue("just let go", TakuLiveLongPress.physical(null, type, held(600, releasedAgo = 300), now))
    }
  }

  @Test fun aTapOrAnOldPressDoesNotVouchForACommand() {
    assertFalse("woke the phone", TakuLiveLongPress.physical(null, -1, held(90, releasedAgo = 200), now))
    assertFalse("just pressed", TakuLiveLongPress.physical(null, -1, held(90), now))
    assertFalse("let go long ago", TakuLiveLongPress.physical(null, -1, held(600, releasedAgo = 1_001), now))
    assertFalse("stuck", TakuLiveLongPress.physical(null, -1, held(SystemAssistantEntry.SIDE_KEY_WINDOW_MS + 1), now))
    assertFalse("future", TakuLiveLongPress.physical(null, -1, SideKey(true, now + 10, 0, 1), now))
    assertFalse("never pressed", TakuLiveLongPress.physical(null, -1, SideKey(false, 0, 0, 0), now))
  }

  // What the press does

  @Test fun withEverythingInPlaceThePressStarts() = assertEquals(Action.START, action())

  @Test fun offUnlocksNothingAndAsksNothing() {
    val result = TakuLiveLongPress.action(enabled = false, physical = true, usable = true,
      voiceBusy = { error("not asked while off") }, missing = { error("not asked while off") })
    assertEquals(Action.ASSISTANT, result)
  }

  @Test fun anInvocationWithoutAPressOrALockedPhoneKeepsTodaysBehaviour() {
    assertEquals(Action.ASSISTANT, action(physical = false))
    assertEquals(Action.ASSISTANT, action(physical = false, missing = Missing.SIGN_IN))
    assertEquals(Action.ASSISTANT, action(usable = false))
  }

  @Test fun aBusyMicrophoneWinsAndSomethingMissingOpensThePanel() {
    assertEquals(Action.BUSY, action(busy = true))
    assertEquals(Action.BUSY, action(busy = true, missing = Missing.SIGN_IN))
    for (missing in Missing.entries) assertEquals(Action.PANEL, action(missing = missing))
  }

  @Test fun theFirstMissingPrerequisiteIsNamed() {
    fun missing(signedIn: Boolean = true, service: Boolean = true, live: Boolean = true, mic: Boolean = true, notices: Boolean = true) =
      TakuLiveLongPress.missing(signedIn, service, live, mic, notices)
    assertNull(missing())
    assertEquals(Missing.SIGN_IN, missing(signedIn = false, service = false, live = false, mic = false, notices = false))
    assertEquals(Missing.SCREEN_SERVICE, missing(service = false, mic = false))
    assertEquals(Missing.LIVE_VOICE, missing(live = false, mic = false))
    assertEquals(Missing.MICROPHONE, missing(mic = false, notices = false))
    assertEquals(Missing.NOTIFICATIONS, missing(notices = false))
    // The panel already has a card for these two.
    assertNull(Missing.SIGN_IN.notice)
    assertNull(Missing.SCREEN_SERVICE.notice)
    for (missing in listOf(Missing.LIVE_VOICE, Missing.MICROPHONE, Missing.NOTIFICATIONS)) assertFalse(missing.notice.isNullOrBlank())
  }

  // Consent

  @Test fun bothSettingsHaveTheirDefaults() {
    val fresh = SettingsSnapshot()
    assertFalse(fresh.longPressStart)
    assertFalse(fresh.longPressConsent)
    assertTrue(fresh.speech)
  }

  @Test fun anAgentCannotTurnItOnBeforeTheUserDid() {
    val fresh = SettingsSnapshot()
    assertNull(fresh.byAgent(true))
    assertEquals(fresh, fresh.byAgent(false))
  }

  @Test fun anAgentMaySwitchItOffAndBackOnUnderTheUsersConsent() {
    val agreed = SettingsSnapshot().byUser(true)
    assertTrue(agreed.longPressStart)
    val off = checkNotNull(agreed.byAgent(false))
    assertFalse(off.longPressStart)
    assertTrue(off.longPressConsent)
    assertEquals(agreed, off.byAgent(true))
  }

  @Test fun turningItOffOnThePhoneWithdrawsTheConsent() {
    val withdrawn = SettingsSnapshot().byUser(true).byUser(false)
    assertEquals(SettingsSnapshot(), withdrawn)
    assertNull(withdrawn.byAgent(true))
  }

  // Agent access

  private fun refused(json: String) =
    assertThrows(AssistantException::class.java) { TakuLiveOptions.parse(JSONObject(json)) }.let { assertEquals(json, "INVALID_ARGUMENT", it.code) }

  @Test fun configureTakesEitherSettingOrBoth() {
    assertEquals(TakuLiveOptions(false, null), TakuLiveOptions.parse(JSONObject("""{"longPressStart":false}""")))
    assertEquals(TakuLiveOptions(null, true), TakuLiveOptions.parse(JSONObject("""{"speech":true}""")))
    assertEquals(TakuLiveOptions(null, null, SpeechVoice.ANDY_LAU), TakuLiveOptions.parse(JSONObject("""{"speechVoice":"ANDY_LAU"}""")))
    assertEquals(TakuLiveOptions(true, false), TakuLiveOptions.parse(JSONObject("""{"longPressStart":true,"speech":false,"content":true}""")))
  }

  @Test fun configureRefusesAnythingElse() {
    for (json in listOf("{}", """{"content":true}""", """{"longPressStart":"true"}""", """{"speech":1}""", """{"speech":null}""",
      """{"speech":true,"longpressstart":true}""", """{"speech":true,"active":true}""",
      """{"speechVoice":"nobody"}""", """{"speechVoice":null}""", """{"speech":true,"fishKey":"entered-in-the-panel-only"}""")) refused(json)
  }

  @Test fun configureNeedsRootAndNoGestureException() {
    val method = "assistant/taku-live-configure"
    assertEquals("taku.root", HomeAssistantAccess.requiredScope(method, JSONObject().put("speech", true)))
    assertFalse(allowsHomeAssistantCall(method, systemGesture = { true }, permitted = { false }))
  }

  // The cue

  @Test fun theCueWaitsForRealSoundFromTheMicrophone() = runTest {
    var signal = false
    launch { delay(500); signal = true }
    assertEquals(LiveCue.Heard.YES, LiveCue.await(live = { true }, signal = { signal }))
    assertTrue(testScheduler.currentTime in 500..600)
  }

  @Test fun aSilentMicrophoneIsReportedAndAnEndedSessionIsNot() = runTest {
    assertEquals(LiveCue.Heard.SILENT, LiveCue.await(live = { true }, signal = { false }))
    var live = true
    launch { delay(200); live = false }
    assertEquals(LiveCue.Heard.GONE, LiveCue.await(live = { live }, signal = { false }))
  }
}
