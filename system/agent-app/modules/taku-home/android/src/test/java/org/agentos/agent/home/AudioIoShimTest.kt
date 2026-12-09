package org.agentos.agent.home

import org.agentos.agent.home.assistant.AudioIoShim
import org.agentos.agent.home.assistant.AudioIoShim.Attach
import org.agentos.agent.home.assistant.AudioIoShim.Phase
import org.agentos.agent.home.assistant.HotCutChatFocus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class AudioIoShimTest {
  /** Deterministic clock + timer queue. */
  private class Timers {
    var now = 1_000L
    private val tasks = ArrayList<Pair<Long, () -> Unit>>()
    fun schedule(delay: Long, task: () -> Unit): AudioIoShim.Cancel {
      val entry = (now + delay) to task
      synchronized(tasks) { tasks += entry }
      return AudioIoShim.Cancel { synchronized(tasks) { tasks.remove(entry) } }
    }
    fun advance(ms: Long) {
      now += ms
      while (true) {
        val due = synchronized(tasks) { tasks.filter { it.first <= now }.also { tasks.removeAll(it.toSet()) } }
        if (due.isEmpty()) return
        due.forEach { it.second() }
      }
    }
    val pending get() = synchronized(tasks) { tasks.size }
  }

  private fun shim(t: Timers) = AudioIoShim(t::schedule, { t.now })

  @Test fun unarmedHoldIsRefusedSoEveryOrdinaryLeaveReleasesAtOnce() {
    val t = Timers()
    val s = shim(t)
    assertFalse(s.armed)
    assertFalse(s.hold(AudioIoShim.CHAT_FOCUS, "thread-1") { error("must not be deferred") })
    assertEquals(Phase.ATTACHED, s.status().phase)
    assertEquals(0, t.pending)
  }

  @Test fun hotCutHoldsBothTeardownsAndTheNewRuntimeAdoptsThemWithoutAnyRelease() {
    val t = Timers()
    val s = shim(t)
    val released = ArrayList<String>()
    s.arm()
    assertTrue(s.hold(AudioIoShim.CHAT_FOCUS, "thread-1") { released += "focus" })
    assertTrue(s.hold(AudioIoShim.VISION, "live-1") { released += "vision" })
    assertEquals(Phase.HOT_CUT_HOLD, s.status().phase)
    t.advance(450) // reload + mount of the new runtime
    assertEquals(Attach.ADOPTED, s.attach(AudioIoShim.VISION, "live-1"))
    assertEquals(Phase.HOT_CUT_HOLD, s.status().phase)
    assertEquals(Attach.ADOPTED, s.attach(AudioIoShim.CHAT_FOCUS, "thread-1"))
    assertEquals(Phase.ATTACHED, s.status().phase)
    t.advance(AudioIoShim.HOLD_DEADLINE_MS * 2)
    assertEquals(emptyList<String>(), released)
    assertEquals(2L, s.status().adopted)
    assertEquals(0L, s.status().released)
    assertEquals(0, t.pending)
  }

  @Test fun nobodyAttachesSoEveryHeldTeardownRunsExactlyOnceAtTheDeadline() {
    val t = Timers()
    val s = shim(t)
    val released = ArrayList<String>()
    s.arm()
    s.hold(AudioIoShim.CHAT_FOCUS, "thread-1") { released += "focus" }
    s.hold(AudioIoShim.VISION, "live-1") { released += "vision" }
    t.advance(AudioIoShim.HOLD_DEADLINE_MS - 1)
    assertEquals(emptyList<String>(), released)
    t.advance(1)
    assertEquals(listOf("focus", "vision"), released)
    assertEquals(Phase.RELEASED, s.status().phase)
    assertEquals(Attach.NONE, s.attach(AudioIoShim.CHAT_FOCUS, "thread-1"))
    t.advance(60_000)
    assertEquals(2, released.size)
  }

  @Test fun theNewRuntimeOpeningAnotherThreadReleasesTheHeldOneFirst() {
    val t = Timers()
    val s = shim(t)
    val order = ArrayList<String>()
    s.arm()
    s.hold(AudioIoShim.CHAT_FOCUS, "thread-1") { order += "leave thread-1" }
    val result = s.attach(AudioIoShim.CHAT_FOCUS, "thread-2")
    order += "enter thread-2"
    assertEquals(Attach.REPLACED, result)
    assertEquals(listOf("leave thread-1", "enter thread-2"), order)
    assertEquals(Phase.RELEASED, s.status().phase)
    assertEquals(0, t.pending)
  }

  @Test fun watchdogRollbackReloadIsCoveredByTheSameArm() {
    val t = Timers()
    val s = shim(t)
    val released = AtomicInteger()
    s.arm()
    s.hold(AudioIoShim.CHAT_FOCUS, "thread-1") { released.incrementAndGet() } // cut: old runtime destroyed
    t.advance(400)
    assertEquals(Attach.ADOPTED, s.attach(AudioIoShim.CHAT_FOCUS, "thread-1")) // new build mounts
    t.advance(3_000) // no commit: the 3 s watchdog rolls back with a second reload
    assertTrue(s.hold(AudioIoShim.CHAT_FOCUS, "thread-1") { released.incrementAndGet() })
    t.advance(400)
    assertEquals(Attach.ADOPTED, s.attach(AudioIoShim.CHAT_FOCUS, "thread-1")) // last_good mounts
    t.advance(60_000)
    assertEquals(0, released.get())
    assertEquals(Phase.ATTACHED, s.status().phase)
  }

  @Test fun aRefusedBarrierOrACommittedBuildMakesLeavesRealAgainButKeepsHolds() {
    val t = Timers()
    val s = shim(t)
    s.arm()
    s.disarm() // gesture in flight: the cut was postponed, nothing reloads
    assertFalse(s.hold(AudioIoShim.CHAT_FOCUS, "thread-1") {})

    var released = 0
    s.arm()
    assertTrue(s.hold(AudioIoShim.CHAT_FOCUS, "thread-1") { released++ })
    s.settle() // the new runtime committed: no rollback reload can follow
    assertFalse(s.armed)
    assertTrue(s.holding(AudioIoShim.CHAT_FOCUS))
    assertEquals(Attach.ADOPTED, s.attach(AudioIoShim.CHAT_FOCUS, "thread-1"))
    assertEquals(0, released)
  }

  @Test fun theArmExpiresOnItsOwnAndIsBounded() {
    val t = Timers()
    val s = shim(t)
    s.arm()
    t.advance(AudioIoShim.ARM_TTL_MS)
    assertFalse(s.hold(AudioIoShim.CHAT_FOCUS, "thread-1") {})
    s.arm(ttlMs = 10 * 60_000)
    t.advance(AudioIoShim.MAX_ARM_TTL_MS)
    assertFalse("a caller cannot arm for longer than the cap", s.armed)
  }

  @Test fun repeatedLeavesOfOneResourceKeepTheFirstTeardownOnly() {
    val t = Timers()
    val s = shim(t)
    val released = ArrayList<String>()
    s.arm()
    s.hold(AudioIoShim.CHAT_FOCUS, "thread-1") { released += "js cleanup leave" }
    s.hold(AudioIoShim.CHAT_FOCUS, "thread-1") { released += "OnDestroy leave" }
    t.advance(AudioIoShim.HOLD_DEADLINE_MS)
    assertEquals(listOf("js cleanup leave"), released)
  }

  @Test fun aSecondHoldOfAnotherTagReleasesTheStaleOneAndRestartsTheDeadline() {
    val t = Timers()
    val s = shim(t)
    val released = ArrayList<String>()
    s.arm()
    s.hold(AudioIoShim.VISION, "live-1") { released += "live-1" }
    t.advance(5_000)
    s.hold(AudioIoShim.VISION, "live-2") { released += "live-2" }
    assertEquals(listOf("live-1"), released)
    t.advance(AudioIoShim.HOLD_DEADLINE_MS - 1)
    assertEquals(listOf("live-1"), released)
    t.advance(1)
    assertEquals(listOf("live-1", "live-2"), released)
  }

  @Test fun teardownsRunOutsideTheLockSoTheyMayCallBackIn() {
    val t = Timers()
    lateinit var s: AudioIoShim
    var seen: Phase? = null
    s = AudioIoShim(t::schedule, { t.now }, run = { task -> task() })
    s.arm()
    s.hold(AudioIoShim.CHAT_FOCUS, "thread-1") { seen = s.status().phase; s.arm(1) }
    t.advance(AudioIoShim.HOLD_DEADLINE_MS)
    assertEquals(Phase.RELEASED, seen)
  }

  /** Every held resource ends exactly one way: adopted, or released once — never both, never twice. */
  @Test fun concurrentHoldsAttachesAndDeadlinesNeverReleaseTwiceOrLeak() {
    repeat(20) { round ->
      val t = Timers()
      val s = shim(t)
      s.arm(AudioIoShim.MAX_ARM_TTL_MS)
      val releases = ConcurrentHashMap<String, AtomicInteger>()
      val adopted = ConcurrentHashMap.newKeySet<String>()
      val pool = Executors.newFixedThreadPool(8)
      val start = CountDownLatch(1)
      val keys = (0 until 16).map { "key-$it" }
      val jobs = keys.flatMap { key ->
        listOf(
          Runnable { start.await(); s.hold(key, "tag") { releases.getOrPut(key) { AtomicInteger() }.incrementAndGet() } },
          Runnable { start.await(); if (s.attach(key, "tag") == Attach.ADOPTED) adopted += key },
          Runnable { start.await(); if (round % 2 == 0) s.expire() },
        )
      }
      jobs.forEach(pool::execute)
      start.countDown()
      pool.shutdown()
      assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
      t.advance(AudioIoShim.HOLD_DEADLINE_MS) // whatever is still held now times out
      for (key in keys) {
        val count = releases[key]?.get() ?: 0
        assertTrue("$key released $count times", count <= 1)
        assertFalse("$key both adopted and released", count == 1 && key in adopted)
      }
      assertEquals(emptyList<String>(), s.status().held)
      assertTrue(s.status().phase != Phase.HOT_CUT_HOLD)
    }
  }

  /**
   * The real chain, modelled: [ChatVoiceSession] focus + `AssistantSession.onChatVoiceFocus`. Leaving the
   * call's thread, or entering any other thread (including the empty one), ends Live Talk, which
   * cancels the engine session.
   */
  private class FakeChat(private val callThread: String = "call-thread") : HotCutChatFocus.Port {
    var focus: Pair<String, String>? = null
    var callOpen = true
    var cancels = 0
    val log = ArrayList<String>()
    private fun endCall() { if (callOpen) { callOpen = false; cancels++; log += "endLiveTalk" } }
    override fun enter(owner: String, threadId: String) {
      log += "enter $owner '$threadId'"
      if (focus == owner to threadId) return
      focus = owner to threadId
      if (threadId != callThread) endCall()
    }
    override fun adopt(owner: String, threadId: String): Boolean {
      if (focus?.second != threadId) return false
      log += "adopt $owner '$threadId'"
      focus = owner to threadId
      return true
    }
    override fun leave(owner: String) {
      val leaving = focus?.takeIf { it.first == owner } ?: return
      log += "leave $owner"
      focus = null
      if (leaving.second.isNotEmpty()) endCall()
    }
    override fun threadOf(owner: String) = focus?.takeIf { it.first == owner }?.second
    override fun refocused(threadId: String) { log += "refocused '$threadId'" }
  }

  /** What a hot cut in the middle of a call produces, in order, against the chat focus. */
  private fun reloadDuringCall(t: Timers, s: AudioIoShim, chat: FakeChat, armed: Boolean, finalThread: String = "call-thread"): HotCutChatFocus {
    val focus = HotCutChatFocus(s, chat)
    focus.enter("chat-old-1", "call-thread")
    if (armed) s.arm() // old runtime answers the barrier
    focus.leave("chat-old-1") // TakuVoiceModule.OnDestroy of the old runtime
    t.advance(350)
    focus.enter("chat-new-1", "") // fresh runtime: no conversation selected yet
    t.advance(120)
    if (finalThread != "") {
      focus.leave("chat-new-1") // launch route / useLiveTalk selected the thread: owner re-registers
      focus.enter("chat-new-2", finalThread)
    }
    return focus
  }

  @Test fun aReloadDuringACallHangsUpWithoutTheHold() {
    val t = Timers()
    val chat = FakeChat()
    reloadDuringCall(t, shim(t), chat, armed = false)
    assertEquals(1, chat.cancels)
    assertFalse(chat.callOpen)
  }

  @Test fun theNewRuntimesEmptyFirstRenderNeitherReleasesNorDisplacesTheCallsFocus() {
    val t = Timers()
    val s = shim(t)
    val chat = FakeChat()
    reloadDuringCall(t, s, chat, armed = true)
    t.advance(60_000)
    assertEquals(0, chat.cancels)
    assertTrue(chat.callOpen)
    assertEquals("chat-new-2" to "call-thread", chat.focus)
    assertEquals(listOf("enter chat-old-1 'call-thread'", "adopt chat-new-2 'call-thread'", "refocused 'call-thread'"), chat.log)
    assertEquals(Phase.ATTACHED, s.status().phase)
  }

  @Test fun anEmptyChatThatIsReallyWantedIsEnteredWhenTheHoldReleases() {
    val t = Timers()
    val s = shim(t)
    val chat = FakeChat()
    reloadDuringCall(t, s, chat, armed = true, finalThread = "")
    assertTrue("held until the deadline", chat.callOpen)
    t.advance(AudioIoShim.HOLD_DEADLINE_MS)
    assertEquals(1, chat.cancels)
    assertEquals("chat-new-1" to "", chat.focus)
  }

  @Test fun anotherThreadAfterTheCutEndsTheCallImmediatelyAsBefore() {
    val t = Timers()
    val s = shim(t)
    val chat = FakeChat()
    reloadDuringCall(t, s, chat, armed = true, finalThread = "other-thread")
    assertEquals(1, chat.cancels)
    assertEquals("chat-new-2" to "other-thread", chat.focus)
    assertEquals(listOf("enter chat-old-1 'call-thread'", "leave chat-old-1", "endLiveTalk", "enter chat-new-2 'other-thread'"), chat.log)
  }

  @Test fun aPendingEmptyEnterThatLeavesAgainIsDropped() {
    val t = Timers()
    val s = shim(t)
    val chat = FakeChat()
    val focus = HotCutChatFocus(s, chat)
    focus.enter("old", "call-thread")
    s.arm()
    focus.leave("old")
    focus.enter("new", "")
    focus.leave("new")
    t.advance(AudioIoShim.HOLD_DEADLINE_MS)
    assertEquals(null, chat.focus)
    assertEquals(1, chat.cancels)
  }

  /**
   * The engine renders a 440 Hz tone in 10 ms frames while its session is open; a pop is a sample step
   * larger than the tone's own slope (including the drop to silence when a track stops mid-wave).
   */
  @Test fun aHotCutDuringACallKeepsTheEngineStreamSampleContinuous() {
    val withShim = simulateCall(armed = true)
    assertEquals("the engine never saw a cancel", 0, withShim.cancels)
    assertEquals("frames rendered through the cut", 100, withShim.frames)
    assertTrue("max step ${withShim.maxStep} within the tone's slope ${withShim.slope}", withShim.maxStep <= withShim.slope)

    val before = simulateCall(armed = false) // the pre-hold behavior: the reload hangs up
    assertEquals(1, before.cancels)
    assertTrue("the old path cut the call short", before.frames < 100)
    assertTrue("and stopped mid-wave (a pop): ${before.maxStep}", before.maxStep > before.slope)
  }

  private class CallResult(val cancels: Int, val frames: Int, val maxStep: Double, val slope: Double)

  private fun simulateCall(armed: Boolean): CallResult {
    val t = Timers()
    val s = shim(t)
    val chat = FakeChat()
    val focus = HotCutChatFocus(s, chat)
    val rate = 16_000
    val amplitude = 0.5
    val samples = ArrayList<Double>()
    var n = 0
    var frames = 0
    focus.enter("chat-old", "call-thread")
    for (tick in 0 until 100) {
      when (tick) {
        30 -> if (armed) s.arm()
        31 -> focus.leave("chat-old")
        66 -> focus.enter("chat-new-1", "")
        78 -> { focus.leave("chat-new-1"); focus.enter("chat-new-2", "call-thread") }
      }
      t.advance(10)
      if (!chat.callOpen) continue
      repeat(rate / 100) { samples += amplitude * sin(2 * PI * 440 * n++ / rate) }
      frames++
    }
    if (!chat.callOpen) samples += 0.0
    val maxStep = samples.zipWithNext { a, b -> abs(b - a) }.max()
    return CallResult(chat.cancels, frames, maxStep, amplitude * 2 * PI * 440 / rate + 1e-9)
  }
}
