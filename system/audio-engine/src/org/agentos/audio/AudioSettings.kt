// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.Collections

internal data class AudioReadingSettings(val voiceId: String, val speed: Double)
internal data class AudioFalModel(val id: String, val name: String)
internal enum class AudioFalError { KEY_UNREADABLE, MODEL_UNREADABLE }
internal data class AudioFalSettings(
    val configured: Boolean,
    val masked: String?,
    val model: String,
    val models: List<AudioFalModel>,
    val error: AudioFalError?
)
internal enum class AudioLiveProvider(val profileId: String) {
    GROK(AudioProfiles.LIVE_GROK),
    GEMINI(AudioProfiles.LIVE_GEMINI)
}
internal enum class AudioGeminiError { KEY_UNREADABLE }
internal enum class AudioFishError { KEY_UNREADABLE }
internal data class AudioFishVoice(val code: String, val label: String, val id: String)
internal data class AudioFishSettings(
    val configured: Boolean,
    val masked: String?,
    val error: AudioFishError?,
    val model: String = FishTtsProtocol.MODEL_DEFAULT,
    val voiceId: String = FishTtsProtocol.VOICE_NEIGHBOUR_ID,
    val voiceLabel: String = FishTtsProtocol.VOICE_NEIGHBOUR_LABEL,
    val voices: List<AudioFishVoice> = FishTtsProtocol.VOICES.map { AudioFishVoice(it.code, it.label, it.id) },
)
internal data class AudioGeminiSettings(
    val configured: Boolean,
    val masked: String?,
    val error: AudioGeminiError?,
    val model: String = "gemini-live-1",
    val voice: String = "Zephyr",
    val proactive: Boolean = true,
    val clearSpeech: Boolean = true,
    val models: List<String> = DEFAULT_GEMINI_MODELS,
    val voices: List<String> = DEFAULT_GEMINI_VOICES,
)
internal val DEFAULT_GEMINI_MODELS = listOf("gemini-live-1", "gemini-4-live", "gemini-3.8-live", "gemini-3.8-live-extended-thinking")
internal val DEFAULT_GEMINI_VOICES = listOf("Zephyr", "Kore", "Puck", "Aoede", "Leda", "Sulafat", "Charon", "Fenrir", "Orus", "Achernar")
internal data class AudioLiveSettings(val provider: AudioLiveProvider, val configured: Boolean, val gemini: AudioGeminiSettings)
internal data class AudioSettingsSnapshot(
    val enabled: Boolean,
    val audioEnabled: Boolean,
    val systemRevision: Long,
    val audioRevision: Long,
    val reading: Map<String, AudioReadingSettings>,
    val fal: AudioFalSettings,
    val live: AudioLiveSettings,
    val dictation: DictationSettingsView,
    val fish: AudioFishSettings = AudioFishSettings(false, null, null),
) {
    fun toJson(): JSONObject {
        val profiles = JSONObject()
        for ((language, settings) in reading) profiles.put(language, JSONObject()
            .put("voiceId", settings.voiceId).put("speed", settings.speed))
        val models = JSONArray()
        for (model in fal.models) models.put(JSONObject().put("id", model.id).put("name", model.name))
        val fishVoices = JSONArray()
        for (v in fish.voices) fishVoices.put(JSONObject().put("code", v.code).put("label", v.label).put("id", v.id))
        return JSONObject().put("enabled", enabled).put("audioEnabled", audioEnabled)
            .put("systemRevision", systemRevision).put("audioRevision", audioRevision).put("reading", profiles)
            .put("dictation", JSONObject().put(DICTATION_SCOPE, dictation.toJson()))
            .put("fal", JSONObject().put("configured", fal.configured).put("masked", fal.masked ?: JSONObject.NULL)
                .put("model", fal.model).put("models", models).put("realtimeAvailable", false)
                .put("error", fal.error?.name ?: JSONObject.NULL))
            .put("live", JSONObject().put("configured", live.configured).put("profileId", live.provider.profileId)
                .put("gemini", JSONObject().put("configured", live.gemini.configured)
                    .put("masked", live.gemini.masked ?: JSONObject.NULL).put("error", live.gemini.error?.name ?: JSONObject.NULL)
                    .put("model", live.gemini.model).put("voice", live.gemini.voice)
                    .put("proactive", live.gemini.proactive).put("clearSpeech", live.gemini.clearSpeech)
                    .put("models", JSONArray(live.gemini.models)).put("voices", JSONArray(live.gemini.voices))))
            .put("fish", JSONObject().put("configured", fish.configured)
                .put("masked", fish.masked ?: JSONObject.NULL).put("error", fish.error?.name ?: JSONObject.NULL)
                .put("model", fish.model).put("voiceId", fish.voiceId).put("voiceLabel", fish.voiceLabel)
                .put("voices", fishVoices))
    }
}

internal sealed class AudioSettingsCommand {
    /** Saves, replaces or removes a provider key: trusted callers only, never a Permission Center grant. */
    open val isCredential: Boolean get() = false
    object Read : AudioSettingsCommand()
    class SaveFalKey(private val key: String) : AudioSettingsCommand() {
        override val isCredential get() = true
        internal fun addKey(request: JSONObject) { request.put("key", key) }
        override fun toString() = "SaveFalKey([redacted])"
    }
    object RemoveFalKey : AudioSettingsCommand() { override val isCredential get() = true }
    data class SelectFalModel(val model: String) : AudioSettingsCommand()
    class SaveLiveKey(private val key: String) : AudioSettingsCommand() {
        override val isCredential get() = true
        internal fun addKey(request: JSONObject) { request.put("key", key) }
        override fun toString() = "SaveLiveKey([redacted])"
    }
    object RemoveLiveKey : AudioSettingsCommand() { override val isCredential get() = true }
    class SaveFishKey(private val key: String) : AudioSettingsCommand() {
        override val isCredential get() = true
        internal fun addKey(request: JSONObject) { request.put("key", key) }
        override fun toString() = "SaveFishKey([redacted])"
    }
    object RemoveFishKey : AudioSettingsCommand() { override val isCredential get() = true }
    data class ConfigureFish(val model: String? = null, val voiceId: String? = null) : AudioSettingsCommand()
    data class SelectLiveProvider(val provider: AudioLiveProvider) : AudioSettingsCommand()
    data class ConfigureLive(
        val model: String? = null,
        val voice: String? = null,
        val proactive: Boolean? = null,
        val clearSpeech: Boolean? = null,
    ) : AudioSettingsCommand()
    data class SetAudioEnabled(val enabled: Boolean) : AudioSettingsCommand()
    data class ConfigureReading(val language: String, val voiceId: String, val speed: Double) : AudioSettingsCommand()
    data class ResetReading(val language: String) : AudioSettingsCommand()
    data class ConfigureDictation(
        val scope: String,
        val primaryProfileId: String,
        val fallbackProfileId: String?,
        val language: String
    ) : AudioSettingsCommand()
    data class ResetDictation(val scope: String) : AudioSettingsCommand()
}

internal class AudioSettingsFailure(val code: String, message: String) : Exception(message)

internal object AudioSettings {
    fun decode(arg: String?): AudioSettingsCommand {
        try {
            if (arg == null) invalid()
            val tokens = JSONTokener(arg)
            val request = tokens.nextValue() as? JSONObject ?: invalid()
            if (tokens.nextClean() != '\u0000') invalid()
            val action = string(request, "action")
            if (action == "configureLive") {
                val allowed = setOf("action", "model", "voice", "proactive", "clearSpeech")
                val keys = request.keys().asSequence().toSet()
                if (!keys.all { it in allowed } || keys.size < 2) invalid()
                val model = if (request.has("model")) string(request, "model").trim().removePrefix("models/") else null
                val voice = if (request.has("voice")) string(request, "voice").trim() else null
                val proactive = if (request.has("proactive")) request.opt("proactive") as? Boolean ?: invalid() else null
                val clearSpeech = if (request.has("clearSpeech")) request.opt("clearSpeech") as? Boolean ?: invalid() else null
                if (model != null && !MODEL_PATTERN.matches(model)) invalid()
                if (voice != null && voice.isNotEmpty() && !VOICE_PATTERN.matches(voice)) invalid()
                return AudioSettingsCommand.ConfigureLive(model, voice, proactive, clearSpeech)
            }
            if (action == "configureFish") {
                val allowed = setOf("action", "model", "voiceId")
                val keys = request.keys().asSequence().toSet()
                if (!keys.all { it in allowed } || keys.size < 2) invalid()
                val model = if (request.has("model")) string(request, "model").trim() else null
                val voiceId = if (request.has("voiceId")) string(request, "voiceId").trim() else null
                if (model != null && !MODEL_PATTERN.matches(model)) invalid()
                if (voiceId != null && voiceId.isNotEmpty() && !FISH_VOICE_PATTERN.matches(voiceId)) invalid()
                return AudioSettingsCommand.ConfigureFish(model, voiceId)
            }
            val fields = when (action) {
                "read", "removeFalKey", "removeLiveKey", "removeFishKey" -> setOf("action")
                "saveFalKey", "saveLiveKey", "saveFishKey" -> setOf("action", "key")
                "selectFalModel" -> setOf("action", "model")
                "selectLiveProvider" -> setOf("action", "profileId")
                "setAudioEnabled" -> setOf("action", "enabled")
                "configureReading" -> setOf("action", "language", "voiceId", "speed")
                "resetReading" -> setOf("action", "language")
                "configureDictation" -> setOf("action", "scope", "primaryProfileId", "fallbackProfileId", "language")
                "resetDictation" -> setOf("action", "scope")
                else -> throw failure("UNSUPPORTED_OPERATION")
            }
            if (request.keys().asSequence().toSet() != fields) invalid()
            return when (action) {
                "read" -> AudioSettingsCommand.Read
                "saveFalKey" -> AudioSettingsCommand.SaveFalKey(string(request, "key"))
                "removeFalKey" -> AudioSettingsCommand.RemoveFalKey
                "selectFalModel" -> AudioSettingsCommand.SelectFalModel(string(request, "model"))
                "saveLiveKey" -> AudioSettingsCommand.SaveLiveKey(string(request, "key"))
                "removeLiveKey" -> AudioSettingsCommand.RemoveLiveKey
                "saveFishKey" -> AudioSettingsCommand.SaveFishKey(string(request, "key"))
                "removeFishKey" -> AudioSettingsCommand.RemoveFishKey
                "selectLiveProvider" -> AudioSettingsCommand.SelectLiveProvider(liveProvider(string(request, "profileId")) ?: invalid())
                "setAudioEnabled" -> AudioSettingsCommand.SetAudioEnabled(request.opt("enabled") as? Boolean ?: invalid())
                "configureReading" -> {
                    val speed = (request.opt("speed") as? Number)?.toDouble() ?: invalid()
                    if (!speed.isFinite()) invalid()
                    AudioSettingsCommand.ConfigureReading(string(request, "language"), string(request, "voiceId"), speed)
                }
                "configureDictation" -> {
                    val fallback = if (request.isNull("fallbackProfileId")) null else string(request, "fallbackProfileId")
                    AudioSettingsCommand.ConfigureDictation(
                        string(request, "scope"), string(request, "primaryProfileId"), fallback, string(request, "language")
                    )
                }
                "resetDictation" -> AudioSettingsCommand.ResetDictation(string(request, "scope"))
                else -> AudioSettingsCommand.ResetReading(string(request, "language"))
            }
        } catch (error: AudioSettingsFailure) {
            throw error
        } catch (_: Exception) {
            invalid()
        }
    }

    fun execute(context: Context, command: AudioSettingsCommand): AudioSettingsSnapshot {
        try {
            val request = encode(command).put("op", "settings")
            return snapshot(EngineConfig.control(request), context)
        } catch (error: AudioSettingsFailure) {
            throw error
        } catch (error: AudioFailure) {
            throw failure(error.code)
        } catch (_: Exception) {
            throw failure("CONFIG_UNAVAILABLE")
        }
    }

    fun failure(code: String): AudioSettingsFailure = when (code) {
        "INVALID_ARGUMENT" -> AudioSettingsFailure(code, "Invalid settings parameters. Check and retry")
        "UNSUPPORTED_OPERATION" -> AudioSettingsFailure(code, "This audio settings operation is not supported")
        "PROVIDER_NOT_CONFIGURED" -> AudioSettingsFailure(code, "First add or save your fal Key again in Taku Audio")
        "SETTINGS_UNREADABLE" -> AudioSettingsFailure(code, "Saved audio settings cannot be read. Select them again in Taku Audio")
        "UNSUPPORTED_LANGUAGE" -> AudioSettingsFailure(code, "The recognition language is not supported. Select Chinese or English")
        "SETTINGS_NOT_SAVED" -> AudioSettingsFailure(code, "Could not confirm settings were saved. Refresh to check the current state")
        else -> AudioSettingsFailure("CONFIG_UNAVAILABLE", "Audio configuration service temporarily unavailable. Refresh and retry")
    }

    private fun encode(command: AudioSettingsCommand): JSONObject = JSONObject().apply {
        when (command) {
            AudioSettingsCommand.Read -> put("action", "read")
            is AudioSettingsCommand.SaveFalKey -> { put("action", "saveFalKey"); command.addKey(this) }
            AudioSettingsCommand.RemoveFalKey -> put("action", "removeFalKey")
            is AudioSettingsCommand.SelectFalModel -> put("action", "selectFalModel").put("model", command.model)
            is AudioSettingsCommand.SaveLiveKey -> { put("action", "saveLiveKey"); command.addKey(this) }
            AudioSettingsCommand.RemoveLiveKey -> put("action", "removeLiveKey")
            is AudioSettingsCommand.SaveFishKey -> { put("action", "saveFishKey"); command.addKey(this) }
            AudioSettingsCommand.RemoveFishKey -> put("action", "removeFishKey")
            is AudioSettingsCommand.ConfigureFish -> {
                put("action", "configureFish")
                command.model?.let { put("model", it) }
                command.voiceId?.let { put("voiceId", it) }
            }
            is AudioSettingsCommand.SelectLiveProvider -> put("action", "selectLiveProvider").put("profileId", command.provider.profileId)
            is AudioSettingsCommand.ConfigureLive -> {
                put("action", "configureLive")
                command.model?.let { put("model", it) }
                command.voice?.let { put("voice", it) }
                command.proactive?.let { put("proactive", it) }
                command.clearSpeech?.let { put("clearSpeech", it) }
            }
            is AudioSettingsCommand.SetAudioEnabled -> put("action", "setAudioEnabled").put("enabled", command.enabled)
            is AudioSettingsCommand.ConfigureReading -> put("action", "configureReading").put("language", command.language)
                .put("voiceId", command.voiceId).put("speed", command.speed)
            is AudioSettingsCommand.ResetReading -> put("action", "resetReading").put("language", command.language)
            is AudioSettingsCommand.ConfigureDictation -> put("action", "configureDictation")
                .put("scope", command.scope).put("primaryProfileId", command.primaryProfileId)
                .put("fallbackProfileId", command.fallbackProfileId ?: JSONObject.NULL).put("language", command.language)
            is AudioSettingsCommand.ResetDictation -> put("action", "resetDictation").put("scope", command.scope)
        }
    }

    private fun snapshot(value: JSONObject, context: Context): AudioSettingsSnapshot {
        fun boolean(objectValue: JSONObject, key: String) = objectValue.get(key) as? Boolean ?: error("Invalid settings state")
        fun text(objectValue: JSONObject, key: String) = objectValue.get(key) as? String ?: error("Invalid settings state")
        fun revision(key: String): Long {
            val number = value.get(key)
            check(number is Int || number is Long)
            return (number as Number).toLong().also { check(it >= 0) }
        }
        val profiles = value.getJSONObject("reading")
        val reading = linkedMapOf<String, AudioReadingSettings>()
        for (language in profiles.keys()) {
            val profile = profiles.getJSONObject(language)
            val speed = profile.get("speed") as? Number ?: error("Invalid reading state")
            check(speed.toDouble().isFinite())
            reading[language] = AudioReadingSettings(text(profile, "voiceId"), speed.toDouble())
        }
        val fal = value.getJSONObject("fal")
        val entries = fal.getJSONArray("models")
        val models = ArrayList<AudioFalModel>(entries.length())
        for (index in 0 until entries.length()) {
            val model = entries.getJSONObject(index)
            models.add(AudioFalModel(text(model, "id"), text(model, "name")))
        }
        check(!boolean(fal, "realtimeAvailable"))
        val masked = if (fal.isNull("masked")) null else text(fal, "masked")
        val falError = if (fal.isNull("error")) null else AudioFalError.valueOf(text(fal, "error"))
        val live = value.getJSONObject("live")
        val provider = liveProvider(text(live, "profileId")) ?: error("Invalid Live Talk provider")
        val gemini = live.getJSONObject("gemini")
        val geminiMasked = if (gemini.isNull("masked")) null else text(gemini, "masked")
        val geminiError = if (gemini.isNull("error")) null else AudioGeminiError.valueOf(text(gemini, "error"))
        val geminiModel = (gemini.opt("model") as? String)?.trim()?.removePrefix("models/")?.takeIf { MODEL_PATTERN.matches(it) } ?: "gemini-live-1"
        val geminiVoice = (gemini.opt("voice") as? String)?.trim()?.takeIf { it.isEmpty() || VOICE_PATTERN.matches(it) } ?: "Zephyr"
        val geminiProactive = gemini.opt("proactive") as? Boolean ?: true
        val geminiClearSpeech = gemini.opt("clearSpeech") as? Boolean ?: true
        val geminiModels = gemini.optJSONArray("models")?.let { arr ->
            List(arr.length()) { arr.optString(it) }.filter { it.isNotBlank() }.ifEmpty { DEFAULT_GEMINI_MODELS }
        } ?: DEFAULT_GEMINI_MODELS
        val geminiVoices = gemini.optJSONArray("voices")?.let { arr ->
            List(arr.length()) { arr.optString(it) }.filter { it.isNotBlank() }.ifEmpty { DEFAULT_GEMINI_VOICES }
        } ?: DEFAULT_GEMINI_VOICES
        val fish = value.optJSONObject("fish")
        val fishSettings = if (fish == null) {
            AudioFishSettings(false, null, null)
        } else {
            val fMasked = if (fish.isNull("masked")) null else text(fish, "masked")
            val fError = if (fish.isNull("error")) null else AudioFishError.valueOf(text(fish, "error"))
            val fModel = (fish.opt("model") as? String)?.trim()?.takeIf { MODEL_PATTERN.matches(it) } ?: FishTtsProtocol.MODEL_DEFAULT
            val fVoiceId = (fish.opt("voiceId") as? String)?.trim()?.takeIf { FISH_VOICE_PATTERN.matches(it) } ?: FishTtsProtocol.VOICE_NEIGHBOUR_ID
            val fVoiceLabel = (fish.opt("voiceLabel") as? String)?.trim()?.ifBlank { FishTtsProtocol.voiceLabel(fVoiceId) } ?: FishTtsProtocol.voiceLabel(fVoiceId)
            val fVoices = fish.optJSONArray("voices")?.let { arr ->
                List(arr.length()) { idx ->
                    val o = arr.optJSONObject(idx) ?: return@List null
                    AudioFishVoice(o.optString("code"), o.optString("label"), o.optString("id"))
                }.filterNotNull().ifEmpty { FishTtsProtocol.VOICES.map { AudioFishVoice(it.code, it.label, it.id) } }
            } ?: FishTtsProtocol.VOICES.map { AudioFishVoice(it.code, it.label, it.id) }
            AudioFishSettings(boolean(fish, "configured"), fMasked, fError, fModel, fVoiceId, fVoiceLabel, Collections.unmodifiableList(fVoices))
        }
        return AudioSettingsSnapshot(boolean(value, "enabled"), boolean(value, "audioEnabled"),
            revision("systemRevision"), revision("audioRevision"), Collections.unmodifiableMap(reading),
            AudioFalSettings(boolean(fal, "configured"), masked, text(fal, "model"), Collections.unmodifiableList(models), falError),
            AudioLiveSettings(provider, boolean(live, "configured"), AudioGeminiSettings(
                boolean(gemini, "configured"), geminiMasked, geminiError,
                geminiModel, geminiVoice, geminiProactive, geminiClearSpeech,
                Collections.unmodifiableList(geminiModels), Collections.unmodifiableList(geminiVoices),
            )),
            DictationResolver(context).inspect(value),
            fishSettings)
    }

    private val MODEL_PATTERN = Regex("^[A-Za-z0-9._-]{1,64}$")
    private val VOICE_PATTERN = Regex("^[A-Za-z]{2,32}$")
    private val FISH_VOICE_PATTERN = Regex("^[A-Za-z0-9_-]{4,64}$")

    private fun liveProvider(profileId: String): AudioLiveProvider? = AudioLiveProvider.entries.firstOrNull { it.profileId == profileId }

    private fun string(request: JSONObject, key: String): String = request.opt(key) as? String ?: invalid()
    private fun invalid(): Nothing = throw failure("INVALID_ARGUMENT")
}
