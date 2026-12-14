package org.agentos.agent.bridge.hotbundle

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Live-OS anti-brick fuses: APK-upgrade slot reset, the 10 s / 2-fault golden lock, the escape hatch. */
class HotBundleLiveHardeningTest {
  @get:Rule val tmp = TemporaryFolder()
  private val signer = TestSigner()
  private val time = ManualScheduler()
  private val root by lazy { File(tmp.root, "files/hot_slots") }
  /** A sibling of hot_slots holding user state that no fuse may ever touch. */
  private val minusOne by lazy { File(tmp.root, "files/minus_one_surface").apply { mkdirs(); File(this, "session.json").writeText("{\"keep\":true}") } }

  private fun manager(apk: String? = APK_1) =
    HotBundleSlotManager(root, HotBundleVerifier(signer.trust), { time.now }, apkFingerprint = apk)

  private fun HotBundleSlotManager.stageOk(buildId: String, rollbackIndex: Long): Slot {
    val bytes = bundleBytes(buildId)
    val result = stage(signer.envelope(buildId, bytes, rollbackIndex), bytes.stream())
    assertTrue("$result", result is StageResult.Staged)
    return (result as StageResult.Staged).slot
  }

  private fun HotBundleSlotManager.stageCode(buildId: String, rollbackIndex: Long): String {
    val bytes = bundleBytes(buildId)
    return (stage(signer.envelope(buildId, bytes, rollbackIndex), bytes.stream()) as StageResult.Rejected).code
  }

  private fun HotBundleSlotManager.ship(buildId: String, rollbackIndex: Long): LaunchPlan {
    stageOk(buildId, rollbackIndex)
    time.advance(10)
    val plan = resolveForLaunch()
    assertTrue(plan.trial)
    assertTrue(commitReady(buildId) is CommitResult.Committed)
    return plan
  }

  private fun slotDirs() = root.listFiles()!!.map { it.name }.filter { it.startsWith("slot_") }

  // ------------------------------------------------------------------------------ APK upgrade

  @Test fun aFreshInstallOnlyStampsTheFingerprint() {
    val m = manager()
    assertEquals(Slot.BUILTIN, m.resolveForLaunch().slot)
    assertEquals(APK_1, m.state().apkFingerprint)
    assertFalse(File(root, HotBundleSlotManager.ARCHIVE_DIR).exists())
  }

  @Test fun theSameApkKeepsItsSlots() {
    manager().ship("v1", 1)
    time.advance(10)
    val plan = manager().resolveForLaunch()
    assertEquals(Slot.A, plan.slot)
    assertEquals("v1", plan.buildId)
  }

  @Test fun anApkUpgradeClearsEverySlotAndRunsTheApkBundleButKeepsUserData() {
    minusOne
    val old = manager()
    old.ship("v1", 1)
    old.ship("v2", 5)
    old.stageOk("v3", 6) // pending too
    File(root, HotBundleSlotManager.QUARANTINE_FILE).writeText("bad\n")
    assertEquals(listOf("slot_a", "slot_b"), slotDirs().sorted())

    time.advance(10)
    val upgraded = manager(APK_2)
    val plan = upgraded.resolveForLaunch()

    assertEquals(Slot.BUILTIN, plan.slot)
    assertNull(plan.bundlePath)
    assertTrue(plan.reason, plan.reason.contains("apk-changed"))
    val state = upgraded.state()
    assertTrue(state.slots.isEmpty())
    assertNull(state.pending)
    assertEquals(APK_2, state.apkFingerprint)
    assertEquals("anti-rollback floor survives the reset", 5, state.rollbackFloor)
    assertEquals(setOf("bad"), upgraded.quarantined())
    assertTrue(slotDirs().isEmpty())
    assertEquals("{\"keep\":true}", File(minusOne, "session.json").readText())
    val archive = File(root, HotBundleSlotManager.ARCHIVE_DIR).listFiles()!!.single()
    assertTrue(archive.readText().contains("\"v2\""))
    // And the next launch stays on the APK bundle without resetting again.
    time.advance(10)
    assertEquals(Slot.BUILTIN, upgraded.resolveForLaunch().slot)
    assertEquals(1, File(root, HotBundleSlotManager.ARCHIVE_DIR).listFiles()!!.size)
  }

  @Test fun slotsFromBeforeFingerprintsExistedAreResetToo() {
    manager(apk = null).ship("legacy", 1)
    time.advance(10)
    val m = manager()
    assertEquals(Slot.BUILTIN, m.resolveForLaunch().slot)
    assertTrue(slotDirs().isEmpty())
  }

  @Test fun aPushStagedRightAfterTheUpgradeIsKept() {
    manager().ship("v1", 1)
    // New APK process: the inbox drain stages before React resolves its first launch.
    val upgraded = manager(APK_2)
    upgraded.stageOk("v2", 2)
    time.advance(10)
    val plan = upgraded.resolveForLaunch()
    assertEquals("v2", plan.buildId)
    assertTrue(plan.trial)
  }

  @Test fun anApkUpgradeLiftsTheGoldenLock() {
    val m = manager()
    m.ship("v1", 1)
    m.escapeToGolden("keys")
    assertNotNull(m.state().goldenLock)
    val upgraded = manager(APK_2)
    upgraded.resolveForLaunch()
    assertNull(upgraded.state().goldenLock)
    upgraded.stageOk("v2", 2) // no lock: any build above the floor is admitted again
  }

  // ------------------------------------------------------------------------------- crash fuse

  /** good (committed, A) + crashy (trial, B) that crashes: rolled back to A by the old rules. */
  private fun firstFault(m: HotBundleSlotManager) {
    m.ship("good", 1)
    m.stageOk("crashy", 2)
    time.advance(10)
    m.resolveForLaunch()
    time.advance(500)
    assertEquals(RollbackEvent(Slot.B, "crashy", Slot.A, "trial-crash"), m.recordCrash())
    assertNull(m.state().goldenLock)
  }

  @Test fun twoHotSlotFaultsWithinTenSecondsLockTheGoldenShell() {
    val m = manager()
    firstFault(m)
    time.advance(10)
    assertEquals(Slot.A, m.resolveForLaunch().slot)
    time.advance(2_000)
    val event = m.recordCrash()
    assertEquals(RollbackEvent(Slot.A, "good", Slot.BUILTIN, "crash-loop:crash"), event)
    val lock = m.state().goldenLock!!
    assertEquals(2, lock.indexAtLock)
    time.advance(10)
    val plan = m.resolveForLaunch()
    assertEquals(Slot.BUILTIN, plan.slot)
    assertTrue(plan.reason, plan.reason.startsWith("golden-locked:crash-loop"))
    // Locked: a build at or below every index seen so far is refused; a newer signed build lifts it.
    assertEquals("GOLDEN_LOCKED", m.stageCode("again", 2))
    m.stageOk("fix", 3)
    assertNull(m.state().goldenLock)
    time.advance(10)
    val fixed = m.resolveForLaunch()
    assertEquals("fix", fixed.buildId)
    assertTrue(fixed.trial)
  }

  @Test fun faultsTenSecondsApartDoNotLock() {
    val m = manager()
    firstFault(m)
    time.advance(10)
    m.resolveForLaunch()
    time.advance(HotBundleSlotManager.FAULT_WINDOW_MS - 10)
    assertNull(m.recordCrash()) // committed build, first early death: streak 1
    assertNull(m.state().goldenLock)
    assertEquals(Slot.A, m.state().active)
  }

  @Test fun aFirstFrameTimeoutCountsAsAFault() {
    val m = manager()
    val rollbacks = ArrayList<RollbackEvent>()
    val dog = HotBundleWatchdog(m, time, { rollbacks += it }, { time.now })
    m.ship("good", 1)
    m.stageOk("slow", 2)
    time.advance(10)
    val trial = m.resolveForLaunch()
    dog.arm(trial)
    time.advance(HotBundleSlotManager.COMMIT_TIMEOUT_MS - 1)
    assertTrue(rollbacks.isEmpty())
    time.advance(1)
    assertEquals(RollbackEvent(Slot.B, "slow", Slot.A, "watchdog-timeout"), rollbacks.single())
    dog.disarm()
    m.resolveForLaunch()
    time.advance(1_000)
    assertEquals(Slot.BUILTIN, m.recordCrash()!!.to)
    assertNotNull(m.state().goldenLock)
  }

  @Test fun restoredOwnerRetiresOnColdResolutionEvenWithoutAWatchdogCallback() {
    val previous = manager()
    firstFault(previous)
    previous.stageOk("uncommitted", 3)
    time.advance(10)
    previous.resolveForLaunch(armed = true)
    time.advance(100)
    // The service restored before React requested a bundle in the new process.
    var retired = 0
    var sawGuard = false
    lateinit var next: HotBundleSlotManager
    next = HotBundleSlotManager(root, HotBundleVerifier(signer.trust), { time.now },
      apkFingerprint = APK_1, onGoldenLock = {
        retired++
        // Reenter the manager. Holding the file lock here would break the callback.
        sawGuard = next.resolveForLaunch(false).slot == Slot.BUILTIN && next.state().goldenLock != null
      })
    assertEquals(Slot.BUILTIN, next.resolveForLaunch().slot)
    assertTrue(sawGuard)
    assertEquals(1, retired)
    next.resolveForLaunch()
    assertEquals(1, retired)
  }

  @Test fun crashAndManualRecoveryNotifyOncePerPersistedTransition() {
    var retired = 0
    val m = HotBundleSlotManager(root, HotBundleVerifier(signer.trust), { time.now },
      apkFingerprint = APK_1, onGoldenLock = { retired++ })
    firstFault(m)
    assertEquals(0, retired)
    m.resolveForLaunch()
    time.advance(200)
    m.recordCrash()
    assertEquals(1, retired)
    assertTrue(m.clearGoldenLock("test"))
    m.escapeToGolden("test")
    assertEquals(2, retired)
  }

  @Test fun aTrialThatDiedBeforeItsFirstFrameCountsAsAFault() {
    val m = manager()
    m.ship("good", 1)
    m.stageOk("dies", 2)
    time.advance(10)
    val trial = m.resolveForLaunch()
    m.markArmed(trial.launchAt) // shown, then the process died natively (no recordCrash)
    time.advance(300)
    assertEquals(Slot.A, m.resolveForLaunch().slot) // trial-died-uncommitted: fault 1
    time.advance(800)
    assertEquals(Slot.BUILTIN, m.recordCrash()!!.to) // fault 2 within 10 s
    assertTrue(m.state().goldenLock!!.reason.startsWith("crash-loop"))
  }

  @Test fun theFirstFrameDeadlineIsOnePointFiveSeconds() {
    assertEquals(1_500L, HotBundleSlotManager.COMMIT_TIMEOUT_MS)
  }

  @Test fun anExplicitUnlockLiftsTheLock() {
    val m = manager()
    firstFault(m)
    m.resolveForLaunch()
    time.advance(1_000)
    m.recordCrash()
    assertTrue(m.clearGoldenLock("adb"))
    assertFalse(m.clearGoldenLock("adb"))
    assertEquals("golden-unlock:adb", m.state().lastEvent)
    m.stageOk("again", 2) // floor 1, not quarantined: admitted without a higher index
  }

  @Test fun theLockSurvivesAStateRoundTrip() {
    val m = manager()
    m.ship("v1", 1)
    m.escapeToGolden("keys")
    val restored = HotBundleState.fromJson(m.state().toJson())
    assertEquals(m.state(), restored)
  }

  // ------------------------------------------------------------------------------ escape hatch

  @Test fun theEscapeHatchQuarantinesTheActiveBuildClearsTheSlotsAndLocks() {
    minusOne
    val m = manager()
    m.ship("v1", 1)
    m.ship("v2", 2)
    val event = m.escapeToGolden("keys")
    assertEquals(RollbackEvent(Slot.B, "v2", Slot.BUILTIN, "escape:keys"), event)
    assertEquals(setOf("v2"), m.quarantined())
    assertTrue(slotDirs().isEmpty())
    assertTrue(m.state().slots.isEmpty())
    assertEquals("escape:keys", m.state().goldenLock!!.reason)
    assertEquals(2, m.state().goldenLock!!.indexAtLock)
    time.advance(10)
    assertEquals(Slot.BUILTIN, m.resolveForLaunch().slot)
    assertEquals("{\"keep\":true}", File(minusOne, "session.json").readText())
    // Escaping again while already golden is harmless.
    assertEquals(Slot.BUILTIN, m.escapeToGolden("broadcast").to)
  }

  // ------------------------------------------------------------------------------ races (Gate G2)

  @Test fun aHotCutPromotedBeforeTheEscapeIsRefusedAfterIt() {
    val m = manager()
    m.ship("v1", 1)
    m.stageOk("v2", 2)
    time.advance(10)
    val cut = m.resolveForLaunch(promotePending = true, armed = true)
    assertEquals("v2", cut.buildId)
    assertTrue(m.isCurrentLaunch(cut))
    m.escapeToGolden("keys") // lands between the cut's promotion and its reload
    assertFalse(m.isCurrentLaunch(cut))
    var adopted = false
    assertFalse(PlanTransitions().adoptCut(m, cut) { adopted = true })
    assertFalse("a cut superseded by the escape must not adopt the deleted slot", adopted)
  }

  @Test fun aRollbackPlanIsNoLongerCurrentOnceTheGoldenLockIsSet() {
    val m = manager()
    m.ship("v1", 1)
    time.advance(10)
    val running = m.resolveForLaunch()
    assertTrue(m.isCurrentLaunch(running))
    m.escapeToGolden("broadcast")
    assertFalse(m.isCurrentLaunch(running))
    time.advance(10)
    val after = m.resolveForLaunch(promotePending = false)
    assertEquals(Slot.BUILTIN, after.slot)
  }

  /**
   * Escape (control thread) against a hot cut adopting its promoted slot (io thread), many interleavings:
   * either the cut is refused, or it adopted first and the escape saw that plan (and reloads it away).
   * Never: the cut adopted a slot the escape had already deleted without seeing it.
   */
  @Test fun escapeAndHotCutNeverLeaveADeletedSlotAdopted() {
    repeat(RACE_ROUNDS) { round ->
      val dir = File(tmp.root, "cut-$round/hot_slots")
      val m = HotBundleSlotManager(dir, HotBundleVerifier(signer.trust), { time.now }, apkFingerprint = APK_1)
      m.ship("v1", 1)
      m.stageOk("v2", 2)
      time.advance(10)
      val builtin = LaunchPlan.builtin(time.now, "test")
      val cut = m.resolveForLaunch(promotePending = true, armed = true)
      val gate = PlanTransitions()
      var runtimePlan: LaunchPlan = builtin
      var seenByEscape: LaunchPlan? = null
      var adopted = false
      race(
        { gate.atomically { m.escapeToGolden("keys"); seenByEscape = runtimePlan } },
        { adopted = gate.adoptCut(m, cut) { runtimePlan = cut } },
      )
      if (adopted) assertEquals("round $round: the escape must see the adopted cut", cut, seenByEscape)
      else assertEquals("round $round", builtin, runtimePlan)
      assertTrue(m.state().slots.isEmpty())
      assertNotNull(m.state().goldenLock)
    }
  }

  /**
   * Escape against a watchdog rollback resolving its fallback plan (timer thread): a slot plan written by
   * the rollback is always one the escape saw (and reloads away), never one written after the escape.
   */
  @Test fun escapeAndWatchdogRollbackNeverLeaveADeletedSlotPlanned() {
    repeat(RACE_ROUNDS) { round ->
      val dir = File(tmp.root, "dog-$round/hot_slots")
      val m = HotBundleSlotManager(dir, HotBundleVerifier(signer.trust), { time.now }, apkFingerprint = APK_1)
      m.ship("v1", 1)
      m.stageOk("v2", 2)
      time.advance(10)
      val trial = m.resolveForLaunch()
      assertEquals(Slot.A, m.onCommitTimeout(trial.launchAt, trial.buildId)!!.to) // first fault: back to v1
      val gate = PlanTransitions()
      var runtimePlan: LaunchPlan = trial
      var seenByEscape: LaunchPlan? = null
      race(
        { gate.atomically { m.escapeToGolden("keys"); seenByEscape = runtimePlan } },
        { gate.atomically { runtimePlan = m.resolveForLaunch(promotePending = false) } },
      )
      val planned = runtimePlan
      if (planned.slot != Slot.BUILTIN) assertEquals("round $round: the escape must see the slot plan", planned, seenByEscape)
      assertTrue(m.state().slots.isEmpty())
    }
  }

  /** Escape, a crash record and a first-frame timeout from three threads: always one consistent golden state. */
  @Test fun concurrentFaultsAndEscapeSettleOnTheGoldenLock() {
    repeat(RACE_ROUNDS) { round ->
      val dir = File(tmp.root, "fault-$round/hot_slots")
      val m = HotBundleSlotManager(dir, HotBundleVerifier(signer.trust), { time.now }, apkFingerprint = APK_1)
      m.ship("v1", 1)
      m.stageOk("v2", 2)
      time.advance(10)
      val trial = m.resolveForLaunch()
      race(
        { m.escapeToGolden("keys") },
        { m.recordCrash() },
        { m.onCommitTimeout(trial.launchAt, trial.buildId) },
      )
      val state = HotBundleState.fromJson(m.state().toJson())
      assertEquals("round $round", Slot.BUILTIN, state.active)
      assertNull(state.pending)
      assertNull(state.launch)
      assertTrue(state.slots.isEmpty())
      assertTrue(dir.listFiles()!!.none { it.name.startsWith("slot_") })
      assertTrue(state.goldenLock!!.reason, state.goldenLock!!.reason.startsWith("escape:"))
      assertTrue("v2" in m.quarantined())
    }
  }

  /** Starts every block on its own thread at once and waits for all; a failure in any block fails the test. */
  private fun race(vararg blocks: () -> Unit) {
    val start = java.util.concurrent.CountDownLatch(1)
    val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
    val threads = blocks.map { block ->
      Thread { start.await(); try { block() } catch (e: Throwable) { errors += e } }.apply { start() }
    }
    start.countDown()
    threads.forEach { it.join(10_000) }
    assertTrue("threads still running", threads.none { it.isAlive })
    errors.firstOrNull()?.let { throw AssertionError("race block failed", it) }
  }

  companion object {
    const val APK_1 = "vc=1;lut=100;len=1000"
    const val APK_2 = "vc=2;lut=200;len=1200"
    private const val RACE_ROUNDS = 40
  }
}
