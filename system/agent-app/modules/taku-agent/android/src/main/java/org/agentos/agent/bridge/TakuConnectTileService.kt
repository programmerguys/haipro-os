package org.agentos.agent.bridge

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The "HaiPro Connect" Quick Settings tile in the top-right Control Center.
 * It shows how many connected devices are online (or configured) and opens the Connect orbit
 * (`taku-agent://connect`), collapsing the shade.
 *
 * The gateway read happens off the main thread; until it answers the tile shows the last known
 * count, and a failed read falls back to the plain title rather than a stale or invented number.
 */
class TakuConnectTileService : TileService() {
  private val main = Handler(Looper.getMainLooper())
  private val worker: ExecutorService = Executors.newSingleThreadExecutor()
  @Volatile private var listening = false

  override fun onStartListening() {
    super.onStartListening()
    listening = true
    render(cachedDisplay())
    worker.execute {
      val display = TakuConnectTile.display(readNodes())
      main.post {
        if (!listening) return@post
        storeDisplay(display)
        render(display)
      }
    }
  }

  override fun onStopListening() {
    listening = false
    super.onStopListening()
  }

  override fun onDestroy() {
    worker.shutdownNow()
    super.onDestroy()
  }

  override fun onClick() {
    super.onClick()
    if (isLocked) unlockAndRun { openConnect() } else openConnect()
  }

  private fun openConnect() {
    val spec = TakuConnectTile.launch(packageName)
    val intent = Intent(spec.action, Uri.parse(spec.uri)).setPackage(spec.packageName).addFlags(spec.flags)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      val pending = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
      startActivityAndCollapse(pending)
    } else {
      @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
      startActivityAndCollapse(intent)
    }
  }

  private fun render(display: TakuConnectTile.Display) {
    val tile = qsTile ?: return
    tile.label = getString(R.string.taku_connect_title)
    tile.state = if (display.active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      val online = display.onlineDevices
      val ready = display.readyDevices
      tile.subtitle = when {
        online != null && online > 0 -> resources.getQuantityString(R.plurals.taku_connect_online, online, online)
        ready != null -> resources.getQuantityString(R.plurals.taku_connect_devices, ready, ready)
        else -> null
      }
    }
    tile.updateTile()
  }

  private fun readNodes(): String? = try {
    val response = GatewayTransport.call(contentResolver, Uri.parse("content://$AUTHORITY"), "remote/nodes", "{}", null)
    response?.getString("result")
  } catch (_: Exception) {
    null
  }

  private fun prefs() = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
  private fun cachedDisplay(): TakuConnectTile.Display {
    val p = prefs()
    val ready = p.getInt(KEY_READY, -1).takeIf { it >= 0 }
    val online = p.getInt(KEY_ONLINE, -1).takeIf { it >= 0 }
    return TakuConnectTile.Display(ready, online)
  }

  private fun storeDisplay(display: TakuConnectTile.Display) {
    prefs().edit().apply {
      if (display.readyDevices == null) remove(KEY_READY) else putInt(KEY_READY, display.readyDevices)
      if (display.onlineDevices == null) remove(KEY_ONLINE) else putInt(KEY_ONLINE, display.onlineDevices)
    }.apply()
  }

  private companion object {
    const val AUTHORITY = "org.agentos.assistant.agent-gateway"
    const val PREFS = "taku_connect_tile"
    const val KEY_READY = "ready_devices"
    const val KEY_ONLINE = "online_devices"
  }
}
