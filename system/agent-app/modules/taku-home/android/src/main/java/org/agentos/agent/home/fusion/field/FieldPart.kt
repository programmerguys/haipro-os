// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.field

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.inputmethod.InputMethodManager
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.agentos.agent.home.R
import org.agentos.agent.home.fusion.core.FusionAppearance
import org.agentos.agent.home.fusion.core.FusionHost
import org.agentos.agent.home.fusion.core.FusionInvocation
import org.agentos.agent.home.fusion.core.FusionMotion
import org.agentos.agent.home.fusion.core.FusionNotch
import org.agentos.agent.home.fusion.core.FusionPolicy
import org.agentos.agent.home.fusion.core.FusionSeams
import org.agentos.agent.home.fusion.core.FusionSurfaces
import org.json.JSONObject

/**
 * FM-3, in-place write-back (contract §3.4), loaded by name by [FusionHost]. It plugs in at two places only:
 *
 * - [FusionInvocation.fieldResolver]: FM-2's invocation facts → the field target ([FieldEligibility]); FM-3 never
 *   references an FM-2 class, and FM-2 never references this one.
 * - [FusionSeams.installAgent] `"field"`: Agent parity for the card (`fusion/state` → `{field: …}`, `fusion/act`
 *   `{part: "field", action: rewrite|dismiss}`; never insert, see [DraftController.AGENT_ACTIONS]).
 *
 * The card follows the broker's `field` feed section through [DraftController]; its window is [DraftCardWindow].
 */
object FieldPart : FusionHost.Part {
  @Volatile private var runtime: DraftRuntime? = null

  override fun install(context: Context) {
    val app = context.applicationContext
    val r = DraftRuntime(app, FusionHost.policy)
    runtime = r
    FusionInvocation.fieldResolver = { facts ->
      val target = FieldEligibility.resolve(facts, FusionHost.policy)
      if (target != null) r.armed(facts.packageName)
      target
    }
    FusionSeams.installAgent("field", r.agent)
    r.start()
  }
}

/** Feed × taps × clock → [DraftController] → window and broker calls. Main thread, except the gateway calls. */
internal class DraftRuntime(private val context: Context, private val policy: FusionPolicy) {
  private val main = Handler(Looper.getMainLooper())
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var state = DraftController.State()
  private val window = DraftCardWindow(context, object : DraftCardWindow.Actions {
    override fun insert() = dispatch(DraftController.Event.TapInsert)
    override fun rewrite() = dispatch(DraftController.Event.TapRewrite)
    override fun swipe(): Boolean { dispatch(DraftController.Event.Swipe); return state.card == null }
    override fun touch() = dispatch(DraftController.Event.Touch)
    // Posted: insets arrive inside the window's layout pass, and dispatch may move that same window.
    override fun ime(height: Int) { main.post { dispatch(DraftController.Event.Ime(IME_INSETS, height)) } }
  })
  private val imeHeight = ImeHeight(context)
  /** The pending re-probe after a keyboard change (one at a time; a newer change restarts the wait). */
  private var reanchor: Runnable? = null

  fun start() {
    scope.launch {
      FusionHost.feed.map { DraftController.parse(it.raw["field"]) }.distinctUntilChanged().collect {
        dispatch(DraftController.Event.Feed(it))
      }
    }
    // A 1 s clock only while there is something to time (a card, or a fresh draft waiting for its probe).
    scope.launch {
      while (true) {
        delay(1_000)
        if (state.card != null) imeHeight.read()?.let { dispatch(DraftController.Event.Ime(IME_VISIBLE, it)) }
        if (state.card != null || state.section.current != null || state.armedPkg != null) dispatch(DraftController.Event.Tick)
      }
    }
  }

  /** FieldEligibility ran for an invocation in [pkg] (any thread). */
  fun armed(pkg: String) { main.post { dispatch(DraftController.Event.Armed(pkg)) } }

  private fun params(): DraftController.Params = try {
    val p = policy.params(FusionPolicy.FIELD_PARAMS)
    DraftController.Params(p.text("insertMode").ifEmpty { "paste" }, p.number("parkMinutes").toInt(), p.number("idleDismissMs").toLong())
  } catch (_: RuntimeException) {
    DraftController.Params()
  }

  fun dispatch(event: DraftController.Event) {
    check(Looper.myLooper() == Looper.getMainLooper()) { "FUSION_FIELD_MAIN_THREAD" }
    val (next, effects) = DraftController.reduce(state, event, System.currentTimeMillis(), params())
    state = next
    render()
    for (effect in effects) perform(effect)
  }

  private fun render() {
    val card = state.card
    if (card == null) { window.hide(); return }
    val shown = window.show(card, dark(), reduced())
    if (!shown) {
      // No window type allowed on this build: the draft waits on the -1 page instead.
      perform(DraftController.Effect.Park(card.draft.id, params().parkMinutes))
      state = state.copy(card = null, settled = state.settled + card.draft.id)
    }
  }

  private fun perform(effect: DraftController.Effect) {
    when (effect) {
      is DraftController.Effect.Insert -> call("field/insert", JSONObject().put("draftId", effect.draftId).put("mode", effect.mode), effect.draftId)
      is DraftController.Effect.Rewrite -> call("field/propose", JSONObject().put("rewrite", effect.draftId), effect.draftId)
      is DraftController.Effect.Park -> call("field/discard",
        JSONObject().put("draftId", effect.draftId).put("park", true).put("parkMinutes", effect.minutes.coerceIn(0, 1440)), null)
      is DraftController.Effect.Probe -> call("field/probe", JSONObject().put("draftId", effect.draftId), null)
      is DraftController.Effect.Reanchor -> {
        // The keyboard animates for ~250 ms and both sources may report it: probe once, after it settles, if the
        // same card is still up and not writing.
        reanchor?.let(main::removeCallbacks)
        val next = Runnable {
          reanchor = null
          val card = state.card
          if (card != null && card.draft.id == effect.draftId && card.phase != DraftController.Phase.Inserting) {
            call("field/probe", JSONObject().put("draftId", effect.draftId), null)
          }
        }
        reanchor = next
        main.postDelayed(next, REANCHOR_SETTLE_MS)
      }
      is DraftController.Effect.Hint -> try {
        FusionNotch.hint(context.getString(R.string.fusion_field_inserted_hint), FusionSurfaces.Cause.UserActionResult)
      } catch (failed: RuntimeException) {
        Log.w(TAG, "inserted hint not shown", failed)
      }
    }
  }

  /** One broker call off the main thread; a refusal of a tap's action comes back as [DraftController.Event.Refused]. */
  private fun call(operation: String, args: JSONObject, refusedFor: String?) {
    io.launch {
      try {
        FusionHost.call(operation, args)
      } catch (failed: Exception) {
        Log.w(TAG, "fusion $operation failed", failed)
        if (refusedFor != null) {
          val code = codeOf(failed)
          main.post { dispatch(DraftController.Event.Refused(refusedFor, code)) }
        }
      }
    }
  }

  private fun codeOf(failed: Exception): String {
    val text = listOfNotNull(failed.message, (failed as? org.agentos.agent.home.assistant.GatewayException)?.code).joinToString(" ")
    return Regex("FIELD_[A-Z_]+").find(text)?.value ?: "FIELD_STATE_UNVERIFIED"
  }

  private fun dark(): Boolean {
    val night = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    return FusionAppearance.resolve(FusionAppearance.Surface.OverApp, night, false, policy) == FusionAppearance.Theme.Dark
  }

  private fun reduced(): Boolean {
    val scale = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    return FusionMotion.reduced(scale, ValueAnimator.areAnimatorsEnabled())
  }

  /** Agent parity: what the card shows, and two of the three things a user can do on it (not insert). */
  val agent = object : FusionSeams.AgentPort {
    override fun state(): JSONObject = onMain { snapshot() }

    override fun act(args: JSONObject): JSONObject {
      // Rewrite and dismiss only: an Agent can never insert (FIELD_INSERT_USER_ONLY), only the user's tap does.
      val event = DraftController.agentEvent(args.optString("action"))
      return onMain {
        val card = state.card ?: throw org.agentos.agent.home.assistant.AssistantException("FAILED_PRECONDITION", "No draft card is showing")
        val wanted = args.optString("draftId")
        if (wanted.isNotEmpty() && wanted != card.draft.id)
          throw org.agentos.agent.home.assistant.AssistantException("FAILED_PRECONDITION", "The card shows another draft")
        dispatch(event)
        snapshot()
      }
    }
  }

  private fun snapshot(): JSONObject {
    val card = state.card
    return JSONObject()
      .put("card", if (card == null) JSONObject.NULL else JSONObject().put("draftId", card.draft.id).put("phase", card.phase.name.lowercase())
        .put("app", card.draft.app).put("pkg", card.draft.pkg).put("text", card.draft.text)
        .put("error", card.error ?: JSONObject.NULL).put("copied", card.copied).put("shownAt", card.shownAt))
      .put("window", window.fidelity)
      .put("current", state.section.current?.id ?: JSONObject.NULL)
      .put("parked", state.section.parked.size)
      .put("foreground", state.section.foreground ?: JSONObject.NULL)
  }

  private fun <T> onMain(block: () -> T): T {
    if (Looper.myLooper() == Looper.getMainLooper()) return block()
    val done = CountDownLatch(1)
    var value: Result<T>? = null
    main.post { value = runCatching(block); done.countDown() }
    if (!done.await(2, TimeUnit.SECONDS)) throw org.agentos.agent.home.assistant.AssistantException("UNAVAILABLE", "Home did not answer")
    return value!!.getOrThrow()
  }

  private companion object {
    const val TAG = "FusionField"
    const val IME_INSETS = "insets"
    const val IME_VISIBLE = "visible"
    const val REANCHOR_SETTLE_MS = 400L
  }
}

/**
 * The keyboard's visible height from the input method manager (hidden `getInputMethodWindowVisibleHeight`, reachable
 * for the platform-signed Home), read once a second while a card is up. The card's own window may not get IME insets
 * (it is not the IME target), so this is the second source. Null when the platform does not offer it.
 */
internal class ImeHeight(context: Context) {
  private val imm = context.getSystemService(InputMethodManager::class.java)
  private var method: Method? = null
  private var unavailable = false

  fun read(): Int? {
    if (unavailable || imm == null) return null
    return try {
      val m = method ?: InputMethodManager::class.java.getMethod("getInputMethodWindowVisibleHeight").also { method = it }
      (m.invoke(imm) as? Int)?.coerceAtLeast(0)
    } catch (_: ReflectiveOperationException) {
      unavailable = true
      null
    } catch (_: RuntimeException) {
      unavailable = true
      null
    }
  }
}
