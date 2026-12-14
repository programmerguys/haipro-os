package org.agentos.agent.home

import com.facebook.react.bridge.ReactContext
import expo.modules.kotlin.exception.Exceptions
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import expo.modules.kotlin.functions.Coroutine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.agentos.agent.home.feed.FeedBusMirror
import org.agentos.agent.home.feed.FeedException
import org.agentos.agent.home.feed.FeedOrigin
import org.agentos.agent.home.feed.FeedRepository
import org.agentos.agent.home.onboarding.OnboardBridge
import org.agentos.agent.home.ui.onboarding.LiveOnboardMount
import org.json.JSONObject

/** Home bridges. The live Feed reads feed.cards and writes through the same repository as home-feed. */
class TakuHomeModule : Module() {
  private val context: ReactContext
    get() = appContext.reactContext as? ReactContext ?: throw Exceptions.ReactContextLost()

  override fun definition() = ModuleDefinition {
    Name("TakuHome")

    Function("onboardSignal") { surfaceId: String, status: String ->
      LiveOnboardMount.signal(surfaceId, status)
    }
    Function("onboardRead") { OnboardBridge.read(context.applicationContext) }
    Function("onboardSave") { expectedRevision: Int, json: String ->
      OnboardBridge.save(context.applicationContext, expectedRevision, json)
    }
    AsyncFunction("onboardEnter") Coroutine { expectedRevision: Int ->
      val app = context.applicationContext
      withContext(Dispatchers.IO) { OnboardBridge.enter(app, expectedRevision) }
    }

    // A surface may edit membership, never dispatch publisher-supplied code, URIs or actions.
    AsyncFunction("feedAction") Coroutine { op: String, id: String ->
      val app = context.applicationContext
      withContext(Dispatchers.IO) {
        try {
          val repo = FeedRepository.get(app)
          when (op) {
            "pin" -> repo.pin(id, FeedOrigin.GUI)
            "unpin" -> repo.unpin(id, FeedOrigin.GUI)
            "remove" -> repo.remove(id, FeedOrigin.GUI)
            "restore" -> repo.restore(id, FeedOrigin.GUI)
            "retry" -> { FeedBusMirror.start(app); repo.loadMore() }
            else -> return@withContext "INVALID_ACTION"
          }
          null
        } catch (e: FeedException) {
          e.code
        }
      }
    }

    View(VoiceEffectExpoView::class) {
      Prop("kind") { view: VoiceEffectExpoView, value: String -> view.effect.kind = value }
      Prop("target") { view: VoiceEffectExpoView, value: String -> view.effect.target = value }
      Prop("level") { view: VoiceEffectExpoView, value: Float -> view.effect.level = value }
      Prop("flat") { view: VoiceEffectExpoView, value: Boolean -> view.effect.flat = value }
      OnViewDidUpdateProps { view: VoiceEffectExpoView -> view.effect.update() }
    }

    Function("readAssetText") { path: String ->
      if (!path.startsWith("feed/") || path.contains("..") || !path.endsWith(".svg")) return@Function null
      try {
        context.assets.open(path).bufferedReader().use { it.readText() }
      } catch (_: java.io.IOException) {
        null
      }
    }

    /**
     * Reopens the Gemini sign-in page or the Fal key page (Figma 2-5) from the chat: something that
     * needs Gemini signed in, or dictation that needs a fal key. Answers `{ok}` or `{ok:false, code}`.
     */
    Function("openAiSetup") { service: String ->
      try {
        val target = org.agentos.agent.home.onboarding.OnboardingService.parse(service)
          ?: throw org.agentos.agent.home.onboarding.OnboardingException("INVALID_SERVICE", "service must be gemini or fal")
        org.agentos.agent.home.onboarding.ServiceSetup.open(context, target)
        JSONObject().put("ok", true).toString()
      } catch (e: org.agentos.agent.home.onboarding.OnboardingException) {
        JSONObject().put("ok", false).put("code", e.code).put("message", e.message).toString()
      }
    }
  }
}
