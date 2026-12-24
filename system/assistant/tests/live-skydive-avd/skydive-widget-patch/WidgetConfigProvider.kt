package org.agentos.agent.live.skydive

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.runBlocking
import org.agentos.agent.home.TakuCallerAccess
import org.agentos.agent.home.assistant.HaiProScreenService
import org.agentos.agent.home.panels.PinnedWidgetAssetStore
import org.agentos.agent.home.panels.PinnedWidgetsStore
import org.agentos.agent.live.service.OptionBubbleOverlay
import org.agentos.agent.live.service.SessionNotice
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.nio.charset.StandardCharsets

/**
 * Trusted local provider for configuring and inspecting the on-device DeepSeek widget engine:
 *   - `content write --uri content://org.agentos.agent.widget-config/deepseek` (shell/root only, stdin pipe, never puts key in argv/stdout/logs)
 *   - `content call --uri content://org.agentos.agent.widget-config --method status` (trusted callers, never returns apiKey)
 *   - `content call --uri content://org.agentos.agent.widget-config --method place --arg '{...}'` (shell/root QA trigger)
 *   - `content call --uri content://org.agentos.agent.widget-config --method update --arg '{"target":"...","request":"..."}'` (shell/root QA in-place hot update)
 *   - `content call --uri content://org.agentos.agent.widget-config --method clear` (shell/root)
 *   - `content call --uri content://org.agentos.agent.widget-config --method reopen --arg '{"id":"..."}'` (shell/root)
 */
class WidgetConfigProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val callerUid = Binder.getCallingUid()
        if (!TakuCallerAccess.isShell(callerUid)) {
            throw SecurityException("Only root or ADB shell may write DeepSeek widget config")
        }
        val path = uri.path.orEmpty()
        if (path != "/deepseek" || !mode.contains("w")) {
            throw FileNotFoundException("Only write mode for /deepseek is supported")
        }
        val ctx = checkNotNull(context).applicationContext
        val pipe = ParcelFileDescriptor.createReliablePipe()
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        val identity = Binder.clearCallingIdentity()
        Thread({
            try {
                ParcelFileDescriptor.AutoCloseInputStream(readEnd).use { input ->
                    val buf = ByteArrayOutputStream()
                    val tmp = ByteArray(4096)
                    var total = 0
                    while (true) {
                        val n = input.read(tmp)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_CONFIG_BYTES) {
                            throw IllegalArgumentException("Config exceeds $MAX_CONFIG_BYTES bytes")
                        }
                        buf.write(tmp, 0, n)
                    }
                    val raw = buf.toString(StandardCharsets.UTF_8.name())
                    OnDeviceWidgetConfig.save(ctx, raw)
                }
            } catch (e: Exception) {
                runCatching { readEnd.closeWithError(e.message ?: e.javaClass.simpleName) }
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        }, "WidgetConfigWriter").start()
        return writeEnd
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val callerUid = Binder.getCallingUid()
        val ctx = context?.applicationContext ?: return reply(JSONObject().put("ok", false).put("error", "NO_CONTEXT"))
        if (!TakuCallerAccess.isTrusted(ctx, callerUid)) {
            return reply(JSONObject().put("ok", false).put("error", "PERMISSION_DENIED"))
        }
        val isShell = TakuCallerAccess.isShell(callerUid)
        val identity = Binder.clearCallingIdentity()
        return try {
            val result = when (method) {
                "status" -> {
                    val optionsSnapshot = runOnMain { OptionBubbleOverlay.statusJson() } ?: JSONObject().put("count", 0)
                    val out = OnDeviceWidgetConfig.statusJson(ctx)
                        .put("ok", true)
                        .put("hasAccessibilityService", HaiProScreenService.available())
                        .put("pinnedCount", PinnedWidgetsStore.get(ctx).widgets.value.size)
                        .put("pinnedAssetsCount", PinnedWidgetAssetStore.get(ctx).count())
                        .put("engine", OnDeviceWidgetEngine.statusJson())
                        .put("options", optionsSnapshot)
                        .put("proactivePulse", ProactiveScreenConfig.statusJson(ctx))
                    out
                }
                "options_status" -> {
                    val optionsSnapshot = runOnMain { OptionBubbleOverlay.statusJson() } ?: JSONObject().put("count", 0)
                    JSONObject().put("ok", true).put("options", optionsSnapshot)
                }
                "options_show" -> {
                    if (!isShell) return reply(JSONObject().put("ok", false).put("error", "SHELL_REQUIRED"))
                    val raw = arg.orEmpty().trim()
                    val display = SkydiveDisplay(1080, 2424, 1080, 2424)
                    val specs = SkydiveOptionParser.parse(raw, display)
                    val placed =
                        runOnMain {
                            OptionBubbleOverlay.show(ctx, specs) { click ->
                                SessionNotice.show(ctx, "已选择：${click.label}", SessionNotice.SHORT_MS)
                            }
                        } ?: 0
                    val optionsSnapshot = runOnMain { OptionBubbleOverlay.statusJson() } ?: JSONObject().put("count", 0)
                    JSONObject().put("ok", placed > 0).put("placed", placed).put("options", optionsSnapshot)
                }
                "options_clear" -> {
                    if (!isShell) return reply(JSONObject().put("ok", false).put("error", "SHELL_REQUIRED"))
                    val target = SkydiveOptionParser.parseClearTarget(arg.orEmpty())
                    val removed = runOnMain { OptionBubbleOverlay.clear(target) } ?: 0
                    val optionsSnapshot = runOnMain { OptionBubbleOverlay.statusJson() } ?: JSONObject().put("count", 0)
                    JSONObject().put("ok", true).put("removed", removed).put("options", optionsSnapshot)
                }
                "setProactive" -> {
                    if (!isShell) return reply(JSONObject().put("ok", false).put("error", "SHELL_REQUIRED"))
                    val obj = JSONObject(arg.orEmpty().ifBlank { "{}" })
                    ProactiveScreenConfig.save(
                        ctx,
                        enabled = if (obj.has("enabled")) obj.optBoolean("enabled") else null,
                        settleMs = if (obj.has("settleMs")) obj.optLong("settleMs") else null,
                        cooldownMs = if (obj.has("cooldownMs")) obj.optLong("cooldownMs") else null,
                    )
                    JSONObject().put("ok", true).put("proactivePulse", ProactiveScreenConfig.statusJson(ctx))
                }
                "setOnDevice" -> {
                    if (!isShell) return reply(JSONObject().put("ok", false).put("error", "SHELL_REQUIRED"))
                    val obj = JSONObject(arg.orEmpty().ifBlank { "{}" })
                    val enabled = obj.optBoolean("enabled", true)
                    OnDeviceWidgetConfig.setOnDeviceEnabled(ctx, enabled)
                    JSONObject().put("ok", true).put("onDeviceEnabled", enabled)
                }
                "clearConfig" -> {
                    if (!isShell) return reply(JSONObject().put("ok", false).put("error", "SHELL_REQUIRED"))
                    JSONObject().put("ok", true).put("deleted", OnDeviceWidgetConfig.clear(ctx))
                }
                "place" -> {
                    if (!isShell) return reply(JSONObject().put("ok", false).put("error", "SHELL_REQUIRED"))
                    val obj = JSONObject(arg.orEmpty().ifBlank { "{}" })
                    val w = obj.optInt("screenWidth", 1080).coerceAtLeast(1)
                    val h = obj.optInt("screenHeight", 2424).coerceAtLeast(1)
                    val display = SkydiveDisplay(w, h, w, h)
                    val spec = SkydiveWidgetParser.parse(obj.toString(), display)
                    val useScreen = obj.optBoolean("captureScreen", true)
                    val msg = runBlocking {
                        SkydiveWidgetBridge.place(ctx, spec) {
                            if (useScreen) HaiProScreenService.captureWidgetFrame() else null
                        }
                    }
                    JSONObject().put("ok", true).put("message", msg).put("engine", OnDeviceWidgetEngine.statusJson())
                }
                "update" -> {
                    if (!isShell) return reply(JSONObject().put("ok", false).put("error", "SHELL_REQUIRED"))
                    val rawArg = arg.orEmpty()
                    val spec = SkydiveWidgetUpdateParser.parse(rawArg)
                    val optJson = if (rawArg.trim().startsWith("{")) runCatching { JSONObject(rawArg) }.getOrNull() else null
                    val useScreen = optJson?.optBoolean("captureScreen", false) == true
                    val msg = runBlocking {
                        SkydiveWidgetBridge.updateWidget(ctx, spec) {
                            if (useScreen) HaiProScreenService.captureWidgetFrame() else null
                        }
                    }
                    JSONObject().put("ok", true).put("message", msg).put("engine", OnDeviceWidgetEngine.statusJson())
                }
                "reopen" -> {
                    if (!isShell) return reply(JSONObject().put("ok", false).put("error", "SHELL_REQUIRED"))
                    val id = JSONObject(arg.orEmpty().ifBlank { "{}" }).optString("id").trim()
                    val widget = PinnedWidgetsStore.get(ctx).widgets.value.firstOrNull { it.id == id }
                        ?: return reply(JSONObject().put("ok", false).put("error", "NOT_FOUND"))
                    val msg = runBlocking { SkydiveWidgetBridge.reopenPinned(ctx, widget) }
                    JSONObject().put("ok", true).put("message", msg).put("engine", OnDeviceWidgetEngine.statusJson())
                }
                "clear" -> {
                    if (!isShell) return reply(JSONObject().put("ok", false).put("error", "SHELL_REQUIRED"))
                    val msg = runBlocking { SkydiveWidgetBridge.clear(ctx) }
                    JSONObject().put("ok", true).put("message", msg)
                }
                else -> JSONObject().put("ok", false).put("error", "UNKNOWN_METHOD")
            }
            reply(result)
        } catch (e: Exception) {
            reply(JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName))
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun reply(json: JSONObject) = Bundle().apply { putString("result", json.toString()) }

    private fun <T> runOnMain(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val ref = AtomicReference<T>()
        val err = AtomicReference<Throwable>()
        val latch = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            try {
                ref.set(block())
            } catch (t: Throwable) {
                err.set(t)
            } finally {
                latch.countDown()
            }
        }
        latch.await(3, TimeUnit.SECONDS)
        err.get()?.let { throw RuntimeException(it) }
        return ref.get()
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? =
        throw UnsupportedOperationException("Use content call")
    override fun getType(uri: Uri) = "application/json"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("Use content write")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = throw UnsupportedOperationException("Use content write")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = throw UnsupportedOperationException("Use content call")

    companion object {
        private const val MAX_CONFIG_BYTES = 16 * 1024
    }
}
