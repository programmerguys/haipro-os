package org.agentos.agent.bridge.liveshell.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Region
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import com.facebook.react.ReactApplication
import com.facebook.react.interfaces.fabric.ReactSurface
import java.lang.reflect.Field
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * The live shell's full-screen overlay window (control center / notification shade) and the one place its touch
 * plan reaches the window manager. Three layers keep a third-party app usable whatever React does:
 *
 * 1. The window is added `FLAG_NOT_TOUCHABLE` and goes back to it for every [TouchPlan.PassThrough]
 *    ([TouchableRegionController]: empty list, lease expired, JS fault, React destroyed, apply failure).
 * 2. While React holds a claim the window is touchable only inside the claimed rectangles, through the window's
 *    touchable region ([InsetsRegionHook], the hidden `OnComputeInternalInsetsListener` SystemUI's island uses).
 *    Without that API the claim is refused natively and the window stays pass-through (`regionApi: false`).
 * 3. [GuardFrame] drops any gesture that does not start inside a live claim, and a throw while dispatching
 *    releases everything.
 *
 * Opacity: the window asks to be a trusted overlay (`setTrustedOverlay`, INTERNAL_SYSTEM_WINDOW); refused, it
 * draws at 0.8 so Android 12+'s untrusted-touch occlusion never swallows touches meant for the app beneath.
 *
 * Main thread for everything except [controller], which JS drives from its own thread.
 *
 * [heightDp] null is the full-screen window (control center). A number makes it a band of that height along the top
 * edge (the live island, LiveIslandLauncher.kt): less of the screen is ever covered, and with [releaseOnOutside] a
 * touch outside the band (`ACTION_OUTSIDE`) releases every claim, so an expanded island hands touches back by itself.
 */
class OverlayWindowHost(
  context: Context,
  private val heightDp: Int? = null,
  private val windowTitle: String = "TakuLiveShellOverlay",
  private val releaseOnOutside: Boolean = false,
) {
  private val context = context.applicationContext
  private val main = Handler(Looper.getMainLooper())
  private val windows = this.context.getSystemService(WindowManager::class.java)
  private val hook: InsetsRegionHook? by lazy { InsetsRegionHook.resolve() }
  private val releaseListeners = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()
  private val hiddenListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

  val controller = TouchableRegionController(
    clock = SystemClock::uptimeMillis,
    screen = ::screen,
    onPlan = { plan ->
      if (plan is TouchPlan.PassThrough) releaseListeners.forEach { runCatching { it(plan.reason) } }
      main.post(::apply)
    },
    // Read off the main thread: both fields are written on main before the window turns touchable.
    canClaim = { claimable },
  )

  private var frame: GuardFrame? = null
  private var params: WindowManager.LayoutParams? = null
  private var surface: ReactSurface? = null
  private var hookToken: Any? = null
  /** The window is up and its region hook installed. */
  @Volatile private var claimable = false
  private val touchable = Region()
  private val tick = Runnable { controller.expireIfDue(); schedule() }

  /** `systemAlert` | `applicationOverlay` | `unavailable` | `none`. */
  @Volatile var fidelity: String = "none"
    private set
  @Volatile var trusted: Boolean = false
    private set

  fun addReleaseListener(listener: (String) -> Unit) { releaseListeners += listener }
  fun removeReleaseListener(listener: (String) -> Unit) { releaseListeners -= listener }
  /** Called after the window was removed, by any path (LiveControlCenterLauncher ends its session on it). */
  fun addHiddenListener(listener: () -> Unit) { hiddenListeners += listener }
  fun removeHiddenListener(listener: () -> Unit) { hiddenListeners -= listener }

  /** Adds the window with [component] in it (pass-through until React claims). Main thread. */
  fun show(component: String, props: Bundle): Map<String, Any?> {
    if (frame != null) return status()
    val host = (context as? ReactApplication)?.reactHost ?: return status("noReactHost")
    val root = GuardFrame(context, controller, releaseOnOutside)
    var created: ReactSurface? = null
    try {
      created = host.createSurface(context, component, props).also { it.start() }
      created.view?.let { view ->
        (view.parent as? ViewGroup)?.removeView(view)
        root.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
      }
    } catch (e: RuntimeException) {
      Log.w(TAG, "cannot build $component", e)
      runCatching { created?.stop() }
      return status("surfaceFailed")
    }
    for (type in listOf(TYPE_SYSTEM_ALERT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)) {
      val attempt = params(type)
      try {
        windows.addView(root, attempt)
        fidelity = if (type == TYPE_SYSTEM_ALERT) "systemAlert" else "applicationOverlay"
        frame = root
        params = attempt
        surface = created
        hookToken = hook?.let { h -> runCatching { h.install(root, ::currentRegion) { controller.fault("insetsCallback") } }.getOrNull() }
        claimable = hookToken != null
        controller.clear("shown")
        apply()
        return status()
      } catch (refused: RuntimeException) {
        // BadTokenException / SecurityException: try the next type.
      }
    }
    runCatching { created?.stop() }
    fidelity = "unavailable"
    return status("windowRefused")
  }

  /** Removes the window and stops its surface. Main thread; safe when nothing is shown. */
  fun hide(): Map<String, Any?> {
    claimable = false
    controller.clear("hidden")
    main.removeCallbacks(tick)
    val root = frame
    if (root != null) {
      hookToken?.let { token -> runCatching { hook?.uninstall(root, token) } }
      runCatching { windows.removeViewImmediate(root) }
    }
    runCatching { surface?.stop() }
    frame = null
    params = null
    surface = null
    hookToken = null
    if (root != null) hiddenListeners.forEach { runCatching { it() } }
    return status()
  }

  fun status(error: String? = null): Map<String, Any?> = controller.status() + mapOf(
    "shown" to (frame != null), "fidelity" to fidelity, "trusted" to trusted,
    "regionApi" to (hook != null), "error" to error,
  )

  /** Applies whatever the controller says now (posted plans may arrive late or twice; the latest wins). */
  private fun apply() {
    val root = frame ?: return
    val layout = params ?: return
    val plan = controller.current
    if (plan is TouchPlan.Regions && (hook == null || hookToken == null)) {
      controller.fault("noRegionApi")
      return
    }
    touchable.setEmpty()
    if (plan is TouchPlan.Regions) plan.rects.forEach { touchable.op(it.left, it.top, it.right, it.bottom, Region.Op.UNION) }
    val flags = if (plan is TouchPlan.Regions) layout.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
      else layout.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
    try {
      if (flags != layout.flags) {
        layout.flags = flags
        windows.updateViewLayout(root, layout)
      }
      root.requestLayout()
      root.invalidate()
    } catch (e: RuntimeException) {
      Log.w(TAG, "cannot apply touch plan", e)
      layout.flags = layout.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
      runCatching { windows.updateViewLayout(root, layout) }
      if (plan is TouchPlan.Regions) controller.fault("applyFailed")
    }
    schedule()
  }

  private fun schedule() {
    main.removeCallbacks(tick)
    val at = controller.nextDeadline() ?: return
    main.postDelayed(tick, (at - SystemClock.uptimeMillis()).coerceAtLeast(0) + 1)
  }

  private fun currentRegion(): Region = touchable

  private fun screen(): TouchableRegionController.Screen {
    val bounds = windows.maximumWindowMetrics.bounds
    val density = context.resources.displayMetrics.density
    val height = heightPx(density)?.coerceAtMost(bounds.height()) ?: bounds.height()
    return TouchableRegionController.Screen(bounds.width(), height, density)
  }

  private fun heightPx(density: Float): Int? = heightDp?.let { (it * density).toInt().coerceAtLeast(1) }

  private fun params(type: Int) = WindowManager.LayoutParams(
    WindowManager.LayoutParams.MATCH_PARENT,
    heightPx(context.resources.displayMetrics.density) ?: WindowManager.LayoutParams.MATCH_PARENT,
    type,
    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
      WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
      WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
      (if (releaseOnOutside) WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH else 0),
    PixelFormat.TRANSLUCENT,
  ).apply {
    gravity = Gravity.TOP or Gravity.START
    title = windowTitle
    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    if (Build.VERSION.SDK_INT >= 30) fitInsetsTypes = 0
    trusted = trust(this)
    alpha = TouchableRegionController.windowAlpha(trusted)
  }

  /** `LayoutParams.setTrustedOverlay()` is hidden API: false when it is not there or refused. */
  private fun trust(params: WindowManager.LayoutParams): Boolean = try {
    WindowManager.LayoutParams::class.java.getMethod("setTrustedOverlay").invoke(params)
    true
  } catch (_: ReflectiveOperationException) {
    false
  } catch (_: RuntimeException) {
    false
  }

  /** Layer 3: a gesture that starts outside a live claim never reaches React; a throw while dispatching releases. */
  @SuppressLint("ViewConstructor")
  internal class GuardFrame(
    context: Context,
    private val controller: TouchableRegionController,
    private val releaseOnOutside: Boolean = false,
  ) : FrameLayout(context) {
    private var tracking = false

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
      // A touch outside the window: the island folds (JS hears `outside` on onTouchReleased) and the touch itself
      // already went to the app beneath. This cannot tell compact from expanded, so a compact island claims its
      // capsule straight back on `outside` (islandModel.ts createIslandClaim).
      if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
        if (releaseOnOutside) controller.clear(REASON_OUTSIDE)
        return false
      }
      if (event.actionMasked == MotionEvent.ACTION_DOWN) tracking = controller.accepts(event.rawX, event.rawY)
      if (!tracking) return false
      val handled = dispatchSafely(event)
      if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) tracking = false
      return handled
    }

    private fun dispatchSafely(event: MotionEvent): Boolean = try {
      super.dispatchTouchEvent(event)
    } catch (e: RuntimeException) {
      Log.w(TAG, "touch dispatch threw; releasing the overlay", e)
      tracking = false
      controller.fault("dispatch")
      false
    }
  }

  internal companion object {
    const val TAG = "TakuLiveOverlay"
    const val REASON_OUTSIDE = "outside"
    /** Deprecated for ordinary apps; the app holds INTERNAL_SYSTEM_WINDOW, which still allows it. */
    @Suppress("DEPRECATION") const val TYPE_SYSTEM_ALERT = WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
  }
}

/**
 * The window's touchable region through the hidden `ViewTreeObserver.OnComputeInternalInsetsListener` (the API
 * SystemUI's island card uses, island/IslandCardWindow.kt). Everything is resolved up front ([resolve]) so a
 * platform without it is known before the window ever turns touchable; a failure inside the callback reports
 * [onFailure] and leaves an empty region (touch nowhere), never the whole frame.
 */
internal class InsetsRegionHook private constructor(
  private val listenerType: Class<*>,
  private val add: Method,
  private val remove: Method,
  private val setTouchableInsets: Method,
  private val touchableRegion: Field,
  private val regionMode: Int,
) {
  fun install(view: View, region: () -> Region, onFailure: () -> Unit): Any {
    val handler = InvocationHandler { proxy, method, args ->
      when (method.name) {
        "onComputeInternalInsets" -> {
          val info = args?.getOrNull(0)
          try {
            setTouchableInsets.invoke(info, regionMode)
            (touchableRegion.get(info) as Region).set(region())
          } catch (e: Exception) {
            runCatching { (touchableRegion.get(info) as Region).setEmpty() }
            onFailure()
          }
          null
        }
        "equals" -> proxy === args?.getOrNull(0)
        "hashCode" -> System.identityHashCode(proxy)
        "toString" -> "TakuLiveOverlayInsets"
        else -> null
      }
    }
    val listener = Proxy.newProxyInstance(listenerType.classLoader, arrayOf(listenerType), handler)
    add.invoke(view.viewTreeObserver, listener)
    return listener
  }

  fun uninstall(view: View, token: Any) {
    remove.invoke(view.viewTreeObserver, token)
  }

  companion object {
    fun resolve(): InsetsRegionHook? = try {
      val observer = Class.forName("android.view.ViewTreeObserver")
      val listener = Class.forName("android.view.ViewTreeObserver\$OnComputeInternalInsetsListener")
      val info = Class.forName("android.view.ViewTreeObserver\$InternalInsetsInfo")
      InsetsRegionHook(
        listenerType = listener,
        add = observer.getMethod("addOnComputeInternalInsetsListener", listener),
        remove = observer.getMethod("removeOnComputeInternalInsetsListener", listener),
        setTouchableInsets = info.getMethod("setTouchableInsets", Int::class.javaPrimitiveType),
        touchableRegion = info.getField("touchableRegion"),
        regionMode = info.getField("TOUCHABLE_INSETS_REGION").getInt(null),
      )
    } catch (_: ReflectiveOperationException) {
      null
    } catch (_: RuntimeException) {
      null
    } catch (_: LinkageError) {
      null
    }
  }
}
