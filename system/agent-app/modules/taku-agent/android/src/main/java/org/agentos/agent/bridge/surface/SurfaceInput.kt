package org.agentos.agent.bridge.surface

/**
 * Window owns the gesture, independent of React responder changes. ScrollView may intercept
 * DOWN from a child, send it CANCEL, then never deliver onScrollEndDrag on a platform CANCEL.
 * The barrier reads this from the JS queue, while each frame updates its own lease on main.
 */
internal class SurfaceInput {
  private var pressed = false

  fun down() = synchronized(held) {
    if (!pressed) {
      pressed = true
      held.add(this)
    }
    Unit
  }

  fun release() = synchronized(held) {
    if (pressed) {
      pressed = false
      held.remove(this)
    }
    Unit
  }

  companion object {
    private val held = mutableSetOf<SurfaceInput>()
    fun busy() = synchronized(held) { held.isNotEmpty() }
  }
}
