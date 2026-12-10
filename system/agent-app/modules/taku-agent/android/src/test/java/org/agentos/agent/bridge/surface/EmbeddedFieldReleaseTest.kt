package org.agentos.agent.bridge.surface

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Device regression (Pixel 9, WeType): Home refused the keyboard and the provider only blurred the -1 composer.
 * The keyboard stayed bound to the blurred field, so committed text went in but Backspace (a KEYCODE_DEL key event,
 * routed to the focused view) went nowhere. A release must always detach the keyboard as well.
 */
class EmbeddedFieldReleaseTest {
  private class Window(var focused: Boolean, val throwOnClear: Boolean = false) : EmbeddedFieldRelease.Window {
    val log = ArrayList<String>()
    override fun hasFocusedView() = focused
    override fun clearFocusedView() { log += "clear"; if (throwOnClear) throw IllegalStateException("detached"); focused = false }
    override fun hideSoftInput() { log += "hideIme" }
  }

  @Test fun blurringAFieldAlsoDetachesItsKeyboard() {
    val window = Window(focused = true)
    EmbeddedFieldRelease.release(window)
    assertEquals(listOf("clear", "hideIme"), window.log)
  }

  /** A field blurred earlier (the old provider, or a focus move) may still own the keyboard: detach it anyway. */
  @Test fun aKeyboardLeftOnABlurredFieldIsStillDetached() {
    val window = Window(focused = false)
    EmbeddedFieldRelease.release(window)
    assertEquals(listOf("hideIme"), window.log)
  }

  @Test fun aFailingBlurStillDetachesTheKeyboard() {
    val window = Window(focused = true, throwOnClear = true)
    EmbeddedFieldRelease.release(window)
    assertEquals(listOf("clear", "hideIme"), window.log)
  }
}
