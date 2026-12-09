package org.agentos.agent.bridge.hotbundle

/**
 * Which React surfaces a hot cut has to pay for. The app runs one ReactHost with many surfaces (chat,
 * one per feed card, one per panel page; Taku Home keeps up to 14 alive off screen). Reloading the host
 * restarts every surface still attached to it, so remounting the off-screen ones on the cut would cost
 * JS work and frames nobody sees.
 *
 * The registry turns that into lazy invalidation, the way a CPU cache handles a write-back miss: a cut
 * bumps the global generation; the foreground surface(s) are remounted on the new bundle; every
 * off-screen surface only gets a dirty mark (no JS, no layout, no IPC) and is detached from the host
 * before the reload so the host does not restart it. When one comes back ([onWake]), its owner sees it
 * is stale and creates it fresh on the new generation; until then it costs nothing.
 *
 * Pure bookkeeping, thread-safe; the owner of the surfaces does the actual stop/recreate.
 */
class SurfaceLazyInvalidationRegistry {
  enum class State { LIVE, DIRTY, DETACHED }

  data class Entry(val id: String, val foreground: Boolean, val generation: Long, val state: State)

  /** What one cut asks the surface owner to do: remount [remount], detach [dirty] (stale until woken). */
  data class CutPlan(val generation: Long, val remount: List<String>, val dirty: List<String>)

  private val entries = LinkedHashMap<String, Entry>()
  private var generation = 0L
  private var cutInFlight: CutPlan? = null
  /** Surfaces recreated by [onWake] while [cutInFlight] was open (they may run the cut's bundle). */
  private val wokenDuringCut = HashSet<String>()

  @get:Synchronized val currentGeneration: Long get() = generation

  /** A surface was created (on the current generation). */
  @Synchronized
  fun register(id: String, foreground: Boolean) {
    entries[id] = Entry(id, foreground, generation, State.LIVE)
  }

  @Synchronized
  fun unregister(id: String) {
    entries.remove(id)
    wokenDuringCut.remove(id)
  }

  /** The surface became visible / went off screen; never touches its generation. */
  @Synchronized
  fun setForeground(id: String, foreground: Boolean) {
    entries[id]?.let { entries[id] = it.copy(foreground = foreground) }
  }

  /**
   * Starts a cut: bumps the generation, keeps the foreground surfaces for remounting and marks every
   * off-screen surface dirty. O(surfaces) map updates, no callbacks, so it is safe on any thread.
   */
  @Synchronized
  fun beginCut(): CutPlan {
    generation += 1
    val remount = ArrayList<String>()
    val dirty = ArrayList<String>()
    for ((id, entry) in entries) {
      if (entry.foreground) remount += id
      else {
        dirty += id
        entries[id] = entry.copy(state = State.DIRTY)
      }
    }
    wokenDuringCut.clear()
    return CutPlan(generation, remount, dirty).also { cutInFlight = it }
  }

  /** The owner detached [id] from the host (stopped its surface) for the cut in flight. */
  @Synchronized
  fun markDetached(id: String) {
    entries[id]?.takeIf { it.state == State.DIRTY }?.let { entries[id] = it.copy(state = State.DETACHED) }
  }

  /** The reload finished: the remounted surfaces now run the new generation. */
  @Synchronized
  fun completeCut(plan: CutPlan) {
    if (cutInFlight != plan) return
    for (id in plan.remount) entries[id]?.let { entries[id] = it.copy(generation = plan.generation, state = State.LIVE) }
    cutInFlight = null
    wokenDuringCut.clear()
  }

  /**
   * The cut was abandoned (barrier refused, promotion failed) or undone (rollback, failed reload). The
   * surfaces that were only marked are valid again under the bumped counter. Detached ones, and any
   * surface recreated by [onWake] while the cut was open (it may have been built on the abandoned
   * bundle), belong to no generation and are recreated on their next wake — always correct, at worst
   * one extra recreate.
   */
  @Synchronized
  fun abortCut(plan: CutPlan) {
    if (cutInFlight != plan) return
    cutInFlight = null
    for ((id, entry) in entries) {
      entries[id] = when {
        entry.state == State.DETACHED || id in wokenDuringCut -> entry.copy(generation = -1)
        else -> entry.copy(generation = generation, state = State.LIVE)
      }
    }
    wokenDuringCut.clear()
  }

  /**
   * A surface is about to be shown again. Returns true when it is stale (older generation, or detached
   * by a cut) and the owner must recreate it; the entry is then current and foreground.
   */
  @Synchronized
  fun onWake(id: String): Boolean {
    val entry = entries[id] ?: return false
    val stale = entry.generation != generation || entry.state != State.LIVE
    entries[id] = entry.copy(foreground = true, generation = generation, state = State.LIVE)
    if (stale && cutInFlight != null) wokenDuringCut += id
    return stale
  }

  /**
   * Marks one surface stale outside a cut (its owner failed half way through building it, or was let
   * back in after a quarantine): the next [onWake] recreates it.
   */
  @Synchronized
  fun invalidate(id: String) {
    entries[id]?.let { entries[id] = it.copy(state = State.DETACHED, generation = -1) }
  }

  @Synchronized
  fun isDirty(id: String): Boolean = entries[id]?.let { it.state != State.LIVE || it.generation != generation } ?: false

  @Synchronized
  fun snapshot(): List<Entry> = entries.values.toList()
}
