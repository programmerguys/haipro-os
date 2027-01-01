package org.agentos.agent.home.assistant

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.agentos.agent.live.skydive.LOCAL_COMMAND
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * One standing agy conversation on this phone: hands a message over exactly once and reads what became of it.
 *
 * When it is idle a message starts a turn; while a turn runs the message steers it. agy takes no input into a running
 * prompt, so a steer makes the turn yield at its next safe point and then runs as the next prompt of the same agent
 * session ("Live steer modes" in system/assistant/agent-gateway.md).
 *
 * Every function blocks on the gateway: call it on a worker.
 */
internal class TakuLiveConversation(
  private val call: (String, JSONObject) -> JSONObject,
  private val conversation: Saved,
  private val title: String,
) {
  /** The conversation's ID, kept across voice sessions and restarts. */
  interface Saved {
    var id: String?
  }

  /** A published message. [steered] is the running turn it was sent into; messages with the same one may share their own turn. */
  class Delivered(val thread: String, val task: String, val steered: String?)

  data class Look(val state: String, val message: String = "", val answer: String = "") {
    val ended get() = state != "queued" && state != "running"
    /** The turn yielded to a newer message. The gateway reports this only as the ended task's message. */
    val redirected get() = state == "completed" && message.startsWith(REDIRECTED)
  }

  /** Not handed over, and [reason] says why. */
  class Refused(val reason: String) : Exception(reason)

  private class Receipt(val state: State, val taskId: String? = null, val code: String? = null)
  private enum class State { Accepted, NotSent, Missing, Unknown }

  /** The conversation's title as the chat list shows it: the user may have renamed it. */
  @Volatile var shownTitle = title
    private set

  /** Throws [Refused]. Without [steers] a running turn is left alone, and the message waits for its end. */
  suspend fun deliver(message: String, steers: Boolean = true): Delivered {
    requireAgent()
    var thread: String? = null
    var waited = 0L
    while (true) {
      var turn: String? = null
      val receipt = try {
        val id = thread ?: findOrCreate().also { thread = it }
        turn = activeTurn(id)
        when {
          turn == null -> start(id, message)
          steers -> steer(id, message, turn)
          else -> Receipt(State.NotSent, code = "THREAD_BUSY")
        }
      } catch (failure: Exception) {
        if (failure is Refused || failure is CancellationException) throw failure
        // Only a read failed: start and steer settle their own failures.
        Receipt(State.NotSent, code = (failure as? GatewayException)?.code ?: "GATEWAY_UNAVAILABLE")
      }
      when {
        receipt.state == State.Accepted -> return Delivered(checkNotNull(thread), checkNotNull(receipt.taskId), turn)
        receipt.state != State.NotSent ->
          throw Refused("It is not confirmed whether the agent got it. Do not send it again; the user can check the chat \"$shownTitle\".")
        receipt.code in GONE -> thread = null
        receipt.code !in TRANSIENT -> throw Refused("The agent service refused it (${receipt.code}).")
      }
      if (waited >= BUSY_LIMIT_MS) throw Refused("The agent service on the phone is not answering. Ask again in a moment.")
      delay(BUSY_RETRY_MS)
      waited += BUSY_RETRY_MS
    }
  }

  /** Only a definite "no" stops here. While the sign-in state is still being checked, the turn itself will tell. */
  private fun requireAgent() {
    val agy = try { call("accounts/agyRead", JSONObject()) } catch (_: Exception) { return }
    if (!agy.optBoolean("installed", true)) throw Refused("Its program, agy (the Antigravity CLI), is not installed on this phone.")
    if (agy.optString("state") == "needs_login")
      throw Refused("It is not signed in to Gemini. The user has to sign in under Taku AI, Accounts and model services, and then ask again.")
  }

  private fun findOrCreate(): String {
    val saved = conversation.id
    if (saved != null) {
      // Archived and deleted conversations leave the list. A failed read throws: it must not look like a deletion.
      val rows = call("listThreads", JSONObject()).optJSONArray("data") ?: JSONArray()
      val row = (0 until rows.length()).mapNotNull(rows::optJSONObject).firstOrNull { it.optString("id") == saved }
      if (row != null) {
        val name = (row.opt("name") as? String)?.takeIf(String::isNotBlank)
        if (name == null) setTitle(saved) else shownTitle = name
        return saved
      }
    }
    // createThread takes no request ID, so a lost reply is not retried: each call makes another conversation.
    val created = try {
      call("createThread", JSONObject()).optJSONObject("thread")?.optString("id")?.takeIf(String::isNotEmpty)
    } catch (_: Exception) { null } ?: throw Refused("Its conversation could not be created. Ask again in a moment.")
    conversation.id = created
    setTitle(created)
    return created
  }

  private fun setTitle(thread: String) {
    shownTitle = title
    // An unnamed conversation is named again by the next request.
    try {
      call("manageAssistant", JSONObject().put("operation", "thread/name/set").put("threadId", thread).put("name", title))
    } catch (_: Exception) { }
  }

  private fun native(thread: String): JSONObject? =
    call("readSession", JSONObject().put("threadId", thread).put("statusOnly", true)).optJSONObject("native")

  private fun activeTurn(thread: String): String? = (native(thread)?.opt("activeTurnId") as? String)?.takeIf(String::isNotBlank)

  private suspend fun start(thread: String, message: String): Receipt {
    val params = JSONObject().put("threadId", thread).put("requestId", newId()).put("text", message)
    return once(params, { call("sendMessage", params) }) {
      call("composer/receipt", JSONObject(params.toString()).put("action", "sendMessage"))
    }
  }

  /**
   * Only `composer/submit` makes a running agy turn yield, and it sends the conversation's draft. The handoff puts the
   * message there and keeps whatever the user was typing as a saved draft.
   */
  private suspend fun steer(thread: String, message: String, turn: String): Receipt {
    val key = JSONObject().put("threadId", thread).put("requestId", newId())
    val draft = handoff(thread, message)
    if (draft != null) {
      val submission = JSONObject(key.toString()).put("revision", draft.optString("revision")).put("action", "steer")
        .put("attachmentIds", JSONArray()).put("expectedTurnId", turn)
      val receipt = once(key, { call("composer/submit", submission) }) { call("composer/settle", key) }
      if (receipt.state == State.Accepted) return receipt
      withdraw(key, message)
      if (receipt.state == State.Unknown) return receipt
    }
    // The draft was taken (the user is typing there). The plain steer needs none; it waits until the turn ends.
    val params = JSONObject().put("threadId", thread).put("requestId", newId()).put("text", message).put("expectedTurnId", turn)
    return once(params, { call("steer", params) }) { call("steer", params) }
  }

  private fun handoff(thread: String, message: String): JSONObject? {
    val params = JSONObject().put("threadId", thread).put("handoffId", newId()).put("text", message)
    repeat(2) {
      try {
        return call("composer/handoff", params)
          .takeIf { it.opt("text") == message && it.optJSONArray("attachments")?.length() == 0 }
      } catch (failure: Exception) {
        if (!HomeComposer.deliveryCouldBeUnknown(failure)) return null
      }
    }
    return null
  }

  /** Best effort: an undelivered message must not stay behind as the chat's draft or block its next submission. */
  private fun withdraw(key: JSONObject, message: String) {
    val thread = JSONObject().put("threadId", key.getString("threadId"))
    try {
      val draft = try { call("composer/release", key) } catch (_: GatewayException) { call("composer/read", thread) }
      if (draft.opt("text") == message) call("composer/write", thread.put("revision", draft.optString("revision")).put("text", ""))
    } catch (_: Exception) { }
  }

  /**
   * Runs [send] under [key]'s request ID until its outcome is known. A reply can be lost after the effect, so [find]
   * reads the receipt first; [send] is repeated, with the same ID, only when the gateway never saw it.
   */
  private suspend fun once(key: JSONObject, send: () -> JSONObject, find: () -> JSONObject): Receipt {
    fun sent(): Receipt = try { receipt(key, send()) } catch (failure: Exception) {
      if (HomeComposer.deliveryCouldBeUnknown(failure)) Receipt(State.Unknown)
      else Receipt(State.NotSent, code = (failure as? GatewayException)?.code)
    }
    var receipt = sent()
    for (wait in RECOVERY_MS) {
      if (receipt.state != State.Unknown && receipt.state != State.Missing) return receipt
      delay(wait)
      receipt = try { receipt(key, find()) } catch (failure: Exception) {
        Receipt(if ((failure as? GatewayException)?.code == "REQUEST_UNAVAILABLE") State.Missing else State.Unknown)
      }
      if (receipt.state == State.Missing) receipt = sent()
    }
    return receipt
  }

  private fun receipt(key: JSONObject, value: JSONObject): Receipt {
    if (value.opt("threadId") != key.opt("threadId") || value.opt("requestId") != key.opt("requestId")) return Receipt(State.Unknown)
    val task = (value.opt("taskId") as? String)?.takeIf(String::isNotBlank)
    return when (value.optString("state")) {
      "queued", "accepted" -> if (task == null) Receipt(State.Unknown) else Receipt(State.Accepted, task)
      "notSent" -> Receipt(State.NotSent, code = value.opt("code") as? String)
      "missing" -> Receipt(State.Missing)
      else -> Receipt(State.Unknown)
    }
  }

  /** Null when it could not be read now. */
  fun read(task: Delivered): Look? = try {
    val detail = call("readTaskDetail", JSONObject().put("taskId", task.task))
    val look = Look(detail.optString("state"), detail.optString("message"))
    if (look.state == "completed" && !look.redirected) answered(look, plain(answer(task))) else look
  } catch (failure: Exception) {
    if ((failure as? GatewayException)?.code == "TASK_NOT_FOUND") Look("failed", "Its record is gone.") else null
  }

  /** The exact answer of this one task: the conversation's latest reply may belong to another. */
  private fun answer(task: Delivered): String = try {
    call("manageAssistant", JSONObject().put("operation", "taskFiles/read").put("threadId", task.thread)
      .put("taskId", task.task).put("path", "result.txt")).optString("text")
  } catch (failure: GatewayException) {
    if (failure.code == "FILE_NOT_FOUND" || failure.code == "FILE_TOO_LARGE") "" else throw failure
  }

  /** Open questions and approvals of [thread] by key. They are only reported, never answered. */
  fun questions(thread: String): Map<String, String> = try {
    val native = native(thread) ?: JSONObject()
    val found = LinkedHashMap<String, String>()
    val pending = native.optJSONArray("requests") ?: JSONArray()
    for (i in 0 until pending.length()) pending.optJSONObject(i)?.let { found[it.optString("key")] = question(it.optJSONObject("params")) }
    // Requests for secrets are only counted there, together with ones of no conversation.
    if (native.optInt("unsupportedRequestCount") > 0) {
      val rows = call("requests/list", JSONObject().put("threadId", thread)).optJSONArray("requests") ?: JSONArray()
      for (i in 0 until rows.length()) rows.optJSONObject(i)?.takeIf { it.optString("threadId") == thread }
        ?.let { found.putIfAbsent(it.optString("key"), "") }
    }
    found
  } catch (_: Exception) { emptyMap() }

  companion object {
    /** How an agent begins a last message that says why it could not do what was asked. To the gateway that turn completed too. */
    const val NOT_DONE = "NOT_DONE"

    private fun answered(look: Look, answer: String) =
      if (answer.startsWith(NOT_DONE)) Look("failed", shorten(answer.removePrefix(NOT_DONE).trimStart(':', '：', '.', '。', ' ', '\n'), TakuLiveTasks.MAX_ANSWER))
      else look.copy(answer = answer)

    private const val BUSY_RETRY_MS = 300L
    private const val BUSY_LIMIT_MS = 30_000L
    private val RECOVERY_MS = longArrayOf(500, 1_000, 2_000, 4_000, 8_000)
    private const val REDIRECTED = "Redirected by your newer message"
    private val GONE = setOf("THREAD_UNAVAILABLE", "SOURCE_THREAD_NOT_FOUND")
    /** Nothing was published. THREAD_QUEUED: the previous request's turn is about to start and can then be steered. */
    private val TRANSIENT = setOf("THREAD_BUSY", "THREAD_QUEUED", "TURN_CHANGED", "DELIVERY_INTERRUPTED", "BUSY",
      "RUNTIME_UNAVAILABLE", "GATEWAY_UNAVAILABLE")

    private fun newId() = UUID.randomUUID().toString()

    internal fun quoted(requests: List<String>, max: Int = 80): String = requests.joinToString("; ") { request ->
      val line = request.replace(Regex("\\s+"), " ")
      "\"" + (if (line.length <= max) line else line.take(max - 1).dropLastWhile(Char::isHighSurrogate) + "…") + "\""
    }

    /** Text to be read aloud, without Markdown. It can quote web pages, so it must not carry a local `@taku` command. */
    internal fun plain(text: String): String = text
      .filter { it == '\n' || it == '\t' || !it.isISOControl() && it.category != CharCategory.FORMAT }
      .replace(LOCAL_COMMAND, LOCAL_COMMAND.drop(1), ignoreCase = true)
      .replace(Regex("```[^\\n]*"), "")
      .replace(Regex("!?\\[([^\\]\\n]*)]\\([^)\\n]*\\)"), "$1")
      .replace(Regex("(?m)^[ \\t]*(?:#{1,6}|>|[-*+])[ \\t]+"), "")
      .replace(Regex("\\*\\*|__|`"), "")
      .replace(Regex("[ \\t]+"), " ")
      .replace(Regex(" ?\\n\\s*"), "\n")
      .trim()

    /** At most [max] characters, ending with a whole sentence when one ends in the second half. */
    internal fun shorten(text: String, max: Int): String {
      if (text.length <= max) return text
      val end = (max - 1 downTo max / 2).firstOrNull { i ->
        text[i] in "。！？!?\n" || text[i] == '.' && text[i + 1].isWhitespace()
      }
      return if (end != null) text.take(end + 1).trim() else text.take(max - 1).dropLastWhile(Char::isHighSurrogate) + "…"
    }

    private fun question(params: JSONObject?): String {
      val asked = params?.optJSONObject("arguments") ?: JSONObject()
      val first = params?.optJSONArray("questions")?.optJSONObject(0)
      val text = sequenceOf(asked.optString("question"), asked.optString("title"), first?.optString("question"), params?.optString("reason"))
        .firstOrNull { !it.isNullOrBlank() }.orEmpty()
      val options = asked.optJSONArray("options")
      val choices = if (options == null) emptyList() else List(options.length()) { options.optString(it) }.filter(String::isNotBlank)
      return shorten(plain(if (choices.isEmpty()) text else "$text (${choices.joinToString(" / ")})"), 300)
    }
  }
}
