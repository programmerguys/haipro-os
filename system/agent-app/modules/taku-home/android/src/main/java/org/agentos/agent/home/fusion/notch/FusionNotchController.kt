// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.notch

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.haipro.live.policy.DecisionTable
import com.haipro.live.policy.ParamsView
import com.haipro.live.policy.PolicySlot
import com.haipro.live.state.AgentCells
import org.agentos.agent.bridge.liveos.policy.LivePolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.agentos.agent.bridge.liveos.state.AgentStateStore
import org.agentos.agent.home.R
import org.agentos.agent.home.fusion.core.FusionHost
import org.agentos.agent.home.fusion.core.FusionPolicy
import org.agentos.agent.home.fusion.core.FusionSnapshot
import org.agentos.agent.home.fusion.core.FusionSurfaces
import org.json.JSONObject

/**
 * Runs the notch (contract §3.2): the snapshot × the local context × timers go through [FusionNotchReducer] on the
 * main thread, and the controller carries out its effects — the line and hint windows ([FusionNotchWindow]), the
 * island activities ([FusionIslandPublisher]), the broker calls (`fusion/notch/shown`, `fusion/task/answer`, on a
 * worker thread) — and keeps the `fusion/notch` state cell current.
 *
 * It re-reduces on every snapshot, on screen on / off / unlock, on SystemUI's card changing, at the reducer's next
 * deadline, and every [TICK_MS] while anything is open or drawn (a running task crossing 20 s, the user entering
 * that conversation). With nothing to do it does nothing.
 */
internal class FusionNotchController(private val context: Context) {
  private val main = Handler(Looper.getMainLooper())
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  val window = FusionNotchWindow(context)
  private val island = FusionIslandPublisher(context)
  private val notchContext = NotchContext(context, window, island)
  private val startWall = System.currentTimeMillis()
  @Volatile var state = NotchState()
    private set
  private var started = false
  private data class Sample(val fingerprint: Fingerprint, val traceId: String)
  private data class Fingerprint(val turn: String?, val revision: Long, val digest: String, val row: Int,
                                 val deferred: Boolean, val inputs: Map<String, Any>)
  @Volatile private var samples: Map<String, Sample> = emptyMap()
  @Volatile private var admissionSeq = -1L
  @Volatile private var paramsSeq = -1L
  private var ticking = false
  private var lastCell: Map<String, Any>? = null
  private var hintShown: Presentation.Hint? = null
  /** The cause of the hint being shown, for R1 (a request names one; an admission hint is a task failure or a result). */
  private var pendingHintCause: FusionSurfaces.Cause? = null
  private val deadline = Runnable { dispatch(NotchEvent.Tick) }
  private val copy by lazy {
    FusionIslandPayloads.Copy(
      needs = context.getString(R.string.fusion_notch_needs), done = context.getString(R.string.fusion_notch_done),
      failed = context.getString(R.string.fusion_notch_failed), view = context.getString(R.string.fusion_notch_view),
      viewFull = context.getString(R.string.fusion_notch_view_full), taku = context.getString(R.string.fusion_notch_taku),
    )
  }
  private val screen = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
      if (intent.action == Intent.ACTION_SCREEN_OFF) window.clear()
      dispatch(NotchEvent.Context)
    }
  }

  fun start() {
    if (started) return
    started = true
    window.onImmersive = { dispatch(NotchEvent.Context) }
    // Rotated (the camera moved): the windows were taken down; draw again at the new camera, the hint included.
    window.onGeometry = { hintShown = null; dispatch(NotchEvent.Context) }
    ContextCompat.registerReceiver(context, screen, IntentFilter().apply {
      addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_USER_PRESENT)
    }, ContextCompat.RECEIVER_NOT_EXPORTED)
    scope.launch {
      // A lit line keeps its deadline across a Home restart; nothing of the old process lingers on the island.
      val cell = withContext(Dispatchers.IO) {
        runCatching { AgentStateStore.cellsOrNull(300)?.cell("fusion/notch", AgentCells.FUSION_NOTCH)?.get() }.getOrNull()
      }
      state = NotchMemory.restore(cell, SystemClock.elapsedRealtime(), System.currentTimeMillis())
      island.cancelAllExcept(FusionNotchReducer.islandTask(state.presentation))
      FusionHost.feed.collect { dispatch(NotchEvent.Feed(it)) }
    }
  }

  /** A hint from another Fusion part ([org.agentos.agent.home.fusion.core.FusionNotch.hint]) or the Agent. */
  fun hint(text: String, cause: FusionSurfaces.Cause, plain: Boolean, permission: Boolean) {
    if (!FusionSurfaces.allowed(FusionSurfaces.Surface.Hint, cause)) throw IllegalStateException("FUSION_SURFACE_CAUSE: Hint may not appear for $cause")
    main.post {
      pendingHintCause = cause
      dispatch(NotchEvent.HintRequest(text, plain, permission))
    }
  }

  /** A needs-card button ([FusionActionReceiver]); answered by the broker even if this process no longer shows that card. */
  fun answer(taskId: String, askId: String, optionId: String) {
    main.post {
      val p = state.presentation
      if (p is Presentation.Needs && p.taskId == taskId && p.askId == askId) dispatch(NotchEvent.Action(optionId))
      else runEffect(Effect.Answer(taskId, askId, optionId))
    }
  }

  /** The Agent's dismiss (same as the user swiping the card away). */
  fun dismiss() = main.post { dispatch(NotchEvent.Dismissed) }

  /** The Agent's "open the reply" while the line is lit: SystemUI expands the capsule, the watcher sees a tap. */
  fun openLit() = main.post { (state.presentation as? Presentation.Lit)?.let { island.expand(it.taskId) } }

  fun dispatch(event: NotchEvent) {
    if (Looper.myLooper() != Looper.getMainLooper()) { main.post { dispatch(event) }; return }
    val context = notchContext.snapshot(startWall)
    // Each event and its render see immutable tables, even if another thread publishes mid-reduce.
    val policy = FusionHost.policy
    val decisions = runCatching { policy.slot(FusionPolicy.NOTCH_ADMISSION).current() }.getOrNull()
    val parameters = runCatching { policy.slot(FusionPolicy.NOTCH_PARAMS).current() }.getOrNull()
    val table = decisions?.let { DecisionTable(PolicySlot.fixed(it)) }
    val params = parameters?.let { NotchParams.from(ParamsView(PolicySlot.fixed(it))) } ?: NotchParams.DEFAULT
    val observed = mutableMapOf<String, Sample>()
    fun evaluate(inputs: Map<String, Any>, origin: String, member: FusionSnapshot.Task? = null, defer: Boolean = false): String {
      val match = table?.decideWithTrace(inputs) ?: return "none"
      // A 250 ms tick advances age even when nothing visible changed. Keep the exact original age
      // of each transition, and take a new sample when a time threshold changes the winning row.
      val key = if (member == null) "/$origin" else "task/${member.id}"
      val fingerprint = Fingerprint(member?.turnId, match.table.seq, match.table.digest, match.row, defer, inputs - "ageMs")
      val previous = samples[key]
      if (previous != null && previous.fingerprint == fingerprint) observed[key] = previous
      else {
        val traceId = runCatching { LivePolicy.recordDecision(match, inputs, origin, context.nowElapsed, defer) }.getOrNull()
        if (traceId != null) observed[key] = Sample(fingerprint, traceId)
      }
      return match.out
    }
    val previous = state
    val (next, effects) = try {
      FusionNotchReducer.reduce(previous, event, context, { evaluate(it, "retention") }, params) {
          member, inputs, defer -> evaluate(inputs, "admission", member, defer)
      }
    } catch (failed: RuntimeException) {
      Log.w(TAG, "Fusion notch reducer failed; keeping the last state", failed)
      return
    }
    admissionSeq = decisions?.seq ?: -1L
    paramsSeq = parameters?.seq ?: -1L
    state = next
    effects.forEach { runEffect(it, params) }
    render(next, context, params) { evaluate(it, "immersive") }
    samples = observed
    persist(next, context)
    scheduleTicks(next, context)
    watchIsland(next)
  }

  /** A compatibility query, explicitly marked synthetic in the trace. */
  fun revealDecision(inputs: Map<String, Any>): String {
    val match = DecisionTable(FusionHost.policy.slot(FusionPolicy.NOTCH_ADMISSION)).decideWithTrace(inputs)
    runCatching { LivePolicy.recordDecision(match, inputs, "reveal", SystemClock.elapsedRealtime(), false) }
    return match.out
  }

  private fun runEffect(effect: Effect, params: NotchParams = NotchParams.DEFAULT) {
    when (effect) {
      is Effect.PostNeeds -> island.postNeeds(effect.task, copy)
      is Effect.PostLitCapsule -> {
        // The device round's latency sample (fm1-notch.sh done): the snapshot's broker time against Home's lit time.
        Log.i(TAG, "lit ${effect.task.id} seq=${state.snapshot.seq} snapshotAt=${state.snapshot.at} litAt=${System.currentTimeMillis()}" +
          if (effect.resumed) " resumed" else "")
        island.postReply(effect.task, copy, capsule = true)
      }
      Effect.ExpandCard -> FusionNotchReducer.islandTask(state.presentation)?.let(island::expand)
      Effect.CollapseCard -> Unit // the activity is cancelled with it (CancelIsland), which closes the card
      is Effect.CancelIsland -> island.cancel(effect.taskId)
      is Effect.ReportShown -> broker("notch/shown", JSONObject().put("taskId", effect.taskId).put("kind", effect.kind)
        .put("hourLimit", params.hourLimit))
      is Effect.Answer -> broker("task/answer", JSONObject().put("taskId", effect.taskId).put("askId", effect.askId).put("optionId", effect.optionId))
      is Effect.Schedule -> {
        main.removeCallbacks(deadline)
        main.postDelayed(deadline, (effect.atElapsed - SystemClock.elapsedRealtime()).coerceAtLeast(0) + 1)
      }
      is Effect.ShowHint, Effect.DrawLine, Effect.ClearLine, Effect.FlashGreen, Effect.FlashRed, is Effect.OpenConversation -> Unit
    }
  }

  private fun broker(operation: String, args: JSONObject) {
    scope.launch(Dispatchers.IO) {
      runCatching { FusionHost.call(operation, args) }.onFailure { Log.w(TAG, "fusion/$operation failed: ${it.message}") }
    }
  }

  /** Draws what [state] says; windows only on a visible screen. */
  private fun render(state: NotchState, context: NotchContextSnapshot, params: NotchParams, admit: (Map<String, Any>) -> String) {
    window.reduced = reducedMotion()
    if (!context.visible) {
      window.clear()
      hintShown = null
      return
    }
    // trustedOverlay changed under windows that are up (e.g. `off`): they went down; add them again under the new rule.
    if (window.adoptPolicy(params.trustedOverlay)) hintShown = null
    val p = state.presentation
    val mode = when (p) {
      is Presentation.Line -> when { p.solid -> LineMode.Solid; p.progress != null -> LineMode.Progress; else -> LineMode.Sweep }
      is Presentation.Lit -> LineMode.Lit
      else -> LineMode.Hidden
    }
    val flash = state.flash?.takeIf { it.untilElapsed > context.nowElapsed }
    // Held back only by immersive full screen: keep the (empty) window to learn when the status bar is back.
    val keep = mode == LineMode.Hidden && context.immersive && heldByImmersive(state, context, params, admit)
    window.line(mode, (p as? Presentation.Line)?.progress, flash, context.nowElapsed, params.trustedOverlay, keep)
    if (p is Presentation.Hint) {
      // The same hint with or without the lit line it covers is still the same bar: not shown again.
      val shown = p.copy(resume = null)
      if (hintShown != shown) {
        hintShown = shown
        val cause = pendingHintCause ?: if (p.plain) FusionSurfaces.Cause.TaskFailureOutsideChat else FusionSurfaces.Cause.UserActionResult
        pendingHintCause = null
        window.hint(p.text, p.plain, cause, params.trustedOverlay)
      }
    } else if (hintShown != null) {
      hintShown = null
      window.removeHint()
    }
  }

  /** Whether the same reduce without immersive would draw a line (so the window must stay to see immersive end). */
  private fun heldByImmersive(state: NotchState, context: NotchContextSnapshot, params: NotchParams, admit: (Map<String, Any>) -> String): Boolean =
    state.snapshot.tasks.orEmpty().any { task ->
      task.state == FusionSnapshot.State.Running && admit(FusionNotchReducer.admissionInputs(task, context.copy(immersive = false), false,
        FusionNotchReducer.budgetLeft(state.snapshot, params), params)) == "line"
    }

  private fun reducedMotion(): Boolean {
    val scale = runCatching { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) }.getOrDefault(1f)
    return org.agentos.agent.home.fusion.core.FusionMotion.reduced(scale, ValueAnimator.areAnimatorsEnabled())
  }

  private fun persist(state: NotchState, context: NotchContextSnapshot) {
    val cell = NotchMemory.toCell(state, context.nowElapsed, context.nowWall)
    val previous = lastCell
    // Only a change of what is shown, its task, the lit list or a moved deadline is written.
    if (previous != null && previous["presentation"] == cell["presentation"] && previous["taskId"] == cell["taskId"] &&
      previous["lit"] == cell["lit"] && kotlin.math.abs(((previous["until"] as? Long) ?: 0L) - ((cell["until"] as? Long) ?: 0L)) < 1_000) return
    lastCell = cell
    scope.launch(Dispatchers.IO) {
      runCatching { AgentStateStore.cellsOrNull()?.cell("fusion/notch", AgentCells.FUSION_NOTCH)?.set(cell) }
        .onFailure { Log.w(TAG, "fusion/notch cell not written: ${it.message}") }
    }
  }

  private fun active(state: NotchState): Boolean =
    state.presentation != Presentation.Idle || state.flash != null ||
      state.snapshot.tasks.orEmpty().any { it.state == FusionSnapshot.State.Running || it.state == FusionSnapshot.State.Needs }

  /** Screen on: ticks and island reads stop on a dark screen (screen on dispatches again and restarts them). */
  private fun screenOn(): Boolean = context.getSystemService(android.os.PowerManager::class.java)?.isInteractive != false

  private fun scheduleTicks(state: NotchState, context: NotchContextSnapshot) {
    if (ticking || !active(state) || !context.interactive) return
    ticking = true
    scope.launch {
      while (isActive && active(this@FusionNotchController.state) && screenOn()) {
        delay(TICK_MS)
        dispatch(NotchEvent.Tick)
      }
      ticking = false
    }
  }

  /** SystemUI's island is read only while Fusion has an activity there or a needs task may want one. */
  private fun watchIsland(state: NotchState) {
    val wanted = { screenOn() && (FusionNotchReducer.islandTask(this.state.presentation) != null ||
      this.state.snapshot.tasks.orEmpty().any { it.state == FusionSnapshot.State.Needs && !it.hidden }) }
    if (!wanted()) return
    var lastExpanded: String? = null
    island.watch(ISLAND_POLL_MS, wanted, { FusionNotchReducer.islandTask(this.state.presentation) }) {
      val observed = island.observed
      val p = this.state.presentation
      val ours = FusionNotchReducer.islandTask(p)
      when {
        observed.ownExpanded != null && observed.ownExpanded == ours && p is Presentation.Lit -> dispatch(NotchEvent.TapCapsule)
        lastExpanded != null && lastExpanded == ours && observed.ownExpanded == null && (p is Presentation.Needs || p is Presentation.Card) ->
          dispatch(NotchEvent.CardClosed)
        else -> dispatch(NotchEvent.Context)
      }
      lastExpanded = observed.ownExpanded
    }
  }

  /** The Agent's view (`fusion/state` → `notch`). */
  fun describe(): JSONObject {
    val s = state
    val nowElapsed = SystemClock.elapsedRealtime()
    val decisionIds = JSONObject()
    for ((key, sample) in samples) if (key.startsWith("task/")) decisionIds.put(key.removePrefix("task/"), sample.traceId)
    val out = JSONObject().put("installed", true).put("presentation", NotchMemory.name(s.presentation))
      .put("fidelity", window.fidelity).put("lineWindow", window.lineAttached).put("hintWindow", window.hintAttached)
      .put("queue", org.json.JSONArray(s.queue)).put("lit", org.json.JSONArray(s.litOnce)).put("seq", s.snapshot.seq)
      .put("admissionSeq", admissionSeq).put("paramsSeq", paramsSeq).put("decisionIds", decisionIds)
      .put("groupAcks", org.json.JSONArray(s.snapshot.tasks.orEmpty().mapNotNull { it.group(System.currentTimeMillis())?.receipt() }))
    when (val p = s.presentation) {
      is Presentation.Line -> out.put("solid", p.solid).put("progress", p.progress?.toDouble() ?: JSONObject.NULL)
      is Presentation.Lit -> out.put("taskId", p.taskId).put("remainingMs", (p.untilElapsed - nowElapsed).coerceAtLeast(0))
      is Presentation.Hint -> out.put("text", p.text).put("plain", p.plain).put("remainingMs", (p.untilElapsed - nowElapsed).coerceAtLeast(0))
      is Presentation.Needs -> out.put("taskId", p.taskId).put("askId", p.askId)
      is Presentation.Card -> out.put("taskId", p.taskId)
      Presentation.Idle -> Unit
    }
    s.flash?.takeIf { it.untilElapsed > nowElapsed }?.let { out.put("flash", it.color.name.lowercase()) }
    return out
  }

  private companion object {
    const val TAG = "FusionNotch"
    const val TICK_MS = 250L
    const val ISLAND_POLL_MS = 400L
  }
}
