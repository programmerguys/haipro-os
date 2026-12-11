package org.agentos.agent.bridge.hotbundle

import org.agentos.agent.bridge.hotbundle.EscapeHatchController.Companion.KEYCODE_VOLUME_DOWN
import org.agentos.agent.bridge.hotbundle.EscapeHatchController.Companion.KEYCODE_VOLUME_UP
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EscapeHatchControllerTest {
  private val time = ManualScheduler()
  private val escapes = ArrayList<String>()
  private val unlocks = ArrayList<String>()
  private val hatch = EscapeHatchController(time, { escapes += it }, { unlocks += it })

  private fun press(vararg keys: Int) = keys.forEach { hatch.onKey(it, pressed = true) }
  private fun release(vararg keys: Int) = keys.forEach { hatch.onKey(it, pressed = false) }

  @Test fun bothVolumeKeysHeldThreeSecondsEscapeOnce() {
    press(KEYCODE_VOLUME_UP, KEYCODE_VOLUME_DOWN)
    assertTrue(hatch.armed)
    time.advance(EscapeHatchController.HOLD_MS - 1)
    assertTrue(escapes.isEmpty())
    time.advance(1)
    assertEquals(listOf("keys"), escapes)
    // Still held, with key repeats: no second escape for the same hold.
    repeat(20) { press(KEYCODE_VOLUME_UP, KEYCODE_VOLUME_DOWN); time.advance(100) }
    time.advance(10_000)
    assertEquals(1, escapes.size)
    // A new hold fires again.
    release(KEYCODE_VOLUME_UP, KEYCODE_VOLUME_DOWN)
    press(KEYCODE_VOLUME_DOWN, KEYCODE_VOLUME_UP)
    time.advance(EscapeHatchController.HOLD_MS)
    assertEquals(2, escapes.size)
  }

  @Test fun releasingEitherKeyBeforeThreeSecondsCancels() {
    press(KEYCODE_VOLUME_UP, KEYCODE_VOLUME_DOWN)
    time.advance(2_999)
    release(KEYCODE_VOLUME_DOWN)
    assertFalse(hatch.armed)
    time.advance(10_000)
    assertTrue(escapes.isEmpty())
    // Pressing it again restarts the full 3 s.
    press(KEYCODE_VOLUME_DOWN)
    time.advance(2_999)
    assertTrue(escapes.isEmpty())
    time.advance(1)
    assertEquals(1, escapes.size)
  }

  @Test fun aRepeatDoesNotRestartTheHold() {
    press(KEYCODE_VOLUME_UP, KEYCODE_VOLUME_DOWN)
    time.advance(2_000)
    press(KEYCODE_VOLUME_UP) // auto-repeat
    time.advance(1_000)
    assertEquals(1, escapes.size)
  }

  @Test fun oneKeyAloneOrOtherKeysNeverEscape() {
    press(KEYCODE_VOLUME_UP)
    press(4 /* BACK */, 26 /* POWER */)
    time.advance(60_000)
    assertTrue(escapes.isEmpty())
    assertFalse(hatch.armed)
  }

  @Test fun focusLossForgetsHeldKeys() {
    press(KEYCODE_VOLUME_UP, KEYCODE_VOLUME_DOWN)
    time.advance(1_000)
    hatch.reset() // window lost focus: the key-ups may never arrive
    time.advance(10_000)
    assertTrue(escapes.isEmpty())
    // A stale "down" must not let one key alone fire later.
    press(KEYCODE_VOLUME_DOWN)
    time.advance(10_000)
    assertTrue(escapes.isEmpty())
  }

  @Test fun theDebugBroadcastsEscapeAndUnlock() {
    assertTrue(hatch.onBroadcast(EscapeHatchController.ACTION_ESCAPE_TO_GOLDEN_SHELL))
    assertTrue(hatch.onBroadcast(EscapeHatchController.ACTION_UNLOCK_GOLDEN_SHELL))
    assertFalse(hatch.onBroadcast("android.intent.action.BOOT_COMPLETED"))
    assertFalse(hatch.onBroadcast(null))
    assertEquals(listOf("broadcast"), escapes)
    assertEquals(listOf("broadcast"), unlocks)
    assertEquals("org.agentos.agent.ACTION_ESCAPE_TO_GOLDEN_SHELL", EscapeHatchController.ACTION_ESCAPE_TO_GOLDEN_SHELL)
  }
}
