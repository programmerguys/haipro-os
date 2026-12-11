package org.agentos.agent.bridge.surface

import org.agentos.agent.bridge.shells.FiveShells
import org.agentos.agent.bridge.shells.OsShell

import android.annotation.SuppressLint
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
import com.facebook.react.interfaces.fabric.ReactSurface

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
          main.post { provider.attach(clientFor(caller), hostToken, displayId, viewport, version) }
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
        binder.transact(code, data, null, IBinder.FLAG_ONEWAY)
      } finally {
        data.recycle()
      }
    }
  }

  private companion object { const val TAG = "TakuSurfaceBroker" }
}

/**
 * Builds `MinusOneFeed` on the application's one ReactHost (the same host as the feed cards and
 * panels) and wraps it in a SurfaceControlViewHost. It never constructs a ReactHost.
 */
internal class ReactEmbeddedSurfaceFactory(private val context: Context) : EmbeddedSurfaceFactory {
  override fun create(displayId: Int, hostToken: Any?, viewport: Viewport, onImeRequest: (show: Boolean, windowFocused: Boolean) -> Unit): EmbeddedSurface? {
    if (Build.VERSION.SDK_INT < SurfaceBrokerWire.MIN_SDK) return null
    val host = (context.applicationContext as? ReactApplication)?.reactHost ?: return null
    val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(displayId)
      ?: throw IllegalStateException("display $displayId is gone")
    val displayContext = context.createDisplayContext(display)
    val hostInput = hostToken as InputTransferToken
    val windows = displayContext.getSystemService(WindowManager::class.java)
    val viewHost = SurfaceControlViewHost(displayContext, display, hostInput)
    var surface: ReactSurface? = null
    try {
      // navigationBarBottom: the chat's bottom safe-area inset (MinusOneChatRoot). A change of it
      // rebuilds the surface (MinusOneSurfaceProvider.updateViewport), so it never goes stale.
      val props = Bundle().apply {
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
      return ReactEmbeddedSurface(viewHost, surface, root, pkg, onImeRequest)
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
  private val surface: ReactSurface,
  private val root: View,
  override val surfacePackage: SurfaceControlViewHost.SurfacePackage,
  onImeRequest: (show: Boolean, windowFocused: Boolean) -> Unit,
) : EmbeddedSurface {
  private var textFocused = false
  private val focusListener = ViewTreeObserver.OnGlobalFocusChangeListener { _, now ->
    val editing = now != null && now.onCheckIsTextEditor()
    // hasWindowFocus: the embedded window can hold window focus while Home's own window reports none
    // (it keeps focus across page swipes once granted); Home must not read that as "Home is not in front".
    if (editing != textFocused) { textFocused = editing; onImeRequest(editing, root.hasWindowFocus()) }
  }

  init { root.viewTreeObserver.addOnGlobalFocusChangeListener(focusListener) }

  override fun resize(widthPx: Int, heightPx: Int) = viewHost.relayout(widthPx, heightPx)

  override fun setImeInset(bottomPx: Int) = root.setPadding(0, 0, 0, bottomPx)

  override fun setDormant(dormant: Boolean) {
    // INVISIBLE skips the embedded window's draw traversal: no buffers while off-screen. The JS
    // runtime keeps running; pausing JS work for off-screen surfaces is a later milestone.
    root.visibility = if (dormant) View.INVISIBLE else View.VISIBLE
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
    surface.stop()
  }

  override fun release() {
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
  override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN -> policy.down(event.x, event.y)
      MotionEvent.ACTION_MOVE -> if (policy.decision == TouchHandoffPolicy.Decision.UNDECIDED &&
        policy.move(event.x, event.y) == TouchHandoffPolicy.Decision.HOST) {
        if (runCatching { transfer() }.getOrDefault(false)) return true
        policy.transferRefused()
      }
      MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> policy.end()
    }
    return false
  }
}
