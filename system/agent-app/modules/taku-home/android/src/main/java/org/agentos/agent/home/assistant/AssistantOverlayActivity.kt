package org.agentos.agent.home.assistant

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.onboarding.OnboardingRepository
import org.agentos.agent.home.onboarding.OnboardingRules
import org.agentos.agent.home.ui.assistant.AssistantLayer
import org.agentos.agent.home.ui.assistant.ReplyOptionsOverlay

/** Translucent cross-app presentation; Quickstep keeps ownership of the original pointer stream. */
class AssistantOverlayActivity : AppCompatActivity() {
  private val session by lazy { AssistantSession.get(this) }
  private var focusedOnce = false
  private var resumed = false
  private var presenting = false
  private var pollPickerToken: String? = null
  private val overlayOwner = Any()
  private var renderedCandidateIdentity: String? = null
  /**
   * Counted in [AssistantSession.overlayHosts] while started. Home or a task switch may only stop
   * this window (it is destroyed later, or never while its task is kept), and Home must take its
   * composer back the moment it is visible again.
   */
  private var hosting = false
  /** Opened by long-press power (or another hardware entry): screenshot chip and call button. */
  private val quickDispatch = androidx.compose.runtime.mutableStateOf(false)

  override fun onCreate(state: Bundle?) {
    enableEdgeToEdge(SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT), SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT))
    super.onCreate(state)
    window.isNavigationBarContrastEnforced = false
    // No blur behind (BUG-0051): Android turns cross-window blur off and on by itself (tunnelled
    // video, GPU load), so over video feeds and games the app underneath flickered between blurred
    // and sharp while this window showed. The overlay draws its own surfaces; the app stays as is.
    presenting = open(intent)
    if (!presenting) { finish(); return }
    pollPickerToken = state?.getString("pollPickerToken")
    if (intent.getStringExtra("mode") == "poll-recipient" && pollPickerToken == null) {
      openPollPicker(intent.getStringExtra("pickerId").orEmpty())
    }
    setContent {
      val ui by session.state.collectAsStateWithLifecycle()
      val scene = rememberGraphicsLayer()
      val candidateIdentity = ui.candidatePresentationIdentity
      val presentingCandidates = ui.optionsVisible || ui.share != null
      LaunchedEffect(ui.overlayVisible) {
        // Release closes the recorder, not the result surface. An explicit dismissal or
        // collapse hands focus back to the underlying app while work may continue.
        if (!ui.overlayVisible) finish()
      }
      if (presentingCandidates) {
        if (candidateIdentity != null) DisposableEffect(candidateIdentity) {
          renderedCandidateIdentity = candidateIdentity
          if (hasWindowFocus()) session.acknowledgeCandidateOverlay(overlayOwner, candidateIdentity)
          onDispose {
            if (renderedCandidateIdentity == candidateIdentity) renderedCandidateIdentity = null
            session.releaseCandidateOverlay(overlayOwner, candidateIdentity)
          }
        }
        BackHandler { candidateBack(session) }
        TakuTheme { ReplyOptionsOverlay(ui, session) }
        return@setContent
      }
      TakuTheme {
        Box(Modifier.fillMaxSize()) {
          // Keep the underlying app live and unblurred; nothing here is a screenshot of it.
          Box(Modifier.fillMaxSize().drawWithContent {
            scene.record { this@drawWithContent.drawContent() }; drawLayer(scene)
          })
          AssistantLayer(scene, session, quickDispatch = quickDispatch.value)
        }
      }
    }
  }

  private fun open(intent: Intent): Boolean {
    if (getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) return false
    // Same rule as Home: while onboarding takes over Home there is no usable AI to present.
    if (OnboardingRules.takesOverHome(OnboardingRepository.get(this).state.value.step)) return false
    when (intent.getStringExtra("mode")) {
      "poll-recipient" -> {
        if (session.state.value.share?.pollPickerId != intent.getStringExtra("pickerId")) return false
      }
      "options" -> {
        val s = session.state.value
        if (!s.optionsVisible || intent.getStringExtra("threadId") != s.threadId ||
          intent.getStringExtra("replyId") != s.options?.replyId ||
          intent.getStringExtra("candidateIdentity") != s.candidatePresentationIdentity ||
          intent.getLongExtra("requestGeneration", -1) != s.requestGeneration) return false
      }
      "text" -> {
        if (!session.canOpenText) return false
        session.open(EntryMode.Text)
        quickDispatch.value = intent.getBooleanExtra(SystemAssistantEntry.EXTRA_QUICK_DISPATCH, false)
        // Fusion seam (FM-0): the quote label's target for this text entry (FM-2 / FM-4); nothing without it.
        org.agentos.agent.home.fusion.core.FusionSeams.overlayTarget?.invoke(intent)
      }
      "voice" -> {
        val id = intent.getStringExtra("gestureId").orEmpty()
        if (session.gesture.id == id && session.gesture.phase in setOf(VoiceGesture.Phase.Continuous, VoiceGesture.Phase.Listening)) return true
        if (session.gesture.id != id || !session.gesture.held) return false
        session.activateHold(id)
        quickDispatch.value = false
      }
      else -> return false
    }
    return true
  }
  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    // An irrelevant/replayed intent must not close an already active overlay.
    if (open(intent)) {
      if (intent.getStringExtra("mode") == "poll-recipient") {
        openPollPicker(intent.getStringExtra("pickerId").orEmpty())
      } else {
        setIntent(intent)
      }
      presenting = true
    }
  }
  private fun openPollPicker(token: String) {
    if (pollPickerToken != null) return
    pollPickerToken = token
    PollRecipientPicker.open(this, session, token)
    if (session.state.value.share?.pollPickerId != token) pollPickerToken = null
  }
  override fun onSaveInstanceState(outState: Bundle) {
    pollPickerToken?.let { outState.putString("pollPickerToken", it) }
    super.onSaveInstanceState(outState)
  }

  @Deprecated("Uses the app-owned result-only WhatsApp chooser")
  override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
    super.onActivityResult(requestCode, resultCode, data)
    if (requestCode == PollRecipientPicker.REQUEST) {
      val token = pollPickerToken ?: return
      pollPickerToken = null
      PollRecipientPicker.result(session, token, resultCode, data)
    }
  }

  override fun onStart() {
    super.onStart()
    if (presenting && !hosting) { hosting = true; session.overlayHostStarted() }
  }
  override fun onResume() { super.onResume(); resumed = true }
  override fun onPause() { resumed = false; super.onPause() }
  override fun onWindowFocusChanged(hasFocus: Boolean) {
    super.onWindowFocusChanged(hasFocus)
    renderedCandidateIdentity?.let {
      if (hasFocus) session.acknowledgeCandidateOverlay(overlayOwner, it)
      else session.releaseCandidateOverlay(overlayOwner, it)
    }
    if (hasFocus) focusedOnce = true
    else if (presenting && focusedOnce && resumed && session.gesture.held) session.cancelVoice()
  }
  override fun onDestroy() {
    if (hosting) { hosting = false; session.overlayHostEnded() }
    super.onDestroy()
  }
  override fun onStop() {
    renderedCandidateIdentity?.let { session.releaseCandidateOverlay(overlayOwner, it) }
    if (presenting && intent.getStringExtra("mode") == "voice")
      session.onVoiceSurfaceStopped(intent.getStringExtra("gestureId").orEmpty(), isChangingConfigurations)
    if (hosting) { hosting = false; session.overlayHostEnded() }
    super.onStop()
  }
}
