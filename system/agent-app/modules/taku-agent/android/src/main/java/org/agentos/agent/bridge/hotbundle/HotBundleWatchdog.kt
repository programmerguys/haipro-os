package org.agentos.agent.bridge.hotbundle

fun interface Cancellable {
  fun cancel()
}

/** Runs [task] after [delayMs] off the JS thread; a stuck or dead JS runtime must not stall the watchdog. */
fun interface HotBundleScheduler {
  fun schedule(delayMs: Long, task: Runnable): Cancellable
}

/**
 * The commit deadline for a TRIAL launch ([HotBundleSlotManager.COMMIT_TIMEOUT_MS], 1500 ms) plus the early-death window timer.
 * Armed only once an Activity is actually showing the bundle: a headless JS start renders no frame, so
 * holding it to a first-frame deadline would quarantine good builds.
 */
class HotBundleWatchdog(
  private val manager: HotBundleSlotManager,
  private val scheduler: HotBundleScheduler,
  private val onRollback: (RollbackEvent) -> Unit,
  private val clock: () -> Long = System::currentTimeMillis,
  private val commitTimeoutMs: Long = HotBundleSlotManager.COMMIT_TIMEOUT_MS,
  private val earlyDeathWindowMs: Long = HotBundleSlotManager.EARLY_DEATH_WINDOW_MS,
) {
  private var armedAt: Long? = null
  private var commitDeadline: Cancellable? = null
  private var survival: Cancellable? = null

  @Synchronized
  fun arm(plan: LaunchPlan) {
    if (plan.slot == Slot.BUILTIN || armedAt == plan.launchAt) return
    disarmLocked()
    armedAt = plan.launchAt
    manager.markArmed(plan.launchAt)
    if (plan.trial) {
      commitDeadline = scheduler.schedule(commitTimeoutMs) {
        manager.onCommitTimeout(plan.launchAt, plan.buildId)?.let(onRollback)
      }
    }
    val remaining = (earlyDeathWindowMs - (clock() - plan.launchAt)).coerceAtLeast(0)
    survival = scheduler.schedule(remaining) { manager.markSurvived(plan.launchAt) }
  }

  /** The JS first frame for [plan] committed; stops the deadline once the manager accepted it. */
  @Synchronized
  fun commitReady(plan: LaunchPlan): CommitResult {
    val result = manager.commitReady(plan.buildId, plan)
    if (result !is CommitResult.Ignored) {
      commitDeadline?.cancel()
      commitDeadline = null
    }
    return result
  }

  @Synchronized
  fun disarm() = disarmLocked()

  private fun disarmLocked() {
    commitDeadline?.cancel()
    survival?.cancel()
    commitDeadline = null
    survival = null
    armedAt = null
  }
}
