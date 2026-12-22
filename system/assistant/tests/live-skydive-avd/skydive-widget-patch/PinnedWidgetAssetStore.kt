package org.agentos.agent.home.panels

import android.content.Context
import android.system.Os
import android.util.AtomicFile
import android.util.Log
import org.agentos.agent.live.skydive.OnDeviceWidgetProtocol
import org.agentos.agent.live.skydive.PinnedWidgetAsset
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets

/**
 * Durable private sidecar store for pinned HTML5 widget offline assets
 * (`html`, `iconMatrix`, and lightweight `slotImages` <= 160KB).
 * Keeping large payloads out of `pinned_widgets.json` keeps the Panels launcher UI
 * and ContentProvider IPC fast while ensuring 100% offline reopen with zero Mac mini.
 */
class PinnedWidgetAssetStore private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val dir = File(appContext.filesDir, DIR_NAME)
    private val lock = Any()

    private fun assetFile(id: String): File {
        val digest = OnDeviceWidgetProtocol.hex(
            OnDeviceWidgetProtocol.sha256(id.toByteArray(StandardCharsets.UTF_8)),
        ).take(24)
        return File(dir, "pin_$digest.json")
    }

    fun save(asset: PinnedWidgetAsset): Boolean {
        val id = asset.id.trim()
        if (id.isEmpty() || asset.html.isBlank()) return false
        val encoded = OnDeviceWidgetProtocol.buildPinAssetJson(asset.copy(id = id)).toString()
        val bytes = encoded.toByteArray(StandardCharsets.UTF_8)
        synchronized(lock) {
            dir.mkdirs()
            val target = assetFile(id)
            val af = AtomicFile(target)
            var out: FileOutputStream? = null
            return try {
                out = af.startWrite()
                out.write(bytes)
                af.finishWrite(out)
                runCatching { Os.chmod(target.absolutePath, 0b110_000_000) } // 0600
                pruneLocked()
                true
            } catch (e: Exception) {
                if (out != null) af.failWrite(out)
                Log.w(TAG, "Failed to save asset for $id: ${e.javaClass.simpleName}")
                false
            }
        }
    }

    fun load(id: String): PinnedWidgetAsset? {
        val key = id.trim()
        if (key.isEmpty()) return null
        synchronized(lock) {
            val target = assetFile(key)
            if (!target.isFile) return null
            return runCatching {
                val raw = AtomicFile(target).readFully().toString(StandardCharsets.UTF_8)
                OnDeviceWidgetProtocol.parsePinAssetJson(raw)
            }.getOrNull()
        }
    }

    fun delete(id: String): Boolean {
        val key = id.trim()
        if (key.isEmpty()) return false
        synchronized(lock) {
            val target = assetFile(key)
            return if (target.exists()) target.delete() else false
        }
    }

    fun count(): Int = synchronized(lock) {
        dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.size ?: 0
    }

    fun clear() {
        synchronized(lock) {
            dir.listFiles()?.forEach { runCatching { it.delete() } }
        }
    }

    private fun pruneLocked() {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return
        if (files.size <= MAX_ASSETS) return
        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_ASSETS)
            .forEach { runCatching { it.delete() } }
    }

    companion object {
        private const val TAG = "PinnedWidgetAssetStore"
        private const val DIR_NAME = "pinned_widget_assets"
        private const val MAX_ASSETS = 64

        @Volatile private var instance: PinnedWidgetAssetStore? = null

        fun get(context: Context): PinnedWidgetAssetStore =
            instance ?: synchronized(this) {
                instance ?: PinnedWidgetAssetStore(context).also { instance = it }
            }
    }
}
