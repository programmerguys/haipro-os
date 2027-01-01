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
    const val DEFAULT_STARTUP_GRACE_MS = 3_000L
    const val DEFAULT_SETTLE_MS = 2_000L
    const val DEFAULT_COOLDOWN_MS = 10_000L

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
     * Evaluates the latest delivered frame. Returns a quiet first-person check-in signal ONLY when
     * the screen has meaningfully changed and settled outside cooldown (and not while the user is
     * actively interacting with a floating widget), or null otherwise.
     */
    @Synchronized
    fun onFrame(
        nowMs: Long,
        window: Long,
        generation: Long,
        inputGeneration: Long,
        widgetActive: Boolean = false,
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

        // While an interactive floating widget is open, ignore routine content repaints (slider drags,
        // tab switches) so we do not spam pulses or interrupt the user's card manipulation.
        if (widgetActive && !pendingWindowChange) {
            observedGeneration = generation
            lastChangeAtMs = null
            pendingContentDelta = 0L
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
        private const val MIN_CONTENT_STEPS = 3L

        fun buildPrompt(reason: String): String =
            "[HaiPro Screen Updated] ($reason) Notice from the user's first-person view: the screen settled on a new view. " +
                "1) First, clear any outdated ink marks or @taku option buttons that no longer match this screen (annotations.clear / @taku clear_options). " +
                "2) Proactively inspect the screen from the user's FIRST-PERSON perspective: if there is useful information, decisions, or details worth pointing out " +
                "(e.g. a game board/shop/items like TFT, a stock chart/K-line/numbers, a video lecture/diagram/formula, foreign text to translate, product/price details, settings, dense text, or an important message/alert), " +
                "PROACTIVELY draw BOTH pen marks (pen/pen2/pen3/pen4 circles, arrows, lines, highlights) AND clear on-screen text1 annotations (short callouts, translations, or a concise 2-line takeaway note in open space; use tool:\"bg\" on/off over noisy pixels) WITHOUT waiting to be asked! " +
                "Marks and text1 are silent and unobtrusive—add a brief @taku say when a short spoken headline helps (and optional 1–2 @taku option buttons if actionable). " +
                "3) Only leave the screen blank on bare launcher/home screens, empty transitions, or casual rapid scrolling with nothing useful to mark. " +
                "4) NEVER scroll, swipe, tap, send messages, pay, or run @taku task on your own in response to this notice."
    }
}
