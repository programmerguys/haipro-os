package org.agentos.agent.home.assistant

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Live Talk ⇄ the owner's Personal Agent (Single Chat, TAKU's main conversation), in both directions:
 *
 * - **Before a call** ([prepare]): the owner's soul and facts in force (open access `assets/soul/get`,
 *   `assets/facts/list`), the last rounds of Single Chat (`readMainThread` + `readSession`) and the active
 *   projects (`projects {op:"list"}`) become one bounded personal-context block for the provider's system
 *   instruction. Every read is best effort: a missing source is left out, never invented.
 * - **During a call** ([dispatch]): the provider's NON_BLOCKING `dispatch_task` / `dispatch_project` /
 *   `delegate_to_mac` calls become ordinary `sendMessage` publications to Single Chat or the project's own
 *   conversation (a busy conversation takes it as a queued follow-up through `steer`). The provider gets the
 *   real receipt (task ID or the refusal) and keeps talking; the work runs after the call.
 * - **After a call** ([writeBack]): the call's transcript and every dispatched task ID go to Single Chat as one
 *   message, so the Personal Agent remembers what was said and asked for.
 *
 * Blocking; call off the main thread. All gateway calls run as the Agent app, under the same owner checks as
 * the chat.
 */
internal class LiveMemoryBridge(
  private val gateway: AgentGateway,
  private val openAccess: (String, JSONObject) -> JSONObject?,
) {
  constructor(context: Context, gateway: AgentGateway) : this(gateway, { method, args -> openAccessCall(context, method, args) })

  data class Project(val id: String, val name: String, val conversationId: String, val running: Int = 0, val summary: String? = null)
  data class Prepared(val mainThreadId: String?, val instructions: String, val projects: List<Project>, val at: Long = System.currentTimeMillis())
  data class Dispatch(val callId: String, val tool: String, val label: String, val threadId: String?, val requestId: String,
    val state: String, val taskId: String? = null, val code: String? = null) {
    val accepted get() = state == "queued" || state == "accepted"
    /** What the provider receives as the tool result. */
    fun toolResult(): JSONObject = JSONObject().put("state", state).put("taskId", taskId ?: JSONObject.NULL)
      .put("message", when {
        accepted -> "Handed off to $label. It has not finished; it continues after this call."
        state == "deliveryUnknown" -> "Delivery to $label is not verified. Do not resubmit it."
        else -> "$label did not receive this task${code?.let { " ($it)" } ?: ""}. Tell the user plainly."
      })
  }

  fun prepare(): Prepared {
    val main = runCatching { gateway.call("readMainThread").opt("threadId") as? String }.getOrNull()?.takeIf(String::isNotBlank)
    val soul = runCatching { openAccess("assets/soul/get", JSONObject())?.optString("soul") }.getOrNull().orEmpty()
    val facts = runCatching { openAccess("assets/facts/list", JSONObject())?.optJSONArray("facts") }.getOrNull()?.let(::factLines).orEmpty()
    val recent = main?.let { id -> runCatching { recentTurns(gateway.call("readSession", JSONObject().put("threadId", id))) }.getOrNull() }.orEmpty()
    val projects = runCatching { projects(gateway.call("projects", JSONObject().put("op", "list"))) }.getOrNull().orEmpty()
    return Prepared(main, compose(soul, facts, recent, projects), projects)
  }

  fun dispatch(callId: String, tool: String, arguments: JSONObject, prepared: Prepared?): Dispatch {
    val text = arguments.optString("text").trim()
    val requestId = UUID.randomUUID().toString()
    val main = prepared?.mainThreadId ?: runCatching { gateway.call("readMainThread").opt("threadId") as? String }.getOrNull()?.takeIf(String::isNotBlank)
    val (threadId, label) = when (tool) {
      DISPATCH_PROJECT -> {
        val list = prepared?.projects?.takeIf { it.isNotEmpty() }
          ?: runCatching { projects(gateway.call("projects", JSONObject().put("op", "list"))) }.getOrNull().orEmpty()
        val project = resolveProject(list, arguments.optString("project"))
          ?: return Dispatch(callId, tool, "the project", null, requestId, "notSent", code = "PROJECT_NOT_FOUND")
        project.conversationId to "project ${project.name}"
      }
      DELEGATE_TO_MAC -> main to "your Mac (through the Personal Agent)"
      else -> main to "the Personal Agent"
    }
    if (threadId == null) return Dispatch(callId, tool, label, null, requestId, "notSent", code = "SINGLE_CHAT_UNAVAILABLE")
    val message = dispatchMessage(tool, arguments)
    if (text.isEmpty() || message.length > MAX_MESSAGE) return Dispatch(callId, tool, label, threadId, requestId, "notSent", code = "INVALID_TEXT")
    return publish(threadId, message, requestId).let { (state, task, code) -> Dispatch(callId, tool, label, threadId, requestId, state, task, code) }
  }

  /** Posts the call notes to Single Chat; false when there is nothing worth keeping or no Single Chat. */
  fun writeBack(notes: String?, mainThreadId: String?): Boolean {
    if (notes.isNullOrBlank()) return false
    val main = mainThreadId ?: runCatching { gateway.call("readMainThread").opt("threadId") as? String }.getOrNull()?.takeIf(String::isNotBlank)
      ?: return false
    return publish(main, notes.take(MAX_MESSAGE), UUID.randomUUID().toString()).first.let { it == "queued" || it == "accepted" || it == "deliveryUnknown" }
  }

  /**
   * One publication with one request ID: `sendMessage`, or — when the conversation is running a turn — the same
   * text as a `steer` follow-up, which agy/T3 conversations queue as their next task. An unverified send is
   * reconciled once through its receipt and never resent under a new ID.
   */
  private fun publish(threadId: String, text: String, requestId: String): Triple<String, String?, String?> {
    val sent = try {
      receipt(gateway.call("sendMessage", JSONObject().put("threadId", threadId).put("text", text).put("requestId", requestId)))
    } catch (failure: Exception) {
      if (HomeComposer.deliveryCouldBeUnknown(failure)) reconcile(threadId, requestId, text)
      else return Triple("notSent", null, (failure as? GatewayException)?.code)
    }
    if (sent.first != "notSent" || sent.third !in BUSY) return sent
    val turn = runCatching {
      gateway.call("readSession", JSONObject().put("threadId", threadId).put("statusOnly", true))
        .optJSONObject("native")?.opt("activeTurnId") as? String
    }.getOrNull()?.takeIf(String::isNotBlank) ?: return sent
    val steerId = UUID.randomUUID().toString()
    return try {
      val result = gateway.call("steer", JSONObject().put("threadId", threadId).put("text", text).put("expectedTurnId", turn).put("requestId", steerId))
      val state = result.optString("state")
      val task = (result.opt("taskId") as? String) ?: (result.optJSONObject("result")?.opt("taskId") as? String)
      Triple(if (state == "accepted" || state == "queued") state else if (state == "notSent") "notSent" else "deliveryUnknown", task, result.opt("code") as? String)
    } catch (failure: Exception) {
      Triple(if (HomeComposer.deliveryCouldBeUnknown(failure)) "deliveryUnknown" else "notSent", null, (failure as? GatewayException)?.code)
    }
  }

  private fun reconcile(threadId: String, requestId: String, text: String): Triple<String, String?, String?> = try {
    receipt(gateway.call("composer/receipt", JSONObject().put("threadId", threadId).put("requestId", requestId)
      .put("text", text).put("action", "sendMessage")))
  } catch (_: Exception) { Triple("deliveryUnknown", null, null) }

  private fun receipt(value: JSONObject): Triple<String, String?, String?> {
    val task = (value.opt("taskId") as? String)?.takeIf(String::isNotBlank)
    val code = value.opt("code") as? String
    return when (val state = value.optString("state")) {
      "notSent" -> Triple(state, null, code)
      "queued", "accepted" -> if (task != null) Triple(state, task, null) else Triple("deliveryUnknown", null, null)
      else -> Triple("deliveryUnknown", null, code)
    }
  }

  companion object {
    const val DISPATCH_TASK = "dispatch_task"
    const val DISPATCH_PROJECT = "dispatch_project"
    const val DELEGATE_TO_MAC = "delegate_to_mac"
    val DISPATCH_TOOLS = setOf(DISPATCH_TASK, DISPATCH_PROJECT, DELEGATE_TO_MAC)
    /** The engine's personal-context limit (Audio Engine `GeminiLiveProtocol.MAX_INSTRUCTIONS`). */
    const val MAX_INSTRUCTIONS = 8_000
    /** Gateway text limit is 16000; keep a margin for the header. */
    const val MAX_MESSAGE = 15_000
    private val BUSY = setOf("THREAD_BUSY", "THREAD_QUEUED")
    private const val OPEN_ACCESS = "content://org.agentos.assistant.open-access"

    /** The bounded personal-context block: soul, facts in force, the last Single Chat rounds, active projects. */
    fun compose(soul: String, facts: List<String>, recent: List<Pair<String, String>>, projects: List<Project>): String {
      val out = StringBuilder()
      fun section(title: String, body: String) { if (body.isNotBlank()) out.append("## ").append(title).append('\n').append(body.trim()).append("\n\n") }
      section("Who the owner is", soul.trim().take(1_500))
      section("Facts in force", bounded(facts.map { "- $it" }, 2_500))
      section("Recent Single Chat (newest last)", bounded(recent.map { (role, text) ->
        "${if (role == "user") "Owner" else "Taku"}: ${oneLine(text, 300)}"
      }, 2_000))
      section("Active projects (use the id with dispatch_project)", bounded(projects.map { p ->
        "- ${p.id} ${oneLine(p.name, 60)}" + (if (p.running > 0) " (${p.running} running)" else "") +
          (p.summary?.let { " — last: ${oneLine(it, 120)}" } ?: "")
      }, 1_500))
      return out.toString().trim().take(MAX_INSTRUCTIONS)
    }

    fun factLines(facts: JSONArray): List<String> = (0 until facts.length()).mapNotNull { facts.optJSONObject(it) }
      .filter { it.optBoolean("active", true) }
      .mapNotNull { fact ->
        val value = fact.opt("value")?.takeUnless { it == JSONObject.NULL }?.toString()?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        val key = listOf(fact.optString("domain"), fact.optString("key")).filter(String::isNotBlank).joinToString("/")
        if (key.isEmpty()) oneLine(value, 200) else "$key: ${oneLine(value, 200)}"
      }.take(40)

    /** The last [rounds] user/Taku exchanges of a `readSession` result, oldest first. */
    fun recentTurns(session: JSONObject, rounds: Int = 3): List<Pair<String, String>> {
      val turns = session.optJSONObject("thread")?.optJSONArray("turns") ?: return emptyList()
      val pairs = ArrayList<Pair<String, String>>()
      for (i in maxOf(0, turns.length() - rounds) until turns.length()) {
        val items = turns.optJSONObject(i)?.optJSONArray("items") ?: continue
        var user: String? = null
        var reply: String? = null
        for (j in 0 until items.length()) {
          val item = items.optJSONObject(j) ?: continue
          when (item.optString("type")) {
            "userMessage" -> user = userText(item) ?: user
            "agentMessage" -> item.optString("text").takeIf(String::isNotBlank)?.let { reply = it }
          }
        }
        user?.let { pairs += "user" to it }
        reply?.let { pairs += "model" to it }
      }
      return pairs
    }

    fun projects(result: JSONObject): List<Project> {
      val list = result.optJSONArray("projects") ?: return emptyList()
      return (0 until list.length()).mapNotNull { list.optJSONObject(it) }.filter { !it.optBoolean("archived") }.mapNotNull { p ->
        val id = p.optString("id").takeIf { it.startsWith("proj_") } ?: return@mapNotNull null
        val conversation = p.optString("conversationId").takeIf(String::isNotBlank) ?: return@mapNotNull null
        Project(id, p.optString("name").ifBlank { id }, conversation, p.optInt("runningTaskCount"),
          (p.opt("latestSummary") as? String)?.takeIf(String::isNotBlank))
      }.take(20)
    }

    /** By exact id, then exact name (case-insensitive), then a unique name prefix; ambiguity resolves to null. */
    fun resolveProject(projects: List<Project>, reference: String): Project? {
      val ref = reference.trim()
      if (ref.isEmpty()) return null
      projects.firstOrNull { it.id == ref }?.let { return it }
      projects.filter { it.name.equals(ref, ignoreCase = true) }.let { if (it.size == 1) return it[0] }
      return projects.filter { it.name.startsWith(ref, ignoreCase = true) }.singleOrNull()
    }

    /** The text the target conversation receives; it says where it came from and what is asked. */
    fun dispatchMessage(tool: String, arguments: JSONObject): String {
      val text = arguments.optString("text").trim()
      val title = arguments.optString("title").trim().takeIf(String::isNotEmpty)
      return when (tool) {
        DELEGATE_TO_MAC -> buildString {
          append("[Live Talk] Delegate this job to my Mac with your delegate tools")
          arguments.optString("node").trim().takeIf(String::isNotEmpty)?.let { append(" (machine: ").append(it).append(')') }
          arguments.optString("cwd").trim().takeIf(String::isNotEmpty)?.let { append(" in ").append(it) }
          append(", then report the outcome here.\n\n").append(text)
        }
        DISPATCH_PROJECT -> "[Live Talk] Task for this project:\n\n$text"
        else -> "[Live Talk] ${title?.let { "Task: $it\n\n" } ?: "Task:\n\n"}$text"
      }
    }

    /**
     * The message Single Chat keeps after a call: when, which provider, what was dispatched (with task IDs) and
     * the transcript, bounded. Null when the owner said nothing (a call that only connected is not worth a turn).
     */
    fun callNotes(provider: String?, startedAt: Long, endedAt: Long, transcript: List<Pair<String, String>>, dispatched: List<Dispatch>): String? {
      if (transcript.none { it.first == "user" && it.second.isNotBlank() }) return null
      val minutes = maxOf(1L, (endedAt - startedAt + 30_000) / 60_000)
      val out = StringBuilder("[Live Talk] Call notes (${provider ?: "voice"}, about $minutes min). For your memory: keep what matters about me; reply with one short line.\n")
      if (dispatched.isNotEmpty()) {
        out.append("\nDispatched during the call:\n")
        dispatched.forEach { d ->
          out.append("- ").append(d.tool).append(" → ").append(d.label).append(": ").append(d.state)
          d.taskId?.let { out.append(" (task ").append(it).append(')') }
          d.code?.let { out.append(" [").append(it).append(']') }
          out.append('\n')
        }
      }
      out.append("\nTranscript:\n")
      val header = out.length
      val lines = transcript.map { (role, text) -> "${if (role == "user") "Me" else "Taku"}: ${oneLine(text, 1_000)}" }
      // Keep the end of a long call: the latest exchanges matter most.
      val kept = ArrayDeque<String>()
      var size = 0
      for (line in lines.asReversed()) {
        if (header + size + line.length + 1 > MAX_MESSAGE - 64) { kept.addFirst("…"); break }
        kept.addFirst(line); size += line.length + 1
      }
      kept.forEach { out.append(it).append('\n') }
      return out.toString().trimEnd()
    }

    private fun bounded(lines: List<String>, max: Int): String {
      val out = StringBuilder()
      for (line in lines) {
        if (out.length + line.length + 1 > max) break
        out.append(line).append('\n')
      }
      return out.toString()
    }

    private fun oneLine(text: String, max: Int): String {
      val flat = text.replace(Regex("\\s+"), " ").trim()
      return if (flat.length <= max) flat else flat.take(max - 1) + "…"
    }

    private fun userText(item: JSONObject): String? {
      val content = item.optJSONArray("content") ?: return item.optString("text").ifEmpty { null }
      return (0 until content.length()).mapNotNull { content.optJSONObject(it) }
        .filter { it.optString("type") == "text" || it.optString("type") == "inputText" }
        .joinToString("\n") { it.optString("text") }.trim().ifEmpty { null }
    }

    /** One open-access call; the logical `{ok,result}` envelope's result, else null. */
    private fun openAccessCall(context: Context, method: String, args: JSONObject): JSONObject? = try {
      val bundle = context.contentResolver.call(Uri.parse(OPEN_ACCESS), method, args.toString(), null)
      val envelope = JSONObject(bundle?.getString("result") ?: "{}")
      if (envelope.optBoolean("ok")) envelope.optJSONObject("result") else null
    } catch (_: Exception) { null }
  }
}
