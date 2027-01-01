package org.agentos.agent.live.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import org.agentos.agent.live.auth.SecretStore
import org.agentos.agent.live.local.LocalEndpoint
import org.agentos.agent.live.qwen.QwenEndpoint
import java.time.LocalDate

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
    /** The assistant may talk, with `@taku say`. Marks and labels are always silent. */
    val speech: Boolean = true,
    val speechVoice: SpeechVoice = SpeechVoice.PHONE,
    /** Of the phone's own voice. */
    val speechSpeed: Float = LiveSettings.SPEECH_SPEED,
    /** When the Fish Audio key was saved, 0 without one. The key itself never leaves [LiveSettings.fishKey]. */
    val fishKeySavedAt: Long = 0,
    /** Why the last online reply was read by the phone's own voice instead. Not kept across restarts. */
    val fishProblem: String? = null,
    /** An online reply is only heard once all of it has arrived: later, but without gaps on a poor connection. */
    val fishWhole: Boolean = true,
    val backend: LiveBackend = LiveBackend.SKYDIVE,
    /** When the Model Studio key was saved, 0 without one. The key itself never leaves [LiveSettings.qwenKey]. */
    val qwenKeySavedAt: Long = 0,
    /** The workspace the key belongs to, empty for the shared address. */
    val qwenWorkspace: String = "",
    /** Where the user's own computer answers. */
    val localUrl: String = LocalEndpoint.DEFAULT,
    /** What a day may cost with a service that bills the user per token, in yuan. 0 is no limit. */
    val dailyLimit: Int = Spending.LIMIT,
    /** Every session is filmed, with the user's voice, for the phone's own gallery. */
    val recordSession: Boolean = false,
    /** What OpenAI's safety check stops is approved by itself, after a few seconds in which the user can say no. */
    val approveInAdvance: Boolean = false,
    val spending: Spending = Spending(),
) {
    /** Why the chosen service may cost nothing more today. Null while it may, and for one that does not bill per token. */
    fun overLimit(today: LocalDate): String? =
        if (backend.bills && Spending.reached(dailyLimit, spending.on(today))) {
            "今天的费用已到你设的上限 ¥$dailyLimit。可以明天再用，或在设置里调高。"
        } else {
            null
        }

    /** The user's own switch. Turning it off on the phone withdraws the consent with it. */
    fun byUser(longPressStart: Boolean) = copy(longPressStart = longPressStart, longPressConsent = longPressStart)

    /** An Agent's switch: off at any time, on only under the user's standing consent. Null when refused. */
    fun byAgent(longPressStart: Boolean) = copy(longPressStart = longPressStart).takeIf { !longPressStart || longPressConsent }
}

class LiveSettings(
    context: Context,
) {
    private val secrets = SecretStore(context)
    private val prefs =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE).also { prefs ->
            FormerStorage.move(context, FormerStorage.SETTINGS) { name, value -> name in prefs || prefs.put(name, value) }
        }
    private val mutable = MutableStateFlow(load())
    val state: StateFlow<SettingsSnapshot> = mutable.asStateFlow()

    val current: SettingsSnapshot get() = mutable.value

    fun setLiveMic(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_LIVE_MIC, enabled) }
        mutable.update { it.copy(liveMic = enabled) }
    }

    fun setEffort(effort: String) {
        if (effort !in EFFORTS) return
        prefs.edit { putString(KEY_EFFORT, effort) }
        mutable.update { it.copy(effort = effort) }
    }

    fun setTapFeedback(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_TAP_FEEDBACK, enabled) }
        mutable.update { it.copy(tapFeedback = enabled) }
    }

    fun setShowInk(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_SHOW_INK, enabled) }
        mutable.update { it.copy(showInk = enabled) }
    }

    fun setThemeMode(mode: ThemeMode) {
        prefs.edit { putString(KEY_THEME, mode.name) }
        mutable.update { it.copy(themeMode = mode) }
    }

    fun setSpeech(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_SPEECH, enabled) }
        mutable.update { it.copy(speech = enabled) }
    }

    fun setSpeechVoice(voice: SpeechVoice) {
        prefs.edit { putString(KEY_SPEECH_VOICE, voice.name) }
        mutable.update { it.copy(speechVoice = voice, fishProblem = null) }
    }

    fun setSpeechSpeed(speed: Float) {
        if (speed !in SPEECH_SPEEDS) return
        prefs.edit { putFloat(KEY_SPEECH_SPEED, speed) }
        mutable.update { it.copy(speechSpeed = speed) }
    }

    /** Null removes the key. False, with nothing changed, when this cannot be a key. */
    fun setFishKey(key: String?): Boolean {
        val savedAt = saveKey(key, SECRET_FISH_KEY, KEY_FISH_KEY_SAVED_AT) ?: return false
        mutable.update { it.copy(fishKeySavedAt = savedAt, fishProblem = null) }
        return true
    }

    fun setFishWhole(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_FISH_WHOLE, enabled) }
        mutable.update { it.copy(fishWhole = enabled) }
    }

    /** When it was saved, 0 for none, null when this cannot be a key. */
    private fun saveKey(
        key: String?,
        secret: String,
        savedAtKey: String,
    ): Long? {
        val clean = key?.trim()
        if (clean != null && !API_KEY.matches(clean)) return null
        if (clean == null) secrets.clear(secret) else secrets.write(secret, clean)
        val savedAt = if (clean == null) 0 else System.currentTimeMillis()
        prefs.edit { putLong(savedAtKey, savedAt) }
        return savedAt
    }

    fun fishKey(): String? = secrets.read(SECRET_FISH_KEY)

    /** Only the panel may call this: the choice decides who receives the screen and the microphone. */
    fun setBackendByUser(backend: LiveBackend) {
        prefs.edit { putString(KEY_BACKEND, backend.name) }
        mutable.update { it.copy(backend = backend) }
    }

    /** Null removes the key. False, with nothing changed, when this cannot be a key. */
    fun setQwenKey(key: String?): Boolean {
        val savedAt = saveKey(key, SECRET_QWEN_KEY, KEY_QWEN_KEY_SAVED_AT) ?: return false
        mutable.update { it.copy(qwenKeySavedAt = savedAt) }
        // The workspace belongs to the key.
        if (savedAt == 0L) setQwenWorkspace("")
        return true
    }

    fun qwenKey(): String? = secrets.read(SECRET_QWEN_KEY)

    /** The ID or an address that contains it. Blank goes back to the shared address. False, with nothing changed, for anything else. */
    fun setQwenWorkspace(text: String): Boolean {
        val id = if (text.isBlank()) "" else QwenEndpoint.workspace(text) ?: return false
        prefs.edit { putString(KEY_QWEN_WORKSPACE, id) }
        mutable.update { it.copy(qwenWorkspace = id) }
        return true
    }

    /**
     * Only the panel may call this: the screen is sent there. Blank goes back to [LocalEndpoint.DEFAULT]. False, with nothing
     * changed, when this is not an address in the user's own network.
     */
    fun setLocalUrlByUser(text: String): Boolean {
        val url = if (text.isBlank()) LocalEndpoint.DEFAULT else LocalEndpoint.url(text) ?: return false
        prefs.edit { putString(KEY_LOCAL_URL, url) }
        mutable.update { it.copy(localUrl = url) }
        return true
    }

    /** Only the panel may call this: it is the user's money. */
    fun setDailyLimitByUser(yuan: Int) {
        if (yuan !in Spending.LIMITS) return
        prefs.edit { putInt(KEY_DAILY_LIMIT, yuan) }
        mutable.update { it.copy(dailyLimit = yuan) }
    }

    /** Only the panel may call this: the film shows the user's screen and has their voice. */
    fun setRecordSessionByUser(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_RECORD_SESSION, enabled) }
        mutable.update { it.copy(recordSession = enabled) }
    }

    /** Only the panel may call this: it gives away the user's last word on payments, messages and deletions. */
    fun setApproveInAdvanceByUser(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_APPROVE_IN_ADVANCE, enabled) }
        mutable.update { it.copy(approveInAdvance = enabled) }
    }

    /** From any thread. */
    fun spend(
        billionths: Long,
        today: LocalDate,
    ) {
        val spending = mutable.updateAndGet { it.copy(spending = it.spending.plus(billionths, today)) }.spending
        prefs.edit {
            putLong(KEY_SPENT_ON, spending.day.toEpochDay())
            putLong(KEY_SPENT, spending.billionths)
        }
    }

    fun setFishProblem(code: String?) {
        mutable.update { it.copy(fishProblem = code) }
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
        mutable.update { it.copy(longPressStart = next.longPressStart, longPressConsent = next.longPressConsent) }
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
            fishWhole = prefs.getBoolean(KEY_FISH_WHOLE, true),
            backend = LiveBackend.named(prefs.getString(KEY_BACKEND, null)) ?: LiveBackend.SKYDIVE,
            qwenKeySavedAt = prefs.getLong(KEY_QWEN_KEY_SAVED_AT, 0),
            qwenWorkspace = prefs.getString(KEY_QWEN_WORKSPACE, null).orEmpty(),
            localUrl = prefs.getString(KEY_LOCAL_URL, null)?.let(LocalEndpoint::url) ?: LocalEndpoint.DEFAULT,
            dailyLimit = prefs.getInt(KEY_DAILY_LIMIT, Spending.LIMIT).takeIf { it in Spending.LIMITS } ?: Spending.LIMIT,
            recordSession = prefs.getBoolean(KEY_RECORD_SESSION, false),
            approveInAdvance = prefs.getBoolean(KEY_APPROVE_IN_ADVANCE, false),
            spending =
                if (KEY_SPENT_ON in prefs) {
                    Spending(LocalDate.ofEpochDay(prefs.getLong(KEY_SPENT_ON, 0)), prefs.getLong(KEY_SPENT, 0))
                } else {
                    Spending()
                },
        )
    }

    private fun SharedPreferences.put(
        name: String,
        value: Any,
    ): Boolean {
        val editor = edit()
        when (value) {
            is Boolean -> editor.putBoolean(name, value)
            is String -> editor.putString(name, value)
            is Float -> editor.putFloat(name, value)
            is Int -> editor.putInt(name, value)
            is Long -> editor.putLong(name, value)
            else -> return false
        }
        return editor.commit()
    }

    companion object {
        val EFFORTS = listOf("none", "xlow", "low", "medium", "high")
        val SPEECH_SPEEDS = listOf(1f, 1.1f, 1.2f, 1.3f, 1.5f)
        const val SPEECH_SPEED = 1.2f
        private const val FILE = "taku-live.settings"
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
        private const val KEY_FISH_WHOLE = "fish_whole"
        private const val KEY_BACKEND = "backend"
        private const val KEY_QWEN_KEY_SAVED_AT = "qwen_key_saved_at"
        private const val KEY_QWEN_WORKSPACE = "qwen_workspace"
        private const val SECRET_QWEN_KEY = "qwen_key"
        private const val KEY_LOCAL_URL = "local_url"
        private const val KEY_DAILY_LIMIT = "daily_limit"
        private const val KEY_APPROVE_IN_ADVANCE = "approve_in_advance"
        private const val KEY_RECORD_SESSION = "record_session"
        private const val KEY_SPENT_ON = "spent_on"
        private const val KEY_SPENT = "spent"

        /** Printable ASCII without spaces: it goes into a request header. */
        private val API_KEY = Regex("[\\x21-\\x7e]{8,512}")
    }
}
