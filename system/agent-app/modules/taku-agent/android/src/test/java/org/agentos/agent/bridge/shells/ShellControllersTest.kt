package org.agentos.agent.bridge.shells

import org.agentos.agent.bridge.shells.DesktopCapsuleShell.Track as Capsule
import org.agentos.agent.bridge.shells.EdgeSidebarShell.State as Sidebar
import org.agentos.agent.bridge.shells.LockscreenDualTrackShell.Display
import org.agentos.agent.bridge.shells.LockscreenDualTrackShell.Track as Lock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

private val HOST = Any()

class DesktopCapsuleShellTest {
  private class Port(var frame: Boolean = true, var reactOk: Boolean = true) : DesktopCapsuleShell.Port {
    val log = ArrayList<String>()
    override fun hasGenUiFrame() = frame
    override fun showGenUi() { log += "L1 on" }
    override fun hideGenUi() { log += "L1 off" }
    override fun startReact(): Boolean { log += "L2 start"; return reactOk }
    override fun stopReact() { log += "L2 stop" }
  }

  @Test fun l1IsTheDefaultTrackAndL2IsUsedWhenTheContentAsks() {
    val port = Port()
    val capsule = DesktopCapsuleShell(port) { HOST }
    capsule.onGenUiFrame()
    assertEquals(Capsule.L1_GENUI, capsule.shown)
    assertNull(capsule.reactHost)
    capsule.prefer(Capsule.L2_REACT)
    assertEquals(Capsule.L2_REACT, capsule.shown)
    assertSame(HOST, capsule.reactHost)
    capsule.prefer(Capsule.L1_GENUI)
    assertEquals(Capsule.L1_GENUI, capsule.shown)
    assertEquals(listOf("L1 on", "L2 start", "L1 off", "L2 stop", "L1 on"), port.log)
  }

  @Test fun noReactHostFallsBackToL1() {
    val capsule = DesktopCapsuleShell(Port(reactOk = false)) { HOST }
    capsule.prefer(Capsule.L2_REACT)
    assertEquals(Capsule.L1_GENUI, capsule.shown)
  }

  @Test fun aVisibleL2CapsuleIsBridgedByL1AcrossTheCutAndNeverBlanks() {
    val port = Port()
    val capsule = DesktopCapsuleShell(port) { HOST }
    capsule.prefer(Capsule.L2_REACT)
    port.log.clear()
    capsule.onCutStarted(visible = true)
    assertTrue(capsule.bridging)
    assertEquals(listOf("L1 on"), port.log)
    capsule.onCutCompleted()
    assertFalse(capsule.bridging)
    assertEquals(Capsule.L2_REACT, capsule.shown)
    assertEquals(listOf("L1 on", "L1 off"), port.log)
  }

  @Test fun offscreenAtTheCutStopsReactAndRestartsItOnWake() {
    val port = Port()
    val capsule = DesktopCapsuleShell(port) { HOST }
    capsule.prefer(Capsule.L2_REACT)
    port.log.clear()
    capsule.detachForCut()
    capsule.onCutStarted(visible = false)
    assertNull(capsule.reactHost)
    capsule.remount()
    assertEquals(listOf("L2 stop", "L2 start"), port.log)
    assertEquals(Capsule.L2_REACT, capsule.shown)
  }

  @Test fun quarantineKeepsTheCapsuleOnL1AndOffReact() {
    val port = Port()
    val capsule = DesktopCapsuleShell(port) { HOST }
    capsule.prefer(Capsule.L2_REACT)
    capsule.onQuarantined()
    assertEquals(Capsule.L1_GENUI, capsule.shown)
    capsule.prefer(Capsule.L2_REACT)
    assertEquals(Capsule.L1_GENUI, capsule.shown)
    assertNull(capsule.reactHost)
  }
}

class EdgeSidebarShellTest {
  private class Port : EdgeSidebarShell.Port {
    val windows = ArrayList<EdgeSidebarShell.WindowSpec>()
    var shownProgress = 0f
    var react = 0
    var placeholder = false
    override fun applyWindow(spec: EdgeSidebarShell.WindowSpec) { windows += spec }
    override fun setProgress(progress: Float) { shownProgress = progress }
    override fun startReact(): Boolean { react += 1; return true }
    override fun stopReact() { react -= 1 }
    override fun showPlaceholder() { placeholder = true }
  }

  private val config = EdgeSidebarShell.Config(side = EdgeSidebarShell.Side.RIGHT, screenWidthPx = 1000, edgeWidthPx = 20, panelWidthPx = 800)

  @Test fun onlyTouchesStartingInTheEdgeStripAreClaimedAndFocusStaysBelowUntilOpen() {
    val port = Port()
    val visible = ArrayList<Boolean>()
    val sidebar = EdgeSidebarShell(port, { HOST }, config) { visible += it }
    assertEquals(EdgeSidebarShell.WindowSpec(focusable = false, touchableWidthPx = 20, watchOutside = false), port.windows.last())
    assertFalse(sidebar.onDown(500f))   // the app's own touch
    assertFalse(sidebar.onDown(970f))   // just outside the strip
    assertTrue(sidebar.onDown(990f))
    assertEquals(Sidebar.DRAGGING, sidebar.state)
    assertFalse(port.windows.last().focusable)   // dragging never steals focus from the app
    sidebar.onMove(590f)                          // 400 px in = half the panel
    assertEquals(0.5f, port.shownProgress, 0.001f)
    assertEquals(1, port.react)
    sidebar.onUp(0f)
    assertEquals(Sidebar.OPEN, sidebar.state)
    assertEquals(EdgeSidebarShell.WindowSpec(focusable = true, touchableWidthPx = 800, watchOutside = true), port.windows.last())
    sidebar.close()
    assertEquals(Sidebar.CLOSED, sidebar.state)
    assertFalse(port.windows.last().focusable)
    assertEquals(listOf(true, false), visible)
  }

  @Test fun flingsDecideRegardlessOfPosition() {
    val sidebar = EdgeSidebarShell(Port(), { HOST }, config)
    sidebar.onDown(995f); sidebar.onMove(950f); sidebar.onUp(-3000f)   // fast toward open
    assertEquals(Sidebar.OPEN, sidebar.state)
    sidebar.onDown(300f); sidebar.onMove(320f); sidebar.onUp(3000f)    // fast toward the edge
    assertEquals(Sidebar.CLOSED, sidebar.state)
    sidebar.onDown(995f); sidebar.onMove(900f); sidebar.onUp(0f)       // short and slow: back closed
    assertEquals(Sidebar.CLOSED, sidebar.state)
  }

  @Test fun leftSideMirrorsTheGeometry() {
    val sidebar = EdgeSidebarShell(Port(), { HOST }, config.copy(side = EdgeSidebarShell.Side.LEFT))
    assertFalse(sidebar.onDown(990f))
    assertTrue(sidebar.onDown(5f))
    sidebar.onMove(600f); sidebar.onUp(0f)
    assertEquals(Sidebar.OPEN, sidebar.state)
  }

  @Test fun hotCutWhileClosedStopsTheSurfaceAndTheNextRevealBuildsItOnce() {
    val port = Port()
    val sidebar = EdgeSidebarShell(port, { HOST }, config)
    sidebar.open(); sidebar.close()
    assertEquals(1, port.react)
    sidebar.detachForCut()
    assertEquals(0, port.react)
    assertNull(sidebar.reactHost)
    sidebar.open()             // reveal starts it on the new bundle …
    sidebar.remount()          // … so the pool's stale wake keeps it instead of rebuilding
    assertEquals(1, port.react)
    assertSame(HOST, sidebar.reactHost)
  }

  @Test fun quarantineShowsThePlaceholderButTheSidebarStillSlides() {
    val port = Port()
    val sidebar = EdgeSidebarShell(port, { HOST }, config)
    sidebar.onQuarantined()
    sidebar.open()
    assertTrue(port.placeholder)
    assertEquals(0, port.react)
    assertEquals(Sidebar.OPEN, sidebar.state)
  }
}

class LockscreenDualTrackShellTest {
  private class Port(var surfaceOk: Boolean = true) : LockscreenDualTrackShell.Port {
    val log = ArrayList<String>()
    override fun startSurface(): Boolean { log += "surface start"; return surfaceOk }
    override fun stopSurface() { log += "surface stop" }
    override fun postLiveUpdate(content: LockscreenDualTrackShell.LiveContent) { log += "live ${content.progress}" }
    override fun cancelLiveUpdate() { log += "live cancel" }
  }

  private val ride = LockscreenDualTrackShell.LiveContent("Ride", "3 min away", progress = 40, chip = "3 min")

  @Test fun screenOnUsesTheSurfaceAndDozeUsesALiveUpdateMakeBeforeBreak() {
    val port = Port()
    val visible = ArrayList<Boolean>()
    val lock = LockscreenDualTrackShell(port, { HOST }) { visible += it }
    lock.setContent(ride)
    assertEquals(Lock.NONE, lock.track)          // unlocked: not the lock screen's job
    lock.onDisplay(Display.ON_LOCKED)
    assertEquals(Lock.SURFACE, lock.track)
    assertSame(HOST, lock.reactHost)
    lock.onDisplay(Display.DOZE)
    assertEquals(Lock.LIVE_UPDATE, lock.track)
    assertNull(lock.reactHost)
    lock.onDisplay(Display.ON_LOCKED)
    assertEquals(Lock.SURFACE, lock.track)
    lock.onDisplay(Display.ON_UNLOCKED)
    assertEquals(Lock.NONE, lock.track)
    // Going dark posts the Live Update before the surface stops; waking starts the surface before cancelling.
    assertEquals(listOf("surface start", "live 40", "surface stop", "surface start", "live cancel", "surface stop"), port.log)
    assertEquals(listOf(true, false, true, false), visible)
  }

  @Test fun contentUpdatesWhileDozingUpdateTheLiveUpdateInPlace() {
    val port = Port()
    val lock = LockscreenDualTrackShell(port, { HOST })
    lock.onDisplay(Display.OFF)
    lock.setContent(ride)
    lock.setContent(ride.copy(progress = 80))
    assertEquals(listOf("live 40", "live 80"), port.log)
    lock.setContent(null)
    assertEquals(Lock.NONE, lock.track)
    assertEquals("live cancel", port.log.last())
  }

  @Test fun aSurfaceThatCannotStartDegradesToTheLiveUpdate() {
    val port = Port(surfaceOk = false)
    val lock = LockscreenDualTrackShell(port, { HOST })
    lock.setContent(ride)
    lock.onDisplay(Display.ON_LOCKED)
    assertEquals(Lock.LIVE_UPDATE, lock.track)
  }

  @Test fun aHotCutWhileDozingLeavesTheLiveUpdateAlone() {
    val port = Port()
    val lock = LockscreenDualTrackShell(port, { HOST })
    lock.setContent(ride)
    lock.onDisplay(Display.DOZE)
    port.log.clear()
    lock.detachForCut()
    lock.onCutStarted(visible = false)
    assertTrue(port.log.isEmpty())
    lock.onDisplay(Display.ON_LOCKED)    // wakes on the new bundle
    lock.remount()
    assertEquals(Lock.SURFACE, lock.track)
    assertEquals(listOf("surface start", "live cancel", "surface stop", "surface start"), port.log)
  }

  @Test fun quarantinedLockscreenStaysOnTheLiveUpdate() {
    val port = Port()
    val lock = LockscreenDualTrackShell(port, { HOST })
    lock.setContent(ride)
    lock.onDisplay(Display.ON_LOCKED)
    lock.onQuarantined()
    assertEquals(Lock.LIVE_UPDATE, lock.track)
    assertNull(lock.reactHost)
  }
}
