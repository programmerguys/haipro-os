package org.agentos.agent.bridge.surface

import kotlin.math.abs

/**
 * Who owns a touch gesture that starts inside the embedded -1 surface.
 *
 * Touches over a SurfaceControlViewHost go straight to the embedded window, so Home's pager never
 * sees a horizontal swipe that starts there. Vertical drags (scrolling the feed) stay embedded;
 * once a gesture is clearly horizontal it is handed back to the host with
 * `WindowManager.transferTouchGesture(embedded, host)` so the swipe back to Home works. The
 * decision is sticky until the next ACTION_DOWN.
 */
class TouchHandoffPolicy(private val slopPx: Float) {
  enum class Decision { UNDECIDED, EMBEDDED, HOST }

  var decision = Decision.UNDECIDED
    private set
  private var downX = 0f
  private var downY = 0f
  private var tracking = false

  fun down(x: Float, y: Float): Decision {
    downX = x; downY = y; tracking = true
    decision = Decision.UNDECIDED
    return decision
  }

  fun move(x: Float, y: Float): Decision {
    if (!tracking || decision != Decision.UNDECIDED) return decision
    val dx = abs(x - downX)
    val dy = abs(y - downY)
    decision = when {
      dx > slopPx && dx > dy -> Decision.HOST
      dy > slopPx -> Decision.EMBEDDED
      else -> Decision.UNDECIDED
    }
    return decision
  }

  /** UP or CANCEL ends the gesture. */
  fun end() {
    tracking = false
    decision = Decision.UNDECIDED
  }

  /** The host refused the transfer (old platform, gesture already gone): keep it embedded. */
  fun transferRefused() {
    if (decision == Decision.HOST) decision = Decision.EMBEDDED
  }
}
