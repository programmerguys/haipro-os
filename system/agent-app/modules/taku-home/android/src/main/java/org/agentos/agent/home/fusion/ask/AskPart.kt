// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.ask

import android.app.assist.AssistStructure
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.service.voice.VoiceInteractionSession
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.agentos.agent.home.R
import org.agentos.agent.home.assistant.AssistantSession
import org.agentos.agent.home.assistant.EntryMode
import org.agentos.agent.home.assistant.SystemAssistantEntry
import org.agentos.agent.home.assistant.SystemInvocation
import org.agentos.agent.home.assistant.VoiceOutcome
import org.agentos.agent.home.assistant.VoicePhase
import org.agentos.agent.home.assistant.VoiceTarget
import org.agentos.agent.home.fusion.core.FusionHost
import org.agentos.agent.home.fusion.core.FusionInvocation
import org.agentos.agent.home.fusion.core.FusionNotch
import org.agentos.agent.home.fusion.core.FusionPolicy
import org.agentos.agent.home.fusion.core.FusionSeams
import org.agentos.agent.home.fusion.core.FusionSurfaces
import org.agentos.agent.home.fusion.core.FusionTarget
import org.json.JSONObject

/**
 * Fusion FM-2, in-place ask (contract §3.3): the quote label above the side key's ask bar, release-to-send on the
 * side key, short answers to a card action as one notch line, and "do it in the background". Loaded by name from
 * `FusionHost.PARTS` (`ask.AskPart`); it plugs in only through FM-0's seams:
 *
 * | Seam | What FM-2 does there |
 * | --- | --- |
 * | `assist` | reads the page (`AssistFactsReader`, on a worker, ≤ 2048 nodes) into [AskTargets]; arms the side key |
 * | `invocationExtra` | the current invocation's `FusionTarget` JSON for the gateway's `receive` (one-shot) |
 * | `overlayTarget` | the bar opened: quick dispatch or an entry part's target; starts the 300 ms side-key decision |
 * | `accessory` | [AskAccessory]: the label 8 dp above the bar |
 * | `installAgent("ask")` | Agent parity: `fusion/state` → `ask`, `fusion/act {part: "ask", action: …}` |
 *
 * Voice reuses the bar's own dictation (the waveform and live transcript in the bar, frame a2); releasing the key
 * stops it and sends what the bar then holds, once. No new recording path. Policy `fusion.sidekey.params.hold`
 * false, or no `sidekey` section in the feed, and everything is today's behaviour.
 */
object AskPart : FusionHost.Part {
  private const val TAG = "FusionAsk"
  /** Longest the capture handoff waits for the page to be read before it sends without a target. */
  private const val EXTRA_WAIT_MS = 250L
  /** Interruption poll while deciding or holding (screen off, bar closed). */
  private const val POLL_MS = 100L
  /** Longest a released hold waits for recognition to finish before it gives up sending. */
  private const val FINISH_WAIT_MS = 10_000L

  private val main = Handler(Looper.getMainLooper())
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val workers = Executors.newFixedThreadPool(2) { r -> Thread(r, "fusion-ask").apply { isDaemon = true } }

  val targets = AskTargets()
  private val hold = SideKeyHold()
  private val quickDispatch = MutableStateFlow(false)
  private val offer = MutableStateFlow<AnswerRule.Offer?>(null)
  private val lastSideKeyReason = AtomicReference<String?>(null)
  @Volatile private var answer: AnswerRule? = null
  @Volatile private var context: Context? = null
  @Volatile private var installed = false
  /** The invocation whose released hold is being sent; null when none. */
  @Volatile private var sending: String? = null

  override fun install(context: Context) {
    if (installed) return
    installed = true
    val app = context.applicationContext
    this.context = app
    FusionSeams.assist = FusionSeams.AssistSink { id, state -> onAssist(app, id, state) }
    FusionSeams.invocationExtra = { targets.extra(SystemInvocation.latest, EXTRA_WAIT_MS) }
    FusionSeams.overlayTarget = { intent -> onOverlay(app, intent) }
    FusionSeams.accessory = AskAccessory(targets, quickDispatch, SystemInvocation.attached) { removeReference() }
    FusionSeams.installAgent("ask", AskAgentPort)
    val session = AssistantSession.get(app)
    answer = AnswerRule(answerParams())
    scope.launch { followSession(session) }
    // From the next loop turn, after every part installed. (FusionHost.feed is one flow for the process's life, so
    // collecting it earlier would be just as safe; the post only keeps the side-key hold out of install itself.)
    main.post { scope.launch { FusionHost.feed.collect { snapshot -> run(hold.on(SideKeyHold.Event.Key(snapshot.sidekey, now())), app) } } }
  }

  // ---- seams ----------------------------------------------------------------------------------------------------

  /** `FusionSeams.assist` (main thread): the page arrived for [invocation]. The read happens on a worker. */
  private fun onAssist(app: Context, invocation: String?, state: VoiceInteractionSession.AssistState) {
    if (invocation == null) return
    targets.begin(invocation)
    val structure: AssistStructure? = state.assistStructure
    val pkg = structure?.activityComponent?.packageName.orEmpty()
    workers.execute {
      val read = try {
        AssistFactsReader.read(appLabel(app, pkg), pkg, structure?.let(AndroidWindow::all))
      } catch (failure: RuntimeException) {
        Log.w(TAG, "page unreadable", failure)
        AssistFactsReader.read(appLabel(app, pkg), pkg, null)
      }
      targets.facts(invocation, read, FusionInvocation.fieldResolver)
    }
    if (holdParams().hold) workers.execute {
      // A side key that could not be read gets one more probe (the broker rate-limits it).
      try {
        val r = FusionHost.call("sidekey/arm").let { it.optJSONObject("result") ?: it }
        lastSideKeyReason.set(if (r.optBoolean("available")) "available" else r.optString("reason", "unavailable"))
      } catch (failure: Exception) { lastSideKeyReason.set(code(failure)) }
    }
  }

  /** `FusionSeams.overlayTarget` (main thread): the bar opened in text mode. */
  private fun onOverlay(app: Context, intent: Intent) {
    val quick = intent.getBooleanExtra(SystemAssistantEntry.EXTRA_QUICK_DISPATCH, false)
    quickDispatch.value = quick
    val target = FusionTarget.read(intent)
    val cause = FusionTarget.cause(intent)
    if (target != null && cause != null && FusionSurfaces.allowed(FusionSurfaces.Surface.AskBar, cause)) {
      targets.overlay(target, cause)
      return
    }
    if (!quick) { targets.end(); return }
    val invocation = SystemInvocation.latest ?: return
    targets.begin(invocation)
    run(hold.on(SideKeyHold.Event.Open(invocation, now(), System.currentTimeMillis(), FusionHost.feed.value.sidekey, holdParams())), app)
  }

  /** The × on the label: the message goes without this screen (today's chip × does the same). */
  fun removeReference() {
    if (targets.state.value?.source == AskTargets.Source.SideKey) SystemInvocation.detach()
    targets.detach()
  }

  // ---- side key -------------------------------------------------------------------------------------------------

  private fun run(effects: List<SideKeyHold.Effect>, app: Context) {
    for (effect in effects) when (effect) {
      is SideKeyHold.Effect.Schedule -> schedule(app)
      SideKeyHold.Effect.StartVoice -> startVoice(app)
      is SideKeyHold.Effect.FinishVoice -> finishVoice(app)
      SideKeyHold.Effect.CancelVoice -> {
        val session = AssistantSession.get(app)
        val v = session.voice.state.value
        if (v.target == VoiceTarget.Dictation && v.listening) session.closeEntry()
      }
    }
  }

  /** Ticks the decision / hold every [POLL_MS] while it runs, and checks for interruptions. */
  private fun schedule(app: Context) {
    main.removeCallbacksAndMessages(this)
    val tick = object : Runnable {
      override fun run() {
        val phase = hold.state.phase
        if (phase != SideKeyHold.Phase.Deciding && phase != SideKeyHold.Phase.Holding) return
        val session = AssistantSession.get(app)
        val interactive = app.getSystemService(PowerManager::class.java)?.isInteractive != false
        if (!interactive || session.state.value.entry != EntryMode.Text) run(hold.on(SideKeyHold.Event.Interrupted), app)
        else run(hold.on(SideKeyHold.Event.Tick(now())), app)
        if (hold.state.phase == SideKeyHold.Phase.Deciding || hold.state.phase == SideKeyHold.Phase.Holding)
          main.postAtTime(this, this@AskPart, SystemClock.uptimeMillis() + POLL_MS)
      }
    }
    main.postAtTime(tick, this, SystemClock.uptimeMillis() + POLL_MS)
  }

  private fun startVoice(app: Context) {
    val session = AssistantSession.get(app)
    try {
      session.startDictation()
    } catch (failure: Exception) {
      Log.w(TAG, "side-key voice unavailable: ${failure.message}")
      run(hold.on(SideKeyHold.Event.VoiceEnded), app)
      hint(app.getString(R.string.fusion_ask_voice_unavailable), plain = true)
    }
  }

  /** The key was released (or the hold ran out): stop, wait for recognition, then send the bar's text once. */
  private fun finishVoice(app: Context) {
    val session = AssistantSession.get(app)
    val invocation = hold.state.invocation ?: return
    if (sending == invocation) return
    sending = invocation
    val v = session.voice.state.value
    if (v.target != VoiceTarget.Dictation || v.phase == VoicePhase.Idle) { sending = null; return }
    session.stopDictation()
    scope.launch {
      try {
        val closed = withTimeoutOrNull(FINISH_WAIT_MS) {
          session.voice.state.first { it.target != VoiceTarget.Dictation || it.phase == VoicePhase.Closed || it.phase == VoicePhase.Idle }
        }
        // Recognition failed or was cancelled: the bar says so itself; nothing is sent.
        if (closed == null || closed.outcome !is VoiceOutcome.Success) return@launch
        delay(16) // the result joins the draft on the same loop; read it after that update
        val s = session.state.value
        if (s.entry != EntryMode.Text || SystemInvocation.latest.let { it != null && it != invocation }) return@launch
        val text = s.draft
        if (text.isBlank()) return@launch
        session.send(text)
        // Quick dispatch: the bar gets out of the way once the message is handed over (as its send button does).
        withTimeoutOrNull(30_000) { session.state.first { !it.sending } }
        if (session.state.value.entry == EntryMode.Text) session.closeEntry()
      } catch (failure: Exception) {
        Log.w(TAG, "side-key send failed: ${failure.message}")
      } finally {
        sending = null
      }
    }
  }

  // ---- answers --------------------------------------------------------------------------------------------------

  private suspend fun followSession(session: AssistantSession) {
    var previous = session.state.value
    scope.launch {
      // Time-based rules (the 8 s offer, the ack window) with no state change.
      while (isActive) {
        delay(1_000)
        val s = session.state.value
        if (s.working || answer?.state?.ack != null) apply(answer?.tick(s, now(), notchInstalled()).orEmpty(), session)
      }
    }
    session.state.collect { next ->
      if (previous.entry == EntryMode.Text && next.entry != EntryMode.Text) {
        targets.end()
        quickDispatch.value = false
        context?.let { run(hold.on(SideKeyHold.Event.Interrupted), it) }
      }
      apply(answer?.on(previous, next, now(), notchInstalled()).orEmpty(), session)
      previous = next
    }
  }

  private fun apply(effects: List<AnswerRule.Effect>, session: AssistantSession) {
    for (effect in effects) when (effect) {
      AnswerRule.Effect.Collapse -> session.collapseIsland()
      is AnswerRule.Effect.Hint -> hint(effect.text, plain = false)
      is AnswerRule.Effect.Offer -> offer.value = effect.offer
      AnswerRule.Effect.Withdraw -> offer.value = null
    }
  }

  /** "Do it in the background": the card collapses and the task is tracked (FM-1's line, without the 20 s wait). */
  fun background(): JSONObject {
    val taken = runOnMain {
      val o = answer?.take() ?: return@runOnMain null
      offer.value = null
      context?.let { AssistantSession.get(it).collapseIsland() }
      o
    } ?: throw org.agentos.agent.home.assistant.AssistantException("FUSION_NOTHING_TO_TRACK", "no running turn is offered")
    val out = JSONObject().put("threadId", taken.threadId).put("turnId", taken.turnId).put("collapsed", true)
    return try {
      FusionHost.call("task/track", JSONObject().put("taskId", taken.taskId ?: JSONObject.NULL).put("threadId", taken.threadId))
      out.put("tracked", true)
    } catch (failure: Exception) {
      // Without FM-1 the broker answers FUSION_GROUP_UNAVAILABLE: the card is still out of the way.
      out.put("tracked", false).put("code", code(failure))
    }
  }

  private fun hint(text: String, plain: Boolean) {
    try { FusionNotch.hint(text, FusionSurfaces.Cause.UserActionResult, plain = plain) }
    catch (failure: RuntimeException) { Log.w(TAG, "hint refused: ${failure.message}") }
  }

  private fun notchInstalled(): Boolean = FusionNotch.impl != null

  // ---- policy and helpers ---------------------------------------------------------------------------------------

  internal fun holdParams(): SideKeyHold.Params = try {
    val p = FusionHost.policy.params(FusionPolicy.SIDEKEY_PARAMS)
    SideKeyHold.Params(p.bool("hold"), p.number("holdDecideMs").toLong().coerceIn(0, 2_000), p.number("holdMaxMs").toLong().coerceIn(1_000, 120_000))
  } catch (failure: RuntimeException) {
    SideKeyHold.Params(hold = false, decideMs = 300, maxMs = 60_000)
  }

  private fun answerParams(): AnswerRule.Params = try {
    val p = FusionHost.policy.params(FusionPolicy.NOTCH_PARAMS)
    AnswerRule.Params(p.number("ackWindowMs").toLong(), p.number("hintMaxChars").toInt())
  } catch (failure: RuntimeException) {
    AnswerRule.Params(15_000, 24)
  }

  @Suppress("DEPRECATION")
  private fun appLabel(app: Context, pkg: String): String = if (pkg.isEmpty()) "" else try {
    val pm = app.packageManager
    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
  } catch (_: Exception) { "" }

  private fun code(failure: Exception): String =
    (failure as? org.agentos.agent.home.assistant.GatewayException)?.code ?: failure.message ?: "UNAVAILABLE"

  private fun now(): Long = SystemClock.uptimeMillis()

  /** Runs [block] on the main thread and waits (≤ 2 s) for its answer; inline when already there. */
  private fun <T> runOnMain(block: () -> T): T? {
    if (Looper.myLooper() == Looper.getMainLooper()) return block()
    val result = AtomicReference<T?>(null)
    val failure = AtomicReference<Throwable?>(null)
    val done = CountDownLatch(1)
    main.post { try { result.set(block()) } catch (t: Throwable) { failure.set(t) } finally { done.countDown() } }
    if (!done.await(2, TimeUnit.SECONDS)) throw org.agentos.agent.home.assistant.AssistantException("UNAVAILABLE", "main thread busy")
    failure.get()?.let { throw it }
    return result.get()
  }

  // ---- Agent parity ---------------------------------------------------------------------------------------------

  /**
   * `fusion/state` → `ask`: the label's target and lines, the side key's decision, the answer rule. `fusion/act`
   * with `part: "ask"`: `detach` (the ×), `background` ("do it in the background"), `sidekey` (the broker's key
   * state). Same data and checks as the GUI (references/ask.md).
   */
  object AskAgentPort : FusionSeams.AgentPort {
    override fun state(): JSONObject {
      val current = targets.state.value
      val out = JSONObject()
      out.put("target", current?.target?.toJson() ?: JSONObject.NULL)
      out.put("source", current?.source?.name?.lowercase() ?: JSONObject.NULL)
      out.put("detached", current?.detached == true)
      out.put("complete", current?.complete == true)
      out.put("shows", AskAccessory.shows(current, quickDispatch.value, SystemInvocation.attached.value?.invocationId))
      val h = hold.state
      val p = holdParams()
      out.put("sidekey", JSONObject().put("phase", h.phase.name.lowercase()).put("ended", h.ended ?: JSONObject.NULL)
        .put("hold", p.hold).put("holdDecideMs", p.decideMs).put("holdMaxMs", p.maxMs)
        .put("readable", FusionHost.feed.value.sidekey != null).put("lastArm", lastSideKeyReason.get() ?: JSONObject.NULL))
      val a = answer?.state
      out.put("answer", JSONObject()
        .put("ack", a?.ack?.let { JSONObject().put("threadId", it.threadId).put("turnId", it.turnId ?: JSONObject.NULL) } ?: JSONObject.NULL)
        .put("background", offer.value?.let { JSONObject().put("threadId", it.threadId).put("turnId", it.turnId) } ?: JSONObject.NULL)
        .put("lastHint", a?.lastHint ?: JSONObject.NULL)
        .put("notch", notchInstalled()))
      return out
    }

    override fun act(args: JSONObject): JSONObject = when (val action = args.opt("action")) {
      "detach" -> {
        runOnMain { removeReference() }
        JSONObject().put("detached", true)
      }
      "background" -> background()
      "sidekey" -> FusionHost.call("sidekey/state")
      else -> throw org.agentos.agent.home.assistant.AssistantException("INVALID_ARGUMENT", "unknown ask action: $action")
    }
  }
}
