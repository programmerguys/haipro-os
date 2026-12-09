package org.agentos.agent.home.ui

import org.agentos.agent.bridge.hotbundle.SurfaceController
import org.agentos.agent.bridge.shells.FiveShellSurfacePool

/**
 * Taku Home's feed cards and Panel pages in the hot cut's lazy invalidation (contract §4.5 named this
 * gap: the card pool kept up to 14 surfaces alive off screen and the reload restarted all of them).
 *
 * Each pooled surface is an entry `card:<key>` in the one [org.agentos.agent.bridge.hotbundle.SurfaceLazyInvalidationRegistry],
 * foreground while some page shows it. At a cut the pool dispatches [detach] for the off-screen ones
 * (on the main thread, before the reload): the card pool stops and forgets them, so the reload restarts
 * only what is on screen. The next acquire finds no surface and creates one on the new bundle.
 *
 * Main thread only (the card pool's thread).
 */
class CardHotCutMembership(
  private val pool: FiveShellSurfacePool,
  /** Stops and forgets the surface for a key (the card pool's own stop). */
  private val stop: (String) -> Unit,
) : SurfaceController {
  init { pool.registerOwner(PREFIX, this) }

  /** A surface for [key] was just created on the current bundle. */
  fun created(key: String) = pool.surfaces.register(id(key), foreground = true)

  /** An existing surface for [key] is shown again; true when it is stale and must be recreated. */
  fun shown(key: String): Boolean = pool.surfaces.onWake(id(key))

  /** No page shows [key] any more (it stays pooled, off screen). */
  fun hidden(key: String) = pool.surfaces.setForeground(id(key), false)

  /** The card pool stopped [key] for its own reasons (trim, drop, destroy). */
  fun stopped(key: String) = pool.surfaces.unregister(id(key))

  override fun detach(id: String) {
    if (id.startsWith(PREFIX)) stop(id.removePrefix(PREFIX))
  }

  fun close() = pool.unregisterOwner(PREFIX, this)

  companion object {
    const val PREFIX = "card:"
    fun id(key: String) = PREFIX + key
  }
}
