package org.agentos.agent.home.ui

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.text.format.DateFormat
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.agentos.agent.home.design.ButtonStyle
import org.agentos.agent.home.design.TakuButton
import org.agentos.agent.home.design.TakuSpacing
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.feed.FeedCard
import org.agentos.agent.home.feed.FeedOrigin
import org.agentos.agent.home.feed.FeedRepository
import org.agentos.agent.home.feed.FeedState
import org.agentos.agent.home.feed.preview

private enum class FeedEdit { Pin, Unpin, Remove, Restore }
private val feedShape = RoundedCornerShape(20.dp)
private val actionSize = Modifier.heightIn(min = 48.dp)
private val easeOut = Easing { fraction ->
  val t = 1f - fraction
  1f - t * t * t
}

/** The publisher owns a stable field ID. Legacy cards only supply display text. */
internal data class FeedMetric(val app: String, val label: String, val quantityId: String? = null) {
  fun direction(previous: FeedMetric?, from: String, to: String): Int {
    if (previous != this) return 0
    val a = scalar.matchEntire(from) ?: return 0
    val b = scalar.matchEntire(to) ?: return 0
    val unit = a.groupValues[2]
    if (unit != b.groupValues[2] || unit == "号") return 0
    if (quantityId == null && unit !in measuredUnits) return 0
    val before = a.groupValues[1].toDoubleOrNull()?.takeIf { it.isFinite() } ?: return 0
    val after = b.groupValues[1].toDoubleOrNull()?.takeIf { it.isFinite() } ?: return 0
    return when {
      after > before -> 1
      after < before -> -1
      else -> 0
    }
  }

  private companion object {
    // Legacy Feed compatibility. Keep aligned with src/minusone/feedMotion.ts.
    val measuredUnits = setOf("%", "℃", "°C", "°F", "kg", "km", "min", "ms", "秒", "分钟", "小时", "公里", "千米", "步")
    val scalar = Regex("""([+-]?[0-9]+(?:\.[0-9]+)?)\s*([^\s\d.,:/+\-]*)""")
  }
}

private class PreviousField(var text: String, var metric: FeedMetric?)

/** Only draw the new field. Never keep a second visible or accessible copy of replaced content. */
@Composable
private fun FeedText(text: String, style: TextStyle, modifier: Modifier = Modifier,
  maxLines: Int = Int.MAX_VALUE, metric: FeedMetric? = null) {
  val previous = remember { PreviousField(text, metric) }
  val entrance = remember(text, metric) {
    if (previous.text == text ||
      (Build.VERSION.SDK_INT >= 26 && !ValueAnimator.areAnimatorsEnabled())) null
    else Pair(metric?.direction(previous.metric, previous.text, text) ?: 0, Animatable(0f))
  }
  // Only committed values may determine the direction of the next transition.
  SideEffect { previous.text = text; previous.metric = metric }
  val animated = if (entrance == null) modifier else {
    val (direction, progress) = entrance
    LaunchedEffect(progress) {
      progress.animateTo(1f, tween(if (direction == 0) 160 else 180, easing = easeOut))
    }
    // Read animation progress during drawing only. Other fields never recompose for this tween.
    modifier.graphicsLayer {
      val remaining = 1f - progress.value
      alpha = 1f - remaining * (if (direction == 0) .5f else .55f)
      translationY = direction * 8.dp.toPx() * remaining
    }
  }
  BasicText(text, animated, style, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}

/** Native Home when the live surface isn't mounted. Home owns the wallpaper and AI entry. */
@Composable
fun NativeFeedPage(topInset: Dp, bottomInset: Dp) {
  val app = LocalContext.current.applicationContext
  val zh = LocalConfiguration.current.locales[0].language == "zh"
  var attempt by remember { mutableIntStateOf(0) }
  val feed = remember(app, attempt) {
    val retry = attempt > 0
    flow<FeedState> {
      val repo = FeedRepository.get(app)
      if (retry) repo.loadMore() else repo.ensureLoaded()
      emitAll(repo.state)
    }.flowOn(Dispatchers.IO).catch { emit(FeedState(error = "STATE_READ_FAILED")) }
  }
  val state by feed.collectAsStateWithLifecycle(FeedState(loading = true))
  val list = rememberLazyListState()
  val scope = rememberCoroutineScope()
  var busy by remember { mutableStateOf(false) }
  var failed by remember { mutableStateOf(false) }
  var removed by remember { mutableStateOf<String?>(null) }

  // These are Home's own four membership operations. Never execute a publisher's actions or UI.
  fun change(op: FeedEdit, id: String) {
    if (busy) return
    busy = true
    scope.launch {
      try {
        val changed = withContext(Dispatchers.IO) {
          val repo = FeedRepository.get(app)
          when (op) {
            FeedEdit.Pin -> repo.pin(id, FeedOrigin.GUI)
            FeedEdit.Unpin -> repo.unpin(id, FeedOrigin.GUI)
            FeedEdit.Remove -> repo.remove(id, FeedOrigin.GUI)
            FeedEdit.Restore -> repo.restore(id, FeedOrigin.GUI)
          }.optBoolean("changed")
        }
        failed = false
        if (op == FeedEdit.Remove && changed) removed = id
        if (op == FeedEdit.Restore) removed = null
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        failed = true
      } finally {
        busy = false
      }
      if (failed || op == FeedEdit.Remove) list.scrollToItem(0)
    }
  }

  // Keep the horizontal pager gesture and Home's bottom controls outside the feed's scroll area.
  LazyColumn(
    state = list,
    modifier = Modifier.fillMaxSize().padding(bottom = bottomInset),
    contentPadding = PaddingValues(start = TakuSpacing.gutter, end = TakuSpacing.gutter,
      top = topInset, bottom = TakuSpacing.lg),
    verticalArrangement = Arrangement.spacedBy(TakuSpacing.md),
  ) {
    item { FeedDate(app, zh) }
    val close = if (zh) "关闭" else "Close"
    removed?.let { id ->
      item {
        FeedNotice(if (zh) "已移除" else "Removed") {
          TakuButton(if (zh) "撤销" else "Undo", { change(FeedEdit.Restore, id) },
            actionSize, style = ButtonStyle.Primary, enabled = !busy)
          TakuButton(close, { removed = null }, actionSize, enabled = !busy)
        }
      }
    }
    if (failed) item {
      FeedNotice(if (zh) "未能更新这条动态" else "Couldn’t update this item") {
        TakuButton(close, { failed = false }, actionSize)
      }
    }
    // One keyed interval preserves the expanded row when its membership changes.
    // Removed and expired rows must disappear immediately, without an exit ghost.
    val pins = state.pins
    val cards = state.cards
    fun cardAt(i: Int) = if (i < pins.size) pins[i] else cards[i - pins.size]
    items(pins.size + cards.size, key = { cardAt(it).objectId }) { index ->
      FeedSummary(cardAt(index), index < pins.size, zh, !busy, ::change,
        Modifier.animateItem(fadeInSpec = null, placementSpec = tween(240, easing = easeOut), fadeOutSpec = null))
    }
    val notice = when {
      state.error != null -> if (zh) "暂时无法载入动态" else "Updates unavailable"
      state.loading -> if (zh) "正在载入动态…" else "Loading updates…"
      state.emptyState != null && removed == null -> if (zh) "暂无新动态" else "No new updates"
      else -> null
    }
    if (notice != null) item {
      FeedNotice(notice, muted = true) {
        if (state.error != null) TakuButton(if (zh) "重试" else "Retry", { attempt++ }, actionSize, enabled = !busy)
      }
    }
  }
}

@Composable
private fun FeedNotice(message: String, muted: Boolean = false, actions: @Composable () -> Unit) {
  val colors = TakuTheme.colors
  Row(Modifier.fillMaxWidth().background(colors.surfaceCard, feedShape).padding(TakuSpacing.lg),
    horizontalArrangement = Arrangement.spacedBy(TakuSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
    BasicText(message, style = TakuTheme.type.bodyLg.copy(color = if (muted) colors.textTertiary else colors.textPrimary),
      modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite })
    actions()
  }
}

@Composable
private fun FeedDate(context: Context, zh: Boolean) {
  fun date() = if (zh) SimpleDateFormat("EEEE M月d日", Locale.SIMPLIFIED_CHINESE).format(Date())
    else SimpleDateFormat("EEE, MMM d", Locale.US).format(Date())
  var today by remember(zh) { mutableStateOf(date()) }
  var battery by remember { mutableStateOf<Int?>(null) }
  DisposableEffect(context, zh) {
    val receiver = object : BroadcastReceiver() {
      override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BATTERY_CHANGED) {
          today = date()
          return
        }
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        battery = if (scale > 0 && level in 0..scale) Math.round(level * 100.0 / scale).toInt() else null
      }
    }
    val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED).apply {
      addAction(Intent.ACTION_DATE_CHANGED)
      addAction(Intent.ACTION_TIME_CHANGED)
      addAction(Intent.ACTION_TIMEZONE_CHANGED)
    }
    ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    onDispose { context.unregisterReceiver(receiver) }
  }
  Row(Modifier.fillMaxWidth().padding(bottom = TakuSpacing.xs), horizontalArrangement = Arrangement.spacedBy(TakuSpacing.sm),
    verticalAlignment = Alignment.CenterVertically) {
    FeedText(today, style = TakuTheme.type.headingXl, modifier = Modifier.weight(1f).semantics { heading() })
    battery?.let { percent ->
      val colors = TakuTheme.colors
      val label = if (zh) "电量 $percent%" else "Battery $percent%"
      Row(Modifier.background(colors.surfaceCard, RoundedCornerShape(50))
        .padding(horizontal = 14.dp, vertical = 10.dp).clearAndSetSemantics { contentDescription = label },
        horizontalArrangement = Arrangement.spacedBy(TakuSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(20.dp, 12.dp).border(1.4.dp, colors.textSecondary, RoundedCornerShape(3.dp)).padding(2.dp)) {
          Box(Modifier.fillMaxHeight().fillMaxWidth(percent / 100f).background(colors.surfaceInverse, RoundedCornerShape(1.dp)))
        }
        FeedText("$percent%", style = TakuTheme.type.bodyMdMedium, metric = FeedMetric("system", "battery"))
      }
    }
  }
}

@Composable
private fun FeedSummary(card: FeedCard, pinned: Boolean, zh: Boolean, enabled: Boolean,
  change: (FeedEdit, String) -> Unit, modifier: Modifier) {
  var expanded by rememberSaveable(card.objectId) { mutableStateOf(false) }
  val type = TakuTheme.type
  val color = TakuTheme.colors
  val app = card.app.preview(200).trim()
  val label = card.pin.label.trim()
  val summary = card.summary.preview(200).trim().ifEmpty { label }
  val value = card.pin.value.orEmpty().trim()
  val title = if (pinned && label.isNotEmpty()) label else summary
  val subtitle = listOf(summary, card.pin.detail.orEmpty().trim(), if (expanded) label else "")
    .distinct().filter { it.isNotEmpty() && it != title && it != value }.joinToString(" · ")
  val source = if (pinned) (if (zh) "已置顶" else "Pinned") + " · " + app else app
  val open = if (zh) "展开" else "Expand"
  val close = if (zh) "收起" else "Collapse"
  val angle = animateFloatAsState(if (expanded) 180f else 0f, tween(180, easing = easeOut), label = "Feed disclosure")
  // A moving, expanded row passes over its neighbours. Keep their text out of its backdrop.
  Column(modifier.zIndex(if (expanded) 2f else if (pinned) 1f else 0f)
    .fillMaxWidth().clip(feedShape).background(color.surfaceCard.copy(alpha = 1f))
    .animateContentSize(tween(180, easing = easeOut))) {
    Column(Modifier.fillMaxWidth()
      .clickable(role = Role.Button, onClickLabel = if (expanded) close else open) { expanded = !expanded }
      .semantics { stateDescription = if (zh) { if (expanded) "已展开" else "已收起" } else { if (expanded) "Expanded" else "Collapsed" } }
      .padding(TakuSpacing.lg), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TakuSpacing.sm),
        verticalAlignment = Alignment.CenterVertically) {
        FeedText(source, style = type.bodySmMedium.copy(color = color.textTertiary),
          modifier = Modifier.weight(1f), maxLines = 1)
        if (card.createdAt in 1L..8_640_000_000_000_000L) {
          FeedText(DateFormat.format("HH:mm", card.createdAt).toString(), style = type.bodySm.copy(color = color.textTertiary))
        }
        Canvas(Modifier.size(16.dp).graphicsLayer { rotationZ = angle.value }) {
          val edge = 6.dp.toPx()
          val tip = Offset(center.x, size.height - edge)
          for (x in listOf(4.dp.toPx(), 12.dp.toPx())) {
            drawLine(color.textTertiary, Offset(x, edge), tip, 1.5.dp.toPx(), StrokeCap.Round)
          }
        }
      }
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TakuSpacing.sm),
        verticalAlignment = Alignment.CenterVertically) {
        FeedText(title, style = type.bodyXlMedium, modifier = Modifier.weight(1f),
          maxLines = if (expanded) Int.MAX_VALUE else 3)
        if (value.isNotEmpty() && value != title) FeedText(value, style = type.bodyLgMedium,
          modifier = Modifier.widthIn(max = 120.dp), maxLines = if (expanded) Int.MAX_VALUE else 1,
          metric = FeedMetric(app, card.pin.quantityId ?: label.ifEmpty { summary }, card.pin.quantityId))
      }
      if (subtitle.isNotEmpty()) FeedText(subtitle, style = type.bodyMd.copy(color = color.textTertiary),
        maxLines = if (expanded) Int.MAX_VALUE else 2)
    }
    if (expanded) Row(Modifier.fillMaxWidth().padding(start = TakuSpacing.lg, end = TakuSpacing.lg, bottom = TakuSpacing.lg),
      horizontalArrangement = Arrangement.spacedBy(TakuSpacing.sm)) {
      val pin = if (zh) "置顶" else "Pin"
      val unpin = if (zh) "取消置顶" else "Unpin"
      TakuButton(if (pinned) unpin else pin, { change(if (pinned) FeedEdit.Unpin else FeedEdit.Pin, card.id) },
        actionSize, style = ButtonStyle.Primary, enabled = enabled)
      TakuButton(if (zh) "移除" else "Remove", { change(FeedEdit.Remove, card.id) }, actionSize, enabled = enabled)
    }
  }
}
