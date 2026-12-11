package org.agentos.agent.bridge.livehosts.sysapps

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.AlarmClock
import android.provider.Settings
import android.util.Log
import org.agentos.agent.bridge.livehosts.LiveSurfaceActivity
import org.agentos.agent.bridge.livehosts.LiveSurfaceGate

/**
 * Taku's own system tools as one live React surface (`LiveSysAppsRoot`): Clock, Calculator, read-only Files and Live
 * settings. Opened by tool:
 *
 * - `liveapp://clock` | `liveapp://calc` | `liveapp://files` | `liveapp://settings` (VIEW), or
 * - an explicit Intent with the [EXTRA_TOOL] extra, or [LiveSysApps.open] (Home's `TakuHomeBridge.openLiveApp`).
 *
 * With `files/live_home_surface` absent (or `files/live_sys_apps_off`, or a tripped breaker) it never shows React:
 * it forwards to the stock tool for the same job ([SysAppRoute.stockIntent]) and finishes, so an image that never
 * opted in sees exactly the apps it saw before. The same happens on a JS error, a missed 1.5 s first frame, or a
 * golden fallback asked for `sys-apps`.
 */
class LiveSysAppActivity : LiveSurfaceActivity() {
  override val component = COMPONENT
  override val surfaceName = LiveSurfaceGate.SYS_APPS
  private var tool = SysAppRoute.DEFAULT

  override fun onCreate(savedInstanceState: Bundle?) {
    tool = SysAppRoute.fromIntent(intent)
    super.onCreate(savedInstanceState)
  }

  /** A different tool while open: start over with its route (the running root only takes an initial one). */
  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    val next = SysAppRoute.fromIntent(intent)
    setIntent(intent)
    if (next != tool) recreate()
  }

  override fun initialProps(): Bundle {
    val (top, bottom) = barInsetsDp()
    return Bundle().apply {
      putString("route", tool)
      putDouble("topInset", top + 16.0)
      putDouble("bottomInset", bottom + 8.0)
    }
  }

  override fun onNative(reason: String) {
    Log.i(TAG, "$tool → stock tool ($reason)")
    LiveSysApps.openStock(this, tool)
    finish()
  }

  companion object {
    const val COMPONENT = "LiveSysAppsRoot"
    const val EXTRA_TOOL = "org.agentos.agent.extra.LIVE_TOOL"
    const val SCHEME = "liveapp"
    private const val TAG = "TakuLiveSysApps"
  }
}

/** Routing for the system tools: parseRoute in src/liveapps/sysAppsRoute.ts and the stock equivalents. */
object SysAppRoute {
  /** SYS_APPS in sysAppsRoute.ts. */
  val TOOLS = listOf("clock", "calc", "files", "settings")
  const val DEFAULT = "clock"

  private val ALIASES = mapOf(
    "clock" to "clock", "timer" to "clock", "stopwatch" to "clock", "alarm" to "clock", "worldclock" to "clock",
    "calc" to "calc", "calculator" to "calc", "convert" to "calc",
    "files" to "files", "file" to "files", "documents" to "files",
    "settings" to "settings", "prefs" to "settings", "preferences" to "settings",
  )

  /** A tool id or alias; anything else opens the clock (as the JS router does). */
  fun parse(raw: String?): String = ALIASES[raw?.trim()?.lowercase()] ?: DEFAULT

  /** True for a recognised tool or alias (Home's bridge refuses anything else instead of opening the clock). */
  fun known(raw: String?): Boolean = raw?.trim()?.lowercase() in ALIASES

  /** `liveapp://<tool>` (host, or the first path segment of `liveapp:<tool>`) wins over [LiveSysAppActivity.EXTRA_TOOL]. */
  fun fromUri(uri: Uri?): String? {
    if (uri == null || uri.scheme?.lowercase() != LiveSysAppActivity.SCHEME) return null
    return uri.host?.takeIf { it.isNotEmpty() } ?: uri.schemeSpecificPart?.trimStart('/')?.substringBefore('/')?.takeIf { it.isNotEmpty() }
  }

  fun fromIntent(intent: Intent?): String = parse(fromUri(intent?.data) ?: intent?.getStringExtra(LiveSysAppActivity.EXTRA_TOOL))

  /** The stock app for the same job (may resolve to nothing on a stripped image: the caller handles that). */
  fun stockIntent(tool: String): Intent = when (parse(tool)) {
    "calc" -> Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_CALCULATOR)
    "files" -> Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_FILES)
    "settings" -> Intent(Settings.ACTION_SETTINGS)
    else -> Intent(AlarmClock.ACTION_SHOW_ALARMS)
  }
}

/** In-process entries to the live system tools. */
object LiveSysApps {
  fun intent(context: Context, tool: String): Intent = Intent(context, LiveSysAppActivity::class.java)
    .setAction(Intent.ACTION_VIEW)
    .setData(Uri.parse("${LiveSysAppActivity.SCHEME}://${SysAppRoute.parse(tool)}"))
    .putExtra(LiveSysAppActivity.EXTRA_TOOL, SysAppRoute.parse(tool))

  fun open(context: Context, tool: String): Boolean = start(context, intent(context, tool))

  /** The stock tool; false when none is installed (the user simply stays where they were). */
  fun openStock(context: Context, tool: String): Boolean =
    start(context, SysAppRoute.stockIntent(tool).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

  private fun start(context: Context, intent: Intent): Boolean = try {
    if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
    true
  } catch (_: ActivityNotFoundException) {
    false
  } catch (e: RuntimeException) {
    Log.w("TakuLiveSysApps", "cannot open ${intent.component ?: intent.action}", e)
    false
  }
}
