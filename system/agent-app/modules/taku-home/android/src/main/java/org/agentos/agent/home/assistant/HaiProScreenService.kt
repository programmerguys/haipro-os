package org.agentos.agent.home.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.InputMethod
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.agentos.agent.home.ScreenState
import org.agentos.agent.live.TakuLiveHost
import org.agentos.agent.live.control.CaptureRejected
import org.agentos.agent.live.control.FrameFence
import org.agentos.agent.live.control.ScreenBox
import org.agentos.agent.live.control.ScreenCommandRequest
import org.agentos.agent.live.control.ScreenGesture
import org.agentos.agent.live.control.ScreenOutline
import org.agentos.agent.live.control.ScreenRect
import org.agentos.agent.live.control.ScreenTransport
import org.agentos.agent.live.skydive.ScreenFrame
import org.agentos.agent.live.skydive.SkydiveLate
import org.agentos.agent.live.skydive.SkydiveRejected
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.sign

/**
 * Framework-bound component of the existing assistant. Outside of a session it only follows window ids and focus. While
 * a session shares the screen, [ScreenNodes] also reads the names and places of what is visible there, never what a
 * password field holds, and [HandWatch] notices the user's own touch. Neither sees keys.
 * [ScreenKeyboard] writes to the focused field and reads nothing back.
 */
class HaiProScreenService : AccessibilityService() {
  private var lastTouchAt = 0L

  @RequiresApi(33)
  override fun onCreateInputMethod(): InputMethod = ScreenKeyboard(this)

  /** Goes on counting from one session to the next. */
  private val fence = FrameFence()
  /** How often an app said that something on its screen changed. */
  @Volatile private var contentRevision = 0L
  private val foreground = ScreenAccess.Foreground()
  private var nextCapture = 0L
  private var captureBegan = 0L

  override fun onServiceConnected() {
    super.onServiceConnected()
    if (instance != null && instance !== this) SystemTakuLive.stop()
    instance = this
    TakuLiveHost.current?.controller?.refreshScreenReady()
    SystemTakuLive.ready(this)
  }

  override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    val opened = event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
    contentRevision++
    if (event?.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) return scrolled(event)
    if (!opened && event?.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED) return
    if (opened) foreground.opened(event.windowId, event.packageName?.toString())
    val shown = followFocus()
    // The framework lists only windows that can take input. The microphone dot, the edge glow and
    // our ink are not among them, so they cannot invalidate a frame or receive a gesture. [HandWatch]
    // is, and comes up with the session, just when its first picture is taken.
    if (opened && shown.any { it.id == event.windowId && it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }) fence.windowChanged()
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

  private val questions = Executors.newSingleThreadExecutor { Thread(it, "TakuLiveScrolls").apply { isDaemon = true } }

  private var lastRows = emptyList<Any?>()

  private fun scrolled(event: AccessibilityEvent) {
    // A ListView never says how far it went, only which rows it shows. A list that was merely laid out again repeats them.
    val rows = listOf(event.windowId, event.className, event.fromIndex, event.toIndex)
    if (event.scrollDeltaX == 0 && event.scrollDeltaY == 0 && rows == lastRows) return
    lastRows = rows
    val locate = fence.scrolled()
    // The framework takes the event back. Asking where it was can wait for a busy app, so not on this thread.
    @Suppress("DEPRECATION") val kept = AccessibilityEvent.obtain(event)
    questions.execute {
      val box = runCatching { kept.source }.getOrNull()?.let { android.graphics.Rect().also(it::getBoundsInScreen) }
      locate(box?.let { ScreenBox(it.left, it.top, it.right, it.bottom) })
    }
  }

  /** A session needs to hear more than which window is in front. Otherwise no app has to tell this service anything. */
  private fun listenClosely(on: Boolean) {
    val info = serviceInfo ?: return
    info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_WINDOWS_CHANGED or
      if (on) AccessibilityEvent.TYPE_VIEW_SCROLLED or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED else 0
    info.flags = if (on) info.flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS else info.flags and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS.inv()
    serviceInfo = info
  }

  /** Main thread. Focus can move before its event arrives, so captures and gestures also ask. */
  private fun followFocus(): List<AccessibilityWindowInfo> {
    val shown = windows
    if (foreground.focus(shown.firstOrNull { it.isFocused }?.id)) fence.windowChanged()
    return shown
  }

  override fun onInterrupt() { if (instance === this) SystemTakuLive.stop() }
  override fun onUnbind(intent: Intent?): Boolean { release(); return super.onUnbind(intent) }
  override fun onDestroy() { release(); super.onDestroy() }

  private fun release() {
    if (instance !== this) return
    instance = null
    main.removeCallbacks(ownerless)
    transport?.close()
    questions.shutdown()
    reader.cancel()
    readers.shutdown()
    SystemTakuLive.stop()
    TakuLiveHost.current?.controller?.refreshScreenReady()
  }

  private fun front(): ScreenAccess.Front { followFocus(); return foreground.front() }

  private fun allowed(lease: String): Boolean = instance === this && ScreenAccess.allowed(
    lease, SystemTakuLive.permit(), ScreenState.usable(this), blocked = front() != ScreenAccess.Front.CLEAR,
  )

  @RequiresApi(30)
  private suspend fun captureMain(lease: String, begins: () -> Unit): Bitmap {
    delay((nextCapture - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
    if (!allowed(lease)) throw CaptureRejected(false)
    // The framework rate limits screenshots per service. Do not busy-loop when denied.
    captureBegan = SystemClock.elapsedRealtime()
    nextCapture = captureBegan + 425L
    begins()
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
  private suspend fun sendGesture(action: ScreenGesture, spoiled: suspend () -> String?) {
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
      is ScreenGesture.Tap -> return holding { tap(action, spoiled) }
      is ScreenGesture.Swipe -> if (action.settles) rest = settle(builder, action)
        else stroke(action.startX, action.startY, action.endX, action.endY, action.durationMs)
      is ScreenGesture.Pinch -> {
        stroke(action.startA.x, action.startA.y, action.endA.x, action.endA.y, action.durationMs)
        stroke(action.startB.x, action.startB.y, action.endB.x, action.endB.y, action.durationMs)
      }
    }
    holding { dispatch(builder.build(), rest) }
  }

  /** When the user's own finger last came down, since boot. */
  private var handAt = 0L

  /**
   * Between two parts of a gesture the finger stays on the screen. It must not stay there when the second part never comes,
   * which the app would take for a long press. Another gesture cancels the one that has not ended, and the app is told that
   * the touch did not count. The user's own finger does the same, and letting go after that would cut off the user.
   */
  @RequiresApi(30)
  private suspend fun holding(gesture: suspend () -> Unit) {
    val began = SystemClock.elapsedRealtime()
    try {
      gesture()
    } catch (e: Exception) {
      if ((e is CancellationException || e is SkydiveLate) && handAt < began) {
        val nowhere = Path().apply { moveTo(HandWatch.AT.x.toFloat(), HandWatch.AT.y.toFloat()) }
        dispatchGesture(
          GestureDescription.Builder().setDisplayId(Display.DEFAULT_DISPLAY).addStroke(GestureDescription.StrokeDescription(nowhere, 0, 1)).build(), null, null,
        )
      }
      throw e
    }
  }

  /** The user touching the screen cancels an injected gesture. */
  private suspend fun dispatch(gesture: GestureDescription, rest: GestureDescription? = null) {
    val succeeded = dispatched(gesture) && (rest == null || dispatched(rest))
    lastTouchAt = SystemClock.elapsedRealtime()
    if (!succeeded) throw SkydiveRejected("the gesture was interrupted")
  }

  /**
   * Puts the finger down, looks once more, and only then lifts it, which is what makes a tap. Android reports a new window
   * or a scroll 95 to 180 ms late, so no look before the touch can be sure of what it meets. Whatever opens after the
   * finger came down does not get the touch any more.
   */
  @RequiresApi(30)
  private suspend fun tap(action: ScreenGesture.Tap, spoiled: suspend () -> String?) {
    val path = Path().apply { moveTo(action.x.toFloat(), action.y.toFloat()) }
    fun gesture() = GestureDescription.Builder().setDisplayId(Display.DEFAULT_DISPLAY)
    // A finger that does not move sends nothing after it came down, and Android calls that gesture complete at once.
    val down = GestureDescription.StrokeDescription(path, 0, LIFT_MS, true)
    val began = SystemClock.elapsedRealtime()
    dispatch(gesture().addStroke(down).build())
    delay(began + PRESS_MS - SystemClock.elapsedRealtime())
    followFocus()
    spoiled()?.let { throw SkydiveLate(it) }
    val rest = maxOf(action.durationMs - PRESS_MS, LIFT_MS)
    val up = gesture().addStroke(down.continueStroke(path, 0, rest, false))
    for (again in 1 until action.count) {
      up.addStroke(GestureDescription.StrokeDescription(path, rest + TAP_GAP_MS + (again - 1) * (action.durationMs + TAP_GAP_MS), action.durationMs))
    }
    dispatch(up.build())
  }

  private suspend fun dispatched(gesture: GestureDescription): Boolean = suspendCancellableCoroutine { reply ->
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

  /** One at a time, so that an app that hangs does not hold up more than this. */
  private val readers = Executors.newSingleThreadExecutor { Thread(it, "TakuLiveReader").apply { isDaemon = true } }
  private val reader = CoroutineScope(SupervisorJob() + readers.asCoroutineDispatcher())

  /** Of the session that is running. */
  private var transport: ScreenTransport? = null

  @RequiresApi(30)
  private inner class Transport : ScreenTransport {
    private var lease: String? = null
    override val fence get() = this@HaiProScreenService.fence
    private var hands: HandWatch? = null

    override fun watch(touched: (Long) -> Unit) {
      transport?.close()
      transport = this
      listenClosely(true)
      // While the session is paused the user's touch is none of its business: it may be answering a permission dialog.
      hands = HandWatch(this@HaiProScreenService) {
        handAt = SystemClock.elapsedRealtime()
        if (lease?.let(::allowed) == true) touched(it.eventTime)
      }.also(HandWatch::start)
    }

    override fun close() {
      hands?.stop()
      hands = null
      if (transport !== this) return
      transport = null
      if (instance === this@HaiProScreenService) listenClosely(false)
    }

    private var described: Pair<Long, ScreenOutline>? = null

    override suspend fun outline(millis: Long): ScreenOutline? = withContext(Dispatchers.Default) {
      val key = lease?.takeIf { withContext(Dispatchers.Main.immediate) { allowed(it) } } ?: return@withContext null
      val revision = contentRevision
      described?.let { (at, known) -> if (at == revision) return@withContext known }
      val bounds = screenSize()
      // An app that hangs holds up each question for seconds. Nobody waits for it, least of all with a finger on the screen.
      val until = SystemClock.elapsedRealtime() + millis
      val reading = reader.async { runCatching { ScreenNodes.read(windows, until) }.getOrNull()?.let { ScreenOutline.of(it, bounds.x, bounds.y) } }
      val seen = withTimeoutOrNull(millis) { reading.await() }
      if (!withContext(Dispatchers.Main.immediate) { allowed(key) }) return@withContext null
      seen?.also { described = revision to it }
    }

    private fun screenSize() = android.graphics.Point().also {
      @Suppress("DEPRECATION") getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(it)
    }

    override fun overlayHost() = this@HaiProScreenService.takeIf { lease?.let(::allowed) == true }

    @Volatile private var delivered: ScreenAccess.Frame? = null
    @Volatile private var captured: ScreenAccess.Frame? = null

    override val currentWindowSince get() =
      delivered?.let { if (it.number >= fence.window) fence.windowSince else null }

    override val typedSecret get() = Build.VERSION.SDK_INT >= 33 && (inputMethod as? ScreenKeyboard)?.typedSecret == true

    override fun submitted() {
      delivered = captured?.takeIf { it.number >= fence.window }
    }

    override suspend fun capture(closeUp: ScreenRect?, described: Boolean): ScreenFrame = coroutineScope {
      var began = 0L
      var number = 0L
      val key = withContext(Dispatchers.Main.immediate) { lease ?: SystemTakuLive.permit()?.also { lease = it } ?: throw CaptureRejected(false) }
      var outline: kotlinx.coroutines.Deferred<Pair<ScreenOutline?, Long>>? = null
      val raw = withContext(Dispatchers.Main.immediate) {
        val image = withTimeout(3500) {
          captureMain(key) {
            number = fence.begin()
            // Both at once: neither is of use when the screen changes between them.
            if (described) outline = this@coroutineScope.async {
              val asked = SystemClock.elapsedRealtime()
              outline() to SystemClock.elapsedRealtime() - asked
            }
          }
        }
        if (!allowed(key) || number < fence.window) {
          image.recycle()
          throw CaptureRejected(false)
        }
        began = captureBegan
        captured = ScreenAccess.Frame(number, image.width, image.height, SystemClock.elapsedRealtime())
        image
      }
      val frame = ScreenFrame.scaled(raw, closeUp)
      frame.tookMs = SystemClock.elapsedRealtime() - began
      frame.begun = number
      outline?.await()?.let { (seen, millis) ->
        frame.outline = seen
        frame.describedMs = millis
      }
      frame
    }

    override suspend fun command(command: ScreenCommandRequest, spoiled: suspend () -> String?) = withContext(Dispatchers.Main.immediate) {
      val key = lease
      if (key == null || !allowed(key)) throw SkydiveRejected("the screen is not shared right now")
      val bounds = screenSize()
      val action = ScreenGesture.parse(command, bounds.x, bounds.y) ?: throw SkydiveRejected("this phone does not offer that input")
      if (action is ScreenGesture.Touch &&
        delivered?.current(fence.window, bounds.x, bounds.y, SystemClock.elapsedRealtime()) != true)
        throw SkydiveRejected("the screen changed, look at the next frame first")
      delivered = null
      withTimeoutOrNull(if (action is ScreenGesture.Keyboard) 4_000L else 2_500L) {
        if (action is ScreenGesture.Keyboard) sendKeys(action) { allowed(key) }
        else sendGesture(action) { if (allowed(key)) spoiled() else "the screen is not shared any more" }
      } ?: throw SkydiveRejected("the phone did not respond in time")
    }
  }

  companion object {
    private const val DIALOG = "SYSTEM_DIALOG"
    /** Two rejected captures in a row end a session, which takes at least 400 ms. */
    private const val OWNER_MS = 350L
    private const val TAP_GAP_MS = 80L
    /** Longer than it takes Android to report what happened before, and well short of a long press, which begins at 400. */
    private const val PRESS_MS = 160L
    private const val LIFT_MS = 10L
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
