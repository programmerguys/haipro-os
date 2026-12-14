package org.agentos.agent.home.ui

import android.content.Intent
import android.content.IntentFilter
import android.content.BroadcastReceiver
import android.content.Context
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.agentos.agent.bridge.regions.HomeRegionView
import org.agentos.agent.bridge.regions.RegionRuntime
import org.agentos.agent.home.assistant.IslandMode
import org.agentos.agent.home.design.SingleHomeInk
import org.agentos.agent.home.feed.FeedRepository
import org.agentos.agent.home.feed.FeedState
import org.agentos.agent.home.livehome.LiveStatusBar
import org.agentos.agent.home.single.*
import java.util.Calendar
import kotlin.math.abs

/** Time changes the scene, never the selected application, order, or focus. */
internal fun lakePhase(hour: Int) = when (hour) {
  in 6..15 -> 0
  in 16..17 -> 1
  in 18..19 -> 2
  else -> 3
}

@Composable
private fun wallTime(): Long {
  val context = LocalContext.current
  var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
  DisposableEffect(context) {
    val tick = object : BroadcastReceiver() {
      override fun onReceive(context: Context, intent: Intent) { now = System.currentTimeMillis() }
    }
    ContextCompat.registerReceiver(context, tick, IntentFilter().apply {
      addAction(Intent.ACTION_TIME_TICK)
      addAction(Intent.ACTION_TIME_CHANGED)
      addAction(Intent.ACTION_TIMEZONE_CHANGED)
      addAction(Intent.ACTION_SCREEN_ON)
    }, ContextCompat.RECEIVER_NOT_EXPORTED)
    onDispose { context.unregisterReceiver(tick) }
  }
  return now
}

@Composable
private fun Lake(phase: Int, useLake: Boolean, ink: SingleHomeInk) {
  val context = LocalContext.current
  val asset = if (useLake) "home/lake-$phase.jpg" else "feed/home/wallpaper.jpg"
  // Keep the previous decoded scene on screen until its replacement is ready.
  val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, asset) {
    value = withContext(Dispatchers.IO) {
      runCatching { context.assets.open(asset).use { BitmapFactory.decodeStream(it).asImageBitmap() } }.getOrNull()
    }
  }
  Box(Modifier.fillMaxSize().background(ink.background)) {
    bitmap?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
  }
}

private fun Modifier.findOnSwipe(find: () -> Unit) = pointerInput(Unit) {
  awaitEachGesture {
    val start = awaitFirstDown()
    val minimum = 56.dp.toPx()
    if (start.position.x < 24.dp.toPx() || start.position.x > size.width - 24.dp.toPx()) return@awaitEachGesture
    while (true) {
      val event = awaitPointerEvent()
      if (event.changes.size != 1) break
      val change = event.changes.single()
      if (change.id != start.id || change.isConsumed) break
      if (!change.pressed) {
        val diff = change.position - start.position
        if (-diff.y >= minimum && -diff.y > abs(diff.x) * 1.5f) find()
        break
      }
    }
  }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun SingleHome(
  controller: HomeController, store: SingleHomeStore, gestures: HomeGesturePolicy, onBrowsing: (Boolean) -> Unit,
) {
  val context = LocalContext.current
  val zh = LocalConfiguration.current.locales[0].language == "zh"
  val density = LocalDensity.current
  val navigation = with(density) { WindowInsets.navigationBars.getBottom(this).toDp() }
  val status = with(density) { WindowInsets.statusBarsIgnoringVisibility.getTop(this).toDp() }
  val state by store.data.collectAsStateWithLifecycle()
  val sheet by store.sheet.collectAsStateWithLifecycle()
  val programs by store.programs.collectAsStateWithLifecycle()
  val eligible by store.eligible.collectAsStateWithLifecycle()
  val automatic by store.automatic.collectAsStateWithLifecycle()
  val foreground by store.foreground.collectAsStateWithLifecycle()
  val request by store.pending.collectAsStateWithLifecycle()
  LaunchedEffect(request) {
    val expected = request ?: return@LaunchedEffect
    delay(120_000L)
    store.pending.compareAndSet(expected, null)
  }
  val session by controller.assistant.state.collectAsStateWithLifecycle()
  val overlayHosts by controller.assistant.overlayHosts.collectAsStateWithLifecycle()
  val obscured = session.overlayVisible || session.island == IslandMode.Expanded || session.island == IslandMode.Full ||
    overlayHosts > 0 || controller.workspaceTakeover != null || controller.workspaceLaunchFailure != null
  val occupied = sheet.name.isNotEmpty()
  val sheetVisibility = remember { MutableTransitionState(false) }.apply { targetState = occupied }
  val covered = occupied || sheetVisibility.currentState || !sheetVisibility.isIdle
  val resting = !obscured && !covered
  val monitor = foreground && resting && state.suggestions && request == null
  DisposableEffect(store, monitor, automatic, state.suppressed, state.completed) {
    val subscribed = automatic.filterKeys { programKey(it) !in state.suppressed && programKey(it) !in state.completed }
    val stop = if (monitor) RegionRuntime.listenForHome(context, subscribed) else null
    onDispose { stop?.invoke() }
  }
  val now = wallTime()
  val phase = lakePhase(Calendar.getInstance().apply { timeInMillis = now }.get(Calendar.HOUR_OF_DAY))
  val dark = state.lake && phase >= 2
  val ink = SingleHomeInk.of(dark)
  val scope = rememberCoroutineScope()
  val owner = LocalLifecycleOwner.current
  val scene = rememberGraphicsLayer()
  val feed by produceState(FeedState(), store) {
    val repo = withContext(Dispatchers.IO) { runCatching { FeedRepository.get(context.applicationContext) }.getOrNull() }
    repo?.state?.collect { value = it }
  }
  DisposableEffect(store) {
    fun refresh() = scope.launch(Dispatchers.IO) { runCatching { store.loadPrograms() } }
    refresh()
    val stop = RegionRuntime.observe { refresh() }
    onDispose { stop() }
  }
  DisposableEffect(owner, store) {
    val observer = LifecycleEventObserver { _, _ ->
      store.foreground.value = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    }
    owner.lifecycle.addObserver(observer)
    onDispose {
      owner.lifecycle.removeObserver(observer)
      store.foreground.value = false
      store.current.value = null
      LiveStatusBar.reset()
    }
  }
  LaunchedEffect(dark) { LiveStatusBar.request(if (dark) LiveStatusBar.LIGHT else LiveStatusBar.DARK) }
  SideEffect { onBrowsing(resting) }
  val catalog = remember(state, programs, feed, now, zh, eligible) { homeCatalog(state, programs, feed, zh, now, eligible) }
  val retained by store.current.collectAsStateWithLifecycle()
  val focus = catalog.focus(state, retained)
  val item = catalog.find(focus)
  SideEffect { store.onRendered(state.revision, focus) }
  val search = { store.overlay("search") }
  val kept = { store.overlay("kept") }
  val open: (String) -> Unit = { key ->
    if (key == CALENDAR) store.overlay(CALENDAR) else store.select(key, fromUser = true)
  }
  val launch: (String, Rect) -> Unit = { key, bounds ->
    if (key !in controller.homeLayout.hidden && controller.homeLayout.ready) {
      if (controller.openApp(key, bounds)) store.update { it.opened(key) }
    }
  }
  val pin: (String, Boolean) -> Unit = { key, desired ->
    try { store.setShortcut(key, desired) }
    catch (_: IllegalArgumentException) {
      Toast.makeText(context, if (zh) "最多固定四个应用" else "Pin up to four apps", Toast.LENGTH_SHORT).show()
    }
  }

  BackHandler(enabled = !obscured && sheet.name.isNotEmpty()) {
    if (sheet.name == "history" || sheet.name == "options") kept() else store.close()
  }
  // Any bottom sheet owns input and accessibility until dismissed. A program stays mounted but
  // relinquishes its display lease; a covered window cannot verify a new release.
  BoxWithConstraints(Modifier.fillMaxSize().onSizeChanged {
    controller.screenWidth = it.width.toFloat()
    controller.screenHeight = it.height.toFloat()
  }) {
    val short = maxHeight < 560.dp
    val dockBottom = navigation + if (short) 6.dp else 14.dp
    val focusBottom = dockBottom + 56.dp + if (short) 12.dp else 22.dp
    val clockTop = maxOf(status + 10.dp, if (short) 42.dp else maxHeight * .098f)
    Box(Modifier.fillMaxSize().drawWithContent {
      scene.record { this@drawWithContent.drawContent() }
      drawLayer(scene)
    }.then(if (covered) Modifier.blur(17.dp).clearAndSetSemantics {} else Modifier)) {
      Lake(phase, state.lake, ink)
      Box(Modifier.fillMaxSize().findOnSwipe(search))
      Column(Modifier.fillMaxSize().padding(bottom = focusBottom, top = clockTop),
        horizontalAlignment = Alignment.CenterHorizontally) {
        SingleHomeClock(dark, { store.overlay(CALENDAR) })
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
          Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)
            .verticalScroll(rememberScrollState(), reverseScrolling = true),
            horizontalAlignment = Alignment.CenterHorizontally) {
            if (focus != null && item?.card != null) {
              key(focus) {
                SingleHomeCard(item, ink, zh, onAction = { store.overlay("detail", focus) },
                  onCollapse = { runCatching { store.collapse(focus) } })
              }
            }
            // A new program starts with a one-dp preparation viewport. An existing
            // focus remains usable until the signed candidate confirms its first frame.
            // Keep a preparation viewport below the selected program even on short screens.
            for (target in listOfNotNull(item?.target, request?.target).distinct()) {
              val id = programKey(target)
              key(id) {
                FocusProgram(target, resting, ink, zh, store, focus == id) { runCatching { store.collapse(id, fromUser = true) } }
              }
            }
            if (state.shortcuts.isNotEmpty()) {
              if (focus != null) Spacer(Modifier.height(12.dp))
              SingleHomeShortcuts(controller, state.shortcuts, launch, pin)
            }
          }
        }
      }
      SingleHomeDock(controller, dark, search, kept, Modifier.align(Alignment.BottomCenter).padding(bottom = dockBottom), gestures)
    }
    // Keep the outgoing sheet composed until its short exit settles. Query updates
    // and moving between sections do not restart the entrance or replace the IME.
    var previous by remember { mutableStateOf(HomeSheet()) }
    if (occupied || !covered) SideEffect { previous = sheet }
    val presented = if (occupied) sheet else previous
    AnimatedVisibility(visibleState = sheetVisibility, enter = fadeIn(tween(135)), exit = fadeOut(tween(115))) {
      Box(Modifier.fillMaxSize().background(ink.ink.copy(alpha = .13f)).clickable(
        interactionSource = null, indication = null, onClick = store::close).clearAndSetSemantics {})
      Box(Modifier.fillMaxSize().animateEnterExit(
        enter = slideInVertically(tween(205)) { it / 10 }, exit = slideOutVertically(tween(115)) { it / 14 }
      )) {
        if (presented.name == "search") {
          SingleHomeSearch(controller, state.shortcuts, state.recent, catalog.all.map { it.search }, open, launch, pin,
            store::close, initialQuery = presented.query, onQuery = { text ->
              if (store.sheet.value.name == "search") store.overlay("search", text)
            })
        } else {
          HomeObjectSheet(store, controller, catalog, presented, state, zh, ink, open)
        }
      }
      // A pointer arriving mid-dismissal must not activate an outgoing action or fall through.
      if (!occupied) Box(Modifier.fillMaxSize().pointerInput(Unit) {
        awaitEachGesture { awaitFirstDown(requireUnconsumed = false).consume() }
      })
    }
    LauncherWorkspaceFailure(controller, null)
    LauncherWorkspaceTakeover(controller, null)
    if (overlayHosts == 0) SingleHomeAssistantLayer(scene, controller, dark)
  }
}

@Composable
private fun FocusProgram(target: String, visible: Boolean, ink: SingleHomeInk, zh: Boolean, store: SingleHomeStore, selected: Boolean, close: () -> Unit) {
  var height by remember { mutableIntStateOf(0) }
  var hasContent by remember { mutableStateOf(false) }
  var slow by remember { mutableStateOf(false) }
  LaunchedEffect(target) { delay(2800); slow = true }
  LaunchedEffect(height) {
    if (height > 0) hasContent = true
    else if (hasContent) {
      delay(250)
      if (height == 0 && store.data.value.focus == programKey(target)) close()
    }
  }
  Box(Modifier.fillMaxWidth()) {
    Column(Modifier.fillMaxWidth()) {
      if (selected && (height > 0 || slow)) {
        Box(Modifier.align(Alignment.End).size(48.dp).clip(CircleShape)
          .clickable(role = Role.Button, onClick = close)
          .semantics { contentDescription = if (zh) "收起" else "Collapse" }, contentAlignment = Alignment.Center) {
          Canvas(Modifier.size(34.dp)) {
            drawCircle(ink.glass)
            for (line in listOf(-.08f, .07f)) {
              val y = size.height * (.5f + line)
              val w = size.width
              for (x in listOf(.34f, .66f)) drawLine(ink.ink, Offset(w*x,y-w*.04f), Offset(w*.5f,y+w*.07f),
                w * .05f, StrokeCap.Round)
            }
          }
        }
      }
      AndroidView(
        factory = { context -> HomeRegionView(context).also { mount ->
          mount.onHeightDp = { height = it }
          mount.target = target
        } },
        update = { it.uncovered = visible },
        modifier = Modifier.fillMaxWidth().wrapContentHeight(),
      )
    }
  }
}
