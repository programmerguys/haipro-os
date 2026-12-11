package org.agentos.agent.bridge.liveshell.island

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.facebook.react.ReactApplication
import org.agentos.agent.bridge.livehosts.LiveSurfaceGate
import org.agentos.agent.bridge.liveshell.overlay.OverlayWindowHost

/**
 * The resident live island: `LiveIsland` (src/liveshell/LiveIslandRoot.tsx) in its own touch-pass-through band just
 * below the status bar (`avoidStatusBar`: the status bar window is layered above this one, so a capsule inside its
 * frame is drawn under its icons and every tap on it goes to SystemUI; overlay/BandPlacement.kt). It reuses the control center's window machinery ([OverlayWindowHost] and
 * its [org.agentos.agent.bridge.liveshell.overlay.TouchableRegionController] red line) in a second, smaller window.
 *
 * Never stuck, never in the way:
 * - [LiveSurfaceGate] (`island`) first: nothing shows unless `files/live_home_surface` exists, `live_island_off` does
 *   not, and the breaker is not tripped. [ensure] re-checks on every call and takes a shown island down when the
 *   switch went off.
 * - The band is [BAND_DP] tall and `FLAG_NOT_TOUCHABLE` by default. The compact capsule claims only its own pill;
 *   the expanded card claims the band, and a touch outside the band releases every claim (`outside`).
 * - First-frame watchdog: no [ready] within [LiveSurfaceGate.FIRST_FRAME_TIMEOUT_MS] → the window is removed (a strike,
 *   unless the React host had no context yet). Any JS fault removes the window and trips the breaker.
 *
 * Main thread for the session; [ready] and [onFault] may come from the JS thread and are posted.
 */
object LiveIslandLauncher {
  const val ACTION_SHOW = "org.agentos.agent.action.SHOW_LIVE_ISLAND"
  const val ACTION_HIDE = "org.agentos.agent.action.HIDE_LIVE_ISLAND"
  const val COMPONENT = "LiveIsland"
  /** Capsule row + room for the expanded card; everything below stays the app's, untouched. */
  const val BAND_DP = 240
  private const val TAG = "TakuLiveIsland"

  private val main = Handler(Looper.getMainLooper())

  private class Session(val app: Context, val gate: LiveSurfaceGate) {
    var ready = false
  }

  @Volatile private var window: OverlayWindowHost? = null
  private var session: Session? = null
  private val watchdog = Runnable { timedOut() }

  /** The island's one window; it outlives module instances (a hot cut recreates modules, not the window). */
  @Synchronized fun host(context: Context): OverlayWindowHost =
    window ?: OverlayWindowHost(context.applicationContext, BAND_DP, "TakuLiveIsland", releaseOnOutside = true, avoidStatusBar = true).also { window = it }

  fun existing(): OverlayWindowHost? = window

  /** Whether the island is up now (main thread). */
  val shown: Boolean get() = session != null

  /** Shows the island when the gate allows it, hides it when the gate no longer does; otherwise nothing. */
  fun ensure(context: Context, source: String) {
    val app = context.applicationContext
    main.post { ensureNow(app, source) }
  }

  fun hide(reason: String) { main.post { closeNow(reason) } }

  /** `LiveIsland` drew its first frame (TakuLiveIsland.reportReady). */
  fun ready() {
    main.post {
      val current = session ?: return@post
      if (current.ready) return@post
      current.ready = true
      main.removeCallbacks(watchdog)
      runCatching { current.gate.ready() }
    }
  }

  /** JS reported a fault, or the React context went away: remove the window, not just its touches. */
  fun onFault(reason: String) {
    main.post {
      val current = session ?: return@post
      if (reason.startsWith("js:")) runCatching { current.gate.trip(reason) }
      closeNow("fault:$reason")
    }
  }

  private fun ensureNow(app: Context, source: String) {
    val gate = LiveSurfaceGate(app.filesDir, LiveSurfaceGate.ISLAND)
    if (session != null) {
      val still = try { gate.decide().live } catch (e: RuntimeException) { false }
      if (!still) closeNow("gate-off")
      return
    }
    val decision = try { gate.begin() } catch (e: RuntimeException) { LiveSurfaceGate.Decision(LiveSurfaceGate.Mode.NATIVE, "gate-error") }
    if (!decision.live) return
    Log.i(TAG, "show from $source: ${decision.reason}")
    val host = host(app)
    val status = try {
      host.show(COMPONENT, Bundle().apply { putString("source", source.take(32)) })
    } catch (e: RuntimeException) {
      Log.w(TAG, "show threw", e)
      runCatching { host.hide() }
      mapOf("shown" to false, "error" to "showThrew")
    }
    if (status["shown"] != true) {
      Log.w(TAG, "island not shown: ${status["error"]}")
      runCatching { gate.trip("native:${status["error"] ?: "notShown"}") }
      return
    }
    session = Session(app, gate)
    host.addHiddenListener(hidden)
    main.postDelayed(watchdog, LiveSurfaceGate.FIRST_FRAME_TIMEOUT_MS)
  }

  private val hidden: () -> Unit = { main.post { end(null) } }

  private fun timedOut() {
    val current = session ?: return
    if (current.ready) return
    val cold = (current.app as? ReactApplication)?.reactHost?.currentReactContext == null
    Log.w(TAG, "no first frame in ${LiveSurfaceGate.FIRST_FRAME_TIMEOUT_MS} ms (cold=$cold); hiding")
    runCatching { if (cold) current.gate.disarm() else current.gate.timedOut() }
    current.ready = true
    closeNow("first-frame-timeout")
  }

  private fun closeNow(reason: String) {
    end(reason) ?: return
    runCatching { window?.hide() }
  }

  private fun end(reason: String?): Session? {
    val current = session ?: return null
    session = null
    main.removeCallbacks(watchdog)
    window?.removeHiddenListener(hidden)
    if (!current.ready) runCatching { current.gate.disarm() }
    if (reason != null) Log.i(TAG, "hidden: $reason")
    return current
  }
}
