package org.agentos.agent.home

import com.facebook.react.bridge.ReactContext
import expo.modules.kotlin.exception.Exceptions
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import org.json.JSONObject

/**
 * `TakuHome`, the JavaScript bridge Home keeps for the chat: the voice effect view, the bundled SVG assets chat cards
 * draw (`asset:feed/…`), and the AI setup pages. The prefab Feed card and Panel page bridges are gone: live surfaces
 * read data from the live data bus (TakuLiveData) and are written by an Agent (`liveui/…`).
 */
class TakuHomeModule : Module() {
  private val context: ReactContext
    get() = appContext.reactContext as? ReactContext ?: throw Exceptions.ReactContextLost()

  override fun definition() = ModuleDefinition {
    Name("TakuHome")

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
