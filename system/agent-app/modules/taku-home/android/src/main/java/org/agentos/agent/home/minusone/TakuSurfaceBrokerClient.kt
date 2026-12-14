package org.agentos.agent.home.minusone

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.util.Log
import android.view.SurfaceControlViewHost
import android.window.InputTransferToken

/**
 * Binder side of [TakuSurfaceBroker]: binds the provider service, writes the one-way
 * transactions, and receives the provider's callbacks on a fresh client binder per connection.
 *
 * A callback that arrives on an older connection's binder is ignored, so a late SurfacePackage
 * from a dead session can never land on top of a newer one. Every callback is re-posted to the
 * main thread; the listener never runs on a Binder thread.
 */
class TakuSurfaceBrokerClient(
  private val context: Context,
  private val hostToken: () -> InputTransferToken?,
  private val displayId: () -> Int,
  private val listener: Listener,
) : TakuSurfaceBroker {
  interface Listener {
    fun onConnected()
    fun onBrokerDied()
    fun onSurface(sessionId: Long, surfacePackage: SurfaceControlViewHost.SurfacePackage)
    fun onSuspended(sessionId: Long)
    fun onError(code: Int)
    /**
     * A field in the surface gained ([show]) or lost focus. [embeddedWindowFocused]: the embedded window
     * holds window focus at that moment (false from a provider that predates the flag).
     */
    fun onImeRequest(show: Boolean, embeddedWindowFocused: Boolean)
  }

  private val main = Handler(Looper.getMainLooper())
  private var broker: IBinder? = null
  private var client: ClientBinder? = null
  private var connection: Connection? = null

  override fun bind(): Boolean {
    unbind()
    val conn = Connection()
    connection = conn
    val intent = Intent().setComponent(ComponentName(context.packageName, TakuSurfaceBrokerWire.SERVICE_CLASS))
    return try {
      context.bindService(intent, conn, Context.BIND_AUTO_CREATE).also { if (!it) { context.unbindService(conn); connection = null } }
    } catch (e: SecurityException) {
      Log.w(TAG, "bind refused", e)
      connection = null
      false
    }
  }

  override fun unbind() {
    val conn = connection ?: return
    connection = null
    broker?.let { runCatching { it.unlinkToDeath(conn, 0) } }
    broker = null
    client = null
    runCatching { context.unbindService(conn) }
  }

  override fun attach(viewport: SurfaceViewport) {
    val token = hostToken() ?: throw IllegalStateException("SurfaceView has no host token yet")
    val fresh = ClientBinder()
    client = fresh
    transact(TakuSurfaceBrokerWire.ATTACH, fresh) {
      token.writeToParcel(this, 0)
      writeInt(displayId())
      writeViewport(viewport)
      writeInt(TakuSurfaceBrokerWire.VERSION)
    }
  }

  override fun updateViewport(viewport: SurfaceViewport) = transact(TakuSurfaceBrokerWire.UPDATE_VIEWPORT) { writeViewport(viewport) }

  override fun setVisibility(visible: Boolean, progress: Float) = transact(TakuSurfaceBrokerWire.SET_VISIBILITY) {
    writeInt(if (visible) 1 else 0)
    writeFloat(progress)
  }

  override fun detach() = transact(TakuSurfaceBrokerWire.DETACH) {}

  override fun imeState(shown: Boolean) = transact(TakuSurfaceBrokerWire.IME_STATE) { writeInt(if (shown) 1 else 0) }

  private inline fun transact(code: Int, caller: ClientBinder? = client, body: Parcel.() -> Unit) {
    val target = broker ?: throw IllegalStateException("broker not connected")
    val from = caller ?: throw IllegalStateException("no client session")
    val data = Parcel.obtain()
    try {
      data.writeInterfaceToken(TakuSurfaceBrokerWire.DESCRIPTOR)
      data.writeStrongBinder(from)
      data.body()
      // One-way: never wait on the provider from the launcher's UI thread. A dead remote throws
      // DeadObjectException here, which the session treats as a broker death.
      target.transact(code, data, null, IBinder.FLAG_ONEWAY)
    } finally {
      data.recycle()
    }
  }

  private fun Parcel.writeViewport(v: SurfaceViewport) {
    writeInt(v.widthPx); writeInt(v.heightPx); writeInt(v.densityDpi); writeInt(v.imeBottomPx); writeInt(v.navBottomPx)
  }

  private inner class Connection : ServiceConnection, IBinder.DeathRecipient {
    override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
      if (connection !== this) return
      if (service == null) { main.post { listener.onError(0) }; return }
      broker = service
      // Local binders ignore linkToDeath; a provider in another process gets real death notices.
      runCatching { service.linkToDeath(this, 0) }
      listener.onConnected()
    }

    override fun onServiceDisconnected(name: ComponentName?) {
      if (connection === this) listener.onBrokerDied()
    }

    override fun onBindingDied(name: ComponentName?) {
      if (connection === this) listener.onBrokerDied()
    }

    override fun onNullBinding(name: ComponentName?) {
      if (connection === this) listener.onError(0)
    }

    override fun binderDied() {
      main.post { if (connection === this) listener.onBrokerDied() }
    }
  }

  private inner class ClientBinder : Binder() {
    init { attachInterface(null, TakuSurfaceBrokerWire.CLIENT_DESCRIPTOR) }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
      if (code == INTERFACE_TRANSACTION) return super.onTransact(code, data, reply, flags)
      data.enforceInterface(TakuSurfaceBrokerWire.CLIENT_DESCRIPTOR)
      when (code) {
        TakuSurfaceBrokerWire.ON_SURFACE -> {
          val id = data.readLong()
          val pkg = if (data.readInt() != 0) SurfaceControlViewHost.SurfacePackage.CREATOR.createFromParcel(data) else null
          val suspended = pkg == null && data.dataAvail() >= 4 && data.readInt() == 1
          main.post {
            if (client !== this) { pkg?.release(); return@post }
            if (suspended) { listener.onSuspended(id); return@post }
            if (pkg == null) listener.onError(TakuSurfaceBrokerWire.ERR_SURFACE_CREATE_FAILED) else listener.onSurface(id, pkg)
          }
        }
        TakuSurfaceBrokerWire.ON_ERROR -> {
          val code2 = data.readInt()
          main.post { if (client === this) listener.onError(code2) }
        }
        TakuSurfaceBrokerWire.ON_IME_REQUEST -> {
          val show = data.readInt() != 0
          // Appended second int (clientPayloads in surface-broker.contract.json); absent from an older provider.
          val embeddedFocused = data.dataAvail() >= 4 && data.readInt() != 0
          main.post { if (client === this) listener.onImeRequest(show, embeddedFocused) }
        }
        else -> return super.onTransact(code, data, reply, flags)
      }
      return true
    }
  }

  private companion object { const val TAG = "TakuMinusOne" }
}
