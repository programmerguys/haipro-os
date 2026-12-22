package org.agentos.agent.home.panels

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.runtime.mutableStateOf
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
import org.agentos.agent.home.design.TakuIcon
import org.agentos.agent.home.design.TakuIcons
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

/**
 * Restored desktop Panels board page: shows floating widget cards pinned from Skydive/LiveFloat
 * (with interactive live slider, reopen full card, and unpin/delete) plus existing Assistant
 * `taku.panels/1` pinned conversation panels underneath.
 */
@Composable
fun HomePanelBoardPage(
  controller: HomeController,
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

  Column(
    modifier = modifier
      .fillMaxSize()
      .verticalScroll(scroll)
      .padding(start = TakuSpacing.gutter, end = TakuSpacing.gutter, top = topInset, bottom = bottomInset),
    verticalArrangement = Arrangement.spacedBy(14.dp),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      BasicText(
        text = "Panels",
        style = TakuTheme.type.headingXl.copy(color = Color(0xFF141416)),
        modifier = Modifier.semantics { heading() },
      )
      Spacer(Modifier.width(10.dp))
      val total = pinned.size + directory.entries.size
      if (total > 0) {
        Box(
          modifier = Modifier
            .clip(RoundedCornerShape(100.dp))
            .background(Color(0x14000000))
            .padding(horizontal = 10.dp, vertical = 3.dp),
        ) {
          BasicText(
            text = "$total 已固定",
            style = TakuTheme.type.bodySm.copy(color = Color(0xFF3A3A3F), fontSize = 12.sp),
          )
        }
      }
    }

    if (pinned.isEmpty() && directory.entries.isEmpty()) {
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .clip(RoundedCornerShape(24.dp))
          .background(Color(0xE8FFFFFF))
          .border(1.dp, Color(0x14000000), RoundedCornerShape(24.dp))
          .padding(horizontal = 22.dp, vertical = 28.dp),
      ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          BasicText(
            text = "还没有固定的卡片",
            style = TakuTheme.type.bodyMdMedium.copy(color = Color(0xFF18181B), fontSize = 16.sp),
          )
          BasicText(
            text = "在悬浮工具卡右上角点「固定」，即可留在这里随时查看与调整。",
            style = TakuTheme.type.bodyMd.copy(color = Color(0xFF63636A), fontSize = 14.sp, lineHeight = 20.sp),
          )
        }
      }
    }

    for (widget in pinned) key(widget.id) {
      PinnedWidgetCard(
        widget = widget,
        opening = busyOpenId == widget.id,
        onValueCommit = { next -> controller.pinnedWidgets.updateValue(widget.id, next) },
        onOpen = {
          if (busyOpenId != null) return@PinnedWidgetCard
          busyOpenId = widget.id
          scope.launch {
            try {
              SkydiveWidgetBridge.reopenPinned(context, widget)
              Toast.makeText(context, "已打开：${widget.title}", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
              Toast.makeText(context, "暂时无法打开悬浮卡：${e.message ?: "桥接未连接"}", Toast.LENGTH_SHORT).show()
            } finally {
              busyOpenId = null
            }
          }
        },
        onUnpin = {
          controller.pinnedWidgets.unpin(widget.id)
          Toast.makeText(context, "已取消固定：${widget.title}", Toast.LENGTH_SHORT).show()
        },
      )
    }

    if (directory.entries.isNotEmpty()) {
      BasicText(
        text = "原会话面板",
        style = TakuTheme.type.bodyMdMedium.copy(color = Color(0xFF4A4A52), fontSize = 13.sp),
        modifier = Modifier.padding(start = 4.dp, top = 6.dp).semantics { heading() },
      )
      for (entry in directory.entries) key("dir:${entry.panelId}") {
        DirectoryPanelRow(
          entry = entry,
          onClick = {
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
          },
        )
      }
    }
  }
}

@Composable
private fun PinnedWidgetCard(
  widget: PinnedWidget,
  opening: Boolean,
  onValueCommit: (Double) -> Unit,
  onOpen: () -> Unit,
  onUnpin: () -> Unit,
) {
  var sliderValue by remember(widget.id, widget.p) {
    mutableDoubleStateOf(widget.p ?: ((widget.scrubMin + widget.scrubMax) / 2.0))
  }
  val hasSlider = widget.p != null && widget.scrubMax > widget.scrubMin
  val shape = RoundedCornerShape(24.dp)

  Column(
    modifier = Modifier
      .fillMaxWidth()
      .shadow(elevation = 8.dp, shape = shape, ambientColor = Color(0x18000000), spotColor = Color(0x1F000000))
      .clip(shape)
      .background(Color(0xF7FFFFFF))
      .border(1.dp, Color(0x12000000), shape)
      .clickable(onClick = onOpen)
      .padding(horizontal = 18.dp, vertical = 16.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        BasicText(
          text = widget.title,
          style = TakuTheme.type.headingLg.copy(color = Color(0xFF171717), fontSize = 17.sp, fontWeight = FontWeight.Medium),
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        BasicText(
          text = formatRelativeTime(widget.updatedAt),
          style = TakuTheme.type.bodySm.copy(color = Color(0xFF7B7B82), fontSize = 12.sp),
        )
      }
      Spacer(Modifier.width(8.dp))
      Box(
        modifier = Modifier
          .clip(RoundedCornerShape(100.dp))
          .background(if (opening) Color(0xFF454549) else Color(0xFF171717))
          .clickable(enabled = !opening, onClick = onOpen)
          .padding(horizontal = 13.dp, vertical = 7.dp),
      ) {
        BasicText(
          text = if (opening) "打开中" else "打开",
          style = TakuTheme.type.bodySm.copy(color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium),
        )
      }
      Spacer(Modifier.width(8.dp))
      Box(
        modifier = Modifier
          .size(32.dp)
          .clip(CircleShape)
          .background(Color(0xFFF2F2F4))
          .clickable(onClick = onUnpin),
        contentAlignment = Alignment.Center,
      ) {
        TakuIcon(TakuIcons.Close, 13.dp, tint = Color(0xFF222225))
      }
    }

    val summary = widget.texts.firstOrNull { it != widget.title && it != widget.scrubLabel }
    val detailLines = widget.texts.filter {
      it != widget.title && it != summary && it != widget.scrubLabel && it != formatNumber(widget.p)
    }.take(4)

    if (!summary.isNullOrBlank()) {
      BasicText(
        text = summary,
        style = TakuTheme.type.headingLg.copy(color = Color(0xFF111113), fontSize = 20.sp, lineHeight = 27.sp, fontWeight = FontWeight.SemiBold),
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
    }

    if (hasSlider) {
      CompactPanelSlider(
        label = widget.scrubLabel.ifBlank { "数值" },
        value = sliderValue,
        min = widget.scrubMin,
        max = widget.scrubMax,
        step = widget.scrubStep,
        onValueChange = { sliderValue = it },
        onValueCommitted = onValueCommit,
      )
    }

    if (detailLines.isNotEmpty()) {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .clip(RoundedCornerShape(14.dp))
          .background(Color(0xFFF5F6F8))
          .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
      ) {
        for (line in detailLines) {
          BasicText(
            text = line,
            style = TakuTheme.type.bodySm.copy(color = Color(0xFF36383E), fontSize = 13.sp, lineHeight = 19.sp),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
    }

    val footerParts = buildList {
      add("第 ${widget.turn} 步")
      if (widget.nextLabel.isNotBlank()) add("下一步：${widget.nextLabel}")
    }
    if (footerParts.isNotEmpty()) {
      BasicText(
        text = footerParts.joinToString(" · "),
        style = TakuTheme.type.bodySm.copy(color = Color(0xFF7B7B82), fontSize = 12.sp),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
private fun CompactPanelSlider(
  label: String,
  value: Double,
  min: Double,
  max: Double,
  step: Double,
  onValueChange: (Double) -> Unit,
  onValueCommitted: (Double) -> Unit,
) {
  var widthPx by remember { mutableDoubleStateOf(1.0) }
  val span = (max - min).coerceAtLeast(1e-6)
  val ratio = ((value - min) / span).coerceIn(0.0, 1.0).toFloat()

  fun snap(rawX: Float): Double {
    val frac = (rawX / widthPx.toFloat()).coerceIn(0f, 1f)
    val raw = min + span * frac
    val snapped = if (step > 0.0) min + Math.round((raw - min) / step) * step else raw
    return snapped.coerceIn(min, max)
  }

  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      BasicText(
        text = label,
        style = TakuTheme.type.bodySm.copy(color = Color(0xFF43484B), fontSize = 13.sp, fontWeight = FontWeight.Medium),
      )
      Spacer(Modifier.weight(1f))
      BasicText(
        text = formatNumber(value),
        style = TakuTheme.type.bodyMdMedium.copy(color = Color(0xFF141819), fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
      )
    }
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .height(28.dp)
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
      Canvas(modifier = Modifier.fillMaxWidth().height(24.dp)) {
        val trackH = 4.dp.toPx()
        val thumbR = 10.dp.toPx()
        val cy = size.height / 2f
        val usable = (size.width - thumbR * 2f).coerceAtLeast(1f)
        val cx = thumbR + usable * ratio
        drawRoundRect(
          color = Color(0xFFE1E5E8),
          topLeft = Offset(0f, cy - trackH / 2f),
          size = Size(size.width, trackH),
          cornerRadius = CornerRadius(trackH / 2f, trackH / 2f),
        )
        drawRoundRect(
          color = Color(0xFF182422),
          topLeft = Offset(0f, cy - trackH / 2f),
          size = Size(cx, trackH),
          cornerRadius = CornerRadius(trackH / 2f, trackH / 2f),
        )
        drawCircle(color = Color.White, radius = thumbR, center = Offset(cx, cy))
        drawCircle(color = Color(0xFF182422), radius = thumbR - 2.dp.toPx(), center = Offset(cx, cy))
      }
    }
  }
}

@Composable
private fun DirectoryPanelRow(entry: PanelDirectory.Entry, onClick: () -> Unit) {
  val shape = RoundedCornerShape(18.dp)
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .clip(shape)
      .background(Color(0xE8FFFFFF))
      .border(1.dp, Color(0x10000000), shape)
      .clickable(onClick = onClick)
      .padding(horizontal = 16.dp, vertical = 14.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      BasicText(
        text = entry.title.ifBlank { "Panel" },
        style = TakuTheme.type.bodyMdMedium.copy(color = Color(0xFF171717), fontSize = 15.sp),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      BasicText(
        text = "打开原会话",
        style = TakuTheme.type.bodySm.copy(color = Color(0xFF72727A), fontSize = 12.sp),
      )
    }
    BasicText(
      text = "查看",
      style = TakuTheme.type.bodySm.copy(color = Color(0xFF171717), fontSize = 13.sp, fontWeight = FontWeight.Medium),
    )
  }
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
