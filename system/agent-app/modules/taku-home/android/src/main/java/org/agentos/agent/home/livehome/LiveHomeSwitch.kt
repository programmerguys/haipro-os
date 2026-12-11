package org.agentos.agent.home.livehome

import org.json.JSONException
import org.json.JSONObject
import java.io.File

/**
 * Whether Home's main desktop page renders the React `LiveHomeRoot` or the native Compose desktop
 * (the golden desktop), and the breaker that keeps a bad live desktop from coming back.
 *
 * Opt-in, off by default: `adb shell run-as org.agentos.agent touch files/live_home_surface`, then
 * restart Home; delete the file to switch back. Without the file nothing in this package runs.
 *
 * The breaker borrows the A/B boot counter from bootloaders (and the hot-bundle slot watchdog): every
 * mount of the live desktop is *armed* until its JavaScript reports a first frame. A mount that never
 * got there (the process died, or the first frame missed [FIRST_FRAME_TIMEOUT_MS]) is a strike;
 * [MAX_STRIKES] in a row trip the breaker. An explicit fallback (the page's "back to native" button, its
 * error boundary, a surface that cannot start) trips it at once. A tripped breaker keeps the golden
 * desktop until someone opts in again: touching the switch file after the trip re-arms it.
 *
 * State is one small JSON file (`files/live_home_breaker.json`), separate from the hot-bundle slots.
 */
class LiveHomeSwitch(private val filesDir: File, private val clock: () -> Long = System::currentTimeMillis) {
  enum class Mode { LIVE, NATIVE }

  data class Decision(val mode: Mode, val reason: String)

  data class State(val strikes: Int = 0, val armedAt: Long = 0, val trippedAt: Long = 0, val reason: String = "") {
    val tripped: Boolean get() = trippedAt > 0
    fun toJson(): JSONObject = JSONObject().put("strikes", strikes).put("armedAt", armedAt).put("trippedAt", trippedAt).put("reason", reason)
  }

  private val flag = File(filesDir, FLAG_FILE)
  private val stateFile = File(filesDir, STATE_FILE)

  val optedIn: Boolean get() = runCatching { flag.exists() }.getOrDefault(false)

  @Synchronized
  fun state(): State = try {
    if (!stateFile.isFile) State() else JSONObject(stateFile.readText()).let {
      State(it.optInt("strikes"), it.optLong("armedAt"), it.optLong("trippedAt"), it.optString("reason"))
    }
  } catch (_: JSONException) { State() } catch (_: java.io.IOException) { State() }

  /** What Home should show, without changing anything. */
  @Synchronized
  fun decide(): Decision = decide(optedIn, flagTime(), state())

  /**
   * Home is about to mount the live desktop: settles the last mount (a mount still armed never reached
   * its first frame: one strike), then arms this one. NATIVE means mount the golden desktop instead.
   */
  @Synchronized
  fun begin(): Decision {
    var state = state()
    val first = decide(optedIn, flagTime(), state)
    if (first.mode == Mode.NATIVE) return first
    // decide() re-armed a breaker the user opted back into; start from a clean count.
    if (state.tripped) state = State()
    if (state.armedAt > 0) state = strike(state, "no-first-frame")
    if (state.tripped) { save(state); return Decision(Mode.NATIVE, "tripped:${state.reason}") }
    save(state.copy(armedAt = clock()))
    return Decision(Mode.LIVE, "armed")
  }

  /** The live desktop's JavaScript reported its first frame: this mount is good, strikes reset. */
  @Synchronized
  fun ready() {
    val state = state()
    if (state.tripped) return
    if (state.strikes != 0 || state.armedAt != 0L) save(State())
  }

  /**
   * The mount ended cleanly before its first frame (Home's screen was torn down, not crashed): not a
   * strike. A crash never gets here, so it stays armed and counts at the next [begin].
   */
  @Synchronized
  fun disarm() {
    val state = state()
    if (!state.tripped && state.armedAt != 0L) save(state.copy(armedAt = 0))
  }

  /** The first frame never came in time: one strike; Home shows the golden desktop for now either way. */
  @Synchronized
  fun timedOut(): State = strike(state().copy(armedAt = 0), "first-frame-timeout").also(::save)

  /** An explicit fallback: trip at once, with [reason] kept for diagnosis. */
  @Synchronized
  fun trip(reason: String): State = state().copy(armedAt = 0, trippedAt = clock(), reason = reason.take(MAX_REASON)).also(::save)

  private fun strike(state: State, reason: String): State {
    val strikes = state.strikes + 1
    return if (strikes >= MAX_STRIKES) state.copy(strikes = strikes, armedAt = 0, trippedAt = clock(), reason = reason)
    else state.copy(strikes = strikes, armedAt = 0, reason = reason)
  }

  private fun flagTime(): Long = runCatching { flag.lastModified() }.getOrDefault(0L)

  private fun save(state: State) {
    runCatching {
      val tmp = File(filesDir, "$STATE_FILE.tmp")
      tmp.writeText(state.toJson().toString())
      if (!tmp.renameTo(stateFile)) tmp.delete()
    }
  }

  companion object {
    const val FLAG_FILE = "live_home_surface"
    const val STATE_FILE = "live_home_breaker.json"
    const val MAX_STRIKES = 2
    /** Generous: a cold process may still be loading the shared React host when Home first shows. */
    const val FIRST_FRAME_TIMEOUT_MS = 8_000L
    private const val MAX_REASON = 200

    /**
     * The pure rule. Off → NATIVE. Tripped → NATIVE, unless the switch file was touched after the trip
     * (an explicit new opt-in), which re-arms. Otherwise LIVE.
     */
    fun decide(optedIn: Boolean, flagModifiedAt: Long, state: State): Decision = when {
      !optedIn -> Decision(Mode.NATIVE, "off")
      state.tripped && flagModifiedAt <= state.trippedAt -> Decision(Mode.NATIVE, "tripped:${state.reason}")
      else -> Decision(Mode.LIVE, if (state.tripped) "re-armed" else "on")
    }
  }
}
