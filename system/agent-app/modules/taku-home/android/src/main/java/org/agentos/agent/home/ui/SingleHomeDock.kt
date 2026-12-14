package org.agentos.agent.home.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.text.format.DateFormat
import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.UUID
import org.agentos.agent.home.assistant.AssistantException
import org.agentos.agent.home.assistant.AssistantSession
import org.agentos.agent.home.assistant.EntryMode
import org.agentos.agent.home.design.SingleHomeInk
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.ui.assistant.AssistantLayer

@Composable
internal fun SingleHomeClock(dark: Boolean, onOpen: () -> Unit, modifier: Modifier = Modifier) {
  val context = LocalContext.current
  val config = LocalConfiguration.current
  val locale = config.locales[0]
  val zh = locale.language == "zh"
  val color = SingleHomeInk.of(dark).clock
  var instant by remember { mutableLongStateOf(System.currentTimeMillis()) }
  DisposableEffect(context) {
    val receiver = object : BroadcastReceiver() {
      override fun onReceive(context: Context, intent: Intent) { instant = System.currentTimeMillis() }
    }
    val events = IntentFilter(Intent.ACTION_TIME_TICK).apply {
      addAction(Intent.ACTION_TIME_CHANGED)
      addAction(Intent.ACTION_TIMEZONE_CHANGED)
      addAction(Intent.ACTION_DATE_CHANGED)
      addAction(Intent.ACTION_SCREEN_ON)
    }
    ContextCompat.registerReceiver(context, receiver, events, ContextCompat.RECEIVER_NOT_EXPORTED)
    onDispose { context.unregisterReceiver(receiver) }
  }
  val (time, date) = remember(instant, locale, context) {
    val whenLocal = Date(instant)
    val pattern = if (zh) "M 月 d 日　EEEE" else DateFormat.getBestDateTimePattern(locale, "MMMEd")
    DateFormat.getTimeFormat(context).format(whenLocal) to SimpleDateFormat(pattern, locale).format(whenLocal)
  }
  val compact = config.screenHeightDp < 555
  val short = if (compact) 54 else if (config.screenHeightDp < 680) 68 else 86
  Column(
    modifier.clip(RoundedCornerShape(20.dp))
      .clickable(role = Role.Button, onClickLabel = if (zh) "打开日历" else "Open calendar", onClick = onOpen)
      .padding(horizontal = 12.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    BasicText(time, Modifier.height((short + 4).dp).wrapContentHeight(),
      style = TakuTheme.type.bodyLg.copy(
        color = color, lineHeight = 1.05.em, letterSpacing = (-.056).em,
        fontFeatureSettings = "tnum", textAlign = TextAlign.Center,
      ),
      autoSize = TextAutoSize.StepBased(24.sp, short.sp, 1.sp), maxLines = 1, softWrap = false)
    Spacer(Modifier.height(if (compact) 3.dp else 9.dp))
    BasicText(date, style = TakuTheme.type.bodyLgMedium.copy(color = color, textAlign = TextAlign.Center,
      lineHeight = 1.5.em, letterSpacing = if (zh) 0.em else .02.em), maxLines = 1,
      autoSize = TextAutoSize.StepBased(12.sp, 16.sp, 1.sp))
  }
}

@Composable
private fun Wave(ink: SingleHomeInk) {
  val bars = remember { intArrayOf(5, 11, 17, 22, 13, 8, 4) }
  Canvas(Modifier.size(33.dp, 26.dp)) {
    bars.forEachIndexed { i, bar ->
      val h = bar.dp.toPx()
      drawRoundRect(if (i == 3) ink.signal else ink.ink, Offset((5 * i).dp.toPx(), (size.height - h) / 2f),
        Size(3.dp.toPx(), h), CornerRadius(1.5.dp.toPx()))
    }
  }
}

private fun Modifier.pressScale(factor: Float) = graphicsLayer {
  val scale = 1f - .025f * factor
  scaleX = scale; scaleY = scale
}

@Composable
private fun DockButton(label: String, search: Boolean, ink: SingleHomeInk, click: () -> Unit) {
  val interactions = remember { MutableInteractionSource() }
  val pressed by interactions.collectIsPressedAsState()
  val progress by animateFloatAsState(if (pressed) 1f else 0f, tween(120), label = "Home control")
  Box(Modifier.size(56.dp).pressScale(progress).clip(CircleShape).background(ink.glass)
    .semantics { contentDescription = label }
    .clickable(interactionSource = interactions, indication = null, role = Role.Button, onClick = click),
    contentAlignment = Alignment.Center) {
    Canvas(Modifier.size(21.dp)) {
      scale(size.width / 24f, pivot = Offset.Zero) {
        val stroke = Stroke(1.7f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        if (search) {
          drawCircle(ink.ink, 8f, Offset(11f, 11f), style = stroke)
          drawLine(ink.ink, Offset(16.7f, 16.7f), Offset(21f, 21f), 1.7f, StrokeCap.Round)
        } else {
          drawPath(Path().apply {
            moveTo(2f, 8f); lineTo(12f, 2.5f); lineTo(22f, 8f); lineTo(12f, 13.5f); close()
            moveTo(5f, 14f); lineTo(2f, 15.7f); lineTo(12f, 21.2f); lineTo(22f, 15.7f); lineTo(19f, 14f)
          }, ink.ink, style = stroke)
        }
      }
    }
  }
}

private const val SINGLE_HOLD = "singlehome-"

private fun AssistantSession.beginSingleHold(): String? {
  if (!canOpenText || state.value.entry != EntryMode.None) return null
  val token = SINGLE_HOLD + UUID.randomUUID()
  return try {
    if (!prepareHold(token, "desktop", android.os.SystemClock.uptimeMillis())) return null
    activateHold(token)
    token
  } catch (_: AssistantException) {
    if (gesture.id == token && gesture.held) cancelVoice()
    null
  }
}

private fun AssistantSession.endSingleHold(token: String?, review: Boolean) {
  if (token == null || gesture.id != token || !gesture.held) return
  // releaseHold() submits immediately. This entry always turns the final transcript into a draft.
  if (review) voiceToText() else cancelVoice()
}

@Composable
internal fun SingleHomeDock(
  controller: HomeController,
  dark: Boolean,
  onSearch: () -> Unit,
  onKept: () -> Unit,
  modifier: Modifier = Modifier,
  gestures: HomeGesturePolicy? = null,
) {
  val zh = LocalConfiguration.current.locales[0].language == "zh"
  val ink = SingleHomeInk.of(dark)
  val session = controller.assistant
  val window = LocalWindowInfo.current
  var press by remember { mutableStateOf(false) }
  var recording by remember { mutableStateOf<String?>(null) }
  var cancelling by remember { mutableStateOf(false) }
  val progress by animateFloatAsState(if (press) 1f else 0f, tween(120), label = "Ask Taku")
  val label = when {
    recording == null -> if (zh) "问 Taku" else "Ask Taku"
    cancelling -> if (zh) "松手取消" else "Release to cancel"
    else -> if (zh) "松手转文字" else "Release to review"
  }
  val longLabel = if (zh) "打开带语音听写的输入栏" else "Open input with dictation"
  val originalDirection = LocalLayoutDirection.current
  CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
    Row(modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      DockButton(if (zh) "搜索和应用" else "Search and apps", true, ink, onSearch)
      BoxWithConstraints(
        Modifier.weight(1f).height(56.dp).pressScale(progress).clip(CircleShape).background(ink.glass)
          .semantics(mergeDescendants = true) {
            role = Role.Button
            onClick { controller.openAgent(); true }
            onLongClick(longLabel) { controller.openTextInput(); true }
          }
          .onKeyEvent { event ->
            when (event.key) {
              Key.Enter, Key.NumPadEnter, Key.DirectionCenter, Key.Spacebar -> {
                if (event.type == KeyEventType.KeyUp && window.isWindowFocused) controller.openAgent()
                true
              }
              else -> false
            }
          }
          .focusable()
          .pointerInput(session, gestures, window.isWindowFocused) {
            if (!window.isWindowFocused) return@pointerInput
            awaitEachGesture {
              val down = awaitFirstDown()
              if (gestures?.systemStart == true || !window.isWindowFocused) return@awaitEachGesture
              press = true
              down.consume()
              controller.prepareVoiceHold()
              var review = false
              try {
                val tap = withTimeoutOrNull(SingleHomePress.HOLD_MS) {
                  while (true) {
                    val event = awaitPointerEvent()
                    val point = event.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull false
                    if (point.isConsumed || event.changes.size != 1 ||
                      (point.position - down.position).getDistance() > viewConfiguration.touchSlop) return@withTimeoutOrNull false
                    if (!point.pressed) {
                      point.consume()
                      return@withTimeoutOrNull true
                    }
                  }
                  @Suppress("UNREACHABLE_CODE") false
                }
                if (tap != null) {
                  if (tap && window.isWindowFocused) controller.openAgent()
                  return@awaitEachGesture
                }
                if (!window.isWindowFocused) return@awaitEachGesture
                recording = session.beginSingleHold() ?: return@awaitEachGesture
                while (true) {
                  val event = awaitPointerEvent()
                  val point = event.changes.firstOrNull { it.id == down.id } ?: break
                  if (event.changes.size != 1 || point.isConsumed || !window.isWindowFocused) break
                  cancelling = SingleHomePress.cancel(cancelling, (down.position.y - point.position.y) / density)
                  point.consume()
                  if (!point.pressed) {
                    review = !cancelling
                    break
                  }
                }
              } finally {
                session.endSingleHold(recording, review)
                recording = null
                cancelling = false
                press = false
              }
            }
          },
        contentAlignment = Alignment.Center,
      ) {
        val showWave = maxWidth >= 152.dp && recording == null
        CompositionLocalProvider(LocalLayoutDirection provides originalDirection) {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (showWave) Wave(ink)
            BasicText(label, style = TakuTheme.type.bodyLgMedium.copy(
              color = if (cancelling) ink.alert else ink.ink, lineHeight = 1.25.em,
            ), maxLines = 1, autoSize = TextAutoSize.StepBased(12.sp, 16.sp, .5.sp))
          }
        }
      }
      DockButton(if (zh) "留下的事" else "Saved items", false, ink, onKept)
    }
  }
}

/** The single Home gesture has a review step, so don't display the classic direct-send arcs. */
@Composable
internal fun BoxScope.SingleHomeAssistantLayer(scene: GraphicsLayer, controller: HomeController, dark: Boolean) {
  val session = controller.assistant
  val state by session.state.collectAsStateWithLifecycle()
  val token = session.gesture.id
  if (state.entry != EntryMode.Voice || !token.startsWith(SINGLE_HOLD)) {
    AssistantLayer(scene, controller)
    return
  }
  val ink = SingleHomeInk.of(dark)
  val zh = LocalConfiguration.current.locales[0].language == "zh"
  val voice by session.voice.state.collectAsStateWithLifecycle()
  val view = LocalView.current
  LaunchedEffect(voice.operationId, voice.receivingAudio) {
    if (voice.receivingAudio) view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
  }
  BackHandler { session.endSingleHold(token, false) }
  Box(Modifier.fillMaxSize().pointerInput(token) { awaitEachGesture { awaitFirstDown(false).consume() } }) {
    Column(Modifier.align(Alignment.BottomCenter)
      .padding(start = 16.dp, end = 16.dp, bottom = 102.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding())
      .fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(ink.surface).padding(20.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
      Wave(ink)
      val status = when {
        voice.startingHold -> if (zh) "正在准备…" else "Getting ready…"
        voice.error != null -> if (zh) "暂时无法使用麦克风" else "Microphone unavailable"
        else -> if (zh) "上滑取消，松手后核对文字" else "Slide up to cancel, release to review"
      }
      BasicText(voice.transcript.ifBlank { status }, style = TakuTheme.type.bodyLgMedium.copy(
        color = ink.ink, textAlign = TextAlign.Center), maxLines = 4, overflow = TextOverflow.Ellipsis)
    }
  }
}
