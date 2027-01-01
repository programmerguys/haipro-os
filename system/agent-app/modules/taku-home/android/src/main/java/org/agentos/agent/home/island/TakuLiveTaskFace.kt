package org.agentos.agent.home.island

import android.content.Context
import org.agentos.agent.home.R
import org.agentos.agent.home.assistant.TakuLiveTask
import org.agentos.agent.home.assistant.TakuLiveTask.State
import org.agentos.agent.home.assistant.TakuLiveTask.Worker
import org.json.JSONObject

/** What the island says about a task: the same words on the card, in the capsule and in the notification. */
internal data class TakuLiveTaskFace(
  val worker: Worker,
  val sign: Sign,
  val title: String,
  /** The machine, when it is not this phone. */
  val place: String?,
  /** The request, then what the worker reports. */
  val line: String,
  val pill: String,
) {
  /** What nine dots draw on the right of the card. */
  enum class Sign { WORKING, ASKS, DONE, FAILED, STOPPED }

  /** An answer and a reason may take a second line. The request is the user's own sentence and needs only one. */
  val lines get() = if (sign == Sign.WORKING || sign == Sign.STOPPED) 1 else 2

  companion object {
    /**
     * [accepted]: the worker has taken the task, so nothing says "sent" before. [settled]: the user has seen that it was
     * sent, so from now on it is at work.
     */
    fun of(context: Context, task: TakuLiveTask, accepted: Boolean, settled: Boolean): TakuLiveTaskFace {
      val worker = when (task.worker) {
        Worker.CODEX -> context.getString(R.string.taku_task_codex)
        else -> context.getString(R.string.taku_task_taku)
      }
      val request = plain(task.request)
      return TakuLiveTaskFace(
        task.worker, sign(task.state),
        context.getString(title(task, accepted, settled), worker),
        task.where?.trim()?.takeIf { it.isNotEmpty() && task.worker != Worker.SCREEN },
        when (task.state) {
          State.SENDING, State.STOPPED -> request
          // Right after the command the user wants to see that the right thing was sent.
          State.RUNNING -> task.step?.takeIf { settled }?.let(::plain).orEmpty().ifEmpty { request }
          State.NEEDS_USER -> (task.step ?: task.result)?.let(::plain).orEmpty().ifEmpty { request }
          State.DONE, State.FAILED -> task.result?.let(::plain).orEmpty().ifEmpty { request }
        },
        pill(task, accepted)?.let(context::getString).orEmpty(),
      )
    }

    fun sign(state: State) = when (state) {
      State.SENDING, State.RUNNING -> Sign.WORKING
      State.NEEDS_USER -> Sign.ASKS
      State.DONE -> Sign.DONE
      State.FAILED -> Sign.FAILED
      State.STOPPED -> Sign.STOPPED
    }

    fun title(task: TakuLiveTask, accepted: Boolean, settled: Boolean): Int {
      val screen = task.worker == Worker.SCREEN
      return when (task.state) {
        State.SENDING -> if (screen) R.string.taku_task_screen_sending else R.string.taku_task_sending
        State.RUNNING -> if (screen) R.string.taku_task_screen_working else if (settled) R.string.taku_task_working else R.string.taku_task_sent
        State.NEEDS_USER -> if (screen) R.string.taku_task_screen_asks else R.string.taku_task_asks
        State.DONE -> if (screen) R.string.taku_task_screen_done else R.string.taku_task_done
        State.FAILED -> when {
          accepted -> if (screen) R.string.taku_task_screen_failed else R.string.taku_task_failed
          else -> if (screen) R.string.taku_task_screen_unsent else R.string.taku_task_unsent
        }
        State.STOPPED -> if (screen) R.string.taku_task_screen_stopped else R.string.taku_task_stopped
      }
    }

    /** Null while it works: then the dots say so. */
    fun pill(task: TakuLiveTask, accepted: Boolean): Int? = when (task.state) {
      State.SENDING, State.RUNNING -> R.string.taku_task_pill_screen.takeIf { task.worker == Worker.SCREEN }
      State.NEEDS_USER -> R.string.taku_task_pill_asks
      State.DONE -> R.string.taku_task_pill_done
      State.FAILED -> if (accepted) R.string.taku_task_pill_failed else R.string.taku_task_pill_unsent
      State.STOPPED -> R.string.taku_task_pill_stopped
    }

    /** Agents answer in Markdown and in paragraphs. The card has room for a sentence. */
    fun plain(text: String): String {
      val words = text.lineSequence()
        .map { it.replace(MARKS, "").replace(LINK, "$1").replace(EMPHASIS, "").trim() }
        .filter { it.isNotEmpty() && !it.startsWith("---") }
        .joinToString(" ").replace(SPACES, " ").trim()
      val end = if (words.codePointCount(0, words.length) <= MOST) words.length else words.offsetByCodePoints(0, MOST)
      return words.substring(0, end).removeSuffix("。").let { if (it.endsWith("..")) it else it.removeSuffix(".") }
    }

    private val MARKS = Regex("^\\s*(#{1,6}\\s+|[-*+]\\s+|>\\s*|```.*)")
    private val LINK = Regex("!?\\[([^\\]]*)]\\([^)]*\\)")
    private val EMPHASIS = Regex("\\*\\*|__|`")
    private val SPACES = Regex("\\s+")
    private const val MOST = 160
  }
}

/** Where a sentence that is too long for its line ends or breaks. [measure] gives the width of a text. */
internal object TakuLiveTaskLines {
  /** Cut at a pause rather than in the middle of a word, unless that gives away too much of the [room]. Otherwise the caller cuts it. */
  fun one(text: String, room: Float, measure: (String) -> Float): String {
    if (measure(text) <= room) return text
    val pause = pauses(text).map { it - 1 }.lastOrNull { measure(text.substring(0, it) + "…") <= room } ?: return text
    return if (measure(text.substring(0, pause)) >= room * .6f) text.substring(0, pause) + "…" else text
  }

  /** Broken after the pause nearest to the middle, when both halves then fit. */
  fun two(text: String, room: Float, measure: (String) -> Float): String {
    if (measure(text) <= room) return text
    val at = pauses(text).filter { measure(text.substring(0, it).trim()) <= room && measure(text.substring(it).trim()) <= room }
      .minByOrNull { kotlin.math.abs(it - text.length / 2) } ?: return text
    return text.substring(0, at).trim() + "\n" + text.substring(at).trim()
  }

  /** After each pause. A Latin one needs a space behind it, or it belongs to a time, a number or an address. */
  private fun pauses(text: String) = (1 until text.length).filter { text[it - 1] in "，。；、！？：" || text[it - 1] in ",;:.!?" && text[it] == ' ' }
}

/** The activity as SystemUI's validator takes it (`IslandPayload.java`). One field it does not know rejects all of it. */
internal object TakuLiveTaskPayload {
  const val OPEN = "open"
  const val MARK = "mark"
  const val HEIGHT_DP = 108
  const val SURFACE = "#1B1B1B"
  const val ORANGE = "#FF5A1F"
  const val GREEN = "#4ADE80"

  /** How this process finds its own card in SystemUI's answer. It stays the same, or the card would be attached anew. */
  fun token(id: String) = "live-task:" + id.filter { it.code in 33..126 }.take(200)

  /** [dots]: only Taku Agent may use Taku's own animation. */
  fun of(id: String, face: TakuLiveTaskFace, service: String, dots: Boolean): JSONObject {
    val mark = JSONObject().put("type", "icon").put("pic", MARK).put("contentDescription", short(face.title, 80))
    val working = JSONObject().put("type", "animation").put("name", "ai-working")
    val text = JSONObject().put("type", "text").put("text", short(face.pill, 16))
    if (face.sign != TakuLiveTaskFace.Sign.WORKING)
      text.put("emphasis", if (face.sign == TakuLiveTaskFace.Sign.DONE || face.sign == TakuLiveTaskFace.Sign.ASKS) "accent" else "muted")
    val compact = JSONObject().put("a", mark)
    when {
      // The mark of a screen says little at this size. Its name does, and the dots take the mark's place.
      face.sign == TakuLiveTaskFace.Sign.WORKING && face.pill.isNotEmpty() -> {
        if (dots) compact.put("a", working)
        compact.put("b", text)
      }
      face.sign == TakuLiveTaskFace.Sign.WORKING -> if (dots) compact.put("b", working)
      else -> compact.put("b", text)
    }
    // SystemUI shows its template until the card is there, for about a third of a second. Text would flash up in another
    // place than the card's. If the card never comes, the body says everything.
    val expanded = JSONObject().put("template", "basic").put("title", " ").put("body", face.title + "\n" + face.line)
      .put("pic", MARK).put("tapAction", OPEN)
      .put("accentColor", if (face.sign == TakuLiveTaskFace.Sign.DONE) GREEN else ORANGE).put("backgroundColor", SURFACE)
      .put("content", JSONObject().put("service", service).put("token", token(id)).put("layout", "card").put("heightDp", HEIGHT_DP))
    // It says itself when it is over. The limit is only for a process that died.
    return JSONObject().put("version", 2).put("timeoutS", 43_200).put("tap", "expand").put("compact", compact).put("expanded", expanded)
  }

  private fun short(text: String, most: Int) =
    if (text.codePointCount(0, text.length) <= most) text else text.substring(0, text.offsetByCodePoints(0, most - 1)) + "…"
}
