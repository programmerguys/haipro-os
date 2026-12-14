package org.agentos.agent.bridge.regions

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RenderNode
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.customview.widget.ExploreByTouchHelper
import org.agentos.agent.bridge.R
import org.agentos.agent.bridge.regions.RegionScene.Node
import kotlin.math.roundToInt

/**
 * One ordinary native view for a program's output. Every coordinate is local dp except text size
 * (sp). No embedded interpreter, URLs, executable actions, state store or public entry points.
 * One owner per instance. The owner must call redact on loss of authority, including user changes.
 */
class RegionCanvas(context: Context) : View(context) {
  var onHit: (String) -> Unit = {}
  var onHeight: (Int) -> Unit = {}
  internal var onPreview: (String, Float, Float, Boolean) -> Unit = { _, _, _, _ -> }
  var touching = false
    private set

  private val dp get() = resources.displayMetrics.density
  private val slop = ViewConfiguration.get(context).scaledTouchSlop
  private val pen = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
  private val path = Path()
  private val fonts = mutableMapOf<String, Typeface>()
  private val easing = PathInterpolator(.2f, 0f, 0f, 1f)
  private var frame = RegionFrame.of(null)
  private var target: RegionScene? = null
  private var animator: ValueAnimator? = null
  private var reported = 0
  private var generation = 0L
  private var gesture: RegionGesture? = null
  private var drag: RegionDrag? = null
  private var transientFrame: RegionFrame? = null
  private var pointer = -1
  private var downX = 0f
  private var downY = 0f
  private var queued: (() -> Unit)? = null

  private val virtual = VirtualHits()
  private val interactive get() = animator == null && target != null && isEnabled && isShown

  init {
    isSoundEffectsEnabled = false
    isHapticFeedbackEnabled = false
    ViewCompat.setAccessibilityDelegate(this, virtual)
  }

  override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
    setMeasuredDimension(
      resolveSize(((target?.width ?: 0f) * dp).roundToInt(), widthMeasureSpec),
      resolveSize((reported * dp).roundToInt(), heightMeasureSpec),
    )
  }

  private fun reduced(): Boolean = !isAttachedToWindow || !isShown ||
    (Build.VERSION.SDK_INT >= 26 && !ValueAnimator.areAnimatorsEnabled()) ||
    Settings.Global.getFloat(context.contentResolver, Settings.Global.TRANSITION_ANIMATION_SCALE, 1f) == 0f

  private fun cancelDriver() {
    val old = animator
    animator = null
    old?.removeAllUpdateListeners()
    old?.removeAllListeners()
    old?.cancel()
  }

  private fun display(value: RegionFrame) {
    frame = value
    if (value.nodes.isEmpty()) dropLayers()
    // Keep the view mounted until a collapse has reached its terminal callback.
    val height = value.height.roundToInt().coerceAtLeast(if (animator == null) 0 else 1)
    if (height != reported) {
      reported = height
      requestLayout()
      onHeight(height)
    }
    invalidate()
  }

  /** The host checks the drag request's lease and generation before returning its result.
   * A sample has no presentation callback and must not change the real scene or its actions. */
  internal fun preview(scene: RegionScene?) {
    if (scene != null) {
      if (!touching || drag == null || !interactive || scene.width != target?.width) return
      transientFrame = frame.preview(scene)
    } else {
      if (transientFrame == null) return
      transientFrame = null
    }
    invalidate()
  }

  private fun finishDrag() {
    val active = drag ?: return
    drag = null
    preview(null)
    parent?.requestDisallowInterceptTouchEvent(false)
    active.end()
  }

  /** Completion belongs only to the latest target and denotes settled geometry, not presentation. */
  fun present(scene: RegionScene?, done: () -> Unit) {
    if (touching) {
      queued = { present(scene, done) }
      return
    }
    queued = null
    val current = ++generation
    val same = animator == null && target?.signature == scene?.signature
    cancelDriver()
    target = scene
    if (same) {
      // The visual digest excludes privacy annotations. Do not retain a formerly public
      // recording if it becomes private with identical pixels.
      if (scene?.nodes?.any { it.sensitive } == true) dropLayers()
      frame = RegionFrame.of(scene)
      virtual.bind(scene)
      if (generation == current) done()
      return
    }
    val motion = RegionMotion(frame, scene, reduced(), ::measureGlyph)
    if (motion.durationMs == 0L) {
      display(motion.target)
      if (generation == current) virtual.bind(scene)
      if (generation == current) done()
      return
    }
    val driver = ValueAnimator.ofFloat(0f, 1f)
    animator = driver
    virtual.bind(scene, transitioning = true)
    driver.duration = motion.durationMs
    driver.interpolator = if (motion.exchanging) android.view.animation.LinearInterpolator() else easing
    driver.addUpdateListener {
      val t = it.animatedValue as Float
      if (animator === driver && t < 1f) display(motion.sample(t))
    }
    driver.addListener(object : AnimatorListenerAdapter() {
      override fun onAnimationEnd(animation: Animator) {
        if (animator !== driver) return
        animator = null
        display(motion.target)
        if (generation == current) virtual.bind(scene)
        if (generation == current) done()
      }
    })
    // Seed the starting frame before invalidation. The driver owns the remaining frames.
    display(motion.sample(0f))
    if (animator === driver) driver.start()
  }

  /** No pointer or queued candidate can cross a window lease. Keep the drawn frame for a
   * normal page/overlay transition; a revoked authorization separately calls redact(). */
  internal fun cancelInput() {
    queued = null
    touching = false
    gesture = null
    pointer = -1
    finishDrag()
  }

  /** A permission change must never follow the normal animated, interruptible undo route. */
  fun redact() {
    generation++
    cancelInput()
    cancelDriver()
    target = null
    virtual.bind(null)
    display(RegionFrame.of(null))
  }

  override fun onDetachedFromWindow() {
    generation++
    cancelInput()
    cancelDriver()
    dropLayers()
    frame = RegionFrame.of(target)
    virtual.bind(null)
    super.onDetachedFromWindow()
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    if (animator == null) {
      virtual.bind(target)
      display(RegionFrame.of(target))
    }
  }

  internal var draws = 0L
    private set
  internal var nodeRecords = 0L
    private set
  internal var nodeReplays = 0L
    private set
  internal var directNodes = 0L
    private set

  // No native display lists survive a lease revocation, detach, configuration or width change.
  // The parent still submits a frame in z order for the existing presentation receipt.
  private var layers: Layers? = null

  private fun dropLayers() {
    if (Build.VERSION.SDK_INT >= 29) layers?.clear()
    layers = null
  }

  override fun onConfigurationChanged(newConfig: Configuration) {
    super.onConfigurationChanged(newConfig)
    if (drag != null) cancelInput()
    fonts.clear()
    dropLayers()
    invalidate()
  }

  override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
    super.onSizeChanged(w, h, oldw, oldh)
    if (drag != null && (w != oldw || h != oldh)) cancelInput()
    if (w != oldw) dropLayers()
  }

  @android.annotation.TargetApi(29)
  private class Layer {
    val display = RenderNode("RegionPart").apply { setClipToBounds(false) }
    var recorded: Node? = null
    var seen = 0L
  }

  @android.annotation.TargetApi(29)
  private inner class Layers {
    // Bounded by the scene's node limit. No snapshots or textures are allocated per node.
    private val parts = HashMap<String, Layer>()

    /** Reuse the committed display lists read-only during a transient preview. A translated
     * preview must not mutate a RenderNode referenced by the previously recorded base. */
    fun drawPreview(canvas: Canvas, node: Node): Boolean {
      val part = parts[node.id] ?: return false
      val recorded = part.recorded ?: return false
      val display = part.display
      if (!display.hasDisplayList() || !recorded.canTranslateTo(node)) return false
      val saved = canvas.save()
      canvas.translate(node.x - recorded.x - display.translationX, node.y - recorded.y - display.translationY)
      canvas.drawRenderNode(display)
      canvas.restoreToCount(saved)
      return true
    }

    fun draw(canvas: Canvas, node: Node) {
      val part = parts.getOrPut(node.id) { Layer() }
      part.seen = draws
      val display = part.display
      val before = part.recorded
      if (display.hasDisplayList() && before != null && before.canTranslateTo(node)) {
        display.translationX = node.x - before.x
        display.translationY = node.y - before.y
        nodeReplays++
      } else {
        display.translationX = 0f
        display.translationY = 0f
        // The parent canvas already applies density and the exact current height clip.
        display.setPosition(0, 0, kotlin.math.ceil(width / dp).toInt(), 1024)
        val recording = display.beginRecording()
        try { drawNode(recording, node) } finally { display.endRecording() }
        part.recorded = node
        nodeRecords++
      }
      canvas.drawRenderNode(display)
    }

    fun finish() {
      val iterator = parts.values.iterator()
      while (iterator.hasNext()) {
        val part = iterator.next()
        if (part.seen == draws) continue
        part.display.discardDisplayList()
        iterator.remove()
      }
    }

    fun clear() {
      for (part in parts.values) part.display.discardDisplayList()
      parts.clear()
    }
  }

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    if (frame.height <= 0f) {
      dropLayers()
      return
    }
    val sample = transientFrame
    if (sample == null) draws++
    val saved = canvas.save()
    canvas.scale(dp, dp)
    canvas.clipRect(0f, 0f, width / dp, frame.height)
    val retained = if (Build.VERSION.SDK_INT >= 29 && canvas.isHardwareAccelerated) {
      if (sample != null) layers else layers ?: Layers().also { layers = it }
    } else null
    for (node in (sample ?: frame).nodes) {
      if (node.opacity <= 0f) continue
      if (sample != null) {
        if (Build.VERSION.SDK_INT < 29 || retained?.drawPreview(canvas, node) != true) drawNode(canvas, node)
        continue
      }
      if (Build.VERSION.SDK_INT >= 29 && retained != null && !node.sensitive) retained.draw(canvas, node)
      else {
        directNodes++
        drawNode(canvas, node)
      }
    }
    if (Build.VERSION.SDK_INT >= 29 && sample == null) retained?.finish()
    canvas.restoreToCount(saved)
  }

  private fun drawNode(canvas: Canvas, node: Node) {
    pen.color = node.color
    pen.alpha = ((node.color ushr 24) * node.opacity).roundToInt().coerceIn(0, 255)
    pen.style = if (node.strokeWidth > 0f) Paint.Style.STROKE else Paint.Style.FILL
    pen.strokeWidth = node.strokeWidth
    pen.strokeCap = Paint.Cap.ROUND
    pen.strokeJoin = Paint.Join.ROUND
    when (node.kind) {
      "text" -> label(canvas, node)
      "rect" -> canvas.drawRoundRect(node.x, node.y, node.x + node.w, node.y + node.h, node.r, node.r, pen)
      "circle" -> canvas.drawCircle(node.x, node.y, node.r, pen)
      "line" -> canvas.drawLine(node.x, node.y, node.x2, node.y2, pen)
      "path" -> drawPath(canvas, node)
    }
  }

  private fun drawPath(canvas: Canvas, node: Node) {
    path.rewind()
    for (cmd in node.path) {
      val p = cmd.points
      when (cmd.op) {
        'M' -> path.moveTo(p[0], p[1])
        'L' -> path.lineTo(p[0], p[1])
        'Q' -> path.quadTo(p[0], p[1], p[2], p[3])
        'C' -> path.cubicTo(p[0], p[1], p[2], p[3], p[4], p[5])
        'Z' -> path.close()
      }
    }
    val saved = canvas.save()
    canvas.translate(node.x, node.y)
    canvas.drawPath(path, pen)
    canvas.restoreToCount(saved)
  }

  private fun face(node: Node): Typeface {
    val name = when {
      node.text.any { it.code in 0x3400..0x9fff } -> if (node.weight >= 500) "noto_sans_sc_medium" else "noto_sans_sc_regular"
      node.size >= 22f && node.weight < 600 -> "space_grotesk_regular"
      node.weight >= 600 -> "hanken_grotesk_semibold"
      node.weight >= 500 -> "hanken_grotesk_medium"
      else -> "hanken_grotesk_regular"
    }
    return fonts.getOrPut(name) {
      val id = resources.getIdentifier(name, "font", context.packageName)
      if (id != 0 && Build.VERSION.SDK_INT >= 26) runCatching { resources.getFont(id) }.getOrNull()
        ?: Typeface.DEFAULT
      else if (node.weight >= 600) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }
  }

  private fun displayText(node: Node): String {
    pen.typeface = face(node)
    pen.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, node.size, resources.displayMetrics) / dp
    pen.textAlign = when (node.align) {
      "center" -> Paint.Align.CENTER
      "right" -> Paint.Align.RIGHT
      else -> Paint.Align.LEFT
    }
    val maxWidth = node.w.takeIf { it > 0f } ?: when (pen.textAlign) {
      Paint.Align.RIGHT -> node.x
      Paint.Align.CENTER -> 2 * minOf(node.x, width / dp - node.x)
      else -> width / dp - node.x
    }
    if (maxWidth <= 0f) return ""
    return if (pen.measureText(node.text) <= maxWidth) node.text
      else TextUtils.ellipsize(node.text, pen, maxWidth, TextUtils.TruncateAt.END).toString()
  }

  private fun measureGlyph(node: Node): RegionMotion.Glyph {
    val text = displayText(node)
    return RegionMotion.Glyph(pen.measureText(text), -pen.ascent(), pen.descent())
  }

  private fun label(canvas: Canvas, node: Node) {
    val text = displayText(node)
    if (text.isNotEmpty()) canvas.drawText(text, node.x, node.y, pen)
  }

  private fun outsideSystemGestures(event: MotionEvent, exclusive: Boolean = false): Boolean {
    val types = WindowInsetsCompat.Type.systemGestures() or
      (if (exclusive) WindowInsetsCompat.Type.systemBars() else 0)
    val insets = ViewCompat.getRootWindowInsets(this)?.getInsets(types)
      ?: return false
    val position = IntArray(2)
    getLocationInWindow(position)
    val x = position[0] + event.x
    val y = position[1] + event.y
    val edge = if (exclusive) (24f * dp).roundToInt() else 0
    return x >= maxOf(edge, insets.left) && x < rootView.width - maxOf(edge, insets.right) &&
      y >= insets.top && y < rootView.height - insets.bottom
  }

  private fun track(event: MotionEvent) {
    if (event.pointerCount != 1 || event.getPointerId(0) != pointer || !interactive) gesture = null
    val candidate = gesture ?: return
    // Android can batch move samples into a later event, including the release.
    for (index in 0 until event.historySize) {
      candidate.move(event.getHistoricalX(index) - downX, event.getHistoricalY(index) - downY)
    }
    candidate.move(event.x - downX, event.y - downY)
  }

  override fun onTouchEvent(event: MotionEvent): Boolean {
    val activeDrag = drag
    if (activeDrag != null) {
      if (event.actionMasked == MotionEvent.ACTION_MOVE && interactive &&
        event.pointerCount == 1 && event.getPointerId(0) == pointer) {
        activeDrag.sample(event.x / dp, event.y / dp)
      } else {
        // UP, CANCEL, second pointer or revoked ownership. Do not wait for the worker
        // to acknowledge the end before locally restoring the previous frame.
        val next = queued
        cancelInput()
        next?.invoke()
      }
      return true
    }
    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        if (!interactive || event.pointerCount != 1) return false
        val button = target?.buttonAt(event.x / dp, event.y / dp) ?: return false
        if (button.primary.gesture == "drag") {
          val start = RegionDrag.begin(button.primary, event.x / dp, event.y / dp,
            outsideSystemGestures(event, exclusive = true), onPreview) ?: return false
          drag = start
          touching = true
          pointer = event.getPointerId(0)
          // Only an explicit, dedicated drag zone may take precedence over parent scrolling.
          parent?.requestDisallowInterceptTouchEvent(true)
          start.sample(event.x / dp, event.y / dp)
          return true
        }
        touching = true
        val swipes = button.actions.any { it.gesture.startsWith("swipe") }
        gesture = RegionGesture(button, slop.toFloat(), maxOf(32f * dp, slop * 2f),
          swipes && outsideSystemGestures(event))
        pointer = event.getPointerId(0)
        downX = event.x
        downY = event.y
      }
      MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> gesture = null
      MotionEvent.ACTION_MOVE -> track(event)
      MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
        if (!touching) return false
        track(event)
        val hit = if (event.actionMasked == MotionEvent.ACTION_UP && event.x >= 0 && event.x < width &&
          event.y >= 0 && event.y < height) gesture?.release(event.x - downX, event.y - downY,
            event.eventTime - event.downTime >= ViewConfiguration.getLongPressTimeout(),
            target?.buttonAt(event.x / dp, event.y / dp))
          else null
        touching = false
        gesture = null
        pointer = -1
        // A queued replacement cancels the old pointer. Never pass an old UP to a new action.
        val next = queued
        queued = null
        if (next != null) next() else if (hit != null) {
          if (hit.gesture == "tap") super.performClick()
          onHit(hit.id)
        }
        return true
      }
    }
    return touching
  }

  override fun performClick(): Boolean {
    if (!interactive || touching) return false
    val hit = target?.buttons?.singleOrNull()?.primary?.takeIf { it.gesture == "tap" } ?: return super.performClick()
    super.performClick()
    onHit(hit.id)
    return true
  }

  override fun dispatchHoverEvent(event: MotionEvent) = virtual.dispatchHoverEvent(event) || super.dispatchHoverEvent(event)
  override fun dispatchKeyEvent(event: KeyEvent) = virtual.dispatchKeyEvent(event) || super.dispatchKeyEvent(event)

  override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
    super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
    virtual.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
  }

  /** Virtual buttons track the exact same coordinates and event route as pointer input. */
  private inner class VirtualHits : ExploreByTouchHelper(this@RegionCanvas) {
    private val actions = linkedMapOf<Int, RegionScene.Button>()

    private fun actionId(gesture: String): Int = when (gesture) {
      "longPress" -> AccessibilityNodeInfo.ACTION_LONG_CLICK
      "swipeLeft" -> R.id.region_swipe_left
      "swipeRight" -> R.id.region_swipe_right
      "swipeUp" -> R.id.region_swipe_up
      "swipeDown" -> R.id.region_swipe_down
      else -> AccessibilityNodeInfo.ACTION_CLICK
    }

    private var nextId = 1
    private var settling = false
    fun bind(scene: RegionScene?, transitioning: Boolean = false) {
      val readout = if (transitioning) null else scene?.nodes?.asSequence()?.filter { it.kind == "text" && it.opacity > 0 && !it.sensitive }
        ?.map { it.text }?.joinToString("，")?.take(1024)?.takeIf { it.isNotEmpty() }
      if (contentDescription != readout) contentDescription = readout
      val next = scene?.buttons.orEmpty()
      if (actions.values.toList() == next && settling == transitioning) return
      // A clock tick or moving chart must not repeatedly erase keyboard/TalkBack focus
      // on an unchanged sibling. Only identical action sets, labels and bounds keep IDs.
      // As before, no input is accepted until the scene has settled.
      settling = transitioning
      val previous = actions.entries.associate { it.value to it.key }
      val focused = actions[keyboardFocusedVirtualViewId]
      if (focused != null && focused !in next) clearKeyboardFocusForVirtualView(keyboardFocusedVirtualViewId)
      actions.clear()
      for (button in next) {
        val old = previous[button]
        if (old != null || !transitioning) actions[old ?: nextId++] = button
      }
      invalidateRoot()
    }
    override fun getVisibleVirtualViews(ids: MutableList<Int>) { ids.addAll(actions.keys) }
    override fun getVirtualViewAt(x: Float, y: Float): Int {
      if (!interactive) return INVALID_ID
      val button = target?.buttonAt(x / dp, y / dp) ?: return INVALID_ID
      return actions.entries.firstOrNull { it.value == button }?.key ?: INVALID_ID
    }
    @Suppress("DEPRECATION") // ExploreByTouchHelper still requires bounds in the view’s parent.
    override fun onPopulateNodeForVirtualView(id: Int, node: AccessibilityNodeInfoCompat) {
      val button = actions[id]
      if (button == null) {
        node.contentDescription = ""
        node.setBoundsInParent(Rect(0, 0, 1, 1))
        node.isEnabled = false
        node.isVisibleToUser = false
        return
      }
      val hit = button.primary
      val previewOnly = hit.gesture == "drag"
      node.className = if (previewOnly) "android.view.View" else "android.widget.Button"
      node.contentDescription = hit.label
      node.isEnabled = !settling
      node.isClickable = !settling && !previewOnly
      node.isLongClickable = !settling && button.actions.any { it.gesture == "longPress" }
      node.setBoundsInParent(Rect((hit.x * dp).toInt(), (hit.y * dp).toInt(),
        ((hit.x + hit.w) * dp).roundToInt(), ((hit.y + hit.h) * dp).roundToInt()))
      if (settling || previewOnly) return
      node.addAction(AccessibilityNodeInfoCompat.ACTION_CLICK)
      for (alternate in button.actions) if (alternate.gesture != "tap") {
        node.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat(actionId(alternate.gesture), alternate.label))
      }
    }
    override fun onPerformActionForVirtualView(id: Int, action: Int, args: Bundle?): Boolean {
      val button = actions[id] ?: return false
      if (!interactive || touching || button.primary.gesture == "drag") return false
      val hit = if (action == AccessibilityNodeInfo.ACTION_CLICK) button.primary
        else button.actions.firstOrNull { actionId(it.gesture) == action } ?: return false
      onHit(hit.id)
      return true
    }
  }
}
