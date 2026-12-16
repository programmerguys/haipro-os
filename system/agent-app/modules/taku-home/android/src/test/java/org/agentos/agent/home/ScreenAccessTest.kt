package org.agentos.agent.home

import org.agentos.agent.home.assistant.ScreenAccess
import org.agentos.agent.home.assistant.ScreenAccess.Front
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenAccessTest {
  private val frame = ScreenAccess.Frame(revision = 7L, width = 1080, height = 2424, deliveredAt = 10_000L)

  @Test fun missingOrEmptyPermitsNeverGrantAccess() {
    assertFalse(ScreenAccess.allowed("first", null, unlocked = true, blocked = false))
    assertFalse(ScreenAccess.allowed("", "", unlocked = true, blocked = false))
  }

  @Test fun revocationAndReplacementInvalidateThePreviousLease() {
    assertTrue(ScreenAccess.allowed("first", "first", unlocked = true, blocked = false))
    assertFalse(ScreenAccess.allowed("first", null, unlocked = true, blocked = false))
    assertFalse(ScreenAccess.allowed("first", "second", unlocked = true, blocked = false))
    assertTrue(ScreenAccess.allowed("second", "second", unlocked = true, blocked = false))
  }

  @Test fun aMatchingLeaseStillRequiresAnUnlockedPhoneAndAnUnblockedWindow() {
    assertFalse(ScreenAccess.allowed("first", "first", unlocked = false, blocked = false))
    assertFalse(ScreenAccess.allowed("first", "first", unlocked = true, blocked = true))
  }

  @Test fun unknownWindowsAndSystemSurfacesAreProtected() {
    val protectedPackages = listOf(
      null, "", "  ", "android", "com.android.systemui",
      "com.android.permissioncontroller", "com.google.android.permissioncontroller",
      "com.android.packageinstaller", "com.google.android.packageinstaller",
    )
    for (pkg in protectedPackages) assertTrue("Expected protection for '$pkg'", ScreenAccess.protectedWindow(pkg))
    for (pkg in listOf("com.android.calculator2", "com.android.settings", "com.android.settings.intelligence"))
      assertFalse(pkg, ScreenAccess.protectedWindow(pkg))
  }

  private fun home() = ScreenAccess.Foreground().apply {
    opened(525, "org.agentos.agent")
    focus(525)
  }

  /** Recorded on Pixel 9: the dot's overlay changed state while Home 525 kept the focus. */
  @Test fun theMicrophoneDotOfOurOwnSessionDoesNotCoverTheScreen() {
    val foreground = home()
    foreground.opened(530, "com.android.systemui")
    assertFalse(foreground.focus(525))
    assertEquals(Front.CLEAR, foreground.front())
    assertFalse(foreground.systemUi())
  }

  @Test fun theShadeIsProtectedWhileItHoldsTheFocus() {
    val foreground = home()
    foreground.opened(301, "com.android.systemui")
    assertTrue(foreground.focus(301))
    assertEquals(Front.PROTECTED, foreground.front())
    assertTrue(foreground.systemUi())
    assertTrue(foreground.focus(525))
    assertEquals(Front.CLEAR, foreground.front())
  }

  @Test fun ourOwnOverlayCannotUnblockAProtectedWindow() {
    val foreground = home()
    foreground.opened(540, "com.android.packageinstaller")
    foreground.focus(540)
    foreground.opened(541, "org.agentos.agent")
    assertEquals(Front.PROTECTED, foreground.front())
    assertFalse(foreground.systemUi())
  }

  @Test fun aWindowWithoutAKnownOwnerIsWithheldButNotTreatedAsProtected() {
    assertEquals(Front.UNKNOWN, ScreenAccess.Foreground().front())
    val foreground = home()
    foreground.focus(526)
    assertEquals(Front.UNKNOWN, foreground.front())
    foreground.opened(526, "com.android.calculator2")
    assertEquals(Front.CLEAR, foreground.front())
    foreground.opened(527, null)
    foreground.focus(527)
    assertEquals(Front.PROTECTED, foreground.front())
  }

  @Test fun losingTheFocusDuringALaunchKeepsTheLastAnswer() {
    val foreground = home()
    assertFalse(foreground.focus(null))
    assertEquals(Front.CLEAR, foreground.front())
  }

  @Test fun theFocusedOwnerSurvivesManyOtherWindows() {
    val foreground = home()
    for (id in 1000..1200) {
      foreground.opened(id, "com.example")
      assertEquals(Front.CLEAR, foreground.front())
    }
  }

  @Test fun aHealthyFrameIsCurrentThroughTheInclusiveTwoSecondBoundary() {
    assertTrue(frame.current(7L, 1080, 2424, 10_000L))
    assertTrue(frame.current(7L, 1080, 2424, 12_000L))
    assertFalse(frame.current(7L, 1080, 2424, 12_001L))
    assertFalse(frame.current(7L, 1080, 2424, 9_999L))
  }

  @Test fun aWindowChangeInvalidatesEvenAFreshSameSizeFrame() {
    assertFalse(frame.current(8L, 1080, 2424, 10_001L))
  }

  @Test fun eitherDimensionChangingOrRotatingInvalidatesTheFrame() {
    assertFalse(frame.current(7L, 1079, 2424, 10_001L))
    assertFalse(frame.current(7L, 1080, 2423, 10_001L))
    assertFalse(frame.current(7L, 2424, 1080, 10_001L))
  }

  @Test fun onlyPermissionDialogsAreWaitedOut() {
    val foreground = ScreenAccess.Foreground()
    for ((id, pkg) in listOf("com.android.permissioncontroller", "com.google.android.permissioncontroller").withIndex()) {
      foreground.opened(id, pkg)
      foreground.focus(id)
      assertTrue(pkg, foreground.permissionDialog())
      assertEquals(Front.PROTECTED, foreground.front())
    }
    for ((id, pkg) in listOf("com.android.settings", "com.android.systemui", "com.android.packageinstaller", "com.example.app").withIndex()) {
      foreground.opened(10 + id, pkg)
      foreground.focus(10 + id)
      assertFalse(pkg, foreground.permissionDialog())
    }
  }
}
