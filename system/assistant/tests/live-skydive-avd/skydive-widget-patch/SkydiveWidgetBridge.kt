package org.agentos.agent.live.skydive

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.agentos.agent.home.panels.PinnedWidget
import org.agentos.agent.live.auth.str
import org.agentos.agent.live.local.LanPermission
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Dispatches Skydive `@taku widget` placements, clears, and pinned-panel reopens.
 * Defaults to the 100% on-device Kotlin engine ([OnDeviceWidgetEngine]) directly calling
 * DeepSeek API and local `org.haipro.liveos.floatqa` (zero Mac mini, zero ADB, zero VPS).
 * Retains legacy Mac mini HTTP bridge fallback only when `on_device` is explicitly set to false.
 */
internal object SkydiveWidgetBridge {
    private const val TAG = "SkydiveWidgetBridge"
    private const val PREFS = "skydive-widget-bridge"
    private const val KEY_URL = "url"
    const val DEFAULT_URL = "http://192.168.1.4:18095"

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun endpoint(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_URL, null)?.trim()?.trimEnd('/')
        return if (!raw.isNullOrEmpty() && (raw.startsWith("http://") || raw.startsWith("https://"))) {
            raw
        } else {
            DEFAULT_URL
        }
    }

    suspend fun place(
        context: Context,
        spec: SkydiveWidgetSpec,
        screenCapture: (suspend () -> Bitmap?)? = null,
    ): String {
        if (OnDeviceWidgetConfig.isOnDeviceEnabled(context)) {
            return OnDeviceWidgetEngine.place(context, spec, screenCapture)
        }
        return withContext(Dispatchers.IO) {
            if (!LanPermission.granted(context)) {
                throw SkydiveRejected("local network permission is not granted for Taku Agent")
            }
            val baseUrl = endpoint(context)
            val payload =
                buildJsonObject {
                    put("label", spec.label)
                    put("x", spec.x)
                    put("y", spec.y)
                    put("request", spec.request)
                    put("actionViews", spec.actionViews)
                    put("bg", spec.bg)
                    put("fg", spec.fg)
                    put("shape", spec.shape)
                    put("screenWidth", spec.screenWidth)
                    put("screenHeight", spec.screenHeight)
                    put("source", "skydive")
                    spec.start?.let { put("start", it) }
                }.toString()
            val req =
                Request.Builder()
                    .url("$baseUrl/widget")
                    .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            try {
                client.newCall(req).execute().use { res ->
                    val text = res.body?.string().orEmpty()
                    if (!res.isSuccessful) {
                        val err = runCatching { Json.parseToJsonElement(text).jsonObject.str("error") }.getOrNull()
                        throw SkydiveRejected(err ?: "widget bridge HTTP ${res.code}")
                    }
                    Log.i(TAG, "widget placed via legacy bridge label=${spec.label} http=${res.code}")
                    "Floating widget pill \"${spec.label}\" is ready on screen. Tell the user briefly to tap it."
                }
            } catch (rejected: SkydiveRejected) {
                throw rejected
            } catch (error: Exception) {
                Log.w(TAG, "widget bridge failed: ${error.javaClass.simpleName}: ${error.message}")
                throw SkydiveRejected("widget bridge unreachable at $baseUrl (${error.javaClass.simpleName})")
            }
        }
    }

    suspend fun reopenPinned(
        context: Context,
        widget: PinnedWidget,
    ): String {
        if (OnDeviceWidgetConfig.isOnDeviceEnabled(context)) {
            return OnDeviceWidgetEngine.reopenPinned(context, widget)
        }
        return withContext(Dispatchers.IO) {
            if (!LanPermission.granted(context)) {
                throw SkydiveRejected("local network permission is not granted")
            }
            val baseUrl = endpoint(context)
            val body = JSONObject().apply {
                put("id", widget.id)
                put("label", widget.title.take(10))
                put("request", widget.request.ifBlank { "重新打开工具卡：${widget.title}" })
                put("actionViews", widget.actionViews)
                put("x", 0.5)
                put("y", 0.22)
                put("autoOpen", true)
                put("source", "panel-pin")
                if (widget.p != null && widget.p.isFinite()) put("start", widget.p)
                if (!widget.iconMatrix.isNullOrBlank()) put("iconMatrix", widget.iconMatrix)
                if (widget.regionsJson.isNotBlank()) {
                    runCatching { JSONObject(widget.regionsJson) }.getOrNull()?.let {
                        put("initialRegions", it)
                    }
                }
            }.toString()
            val req =
                Request.Builder()
                    .url("$baseUrl/widget")
                    .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            try {
                client.newCall(req).execute().use { res ->
                    val text = res.body?.string().orEmpty()
                    if (!res.isSuccessful) {
                        val err = runCatching { JSONObject(text).optString("error").takeIf { it.isNotBlank() } }.getOrNull()
                        throw SkydiveRejected(err ?: "HTTP ${res.code}")
                    }
                    "已打开工具卡：${widget.title}"
                }
            } catch (rejected: SkydiveRejected) {
                throw rejected
            } catch (error: Exception) {
                Log.w(TAG, "reopen pinned failed: ${error.javaClass.simpleName}: ${error.message}")
                throw SkydiveRejected("桥接不可达 (${error.javaClass.simpleName})")
            }
        }
    }

    suspend fun updateWidget(
        context: Context,
        spec: SkydiveWidgetUpdateSpec,
        screenCapture: (suspend () -> Bitmap?)? = null,
    ): String {
        if (OnDeviceWidgetConfig.isOnDeviceEnabled(context)) {
            return OnDeviceWidgetEngine.update(context, spec.target, spec.request, screenCapture)
        }
        throw SkydiveRejected("原地热更新仅支持端侧引擎")
    }

    suspend fun clear(context: Context): String {
        if (OnDeviceWidgetConfig.isOnDeviceEnabled(context)) {
            return OnDeviceWidgetEngine.clear(context)
        }
        return withContext(Dispatchers.IO) {
            val baseUrl = endpoint(context)
            val req =
                Request.Builder()
                    .url("$baseUrl/session/stop")
                    .post("{}".toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            try {
                client.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) throw SkydiveRejected("widget clear HTTP ${res.code}")
                    Log.i(TAG, "widget cleared http=${res.code}")
                    "Floating widget card and pill cleared completely."
                }
            } catch (rejected: SkydiveRejected) {
                throw rejected
            } catch (error: Exception) {
                Log.w(TAG, "widget clear failed: ${error.javaClass.simpleName}: ${error.message}")
                throw SkydiveRejected("widget bridge unreachable at $baseUrl (${error.javaClass.simpleName})")
            }
        }
    }
}
