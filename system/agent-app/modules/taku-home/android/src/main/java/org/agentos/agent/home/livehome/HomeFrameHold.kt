// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.livehome

import android.app.Activity
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import java.lang.ref.WeakReference
import org.agentos.agent.bridge.hotbundle.SurfaceReloads
import org.agentos.agent.home.ScreenState

/**
 * Fabric clears and restarts the same View on reload. During that gap decline to
 * submit an empty window frame: SurfaceFlinger keeps the already presented buffer.
 * No bitmap, extra window, synthetic ready signal or change to the commit timeline.
 * A cancelled pre-draw does not stop layout, the JS clock or native frame callbacks.
 */
internal class HomeFrameHold(
  private val activity: Activity,
  private val root: View,
  private val visible: () -> Boolean,
  private val ready: () -> Boolean,
) : ViewTreeObserver.OnPreDrawListener, ViewTreeObserver.OnWindowFocusChangeListener,
    View.OnAttachStateChangeListener, DefaultLifecycleObserver {
  private val owner = activity as? LifecycleOwner
  private val area = Rect()
  private val now = Rect()
  private var observer: ViewTreeObserver? = null
  private var previous: WeakReference<View>? = null
  private var deadline = 0L
  private val expire = Runnable { clear() }
  private val unsubscribe = SurfaceReloads.observe { hot ->
    clear()
    if (hot && visible() && ready() && eligible()) hold()
  }

  private fun eligible(): Boolean =
    owner?.lifecycle?.currentState == Lifecycle.State.RESUMED &&
      !activity.isFinishing && !activity.isDestroyed &&
      (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) == 0 &&
      root.isAttachedToWindow && root.hasWindowFocus() && root.isShown &&
      root.windowVisibility == View.VISIBLE && root.alpha > 0f &&
      root.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == false &&
      ScreenState.usable(activity) && root.getGlobalVisibleRect(now) &&
      now.width() == root.width && now.height() == root.height

  private fun hold() {
    val child = (root as? ViewGroup)?.getChildAt(0) ?: return
    val tree = root.viewTreeObserver.takeIf { it.isAlive } ?: return
    previous = WeakReference(child)
    area.set(now)
    deadline = SystemClock.uptimeMillis() + MAX_HOLD_MS
    observer = tree
    tree.addOnPreDrawListener(this)
    tree.addOnWindowFocusChangeListener(this)
    root.addOnAttachStateChangeListener(this)
    owner?.lifecycle?.addObserver(this)
    root.postDelayed(expire, MAX_HOLD_MS)
  }

  override fun onPreDraw(): Boolean {
    if (observer == null) return true
    val child = (root as ViewGroup).getChildAt(0)
    if (SystemClock.uptimeMillis() >= deadline || !visible() || !eligible() || now != area ||
        (child != null && child !== previous?.get() && child.isLaidOut &&
          child.width > 0 && child.height > 0 && ready())) {
      clear()
      return true
    }
    return false
  }

  override fun onWindowFocusChanged(hasFocus: Boolean) { if (!hasFocus) clear() }
  override fun onViewAttachedToWindow(view: View) = Unit
  override fun onViewDetachedFromWindow(view: View) = clear()
  override fun onPause(owner: LifecycleOwner) = clear()

  fun clear() {
    val tree = observer ?: return
    observer = null
    previous = null
    root.removeCallbacks(expire)
    if (tree.isAlive) {
      tree.removeOnPreDrawListener(this)
      tree.removeOnWindowFocusChangeListener(this)
    }
    root.removeOnAttachStateChangeListener(this)
    owner?.lifecycle?.removeObserver(this)
    root.postInvalidateOnAnimation()
  }

  fun dispose() {
    unsubscribe()
    clear()
  }

  private companion object { const val MAX_HOLD_MS = 900L }
}
