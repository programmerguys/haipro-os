package org.agentos.agent.bridge.surface

import org.junit.Assert.*
import org.junit.Test

/** The embedded root's bottom padding and the chat's own bar inset add up to one keyboard, never two. */
class MinusOneInsetPaddingTest {
  @Test fun keyboardHiddenLeavesTheBarToTheChat() {
    val v = Viewport(1080, 2424, 420, imeBottomPx = 0, navBottomPx = 63)
    assertEquals(0, v.rootPaddingPx)
    assertEquals(24.0, v.navigationBarDp, 1e-9)
  }

  @Test fun keyboardShownPadsOnlyThePartAboveTheBar() {
    val v = Viewport(1080, 2424, 420, imeBottomPx = 1000, navBottomPx = 63)
    assertEquals(937, v.rootPaddingPx)
    // Padding + the chat's bar inset = the keyboard: the composer's 16 dp float lands right on it.
    assertEquals(v.imeBottomPx, v.rootPaddingPx + v.navBottomPx)
  }

  @Test fun aKeyboardLowerThanTheBarNeverPadsNegative() {
    assertEquals(0, Viewport(1080, 2424, 420, imeBottomPx = 40, navBottomPx = 63).rootPaddingPx)
    assertEquals(1000, Viewport(1080, 2424, 420, imeBottomPx = 1000).rootPaddingPx)
    assertEquals(0.0, Viewport(1080, 2424, 0, imeBottomPx = 0, navBottomPx = 63).navigationBarDp, 0.0)
    assertFalse(Viewport(1080, 2424, 420, 0, navBottomPx = -1).valid)
  }
}
