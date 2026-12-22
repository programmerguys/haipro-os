package org.agentos.agent.home.panels

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets

/** One interactive floating widget card pinned by the user to the desktop Panels board. */
data class PinnedWidget(
  val id: String,
  val title: String,
  val request: String = "",
  val sessionId: String = "",
  val actionViews: Boolean = true,
  val p: Double? = null,
  val scrubLabel: String = "",
  val scrubMin: Double = 0.0,
  val scrubMax: Double = 100.0,
  val scrubStep: Double = 1.0,
  val turn: Int = 1,
  val texts: List<String> = emptyList(),
  val nextLabel: String = "",
  val regionsJson: String = "",
  val iconMatrix: String? = null,
  val engine: String = "rn",
  val pinnedAt: Long = System.currentTimeMillis(),
  val updatedAt: Long = System.currentTimeMillis(),
) {
  fun toJson(): JSONObject {
    val obj = JSONObject()
      .put("id", id)
      .put("title", title)
      .put("request", request)
      .put("sessionId", sessionId)
      .put("actionViews", actionViews)
      .put("scrubLabel", scrubLabel)
      .put("scrubMin", scrubMin)
      .put("scrubMax", scrubMax)
      .put("scrubStep", scrubStep)
      .put("turn", turn)
      .put("nextLabel", nextLabel)
      .put("pinnedAt", pinnedAt)
      .put("updatedAt", updatedAt)
    if (p != null && p.isFinite()) obj.put("p", p)
    obj.put("texts", JSONArray(texts))
    if (regionsJson.isNotBlank()) {
      runCatching { JSONObject(regionsJson) }.getOrNull()?.let { obj.put("regions", it) }
    }
    normalizeIconMatrix(iconMatrix)?.let { obj.put("iconMatrix", it) }
    obj.put("engine", if (engine == "html") "html" else "rn")
    return obj
  }

  companion object {
    /** Validates and canonicalizes an 8×8 dot-matrix icon string (`/`-separated, `.` `#` `*`). */
    fun normalizeIconMatrix(raw: String?): String? {
      val cleaned = raw?.trim()?.trim('"', '\'', '`')?.trim() ?: return null
      if (cleaned.isEmpty() || cleaned.length > 512) return null
      val parts = cleaned
        .split(Regex("""\s*(?:/|\||\r?\n)\s*"""))
        .map { it.trim().replace(Regex("""\s+"""), "") }
        .filter { it.isNotEmpty() }
      if (parts.size != 8) return null
      var lit = 0
      val rows = ArrayList<String>(8)
      for (row in parts) {
        if (row.length != 8) return null
        val sb = StringBuilder(8)
        for (ch in row) {
          when (ch) {
            '.', '0', '_' -> sb.append('.')
            '#', 'X', 'x', '1' -> { sb.append('#'); lit++ }
            '*', 'o', 'O', '!', '2' -> { sb.append('*'); lit++ }
            else -> return null
          }
        }
        rows.add(sb.toString())
      }
      return if (lit > 0) rows.joinToString("/") else null
    }

    fun fromJson(obj: JSONObject, existing: PinnedWidget? = null): PinnedWidget? {
      val id = obj.optString("id").trim().ifEmpty { existing?.id.orEmpty() }
      if (id.isEmpty() || id.length > 128) return null
      val title = obj.optString("title").trim()
        .ifEmpty { obj.optString("label").trim() }
        .ifEmpty { existing?.title.orEmpty() }
        .ifEmpty { "工具卡" }
        .take(40)
      val request = obj.optString("request").trim().ifEmpty { existing?.request.orEmpty() }.take(2000)
      val sessionId = obj.optString("sessionId").trim().ifEmpty { existing?.sessionId.orEmpty() }.take(64)
      val actionViews = if (obj.has("actionViews")) obj.optBoolean("actionViews", true) else (existing?.actionViews ?: true)

      val rawP = when {
        obj.has("p") && !obj.isNull("p") -> obj.optDouble("p", Double.NaN).takeIf { it.isFinite() }
        obj.has("start") && !obj.isNull("start") -> obj.optDouble("start", Double.NaN).takeIf { it.isFinite() }
        else -> existing?.p
      }
      val scrubObj = obj.optJSONObject("scrub")
      val scrubLabel = when {
        scrubObj != null -> scrubObj.optString("label", "").trim().ifEmpty { existing?.scrubLabel.orEmpty() }
        obj.has("scrubLabel") -> obj.optString("scrubLabel", "").trim()
        else -> existing?.scrubLabel.orEmpty()
      }.take(40)
      val scrubMin = when {
        scrubObj != null && scrubObj.has("min") -> scrubObj.optDouble("min", 0.0)
        obj.has("scrubMin") -> obj.optDouble("scrubMin", 0.0)
        else -> existing?.scrubMin ?: 0.0
      }.let { if (it.isFinite()) it else 0.0 }
      val scrubMax = when {
        scrubObj != null && scrubObj.has("max") -> scrubObj.optDouble("max", 100.0)
        obj.has("scrubMax") -> obj.optDouble("scrubMax", 100.0)
        else -> existing?.scrubMax ?: 100.0
      }.let { if (it.isFinite() && it > scrubMin) it else scrubMin + 100.0 }
      val scrubStep = when {
        scrubObj != null && scrubObj.has("step") -> scrubObj.optDouble("step", 1.0)
        obj.has("scrubStep") -> obj.optDouble("scrubStep", 1.0)
        else -> existing?.scrubStep ?: 1.0
      }.let { if (it.isFinite() && it > 0.0) it else 1.0 }

      val turn = if (obj.has("turn")) obj.optInt("turn", existing?.turn ?: 1).coerceAtLeast(1) else (existing?.turn ?: 1)
      val incomingTexts = obj.optJSONArray("texts")?.let { arr ->
        buildList {
          for (i in 0 until arr.length()) {
            val s = arr.optString(i).trim()
            if (s.isNotEmpty() && !contains(s)) add(s.take(120))
            if (size >= 16) break
          }
        }
      }
      val texts = if (!incomingTexts.isNullOrEmpty()) incomingTexts else (existing?.texts ?: emptyList())
      val nextLabel = obj.optString("nextLabel").trim().ifEmpty { existing?.nextLabel.orEmpty() }.take(32)
      val regionsObj = obj.optJSONObject("regions")
      val regionsJson = if (regionsObj != null && regionsObj.length() > 0) regionsObj.toString() else (existing?.regionsJson.orEmpty())
      val incomingIcon = if (obj.has("iconMatrix") && !obj.isNull("iconMatrix")) {
        normalizeIconMatrix(obj.optString("iconMatrix"))
      } else {
        null
      }
      val iconMatrix = incomingIcon ?: normalizeIconMatrix(existing?.iconMatrix)
      val rawEngine = obj.optString("engine", "").trim().lowercase()
      val engine = when (rawEngine) {
        "html" -> "html"
        "rn" -> "rn"
        else -> existing?.engine ?: "rn"
      }
      val now = System.currentTimeMillis()
      val pinnedAt = when {
        existing != null -> existing.pinnedAt
        obj.has("pinnedAt") && obj.optLong("pinnedAt", 0L) > 0L -> obj.optLong("pinnedAt")
        else -> now
      }
      return PinnedWidget(
        id = id,
        title = title,
        request = request,
        sessionId = sessionId,
        actionViews = actionViews,
        p = rawP,
        scrubLabel = scrubLabel,
        scrubMin = scrubMin,
        scrubMax = scrubMax,
        scrubStep = scrubStep,
        turn = turn,
        texts = texts,
        nextLabel = nextLabel,
        regionsJson = regionsJson,
        iconMatrix = iconMatrix,
        engine = engine,
        pinnedAt = pinnedAt,
        updatedAt = now,
      )
    }
  }
}

/**
 * Durable on-device store for floating widget cards pinned to Home's Panels board.
 * Persists atomically to `files/pinned_widgets.json` so pins survive launcher restarts and reboots.
 */
class PinnedWidgetsStore private constructor(context: Context) {
  private val appContext = context.applicationContext
  private val lock = Any()
  private val file = File(appContext.filesDir, FILE_NAME)
  private val flow = MutableStateFlow(loadLocked())

  val widgets: StateFlow<List<PinnedWidget>> = flow.asStateFlow()

  fun listJson(): JSONArray {
    val arr = JSONArray()
    for (item in flow.value) arr.put(item.toJson())
    return arr
  }

  fun upsert(obj: JSONObject): PinnedWidget? {
    val saved: PinnedWidget
    synchronized(lock) {
      val current = flow.value.toMutableList()
      val id = obj.optString("id").trim()
      val idx = current.indexOfFirst { it.id == id }
      val existing = if (idx >= 0) current[idx] else null
      val merged = PinnedWidget.fromJson(obj, existing) ?: return null
      if (idx >= 0) {
        current[idx] = merged
      } else {
        current.add(0, merged)
        while (current.size > MAX_ITEMS) current.removeAt(current.lastIndex)
      }
      saveLocked(current)
      flow.value = current.toList()
      saved = merged
    }
    notifyChange()
    return saved
  }

  fun updateValue(id: String, value: Double): Boolean {
    if (!value.isFinite()) return false
    var changed = false
    synchronized(lock) {
      val current = flow.value.toMutableList()
      val idx = current.indexOfFirst { it.id == id }
      if (idx < 0) return false
      val item = current[idx]
      val clamped = value.coerceIn(item.scrubMin, item.scrubMax)
      val stepped = if (item.scrubStep > 0.0) {
        (item.scrubMin + Math.round((clamped - item.scrubMin) / item.scrubStep) * item.scrubStep)
          .coerceIn(item.scrubMin, item.scrubMax)
      } else {
        clamped
      }
      if (item.p == stepped) return true
      current[idx] = item.copy(p = stepped, updatedAt = System.currentTimeMillis())
      saveLocked(current)
      flow.value = current.toList()
      changed = true
    }
    if (changed) notifyChange()
    return changed
  }

  fun unpin(id: String): Boolean {
    var removed = false
    synchronized(lock) {
      val current = flow.value.filterNot { it.id == id }
      if (current.size == flow.value.size) return false
      saveLocked(current)
      flow.value = current
      removed = true
    }
    if (removed) {
      runCatching { PinnedWidgetAssetStore.get(appContext).delete(id) }
      notifyChange()
    }
    return removed
  }

  fun clear() {
    synchronized(lock) {
      saveLocked(emptyList())
      flow.value = emptyList()
    }
    runCatching { PinnedWidgetAssetStore.get(appContext).clear() }
    notifyChange()
  }

  private fun notifyChange() {
    runCatching { appContext.contentResolver.notifyChange(INVALIDATION_URI, null) }
  }

  private fun loadLocked(): List<PinnedWidget> {
    return try {
      if (!file.isFile) return emptyList()
      val raw = AtomicFile(file).readFully().toString(StandardCharsets.UTF_8)
      val arr = JSONArray(raw)
      buildList {
        for (i in 0 until arr.length()) {
          val obj = arr.optJSONObject(i) ?: continue
          PinnedWidget.fromJson(obj)?.let(::add)
        }
      }
    } catch (e: Exception) {
      Log.w(TAG, "Failed to read $FILE_NAME", e)
      emptyList()
    }
  }

  private fun saveLocked(items: List<PinnedWidget>) {
    val arr = JSONArray()
    for (item in items) arr.put(item.toJson())
    val bytes = arr.toString().toByteArray(StandardCharsets.UTF_8)
    val af = AtomicFile(file)
    var out: FileOutputStream? = null
    try {
      out = af.startWrite()
      out.write(bytes)
      af.finishWrite(out)
    } catch (e: Exception) {
      if (out != null) af.failWrite(out)
      Log.w(TAG, "Failed to save $FILE_NAME", e)
    }
  }

  companion object {
    private const val TAG = "PinnedWidgetsStore"
    private const val FILE_NAME = "pinned_widgets.json"
    private const val MAX_ITEMS = 48
    val URI: Uri = Uri.parse("content://org.agentos.agent.pinned-panels")
    val INVALIDATION_URI: Uri = Uri.parse("content://org.agentos.agent.pinned-panels/items")

    @Volatile private var instance: PinnedWidgetsStore? = null

    fun get(context: Context): PinnedWidgetsStore =
      instance ?: synchronized(this) { instance ?: PinnedWidgetsStore(context).also { instance = it } }
  }
}
