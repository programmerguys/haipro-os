package org.agentos.agent.home.assistant

import android.content.Context
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.agentos.agent.home.assistant.TakuLiveConversation.Companion.plain
import org.agentos.agent.home.assistant.TakuLiveConversation.Companion.quoted
import org.agentos.agent.home.assistant.TakuLiveConversation.Companion.shorten
import org.agentos.agent.home.assistant.TakuLiveConversation.Look
import org.agentos.agent.home.assistant.TakuLiveConversation.Refused
import org.agentos.agent.home.assistant.TakuLiveTask.State
import org.agentos.agent.home.assistant.TakuLiveTask.Worker
import org.agentos.agent.home.island.TakuLiveTaskIsland
import org.agentos.agent.live.skydive.TaskRoute
import org.json.JSONObject
import java.util.UUID

/**
 * `@taku task` in one voice session: hands what the user said to whoever is asked to do it and reports the answer.
 *
 * Ordinary work goes to one standing agy conversation on this phone, work on a background screen to a second one, so
 * that a long search in an app does not hold up the rest. Codex runs on a computer of the user ([TakuLiveCodex]).
 *
 * [close] ends the reports to the model. The task itself goes on, and [TakuLiveTaskDesk] follows it for the island to
 * its end, whatever sessions come and go meanwhile. Main thread only, callbacks included.
 */
internal class TakuLiveTasks internal constructor(
  private val desk: TakuLiveTaskDesk,
  private var onUpdate: ((Update) -> Unit)?,
) {
  constructor(context: Context, onUpdate: (Update) -> Unit) : this(TakuLiveTaskDesk.of(context), onUpdate)

  /** [final]: nothing more follows for the requests the text names. */
  data class Update(val text: String, val final: Boolean)

  val listening get() = onUpdate != null

  /** Null when the request was accepted for delivery, else why not. Whatever happens next arrives as an [Update]. */
  fun send(prompt: String, route: TaskRoute = TaskRoute.PHONE): String? {
    val request = prompt.trim()
    when {
      !listening -> return "The link to the background agent is closed."
      request.isEmpty() -> return "The task is empty."
      request.length > MAX_PROMPT -> return "The task is longer than $MAX_PROMPT characters."
      desk.sending >= MAX_SENDING -> return "Earlier tasks are still on their way to the background agent. Try again in a moment."
    }
    desk.send(request, route, this)
    return null
  }

  /** Stops the reports. Accepted work goes on; its answers stay in the conversation. */
  fun close() {
    onUpdate = null
  }

  fun tell(update: Update) {
    onUpdate?.invoke(update)
  }

  companion object {
    const val MAX_PROMPT = 8_000
    const val MAX_ANSWER = 1_500
    private const val MAX_SENDING = 8
  }
}

/** One request of the user, from the command to its end. */
internal class TakuLiveRequest(
  val text: String,
  private val session: TakuLiveTasks,
  worker: Worker,
  startedAt: Long,
  private val view: TakuLiveTask.View,
) {
  var live = TakuLiveTask(UUID.randomUUID().toString(), worker, text, State.SENDING, startedAt)
    private set

  init { view.show(live) }

  val listening get() = session.listening

  /** An ended task stays ended. */
  fun show(change: TakuLiveTask.() -> TakuLiveTask) {
    val next = live.change()
    if (live.state.ended || next == live) return
    live = next
    view.show(next)
  }

  companion object {
    /** Reports once to every session that asked for one of [requests] and is still open. */
    fun tell(requests: List<TakuLiveRequest>, text: String, final: Boolean) =
      requests.map { it.session }.distinct().forEach { it.tell(TakuLiveTasks.Update(text, final)) }
  }
}

/** Everything under way, for the whole process: voice sessions end sooner than their tasks. Main thread only. */
internal class TakuLiveTaskDesk(
  call: (String, JSONObject) -> JSONObject,
  saved: (TaskRoute) -> TakuLiveConversation.Saved,
  private val view: TakuLiveTask.View,
  main: CoroutineDispatcher,
  worker: CoroutineDispatcher,
  private val clock: () -> Long,
  chinese: Boolean,
) {
  private val scope = CoroutineScope(SupervisorJob() + main)

  private val phone = TakuLiveLine(
    TakuLiveConversation(call, saved(TaskRoute.PHONE), if (chinese) "Taku Live 语音任务" else "Taku Live voice tasks"),
    Worker.TAKU, PHONE_NOTE, scope, worker, clock)

  private val screen = TakuLiveLine(
    TakuLiveConversation(call, saved(TaskRoute.SCREEN), if (chinese) "Taku Live 后台屏" else "Taku Live background screen"),
    Worker.SCREEN, SCREEN_NOTE, scope, worker, clock, TakuLiveScreens(call))

  private val codex = TakuLiveCodex(call,
    TakuLiveConversation(call, saved(TaskRoute.CODEX), if (chinese) "Taku Live 派给 Codex" else "Taku Live to Codex"),
    scope, worker, clock, chinese, otherwise = phone::send)

  val sending get() = phone.sending + screen.sending + codex.sending

  fun send(text: String, route: TaskRoute, session: TakuLiveTasks) {
    val worker = when (route) {
      TaskRoute.PHONE -> Worker.TAKU
      TaskRoute.SCREEN -> Worker.SCREEN
      TaskRoute.CODEX -> Worker.CODEX
    }
    val request = TakuLiveRequest(text, session, worker, clock(), view)
    when (route) {
      TaskRoute.PHONE -> phone.send(request)
      TaskRoute.SCREEN -> screen.send(request)
      TaskRoute.CODEX -> codex.send(request)
    }
  }

  private class PreferenceConversation(context: Context, private val key: String) : TakuLiveConversation.Saved {
    private val store = context.getSharedPreferences("skydive-tasks", Context.MODE_PRIVATE)
    override var id: String?
      get() = store.getString(key, null)
      set(value) { store.edit().putString(key, value).commit() }
  }

  companion object {
    private var shared: TakuLiveTaskDesk? = null

    fun of(context: Context): TakuLiveTaskDesk = shared ?: context.applicationContext.let { app ->
      TakuLiveTaskDesk(
        { action, params -> AgentGateway(app.contentResolver).call(action, params) },
        { route -> PreferenceConversation(app, if (route == TaskRoute.PHONE) "conversation" else "conversation-${route.name.lowercase()}") },
        TakuLiveTaskIsland.of(app), Dispatchers.Main, Dispatchers.IO, System::currentTimeMillis,
        app.resources.configuration.locales[0].language == "zh",
      )
    }.also { shared = it }

    /** No ask_user: an open question holds back every steer, so a spoken answer would not get through. */
    private const val SPOKEN = "Your last message is read aloud to me: make it a short spoken answer in my language, in plain sentences, " +
      "without Markdown, lists, links or cards. If you need an answer from me, do not use ask_user: end with that question, " +
      "and my next message answers it. Only if you could not do what I asked, begin that message with the word " +
      TakuLiveConversation.NOT_DONE + " and then say why."

    private const val VOICE = "I said this by voice in my live screen session. Earlier messages here are context. "
    private const val FINISH = "If this message interrupted your work, finish that too unless I just changed or cancelled it. "

    const val PHONE_NOTE = VOICE +
      "I am using the main screen right now: work in the background on this phone and do not take over the main display. " +
      FINISH + SPOKEN

    /** An app that was used after open_app closes with the turn, except when hand_over_screen is the last call. */
    const val SCREEN_NOTE = VOICE +
      "Do it in an app on your own background screen: find the app with apps, get it with request_apps, start it with open_app " +
      "(or open_url in a browser) and check every step with observe_background. I keep using the main screen: never open, start " +
      "or show anything there, not with a shell command either, and do not call show_background. If background work is off, no " +
      "screen is free or I am using that app myself, do not switch to the main screen but tell me so. Read, search and compare " +
      "freely. Never book, order, pay, send or delete anything unless I asked for exactly that in this request, and then do " +
      "nothing beyond it. Finish on the page with the result and call " +
      "hand_over_screen last, so that it stays open for me to look at; do not release the app. " +
      FINISH + SPOKEN + " Give the result first."
  }
}

/** The tasks of one standing conversation, from their delivery to their answers. */
internal class TakuLiveLine(
  private val conversation: TakuLiveConversation,
  private val who: Worker,
  private val note: String,
  private val scope: CoroutineScope,
  private val worker: CoroutineDispatcher,
  private val clock: () -> Long,
  private val screens: TakuLiveScreens? = null,
) {
  private class Task(val sent: TakuLiveConversation.Delivered, request: TakuLiveRequest) {
    /** What its answer covers, oldest first: its own request, after those whose turn yielded to it. */
    val requests = mutableListOf(request)
    var waitedForFolded = false
  }

  /** One at a time: requests keep their order, and only one creates the conversation. */
  private val turnstile = Mutex()
  private val open = ArrayList<Task>()
  private val asked = HashSet<String>()
  private var following: Job? = null
  var sending = 0
    private set

  fun send(request: TakuLiveRequest) {
    sending++
    request.show { copy(worker = who, state = State.SENDING, where = null, step = null) }
    scope.launch {
      turnstile.withLock {
        val unfinished = open.flatMap(Task::requests).map(TakuLiveRequest::text)
        try {
          val sent = withContext(worker) {
            screens?.refusal()?.let { throw Refused(it) }
            conversation.deliver(frame(request.text, note, unfinished))
          }
          open += Task(sent, request)
          asked.clear() // A question that is still open holds this task back too: say so once more.
          request.show { copy(state = State.RUNNING, threadId = sent.thread) }
          follow()
        } catch (refused: Refused) {
          request.show { copy(state = State.FAILED, result = refused.reason) }
          tell(listOf(request), "The background agent did not start this task: ${quoted(listOf(request.text))}. ${refused.reason}", final = true)
        } finally {
          sending--
        }
      }
    }
  }

  private fun tell(requests: List<TakuLiveRequest>, text: String, final: Boolean) = TakuLiveRequest.tell(requests, text, final)

  private fun follow() {
    if (following?.isActive == true) return
    following = scope.launch {
      while (open.isNotEmpty()) {
        delay(if (open.any { task -> task.requests.any { it.listening } }) POLL_MS else QUIET_POLL_MS)
        look()
      }
    }
  }

  private suspend fun look() {
    val tasks = open.toList()
    val seen = HashMap<Task, Look>()
    var questions = emptyMap<String, String>()
    var app: String? = null
    withContext(worker) {
      for (task in tasks) conversation.read(task.sent)?.let { seen[task] = it }
      tasks.firstOrNull { seen[it]?.ended == false }?.let {
        questions = conversation.questions(it.sent.thread)
        app = screens?.app(it.sent.thread)
      }
    }
    for ((index, task) in tasks.withIndex()) {
      if (task !in open) continue
      val look = seen[task]
      if (look?.ended != true) {
        if (clock() - task.requests.last().live.startedAt > FOLLOW_MS) finish(listOf(task), Look("failed", "It took too long to wait for."))
        continue
      }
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
      val folded = tasks.drop(index + 1).filter { it in open && it.sent.steered != null && it.sent.steered == task.sent.steered }
      if (folded.any { seen[it]?.ended != true } && !task.waitedForFolded) {
        task.waitedForFolded = true
        continue
      }
      finish(listOf(task) + folded.filter { seen[it] == look }, look)
    }
    val (running, waiting) = tasks.filter { it in open && seen[it]?.ended == false }.partition { seen[it]?.state == "running" }
    for (request in (running + waiting).flatMap(Task::requests)) request.show {
      if (questions.isEmpty()) copy(state = State.RUNNING, step = app)
      else copy(state = State.NEEDS_USER, step = questions.values.first().ifEmpty { null })
    }
    if (running.isNotEmpty() || waiting.isNotEmpty()) for ((key, question) in questions) if (asked.add(key)) {
      // The question can belong to a turn of an earlier session or of the chat. It holds back the tasks behind it all the same.
      val held = (running.ifEmpty { waiting }).flatMap(Task::requests)
      tell(held, "The background agent is waiting for the user in " + (if (running.isNotEmpty()) "this task: ${names(held)}."
        else "an earlier task, and this one cannot start before that: ${names(held)}.") +
        (if (question.isEmpty()) "" else " It asks: \"$question\"") +
        " Only the user can answer, in the chat \"${conversation.shownTitle}\". A new task does not answer it and waits until then.", final = false)
    }
  }

  private fun names(requests: List<TakuLiveRequest>) = quoted(requests.map(TakuLiveRequest::text))

  private fun finish(tasks: List<Task>, look: Look) {
    open -= tasks.toSet()
    val requests = tasks.flatMap(Task::requests)
    val answer = shorten(look.answer, TakuLiveTasks.MAX_ANSWER)
    val (state, result) = when {
      look.redirected || look.state == "cancelled" -> State.STOPPED to null
      look.state == "completed" -> State.DONE to answer
      else -> State.FAILED to plain(look.message)
    }
    for (request in requests) request.show { copy(state = state, step = null, result = result?.ifEmpty { null }) }
    val chat = "the chat \"${conversation.shownTitle}\""
    val names = names(requests)
    tell(requests, when {
      look.redirected -> "The user redirected this task in $chat: $names. Its answer will be there."
      look.state == "completed" && answer.isEmpty() ->
        "The background agent finished this task without a written answer: $names. The user can look at $chat."
      look.state == "completed" -> "The background agent finished this task: $names.\nAnswer: $answer" +
        if (answer.length < look.answer.length) "\n(Shortened. The full answer is in $chat.)" else ""
      look.state == "needs_user" -> "The background agent stopped this task because it needs the user: $names. ${plain(look.message)}"
      look.state == "cancelled" -> "This background task was stopped before it finished: $names."
      else -> "The background agent could not finish this task: $names. ${plain(look.message)}"
    }, final = true)
  }

  companion object {
    private const val MAX_UNFINISHED = 5
    private const val POLL_MS = 2_000L
    /** No session listens any more, only the island. */
    private const val QUIET_POLL_MS = 5_000L
    /** Longer than any turn. */
    const val FOLLOW_MS = 6 * 3_600_000L

    /** The user's words come first: the chat list previews the start of the message. */
    internal fun frame(request: String, note: String, unfinished: List<String>): String = buildString {
      append("[Taku Live] ").append(request).append("\n\n(").append(note)
      // agy may have been stopped before it read these.
      if (unfinished.isNotEmpty()) append(" Not finished yet when I said this: ")
        .append(quoted(unfinished.takeLast(MAX_UNFINISHED), 400)).append(". Skip what you already answered above.")
      append(')')
    }
  }
}

/** What the phone says about the agent's background screens. Blocking: call it on a worker. */
internal class TakuLiveScreens(private val call: (String, JSONObject) -> JSONObject) {
  /** Why no background screen can be used now. Null also when that is not known: the agent will find out. */
  fun refusal(): String? = try {
    val off = call("workspaces/list", JSONObject()).optJSONObject("policy")?.opt("allowBackground") == false
    if (off) "Background work in apps is turned off on this phone. The user can turn it on in Taku AI's settings for background screens." else null
  } catch (_: Exception) { null }

  /** The app that the agent of [thread] has open. */
  fun app(thread: String): String? = try {
    val screens = call("workspaces/list", JSONObject().put("threadId", thread)).optJSONArray("screens")
    (0 until (screens?.length() ?: 0)).mapNotNull { screens?.optJSONObject(it) }.firstOrNull { it.optString("threadId") == thread }
      ?.let { row -> row.optString("appLabel").takeIf { it.isNotBlank() && it != row.optString("packageName") } }
  } catch (_: Exception) { null }
}
