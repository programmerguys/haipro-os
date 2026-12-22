package org.agentos.agent.live.skydive

import android.content.Context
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
import org.agentos.agent.live.auth.str
import org.agentos.agent.live.local.LanPermission
import java.util.concurrent.TimeUnit

/**
 * Dispatches Skydive `@taku widget` placements to the Mac mini DeepSeek+MDX bridge,
 * which compiles incremental MDX regions and arms the LiveFloat overlay pill on this device.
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
    ): String =
        withContext(Dispatchers.IO) {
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
                    Log.i(TAG, "widget placed label=${spec.label} x=${spec.x} y=${spec.y} http=${res.code}")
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
