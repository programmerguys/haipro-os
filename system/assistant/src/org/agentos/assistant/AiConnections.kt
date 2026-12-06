package org.agentos.assistant

import android.content.Context
import java.io.IOException
import org.json.JSONObject

/**
 * Screen decisions ("Jev") for the Home card (gateway `readJev`, `decide`) and Agents (open access
 * `jev/status`, `jev/enable`). Decisions are answered by Gemini through the Broker's agy runtime; the
 * `jev` scene picks the Gemini model ("" follows the assistant's model). Call off the main thread.
 */
internal object AiConnections {
    private const val ENABLED = "jevEnabled"

    /** Jev is ready once it is switched on; its model is the `jev` scene's or the assistant's. */
    @JvmStatic
    fun jevStatus(context: Context): JSONObject {
        val prefs = context.getSharedPreferences("agent-settings", 0)
        val enabled = prefs.getBoolean(ENABLED, false)
        return JSONObject().put("enabled", enabled).put("configured", prefs.contains(ENABLED))
            .put("model", SceneRoutes.get(context, "jev")).put("ready", enabled)
    }

    /** The Gemini model Jev decisions use, or "" when Jev is off. */
    @JvmStatic
    fun jevModel(context: Context): String {
        if (!jevStatus(context).getBoolean("ready")) return ""
        val bound = SceneRoutes.get(context, "jev")
        if (bound.isNotEmpty()) return bound
        return NativeClient.exchange(JSONObject().put("op", "modelConnection").put("action", "settings")).optString("model")
    }

    /** Switches Jev on (Gemini needs no key of its own). */
    @JvmStatic
    @Synchronized
    fun enableJev(context: Context): JSONObject {
        if (!context.getSharedPreferences("agent-settings", 0).edit().putBoolean(ENABLED, true).commit())
            throw IOException("SETTINGS_WRITE_FAILED")
        return jevStatus(context)
    }
}
