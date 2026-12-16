package io.github.colonelpanic8.freefall.service

import android.content.Context
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.agentos.agent.home.R

/**
 * Tells the user once per session that they can talk. Connecting takes seconds and the service hears nothing said
 * before this, so the cue has to be felt without looking at the phone.
 */
internal object LiveCue {
    enum class Heard { YES, SILENT, GONE }

    /** [live] while the microphone stays open and frames are shared, [signal] once it delivered real samples. */
    suspend fun await(
        live: () -> Boolean,
        signal: () -> Boolean,
    ): Heard =
        withTimeoutOrNull(SIGNAL_WITHIN_MS) {
            while (live() && !signal()) delay(POLL_MS)
            if (live()) Heard.YES else Heard.GONE
        } ?: Heard.SILENT

    fun show(
        context: Context,
        heard: Heard,
    ) {
        if (heard == Heard.GONE) return
        if (heard == Heard.YES) vibrate(context)
        val message = if (heard == Heard.YES) R.string.assistant_taku_live_listening else R.string.assistant_taku_live_no_sound
        SessionNotice.show(context, context.getString(message))
    }

    private fun vibrate(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val vibrator = context.getSystemService(Vibrator::class.java) ?: return
        val effect = VibrationEffect.createPredefined(VibrationEffect.EFFECT_DOUBLE_CLICK)
        // This says when to speak, so it must not vanish with the touch feedback setting.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ACCESSIBILITY))
        } else {
            vibrator.vibrate(effect)
        }
    }

    private const val SIGNAL_WITHIN_MS = 3_000L
    private const val POLL_MS = 40L
}
