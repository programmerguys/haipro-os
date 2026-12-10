package org.agentos.agent.home.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The wake moment's context on Home's side (InvocationContext): the app the user was in, latched before the overlay
 * opens and never Taku's own window; the silent fallback capture only with evidence the window is not protected;
 * what Home reports so the gateway keeps no image from a protected screen. Pixel 9 bug: browsing Xiaohongshu, a
 * side-key wake reached the model as `foreground: "Taku Agent"` with no screenshot.
 */
class InvocationContextTest {
  private val xhs = "com.xingin.xhs/.index.v2.IndexActivityV2"
  private val overlay = "org.agentos.agent/.home.assistant.AssistantOverlayActivity"

  @Test fun theForegroundIsTheFirstAppThatIsNotTaku() {
    assertEquals(xhs, InvocationContext.foreground(listOf(xhs)))
    // A second invocation over the open overlay: Android lists the overlay first; the app under it is the answer.
    assertEquals(xhs, InvocationContext.foreground(listOf(overlay, xhs)))
    assertEquals(xhs, InvocationContext.foreground(listOf(null, "org.agentos.assistant/.BScreenActivity", xhs)))
    assertNull(InvocationContext.foreground(listOf(overlay)))
    assertNull(InvocationContext.foreground(null))
    assertNull(InvocationContext.real(""))
    assertNull(InvocationContext.real("/.NoPackage"))
    assertEquals(xhs, InvocationContext.real(" $xhs "))
  }

  @Test fun theFallbackNeedsAPhysicalPressAKnownAppAndAnUnprotectedPage() {
    fun wants(auto: Boolean = true, fg: String? = xhs, requested: Boolean = false, received: Boolean = false, bitmap: Boolean = false,
              assist: Boolean = true, blocked: Boolean = false) =
      InvocationContext.wantsFallback(auto, fg, requested, received, bitmap, assist, blocked)
    assertTrue("Android was not asked for a screenshot, the page shows no protected window", wants())
    assertTrue("Android was asked and delivered nothing", wants(requested = true, received = true))
    assertFalse("Android's screenshot is still on its way", wants(requested = true, received = false))
    assertFalse("Android delivered one", wants(requested = true, received = true, bitmap = true))
    assertFalse("FLAG_SECURE (isAssistBlocked): never", wants(blocked = true))
    assertFalse("no page read, no evidence the window is unprotected", wants(assist = false))
    assertFalse("no physical press (cmd voiceinteraction show, Agent)", wants(auto = false))
    assertFalse("no known app", wants(fg = null))
    assertFalse("Taku's own window is not a screen to capture", wants(fg = overlay))
  }

  @Test fun homeReportsAProtectedWindowAndAnOvertakenFallback() {
    assertEquals("flag_secure", InvocationContext.clientSkip(assistBlocked = true, fallbackAbandoned = false))
    assertEquals("flag_secure", InvocationContext.clientSkip(assistBlocked = true, fallbackAbandoned = true))
    assertEquals("unavailable", InvocationContext.clientSkip(assistBlocked = false, fallbackAbandoned = true))
    assertNull(InvocationContext.clientSkip(assistBlocked = false, fallbackAbandoned = false))
  }
}
