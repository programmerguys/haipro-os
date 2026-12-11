package org.agentos.agent.bridge.livehosts

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import com.facebook.react.ReactApplication
import com.facebook.react.ReactHost
import com.facebook.react.interfaces.fabric.ReactSurface
import com.facebook.react.modules.core.DefaultHardwareBackBtnHandler
import java.lang.ref.WeakReference

/**
 * An Activity that shows one live React root (`LiveLockCanvasRoot`, `LiveSysAppsRoot`) from the app's shared React
 * host, and gets out of the way the moment anything is wrong:
 *
 * - [LiveSurfaceGate.begin] decides first. NATIVE (switch off, opted out, breaker tripped) → [onNative] before any
 *   React work, so with `live_home_surface` absent these Activities do nothing but hand over.
 * - The first-frame watchdog: no `reportReady` within [LiveSurfaceGate.FIRST_FRAME_TIMEOUT_MS] → [onNative]. A
 *   timeout while the shared React host has no context yet (a cold process still loading the bundle) is not the
 *   surface's fault and is not a strike; any other is.
 * - JS fallback (`requestNativeFallback`, an error boundary), a surface that cannot be built, or a throw while
 *   building → trip + [onNative].
 *
 * The Activity is its own window: it never overlays another app's touches, and finishing it is always a full
 * recovery. Main thread throughout; JS signals arrive through [LiveSurfaces].
 *
 * It must be an [AppCompatActivity] (and so wear an AppCompat theme, `Theme.Taku.LiveSurface.Translucent` in the
 * module manifest): the shared React host hands it to Expo's `AppContext.onHostResume` / `onHostDestroy`, which
 * `check(activity is AppCompatActivity)` and would otherwise throw on the main thread and take the whole app
 * process down with it (main@1aaddebb on the Pixel 9). A host lifecycle call that throws anyway is caught here and
 * trips this surface's breaker instead.
 */
abstract class LiveSurfaceActivity : AppCompatActivity(), DefaultHardwareBackBtnHandler {
  /** The AppRegistry root (index.ts). */
  protected abstract val component: String
  /** The gate's surface name ([LiveSurfaceGate.LOCK_CANVAS], …). */
  protected abstract val surfaceName: String

  /** Initial props for the root, in dp. Called once, after the gate allowed the open. */
  protected abstract fun initialProps(): Bundle

  /** The surface is not (or no longer) shown: hand over to the native equivalent. Default: just finish. */
  protected open fun onNative(reason: String) { finish() }

  /** The first frame is on screen. */
  protected open fun onLiveReady() {}

  /** A reason not to open at all, checked before the gate (no strike, nothing armed); null to go on. */
  protected open fun refusal(): String? = null

  protected val gate: LiveSurfaceGate by lazy { LiveSurfaceGate(applicationContext.filesDir, surfaceName) }
  protected val main = Handler(Looper.getMainLooper())

  private var host: ReactHost? = null
  private var surface: ReactSurface? = null
  /** Armed and waiting for a first frame. */
  private var armed = false
  var ready = false
    private set
  /** The surface was dropped (gate, fallback, timeout); nothing React runs any more. */
  var fellBack = false
    private set

  private val watchdog = Runnable {
    if (ready || fellBack) return@Runnable
    val cold = host?.currentReactContext == null
    Log.w(TAG, "$component: no first frame in ${LiveSurfaceGate.FIRST_FRAME_TIMEOUT_MS} ms (cold=$cold)")
    if (cold) gate.disarm() else gate.timedOut()
    armed = false
    fallBack(if (cold) "cold-host-timeout" else "first-frame-timeout")
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    WindowCompat.setDecorFitsSystemWindows(window, false)
    onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
      // JS's BackHandler first (Files walks up its folders); unhandled comes back as invokeDefaultOnBackPressed.
      override fun handleOnBackPressed() {
        val react = host
        if (react == null || fellBack || !react.onBackPressed()) invokeDefaultOnBackPressed()
      }
    })
    refusal()?.let { reason -> fellBack = true; Log.i(TAG, "$component refused: $reason"); onNative("refused:$reason"); return }
    val decision = try { gate.begin() } catch (e: RuntimeException) { LiveSurfaceGate.Decision(LiveSurfaceGate.Mode.NATIVE, "gate-error") }
    Log.i(TAG, "$component mode=${decision.mode} reason=${decision.reason}")
    if (!decision.live) { fellBack = true; onNative("gate:${decision.reason}"); return }
    armed = true
    LiveSurfaces.attach(surfaceName, this)
    val react = (application as? ReactApplication)?.reactHost
    if (react == null) { fail("no-react-host"); return }
    host = react
    val frame = FrameLayout(this)
    setContentView(frame)
    try {
      val created = react.createSurface(this, component, initialProps())
      surface = created
      created.start()
      val view = created.view ?: run { fail("no-surface-view"); return }
      (view.parent as? ViewGroup)?.removeView(view)
      frame.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    } catch (e: RuntimeException) {
      Log.e(TAG, "cannot start $component", e)
      fail("surface-start")
      return
    }
    main.postDelayed(watchdog, LiveSurfaceGate.FIRST_FRAME_TIMEOUT_MS)
  }

  override fun onResume() {
    super.onResume()
    val react = host ?: return
    if (fellBack) return
    try {
      react.onHostResume(this, this)
    } catch (e: RuntimeException) {
      // A host that rejects this Activity must cost one surface, never the process (Home lives in it too).
      Log.e(TAG, "$component: onHostResume threw", e)
      fail("host-resume")
    }
  }

  override fun onPause() {
    hostCall("onHostPause") { it.onHostPause(this) }
    super.onPause()
  }

  override fun onDestroy() {
    main.removeCallbacks(watchdog)
    LiveSurfaces.detach(surfaceName, this)
    // Closed before the first frame without crashing (the user left, the screen went off): not a strike.
    if (armed && !ready) runCatching { gate.disarm() }
    stopSurface()
    hostCall("onHostDestroy") { it.onHostDestroy(this) }
    host = null
    super.onDestroy()
  }

  /** React found nothing to do with Back. */
  override fun invokeDefaultOnBackPressed() { finish() }

  internal fun jsReady() {
    if (ready || fellBack) return
    ready = true
    armed = false
    main.removeCallbacks(watchdog)
    runCatching { gate.ready() }
    onLiveReady()
  }

  internal fun jsFallback(reason: String) {
    Log.i(TAG, "$component JS fallback: $reason")
    runCatching { gate.trip("js:$reason") }
    armed = false
    fallBack("js:$reason")
  }

  private fun fail(reason: String) {
    runCatching { gate.trip("native:$reason") }
    armed = false
    fallBack("native:$reason")
  }

  private fun fallBack(reason: String) {
    if (fellBack) return
    fellBack = true
    main.removeCallbacks(watchdog)
    stopSurface()
    onNative(reason)
  }

  /** A host lifecycle call on the way out: a throw is logged, never rethrown (the Activity is going anyway). */
  private inline fun hostCall(what: String, call: (ReactHost) -> Unit) {
    val react = host ?: return
    try { call(react) } catch (e: RuntimeException) { Log.w(TAG, "$component: $what threw", e) }
  }

  private fun stopSurface() {
    val old = surface ?: return
    surface = null
    runCatching { old.stop() }
  }

  /** System bar heights in dp, known before the first layout (insets are not). */
  protected fun barInsetsDp(): Pair<Double, Double> {
    val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
    fun dimen(name: String): Double {
      @Suppress("DiscouragedApi") val id = resources.getIdentifier(name, "dimen", "android")
      return if (id == 0) 0.0 else resources.getDimensionPixelSize(id) / density.toDouble()
    }
    return dimen("status_bar_height") to dimen("navigation_bar_height")
  }

  private companion object {
    const val TAG = "TakuLiveSurface"
  }
}

/**
 * Where the JS modules (`TakuLockCanvas`, `TakuSysApps`) find the Activity showing their surface. Weak: a module
 * never keeps an Activity alive. Signals are posted to the main thread.
 */
object LiveSurfaces {
  private val main = Handler(Looper.getMainLooper())
  private val shown = HashMap<String, WeakReference<LiveSurfaceActivity>>()

  @Synchronized internal fun attach(surface: String, activity: LiveSurfaceActivity) { shown[surface] = WeakReference(activity) }

  @Synchronized internal fun detach(surface: String, activity: LiveSurfaceActivity) {
    if (shown[surface]?.get() === activity) shown.remove(surface)
  }

  @Synchronized fun current(surface: String): LiveSurfaceActivity? = shown[surface]?.get()

  fun ready(surface: String) { main.post { current(surface)?.jsReady() } }

  fun fallback(surface: String, reason: String) { main.post { current(surface)?.jsFallback(reason) } }

  /** Finishes the surface's Activity if one is up (a golden fallback asked from elsewhere). */
  fun close(surface: String) { main.post { current(surface)?.finish() } }
}
