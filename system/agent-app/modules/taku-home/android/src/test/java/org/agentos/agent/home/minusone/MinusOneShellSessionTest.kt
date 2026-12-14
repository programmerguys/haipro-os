package org.agentos.agent.home.minusone

import org.agentos.agent.home.minusone.MinusOneShellSession.Phase
import org.junit.Assert.*
import org.junit.Test

class MinusOneShellSessionTest {
  private class FakeBroker : TakuSurfaceBroker {
    val calls = ArrayList<String>()
    var bindResult = true
    var throwOn: String? = null

    private fun call(name: String) {
      calls += name
      if (throwOn != null && name.startsWith(throwOn!!)) throw IllegalStateException("dead: $name")
    }

    override fun bind(): Boolean { call("bind"); return bindResult }
    override fun unbind() = call("unbind")
    override fun attach(viewport: SurfaceViewport) = call("attach ${viewport.widthPx}x${viewport.heightPx}")
    override fun updateViewport(viewport: SurfaceViewport) = call("viewport ${viewport.widthPx}x${viewport.heightPx} ime=${viewport.imeBottomPx}")
    override fun setVisibility(visible: Boolean, progress: Float) = call("visible=$visible")
    override fun detach() = call("detach")
    override fun imeState(shown: Boolean) = call("ime=$shown")
    fun count(prefix: String) = calls.count { it.startsWith(prefix) }
  }

  private class FakeScheduler : ShellScheduler {
    val pending = ArrayList<Pair<Long, () -> Unit>>()
    val delays = ArrayList<Long>()
    override fun schedule(delayMs: Long, block: () -> Unit): () -> Unit {
      val entry = delayMs to block
      pending += entry; delays += delayMs
      return { pending.remove(entry) }
    }
    fun runAll() { val due = pending.toList(); pending.clear(); due.forEach { it.second() } }
  }

  private val viewport = SurfaceViewport(1080, 2400, 420)
  private val broker = FakeBroker()
  private val scheduler = FakeScheduler()
  private val phases = ArrayList<Phase>()
  private val session = MinusOneShellSession(broker, scheduler, onPhase = { phases += it })

  private fun live(id: Long = 7) {
    session.start(viewport)
    session.onConnected()
    session.onSurface(id)
  }

  @Test fun suspendedPackageShowsNativeFeedUntilTheReplacementArrives() {
    live(42)
    assertFalse(session.onSuspended(41))
    assertFalse(session.showsPlaceholder)
    assertTrue(session.onSuspended(42))
    assertTrue(session.showsPlaceholder)
    session.onProgress(1f, visible = true)
    assertEquals(false, session.pushedDormant)
    session.onSurface(42)
    assertFalse(session.showsPlaceholder)
    assertTrue(scheduler.pending.isEmpty())
  }

  @Test fun connectsAttachesAndGoesLive() {
    assertTrue(session.showsPlaceholder)
    session.start(viewport)
    assertEquals(Phase.BINDING, session.phase)
    session.onConnected()
    assertEquals(Phase.ATTACHING, session.phase)
    assertTrue(session.showsPlaceholder)
    session.onSurface(42)
    assertEquals(Phase.LIVE, session.phase)
    assertFalse(session.showsPlaceholder)
    assertEquals(42L, session.sessionId)
    assertEquals(listOf("bind", "attach 1080x2400", "visible=false"), broker.calls)
    assertEquals(listOf(Phase.BINDING, Phase.ATTACHING, Phase.LIVE), phases)
  }

  @Test fun invalidViewportNeverStarts() {
    session.start(SurfaceViewport(0, 2400, 420))
    session.start(SurfaceViewport(1080, 2400, 420, imeBottomPx = -1))
    assertEquals(Phase.IDLE, session.phase)
    assertTrue(broker.calls.isEmpty())
  }

  @Test fun viewportChangesAreSyncedOnceAndDeduplicated() {
    live()
    session.start(viewport)                    // same size: no call
    session.onViewport(viewport.copy(imeBottomPx = 900))
    session.onViewport(viewport.copy(imeBottomPx = 900))
    session.onViewport(viewport.copy(widthPx = 1200))
    assertEquals(listOf("viewport 1080x2400 ime=900", "viewport 1200x2400 ime=0"), broker.calls.filter { it.startsWith("viewport") })
    assertEquals(1, broker.count("bind"))
  }

  @Test fun viewportBeforeConnectIsUsedForAttach() {
    session.start(viewport)
    session.onViewport(viewport.copy(heightPx = 2000))
    assertEquals(0, broker.count("viewport"))
    session.onConnected()
    assertTrue(broker.calls.contains("attach 1080x2000"))
  }

  @Test fun visibilityIsSentOnlyWhenOnScreenFlips() {
    live()
    broker.calls.clear()
    for (i in 1..100) session.onProgress(i / 100f) // swipe in
    for (i in 99 downTo 0) session.onProgress(i / 100f) // and out
    assertEquals(listOf("visible=true", "visible=false"), broker.calls)
    assertEquals(true, session.pushedDormant)
  }

  @Test fun offScreenMarksTheSurfaceDormant() {
    live()
    session.onProgress(1f)
    assertEquals(false, session.pushedDormant)
    session.onProgress(0f)
    assertEquals(true, session.pushedDormant)
    session.onProgress(0.5f, visible = false)
    assertEquals(true, session.pushedDormant)
    assertEquals("visible=false", broker.calls.last())
  }

  @Test fun reconnectRepushesTheCurrentVisibility() {
    live()
    session.onProgress(1f)
    session.onBrokerDied()
    scheduler.runAll()
    session.onConnected()
    // The new connection hears the page is on-screen even though nothing changed locally.
    assertEquals("visible=true", broker.calls.last())
  }

  @Test fun brokerDeathShowsPlaceholderAndBacksOffExponentially() {
    live()
    session.onProgress(1f)
    session.onBrokerDied()
    assertEquals(Phase.BACKOFF, session.phase)
    assertTrue(session.showsPlaceholder)
    assertEquals(-1L, session.sessionId)
    for (n in 1..7) {
      scheduler.runAll()
      assertEquals(Phase.BINDING, session.phase)
      session.onBrokerDied()
    }
    assertEquals(listOf(500L, 1000L, 2000L, 4000L, 8000L, 16000L, 30000L, 30000L), scheduler.delays)
  }

  @Test fun successfulSurfaceResetsTheBackoff() {
    live()
    session.onProgress(1f)
    session.onBrokerDied(); scheduler.runAll()
    session.onBrokerDied(); scheduler.runAll()
    session.onConnected(); session.onSurface(9)
    session.onBrokerDied()
    assertEquals(listOf(500L, 1000L, 500L), scheduler.delays)
  }

  @Test fun repeatedDeathNoticesScheduleOneRetry() {
    live()
    session.onBrokerDied()
    session.onBrokerDied()      // onServiceDisconnected + binderDied for the same death
    assertEquals(1, scheduler.pending.size)
  }

  @Test fun throwingBrokerCallsDegradeInsteadOfCrashing() {
    live()
    broker.throwOn = "visible"
    session.onProgress(1f)      // DeadObjectException equivalent
    assertEquals(Phase.BACKOFF, session.phase)
    broker.throwOn = "attach"
    scheduler.runAll()
    session.onConnected()
    assertEquals(Phase.BACKOFF, session.phase)
    broker.throwOn = "bind"
    scheduler.runAll()
    assertEquals(Phase.BACKOFF, session.phase)
    broker.throwOn = null
    scheduler.runAll()
    session.onConnected(); session.onSurface(3)
    assertEquals(Phase.LIVE, session.phase)
  }

  @Test fun refusedBindBacksOff() {
    broker.bindResult = false
    session.start(viewport)
    assertEquals(Phase.BACKOFF, session.phase)
    assertEquals(1, scheduler.pending.size)
  }

  @Test fun retryDueWhileOffScreenParksUntilShown() {
    live()
    session.onProgress(0f)
    session.onBrokerDied()
    scheduler.runAll()
    assertEquals(Phase.PARKED, session.phase)
    val binds = broker.count("bind")
    session.onProgress(0f)
    assertEquals(binds, broker.count("bind"))
    session.onProgress(0.1f)
    assertEquals(Phase.BINDING, session.phase)
    assertEquals(binds + 1, broker.count("bind"))
  }

  @Test fun brokerErrorsAreRetriedButPermanentOnesStop() {
    live()
    session.onProgress(1f)
    session.onError(TakuSurfaceBrokerWire.ERR_SURFACE_CREATE_FAILED)
    assertEquals(Phase.BACKOFF, session.phase)
    scheduler.runAll()
    session.onConnected()
    session.onError(TakuSurfaceBrokerWire.ERR_UNSUPPORTED_SDK)
    assertEquals(Phase.UNAVAILABLE, session.phase)
    assertTrue(scheduler.pending.isEmpty())
    session.onBrokerDied()
    session.onProgress(1f)
    assertEquals(Phase.UNAVAILABLE, session.phase)
    assertEquals(TakuSurfaceBrokerWire.ERR_UNSUPPORTED_SDK, session.lastError)
  }

  @Test fun versionMismatchIsPermanent() {
    session.start(viewport); session.onConnected()
    session.onError(TakuSurfaceBrokerWire.ERR_VERSION_MISMATCH)
    assertEquals(Phase.UNAVAILABLE, session.phase)
  }

  @Test fun staleSurfaceAfterDeathIsIgnored() {
    live()
    session.onBrokerDied()
    session.onSurface(99)
    assertEquals(Phase.BACKOFF, session.phase)
    assertEquals(-1L, session.sessionId)
  }

  @Test fun stopDetachesUnbindsAndCancelsRetry() {
    live()
    session.stop()
    assertEquals(listOf("detach", "unbind"), broker.calls.takeLast(2))
    assertEquals(Phase.STOPPED, session.phase)
    session.onBrokerDied()
    session.onError(3)
    assertEquals(Phase.STOPPED, session.phase)

    val other = MinusOneShellSession(broker, scheduler)
    other.start(viewport); other.onBrokerDied()
    assertEquals(1, scheduler.pending.size)
    other.stop()
    assertTrue(scheduler.pending.isEmpty())
  }

  @Test fun stopToleratesADeadBroker() {
    live()
    broker.throwOn = "detach"
    session.stop()
    assertEquals(Phase.STOPPED, session.phase)
    assertTrue(scheduler.pending.isEmpty())
  }

  @Test fun imeStateOnlyReachesAConnectedBroker() {
    session.imeState(true)
    assertTrue(broker.calls.isEmpty())
    live()
    session.imeState(false)
    assertEquals("ime=false", broker.calls.last())
  }

  @Test fun backoffCapsAndResets() {
    val b = ReconnectBackoff(baseMs = 100, capMs = 1000)
    assertEquals(listOf(100L, 200L, 400L, 800L, 1000L, 1000L), List(6) { b.next() })
    repeat(100) { b.next() }
    assertEquals(1000L, b.next())
    b.reset()
    assertEquals(100L, b.next())
  }
}
