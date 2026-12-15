package org.agentos.agent.home.assistant

import android.content.Context
import android.net.Uri
import org.json.JSONObject

/**
 * Which setup target fixes a Live Talk missing-key failure. The Audio Engine reports the same
 * `PROVIDER_NOT_CONFIGURED` for a missing fal key (Grok Voice) and a missing Gemini Live key, so
 * the engine code alone cannot say which provider needs a key.
 */
internal object LiveTalkSetup {
  const val FAL = "fal"
  const val GEMINI = "gemini"
  private const val FAL_GROK = "fal-grok"
  private val MISSING_KEY = setOf("PROVIDER_NOT_CONFIGURED", "PROVIDER_REMOVED")
  private const val AUTH_FAILED = "PROVIDER_AUTH_FAILED"
  private const val AUDIO = "content://org.agentos.audio.open-access"

  /** Only a missing key can be fixed by a setup page; other failures never need a settings read. */
  fun missingKey(code: String) = code in MISSING_KEY

  /**
   * [FAL] when the failure is a missing fal key, [GEMINI] when it is a missing Gemini Live key,
   * else null. [provider] is the profile the engine accepted for this connection; when the open
   * request itself was refused it is null, and the answer comes from Taku Audio's [settings] read.
   */
  fun service(code: String, provider: String?, settings: JSONObject?): String? {
    // A key the provider refused is fixed on the same page as a missing one, once the provider is known.
    if (code == AUTH_FAILED && provider != null) return when (provider) { FAL_GROK -> FAL; GEMINI_LIVE -> GEMINI; else -> null }
    if (!missingKey(code)) return null
    if (provider != null) return when (provider) {
      FAL_GROK -> FAL
      GEMINI_LIVE -> GEMINI
      else -> null
    }
    val live = settings?.optJSONObject("live") ?: return null
    val selected = live.optString("profileId").takeIf { it in PROVIDERS } ?: GEMINI_LIVE
    return when (selected) {
      FAL_GROK -> {
        val falConfigured = settings.optJSONObject("fal")?.opt("configured") as? Boolean ?: return null
        FAL.takeIf { !falConfigured }
      }
      GEMINI_LIVE -> {
        val geminiConfigured = live.optJSONObject("gemini")?.opt("configured") as? Boolean ?: return null
        GEMINI.takeIf { !geminiConfigured }
      }
      else -> null
    }
  }

  /** Taku Audio's settings read (the same one onboarding uses); null when unavailable. Blocking. */
  fun readAudioSettings(context: Context): JSONObject? = try {
    val bundle = context.contentResolver.call(Uri.parse(AUDIO), "settings", JSONObject().put("action", "read").toString(), null)
    val envelope = JSONObject(bundle?.getString("result") ?: "{}")
    if (envelope.optBoolean("ok")) envelope.optJSONObject("result") else null
  } catch (_: Exception) { null }

  const val GEMINI_LIVE = "gemini-live"
  /** Live Talk providers in preference order: Gemini Live is the default, Grok Voice via fal the alternative. */
  val PROVIDERS = listOf(GEMINI_LIVE, FAL_GROK)

  /**
   * `assistant/live-provider`: reads Taku Audio's Live Talk provider, and with [profileId] selects it first
   * (`selectLiveProvider`, the same write as Taku Audio's own picker). A change applies to the next call; a call
   * in progress keeps the provider it opened with. Blocking.
   */
  fun provider(context: Context, profileId: String?): JSONObject {
    if (profileId != null) {
      if (profileId !in PROVIDERS) throw AssistantException("INVALID_ARGUMENT", "profileId must be gemini-live or fal-grok")
      val bundle = try {
        context.contentResolver.call(Uri.parse(AUDIO), "settings",
          JSONObject().put("action", "selectLiveProvider").put("profileId", profileId).toString(), null)
      } catch (_: Exception) { null } ?: throw AssistantException("AUDIO_UNAVAILABLE", "Taku Audio is unavailable")
      val envelope = JSONObject(bundle.getString("result") ?: "{}")
      if (!envelope.optBoolean("ok")) throw AssistantException(envelope.optString("code", "SETTINGS_NOT_SAVED"),
        envelope.optString("message", "The Live Talk provider was not changed"))
    }
    val settings = readAudioSettings(context) ?: throw AssistantException("AUDIO_UNAVAILABLE", "Taku Audio is unavailable")
    return providerView(settings)
  }

  /** The provider state a caller needs: the selection, whether it can connect, and each provider's key. */
  fun providerView(settings: JSONObject): JSONObject {
    val live = settings.optJSONObject("live")
    val selected = live?.optString("profileId")?.takeIf { it in PROVIDERS } ?: GEMINI_LIVE
    val gemini = live?.optJSONObject("gemini")?.optBoolean("configured") == true
    val fal = settings.optJSONObject("fal")?.optBoolean("configured") == true
    return JSONObject().put("profileId", selected).put("default", GEMINI_LIVE)
      .put("configured", if (selected == GEMINI_LIVE) gemini else fal)
      .put("providers", org.json.JSONArray(PROVIDERS.map { id ->
        JSONObject().put("profileId", id).put("configured", if (id == GEMINI_LIVE) gemini else fal)
          .put("vision", id == GEMINI_LIVE).put("selected", id == selected)
      }))
  }
}

/**
 * Host policy for `assistant/live-start`:
 * - A normal chat call (`host = "chat"`, the default) requires the target chat activity to be visible,
 *   unless the Quick Dispatch overlay (`AssistantOverlayActivity`) is currently showing.
 * - An overlay/screen call (`host = "overlay"`, e.g. [org.agentos.agent.home.ui.assistant.ScreenLiveCall]
 *   or an external floating overlay with `taku.root`) runs detached without a chat activity.
 * - A background caller with no visible chat, no visible overlay, and `host = "chat"` is still refused
 *   with `HOST_REQUIRED`.
 */
internal object LiveTalkHost {
  const val CHAT = "chat"
  const val OVERLAY = "overlay"
  private val HOSTS = setOf(CHAT, OVERLAY)

  fun parseHost(raw: String?): String = when {
    raw == null -> CHAT
    raw in HOSTS -> raw
    else -> throw AssistantException("INVALID_ARGUMENT", "host must be chat or overlay")
  }

  fun isDetached(host: String, overlayVisible: Boolean, chatVisible: Boolean): Boolean =
    host == OVERLAY || (overlayVisible && !chatVisible)

  fun hasHost(chatVisible: Boolean, detached: Boolean): Boolean = chatVisible || detached
}
