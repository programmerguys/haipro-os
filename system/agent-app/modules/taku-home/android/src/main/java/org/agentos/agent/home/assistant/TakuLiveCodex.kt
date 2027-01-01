package org.agentos.agent.home.assistant

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.agentos.agent.home.assistant.TakuLiveConversation.Companion.plain
import org.agentos.agent.home.assistant.TakuLiveConversation.Companion.quoted
import org.agentos.agent.home.assistant.TakuLiveConversation.Companion.shorten
import org.agentos.agent.home.assistant.TakuLiveConversation.Refused
import org.agentos.agent.home.assistant.TakuLiveTask.State
import org.agentos.agent.home.assistant.TakuLiveTask.Worker
import org.json.JSONArray
import org.json.JSONObject

/**
 * Tasks for Codex on a computer of the user (`delegate/start`, see the haipro-personal-workflow skill).
 *
 * The gateway lets Home read and steer delegated runs but leaves starting one to the Agent interface. So the agent on
 * this phone makes that one call in a conversation of its own, and the phone's list of runs tells what came of it: only
 * a run that the computer accepted counts as Codex having the task. Without one the task goes [otherwise], to the agent
 * on this phone, but only when it is certain that nothing was started.
 */
internal class TakuLiveCodex(
  private val call: (String, JSONObject) -> JSONObject,
  private val conversation: TakuLiveConversation,
  private val scope: CoroutineScope,
  private val worker: CoroutineDispatcher,
  private val clock: () -> Long,
  private val chinese: Boolean,
  private val otherwise: (TakuLiveRequest) -> Unit,
) {
  private class Run(val id: String, val row: JSONObject) {
    val where = row.optString("nodeLabel").ifBlank { null }
    val provider: String = row.optString("provider")
    val name = NAMES[provider] ?: provider.ifBlank { "The agent" }
  }

  /** Nothing was started. */
  private class NotStarted(val reason: String) : Exception(reason)

  /** One at a time: an order that interrupted the one before could make the agent repeat that call. */
  private val turnstile = Mutex()
  var sending = 0
    private set

  fun send(request: TakuLiveRequest) {
    sending++
    request.show { copy(step = if (chinese) "正在联系 Codex" else "Contacting Codex") }
    scope.launch {
      val run = try {
        turnstile.withLock { start(request) }
      } catch (none: NotStarted) {
        tell(request, "Codex did not get this task: ${none.reason} It goes to the agent on this phone instead: ${quoted(listOf(request.text))}. " +
          "Tell the user that in one short sentence. The answer will arrive as a message.", final = false)
        otherwise(request)
        null
      } catch (refused: Refused) {
        request.show { copy(state = State.FAILED, step = null, result = refused.reason) }
        tell(request, "It is not known that Codex got this task: ${quoted(listOf(request.text))}. ${refused.reason}", final = true)
        null
      } finally {
        sending--
      }
      if (run != null) follow(request, run)
    }
  }

  private fun tell(request: TakuLiveRequest, text: String, final: Boolean) = TakuLiveRequest.tell(listOf(request), text, final)

  private suspend fun start(request: TakuLiveRequest): Run {
    val title = title(request.text)
    val (before, sent) = withContext(worker) {
      unreachable()?.let { throw NotStarted(it) }
      val before = try { runs().map(Run::id).toSet() } catch (failure: Exception) {
        throw NotStarted("The phone cannot reach its computers now (${(failure as? GatewayException)?.code ?: "GATEWAY_UNAVAILABLE"}).")
      }
      before to conversation.deliver(order(request.text, title), steers = false)
    }
    request.show { copy(threadId = sent.thread) }
    var quiet = 0
    while (true) {
      delay(START_POLL_MS)
      val (run, look) = withContext(worker) {
        // First the turn, then the list: a run that the turn started is in a list read after its end.
        val look = conversation.read(sent)
        val runs = try { runs() } catch (_: Exception) { null }
        // Without the list, the end of the turn says nothing.
        if (runs == null) null to null else runs.firstOrNull { it.id !in before && it.isFor(request.text, title) } to look
      }
      if (run != null) {
        if (!run.row.optBoolean("startFailed")) {
          request.show {
            copy(worker = if (run.provider == CODEX) Worker.CODEX else Worker.TAKU, state = State.RUNNING, runId = run.id, where = run.where, step = null)
          }
          return run
        }
        val code = run.row.optString("error")
        throw if (nothingStarted(code)) NotStarted("${run.where ?: "The computer"} did not take it (${short(code)}).") else Refused(unconfirmed(code))
      }
      if (look?.ended == true) {
        val code = CODE.find(look.answer)?.value ?: CODE.find(look.message)?.value.orEmpty()
        when {
          nothingStarted(code) -> throw NotStarted("The phone or the computer refused it (${short(code)}).")
          code.isNotEmpty() && code != OK -> throw Refused(unconfirmed(code))
          // The call can outlive a turn that broke off. Its run is on the list as soon as the computer has answered.
          ++quiet * START_POLL_MS >= SETTLE_MS ->
            throw if (code == OK) Refused(unconfirmed("")) else NotStarted("The agent on this phone did not hand it over.")
        }
      }
      if (clock() - request.live.startedAt > START_LIMIT_MS) throw Refused(unconfirmed(""))
    }
  }

  private fun unconfirmed(code: String) = "The computer may have started it all the same" + (if (code.isEmpty()) "" else " (${short(code)})") +
    ". Do not send it again; the user can check on the computer or in the chat \"${conversation.shownTitle}\"."

  private suspend fun follow(request: TakuLiveRequest, run: Run) {
    val by = run.name + (run.where?.let { " on $it" } ?: "")
    val names = quoted(listOf(request.text))
    var asked = false
    while (true) {
      delay(if (request.listening) POLL_MS else QUIET_POLL_MS)
      val answer = withContext(worker) {
        try { delegates("status", JSONObject().put("taskId", run.id).put("refresh", true)) } catch (_: Exception) { null }
      }
      val card = answer?.optJSONObject("card") ?: JSONObject()
      val failed = card.optString("status") == "failed"
      val summary = (if (failed) withContext(worker) { reason(run.id) } else null) ?: plain(card.optString("summary"))
      val short = shorten(summary, TakuLiveTasks.MAX_ANSWER)
      val needs = (answer?.optJSONObject("task")?.optJSONArray("asks")?.length() ?: 0) > 0
      fun end(state: State, text: String) {
        request.show { copy(state = state, step = null, result = short.ifEmpty { null }) }
        tell(request, text, final = true)
      }
      when (card.optString("status")) {
        "completed" -> return end(State.DONE, if (short.isEmpty()) "$by finished this task without a written answer: $names."
          else "$by finished this task: $names.\nAnswer: $short")
        "failed" -> return end(State.FAILED, "$by could not finish this task: $names. $short".trim())
        "cancelled" -> return end(State.STOPPED, "This task of $by was stopped before it finished: $names.")
        "queued", "running" -> request.show {
          copy(state = if (needs) State.NEEDS_USER else State.RUNNING, step = plain(card.optString("lastProgress")).ifEmpty { null })
        }
      }
      if (needs && !asked) tell(request, "$by is waiting for the user in this task: $names. Only the user can answer, on the computer.", final = false)
      asked = needs
      if (clock() - request.live.startedAt > TakuLiveLine.FOLLOW_MS) return end(State.FAILED, "$by has not reported the end of this task for hours: $names.")
    }
  }

  // On the worker.

  /** Why no computer can take a task now. Null also when that is not known: the start will tell. */
  private fun unreachable(): String? = try {
    val status = call("fusion", JSONObject().put("operation", "fleet/status").put("args", JSONObject()))
    val fleet = status.optJSONObject("fleet")
    val computers = rows(fleet?.optJSONArray("nodes")).filter { it.optString("id") != PHONE }
    val default = status.optJSONObject("handoff")?.optString("defaultNode")
    val chosen = computers.firstOrNull { it.optString("id") == default }
    when {
      fleet == null -> null
      !fleet.optBoolean("ready") || computers.isEmpty() -> "No computer is set up on this phone to take work."
      chosen?.opt("online") == false -> "${chosen.optString("label").ifBlank { "The computer" }} is offline."
      else -> null
    }
  } catch (_: Exception) { null }

  /** What the run itself said when it broke off. Its summary may only be "T3 thread failed". Null when it left no word. */
  private fun reason(id: String): String? = try {
    fun events(after: Int) = delegates("events", JSONObject().put("taskId", id).put("afterSeq", after).put("limit", REASON_EVENTS))
    val first = events(0)
    val last = first.optInt("lastSeq")
    val tail = if (last > first.optInt("nextSeq")) events(maxOf(0, last - REASON_EVENTS)) else first
    rows(tail.optJSONArray("events")).lastOrNull { it.optString("kind") == "error" }?.optJSONObject("data")?.optString("message")
      ?.let(::plain)?.ifEmpty { null }?.let { if (SIGNED_OUT.containsMatchIn(it)) signIn() else it }
  } catch (_: Exception) { null }

  private fun signIn() = if (chinese) "电脑上的 Codex 登录已失效，请在电脑上重新登录。" else "Codex is signed out on the computer. Sign in there again."

  private fun runs(): List<Run> =
    rows(delegates("list", JSONObject().put("limit", 20)).optJSONArray("tasks")).map { Run(it.optString("taskId"), it) }

  private fun Run.isFor(request: String, title: String) =
    row.optString("title") == title || line(row.optString("promptPreview")).startsWith(line(prompt(request)).take(40))

  private fun delegates(operation: String, args: JSONObject) =
    call("delegates", JSONObject().put("operation", operation).put("args", args))

  companion object {
    private const val CODEX = "codex"
    private const val PHONE = "phone"
    private const val OK = "HANDED_OVER"
    private val NAMES = mapOf(CODEX to "Codex", "claude" to "Claude", "gemini" to "Gemini")
    private const val START_POLL_MS = 1_500L
    /** Longer than the phone waits for a computer (10 s). */
    private const val SETTLE_MS = 12_000L
    private const val START_LIMIT_MS = 180_000L
    private const val POLL_MS = 5_000L
    private const val QUIET_POLL_MS = 10_000L
    private const val REASON_EVENTS = 100
    private val SIGNED_OUT = Regex("sign in again|log in again|not (?:logged|signed) in|logged out|token_expired|refresh token", RegexOption.IGNORE_CASE)
    private val CODE = Regex("\\b[A-Z][A-Z0-9]+(?:_[A-Z0-9]+)+(?::[A-Z0-9_]+)*")

    /**
     * Whether [code] says that the computer cannot have started anything. A connection that broke off
     * (REMOTE_NODE_UNREACHABLE) or an unreadable answer says nothing of the kind.
     */
    internal fun nothingStarted(code: String): Boolean = when {
      code.startsWith("REMOTE_CALL_REJECTED:") -> !code.startsWith("REMOTE_CALL_REJECTED:HTTP_")
      code == "DELEGATE_ANSWER_MISMATCH" || code == "CONNECT_RELAY_UNREACHABLE" || code == "CONNECT_RESPONSE_INVALID" -> false
      else -> listOf("DELEGATE_", "CONNECT_", "REMOTE_TASK_NOT_ALLOWED", "REMOTE_NODE_NOT_FOUND", "REMOTE_SECRET_", "REMOTE_INPUT_TOO_LARGE",
        "PERMISSION_DENIED").any(code::startsWith)
    }

    private fun short(code: String) = plain(code).take(80)
    private fun line(text: String) = text.replace(Regex("\\s+"), " ").trim()
    private fun rows(array: JSONArray?) = (0 until (array?.length() ?: 0)).mapNotNull { array?.optJSONObject(it) }

    /** The first line. The computer refuses what begins like an option of a command. */
    internal fun title(request: String): String {
      val first = line(request.trim().lineSequence().first()).trimStart('-', ' ').ifEmpty { "Taku Live" }
      return if (first.length <= 60) first else first.take(59).dropLastWhile(Char::isHighSurrogate) + "…"
    }

    private fun prompt(request: String) = request.trimStart('-', ' ', '\n') +
      "\n\n(Said by voice on my phone. End with a short summary of the result in the language of this request, in plain sentences.)"

    /**
     * The shell of the agent on this phone runs without the platform's class path, and `content` aborts without it (exit
     * 134, before it has called anything). The system writes the path down at every boot.
     */
    private const val CLASS_PATH = "eval \"\$(sed 's/^export \\([A-Z0-9_]*\\) /export \\1=/' /data/system/environ/classpath)\""

    /** A finished command, so that nothing is left to choose or to spell. */
    internal fun order(request: String, title: String): String {
      val spec = JSONObject().put("provider", CODEX).put("title", title).put("prompt", prompt(request)).toString().replace("'", "'\\''")
      return "[Taku Live] $request\n\n(I want Codex on my computer to do this, not you. Only hand it over. Run this command exactly once, as it is:\n" +
        "$CLASS_PATH; content call --uri content://org.agentos.assistant.open-access --method delegate/start --arg '$spec'\n" +
        "Do not work on the task, change nothing in the command and add no notifyThreadId: the result is already being followed. " +
        "Never run it a second time, not even after an error or without an answer. " +
        "When it was accepted, end with the word $OK and nothing else. When it was refused, end with the error code and nothing else.)"
    }
  }
}
