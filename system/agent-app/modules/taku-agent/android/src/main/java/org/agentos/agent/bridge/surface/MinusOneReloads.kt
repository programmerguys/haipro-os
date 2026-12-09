package org.agentos.agent.bridge.surface

import java.util.concurrent.CopyOnWriteArrayList

/**
 * The -1 page providers alive in this process (one per running broker service), so the host's
 * reloads can rebuild their surfaces instead of restarting them in place inside the broker's
 * SurfaceControlViewHost windows (see [MinusOneSurfaceProvider.stopForReload]). The hot-bundle runtime
 * calls [beforeReload] / [afterReload] on the main thread around every `ReactHost.reload` it issues;
 * this package never reaches into the hot-bundle core.
 */
object MinusOneReloads {
  private val providers = CopyOnWriteArrayList<MinusOneSurfaceProvider>()

  val size: Int get() = providers.size

  fun register(provider: MinusOneSurfaceProvider) { providers.addIfAbsent(provider) }

  fun unregister(provider: MinusOneSurfaceProvider) { providers.remove(provider) }

  /** Main thread, in the same turn as the reload call. */
  fun beforeReload() = providers.forEach { it.stopForReload() }

  /** Main thread, once the reload Task settled. */
  fun afterReload() = providers.forEach { it.remountAfterReload() }
}
