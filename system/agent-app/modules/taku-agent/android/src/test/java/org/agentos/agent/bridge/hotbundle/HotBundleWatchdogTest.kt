package org.agentos.agent.bridge.hotbundle

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HotBundleWatchdogTest {
  @get:Rule val tmp = TemporaryFolder()
  private val signer = TestSigner()
  private val time = ManualScheduler()
  private val rollbacks = ArrayList<RollbackEvent>()
  private val manager by lazy { HotBundleSlotManager(File(tmp.root, "hot_slots"), HotBundleVerifier(signer.trust), { time.now }) }
  private val dog by lazy { HotBundleWatchdog(manager, time, { rollbacks += it }, { time.now }) }

  private fun trialPlan(): LaunchPlan {
    val bytes = bundleBytes("t")
    manager.stage(signer.envelope("t", bytes), bytes.stream())
    return manager.resolveForLaunch()
  }

  @Test fun theApkBundleIsNeverWatched() {
    dog.arm(LaunchPlan.builtin(time.now, "test"))
    assertEquals(0, time.pending)
  }

  @Test fun armingTwiceForOneLaunchKeepsOneDeadline() {
    val plan = trialPlan()
    dog.arm(plan)
    dog.arm(plan)
    assertEquals(2, time.pending) // commit deadline + early-death window
    time.advance(HotBundleSlotManager.COMMIT_TIMEOUT_MS)
    assertEquals(1, rollbacks.size)
    assertTrue(manager.state().launch == null)
  }

  @Test fun disarmCancelsEveryTimer() {
    dog.arm(trialPlan())
    dog.disarm()
    assertEquals(0, time.pending)
    time.advance(60_000)
    assertTrue(rollbacks.isEmpty())
  }

  @Test fun theEarlyDeathWindowCountsFromLaunchNotFromArming() {
    val plan = trialPlan()
    time.advance(20_000) // Activity resumed late
    dog.arm(plan)
    dog.commitReady(plan)
    time.advance(9_999)
    assertEquals(false, manager.state().launch!!.survived)
    time.advance(1)
    assertEquals(true, manager.state().launch!!.survived)
  }

  @Test fun staleHeartbeatCannotCommitAnotherTrialOrDisarmTheWatchdog() {
    val trial = trialPlan()
    dog.arm(trial)
    assertTrue(dog.commitReady(trial.copy(launchAt = trial.launchAt - 1)) is CommitResult.Ignored)
    assertTrue(dog.commitReady(trial.copy(buildId = "other")) is CommitResult.Ignored)
    assertEquals(SlotStatus.TRIAL, manager.state().status)
    time.advance(HotBundleSlotManager.COMMIT_TIMEOUT_MS)
    assertEquals(1, rollbacks.size)
  }

  @Test fun nativeSettlementHoldsAcrossRollbackAndNeverEndsTheArmForASupersededGeneration() {
    val trial = trialPlan()
    var releases = 0
    val settlement = CutSettlement { releases++ }
    settlement.expect(trial)
    assertTrue(!settlement.finish(trial, CommitResult.Ignored("not-current")))
    assertTrue(!settlement.finish(trial, CommitResult.AlreadyCommitted))
    val committed = CommitResult.Committed(trial.slot, trial.buildId!!, 1)
    assertTrue(!settlement.finish(trial.copy(launchAt = trial.launchAt - 1), committed))
    val fallback = LaunchPlan.builtin(trial.launchAt + 1, "rollback")
    settlement.expect(fallback)
    assertTrue(!settlement.finish(trial, committed))
    assertEquals(0, releases)
    assertTrue(settlement.finish(fallback, null))
    assertTrue(!settlement.finish(fallback, null))
    assertEquals(1, releases)
    settlement.expect(trial)
    assertTrue(settlement.finish(trial, committed))
    assertEquals(2, releases)
  }
}
