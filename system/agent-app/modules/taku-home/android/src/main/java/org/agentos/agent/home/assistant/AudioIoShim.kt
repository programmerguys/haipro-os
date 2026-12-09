package org.agentos.agent.home.assistant

/**
 * Keeps audio I/O alive while the JS runtime is swapped by a hot cut (HOT_RELOAD_EXECUTION_CONTRACT.md,
 * M1.3 `HotCutCoordinator` → same-ReactHost `reload()`).
 *
 * Where the audio actually is: microphone capture, playback, PCM buffers and the Gemini Live / Grok
 * WebSocket (with its `sessionResumption` handle) all live in the separate `org.agentos.audio` process.
 * This app owns them through native, process-resident objects ([LiveTalk] holds the engine's
 * `AudioClient`, [ChatVoiceSession] holds dictation and reply reading, `LiveVision` holds the camera or
 * screen share). None of these depend on the JS runtime, and none of them see PCM.
 *
 * What a reload used to break: `TakuVoiceModule.OnDestroy` (it runs for every reload) released the
 * chat's voice focus and ended vision. Releasing the focus of the call's thread ends Live Talk
 * (`AssistantSession.onChatVoiceFocus` → `endLiveTalk` → engine `cancel` + `close`), so a hot cut in the
 * middle of a call hung the call up: playback stopped mid-sample and the provider session was closed.
 *
 * This shim sits between those teardowns and the resources:
 * - [arm] is called by the old runtime's hot-cut participant right before it answers the animation
 *   barrier, so before [HotCutCoordinator][org.agentos.agent.bridge.hotbundle] reloads. The arm lasts
 *   through the 3 s TRIAL so the watchdog's rollback reload is covered too; [settle] (the new runtime's
 *   first committed frame) and [disarm] (barrier refused, no cut) end it early.
 * - While armed, [hold] defers a teardown instead of running it: phase [Phase.HOT_CUT_HOLD]. The audio
 *   engine sees nothing, so capture and playback continue sample-for-sample and the provider session
 *   (and its resumption handle) stays where it is.
 * - [attach] from the new runtime adopts held resources of the same key and tag: back to
 *   [Phase.ATTACHED] with nothing released. A different tag (another thread) releases the held one
 *   first, exactly as the old runtime would have.
 * - If nobody attaches within [HOLD_DEADLINE_MS] (new bundle never mounts the chat, rollback failed to
 *   bring it back, the user left), every held teardown runs once: [Phase.RELEASED]. A dead process
 *   needs nothing: the engine's sessions are owned by the binder connection and end with it.
 *
 * Unarmed (hot bundles off, a dev reload, any ordinary leave) [hold] returns false and the caller
 * releases at once, so behavior without a hot cut is unchanged. Thread-safe; teardowns run outside
 * the lock through [run] (the main thread in the app).
 */
internal class AudioIoShim(
  private val schedule: (delayMs: Long, task: () -> Unit) -> Cancel,
  private val clock: () -> Long,
  private val run: (() -> Unit) -> Unit = { it() },
  private val log: (String) -> Unit = {},
) {
  fun interface Cancel { fun cancel() }

  enum class Phase { ATTACHED, HOT_CUT_HOLD, RELEASED }

  enum class Attach {
    /** A held resource with this key and tag was adopted; it was never released. */
    ADOPTED,
    /** A held resource with this key but another tag was released before this attach. */
    REPLACED,
    /** Nothing was held under this key. */
    NONE,
  }

  private class Held(val key: String, val tag: String?, val release: () -> Unit, val at: Long)

  private val held = LinkedHashMap<String, Held>()
  private var armedUntil = 0L
  private var deadline: Cancel? = null
  private var phase = Phase.ATTACHED
  private var holds = 0L
  private var adopted = 0L
  private var released = 0L

  /** The old runtime is about to be replaced; teardowns in the next [ttlMs] are deferred. */
  fun arm(ttlMs: Long = ARM_TTL_MS) {
    val until = clock() + ttlMs.coerceIn(0, MAX_ARM_TTL_MS)
    synchronized(this) { if (until > armedUntil) armedUntil = until }
    log("audio-io-shim armed for ${ttlMs}ms")
  }

  /** The barrier refused the cut: nothing will reload, so leaves are real again. Holds stay. */
  fun disarm() = synchronized(this) { armedUntil = 0L }

  /** The new runtime committed its first frame: no rollback reload can follow. Holds stay. */
  fun settle() = disarm()

  val armed: Boolean get() = synchronized(this) { clock() < armedUntil }

  /**
   * Defers [release] of resource [key] (owned by [tag], e.g. the chat thread) when a hot cut is in
   * flight. Returns false when unarmed: the caller must release now. A second hold of the same key
   * keeps the first teardown (it owns the resource) and drops the newer one, which would release the
   * same thing.
   */
  fun hold(key: String, tag: String?, release: () -> Unit): Boolean {
    var replaced: Held? = null
    synchronized(this) {
      if (clock() >= armedUntil) return false
      val prior = held[key]
      if (prior != null && prior.tag != tag) { replaced = prior; held.remove(key) }
      if (key !in held) held[key] = Held(key, tag, release, clock())
      holds++
      phase = Phase.HOT_CUT_HOLD
      deadline?.cancel()
      deadline = schedule(HOLD_DEADLINE_MS) { expire() }
    }
    replaced?.let { stale -> released++; run(stale.release) }
    log("audio-io-shim hold $key tag=$tag")
    return true
  }

  /** The new runtime claims [key] for [tag]. */
  fun attach(key: String, tag: String?): Attach {
    val stale: Held
    synchronized(this) {
      val prior = held.remove(key) ?: return Attach.NONE
      if (prior.tag == tag) {
        adopted++
        settleIfEmpty(Phase.ATTACHED)
        log("audio-io-shim adopted $key tag=$tag after ${clock() - prior.at}ms")
        return Attach.ADOPTED
      }
      released++
      settleIfEmpty(Phase.RELEASED)
      stale = prior
    }
    run(stale.release)
    log("audio-io-shim released $key tag=${stale.tag} for tag=$tag")
    return Attach.REPLACED
  }

  /** Whether [key] is currently held (its teardown is deferred). */
  fun holding(key: String): Boolean = synchronized(this) { key in held }

  private fun settleIfEmpty(next: Phase) {
    if (held.isNotEmpty()) return
    deadline?.cancel()
    deadline = null
    phase = next
  }

  /** Nobody attached in time: every held teardown runs once. */
  internal fun expire() {
    val due: List<Held>
    synchronized(this) {
      due = held.values.toList()
      held.clear()
      deadline = null
      released += due.size
      if (due.isNotEmpty()) phase = Phase.RELEASED
    }
    if (due.isNotEmpty()) log("audio-io-shim deadline: released ${due.joinToString { it.key }}")
    due.forEach { run(it.release) }
  }

  data class Status(val phase: Phase, val armed: Boolean, val held: List<String>, val holds: Long, val adopted: Long, val released: Long)

  fun status(): Status = synchronized(this) {
    Status(phase, clock() < armedUntil, held.keys.toList(), holds, adopted, released)
  }

  companion object {
    /** Barrier → reload → 3 s TRIAL watchdog → rollback reload, with margin. */
    const val ARM_TTL_MS = 8_000L
    const val MAX_ARM_TTL_MS = 15_000L
    /** Last hold → new runtime mounted and re-entered the chat (≈0.4–0.8 s), or a rollback did (≈5 s). */
    const val HOLD_DEADLINE_MS = 8_000L

    const val CHAT_FOCUS = "chat-focus"
    const val VISION = "vision"
  }
}

/**
 * The chat's voice focus across a hot cut, on top of [AudioIoShim]. Main thread only.
 *
 * [Port] is [ChatVoiceSession] (whose leave/enter of the call's thread ends Live Talk through
 * `AssistantSession.onChatVoiceFocus`). Rules, in the order a reload produces them:
 * - leave (JS cleanup or `TakuVoiceModule.OnDestroy`): held while armed, else released now;
 * - enter of the empty thread while the focus is held: deferred. A fresh runtime renders with no
 *   conversation selected until its launch route resolves (and `useLiveTalk` then selects the call's
 *   thread); entering "" for that instant would release the call's thread and hang up. If the empty
 *   thread is still wanted when the hold releases, it is entered then;
 * - enter of the held thread: adopted under the new owner, nothing released;
 * - enter of another thread: the held focus is released first (the call ends, as it always has when
 *   the chat switches conversations), then the new thread is entered.
 */
internal class HotCutChatFocus(private val shim: AudioIoShim, private val port: Port) {
  interface Port {
    fun enter(owner: String, threadId: String)
    fun adopt(owner: String, threadId: String): Boolean
    fun leave(owner: String)
    fun threadOf(owner: String): String?
    /** Same-thread focus came back: let a call waiting for its host connect. */
    fun refocused(threadId: String)
  }

  private var pending: Pair<String, String>? = null

  fun enter(owner: String, threadId: String) {
    pending = null
    if (threadId.isEmpty() && shim.holding(AudioIoShim.CHAT_FOCUS)) {
      pending = owner to threadId
      return
    }
    if (shim.attach(AudioIoShim.CHAT_FOCUS, threadId) == AudioIoShim.Attach.ADOPTED && port.adopt(owner, threadId)) {
      port.refocused(threadId)
    } else {
      port.enter(owner, threadId)
    }
  }

  fun leave(owner: String) {
    if (pending?.first == owner) { pending = null; return }
    val thread = port.threadOf(owner)
    if (thread == null || !shim.hold(AudioIoShim.CHAT_FOCUS, thread) { port.leave(owner); flush() }) port.leave(owner)
  }

  private fun flush() {
    val (owner, thread) = pending ?: return
    pending = null
    port.enter(owner, thread)
  }
}
