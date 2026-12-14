package org.agentos.agent.home

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.unit.IntSize
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.facebook.react.modules.core.DefaultHardwareBackBtnHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import androidx.lifecycle.lifecycleScope
import org.agentos.agent.bridge.regions.RegionBackground
import kotlinx.coroutines.withContext
import org.agentos.agent.home.feed.FeedBusMirror
import org.agentos.agent.home.design.Backdrop
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import org.agentos.agent.home.ui.onboarding.OnboardingLayer
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.single.SingleHomeStore
import org.agentos.agent.home.ui.SingleHome
import org.agentos.agent.home.ui.HomeController
import org.agentos.agent.home.ui.HomeScreen
import org.agentos.agent.home.ui.PAGE_HOME
import org.agentos.agent.home.ui.HomeGesturePolicy
import android.view.View
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * The TakuOS home (HOME intent). Native Compose shell; its live surfaces (the -1 Feed, the live desktop) are React
 * Native surfaces from the app's shared ReactHost. After unlock (or the Home button) home page 0 (widgets + apps) is
 * shown; the -1 page (the conversation) is the page to its left, further home pages to its right.
 */
class HomeActivity : AppCompatActivity(), DefaultHardwareBackBtnHandler {
  private val reactHost get() = (application as? com.facebook.react.ReactApplication)?.reactHost
  private var homeSignal by mutableIntStateOf(0)
  /** A Fusion part's "go to the -1 page" (FusionSeams.homeIntent, FM-6B), with a counter so asking twice still scrolls. */
  private var fusionMinusOne by mutableStateOf<Pair<org.agentos.agent.home.fusion.core.FusionSeams.HomeRequest.MinusOne, Int>?>(null)
  private var resetOnResume = false
  /** The pending home reset comes from resuming after screen-off, not from a Home press. */
  private var resetAfterScreenOff = false
  /** The session's card request when the screen went dark; a later one is not that reset's to dismiss. */
  private var expansionAtScreenOff = 0L
  private val gestures = HomeGesturePolicy()
  private var gesturePointer = -1
  /**
   * Live shell (files/live_home_surface): a pull down from just under the status bar on a desktop page opens the live
   * control center (LiveControlCenterLauncher). Read on resume; with the switch off the pull never tracks.
   */
  private var liveControlCenter = false
  private var onDesktopPage = true
  private var singleBrowsing = false
  private val topPull by lazy {
    val density = resources.displayMetrics.density
    org.agentos.agent.home.livehome.LiveTopPull(org.agentos.agent.home.livehome.LiveTopPull.DISTANCE_DP * density)
  }
  private var topPullBand = 0f
  /**
   * Plain desktop browsing (nothing Back would close, no AI input, no onboarding takeover): the
   * left/right back gesture is excluded over the full edge height, so an edge swipe always moves
   * the pages instead of sometimes going Back. As the home activity, Home is exempt from
   * Android's 200 dp exclusion cap. Anything Back would close brings the gesture back.
   */
  private var sideEdgesOwned = false
  private val edgeExclusion = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyEdgeExclusion() }

  private fun applyEdgeExclusion() {
    if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return
    val view = window.decorView
    val zones = ViewCompat.getRootWindowInsets(view)?.getInsets(WindowInsetsCompat.Type.systemGestures())
    view.systemGestureExclusionRects = if (!sideEdgesOwned || zones == null || view.width == 0) emptyList() else listOfNotNull(
      android.graphics.Rect(0, 0, zones.left, view.height).takeIf { zones.left > 0 },
      android.graphics.Rect(view.width - zones.right, 0, view.width, view.height).takeIf { zones.right > 0 },
    )
  }

  private fun setSideEdgesOwned(owned: Boolean) {
    if (owned == sideEdgesOwned) return
    sideEdgesOwned = owned
    applyEdgeExclusion()
  }

  private val screenOff = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
      resetOnResume = true
      expansionAtScreenOff = org.agentos.agent.home.assistant.AssistantSession.get(context).state.value.expansionRequest
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge(
      statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
      navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
    )
    super.onCreate(savedInstanceState)
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) window.isNavigationBarContrastEnforced = false
    ContextCompat.registerReceiver(this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
    // Share the same repository snapshot with the live Feed and other subscribed surfaces.
    FeedBusMirror.start(applicationContext)
    // Fusion seam (FM-0): an intent a Fusion part takes (a widget opening the -1 page) skips the usual routing.
    if (!requestCapability(intent) && !requestFusion(intent) && savedInstanceState == null) requestAssistant(intent)
    HomeRole.claim(this)
    window.decorView.addOnLayoutChangeListener(edgeExclusion)
    setContent {
      val scope = rememberCoroutineScope()
      val controller = remember { HomeController(applicationContext, scope) }
      DisposableEffect(controller) { onDispose { controller.dispose() } }
      LaunchedEffect(controller) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { controller.watchWorkspaceScreens() }
      }
      val homeStore = remember { SingleHomeStore.get(applicationContext) }
      val homeState by homeStore.data.collectAsStateWithLifecycle()
      val onboarding by controller.onboarding.state.collectAsStateWithLifecycle()
      // Setup owns the whole Home window. Neither desktop nor Feed is mounted behind it.
      if (onboarding.step != null) {
        DisposableEffect(Unit) {
          setSideEdgesOwned(false)
          singleBrowsing = false
          onDesktopPage = false
          onDispose {}
        }
        Box(Modifier.fillMaxSize()) { OnboardingLayer(onboarding, controller.onboarding) }
        return@setContent
      }
      if (homeState.single) {
        // No pager, invisible icon layer, or -1 surface competes for this window.
        DisposableEffect(Unit) {
          setSideEdgesOwned(false)
          onDesktopPage = true
          onDispose { singleBrowsing = false }
        }
        LaunchedEffect(fusionMinusOne) {
          if (fusionMinusOne != null) {
            fusionMinusOne = null
            homeStore.overlay("kept")
          }
        }
        LaunchedEffect(homeSignal) {
          if (homeSignal != 0) {
            controller.assistantExpanded = false
            controller.assistant.closeEntry()
            val state = controller.assistant.state.value
            if (org.agentos.agent.home.assistant.IslandHandoff.homeResetDismisses(
                islandRequested = state.island != org.agentos.agent.home.assistant.IslandMode.Hidden,
                revealPending = state.revealPending, afterScreenOff = resetAfterScreenOff,
                expansionAtScreenOff = expansionAtScreenOff, expansionRequest = state.expansionRequest)) controller.assistant.dismiss()
            controller.dismissWorkspaceTakeover()
          }
        }
        TakuTheme { SingleHome(controller, homeStore, gestures) { singleBrowsing = it } }
        return@setContent
      }
      val pager = rememberPagerState(
        initialPage = PAGE_HOME,
      ) { controller.pageCount }
      val homeScroll = rememberScrollState()
      val metrics = resources.displayMetrics
      val backdrop by produceState<Backdrop?>(null) {
        value = withContext(Dispatchers.Default) {
          runCatching { Backdrop.load(applicationContext, IntSize(metrics.widthPixels, metrics.heightPixels), 16f * metrics.density) }.getOrNull()
        }
      }
      LaunchedEffect(homeSignal) {
        if (homeSignal == 0) return@LaunchedEffect
        controller.assistantExpanded = false
        // Home: close the AI input; a running task stays in the camera pill.
        controller.assistant.closeEntry()
        // A handed-off reply waiting for unlock, or opened since the screen went dark, stays.
        val assistant = controller.assistant.state.value
        if (org.agentos.agent.home.assistant.IslandHandoff.homeResetDismisses(
            islandRequested = assistant.island != org.agentos.agent.home.assistant.IslandMode.Hidden,
            revealPending = assistant.revealPending, afterScreenOff = resetAfterScreenOff,
            expansionAtScreenOff = expansionAtScreenOff, expansionRequest = assistant.expansionRequest)) controller.assistant.dismiss()
        controller.drag.menu = null; controller.openFolderId = null
        controller.dismissWorkspaceTakeover()
        controller.setHomeEditing(false)
        if (pager.currentPage != PAGE_HOME) pager.animateScrollToPage(PAGE_HOME) else homeScroll.animateScrollTo(0)
      }
      // Fusion seam (FM-0): a part asked for the -1 page. Home drives its own pager there, closing what a Home press
      // closes, then hands the request (tab, strip) to the page through FusionHost.minusOneArrivals.
      LaunchedEffect(fusionMinusOne) {
        val (request, _) = fusionMinusOne ?: return@LaunchedEffect
        controller.drag.menu = null; controller.openFolderId = null
        controller.dismissWorkspaceTakeover()
        if (pager.currentPage != org.agentos.agent.home.ui.PAGE_MINUS_ONE) pager.animateScrollToPage(org.agentos.agent.home.ui.PAGE_MINUS_ONE)
        fusionMinusOne = null
        org.agentos.agent.home.fusion.core.FusionHost.arrivedMinusOne(request)
      }
      val assistantState by controller.assistant.state.collectAsStateWithLifecycle()
      val browsing = pager.currentPage >= PAGE_HOME && !controller.backTargetOpen && assistantState.entry == org.agentos.agent.home.assistant.EntryMode.None
      LaunchedEffect(browsing) { setSideEdgesOwned(browsing) }
      LaunchedEffect(pager) { snapshotFlow { pager.currentPage }.collect { onDesktopPage = it >= PAGE_HOME } }
      TakuTheme { HomeScreen(controller, backdrop, pager, homeScroll, gestures) }
    }
  }

  override fun dispatchTouchEvent(event: MotionEvent): Boolean {
    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        val view = window.decorView
        val insets = ViewCompat.getRootWindowInsets(view)?.getInsets(
          WindowInsetsCompat.Type.systemGestures() or WindowInsetsCompat.Type.mandatorySystemGestures(),
        ) ?: androidx.core.graphics.Insets.NONE
        gesturePointer = event.getPointerId(0)
        gestures.down(event.x, event.y, HomeGesturePolicy.Region(view.width, view.height,
          insets.left, insets.top, insets.right, insets.bottom), ViewConfiguration.get(this).scaledTouchSlop.toFloat(),
          sideEdgesOwned = sideEdgesOwned)
        if (liveControlCenter) {
          val statusBar = ViewCompat.getRootWindowInsets(view)?.getInsets(WindowInsetsCompat.Type.statusBars())?.top ?: 0
          topPullBand = statusBar + org.agentos.agent.home.livehome.LiveTopPull.BAND_DP * resources.displayMetrics.density
        }
        livePullDown(event.x, event.y)
      }
      MotionEvent.ACTION_MOVE -> {
        val index = event.findPointerIndex(gesturePointer)
        if (index >= 0) {
          gestures.move(event.getX(index), event.getY(index))
          if (liveControlCenter && topPull.move(event.getX(index), event.getY(index)))
            org.agentos.agent.bridge.liveshell.overlay.LiveControlCenterLauncher.open(this, "home-pull")
        }
      }
      MotionEvent.ACTION_UP -> { gestures.end(false); if (liveControlCenter) topPull.stop() }
      MotionEvent.ACTION_CANCEL -> { gestures.end(true); if (liveControlCenter) topPull.stop() }
      MotionEvent.ACTION_POINTER_DOWN -> if (liveControlCenter) topPull.stop()
      // Keep the original start/owner on pointer handoff; never reclassify an edge gesture.
      MotionEvent.ACTION_POINTER_UP -> if (event.getPointerId(event.actionIndex) == gesturePointer) gesturePointer = -1
    }
    return super.dispatchTouchEvent(event)
  }

  /** Arms the live control center pull for this gesture only on a plain desktop page with the switch on. */
  private fun livePullDown(x: Float, y: Float) {
    if (!liveControlCenter) return
    topPull.down(x, y, topPullBand, enabled = (sideEdgesOwned || singleBrowsing) && onDesktopPage)
  }

  override fun onWindowFocusChanged(hasFocus: Boolean) {
    super.onWindowFocusChanged(hasFocus)
    if (!hasFocus) gestures.end(true)
  }

  private fun requestCapability(request: Intent?): Boolean {
    if (request?.action != RegionBackground.OPEN_CAPABILITY) return false
    resetOnResume = false
    lifecycleScope.launch {
      val store = SingleHomeStore.get(applicationContext)
      val name = withContext(Dispatchers.IO) {
        RegionBackground.consumeOpen(applicationContext, request)?.also { store.loadPrograms() }
      } ?: return@launch
      if (intent === request && store.active && name in store.programs.value)
        store.select("region:$name", fromUser = true)
    }
    return true
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    if (requestCapability(intent)) return
    if (intent.action == SingleHomeStore.SHOW) { resetOnResume = false; return }
    // Fusion seam (FM-0): see onCreate.
    if (requestFusion(intent)) return
    if (intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_HOME)
      && intent.getBooleanExtra(RETURN_FROM_WORKSPACE, false)) {
      intent.removeExtra(RETURN_FROM_WORKSPACE)
      resetOnResume = false
      return
    }
    val assistantEntry = requestAssistant(intent)
    if (!assistantEntry && intent.hasCategory(Intent.CATEGORY_HOME)) {
      SingleHomeStore.get(applicationContext).close()
      resetAfterScreenOff = false
      homeSignal++
    }
  }

  /**
   * Fusion seam (FM-0): asks [org.agentos.agent.home.fusion.core.FusionSeams.homeIntent] whether a part takes
   * [intent]. True means Home does nothing else with it; a `MinusOne` request also scrolls the pager to the -1 page
   * (not while onboarding takes over Home). Without a part, false and nothing changes.
   */
  private fun requestFusion(intent: Intent?): Boolean {
    if (intent == null) return false
    val request = if (intent.action == RegionProvider.OPEN_FEED) {
      intent.action = null
      org.agentos.agent.home.fusion.core.FusionSeams.HomeRequest.MinusOne()
    } else org.agentos.agent.home.fusion.core.FusionSeams.homeIntent?.invoke(intent) ?: return false
    if (request is org.agentos.agent.home.fusion.core.FusionSeams.HomeRequest.MinusOne
      && !org.agentos.agent.home.onboarding.OnboardingRules.takesOverHome(org.agentos.agent.home.onboarding.OnboardingRepository.get(this).state.value.step)) {
      // The pending screen-off reset would scroll straight back to the desktop on resume.
      resetOnResume = false
      fusionMinusOne = request to ((fusionMinusOne?.second ?: 0) + 1)
    }
    return true
  }

  private fun requestAssistant(intent: Intent?): Boolean {
    if (intent == null) return false
    if (getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) return false
    // While onboarding takes over Home there is no usable AI; setup stays the only surface.
    // "You’re all set" already has AI, and introduces the entry, so it lets the assistant open.
    if (org.agentos.agent.home.onboarding.OnboardingRules.takesOverHome(org.agentos.agent.home.onboarding.OnboardingRepository.get(this).state.value.step)) return false
    val key = org.agentos.agent.home.assistant.SystemAssistantEntry.EXTRA_OPEN
    val voice = intent.action == org.agentos.agent.home.assistant.SystemAssistantEntry.ACTION_VOICE_ASSIST || intent.action == Intent.ACTION_VOICE_COMMAND
    if (intent.getBooleanExtra(key, false) || intent.action == Intent.ACTION_ASSIST || voice) {
      resetOnResume = false
      intent.removeExtra(key)
      val session = org.agentos.agent.home.assistant.AssistantSession.get(this)
      if (voice) {
        session.beginDesktopHold()
        session.keepTalking()
      } else session.open(org.agentos.agent.home.assistant.EntryMode.Text)
      return true
    }
    return false
  }

  override fun onStart() {
    super.onStart()
    org.agentos.agent.home.widgets.HomeWidgetHost.get(this).start()
    // The entry is on screen: a hold should only wait for the microphone, not the Engine connection.
    org.agentos.agent.home.assistant.AssistantSession.get(this).prewarmVoice()
  }
  override fun onStop() {
    val session = org.agentos.agent.home.assistant.AssistantSession.get(this)
    session.releaseVoicePrewarm()
    if (session.gesture.source == "desktop")
      session.onVoiceSurfaceStopped(session.gesture.id, isChangingConfigurations)
    org.agentos.agent.home.widgets.HomeWidgetHost.get(this).stop()
    super.onStop()
  }

  override fun onResume() {
    super.onResume()
    reactHost?.onHostResume(this, this)
    org.agentos.agent.home.livehome.LiveStatusBar.attach(this)
    liveControlCenter = org.agentos.agent.bridge.livehosts.LiveSurfaceGate(filesDir, org.agentos.agent.bridge.livehosts.LiveSurfaceGate.CONTROL_CENTER).optedIn
    org.agentos.agent.home.onboarding.OnboardingRepository.get(this).setForeground(true)
    // Start can run behind the keyguard, where voice is refused; resuming after unlock renews it.
    org.agentos.agent.home.assistant.AssistantSession.get(this).prewarmVoice()
    if (resetOnResume) {
      SingleHomeStore.get(applicationContext).close()
      resetOnResume = false; resetAfterScreenOff = true; homeSignal++
    }
  }

  override fun onPause() {
    reactHost?.onHostPause(this)
    org.agentos.agent.home.onboarding.OnboardingRepository.get(this).setForeground(false)
    super.onPause()
  }

  override fun onDestroy() {
    window.decorView.removeOnLayoutChangeListener(edgeExclusion)
    unregisterReceiver(screenOff)
    reactHost?.onHostDestroy(this)
    super.onDestroy()
  }

  /** React Native asks us to perform the default back action: the home stays put. */
  override fun invokeDefaultOnBackPressed() {}

  private companion object {
    const val TAG = "TakuHome"
    const val RETURN_FROM_WORKSPACE = "org.agentos.agent.home.extra.RETURN_FROM_WORKSPACE"
  }
}
