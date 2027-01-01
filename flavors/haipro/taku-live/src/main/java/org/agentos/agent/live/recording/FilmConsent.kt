package org.agentos.agent.live.recording

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** Android's own question whether the screen may be filmed. Since Android 14 an answer is good for one film. Main thread. */
internal object FilmConsent {
    private class Question {
        val opened = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Intent?>()
    }

    private var question: Question? = null

    /** The question covers whatever was in front. */
    val asking get() = question != null

    /** Null when the user says no, or nobody answers. */
    suspend fun ask(context: Context): Intent? {
        val next = Question()
        question?.answer?.complete(null)
        question = next
        try {
            try {
                context.startActivity(
                    Intent(context, FilmConsentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
                )
            } catch (_: RuntimeException) {
                return null
            }
            // Android does not say when it refuses to open a window from the background.
            withTimeoutOrNull(OPENS_WITHIN_MS) { next.opened.await() } ?: return null
            return withTimeoutOrNull(ANSWERED_WITHIN_MS) { next.answer.await() }
        } finally {
            if (question === next) question = null
        }
    }

    /** False when nobody waits for the answer any more. */
    fun opened() = question?.opened?.complete(Unit) != null

    fun answered(consent: Intent?) {
        question?.answer?.complete(consent)
    }

    private const val OPENS_WITHIN_MS = 3_000L
    private const val ANSWERED_WITHIN_MS = 60_000L
}

/** Shows nothing itself: only an activity can ask. */
class FilmConsentActivity : ComponentActivity() {
    private val dialog =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            FilmConsent.answered(result.data.takeIf { result.resultCode == RESULT_OK })
            finish()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!FilmConsent.opened()) return finish()
        // Turning the phone made this one again, and the question is still open.
        if (savedInstanceState != null) return
        val projections = getSystemService(MediaProjectionManager::class.java)
        try {
            dialog.launch(
                if (Build.VERSION.SDK_INT >= 34) {
                    projections.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                } else {
                    projections.createScreenCaptureIntent()
                },
            )
        } catch (_: RuntimeException) {
            finish()
        }
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) FilmConsent.answered(null)
        super.onDestroy()
    }
}
