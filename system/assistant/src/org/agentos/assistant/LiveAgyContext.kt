// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant

import android.content.Context
import android.content.SharedPreferences
import android.os.Binder
import android.os.Looper
import android.os.Process
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.json.JSONTokener

/** Optional, read-only per-turn decision. No draft, task or provider can supply extra model options. */
internal object LiveAgyContext {
    const val RECEIPT = "liveAgyContext"
    private const val STYLE = "responseStyle"
    private val revision = Regex("[0-9a-f]{64}")
    private fun style(value: Any?): String? = (value as? String)?.takeIf { it == "concise" || it == "detailed" }

    // A blocked Binder call must not queue future messages or starve directory reads.
    private val workers by lazy {
        ThreadPoolExecutor(0, 2, 15, TimeUnit.SECONDS, SynchronousQueue(),
            { task -> Thread(task, "AgyContext").apply { isDaemon = true } })
    }

    private fun allowed(prefs: SharedPreferences, thread: String): Boolean =
        prefs.getString(MainThread.KEY, null) == thread &&
            prefs.getString("modelConnectionMode", null) == "agy_acp" &&
            !prefs.contains(STYLE) && !prefs.contains(ComposerPreferences.key(thread, STYLE))

    private fun facts(input: JSONObject, prefs: SharedPreferences): JSONObject? {
        if (input.opt("action") != "sendMessage" || !AgentGatewayProtocol.isUuid(input.optString("requestId"))) return null
        val thread = input.optString("threadId")
        if (!AgentGatewayProtocol.isUuid(thread) || !allowed(prefs, thread)) return null
        val options = input.optJSONObject("options") ?: return null
        for (key in listOf("pollSendIntentId", "steerOf", "panelUpdate", "panelContext", "diningRideKey",
            "diningBookingKey", "background", "requireConfirmation")) {
            if (input.has(key) || options.has(key)) return null
        }
        val text = input.opt("text") as? String ?: return null
        if (text.length !in 1..4096 || text.isBlank() || '\u0000' in text ||
            !Charsets.UTF_8.newEncoder().canEncode(text) || text.toByteArray().size > 4096) return null
        return JSONObject().put("prompt", text).put("style", style(options.opt(STYLE)) ?: return null)
    }

    data class Decision(val revision: String, val baseStyle: String, val style: String) {
        /** Apply to the private publication copy only. Recheck owner preferences after the optional wait. */
        fun apply(prefs: SharedPreferences, thread: String, options: JSONObject) {
            if (!allowed(prefs, thread) || options.opt(STYLE) != baseStyle) return
            options.put(STYLE, style).put(RECEIPT, JSONObject().put("revision", revision)
                .put("baseStyle", baseStyle).put("style", style))
        }
    }

    /** Only expose a receipt which agrees with the style in the published request. */
    fun receipt(request: JSONObject): JSONObject? {
        val entry = request.optJSONObject(RECEIPT) ?: return null
        if (entry.length() != 3 || !AgentGatewayProtocol.isUuid(request.optString("composerRequestId")) ||
            !revision.matches(entry.opt("revision") as? String ?: return null) ||
            style(entry.opt("baseStyle")) == null || style(entry.opt("style")) == null ||
            entry.opt("style") != request.opt(STYLE)) return null
        return entry
    }

    fun prepare(context: Context, prefs: SharedPreferences, input: JSONObject): Decision? =
        decide(input, prefs) { payload ->
            if (Process.myUid() != Process.SYSTEM_UID || context.packageName != "org.agentos.assistant" ||
                Looper.myLooper() === Looper.getMainLooper()) null
            else call(context, payload)
        }

    internal fun decide(input: JSONObject, prefs: SharedPreferences, fetch: (String) -> String?): Decision? {
        try {
            val request = facts(input, prefs) ?: return null
            val raw = fetch(request.toString()) ?: return null
            if (raw.length !in 1..1024 || '\u0000' in raw) return null
            val parser = JSONTokener(raw)
            val body = parser.nextValue() as? JSONObject ?: return null
            if (parser.nextClean() != '\u0000' || body.length() != 2 || body.opt("ok") != true) return null
            val result = body.optJSONObject("result") ?: return null
            val id = result.opt("revision") as? String ?: return null
            if (result.length() != 2 || !revision.matches(id)) return null
            return Decision(id, request.getString("style"), style(result.opt("style")) ?: return null)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Exception) {
            // An unavailable policy never prevents the original request from reaching the broker.
        }
        return null
    }

    private fun call(context: Context, payload: String): String? {
        if (Thread.currentThread().isInterrupted) return null
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(750)
        val job = workers.submit<String?> {
            val token = Binder.clearCallingIdentity()
            try {
                if (!LiveProgramClient.trusted(context.packageManager) || System.nanoTime() >= end) return@submit null
                context.contentResolver.acquireUnstableContentProviderClient("org.agentos.agent.systemcode")?.use { provider ->
                    if (System.nanoTime() >= end) return@submit null
                    val bundle = provider.call("agyContext", payload, null) ?: return@submit null
                    if (bundle.size() == 1) bundle.getString("result") else null
                }
            } finally { Binder.restoreCallingIdentity(token) }
        }
        return try {
            job.get(end - System.nanoTime(), TimeUnit.NANOSECONDS)?.takeIf { System.nanoTime() < end }
        } finally { job.cancel(true) }
    }
}
