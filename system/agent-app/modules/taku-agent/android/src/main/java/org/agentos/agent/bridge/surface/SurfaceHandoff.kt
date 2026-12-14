package org.agentos.agent.bridge.surface

/** Small bridge across a React reload only. Do not send a transient undo handle to the mmap log. */
internal class SurfaceHandoff(private val now: () -> Long) {
  private var payload: String? = null
  private var until = 0L

  @Synchronized fun put(value: String): Boolean {
    payload = null
    if (value.length > 4096) return false
    payload = value
    until = now() + 6000
    return true
  }

  @Synchronized fun get(): String? {
    if (now() >= until) payload = null
    return payload
  }

  companion object {
    val active = SurfaceHandoff { android.os.SystemClock.elapsedRealtime() }
  }
}
