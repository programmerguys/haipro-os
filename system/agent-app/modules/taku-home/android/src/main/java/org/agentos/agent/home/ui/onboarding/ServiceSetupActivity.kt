package org.agentos.agent.home.ui.onboarding

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.agentos.agent.home.assistant.AssistantSession
import org.agentos.agent.home.design.TakuMotion
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.onboarding.Connection
import org.agentos.agent.home.onboarding.OnboardingException
import org.agentos.agent.home.onboarding.OnboardingRepository
import org.agentos.agent.home.onboarding.OnboardingService
import org.agentos.agent.home.onboarding.ServiceSetup

/**
 * The Gemini sign-in page or the Fal (Figma 1379:2782 "2-5") key page on its own, for a user who
 * skipped it during onboarding: the same island card and page over whatever was on screen. Back,
 * the chevron, "Skip for now" or a tap outside the card closes it (leaving a Gemini sign-in
 * running cancels it); once connected the card shows the connected state with Done. Opened by
 * [ServiceSetup].
 */
class ServiceSetupActivity : AppCompatActivity() {
  override fun onCreate(state: Bundle?) {
    enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
    super.onCreate(state)
    val service = OnboardingService.parse(intent.getStringExtra(ServiceSetup.EXTRA_SERVICE))
    if (service == null) { finish(); return }
    window.isNavigationBarContrastEnforced = false
    window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
    window.attributes = window.attributes.apply { blurBehindRadius = (24 * resources.displayMetrics.density).toInt() }
    // The island's "fal API key missing" prompt brought the user here; it has done its job.
    if (service == OnboardingService.FAL) AssistantSession.get(this).clearVoiceSetupError()
    setContent { TakuTheme { ServiceSetupScreen(service, ::finish) } }
  }

  /** A request for the other service while this page is up replaces it; the same one is a no-op. */
  override fun onNewIntent(next: android.content.Intent) {
    super.onNewIntent(next)
    if (next.getStringExtra(ServiceSetup.EXTRA_SERVICE) == intent.getStringExtra(ServiceSetup.EXTRA_SERVICE)) return
    setIntent(next)
    recreate()
  }
}

/** Reads, connects and follows one service through the shared repository, one action at a time. */
@Stable
private class ServiceSetupModel(
  val context: Context,
  val repository: OnboardingRepository,
  val service: OnboardingService,
  val scope: CoroutineScope,
) : ServiceActions {
  var connection by mutableStateOf(Connection.UNKNOWN)
    private set
  override var busy by mutableStateOf(false)
    private set

  suspend fun read() {
    connection = withContext(Dispatchers.IO) {
      try { repository.serviceStatus(service) } catch (e: OnboardingException) { Log.w(TAG, "${e.code}: ${e.message}"); Connection.UNKNOWN }
    }
  }

  override fun startSignIn() = launch { repository.setUp(OnboardingService.GEMINI, null) }

  override fun submitCode(code: String, onError: (String) -> Unit) =
    launch(onError) { repository.submitCode(code); repository.serviceStatus(service) }

  override fun cancelSignIn() = launch { repository.cancelSignIn(); repository.serviceStatus(service) }

  /** The page is closing with a sign-in still running: cancel it on its own thread, past this page's scope. */
  fun cancelOnClose() {
    if (service != OnboardingService.GEMINI || connection != Connection.CONNECTING) return
    Thread {
      try { repository.cancelSignIn() } catch (e: Exception) { Log.w(TAG, "sign-in cancel on close failed", e) }
    }.start()
  }

  override fun copy(label: String, text: String): Boolean = copyText(context, label, text)

  override fun saveKey(service: OnboardingService, key: String, onSaved: () -> Unit, onError: (String) -> Unit) =
    launch(onError, onSaved) { repository.setUp(service, key) }

  /**
   * Runs [block] off the main thread as the page's one action and shows the connection it returns,
   * then [onDone]; a failure goes to [onError], else a toast.
   */
  private fun launch(onError: ((String) -> Unit)? = null, onDone: () -> Unit = {}, block: () -> Connection) {
    if (busy) return
    busy = true
    val report: (String) -> Unit = onError ?: { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
    scope.launch {
      try {
        connection = withContext(Dispatchers.IO) { block() }
        onDone()
      } catch (e: OnboardingException) {
        Log.w(TAG, "${e.code}: ${e.message}")
        report(onboardingMessage(e.code))
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        // Anything unexpected is a failed save, never a crashed page.
        Log.w(TAG, "service setup failed", e)
        report(onboardingMessage(""))
      } finally {
        busy = false
      }
    }
  }

  private companion object { const val TAG = "TakuServiceSetup" }
}

@Composable
private fun ServiceSetupScreen(service: OnboardingService, onClose: () -> Unit) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val repository = remember { OnboardingRepository.get(context.applicationContext) }
  val model = remember(service) { ServiceSetupModel(context.applicationContext, repository, service, scope) }
  val c = TakuTheme.colors
  val state by repository.state.collectAsState()
  LaunchedEffect(model) { model.read() }
  // A Gemini sign-in runs in agy while the user is on Google's page; follow it.
  LaunchedEffect(model.connection) {
    while (model.connection == Connection.CONNECTING) { delay(POLL_MS); model.read() }
  }
  // Closing the page while a sign-in still runs cancels it, as the onboarding chevron does.
  val close = {
    model.cancelOnClose()
    onClose()
  }
  // Why this service did not connect after all, in the repository's words, once; never another service's.
  LaunchedEffect(repository, service) {
    repository.notices.collect { if (it.service == service) Toast.makeText(context, it.text, Toast.LENGTH_SHORT).show() }
  }

  HiddenStatusBar()
  Box(Modifier.fillMaxSize()) {
    Box(Modifier.fillMaxSize().clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = close))
    Box(
      Modifier
        .align(Alignment.TopCenter)
        .padding(horizontal = 8.dp)
        .padding(top = 8.dp)
        .animateContentSize(TakuMotion.morph())
        .fillMaxWidth()
        .clip(RoundedCornerShape(CARD_RADIUS))
        .background(c.islandSurface)
        // Taps inside the card stay in the card.
        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
    ) {
      Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        BackChevron(close)
        if (model.connection == Connection.CONNECTED) {
          ServiceTitle(service, connected = true)
          Row(Modifier.fillMaxWidth()) { IslandButton("Done", IslandButtonStyle.Primary, enabled = true, onClick = onClose) }
        } else when (service) {
          OnboardingService.GEMINI -> GeminiPage(state.signIn.takeIf { model.connection == Connection.CONNECTING }, model.connection, model, onSkip = close)
          OnboardingService.FAL -> KeyPage(service, model.connection, model, onSkip = close)
        }
      }
    }
  }
}

/** How often a running Gemini sign-in is re-read while the page waits for it. */
private const val POLL_MS = 3_000L
