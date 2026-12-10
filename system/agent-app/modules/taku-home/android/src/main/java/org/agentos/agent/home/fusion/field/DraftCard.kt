// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.field

import android.annotation.SuppressLint
import android.content.Context
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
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
import androidx.compose.foundation.clickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.text.BasicText
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import org.agentos.agent.home.R
import org.agentos.agent.home.fusion.core.FusionShadow
import org.agentos.agent.home.fusion.core.FusionTokens
import org.agentos.agent.home.fusion.core.FusionType

/** Light or dark colours for the card (contract §2.2), picked by `FusionAppearance` for an over-app surface. */
internal data class DraftColors(
  val surface: Color, val text: Color, val text2: Color, val text3: Color, val line2: Color, val control: Color,
  val inverse: Color, val onInverse: Color, val brand: Color, val error: Color, val shadow: List<FusionShadow>,
) {
  companion object {
    val Light = DraftColors(FusionTokens.Light.glassStrong, FusionTokens.Light.text, FusionTokens.Light.text2, FusionTokens.Light.text3,
      FusionTokens.Light.line2, FusionTokens.Light.control, FusionTokens.Light.inverse, FusionTokens.Light.onInverse, FusionTokens.Light.brand,
      FusionTokens.Light.error, FusionTokens.LightShadow.float)
    val Dark = DraftColors(FusionTokens.Dark.glassStrong, FusionTokens.Dark.text, FusionTokens.Dark.text2, FusionTokens.Dark.text3,
      FusionTokens.Dark.line2, FusionTokens.Dark.control, FusionTokens.Dark.inverse, FusionTokens.Dark.onInverse, FusionTokens.Dark.brand,
      FusionTokens.Dark.error, FusionTokens.DarkShadow.float)
  }
}

/** Layout numbers the board's CSS sets for the card and its pill buttons that tokens.json has no entry for (yet). */
internal object DraftLayout {
  /** `.draft-h` gap between the dot and the words. */
  val headGap = 8.dp
  /** `.draft p` margin: 10 above the body, 14 below. */
  val bodyTop = 10.dp
  val bodyBottom = 14.dp
  /** `.btn`: 40 high, 18 each side, 8 apart. */
  val buttonHeight = 40.dp
  val buttonPadding = 18.dp
  val buttonGap = 8.dp
  /** The error line sits 4 under the body (§2.7.3 `failed`, 补定). */
  val errorTop = 4.dp
}

/**
 * The draft card (contract §2.4 / §2.7.3, reference frame b2): the draft as it will go into the other app, 「插入」
 * and 「重写」, and 「不会替你发送」. Nothing on it sends; Insert only asks the broker to put the text at the cursor.
 */
@Composable
internal fun DraftCard(
  card: DraftController.Card,
  colors: DraftColors,
  reducedMotion: Boolean,
  maxBodyHeight: Dp,
  onInsert: () -> Unit,
  onRewrite: () -> Unit,
  /** The swipe passed 48 dp: true when the card is leaving, false when it stays (it then springs back). */
  onSwipe: () -> Boolean,
  onTouch: () -> Unit,
) {
  val context = LocalContext.current
  val density = LocalDensity.current
  val scope = rememberCoroutineScope()
  val dismissPx = with(density) { FusionTokens.Size.Draft.swipeDismiss.toPx() }
  val radius = FusionTokens.Size.Draft.radius
  val inserting = card.phase == DraftController.Phase.Inserting
  val rewriting = card.phase == DraftController.Phase.Rewriting
  val failed = card.phase == DraftController.Phase.Failed
  // How far the card is pulled down, px. Synchronous state (no coroutine per delta), capped so the card never slides
  // more than 2 × the dismiss distance out of its window, and always back at 0 unless the card is leaving.
  val swipe = remember { SwipeDown(dismissPx * 2) }
  val settle: () -> Unit = {
    scope.launch {
      if (!swipe.locked && swipe.pull >= dismissPx && onSwipe()) return@launch
      swipe.springBack()
    }
  }
  SideEffect { swipe.locked = inserting }
  // Writing started mid-pull (or a stale offset survived): never leave the card where the finger left it.
  LaunchedEffect(inserting) { if (inserting) swipe.springBack() }
  // The body scrolls only when it overflows; once it is at the top, the rest of a downward drag pulls the card.
  val currentSettle by rememberUpdatedState(settle)
  val nested = remember(swipe) { swipe.connection { currentSettle() } }
  val dismissLabel = stringResource(R.string.fusion_field_swipe)
  Box(
    Modifier
      .fillMaxWidth()
      .offset { IntOffset(0, swipe.pull.roundToInt()) }
      .graphicsLayer {
        // Fades as it is pulled, so the part sliding out of the window does not end on a hard edge. ModulateAlpha:
        // no offscreen buffer, which would clip the shadow drawn outside the card's bounds.
        alpha = 1f - 0.5f * (swipe.pull / swipe.max).coerceIn(0f, 1f)
        compositingStrategy = CompositingStrategy.ModulateAlpha
      }
      .semantics {
        if (!inserting) customActions = listOf(CustomAccessibilityAction(dismissLabel) { onSwipe() })
      }
      .nestedScroll(nested)
      .draggable(
        orientation = Orientation.Vertical,
        enabled = !inserting,
        state = rememberDraggableState { delta -> swipe.drag(delta) },
        onDragStarted = { onTouch() },
        onDragStopped = { settle() },
      )
      .drawBehind { drawShadows(colors.shadow, radius.toPx(), colors.surface) }
      .clip(RoundedCornerShape(radius))
      .background(colors.surface)
      .drawBehind {
        // The dashed inner frame: inset 5, 1.5 wide, radius 19, dashes 4 / 4 (补定), line2.
        val inset = FusionTokens.Size.Draft.dashInset.toPx()
        val width = FusionTokens.Size.Draft.dashWidth.toPx()
        val half = width / 2
        drawRoundRect(
          color = colors.line2,
          topLeft = Offset(inset + half, inset + half),
          size = Size(size.width - 2 * (inset + half), size.height - 2 * (inset + half)),
          cornerRadius = CornerRadius(FusionTokens.Size.Draft.dashRadius.toPx()),
          style = Stroke(width = width, pathEffect = PathEffect.dashPathEffect(
            floatArrayOf(FusionTokens.Size.Draft.dashOn.toPx(), FusionTokens.Size.Draft.dashOff.toPx()))),
        )
      }
      .padding(FusionTokens.Size.Draft.padding),
  ) {
    Column(Modifier.fillMaxWidth()) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(FusionTokens.Size.Draft.dot).clip(CircleShape).background(colors.brand))
        Spacer(Modifier.width(DraftLayout.headGap))
        val draftWord = stringResource(R.string.fusion_field_draft)
        val into = stringResource(R.string.fusion_field_goes_into, card.draft.app)
        val head = "$draftWord · $into"
        BasicText(
          buildAnnotatedString {
            withStyle(SpanStyle(color = colors.text)) { append(draftWord) }
            withStyle(SpanStyle(color = colors.text2)) { append(" · $into") }
          },
          style = textStyle(context, FusionTokens.Type.draftHead, head, colors.text2),
          maxLines = 1,
        )
      }
      Spacer(Modifier.height(DraftLayout.bodyTop))
      val bodyAlpha by animateFloatAsState(if (rewriting) 0.48f else 1f, tween(FusionTokens.Timing.selectColor), label = "draft-body")
      val bodyScroll = rememberScrollState()
      BasicText(
        card.draft.text,
        style = textStyle(context, FusionTokens.Type.draftBody, card.draft.text, colors.text),
        modifier = Modifier
          .fillMaxWidth()
          .heightIn(min = FusionTokens.Size.Draft.bodyMinHeight, max = maxBodyHeight)
          .verticalScroll(bodyScroll, enabled = bodyScroll.maxValue > 0)
          .alpha(bodyAlpha),
      )
      val reason = DraftController.reason(card.error, card.copied)
      if (reason != null && (failed || card.phase == DraftController.Phase.Proposed)) {
        Spacer(Modifier.height(DraftLayout.errorTop))
        val words = stringResource(reasonText(reason))
        BasicText(words, style = textStyle(context, FusionTokens.Type.draftNote, words, colors.error))
      }
      Spacer(Modifier.height(DraftLayout.bodyBottom))
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(DraftLayout.buttonGap)) {
        val insertLabel = stringResource(if (failed) R.string.fusion_field_retry else R.string.fusion_field_insert)
        val writing = stringResource(R.string.fusion_field_inserting)
        PillButton(
          label = insertLabel, background = colors.inverse, foreground = colors.onInverse, enabled = !inserting && !rewriting,
          busy = inserting, busyDescription = writing, reducedMotion = reducedMotion, context = context, onTouch = onTouch, onClick = onInsert,
        )
        PillButton(
          label = stringResource(R.string.fusion_field_rewrite), background = colors.control, foreground = colors.text,
          enabled = !inserting && !rewriting && card.draft.conversationId.isNotEmpty(), busy = false, busyDescription = "",
          reducedMotion = reducedMotion, context = context, onTouch = onTouch, onClick = onRewrite,
        )
        Spacer(Modifier.weight(1f))
        val note = stringResource(R.string.fusion_field_never_sends)
        BasicText(note, style = textStyle(context, FusionTokens.Type.draftNote, note, colors.text3), maxLines = 1)
      }
    }
  }
}

/**
 * The card's pull-down: [pull] in px, 0 … [max]. Fed by the card's own drag and by the body's leftover scroll
 * ([connection]); [locked] (inserting) ignores both. Main thread only (Compose input and effects).
 */
internal class SwipeDown(val max: Float) {
  var pull by mutableFloatStateOf(0f)
    private set
  var locked = false

  /** One drag delta (down is positive); answers what it used. */
  fun drag(delta: Float): Float {
    if (locked) return 0f
    val next = (pull + delta).coerceIn(0f, max)
    val used = next - pull
    pull = next
    return used
  }

  suspend fun springBack() {
    if (pull == 0f) return
    animate(pull, 0f, animationSpec = tween(FusionTokens.Timing.reducedFade)) { value, _ -> pull = value }
  }

  fun connection(settle: () -> Unit) = object : NestedScrollConnection {
    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
      // Finger going back up while the card is pulled down: lift the card before the body scrolls.
      if (source != NestedScrollSource.UserInput || available.y >= 0f || pull <= 0f) return Offset.Zero
      return Offset(0f, drag(available.y))
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
      // The body is at its top and the finger still goes down: the rest pulls the card.
      if (source != NestedScrollSource.UserInput || available.y <= 0f) return Offset.Zero
      return Offset(0f, drag(available.y))
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
      if (pull <= 0f) return Velocity.Zero
      settle()
      return available
    }
  }
}

@Composable
private fun PillButton(
  label: String, background: Color, foreground: Color, enabled: Boolean, busy: Boolean, busyDescription: String,
  reducedMotion: Boolean, context: Context, onTouch: () -> Unit, onClick: () -> Unit,
) {
  val interaction = remember { MutableInteractionSource() }
  val pressed by interaction.collectIsPressedAsState()
  val scale by animateFloatAsState(if (pressed && enabled) FusionTokens.Size.pressScale else 1f,
    tween(FusionTokens.Timing.pressScale), label = "pill-press")
  LaunchedEffect(pressed) { if (pressed) onTouch() }
  Box(
    Modifier
      .height(DraftLayout.buttonHeight)
      .graphicsLayer { scaleX = scale; scaleY = scale }
      .clip(RoundedCornerShape(percent = 50))
      .background(background)
      .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
      .semantics { if (busy) contentDescription = busyDescription }
      .padding(horizontal = DraftLayout.buttonPadding),
    contentAlignment = Alignment.Center,
  ) {
    // Busy keeps the label's width (so the row does not jump) and draws three dots over it.
    BasicText(label, style = textStyle(context, FusionTokens.Type.button, label, foreground), modifier = Modifier.alpha(if (busy) 0f else 1f))
    if (busy) BusyDots(foreground, reducedMotion)
  }
}

@Composable
private fun BusyDots(color: Color, reducedMotion: Boolean) {
  val phase = if (reducedMotion) null else rememberInfiniteTransition(label = "draft-busy")
    .animateFloat(0f, 3f, infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart), label = "draft-busy-phase")
  Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
    for (i in 0 until 3) {
      val lit = phase?.value?.let { it.toInt() == i } ?: true
      Box(Modifier.size(5.dp).clip(CircleShape).background(color.copy(alpha = if (lit) 1f else 0.4f)))
    }
  }
}

/**
 * Each layer of a CSS box-shadow under the card. A blurred layer is the platform shadow of a rounded rect painted in
 * the card's own colour (the card is drawn over it); a layer with no blur is a ring of `spread` (Dark's 1 px rim).
 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawShadows(layers: List<FusionShadow>, radius: Float, surface: Color) {
  drawIntoCanvas { canvas ->
    for (layer in layers) {
      val spread = layer.spread * density
      val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
      if (layer.blur > 0f) {
        paint.color = surface.copy(alpha = 1f).toArgb()
        paint.setShadowLayer(layer.blur * density / 2f, layer.x * density, layer.y * density, layer.color)
        canvas.nativeCanvas.drawRoundRect(-spread, -spread, size.width + spread, size.height + spread,
          radius + spread, radius + spread, paint)
      } else if (spread > 0f) {
        paint.color = layer.color
        paint.style = android.graphics.Paint.Style.STROKE
        paint.strokeWidth = spread
        val o = spread / 2f
        canvas.nativeCanvas.drawRoundRect(-o, -o, size.width + o, size.height + o, radius + o, radius + o, paint)
      }
    }
  }
}

private fun reasonText(reason: DraftController.Reason): Int = when (reason) {
  DraftController.Reason.Copied -> R.string.fusion_field_error_copied
  DraftController.Reason.TargetChanged -> R.string.fusion_field_error_target_changed
  DraftController.Reason.Ambiguous -> R.string.fusion_field_error_ambiguous
  DraftController.Reason.NotWritable -> R.string.fusion_field_error_not_writable
  DraftController.Reason.Readback -> R.string.fusion_field_error_readback
  DraftController.Reason.Busy -> R.string.fusion_field_error_busy
  DraftController.Reason.Timeout -> R.string.fusion_field_error_timeout
  DraftController.Reason.RewriteTimeout -> R.string.fusion_field_error_rewrite_timeout
  DraftController.Reason.RewriteUnavailable -> R.string.fusion_field_error_rewrite_unavailable
  DraftController.Reason.Other -> R.string.fusion_field_error_other
}

private val noTrim = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)

/**
 * A token's style with the right face for [text]: Noto Sans SC when it has Han characters (Chinese at 0 tracking),
 * Hanken Grotesk otherwise (−1 %). Faces come from the app's res/font (expo-font), looked up by name.
 */
private fun textStyle(context: Context, type: FusionType, text: String, color: Color): TextStyle {
  val chinese = text.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN }
  val medium = type.weight >= 500
  val name = if (chinese) (if (medium) "noto_sans_sc_medium" else "noto_sans_sc_regular")
    else (if (medium) "hanken_grotesk_medium" else "hanken_grotesk_regular")
  val weight = if (medium) FontWeight.Medium else FontWeight.Normal
  return TextStyle(
    color = color, fontSize = type.size, lineHeight = type.lineHeight, fontWeight = weight,
    fontFamily = font(context, name, weight) ?: FontFamily.SansSerif,
    letterSpacing = if (chinese) 0.em else FusionTokens.Family.latinLetterSpacing.em, lineHeightStyle = noTrim,
  )
}

@SuppressLint("DiscouragedApi")
private fun font(context: Context, name: String, weight: FontWeight): FontFamily? {
  val id = context.resources.getIdentifier(name, "font", context.packageName)
  return if (id == 0) null else FontFamily(Font(id, weight))
}

