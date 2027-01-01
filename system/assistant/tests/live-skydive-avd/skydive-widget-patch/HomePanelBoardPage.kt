package org.agentos.agent.home.panels

import android.annotation.SuppressLint
import android.content.Intent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.compose.ui.viewinterop.AndroidView
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import org.agentos.agent.live.skydive.OnDeviceWidgetEngine
import org.agentos.agent.live.skydive.PinnedWidgetAsset
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.agentos.agent.home.design.Backdrop
import org.agentos.agent.home.design.ButtonSize
import org.agentos.agent.home.design.ButtonStyle
import org.agentos.agent.home.design.GlassSurface
import org.agentos.agent.home.design.PixelGlyph
import org.agentos.agent.home.design.TakuButton
import org.agentos.agent.home.design.TakuIcon
import org.agentos.agent.home.design.TakuIcons
import org.agentos.agent.home.design.TakuRadius
import org.agentos.agent.home.design.TakuSize
import org.agentos.agent.home.design.TakuSpacing
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.ui.HomeController
import org.agentos.agent.live.skydive.SkydiveWidgetBridge
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

// Taku Panel Delivery (2026-12-22) semantic palette tokens.
private object PanelTokens {
  val brand = Color(0xFFFF5A1F)          // --accents-brand / --status-low
  val positive = Color(0xFF64CE74)       // --status-positive
  val positiveFill = Color(0x3D64CE74)   // --fills-proactive (24%)
  val solidInk = Color(0xFF1B1B1B)       // --labels-solid
  val tickInactiveLight = Color(0x1F000000)
  val tickInactiveDark = Color(0x24FFFFFF)

  // 135-deg specular glass rim from Glass/Light (glass.css).
  fun specularRim(isDark: Boolean): Brush = if (isDark) {
    Brush.linearGradient(
      0f to Color(0x38FFFFFF),
      0.28f to Color(0x0AFFFFFF),
      0.72f to Color(0x0AFFFFFF),
      1f to Color(0x38FFFFFF),
    )
  } else {
    Brush.linearGradient(
      0f to Color(0x80FFFFFF),
      0.28f to Color(0x14FFFFFF),
      0.72f to Color(0x14FFFFFF),
      1f to Color(0x80FFFFFF),
    )
  }
}

/**
 * Desktop Panels board aligned with Taku Panel Delivery (Feed & Panel Components):
 * - 40dp Feed header row with live count pill
 * - 64dp horizontal Glass Pill Rail with 40dp DotMatrix glyphs & quick value readouts
 * - 24dp GlassSurface cards with 1dp specular rim, RangeScale tick sliders, inset metric tiles,
 *   and 40dp pill ActionRow controls
 * - Unified GlassSurface conversation panels underneath.
 */
@Composable
fun HomePanelBoardPage(
  controller: HomeController,
  backdrop: Backdrop? = null,
  topInset: Dp,
  bottomInset: Dp,
  modifier: Modifier = Modifier,
) {
  val context = controller.context
  val scope = rememberCoroutineScope()
  val pinned by controller.pinnedWidgets.widgets.collectAsStateWithLifecycle()
  val directory by controller.panelDirectory.state.collectAsStateWithLifecycle()
  val scroll = rememberScrollState()
  var busyOpenId by remember { mutableStateOf<String?>(null) }
  val colors = TakuTheme.colors
  val rim = remember(colors.isDark) { PanelTokens.specularRim(colors.isDark) }

  fun reopenWidget(widget: PinnedWidget) {
    if (busyOpenId != null) return
    busyOpenId = widget.id
    scope.launch {
      try {
        SkydiveWidgetBridge.reopenPinned(context, widget)
        Toast.makeText(context, "已弹出浮窗：${widget.title}", Toast.LENGTH_SHORT).show()
      } catch (e: Exception) {
        Toast.makeText(context, "暂时无法弹出浮窗：${e.message ?: "桥接未连接"}", Toast.LENGTH_SHORT).show()
      } finally {
        busyOpenId = null
      }
    }
  }

  fun hydrateWidgetInline(widget: PinnedWidget) {
    if (busyOpenId != null) return
    busyOpenId = widget.id
    scope.launch {
      try {
        OnDeviceWidgetEngine.hydratePinnedAsset(context, widget)
      } catch (e: Exception) {
        Toast.makeText(context, "渲染失败：${e.message ?: "请检查网络或配置"}", Toast.LENGTH_SHORT).show()
      } finally {
        busyOpenId = null
      }
    }
  }

  fun openConversationPanel(entry: PanelDirectory.Entry) {
    scope.launch {
      val threadId = withContext(Dispatchers.IO) {
        runCatching {
          val res = context.contentResolver.call(
            android.net.Uri.parse("content://org.agentos.assistant.open-access"),
            "panels/get",
            JSONObject().put("panelId", entry.panelId).toString(),
            null,
          )
          val raw = res?.getString("result") ?: return@runCatching null
          val env = JSONObject(raw)
          if (!env.optBoolean("ok")) return@runCatching null
          env.optJSONObject("result")?.optJSONObject("panel")?.optString("originThreadId")?.takeIf { it.isNotBlank() }
        }.getOrNull()
      }
      if (threadId != null) {
        runCatching {
          context.startActivity(
            Intent().setClassName(context.packageName, "org.agentos.agent.MainActivity")
              .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
              .putExtra("threadId", threadId),
          )
        }.onFailure {
          Toast.makeText(context, "暂时无法打开原会话", Toast.LENGTH_SHORT).show()
        }
      } else {
        Toast.makeText(context, "原会话暂不可用", Toast.LENGTH_SHORT).show()
      }
    }
  }

  Column(
    modifier = modifier
      .fillMaxSize()
      .verticalScroll(scroll)
      .padding(top = topInset, bottom = bottomInset),
    verticalArrangement = Arrangement.spacedBy(TakuSpacing.lg),
  ) {
    // 40dp Feed header row (MobileFeed .dateRow)
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = TakuSpacing.gutter)
        .height(40.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      BasicText(
        text = "Panels",
        style = TakuTheme.type.heading2xl.copy(color = colors.textPrimary, fontSize = 28.sp),
        modifier = Modifier.semantics { heading() },
      )
      val total = pinned.size + directory.entries.size
      if (total > 0) {
        GlassSurface(
          backdrop = backdrop,
          shape = CircleShape,
          fill = colors.surfaceRaised,
          modifier = Modifier.border(1.dp, rim, CircleShape),
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            Box(
              modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(if (pinned.isNotEmpty()) PanelTokens.positive else colors.textTertiary),
            )
            BasicText(
              text = "$total 项已固定",
              style = TakuTheme.type.bodySmMedium.copy(color = colors.textSecondary, fontSize = 12.sp),
            )
          }
        }
      }
    }

    // 64dp horizontal Glass Pill Rail (MobileFeed .rail: 16dp side insets, 8dp gap, 40dp DotMatrix artwork)
    if (pinned.isNotEmpty() || directory.entries.isNotEmpty()) {
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .horizontalScroll(rememberScrollState())
          .padding(horizontal = TakuSpacing.gutter),
        horizontalArrangement = Arrangement.spacedBy(TakuSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        for (widget in pinned) key("pill:${widget.id}") {
          PanelRailPill(
            backdrop = backdrop,
            rim = rim,
            glyph = inferGlyph(widget.title),
            iconMatrix = widget.iconMatrix,
            label = widget.title,
            value = widget.p?.let { formatNumber(it) },
            unit = inferUnit(widget),
            active = busyOpenId == widget.id,
            onClick = { reopenWidget(widget) },
          )
        }
        for (entry in directory.entries) key("dirpill:${entry.panelId}") {
          PanelRailPill(
            backdrop = backdrop,
            rim = rim,
            glyph = inferGlyph(entry.title.ifBlank { "chat" }),
            label = entry.title.ifBlank { "会话面板" },
            value = null,
            unit = null,
            active = false,
            onClick = { openConversationPanel(entry) },
          )
        }
      }
    }

    // Main 380dp-grid card stack (16dp side gutters, 16dp vertical spacing)
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = TakuSpacing.gutter),
      verticalArrangement = Arrangement.spacedBy(TakuSpacing.lg),
    ) {
      if (pinned.isEmpty() && directory.entries.isEmpty()) {
        EmptyPanelsCard(backdrop = backdrop, rim = rim)
      }

      for (widget in pinned) key(widget.id) {
        PinnedWidgetCard(
          context = context,
          widget = widget,
          backdrop = backdrop,
          rim = rim,
          opening = busyOpenId == widget.id,
          onValueCommit = { next -> controller.pinnedWidgets.updateValue(widget.id, next) },
          onOpen = { reopenWidget(widget) },
          onHydrateInline = { hydrateWidgetInline(widget) },
          onUnpin = {
            controller.pinnedWidgets.unpin(widget.id)
            PinnedWidgetAssetStore.get(context).delete(widget.id)
            Toast.makeText(context, "已移除 ${widget.title}", Toast.LENGTH_SHORT).show()
          },
        )
      }

      if (directory.entries.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(TakuSpacing.md)) {
          Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            BasicText(
              text = "会话面板",
              style = TakuTheme.type.bodyMdMedium.copy(color = colors.textTertiary, fontSize = 13.sp),
              modifier = Modifier.semantics { heading() },
            )
            BasicText(
              text = "${directory.entries.size}",
              style = TakuTheme.type.bodySmMedium.copy(color = colors.textPlaceholder, fontSize = 12.sp),
            )
          }
          for (entry in directory.entries) key("dir:${entry.panelId}") {
            DirectoryPanelCard(
              entry = entry,
              backdrop = backdrop,
              rim = rim,
              onClick = { openConversationPanel(entry) },
            )
          }
        }
      }
    }
  }
}

@Composable
private fun PanelRailPill(
  backdrop: Backdrop?,
  rim: Brush,
  glyph: String,
  iconMatrix: String? = null,
  label: String,
  value: String?,
  unit: String?,
  active: Boolean,
  onClick: () -> Unit,
) {
  val colors = TakuTheme.colors
  GlassSurface(
    backdrop = backdrop,
    shape = CircleShape,
    fill = colors.surfaceCard,
    modifier = Modifier
      .height(TakuSize.pill)
      .shadow(elevation = 6.dp, shape = CircleShape, ambientColor = colors.shadowBadge, spotColor = colors.shadowBadge)
      .border(1.dp, rim, CircleShape)
      .clickable(onClick = onClick),
  ) {
    Row(
      modifier = Modifier.padding(horizontal = TakuSpacing.md, vertical = TakuSpacing.md),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(TakuSpacing.sm),
    ) {
      // 40dp DotMatrix artwork container (Panel Delivery global rule: 40px frame, crisp circular dots)
      Box(
        modifier = Modifier
          .size(40.dp)
          .clip(CircleShape)
          .background(if (active) PanelTokens.brand.copy(alpha = 0.14f) else colors.fillSubtle),
        contentAlignment = Alignment.Center,
      ) {
        WidgetDotGlyph(
          iconMatrix = iconMatrix,
          fallbackGlyph = glyph,
          size = 28.dp,
          fallbackColor = if (active) PanelTokens.brand else colors.icon,
          inkColor = if (active) PanelTokens.brand else if (colors.isDark) colors.icon else PanelTokens.solidInk,
        )
      }
      BasicText(
        text = label,
        style = TakuTheme.type.bodyLg.copy(color = colors.textSecondary, fontSize = 15.sp),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      if (!value.isNullOrBlank()) {
        Row(
          verticalAlignment = Alignment.Bottom,
          horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
          BasicText(
            text = value,
            style = TakuTheme.type.headingXl.copy(color = colors.textPrimary, fontSize = 22.sp),
            maxLines = 1,
          )
          if (!unit.isNullOrBlank()) {
            BasicText(
              text = unit,
              style = TakuTheme.type.bodyMd.copy(color = colors.textTertiary, fontSize = 13.sp),
              modifier = Modifier.padding(bottom = 1.dp),
              maxLines = 1,
            )
          }
        }
      }
    }
  }
}

@Composable
private fun EmptyPanelsCard(backdrop: Backdrop?, rim: Brush) {
  val colors = TakuTheme.colors
  val shape = RoundedCornerShape(TakuRadius.card)
  GlassSurface(
    backdrop = backdrop,
    shape = shape,
    fill = colors.surfaceCard,
    modifier = Modifier
      .fillMaxWidth()
      .shadow(elevation = 8.dp, shape = shape, ambientColor = colors.shadowBadge, spotColor = colors.shadowBadge)
      .border(1.dp, rim, shape),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 20.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
      Box(
        modifier = Modifier
          .size(44.dp)
          .clip(CircleShape)
          .background(colors.fillSubtle),
        contentAlignment = Alignment.Center,
      ) {
        PixelGlyph(glyph = "pin", size = 30.dp, color = colors.textSecondary)
      }
      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        BasicText(
          text = "暂无固定卡片",
          style = TakuTheme.type.bodyLgMedium.copy(color = colors.textPrimary, fontSize = 16.sp),
        )
        BasicText(
          text = "点击悬浮工具卡右上角图钉即可固定到这里随时调节",
          style = TakuTheme.type.bodyMd.copy(color = colors.textTertiary, fontSize = 13.sp, lineHeight = 19.sp),
        )
      }
    }
  }
}

@Composable
private fun PinnedWidgetCard(
  context: android.content.Context,
  widget: PinnedWidget,
  backdrop: Backdrop?,
  rim: Brush,
  opening: Boolean,
  onValueCommit: (Double) -> Unit,
  onOpen: () -> Unit,
  onHydrateInline: () -> Unit,
  onUnpin: () -> Unit,
) {
  val colors = TakuTheme.colors
  val htmlAsset by produceState<PinnedWidgetAsset?>(
    initialValue = null,
    key1 = widget.id,
    key2 = widget.updatedAt,
    key3 = widget.turn,
  ) {
    value = withContext(Dispatchers.IO) { PinnedWidgetAssetStore.get(context).load(widget.id) }
  }
  val hasLiveHtml = htmlAsset != null && htmlAsset!!.html.isNotBlank()
  var sliderValue by remember(widget.id, widget.p) {
    mutableDoubleStateOf(widget.p ?: ((widget.scrubMin + widget.scrubMax) / 2.0))
  }
  val hasSlider = !hasLiveHtml && widget.p != null && widget.scrubMax > widget.scrubMin
  val shape = RoundedCornerShape(TakuRadius.card)
  val unit = remember(widget) { inferUnit(widget) }

  // Filter raw texts cleanly, merge split number+unit pairs (e.g. "270" + "ml" -> "270 ml"),
  // and extract structured (label, value) metric tiles.
  val minStr = formatNumber(widget.scrubMin)
  val maxStr = formatNumber(widget.scrubMax)
  val curStr = formatNumber(widget.p)
  val filtered = remember(widget.texts, widget.title, widget.scrubLabel, widget.p, widget.scrubMin, widget.scrubMax) {
    val cleanTitle = cleanCopy(widget.title)
    val cleanScrub = cleanCopy(widget.scrubLabel)
    var droppedScrubLabel = false
    var droppedCurValue = false
    mergeAdjacentUnits(
      widget.texts
        .map { cleanCopy(it) }
        .filter { token ->
          when {
            token.isBlank() || token == cleanTitle || token == minStr || token == maxStr -> false
            token == "HTML5 互动工具" -> false
            !droppedScrubLabel && cleanScrub.isNotBlank() && token == cleanScrub -> {
              droppedScrubLabel = true
              false
            }
            !droppedCurValue && curStr.isNotBlank() && token == curStr -> {
              droppedCurValue = true
              false
            }
            else -> true
          }
        },
    ).distinct()
  }
  val summary = filtered.firstOrNull()
  val remaining = remember(filtered, summary) { filtered.drop(if (summary != null) 1 else 0).take(8) }
  val metricPairs = remember(remaining) { extractMetricPairs(remaining) }

  GlassSurface(
    backdrop = backdrop,
    shape = shape,
    fill = colors.surfaceCard,
    modifier = Modifier
      .fillMaxWidth()
      .shadow(elevation = 8.dp, shape = shape, ambientColor = colors.shadowBadge, spotColor = colors.shadowBadge)
      .border(1.dp, rim, shape),
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(
          start = if (hasLiveHtml) 6.dp else 14.dp,
          end = if (hasLiveHtml) 6.dp else 14.dp,
          top = 12.dp,
          bottom = if (hasLiveHtml) 8.dp else 14.dp,
        ),
      verticalArrangement = Arrangement.spacedBy(if (hasLiveHtml) 4.dp else 12.dp),
    ) {
      // Compact Card Header: 36dp DotMatrix badge + title left, timestamp + subtle pop-out & remove icons right.
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = if (hasLiveHtml) 10.dp else 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(10.dp),
          modifier = Modifier.weight(1f),
        ) {
          Box(
            modifier = Modifier
              .size(36.dp)
              .clip(CircleShape)
              .background(if (opening) PanelTokens.brand.copy(alpha = 0.14f) else colors.fillSubtle),
            contentAlignment = Alignment.Center,
          ) {
            WidgetDotGlyph(
              iconMatrix = htmlAsset?.iconMatrix ?: widget.iconMatrix,
              fallbackGlyph = inferGlyph(widget.title),
              size = 24.dp,
              fallbackColor = if (opening) PanelTokens.brand else colors.icon,
              inkColor = if (opening) PanelTokens.brand else if (colors.isDark) colors.icon else PanelTokens.solidInk,
            )
          }
          BasicText(
            text = widget.title,
            style = TakuTheme.type.bodyLgMedium.copy(color = colors.textPrimary, fontSize = 15.sp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          BasicText(
            text = formatRelativeTime(widget.updatedAt),
            style = TakuTheme.type.bodySm.copy(color = colors.textTertiary, fontSize = 11.sp),
            maxLines = 1,
          )
          Box(
            modifier = Modifier
              .clip(CircleShape)
              .background(colors.fillSubtle)
              .clickable(enabled = !opening, onClick = onOpen)
              .padding(horizontal = 8.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center,
          ) {
            BasicText(
              text = if (opening) "…" else "浮窗",
              style = TakuTheme.type.bodySmMedium.copy(color = colors.textSecondary, fontSize = 11.sp),
              maxLines = 1,
            )
          }
          Box(
            modifier = Modifier
              .size(26.dp)
              .clip(CircleShape)
              .background(colors.fillSubtle)
              .clickable(onClick = onUnpin),
            contentAlignment = Alignment.Center,
          ) {
            BasicText(
              text = "×",
              style = TakuTheme.type.bodyMdMedium.copy(color = colors.textTertiary, fontSize = 15.sp),
              maxLines = 1,
            )
          }
        }
      }

      if (hasLiveHtml) {
        // Directly render the interactive offline HTML5 widget inline inside the Panel card!
        InlineHtmlWidgetBody(
          asset = htmlAsset!!,
          modifier = Modifier.fillMaxWidth(),
        )
      } else if (hasSlider) {
        Row(
          modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
          verticalAlignment = Alignment.Bottom,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Row(
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
          ) {
            BasicText(
              text = formatNumber(sliderValue),
              style = TakuTheme.type.heading4xl.copy(
                color = colors.textPrimary,
                fontSize = 40.sp,
                lineHeight = 44.sp,
              ),
              maxLines = 1,
            )
            if (!unit.isNullOrBlank()) {
              BasicText(
                text = unit,
                style = TakuTheme.type.bodyLg.copy(color = colors.textTertiary, fontSize = 15.sp),
                modifier = Modifier.padding(bottom = 4.dp),
                maxLines = 1,
              )
            }
          }
          Column(
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.weight(1f).padding(start = 12.dp, bottom = 3.dp),
          ) {
            if (!summary.isNullOrBlank()) {
              BasicText(
                text = summary,
                style = TakuTheme.type.bodyMdMedium.copy(color = colors.textPrimary, fontSize = 14.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
            if (widget.scrubLabel.isNotBlank()) {
              BasicText(
                text = widget.scrubLabel,
                style = TakuTheme.type.bodySm.copy(color = colors.textTertiary, fontSize = 12.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
          }
        }

        // Zile RangeScale tick slider with #FF5A1F brand marker
        TakuRangeSlider(
          value = sliderValue,
          min = widget.scrubMin,
          max = widget.scrubMax,
          step = widget.scrubStep,
          onValueChange = { sliderValue = it },
          onValueCommitted = onValueCommit,
        )

        if (metricPairs != null) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(TakuSpacing.sm),
          ) {
            for ((idx, pair) in metricPairs.withIndex()) {
              val highlight = idx == metricPairs.lastIndex && metricPairs.size >= 2
              Column(
                modifier = Modifier
                  .weight(1f)
                  .clip(RoundedCornerShape(TakuRadius.lg))
                  .background(if (highlight) PanelTokens.positiveFill else colors.fillPlaceholder)
                  .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
              ) {
                BasicText(
                  text = pair.first,
                  style = TakuTheme.type.bodySm.copy(color = colors.textTertiary, fontSize = 12.sp),
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
                BasicText(
                  text = pair.second,
                  style = TakuTheme.type.headingLg.copy(
                    color = colors.textPrimary,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Medium,
                  ),
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
              }
            }
          }
        }
      } else {
        // Legacy pinned card without cached HTML snapshot yet: show concise summary + one-tap inline hydration.
        val desc = summary?.takeIf { it.isNotBlank() }
          ?: widget.request.trim().take(80).takeIf { it.isNotBlank() }
        if (!desc.isNullOrBlank()) {
          BasicText(
            text = desc,
            style = TakuTheme.type.bodyMd.copy(
              color = colors.textSecondary,
              fontSize = 13.sp,
              lineHeight = 19.sp,
            ),
            modifier = Modifier.padding(horizontal = 2.dp),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
        }
        TakuButton(
          label = if (opening) "正在渲染卡片…" else "加载交互卡片",
          onClick = onHydrateInline,
          style = ButtonStyle.Primary,
          size = ButtonSize.Large,
          icon = TakuIcons.Sparkle,
          enabled = !opening,
          modifier = Modifier.fillMaxWidth(),
        )
      }
    }
  }
}

private const val PANEL_INLINE_BASE_URL = "https://livefloat.local/"
private const val PANEL_INLINE_HEAD =
  "<style id=\"__lf_panel_css\">" +
    "[data-slot]:not([data-slot-state=\"ready\"]):not([data-slot-state=\"missing\"]){" +
    "background:rgba(0,0,0,0.06);animation:__lfSlotPulse 1.15s ease-in-out infinite;}" +
    "img[data-slot]:not([data-slot-state=\"ready\"]):not([data-slot-state=\"missing\"]){" +
    "content:url(\"data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7\");" +
    "object-fit:cover;color:transparent;}" +
    "[data-slot][data-slot-state=\"ready\"]{animation:none;background:transparent;}" +
    "img[data-slot][data-slot-state=\"missing\"]{animation:none;display:none !important;}" +
    "[data-slot][data-slot-state=\"missing\"]:empty{animation:none;display:none !important;}" +
    "input,textarea,[contenteditable]{user-select:text !important;-webkit-user-select:text !important;touch-action:manipulation;}" +
    "@keyframes __lfSlotPulse{0%,100%{opacity:0.5}50%{opacity:0.95}}" +
    "</style>" +
    "<script id=\"__lf_panel_js\">" +
    "(function(){" +
    "if(window.__liveFloatPatchImages)return;" +
    "window.__liveFloatSlotImages=window.__liveFloatSlotImages||{};" +
    "function esc(s){return (window.CSS&&CSS.escape)?CSS.escape(s):String(s).replace(/[\"\\\\]/g,'\\\\$&');}" +
    "function reportHeight(){try{var b=document.body,d=document.documentElement;" +
    "var h=Math.max(b?b.scrollHeight:0,d?d.scrollHeight:0);" +
    "if(h>0&&window.LiveFloat&&window.LiveFloat.ready)window.LiveFloat.ready(Math.ceil(h));}catch(e){}}" +
    "window.__liveFloatPatchImages=function(raw){try{" +
    "var p=typeof raw==='string'?JSON.parse(raw):raw;if(!p)return;" +
    "var imgs=p.images||{};var miss=Array.isArray(p.missing)?p.missing:[];" +
    "Object.keys(imgs).forEach(function(id){" +
    "var uri=imgs[id];if(typeof uri!=='string'||uri.indexOf('data:image/')!==0)return;" +
    "window.__liveFloatSlotImages[id]=uri;" +
    "document.querySelectorAll('[data-slot=\"'+esc(id)+'\"]').forEach(function(el){" +
    "if(el.tagName==='IMG'){el.src=uri;el.setAttribute('data-slot-state','ready');}" +
    "else{el.style.backgroundImage='url(\"'+uri+'\")';el.style.backgroundSize='cover';el.style.backgroundPosition='center';el.setAttribute('data-slot-state','ready');}" +
    "});});" +
    "miss.forEach(function(id){if(window.__liveFloatSlotImages[id])return;" +
    "document.querySelectorAll('[data-slot=\"'+esc(id)+'\"]').forEach(function(el){" +
    "if(el.getAttribute('data-slot-state')!=='ready')el.setAttribute('data-slot-state','missing');});});" +
    "requestAnimationFrame(reportHeight);setTimeout(reportHeight,200);" +
    "}catch(e){}};" +
    "document.addEventListener('pointerdown',function(e){" +
    "var t=e.target;var drag=!!(t&&t.closest&&t.closest('canvas,input[type=\"range\"]'));" +
    "if(window.LiveFloat&&window.LiveFloat.setDragging)window.LiveFloat.setDragging(drag);" +
    "},true);" +
    "function endDrag(){if(window.LiveFloat&&window.LiveFloat.setDragging)window.LiveFloat.setDragging(false);}" +
    "document.addEventListener('pointerup',endDrag,true);" +
    "document.addEventListener('pointercancel',endDrag,true);" +
    "window.addEventListener('load',function(){" +
    "setTimeout(function(){try{window.dispatchEvent(new Event('resize'));}catch(_){}reportHeight();},60);" +
    "if(window.ResizeObserver&&document.body){new ResizeObserver(function(){reportHeight();}).observe(document.body);}" +
    "});" +
    "})();</script>"

private fun prepareInlinePanelHtml(rawHtml: String): String {
  val lower = rawHtml.lowercase(Locale.ROOT)
  val inject = buildString {
    if (!lower.contains("name=\"viewport\"") && !lower.contains("name='viewport'")) {
      append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no\">")
    }
    if (!lower.contains("<meta charset")) append("<meta charset=\"utf-8\">")
    if (!rawHtml.contains("__liveFloatPatchImages")) append(PANEL_INLINE_HEAD)
  }
  if (inject.isEmpty()) return rawHtml
  val headEnd = lower.indexOf("</head>")
  if (headEnd >= 0) return rawHtml.substring(0, headEnd) + inject + rawHtml.substring(headEnd)
  val htmlOpen = lower.indexOf("<html")
  if (htmlOpen >= 0) {
    val gt = rawHtml.indexOf('>', htmlOpen)
    if (gt >= 0) return rawHtml.substring(0, gt + 1) + "<head>" + inject + "</head>" + rawHtml.substring(gt + 1)
  }
  return "<!DOCTYPE html><html><head>$inject<style>html,body{background:transparent;margin:0;padding:0;}</style></head><body>$rawHtml</body></html>"
}

/**
 * Embedded transparent WebView that plays nicely inside the scrollable Panels board:
 * horizontal drags (sliders) and canvas touches claim pointer ownership, while ordinary vertical
 * swipes pass through to scroll the Panels column smoothly.
 */
private class InlinePanelWebView(context: android.content.Context) : WebView(context) {
  @Volatile var interactiveDrag = false
  private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
  private var downX = 0f
  private var downY = 0f

  override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
    when (ev.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        downX = ev.x
        downY = ev.y
        if (interactiveDrag) parent?.requestDisallowInterceptTouchEvent(true)
      }
      MotionEvent.ACTION_MOVE -> {
        val dx = abs(ev.x - downX)
        val dy = abs(ev.y - downY)
        if (interactiveDrag || (dx > touchSlop && dx > dy)) {
          parent?.requestDisallowInterceptTouchEvent(true)
        }
      }
      MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
        interactiveDrag = false
        parent?.requestDisallowInterceptTouchEvent(false)
      }
    }
    return super.dispatchTouchEvent(ev)
  }
}

@SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
@Composable
private fun InlineHtmlWidgetBody(
  asset: PinnedWidgetAsset,
  modifier: Modifier = Modifier,
) {
  var heightDp by remember(asset.id) { mutableFloatStateOf(220f) }
  val contentKey = remember(asset.id, asset.updatedAt, asset.turn, asset.html, asset.slotImages) {
    "${asset.id}:${asset.updatedAt}:${asset.turn}:${asset.html.hashCode()}:${asset.slotImages?.images?.size ?: 0}"
  }
  val preparedHtml = remember(contentKey) { prepareInlinePanelHtml(asset.html) }
  val slotImagesJson = remember(contentKey) { asset.slotImages?.toJsonString() }

  AndroidView(
    modifier = modifier
      .height(heightDp.coerceIn(110f, 460f).dp)
      .clip(RoundedCornerShape(16.dp)),
    factory = { ctx ->
      InlinePanelWebView(ctx).apply {
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        setLayerType(View.LAYER_TYPE_HARDWARE, null)
        overScrollMode = View.OVER_SCROLL_NEVER
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        isClickable = true
        isFocusable = true
        isFocusableInTouchMode = true
        settings.apply {
          javaScriptEnabled = true
          domStorageEnabled = true
          allowFileAccess = false
          allowContentAccess = false
          blockNetworkLoads = true
          cacheMode = WebSettings.LOAD_NO_CACHE
          useWideViewPort = true
          loadWithOverviewMode = false
          setSupportZoom(false)
          builtInZoomControls = false
          displayZoomControls = false
          mediaPlaybackRequiresUserGesture = false
        }
        val hostView = this
        addJavascriptInterface(
          object {
            @JavascriptInterface
            fun ready(rawHeightDp: Double) {
              if (!rawHeightDp.isFinite() || rawHeightDp <= 0.0) return
              hostView.post {
                val clamped = rawHeightDp.toFloat().coerceIn(110f, 460f)
                if (abs(heightDp - clamped) >= 4f) heightDp = clamped
              }
            }

            @JavascriptInterface
            fun setDragging(dragging: Boolean) {
              hostView.interactiveDrag = dragging
              if (dragging) {
                hostView.post { hostView.parent?.requestDisallowInterceptTouchEvent(true) }
              }
            }
          },
          "LiveFloat",
        )
        webChromeClient = object : WebChromeClient() {
          override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean = true
        }
        webViewClient = object : WebViewClient() {
          override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val url = request?.url?.toString().orEmpty()
            return !url.startsWith(PANEL_INLINE_BASE_URL)
          }

          override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
            val url = request?.url?.toString().orEmpty()
            if (url.startsWith(PANEL_INLINE_BASE_URL) || url.startsWith("data:") || url.startsWith("blob:")) {
              return null
            }
            return WebResourceResponse(
              "text/plain",
              "utf-8",
              403,
              "Offline",
              emptyMap(),
              ByteArrayInputStream(ByteArray(0)),
            )
          }

          override fun onPageFinished(view: WebView?, url: String?) {
            val wv = view ?: return
            val slots = wv.getTag(0x54414B56) as? String
            if (!slots.isNullOrBlank()) {
              wv.evaluateJavascript(
                "window.__liveFloatPatchImages&&window.__liveFloatPatchImages(JSON.parse(${JSONObject.quote(slots)}));",
                null,
              )
            }
            wv.evaluateJavascript(
              "(function(){var b=document.body,d=document.documentElement;return String(Math.ceil(Math.max(b?b.scrollHeight:0,d?d.scrollHeight:0)));})()",
            ) { raw ->
              val parsed = raw?.replace("\"", "")?.trim()?.toFloatOrNull()
              if (parsed != null && parsed > 0f) {
                val clamped = parsed.coerceIn(110f, 460f)
                if (abs(heightDp - clamped) >= 4f) heightDp = clamped
              }
            }
          }
        }
      }
    },
    update = { wv ->
      wv.setTag(0x54414B56, slotImagesJson)
      val loadedKey = wv.getTag(0x54414B55) as? String
      if (loadedKey != contentKey) {
        wv.setTag(0x54414B55, contentKey)
        wv.loadDataWithBaseURL(PANEL_INLINE_BASE_URL, preparedHtml, "text/html", "utf-8", null)
      }
    },
    onRelease = { wv ->
      runCatching {
        wv.stopLoading()
        wv.removeJavascriptInterface("LiveFloat")
        wv.loadUrl("about:blank")
        wv.destroy()
      }
    },
  )
}

/**
 * Zile RangeScale-inspired interactive tick slider:
 * crisp vertical ticks filled with solid ink up to the active position, highlighted by a
 * signature #FF5A1F brand marker bar and min/max endpoint readouts.
 */
@Composable
private fun TakuRangeSlider(
  value: Double,
  min: Double,
  max: Double,
  step: Double,
  onValueChange: (Double) -> Unit,
  onValueCommitted: (Double) -> Unit,
) {
  val colors = TakuTheme.colors
  var widthPx by remember { mutableDoubleStateOf(1.0) }
  val span = (max - min).coerceAtLeast(1e-6)
  val ratio = ((value - min) / span).coerceIn(0.0, 1.0).toFloat()
  val activeTickColor = colors.surfaceInverse
  val inactiveTickColor = if (colors.isDark) PanelTokens.tickInactiveDark else PanelTokens.tickInactiveLight

  fun snap(rawX: Float): Double {
    val frac = (rawX / widthPx.toFloat()).coerceIn(0f, 1f)
    val raw = min + span * frac
    val snapped = if (step > 0.0) min + Math.round((raw - min) / step) * step else raw
    return snapped.coerceIn(min, max)
  }

  Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .height(34.dp)
        .onSizeChanged { widthPx = it.width.coerceAtLeast(1).toDouble() }
        .pointerInput(min, max, step) {
          detectTapGestures { offset ->
            val v = snap(offset.x)
            onValueChange(v)
            onValueCommitted(v)
          }
        }
        .pointerInput(min, max, step) {
          var last = value
          detectHorizontalDragGestures(
            onDragStart = { offset ->
              last = snap(offset.x)
              onValueChange(last)
            },
            onHorizontalDrag = { change, _ ->
              change.consume()
              last = snap(change.position.x)
              onValueChange(last)
            },
            onDragEnd = { onValueCommitted(last) },
          )
        },
      contentAlignment = Alignment.Center,
    ) {
      Canvas(modifier = Modifier.fillMaxWidth().height(26.dp)) {
        val tickCount = 35
        val tickW = 2.dp.toPx()
        val tickH = 14.dp.toPx()
        val markerW = 3.5.dp.toPx()
        val markerH = 22.dp.toPx()
        val pad = markerW / 2f
        val usable = (size.width - pad * 2f).coerceAtLeast(1f)
        val markerX = pad + usable * ratio
        val cy = size.height / 2f
        for (i in 0 until tickCount) {
          val frac = i.toFloat() / (tickCount - 1).toFloat()
          val x = pad + usable * frac
          if (abs(x - markerX) < markerW * 0.9f) continue
          val filled = frac <= ratio
          drawRoundRect(
            color = if (filled) activeTickColor else inactiveTickColor,
            topLeft = Offset(x - tickW / 2f, cy - tickH / 2f),
            size = Size(tickW, tickH),
            cornerRadius = CornerRadius(tickW / 2f, tickW / 2f),
          )
        }
        drawRoundRect(
          color = PanelTokens.brand,
          topLeft = Offset(markerX - markerW / 2f, cy - markerH / 2f),
          size = Size(markerW, markerH),
          cornerRadius = CornerRadius(markerW / 2f, markerW / 2f),
        )
      }
    }
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 1.dp),
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      BasicText(
        text = formatNumber(min),
        style = TakuTheme.type.bodySm.copy(color = colors.textTertiary, fontSize = 11.sp),
      )
      BasicText(
        text = formatNumber(max),
        style = TakuTheme.type.bodySm.copy(color = colors.textTertiary, fontSize = 11.sp),
      )
    }
  }
}

@Composable
private fun DirectoryPanelCard(
  entry: PanelDirectory.Entry,
  backdrop: Backdrop?,
  rim: Brush,
  onClick: () -> Unit,
) {
  val colors = TakuTheme.colors
  val shape = RoundedCornerShape(TakuRadius.card)
  GlassSurface(
    backdrop = backdrop,
    shape = shape,
    fill = colors.surfaceCard,
    modifier = Modifier
      .fillMaxWidth()
      .shadow(elevation = 6.dp, shape = shape, ambientColor = colors.shadowBadge, spotColor = colors.shadowBadge)
      .border(1.dp, rim, shape)
      .clickable(onClick = onClick),
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = TakuSpacing.md, vertical = TakuSpacing.md),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(TakuSpacing.md),
    ) {
      Box(
        modifier = Modifier
          .size(40.dp)
          .clip(CircleShape)
          .background(colors.fillSubtle),
        contentAlignment = Alignment.Center,
      ) {
        PixelGlyph(glyph = inferGlyph(entry.title.ifBlank { "chat" }), size = 28.dp, color = colors.icon)
      }
      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        BasicText(
          text = entry.title.ifBlank { "会话面板" },
          style = TakuTheme.type.bodyLgMedium.copy(color = colors.textPrimary, fontSize = 15.sp),
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        BasicText(
          text = "返回原会话继续",
          style = TakuTheme.type.bodySm.copy(color = colors.textTertiary, fontSize = 12.sp),
        )
      }
      Row(
        modifier = Modifier
          .height(TakuSize.controlCompact)
          .clip(CircleShape)
          .background(colors.fillControl)
          .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        BasicText(
          text = "查看",
          style = TakuTheme.type.bodyMdMedium.copy(color = colors.icon, fontSize = 13.sp),
        )
        TakuIcon(TakuIcons.Chevron, 13.dp, tint = colors.icon)
      }
    }
  }
}

private val PURE_NUMBER_PATTERN = Regex("""^[+\-]?\d[\d,.]*$""")
private val SHORT_UNIT_PATTERN = Regex("""^(?:%|g|kg|ml|L|kcal|km|m|min|h|元|克|毫升|杯|人|份|度|℃|°|分钟|小时|天|步|分|倍|次|件)$""", RegexOption.IGNORE_CASE)
private val VALUE_PATTERN = Regex("""^(?:\d+:\d+|[+\-¥$€£]?\s*\d[\d,.]*(?:\s*(?:%|g|kg|ml|L|kcal|km|m|min|h|元|克|毫升|杯|人|份|度|℃|°|分钟|小时|天|步|分|倍|次|件))?)$""", RegexOption.IGNORE_CASE)

private fun mergeAdjacentUnits(tokens: List<String>): List<String> {
  if (tokens.size < 2) return tokens
  val out = ArrayList<String>(tokens.size)
  var i = 0
  while (i < tokens.size) {
    val cur = tokens[i]
    val next = tokens.getOrNull(i + 1)
    if (next != null && PURE_NUMBER_PATTERN.matches(cur) && SHORT_UNIT_PATTERN.matches(next)) {
      val sep = if (next == "%" || next == "°") "" else " "
      out.add("$cur$sep$next")
      i += 2
    } else {
      out.add(cur)
      i += 1
    }
  }
  return out
}

private fun isValueToken(text: String): Boolean {
  val t = text.trim()
  return t.length <= 16 && VALUE_PATTERN.matches(t)
}

/**
 * Pairs flat extracted text tokens (e.g. ["总注水量", "闷蒸", "270 ml", "54 ml"] or interleaved
 * ["咖啡粉", "20 g", "总注水量", "300 ml"]) into clean (label, value) metric tiles.
 */
private fun extractMetricPairs(lines: List<String>): List<Pair<String, String>>? {
  if (lines.size < 2) return null
  // Case 1: Leading N labels followed by N values (column layout sorted by y then x, even when trailing details exist)
  for (n in listOf(3, 2)) {
    if (lines.size >= n * 2) {
      val labels = lines.subList(0, n)
      val values = lines.subList(n, n * 2)
      if (labels.all { !isValueToken(it) && it.length <= 12 } && values.all { isValueToken(it) }) {
        return labels.zip(values)
      }
    }
  }
  // Case 2: Interleaved [label, value, label, value]
  val interleaved = ArrayList<Pair<String, String>>()
  var i = 0
  while (i + 1 < lines.size && interleaved.size < 3) {
    if (!isValueToken(lines[i]) && lines[i].length <= 12 && isValueToken(lines[i + 1])) {
      interleaved.add(lines[i] to lines[i + 1])
      i += 2
    } else {
      break
    }
  }
  if (interleaved.size >= 2) return interleaved
  return null
}

/**
 * Renders an AI-generated 8×8 Taku DotMatrix icon (`#` primary ink `#1B1B1B`, `*` brand orange `#FF5A1F`)
 * aligned with PixelGlyph's crisp circular spacing; gracefully falls back to PixelGlyph when absent.
 */
@Composable
private fun WidgetDotGlyph(
  iconMatrix: String?,
  fallbackGlyph: String,
  size: Dp,
  fallbackColor: Color,
  inkColor: Color = PanelTokens.solidInk,
  accentColor: Color = PanelTokens.brand,
) {
  val rows = remember(iconMatrix) {
    PinnedWidget.normalizeIconMatrix(iconMatrix)?.split('/')
  }
  if (rows != null) {
    Canvas(modifier = Modifier.size(size)) {
      val pitch = this.size.width / 8f
      val radius = pitch * 0.36f
      for (y in 0 until 8) {
        val row = rows[y]
        for (x in 0 until 8) {
          val ch = row[x]
          if (ch == '.') continue
          drawCircle(
            color = if (ch == '*') accentColor else inkColor,
            radius = radius,
            center = Offset((x + 0.5f) * pitch, (y + 0.5f) * pitch),
          )
        }
      }
    }
  } else {
    PixelGlyph(
      glyph = fallbackGlyph,
      size = size,
      color = fallbackColor,
    )
  }
}

private fun cleanCopy(text: String): String =
  text.replace(" · ", "  ").replace("·", " ").replace(" — ", " ").trim()

private fun inferGlyph(title: String): String {
  val t = title.lowercase(Locale.ROOT)
  return when {
    t.contains("咖啡") || t.contains("饮") || t.contains("茶") || t.contains("coffee") -> "cup"
    t.contains("天气") || t.contains("温度") || t.contains("太阳") -> "sun"
    t.contains("睡眠") || t.contains("夜") || t.contains("晚") -> "moon"
    t.contains("车") || t.contains("打车") || t.contains("行程") || t.contains("出行") -> "car"
    t.contains("音乐") || t.contains("播") || t.contains("歌") -> "music"
    t.contains("任务") || t.contains("清单") || t.contains("待办") || t.contains("计划") -> "list"
    t.contains("计分") || t.contains("k线") || t.contains("算") || t.contains("电") || t.contains("功率") -> "bolt"
    t.contains("家") || t.contains("灯") || t.contains("空调") -> "home"
    t.contains("锁") || t.contains("安全") -> "lock"
    t.contains("照") || t.contains("图") || t.contains("配色") -> "photo"
    t.contains("聊") || t.contains("会话") || t.contains("消息") -> "chat"
    else -> "pin"
  }
}

private fun matchUnit(text: String): String? = when {
  Regex("""\b\d+(?:\.\d+)?\s*ml\b|毫升|饮水|水量|注水""", RegexOption.IGNORE_CASE).containsMatchIn(text) -> "ml"
  Regex("""\b\d+(?:\.\d+)?\s*g\b|粉量|克粉|克数|克""").containsMatchIn(text) -> "g"
  Regex("""kcal|千卡|大卡|热量""", RegexOption.IGNORE_CASE).containsMatchIn(text) -> "kcal"
  Regex("""¥|元|预算|价格|费用""").containsMatchIn(text) -> "元"
  Regex("""%|比例|利率|折扣""").containsMatchIn(text) -> "%"
  Regex("""℃|°|温度""").containsMatchIn(text) -> "°"
  Regex("""分钟|\bmin\b""", RegexOption.IGNORE_CASE).containsMatchIn(text) -> "min"
  Regex("""\bkm\b|公里""", RegexOption.IGNORE_CASE).containsMatchIn(text) -> "km"
  Regex("""人|AA""").containsMatchIn(text) -> "人"
  else -> null
}

private fun inferUnit(widget: PinnedWidget): String? {
  val summary = widget.texts.firstOrNull { it != widget.title && it != widget.scrubLabel }.orEmpty()
  return matchUnit(widget.scrubLabel)
    ?: matchUnit(summary)
    ?: matchUnit(widget.request)
    ?: matchUnit(widget.texts.joinToString(" "))
}

private fun formatNumber(value: Double?): String {
  if (value == null || !value.isFinite()) return ""
  val rounded = value.roundToLong()
  return if (abs(value - rounded) < 1e-6) rounded.toString() else String.format(Locale.US, "%.1f", value)
}

private fun formatRelativeTime(ts: Long): String {
  val delta = (System.currentTimeMillis() - ts).coerceAtLeast(0L)
  val minutes = delta / 60_000L
  return when {
    minutes < 1 -> "刚刚"
    minutes < 60 -> "${minutes} 分钟前"
    minutes < 24 * 60 -> SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(ts))
    else -> SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(ts))
  }
}
