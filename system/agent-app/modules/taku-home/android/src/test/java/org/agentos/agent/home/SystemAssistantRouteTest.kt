package org.agentos.agent.home

import org.agentos.agent.home.assistant.SystemAssistantEntry
import org.agentos.agent.home.assistant.SystemAssistantEntry.Route
import org.agentos.agent.home.assistant.allowsHomeAssistantCall
import org.agentos.agent.home.assistant.AssistantException
import org.agentos.agent.home.assistant.menuHoldCanOpen
import org.agentos.agent.home.assistant.requireEmptyDiagnosticArgs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class SystemAssistantRouteTest {
  @Test fun quickstepAndAppsWithTakuControlCanDeliverGestures() {
    assertTrue(allowsHomeAssistantCall("gesture/event", { true }, { false }))
    assertTrue(allowsHomeAssistantCall("gesture/event", { false }, { true }))
    assertFalse(allowsHomeAssistantCall("gesture/event", { false }, { false }))
    assertFalse(allowsHomeAssistantCall("assistant/get", { true }, { false }))
    assertTrue(allowsHomeAssistantCall("assistant/get", { false }, { true }))
  }

  @Test fun targetDiagnosticsRequireTrustedIdentityAndCannotUseTheGestureException() {
    for (method in listOf("livecap/targets", "livecap/runtime")) {
      assertFalse(allowsHomeAssistantCall(method, { true }, { true }))
      assertFalse(allowsHomeAssistantCall(method, { true }, { false }, { true }))
      assertFalse(allowsHomeAssistantCall(method, { false }, { true }, { false }))
      assertTrue(allowsHomeAssistantCall(method, { false }, { true }, { true }))
    }
  }

  @Test fun runtimeDiagnosticsRejectExtrasAndTrailingArguments() {
    for (arg in listOf(null, "", "{}", " { \t }\n")) requireEmptyDiagnosticArgs("livecap/runtime", arg, false)
    for ((arg, extras) in listOf("{}" to true, "[]" to false, "{} {}" to false, """{"id":null}""" to false)) {
      val error = assertThrows(AssistantException::class.java) { requireEmptyDiagnosticArgs("livecap/runtime", arg, extras) }
      assertEquals("INVALID_ARGUMENT", error.code)
    }
  }

  @Test fun menuHoldDoesNotRequireInvocationAuthorization() {
    assertTrue(menuHoldCanOpen(held = true, locked = false))
    assertFalse(menuHoldCanOpen(held = false, locked = false))
    assertFalse(menuHoldCanOpen(held = true, locked = true))
  }

  @Test fun powerKeyOpensTextOverlayInPlace() {
    // Long-press power / invocation_type 6 carries no navigation-handle trigger.
    val route = SystemAssistantEntry.routeFor(null)
    assertEquals(Route.Hardware, route)
    assertEquals("text", route.mode)
    assertFalse("hardware entry is not a held gesture", route.navGesture)
    assertEquals(Route.Hardware, SystemAssistantEntry.routeFor(""))
    assertEquals(Route.Hardware, SystemAssistantEntry.routeFor("unknown_trigger"))
  }

  @Test fun navigationHandleGesturesKeepTheirModes() {
    val hold = SystemAssistantEntry.routeFor("nav_handle_long_press")
    assertEquals(Route.NavHold, hold)
    assertEquals("voice", hold.mode)
    assertTrue(hold.navGesture)
    val tap = SystemAssistantEntry.routeFor("nav_handle_double_tap")
    assertEquals(Route.NavDoubleTap, tap)
    assertEquals("text", tap.mode)
    assertTrue(tap.navGesture)
  }

  @Test fun onlyThePowerKeyArmsTheFirstMessageScreenshot() {
    val power = SystemAssistantEntry.POWER_BUTTON_LONG_PRESS
    assertTrue(SystemAssistantEntry.autoScreenshot(null, power))
    assertTrue(SystemAssistantEntry.autoScreenshot("", power))
    // `cmd voiceinteraction show`, Agent and unknown launches open the same overlay without it.
    assertFalse(SystemAssistantEntry.autoScreenshot(null, -1))
    assertFalse(SystemAssistantEntry.autoScreenshot(null, 0))
    assertFalse(SystemAssistantEntry.autoScreenshot("something_new", power))
    // Navigation-handle gestures report INVOCATION_TYPE_GESTURE (1) with their trigger.
    assertFalse(SystemAssistantEntry.autoScreenshot("nav_handle_long_press", 1))
    assertFalse(SystemAssistantEntry.autoScreenshot("nav_handle_double_tap", 1))
    assertFalse(SystemAssistantEntry.autoScreenshot("nav_handle_long_press", power))
    assertFalse(SystemAssistantEntry.autoScreenshot("nav_handle_double_tap", power))
  }

  @Test fun aPhysicalSideKeyPressArmsItWhenTheSystemNamesNoInvocationType() {
    val now = 1_000_000L
    // A dedicated assistant key (INVOCATION_TYPE_PHYSICAL_BUTTON) is a physical press too.
    assertTrue(SystemAssistantEntry.autoScreenshot(null, SystemAssistantEntry.PHYSICAL_BUTTON))
    // Some builds pass no invocation type for the side key's long press: FM-2's broker saw the key go down.
    assertTrue(SystemAssistantEntry.autoScreenshot(null, -1, sideKeyDownAt = now - 600, nowWall = now))
    assertTrue(SystemAssistantEntry.autoScreenshot(null, -1, sideKeyDownAt = now - SystemAssistantEntry.SIDE_KEY_WINDOW_MS, nowWall = now))
    // A press long before, a future stamp, or no broker reading: no key, no screenshot.
    assertFalse(SystemAssistantEntry.autoScreenshot(null, -1, sideKeyDownAt = now - SystemAssistantEntry.SIDE_KEY_WINDOW_MS - 1, nowWall = now))
    assertFalse(SystemAssistantEntry.autoScreenshot(null, -1, sideKeyDownAt = now + 10, nowWall = now))
    assertFalse(SystemAssistantEntry.autoScreenshot(null, -1, sideKeyDownAt = null, nowWall = now))
    assertFalse(SystemAssistantEntry.autoScreenshot(null, -1, sideKeyDownAt = 0, nowWall = now))
    // A navigation gesture never does, whatever the key did.
    assertFalse(SystemAssistantEntry.autoScreenshot("nav_handle_long_press", 1, sideKeyDownAt = now - 600, nowWall = now))
  }
}
