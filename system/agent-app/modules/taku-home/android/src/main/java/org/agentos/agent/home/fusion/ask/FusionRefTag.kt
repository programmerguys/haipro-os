// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.ask

import android.graphics.BlurMaskFilter
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.fusion.core.FusionShadow
import org.agentos.agent.home.fusion.core.FusionTokens
import org.agentos.agent.home.fusion.core.FusionType

/** The colours and shadow one theme gives the quote label (contract §2.2: glassStrong, text, text2/3, inverse). */
internal data class RefTagColors(
  val background: Color,
  val text: Color,
  val text2: Color,
  val text3: Color,
  val inverse: Color,
  val onInverse: Color,
  val pressed: Color,
  val shadow: List<FusionShadow>,
) {
  companion object {
    val Light = RefTagColors(FusionTokens.Light.glassStrong, FusionTokens.Light.text, FusionTokens.Light.text2,
      FusionTokens.Light.text3, FusionTokens.Light.inverse, FusionTokens.Light.onInverse, FusionTokens.Light.control,
      FusionTokens.LightShadow.float)
    val Dark = RefTagColors(FusionTokens.Dark.glassStrong, FusionTokens.Dark.text, FusionTokens.Dark.text2,
      FusionTokens.Dark.text3, FusionTokens.Dark.inverse, FusionTokens.Dark.onInverse, FusionTokens.Dark.control,
      FusionTokens.DarkShadow.float)
  }
}

/**
 * The quote label above the ask bar (frame a2): icon 20, "App · title" (14/500) over "window content · N chars"
 * (12/400, text2), a "writable" pill for a write-back field, and a 30 dp × (icon 16, text3). Radius 16, padding
 * 8 / 6 / 8 / 12, gap 10, glassStrong with the float shadow. [onRemove] is the ×; its touch area is
 * [FusionTokens.Size.minTouch] around the 30 dp circle, which keeps its drawn size and its place in the row. A tap
 * anywhere else on the label is taken by the label, so it never reaches a full-screen "tap outside to close" layer.
 */
@Composable
internal fun FusionRefTag(label: RefLabels.Label, colors: RefTagColors, removeDescription: String, onRemove: () -> Unit, modifier: Modifier = Modifier) {
  val size = FusionTokens.Size.Ref
  val shape = RoundedCornerShape(size.radius)
  val body = TakuTheme.type.bodyMd.fontFamily
  // The 500 tokens use the face's real Medium file: with the Regular family Compose would have to synthesise it.
  val bodyMedium = TakuTheme.type.bodyMdMedium.fontFamily
  Row(
    modifier
      .fusionShadow(colors.shadow, size.radius)
      // A shaped background, not a clip: a clip would also cut hit testing, and the ×'s 44 dp touch box overhangs
      // the 6 dp right padding by 1 dp.
      .background(colors.background, shape)
      .takeTaps()
      .padding(start = size.paddingLeft, top = size.paddingTop, end = size.paddingRight, bottom = size.paddingBottom),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    RefIcon(label.icon, size.icon, colors.text2)
    Column(Modifier.weight(1f, fill = false)) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        BasicText(label.title, style = FusionTokens.Type.refTitle.style(bodyMedium, colors.text), maxLines = 1,
          overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        label.tag?.let { tag ->
          Box(Modifier.height(size.tagHeight).clip(CircleShape).background(colors.inverse).padding(horizontal = size.tagPaddingX),
            contentAlignment = Alignment.Center) {
            BasicText(tag, style = FusionTokens.Type.refTag.style(bodyMedium, colors.onInverse), maxLines = 1)
          }
        }
      }
      BasicText(label.sub, style = FusionTokens.Type.refSub.style(body, colors.text2), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    val press = remember { MutableInteractionSource() }
    val pressed by press.collectIsPressedAsState()
    // The row lays out a 30 dp slot; the 44 dp touch box is centred on it and overhangs into the gap and padding.
    Box(Modifier.size(size.close).wrapContentSize(unbounded = true), contentAlignment = Alignment.Center) {
      Box(
        Modifier.size(FusionTokens.Size.minTouch)
          .clickable(interactionSource = press, indication = null, onClick = onRemove)
          .semantics { contentDescription = removeDescription },
        contentAlignment = Alignment.Center,
      ) {
        Box(
          Modifier.size(size.close).scale(if (pressed) FusionTokens.Size.pressScale else 1f).clip(CircleShape)
            .background(if (pressed) colors.pressed else Color.Transparent),
          contentAlignment = Alignment.Center,
        ) { RefIcon(RefLabels.Icon.Close, size.closeIcon, colors.text3) }
      }
    }
  }
}

/**
 * The label's [FusionType] as a Compose style: Latin in the app's body face, letter spacing as the token says. The
 * line box is exactly [FusionType.lineHeight], text centred in it and not trimmed, as on the board (CSS line-height):
 * that is what adds up to the reference frame's 51.47 dp label.
 */
internal fun FusionType.style(family: androidx.compose.ui.text.font.FontFamily?, color: Color) = TextStyle(
  fontFamily = family, fontSize = size, lineHeight = lineHeight, fontWeight = FontWeight(weight),
  letterSpacing = letterSpacingEm.em, color = color,
  lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
)

/**
 * Makes the label a hit target of its own, so a tap on it is not a tap on whatever lies under it. It only takes
 * downs and ups its children (the ×) left unconsumed, and never consumes a move: consuming the moves of a press on
 * the × would make its clickable cancel the click on a 1 px finger jitter.
 */
private fun Modifier.takeTaps(): Modifier = pointerInput(Unit) { detectTapGestures { } }

/** Draws [layers] behind a rounded rectangle of [radius]: blurred layers as shadows, a 0-blur layer as a 1 px rim. */
internal fun Modifier.fusionShadow(layers: List<FusionShadow>, radius: Dp): Modifier = drawBehind {
  val r = radius.toPx()
  for (layer in layers) {
    val spread = layer.spread.dp.toPx()
    if (layer.blur == 0f) {
      if (spread > 0f) drawRoundRect(Color(layer.color), topLeft = Offset(-spread / 2, -spread / 2),
        size = androidx.compose.ui.geometry.Size(size.width + spread, size.height + spread),
        cornerRadius = androidx.compose.ui.geometry.CornerRadius(r + spread / 2), style = Stroke(spread))
      continue
    }
    drawIntoCanvas { canvas ->
      val paint = Paint().apply { color = Color(layer.color) }
      paint.asFrameworkPaint().apply {
        isAntiAlias = true
        maskFilter = BlurMaskFilter(layer.blur.dp.toPx() / 2f, BlurMaskFilter.Blur.NORMAL)
        color = Color(layer.color).toArgb()
      }
      canvas.drawRoundRect(-spread + layer.x.dp.toPx(), -spread + layer.y.dp.toPx(), size.width + spread + layer.x.dp.toPx(),
        size.height + spread + layer.y.dp.toPx(), r + spread, r + spread, paint)
    }
  }
}

/** The label's icons on a 24 grid, stroked 1.6 (the board's line icons: window, pencil, at, share, close). */
@Composable
private fun RefIcon(icon: RefLabels.Icon, size: Dp, tint: Color) {
  val path = remember(icon) { PathParser().parsePathString(ICONS.getValue(icon)).toPath() }
  Canvas(Modifier.size(size)) {
    val s = this.size.width / 24f
    scale(s, s, pivot = Offset.Zero) {
      drawPath(path, tint, style = Stroke(width = if (icon == RefLabels.Icon.Close) 2f else 1.6f, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
  }
}

private val ICONS = mapOf(
  RefLabels.Icon.Window to "M4.5 4H19.5A1.5 1.5 0 0 1 21 5.5V18.5A1.5 1.5 0 0 1 19.5 20H4.5A1.5 1.5 0 0 1 3 18.5V5.5A1.5 1.5 0 0 1 4.5 4Z M3 8.5H21 M6 6.25H6.01 M8.5 6.25H8.51",
  RefLabels.Icon.Pencil to "M4 20L4.8 16.2L15.6 5.4A1.9 1.9 0 0 1 18.6 8.4L7.8 19.2Z M14 7L17 10",
  RefLabels.Icon.At to "M16 12A4 4 0 1 1 12 8A4 4 0 0 1 16 12V13.5A2.5 2.5 0 0 0 21 13.5V12A9 9 0 1 0 17.5 19.1",
  RefLabels.Icon.Share to "M12 15V3 M8 7L12 3L16 7 M5 12V19A1 1 0 0 0 6 20H18A1 1 0 0 0 19 19V12",
  RefLabels.Icon.Close to "M6 6L18 18M18 6L6 18",
)
