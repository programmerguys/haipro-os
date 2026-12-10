// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.notch

import org.agentos.agent.home.fusion.core.FusionTokens

/**
 * Where the notch line, halo and hint bar sit on a real screen (contract §2.6): everything is measured from the
 * camera. Pure (screen px in, screen px out), so the Pixel 9 hole, a notch and a screen with no cutout are tested on the
 * JVM. The camera rule is SystemUI's `IslandCameraGeometry`: a centred punch hole (square within 1 px, no wider than
 * [maxHoleDiameterPx], not touching the top edge) gives its centre; a centred cutout that is not a hole (a notch)
 * gives its centre x and half the status bar; anything else the screen's middle and half the status bar.
 */
object NotchGeometry {
  /** A rectangle in screen px. */
  data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
    val empty: Boolean get() = width <= 0f || height <= 0f
  }

  /** The camera's centre in screen px; [punchHole] when it came from a real hole. */
  data class Camera(val x: Float, val y: Float, val punchHole: Boolean)

  /** One placement, all in screen px. */
  data class Layout(
    val camera: Camera,
    /** The line window (104 × 24 dp): its top-left and size. */
    val window: Box,
    /** The line inside the window's own coordinates. */
    val line: Box,
    /** The halo ellipse inside the window's own coordinates. */
    val halo: Box,
  )

  /**
   * [topExclusion]: DisplayCutout.boundingRectTop (null or empty: none). [hole]: the bounds of the cutout path
   * intersected with it (null: no path).
   */
  fun camera(screenWidth: Float, statusBarHeight: Float, topExclusion: Box?, hole: Box?, maxHoleDiameterPx: Float): Camera {
    val physical = topExclusion != null && !topExclusion.empty &&
      topExclusion.centerX in screenWidth / 3f..screenWidth * 2f / 3f
    val punch = hole != null && physical && !hole.empty && hole.width <= maxHoleDiameterPx && hole.height <= maxHoleDiameterPx &&
      kotlin.math.abs(hole.width - hole.height) <= 1f && hole.top > 0f
    return when {
      punch -> Camera(hole!!.centerX, hole.centerY, true)
      physical -> Camera(topExclusion!!.centerX, statusBarHeight / 2f, false)
      else -> Camera(screenWidth / 2f, statusBarHeight / 2f, false)
    }
  }

  /** The line window, line and halo for [camera] at [density] (px per dp). */
  fun layout(camera: Camera, density: Float): Layout {
    val g = FusionTokens.NotchGeometry
    fun dp(value: Float) = value * density
    val windowLeft = camera.x + dp(g.windowOffsetX.value)
    val windowTop = camera.y + dp(g.windowOffsetY.value)
    val window = Box(windowLeft, windowTop, windowLeft + dp(g.windowWidth.value), windowTop + dp(g.windowHeight.value))
    val lineLeft = camera.x - dp(g.lineWidth.value) / 2f - windowLeft
    val lineTop = camera.y + dp(g.lineOffsetY.value) - windowTop
    val line = Box(lineLeft, lineTop, lineLeft + dp(g.lineWidth.value), lineTop + dp(g.lineHeight.value))
    val haloCenterY = camera.y + dp(g.haloOffsetY.value) - windowTop
    val haloLeft = camera.x - dp(g.haloWidth.value) / 2f - windowLeft
    val halo = Box(haloLeft, haloCenterY - dp(g.haloHeight.value) / 2f, haloLeft + dp(g.haloWidth.value), haloCenterY + dp(g.haloHeight.value) / 2f)
    return Layout(camera, window, line, halo)
  }

  /** The hint bar for text [textWidthPx] wide: centred on the camera, 70 dp high, max(184, text + 52) ≤ 320 dp wide. */
  fun hint(camera: Camera, density: Float, textWidthPx: Float): Box {
    val g = FusionTokens.NotchGeometry
    val width = (textWidthPx + g.hintTextPadding.value * density)
      .coerceIn(g.hintMinWidth.value * density, g.hintMaxWidth.value * density)
    val top = camera.y + g.hintOffsetY.value * density
    return Box(camera.x - width / 2f, top, camera.x + width / 2f, top + g.hintHeight.value * density)
  }

  /** Where the hint's text is centred vertically, in screen px. */
  fun hintTextCenterY(camera: Camera, density: Float): Float = camera.y + FusionTokens.NotchGeometry.hintTextCenterY.value * density
}
