package org.agentos.agent.home.minusone

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class MinusOneMotionTest {
  @Test fun blurRadiusIsSixtyPixelsAtEveryProgress() {
    for (i in -20..120) {
      val p = i / 100f
      assertEquals(60f, MinusOneMotion.frame(p).blurRadiusPx, 0f)
      assertEquals(60f, MinusOneMotion.frame(p, visible = false).blurRadiusPx, 0f)
    }
    assertEquals(60f, MinusOneMotion.frame(Float.NaN).blurRadiusPx, 0f)
    assertEquals(60f, MinusOneMotion.BLUR_RADIUS_PX, 0f)
  }

  @Test fun alphaRunsFromZeroToOneAndNeverDecreases() {
    assertEquals(0f, MinusOneMotion.alpha(0f), 0f)
    assertEquals(1f, MinusOneMotion.alpha(1f), 0f)
    assertEquals(0.5f, MinusOneMotion.alpha(0.5f), 1e-6f)
    var previous = -1f
    for (i in 0..1000) {
      val a = MinusOneMotion.alpha(i / 1000f)
      assertTrue("alpha must stay in [0,1]: $a", a in 0f..1f)
      assertTrue("alpha must not decrease at ${i / 1000f}", a >= previous)
      previous = a
    }
  }

  @Test fun alphaEasesAtBothEnds() {
    // Smoothstep has zero slope at 0 and 1: the first and last 5 % move alpha by under 1 %.
    assertTrue(MinusOneMotion.alpha(0.05f) < 0.01f)
    assertTrue(MinusOneMotion.alpha(0.95f) > 0.99f)
  }

  @Test fun outOfRangeAndNaNProgressAreClamped() {
    assertEquals(0f, MinusOneMotion.alpha(-3f), 0f)
    assertEquals(1f, MinusOneMotion.alpha(7f), 0f)
    assertEquals(0f, MinusOneMotion.alpha(Float.NaN), 0f)
    assertEquals(0f, MinusOneMotion.frame(Float.NaN).progress, 0f)
    assertTrue(MinusOneMotion.frame(Float.NaN).dormant)
  }

  @Test fun pagerPositionMapsToProgress() {
    assertEquals(1f, MinusOneMotion.progress(0, 0f), 0f)        // resting on the feed
    assertEquals(0f, MinusOneMotion.progress(1, 0f), 0f)        // resting on Home
    assertEquals(0.75f, MinusOneMotion.progress(0, 0.25f), 1e-6f)
    assertEquals(0.25f, MinusOneMotion.progress(1, -0.25f), 1e-6f) // pager flips currentPage mid-swipe
    assertEquals(0f, MinusOneMotion.progress(4, 0.3f), 0f)      // a panel page far away
    assertEquals(1f, MinusOneMotion.progress(0, -0.2f), 0f)     // overscroll past the feed
    assertEquals(0f, MinusOneMotion.progress(0, Float.NaN), 0f)
  }

  @Test fun progressIsContinuousAcrossThePagerPageFlip() {
    val before = MinusOneMotion.progress(0, 0.4999f)
    val after = MinusOneMotion.progress(1, -0.5001f)
    assertEquals(before, after, 1e-3f)
  }

  @Test fun dormantOnlyWhenOffScreenOrHidden() {
    assertTrue(MinusOneMotion.frame(0f).dormant)
    assertFalse(MinusOneMotion.frame(0.001f).dormant)
    assertFalse(MinusOneMotion.frame(1f).dormant)
    assertTrue(MinusOneMotion.frame(1f, visible = false).dormant)
    assertEquals(0f, MinusOneMotion.frame(1f, visible = false).alpha, 0f)
  }

  /** Red line: the shell builds its blur from the constant only; nothing derives a radius from progress. */
  @Test fun shellSourceNeverBuildsABlurFromProgress() {
    val source = File("src/main/java/org/agentos/agent/home/minusone/MinusOneSurfaceShell.kt").readText()
    val blurs = Regex("""BlurEffect\(([^)]*)\)""").findAll(source).map { it.groupValues[1] }.toList()
    assertEquals("exactly one BlurEffect construction", 1, blurs.size)
    assertTrue(blurs.single(), blurs.single().startsWith("MinusOneMotion.BLUR_RADIUS_PX, MinusOneMotion.BLUR_RADIUS_PX"))
    assertFalse("no shader blur in the shell", source.contains("Shaders."))
    // The blur effect is remembered once, and the graphics layer only re-reads alpha per frame.
    assertTrue(source.contains("val blur = remember { constantBlur() }"))
  }
}
