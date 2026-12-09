package org.agentos.agent.bridge.shells

import java.util.EnumMap
import org.agentos.agent.bridge.hotbundle.HotCutListener
import org.agentos.agent.bridge.hotbundle.SurfaceController
import org.agentos.agent.bridge.hotbundle.SurfaceLazyInvalidationRegistry
import org.json.JSONArray
import org.json.JSONObject

/**
 * The five OS touch points that show the one hot runtime ("one core, five shells"). Each shell is one
 * entry in [SurfaceLazyInvalidationRegistry] under [surfaceId]; [flagFile] is its opt-in switch in the
 * app's files dir (see [FiveShellFlags]).
 */
enum class OsShell(val surfaceId: String, val flagFile: String) {
  /** Home's -1 page: a `MinusOneFeed` ReactSurface served by the surface broker. */
  MINUS_ONE("shell:minus-one", "minus_one_surface"),
  /** The live capsule on the desktop: L1 GenUI AST natively, or an L2 ReactSurface. */
  DESKTOP_CAPSULE("shell:desktop-capsule", "shell_desktop_capsule"),
  /** The agent sidebar that slides in from a screen edge over any app. */
  EDGE_SIDEBAR("shell:edge-sidebar", "shell_edge_sidebar"),
  /** The live shell a long press of the power key opens (VoiceInteractionService). */
  VOICE_LIVE("shell:voice-live", "shell_voice_live"),
  /** The lock screen: a surface while the screen is on, a Live Update while it is dozing. */
  LOCKSCREEN("shell:lockscreen", "shell_lockscreen");

  companion object {
    fun ofSurfaceId(id: String): OsShell? = entries.firstOrNull { it.surfaceId == id }
  }
}

/**
 * What a shell gives the pool. All callbacks arrive through the pool's dispatcher (the main thread in
 * the app), one at a time, and must not block: a cut never waits for them.
 */
interface ShellSurface {
  val shell: OsShell
  /**
   * The ReactHost this shell's React surfaces run on right now, or null while it shows no React surface
   * (a native track: L1 GenUI, a Live Update, a placeholder). Red line 1: when not null it must be the
   * application's one host; the pool refuses anything else.
   */
  val reactHost: Any?
  /** Off screen when a cut starts: stop the shell's React surfaces so the reload does not restart them. */
  fun detachForCut()
  /** Shown again after a cut left it stale: create its surfaces fresh on the current bundle. */
  fun remount()
  /** A cut is about to reload the host; [visible] shells are remounted by the reload itself. */
  fun onCutStarted(visible: Boolean) {}
  /** The new bundle drew its first frame (only for shells that were visible at the cut). */
  fun onCutCompleted() {}
  /** The cut was abandoned or rolled back: what the shell kept is still valid. */
  fun onCutAborted() {}
  /** Too many faults in a row: the pool stops driving it; show a native fallback until [FiveShellSurfacePool.reset]. */
  fun onQuarantined() {}
}

/**
 * One orchestrator for the five shells on the single ReactHost. It owns no surface itself; it decides
 * what each shell has to do, and keeps any one shell's failure away from the other four, from the
 * launcher and from [org.agentos.agent.bridge.hotbundle.HotCutCoordinator]:
 *
 * - **One host.** A shell registers with the host its React surfaces use; a different host is refused
 *   (red line 1: no second ReactHost, no shadow warm-up).
 * - **Lazy invalidation.** Visibility goes to the registry. At a cut the coordinator asks the pool to
 *   [detach] every off-screen shell: the pool hands that to the shell and returns at once, so a shell
 *   that hangs or throws cannot stall the cut. A stale shell is remounted only when it is shown again
 *   ([setVisible] → [SurfaceLazyInvalidationRegistry.onWake]).
 * - **Fault isolation, like a circuit breaker.** Every shell callback runs guarded. A throw marks the
 *   shell DEGRADED and its entry stale (the next wake retries from scratch); [maxFaults] in a row
 *   quarantine it: it leaves the registry, so later cuts skip it entirely, and it falls back to native.
 * - **Members.** Owners of other surfaces on the same host (Taku Home's card pool) register a prefix
 *   with [registerOwner]; detach requests for their ids are dispatched to them under the same guard.
 *
 * Bookkeeping is synchronized; callbacks always run outside the lock through [dispatch].
 */
class FiveShellSurfacePool(
  val surfaces: SurfaceLazyInvalidationRegistry,
  /** The application's one ReactHost (null before React Native started). */
  private val reactHost: () -> Any?,
  /** Where shell callbacks run: the main thread in the app, inline in tests. */
  private val dispatch: (Runnable) -> Unit = Runnable::run,
  private val maxFaults: Int = DEFAULT_MAX_FAULTS,
  private val log: (String) -> Unit = {},
) : SurfaceController, HotCutListener {

  enum class Health { OK, DEGRADED, QUARANTINED }

  enum class Registration { REGISTERED, REPLACED, REJECTED_SECOND_HOST }

  enum class Wake {
    /** Not stale: nothing to do. */
    CURRENT,
    /** Stale: a remount was dispatched. */
    REMOUNT,
    /** The shell is quarantined (or its host is not the app's): it stays on its native fallback. */
    REFUSED,
    /** No such shell registered. */
    UNKNOWN,
  }

  data class ShellStatus(
    val shell: OsShell,
    val visible: Boolean,
    val stale: Boolean,
    val health: Health,
    val faults: Int,
    val remounts: Long,
    val lastError: String?,
  )

  private class Slot(val surface: ShellSurface, var visible: Boolean) {
    var health = Health.OK
    var faults = 0
    var remounts = 0L
    var lastError: String? = null
  }

  private val slots = EnumMap<OsShell, Slot>(OsShell::class.java)
  private val owners = LinkedHashMap<String, SurfaceController>()

  /** Adds (or replaces) a shell; [visible] is whether it is on screen now. */
  fun register(surface: ShellSurface, visible: Boolean): Registration {
    val shell = surface.shell
    synchronized(this) {
      if (!sameHost(surface)) {
        log("shell ${shell.name} refused: its ReactHost is not the application's (red line 1)")
        return Registration.REJECTED_SECOND_HOST
      }
      val replaced = slots.put(shell, Slot(surface, visible)) != null
      surfaces.register(shell.surfaceId, visible)
      return if (replaced) Registration.REPLACED else Registration.REGISTERED
    }
  }

  fun unregister(shell: OsShell, surface: ShellSurface? = null) = synchronized(this) {
    val slot = slots[shell] ?: return@synchronized
    if (surface != null && slot.surface !== surface) return@synchronized
    slots.remove(shell)
    surfaces.unregister(shell.surfaceId)
  }

  /**
   * The shell came on screen or went off it. Coming on screen wakes it: a shell a cut left stale is
   * remounted now (the only time it costs anything).
   */
  fun setVisible(shell: OsShell, visible: Boolean): Wake {
    if (visible) return wake(shell)
    synchronized(this) {
      val slot = slots[shell] ?: return Wake.UNKNOWN
      slot.visible = false
      if (slot.health != Health.QUARANTINED) surfaces.setForeground(shell.surfaceId, false)
    }
    return Wake.CURRENT
  }

  /** [setVisible] true: remounts the shell when a cut (or a fault) left it stale. */
  fun wake(shell: OsShell): Wake {
    val slot: Slot
    synchronized(this) {
      slot = slots[shell] ?: return Wake.UNKNOWN
      slot.visible = true
      if (slot.health == Health.QUARANTINED) return Wake.REFUSED
      surfaces.setForeground(shell.surfaceId, true)
      if (!sameHost(slot.surface)) {
        // Never mount on a second host: count it as a fault and leave the shell on its fallback.
        val quarantined = fault(slot, "wake", IllegalStateException("second ReactHost (red line 1)"))
        if (!quarantined) return Wake.REFUSED
      } else if (!surfaces.onWake(shell.surfaceId)) {
        return Wake.CURRENT
      }
    }
    if (slot.health == Health.QUARANTINED) { quarantine(slot); return Wake.REFUSED }
    run(slot, "remount") {
      slot.surface.remount()
      synchronized(this) { slot.remounts += 1 }
    }
    return Wake.REMOUNT
  }

  /** Lets a quarantined shell back in (its owner rebuilt it, or a new bundle fixed it). */
  fun reset(shell: OsShell) = synchronized(this) {
    val slot = slots[shell] ?: return@synchronized
    if (slot.health != Health.QUARANTINED) return@synchronized
    slot.health = Health.OK
    slot.faults = 0
    slot.lastError = null
    surfaces.register(shell.surfaceId, slot.visible)
    // Not current: whatever it shows was built before it was quarantined.
    surfaces.invalidate(shell.surfaceId)
  }

  /** Another owner of surfaces on the host: detach requests for ids starting with [prefix] go to it. */
  fun registerOwner(prefix: String, controller: SurfaceController) = synchronized(this) {
    require(prefix.isNotEmpty() && OsShell.entries.none { it.surfaceId.startsWith(prefix) }) { "bad owner prefix" }
    owners[prefix] = controller
  }

  fun unregisterOwner(prefix: String, controller: SurfaceController) = synchronized(this) {
    if (owners[prefix] === controller) owners.remove(prefix)
  }

  fun health(shell: OsShell): Health? = synchronized(this) { slots[shell]?.health }

  fun status(): List<ShellStatus> = synchronized(this) {
    slots.values.map {
      ShellStatus(it.surface.shell, it.visible, surfaces.isDirty(it.surface.shell.surfaceId), it.health, it.faults, it.remounts, it.lastError)
    }
  }

  fun statusJson(): JSONObject = JSONObject().put("shells", JSONArray().apply {
    for (s in status()) put(JSONObject().put("shell", s.shell.name).put("visible", s.visible).put("stale", s.stale)
      .put("health", s.health.name).put("faults", s.faults).put("remounts", s.remounts).put("lastError", s.lastError ?: JSONObject.NULL))
  }).put("owners", JSONArray(synchronized(this) { owners.keys.toList() }))

  // ------------------------------------------------------------------------------ SurfaceController

  /**
   * Called by the coordinator for every off-screen id of a cut, on its thread. Never blocks and never
   * throws: the work is handed to [dispatch] (posted before the reload, so it runs first on the main
   * thread) and a failure there is the shell's own fault.
   */
  override fun detach(id: String) {
    val shell = OsShell.ofSurfaceId(id)
    if (shell != null) {
      val slot = synchronized(this) { slots[shell]?.takeIf { it.health != Health.QUARANTINED } } ?: return
      run(slot, "detach") { slot.surface.detachForCut() }
      return
    }
    val owner = synchronized(this) { owners.entries.firstOrNull { id.startsWith(it.key) }?.value } ?: return
    dispatch(Runnable {
      try { owner.detach(id) } catch (t: Throwable) {
        if (t is OutOfMemoryError) throw t
        log("surface owner failed to detach $id: ${t.javaClass.simpleName} ${t.message}")
      }
    })
  }

  // -------------------------------------------------------------------------------- HotCutListener

  override fun onCutStarted(cut: SurfaceLazyInvalidationRegistry.CutPlan) {
    val visible = cut.remount.toSet()
    for (slot in live()) run(slot, "cut-started") { slot.surface.onCutStarted(slot.surface.shell.surfaceId in visible) }
  }

  override fun onCutCompleted(cut: SurfaceLazyInvalidationRegistry.CutPlan) {
    val remounted = cut.remount.toSet()
    for (slot in live()) {
      if (slot.surface.shell.surfaceId !in remounted) continue
      run(slot, "cut-completed") {
        slot.surface.onCutCompleted()
        synchronized(this) { slot.remounts += 1 }
      }
    }
  }

  override fun onCutAborted(cut: SurfaceLazyInvalidationRegistry.CutPlan) {
    for (slot in live()) run(slot, "cut-aborted") { slot.surface.onCutAborted() }
  }

  // --------------------------------------------------------------------------------------- private

  private fun live(): List<Slot> = synchronized(this) { slots.values.filter { it.health != Health.QUARANTINED } }

  private fun sameHost(surface: ShellSurface): Boolean {
    val claimed = try { surface.reactHost } catch (e: Exception) { return false } ?: return true
    return claimed === reactHost()
  }

  /** Runs one shell callback through [dispatch]; whatever it throws stays with that shell. */
  private fun run(slot: Slot, phase: String, block: () -> Unit) {
    dispatch(Runnable {
      if (synchronized(this) { slots[slot.surface.shell] !== slot || slot.health == Health.QUARANTINED }) return@Runnable
      try { block() } catch (t: Throwable) {
        if (t is OutOfMemoryError) throw t
        if (synchronized(this) { fault(slot, phase, t) }) quarantine(slot)
        return@Runnable
      }
      // Faults count in a row: one clean callback heals a degraded shell.
      synchronized(this) { if (slot.health == Health.DEGRADED) { slot.health = Health.OK; slot.faults = 0 } }
    })
  }

  /** Under the lock. Returns true when this fault quarantined the shell (call [quarantine] outside the lock). */
  private fun fault(slot: Slot, phase: String, error: Throwable): Boolean {
    val shell = slot.surface.shell
    slot.faults += 1
    slot.lastError = "$phase: ${error.javaClass.simpleName} ${error.message ?: ""}".trim()
    log("shell ${shell.name} fault ${slot.faults}/$maxFaults in ${slot.lastError}")
    if (slot.faults < maxFaults) {
      slot.health = Health.DEGRADED
      // Whatever it shows may be half built: the next wake recreates it from scratch.
      surfaces.invalidate(shell.surfaceId)
      return false
    }
    slot.health = Health.QUARANTINED
    surfaces.unregister(shell.surfaceId)
    log("shell ${shell.name} quarantined; later cuts skip it")
    return true
  }

  private fun quarantine(slot: Slot) {
    dispatch(Runnable { try { slot.surface.onQuarantined() } catch (t: Throwable) { if (t is OutOfMemoryError) throw t } })
  }

  companion object {
    const val DEFAULT_MAX_FAULTS = 3
  }
}
