package org.agentos.agent.home

import org.agentos.agent.bridge.hotbundle.SurfaceLazyInvalidationRegistry
import org.agentos.agent.bridge.shells.FiveShellSurfacePool
import org.agentos.agent.bridge.shells.OsShell
import org.agentos.agent.home.assistant.AudioIoShim
import org.agentos.agent.home.assistant.VoiceLiveShell
import org.agentos.agent.home.ui.CardHotCutMembership
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Shell 4 (power-key live shell) with the real AudioIoShim: a hot cut never hangs up the call. */
class VoiceLiveShellTest {
  private var now = 1_000L
  private val deadlines = ArrayList<() -> Unit>()
  private val shim = AudioIoShim({ _, task -> deadlines += task; AudioIoShim.Cancel { deadlines.remove(task) } }, { now })
  private var call = true
  private val host = Any()
  private val registry = SurfaceLazyInvalidationRegistry()
  private val pool = FiveShellSurfacePool(registry, { host })

  private class Port(var surfaceOk: Boolean = true) : VoiceLiveShell.Port {
    val log = ArrayList<String>()
    override fun startSurface(): Boolean { log += "start"; return surfaceOk }
    override fun stopSurface() { log += "stop" }
    override fun showNativeCallBar() { log += "call bar" }
  }

  private fun shell(port: Port) = VoiceLiveShell(port, shim, { call }, { host }) { pool.setVisible(OsShell.VOICE_LIVE, it) }
    .also { pool.register(it, visible = false) }

  @Test fun aCutDuringACallArmsTheHoldSoTheReloadsTeardownIsDeferred() {
    val port = Port()
    val live = shell(port)
    live.onShow()
    val cut = registry.beginCut()
    pool.onCutStarted(cut)
    assertTrue(shim.armed)
    assertTrue(live.armedByShell)
    // The old runtime's module teardown (chat voice focus) arrives during the reload: held, not run.
    var hungUp = false
    assertTrue(shim.hold(AudioIoShim.CHAT_FOCUS, "thread-1") { hungUp = true })
    // The new runtime re-enters the same thread: adopted, the call never stopped.
    assertEquals(AudioIoShim.Attach.ADOPTED, shim.attach(AudioIoShim.CHAT_FOCUS, "thread-1"))
    registry.completeCut(cut)
    pool.onCutCompleted(cut)
    assertFalse(hungUp)
    assertFalse(live.armedByShell)
  }

  @Test fun noCallMeansNoArmAndAnAbortedCutDisarms() {
    val live = shell(Port())
    call = false
    val first = registry.beginCut()
    pool.onCutStarted(first)
    assertFalse(shim.armed)
    registry.abortCut(first)
    call = true
    val second = registry.beginCut()
    pool.onCutStarted(second)
    assertTrue(shim.armed)
    pool.onCutAborted(second)
    assertFalse(shim.armed)
    assertFalse(live.armedByShell)
  }

  @Test fun hiddenAtTheCutItsSurfaceIsRebuiltOnTheNextLongPress() {
    val port = Port()
    val live = shell(port)
    live.onShow(); live.onHide()
    val cut = registry.beginCut()
    pool.detach(OsShell.VOICE_LIVE.surfaceId); registry.markDetached(OsShell.VOICE_LIVE.surfaceId); registry.completeCut(cut)
    assertNull(live.reactHost)
    live.onShow()   // starts on the new bundle; the pool's stale wake keeps it instead of rebuilding
    assertEquals(listOf("start", "stop", "start"), port.log)
    assertFalse(registry.isDirty(OsShell.VOICE_LIVE.surfaceId))
  }

  @Test fun quarantinedTheCallKeepsANativeBar() {
    val port = Port()
    val live = shell(port)
    live.onShow()
    live.onQuarantined()
    assertEquals(listOf("start", "stop", "call bar"), port.log)
    assertNull(live.reactHost)
  }
}

/** Taku Home's card pool in the lazy invalidation: off-screen cards are stopped at a cut, not restarted. */
class CardHotCutMembershipTest {
  private val registry = SurfaceLazyInvalidationRegistry()
  private val pool = FiveShellSurfacePool(registry, { null })
  private val stopped = ArrayList<String>()
  private val cards = CardHotCutMembership(pool) { stopped += it }

  @Test fun offscreenCardsAreDetachedAndShownCardsAreRemountedByTheReload() {
    cards.created("c1"); cards.created("c2"); cards.created("TakuPanel:p")
    cards.hidden("c2"); cards.hidden("TakuPanel:p")
    val cut = registry.beginCut()
    assertEquals(listOf("card:c1"), cut.remount)
    for (id in cut.dirty) pool.detach(id)
    assertEquals(listOf("c2", "TakuPanel:p"), stopped)
    registry.completeCut(cut)
    assertFalse(cards.shown("c1"))
    // A card the pool still holds (detach did not reach it) is rebuilt when shown.
    assertTrue(cards.shown("c2"))
    cards.stopped("TakuPanel:p")
    assertTrue(registry.snapshot().none { it.id == "card:TakuPanel:p" })
  }

  @Test fun closeLeavesThePool() {
    cards.close()
    registry.register("card:x", false)
    pool.detach("card:x")
    assertTrue(stopped.isEmpty())
  }
}
