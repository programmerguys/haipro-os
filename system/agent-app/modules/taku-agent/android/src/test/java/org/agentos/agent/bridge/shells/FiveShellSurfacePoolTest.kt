package org.agentos.agent.bridge.shells

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.agentos.agent.bridge.hotbundle.CommitResult
import org.agentos.agent.bridge.hotbundle.HotBundleSlotManager
import org.agentos.agent.bridge.hotbundle.HotBundleVerifier
import org.agentos.agent.bridge.hotbundle.HotCutAnimationBarrier
import org.agentos.agent.bridge.hotbundle.HotCutCoordinator
import org.agentos.agent.bridge.hotbundle.HotCutStateSnapshot
import org.agentos.agent.bridge.hotbundle.LaunchPlan
import org.agentos.agent.bridge.hotbundle.SlotStatus
import org.agentos.agent.bridge.hotbundle.StageResult
import org.agentos.agent.bridge.hotbundle.SurfaceController
import org.agentos.agent.bridge.hotbundle.SurfaceLazyInvalidationRegistry
import org.agentos.agent.bridge.hotbundle.TestSigner
import org.agentos.agent.bridge.hotbundle.bundleBytes
import org.agentos.agent.bridge.hotbundle.stream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A shell that records what the pool asked of it; [failOn] makes chosen callbacks throw. */
private class FakeShell(
  override val shell: OsShell,
  var host: Any?,
  val failOn: MutableSet<String> = HashSet(),
) : ShellSurface {
  val calls = ArrayList<String>()
  override val reactHost: Any? get() = host
  private fun call(name: String) {
    calls += name
    if (name in failOn) throw IllegalStateException("$name broke")
  }
  override fun detachForCut() = call("detach")
  override fun remount() = call("remount")
  override fun onCutStarted(visible: Boolean) = call(if (visible) "started:visible" else "started:hidden")
  override fun onCutCompleted() = call("completed")
  override fun onCutAborted() = call("aborted")
  override fun onQuarantined() = call("quarantined")
}

class FiveShellSurfacePoolTest {
  @get:Rule val tmp = TemporaryFolder()

  private val theHost = Any()
  private val registry = SurfaceLazyInvalidationRegistry()
  private val logs = ArrayList<String>()
  private val pool = FiveShellSurfacePool(registry, { theHost }, log = { logs += it })
  private val shells = OsShell.entries.associateWith { FakeShell(it, theHost) }

  private fun registerAll(visible: Set<OsShell> = setOf(OsShell.DESKTOP_CAPSULE)) {
    for ((shell, fake) in shells) assertEquals(FiveShellSurfacePool.Registration.REGISTERED, pool.register(fake, shell in visible))
  }

  // ------------------------------------------------------------------------------------- registration

  @Test fun allFiveShellsRegisterOnTheOneHostAndVisibilityReachesTheRegistry() {
    registerAll()
    assertEquals(5, pool.status().size)
    assertEquals(OsShell.entries.map { it.surfaceId }.toSet(), registry.snapshot().map { it.id }.toSet())
    assertEquals(listOf(OsShell.DESKTOP_CAPSULE.surfaceId), registry.snapshot().filter { it.foreground }.map { it.id })
    assertEquals(FiveShellSurfacePool.Wake.CURRENT, pool.setVisible(OsShell.EDGE_SIDEBAR, true))
    pool.setVisible(OsShell.DESKTOP_CAPSULE, false)
    assertEquals(setOf(OsShell.EDGE_SIDEBAR.surfaceId), registry.snapshot().filter { it.foreground }.map { it.id }.toSet())
    // Nothing was stale, so nothing was remounted.
    assertTrue(shells.values.all { it.calls.isEmpty() })
  }

  @Test fun aShellOnASecondReactHostIsRefused() {
    val rogue = FakeShell(OsShell.LOCKSCREEN, Any())
    assertEquals(FiveShellSurfacePool.Registration.REJECTED_SECOND_HOST, pool.register(rogue, true))
    assertTrue(registry.snapshot().isEmpty())
    assertTrue(logs.any { it.contains("red line 1") })
    // A native-only shell (no React surface right now) is fine.
    assertEquals(FiveShellSurfacePool.Registration.REGISTERED, pool.register(FakeShell(OsShell.LOCKSCREEN, null), true))
  }

  @Test fun aShellThatSwitchesToAnotherHostLaterIsNeverRemountedThere() {
    registerAll(visible = emptySet())
    registry.beginCut().also { registry.markDetached(OsShell.EDGE_SIDEBAR.surfaceId); registry.completeCut(it) }
    val sidebar = shells.getValue(OsShell.EDGE_SIDEBAR)
    sidebar.host = Any()
    assertEquals(FiveShellSurfacePool.Wake.REFUSED, pool.setVisible(OsShell.EDGE_SIDEBAR, true))
    assertFalse("remount" in sidebar.calls)
    assertEquals(FiveShellSurfacePool.Health.DEGRADED, pool.health(OsShell.EDGE_SIDEBAR))
  }

  // ------------------------------------------------------------------------------- sync hot cut (real)

  private val signer = TestSigner()
  private var now = 9_000_000L
  private val reloads = ArrayList<LaunchPlan>()
  private val manager by lazy { HotBundleSlotManager(File(tmp.root, "hot_slots"), HotBundleVerifier(signer.trust), { now }) }
  private lateinit var barrier: HotCutAnimationBarrier

  private fun coordinator(controller: SurfaceController = pool): HotCutCoordinator {
    barrier = HotCutAnimationBarrier({ t, _ -> barrier.onQuiesced(t, 0, 0, false); true }, 200)
    return HotCutCoordinator(manager, barrier, registry, HotCutStateSnapshot(File(tmp.root, "state.kv")), controller,
      { reloads += it }, { now }, listener = { pool })
  }

  private fun readyToCut() {
    for ((id, index) in listOf("b1" to 1L, "b2" to 2L)) {
      val bytes = bundleBytes(id)
      assertTrue(manager.stage(signer.envelope(id, bytes, index), bytes.stream()) is StageResult.Staged)
      if (id == "b1") { now += 5; manager.resolveForLaunch(); assertTrue(manager.commitReady("b1") is CommitResult.Committed) }
    }
    now += 100
  }

  @Test fun aCutRemountsTheVisibleShellNowAndLeavesOffscreenShellsStaleUntilTheyWake() {
    registerAll(visible = setOf(OsShell.DESKTOP_CAPSULE))
    readyToCut()
    val cut = coordinator()
    val outcome = cut.hotCut() as HotCutCoordinator.Outcome.Started
    assertEquals(listOf(OsShell.DESKTOP_CAPSULE.surfaceId), outcome.cut.remount)
    assertEquals(1, reloads.size)
    assertEquals(SlotStatus.TRIAL, manager.state().status)
    // Visible: told the cut started (the reload remounts it). Off screen: detached, not remounted.
    assertEquals(listOf("started:visible"), shells.getValue(OsShell.DESKTOP_CAPSULE).calls)
    for (shell in OsShell.entries - OsShell.DESKTOP_CAPSULE) {
      assertEquals(listOf("detach", "started:hidden"), shells.getValue(shell).calls)
      assertTrue(registry.isDirty(shell.surfaceId))
    }
    now += 200; cut.onCommitReady(); now += 16; cut.onFirstFrame()
    assertEquals(listOf("started:visible", "completed"), shells.getValue(OsShell.DESKTOP_CAPSULE).calls)
    assertFalse(registry.isDirty(OsShell.DESKTOP_CAPSULE.surfaceId))
    // The lock screen comes on later: only now is it remounted, once.
    assertEquals(FiveShellSurfacePool.Wake.REMOUNT, pool.setVisible(OsShell.LOCKSCREEN, true))
    assertEquals(FiveShellSurfacePool.Wake.CURRENT, pool.setVisible(OsShell.LOCKSCREEN, true))
    assertEquals(listOf("detach", "started:hidden", "remount"), shells.getValue(OsShell.LOCKSCREEN).calls)
    assertFalse(registry.isDirty(OsShell.LOCKSCREEN.surfaceId))
    // The others stay stale and cost nothing until shown.
    assertTrue(registry.isDirty(OsShell.EDGE_SIDEBAR.surfaceId))
    assertEquals(1, pool.status().first { it.shell == OsShell.LOCKSCREEN }.remounts)
  }

  @Test fun oneShellThrowingDuringACutLeavesTheOtherFourAndTheCoordinatorWorking() {
    registerAll(visible = setOf(OsShell.MINUS_ONE))
    shells.getValue(OsShell.EDGE_SIDEBAR).failOn += setOf("detach", "started:hidden", "remount")
    readyToCut()
    val cut = coordinator()
    assertTrue(cut.hotCut() is HotCutCoordinator.Outcome.Started)
    assertEquals(1, reloads.size)
    for (shell in listOf(OsShell.DESKTOP_CAPSULE, OsShell.VOICE_LIVE, OsShell.LOCKSCREEN)) {
      assertEquals(listOf("detach", "started:hidden"), shells.getValue(shell).calls)
    }
    assertEquals(FiveShellSurfacePool.Health.DEGRADED, pool.health(OsShell.EDGE_SIDEBAR))
    now += 200; cut.onCommitReady(); now += 16; cut.onFirstFrame()
    assertEquals(listOf("started:visible", "completed"), shells.getValue(OsShell.MINUS_ONE).calls)
    assertEquals(FiveShellSurfacePool.Health.OK, pool.health(OsShell.MINUS_ONE))
    // Third strike (the remount on wake) quarantines it: it leaves the registry and falls back.
    assertEquals(FiveShellSurfacePool.Wake.REMOUNT, pool.setVisible(OsShell.EDGE_SIDEBAR, true))
    assertEquals(FiveShellSurfacePool.Health.QUARANTINED, pool.health(OsShell.EDGE_SIDEBAR))
    assertTrue("quarantined" in shells.getValue(OsShell.EDGE_SIDEBAR).calls)
    assertNull(registry.snapshot().firstOrNull { it.id == OsShell.EDGE_SIDEBAR.surfaceId })
    assertEquals(FiveShellSurfacePool.Wake.REFUSED, pool.setVisible(OsShell.EDGE_SIDEBAR, true))
    // The other shells still wake normally.
    assertEquals(FiveShellSurfacePool.Wake.REMOUNT, pool.setVisible(OsShell.VOICE_LIVE, true))
    // The next cut skips the quarantined shell entirely, and still runs.
    stageAndCommitNext("b2", "b3", 3)
    val before = shells.getValue(OsShell.EDGE_SIDEBAR).calls.size
    assertTrue(cut.hotCut() is HotCutCoordinator.Outcome.Started)
    assertEquals(before, shells.getValue(OsShell.EDGE_SIDEBAR).calls.size)
    // Let back in: it is stale (rebuilt on its next wake), and cuts include it again.
    pool.reset(OsShell.EDGE_SIDEBAR)
    shells.getValue(OsShell.EDGE_SIDEBAR).failOn.clear()
    assertEquals(FiveShellSurfacePool.Wake.REMOUNT, pool.setVisible(OsShell.EDGE_SIDEBAR, true))
    assertEquals(FiveShellSurfacePool.Health.OK, pool.health(OsShell.EDGE_SIDEBAR))
  }

  private fun stageAndCommitNext(current: String, next: String, index: Long) {
    now += 5
    assertTrue(manager.commitReady(current) is CommitResult.Committed)
    val bytes = bundleBytes(next)
    assertTrue(manager.stage(signer.envelope(next, bytes, index), bytes.stream()) is StageResult.Staged)
    now += 100
  }

  @Test fun aShellThatHangsOnTheMainThreadCannotStallTheCut() {
    val main = Executors.newSingleThreadExecutor()
    val hang = CountDownLatch(1)
    val asyncPool = FiveShellSurfacePool(registry, { theHost }, dispatch = { main.execute(it) })
    val stuck = object : ShellSurface {
      override val shell = OsShell.VOICE_LIVE
      override val reactHost: Any? = theHost
      override fun detachForCut() { hang.await(10, TimeUnit.SECONDS) }
      override fun remount() {}
    }
    asyncPool.register(stuck, visible = false)
    asyncPool.register(FakeShell(OsShell.MINUS_ONE, theHost), visible = true)
    readyToCut()
    barrier = HotCutAnimationBarrier({ t, _ -> barrier.onQuiesced(t, 0, 0, false); true }, 200)
    val cut = HotCutCoordinator(manager, barrier, registry, null, asyncPool, { reloads += it }, { now }, listener = { asyncPool })
    val started = System.nanoTime()
    assertTrue(cut.hotCut() is HotCutCoordinator.Outcome.Started)
    assertTrue("cut took ${(System.nanoTime() - started) / 1_000_000} ms", System.nanoTime() - started < TimeUnit.SECONDS.toNanos(2))
    assertEquals(1, reloads.size)
    hang.countDown()
    main.shutdown()
    assertTrue(main.awaitTermination(5, TimeUnit.SECONDS))
  }

  @Test fun anAbandonedCutTellsEveryShellAndKeepsAttachedShellsCurrent() {
    registerAll(visible = setOf(OsShell.MINUS_ONE))
    readyToCut()
    val cut = coordinator()
    assertTrue(cut.hotCut() is HotCutCoordinator.Outcome.Started)
    cut.onRolledBack()
    assertTrue(shells.values.all { it.calls.last() == "aborted" })
    // Detached shells stay stale and rebuild on wake (always correct after a rollback reload).
    assertTrue(registry.isDirty(OsShell.LOCKSCREEN.surfaceId))
  }

  @Test fun membersOfOtherOwnersAreDetachedUnderTheSameGuard() {
    val stopped = ArrayList<String>()
    pool.registerOwner("card:", object : SurfaceController {
      override fun detach(id: String) { stopped += id; if (id == "card:bad") error("card broke") }
    })
    registry.register("card:a", false); registry.register("card:bad", false); registry.register("card:fg", true)
    registerAll(visible = emptySet())
    readyToCut()
    assertTrue(coordinator().hotCut() is HotCutCoordinator.Outcome.Started)
    assertEquals(listOf("card:a", "card:bad"), stopped)
    assertTrue(shells.values.all { "detach" in it.calls })
    assertTrue(logs.any { it.contains("card:bad") })
  }

  @Test fun statusIsReadableAsJson() {
    registerAll()
    val json = pool.statusJson()
    assertEquals(5, json.getJSONArray("shells").length())
    assertEquals("OK", json.getJSONArray("shells").getJSONObject(0).getString("health"))
  }

  /** Red line 1 as a gate: no file of the pool, the shells or Home's shell glue may build a ReactHost. */
  @Test fun noShellSourceCreatesAReactHost() {
    val forbidden = listOf("ReactHostImpl(", "DefaultReactHost", "getDefaultReactHost", "ReactNativeHost(", "ReactInstanceManager", "TakuReactHost(", "react-refresh")
    val shells = File("src/main/java/org/agentos/agent/bridge/shells").listFiles { f -> f.extension == "kt" }!!.toList()
    val home = File("../../taku-home/android/src/main/java/org/agentos/agent/home")
    val files = shells + listOf(File(home, "assistant/VoiceLiveShell.kt"))
    assertTrue(shells.size >= 6)
    for (file in files) {
      assertTrue(file.path, file.isFile)
      val text = file.readText()
      for (word in forbidden) assertFalse("${file.name} must not use $word", text.contains(word))
    }
  }

  @Test fun flagsAreOffByDefaultAndPerShell() {
    val none = { _: String -> false }
    assertFalse(FiveShellFlags.poolEnabled(none))
    assertTrue(OsShell.entries.none { FiveShellFlags.shellEnabled(it, none) })
    val files = setOf(FiveShellFlags.POOL_FILE, OsShell.LOCKSCREEN.flagFile)
    assertTrue(FiveShellFlags.shellEnabled(OsShell.LOCKSCREEN) { it in files })
    assertFalse(FiveShellFlags.shellEnabled(OsShell.EDGE_SIDEBAR) { it in files })
    // A shell switch without the pool switch does nothing.
    assertFalse(FiveShellFlags.shellEnabled(OsShell.LOCKSCREEN) { it == OsShell.LOCKSCREEN.flagFile })
    // The -1 page keeps its own existing switch.
    assertEquals("minus_one_surface", OsShell.MINUS_ONE.flagFile)
    val desktop = setOf(FiveShellFlags.POOL_FILE, "live_home_surface")
    assertTrue(FiveShellFlags.shellEnabled(OsShell.MINUS_ONE, desktop::contains))
    assertFalse(FiveShellFlags.shellEnabled(OsShell.MINUS_ONE) { it == "live_home_surface" })
    assertFalse(FiveShellFlags.shellEnabled(OsShell.EDGE_SIDEBAR, desktop::contains))
  }
}
