// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.fleet

import android.appwidget.AppWidgetManager
import android.content.ComponentCallbacks
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.agentos.agent.home.fusion.core.FusionFeedReader
import org.agentos.agent.home.fusion.core.FusionHost
import org.agentos.agent.home.fusion.core.FusionSeams
import org.agentos.agent.home.fusion.core.FusionSnapshot
import org.json.JSONArray
import org.json.JSONObject

/**
 * Fusion FM-6B's Home part (loaded by name by [FusionHost]): the Mac Agent fleet widget.
 *
 * - Follows [FusionHost.feed] and redraws every placed widget when the fleet section or the header's waiting count
 *   changes — never on a timer, except to move "2 分钟前" on when that text would change ([FleetTime.nextChange]).
 * - Enables the widget component once a Mac is configured (a phone without one never sees it in the picker) and
 *   puts it back to the manifest's disabled state when none is left and no widget is placed.
 * - Takes the widget's tap through [FusionSeams.homeIntent] ([FleetIntents]), chained after any part that set it first.
 * - Agent parity (`fusion/state` / `fusion/act` with `part: "fleet"`): what the widget shows and how many are placed;
 *   `{"op": "refresh"}` redraws now.
 *
 * Drawing runs on one worker thread ([FleetWidgets.worker]); install itself only sets seams and posts the start.
 */
object FleetPart : FusionHost.Part {
  override fun install(context: Context) {
    val app = context.applicationContext
    FusionSeams.installAgent(FleetWidgets.PART, FleetWidgets.Port(app))
    val earlier = FusionSeams.homeIntent
    FusionSeams.homeIntent = { intent -> FleetIntents.request(intent) ?: earlier?.invoke(intent) }
    // FusionHost starts its feed reader right after the parts are in: follow it once install has returned.
    Handler(Looper.getMainLooper()).post { FleetWidgets.follow(app) }
    app.registerComponentCallbacks(object : ComponentCallbacks {
      // Language, dark mode before Android 12, density: the strings and the bitmaps are drawn again.
      override fun onConfigurationChanged(newConfig: Configuration) = FleetWidgets.redraw(app)
      @Deprecated("Deprecated in Java") override fun onLowMemory() {}
    })
  }
}

/** The widget's drawing, component state and Agent port; one worker thread does every draw. */
internal object FleetWidgets {
  const val PART = "fleet"
  private const val TAG = "FusionFleet"

  val worker: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "fusion-fleet-widget").apply { isDaemon = true } }
  private val scope = CoroutineScope(SupervisorJob() + worker.asCoroutineDispatcher())
  @Volatile private var model: FleetModel? = null
  @Volatile private var following = false
  @Volatile private var drawnAt = 0L
  @Volatile private var drawn = 0
  @Volatile private var lastError: String? = null

  /** Starts following the feed (idempotent). */
  fun follow(app: Context) {
    if (following) return
    following = true
    scope.launch {
      FusionHost.feed.map { FleetModel.from(it) }.distinctUntilChanged().collectLatest { next ->
        if (next == null) return@collectLatest  // No fleet section yet (an older broker): leave the widget as it is.
        model = next
        components(app, next)
        while (true) {
          draw(app, null)
          val latest = next.latest ?: break
          val wait = FleetTime.nextChange(System.currentTimeMillis(), latest.endedAt) ?: break
          delay(wait + 250)
        }
      }
    }
  }

  fun redraw(app: Context) = worker.execute { draw(app, null) }

  /**
   * Draws [ids] (null: every placed widget). Worker thread only. Before the first snapshot of this process (the
   * system woke it for the widget) the feed file is read once here, off the main thread.
   */
  fun draw(app: Context, ids: IntArray?) {
    try {
      val manager = AppWidgetManager.getInstance(app)
      val all = ids ?: manager.getAppWidgetIds(ComponentName(app, FleetWidgetProvider::class.java))
      if (all.isEmpty()) return
      val current = model ?: FleetModel.from(FusionHost.feed.value) ?: fromFile(app) ?: PHONE_ONLY
      val landscape = app.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
      val now = System.currentTimeMillis()
      for (id in all) {
        val options = manager.getAppWidgetOptions(id)
        // A launcher reports min/max sizes; in portrait the cell is min wide and max tall, in landscape the other way.
        val width = options.getInt(if (landscape) AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH else AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH)
        val height = options.getInt(if (landscape) AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT else AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT)
        manager.updateAppWidget(id, FleetRemoteViews.render(app, current, width, height, now))
      }
      drawnAt = now
      drawn = all.size
      lastError = null
    } catch (error: Exception) {
      lastError = error.javaClass.simpleName + ": " + error.message
      Log.w(TAG, "fleet widget draw failed", error)
    }
  }

  private fun fromFile(app: Context): FleetModel? {
    val file = File(File(app.filesDir, FusionFeedReader.DIRECTORY), FusionFeedReader.FILE)
    val text = try { if (file.isFile && file.length() <= FusionSnapshot.MAX_CHARS) file.readText() else null } catch (_: Exception) { null }
    return FusionSnapshot.parse(text)?.let { FleetModel.from(it) }
  }

  /** What an untouched widget shows before the broker has a fleet section: this phone's row, nothing invented. */
  private val PHONE_ONLY = FleetModel(false, listOf(FleetRow(FleetModel.PHONE_ID, "", listOf("Taku"), true, 0, 0)), null, 0)

  /** Enabled while a Mac is configured; back to the manifest's disabled only when none is left and none is placed. */
  private fun components(app: Context, next: FleetModel) {
    val pm = app.packageManager
    val component = ComponentName(app, FleetWidgetProvider::class.java)
    val state = pm.getComponentEnabledSetting(component)
    if (next.remotes > 0 && state != PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
      pm.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
    } else if (next.remotes == 0 && state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
      && AppWidgetManager.getInstance(app).getAppWidgetIds(component).isEmpty()) {
      pm.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL_APP)
    }
  }

  /** `fusion/state` → `fleet`, `fusion/act` with `part: "fleet"`. */
  class Port(private val app: Context) : FusionSeams.AgentPort {
    override fun state(): JSONObject {
      val component = ComponentName(app, FleetWidgetProvider::class.java)
      val current = model
      return JSONObject()
        .put("enabled", app.packageManager.getComponentEnabledSetting(component) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED)
        .put("placed", AppWidgetManager.getInstance(app).getAppWidgetIds(component).size)
        .put("drawnAt", drawnAt).put("drawn", drawn).put("error", lastError ?: JSONObject.NULL)
        .put("model", current?.let { toJson(it) } ?: JSONObject.NULL)
        .put("open", JSONObject().put("action", FleetIntents.ACTION).put("extra", FleetIntents.EXTRA_OPEN_STRIP))
    }

    override fun act(args: JSONObject): JSONObject = when (args.optString("op")) {
      "refresh" -> { redraw(app); JSONObject().put("ok", true).put("queued", "refresh") }
      else -> throw org.agentos.agent.home.assistant.AssistantException("INVALID_ARGUMENT", "fleet op must be refresh")
    }
  }

  fun toJson(model: FleetModel): JSONObject = JSONObject().put("ready", model.ready).put("needs", model.needs)
    .put("rows", JSONArray(model.rows.map { row ->
      JSONObject().put("id", row.id).put("label", row.label).put("online", row.online).put("agents", JSONArray(row.agents))
        .put("running", row.running).put("needs", row.needs)
    }))
    .put("latest", model.latest?.let { JSONObject().put("title", it.title).put("endedAt", it.endedAt) } ?: JSONObject.NULL)
}
