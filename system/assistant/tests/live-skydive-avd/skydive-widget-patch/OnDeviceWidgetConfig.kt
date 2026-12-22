package org.agentos.agent.live.skydive

import android.content.Context
import android.system.Os
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets

/**
 * Private on-device config storage for direct DeepSeek V4.1 Flash calls.
 * Config lives exclusively at `filesDir/deepseek_widget_config.json` with mode `0600`.
 * Never logs or returns raw API keys.
 */
internal object OnDeviceWidgetConfig {
    const val FILE_NAME = "deepseek_widget_config.json"
    private const val PREFS = "skydive-widget-bridge"
    private const val KEY_ON_DEVICE = "on_device"

    fun file(context: Context): File = File(context.applicationContext.filesDir, FILE_NAME)

    fun isOnDeviceEnabled(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_ON_DEVICE, true)
    }

    fun setOnDeviceEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ON_DEVICE, enabled)
            .apply()
    }

    fun load(context: Context): DeepSeekWidgetConfig? {
        val target = file(context)
        if (!target.isFile) return null
        return runCatching {
            val raw = AtomicFile(target).readFully().toString(StandardCharsets.UTF_8)
            DeepSeekWidgetConfig.parse(raw)
        }.getOrNull()
    }

    fun save(context: Context, rawJson: String): DeepSeekWidgetConfig {
        val parsed = DeepSeekWidgetConfig.parse(rawJson)
        val canonical = JSONObject()
            .put("apiKey", parsed.apiKey)
            .put("baseUrl", parsed.baseUrl)
            .put("model", parsed.model)
            .put("enabled", parsed.enabled)
            .toString()
        val bytes = canonical.toByteArray(StandardCharsets.UTF_8)
        val target = file(context)
        target.parentFile?.mkdirs()
        val af = AtomicFile(target)
        var out: FileOutputStream? = null
        try {
            out = af.startWrite()
            out.write(bytes)
            af.finishWrite(out)
            runCatching { Os.chmod(target.absolutePath, 0b110_000_000) } // 0600
        } catch (e: Exception) {
            if (out != null) af.failWrite(out)
            throw e
        }
        return parsed
    }

    fun clear(context: Context): Boolean = file(context).delete()

    fun statusJson(context: Context): JSONObject {
        val config = load(context)
        val out = JSONObject()
            .put("onDeviceEnabled", isOnDeviceEnabled(context))
            .put("configFileExists", file(context).isFile)
        if (config != null) {
            out.put("configured", true)
                .put("baseUrl", config.baseUrl)
                .put("model", config.model)
                .put("enabled", config.enabled)
                .put("keyLength", config.apiKey.length)
        } else {
            out.put("configured", false)
                .put("baseUrl", OnDeviceWidgetProtocol.DEFAULT_BASE_URL)
                .put("model", OnDeviceWidgetProtocol.DEFAULT_MODEL)
                .put("enabled", false)
                .put("keyLength", 0)
        }
        return out
    }
}
