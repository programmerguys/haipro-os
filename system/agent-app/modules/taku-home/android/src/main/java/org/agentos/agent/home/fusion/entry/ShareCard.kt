// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.entry

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import org.agentos.agent.home.fusion.core.FusionTokens

/** What the share card shows; the Activity builds it from [ShareIntake.Result]. */
internal data class ShareCardModel(
  val icon: EntryIcon,
  val title: String,
  val subtitle: String,
  /** One quiet line under the preview: 「只取前 10 个」, skipped files; null for none. */
  val notice: String?,
  val reading: Boolean,
  val canSave: Boolean,
  val showMac: Boolean,
)

internal data class ShareCardLabels(val what: String, val save: String, val ask: String, val mac: String, val hint: String)

/**
 * The half-height share card (contract §2.4 分享小卡, frame c4): 8 dp from the sides and the bottom, radius 36, padding
 * 18 / 16 / 30; a preview row (44 dp tray, radius 12, `page`); 「要它做什么（可不填）」 48 dp, radius 24, `page`, 18 dp
 * sides; destinations 14 below, 8 apart, 「收藏」 the only `inverse` button; 「不填就是收藏」 at the right end. The scrim
 * behind is `scrim`; a tap on it closes the card and nothing happens (closing is not saving).
 */
@Composable
internal fun ShareCardView(
  model: ShareCardModel,
  labels: ShareCardLabels,
  colors: EntryColors,
  note: String,
  busy: Boolean,
  reduced: Boolean,
  onNote: (String) -> Unit,
  onSave: () -> Unit,
  onAsk: () -> Unit,
  onMac: () -> Unit,
  onDismiss: () -> Unit,
) {
  val size = FusionTokens.Size.Share
  val enter = remember { Animatable(0f) }
  LaunchedEffect(Unit) {
    enter.animateTo(1f, tween(if (reduced) FusionTokens.Timing.reducedFade else FusionTokens.Timing.sheetRise, easing = FusionTokens.Motion.drawer))
  }
  val rise = if (reduced) 0f else FusionTokens.Timing.riseDistance * (1f - enter.value)
  Box(Modifier.fillMaxSize()) {
    Box(Modifier.fillMaxSize().alpha(enter.value).background(colors.scrim)
      .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss))
    val shape = RoundedCornerShape(size.radius)
    Column(
      Modifier
        .align(Alignment.BottomCenter)
        .navigationBarsPadding()
        .imePadding()
        .padding(start = size.inset, end = size.inset, bottom = size.inset)
        .offset { IntOffset(0, (rise * density).toInt()) }
        .alpha(enter.value)
        .shadow(if (colors.dark) 0.dp else 20.dp, shape, ambientColor = Color(0x0A000000), spotColor = Color(0x14000000))
        .background(colors.card, shape)
        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
        .fillMaxWidth()
        .padding(start = size.paddingX, end = size.paddingX, top = size.paddingTop, bottom = size.paddingBottom),
    ) {
      Row(Modifier.padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(size.previewTray).background(colors.page, RoundedCornerShape(size.previewTrayRadius)), contentAlignment = Alignment.Center) {
          EntryGlyph(model.icon, 22.dp, colors.text2)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
          BasicText(model.title, style = rememberEntryStyle(FusionTokens.Type.sheetTitle, colors.text), maxLines = 1, overflow = TextOverflow.Ellipsis)
          BasicText(model.subtitle, style = rememberEntryStyle(FusionTokens.Type.sheetSub, colors.text3), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
      }
      model.notice?.let {
        BasicText(it, Modifier.padding(start = 4.dp, bottom = 10.dp), style = rememberEntryStyle(FusionTokens.Type.sheetSub, colors.text3), maxLines = 2)
      }
      Box(
        Modifier.fillMaxWidth().height(size.askHeight).background(colors.page, RoundedCornerShape(size.askRadius)).padding(horizontal = size.askPaddingX),
        contentAlignment = Alignment.CenterStart,
      ) {
        val style = rememberEntryStyle(FusionTokens.Type.barInput, colors.text)
        if (note.isEmpty()) BasicText(labels.what, style = rememberEntryStyle(FusionTokens.Type.barInput, colors.text3), maxLines = 1)
        BasicTextField(note, { onNote(it) }, Modifier.fillMaxWidth(), textStyle = style, singleLine = true,
          cursorBrush = SolidColor(FusionTokens.Light.brand), enabled = !busy)
      }
      Row(Modifier.fillMaxWidth().padding(top = size.destinationsTop), horizontalArrangement = Arrangement.spacedBy(size.destinationsGap),
        verticalAlignment = Alignment.CenterVertically) {
        SheetButton(labels.save, colors, primary = true, enabled = !busy && model.canSave && !model.reading, onClick = onSave)
        SheetButton(labels.ask, colors, primary = false, enabled = !busy && model.canSave && !model.reading, onClick = onAsk)
        if (model.showMac) SheetButton(labels.mac, colors, primary = false, enabled = !busy && model.canSave && !model.reading, onClick = onMac)
        Spacer(Modifier.weight(1f))
        BasicText(labels.hint, style = rememberEntryStyle(FusionTokens.Type.sheetSub.copy(lineHeight = FusionTokens.Type.sheetSub.size * 1.3f), colors.text3), maxLines = 1)
      }
    }
  }
}

@Composable
private fun SheetButton(label: String, colors: EntryColors, primary: Boolean, enabled: Boolean, onClick: () -> Unit) {
  val source = remember { MutableInteractionSource() }
  val pressed by source.collectIsPressedAsState()
  Box(
    Modifier
      .scale(if (pressed) FusionTokens.Size.pressScale else 1f)
      .alpha(if (enabled) 1f else 0.48f)
      .height(40.dp)
      .background(if (primary) colors.inverse else colors.control, CircleShape)
      .clickable(interactionSource = source, indication = null, enabled = enabled, onClick = onClick)
      .padding(horizontal = 18.dp),
    contentAlignment = Alignment.Center,
  ) { BasicText(label, style = rememberEntryStyle(FusionTokens.Type.button, if (primary) colors.onInverse else colors.text), maxLines = 1) }
}
