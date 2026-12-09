package org.agentos.agent.bridge.hotbundle

import java.util.concurrent.CopyOnWriteArrayList

/**
 * An owner of React surfaces that must not be restarted in place by `ReactHost.reload`.
 *
 * The reload stops every surface still attached to the host, clears its view and starts the same
 * `ReactSurface` again on the new runtime. That is fine for a surface inside an Activity, but the -1
 * page's `MinusOneFeed` lives in a SurfaceControlViewHost window owned by the broker: restarted in place
 * it ran its JS (`Running "MinusOneFeed"`, first frame committed) and still drew nothing, while Home
 * kept the session LIVE. Such an owner stops its surfaces before the reload (they keep their last frame)
 * and builds fresh ones once the reload settled, the same path a cold start takes.
 *
 * Both callbacks run on the main thread, one at a time.
 */
interface ReloadParticipant {
  /** Right before `ReactHost.reload`: detach every surface from the host without tearing down its window. */
  fun beforeReload()
  /** The reload Task settled (new runtime up, superseded or failed): build fresh surfaces on the host. */
  fun afterReload()
}

/** The registered [ReloadParticipant]s; a throwing participant is logged and never stops the reload. */
class ReloadParticipants(private val log: (String, Throwable) -> Unit = { _, _ -> }) {
  private val participants = CopyOnWriteArrayList<ReloadParticipant>()

  val size: Int get() = participants.size

  fun add(participant: ReloadParticipant) { participants.addIfAbsent(participant) }

  fun remove(participant: ReloadParticipant) { participants.remove(participant) }

  fun beforeReload() = each("beforeReload") { it.beforeReload() }

  fun afterReload() = each("afterReload") { it.afterReload() }

  private inline fun each(phase: String, block: (ReloadParticipant) -> Unit) {
    for (participant in participants) {
      try { block(participant) } catch (e: Exception) { log("reload participant failed in $phase", e) }
    }
  }
}
