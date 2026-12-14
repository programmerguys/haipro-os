package org.agentos.agent.bridge.surface

import android.animation.ValueAnimator
import android.graphics.Rect
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.PathInterpolator
import com.facebook.react.R

/**
 * The broker owns just the transform of a dedicated plain wrapper. No overlays, old pixels,
 * event handlers, or references to views in the departing package cross this boundary.
 * Only public, non-editable content may opt in with an opaque scope-bound nativeID.
 */
internal class SurfaceMotion(private val root: View) : ViewTreeObserver.OnPreDrawListener {
  private var frozen: AnchorScene? = null
  private var baseline: AnchorScene? = null
  private var marker: View? = null
  private var animator: ValueAnimator? = null
  private val moving = mutableListOf<Track>()
  private var sent = false

  private class Track(val id: String, val view: View, val start: AnchorDelta) {
    var current = AnchorDelta()
    private val opacity = view.alpha
    private var appliedAlpha = opacity
    fun ownsTransform() = view.translationX == current.dx && view.translationY == current.dy &&
      view.scaleX == current.sx && view.scaleY == current.sy && (!start.reveal || view.alpha == appliedAlpha)

    fun set(value: AnchorDelta, remaining: Float = 0f) {
      view.translationX = value.dx
      view.translationY = value.dy
      view.scaleX = value.sx
      view.scaleY = value.sy
      if (start.reveal) {
        appliedAlpha = opacity * start.opacity(remaining)
        view.alpha = appliedAlpha
      }
      current = value
    }
  }

  /** A positioned View is hittable even while transparent. Reject the entire sequence
   * if the first pointer landed on a target whose reveal is still in progress. */
  fun obscured(x: Float, y: Float): Boolean {
    if (moving.isEmpty()) return false
    val hit = Rect()
    return moving.any { track ->
      track.start.reveal && track.view.alpha < 0.9f &&
        track.view.getGlobalVisibleRect(hit) && hit.contains(x.toInt(), y.toInt())
    }
  }

  fun prepareFrom(previous: SurfaceMotion) {
    frozen = previous.frozen
    previous.frozen = null
  }

  fun beforeFirstDraw() = safely {
    val old = frozen
    frozen = null
    update(old, reload = true)
    if (marker != null) {
      root.viewTreeObserver.addOnPreDrawListener(this)
      root.viewTreeObserver.addOnGlobalLayoutListener(layout)
      root.viewTreeObserver.addOnScrollChangedListener(scroll)
    }
  }

  fun packageSent() = safely {
    sent = true
    play()
    if (marker != null) schedule()
  }

  // Fabric can commit a new module in this same window. Look at one marker per traversal.
  // Coalesce data layouts and scrolling before refreshing bounds, never walk the tree per frame.
  private val observed = mutableSetOf<View>()
  private val bounds = View.OnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
    if (l != oldL || t != oldT || r != oldR || b != oldB) schedule()
  }
  private var childCount = 0
  private fun contentChildren() = (marker?.parent as? ViewGroup)?.childCount ?: 0

  /** Fabric lays out the content and rows directly, often without a window global layout. */
  private fun observe(views: Collection<View>) {
    observed.forEach { it.removeOnLayoutChangeListener(bounds) }
    observed.clear()
    val revision = marker ?: return
    childCount = contentChildren()
    for (view in views + revision) {
      observed += view
      (view.parent as? View)?.let { observed += it }
    }
    observed.forEach { it.addOnLayoutChangeListener(bounds) }
  }

  private var retryAfterReorder = true
  private val settle: Runnable = Runnable {
    if (sent && root.isShown && moving.isEmpty() && !changed()) safely {
      if (retryAfterReorder && observed.any { !it.matrix.isIdentity }) {
        // A normal JS reorder can still be translating a row after its final layout event.
        schedule(retry = false)
      } else {
        update(null, reload = false)
      }
    }
  }
  private fun schedule(retry: Boolean = true) {
    retryAfterReorder = retry
    root.removeCallbacks(settle)
    root.postDelayed(settle, if (retry) 90L else 240L)
  }
  private val layout = ViewTreeObserver.OnGlobalLayoutListener { schedule() }
  private val scroll = ViewTreeObserver.OnScrollChangedListener {
    if (sent) invalidate()
  }

  private fun changed() = marker?.let { !it.isAttachedToWindow || it.revision() != baseline?.revision } ?: false

  override fun onPreDraw(): Boolean {
    if (sent && root.isShown) safely {
      if (changed()) {
        val old = baseline
        stop(reset = true)
        update(old, reload = false)
        play()
      } else if (contentChildren() != childCount) {
        childCount = contentChildren()
        schedule()
      }
    }
    return true
  }

  /** Stop a running transition at its visible position. A new reload must start there. */
  fun freeze() = safely {
    val old = if (sent && root.isShown) read().first else null
    release()
    frozen = old
  }

  fun invalidate() {
    stop(reset = true)
    baseline = AnchorScene(root.width, root.height, marker?.revision())
    frozen = null
    if (sent) schedule()
  }

  fun release() {
    sent = false
    root.removeCallbacks(settle)
    root.viewTreeObserver.takeIf { it.isAlive }?.apply {
      removeOnPreDrawListener(this@SurfaceMotion)
      removeOnGlobalLayoutListener(layout)
      removeOnScrollChangedListener(scroll)
    }
    stop(reset = false)
    frozen = null
    baseline = null
    marker = null
    observe(emptyList())
  }

  private fun stop(reset: Boolean) {
    animator?.removeAllUpdateListeners()
    animator?.cancel()
    animator = null
    for (track in moving) {
      val boxes = baseline?.boxes
      if (boxes != null && track.ownsTransform()) {
        boxes[track.id]?.let { boxes[track.id] = it.transformed(track.current) }
        if (reset) track.set(AnchorDelta())
      }
    }
    moving.clear()
  }

  private fun enabled() = root.isShown && ValueAnimator.areAnimatorsEnabled() &&
    Settings.Global.getFloat(root.context.contentResolver, Settings.Global.TRANSITION_ANIMATION_SCALE, 1f) > 0

  private fun update(previous: AnchorScene?, reload: Boolean) {
    val (scene, views) = read()
    baseline = scene
    observe(views.values)
    if (previous == null || !reload && scene.revision == previous.revision) return
    val matches = if (enabled()) scene.match(previous, reload) else emptyMap()
    for ((id, delta) in matches) {
      if (delta.moved || delta.scaled || delta.reveal) {
        val view = views[id] ?: continue
        moving += Track(id, view, delta).also { it.set(delta, 1f) }
      }
    }
    Log.i("TakuSurfaceBroker", "motion preDraw reload=$reload old=${previous.boxes.size} new=${scene.boxes.size}" +
      " matched=${matches.size} moved=${moving.count { it.start.moved }} scaled=${moving.count { it.start.scaled }}" +
      " reveal=${moving.count { it.start.reveal }}")
  }

  private fun play() {
    if (moving.isEmpty()) return
    if (!enabled()) return invalidate()
    val anim = ValueAnimator.ofFloat(1f, 0f)
    animator = anim
    anim.duration = 240
    anim.interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
    anim.addUpdateListener { driver ->
      if (driver !== animator) return@addUpdateListener
      val remaining = driver.animatedValue as Float
      for (track in moving) {
        if (!track.ownsTransform() || !track.view.isAttachedToWindow || track.view.anchor() != track.id) {
          invalidate()
          return@addUpdateListener
        }
        track.set(if (remaining == 0f) AnchorDelta() else track.start.remaining(remaining), remaining)
      }
      if (remaining == 0f) {
        moving.clear()
        animator = null
        schedule()
      }
    }
    anim.start()
  }

  private fun View.token(prefix: String): String? {
    val id = getTag(R.id.view_tag_native_id) as? String ?: return null
    if (!id.startsWith(prefix) || id.length !in (prefix.length + 1)..(prefix.length + 128)) return null
    return id.substring(prefix.length)
  }
  private fun View.anchor() = token("motion:")
  private fun View.revision() = token("motion-revision:")

  /** Measure at most one independently transformed layer per branch. All token collisions fail closed. */
  private fun read(): Pair<AnchorScene, Map<String, View>> {
    val views = mutableMapOf<String, View>()
    val boxes = mutableListOf<Pair<String, AnchorBox?>>()
    val xy = IntArray(2)
    val visible = Rect()
    var versionView: View? = null
    var markers = 0
    var visited = 0
    fun visit(view: View, allowed: Boolean, depth: Int) {
      if (depth > 128) visited = 2049
      if (++visited > 2048) return
      if (view.revision() != null) { versionView = view; markers++ }
      val id = view.anchor()
      val plain = allowed && view.visibility == View.VISIBLE && view.alpha > 0f && view.animation == null
      if (id != null) {
        val owned = moving.any { it.view === view && it.id == id && it.ownsTransform() }
        val centered = !view.isPivotSet || view.pivotX == view.width / 2f && view.pivotY == view.height / 2f
        val box = if (plain && view is ViewGroup && centered && (view.matrix.isIdentity || owned) &&
          view.getGlobalVisibleRect(visible)) {
          views[id] = view
          view.getLocationInWindow(xy)
          AnchorBox(xy[0].toFloat(), xy[1].toFloat(), view.width * view.scaleX, view.height * view.scaleY)
        } else null
        boxes += id to box
      }
      if (view is ViewGroup) {
        val descend = plain && id == null && view.matrix.isIdentity
        for (i in 0 until view.childCount) {
          if (visited > 2048) break
          visit(view.getChildAt(i), descend, depth + 1)
        }
      }
    }
    visit(root, true, 0)
    val complete = visited <= 2048 && boxes.size <= 64
    marker = if (complete && markers == 1) versionView else null
    val scene = AnchorScene(root.width, root.height, marker?.revision())
    if (complete) for ((id, box) in boxes) scene.record(id, box)
    return scene to views
  }

  private inline fun safely(block: () -> Unit) {
    try {
      block()
    } catch (_: Exception) {
      invalidate()
      release()
      Log.w("TakuSurfaceBroker", "motion unavailable")
    }
  }
}
