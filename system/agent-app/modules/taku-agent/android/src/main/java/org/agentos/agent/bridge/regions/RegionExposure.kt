package org.agentos.agent.bridge.regions

import java.util.WeakHashMap

/** Main-thread only. A client can replace a package without changing display or session. */
internal class RegionExposure<V : Any> {
  private val embedded = WeakHashMap<V, Any>()
  private val homes = WeakHashMap<V, Any>()

  fun root(view: V, token: Any?) {
    if (token == null) embedded.remove(view) else embedded[view] = token
  }

  /** Revoke synchronously on pause, coverage, pager departure, error, detach or replacement. */
  fun present(host: V, token: Any?, active: Boolean, live: Boolean, covered: Boolean, progress: Float, settled: Boolean): Boolean {
    val eligible = active && live && !covered && settled && progress >= 0.999f && progress <= 1f
    val next = token.takeIf { eligible }
    if (homes[host] == next) return false
    if (next == null) homes.remove(host) else homes[host] = next
    return true
  }

  fun host(root: V): V? {
    val token = embedded[root] ?: return null
    return homes.entries.singleOrNull { it.value == token }?.key
  }

  companion object {
    fun direct(target: String, singleHome: Boolean, activity: String, decor: Boolean, resumed: Boolean,
      focused: Boolean, alive: Boolean): Boolean {
      val owner = if (singleHome) {
        RegionIdentity.desktop(target) &&
          activity == "org.agentos.agent.home.HomeActivity"
      } else (target == "chat" || RegionIdentity.personal(target)) && activity == "org.agentos.agent.MainActivity"
      return chat(owner && decor, resumed, focused, alive)
    }

    fun chat(main: Boolean, resumed: Boolean, focused: Boolean, alive: Boolean) =
      main && resumed && focused && alive
  }
}
