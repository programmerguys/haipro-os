package org.agentos.agent.home.livehome

import kotlin.math.abs

/**
 * Home's pull-down for the live control center: a drag that starts in the band just under the status bar
 * (down to `bandBottomPx`, window pixels) and travels [distancePx] downward, mostly vertically (at least [RATIO] × its
 * sideways travel), fires once. Anything else — a start lower down, a sideways page swipe, a second finger, a
 * cancelled gesture — never fires.
 *
 * It only observes: HomeActivity feeds it the same events it passes on, so the desktop's own scrolling and paging
 * are untouched. [down] is told whether the pull may fire at all (the live switch is on, Home is on a desktop page
 * with nothing open); with the switch off it never tracks.
 */
class LiveTopPull(private val distancePx: Float) {
  private var startX = 0f
  private var startY = 0f
  private var tracking = false

  fun down(x: Float, y: Float, bandBottomPx: Float, enabled: Boolean) {
    startX = x
    startY = y
    tracking = enabled && y >= 0f && y <= bandBottomPx
  }

  /** True exactly once per gesture, when the pull qualifies. */
  fun move(x: Float, y: Float): Boolean {
    if (!tracking) return false
    val dy = y - startY
    val dx = abs(x - startX)
    if (dx > distancePx || dy < -distancePx / 2) { tracking = false; return false }
    if (dy >= distancePx && dy >= dx * RATIO) { tracking = false; return true }
    return false
  }

  /** A second pointer, or the gesture ended or was cancelled. */
  fun stop() { tracking = false }

  companion object {
    const val RATIO = 2f
    /** The band under the status bar a pull must start in, and how far it must travel, in dp. */
    const val BAND_DP = 96f
    const val DISTANCE_DP = 72f
  }
}
