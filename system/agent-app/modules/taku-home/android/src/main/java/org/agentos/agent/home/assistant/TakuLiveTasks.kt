package org.agentos.agent.home.assistant

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * `@ff task`: hands what the user said to one standing agy conversation on this phone and reports its answer.
 *
 * Every request goes to the same conversation. When it is idle the request starts a turn; while a turn runs the
 * request steers it. agy takes no input into a running prompt, so a steer makes the turn yield at its next safe point
 * and then runs as the next prompt of the same agent session ("Live steer modes" in system/assistant/agent-gateway.md).
 *
 * Main thread only, callbacks included; gateway calls run on [worker]. An accepted request is delivered and worked on
 * even after [close].
 */
internal class TakuLiveTasks internal constructor(
  private val call: (String, JSONObject) -> JSONObject,
  private val conversation: SavedConversation,
  private val title: String,
  main: CoroutineDispatcher,
  private val worker: CoroutineDispatcher,
  onUpdate: (Update) -> Unit,
) {
  constructor(context: Context, onUpdate: (Update) -> Unit) : this(
    { action, params -> AgentGateway(context.applicationContext.contentResolver).call(action, params) },
    PreferenceConversation(context.applicationContext), title(context), Dispatchers.Main, Dispatchers.IO, onUpdate,
  )

  /** [final]: nothing more follows for the requests the text names. */
  data class Update(val text: String, val final: Boolean)

  /** The conversation's ID, kept across voice sessions and restarts. */
  interface SavedConversation {
    var id: String?
  }

  private class PreferenceConversation(context: Context) : SavedConversation {
    private val store = context.getSharedPreferences("skydive-tasks", Context.MODE_PRIVATE)
    override var id: String?
      get() = store.getString("conversation", null)
      set(value) { store.edit().putString("conversation", value).commit() }
  }

  /** A published task. [steered] is the running turn it was sent into; tasks with the same one may share their own turn. */
  private class Task(val thread: String, val id: String, request: String, val steered: String?) {
    /** What its answer covers, oldest first: its own request, after those whose turn yielded to it. */
    val requests = mutableListOf(request)
    var waitedForFolded = false
  }

  private data class Look(val state: String, val message: String = "", val answer: String = "") {
    val ended get() = state != "queued" && state != "running"
    /** The turn yielded to a newer message. The gateway reports this only as the ended task's message. */
    val redirected get() = state == "completed" && message.startsWith(REDIRECTED)
  }

  private class Refused(val reason: String) : Exception(reason)
  private class Receipt(val state: State, val taskId: String? = null, val code: String? = null)
  private enum class State { Accepted, NotSent, Missing, Unknown }

  private var onUpdate: ((Update) -> Unit)? = onUpdate
  private var closed = false
  /** Not cancelled by [close]; each delivery ends by itself. */
  private val outbox = CoroutineScope(SupervisorJob() + main)
  private val scope = CoroutineScope(SupervisorJob() + main)
  private var sending = 0
  private val open = ArrayList<Task>()
  private val asked = HashSet<String>()
  private var following: Job? = null
  /** The conversation's title as the chat list shows it: the user may have renamed it. */
  @Volatile private var shownTitle = title

  /** Null when the request was accepted for delivery, else why not. Whatever happens next arrives as an [Update]. */
  fun send(prompt: String): String? {
    val request = prompt.trim()
    when {
      closed -> return "The link to the background agent is closed."
      request.isEmpty() -> return "The task is empty."
      request.length > MAX_PROMPT -> return "The task is longer than $MAX_PROMPT characters."
      sending >= MAX_SENDING -> return "Earlier tasks are still on their way to the background agent. Try again in a moment."
    }
    sending++
    outbox.launch {
      // One at a time in the whole process: requests keep their order, and only one creates the conversation.
      turnstile.withLock {
        val unfinished = open.flatMap(Task::requests)
        try {
          val task = withContext(worker) { deliver(request, unfinished) }
          if (!closed) {
            open += task
            asked.clear() // A question that is still open holds this task back too: say so once more.
            follow()
          }
        } catch (refused: Refused) {
          emit("The background agent did not start this task: ${quoted(listOf(request))}. ${refused.reason}", final = true)
        } finally {
          sending--
        }
      }
    }
    return null
  }

  /** Stops following and reporting. Delivered work goes on; its answers stay in the conversation. */
  fun close() {
    closed = true
    onUpdate = null
    scope.cancel()
    open.clear()
  }

  private fun emit(text: String, final: Boolean) {
    onUpdate?.invoke(Update(text, final))
  }

  // Delivery, on the worker.

  private suspend fun deliver(request: String, unfinished: List<String>): Task {
    requireAgent()
    val message = frame(request, unfinished)
    var thread: String? = null
    var waited = 0L
    while (true) {
      var turn: String? = null
      val receipt = try {
        val id = thread ?: findOrCreate().also { thread = it }
        turn = activeTurn(id)
        turn?.let { steer(id, message, it) } ?: start(id, message)
      } catch (failure: Exception) {
        if (failure is Refused || failure is CancellationException) throw failure
        // Only a read failed: start and steer settle their own failures.
        Receipt(State.NotSent, code = (failure as? GatewayException)?.code ?: "GATEWAY_UNAVAILABLE")
      }
      when {
        receipt.state == State.Accepted ->
          return Task(checkNotNull(thread), checkNotNull(receipt.taskId), request, turn)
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

  // Following, on the main thread.

  private fun follow() {
    if (following?.isActive == true) return
    following = scope.launch {
      while (open.isNotEmpty()) {
        delay(POLL_MS)
        look()
      }
    }
  }

  private suspend fun look() {
    val tasks = open.toList()
    val seen = HashMap<Task, Look>()
    val questions = withContext(worker) {
      for (task in tasks) read(task)?.let { seen[task] = it }
      tasks.firstOrNull { seen[it]?.ended == false }?.let { questions(it.thread) }.orEmpty()
    }
    for ((index, task) in tasks.withIndex()) {
      val look = seen[task] ?: continue
      if (!look.ended || task !in open) continue
      if (look.redirected) {
        // The next request was told to finish this one too, so its answer covers both.
        val next = open.getOrNull(open.indexOf(task) + 1)
        if (next != null) {
          next.requests.addAll(0, task.requests)
          open -= task
        } else if (sending == 0) finish(listOf(task), look)
        continue
      }
      // Requests that steered the same turn can be folded into one turn. They then end one after another, with one answer.
      val folded = tasks.drop(index + 1).filter { it in open && it.steered != null && it.steered == task.steered }
      if (folded.any { seen[it]?.ended != true } && !task.waitedForFolded) {
        task.waitedForFolded = true
        continue
      }
      finish(listOf(task) + folded.filter { seen[it] == look }, look)
    }
    val (running, waiting) = tasks.filter { it in open && seen[it]?.ended == false }.partition { seen[it]?.state == "running" }
    if (running.isNotEmpty() || waiting.isNotEmpty()) for ((key, question) in questions) if (asked.add(key)) {
      // The question can belong to a turn of an earlier session or of the chat. It holds back the tasks behind it all the same.
      emit("The background agent is waiting for the user in " + (if (running.isNotEmpty()) "this task: ${quoted(running.flatMap(Task::requests))}."
        else "an earlier task, and this one cannot start before that: ${quoted(waiting.flatMap(Task::requests))}.") +
        (if (question.isEmpty()) "" else " It asks: \"$question\"") +
        " Only the user can answer, in the chat \"$shownTitle\". A new task does not answer it and waits until then.", final = false)
    }
  }

  private fun finish(tasks: List<Task>, look: Look) {
    open -= tasks.toSet()
    val requests = quoted(tasks.flatMap(Task::requests))
    val answer = shorten(look.answer, MAX_ANSWER)
    emit(when {
      look.redirected -> "The user redirected this task in the chat \"$shownTitle\": $requests. Its answer will be there."
      look.state == "completed" && answer.isEmpty() ->
        "The background agent finished this task without a written answer: $requests. The user can look at the chat \"$shownTitle\"."
      look.state == "completed" -> "The background agent finished this task: $requests.\nAnswer: $answer" +
        if (answer.length < look.answer.length) "\n(Shortened. The full answer is in the chat \"$shownTitle\".)" else ""
      look.state == "needs_user" -> "The background agent stopped this task because it needs the user: $requests. ${plain(look.message)}"
      look.state == "cancelled" -> "This background task was stopped before it finished: $requests."
      else -> "The background agent could not finish this task: $requests. ${plain(look.message)}"
    }, final = true)
  }

  /** Null when it could not be read now. */
  private fun read(task: Task): Look? = try {
    val detail = call("readTaskDetail", JSONObject().put("taskId", task.id))
    val look = Look(detail.optString("state"), detail.optString("message"))
    if (look.state == "completed" && !look.redirected) look.copy(answer = plain(answer(task))) else look
  } catch (failure: Exception) {
    if ((failure as? GatewayException)?.code == "TASK_NOT_FOUND") Look("failed", "Its record is gone.") else null
  }

  /** The exact answer of this one task: the conversation's latest reply may belong to another. */
  private fun answer(task: Task): String = try {
    call("manageAssistant", JSONObject().put("operation", "taskFiles/read").put("threadId", task.thread)
      .put("taskId", task.id).put("path", "result.txt")).optString("text")
  } catch (failure: GatewayException) {
    if (failure.code == "FILE_NOT_FOUND" || failure.code == "FILE_TOO_LARGE") "" else throw failure
  }

  /** Open questions and approvals of [thread] by key. They are only reported, never answered. */
  private fun questions(thread: String): Map<String, String> = try {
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
    private val turnstile = Mutex()
    const val MAX_PROMPT = 8_000
    const val MAX_ANSWER = 1_500
    private const val MAX_SENDING = 8
    private const val MAX_UNFINISHED = 5
    private const val POLL_MS = 2_000L
    private const val BUSY_RETRY_MS = 300L
    private const val BUSY_LIMIT_MS = 30_000L
    private val RECOVERY_MS = longArrayOf(500, 1_000, 2_000, 4_000, 8_000)
    private const val REDIRECTED = "Redirected by your newer message"
    private val GONE = setOf("THREAD_UNAVAILABLE", "SOURCE_THREAD_NOT_FOUND")
    /** Nothing was published. THREAD_QUEUED: the previous request's turn is about to start and can then be steered. */
    private val TRANSIENT = setOf("THREAD_BUSY", "THREAD_QUEUED", "TURN_CHANGED", "DELIVERY_INTERRUPTED", "BUSY",
      "RUNTIME_UNAVAILABLE", "GATEWAY_UNAVAILABLE")

    /** No ask_user: an open question holds back every steer, so a spoken answer would not get through. */
    private const val NOTE = "I said this by voice in my live screen session. Earlier messages here are context. " +
      "I am using the main screen right now: work in the background on this phone and do not take over the main display. " +
      "If this message interrupted your work, finish that too unless I just changed or cancelled it. " +
      "Your last message is read aloud to me: make it a short spoken answer in my language, in plain sentences, " +
      "without Markdown, lists, links or cards. If you need an answer from me, do not use ask_user: end with that question, " +
      "and my next message answers it."

    private fun title(context: Context) =
      if (context.resources.configuration.locales[0].language == "zh") "Taku Live 语音任务" else "Taku Live voice tasks"

    private fun newId() = UUID.randomUUID().toString()

    /** The user's words come first: the chat list previews the start of the message. */
    internal fun frame(request: String, unfinished: List<String>): String = buildString {
      append("[Taku Live] ").append(request).append("\n\n(").append(NOTE)
      // agy may have been stopped before it read these.
      if (unfinished.isNotEmpty()) append(" Not finished yet when I said this: ")
        .append(quoted(unfinished.takeLast(MAX_UNFINISHED), 400)).append(". Skip what you already answered above.")
      append(')')
    }

    private fun quoted(requests: List<String>, max: Int = 80): String = requests.joinToString("; ") { request ->
      val line = request.replace(Regex("\\s+"), " ")
      "\"" + (if (line.length <= max) line else line.take(max - 1).dropLastWhile(Char::isHighSurrogate) + "…") + "\""
    }

    /** Text to be read aloud, without Markdown. It can quote web pages, so it must not carry a local `@ff` command. */
    internal fun plain(text: String): String = text
      .filter { it == '\n' || it == '\t' || !it.isISOControl() && it.category != CharCategory.FORMAT }
      .replace(Regex("@(?=ff)", RegexOption.IGNORE_CASE), "")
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
