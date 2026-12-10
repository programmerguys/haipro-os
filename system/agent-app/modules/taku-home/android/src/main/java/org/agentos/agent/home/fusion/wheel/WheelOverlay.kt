// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.wheel

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.agentos.agent.home.R
import org.agentos.agent.home.assistant.AssistantSession
import org.agentos.agent.home.assistant.EntryMode
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.fusion.core.FusionMotion
import org.agentos.agent.home.fusion.core.FusionTokens

/** Caption and instruction resources of the keys and of the recommended slot's items. */
internal object WheelWords {
  fun label(key: WheelKey, item: String): Int = when (key) {
    WheelKey.Ask -> R.string.fusion_wheel_key_ask
    WheelKey.Shot -> R.string.fusion_wheel_key_shot
    WheelKey.Save -> R.string.fusion_wheel_key_save
    WheelKey.Translate -> R.string.fusion_wheel_key_translate
    WheelKey.Rec -> when (item) {
      "reply" -> R.string.fusion_wheel_item_reply
      "explain" -> R.string.fusion_wheel_item_explain
      else -> R.string.fusion_wheel_item_summary
    }
  }

  fun prompt(item: String): Int? = when (item) {
    "summary" -> R.string.fusion_wheel_prompt_summary
    "reply" -> R.string.fusion_wheel_prompt_reply
    "explain" -> R.string.fusion_wheel_prompt_explain
    else -> null
  }
}

/** The gesture as the wheel needs it; main thread. */
internal fun AssistantSession.wheelGesture(): WheelGesture =
  WheelGesture(gesture.id, gesture.source, gesture.held, hasMenuForHold(gesture.id))

/**
 * The hold wheel's side of `FusionSeams.holdOverlay`: follows the session's hold and draws its wheel ([WheelKeys]) in
 * the hold page's own window, above its veil, arcs and waveform. With no wheel for this hold (the desktop, a desktop
 * hold, a table that says `none`) it draws nothing at all.
 */
@Composable
internal fun BoxScope.WheelOverlay(holdKey: String?, controller: WheelController) {
  val context = LocalContext.current
  val session = remember(context) { AssistantSession.get(context) }
  val state by session.state.collectAsStateWithLifecycle()
  val hold by controller.hold.collectAsStateWithLifecycle()
  val voice = state.entry == EntryMode.Voice

  // The session publishes nothing when a finger lifts off empty space or latches, so while a finger is down on the
  // hold page the gesture is read once a frame: a few seconds per hold, and nothing after it.
  LaunchedEffect(voice, state.expansionRequest) {
    while (true) {
      val gesture = session.wheelGesture()
      controller.sync(gesture)
      if (!voice || !gesture.held) break
      withFrameNanos { }
    }
  }
  // The keys sit on the hold page's veil, so they take its appearance (WheelStyle).
  WheelKeys(hold?.takeIf { voice }, holdKey, WheelStyle.forVeil(TakuTheme.colors.edgeFade), rememberReducedMotion(context))
}

/**
 * The five keys (frame e2; contract §2.4, §2.5): 64 dp faces on the arcs' circle pushed out to 563.7, a caption 9 dp
 * above each, a brand dot on the recommended one. Presentation only: [shown] is the wheel to draw (null: none, and
 * the one that was showing leaves), [holdKey] the key under the finger.
 *
 * Motion: the keys pop in one by one (300 ms, spring curve, 30 ms apart) starting 120 ms after the arcs; the key
 * under the finger turns to ink in 200 ms and grows to 1.06 on the spring curve; when the finger lifts they leave
 * together at 0.7× the entrance. Under [reduced] motion nothing scales: a 120 ms fade in and out.
 *
 * Restraint (R5): no sound and no vibration, here or anywhere in the wheel. The answer to the finger is what it
 * sees: colour and size.
 */
@Composable
internal fun WheelKeys(shown: WheelHold?, holdKey: String?, palette: WheelPalette, reduced: Boolean) {
  val context = LocalContext.current
  // The wheel that is leaving keeps its keys until they have faded.
  val kept = remember { arrayOfNulls<WheelHold>(1) }
  if (shown != null) kept[0] = shown
  val wheel = shown ?: kept[0]
  val appear = remember { List(VoiceWheel.KEYS) { Animatable(0f) } }
  LaunchedEffect(shown?.gestureId) {
    val timing = FusionTokens.Timing
    if (shown != null) {
      appear.forEach { it.snapTo(0f) }
      coroutineScope {
        appear.forEachIndexed { index, key ->
          launch {
            if (reduced) key.animateTo(1f, tween(timing.reducedFade, easing = LinearEasing))
            else {
              delay(WheelController.APPEAR_AFTER_MS + index.toLong() * timing.keyStagger)
              key.animateTo(1f, tween(timing.keyAppear, easing = FusionTokens.Motion.spring))
            }
          }
        }
      }
    } else {
      coroutineScope {
        val leave = if (reduced) timing.reducedFade else (timing.keyAppear * timing.exitFactor).toInt()
        appear.forEach { key -> launch { key.animateTo(0f, tween(leave, easing = if (reduced) LinearEasing else FusionTokens.Motion.ease)) } }
      }
      kept[0] = null
    }
  }
  if (wheel == null) return

  val selected = if (shown != null && holdKey != null) wheel.layout.keys.indexOfFirst { it.id == holdKey } else -1
  val colour = List(VoiceWheel.KEYS) { index ->
    animateFloatAsState(if (index == selected) 1f else 0f, tween(FusionTokens.Timing.selectColor, easing = FusionTokens.Motion.ease), label = "wheelKeyColour")
  }
  val grow = List(VoiceWheel.KEYS) { index ->
    animateFloatAsState(if (index == selected) 1f else 0f,
      tween(if (reduced) 0 else FusionTokens.Timing.selectScale, easing = FusionTokens.Motion.spring), label = "wheelKeyScale")
  }
  val captions = wheel.layout.keys.map { stringResource(WheelWords.label(it, wheel.slot.item)) }
  val icons = wheel.layout.keys.map { WheelIcon.of(it, wheel.slot.item) }
  val recommended = wheel.layout.keys.indexOf(WheelKey.Rec)
  val fonts = rememberCaptionFonts(context)
  val measurer = rememberTextMeasurer()
  val density = LocalDensity.current
  val shadowPaint = remember { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG) }
  val faceClip = remember { Path() }

  BoxWithConstraints(Modifier.fillMaxSize()) {
    val width = constraints.maxWidth.toFloat()
    val height = constraints.maxHeight.toFloat()
    if (width <= 0f || height <= 0f) return@BoxWithConstraints
    val geometry = remember(width, height) { VoiceWheel(width, height) }
    val unit = geometry.unit
    val type = FusionTokens.Type.wheelKey
    val layouts = remember(captions, unit, density.density, density.fontScale, fonts) {
      // Captions scale with the wheel, and with the user's font size only as far as the 80 dp between keys allows.
      val scale = unit * density.fontScale.coerceAtMost(MAX_FONT_SCALE) / (density.density * density.fontScale)
      captions.map { text ->
        val cjk = text.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN }
        measurer.measure(text, TextStyle(fontFamily = if (cjk) fonts.cjk else fonts.latin, fontWeight = FontWeight.Medium,
          fontSize = (type.size.value * scale).sp, lineHeight = (type.lineHeight.value * scale).sp,
          letterSpacing = if (cjk) 0.em else FusionTokens.Family.latinLetterSpacing.em),
          overflow = TextOverflow.Ellipsis, softWrap = false, maxLines = 1,
          constraints = Constraints(maxWidth = (CAPTION_MAX_WIDTH * unit).roundToInt().coerceAtLeast(1)))
      }
    }
    Canvas(Modifier.fillMaxSize()) {
      val size = FusionTokens.Size.Wheel
      for (index in 0 until VoiceWheel.KEYS) {
        val shownBy = appear[index].value
        if (shownBy <= 0.001f) continue
        val alpha = shownBy.coerceIn(0f, 1f)
        val pop = if (reduced) 1f else FusionTokens.Timing.actionBarFromScale + (1f - FusionTokens.Timing.actionBarFromScale) * shownBy
        val scale = pop * (1f + (size.selectedScale - 1f) * grow[index].value)
        val on = colour[index].value
        val center = Offset(geometry.keyX(index), geometry.keyY(index))
        withTransform({ scale(scale, scale, pivot = center) }) {
          drawKey(center, geometry.keyRadius, unit, lerp(palette.key, palette.keyOn, on), palette, alpha, shadowPaint, faceClip)
          drawIcon(icons[index], center, ICON * unit, lerp(palette.icon, palette.iconOn, on), alpha)
          if (index == recommended) {
            val dot = Offset(center.x + geometry.keyRadius - (DOT_INSET + size.recommendDot.value / 2f) * unit,
              center.y - geometry.keyRadius + (DOT_INSET + size.recommendDot.value / 2f) * unit)
            drawCircle(palette.dotRing, (size.recommendDot.value / 2f + size.recommendDotRing.value) * unit, dot, alpha = alpha)
            drawCircle(palette.dot, size.recommendDot.value / 2f * unit, dot, alpha = alpha)
          }
          drawCaption(layouts[index], center, geometry.keyRadius + size.labelAbove.value * unit, lerp(palette.label, palette.labelOn, on), alpha)
        }
      }
    }
  }
}

/** Icon box, board dp. */
private const val ICON = 24f
/** The recommended dot sits this far in from the key's right and top edges, board dp (board: `right:6px;top:6px`). */
private const val DOT_INSET = 6f
/** A caption may be this wide, board dp: the keys are 80 apart. */
private const val CAPTION_MAX_WIDTH = 78f
private const val MAX_FONT_SCALE = 1.15f

/**
 * One key's face: its shadow, the translucent fill, and the 1 dp line just inside its edge. The shadow is drawn
 * only outside the face, as a CSS box shadow is: under a translucent fill it would grey the glass.
 */
private fun DrawScope.drawKey(
  center: Offset, radius: Float, unit: Float, fill: Color, palette: WheelPalette, alpha: Float,
  shadowPaint: android.graphics.Paint, faceClip: Path,
) {
  for (shadow in palette.shadow) {
    val at = Offset(center.x + shadow.x * unit, center.y + shadow.y * unit)
    // A shadow with no blur is a plain ring of its spread around the face (the dark theme's 1 px separation).
    if (shadow.blur <= 0f) {
      if (shadow.spread > 0f) drawCircle(Color(shadow.color), radius + shadow.spread * unit / 2f, at, alpha = alpha, style = Stroke(shadow.spread * unit))
      continue
    }
    faceClip.reset()
    faceClip.addOval(Rect(center, radius))
    clipPath(faceClip, ClipOp.Difference) {
      drawIntoCanvas { canvas ->
        // The disc itself is clipped away; what is left is its shadow. CSS blur b is a Gaussian of sigma b / 2, a
        // shadow layer of radius r has sigma about 0.577 r.
        shadowPaint.color = android.graphics.Color.BLACK
        shadowPaint.setShadowLayer(shadow.blur * unit * 0.87f, shadow.x * unit, shadow.y * unit,
          Color(shadow.color).let { it.copy(alpha = it.alpha * alpha) }.toArgb())
        canvas.nativeCanvas.drawCircle(center.x, center.y, radius + shadow.spread * unit, shadowPaint)
      }
    }
  }
  drawCircle(fill, radius, center, alpha = alpha)
  val rim = (FusionTokens.Size.Wheel.keyRim.value * unit).coerceAtLeast(1f)
  drawCircle(palette.rim, radius - rim / 2f, center, alpha = alpha, style = Stroke(rim))
}

private fun DrawScope.drawIcon(icon: WheelIcon, center: Offset, side: Float, tint: Color, alpha: Float) {
  val scale = side / icon.viewport
  withTransform({
    translate(center.x - side / 2f, center.y - side / 2f)
    scale(scale, scale, pivot = Offset.Zero)
  }) {
    if (icon.stroke > 0f) drawPath(icon.path, tint, alpha = alpha, style = Stroke(icon.stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
    else drawPath(icon.path, tint, alpha = alpha)
  }
}

/** The caption, centred on the key, its box ending [above] px over the key's centre. */
private fun DrawScope.drawCaption(layout: TextLayoutResult, center: Offset, above: Float, colour: Color, alpha: Float) {
  drawText(layout, color = colour, topLeft = Offset(center.x - layout.size.width / 2f, center.y - above - layout.size.height), alpha = alpha)
}

private class CaptionFonts(val latin: FontFamily, val cjk: FontFamily)

/** Hanken Grotesk and Noto Sans SC at 500, the fonts the app already registers (res/font), looked up by name. */
@SuppressLint("DiscouragedApi")
@Composable
private fun rememberCaptionFonts(context: Context): CaptionFonts = remember(context) {
  fun family(name: String): FontFamily {
    val id = context.resources.getIdentifier(name, "font", context.packageName)
    return if (id == 0) FontFamily.SansSerif else FontFamily(Font(id, FontWeight.Medium))
  }
  CaptionFonts(family("hanken_grotesk_medium"), family("noto_sans_sc_medium"))
}

@Composable
internal fun rememberReducedMotion(context: Context): Boolean = remember(context) {
  FusionMotion.reduced(Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f),
    ValueAnimator.areAnimatorsEnabled())
}
