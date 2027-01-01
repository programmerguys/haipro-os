package org.agentos.agent.home.island

import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceControlViewHost
import org.agentos.island.IslandContentProtocol as Wire

/** Gives SystemUI the surface with a task's card ([TakuLiveTaskCardView]). Without it SystemUI shows its own template. */
class TakuLiveTaskCardService : Service() {
  private val main = Handler(Looper.getMainLooper())
  private var host: SurfaceControlViewHost? = null
  private var card: TakuLiveTaskCard? = null
  private var client: IBinder? = null
  private val death = IBinder.DeathRecipient { main.post(::release) }
  private var generation = 0

  private val messenger = Messenger(object : Handler(Looper.getMainLooper()) {
    override fun handleMessage(message: Message) {
      if (!systemUi(message.sendingUid)) return
      val from = message.replyTo ?: return
      when (message.what) {
        Wire.RELEASE -> if (message.arg1 == generation && from.binder == client) release()
        Wire.ATTACH -> {
          release()
          generation = message.arg1
          val request = Request(message.arg1, from, message.data)
          // The card grows for a fifth of a second and asks for a surface at every height. Only the last one will stay.
          if (request.height < (TakuLiveTaskPayload.HEIGHT_DP * resources.displayMetrics.density).toInt()) main.postDelayed(request, GROWING_MS) else request.run()
          waiting = request
        }
      }
    }
  })

  private var waiting: Request? = null

  private inner class Request(val number: Int, val from: Messenger, val data: Bundle) : Runnable {
    val width = data.getInt(Wire.WIDTH)
    val height = data.getInt(Wire.HEIGHT)

    override fun run() {
      if (number != generation) return
      try { attach(this) } catch (e: Exception) {
        // It may name no task: an earlier process posted it.
        Log.w(TAG, "No card: ${e.message}")
        release()
        runCatching { from.send(Message.obtain(null, Wire.FAILED).apply { arg1 = number }) }
      }
    }
  }

  private fun attach(request: Request) {
    val data = request.data
    val card = requireNotNull(TakuLiveTaskIsland.card(data.getString(Wire.TOKEN))) { "unknown task" }
    val token = requireNotNull(data.getBinder(Wire.HOST_TOKEN))
    require(data.getInt(Wire.VERSION_KEY) == Wire.VERSION && request.width in 1..Wire.MAX_DIMENSION && request.height in 1..Wire.MAX_DIMENSION)
    val display = requireNotNull(getSystemService(DisplayManager::class.java).getDisplay(data.getInt(Wire.DISPLAY)))
    val context = createDisplayContext(display)
    client = request.from.binder.also { it.linkToDeath(death, 0) }
    this.card = card
    val view = TakuLiveTaskCardView(context, display, card, { TakuLiveTaskIsland.open(this, card.id) }, { TakuLiveTaskIsland.close(card.id) })
    card.appeared(SystemClock.uptimeMillis())
    val host = SurfaceControlViewHost(context, display, token).also { this.host = it }
    host.setView(view, request.width, request.height)
    view.viewTreeObserver.registerFrameCommitCallback {
      main.post {
        if (this.host !== host) return@post
        val surface = host.surfacePackage ?: return@post
        try {
          request.from.send(Message.obtain(null, Wire.READY).apply { arg1 = request.number; this.data = Bundle().apply { putParcelable(Wire.SURFACE, surface) } })
        } catch (_: RemoteException) { release() } finally { surface.release() }
      }
    }
    view.invalidate()
  }

  private fun release() {
    waiting?.let(main::removeCallbacks)
    waiting = null
    client?.let { runCatching { it.unlinkToDeath(death, 0) } }
    client = null
    card?.disappeared(SystemClock.uptimeMillis())
    card = null
    host?.release()
    host = null
  }

  private fun systemUi(uid: Int) = runCatching {
    uid == packageManager.getApplicationInfo(SYSTEM_UI, 0).uid && packageManager.checkSignatures("android", SYSTEM_UI) == PackageManager.SIGNATURE_MATCH
  }.getOrDefault(false)

  override fun onBind(intent: Intent): IBinder = messenger.binder
  override fun onDestroy() { release(); super.onDestroy() }

  private companion object {
    const val TAG = "TakuLiveTaskCard"
    const val SYSTEM_UI = "com.android.systemui"
    const val GROWING_MS = 50L
  }
}
