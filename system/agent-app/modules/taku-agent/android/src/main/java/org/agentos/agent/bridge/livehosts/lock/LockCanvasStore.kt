package org.agentos.agent.bridge.livehosts.lock

import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The lock canvas's two pieces of native state (src/liveapps/LockCanvasBridge.ts is the contract):
 *
 * - its theme (`files/live_lock_canvas.json` `{theme}`), one of [THEMES];
 * - the status summary it may show before authentication (`files/live_lock_status.json`), written by whoever knows
 *   what the agent is doing ([publishStatus]: the agent runtime, the DUMP-guarded automation broadcast).
 *
 * Red line 2 of the contract (nothing private before the user authenticates) is enforced on both sides: JS redacts
 * every line it renders, and [sanitizeStatus] here already masks codes, numbers, addresses, amounts and links and
 * caps every length before anything is stored or sent, so a JS bundle that forgot to redact still cannot show it.
 *
 * Pure apart from the two files; listeners are called on the writer's thread.
 */
class LockCanvasStore(private val filesDir: File) {
  private val themeFile = File(filesDir, THEME_FILE)
  private val statusFile = File(filesDir, STATUS_FILE)
  private val themeListeners = CopyOnWriteArrayList<(String) -> Unit>()
  private val statusListeners = CopyOnWriteArrayList<(JSONObject) -> Unit>()

  fun theme(): String = try {
    if (!themeFile.isFile) DEFAULT_THEME else JSONObject(themeFile.readText()).optString("theme").takeIf { it in THEMES } ?: DEFAULT_THEME
  } catch (_: JSONException) { DEFAULT_THEME } catch (_: IOException) { DEFAULT_THEME }

  /** `{ok:true}` or `{ok:false,error}`; listeners hear only a theme that was stored. */
  fun setTheme(theme: String?): JSONObject {
    if (theme !in THEMES) return error("THEME_UNKNOWN")
    if (!write(themeFile, JSONObject().put("theme", theme).toString())) return error("WRITE_FAILED")
    themeListeners.forEach { runCatching { it(theme!!) } }
    return JSONObject().put("ok", true)
  }

  fun status(): JSONObject = try {
    if (!statusFile.isFile) EMPTY else sanitizeStatus(JSONObject(statusFile.readText()))
  } catch (_: JSONException) { EMPTY } catch (_: IOException) { EMPTY }

  /** Stores [raw] (sanitized) and tells the canvas. False when it is not a JSON object or cannot be written. */
  fun publishStatus(raw: String?): Boolean {
    val parsed = try { JSONObject(raw ?: return false) } catch (_: JSONException) { return false }
    val clean = sanitizeStatus(parsed)
    if (!write(statusFile, clean.toString())) return false
    statusListeners.forEach { runCatching { it(clean) } }
    return true
  }

  fun onTheme(listener: (String) -> Unit): () -> Unit { themeListeners += listener; return { themeListeners -= listener } }
  fun onStatus(listener: (JSONObject) -> Unit): () -> Unit { statusListeners += listener; return { statusListeners -= listener } }

  private fun write(file: File, text: String): Boolean = try {
    val tmp = File(filesDir, "${file.name}.tmp")
    tmp.writeText(text)
    tmp.renameTo(file) || run { tmp.delete(); false }
  } catch (_: IOException) { false } catch (_: SecurityException) { false }

  companion object {
    const val THEME_FILE = "live_lock_canvas.json"
    const val STATUS_FILE = "live_lock_status.json"
    /** LOCK_THEMES in LockCanvasBridge.ts. */
    val THEMES = setOf("swiss", "eink", "noir")
    const val DEFAULT_THEME = "swiss"
    val AGENT_STATES = setOf("idle", "working", "needs-you", "offline")
    /** LOCK_HEADLINE_MAX, LOCK_TODO_MAX, LOCK_TODO_TITLE_MAX in LockCanvasBridge.ts. */
    const val HEADLINE_MAX = 48
    const val TODO_MAX = 3
    const val TODO_TITLE_MAX = 28

    val EMPTY: JSONObject get() = JSONObject().put("agent", "offline").put("headline", "").put("todos", JSONArray())

    private fun error(code: String) = JSONObject().put("ok", false).put("error", code)

    private val LINK = Regex("""\b[a-zA-Z][a-zA-Z0-9+.-]*://\S+""")
    private val EMAIL = Regex("""[\w.+-]+@[\w-]+(\.[\w-]+)+""")
    private val AMOUNT = Regex("""[¥$€£]\s?\d[\d,.]*""")
    private val DIGIT_RUN = Regex("""\d[\d\s-]{2,}\d""")
    private val LONG_NUMBER = Regex("""\d{4,}""")
    private val DUE = Regex("""^\d{1,2}:\d{2}$""")

    /** redactForLock in LockCanvasBridge.ts, rule for rule (conservative: a false positive costs a masked digit). */
    fun redact(raw: Any?, max: Int = HEADLINE_MAX): String {
      if (raw !is String) return ""
      var text = raw.replace(Regex("""\s+"""), " ").trim()
      text = text.replace(LINK, "•••").replace(EMAIL, "•••").replace(AMOUNT, "•••").replace(DIGIT_RUN, "•••").replace(LONG_NUMBER, "•••")
      return if (text.length > max) text.take(max - 1) + "…" else text
    }

    fun sanitizeStatus(raw: JSONObject): JSONObject {
      val agent = raw.optString("agent").takeIf { it in AGENT_STATES } ?: "offline"
      val todos = JSONArray()
      val list = raw.optJSONArray("todos")
      if (list != null) {
        for (i in 0 until list.length()) {
          if (todos.length() >= TODO_MAX) break
          val todo = list.optJSONObject(i) ?: continue
          val title = redact(todo.opt("title"), TODO_TITLE_MAX).ifEmpty { continue }
          val due = todo.optString("due").takeIf { DUE.matches(it) }
          todos.put(JSONObject().put("title", title).put("due", due ?: JSONObject.NULL))
        }
      }
      return JSONObject().put("agent", agent).put("headline", redact(raw.opt("headline"))).put("todos", todos)
    }
  }
}
