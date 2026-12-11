package org.agentos.agent.home.livehome

import android.app.Activity
import android.os.Handler
import android.os.Looper
import androidx.core.view.WindowCompat
import java.lang.ref.WeakReference

/**
 * The status bar icon colour over the live desktop (`TakuHomeBridge.setStatusBarStyle`). Home's own native desktop
 * sits on a light wallpaper and keeps dark icons; a live desktop an Agent paints pure black would make the clock and
 * signal icons vanish, so the live root says which it needs:
 *
 * - `light`: light icons, for a dark live desktop;
 * - `dark`: dark icons, for a light one (Home's native default).
 *
 * Process-wide and in memory: HomeActivity attaches its window on resume and gets the last request applied; a new
 * process starts from the native default until the live root asks again (it asks on mount).
 */
object LiveStatusBar {
  const val LIGHT = "light"
  const val DARK = "dark"

  // Lazy: the pure [lightIcons] runs in JVM tests, which have no main Looper.
  private val main by lazy { Handler(Looper.getMainLooper()) }
  @Volatile private var requested: String? = null
  private var home: WeakReference<Activity>? = null

  /** True for light icons, false for dark ones, null for a style this contract does not know. Pure. */
  fun lightIcons(style: String?): Boolean? = when (style) {
    LIGHT -> true
    DARK -> false
    else -> null
  }

  /** Records [style] and applies it to Home's window; false (nothing changed) for an unknown style. */
  fun request(style: String?): Boolean {
    if (lightIcons(style) == null) return false
    requested = style
    post { home?.get()?.let(::apply) }
    return true
  }

  /** The style the live root last asked for; null is the native desktop's default (dark icons). */
  val style: String? get() = requested

  /**
   * Back to the native desktop's dark icons. Every path that leaves the golden desktop on screen calls it
   * (LiveHomeHost.fallBack / create → null, LiveHomeRuntime.fallback / the golden closer): otherwise [attach] would
   * re-apply a dark live desktop's light icons to the light native page on the next resume.
   */
  fun reset() {
    if (requested == null) return
    requested = null
    post { home?.get()?.let { WindowCompat.getInsetsController(it.window, it.window.decorView).isAppearanceLightStatusBars = true } }
  }

  /** HomeActivity's window, on resume (main thread). */
  fun attach(activity: Activity) {
    home = WeakReference(activity)
    if (requested != null) apply(activity)
  }

  /** No main Looper in JVM tests: the recorded [style] is what they check. */
  private fun post(block: () -> Unit) {
    try { main.post(block) } catch (_: RuntimeException) { }
  }

  private fun apply(activity: Activity) {
    val light = lightIcons(requested) ?: return
    // isAppearanceLightStatusBars = true means a light status bar *background*: dark icons.
    WindowCompat.getInsetsController(activity.window, activity.window.decorView).isAppearanceLightStatusBars = !light
  }
}
