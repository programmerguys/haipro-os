package org.agentos.agent.home.livehome

import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * The live desktop's own layout document (icon positions, 2D grid or 3D space), opaque to native
 * code apart from being one JSON object. It lives in `files/live_home_layout.json`, apart from the
 * hot-bundle slots and from the native desktop's pages, so a hot cut, a rollback or switching back to
 * the native desktop never loses it, and the native desktop never reads it.
 *
 * Writes go to a temp file, fsync, then rename: a crash leaves the old document or the new one.
 */
class LiveHomeLayoutStore(private val file: File) {
  /** The saved document, or null when none was saved yet (or the file is unreadable / not an object). */
  @Synchronized
  fun read(): String? = try {
    if (!file.isFile) null else file.readText(Charsets.UTF_8).takeIf { valid(it) }
  } catch (_: IOException) { null }

  /** Saves [json] when it is one JSON object within [MAX_BYTES]; the error code otherwise. */
  @Synchronized
  fun write(json: String): Result {
    val bytes = json.toByteArray(Charsets.UTF_8)
    if (bytes.size > MAX_BYTES) return Result.Error("LAYOUT_TOO_LARGE")
    if (!valid(json)) return Result.Error("LAYOUT_INVALID")
    val tmp = File(file.parentFile, "${file.name}.tmp")
    return try {
      file.parentFile?.mkdirs()
      FileOutputStream(tmp).use { out -> out.write(bytes); out.fd.sync() }
      if (!tmp.renameTo(file)) { tmp.delete(); return Result.Error("LAYOUT_WRITE_FAILED") }
      Result.Ok
    } catch (_: IOException) {
      tmp.delete(); Result.Error("LAYOUT_WRITE_FAILED")
    }
  }

  sealed interface Result {
    data object Ok : Result
    data class Error(val code: String) : Result
  }

  companion object {
    const val FILE = "live_home_layout.json"
    /** Plenty for a few hundred placed items with 3D transforms; refuses an accidental megabyte dump. */
    const val MAX_BYTES = 256 * 1024

    private fun valid(json: String): Boolean = try {
      json.trimStart().startsWith("{") && JSONObject(json).let { true }
    } catch (_: JSONException) { false }
  }
}
