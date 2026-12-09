package org.agentos.agent.bridge.surface

import org.agentos.agent.bridge.shells.FiveShellSurfacePool
import org.agentos.agent.bridge.shells.OsShell
import org.agentos.agent.bridge.shells.ShellSurface

/**
 * Shell 1 of the five-shell pool: the -1 page. Its surfaces are the [MinusOneSurfaceProvider]'s
 * `MinusOneFeed` ReactSurfaces on the application host (the broker never creates a host).
 *
 * - Visible = some broker session is on screen; the provider reports the flips, this forwards them.
 * - Off screen at a cut: every surface is released, sessions and clients stay ([MinusOneSurfaceProvider.suspendForCut]).
 * - Shown again: the pool sees it is stale and remounts: fresh surfaces, re-sent to the same clients.
 * - Quarantined: the sessions are dropped with an error; Home's shell shows its placeholder and
 *   reconnects with backoff through an ordinary attach, which does not depend on the pool.
 *
 * All calls on the main thread (the broker service re-posts everything there; so does the pool).
 */
class MinusOneShellSurface(
  private val provider: () -> MinusOneSurfaceProvider?,
  private val host: () -> Any?,
) : ShellSurface {
  override val shell = OsShell.MINUS_ONE
  override val reactHost: Any? get() = if ((provider()?.sessionCount ?: 0) > 0) host() else null

  override fun detachForCut() { provider()?.suspendForCut() }
  override fun remount() { provider()?.remountSuspended() }
  override fun onQuarantined() { provider()?.failAll() }

  companion object {
    /** The provider's `onAnyVisible` for a pool: forwards on/off-screen flips. */
    fun visibilityRelay(pool: () -> FiveShellSurfacePool?): (Boolean) -> Unit = { visible -> pool()?.setVisible(OsShell.MINUS_ONE, visible) }
  }
}
