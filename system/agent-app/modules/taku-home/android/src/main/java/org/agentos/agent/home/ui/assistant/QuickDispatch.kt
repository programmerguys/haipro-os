package org.agentos.agent.home.ui.assistant

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.agentos.agent.home.R
import org.agentos.agent.home.design.TakuIcon
import org.agentos.agent.home.design.TakuIcons
import org.agentos.agent.home.design.TakuSize
import org.agentos.agent.home.design.TakuSpacing
import org.agentos.agent.home.design.TakuTheme

/**
 * The long-press-power overlay (quick dispatch): the screenshot the message will carry as a small
 * chip with a remove button, and a phone-handset button that starts a Live call looking at the
 * screen. Typing or dictating and sending dispatches the task and collapses the overlay.
 */
internal object QuickDispatch {
  /** After a dispatch, the overlay collapses as soon as the submission is no longer in flight. */
  fun closesAfterDispatch(dispatched: Boolean, sending: Boolean): Boolean = dispatched && !sending

  /**
   * The chip shows only in quick dispatch, for a screenshot the gateway kept. It stays while the user dictates
   * (a side-key hold speaks into the bar): the message being spoken will carry it, and its `×` is the one place to
   * send the words without it.
   */
  fun showsScreenshot(quickDispatch: Boolean, attached: Boolean): Boolean = quickDispatch && attached

  /** The call button is offered only in quick dispatch, and not while dictating. */
  fun offersCall(quickDispatch: Boolean, dictating: Boolean): Boolean = quickDispatch && !dictating
}

/** The attached current-screen thumbnail; `×` sends the next message without it. */
@Composable
internal fun ScreenshotChip(image: Bitmap, onRemove: () -> Unit) {
  val colors = TakuTheme.colors
  val bitmap = remember(image) { image.asImageBitmap() }
  val attachedDesc = stringResource(R.string.assistant_current_screen_attached)
  val removeDesc = stringResource(R.string.assistant_remove_screenshot)
  val currentScreenLabel = stringResource(R.string.assistant_current_screen)
  Row(
    Modifier.padding(start = 4.dp).semantics { contentDescription = attachedDesc },
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(TakuSpacing.sm),
  ) {
    Box {
      Image(
        bitmap, contentDescription = null, contentScale = ContentScale.Crop,
        modifier = Modifier.padding(top = 6.dp, end = 6.dp).height(56.dp)
          .width((56f * image.width / image.height.coerceAtLeast(1)).coerceIn(28f, 96f).dp)
          .clip(RoundedCornerShape(8.dp)).border(1.dp, colors.strokeHairline, RoundedCornerShape(8.dp)),
      )
      Box(
        Modifier.align(Alignment.TopEnd).size(20.dp).clip(CircleShape).background(colors.surfaceInverse)
          .clickable(onClick = onRemove).semantics { contentDescription = removeDesc },
        contentAlignment = Alignment.Center,
      ) { TakuIcon(TakuIcons.Close, 10.dp, tint = colors.iconOnInverse) }
    }
    BasicText(currentScreenLabel, style = TakuTheme.type.bodySm.copy(color = colors.textPlaceholder), maxLines = 1)
  }
}

/** Phone handset, so it reads as "call" and never as dictation (that is the microphone). */
@Composable
internal fun PhoneHandsetIcon(size: Dp, tint: Color) {
  Canvas(Modifier.size(size)) {
    val s = this.size.width / 24f
    scale(s, s, pivot = Offset.Zero) { drawPath(PhoneHandset.path, tint) }
  }
}

private object PhoneHandset {
  // Classic receiver silhouette on a 24 grid: earpiece top-left, mouthpiece bottom-right.
  val path by lazy {
    PathParser().parsePathString(
      "M6.62 10.79C8.06 13.62 10.38 15.93 13.21 17.38L15.41 15.18C15.68 14.91 16.08 14.82 16.43 14.94" +
        "C17.55 15.31 18.76 15.51 20 15.51C20.55 15.51 21 15.96 21 16.51V20C21 20.55 20.55 21 20 21" +
        "C10.61 21 3 13.39 3 4C3 3.45 3.45 3 4 3H7.5C8.05 3 8.5 3.45 8.5 4C8.5 5.25 8.7 6.45 9.07 7.57" +
        "C9.18 7.92 9.1 8.31 8.82 8.59L6.62 10.79Z",
    ).toPath()
  }
}

/** Minimal round call button beside the send / dictate control. */
@Composable
internal fun CallButton(enabled: Boolean, onClick: () -> Unit) {
  val colors = TakuTheme.colors
  val callDesc = stringResource(R.string.assistant_call_about_screen)
  Box(
    Modifier.size(TakuSize.control).clip(CircleShape).background(colors.fillControl)
      .clickable(enabled = enabled, onClick = onClick)
      .semantics { contentDescription = callDesc },
    contentAlignment = Alignment.Center,
  ) {
    if (enabled) PhoneHandsetIcon(18.dp, colors.icon) else WorkingDots(ink = colors.textPrimary)
  }
}
