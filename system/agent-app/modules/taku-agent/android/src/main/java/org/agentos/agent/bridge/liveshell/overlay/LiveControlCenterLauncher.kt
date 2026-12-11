package org.agentos.agent.bridge.liveshell.overlay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.facebook.react.ReactApplication
import org.agentos.agent.bridge.livehosts.LiveSlots
import org.agentos.agent.bridge.livehosts.LiveSurfaceGate
import org.agentos.agent.bridge.livehosts.lock.LiveLockCanvas
import org.agentos.agent.bridge.livehosts.lock.LiveLockCanvasActivity
import org.agentos.agent.bridge.livehosts.sysapps.LiveSysApps
import org.agentos.agent.bridge.livehosts.sysapps.SysAppRoute
import org.agentos.agent.bridge.liveshell.island.LiveIslandLauncher

/**
 * Opens and closes the live control center (`LiveControlCenter` in [OverlayWindowHost]'s touch-pass-through window)
 * on demand: Home's top pull-down (taku-home HomeActivity), `TakuHomeBridge.openControlCenter()`, and the automation
 * broadcast [ACTION_OPEN] / [ACTION_CLOSE] / [ACTION_TOGGLE].
 *
 * Never stuck:
 * - [LiveSurfaceGate] first: nothing opens unless `files/live_home_surface` exists (and `live_control_center_off`
 *   does not, and the breaker is not tripped). Off, every entry is a no-op.
 * - The window starts `FLAG_NOT_TOUCHABLE` and only React's live, leased claims make parts of it touchable (that red
 *   line is [TouchableRegionController]'s, unchanged).
 * - First-frame watchdog: no `reportReady` within [LiveSurfaceGate.FIRST_FRAME_TIMEOUT_MS] → the window is removed
 *   (a strike, unless the React host had no context yet: a cold process is not the surface's fault).
 * - Any JS fault (error boundary, global handler) or the React context going away → the window is removed at once,
 *   not just made pass-through; a JS fault also trips the breaker.
 *
 * Main thread for the session; [ready] and [onFault] may come from the JS thread and are posted.
 */
object LiveControlCenterLauncher {
  const val ACTION_OPEN = "org.agentos.agent.action.OPEN_LIVE_CONTROL_CENTER"
  const val ACTION_CLOSE = "org.agentos.agent.action.CLOSE_LIVE_CONTROL_CENTER"
  const val ACTION_TOGGLE = "org.agentos.agent.action.TOGGLE_LIVE_CONTROL_CENTER"
  const val COMPONENT = OverlayWindowBridgeModule.DEFAULT_COMPONENT
  private const val TAG = "TakuLiveControlCenter"

  private val main = Handler(Looper.getMainLooper())

  private class Session(val app: Context, val gate: LiveSurfaceGate, val host: OverlayWindowHost) {
    var ready = false
  }

  private var session: Session? = null
  private val watchdog = Runnable { timedOut() }
  private val closer: (String) -> Unit = { reason -> close(reason) }

  /** Whether the control center is up now (main thread). */
  val shown: Boolean get() = session != null

  fun open(context: Context, source: String) {
    val app = context.applicationContext
    main.post { openNow(app, source) }
  }

  fun close(reason: String) { main.post { closeNow(reason) } }

  fun toggle(context: Context, source: String) {
    val app = context.applicationContext
    main.post { if (session != null) closeNow("toggle:$source") else openNow(app, source) }
  }

  /** `LiveControlCenter` drew its first frame (TakuOverlayWindow.reportReady). */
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

  private fun openNow(app: Context, source: String) {
    if (session != null) return
    val gate = LiveSurfaceGate(app.filesDir, LiveSurfaceGate.CONTROL_CENTER)
    val decision = try { gate.begin() } catch (e: RuntimeException) { LiveSurfaceGate.Decision(LiveSurfaceGate.Mode.NATIVE, "gate-error") }
    Log.i(TAG, "open from $source: mode=${decision.mode} reason=${decision.reason}")
    if (!decision.live) return
    val host = LiveOverlay.host(app)
    val status = try {
      host.show(COMPONENT, Bundle().apply { putString("source", source.take(32)) })
    } catch (e: RuntimeException) {
      Log.w(TAG, "show threw", e)
      runCatching { host.hide() }
      mapOf("shown" to false, "error" to "showThrew")
    }
    if (status["shown"] != true) {
      Log.w(TAG, "overlay not shown: ${status["error"]}")
      runCatching { gate.trip("native:${status["error"] ?: "notShown"}") }
      return
    }
    session = Session(app, gate, host)
    host.addHiddenListener(hidden)
    LiveSlots.registerCloser(LiveSurfaceGate.CONTROL_CENTER, closer)
    main.postDelayed(watchdog, LiveSurfaceGate.FIRST_FRAME_TIMEOUT_MS)
  }

  /** The window went away by any path (JS's own close button calls hide directly): end the session. */
  private val hidden: () -> Unit = { main.post { end(null) } }

  private fun timedOut() {
    val current = session ?: return
    if (current.ready) return
    val cold = (current.app as? ReactApplication)?.reactHost?.currentReactContext == null
    Log.w(TAG, "no first frame in ${LiveSurfaceGate.FIRST_FRAME_TIMEOUT_MS} ms (cold=$cold); closing")
    runCatching { if (cold) current.gate.disarm() else current.gate.timedOut() }
    current.ready = true // settled: closeNow must not disarm a strike away
    closeNow("first-frame-timeout")
  }

  private fun closeNow(reason: String) {
    val current = end(reason) ?: return
    runCatching { current.host.hide() }
  }

  private fun end(reason: String?): Session? {
    val current = session ?: return null
    session = null
    main.removeCallbacks(watchdog)
    current.host.removeHiddenListener(hidden)
    LiveSlots.unregisterCloser(LiveSurfaceGate.CONTROL_CENTER, closer)
    // Closed before its first frame without a fault (dismissed): not a strike.
    if (!current.ready) runCatching { current.gate.disarm() }
    if (reason != null) Log.i(TAG, "closed: $reason")
    return current
  }
}

/**
 * The live shell's automation entries, adb / DUMP holders only (the manifest guards it with
 * `android.permission.DUMP`; in-process callers use the launchers directly):
 *
 * ```
 * am broadcast -a org.agentos.agent.action.OPEN_LIVE_CONTROL_CENTER -p <package>     # also CLOSE_ / TOGGLE_
 * am broadcast -a org.agentos.agent.action.SHOW_LIVE_LOCK_CANVAS -p <package>
 * am broadcast -a org.agentos.agent.action.SET_LIVE_LOCK_STATUS -p <package> --es status '{"agent":"working",…}'
 * am broadcast -a org.agentos.agent.action.OPEN_LIVE_SYS_APP -p <package> --es tool calc
 * am broadcast -a org.agentos.agent.action.SHOW_LIVE_ISLAND -p <package>                  # also HIDE_
 * ```
 *
 * Starting an Activity from a broadcast is subject to background-activity-start rules; `am start` with the same
 * action (lock canvas) or `liveapp://<tool>` (system tools) is the reliable path for those two.
 */
class LiveHostsReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    when (intent.action) {
      LiveControlCenterLauncher.ACTION_OPEN -> LiveControlCenterLauncher.open(context, "broadcast")
      LiveControlCenterLauncher.ACTION_CLOSE -> LiveControlCenterLauncher.close("broadcast")
      LiveControlCenterLauncher.ACTION_TOGGLE -> LiveControlCenterLauncher.toggle(context, "broadcast")
      LiveLockCanvasActivity.ACTION_SHOW -> LiveLockCanvas.show(context)
      ACTION_SET_LOCK_STATUS -> LiveLockCanvas.store(context).publishStatus(intent.getStringExtra(EXTRA_STATUS))
      LiveIslandLauncher.ACTION_SHOW -> LiveIslandLauncher.ensure(context, "broadcast")
      LiveIslandLauncher.ACTION_HIDE -> LiveIslandLauncher.hide("broadcast")
      ACTION_OPEN_SYS_APP -> {
        val tool = intent.getStringExtra(EXTRA_TOOL)
        if (SysAppRoute.known(tool)) LiveSysApps.open(context, tool!!)
      }
    }
  }

  companion object {
    const val ACTION_SET_LOCK_STATUS = "org.agentos.agent.action.SET_LIVE_LOCK_STATUS"
    const val ACTION_OPEN_SYS_APP = "org.agentos.agent.action.OPEN_LIVE_SYS_APP"
    const val EXTRA_STATUS = "status"
    const val EXTRA_TOOL = "tool"
  }
}
