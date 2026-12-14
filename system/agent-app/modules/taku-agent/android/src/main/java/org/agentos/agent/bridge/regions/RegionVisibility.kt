package org.agentos.agent.bridge.regions

import android.app.Activity
import android.graphics.Rect
import android.view.View
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner

/**
 * Home and the embedded surface service share the app process. Use the package's own
 * input token, whose equality survives Parcel transport, not an Activity/display singleton.
 * Do not expose tokens to JS, saved state, logs or provider callers.
 */
object RegionVisibility {
  private val owners = RegionExposure<View>()
  private val listeners = mutableSetOf<RegionMount>()

  internal fun embedded(root: View, token: Any?) {
    owners.root(root, token)
    changed()
  }

  fun present(host: View, token: Any?, active: Boolean, live: Boolean, covered: Boolean, progress: Float, settled: Boolean) {
    if (owners.present(host, token, active, live, covered, progress, settled)) changed()
  }

  fun focusChanged() = changed()

  private fun changed() {
    for (view in listeners.toList()) view.hostChanged()
  }

  internal fun listen(view: RegionMount) { listeners.add(view) }
  internal fun forget(view: RegionMount) { listeners.remove(view) }

  internal fun transferringFocus(view: RegionMount): Boolean {
    if (view.singleHome || view.isChat) return false
    val root = view.rootView
    val host = owners.host(root) ?: return false
    return host.isAttachedToWindow && host.isShown && host.windowVisibility == View.VISIBLE &&
      !host.hasWindowFocus() && !root.hasWindowFocus()
  }

  internal fun allows(view: RegionMount): Boolean {
    val root = view.rootView
    if (view.singleHome || view.isChat) {
      val lifecycleOwner = root.findViewTreeLifecycleOwner() ?: return false
      val activity = lifecycleOwner as? Activity ?: return false
      return RegionExposure.direct(
        view.target, view.singleHome, activity.componentName.className, activity.window.decorView === root,
        lifecycleOwner.lifecycle.currentState == Lifecycle.State.RESUMED, root.hasWindowFocus(),
        !activity.isFinishing && !activity.isDestroyed,
      )
    }
    if (view.target != "feed" && view.target != "feed.end") return false
    val host = owners.host(root) ?: return false
    if (!host.isAttachedToWindow || !host.isShown || host.windowVisibility != View.VISIBLE ||
      host.alpha < 0.99f || host.display?.displayId != root.display?.displayId ||
      !(host.hasWindowFocus() || root.hasWindowFocus())) return false
    val visible = Rect()
    return host.getGlobalVisibleRect(visible) && visible.width() >= host.width * 0.99f &&
      visible.height() >= host.height * 0.8f
  }
}
