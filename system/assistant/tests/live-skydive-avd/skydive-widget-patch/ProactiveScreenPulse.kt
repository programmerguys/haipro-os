package org.agentos.agent.live.skydive

import android.content.Context
import org.json.JSONObject

/** Persistent configuration for proactive screen-change observation pulses. */
internal object ProactiveScreenConfig {
    private const val PREFS = "taku-live-proactive"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_SETTLE_MS = "settle_ms"
    private const val KEY_COOLDOWN_MS = "cooldown_ms"

    const val DEFAULT_ENABLED = true
    const val DEFAULT_STARTUP_GRACE_MS = 4_500L
    const val DEFAULT_SETTLE_MS = 1_600L
    const val DEFAULT_COOLDOWN_MS = 9_000L

    fun isEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, DEFAULT_ENABLED)

    fun settleMs(context: Context): Long =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_SETTLE_MS, DEFAULT_SETTLE_MS)
            .coerceIn(500L, 10_000L)

    fun cooldownMs(context: Context): Long =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_COOLDOWN_MS, DEFAULT_COOLDOWN_MS)
            .coerceIn(2_000L, 60_000L)

    fun save(
        context: Context,
        enabled: Boolean? = null,
        settleMs: Long? = null,
        cooldownMs: Long? = null,
    ) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().apply {
            if (enabled != null) putBoolean(KEY_ENABLED, enabled)
            if (settleMs != null) putLong(KEY_SETTLE_MS, settleMs.coerceIn(500L, 10_000L))
            if (cooldownMs != null) putLong(KEY_COOLDOWN_MS, cooldownMs.coerceIn(2_000L, 60_000L))
        }.apply()
    }

    fun statusJson(context: Context): JSONObject =
        JSONObject()
            .put("enabled", isEnabled(context))
            .put("settleMs", settleMs(context))
            .put("cooldownMs", cooldownMs(context))
}

/**
 * Pure, deterministic state machine that detects when the phone screen settles on a meaningfully new
 * view (app/window switch or sustained content change not caused by the model's own input) and emits
 * a throttled proactive observation prompt so Skydive / Qwen can offer screen marks & clickable options
 * without waiting passively for the user to speak.
 */
internal class ProactiveScreenPulse(
    private val enabled: () -> Boolean = { true },
    private val startupGraceMs: Long = ProactiveScreenConfig.DEFAULT_STARTUP_GRACE_MS,
    private val settleMs: Long = ProactiveScreenConfig.DEFAULT_SETTLE_MS,
    private val cooldownMs: Long = ProactiveScreenConfig.DEFAULT_COOLDOWN_MS,
) {
    private var startedAtMs: Long? = null
    private var observedWindow: Long = -1L
    private var observedGeneration: Long = -1L
    private var lastSeenWindow: Long = -1L
    private var lastSeenGeneration: Long = -1L
    private var lastInputGeneration: Long = 0L
    private var lastChangeAtMs: Long? = null
    private var lastPulseAtMs: Long = Long.MIN_VALUE / 4
    private var pendingWindowChange = false
    private var pendingContentDelta = 0L

    /** Call when the user explicitly interacts (e.g., taps an Option pill) so we do not double-trigger. */
    @Synchronized
    fun onInteraction(nowMs: Long) {
        lastPulseAtMs = maxOf(lastPulseAtMs, nowMs)
        lastChangeAtMs = null
        pendingWindowChange = false
        pendingContentDelta = 0L
        observedWindow = lastSeenWindow
        observedGeneration = lastSeenGeneration
    }

    /**
     * Evaluates the latest delivered frame. Returns a proactive observation prompt when the screen
     * has changed and settled cleanly outside cooldown, or null otherwise.
     */
    @Synchronized
    fun onFrame(
        nowMs: Long,
        window: Long,
        generation: Long,
        inputGeneration: Long,
    ): String? {
        if (!enabled()) return null

        if (startedAtMs == null) {
            startedAtMs = nowMs
            observedWindow = window
            observedGeneration = generation
            lastSeenWindow = window
            lastSeenGeneration = generation
            lastInputGeneration = inputGeneration
            return null
        }

        // Model's own screen input changed the screen; absorb it so we don't chase our own actions.
        if (inputGeneration != lastInputGeneration) {
            lastInputGeneration = inputGeneration
            observedWindow = window
            observedGeneration = generation
            lastSeenWindow = window
            lastSeenGeneration = generation
            lastChangeAtMs = null
            pendingWindowChange = false
            pendingContentDelta = 0L
            lastPulseAtMs = maxOf(lastPulseAtMs, nowMs - cooldownMs / 2)
            return null
        }

        if (window != lastSeenWindow || generation != lastSeenGeneration) {
            if (window != observedWindow) pendingWindowChange = true
            pendingContentDelta = (generation - observedGeneration).coerceAtLeast(0L)
            lastSeenWindow = window
            lastSeenGeneration = generation
            lastChangeAtMs = nowMs
            return null
        }

        val changedAt = lastChangeAtMs ?: return null
        val significant = pendingWindowChange || pendingContentDelta >= MIN_CONTENT_STEPS
        if (!significant) return null

        val elapsedSinceStart = nowMs - checkNotNull(startedAtMs)
        if (elapsedSinceStart < startupGraceMs) return null

        val settledFor = nowMs - changedAt
        if (settledFor < settleMs) return null

        val sinceLastPulse = nowMs - lastPulseAtMs
        if (sinceLastPulse < cooldownMs) return null

        val reason = if (pendingWindowChange) "window_switch" else "content_settled"
        observedWindow = window
        observedGeneration = generation
        lastChangeAtMs = null
        pendingWindowChange = false
        pendingContentDelta = 0L
        lastPulseAtMs = nowMs
        return buildPrompt(reason)
    }

    companion object {
        private const val MIN_CONTENT_STEPS = 2L

        fun buildPrompt(reason: String): String =
            "[HaiPro Screen Updated] ($reason) The user's screen has changed and settled on a new view. " +
                "Proactively inspect the latest screen: " +
                "1) If any existing @taku option buttons or ink marks no longer match this screen, clear them with @taku clear_options / annotations.clear. " +
                "2) If you spot useful, actionable, or interesting details (such as a chat plan/time/reminder, comparison, address, form, or task worth handling), " +
                "circle the key area with computer.ink and place 1–3 concise clickable @taku option buttons right beside it (with full context in payload), and optionally say one short helpful line. " +
                "3) Never silently tap, send messages, pay, or run @taku task without user authorization—propose clickable option buttons instead. " +
                "If nothing on this screen needs attention right now, stay quiet and do nothing."
    }
}
