package org.agentos.agent.bridge.hotbundle

import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HotBundleSlotManagerTest {
  @get:Rule val tmp = TemporaryFolder()
  private val signer = TestSigner()
  private val time = ManualScheduler()
  private val rollbacks = ArrayList<RollbackEvent>()

  private fun manager(
    root: File = File(tmp.root, "hot_slots"),
    trust: TrustAnchors = signer.trust,
    verity: FsVerity = FsVerity.Unsupported,
    hostAbi: Int = HotBundleAbi.HOST,
    fault: ((String) -> Unit)? = null,
  ) = HotBundleSlotManager(root, HotBundleVerifier(trust, hostAbi), { time.now }, verity, {}, hostAbi, fault)

  private fun watchdog(m: HotBundleSlotManager) = HotBundleWatchdog(m, time, { rollbacks += it }, { time.now })

  private fun HotBundleSlotManager.stageOk(buildId: String, rollbackIndex: Long = 1, drill: String? = null): Slot {
    val bytes = bundleBytes(buildId)
    val result = stage(signer.envelope(buildId, bytes, rollbackIndex, drill = drill), bytes.stream())
    assertTrue("$result", result is StageResult.Staged)
    return (result as StageResult.Staged).slot
  }

  private fun HotBundleSlotManager.stageCode(envelope: ByteArray, bytes: ByteArray): String =
    (stage(envelope, bytes.stream()) as StageResult.Rejected).code

  /** Stage + launch + first-frame commit. */
  private fun HotBundleSlotManager.ship(buildId: String, rollbackIndex: Long): LaunchPlan {
    stageOk(buildId, rollbackIndex)
    time.advance(10)
    val plan = resolveForLaunch()
    assertTrue(plan.trial)
    assertTrue(commitReady(buildId) is CommitResult.Committed)
    return plan
  }

  // ------------------------------------------------------------------------------- default safety

  @Test fun withoutTrustOrWhenDisabledEveryLaunchUsesTheApkBundle() {
    val noTrust = manager(trust = TrustAnchors.EMPTY)
    assertEquals(Slot.BUILTIN, noTrust.resolveForLaunch().slot)
    assertNull(noTrust.resolveForLaunch().bundlePath)
    assertFalse(File(tmp.root, "hot_slots").exists()) // inert: not even a directory

    val m = manager()
    m.ship("v1", 1)
    File(m.root, HotBundleSlotManager.DISABLED_FILE).writeText("")
    assertEquals(Slot.BUILTIN, m.resolveForLaunch().slot)
  }

  // ----------------------------------------------------------------------------------- A/B switch

  @Test fun slotsAlternateAToBToAWithCommittedFallback() {
    val m = manager()
    assertEquals(Slot.A, m.stageOk("v1", 1))
    val p1 = m.resolveForLaunch()
    assertEquals(Slot.A, p1.slot)
    assertTrue(p1.trial)
    assertTrue(p1.bundlePath!!.endsWith("hot_slots/slot_a/index.android.bundle"))
    assertEquals(Slot.BUILTIN, m.state().lastGood)
    assertEquals(CommitResult.Committed(Slot.A, "v1", 1), m.commitReady("v1"))

    assertEquals(Slot.B, m.stageOk("v2", 2))
    assertEquals(Slot.A, m.state().active) // staging never switches the running slot
    time.advance(5)
    val p2 = m.resolveForLaunch()
    assertEquals(Slot.B, p2.slot)
    assertEquals(Slot.A, m.state().lastGood)
    assertTrue(m.commitReady("v2") is CommitResult.Committed)
    assertEquals(2L, m.state().rollbackFloor)

    assertEquals(Slot.A, m.stageOk("v3", 3))
    time.advance(5)
    assertEquals(Slot.A, m.resolveForLaunch().slot)
    assertEquals(Slot.B, m.state().lastGood)
    // A committed launch stays committed on the next start; a second commit is a no-op.
    m.commitReady("v3")
    time.advance(5)
    val again = m.resolveForLaunch()
    assertFalse(again.trial)
    assertEquals(CommitResult.AlreadyCommitted, m.commitReady("v3"))
  }

  @Test fun rejectedStagingLeavesStateAndSlotsUntouched() {
    val m = manager()
    m.ship("v1", 5)
    val before = m.state()
    val slotA = File(m.root, "slot_a/index.android.bundle").readBytes()
    val bytes = bundleBytes("v2")
    assertEquals("ROLLBACK", m.stageCode(signer.envelope("v2", bytes, rollbackIndex = 4), bytes))
    assertEquals("BAD_SIGNATURE", m.stageCode(TestSigner().sign(signer.payload("v2", bytes, 6), keyId = signer.keyId), bytes))
    assertEquals("UNTRUSTED_KEY", m.stageCode(TestSigner().envelope("v2", bytes, 6), bytes))
    assertEquals("SHA_MISMATCH", m.stageCode(signer.envelope("v2", bytes, 6), bundleBytes("evil")))
    assertEquals("SIZE_MISMATCH", m.stageCode(signer.envelope("v2", bytes, 6), bytes + 0))
    assertEquals("SAME_BUILD", m.stageCode(signer.envelope("v1", bundleBytes("v1"), 6), bundleBytes("v1")))
    assertEquals("ABI_TOO_NEW", m.stageCode(signer.envelope("v2", bytes, 6, minAbi = HotBundleAbi.HOST + 1), bytes))
    assertEquals(before, m.state())
    assertTrue(slotA.contentEquals(File(m.root, "slot_a/index.android.bundle").readBytes()))
    assertFalse(File(m.root, "slot_b").exists())
    assertTrue(m.root.listFiles()!!.none { it.name.startsWith(".incoming-") })
  }

  /** The copy runs outside the state lock: a cold start resolving mid-download is never blocked. */
  @Test fun aLaunchDuringAnInFlightStageIsNotBlocked() {
    val m = manager()
    m.ship("v1", 1)
    val bytes = bundleBytes("v2")
    var midCopy: LaunchPlan? = null
    val slowStream = object : java.io.InputStream() {
      private val inner = bytes.stream()
      override fun read(): Int = inner.read()
      override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (midCopy == null) { time.advance(10); midCopy = m.resolveForLaunch() } // would deadlock/throw if locked
        return inner.read(b, off, minOf(len, 512))
      }
    }
    val result = m.stage(signer.envelope("v2", bytes, 2), slowStream)
    assertEquals(Slot.A, midCopy!!.slot)
    assertEquals(Slot.B, (result as StageResult.Staged).slot)
    assertEquals(Slot.B, m.state().pending)
  }

  @Test fun noStagingWhileATrialIsRunning() {
    val m = manager()
    m.stageOk("v1", 1)
    m.resolveForLaunch()
    val bytes = bundleBytes("v2")
    assertEquals("TRIAL_IN_PROGRESS", m.stageCode(signer.envelope("v2", bytes, 2), bytes))
  }

  // ------------------------------------------------------------------------------ 1.5 s watchdog

  @Test fun watchdogRollsBackAndQuarantinesAfterTheDeadlineWithoutCommit() {
    val m = manager()
    m.ship("good", 1)
    m.stageOk("bad", 2)
    time.advance(10)
    val trial = m.resolveForLaunch()
    assertEquals(Slot.B, trial.slot)
    watchdog(m).arm(trial)
    time.advance(HotBundleSlotManager.COMMIT_TIMEOUT_MS - 1)
    assertTrue(rollbacks.isEmpty())
    assertEquals(SlotStatus.TRIAL, m.state().status)
    time.advance(1)
    assertEquals(listOf(RollbackEvent(Slot.B, "bad", Slot.A, "watchdog-timeout")), rollbacks)
    val state = m.state()
    assertEquals(Slot.A, state.active)
    assertEquals(SlotStatus.COMMITTED, state.status)
    assertEquals(setOf("bad"), m.quarantined())
    assertEquals(1L, state.rollbackFloor) // a rolled-back trial never raises the floor
    // The quarantined build can never come back, even re-signed with a higher index.
    val bytes = bundleBytes("bad")
    assertEquals("QUARANTINED", m.stageCode(signer.envelope("bad", bytes, 9), bytes))
    // The next process starts on the good slot without a trial.
    time.advance(10)
    val next = m.resolveForLaunch()
    assertEquals(Slot.A, next.slot)
    assertFalse(next.trial)
  }

  @Test fun commitBeforeTheDeadlineDisarmsTheWatchdog() {
    val m = manager()
    m.stageOk("v1", 1)
    val plan = m.resolveForLaunch()
    val dog = watchdog(m)
    dog.arm(plan)
    time.advance(HotBundleSlotManager.COMMIT_TIMEOUT_MS - 100)
    assertTrue(dog.commitReady(plan) is CommitResult.Committed)
    time.advance(10_000)
    assertTrue(rollbacks.isEmpty())
    assertNull(m.onCommitTimeout(plan.launchAt, plan.buildId)) // a late timeout is a no-op
    assertEquals(SlotStatus.COMMITTED, m.state().status)
  }

  @Test fun commitAndTimeoutRacingNeverBothWin() {
    repeat(40) { round ->
      val m = manager(root = File(tmp.root, "race-$round"))
      m.stageOk("r$round", 1)
      val plan = m.resolveForLaunch()
      val barrier = CyclicBarrier(2)
      val pool = Executors.newFixedThreadPool(2)
      val commit = pool.submit<CommitResult> { barrier.await(); m.commitReady(plan.buildId) }
      val timeout = pool.submit<RollbackEvent?> { barrier.await(); m.onCommitTimeout(plan.launchAt, plan.buildId) }
      val committed = commit.get(10, TimeUnit.SECONDS) is CommitResult.Committed
      val rolledBack = timeout.get(10, TimeUnit.SECONDS) != null
      pool.shutdown()
      assertTrue("round $round: exactly one outcome", committed != rolledBack)
      val state = m.state()
      if (committed) {
        assertEquals(Slot.A, state.active)
        assertTrue(m.quarantined().isEmpty())
      } else {
        assertEquals(Slot.BUILTIN, state.active)
        assertEquals(setOf("r$round"), m.quarantined())
      }
      assertEquals(SlotStatus.COMMITTED, state.status)
    }
  }

  @Test fun watchdogIgnoresHeadlessLaunchesUntilAnActivityArmsIt() {
    val m = manager()
    m.ship("good", 1)
    m.stageOk("next", 2)
    time.advance(10)
    m.resolveForLaunch() // headless JS start: never armed, process dies
    time.advance(10)
    val second = m.resolveForLaunch()
    assertTrue("unarmed death proves nothing; still on trial", second.trial)
    assertEquals(Slot.B, second.slot)
    watchdog(m).arm(second) // now shown to the user, then the process dies before committing
    time.advance(500)
    val third = m.resolveForLaunch()
    assertEquals(Slot.A, third.slot)
    assertFalse(third.trial)
    assertEquals(setOf("next"), m.quarantined())
    assertTrue(m.state().lastEvent!!.contains("trial-died-uncommitted"))
  }

  // ---------------------------------------------------------------------- crash circuit breaker

  @Test fun aCrashDuringTrialRollsBackAtOnce() {
    val m = manager()
    m.ship("good", 1)
    m.stageOk("crashy", 2)
    time.advance(10)
    m.resolveForLaunch()
    time.advance(800)
    assertEquals(RollbackEvent(Slot.B, "crashy", Slot.A, "trial-crash"), m.recordCrash())
    assertEquals(setOf("crashy"), m.quarantined())
  }

  @Test fun twoEarlyDeathsInARowTripTheBreakerForACommittedBuild() {
    val m = manager()
    m.ship("good", 1)
    m.ship("late-crash", 2) // commits its first frame, then dies within 30 s
    time.advance(10_000)
    assertNull(m.recordCrash())
    assertEquals(1, m.state().crashStreak)
    time.advance(1_000)
    m.resolveForLaunch()
    time.advance(29_000)
    val event = m.recordCrash()
    assertEquals(RollbackEvent(Slot.B, "late-crash", Slot.A, "early-death-x2"), event)
    assertEquals(setOf("late-crash"), m.quarantined())
    assertEquals(Slot.A, m.resolveForLaunch().slot)
  }

  @Test fun survivingTheWindowOrCrashingLateResetsNothingIntoABreak() {
    val m = manager()
    m.ship("good", 1)
    val plan = m.ship("ok", 2)
    time.advance(5_000)
    assertNull(m.recordCrash()) // streak 1
    time.advance(10)
    val second = m.resolveForLaunch()
    val dog = watchdog(m)
    dog.arm(second)
    time.advance(30_000) // survived the early-death window
    assertEquals(0, m.state().crashStreak)
    assertNull(m.recordCrash()) // 30 s+ after launch: not an early death
    time.advance(10)
    m.resolveForLaunch()
    time.advance(1_000)
    assertNull(m.recordCrash()) // streak restarts at 1, no rollback
    assertEquals(Slot.B, m.state().active)
    assertTrue(m.quarantined().isEmpty())
    assertEquals("ok", plan.buildId)
  }

  // ----------------------------------------------------------------- double fault → golden APK

  @Test fun bothSlotsBadFallsBackToTheApkGoldenBundle() {
    val m = manager()
    m.ship("v1", 1)
    m.ship("v2", 2) // A=v1 committed, B=v2 committed+active
    // Deaths spaced past the crash fuse's 10 s window (two inside it lock the golden shell at once, see
    // HotBundleLiveHardeningTest): the per-build breaker decides.
    // v2 dies early twice → the other committed slot (A) takes over.
    time.advance(1_000); m.recordCrash()
    time.advance(10); m.resolveForLaunch(); time.advance(11_000)
    assertEquals(Slot.A, m.recordCrash()!!.to)
    // v1 now dies early twice → nothing good is left but the APK.
    time.advance(10); m.resolveForLaunch(); time.advance(11_000); m.recordCrash()
    time.advance(10); m.resolveForLaunch(); time.advance(11_000)
    assertEquals(RollbackEvent(Slot.A, "v1", Slot.BUILTIN, "early-death-x2"), m.recordCrash())
    time.advance(10)
    val plan = m.resolveForLaunch()
    assertEquals(Slot.BUILTIN, plan.slot)
    assertNull(plan.bundlePath)
    assertEquals(setOf("v1", "v2"), m.quarantined())
  }

  @Test fun aTamperedActiveSlotIsNeverLaunched() {
    val m = manager()
    m.ship("v1", 1)
    m.ship("v2", 2)
    val bundle = File(m.root, "slot_b/index.android.bundle")
    bundle.writeBytes(bundle.readBytes().also { it[10] = 'X'.code.toByte() })
    time.advance(10)
    val plan = m.resolveForLaunch()
    assertEquals(Slot.A, plan.slot)
    // And if A is gone as well, the APK bundle runs.
    File(m.root, "slot_a/manifest.json").delete()
    m.touch("next-launch")
    time.advance(10)
    assertEquals(Slot.BUILTIN, m.resolveForLaunch().slot)
  }

  @Test fun anApkWithAnotherHostAbiRetiresStagedSlots() {
    val root = File(tmp.root, "hot_slots")
    manager(root).ship("v1", 1)
    time.advance(10)
    assertEquals(Slot.BUILTIN, manager(root, hostAbi = HotBundleAbi.HOST + 1).resolveForLaunch().slot)
  }

  // ------------------------------------------------------------------------------------ fs-verity

  @Test fun sealedSlotsSkipTheFullHashAndUnsealedOnesRehash() {
    val verity = FakeVerity()
    val m = manager(verity = verity)
    m.stageOk("v1", 1)
    assertNotNull(m.state().slots[Slot.A]!!.verityDigest)
    // The kernel vouches for the sealed file: no full SHA-256 pass needed on launch.
    assertEquals(Slot.A, m.resolveForLaunch().slot)
    m.commitReady("v1")
    // The file was swapped behind verity's back (digest gone): the full hash catches it.
    val file = File(m.root, "slot_a/index.android.bundle")
    verity.sealed.remove(file.absolutePath)
    file.writeBytes(file.readBytes().also { it[50] = (it[50] + 1).toByte() })
    time.advance(10)
    assertEquals(Slot.BUILTIN, m.resolveForLaunch().slot)
  }

  @Test fun unsupportedVerityDegradesToHashing() {
    val verity = FakeVerity().apply { enableWorks = false }
    val m = manager(verity = verity)
    val result = m.stage(signer.envelope("v1", bundleBytes("v1")), bundleBytes("v1").stream()) as StageResult.Staged
    assertNull(result.verityDigest)
    assertEquals(Slot.A, m.resolveForLaunch().slot)
  }

  // ----------------------------------------------------------------- persistence + concurrency

  @Test fun aWriteKilledBeforeRenameKeepsTheOldStateIntact() {
    var failAt: String? = null
    val root = File(tmp.root, "hot_slots")
    val m = manager(root, fault = { step -> if (step == failAt) throw IOException("power cut at $step") })
    m.stageOk("v1", 1)
    m.resolveForLaunch()
    val before = File(root, HotBundleSlotManager.STATE_FILE).readText()
    failAt = "before-rename"
    try {
      m.commitReady("v1")
      fail("fault not injected")
    } catch (_: IOException) {
    }
    assertEquals(before, File(root, HotBundleSlotManager.STATE_FILE).readText())
    assertEquals(SlotStatus.TRIAL, m.state().status)
    assertTrue(root.listFiles()!!.none { it.name.contains(".tmp-") })
    // Killed right after the rename: the new state is already the durable one.
    failAt = "after-rename"
    try { m.commitReady("v1") } catch (_: IOException) {}
    failAt = null
    assertEquals(SlotStatus.COMMITTED, manager(root).state().status)
  }

  @Test fun aCorruptStateFileFallsBackToTheApkBundle() {
    val m = manager()
    m.ship("v1", 1)
    File(m.root, HotBundleSlotManager.STATE_FILE).writeText("{\"schema\":\"haipro.hot-slots/1\",\"seq\":")
    time.advance(10)
    assertEquals(Slot.BUILTIN, m.resolveForLaunch().slot)
    assertTrue(File(m.root, "${HotBundleSlotManager.STATE_FILE}.corrupt").isFile)
    // The rewritten state is valid again.
    JSONObject(File(m.root, HotBundleSlotManager.STATE_FILE).readText())
  }

  /** Two "processes" (separate managers, separate in-process locks) × threads: no update is lost. */
  @Test fun concurrentWritersAcrossManagersNeverLoseAnUpdate() {
    val root = File(tmp.root, "hot_slots")
    val writers = listOf(manager(root), manager(root))
    writers[0].touch("start")
    val startSeq = writers[0].state().seq
    val threads = 8
    val perThread = 40
    val pool = Executors.newFixedThreadPool(threads)
    val done = CountDownLatch(threads)
    val errors = java.util.Collections.synchronizedList(ArrayList<Throwable>())
    repeat(threads) { t ->
      pool.execute {
        try {
          repeat(perThread) { i ->
            writers[t % 2].touch("t$t-$i")
            if (i % 7 == 0) JSONObject(writers[(t + 1) % 2].statusJson(null).toString()) // readers see whole files
          }
        } catch (e: Throwable) { errors += e } finally { done.countDown() }
      }
    }
    assertTrue(done.await(60, TimeUnit.SECONDS))
    pool.shutdown()
    assertTrue(errors.toString(), errors.isEmpty())
    assertEquals(startSeq + threads * perThread, writers[1].state().seq)
    assertTrue(root.listFiles()!!.none { it.name.contains(".tmp-") })
  }

  @Test fun stateRoundTripsThroughJson() {
    val m = manager()
    m.ship("v1", 3)
    m.stageOk("v2", 4, drill = "withhold-commit")
    val state = m.state()
    assertEquals(state, HotBundleState.fromJson(state.toJson()))
    assertEquals("withhold-commit", state.slots[Slot.B]!!.drill)
  }
}
