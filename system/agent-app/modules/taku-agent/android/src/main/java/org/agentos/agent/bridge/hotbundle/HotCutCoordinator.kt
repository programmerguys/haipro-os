package org.agentos.agent.bridge.hotbundle

import org.json.JSONObject

/** Stops / recreates surfaces for a cut; implemented by the surface owner (Taku Home's card pool). */
interface SurfaceController {
  /** Detaches an off-screen surface from the host so the reload does not restart it. */
  fun detach(id: String)
}

/**
 * Hears where a cut is, so a surface owner can do more than detach: the five-shell pool
 * (`bridge/shells/FiveShellSurfacePool`) uses it to keep a visible capsule on its native L1 track while
 * the L2 surface restarts, and to tell visible shells their surfaces now run the new generation.
 * Callbacks run on the coordinator's thread and must only hand work off (never block); a throw is
 * caught and logged, it never stops the cut.
 */
interface HotCutListener {
  /** Off-screen surfaces are detached and the reload is about to be issued. */
  fun onCutStarted(cut: SurfaceLazyInvalidationRegistry.CutPlan) {}
  /** The new bundle committed and drew its first frame; [cut]'s remounted surfaces are current. */
  fun onCutCompleted(cut: SurfaceLazyInvalidationRegistry.CutPlan) {}
  /** The cut was abandoned before the reload, or its build rolled back afterwards. */
  fun onCutAborted(cut: SurfaceLazyInvalidationRegistry.CutPlan) {}
}

/**
 * Commit / Photon marks for one cut (contract §4.1), all on one monotonic clock in ms:
 * `trigger` (cut requested) → `barrier` (animations quiesced) → `prepared` (snapshot flushed, surfaces
 * planned) → `verified` (slot signature + layer checks done) → `state` (TRIAL promotion durable) → `reload`
 * (same ReactHost reload issued) → `destroy` (surfaces stopped, old ReactContext about to be destroyed) →
 * `instance` (old instance gone, the new runtime asks for its bundle) → `evaluated` (the JS queue drained
 * past the bundle scripts) → `commit` (JS `hotBundleCommitReady()`, next rAF after the root committed) →
 * `frame` (first frame callback after commit: the on-device Photon proxy; the real Photon is read from
 * `dumpsys gfxinfo framestats` against the logged trigger time).
 *
 * [segments] turns the marks into the per-phase durations G4 reads (verify, state transaction, destroy,
 * instance build, bundle evaluation, first-frame commit); a missing mark leaves its segment null.
 */
class HotCutTimeline(val buildId: String?, val triggerAt: Long) {
  private val marks = LinkedHashMap<String, Long>()

  @Synchronized fun mark(name: String, at: Long) { marks.putIfAbsent(name, at) }
  @Synchronized fun at(name: String): Long? = marks[name]
  @Synchronized fun sinceTrigger(name: String): Long? = marks[name]?.let { it - triggerAt }

  val commitMs: Long? get() = sinceTrigger(COMMIT)
  val photonProxyMs: Long? get() = sinceTrigger(FRAME)

  /** Duration of each phase between consecutive marks (null while either end is missing). */
  @Synchronized
  fun segments(): LinkedHashMap<String, Long?> {
    val out = LinkedHashMap<String, Long?>()
    for ((name, from, to) in SEGMENTS) {
      val start = if (from == TRIGGER) triggerAt else marks[from]
      val end = marks[to]
      out[name] = if (start != null && end != null) end - start else null
    }
    return out
  }

  @Synchronized
  fun toJson(): JSONObject = JSONObject().put("buildId", buildId ?: JSONObject.NULL).put("triggerAt", triggerAt).apply {
    marks.forEach { (name, at) -> put("${name}Ms", at - triggerAt) }
    put("segments", JSONObject().apply { segments().forEach { (name, ms) -> put(name, ms ?: JSONObject.NULL) } })
  }

  /** One grep-able logcat line per cut (`adb logcat -s HotBundle | grep hot-cut`). */
  fun logLine(): String = "hot-cut build=$buildId trigger=$triggerAt " +
    listOf(BARRIER, RELOAD, COMMIT, FRAME).joinToString(" ") { "${it}Ms=${sinceTrigger(it) ?: "-"}" } + " | " +
    segments().entries.joinToString(" ") { (name, ms) -> "$name=${ms ?: "-"}" }

  companion object {
    const val TRIGGER = "trigger"
    const val BARRIER = "barrier"
    const val PREPARED = "prepared"
    const val VERIFIED = HotBundleSlotManager.PHASE_VERIFIED
    const val STATE = "state"
    const val RELOAD = "reload"
    const val DESTROY = "destroy"
    const val INSTANCE = HotBundleSplitLoader.MARK_INSTANCE
    const val EVALUATED = "evaluated"
    const val COMMIT = "commit"
    const val FRAME = "frame"

    /**
     * (segment, from mark, to mark), all in ms: quiesce (barrier), prepare (snapshot + surface plan),
     * verify (slot signature/layers), state (TRIAL transaction), issue (detach + reload call), stop (surface
     * shutdown), destroyCreate (old instance destroyed, new runtime built), eval (bundle evaluation), render
     * (first JS commit), frame (first frame after it).
     */
    val SEGMENTS = listOf(
      Triple("quiesce", TRIGGER, BARRIER),
      Triple("prepare", BARRIER, PREPARED),
      Triple("verify", PREPARED, VERIFIED),
      Triple("state", VERIFIED, STATE),
      Triple("issue", STATE, RELOAD),
      Triple("stop", RELOAD, DESTROY),
      Triple("destroyCreate", DESTROY, INSTANCE),
      Triple("eval", INSTANCE, EVALUATED),
      Triple("render", EVALUATED, COMMIT),
      Triple("frame", COMMIT, FRAME),
    )
  }
}

/**
 * The single-VM L2 hot cut. Everything slow already happened in [HotBundlePrewarmer] (rebuild, verify,
 * seal, page-cache warm); what is left runs here, in this order:
 *
 * 1. only from a COMMITTED state with a `pending` slot (the M1.1 rules: never cut during a TRIAL);
 * 2. [HotCutAnimationBarrier]: skip when idle, cancel + drain when animating, refuse on a gesture — a
 *    refusal leaves everything untouched and the cut can be retried;
 * 3. [HotCutStateSnapshot.flush]: the fine-grained keys JS wrote while the user worked go to disk;
 * 4. [SurfaceLazyInvalidationRegistry.beginCut]: off-screen surfaces are marked dirty and detached,
 *    only the foreground one(s) will remount;
 * 5. [HotBundleSlotManager.resolveForLaunch] promotes `pending` to TRIAL exactly as a cold start would,
 *    so the 1.5 s watchdog, quarantine and rollback apply unchanged (gate G3);
 * 6. [reload] reloads the one ReactHost in place (red line 1: no second host, no shadow warm-up).
 */
class HotCutCoordinator(
  private val manager: HotBundleSlotManager,
  private val barrier: HotCutAnimationBarrier,
  private val surfaces: SurfaceLazyInvalidationRegistry,
  private val snapshot: HotCutStateSnapshot?,
  private val controller: SurfaceController?,
  /** Hands the new plan to the runtime and reloads the single ReactHost onto it. */
  private val reload: (LaunchPlan) -> Unit,
  private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
  private val log: (String) -> Unit = {},
  /** Optional observer of the cut's phases (the five-shell pool); null keeps the M1.3 behavior. */
  private val listener: () -> HotCutListener? = { null },
  /** A React Activity is in front: the TRIAL launch is recorded armed in the promotion's own transaction. */
  private val foreground: () -> Boolean = { false },
  /** Recheck after JS acknowledged and the state snapshot flushed. No slot may be touched if input resumed. */
  private val inputReady: () -> Boolean = { true },
  private val abandon: () -> Unit = {},
) {
  sealed class Outcome {
    data class Started(val plan: LaunchPlan, val barrier: HotCutAnimationBarrier.Result, val cut: SurfaceLazyInvalidationRegistry.CutPlan) : Outcome()
    data class Skipped(val reason: String) : Outcome()
    data class Postponed(val reason: String, val barrier: HotCutAnimationBarrier.Result?) : Outcome()
  }

  @Volatile var timeline: HotCutTimeline? = null
    private set
  @Volatile private var inFlight: SurfaceLazyInvalidationRegistry.CutPlan? = null

  @Synchronized
  fun hotCut(): Outcome {
    val state = manager.state()
    if (!manager.enabled) return Outcome.Skipped("disabled")
    if (state.status == SlotStatus.TRIAL) return Outcome.Skipped("trial-in-progress")
    val pending = state.pending ?: return Outcome.Skipped("nothing-pending")
    val buildId = state.slots[pending]?.buildId
    val t = HotCutTimeline(buildId, clock())
    val gate = barrier.quiesce()
    t.mark(HotCutTimeline.BARRIER, clock())
    if (gate is HotCutAnimationBarrier.Result.Refused) {
      log("hot-cut postponed: ${gate.reason}")
      return Outcome.Postponed(gate.reason, gate)
    }
    try { snapshot?.flush() } catch (e: Exception) {
      log("snapshot flush failed: ${e.message}")
      abandon()
      return Outcome.Postponed("snapshot-unavailable", gate)
    }
    if (!runCatching { inputReady() }.getOrDefault(false)) {
      abandon()
      return Outcome.Postponed("BUSY_INPUT", gate)
    }
    val cut = surfaces.beginCut()
    t.mark(HotCutTimeline.PREPARED, clock())
    val plan = try {
      manager.resolveForLaunch(promotePending = true, armed = foreground()) { phase -> t.mark(phase, clock()) }
    } catch (e: Exception) {
      abandon()
      surfaces.abortCut(cut) // nothing was promoted or reloaded: the surfaces are still current
      throw e
    }
    t.mark(HotCutTimeline.STATE, clock())
    if (plan.slot != pending || !plan.trial) {
      // The pending build did not verify any more (dropped, not quarantined); nothing was reloaded.
      abandon()
      surfaces.abortCut(cut)
      tellListener { it.onCutAborted(cut) }
      log("hot-cut abandoned: pending ${pending.id} did not promote (${plan.reason})")
      return Outcome.Skipped("promotion-failed")
    }
    for (id in cut.dirty) {
      try { controller?.detach(id); surfaces.markDetached(id) } catch (e: Exception) { log("detach $id failed: ${e.message}") }
    }
    timeline = t
    inFlight = cut
    tellListener { it.onCutStarted(cut) }
    t.mark(HotCutTimeline.RELOAD, clock())
    try {
      reload(plan)
    } catch (e: Exception) {
      // The TRIAL is on disk; the watchdog / next launch settles it. Here only the cut's bookkeeping
      // is dropped so no stale timeline or surface plan outlives a reload that never started.
      onRolledBack()
      throw e
    }
    log("hot-cut started build=$buildId barrier=$gate remount=${cut.remount.size} dirty=${cut.dirty.size}")
    return Outcome.Started(plan, gate, cut)
  }

  /**
   * A reload phase observed outside the coordinator (ReactHost destroy listener, the bundle loader, the JS
   * queue): recorded only while a cut is in flight and before its commit, first mark wins.
   */
  fun mark(name: String) {
    val t = timeline ?: return
    if (inFlight == null || t.at(HotCutTimeline.COMMIT) != null) return
    t.mark(name, clock())
  }

  /** JS reported its first committed frame on the new bundle. */
  fun onCommitReady() {
    val t = timeline ?: return
    t.mark(HotCutTimeline.COMMIT, clock())
  }

  /** The first frame callback after the commit (Photon proxy). Completes the surface cut and logs. */
  fun onFirstFrame() {
    val t = timeline ?: return
    if (t.at(HotCutTimeline.COMMIT) == null || t.at(HotCutTimeline.FRAME) != null) return
    t.mark(HotCutTimeline.FRAME, clock())
    val cut = inFlight
    cut?.let(surfaces::completeCut)
    inFlight = null
    if (cut != null) tellListener { it.onCutCompleted(cut) }
    log(t.logLine())
  }

  /**
   * The new build was rolled back (watchdog, crash) or its reload failed: the surfaces marked for it are
   * recreated on wake, and its timeline is dropped so status never reports a cut that did not land (a
   * late `onCommitReady` / `onFirstFrame` from the fallback finds no timeline and does nothing).
   */
  fun onRolledBack() {
    val cut = inFlight
    cut?.let(surfaces::abortCut)
    inFlight = null
    timeline = null
    if (cut != null) tellListener { it.onCutAborted(cut) }
  }

  private inline fun tellListener(block: (HotCutListener) -> Unit) {
    val target = try { listener() } catch (e: Exception) { null } ?: return
    try { block(target) } catch (e: Exception) { log("hot-cut listener failed: ${e.message}") }
  }
}
