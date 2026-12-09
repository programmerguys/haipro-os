package org.agentos.agent.bridge.hotbundle

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Red line 3, enforced: the bundle is never swapped under a running animation. Pausing a worklet for one
 * frame and resuming it on the new runtime would leave UI-thread frame callbacks pointing into a torn-down
 * runtime (use-after-free). Instead, before every cut the JS side (src/native/hotCut.ts) is asked to
 * quiesce:
 *
 * - nothing animating and no gesture in flight → it answers in the same JS turn (**skip**, ~0–2 ms);
 * - animations running → it calls `stop()` / `cancelAnimation()` on every registered animation, switches
 *   off frame callbacks, waits two frames so the UI runtime drains, then answers (**drained**, 1–2 frames);
 * - a gesture in flight → it answers busy (**refused**): the cut waits for a later moment.
 *
 * No answer within [timeoutMs] (no JS participant, JS thread stuck) also refuses: an unknown state is
 * treated as unsafe. [quiesce] blocks, so it must never run on the JS or main thread.
 */
class HotCutAnimationBarrier(
  /**
   * Posts the quiesce request to JS; false when no JS participant is listening. [deadlineMs] is the
   * wall-clock time (`System.currentTimeMillis`, the same clock as JS `Date.now()`) after which this
   * barrier has already refused: a request JS only sees later must not cancel the user's animations.
   */
  private val requestQuiesce: (token: Long, deadlineMs: Long) -> Boolean,
  private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
  private val clock: () -> Long = { System.nanoTime() },
  private val wallClock: () -> Long = System::currentTimeMillis,
) {
  sealed class Result {
    abstract val elapsedMs: Double
    data class Skipped(override val elapsedMs: Double) : Result()
    data class Drained(val cancelled: Int, val frames: Int, override val elapsedMs: Double) : Result()
    data class Refused(val reason: String, override val elapsedMs: Double) : Result()
    val safe: Boolean get() = this !is Refused
  }

  private class Pending(val token: Long) {
    val latch = CountDownLatch(1)
    @Volatile var cancelled = 0
    @Volatile var frames = 0
    @Volatile var busy = false
  }

  private val tokens = AtomicLong()
  private val inFlight = AtomicReference<Pending?>(null)

  fun quiesce(): Result {
    val start = clock()
    fun ms() = (clock() - start) / 1_000_000.0
    val pending = Pending(tokens.incrementAndGet())
    if (!inFlight.compareAndSet(null, pending)) return Result.Refused("busy-barrier", ms())
    try {
      if (!requestQuiesce(pending.token, wallClock() + timeoutMs)) return Result.Refused("no-js-participant", ms())
      if (!pending.latch.await(timeoutMs, TimeUnit.MILLISECONDS)) return Result.Refused("timeout", ms())
      return when {
        pending.busy -> Result.Refused("gesture-active", ms())
        pending.cancelled == 0 -> Result.Skipped(ms())
        else -> Result.Drained(pending.cancelled, pending.frames, ms())
      }
    } finally {
      inFlight.compareAndSet(pending, null)
    }
  }

  /**
   * JS answer for [token]: [cancelled] animations stopped, [frames] frames waited for the UI runtime to
   * drain, [busy] = a gesture is in flight. Answers for an older or unknown token are ignored.
   */
  fun onQuiesced(token: Long, cancelled: Int, frames: Int, busy: Boolean): Boolean {
    val pending = inFlight.get() ?: return false
    if (pending.token != token) return false
    pending.cancelled = cancelled.coerceAtLeast(0)
    pending.frames = frames.coerceAtLeast(0)
    pending.busy = busy
    pending.latch.countDown()
    return true
  }

  companion object {
    /** Generous for two 60 Hz frames plus a busy JS turn; past this the state is unknown, so refuse. */
    const val DEFAULT_TIMEOUT_MS = 250L
  }
}
