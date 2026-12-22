package org.agentos.agent.home.livehome

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.viewinterop.AndroidView
import com.facebook.react.ReactApplication
import com.facebook.react.interfaces.fabric.ReactSurface

/**
 * Owns the live desktop for one Home screen: the decision (switch + breaker), one `LiveHomeRoot`
 * React surface on the app's shared React host, and the first-frame watchdog.
 *
 * The surface is an ordinary in-process React view (not a SurfaceView carrying a SurfacePackage like
 * the -1 page's), so the pager dropping and re-adding the main desktop page only re-parents it; the
 * React tree, its state and its subscriptions keep running in between. The -1 page's
 * MinusOneSurfaceLayer stays as it is, outside the pager.
 *
 * Until JavaScript reports its first frame the native desktop stays composed on top (the React view
 * sits under it at alpha 0), so a cold React host never shows a blank page. Any fallback (JS asked,
 * the surface could not start, the first frame never came) flips [live] off and Home composes the
 * native desktop alone, in the same frame.
 */
class LiveHomeHost private constructor(
  private val activity: Activity,
  private val switch: LiveHomeSwitch,
  private val initialProps: Bundle,
) {
  /** Compose reads these: [live] false means the golden desktop alone. */
  var live by mutableStateOf(true)
    private set
  var contentHeight by mutableStateOf(320)
    private set
  var ready by mutableStateOf(false)
    private set

  private var surface: ReactSurface? = null
  private var frameHold: HomeFrameHold? = null
  private val main = Handler(Looper.getMainLooper())
  private val watchdog = Runnable {
    if (live && !ready) {
      Log.w(TAG, "no first frame in ${LiveHomeSwitch.FIRST_FRAME_TIMEOUT_MS} ms; golden desktop")
      switch.timedOut()
      fallBack()
    }
  }
  private var watching = false

  /** The surface's view, detached from any previous parent; null (and fallen back) when it cannot start. */
  fun view(): View? {
    if (!live) return null
    surface?.view?.let { view -> (view.parent as? ViewGroup)?.removeView(view); return view }
    val host = (activity.application as? ReactApplication)?.reactHost
    if (host == null) { fail("no-react-host"); return null }
    return try {
      val created = host.createSurface(activity, COMPONENT, initialProps)
      created.start()
      surface = created
      if (!watching) { watching = true; main.postDelayed(watchdog, LiveHomeSwitch.FIRST_FRAME_TIMEOUT_MS) }
      created.view?.also { view ->
        (view.parent as? ViewGroup)?.removeView(view)
        if (!initialProps.getBoolean("calendar")) {
          frameHold = HomeFrameHold(activity, view, visible = { live }, ready = { ready })
        }
      } ?: run { fail("no-surface-view"); null }
    } catch (e: RuntimeException) {
      Log.e(TAG, "cannot start $COMPONENT", e)
      fail("surface-start")
      null
    }
  }

  fun onSignal(signal: LiveHomeRuntime.Signal) {
    when (signal) {
      is LiveHomeRuntime.Signal.CalendarHeight -> if (live && initialProps.getBoolean("calendar")) {
        contentHeight = signal.dp
      }
      LiveHomeRuntime.Signal.Ready -> if (live) { ready = true; main.removeCallbacks(watchdog) }
      is LiveHomeRuntime.Signal.Fallback -> { Log.i(TAG, "JS fallback: ${signal.reason}"); fallBack() }
    }
  }

  fun dispose() {
    main.removeCallbacks(watchdog)
    // Torn down before the first frame without crashing: not the live desktop's fault.
    if (live && !ready) switch.disarm()
    stopSurface()
  }

  private fun fail(reason: String) {
    switch.trip("native:$reason")
    fallBack()
  }

  private fun fallBack() {
    if (!live) return
    live = false
    frameHold?.clear()
    // The golden native desktop is light: its dark status bar icons come back with it, whichever path got here.
    LiveStatusBar.reset()
    main.removeCallbacks(watchdog)
    // Compose drops the AndroidView in this frame; stop the React tree once it is off screen.
    main.post { stopSurface() }
  }

  private fun stopSurface() {
    frameHold?.dispose()
    frameHold = null
    val old = surface ?: return
    surface = null
    runCatching { old.stop() }
  }

  companion object {
    const val COMPONENT = "LiveHomeRoot"
    private const val TAG = "TakuLiveHome"

    /**
     * A host when the live desktop is switched on and the breaker allows it; null otherwise, and then
     * nothing here runs. Arms the breaker (see [LiveHomeSwitch.begin]).
     */
    fun create(activity: Activity, topInset: Dp, bottomInset: Dp): LiveHomeHost? =
      createLive(activity, topInset, bottomInset).also { if (it == null) LiveStatusBar.reset() }

    // This overlay has no system bar ownership. A native-only calendar retains Home's colours.
    fun calendar(activity: Activity): LiveHomeHost? = createLive(activity, Dp(0f), Dp(0f), calendar = true)

    /** Null keeps the native desktop; [create] then resets the status bar a previous live desktop may have set. */
    private fun createLive(activity: Activity, topInset: Dp, bottomInset: Dp, calendar: Boolean = false): LiveHomeHost? {
      val switch = LiveHomeRuntime.switch(activity)
      if (!switch.optedIn) return null
      val decision = runCatching { switch.begin() }.getOrElse { LiveHomeSwitch.Decision(LiveHomeSwitch.Mode.NATIVE, "error") }
      Log.i(TAG, "mode=${decision.mode} reason=${decision.reason}")
      if (decision.mode != LiveHomeSwitch.Mode.LIVE) return null
      LiveHomeRuntime.registerGoldenCloser()
      val props = Bundle().apply {
        // The desktop's own clear area, in dp: the status bar above, the AI entry strip below.
        if (calendar) putBoolean("calendar", true)
        putDouble("topInset", topInset.value.toDouble())
        putDouble("bottomInset", bottomInset.value.toDouble())
      }
      return LiveHomeHost(activity, switch, props)
    }
  }
}

/**
 * The main desktop page in live mode. [native] is the golden desktop page: shown alone once [host]
 * fell back, and on top of the (invisible) React view until its first frame.
 */
@Composable
fun LiveHomePage(host: LiveHomeHost, native: @Composable () -> Unit) {
  if (!host.live) { native(); return }
  Box(Modifier.fillMaxSize()) {
    val ready = host.ready
    AndroidView(
      factory = { context -> host.view() ?: FrameLayout(context) },
      modifier = Modifier.fillMaxSize().graphicsLayer { alpha = if (ready) 1f else 0f },
    )
    if (!ready) native()
  }
}

/**
 * Screen-level wiring, composed once per Home screen (never inside the pager, which drops pages):
 * listens for the bridge's ready/fallback signals and disposes [host] with the screen.
 */
@Composable
fun LiveHomeLifecycle(host: LiveHomeHost?) {
  if (host == null) return
  LaunchedEffect(host) { LiveHomeRuntime.signals.collect(host::onSignal) }
  DisposableEffect(host) { onDispose { host.dispose() } }
}
