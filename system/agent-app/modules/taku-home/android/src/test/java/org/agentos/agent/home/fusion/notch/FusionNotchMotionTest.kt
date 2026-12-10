// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.notch

import java.io.File
import org.agentos.agent.home.fusion.core.FusionTokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * QA ② follow-ups (PR #163): the halo and the hint move like FM-C1's SystemUI lane (`IslandFusionGeometry`), the
 * island notification asks for an unlock before answering, and the answer buttons are remembered across restarts.
 */
class FusionNotchMotionTest {
  private val density = 2.625f

  // ---- M4 halo -----------------------------------------------------------------------------------------------------

  @Test fun theHaloBlurIsSigmaSevenDpLikeFmC1() {
    val sigma = FusionTokens.Halo.blur.value * density
    val radius = NotchLineMotion.blurRadius(sigma)
    // Skia: σ = 0.57735 · radius + 0.5.
    assertEquals(sigma, 0.57735f * radius + 0.5f, 1e-3f)
    assertEquals(11.79f, radius / density, 0.02f)
    assertEquals(0f, NotchLineMotion.blurRadius(0.4f), 0f)
  }

  @Test fun theHaloIsBrandAtTheModesOpacityAndMovesInThreeHundredMs() {
    assertEquals(FusionTokens.NotchColorArgb.line, FusionTokens.NotchColorArgb.halo)
    assertEquals(0.42f, NotchLineMotion.haloOpacity(LineMode.Lit), 0f)
    for (mode in listOf(LineMode.Sweep, LineMode.Progress, LineMode.Solid)) assertEquals(0.26f, NotchLineMotion.haloOpacity(mode), 0f)
    assertEquals(0.26f, NotchLineMotion.haloLevel(0.26f, 0.42f, 0, reduced = false), 1e-4f)
    val mid = NotchLineMotion.haloLevel(0.26f, 0.42f, 150, reduced = false)
    assertTrue(mid > 0.26f && mid < 0.42f)
    assertEquals(0.42f, NotchLineMotion.haloLevel(0.26f, 0.42f, FusionTokens.Timing.haloFade.toLong(), reduced = false), 1e-4f)
    assertEquals(0.42f, NotchLineMotion.haloLevel(0.26f, 0.42f, 120, reduced = true), 1e-4f)
    // The view never tints the halo with a flash: its paint colour is set once, from the halo token.
    val view = source("FusionNotchView.kt")
    assertTrue(view.contains("color = FusionTokens.NotchColorArgb.halo"))
    assertFalse(view.contains("haloPaint.color = color"))
  }

  // ---- M5 hint -----------------------------------------------------------------------------------------------------

  @Test fun theHintGrowsFromTheCameraAndLeavesTheWayItCame() {
    val start = NotchHintMotion.frame(0, null, reduced = false)
    assertEquals(0f, start.morph, 1e-4f)
    assertEquals(0f, start.content, 1e-4f)
    // Text waits 100 ms, then fades in over 240.
    assertEquals(0f, NotchHintMotion.frame(100, null, reduced = false).content, 1e-4f)
    assertEquals(0.5f, NotchHintMotion.frame(220, null, reduced = false).content, 1e-3f)
    val full = NotchHintMotion.frame(400, null, reduced = false)
    assertEquals(1f, full.morph, 1e-4f)
    assertEquals(1f, full.content, 1e-4f)
    // Out: text gone in 160 ms, the shape back in 320 × 0.7 = 224 ms, then done.
    assertEquals(0f, NotchHintMotion.frame(2_160, 2_000, reduced = false).content, 1e-4f)
    assertTrue(NotchHintMotion.frame(2_160, 2_000, reduced = false).morph > 0f)
    assertFalse(NotchHintMotion.frame(2_223, 2_000, reduced = false).done)
    val gone = NotchHintMotion.frame(2_224, 2_000, reduced = false)
    assertEquals(0f, gone.morph, 1e-4f)
    assertTrue(gone.done)
    assertEquals(224L, NotchHintMotion.outMs(reduced = false))
    // Reduced motion: no morph, 120 ms fades.
    assertEquals(1f, NotchHintMotion.frame(0, null, reduced = true).morph, 0f)
    assertEquals(0.5f, NotchHintMotion.frame(60, null, reduced = true).content, 1e-4f)
    assertTrue(NotchHintMotion.frame(2_120, 2_000, reduced = true).done)
  }

  @Test fun theSeedIsTheCapsuleCircleAndTheShapeMorphsToTheBar() {
    val seed = NotchHintMotion.seed(100f, 18f * density, density)
    assertEquals(32f * density, seed.width, 1e-3f)
    assertEquals(32f * density, seed.height, 1e-3f)
    val bar = NotchGeometry.Box(0f, 0f, 200f * density, 70f * density)
    assertEquals(seed, NotchHintMotion.morph(seed, bar, 0f))
    assertEquals(bar, NotchHintMotion.morph(seed, bar, 1f))
    assertEquals(16f * density, NotchHintMotion.radius(density, 0f), 1e-3f)
    assertEquals(26f * density, NotchHintMotion.radius(density, 1f), 1e-3f)
  }

  @Test fun theTextRoomIsTheBarCeilingLessPaddingAndCheck() {
    assertEquals((320f - 52f - 25f) * density, NotchHintMotion.textRoom(density, plain = false), 1e-3f)
    assertEquals((320f - 52f) * density, NotchHintMotion.textRoom(density, plain = true), 1e-3f)
    val window = source("FusionNotchWindow.kt")
    // The bar is sized from the fitted (ellipsized) text, never from the raw one.
    assertTrue(window.contains("val shown = NotchHintView.fit(context, text, plain)"))
    assertTrue(window.contains("contentWidth(context, shown, plain)"))
    assertTrue(source("FusionNotchView.kt").contains("TextUtils.TruncateAt.END"))
  }

  @Test fun theDarkHintHasTheOneDpRim() {
    assertEquals(0x1AFFFFFF, FusionTokens.NotchColorArgb.rimDark)
    val view = source("FusionNotchView.kt")
    assertTrue(view.contains("UI_MODE_NIGHT_YES) FusionTokens.NotchColorArgb.rimDark") || view.contains("if (dark) FusionTokens.NotchColorArgb.rimDark"))
    assertTrue(view.contains("strokeWidth = density"))
  }

  // ---- M3 lock screen, Codex receiver ------------------------------------------------------------------------------

  @Test fun islandAnswersNeedAnUnlockAndTheLockScreenSeesOnlyTheStateWord() {
    val publisher = source("FusionIslandPublisher.kt")
    assertTrue(publisher.contains(".setAuthenticationRequired(id != FusionIslandPayloads.OPEN)"))
    assertTrue(publisher.contains(".setVisibility(Notification.VISIBILITY_PRIVATE)"))
    assertTrue(publisher.contains(".setPublicVersion(public)"))
    assertTrue(publisher.contains("setContentTitle(stateWord)"))
  }

  @Test fun pressedAnswersAreRememberedNewestSixtyFour() {
    var stored = ""
    val (first, afterFirst) = FusionActionReceiver.remember(stored, "t1\u001fa1")
    assertTrue(first)
    stored = afterFirst
    assertFalse(FusionActionReceiver.remember(stored, "t1\u001fa1").first)
    for (i in 0 until FusionActionReceiver.KEEP) stored = FusionActionReceiver.remember(stored, "t$i\u001fb").second
    assertEquals(FusionActionReceiver.KEEP, stored.split('\u001e').size)
    assertTrue("the oldest falls out (the broker still closes it)", FusionActionReceiver.remember(stored, "t1\u001fa1").first)
    assertTrue(source("FusionActionReceiver.kt").contains(".commit()"))
  }

  // ---- M7 rotation, Codex trustedOverlay ---------------------------------------------------------------------------

  @Test fun theWindowsFollowTheDisplayAndThePolicy() {
    val window = source("FusionNotchWindow.kt")
    assertTrue(window.contains("registerDisplayListener"))
    assertTrue(window.contains("onGeometry?.invoke()"))
    assertTrue(window.contains("fun adoptPolicy(trustedPolicy: String): Boolean"))
    val controller = source("FusionNotchController.kt")
    assertTrue(controller.contains("window.onGeometry = { hintShown = null; dispatch(NotchEvent.Context) }"))
    assertTrue(controller.contains("if (window.adoptPolicy(params.trustedOverlay)) hintShown = null"))
  }

  private fun source(name: String): String = File(NotchFixtures.repo(),
    "system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/fusion/notch/$name").readText()
}
