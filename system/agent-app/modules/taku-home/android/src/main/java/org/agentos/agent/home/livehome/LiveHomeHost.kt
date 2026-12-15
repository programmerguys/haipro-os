package org.agentos.agent.home.livehome

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Picture
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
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
import org.agentos.agent.bridge.hotbundle.ReactReloads
import org.agentos.agent.bridge.hotbundle.ReloadParticipant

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
 *
 * Across a hot cut (any `ReactHost.reload` the hot bundle runtime issues) the React view is restarted in place; the
 * host lays a still of its last frame over it and cross-fades to the new runtime's first frame ([LiveCutCover]), and
 * marks the bottom chrome request stale until the new tree asks again ([LiveChrome]).
 */
class LiveHomeHost private constructor(
  private val activity: Activity,
  private val switch: LiveHomeSwitch,
  private val initialProps: Bundle,
) {
  /** Compose reads these: [live] false means the golden desktop alone. */
  var live by mutableStateOf(true)
    private set
  var ready by mutableStateOf(false)
    private set

  private var surface: ReactSurface? = null
  private val main = Handler(Looper.getMainLooper())
  private val watchdog = Runnable {
    if (live && !ready) {
      Log.w(TAG, "no first frame in ${LiveHomeSwitch.FIRST_FRAME_TIMEOUT_MS} ms; golden desktop")
      switch.timedOut()
      fallBack()
    }
  }
  private var watching = false

  /** The React view plus, above it, the hot cut's still frame ([cover]); what the page's AndroidView holds. */
  private var frame: LiveHomeFrame? = null
  private val cover = LiveCutCover(CoverOps(), onUncovered = LiveChrome::settle)
  private val reloads = object : ReloadParticipant {
    override fun beforeReload() {
      if (!live) return
      LiveChrome.markStale()
      cover.beforeReload()
    }
    override fun afterReload() {}
  }

  init {
    // A new React tree is coming for this host: a chrome request the previous one made lasts until this one draws.
    LiveChrome.markStale()
    ReactReloads.join(reloads)
  }

  /** The surface's view in its [LiveHomeFrame], detached from any previous parent; null (and fallen back) when it cannot start. */
  fun view(): View? {
    if (!live) return null
    frame?.let { held -> (held.parent as? ViewGroup)?.removeView(held); return held }
    val host = (activity.application as? ReactApplication)?.reactHost
    if (host == null) { fail("no-react-host"); return null }
    return try {
      val created = host.createSurface(activity, COMPONENT, initialProps)
      created.start()
      surface = created
      if (!watching) { watching = true; main.postDelayed(watchdog, LiveHomeSwitch.FIRST_FRAME_TIMEOUT_MS) }
      val content = created.view?.also { (it.parent as? ViewGroup)?.removeView(it) } ?: run { fail("no-surface-view"); return null }
      LiveHomeFrame(activity) { cover.clear() }.also {
        it.addView(content, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        frame = it
      }
    } catch (e: RuntimeException) {
      Log.e(TAG, "cannot start $COMPONENT", e)
      fail("surface-start")
      null
    }
  }

  fun onSignal(signal: LiveHomeRuntime.Signal) {
    when (signal) {
      LiveHomeRuntime.Signal.Ready -> if (live) {
        ready = true
        main.removeCallbacks(watchdog)
        cover.onFirstFrame()
        LiveChrome.settle()
      }
      is LiveHomeRuntime.Signal.Fallback -> { Log.i(TAG, "JS fallback: ${signal.reason}"); fallBack() }
    }
  }

  fun dispose() {
    main.removeCallbacks(watchdog)
    ReactReloads.leave(reloads)
    cover.clear()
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
    // The golden native desktop is light: its dark status bar icons come back with it, whichever path got here.
    LiveStatusBar.reset()
    // The stock bottom edge comes back with it too, and a cut's still frame never outlives the live page.
    LiveChrome.reset()
    cover.clear()
    main.removeCallbacks(watchdog)
    // Compose drops the AndroidView in this frame; stop the React tree once it is off screen.
    main.post { stopSurface() }
  }

  private fun stopSurface() {
    val old = surface ?: return
    surface = null
    frame = null
    runCatching { old.stop() }
  }

  /** One still on screen: its view above the React view and the bitmap it draws. */
  private class Shot(val view: ImageView, val bitmap: Bitmap)

  private inner class CoverOps : LiveCutCover.Ops<Shot> {
    override fun capture(): Shot? {
      val holder = frame ?: return null
      val content = surface?.view ?: return null
      // Only a frame the owner sees: before the first frame the native page covers the (alpha 0) React view.
      if (!ready || !holder.isAttachedToWindow || !holder.isShown || content.width <= 0 || content.height <= 0) return null
      val bitmap = LiveFrameSnapshot.capture(content) ?: return null
      return Shot(CoverImageView(activity).apply { setImageBitmap(bitmap) }, bitmap)
    }

    override fun show(shot: Shot) {
      val holder = frame ?: return
      shot.view.alpha = 1f
      holder.addView(shot.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    override fun reveal(shot: Shot, done: () -> Unit) {
      shot.view.animate().alpha(0f).setDuration(LiveCutCover.FADE_MS).setInterpolator(DecelerateInterpolator()).withEndAction(done).start()
    }

    override fun release(shot: Shot) {
      shot.view.animate().cancel()
      (shot.view.parent as? ViewGroup)?.removeView(shot.view)
      // Off the view first: a recycled bitmap must never be drawn again.
      shot.view.setImageDrawable(null)
      if (!shot.bitmap.isRecycled) shot.bitmap.recycle()
    }

    override fun schedule(delayMs: Long, task: () -> Unit): () -> Unit {
      val runnable = Runnable(task)
      main.postDelayed(runnable, delayMs)
      return { main.removeCallbacks(runnable) }
    }
  }

  companion object {
    const val COMPONENT = "LiveHomeRoot"
    private const val TAG = "TakuLiveHome"

    /**
     * A host when the live desktop is switched on and the breaker allows it; null otherwise, and then
     * nothing here runs. Arms the breaker (see [LiveHomeSwitch.begin]).
     */
    fun create(activity: Activity, topInset: Dp, bottomInset: Dp): LiveHomeHost? =
      createLive(activity, topInset, bottomInset).also { if (it == null) { LiveStatusBar.reset(); LiveChrome.reset() } }

    /** Null keeps the native desktop; [create] then resets the status bar and bottom chrome a previous live desktop may have set. */
    private fun createLive(activity: Activity, topInset: Dp, bottomInset: Dp): LiveHomeHost? {
      val switch = LiveHomeRuntime.switch(activity)
      if (!switch.optedIn) return null
      val decision = runCatching { switch.begin() }.getOrElse { LiveHomeSwitch.Decision(LiveHomeSwitch.Mode.NATIVE, "error") }
      Log.i(TAG, "mode=${decision.mode} reason=${decision.reason}")
      if (decision.mode != LiveHomeSwitch.Mode.LIVE) return null
      LiveHomeRuntime.registerGoldenCloser()
      val props = Bundle().apply {
        // The desktop's own clear area, in dp: the status bar above, the AI entry strip below.
        putDouble("topInset", topInset.value.toDouble())
        putDouble("bottomInset", bottomInset.value.toDouble())
      }
      return LiveHomeHost(activity, switch, props)
    }
  }
}

/**
 * The live page's view: the React surface's view and, while a hot cut is on, the still frame above it. Leaving the
 * window (the pager dropped the page, Home went away) takes any still off with it.
 */
@SuppressLint("ViewConstructor")
private class LiveHomeFrame(context: Context, private val onDetached: () -> Unit) : FrameLayout(context) {
  override fun onDetachedFromWindow() {
    onDetached()
    super.onDetachedFromWindow()
  }
}

/** The hot cut's still: never clickable, focusable or seen by accessibility, and every touch falls through to React. */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
private class CoverImageView(context: Context) : ImageView(context) {
  init {
    isClickable = false
    isLongClickable = false
    isFocusable = false
    isFocusableInTouchMode = false
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    scaleType = ScaleType.FIT_XY
  }

  override fun dispatchTouchEvent(event: MotionEvent?): Boolean = false
  override fun onTouchEvent(event: MotionEvent?): Boolean = false
}

/**
 * A still of a view's current frame. Recorded into a [Picture] and rendered by `Bitmap.createBitmap(Picture)`
 * (API 28+), which renders on the GPU when the picture holds hardware bitmaps (Fresco decodes into them): a software
 * `View.draw(Canvas(bitmap))` would throw on those. Synchronous, so it runs in the same main-thread turn as the
 * reload, before the old tree is torn down, and it holds only the React view, never Home's chrome above it (a window
 * PixelCopy is asynchronous and copies the whole window). Any failure is no still, never a crash.
 */
internal object LiveFrameSnapshot {
  fun capture(view: View): Bitmap? {
    val width = view.width
    val height = view.height
    if (width <= 0 || height <= 0) return null
    return try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val picture = Picture()
        val canvas = picture.beginRecording(width, height)
        try { view.draw(canvas) } finally { picture.endRecording() }
        Bitmap.createBitmap(picture, width, height, Bitmap.Config.ARGB_8888)
      } else {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try { view.draw(Canvas(bitmap)); bitmap } catch (e: RuntimeException) { bitmap.recycle(); throw e }
      }
    } catch (e: Exception) {
      Log.w("TakuLiveHome", "no hot-cut still: ${e.message}")
      null
    } catch (e: OutOfMemoryError) {
      Log.w("TakuLiveHome", "no hot-cut still: out of memory")
      null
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
