package org.agentos.agent.home.assistant

/** A task the user handed over by voice, from the command to its end. The island draws it, [TakuLiveTasks] follows it. */
internal data class TakuLiveTask(
  /** Ours: the same from the command to the end, whatever the worker calls it. */
  val id: String,
  val worker: Worker,
  /** What the user asked for, in the words that were handed over. */
  val request: String,
  val state: State,
  /** Wall clock. */
  val startedAt: Long,
  /** The conversation that holds the task and its answer. */
  val threadId: String? = null,
  /** The delegated run (`delegate/status`), when a computer works on it. Its own conversation is there, not in [threadId]. */
  val runId: String? = null,
  /** The machine that works on it, when it is not this phone. */
  val where: String? = null,
  /** What it is doing right now, only if the worker reported it. */
  val step: String? = null,
  /** The answer, or why there is none. */
  val result: String? = null,
) {
  /** Who really has the task, or is being asked while it is [State.SENDING]. Never what the request merely mentions. */
  enum class Worker { CODEX, TAKU, SCREEN }

  enum class State {
    /** Not accepted yet. */
    SENDING,
    RUNNING, NEEDS_USER, DONE, FAILED, STOPPED;

    val ended get() = this == DONE || this == FAILED || this == STOPPED
  }

  /** Main thread. */
  interface View {
    /** Called for every change, and once more with a state that has [State.ended]. */
    fun show(task: TakuLiveTask)
  }
}
