package org.agentos.agent.home.ui

import android.app.Activity
import org.json.JSONObject
import android.widget.CalendarView
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.launch
import org.agentos.agent.home.design.SingleHomeInk
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.feed.FeedActions
import org.agentos.agent.home.feed.FeedOrigin
import org.agentos.agent.home.feed.FeedRepository
import org.agentos.agent.home.feed.Intent
import org.agentos.agent.home.livehome.LiveHomeHost
import org.agentos.agent.home.livehome.LiveHomeLifecycle
import org.agentos.agent.home.livehome.LiveHomePage
import org.agentos.agent.home.single.*

@Composable
private fun HomeIconButton(icon: String, label: String, ink: SingleHomeInk, onClick: () -> Unit) {
  Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onClick)
    .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
    Canvas(Modifier.size(24.dp)) {
      val d = size.width / 24f
      fun line(ax: Int, ay: Int, bx: Int, by: Int) =
        drawLine(ink.ink, Offset(ax*d,ay*d), Offset(bx*d,by*d), 1.8f*d, StrokeCap.Round)
      when (icon) {
        "close" -> { line(5,5,19,19); line(5,19,19,5) }
        "fold" -> for (y in listOf(5,12)) { line(7,y,12,y+5); line(12,y+5,17,y) }
        else -> { line(14,5,7,12); line(7,12,14,19) }
      }
    }
  }
}

@Composable
internal fun SingleHomeCard(
  item: HomeObject, ink: SingleHomeInk, zh: Boolean, onAction: () -> Unit, onCollapse: () -> Unit,
) {
  val c = item.card ?: return
  val type = TakuTheme.type
  Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(ink.glass).padding(16.dp)) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      BasicText(c.app, Modifier.weight(1f), type.bodyMdMedium.copy(color = ink.muted), maxLines = 1, overflow = TextOverflow.Ellipsis)
      HomeIconButton("fold", if (zh) "收起" else "Collapse", ink, onCollapse)
    }
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onAction),
      verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      Column(Modifier.weight(1f)) {
        BasicText(item.title, style = type.headingXl.copy(color = ink.ink), maxLines = 2, overflow = TextOverflow.Ellipsis)
        val note = listOfNotNull(c.pin.detail, c.pin.value).filter { it != item.title }.joinToString(" · ")
        if (note.isNotBlank()) BasicText(note, style = type.bodyMd.copy(color = ink.muted), maxLines = 2, overflow = TextOverflow.Ellipsis)
      }
      Box(Modifier.size(56.dp).background(ink.action, CircleShape), contentAlignment = Alignment.Center) {
        BasicText(if (zh) "查看" else "View", style = type.bodyLgMedium.copy(color = ink.onAction))
      }
    }
  }
}

@Composable
private fun ObjectRow(
  title: String, subtitle: String, ink: SingleHomeInk, accent: Boolean = false,
  action: () -> Unit,
) {
  val type = TakuTheme.type
  Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).clip(RoundedCornerShape(16.dp))
    .clickable(role = Role.Button, onClick = action).padding(horizontal = 5.dp, vertical = 10.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      BasicText(title, style = type.bodyLgMedium.copy(color = if (accent) ink.alert else ink.ink),
        maxLines = 2, overflow = TextOverflow.Ellipsis)
      if (subtitle.isNotBlank()) BasicText(subtitle, style = type.bodyMd.copy(color = ink.muted), maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    Canvas(Modifier.size(18.dp)) {
      for (sign in listOf(1,-1)) drawLine(ink.muted, Offset(size.width*.36f,size.height*(.5f+sign*.3f)),
        Offset(size.width*.66f,size.height*.5f), 1.7.dp.toPx(), StrokeCap.Round)
    }
  }
}

@Composable
internal fun BoxScope.HomeObjectSheet(
  store: SingleHomeStore, controller: HomeController, catalog: HomeCatalog, sheet: HomeSheet,
  state: HomeState, zh: Boolean, ink: SingleHomeInk, open: (String) -> Unit,
) {
  val type = TakuTheme.type
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val detail = if (sheet.name == "detail") catalog.find(sheet.query) else null
  val heading = when (sheet.name) {
    "options" -> if (zh) "桌面偏好" else "Home preferences"
    "history" -> if (zh) "已完成" else "Completed"
    "detail" -> detail?.card?.app ?: if (zh) "详情" else "Details"
    CALENDAR -> if (zh) "日历" else "Calendar"
    else -> if (zh) "留下的事" else "Saved"
  }
  val back = sheet.name in setOf("options", "history")
  var distance by remember { mutableFloatStateOf(0f) }
  Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().statusBarsPadding()
    .clip(RoundedCornerShape(topStart = 30.dp, topEnd = 30.dp))
    .background(ink.surface).clickable(interactionSource = null, indication = null) {}
    .semantics { paneTitle = heading }.navigationBarsPadding().padding(start = 18.dp, end = 18.dp, bottom = 16.dp)) {
    Box(Modifier.fillMaxWidth().height(26.dp).pointerInput(Unit) {
      detectVerticalDragGestures(onDragStart = { distance = 0f }, onDragEnd = {
        if (distance >= 68.dp.toPx()) store.close()
      }) { _, delta -> distance += delta }
    }, contentAlignment = Alignment.Center) {
      Spacer(Modifier.width(38.dp).height(4.dp).background(ink.muted.copy(alpha = .24f), CircleShape))
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      if (back) HomeIconButton("back", if (zh) "返回" else "Back", ink) { store.overlay("kept") }
      BasicText(heading, Modifier.weight(1f), type.headingLg.copy(color = ink.ink), maxLines = 1, overflow = TextOverflow.Ellipsis)
      HomeIconButton("close", if (zh) "关闭" else "Close", ink, store::close)
    }
    val scroll = rememberScrollState()
    LaunchedEffect(sheet.name) { scroll.scrollTo(0) }
    when (sheet.name) {
      CALENDAR -> CalendarContent()
      else -> Column(Modifier.weight(1f, fill = false).verticalScroll(scroll)) {
        @Composable fun row(o: HomeObject, restore: Boolean = false) {
          key(o, restore) {
            val title = if (!restore) o.title else if (zh) "恢复「${o.title}」" else "Restore ${o.title}"
            ObjectRow(title, o.note, ink) {
              o.openIfCurrent(store, FeedRepository.get(context), state.revision, open)
            }
          }
        }
        @Composable fun label(text: String) {
          BasicText(text, Modifier.padding(top = 16.dp, bottom = 4.dp), type.bodySmMedium.copy(color = ink.muted))
        }
        when (sheet.name) {
          "options" -> {
            if (state.affinity.isNotEmpty()) {
              ObjectRow(if (zh) "重置推荐偏好" else "Reset learned preferences",
                if (zh) "保留工具与数据" else "Keep all tools and data", ink) {
                store.update { it.copy(affinity = emptyMap()) }
              }
            }
            ObjectRow(if (zh) "提前提醒" else "Timely suggestions",
              if (state.suggestions) (if (zh) "已开启" else "On") else (if (zh) "已关闭" else "Off"), ink) {
              store.update { it.copy(suggestions = !it.suggestions) }
            }
            ObjectRow(if (zh) "桌面壁纸" else "Wallpaper",
              if (state.lake) (if (zh) "湖畔 · 随时间变化" else "Lake · changes with time") else (if (zh) "原桌面" else "Original"), ink) {
              store.update { it.copy(lake = !it.lake) }
            }
            ObjectRow(if (zh) "切回经典桌面" else "Switch to classic Home",
              if (zh) "保留原有布局和全部事项" else "Keep your layout and saved items", ink) {
              store.update { it.copy(single = false) }
            }
          }
          "detail" -> {
            val card = detail?.card
            if (card == null || detail == null) {
              label(if (zh) "内容已失效" else "This item is no longer available")
            } else {
              BasicText(detail.title, Modifier.padding(vertical = 12.dp), type.headingXl.copy(color = ink.ink))
              listOfNotNull(card.pin.detail, card.pin.value).distinct().forEach {
                BasicText(it, Modifier.padding(bottom = 8.dp), type.bodyLg.copy(color = ink.muted))
              }
              for (action in card.actions.values) {
                if (action.intent == Intent.None || action.intent == Intent.ConfirmDiningShare) continue
                key(card, action) {
                  ObjectRow(action.label, "", ink) {
                    scope.launch {
                      runCatching { FeedActions.dispatch(context, card, action, JSONObject(), FeedOrigin.GUI) }
                        .onFailure { Toast.makeText(context, if (zh) "操作未完成" else "Could not complete action", Toast.LENGTH_SHORT).show() }
                    }
                  }
                }
              }
              fun edit(change: (HomeState) -> HomeState): Boolean {
                val applied = FeedRepository.get(context).editIfCurrent(card) { store.update(change = change) }
                if (!applied) Toast.makeText(context, if (zh) "内容已更新" else "This item has changed", Toast.LENGTH_SHORT).show()
                return applied
              }
              val kept = detail.id in state.saved
              key(card, kept) {
                ObjectRow(if (kept) (if (zh) "从已留事项移出" else "Remove from saved") else
                  (if (zh) "留下这件事" else "Save this item"), "", ink) {
                  edit { it.keep(detail.id, !kept) }
                }
              }
              key(card) {
                ObjectRow(if (zh) "完成" else "Complete", if (zh) "仅归档桌面的这件事" else "Archive this item on Home", ink) {
                  if (edit { it.finish(detail.id) }) store.close()
                }
              }
            }
          }
          "history" -> {
            if (catalog.recent.isEmpty()) label(if (zh) "还没有已完成的事项" else "Nothing completed yet")
            for (o in catalog.recent) row(o, restore = true)
          }
          else -> {
            if (catalog.kept.isEmpty() && catalog.updates.isEmpty() && controller.workspaceScreens.isEmpty())
              label(if (zh) "还没有留下的事" else "Nothing saved yet")
            for (o in catalog.kept) row(o)
            if (catalog.updates.isNotEmpty()) label(if (zh) "其他动态" else "Updates")
            for (o in catalog.updates) row(o)
            SingleHomePanels(zh) { name, note, action -> ObjectRow(name, note, ink, action = action) }
            if (controller.workspaceScreens.isNotEmpty()) label(if (zh) "进行中" else "In progress")
            for (screen in controller.workspaceScreens) {
              if (!controller.workspaceControlsUnavailable(screen)) {
                ObjectRow(screen.appLabel ?: if (zh) "工作区" else "Workspace", "", ink) { controller.openWorkspace(screen) }
              }
            }
            label(if (zh) "管理" else "Manage")
            ObjectRow(if (zh) "已完成" else "Completed", "", ink) { store.overlay("history") }
            ObjectRow(if (zh) "桌面偏好" else "Home preferences", "", ink) { store.overlay("options") }
          }
        }
      }
    }
  }
}

/** Mount the existing Today module only when requested. A native calendar remains available
 * on first boot, after a JS failure, and when the user has disabled the live desktop. */
@Composable
private fun CalendarContent() {
  val context = LocalContext.current
  val host = remember(context) { (context as? Activity)?.let { LiveHomeHost.calendar(it) } }
  LiveHomeLifecycle(host)
  val height = if (host != null && host.live && host.ready) host.contentHeight else 320
  Box(Modifier.fillMaxWidth().height(height.dp)) {
    @Composable fun native() {
      AndroidView(factory = { CalendarView(it) }, modifier = Modifier.fillMaxSize())
    }
    if (host != null) LiveHomePage(host) { native() } else native()
  }
}
