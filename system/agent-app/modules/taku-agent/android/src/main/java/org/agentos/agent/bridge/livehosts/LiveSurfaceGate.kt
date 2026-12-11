package org.agentos.agent.bridge.livehosts

import java.io.File
import java.io.IOException
import org.json.JSONException
import org.json.JSONObject

/**
 * Whether one live React surface outside the desktop (control center, lock canvas, system tools) may open, and the
 * breaker that keeps a bad one from coming back. The same rule as Home's desktop switch (taku-home
 * livehome/LiveHomeSwitch.kt), so all live surfaces behave alike:
 *
 * - **Master switch.** Nothing opens unless `files/live_home_surface` exists, the one opt-in for the whole live shell.
 *   Without it every entry answers NATIVE before touching React, so an image that never opted in runs exactly what it
 *   ran before.
 * - **Per-surface opt-out.** `files/live_<surface>_off` keeps just that surface native.
 * - **Breaker.** Every open is *armed* until its JavaScript reports a first frame. An open that never got there (the
 *   process died, or [FIRST_FRAME_TIMEOUT_MS] passed) is a strike; [MAX_STRIKES] in a row trip it. An explicit
 *   fallback (the page's error boundary, a surface that cannot start) trips it at once. Touching the master switch
 *   after a trip re-arms it.
 *
 * State: `files/live_<surface>_breaker.json`, the same JSON shape as Home's `live_home_breaker.json`, so
 * `LiveSurfaceGate(filesDir, "home")` reads and trips the desktop's own breaker (the system tools' golden-fallback
 * switch uses that).
 */
class LiveSurfaceGate(
  private val filesDir: File,
  val surface: String,
  private val clock: () -> Long = System::currentTimeMillis,
) {
  enum class Mode { LIVE, NATIVE }

  data class Decision(val mode: Mode, val reason: String) {
    val live: Boolean get() = mode == Mode.LIVE
  }

  data class State(val strikes: Int = 0, val armedAt: Long = 0, val trippedAt: Long = 0, val reason: String = "") {
    val tripped: Boolean get() = trippedAt > 0
    fun toJson(): JSONObject = JSONObject().put("strikes", strikes).put("armedAt", armedAt).put("trippedAt", trippedAt).put("reason", reason)
  }

  init {
    require(SURFACE_NAME.matches(surface)) { "bad surface name: $surface" }
  }

  private val flag = File(filesDir, MASTER_FLAG)
  private val optOut = File(filesDir, "live_${surface}_off")
  private val stateFile = File(filesDir, "live_${surface}_breaker.json")

  val optedIn: Boolean get() = exists(flag) && !optedOut()

  /** Home's desktop has its own switch and never read a per-surface opt-out; the others do. */
  private fun optedOut(): Boolean = surface != HOME && exists(optOut)

  @Synchronized
  fun state(): State = try {
    if (!stateFile.isFile) State() else JSONObject(stateFile.readText()).let {
      State(it.optInt("strikes"), it.optLong("armedAt"), it.optLong("trippedAt"), it.optString("reason"))
    }
  } catch (_: JSONException) { State() } catch (_: IOException) { State() } catch (_: SecurityException) { State() }

  /** What an entry would do now, without changing anything. */
  @Synchronized
  fun decide(): Decision = decide(exists(flag), optedOut(), flagTime(), state())

  /**
   * A surface is about to open: settles the last open (still armed means it never reached a first frame: one
   * strike), then arms this one. NATIVE means do not open it.
   */
  @Synchronized
  fun begin(): Decision {
    var state = state()
    val first = decide(exists(flag), optedOut(), flagTime(), state)
    if (!first.live) return first
    if (state.tripped) state = State()
    if (state.armedAt > 0) state = strike(state, "no-first-frame")
    if (state.tripped) { save(state); return Decision(Mode.NATIVE, "tripped:${state.reason}") }
    save(state.copy(armedAt = clock()))
    return Decision(Mode.LIVE, "armed")
  }

  /**
   * What the system tools' Live settings show for this surface: `off` (master switch off), `native` (opted out or
   * tripped), `trial` (open and waiting for its first frame) or `live`.
   */
  @Synchronized
  fun slotState(): String {
    val state = state()
    val decision = decide(exists(flag), optedOut(), flagTime(), state)
    return when {
      decision.reason == "off" -> "off"
      !decision.live -> "native"
      state.armedAt > 0 -> "trial"
      else -> "live"
    }
  }

  /** The surface reported its first frame: this open is good, strikes reset. */
  @Synchronized
  fun ready() {
    val state = state()
    if (state.tripped) return
    if (state.strikes != 0 || state.armedAt != 0L) save(State())
  }

  /** The surface closed cleanly before its first frame (dismissed, not crashed): not a strike. */
  @Synchronized
  fun disarm() {
    val state = state()
    if (!state.tripped && state.armedAt != 0L) save(state.copy(armedAt = 0))
  }

  /** No first frame in time: one strike. */
  @Synchronized
  fun timedOut(): State = strike(state().copy(armedAt = 0), "first-frame-timeout").also(::save)

  /** An explicit fallback: trip at once, [reason] kept for diagnosis. */
  @Synchronized
  fun trip(reason: String): State =
    state().copy(armedAt = 0, trippedAt = clock(), reason = reason.take(MAX_REASON)).also(::save)

  private fun strike(state: State, reason: String): State {
    val strikes = state.strikes + 1
    return if (strikes >= MAX_STRIKES) state.copy(strikes = strikes, armedAt = 0, trippedAt = clock(), reason = reason)
    else state.copy(strikes = strikes, armedAt = 0, reason = reason)
  }

  private fun flagTime(): Long = try { flag.lastModified() } catch (_: SecurityException) { 0L }

  private fun save(state: State) {
    try {
      val tmp = File(filesDir, "${stateFile.name}.tmp")
      tmp.writeText(state.toJson().toString())
      if (!tmp.renameTo(stateFile)) tmp.delete()
    } catch (_: IOException) {
      // A full or read-only disk: the in-memory decision for this open still stands.
    } catch (_: SecurityException) {
    }
  }

  companion object {
    /** The live shell's one opt-in; the same file Home's desktop switch reads (LiveHomeSwitch.FLAG_FILE). */
    const val MASTER_FLAG = "live_home_surface"
    const val MAX_STRIKES = 2
    /** The first-frame watchdog for surfaces opened on demand (the desktop allows a cold host 8 s). */
    const val FIRST_FRAME_TIMEOUT_MS = 1_500L
    private const val MAX_REASON = 200
    private val SURFACE_NAME = Regex("[a-z][a-z0-9_]{0,31}")

    const val CONTROL_CENTER = "control_center"
    const val LOCK_CANVAS = "lock_canvas"
    const val SYS_APPS = "sys_apps"
    /** The resident live island along the top edge (liveshell/island/LiveIslandLauncher.kt). */
    const val ISLAND = "island"
    const val HOME = "home"

    private fun exists(file: File): Boolean = try { file.exists() } catch (_: SecurityException) { false }

    /**
     * The pure rule. Master switch off or surface opted out → NATIVE. Tripped → NATIVE unless the master switch was
     * touched after the trip (an explicit new opt-in), which re-arms. Otherwise LIVE.
     */
    fun decide(optedIn: Boolean, optedOut: Boolean, flagModifiedAt: Long, state: State): Decision = when {
      !optedIn -> Decision(Mode.NATIVE, "off")
      optedOut -> Decision(Mode.NATIVE, "surface-off")
      state.tripped && flagModifiedAt <= state.trippedAt -> Decision(Mode.NATIVE, "tripped:${state.reason}")
      else -> Decision(Mode.LIVE, if (state.tripped) "re-armed" else "on")
    }
  }
}
