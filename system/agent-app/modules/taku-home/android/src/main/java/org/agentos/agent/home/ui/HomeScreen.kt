package org.agentos.agent.home.ui

import org.agentos.agent.home.design.*
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBarsIgnoringVisibility
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import org.agentos.agent.home.ui.assistant.AssistantLayer
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.launch
import org.agentos.agent.home.assistant.IslandMode
import org.agentos.agent.home.minusone.MinusOneShellHost
import org.agentos.agent.home.minusone.MinusOneSurfaceFlag
import org.agentos.agent.home.minusone.MinusOneSurfaceLayer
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

/** Feed is the leftmost page. Agent entry belongs to Home across pages. */
const val PAGE_MINUS_ONE = 0
/** Home page 0 (widgets + apps): the page shown after unlock. Home page n is pager page PAGE_HOME + n. */
const val PAGE_HOME = 1

/**
 * Home: wallpaper + pager (-1 | home pages…) recorded into one scene layer that the status-bar
 * edge, the bottom glass and the long-press scrim sample.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HomeScreen(controller: HomeController, backdrop: Backdrop?, pager: PagerState, homeScroll: ScrollState, gestures: HomeGesturePolicy) {
  val density = LocalDensity.current
  val gestureBoundary = rememberHomeGestureBoundary(gestures, pager, controller)
  // Ignoring visibility: the expanded Dynamic Island hides the status bar without moving the page.
  val statusInset = with(density) { WindowInsets.statusBarsIgnoringVisibility.getTop(this).toDp() }
  val navInset = with(density) { WindowInsets.navigationBars.getBottom(this).toDp() }
  // The frames put the first content at y = 65 under a 52 dp status bar.
  val topInset = max(statusInset, 52.dp) + 13.dp
  // All pages keep clear of the same native AI entry (bottom glass, sphere, page dots).
  val bottomInset = 150.dp + navInset
  val scene = rememberGraphicsLayer()
  val context = LocalContext.current
  // The desktop resolves its opt-in and breaker once. An inherited opt-in follows its fallback
  // immediately, including a failed mount or an explicit return to native Home in this session.
  val liveHome = remember { (context as? android.app.Activity)?.let { LiveHomeHost.create(it, topInset, bottomInset) } }
  LiveHomeLifecycle(liveHome)
  val liveDesktop = liveHome?.live == true
  val embeddedFeed = remember(context, liveDesktop) { MinusOneSurfaceFlag.enabled(context.filesDir, Build.VERSION.SDK_INT, liveDesktop) }
  // Keep a single host even when both switches are on and the desktop falls back independently.
  val minusOne = remember(embeddedFeed) { if (embeddedFeed) MinusOneShellHost(context) else null }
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

  LaunchedEffect(pager) {
    snapshotFlow { pager.currentPage }.collect {
      val page = controller.homePageAt(it)
      if (page != null && controller.drag.item != null) controller.drag.enter(page) else controller.drag.page = page
    }
  }
  // While dragging an icon: resting at a side edge turns the page (never onto the -1 page; past the
  // last home page onto the empty one), and near the top or bottom a long page scrolls.
  val dragging = controller.drag.item != null
  var wasDragging by remember { mutableStateOf(false) }
  LaunchedEffect(dragging, controller.displayPages.size) {
    if (!dragging && wasDragging) {
      // Ending a drag cancels its edge-paging animation, possibly between page boundaries.
      // Snap the visible home page even when it remains in range; a cancelled drop may also
      // remove the temporary last app page. Neither case should leave an offset.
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

  val workspaceSidebarAvailable = controller.workspaceScreens.isNotEmpty()
  var workspaceSidebarExpanded by remember(workspaceSidebarAvailable) { mutableStateOf(false) }
  val workspaceSidebar = updateTransition(workspaceSidebarExpanded, label = "workspace sidebar")
  val workspaceBlur by workspaceSidebar.animateFloat(
    transitionSpec = { TakuMotion.scrim() },
    label = "workspace blur",
  ) { expanded -> if (expanded) 1f else 0f }
  val overlayHosts by controller.assistant.overlayHosts.collectAsStateWithLifecycle()
  val assistant = controller.assistant.state.collectAsStateWithLifecycle()
  val assistantCovered by remember(assistant) {
    derivedStateOf {
      val state = assistant.value
      state.overlayVisible || state.island == IslandMode.Expanded || state.island == IslandMode.Full
    }
  }
  // SurfaceView is above Compose, including dialogs drawn in this window. Keep it attached but
  // out of the way until the overlay (including a closing sidebar) has given the screen back.
  val feedCovered = dragging || controller.backTargetOpen ||
    overlayHosts > 0 || assistantCovered || workspaceSidebar.targetState || workspaceSidebar.currentState || workspaceSidebar.isRunning
  val scope = rememberCoroutineScope()
  // Register before the overlay handlers. The first Back dismisses input or a modal, the next
  // takes Feed to the first desktop page without changing the Agent's session.
  BackHandler(enabled = pager.currentPage == PAGE_MINUS_ONE && !feedCovered && !WindowInsets.isImeVisible) {
    scope.launch { pager.animateScrollToPage(PAGE_HOME) }
  }
  // Live-OS state cell home/pager (HomePageMemory.kt): back on the page Home was on after a restart.
  RememberHomePage(controller, pager, enabled = true)

  run {
    Box(Modifier.fillMaxSize().onSizeChanged { controller.screenHeight = it.height.toFloat(); controller.screenWidth = it.width.toFloat() }) {
      Box(
        Modifier
          .fillMaxSize()
          .graphicsLayer {
            val workspaceBlurRadius = TakuBlur.md.toPx() * workspaceBlur
            renderEffect = when {
              workspaceBlurRadius > 0f && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                BlurEffect(workspaceBlurRadius, workspaceBlurRadius)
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
          if (minusOne != null) MinusOneSurfaceLayer(
            minusOne, pager, PAGE_MINUS_ONE, bottomInset, covered = feedCovered,
            // HomeWorkspacePreviews places its 48 dp bookmark on the physical right edge.
            rightInset = if (workspaceSidebarAvailable) 48.dp else 0.dp,
          )
          // While dragging, every page stays composed: the lifted icon's gesture lives on its source
          // page, which would otherwise leave composition two pages away and cancel the drag.
          HorizontalPager(
            state = pager,
            beyondViewportPageCount = if (dragging) pager.pageCount else 1,
            userScrollEnabled = !dragging,
            key = { controller.pageKey(it) },
            modifier = Modifier.fillMaxSize().nestedScroll(gestureBoundary),
          ) { page ->
            // Each page is clipped to its own bounds: React surfaces and glows must not leave a sliver
            // on the neighbouring page once the pager settles (#30 N4).
            Box(Modifier.fillMaxSize().clipToBounds()) {
              when {
                page == PAGE_MINUS_ONE -> {
                  if (minusOne?.live != true || feedCovered) NativeFeedPage(topInset, bottomInset)
                }
                page == PAGE_HOME && liveHome != null -> LiveHomePage(liveHome) {
                  HomePage(controller, 0, backdrop, homeScroll, topInset - 1.dp + if (controller.editingHome) 48.dp else 0.dp, bottomInset)
                }
                page == PAGE_HOME -> HomePage(controller, 0, backdrop, homeScroll, topInset - 1.dp + if (controller.editingHome) 48.dp else 0.dp, bottomInset)
                else -> HomePage(controller, controller.homePageAt(page) ?: 0, backdrop, rememberScrollState(), topInset - 1.dp + if (controller.editingHome) 48.dp else 0.dp, bottomInset)
              }
            }
          }
        }
        TopEdgeBlur(scene, statusInset + 28.dp)
        if (controller.editingHome) {
          PageDots(pager.pageCount, pager.currentPage, Modifier.align(Alignment.BottomCenter).padding(bottom = navInset + TakuSpacing.sm))
        } else {
          AssistantEntry(scene, controller, pager.pageCount, pager.currentPage, navInset, gestures)
        }
        if (controller.editingHome) HomeEditingToolbar(controller, scene, statusInset)
      }
      HomeWorkspacePreviews(controller, workspaceSidebar) { workspaceSidebarExpanded = it }
      FolderSheet(controller, backdrop)
      LauncherHomeMenu(controller, scene)
      DragOverlay(controller, backdrop)
      LauncherIconMenu(controller, scene)
      WidgetDialogs(controller, backdrop)
      LauncherHiddenApps(controller, backdrop)
      LauncherRemoval(controller, backdrop)
      LauncherWorkspaceFailure(controller, backdrop)
      LauncherWorkspaceTakeover(controller, backdrop)
      // A power-key overlay above Home presents the same session; one composer at a time (BUG-0047).
      if (overlayHosts == 0) AssistantLayer(scene, controller)
    }
  }
}

/**
 * Progressive blur under the status bar: σ 6 dp at the top edge easing to sharp
 * 28 dp below the status bar, so content scrolling under the system icons frosts.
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
