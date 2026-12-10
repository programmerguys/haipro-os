// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge

import org.junit.Assert.assertEquals
import org.junit.Test

/** The shader's ramp divides by the zone's length: a zone without one must reach it switched off, never as 0 / 0. */
class EdgeBlurZoneTest {
  private val d = 2.625f

  @Test fun aZoneWithLengthPassesItsSharpEdgeInPixels() {
    assertEquals(100f * d, edgeZone(100f, 44f, d), 0.001f)
    assertEquals(6f * d, edgeZone(6f, 0f, d), 0.001f)
  }

  @Test fun aZoneWithoutLengthIsOff() {
    // The Fusion −1 page's bare chat once passed 6 → 6 dp: every row under 6 dp came out fully faded.
    assertEquals(-1f, edgeZone(6f, 6f, d), 0f)
    assertEquals(-1f, edgeZone(6f, 6.1f, d), 0f)
  }

  @Test fun anOffZoneStaysOff() {
    assertEquals(-1f, edgeZone(-1f, 0f, d), 0f)
  }
}
