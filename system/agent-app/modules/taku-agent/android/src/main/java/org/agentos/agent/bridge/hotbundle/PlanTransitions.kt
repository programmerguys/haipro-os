package org.agentos.agent.bridge.hotbundle

/**
 * Orders the runtime's in-memory plan changes that race across threads. The escape hatch runs on the
 * control thread, the watchdog's rollback on the timer thread and a hot cut on the io thread; each pairs a
 * state transaction with a write of the runtime's `plan`. Without one lock around both halves:
 * - a hot cut promotes slot A, the escape then locks the golden shell and deletes slot A, reads the old
 *   (builtin) plan and skips its reload, and the cut finally adopts A: React loads a deleted slot;
 * - a watchdog rollback resolves to last-good slot B, the escape deletes B and reloads onto the APK bundle,
 *   and the rollback then writes plan = B: the next bundle request hands React the deleted slot again.
 *
 * Pure JVM; the runtime passes its own monitor so `bundleFile()` / the reload fallback order with these.
 */
internal class PlanTransitions(private val lock: Any = Any()) {
  /** [block] (a state transaction plus the plan read or write that depends on it) runs alone. */
  fun <T> atomically(block: () -> T): T = synchronized(lock) { block() }

  /**
   * A hot cut adopts [next] (runs [adopt]) only while [next] is still the manager's launch and the golden
   * shell is not locked. False: an escape or rollback superseded the cut, and nothing was adopted.
   */
  fun adoptCut(manager: HotBundleSlotManager, next: LaunchPlan, adopt: () -> Unit): Boolean = synchronized(lock) {
    if (!manager.isCurrentLaunch(next)) return false
    adopt()
    true
  }
}
