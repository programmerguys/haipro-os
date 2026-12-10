// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.entry

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.agentos.agent.home.fusion.core.FusionTokens

/**
 * The text-menu entry's rules (contract §3.5 「文字菜单入口」, §2.4 选中动作条), pure so SelectionBarRulesTest pins them.
 */
object SelectionBarRules {
  /** Selected text kept (code points); a longer selection is cut and the saved item says `cut: true`. */
  const val MAX_TEXT = 8000
  /** The bar leaves after this long with no touch. */
  const val IDLE_MS = 8_000L
  /** The translation card leaves after this long with no touch (补定: the board does not time the card). */
  const val CARD_IDLE_MS = 30_000L
  /** What a quote carries (ComposerQuote.TEXT_LIMIT); a longer selection's label says it was cut. */
  const val QUOTE_LIMIT = 2_000
  /** The save button shows its tick this long before the bar goes (the notch hint follows). */
  const val SAVED_TICK_MS = 420L

  /** The three buttons, top to bottom: 收藏, 翻译, 问 Taku. The bar never runs one by itself. */
  enum class Action { Save, Translate, Ask }
  val ORDER = listOf(Action.Save, Action.Translate, Action.Ask)

  data class Selection(val text: String, val cut: Boolean, val readOnly: Boolean, val codePoints: Int) {
    /** More than a quote holds: the label says 「已截到 2000 字」. */
    val quoteCut: Boolean get() = codePoints > QUOTE_LIMIT
  }

  /** The selection to work on, or null (no text, or only blanks: the Activity just finishes). */
  fun intake(raw: CharSequence?, readOnly: Boolean): Selection? {
    val text = raw?.toString() ?: return null
    if (text.isBlank()) return null
    val count = text.codePointCount(0, text.length)
    return if (count <= MAX_TEXT) Selection(text, false, readOnly, count)
    else Selection(text.substring(0, text.offsetByCodePoints(0, MAX_TEXT)), true, readOnly, MAX_TEXT)
  }

  /** Top of the bar: 35 % of the screen height (补定: the system gives no selection bounds). */
  fun barTop(screenHeightPx: Int): Int = Math.round(screenHeightPx * FusionTokens.Size.SelectionBar.topFraction)

  /** The bar's height: two paddings and three 44 dp buttons (140 dp, frame c1). */
  val barHeight: Dp get() = FusionTokens.Size.SelectionBar.paddingY * 2 + FusionTokens.Size.SelectionBar.buttonHeight * ORDER.size

  /** Why a save failed, by the broker's code: each has its own words. */
  enum class SaveFailure { Full, TooLarge, Other }
  fun saveFailure(code: String?): SaveFailure = when (code) {
    "SAVED_FULL" -> SaveFailure.Full
    "SAVED_TOO_LARGE" -> SaveFailure.TooLarge
    else -> SaveFailure.Other
  }

  /**
   * Whether a surface shows its own tick for a done save: only while FM-1's notch is absent. Once NotchPart is
   * installed ([notchState] says `installed`), the tick gives way to [org.agentos.agent.home.fusion.core.FusionNotch.hint].
   */
  fun ownTick(notchState: org.json.JSONObject?): Boolean = notchState?.optBoolean("installed", false) != true
}

/** The bar: 42 wide, #121212, 21 radius, three 42 × 44 buttons. [busy] shows the press circle on one button. */
@Composable
internal fun SelectionBarView(
  labels: Map<SelectionBarRules.Action, String>,
  busy: SelectionBarRules.Action?,
  ticked: SelectionBarRules.Action?,
  dark: Boolean,
  reduced: Boolean,
  onAction: (SelectionBarRules.Action) -> Unit,
) {
  val size = FusionTokens.Size.SelectionBar
  val enter = remember { Animatable(0f) }
  LaunchedEffect(Unit) {
    enter.animateTo(1f, tween(if (reduced) FusionTokens.Timing.reducedFade else FusionTokens.Timing.actionBarPop, easing = FusionTokens.Motion.ease))
  }
  val from = if (reduced) 1f else FusionTokens.Timing.actionBarFromScale
  val shape = RoundedCornerShape(size.radius)
  Column(
    Modifier
      .scale(from + (1f - from) * enter.value)
      .alpha(enter.value)
      .shadow(28.dp, shape, ambientColor = Color.Black, spotColor = Color(0x66000000))
      .then(if (dark) Modifier.border(FusionTokens.notchRimWidth, FusionTokens.NotchColor.rimDark, shape) else Modifier)
      .background(FusionTokens.NotchColor.selectionBar, shape)
      .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}  // the bar itself never closes
      .width(size.width)
      .padding(vertical = size.paddingY),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    for (action in SelectionBarRules.ORDER) {
      val source = remember { MutableInteractionSource() }
      val pressed by source.collectIsPressedAsState()
      Box(
        Modifier
          .size(size.buttonWidth, size.buttonHeight)
          .semantics { contentDescription = labels.getValue(action) }
          .clickable(interactionSource = source, indication = null, enabled = busy == null) { onAction(action) },
        contentAlignment = Alignment.Center,
      ) {
        if (pressed || busy == action || ticked == action)
          Box(Modifier.size(size.pressed).background(FusionTokens.Light.pressedOnDark, CircleShape))
        val tint = FusionTokens.NotchColor.text
        when {
          ticked == action -> EntryGlyph(EntryIcon.Check, size.icon, Color.White)
          action == SelectionBarRules.Action.Save -> EntryGlyph(EntryIcon.Bookmark, size.icon, tint)
          action == SelectionBarRules.Action.Translate -> EntryGlyph(EntryIcon.Translate, size.icon, tint)
          else -> EntryGlyph(EntryIcon.Mark, size.takuIcon, tint)
        }
      }
    }
  }
}

/**
 * The translation, as a reply card at the top of the screen in the notch's look (§2.4 岛卡片: width = screen − 16,
 * radius 40, #121212, a 36 dp band with 18 dp sides, content 6 / 16 / 16, 40 dp chips 8 apart, 12 below the text,
 * at most a third of the screen). It is this Activity's own window, not the island: FM-1's island publisher is
 * not a seam FM-4 may call, and the card must be there without FM-1.
 */
@Composable
internal fun TranslationCard(
  band: String,
  text: String?,
  copyLabel: String,
  saveLabel: String,
  expandLabel: String,
  maxHeight: Dp,
  reduced: Boolean,
  dark: Boolean,
  /** The save chip shows its tick (no notch yet to say 「已存入收藏」). */
  saved: Boolean,
  /** One line under the chips: why the last action failed, so the user can try again; null for none. */
  notice: String?,
  busy: Boolean,
  onCopy: () -> Unit,
  onSave: () -> Unit,
  onExpand: () -> Unit,
) {
  val enter = remember { Animatable(0f) }
  LaunchedEffect(Unit) {
    enter.animateTo(1f, tween(if (reduced) FusionTokens.Timing.reducedFade else FusionTokens.Timing.notchMorph, easing = FusionTokens.Motion.drawer))
  }
  val shape = RoundedCornerShape(40.dp)
  Column(
    Modifier
      .fillMaxWidth()
      .padding(horizontal = 8.dp)
      .alpha(enter.value)
      .scale(if (reduced) 1f else 0.96f + 0.04f * enter.value)
      .then(if (dark) Modifier.border(FusionTokens.notchRimWidth, FusionTokens.NotchColor.rimDark, shape) else Modifier)
      .background(FusionTokens.NotchColor.card, shape)
      .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
      .heightIn(max = maxHeight),
  ) {
    Row(Modifier.fillMaxWidth().height(36.dp).padding(start = 18.dp, end = 0.dp), verticalAlignment = Alignment.CenterVertically) {
      BasicText(band, Modifier.weight(1f), style = rememberEntryStyle(FusionTokens.Type.notchBand, FusionTokens.NotchColor.textMuted), maxLines = 1)
      Box(
        Modifier.size(36.dp).semantics { contentDescription = expandLabel }.clickable(enabled = text != null, onClick = onExpand),
        contentAlignment = Alignment.Center,
      ) { EntryGlyph(EntryIcon.Expand, 18.dp, FusionTokens.NotchColor.textMuted) }
    }
    Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 16.dp)) {
      Box(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
        if (text == null) LoadingDots(reduced)
        else BasicText(text, style = rememberEntryStyle(FusionTokens.Type.notchBody, FusionTokens.NotchColor.text))
      }
      if (text != null) {
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          NotchChip(copyLabel, primary = true, enabled = !busy, onClick = onCopy)
          NotchChip(saveLabel, primary = false, enabled = !busy && !saved, tick = saved, onClick = onSave)
        }
        notice?.let {
          BasicText(it, Modifier.padding(top = 10.dp, start = 4.dp), style = rememberEntryStyle(FusionTokens.Type.notchChip, FusionTokens.NotchColor.textMuted), maxLines = 2)
        }
      }
    }
  }
}

@Composable
private fun NotchChip(label: String, primary: Boolean, enabled: Boolean, tick: Boolean = false, onClick: () -> Unit) {
  val source = remember { MutableInteractionSource() }
  val pressed by source.collectIsPressedAsState()
  val color = if (primary) FusionTokens.NotchColor.chipPrimaryText else FusionTokens.NotchColor.chipText
  Box(
    Modifier
      .scale(if (pressed) FusionTokens.Size.pressScale else 1f)
      .alpha(if (enabled || tick) 1f else 0.48f)
      .height(40.dp)
      .background(if (primary) FusionTokens.NotchColor.chipPrimary else FusionTokens.NotchColor.chip, CircleShape)
      .clickable(interactionSource = source, indication = null, enabled = enabled, onClick = onClick)
      .padding(horizontal = 16.dp),
    contentAlignment = Alignment.Center,
  ) {
    if (tick) EntryGlyph(EntryIcon.Check, 18.dp, color)
    else BasicText(label, style = rememberEntryStyle(FusionTokens.Type.notchChip, color), maxLines = 1)
  }
}

/**
 * Three quiet dots while the one-shot call runs (no spinner, no text). [reduced] (animations off or scaled to 0) draws
 * them still: with a 0 scale every tween ends at once and the loop would step the lit dot every frame (30–60 Hz flicker).
 */
@Composable
private fun LoadingDots(reduced: Boolean) {
  val phase = remember { Animatable(0f) }
  LaunchedEffect(reduced) {
    if (reduced) return@LaunchedEffect
    while (true) { phase.snapTo(0f); phase.animateTo(3f, tween(1200)) }
  }
  Row(Modifier.height(28.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
    for (i in 0 until 3) {
      val on = !reduced && phase.value.toInt() == i
      Box(Modifier.size(6.dp).background(if (on) FusionTokens.NotchColor.text else FusionTokens.NotchColor.textMuted, CircleShape))
    }
  }
}
