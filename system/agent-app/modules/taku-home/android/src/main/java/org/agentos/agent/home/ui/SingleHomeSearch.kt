package org.agentos.agent.home.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.agentos.agent.home.apps.AppCatalog
import org.agentos.agent.home.apps.LaunchableApp
import org.agentos.agent.home.design.*
import org.agentos.agent.home.feed.FeedRepository
import org.agentos.agent.home.single.SingleHomeStore
import org.agentos.agent.home.single.homeCatalog

/** Preserve composing text and selection when the sheet reflects a local search back to us. */
internal fun TextFieldValue.homeSearchSeed(text: String): TextFieldValue =
  if (this.text == text) this else TextFieldValue(text, TextRange(text.length))

/** The catalog can arrive before the layout with the owner's hidden keys. Don't flash hidden apps. */
@Composable
private fun visibleCatalog(controller: HomeController): List<LaunchableApp> {
  val catalog = remember(controller) { AppCatalog.get(controller.context) }
  val apps by catalog.apps.collectAsStateWithLifecycle()
  val layout = controller.homeLayout
  return remember(apps, layout.ready, layout.hidden) {
    if (layout.ready) singleHomeApps(apps, layout.hidden) else emptyList()
  }
}

/** Positions use fixed columns, so adding another shortcut never moves the first one. */
@Composable
internal fun SingleHomeShortcuts(
  controller: HomeController,
  pinned: List<String>,
  onLaunch: (String, Rect) -> Unit,
  onPin: (String, Boolean) -> Unit,
  modifier: Modifier = Modifier,
) {
  if (pinned.isEmpty()) return
  val catalog = visibleCatalog(controller)
  val shortcuts = remember(catalog, pinned) { singleHomeOrderedApps(catalog, pinned) }
  if (shortcuts.isEmpty()) return
  val zh = LocalConfiguration.current.locales[0].language == "zh"
  Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TakuSpacing.sm)) {
    shortcuts.forEach { app ->
      key(app.key) {
        var bounds by remember { mutableStateOf(Rect.Zero) }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
          Box(Modifier.size(56.dp).onGloballyPositioned { bounds = it.boundsInRoot() }
            .clip(iconShape(56.dp)).background(TakuTheme.colors.surfaceCard)
            .semantics { contentDescription = app.label }
            .combinedClickable(
              role = Role.Button, onClick = { onLaunch(app.key, bounds) },
              onLongClickLabel = if (zh) "取消固定" else "Unpin",
              onLongClick = { onPin(app.key, false) },
            ), contentAlignment = Alignment.Center) {
            AppIcon(app, app.key, null, 56.dp)
          }
        }
      }
    }
    repeat(4 - shortcuts.size) { Spacer(Modifier.weight(1f)) }
  }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun SingleHomeSearch(
  controller: HomeController,
  pinned: List<String>,
  recent: List<String>,
  kept: List<HomeSearchItem>,
  onOpen: (String) -> Unit,
  onLaunch: (String, Rect) -> Unit,
  onPin: (String, Boolean) -> Unit,
  onDismiss: () -> Unit,
  modifier: Modifier = Modifier,
  initialQuery: String = "",
  onAsk: ((String) -> Unit)? = null,
  onQuery: (String) -> Unit = {},
) {
  val zh = LocalConfiguration.current.locales[0].language == "zh"
  val colors = TakuTheme.colors
  val type = TakuTheme.type
  val catalog = visibleCatalog(controller)
  var query by rememberSaveable(stateSaver = TextFieldValue.Saver) {
    mutableStateOf(TextFieldValue(initialQuery, TextRange(initialQuery.length)))
  }
  var all by rememberSaveable { mutableStateOf(false) }
  val keyboard = LocalSoftwareKeyboardController.current
  val focus = LocalFocusManager.current
  val field = remember { FocusRequester() }
  val blank = query.text.isBlank()
  // Freeze suggestion order while browsing. Pinning the first app must not replace the
  // entire directory under the user's hand. Changes in availability still apply immediately.
  val suggestedKeys = rememberSaveable { ArrayList((recent + pinned).distinct()) }
  val recentApps = remember(catalog, suggestedKeys) {
    singleHomeOrderedApps(catalog, suggestedKeys)
  }
  val suggestions = !all && blank
  val matches = remember(kept, all, query.text) {
    if (all) emptyList() else singleHomeMatches(kept, query.text).let { if (blank) it.take(3) else it }
  }
  val showingCatalog = all || (suggestions && matches.isEmpty() && recentApps.isEmpty())
  val apps = remember(catalog, recentApps, suggestions, showingCatalog, query.text) {
    if (suggestions && !showingCatalog) recentApps else singleHomeApps(catalog, emptySet(), query.text)
  }
  val duplicate = remember(catalog) { catalog.groupingBy { it.label }.eachCount().filterValues { it > 1 }.keys }
  val empty = matches.isEmpty() && apps.isEmpty()
  val close = if (zh) "关闭搜索" else "Close search"
  val clear = if (zh) "清空搜索" else "Clear search"
  val heading = if (all) (if (zh) "全部应用" else "All apps") else (if (zh) "搜索" else "Search")
  val hint = if (all) (if (zh) "搜索应用" else "Find apps")
    else (if (zh) "搜索应用和留下的事" else "Find apps and saved items")
  val results = rememberLazyListState()
  val directory = rememberLazyListState()
  fun edit(value: TextFieldValue) {
    val before = query.text
    query = if (value.text.length <= 256) value else value.copy(text = value.text.take(256))
    if (query.text != before) onQuery(query.text)
  }
  fun dismiss() {
    focus.clearFocus()
    keyboard?.hide()
    onDismiss()
  }
  fun reset() {
    edit(TextFieldValue())
    field.requestFocus()
    keyboard?.show()
  }
  BackHandler(enabled = !WindowInsets.isImeVisible) {
    if (all) all = false else dismiss()
  }
  LaunchedEffect(Unit) {
    if (initialQuery.isEmpty() && !all) field.requestFocus()
  }
  // Only an external change replaces the editing buffer. A provider echo must leave the
  // cursor, IME composition and directory scroll position intact.
  LaunchedEffect(initialQuery) {
    val next = query.homeSearchSeed(initialQuery)
    if (next !== query) {
      query = next
      all = false
    }
  }
  // Track query edits only. Returning from a launch or closing the directory preserves the scroll anchor.
  LaunchedEffect(query.text) {
    if (all) directory.scrollToItem(0) else results.scrollToItem(0)
  }

  BoxWithConstraints(modifier.fillMaxSize().statusBarsPadding().imePadding(), contentAlignment = Alignment.BottomCenter) {
    val compact = maxHeight < 300.dp * LocalDensity.current.fontScale
    val threshold = with(LocalDensity.current) { 68.dp.toPx() }
    val maxSheet = if (compact) maxHeight else minOf(maxHeight, (if (all || showingCatalog) 656.dp else 560.dp) * LocalDensity.current.fontScale)
    Column(
      Modifier.fillMaxWidth().heightIn(max = maxSheet)
        .clip(RoundedCornerShape(topStart = 30.dp, topEnd = 30.dp)).background(colors.surfaceCard.copy(alpha = 1f))
        .semantics { isTraversalGroup = true }
        // Cover the sheet's non-interactive space. Only the area *outside* it should dismiss via the scrim.
        .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }
        .navigationBarsPadding().padding(horizontal = 18.dp).padding(bottom = if (compact) 4.dp else 12.dp),
    ) {
      val closeButton: @Composable () -> Unit = {
        Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button) { dismiss() }
          .semantics { contentDescription = close }, contentAlignment = Alignment.Center) {
          TakuIcon(TakuIcons.Close, 24.dp)
        }
      }
      if (!compact) {
        Column(Modifier.fillMaxWidth().pointerInput(threshold) {
          var dy = 0f
          detectVerticalDragGestures(onDragStart = { dy = 0f }, onDragEnd = {
            if (dy >= threshold) dismiss()
          }) { _, offset -> dy += offset }
        }) {
          Box(Modifier.fillMaxWidth().padding(top = 9.dp), contentAlignment = Alignment.Center) {
            Spacer(Modifier.size(34.dp, 4.dp).background(colors.fillControl, CircleShape))
          }
          Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicText(heading, Modifier.weight(1f).semantics { heading() }, type.bodyXlMedium.copy(fontSize = 21.sp, lineHeight = 29.sp))
            closeButton()
          }
        }
      }
      Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clip(RoundedCornerShape(18.dp)).background(colors.fillSubtle)
          .heightIn(min = 50.dp).padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
          BasicTextField(
            value = query, onValueChange = ::edit, singleLine = true,
            textStyle = type.bodyLg, cursorBrush = SolidColor(colors.textPrimary),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
            modifier = Modifier.weight(1f).focusRequester(field).semantics { contentDescription = hint },
            decorationBox = { editor ->
              Box(Modifier.fillMaxWidth().heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
                if (query.text.isEmpty()) BasicText(hint, style = type.bodyLg.copy(color = colors.textTertiary),
                  maxLines = 1, overflow = TextOverflow.Ellipsis)
                editor()
              }
            },
          )
          if (query.text.isNotEmpty()) {
            Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button) { reset() }
              .semantics { contentDescription = clear }, contentAlignment = Alignment.Center) {
              TakuIcon(TakuIcons.Close, 22.dp)
            }
          } else Spacer(Modifier.width(14.dp))
        }
        if (compact) closeButton()
      }
      LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), state = if (all) directory else results) {
        if (!empty) {
          item("group") {
            val group = when {
              !blank -> if (zh) "本机结果" else "On this device"
              showingCatalog -> if (zh) "应用" else "Apps"
              else -> if (zh) "继续使用" else "Continue"
            }
            BasicText(group, Modifier.padding(top = 16.dp, bottom = 6.dp), type.bodyMd.copy(color = colors.textTertiary))
          }
          items(matches, key = { "saved:" + it.id }) { item ->
            SearchRow(item.title, item.detail.ifBlank { if (zh) "留下的事" else "Saved item" },
              onOpen = {
                // A completion may have arrived after this row was drawn. Only History may restore it.
                val store = SingleHomeStore.get(controller.context)
                val state = store.data.value
                val feed = FeedRepository.get(controller.context)
                val current = homeCatalog(state, store.programs.value, feed.state.value, zh, System.currentTimeMillis())
                current.find(item.id)?.takeIf { it.search == item }?.openIfCurrent(store, feed, state.revision, onOpen)
              },
              icon = { TakuIcon(TakuIcons.Copy, 22.dp) })
          }
          items(apps, key = { "app:" + it.key }) { app ->
            val detail = if (app.label in duplicate) app.key else if (zh) "应用" else "App"
            val fixed = app.key in pinned
            val pinLabel = if (zh) {
              if (fixed) "取消固定" else "固定至桌面"
            } else if (fixed) "Unpin" else "Pin to Home"
            SearchRow(app.label, detail, onOpen = { onLaunch(app.key, it) },
              icon = { AppIcon(app, app.key, null, 30.dp) },
              action = {
                Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = pinLabel) {
                  onPin(app.key, !fixed)
                }.semantics { contentDescription = "$pinLabel · ${app.label}" }, contentAlignment = Alignment.Center) {
                  LauncherMenuIcon(if (fixed) LauncherMenuIcons.Remove else LauncherMenuIcons.Add, colors.textTertiary)
                }
              })
          }
        } else if (!blank) {
          item("nothing") {
            Column(Modifier.fillMaxWidth().padding(vertical = if (compact) 12.dp else 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
              TakuIcon(TakuIcons.Search, 30.dp)
              BasicText(if (zh) "没有匹配结果" else "No matches", Modifier.padding(top = 10.dp), type.bodyLgMedium)
              if (onAsk != null && !all) {
                BasicText(if (zh) "交给 Taku" else "Ask Taku",
                  Modifier.padding(top = 18.dp).clip(CircleShape).background(colors.surfaceInverse)
                    .clickable(role = Role.Button) { onAsk(query.text) }.padding(horizontal = 20.dp, vertical = 15.dp),
                  type.bodyLgMedium.copy(color = colors.textOnInverse))
              }
            }
          }
        } else {
          item("loading") {
            val message = if (controller.homeLayout.ready) (if (zh) "暂无可显示的应用" else "No apps to show")
              else (if (zh) "正在读取应用…" else "Loading apps…")
            BasicText(message, Modifier.padding(vertical = 20.dp),
              type.bodyLg.copy(color = colors.textTertiary))
          }
        }
        if (!all && (empty && !blank || !showingCatalog)) {
          item("more") {
            Box(Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(CircleShape)
              .clickable(role = Role.Button) {
                if (empty) reset() else {
                  focus.clearFocus()
                  keyboard?.hide()
                  all = true
                }
              }, contentAlignment = Alignment.Center) {
              BasicText(if (empty) clear else if (zh) "全部应用" else "All apps", style = type.bodyLgMedium)
            }
          }
        }
      }
    }
  }
}

@Composable
private fun SearchRow(
  title: String, detail: String, onOpen: (Rect) -> Unit,
  icon: @Composable () -> Unit, action: (@Composable () -> Unit)? = null,
) {
  var rect by remember { mutableStateOf(Rect.Zero) }
  val colors = TakuTheme.colors
  val type = TakuTheme.type
  Column {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Row(Modifier.weight(1f).onGloballyPositioned { rect = it.boundsInRoot() }
        .clickable(role = Role.Button) { onOpen(rect) }.heightIn(min = 66.dp)
        .padding(vertical = TakuSpacing.sm),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(30.dp), contentAlignment = Alignment.Center) { icon() }
        Column(Modifier.weight(1f)) {
          BasicText(title, style = type.bodyLgMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
          BasicText(detail, style = type.bodyMd.copy(color = colors.textTertiary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (action == null) BasicText("›", Modifier.padding(end = 8.dp), style = type.headingXl.copy(color = colors.textTertiary))
      }
      action?.invoke()
    }
    Spacer(Modifier.fillMaxWidth().height(1.dp).background(colors.strokeHairline))
  }
}
