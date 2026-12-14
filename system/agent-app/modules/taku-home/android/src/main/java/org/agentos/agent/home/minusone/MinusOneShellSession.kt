package org.agentos.agent.home.minusone

/** Exponential reconnect delays: 500 ms, 1 s, 2 s … capped at 30 s; reset once a surface arrives. */
class ReconnectBackoff(private val baseMs: Long = 500, private val capMs: Long = 30_000) {
  var attempt = 0
    private set

  fun next(): Long {
    val shift = attempt.coerceAtMost(20)
    attempt++
    return (baseMs shl shift).coerceAtMost(capMs)
  }

  fun reset() { attempt = 0 }
}

/** Delayed work on the UI thread; the Android side wraps a Handler. */
fun interface ShellScheduler {
  fun schedule(delayMs: Long, block: () -> Unit): () -> Unit
}

/**
 * The -1 page's connection to the surface broker, as a state machine with no Android types.
 *
 * Crash isolation: every broker call is guarded. A thrown call, a broker error or a Binder death
 * moves the shell to its placeholder and schedules a reconnect with exponential backoff; nothing
 * propagates into the launcher. A reconnect that comes due while the page is off-screen waits
 * until the page is shown again, so a dead provider costs no wake-ups in the background.
 *
 * Visibility is sent only when the page crosses between on-screen and off-screen, never per
 * frame: the swipe itself stays on the UI thread and in the compositor.
 */
class MinusOneShellSession(
  private val broker: TakuSurfaceBroker,
  private val scheduler: ShellScheduler,
  private val backoff: ReconnectBackoff = ReconnectBackoff(),
  private val onPhase: (Phase) -> Unit = {},
) {
  enum class Phase {
    /** Never started. */
    IDLE,
    /** bindService issued, waiting for onServiceConnected. */
    BINDING,
    /** Attached, waiting for the broker's SurfacePackage. */
    ATTACHING,
    /** The embedded surface is showing. */
    LIVE,
    /** Broker failed; a reconnect is scheduled. */
    BACKOFF,
    /** The reconnect came due while the page was off-screen; it runs when the page is shown. */
    PARKED,
    /** The broker can never serve this device (SDK, protocol version); placeholder for good. */
    UNAVAILABLE,
    STOPPED,
  }

  var phase: Phase = Phase.IDLE
    private set(value) { if (field != value) { field = value; onPhase(value) } }
  val showsPlaceholder: Boolean get() = phase != Phase.LIVE
  var sessionId: Long = -1
    private set
  var lastError: Int = 0
    private set
  /** The visibility the broker last heard; null until the first push of a connection. */
  var pushedDormant: Boolean? = null
    private set

  private var viewport: SurfaceViewport? = null
  private var dormant = true
  private var progress = 0f
  private var cancelRetry: (() -> Unit)? = null

  private val connected get() = phase == Phase.ATTACHING || phase == Phase.LIVE

  /** Starts once the host SurfaceView has a size; later calls only update the viewport. */
  fun start(viewport: SurfaceViewport) {
    if (!viewport.valid) return
    when (phase) {
      Phase.IDLE, Phase.STOPPED -> { this.viewport = viewport; connect() }
      else -> onViewport(viewport)
    }
  }

  fun onConnected() {
    if (phase != Phase.BINDING) return
    val size = viewport ?: return fail(TakuSurfaceBrokerWire.ERR_BAD_VIEWPORT)
    phase = Phase.ATTACHING
    pushedDormant = null
    if (!guard { broker.attach(size) }) return
    pushVisibility()
  }

  /** The pool dropped its window, but the broker still needs visibility to wake it on the next swipe. */
  fun onSuspended(id: Long): Boolean {
    if (phase != Phase.LIVE || id != sessionId) return false
    phase = Phase.ATTACHING
    return true
  }

  fun onSurface(id: Long) {
    if (!connected) return
    sessionId = id
    lastError = 0
    backoff.reset()
    phase = Phase.LIVE
  }

  fun onError(code: Int) {
    if (phase == Phase.STOPPED || phase == Phase.UNAVAILABLE) return
    if (TakuSurfaceBrokerWire.isPermanent(code)) {
      lastError = code
      cancelRetry?.invoke(); cancelRetry = null
      guard(failOnThrow = false) { broker.unbind() }
      phase = Phase.UNAVAILABLE
      return
    }
    fail(code)
  }

  /** onServiceDisconnected, onBindingDied, or the broker's DeathRecipient. */
  fun onBrokerDied() {
    if (phase == Phase.IDLE || phase == Phase.STOPPED || phase == Phase.UNAVAILABLE) return
    if (phase == Phase.BACKOFF || phase == Phase.PARKED) return
    fail(0)
  }

  fun onViewport(viewport: SurfaceViewport) {
    if (!viewport.valid || viewport == this.viewport) return
    this.viewport = viewport
    if (connected) guard { broker.updateViewport(viewport) }
  }

  /** Called on every swipe frame; talks to the broker only when on/off-screen flips. */
  fun onProgress(progress: Float, visible: Boolean = true) {
    this.progress = progress
    dormant = MinusOneMotion.dormant(progress, visible)
    if (phase == Phase.PARKED && !dormant) { connect(); return }
    pushVisibility()
  }

  /**
   * The host SurfaceView left its window. Android releases a SurfaceView's child SurfacePackage on
   * detach and never re-parents it, so whatever the broker sent is gone: the session ends here (the
   * provider frees its surface) and the next [start], once the view is back with a size, attaches a
   * fresh one. Never stays LIVE over an empty view. A permanent failure stays UNAVAILABLE.
   */
  fun onHostDetached() {
    if (phase == Phase.IDLE || phase == Phase.STOPPED || phase == Phase.UNAVAILABLE) return
    stop()
  }

  fun imeState(shown: Boolean) {
    if (connected) guard { broker.imeState(shown) }
  }

  fun stop() {
    cancelRetry?.invoke(); cancelRetry = null
    if (connected) guard(failOnThrow = false) { broker.detach() }
    if (phase != Phase.IDLE && phase != Phase.STOPPED) guard(failOnThrow = false) { broker.unbind() }
    sessionId = -1
    pushedDormant = null
    phase = Phase.STOPPED
  }

  private fun pushVisibility() {
    if (!connected || pushedDormant == dormant) return
    val target = dormant
    if (guard { broker.setVisibility(!target, progress) }) pushedDormant = target
  }

  private fun connect() {
    cancelRetry?.invoke(); cancelRetry = null
    phase = Phase.BINDING
    val bound = try { broker.bind() } catch (_: Exception) { false }
    if (!bound) fail(0)
  }

  private fun fail(code: Int) {
    if (phase == Phase.STOPPED || phase == Phase.UNAVAILABLE) return
    lastError = code
    sessionId = -1
    pushedDormant = null
    guard(failOnThrow = false) { broker.unbind() }
    phase = Phase.BACKOFF
    cancelRetry?.invoke()
    cancelRetry = scheduler.schedule(backoff.next()) {
      cancelRetry = null
      if (phase != Phase.BACKOFF) return@schedule
      if (dormant) phase = Phase.PARKED else connect()
    }
  }

  /** Runs one broker call; any exception counts as a dead broker (when [failOnThrow]). */
  private inline fun guard(failOnThrow: Boolean = true, call: () -> Unit): Boolean = try {
    call(); true
  } catch (_: Exception) {
    if (failOnThrow) fail(0)
    false
  }
}
