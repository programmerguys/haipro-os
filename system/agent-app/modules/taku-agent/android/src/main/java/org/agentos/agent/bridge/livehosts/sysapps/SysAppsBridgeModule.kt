package org.agentos.agent.bridge.livehosts.sysapps

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import expo.modules.kotlin.exception.Exceptions
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import java.io.File
import org.agentos.agent.bridge.livehosts.LiveSlots
import org.agentos.agent.bridge.livehosts.LiveSurfaceGate
import org.agentos.agent.bridge.livehosts.LiveSurfaces
import org.json.JSONException
import org.json.JSONObject

/**
 * `TakuSysApps` (src/liveapps/SysAppsBridge.ts `SysAppsNative`): what the live system tools may ask the host. Read-only
 * by construction — there is no write, delete, move or open-by-path function. JSON strings in and out.
 *
 * - `listDir(root, path)`: [SysFilePolicy.list] over the root's directory ([rootDir]); refusals never touch the disk.
 * - `getSlots()` / `requestGoldenFallback(slot, reason)`: [LiveSlots].
 * - `getRates()`: `files/live_rates.json` when something saved fresher rates there, else null (the calculator's
 *   offline table).
 * - `getSystemInfo()`, `getNextAlarm()`, `openSettings(screen)`: read-only device facts, the next alarm the clock
 *   app set, and a jump to one of [SETTINGS_SCREENS] (never an arbitrary Intent).
 * - `reportReady()`: the first frame (LiveSysAppActivity's watchdog).
 */
class SysAppsBridgeModule : Module() {
  private val context: Context
    get() = appContext.reactContext?.applicationContext ?: throw Exceptions.ReactContextLost()

  override fun definition() = ModuleDefinition {
    Name("TakuSysApps")

    AsyncFunction("listDir") { root: String?, path: String? ->
      if (root !in SysFilePolicy.ROOTS) return@AsyncFunction JSONObject().put("ok", false).put("error", "ROOT_UNKNOWN").toString()
      SysFilePolicy.list(rootDir(context, root!!), path).toString()
    }
    AsyncFunction("getSlots") { LiveSlots.list(context.filesDir, activeBundle()).toString() }
    AsyncFunction("requestGoldenFallback") { slot: String?, reason: String? ->
      LiveSlots.goldenFallback(context.filesDir, slot, reason.orEmpty().ifEmpty { "unspecified" }).toString()
    }
    AsyncFunction("getRates") {
      val file = File(context.filesDir, RATES_FILE)
      try { if (file.isFile && file.length() < MAX_RATES_BYTES) JSONObject(file.readText()).toString() else null } catch (_: JSONException) { null }
    }
    AsyncFunction("getSystemInfo") { systemInfo(context).toString() }
    AsyncFunction("getNextAlarm") {
      val next = context.getSystemService(AlarmManager::class.java)?.nextAlarmClock
      JSONObject().put("at", next?.triggerTime ?: JSONObject.NULL).toString()
    }
    Function("openSettings") { screen: String? ->
      val action = SETTINGS_SCREENS[screen] ?: return@Function JSONObject().put("ok", false).put("error", "SCREEN_UNKNOWN").toString()
      val ok = runCatching { context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
      (if (ok) JSONObject().put("ok", true) else JSONObject().put("ok", false).put("error", "NO_ACTIVITY")).toString()
    }
    Function("reportReady") { LiveSurfaces.ready(LiveSurfaceGate.SYS_APPS) }
  }

  companion object {
    const val RATES_FILE = "live_rates.json"
    private const val MAX_RATES_BYTES = 64 * 1024

    /** The only Settings screens `openSettings` opens. */
    val SETTINGS_SCREENS = mapOf(
      "main" to Settings.ACTION_SETTINGS,
      "wifi" to Settings.ACTION_WIFI_SETTINGS,
      "bluetooth" to Settings.ACTION_BLUETOOTH_SETTINGS,
      "display" to Settings.ACTION_DISPLAY_SETTINGS,
      "sound" to Settings.ACTION_SOUND_SETTINGS,
      "battery" to Intent.ACTION_POWER_USAGE_SUMMARY,
      "apps" to Settings.ACTION_APPLICATION_SETTINGS,
      "storage" to Settings.ACTION_INTERNAL_STORAGE_SETTINGS,
      "date" to Settings.ACTION_DATE_SETTINGS,
      "notifications" to Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS,
      "about" to Settings.ACTION_DEVICE_INFO_SETTINGS,
    )

    /**
     * The directory behind each logical root: `workspace` is the app's own `files/workspace` sandbox; the others are
     * the shared Documents / Download / Pictures folders, which list only as far as the platform's storage access
     * allows (`NO_ACCESS` otherwise).
     */
    @Suppress("DEPRECATION")
    fun rootDir(context: Context, root: String): File? = when (root) {
      "workspace" -> File(context.filesDir, "workspace")
      "documents" -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
      "downloads" -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
      "pictures" -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
      else -> null
    }

    private fun activeBundle(): String? = try {
      val plan = JSONObject(org.agentos.agent.bridge.hotbundle.HotBundleRuntime.statusJson()).optJSONObject("plan")
      plan?.optString("buildId")?.takeIf { it.isNotEmpty() && it != "null" }?.take(8)
    } catch (_: Exception) { null }

    private fun systemInfo(context: Context): JSONObject {
      val battery = context.getSystemService(BatteryManager::class.java)
      val data = runCatching { StatFs(Environment.getDataDirectory().path) }.getOrNull()
      return JSONObject()
        .put("model", Build.MODEL).put("manufacturer", Build.MANUFACTURER)
        .put("android", Build.VERSION.RELEASE).put("sdk", Build.VERSION.SDK_INT)
        .put("battery", battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 } ?: JSONObject.NULL)
        .put("charging", battery?.isCharging ?: false)
        .put("storageFree", data?.availableBytes ?: JSONObject.NULL)
        .put("storageTotal", data?.totalBytes ?: JSONObject.NULL)
    }
  }
}
