package org.agentos.agent.home.minusone

import java.io.File
import org.agentos.agent.home.minusone.MinusOneShellSession.Phase
import org.junit.Assert.*
import org.junit.Test

/**
 * Regression for the white -1 page: swipe to desktop page 2 and back, and the -1 page came back empty.
 *
 * HorizontalPager drops pages beyond beyondViewportPageCount (1) from composition, so on page 2 the
 * -1 page left it and its SurfaceView was detached. Android's SurfaceView releases its child
 * SurfacePackage in onDetachedFromWindow and never re-parents it, while the session still read LIVE
 * and the placeholder stayed hidden: an empty surface over the page, forever.
 *
 * Fix, pinned here: (1) the SurfaceView lives in MinusOneSurfaceLayer, outside the pager, so paging
 * never detaches it; (2) if it detaches anyway, the session ends and the next attach builds a fresh surface.
 */
class MinusOneSurfaceReattachTest {
  private class FakeBroker : TakuSurfaceBroker {
    val calls = ArrayList<String>()
    override fun bind(): Boolean { calls += "bind"; return true }
    override fun unbind() { calls += "unbind" }
    override fun attach(viewport: SurfaceViewport) { calls += "attach" }
    override fun updateViewport(viewport: SurfaceViewport) { calls += "viewport" }
    override fun setVisibility(visible: Boolean, progress: Float) { calls += "visible=$visible" }
    override fun detach() { calls += "detach" }
    override fun imeState(shown: Boolean) { calls += "ime=$shown" }
  }

  private class FakeScheduler : ShellScheduler {
    val pending = ArrayList<() -> Unit>()
    override fun schedule(delayMs: Long, block: () -> Unit): () -> Unit { pending += block; return { pending.remove(block) } }
  }

  private val viewport = SurfaceViewport(1080, 2400, 420)
  private val broker = FakeBroker()
  private val scheduler = FakeScheduler()
  private val session = MinusOneShellSession(broker, scheduler)

  private fun goLive(id: Long) { session.start(viewport); session.onConnected(); session.onSurface(id) }

  @Test fun detachedHostNeverStaysLive() {
    goLive(1)
    broker.calls.clear()
    session.onHostDetached()
    assertEquals(Phase.STOPPED, session.phase)
    assertTrue("a detached host must show the placeholder, not an empty surface", session.showsPlaceholder)
    assertEquals(-1L, session.sessionId)
    // The provider frees the surface the host can no longer show.
    assertEquals(listOf("detach", "unbind"), broker.calls)
  }

  @Test fun reattachedHostGetsAFreshSurface() {
    goLive(1)
    session.onHostDetached()
    broker.calls.clear()
    // The view is back in the window with a size: attach listener / layout listener call start.
    session.start(viewport)
    assertEquals(Phase.BINDING, session.phase)
    session.onConnected()
    session.onSurface(2)
    assertEquals(Phase.LIVE, session.phase)
    assertEquals(2L, session.sessionId)
    assertEquals(listOf("bind", "attach", "visible=false"), broker.calls)
  }

  @Test fun repeatedTripsNeverStackSessions() {
    goLive(1)
    repeat(5) { i ->
      session.onHostDetached()
      goLive(10L + i)
      assertEquals(Phase.LIVE, session.phase)
    }
    assertEquals(broker.calls.count { it == "bind" }, broker.calls.count { it == "unbind" } + 1)
    assertEquals(broker.calls.count { it == "attach" }, broker.calls.count { it == "detach" } + 1)
  }

  @Test fun detachDuringBackoffCancelsTheRetry() {
    goLive(1)
    session.onBrokerDied()
    assertEquals(Phase.BACKOFF, session.phase)
    assertEquals(1, scheduler.pending.size)
    session.onHostDetached()
    assertEquals(Phase.STOPPED, session.phase)
    assertTrue("no reconnect may fire for a detached host", scheduler.pending.isEmpty())
  }

  @Test fun detachIsANoOpWhenIdleStoppedOrUnavailable() {
    session.onHostDetached()
    assertEquals(Phase.IDLE, session.phase)
    session.start(viewport); session.onConnected()
    session.onError(TakuSurfaceBrokerWire.ERR_VERSION_MISMATCH)
    assertEquals(Phase.UNAVAILABLE, session.phase)
    broker.calls.clear()
    session.onHostDetached()
    assertEquals("a permanent failure must not turn into a retry on the next attach", Phase.UNAVAILABLE, session.phase)
    assertTrue(broker.calls.isEmpty())
  }

  /** The surface outside the pager sits exactly where the pager would place the -1 page. */
  @Test fun surfaceOffsetTracksTheMinusOnePage() {
    assertEquals(0f, MinusOneMotion.offsetFraction(1f), 0f)
    assertEquals(-1f, MinusOneMotion.offsetFraction(0f), 0f)
    assertEquals(-1f, MinusOneMotion.offsetFraction(Float.NaN), 0f)
    for (i in 0..100) {
      val position = i / 100f // pager position between the -1 page (0) and desktop page 1
      val page = position.toInt()
      val frac = position - page
      assertEquals("at $position", -position, MinusOneMotion.offsetFraction(MinusOneMotion.progress(page, frac)), 1e-6f)
    }
    // Every page from 1 on, however far: one page off to the start, never further.
    for (page in 1..12) assertEquals(-1f, MinusOneMotion.offsetFraction(MinusOneMotion.progress(page, 0f)), 0f)
    // Overscroll past the -1 page keeps the surface in place.
    assertEquals(0f, MinusOneMotion.offsetFraction(MinusOneMotion.progress(0, -0.3f)), 0f)
  }

  private val homeScreen = File("src/main/java/org/agentos/agent/home/ui/HomeScreen.kt").readText()
  private val shell = File("src/main/java/org/agentos/agent/home/minusone/MinusOneSurfaceShell.kt").readText()

  /** Red line: the SurfaceView must never be composed inside a pager page. */
  @Test fun surfaceViewLivesOutsideThePager() {
    val layerCall = "if (minusOne != null) MinusOneSurfaceLayer(minusOne, pager, PAGE_MINUS_ONE)"
    assertEquals(1, Regex(Regex.escape(layerCall)).findAll(homeScreen).count())
    val pagerStart = homeScreen.indexOf("HorizontalPager(")
    assertTrue("the layer is composed under (before) the pager, so the pager keeps the touches", homeScreen.indexOf(layerCall) in 0 until pagerStart)
    val pageContent = homeScreen.substring(pagerStart).substringBefore("// The desktop's navigation state")
    assertFalse(pageContent.contains("MinusOneSurfaceLayer"))
    assertFalse(pageContent.contains("surfaceView"))
    // The page itself only draws the blur and the placeholder.
    val pageShell = shell.substringAfter("fun MinusOneSurfaceShell(")
    assertFalse("no AndroidView in the paged shell", pageShell.contains("AndroidView("))
    assertEquals("exactly one AndroidView hosts the SurfaceView", 1, Regex("""AndroidView\(""").findAll(shell).count())
    assertTrue(shell.substringAfter("fun MinusOneSurfaceLayer(").substringBefore("fun MinusOneSurfaceShell(").contains("factory = { host.surfaceView"))
  }

  /** Red line: a detached SurfaceView ends the session and drops the released package. */
  @Test fun detachListenerEndsTheSession() {
    val detached = shell.substringAfter("override fun onViewDetachedFromWindow(v: View) {").substringBefore("})")
    assertTrue(detached, detached.contains("session.onHostDetached()"))
    assertTrue(detached, detached.contains("dropSurface()"))
    val attached = shell.substringAfter("override fun onViewAttachedToWindow(v: View) {").substringBefore("override fun onViewDetachedFromWindow")
    assertTrue(attached, attached.contains("viewport(v)?.let(session::start)"))
  }
}
