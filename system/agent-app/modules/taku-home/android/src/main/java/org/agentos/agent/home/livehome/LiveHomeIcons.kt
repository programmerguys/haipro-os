package org.agentos.agent.home.livehome

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.compose.ui.graphics.asAndroidBitmap
import org.agentos.agent.home.apps.AppCatalog
import org.agentos.agent.home.apps.LaunchableApp
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * App icons for the live desktop as small PNG files (`files/live_home_icons/<package>@<activity>.png`),
 * drawn once by [AppCatalog.icon] (the same glyph / adaptive rules as the native desktop) and handed
 * to JavaScript as `file://` URIs. Pixels never cross the bridge. A package change drops that
 * package's files; the next listing redraws them. Call off the main thread.
 */
class LiveHomeIcons(private val context: Context, private val catalog: AppCatalog = AppCatalog.get(context)) {
  private val dir = File(context.filesDir, DIR)

  fun uri(app: LaunchableApp): String? {
    val file = File(dir, LiveHomeApps.iconFileName(app.key))
    if (file.isFile && file.length() > 0) return Uri.fromFile(file).toString()
    val image = catalog.icon(app.key, sizePx()) ?: return null
    return try {
      dir.mkdirs()
      val tmp = File(dir, file.name + ".tmp")
      FileOutputStream(tmp).use { image.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
      if (!tmp.renameTo(file)) { tmp.delete(); return null }
      Uri.fromFile(file).toString()
    } catch (e: IOException) {
      Log.w(TAG, "cannot cache icon for ${app.key}", e); null
    }
  }

  fun invalidate(packageName: String) {
    dir.listFiles()?.filter { LiveHomeApps.iconBelongsTo(it.name, packageName) }?.forEach { it.delete() }
  }

  /** 48 dp at the device density, capped: an icon tile, not a wallpaper. */
  private fun sizePx(): Int = (48 * context.resources.displayMetrics.density).toInt().coerceIn(48, MAX_PX)

  companion object {
    const val DIR = "live_home_icons"
    private const val MAX_PX = 192
    private const val TAG = "TakuLiveHome"
  }
}
