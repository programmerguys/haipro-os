package org.agentos.agent.home.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.InputMethod
import androidx.annotation.RequiresApi
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import io.github.colonelpanic8.freefall.skydive.SkydiveRejected
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import io.github.colonelpanic8.freefall.TakuLiveHost
import io.github.colonelpanic8.freefall.control.CaptureRejected
import io.github.colonelpanic8.freefall.control.ScreenCommandRequest
import io.github.colonelpanic8.freefall.control.ScreenGesture
import io.github.colonelpanic8.freefall.control.ScreenRect
import io.github.colonelpanic8.freefall.control.ScreenTransport
import io.github.colonelpanic8.freefall.skydive.ScreenFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.agentos.agent.home.ScreenState
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.sign

/**
 * Framework-bound component of the existing assistant. The retrieve-windows capability is used only
 * for window ids and focus. Never call getRoot() or read titles, nodes, text or keys here.
 * [ScreenKeyboard] writes to the focused field and reads nothing back.
 */
class HaiProScreenService : AccessibilityService() {
  private var lastTouchAt = 0L

  @RequiresApi(33)
  override fun onCreateInputMethod(): InputMethod = ScreenKeyboard(this)

  @Volatile private var windowRevision = 0L
  @Volatile private var windowChangedAt = 0L
  private val foreground = ScreenAccess.Foreground()
  private var nextCapture = 0L

  override fun onServiceConnected() {
    super.onServiceConnected()
    if (instance != null && instance !== this) SystemTakuLive.stop()
    instance = this
    TakuLiveHost.current?.controller?.refreshScreenReady()
    SystemTakuLive.ready(this)
  }

  override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    val opened = event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
    if (!opened && event?.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED) return
    if (opened) foreground.opened(event.windowId, event.packageName?.toString())
    val shown = followFocus()
    // The framework lists only windows that can take input. The microphone dot, the edge glow and
    // our ink are not among them, so they cannot invalidate a frame or receive a gesture.
    if (opened && shown.any { it.id == event.windowId }) windowChanged()
    val front = foreground.front()
    if (SystemTakuLive.permit() == null) {
      if (front == ScreenAccess.Front.CLEAR) SystemTakuLive.resume(DIALOG)
      return
    }
    if (front == ScreenAccess.Front.UNKNOWN && !awaitingOwner) awaitingOwner = main.postDelayed(ownerless, OWNER_MS)
    if (front != ScreenAccess.Front.PROTECTED) return
    when {
      !ScreenState.usable(this) -> SystemTakuLive.stop()
      foreground.systemUi() -> SystemTakuLive.pause("SYSTEM_UI")
      // An app the session opened may ask for a permission. The user answers it unseen and the session goes on.
      foreground.permissionDialog() -> SystemTakuLive.pause(DIALOG)
      else -> SystemTakuLive.stop()
    }
  }

  private val main = Handler(Looper.getMainLooper())
  private var awaitingOwner = false

  /**
   * A window normally names its owner within milliseconds. Since Android 14 permission dialogs never do, as they hide
   * from services that are not accessibility tools. Wait for the next window that does.
   */
  private val ownerless = Runnable {
    awaitingOwner = false
    if (SystemTakuLive.permit() == null || front() != ScreenAccess.Front.UNKNOWN) return@Runnable
    if (ScreenState.usable(this)) SystemTakuLive.pause(DIALOG) else SystemTakuLive.stop()
  }

  private fun windowChanged() {
    windowChangedAt = System.currentTimeMillis()
    windowRevision++
  }

  /** Main thread. Focus can move before its event arrives, so captures and gestures also ask. */
  private fun followFocus(): List<AccessibilityWindowInfo> {
    val shown = windows
    if (foreground.focus(shown.firstOrNull { it.isFocused }?.id)) windowChanged()
    return shown
  }

  override fun onInterrupt() { if (instance === this) SystemTakuLive.stop() }
  override fun onUnbind(intent: Intent?): Boolean { release(); return super.onUnbind(intent) }
  override fun onDestroy() { release(); super.onDestroy() }

  private fun release() {
    if (instance !== this) return
    instance = null
    main.removeCallbacks(ownerless)
    SystemTakuLive.stop()
    TakuLiveHost.current?.controller?.refreshScreenReady()
  }

  private fun front(): ScreenAccess.Front { followFocus(); return foreground.front() }

  private fun allowed(lease: String): Boolean = instance === this && ScreenAccess.allowed(
    lease, SystemTakuLive.permit(), ScreenState.usable(this), blocked = front() != ScreenAccess.Front.CLEAR,
  )

  @RequiresApi(30)
  private suspend fun captureMain(lease: String): Bitmap {
    delay((nextCapture - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
    if (!allowed(lease)) throw CaptureRejected(false)
    // The framework rate limits screenshots per service. Do not busy-loop when denied.
    nextCapture = SystemClock.elapsedRealtime() + 425L
    return suspendCancellableCoroutine { reply ->
      takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
        override fun onSuccess(result: ScreenshotResult) {
          val buffer = result.hardwareBuffer
          try {
            if (!reply.isActive) return
            if (!allowed(lease)) throw CaptureRejected(false)
            val bitmap = checkNotNull(Bitmap.wrapHardwareBuffer(buffer, result.colorSpace))
            reply.resume(bitmap) { _, lost, _ -> lost.recycle() }
          } catch (failure: Exception) {
            if (reply.isActive) reply.resumeWithException(failure)
          } finally { buffer.close() }
        }
        override fun onFailure(errorCode: Int) {
          if (reply.isActive) reply.resumeWithException(CaptureRejected(Build.VERSION.SDK_INT >= 34 && errorCode == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW))
        }
      })
    }
  }

  @RequiresApi(30)
  private suspend fun sendKeys(action: ScreenGesture.Keyboard, allowed: () -> Boolean) {
    if (Build.VERSION.SDK_INT < 33) throw SkydiveRejected("typing needs Android 13 or newer")
    val keyboard = inputMethod as? ScreenKeyboard ?: throw SkydiveRejected("the keyboard is not connected yet")
    // Until a tap has moved the focus, the previous field would take the text.
    delay((lastTouchAt + FOCUS_SETTLE_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
    keyboard.perform(action, allowed)
  }

  @RequiresApi(30)
  private suspend fun sendGesture(action: ScreenGesture) {
    val builder = GestureDescription.Builder().setDisplayId(Display.DEFAULT_DISPLAY)
    fun stroke(x: Int, y: Int, toX: Int, toY: Int, ms: Long, start: Long = 0) {
      val path = Path().apply {
        moveTo(x.toFloat(), y.toFloat())
        if (x != toX || y != toY) lineTo(toX.toFloat(), toY.toFloat())
      }
      builder.addStroke(GestureDescription.StrokeDescription(path, start, ms))
    }
    var rest: GestureDescription? = null
    when (action) {
      ScreenGesture.Home -> return global(GLOBAL_ACTION_HOME)
      ScreenGesture.Back -> return global(GLOBAL_ACTION_BACK)
      is ScreenGesture.Keyboard -> error("not a touch")
      is ScreenGesture.Tap -> repeat(action.count) {
        stroke(action.x, action.y, action.x, action.y, action.durationMs, it * (action.durationMs + TAP_GAP_MS))
      }
      is ScreenGesture.Swipe -> if (action.settles) rest = settle(builder, action)
        else stroke(action.startX, action.startY, action.endX, action.endY, action.durationMs)
      is ScreenGesture.Pinch -> {
        stroke(action.startA.x, action.startA.y, action.endA.x, action.endA.y, action.durationMs)
        stroke(action.startB.x, action.startB.y, action.endB.x, action.endB.y, action.durationMs)
      }
    }
    val succeeded = dispatch(builder.build()) && (rest == null || dispatch(rest))
    lastTouchAt = SystemClock.elapsedRealtime()
    // The user touching the screen cancels an injected gesture.
    if (!succeeded) throw SkydiveRejected("the gesture was interrupted")
  }

  private suspend fun dispatch(gesture: GestureDescription): Boolean = suspendCancellableCoroutine { reply ->
    val callback = object : GestureResultCallback() {
      override fun onCompleted(gestureDescription: GestureDescription) { if (reply.isActive) reply.resume(true) }
      override fun onCancelled(gestureDescription: GestureDescription) { if (reply.isActive) reply.resume(false) }
    }
    if (!dispatchGesture(gesture, callback, null) && reply.isActive) reply.resume(false)
  }

  /** Adds the swipe to [first] and returns its slow end. Lists fling unless the finger still moves a little before it lifts. */
  @RequiresApi(30)
  private fun settle(first: GestureDescription.Builder, swipe: ScreenGesture.Swipe): GestureDescription {
    val (x, y) = swipe.endX.toFloat() to swipe.endY.toFloat()
    val moving = GestureDescription.StrokeDescription(
      Path().apply { moveTo(swipe.startX.toFloat(), swipe.startY.toFloat()); lineTo(x, y) }, 0, swipe.durationMs, true)
    first.addStroke(moving)
    val slow = Path().apply {
      moveTo(x, y)
      lineTo((x + SETTLE_PX * (swipe.endX - swipe.startX).sign).coerceAtLeast(0f), (y + SETTLE_PX * (swipe.endY - swipe.startY).sign).coerceAtLeast(0f))
    }
    return GestureDescription.Builder().setDisplayId(Display.DEFAULT_DISPLAY)
      .addStroke(moving.continueStroke(slow, 0, SETTLE_MS, false)).build()
  }

  private fun global(action: Int) {
    if (!performGlobalAction(action)) throw SkydiveRejected("the system refused this action")
  }

  @RequiresApi(30)
  private inner class Transport : ScreenTransport {
    private var lease: String? = null
    override fun overlayHost() = this@HaiProScreenService.takeIf { lease?.let(::allowed) == true }

    @Volatile private var delivered: ScreenAccess.Frame? = null
    @Volatile private var captured: ScreenAccess.Frame? = null

    override val currentWindowSince get() =
      delivered?.let { if (it.revision == windowRevision) windowChangedAt else null }

    override fun submitted() {
      delivered = captured?.takeIf { it.revision == windowRevision }
    }

    override suspend fun capture(closeUp: ScreenRect?): ScreenFrame {
      val raw = withContext(Dispatchers.Main.immediate) {
        val key = lease ?: SystemTakuLive.permit()?.also { lease = it } ?: throw CaptureRejected(false)
        val rev = windowRevision
        val image = withTimeout(3500) { captureMain(key) }
        if (!allowed(key) || rev != windowRevision) {
          image.recycle()
          throw CaptureRejected(false)
        }
        captured = ScreenAccess.Frame(rev, image.width, image.height, SystemClock.elapsedRealtime())
        image
      }
      return ScreenFrame.scaled(raw, closeUp)
    }

    override suspend fun command(command: ScreenCommandRequest) = withContext(Dispatchers.Main.immediate) {
      val key = lease
      if (key == null || !allowed(key)) throw SkydiveRejected("the screen is not shared right now")
      val display = getSystemService(android.hardware.display.DisplayManager::class.java)
        .getDisplay(Display.DEFAULT_DISPLAY)
      val bounds = android.graphics.Point()
      @Suppress("DEPRECATION") display.getRealSize(bounds)
      val action = ScreenGesture.parse(command, bounds.x, bounds.y) ?: throw SkydiveRejected("this phone does not offer that input")
      if (action is ScreenGesture.Touch &&
        delivered?.current(windowRevision, bounds.x, bounds.y, SystemClock.elapsedRealtime()) != true)
        throw SkydiveRejected("the screen changed, look at the next frame first")
      delivered = null
      withTimeoutOrNull(if (action is ScreenGesture.Keyboard) 4_000L else 2_500L) {
        if (action is ScreenGesture.Keyboard) sendKeys(action) { allowed(key) } else sendGesture(action)
      } ?: throw SkydiveRejected("the phone did not respond in time")
    }
  }

  companion object {
    private const val DIALOG = "SYSTEM_DIALOG"
    /** Two rejected captures in a row end a session, which takes at least 400 ms. */
    private const val OWNER_MS = 350L
    private const val TAP_GAP_MS = 80L
    private const val SETTLE_PX = 4
    private const val SETTLE_MS = 100L
    private const val FOCUS_SETTLE_MS = 400L
    @Volatile private var instance: HaiProScreenService? = null
    internal fun available() = Build.VERSION.SDK_INT >= 30 && instance != null
    internal fun front() = instance?.front() ?: ScreenAccess.Front.UNKNOWN
    internal fun transport(): ScreenTransport {
      if (Build.VERSION.SDK_INT >= 30) return checkNotNull(instance).Transport()
      throw UnsupportedOperationException("Taku Live 需要 Android 11 或更高版本")
    }
  }
}
