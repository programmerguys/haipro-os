// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.notch

import org.agentos.agent.home.fusion.notch.NotchGeometry.Box
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Contract §2.6 on three screens: the Pixel 9 punch hole, a notch, no cutout (and an off-centre hole). */
class NotchGeometryTest {
  private val density = 2.625f
  private val width = 1080f
  private val statusBar = 136f
  private val maxHole = 32f * density * 1.5f
  private fun dp(v: Float) = v * density

  @Test fun pixel9PunchHole() {
    // Pixel 9: a ~72 px hole centred at (540, 59) inside a taller layout exclusion.
    val camera = NotchGeometry.camera(width, statusBar, Box(420f, 0f, 660f, 136f), Box(504f, 23f, 576f, 95f), maxHole)
    assertTrue(camera.punchHole)
    assertEquals(540f, camera.x, 0.01f)
    assertEquals(59f, camera.y, 0.01f)
    val layout = NotchGeometry.layout(camera, density)
    // Window 104 × 24 dp at (cx − 52, cy + 6).
    assertEquals(540f - dp(52f), layout.window.left, 0.01f)
    assertEquals(59f + dp(6f), layout.window.top, 0.01f)
    assertEquals(dp(104f), layout.window.width, 0.01f)
    assertEquals(dp(24f), layout.window.height, 0.01f)
    // Line 76 × 2 dp at (cx − 38, cy + 15) on screen.
    assertEquals(540f - dp(38f), layout.window.left + layout.line.left, 0.01f)
    assertEquals(59f + dp(15f), layout.window.top + layout.line.top, 0.01f)
    assertEquals(dp(76f), layout.line.width, 0.01f)
    assertEquals(dp(2f), layout.line.height, 0.01f)
    // Halo 76 × 10 centred at (cx, cy + 17).
    assertEquals(540f, layout.window.left + layout.halo.centerX, 0.01f)
    assertEquals(59f + dp(17f), layout.window.top + layout.halo.centerY, 0.01f)
    assertEquals(dp(10f), layout.halo.height, 0.01f)
    // Everything fits inside the window.
    assertTrue(layout.line.left >= 0f && layout.line.right <= layout.window.width && layout.halo.bottom <= layout.window.height)
  }

  @Test fun aNotchIsNotAHole() {
    // Edge-connected (top 0) and wider than a hole: centre x of the cutout, half the status bar.
    val camera = NotchGeometry.camera(width, statusBar, Box(300f, 0f, 780f, 120f), Box(300f, 0f, 780f, 120f), maxHole)
    assertFalse(camera.punchHole)
    assertEquals(540f, camera.x, 0.01f)
    assertEquals(68f, camera.y, 0.01f)
  }

  @Test fun noCutoutOrAnOffCentreHoleUsesTheMiddle() {
    val none = NotchGeometry.camera(width, statusBar, null, null, maxHole)
    assertEquals(540f, none.x, 0.01f)
    assertEquals(68f, none.y, 0.01f)
    val corner = NotchGeometry.camera(width, statusBar, Box(40f, 0f, 160f, 136f), Box(64f, 23f, 136f, 95f), maxHole)
    assertFalse(corner.punchHole)
    assertEquals(540f, corner.x, 0.01f)
    // A centred hole that is not round (a pill) is not a punch hole either.
    val pill = NotchGeometry.camera(width, statusBar, Box(420f, 0f, 660f, 136f), Box(480f, 23f, 600f, 95f), maxHole)
    assertFalse(pill.punchHole)
    assertEquals(540f, pill.x, 0.01f)
  }

  @Test fun theHintBarIsClampedAndHangsFromTheCamera() {
    val camera = NotchGeometry.Camera(540f, 59f, true)
    val narrow = NotchGeometry.hint(camera, density, dp(40f))
    assertEquals(dp(184f), narrow.width, 0.01f)
    assertEquals(dp(70f), narrow.height, 0.01f)
    assertEquals(59f - dp(18f), narrow.top, 0.01f)
    assertEquals(540f, narrow.centerX, 0.01f)
    assertEquals(dp(200f + 52f), NotchGeometry.hint(camera, density, dp(200f)).width, 0.01f)
    assertEquals(dp(320f), NotchGeometry.hint(camera, density, dp(900f)).width, 0.01f)
    assertEquals(59f + dp(28f), NotchGeometry.hintTextCenterY(camera, density), 0.01f)
  }
}
