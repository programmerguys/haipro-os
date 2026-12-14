package org.agentos.agent.bridge.surface

import org.agentos.agent.bridge.shells.FiveShells
import org.agentos.agent.bridge.shells.OsShell

import android.annotation.SuppressLint
import android.app.LocaleManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.Process
import android.util.Log
import android.view.MotionEvent
import android.view.SurfaceControlViewHost
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.window.InputTransferToken
import com.facebook.react.ReactApplication
import com.facebook.react.uimanager.util.ReactFindViewUtil
import com.facebook.react.interfaces.fabric.ReactSurface
import java.util.UUID
import org.agentos.agent.bridge.regions.RegionVisibility

/** Stable for one attach and all its remounts. Neither the Binder handle nor a user ID enters JS. */
private class SessionHost(val input: InputTransferToken, display: Int) {
  val motionSession = "$display-${UUID.randomUUID()}"
}

/**
 * Binder front of [MinusOneSurfaceProvider]: the hot core's `TakuSurfaceBroker`.
 *
 * Calls are one-way and re-posted to the main thread, where SurfaceControlViewHost and React
 * surfaces must live. Only this app's UID may call (the service is also not exported).
 */
class TakuSurfaceBrokerService : Service() {
  private val main = Handler(Looper.getMainLooper())
  private lateinit var provider: MinusOneSurfaceProvider
  private val clients = HashMap<IBinder, RemoteClient>()

  override fun onCreate() {
    super.onCreate()
    // Evicted, rejected, broken, detached or dead clients leave the map at once, not at onDestroy.
    // With the five-shell pool on (files/five_shell_pool + minus_one_surface), the -1 page is Shell 1:
    // off-screen at a hot cut it is suspended instead of restarted, and remounted when shown again.
    val pool = FiveShells.poolFor(this, OsShell.MINUS_ONE)
    provider = MinusOneSurfaceProvider(ReactEmbeddedSurfaceFactory(this), Build.VERSION.SDK_INT,
      onClientGone = { key -> dropClient(key as IBinder) },
      onAnyVisible = if (pool != null) MinusOneShellSurface.visibilityRelay { pool } else { _ -> })
    if (pool != null) {
      shell = MinusOneShellSurface({ if (::provider.isInitialized) provider else null }, { (application as? ReactApplication)?.reactHost })
        .also { pool.register(it, visible = false) }
    }
    // Pool or not: every host reload rebuilds the -1 surfaces instead of restarting them in place.
    MinusOneReloads.register(provider)
  }

  private var shell: MinusOneShellSurface? = null

  override fun onBind(intent: Intent?): IBinder = stub

  override fun onDestroy() {
    MinusOneReloads.unregister(provider)
    shell?.let { FiveShells.pool?.unregister(OsShell.MINUS_ONE, it) }
    shell = null
    provider.releaseAll()
    clients.values.forEach { it.unlink() }
    clients.clear()
    super.onDestroy()
  }

  private val stub = object : Binder() {
    init { attachInterface(null, SurfaceBrokerWire.DESCRIPTOR) }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
      if (code == INTERFACE_TRANSACTION) return super.onTransact(code, data, reply, flags)
      if (Binder.getCallingUid() != Process.myUid()) return false
      data.enforceInterface(SurfaceBrokerWire.DESCRIPTOR)
      val caller = data.readStrongBinder() ?: return false
      when (code) {
        SurfaceBrokerWire.ATTACH -> {
          val hostToken = InputTransferToken.CREATOR.createFromParcel(data)
          val displayId = data.readInt()
          val viewport = data.readViewport()
          val version = data.readInt()
          main.post { provider.attach(clientFor(caller), SessionHost(hostToken, displayId), displayId, viewport, version) }
        }
        SurfaceBrokerWire.UPDATE_VIEWPORT -> {
          val viewport = data.readViewport()
          main.post { provider.updateViewport(caller, viewport) }
        }
        SurfaceBrokerWire.SET_VISIBILITY -> {
          val visible = data.readInt() != 0
          val progress = data.readFloat()
          main.post { provider.setVisibility(caller, visible, progress) }
        }
        SurfaceBrokerWire.DETACH -> main.post { provider.detach(caller) }
        SurfaceBrokerWire.IME_STATE -> {
          val shown = data.readInt() != 0
          main.post { provider.imeState(caller, shown) }
        }
        else -> return super.onTransact(code, data, reply, flags)
      }
      return true
    }
  }

  private fun clientFor(binder: IBinder): RemoteClient = clients.getOrPut(binder) { RemoteClient(binder) }

  private fun dropClient(binder: IBinder) { clients.remove(binder)?.unlink() }

  private fun Parcel.readViewport() = Viewport(readInt(), readInt(), readInt(), readInt(), readInt())

  /** The Home client's callback binder; its death frees the session's surface. */
  private inner class RemoteClient(private val binder: IBinder) : MinusOneSurfaceProvider.Client, IBinder.DeathRecipient {
    override val key: Any get() = binder

    init { runCatching { binder.linkToDeath(this, 0) } }

    override fun onSurface(surfacePackage: Any, sessionId: Long) = send(SurfaceBrokerWire.ON_SURFACE) {
      writeLong(sessionId)
      writeInt(1)
      (surfacePackage as SurfaceControlViewHost.SurfacePackage).writeToParcel(this, 0)
    }

    // v2 optional extension for an intentionally suspended surface. Older clients reconnect.
    override fun onSuspended(sessionId: Long) = send(SurfaceBrokerWire.ON_SURFACE) {
      writeLong(sessionId)
      writeInt(0)
      writeInt(1)
    }

    override fun onError(code: Int) = send(SurfaceBrokerWire.ON_ERROR) { writeInt(code) }

    // The second int was appended to ON_IME_REQUEST (surface-broker.contract.json clientPayloads); a Home
    // that reads only the first still works, one that reads both treats a missing second as 0.
    override fun onImeRequest(show: Boolean, windowFocused: Boolean) = send(SurfaceBrokerWire.ON_IME_REQUEST) {
      writeInt(if (show) 1 else 0)
      writeInt(if (windowFocused) 1 else 0)
    }

    override fun binderDied() {
      main.post { provider.clientDied(binder) }
    }

    fun unlink() { runCatching { binder.unlinkToDeath(this, 0) } }

    private inline fun send(code: Int, body: Parcel.() -> Unit) {
      val data = Parcel.obtain()
      try {
        data.writeInterfaceToken(SurfaceBrokerWire.CLIENT_DESCRIPTOR)
        data.body()
        check(binder.transact(code, data, null, IBinder.FLAG_ONEWAY))
      } finally {
        data.recycle()
      }
    }
  }

  private companion object { const val TAG = "TakuSurfaceBroker" }
}

/**
 * Builds `MinusOneFeed` on the application's one ReactHost (shared with the independent Agent Activity) and wraps it in a SurfaceControlViewHost. It never constructs a ReactHost.
 */
internal class ReactEmbeddedSurfaceFactory(private val context: Context) : EmbeddedSurfaceFactory {
  override fun create(displayId: Int, hostToken: Any?, viewport: Viewport, onImeRequest: (show: Boolean, windowFocused: Boolean) -> Unit): EmbeddedSurface? {
    if (Build.VERSION.SDK_INT < SurfaceBrokerWire.MIN_SDK) return null
    val host = (context.applicationContext as? ReactApplication)?.reactHost ?: return null
    val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(displayId)
      ?: throw IllegalStateException("display $displayId is gone")
    val displayContext = context.createDisplayContext(display)
    val sessionHost = hostToken as SessionHost
    val hostInput = sessionHost.input
    val windows = displayContext.getSystemService(WindowManager::class.java)
    val viewHost = SurfaceControlViewHost(displayContext, display, hostInput)
    var surface: ReactSurface? = null
    try {
      // navigationBarBottom: optional inset for older clients. A change of it
      // rebuilds the surface (MinusOneSurfaceProvider.updateViewport), so it never goes stale.
      val props = Bundle().apply {
        // A service can keep the system locale even when Home has an app-specific override.
        val preferred = context.getSystemService(LocaleManager::class.java)?.applicationLocales?.get(0)
        putString("homeLocale", (preferred ?: context.resources.configuration.locales[0]).toLanguageTag())
        putString("motionSession", sessionHost.motionSession)
        putInt("densityDpi", viewport.densityDpi)
        putDouble("navigationBarBottom", viewport.navigationBarDp)
      }
      surface = host.createSurface(displayContext, SurfaceBrokerWire.COMPONENT, props).also { it.start() }
      val slop = ViewConfiguration.get(displayContext).scaledTouchSlop.toFloat()
      var embeddedInput: InputTransferToken? = null
      // Hands the current gesture from the embedded window to Home's window (API 35).
      val root = TouchHandoffFrame(displayContext, TouchHandoffPolicy(slop)) {
        val from = embeddedInput
        from != null && windows != null && windows.transferTouchGesture(from, hostInput)
      }
      surface.view?.let { view ->
        (view.parent as? ViewGroup)?.removeView(view)
        root.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
      }
      root.setPadding(0, 0, 0, viewport.rootPaddingPx)
      viewHost.setView(root, viewport.widthPx, viewport.heightPx)
      val pkg = viewHost.surfacePackage ?: throw IllegalStateException("no surface package")
      embeddedInput = pkg.inputTransferToken
      return ReactEmbeddedSurface(viewHost, surface, root, pkg, onImeRequest) {
        host.createSurface(displayContext, SurfaceBrokerWire.COMPONENT, Bundle(props))
      }
    } catch (e: Exception) {
      Log.w("TakuSurfaceBroker", "cannot build ${SurfaceBrokerWire.COMPONENT}", e)
      runCatching { surface?.stop() }
      runCatching { viewHost.release() }
      throw e
    }
  }
}

private class ReactEmbeddedSurface(
  private val viewHost: SurfaceControlViewHost,
  private var surface: ReactSurface,
  private val root: TouchHandoffFrame,
  override val surfacePackage: SurfaceControlViewHost.SurfacePackage,
  onImeRequest: (show: Boolean, windowFocused: Boolean) -> Unit,
  private val freshSurface: () -> ReactSurface,
) : EmbeddedSurface {
  private val motion = SurfaceMotion(root)
  init {
    root.obscured = motion::obscured
    RegionVisibility.embedded(root, surfacePackage.inputTransferToken)
  }
  // Leave the last compositor buffer in place until Fabric has mounted the new content.
  // No bitmap or retained draw layer. Input on the retired tree is disabled immediately.
  private val hold = ViewTreeObserver.OnPreDrawListener { false }
  private var held = false

  private fun unhold() {
    if (held && root.viewTreeObserver.isAlive) root.viewTreeObserver.removeOnPreDrawListener(hold)
    held = false
  }

  override fun restartInWindow(): Boolean {
    if (!stopped || !held || !root.isShown || !root.isAttachedToWindow) return false
    val next = freshSurface()
    try {
      next.start()
      val view = checkNotNull(next.view)
      (view.parent as? ViewGroup)?.removeView(view)
      root.removeAllViews()
      root.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
      surface = next
      stopped = false
      return true
    } catch (failure: Exception) {
      runCatching { next.stop() }
      throw failure
    }
  }

  override fun prepareHandoff(previous: EmbeddedSurface) {
    if (previous is ReactEmbeddedSurface) motion.prepareFrom(previous.motion)
  }

  override fun packageSent() = motion.packageSent()

  private var pendingFrame: ViewTreeObserver.OnPreDrawListener? = null

  private val main = Handler(Looper.getMainLooper())
  private var timeout: Runnable? = null

  private fun watchVisibleFrame() {
    timeout?.let {
      main.removeCallbacks(it)
      if (root.visibility == View.VISIBLE) main.postDelayed(it, 3000L)
    }
  }

  override fun whenReady(result: (Boolean) -> Unit) {
    // Scoped to this window. A previous chat bundle used the same registration name but lacks
    // the Feed root. Leave native Feed visible for such bundles and while the surface is dormant.
    val candidate = surface
    // Switch from the unconditional stop barrier to the readiness predicate synchronously.
    // Removing a veto inside onPreDraw would still veto that traversal, allowing input too soon.
    val retained = held
    unhold()
    val listener = object : ViewTreeObserver.OnPreDrawListener {
      override fun onPreDraw(): Boolean {
        val feed = ReactFindViewUtil.findView(root, "taku-live-feed")
        if (feed == null || !feed.isShown || feed.width <= 0 || feed.height <= 0) return !retained
        root.viewTreeObserver.removeOnPreDrawListener(this)
        pendingFrame = null
        motion.beforeFirstDraw()
        // A frame commit is a buffer submission, not evidence of physical presentation.
        // Keep input retired and the timeout armed until this exact candidate has drawn.
        val committed = Runnable {
          main.post {
            if (!stopped && candidate === surface && timeout != null) {
              cancelFrame()
              if (retained) {
                root.resumeInput(motion::obscured)
                Log.i("TakuSurfaceBroker", "same-window Feed committed")
              }
              result(true)
            }
          }
        }
        if (retained && root.isHardwareAccelerated) root.viewTreeObserver.registerFrameCommitCallback(committed)
        else root.postOnAnimation(committed)
        return true
      }
    }
    timeout = Runnable {
      cancelFrame()
      if (!stopped) result(false)
    }
    watchVisibleFrame()
    pendingFrame = listener
    root.viewTreeObserver.addOnPreDrawListener(listener)
    root.invalidate()
  }

  private fun cancelFrame() {
    timeout?.let { main.removeCallbacks(it) }
    timeout = null
    pendingFrame?.let { root.viewTreeObserver.removeOnPreDrawListener(it) }
    pendingFrame = null
  }

  private var textFocused = false
  private val focusListener = ViewTreeObserver.OnGlobalFocusChangeListener { _, now ->
    val editing = now != null && now.onCheckIsTextEditor()
    // hasWindowFocus: the embedded window can hold window focus while Home's own window reports none
    // (it keeps focus across page swipes once granted); Home must not read that as "Home is not in front".
    if (editing != textFocused) { textFocused = editing; onImeRequest(editing, root.hasWindowFocus()) }
  }

  init { root.viewTreeObserver.addOnGlobalFocusChangeListener(focusListener) }

  override fun resize(widthPx: Int, heightPx: Int) {
    motion.invalidate()
    viewHost.relayout(widthPx, heightPx)
  }

  override fun setImeInset(bottomPx: Int) {
    motion.invalidate()
    root.setPadding(0, 0, 0, bottomPx)
  }

  override fun setDormant(dormant: Boolean) {
    if (dormant) {
      root.cancelInput()
      motion.invalidate()
    }
    // INVISIBLE skips the embedded window's draw traversal: no buffers while off-screen. The JS
    // runtime keeps running; pausing JS work for off-screen surfaces is a later milestone.
    root.visibility = if (dormant) View.INVISIBLE else View.VISIBLE
    watchVisibleFrame()
  }

  override fun clearInputFocus() = EmbeddedFieldRelease.release(object : EmbeddedFieldRelease.Window {
    override fun hasFocusedView() = root.findFocus() != null
    override fun clearFocusedView() {
      // Outside touch mode View.clearFocus hands focus to the first focusable view (a Pressable's
      // ReactViewGroup), and the keyboard then serves that view as a TYPE_NULL editor. Block it.
      val group = root as? ViewGroup
      val before = group?.descendantFocusability
      group?.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
      try { root.findFocus()?.clearFocus() } finally { if (before != null) group.descendantFocusability = before }
    }
    override fun hideSoftInput() {
      root.context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(root.windowToken, 0)
    }
  })

  /** Set once [surface] left the host; stopping it again would hit the next runtime with a stale handler. */
  private var stopped = false

  override fun stopForReload() {
    // ReactSurface.stop drops the surface from the host's attached set and stops it on the current
    // runtime; Fabric keeps the mounted views, so the window still shows the last frame.
    if (stopped) return
    stopped = true
    cancelFrame()
    root.retire()
    if (!held && root.isShown) {
      root.viewTreeObserver.addOnPreDrawListener(hold)
      held = true
    }
    motion.freeze()
    surface.stop()
  }

  override fun release() {
    RegionVisibility.embedded(root, null)
    cancelFrame()
    unhold()
    root.retire()
    motion.release()
    runCatching { root.viewTreeObserver.removeOnGlobalFocusChangeListener(focusListener) }
    if (!stopped) { stopped = true; runCatching { surface.stop() } }
    runCatching { surfacePackage.release() }
    viewHost.release()
  }
}

/** Root of the embedded window: hands clearly horizontal gestures back to Home's pager. */
@SuppressLint("ViewConstructor")
private class TouchHandoffFrame(
  context: Context,
  private val policy: TouchHandoffPolicy,
  private val transfer: () -> Boolean,
) : FrameLayout(context) {
  private val input = SurfaceInput()
  var obscured: ((Float, Float) -> Boolean)? = null
  private var suppressed = false
  private var retired = false
  fun cancelInput() {
    input.release()
    policy.end()
  }

  fun resumeInput(check: (Float, Float) -> Boolean) {
    suppressed = false
    obscured = check
    retired = false
  }

  fun retire() {
    retired = true
    obscured = null
    cancelInput()
  }

  override fun dispatchTouchEvent(event: MotionEvent): Boolean {
    if (retired) return false
    val action = event.actionMasked
    if (action == MotionEvent.ACTION_DOWN) {
      cancelInput()
      suppressed = obscured?.invoke(event.x, event.y) == true
      if (!suppressed) input.down()
    }
    if (suppressed) {
      if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_UP) suppressed = false
      return true
    }
    val handled = super.dispatchTouchEvent(event)
    if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_UP ||
      (action == MotionEvent.ACTION_DOWN && !handled)) cancelInput()
    return handled
  }

  override fun onDetachedFromWindow() {
    cancelInput()
    super.onDetachedFromWindow()
  }

  override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN -> policy.down(event.x, event.y)
      MotionEvent.ACTION_MOVE -> if (policy.decision == TouchHandoffPolicy.Decision.UNDECIDED &&
        policy.move(event.x, event.y) == TouchHandoffPolicy.Decision.HOST) {
        if (runCatching { transfer() }.getOrDefault(false)) {
          cancelInput()
          return true
        }
        policy.transferRefused()
      }
      MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> policy.end()
    }
    return false
  }
}
