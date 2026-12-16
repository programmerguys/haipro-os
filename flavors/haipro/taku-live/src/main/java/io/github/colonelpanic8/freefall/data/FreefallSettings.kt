package io.github.colonelpanic8.freefall.data

import android.content.Context
import androidx.core.content.edit
import io.github.colonelpanic8.freefall.auth.SecretStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK,
}

data class SettingsSnapshot(
    val liveMic: Boolean = true,
    val effort: String = "low",
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val tapFeedback: Boolean = true,
    val showInk: Boolean = true,
    /** A long press of the power button starts a session. Only ever true with [longPressConsent]. */
    val longPressStart: Boolean = false,
    /** The user agreed on the phone to unconfirmed starts, so an Agent may switch [longPressStart] back on. */
    val longPressConsent: Boolean = false,
    /** The assistant may talk, with `@ff say`. Marks and labels are always silent. */
    val speech: Boolean = true,
    val speechVoice: SpeechVoice = SpeechVoice.PHONE,
    /** Of the phone's own voice. */
    val speechSpeed: Float = FreefallSettings.SPEECH_SPEED,
    /** When the Fish Audio key was saved, 0 without one. The key itself never leaves [FreefallSettings.fishKey]. */
    val fishKeySavedAt: Long = 0,
    /** Why the last online reply was read by the phone's own voice instead. Not kept across restarts. */
    val fishProblem: String? = null,
) {
    /** The user's own switch. Turning it off on the phone withdraws the consent with it. */
    fun byUser(longPressStart: Boolean) = copy(longPressStart = longPressStart, longPressConsent = longPressStart)

    /** An Agent's switch: off at any time, on only under the user's standing consent. Null when refused. */
    fun byAgent(longPressStart: Boolean) = copy(longPressStart = longPressStart).takeIf { !longPressStart || longPressConsent }
}

class FreefallSettings(
    context: Context,
) {
    private val secrets = SecretStore(context)
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(load())
    val state: StateFlow<SettingsSnapshot> = mutable.asStateFlow()

    val current: SettingsSnapshot get() = mutable.value

    fun setLiveMic(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_LIVE_MIC, enabled) }
        mutable.value = mutable.value.copy(liveMic = enabled)
    }

    fun setEffort(effort: String) {
        if (effort !in EFFORTS) return
        prefs.edit { putString(KEY_EFFORT, effort) }
        mutable.value = mutable.value.copy(effort = effort)
    }

    fun setTapFeedback(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_TAP_FEEDBACK, enabled) }
        mutable.value = mutable.value.copy(tapFeedback = enabled)
    }

    fun setShowInk(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_SHOW_INK, enabled) }
        mutable.value = mutable.value.copy(showInk = enabled)
    }

    fun setThemeMode(mode: ThemeMode) {
        prefs.edit { putString(KEY_THEME, mode.name) }
        mutable.value = mutable.value.copy(themeMode = mode)
    }

    fun setSpeech(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_SPEECH, enabled) }
        mutable.value = mutable.value.copy(speech = enabled)
    }

    fun setSpeechVoice(voice: SpeechVoice) {
        prefs.edit { putString(KEY_SPEECH_VOICE, voice.name) }
        mutable.value = mutable.value.copy(speechVoice = voice, fishProblem = null)
    }

    fun setSpeechSpeed(speed: Float) {
        if (speed !in SPEECH_SPEEDS) return
        prefs.edit { putFloat(KEY_SPEECH_SPEED, speed) }
        mutable.value = mutable.value.copy(speechSpeed = speed)
    }

    /** Null removes the key. False, with nothing changed, when this cannot be a key. */
    fun setFishKey(key: String?): Boolean {
        val clean = key?.trim()
        if (clean != null && !FISH_KEY.matches(clean)) return false
        if (clean == null) secrets.clear(SECRET_FISH_KEY) else secrets.write(SECRET_FISH_KEY, clean)
        val savedAt = if (clean == null) 0 else System.currentTimeMillis()
        prefs.edit { putLong(KEY_FISH_KEY_SAVED_AT, savedAt) }
        mutable.value = mutable.value.copy(fishKeySavedAt = savedAt, fishProblem = null)
        return true
    }

    fun fishKey(): String? = secrets.read(SECRET_FISH_KEY)

    fun setFishProblem(code: String?) {
        mutable.value = mutable.value.copy(fishProblem = code)
    }

    /** Only the panel, where the user reads what this shares, and signing out may call this. */
    fun setLongPressStartByUser(enabled: Boolean) = saveLongPress(mutable.value.byUser(enabled))

    /** False, with nothing changed, when the user has not agreed to it on the phone. */
    fun setLongPressStartByAgent(enabled: Boolean): Boolean {
        saveLongPress(mutable.value.byAgent(enabled) ?: return false)
        return true
    }

    private fun saveLongPress(next: SettingsSnapshot) {
        prefs.edit {
            putBoolean(KEY_LONG_PRESS_START, next.longPressStart)
            putBoolean(KEY_LONG_PRESS_CONSENT, next.longPressConsent)
        }
        mutable.value = next
    }

    private fun load(): SettingsSnapshot {
        val effort = prefs.getString(KEY_EFFORT, "low").orEmpty().takeIf { it in EFFORTS } ?: "low"
        val theme =
            runCatching { ThemeMode.valueOf(prefs.getString(KEY_THEME, ThemeMode.SYSTEM.name).orEmpty()) }
                .getOrDefault(ThemeMode.SYSTEM)
        val consent = prefs.getBoolean(KEY_LONG_PRESS_CONSENT, false)
        return SettingsSnapshot(
            liveMic = prefs.getBoolean(KEY_LIVE_MIC, true),
            effort = effort,
            themeMode = theme,
            tapFeedback = prefs.getBoolean(KEY_TAP_FEEDBACK, true),
            showInk = prefs.getBoolean(KEY_SHOW_INK, true),
            longPressStart = consent && prefs.getBoolean(KEY_LONG_PRESS_START, false),
            longPressConsent = consent,
            speech = prefs.getBoolean(KEY_SPEECH, true),
            speechVoice = SpeechVoice.named(prefs.getString(KEY_SPEECH_VOICE, null)) ?: SpeechVoice.PHONE,
            speechSpeed = prefs.getFloat(KEY_SPEECH_SPEED, SPEECH_SPEED).takeIf { it in SPEECH_SPEEDS } ?: SPEECH_SPEED,
            fishKeySavedAt = prefs.getLong(KEY_FISH_KEY_SAVED_AT, 0),
        )
    }

    companion object {
        val EFFORTS = listOf("none", "xlow", "low", "medium", "high")
        val SPEECH_SPEEDS = listOf(1f, 1.1f, 1.2f, 1.3f, 1.5f)
        const val SPEECH_SPEED = 1.2f
        private const val FILE = "freefall.settings"
        private const val KEY_LIVE_MIC = "live_mic"
        private const val KEY_EFFORT = "effort"
        private const val KEY_TAP_FEEDBACK = "tap_feedback"
        private const val KEY_SHOW_INK = "show_ink"
        private const val KEY_THEME = "theme"
        private const val KEY_LONG_PRESS_START = "long_press_start"
        private const val KEY_LONG_PRESS_CONSENT = "long_press_consent"
        private const val KEY_SPEECH = "speech"
        private const val KEY_SPEECH_VOICE = "speech_voice"
        private const val KEY_SPEECH_SPEED = "speech_speed"
        private const val KEY_FISH_KEY_SAVED_AT = "fish_key_saved_at"
        private const val SECRET_FISH_KEY = "fish_audio_key"

        /** Printable ASCII without spaces: it goes into a request header. */
        private val FISH_KEY = Regex("[\\x21-\\x7e]{8,512}")
    }
}
