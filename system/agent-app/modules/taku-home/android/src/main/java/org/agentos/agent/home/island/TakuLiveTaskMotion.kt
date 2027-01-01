package org.agentos.agent.home.island

import org.agentos.agent.home.assistant.TakuLiveTask.State

/**
 * When the card of one task opens by itself, when it closes again, and when the task leaves the island. It decides, and
 * [TakuLiveTaskIsland] carries it out. All times are of the same clock.
 */
internal class TakuLiveTaskMotion {
  enum class Act { CLOSE, LEAVE }

  private var state: State? = null

  /** The worker has taken the task. */
  var accepted = false
    private set

  /** The user has seen that it was sent. */
  var settled = false
    private set

  var open = false
    private set
  private var openedAt = 0L
  private var until = 0L
  private var dismissed = false

  /** How long the news wants the card for. Zero without news. */
  private var news = 0L
  private var newsAt = 0L
  private var leaveAt: Long? = null

  fun state(next: State, now: Long) {
    val before = state
    if (next == before) return
    state = next
    val first = !accepted && next != State.SENDING && next != State.FAILED && next != State.STOPPED
    if (first) accepted = true
    when (next) {
      State.SENDING -> tell(SENDING_MS, now)
      State.RUNNING -> when {
        // It opened for the command. Give the good news long enough to be read, and no longer.
        open && first -> until = maxOf(openedAt + DISPATCH_MS, now + READ_MS)
        // Opening. It will show the good news from the start.
        first && news > 0 -> news = DISPATCH_MS
        first && !dismissed -> tell(DISPATCH_MS, now)
        open -> until = maxOf(until, now + READ_MS)
        else -> news = 0
      }
      State.NEEDS_USER -> tell(ASK_MS, now)
      State.DONE, State.FAILED -> tell(END_MS, now)
      State.STOPPED -> tell(STOPPED_MS, now)
    }
    leaveAt = if (next.ended) now + stays(next) else null
  }

  private fun tell(millis: Long, now: Long) {
    if (open) {
      until = maxOf(until, now + millis)
      return
    }
    news = millis
    newsAt = now
  }

  /** News that had to wait for another card too long is no news any more: the capsule has said it. */
  fun wantsCard(now: Long) = !open && news > 0 && now - newsAt <= STALE_MS

  /** The card is up, opened by us, or by the user, who wants to read. */
  fun opened(now: Long, byUser: Boolean) {
    open = true
    openedAt = now
    until = now + if (byUser) maxOf(news, USER_MS) else maxOf(news, READ_MS)
    if (byUser && accepted) settled = true
    news = 0
  }

  /** SystemUI will not open it now: on the lock screen, in landscape, under the shade. */
  fun refused() { news = 0 }

  fun closed(now: Long) {
    if (!open) return
    // Closed before its time means that the user is done with it.
    dismissed = now < until
    open = false
    if (accepted) settled = true
    state?.takeIf { it.ended }?.let { leaveAt = maxOf(leaveAt ?: 0, now + stays(it)) }
  }

  fun due(now: Long): Act? = when {
    open -> Act.CLOSE.takeIf { now >= until }
    wantsCard(now) -> null
    else -> Act.LEAVE.takeIf { leaveAt?.let { now >= it } == true }
  }

  /** When to ask again, or null when nothing happens by itself. */
  fun next(): Long? = if (open) until else leaveAt

  private fun stays(state: State) = when (state) {
    State.DONE -> 20_000L
    State.FAILED -> 60_000L
    else -> 6_000L
  }

  companion object {
    const val DISPATCH_MS = 2_800L
    const val END_MS = 4_500L
    const val USER_MS = 6_000L
    const val ASK_MS = 6_000L
    const val STOPPED_MS = 2_500L
    const val READ_MS = 1_800L

    /** The worker may take a while to answer. */
    const val SENDING_MS = 6_000L
    const val STALE_MS = 8_000L
  }
}
