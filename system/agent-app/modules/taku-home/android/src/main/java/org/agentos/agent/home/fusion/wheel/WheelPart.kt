// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.wheel

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.Executors
import org.agentos.agent.home.assistant.AssistantException
import org.agentos.agent.home.assistant.AssistantSession
import org.agentos.agent.home.assistant.SystemAssistantEntry
import org.agentos.agent.home.assistant.SystemInvocation
import org.agentos.agent.home.fusion.core.FusionHost
import org.agentos.agent.home.fusion.core.FusionNotch
import org.agentos.agent.home.fusion.core.FusionPolicy
import org.agentos.agent.home.fusion.core.FusionSeams
import org.agentos.agent.home.fusion.core.FusionSurfaces
import org.json.JSONArray
import org.json.JSONObject

/**
 * Fusion FM-6A, the hold wheel (contract §3.7): while a finger holds the system navigation handle inside an app,
 * five round keys stand on an arc above Cancel and Keep talking; slide to one and release to run it. On Taku's
 * desktop there are only the two arcs. Loaded by name from `FusionHost.PARTS` (`wheel.WheelPart`); it plugs in only
 * through FM-0's seams:
 *
 * | Seam | What the wheel does there |
 * | --- | --- |
 * | `holdZones` | [WheelZones]: the key under a held finger (`holdKey`), and what a release on it does |
 * | `holdOverlay` | [WheelOverlay]: the keys, drawn in the hold page over its arcs |
 * | `installAgent("wheel")` | Agent parity: `fusion/state` → `wheel`, `fusion/act {part: "wheel", action: …}` |
 *
 * It adds no window and starts no Activity (the keys are drawn inside the hold page), never vibrates or sounds, and
 * asks the model only to rank: [WheelRecommend].
 */
object WheelPart : FusionHost.Part {
  private val main = Handler(Looper.getMainLooper())
  private val worker by lazy { Executors.newSingleThreadExecutor { Thread(it, "fusion-wheel").apply { isDaemon = true } } }
  private val desktop = DesktopOnScreen()
  @Volatile private var app: Context? = null

  internal val controller = WheelController(
    policy = { FusionHost.policy },
    where = { WheelWhere(desktop.surface()) },
    // No FM-0 seam hands the page under a navigation-handle hold to the wheel yet (docs/fusion/status/FM-6A.md,
    // open seams): with nothing to rank on, no recommendation is asked for and the slot shows its default.
    facts = { null },
    recommend = { args, done ->
      worker.execute {
        val answer = try { FusionHost.call("wheel/recommend", args) } catch (_: Exception) { null }
        main.post { done(answer) }
      }
    },
    clock = SystemClock::uptimeMillis,
    later = { delayMs, block -> main.postDelayed(block, delayMs) },
  )

  override fun install(context: Context) {
    val application = context.applicationContext
    app = application
    (application as? Application)?.let { desktop.watch(it) }
    FusionSeams.holdZones = WheelZones(controller, session = { app?.let(AssistantSession::get) }, run = ::run)
    FusionSeams.holdOverlay = { holdKey -> WheelOverlay(holdKey, controller) }
    FusionSeams.installAgent("wheel", WheelAgentPort)
  }

  /** Does [action] on [session] (main thread) and returns what it did. */
  private fun run(action: WheelAction, session: AssistantSession): String {
    val context = app
    // Not installed cannot happen once the seam is set; if it ever does, the release must still end the hold.
    if (context == null) { session.cancelVoice(); return "failed" }
    return WheelActions.run(action, SessionHost(session), ResourceWords(context))
  }

  /** A key's reach into the assistant session: only calls any release could make. */
  private class SessionHost(private val session: AssistantSession) : WheelActions.Host {
    override fun said(): String = session.voice.state.value.transcript

    override fun sendSaid() = session.finishVoice()

    override fun sendText(text: String): Boolean {
      // Closing the entry revokes the recording for good (a result still on its way can no longer be sent) and
      // ends this invocation. The message must still name the invocation, so the gateway can attach its screen:
      // name it again for exactly this one send.
      val invocation = SystemInvocation.latest
      session.cancelVoice()
      return try {
        SystemInvocation.latest = invocation
        session.send(text)
        true
      } catch (_: AssistantException) {
        false
      } finally {
        SystemInvocation.end()
      }
    }

    override fun stop() = session.cancelVoice()

    override fun hint(text: String) {
      // A hint the notch refuses or cannot draw must not undo what the key already did.
      try { FusionNotch.hint(text, FusionSurfaces.Cause.UserActionResult) } catch (_: RuntimeException) { }
    }
  }

  private class ResourceWords(private val context: Context) : WheelActions.Words {
    override fun prompt(item: String): String? = WheelWords.prompt(item)?.let(context::getString)
    override val saveUnavailable: String get() = context.getString(org.agentos.agent.home.R.string.fusion_wheel_save_unavailable_hint)
    override val translateUnavailable: String get() = context.getString(org.agentos.agent.home.R.string.fusion_wheel_translate_unavailable_hint)
    override val sendFailed: String get() = context.getString(org.agentos.agent.home.R.string.fusion_wheel_send_failed_hint)
  }

  /**
   * Whether Taku's desktop is on screen, from the app's own Activity callbacks: the one "where am I" fact Home can
   * tell without asking anyone. The desktop stays started under the translucent hold page, and is stopped while
   * another app is in front. Until the callbacks are registered the answer is the desktop, so the wheel stays away.
   */
  internal class DesktopOnScreen : Application.ActivityLifecycleCallbacks {
    @Volatile private var watching = false
    @Volatile private var started = 0
    private val desktops = HashSet<Int>()

    fun watch(application: Application) {
      if (watching) return
      application.registerActivityLifecycleCallbacks(this)
      watching = true
    }

    fun surface(): String = if (!watching || started > 0) WheelLayouts.SURFACE_HOME else WheelLayouts.SURFACE_APP

    override fun onActivityStarted(activity: Activity) {
      if (activity.javaClass.name == SystemAssistantEntry.HOME && desktops.add(System.identityHashCode(activity))) started = desktops.size
    }

    override fun onActivityStopped(activity: Activity) = gone(activity)
    override fun onActivityDestroyed(activity: Activity) = gone(activity)

    private fun gone(activity: Activity) {
      if (desktops.remove(System.identityHashCode(activity))) started = desktops.size
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
  }

  /**
   * `fusion/state` → `wheel`, and `fusion/act` with `part: "wheel"` (skill reference `haipro-fusion/references/wheel.md`).
   * The Agent reads the same wheel the finger sees, and works it the way a finger does: by replaying the hold
   * through `gesture/event`, with the key positions `keys` answers. Nothing here runs a key.
   */
  internal object WheelAgentPort : FusionSeams.AgentPort {
    override fun state(): JSONObject {
      val out = JSONObject().put("installed", true).put("surface", desktop.surface())
      val hold = controller.hold.value
      out.put("hold", if (hold == null) JSONObject.NULL else JSONObject()
        .put("gestureId", hold.gestureId).put("layout", hold.layout.name)
        .put("keys", JSONArray(hold.layout.keys.map { it.id })).put("surface", hold.where.surface)
        .put("rec", JSONObject().put("item", hold.slot.item).put("default", hold.slot.fallback)
          .put("phase", hold.slot.phase.name.lowercase())))
      val last = controller.lastReleased
      out.put("lastRelease", if (last == null) JSONObject.NULL else JSONObject().put("gestureId", last.gestureId)
        .put("key", last.key).put("item", last.item ?: JSONObject.NULL).put("result", last.result).put("atMs", last.atMs))
      val policy = FusionHost.policy
      out.put("policy", JSONObject().put("layout", policy.slot(FusionPolicy.WHEEL_LAYOUT).current().seq)
        .put("params", policy.slot(FusionPolicy.WHEEL_PARAMS).current().seq))
      return out
    }

    override fun act(args: JSONObject): JSONObject = when (val action = args.opt("action")) {
      // Which wheel a hold would get in a given place: reads the two tables, changes nothing.
      "layout" -> {
        val surface = args.opt("surface") as? String ?: desktop.surface()
        val where = WheelWhere(surface, args.opt("package") as? String, args.opt("hasField") as? Boolean, args.opt("hasSelection") as? Boolean)
        val layout = WheelLayouts.resolve(where, FusionHost.policy)
        if (layout == null) JSONObject().put("layout", WheelLayouts.NONE)
        else JSONObject().put("layout", layout.name).put("keys", JSONArray(layout.keys.map { it.id }))
          .put("rec", layout.recDefault).put("recommendWaitMs", layout.recommendWaitMs)
      }
      // Where the keys are on a hold surface of the given size (px): what a replayed gesture aims at.
      "keys" -> {
        val width = size(args, "width")
        val height = size(args, "height")
        val wheel = VoiceWheel(width, height)
        val keys = JSONArray()
        for (index in 0 until VoiceWheel.KEYS) keys.put(JSONObject().put("index", index)
          .put("x", wheel.keyX(index).toDouble()).put("y", wheel.keyY(index).toDouble()))
        JSONObject().put("keys", keys).put("keyRadius", wheel.keyRadius.toDouble()).put("hitRadius", wheel.hitRadius.toDouble())
          .put("centerX", wheel.centerX.toDouble()).put("centerY", wheel.centerY.toDouble()).put("arcReach", wheel.arcReach.toDouble())
      }
      // One recommendation, asked now, judged by the same rule as a hold's (a late or unknown answer is "none").
      "recommend" -> {
        val where = WheelWhere(WheelLayouts.SURFACE_APP, args.opt("package") as? String)
        val layout = WheelLayouts.resolve(where, FusionHost.policy) ?: throw AssistantException("UNAVAILABLE", "no wheel for an app: the layout table says none")
        val facts = WheelFacts(text(args, "app"), text(args, "title"), text(args, "text"))
        val request = WheelRecommend.request(layout, facts) ?: throw AssistantException("INVALID_ARGUMENT", "app, title or text is required, and recommendWaitMs must not be 0")
        val started = SystemClock.uptimeMillis()
        val waiting = WheelRecommend.waiting(layout, started)
        val answer = try { FusionHost.call("wheel/recommend", request) } catch (_: Exception) { null }
        val now = SystemClock.uptimeMillis()
        val slot = if (answer == null) WheelRecommend.failed(waiting) else WheelRecommend.answered(waiting, WheelRecommend.itemOf(answer), now)
        JSONObject().put("item", slot.item).put("default", slot.fallback).put("phase", slot.phase.name.lowercase())
          .put("elapsedMs", now - started).put("waitMs", layout.recommendWaitMs)
      }
      else -> throw AssistantException("INVALID_ARGUMENT", "unknown wheel action: $action")
    }

    private fun size(args: JSONObject, key: String): Float {
      val value = (args.opt(key) as? Number)?.toFloat()
      if (value == null || !value.isFinite() || value <= 0f || value > 100_000f) throw AssistantException("INVALID_ARGUMENT", "$key must be a positive number of px")
      return value
    }

    private fun text(args: JSONObject, key: String): String = when (val value = args.opt(key)) {
      null -> ""
      is String -> value
      else -> throw AssistantException("INVALID_ARGUMENT", "$key must be a string")
    }
  }
}
