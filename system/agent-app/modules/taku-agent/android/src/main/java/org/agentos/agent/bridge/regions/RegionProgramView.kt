package org.agentos.agent.bridge.regions

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Rect
import android.os.PowerManager
import android.os.SystemClock
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/** A stable mount point in the existing RN tree. Only the Canvas child receives a new program.
 * The single RN surface is responsible for allocating height, never for running program code. */
class RegionProgramView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  override val shouldUseAndroidLayout = true
  private val onRegionHeight by EventDispatcher()
  private val stage = RegionMount(context, singleHome = false).apply {
    onHeightDp = { height -> onRegionHeight(mapOf("height" to height)) }
  }
  private val routing = { _: String -> route() }
  var target: String = ""
    set(value) { field = value; route() }

  private fun route() {
    stage.target = if (target == "chat") RegionRuntime.chatTarget else target
  }

  private var unsubscribe: (() -> Unit)? = null
  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    unsubscribe = RegionRuntime.observe(routing)
    route()
  }

  override fun onDetachedFromWindow() {
    unsubscribe?.invoke()
    unsubscribe = null
    super.onDetachedFromWindow()
  }

  init {
    addView(stage, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
  }
}

/**
 * Mount one existing region in a real Home window. Use fillMaxWidth + wrapContentHeight.
 * A 1 dp empty viewport allows an author to install into a previously empty area.
 * The parent must withdraw [uncovered] when an in-window sheet covers the program.
 */
class HomeRegionView(context: Context) : RegionMount(context, singleHome = true) {
  init {
    // AndroidViewHolder otherwise defaults to MATCH_PARENT in both axes.
    layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
  }
}

/** Shared display lease. The program, interaction state and signed history stay in RegionChannel. */
open class RegionMount internal constructor(context: Context, internal val singleHome: Boolean) : FrameLayout(context) {
  var onHeightDp: (Int) -> Unit = {}
  private var desiredHeight = 0
  var uncovered: Boolean = true
    set(value) {
      if (field == value) return
      field = value
      hostChanged()
    }
  private val canvas = RegionCanvas(context)
  private var attached: RegionChannel? = null
  private var appliedWidth = 0
  private var presentation = 0L
  private var lifecycleOwner: LifecycleOwner? = null
  private val onLife = LifecycleEventObserver { _, _ -> hostChanged() }
  private val onLayout = ViewTreeObserver.OnGlobalLayoutListener { hostChanged() }
  private val onScroll = ViewTreeObserver.OnScrollChangedListener { hostChanged() }
  internal val instance = serial.incrementAndGet()
  internal var displayed = ""
    private set
  internal var frameAt = 0L
    private set
  internal val dpWidth get() = (width / resources.displayMetrics.density).roundToInt()
  internal val touching get() = canvas.touching
  private var previewEpoch = 0L
  private var stroke: RegionDragProcess? = null
  internal fun owns(lease: RegionDragProcess, epoch: Long, version: String) =
    lease === stroke && epoch == previewEpoch && version == displayed && touching && available()

  private fun stopPreview() {
    previewEpoch++
    stroke?.close()
    stroke = null
  }
  internal var previews = 0L
    private set

  internal fun preview(epoch: Long, version: String, frame: RegionScene): Boolean {
    if (epoch != previewEpoch || displayed != version || !touching || !available()) return false
    canvas.preview(frame)
    previews++
    return true
  }
  internal val isChat get() = !singleHome && (target == "chat" || RegionIdentity.personal(target))
  internal val surface get() = if (singleHome) "home" else if (isChat) "chat" else target
  internal val nodeRecords get() = canvas.nodeRecords
  internal val nodeReplays get() = canvas.nodeReplays
  internal val directNodes get() = canvas.directNodes

  var target: String = ""
    set(value) {
      if (field == value) return
      leave()
      field = value
      mount()
    }

  init {
    addView(canvas, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    canvas.onHeight = { h ->
      desiredHeight = h
      if (singleHome) requestLayout()
      onHeightDp(h)
    }
    canvas.isEnabled = false
    canvas.onHit = { id -> attached?.input(this, displayed, id) }
    canvas.onPreview = { id, x, y, ended ->
      if (ended) stopPreview()
      else attached?.let { channel ->
        val lease = stroke ?: RegionDragProcess(context).also { stroke = it }
        channel.preview(this, displayed, previewEpoch, id, x, y, lease)
      }
    }
  }

  override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
    if (!singleHome) return super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    val wanted = (desiredHeight.coerceAtLeast(1) * resources.displayMetrics.density).roundToInt()
    val h = resolveSize(wanted, heightMeasureSpec)
    super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    RegionVisibility.listen(this)
    viewTreeObserver.addOnGlobalLayoutListener(onLayout)
    viewTreeObserver.addOnScrollChangedListener(onScroll)
    lifecycleOwner = rootView.findViewTreeLifecycleOwner()
    lifecycleOwner?.lifecycle?.addObserver(onLife)
    mount()
  }

  override fun onDetachedFromWindow() {
    RegionVisibility.forget(this)
    if (viewTreeObserver.isAlive) {
      viewTreeObserver.removeOnGlobalLayoutListener(onLayout)
      viewTreeObserver.removeOnScrollChangedListener(onScroll)
    }
    lifecycleOwner?.lifecycle?.removeObserver(onLife)
    lifecycleOwner = null
    leave()
    super.onDetachedFromWindow()
  }

  override fun onVisibilityAggregated(isVisible: Boolean) {
    super.onVisibilityAggregated(isVisible)
    hostChanged()
  }

  override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
    super.onWindowFocusChanged(hasWindowFocus)
    hostChanged()
  }

  internal fun hostChanged() {
    if (isAttachedToWindow) mount()
  }

  override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
    super.onSizeChanged(w, h, oldw, oldh)
    if (w > 0 && appliedWidth != w) mount()
  }

  // Handing touch to the embedded window can momentarily leave both windows
  // without focus. Verification still checks focus synchronously. Coalesce
  // only the detach, so an adjacent region need not be evaluated again.
  private val checkFocus = Runnable {
    if (isAttachedToWindow && attached != null && !available()) suspendWindow()
  }

  private fun mount() {
    removeCallbacks(checkFocus)
    if (!isAttachedToWindow || !RegionIdentity.valid(target) || RegionRuntime.retired) return
    if (!available()) {
      // Keep laid-out content for natural page motion. An old frame can no longer
      // verify a newly foregrounded window or accept an action after it was hidden.
      if (attached != null) {
        if (RegionVisibility.transferringFocus(this)) postOnAnimation(checkFocus)
        else suspendWindow()
      }
      return
    }
    if (attached != null && appliedWidth == width) return
    val channel = RegionRuntime.channel(context, target)
    attached = channel
    canvas.isEnabled = true
    appliedWidth = width
    channel.mount(this)
  }

  private fun suspendWindow() {
    stopPreview()
    presentation++
    canvas.isEnabled = false
    canvas.cancelInput()
    attached?.unmount(this)
    attached = null
    appliedWidth = 0
    displayed = ""
    frameAt = 0
  }

  private fun leave() {
    removeCallbacks(checkFocus)
    suspendWindow()
    canvas.redact()
  }

  internal fun available(): Boolean = uncovered && isAttachedToWindow && isShown && windowVisibility == VISIBLE &&
    dpWidth > 0 && RegionVisibility.allows(this) && getGlobalVisibleRect(Rect()) &&
    context.getSystemService(PowerManager::class.java)?.isInteractive == true &&
    context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false

  internal fun coversTarget() = available() && Rect().let { rect ->
    getGlobalVisibleRect(rect) && rect.width() >= width * 0.9f && rect.height() >= height * 0.8f
  }

  internal fun retire() {
    presentation++
    displayed = ""
    frameAt = 0
    canvas.redact()
  }

  /** A completion from a cancelled animation, detached root, or preceding revision is never a receipt. */
  internal fun display(scene: RegionScene?, version: String, ack: (Long) -> Unit) {
    val ticket = ++presentation
    val owner = attached
    displayed = ""
    frameAt = 0
    fun current() = isAttachedToWindow && ticket == presentation && owner === attached
    canvas.present(scene) {
      if (!current()) return@present
      val wanted = ((scene?.height ?: 1) * resources.displayMetrics.density).roundToInt()
      val observer = viewTreeObserver
      val draws = canvas.draws
      val listener = object : ViewTreeObserver.OnPreDrawListener {
        override fun onPreDraw(): Boolean {
          if (!current()) {
            if (observer.isAlive) observer.removeOnPreDrawListener(this)
            return true
          }
          if (kotlin.math.abs(height - wanted) > 2 || !isShown) return true
          observer.removeOnPreDrawListener(this)
          val committed = Runnable {
            post {
              if (current() && available() && (scene == null || canvas.draws > draws)) {
                displayed = version
                frameAt = SystemClock.elapsedRealtimeNanos()
                ack(frameAt)
              }
            }
          }
          if (isHardwareAccelerated) observer.registerFrameCommitCallback(committed)
          else postOnAnimation(committed)
          return true
        }
      }
      observer.addOnPreDrawListener(listener)
      invalidate()
      canvas.invalidate()
    }
  }

  private companion object { val serial = AtomicLong() }
}
