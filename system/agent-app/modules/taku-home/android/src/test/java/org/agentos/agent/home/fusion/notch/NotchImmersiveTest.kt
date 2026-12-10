// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.notch

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotchImmersiveTest {
  @Test fun aWindowThatSeesNoStatusBarSourceIsNeverImmersive() {
    // What the line window (TYPE_SYSTEM_OVERLAY, above the status bar) always read: no source, so "not visible".
    // Counting that as immersive kept the running line from ever drawing on the Pixel 9.
    assertFalse(NotchImmersive.hidden(statusBarTop = 0, statusBarVisible = false))
  }

  @Test fun anOrdinaryScreenShowsTheStatusBar() {
    assertFalse(NotchImmersive.hidden(statusBarTop = 63, statusBarVisible = true))
  }

  @Test fun aFullScreenVideoOrGameThatHidTheBarIsImmersive() {
    assertTrue(NotchImmersive.hidden(statusBarTop = 63, statusBarVisible = false))
    // The probe is 1 × 1 px: it overlaps the bar by one pixel, which is enough.
    assertTrue(NotchImmersive.hidden(statusBarTop = 1, statusBarVisible = false))
  }

  @Test fun theWindowReadsImmersiveFromAProbeBelowTheStatusBarNotFromTheLine() {
    val source = generateSequence(File("").absoluteFile) { it.parentFile }
      .map { File(it, "src/main/java/org/agentos/agent/home/fusion/notch/FusionNotchWindow.kt") }.first { it.isFile }.readText()
    // One insets listener only, on the probe, through the rule above.
    assertTrue(Regex("setOnApplyWindowInsetsListener").findAll(source).count() == 1)
    val probe = source.substringAfter("private fun attachProbe()").substringBefore("\n  }\n")
    assertTrue(probe, probe.contains("NotchImmersive.hidden("))
    // Layered below the status bar (TYPE_SYSTEM_OVERLAY with INTERNAL_SYSTEM_WINDOW sits above it).
    assertTrue(probe, probe.contains("TYPE_APPLICATION_OVERLAY"))
    assertTrue(source.substringAfter("private fun attachLine(").substringBefore("private fun attachProbe()").contains("attachProbe()"))
  }
}
