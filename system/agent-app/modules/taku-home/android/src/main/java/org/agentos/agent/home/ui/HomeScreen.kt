package org.agentos.agent.home.ui

import org.agentos.agent.home.design.*
import android.os.Build
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBarsIgnoringVisibility
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import org.agentos.agent.home.ui.assistant.AssistantLayer
import org.agentos.agent.home.panels.PanelNavigation
import org.agentos.agent.home.panels.PanelPage
import org.agentos.agent.home.panels.PanelsUpdateRequiredPage
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import org.agentos.agent.home.minusone.MinusOneMotion
import org.agentos.agent.home.minusone.MinusOneShellHost
import org.agentos.agent.home.minusone.MinusOneSurfaceFlag
import org.agentos.agent.home.minusone.MinusOneSurfaceLayer
import org.agentos.agent.home.minusone.MinusOneSurfaceShell
import org.agentos.agent.home.livehome.LiveHomeHost
import org.agentos.agent.home.livehome.LiveHomeLifecycle
import org.agentos.agent.home.livehome.LiveHomePage
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.max
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.agentos.agent.home.ui.effects.Shaders
import org.agentos.agent.home.onboarding.OnboardingRules
import org.agentos.agent.home.onboarding.OnboardingStep
import org.agentos.agent.home.ui.onboarding.OnboardingLayer

/** The feed: the leftmost page. */
const val PAGE_FEED = 0
/** Home page 0 (widgets + apps): the page shown after unlock. Home page n is pager page PAGE_HOME + n. */
const val PAGE_HOME = 1

/**
 * Home: wallpaper + pager (feed | home pages…) recorded into one scene layer that the status-bar
 * edge, the bottom glass and the long-press scrim sample.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HomeScreen(controller: HomeController, backdrop: Backdrop?, pager: PagerState, feedList: LazyListState, homeScroll: ScrollState, gestures: HomeGesturePolicy) {
  val density = LocalDensity.current
  val gestureBoundary = rememberHomeGestureBoundary(gestures, pager, controller)
  val state by controller.repo.state.collectAsStateWithLifecycle()
  val onboarding by controller.onboarding.state.collectAsStateWithLifecycle()
  // Ignoring visibility: the expanded Dynamic Island hides the status bar without moving the page.
  val statusInset = with(density) { WindowInsets.statusBarsIgnoringVisibility.getTop(this).toDp() }
  val navInset = with(density) { WindowInsets.navigationBars.getBottom(this).toDp() }
  // The frames put the first content at y = 65 under a 52 dp status bar.
  val topInset = max(statusInset, 52.dp) + 13.dp
  // Desktop pages keep clear of the AI entry strip (bottom glass, sphere, page dots). The embedded
  // -1 page does not take it: it runs edge to edge and the entry fades out over it (below).
  val bottomInset = 150.dp + navInset
  val scene = rememberGraphicsLayer()
  val menuOpen = controller.menu != null
  val scrim by animateFloatAsState(if (menuOpen) 1f else 0f, tween(220), label = "scrim")
  // Opt-in embedded -1 page (MinusOneSurfaceFlag): one host per Home screen, and its SurfaceView in
  // a layer outside the pager, so paging any distance away and back keeps the hot core's surface
  // attached instead of losing or rebuilding it. Off by default.
  val context = LocalContext.current
  val minusOne = remember { if (MinusOneSurfaceFlag.enabled(context)) MinusOneShellHost(context) else null }
  DisposableEffect(minusOne) { onDispose { minusOne?.dispose() } }
  val lifecycleOwner = LocalLifecycleOwner.current
  DisposableEffect(minusOne, lifecycleOwner) {
    val host = minusOne ?: return@DisposableEffect onDispose {}
    // Replays up to the current state on add, so a resumed Home reports active right away.
    val observer = LifecycleEventObserver { _, event ->
      when (event) {
        Lifecycle.Event.ON_RESUME -> host.onHostActive(true)
        Lifecycle.Event.ON_PAUSE -> host.onHostActive(false)
        else -> Unit
      }
    }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
  }

  // Opt-in live desktop (files/live_home_surface, LiveHomeSwitch): the main desktop page renders the
  // React LiveHomeRoot instead of the native page, which stays the golden fallback. Off by default,
  // and off while the breaker is tripped; null then, and Home is exactly the native desktop.
  val liveHome = remember { (context as? android.app.Activity)?.let { LiveHomeHost.create(it, topInset, bottomInset) } }
  LiveHomeLifecycle(liveHome)

  LaunchedEffect(pager) {
    snapshotFlow { pager.currentPage == PAGE_FEED && !pager.isScrollInProgress }.collect { controller.feedOnScreen = it }
  }
  LaunchedEffect(Unit) { controller.repo.ensureLoaded() }
  LaunchedEffect(pager) {
    snapshotFlow { pager.currentPage }.collect {
      val page = controller.homePageAt(it)
      if (page != null && controller.drag.item != null) controller.drag.enter(page) else controller.drag.page = page
    }
  }
  // While dragging an icon: resting at a side edge turns the page (never onto the feed, over the
  // panel pages; past the last home page onto the empty one), and near the top or bottom a long page scrolls.
  val dragging = controller.drag.item != null
  var wasDragging by remember { mutableStateOf(false) }
  LaunchedEffect(dragging, controller.displayPages.size) {
    if (!dragging && wasDragging) {
      // Ending a drag cancels its edge-paging animation, possibly between page boundaries.
      // Snap the visible home page even when it remains in range; a cancelled drop may also
      // remove the temporary last app page. Neither case should leave an offset or a panel.
      val lastHome = controller.pagerPage(controller.displayPages.lastIndex)
      pager.scrollToPage(pager.currentPage.coerceIn(PAGE_HOME, lastHome))
    }
    wasDragging = dragging
  }
  LaunchedEffect(dragging) {
    if (!dragging) return@LaunchedEffect
    val edge = with(density) { 28.dp.toPx() }
    val scrollZone = with(density) { 72.dp.toPx() }
    val scrollStep = with(density) { 18.dp.toPx() }
    var heldSince = 0L
    while (controller.drag.item != null) {
      val (x, y) = controller.drag.pointer
      val width = controller.screenWidth
      val current = controller.homePageAt(pager.currentPage)
      val target = when {
        current == null -> null
        x < edge && current > 0 -> controller.pagerPage(current - 1)
        x > width - edge -> controller.pagerPage(current + 1).takeIf { controller.homePageAt(it) != null }
        else -> null
      }
      if (target == null) heldSince = 0L
      else if (heldSince == 0L) heldSince = System.currentTimeMillis()
      else if (System.currentTimeMillis() - heldSince > 450 && !pager.isScrollInProgress) {
        pager.animateScrollToPage(target)
        // The page observer above updates on a later frame; aim at the new page right away.
        controller.homePageAt(target)?.let { controller.drag.enter(it) }
        heldSince = 0L
      }
      // A resting finger still moves the gap or picks a folder target once it has dwelt.
      controller.drag.move(controller.drag.pointer)
      val scroller = controller.drag.page?.let { controller.drag.scrollers[it] }
      val top = with(density) { topInset.toPx() }
      val bottom = controller.screenHeight - with(density) { bottomInset.toPx() }
      val delta = when {
        y < top + scrollZone -> -scrollStep
        y > bottom - scrollZone -> scrollStep
        else -> 0f
      }
      if (scroller != null && delta != 0f && target == null && scroller.maxValue > 0) {
        scroller.scrollBy(delta)
        controller.drag.move(controller.drag.pointer)
      }
      kotlinx.coroutines.delay(50)
    }
  }

  // Onboarding (never a Feed item). Its first steps take over Home: nothing but the wallpaper, the
  // empty Home and the card is composed. "You’re all set" (Figma 1341:782) puts the card over the
  // real Feed, pinned to the Feed page; the AI entry shows its usual hint once to introduce it.
  val takeover = OnboardingRules.takesOverHome(onboarding.step)
  val workspaceSidebarAvailable = !takeover && controller.workspaceScreens.isNotEmpty()
  var workspaceSidebarExpanded by remember(workspaceSidebarAvailable) { mutableStateOf(false) }
  val workspaceSidebar = updateTransition(workspaceSidebarExpanded, label = "workspace sidebar")
  val workspaceBlur by workspaceSidebar.animateFloat(
    transitionSpec = { TakuMotion.scrim() },
    label = "workspace blur",
  ) { expanded -> if (expanded) 1f else 0f }
  val allSet = onboarding.step == OnboardingStep.ALL_SET
  // Live-OS state cell home/pager (HomePageMemory.kt): back on the page Home was on after a restart.
  RememberHomePage(controller, pager, enabled = !allSet)
  // Continue composes the pager for the first time, still at its initial Home page. Ask for the
  // Feed in the apply phase, before that first layout, so Home never flashes before the Feed.
  SideEffect { if (allSet && pager.currentPage != PAGE_FEED) pager.requestScrollToPage(PAGE_FEED) }
  LaunchedEffect(allSet) {
    if (!allSet) return@LaunchedEffect
    runCatching { controller.assistant.setHint(true) }
    snapshotFlow { pager.currentPage }.collect { if (it != PAGE_FEED) pager.scrollToPage(PAGE_FEED) }
  }

  run {
    Box(Modifier.fillMaxSize().onSizeChanged { controller.screenHeight = it.height.toFloat(); controller.screenWidth = it.width.toFloat() }) {
      if (takeover) {
        val canvas = TakuTheme.colors.canvas
        Box(Modifier.fillMaxSize().drawBehind {
          if (backdrop != null) drawImage(backdrop.sharp, dstSize = IntSize(size.width.toInt(), size.height.toInt())) else drawRect(canvas)
        })
      } else {
        Box(
          Modifier
            .fillMaxSize()
            .graphicsLayer {
              val workspaceBlurRadius = TakuBlur.md.toPx() * workspaceBlur
              renderEffect = when {
                workspaceBlurRadius > 0f && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                  BlurEffect(workspaceBlurRadius, workspaceBlurRadius)
                scrim > 0f && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                  Shaders.gaussian(4.dp.toPx() * scrim).asComposeRenderEffect()
                else -> null
              }
            },
        ) {
          Box(
            Modifier
              .fillMaxSize()
              .drawWithContent {
                scene.record { this@drawWithContent.drawContent() }
                drawLayer(scene)
              },
          ) {
            val canvas = TakuTheme.colors.canvas
            // One screen-fixed wallpaper behind every page; only pager content moves horizontally.
            Box(Modifier.fillMaxSize().drawBehind {
              if (backdrop != null) drawImage(backdrop.sharp, dstSize = IntSize(size.width.toInt(), size.height.toInt())) else drawRect(canvas)
            })
            // The embedded -1 surface stays attached for the whole Home screen, under the pager: a
            // SurfaceView inside the -1 page would be detached once the pager drops that page (two
            // pages away) and lose its SurfacePackage for good. See MinusOneSurfaceLayer.
            if (minusOne != null) MinusOneSurfaceLayer(minusOne, pager, PAGE_FEED)
            // While dragging, every page stays composed: the lifted icon's gesture lives on its source
            // page, which would otherwise leave composition two pages away and cancel the drag.
            HorizontalPager(
              state = pager,
              beyondViewportPageCount = if (dragging) pager.pageCount else 1,
              userScrollEnabled = !dragging && !allSet,
              key = { controller.pageKey(it) },
              modifier = Modifier.fillMaxSize().nestedScroll(gestureBoundary),
            ) { page ->
              // Each page is clipped to its own bounds: feed cards (React surfaces, glows) must not
              // leave a sliver on the neighbouring page once the pager settles (#30 N4).
              Box(Modifier.fillMaxSize().clipToBounds()) {
                val panelId = controller.panelAt(page)
                when {
                  page == PAGE_FEED && minusOne != null -> MinusOneSurfaceShell(minusOne, pager, PAGE_FEED, backdrop, topInset)
                  page == PAGE_FEED -> FeedPage(state, controller, backdrop, feedList, topInset, bottomInset)
                  page == PAGE_HOME && liveHome != null -> LiveHomePage(liveHome) {
                    HomePage(controller, 0, state, backdrop, homeScroll, topInset - 1.dp + if (controller.editingHome) 48.dp else 0.dp, bottomInset)
                  }
                  page == PAGE_HOME -> HomePage(controller, 0, state, backdrop, homeScroll, topInset - 1.dp + if (controller.editingHome) 48.dp else 0.dp, bottomInset)
                  panelId != null -> PanelPage(
                    panelId = panelId,
                    title = controller.panelTitle(panelId),
                    pool = controller.pool,
                    mounted = kotlin.math.abs(page - pager.currentPage) <= 1,
                    top = topInset,
                    bottom = bottomInset,
                  )
                  page == controller.updateRequiredPage -> PanelsUpdateRequiredPage(topInset, bottomInset)
                  else -> HomePage(controller, controller.homePageAt(page) ?: 0, state, backdrop, rememberScrollState(), topInset - 1.dp + if (controller.editingHome) 48.dp else 0.dp, bottomInset)
                }
              }
            }
            // The desktop's navigation state is a projection of what the pager shows right now.
            val navigation = PanelNavigation.Snapshot(
              available = controller.availablePanelIds,
              visible = controller.mountedPanelIds(pager.currentPage),
              selectedPanelId = controller.selectedPanelId,
            )
            LaunchedEffect(navigation) { PanelNavigation.publish(navigation) }
            DustOverlay(controller)
          }
          TopEdgeBlur(scene, statusInset + 28.dp)
          if (controller.editingHome) {
            PageDots(pager.pageCount, pager.currentPage, Modifier.align(Alignment.BottomCenter).padding(bottom = navInset + TakuSpacing.sm))
          } else {
            // On the embedded -1 page the conversation owns the bottom edge: the entry fades out as the
            // page comes in and stops taking touches once the page is mostly shown. Without the
            // embedded page (native Feed) it stays exactly as it is on every page.
            val entryProgress = { if (minusOne == null) 0f else MinusOneMotion.progress(pager.currentPage, pager.currentPageOffsetFraction, PAGE_FEED) }
            val entryInteractive by remember(minusOne) { derivedStateOf { MinusOneMotion.entryInteractive(entryProgress()) } }
            AssistantEntry(scene, controller, pager.pageCount, pager.currentPage, navInset, gestures,
              visibility = { MinusOneMotion.entryAlpha(entryProgress()) }, interactive = entryInteractive)
          }
          if (controller.editingHome) HomeEditingToolbar(controller, scene, statusInset)
        }
        // Onboarding's takeover owns Home: no workspace bookmark or previews over its card.
        if (!takeover) HomeWorkspacePreviews(controller, workspaceSidebar) { workspaceSidebarExpanded = it }
        FolderSheet(controller, backdrop)
        LauncherHomeMenu(controller, scene)
        DragOverlay(controller, backdrop)
        LauncherIconMenu(controller, scene)
        WidgetDialogs(controller, backdrop)
        LauncherHiddenApps(controller, backdrop)
        LauncherRemoval(controller, backdrop)
        LauncherWorkspaceFailure(controller, backdrop)
        LauncherWorkspaceTakeover(controller, backdrop)
        controller.menu?.let { target ->
          CardMenu(target, controller, scrim, controller.screenHeight, with(density) { topInset.toPx() })
        }
        // A power-key overlay above Home presents the same session; one composer at a time (BUG-0047).
        val overlayHosts by controller.assistant.overlayHosts.collectAsStateWithLifecycle()
        if (overlayHosts == 0) AssistantLayer(scene, controller)
      }
      // One place in the tree for every step, so the card morphs from step to step instead of re-mounting.
      OnboardingLayer(onboarding, controller.onboarding)
    }
  }
}

/**
 * Progressive blur under the status bar: σ 6 dp at the top edge easing to sharp
 * 28 dp below the status bar, so feed content scrolling under the system icons frosts.
 * (Product request; the Figma frames leave this edge unblurred.)
 */
@Composable
private fun TopEdgeBlur(scene: GraphicsLayer, height: Dp) {
  if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
  val strip = rememberGraphicsLayer()
  val key = remember { arrayOfNulls<Any>(1) }
  Canvas(Modifier.fillMaxWidth().height(height)) {
    if (key[0] != size) {
      strip.renderEffect = Shaders.progressiveBlur(size.width, size.height, 0f, 6.dp.toPx(), size.height, 0f).asComposeRenderEffect()
      key[0] = size
    }
    strip.clip = true
    strip.record(IntSize(size.width.toInt(), size.height.toInt())) { drawLayer(scene) }
    drawLayer(strip)
  }
}

@Composable
private fun DustOverlay(controller: HomeController) {
  val runs = controller.dusts
  if (runs.isEmpty()) return
  Canvas(Modifier.fillMaxSize()) {
    drawIntoCanvas { canvas -> for (run in runs) run.dissolve.draw(canvas.nativeCanvas, run.progress.value) }
  }
}
