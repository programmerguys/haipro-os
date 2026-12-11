package org.agentos.agent.bridge.livehosts.lock

import android.content.Context
import expo.modules.kotlin.exception.Exceptions
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import org.agentos.agent.bridge.livehosts.LiveSurfaceGate
import org.agentos.agent.bridge.livehosts.LiveSurfaces
import org.json.JSONArray
import org.json.JSONObject

/**
 * `TakuLockCanvas` (src/liveapps/LockCanvasBridge.ts `LockCanvasNative`): theme, a pre-redacted status summary,
 * and the three lifecycle calls. JSON strings in and out, as the contract parses them.
 *
 * There is deliberately nothing here that unlocks, dismisses or bypasses the keyguard, reads a credential, answers a
 * call or dials: `handBackToUnlock` only asks the system for its own bouncer (LiveLockCanvasActivity), and the
 * function list is pinned by LockCanvasSafetyTest against [LockCanvasSafety.JS_FUNCTIONS].
 */
class LockCanvasBridgeModule : Module() {
  private val main = android.os.Handler(android.os.Looper.getMainLooper())
  private var themeOff: (() -> Unit)? = null
  private var statusOff: (() -> Unit)? = null

  private val context: Context
    get() = appContext.reactContext?.applicationContext ?: throw Exceptions.ReactContextLost()

  override fun definition() = ModuleDefinition {
    Name("TakuLockCanvas")
    Events(EVENT_THEME, EVENT_STATUS)

    AsyncFunction("getTheme") { JSONObject().put("theme", LiveLockCanvas.store(context).theme()).toString() }
    AsyncFunction("setTheme") { theme: String? -> LiveLockCanvas.store(context).setTheme(theme).toString() }
    AsyncFunction("getStatus") { LiveLockCanvas.store(context).status().toString() }

    /** The only way out: the system's own bouncer. Never unlocks anything itself. */
    Function("handBackToUnlock") { reason: String? ->
      val why = reason.orEmpty().take(64).ifEmpty { "unspecified" }
      main.post { (LiveSurfaces.current(LiveSurfaceGate.LOCK_CANVAS) as? LiveLockCanvasActivity)?.handBackToUnlock(why) }
      Unit
    }
    Function("requestNativeFallback") { reason: String? ->
      LiveSurfaces.fallback(LiveSurfaceGate.LOCK_CANVAS, reason.orEmpty().take(64).ifEmpty { "unspecified" })
    }
    Function("reportReady") { LiveSurfaces.ready(LiveSurfaceGate.LOCK_CANVAS) }

    OnStartObserving(EVENT_THEME) {
      if (themeOff == null) themeOff = LiveLockCanvas.store(context).onTheme { sendEvent(EVENT_THEME, mapOf("theme" to it)) }
    }
    OnStopObserving(EVENT_THEME) { themeOff?.invoke(); themeOff = null }
    OnStartObserving(EVENT_STATUS) {
      if (statusOff == null) statusOff = LiveLockCanvas.store(context).onStatus { sendEvent(EVENT_STATUS, toMap(it)) }
    }
    OnStopObserving(EVENT_STATUS) { statusOff?.invoke(); statusOff = null }
    OnDestroy {
      themeOff?.invoke(); themeOff = null
      statusOff?.invoke(); statusOff = null
    }
  }

  companion object {
    const val EVENT_THEME = "onThemeChanged"
    const val EVENT_STATUS = "onStatusChanged"

    /** An event payload Expo can carry (maps, lists, strings, null). */
    fun toMap(status: JSONObject): Map<String, Any?> {
      val todos = status.optJSONArray("todos") ?: JSONArray()
      return mapOf(
        "agent" to status.optString("agent"),
        "headline" to status.optString("headline"),
        "todos" to (0 until todos.length()).mapNotNull { i ->
          todos.optJSONObject(i)?.let { mapOf("title" to it.optString("title"), "due" to (if (it.isNull("due")) null else it.optString("due"))) }
        },
      )
    }
  }
}
