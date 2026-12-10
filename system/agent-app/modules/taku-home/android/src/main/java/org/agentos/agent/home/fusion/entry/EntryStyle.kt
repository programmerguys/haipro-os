// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.entry

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.em
import org.agentos.agent.home.fusion.core.FusionAppearance
import org.agentos.agent.home.fusion.core.FusionHost
import org.agentos.agent.home.fusion.core.FusionTokens
import org.agentos.agent.home.fusion.core.FusionType

/** The colours an over-app entry surface (the share card) uses, for the theme [FusionAppearance] picks. */
internal data class EntryColors(
  val card: Color, val page: Color, val inverse: Color, val onInverse: Color, val control: Color,
  val text: Color, val text2: Color, val text3: Color, val scrim: Color, val dark: Boolean,
) {
  companion object {
    val light = FusionTokens.Light.let { EntryColors(it.card, it.page, it.inverse, it.onInverse, it.control, it.text, it.text2, it.text3, it.scrim, false) }
    val dark = FusionTokens.Dark.let { EntryColors(it.card, it.page, it.inverse, it.onInverse, it.control, it.text, it.text2, it.text3, it.scrim, true) }

    /** Over another app: `fusion.appearance.params` `overApp` (default: follow the system's dark mode). */
    fun resolve(context: Context): EntryColors {
      val systemDark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
      val theme = try {
        FusionAppearance.resolve(FusionAppearance.Surface.OverApp, systemDark, chatDark = false, policy = FusionHost.policy)
      } catch (_: Exception) {
        if (systemDark) FusionAppearance.Theme.Dark else FusionAppearance.Theme.Light
      }
      return if (theme == FusionAppearance.Theme.Dark) dark else light
    }
  }
}

/** A [FusionType] as a Compose style with the app's registered fonts (Hanken Grotesk; CJK falls back to Noto). */
@Composable
internal fun rememberEntryStyle(type: FusionType, color: Color): TextStyle {
  val context = LocalContext.current
  return remember(type, color) {
    val weight = if (type.weight >= 500) FontWeight.Medium else FontWeight.Normal
    val family = font(context, if (type.weight >= 500) "hanken_grotesk_medium" else "hanken_grotesk_regular", weight)
    TextStyle(
      fontFamily = family ?: FontFamily.SansSerif, fontWeight = weight, fontSize = type.size, lineHeight = type.lineHeight,
      letterSpacing = FusionTokens.Family.latinLetterSpacing.em, color = color,
      lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
    )
  }
}

@SuppressLint("DiscouragedApi")
private fun font(context: Context, name: String, weight: FontWeight): FontFamily? {
  val id = context.resources.getIdentifier(name, "font", context.packageName)
  return if (id == 0) null else FontFamily(Font(id, weight))
}

/**
 * The few glyphs FM-4 draws, on a 24 viewport, stroked 1.8 with round caps like the board's stand-ins (the design
 * system's own bookmark / link / file drawings are not in this repo). [Mark] is the Taku flag with its ember dot.
 */
internal enum class EntryIcon(val viewport: Float, val data: String, val stroke: Float) {
  Bookmark(24f, "M7 3.8h10a1.2 1.2 0 0 1 1.2 1.2v15.2l-6.2-4.4-6.2 4.4V5a1.2 1.2 0 0 1 1.2-1.2z", 1.8f),
  Translate(24f, "M3.5 6.5h9.5M8.2 4.2v2.3M11.2 6.5c-.7 3.5-3 6.3-6.7 7.9M5.9 9.6c1 2 2.8 3.6 5.2 4.6M12.6 20.2l3.7-8.7 3.7 8.7M13.8 17.5h5", 1.8f),
  Link(24f, "M10 14a4.5 4.5 0 0 0 6.4 0l3-3a4.5 4.5 0 0 0-6.4-6.4l-1.1 1.1M14 10a4.5 4.5 0 0 0-6.4 0l-3 3a4.5 4.5 0 0 0 6.4 6.4l1.1-1.1", 1.8f),
  Text(24f, "M5 6h14M5 10.5h14M5 15h9M5 19.5h6", 1.8f),
  File(24f, "M13.5 3.5H7.2A1.7 1.7 0 0 0 5.5 5.2v13.6a1.7 1.7 0 0 0 1.7 1.7h9.6a1.7 1.7 0 0 0 1.7-1.7V8.5zM13.5 3.5v5h5", 1.8f),
  Image(24f, "M5.2 4.5h13.6a1.7 1.7 0 0 1 1.7 1.7v11.6a1.7 1.7 0 0 1-1.7 1.7H5.2a1.7 1.7 0 0 1-1.7-1.7V6.2a1.7 1.7 0 0 1 1.7-1.7zM3.8 16.5l4.6-4.6 3.6 3.6 2.6-2.6 5.6 5.6M15.5 9.2h.01", 1.8f),
  Expand(24f, "M14 4.5h5.5V10M10 19.5H4.5V14M19.5 4.5l-6 6M4.5 19.5l6-6", 1.8f),
  Check(24f, "M5 12.5l4.5 4.5L19 7.5", 2.2f),
  Mark(214f, "M108.939 36.2588C107.769 36.2791 106.386 37.4337 103.622 39.7441L30.6357 100.748C29.9327 101.336 29.5813 101.63 29.3291 101.99C29.1058 102.309 28.9407 102.665 28.8408 103.041C28.728 103.466 28.7297 103.924 28.7334 104.841L28.9268 152.732C28.9413 156.335 28.9487 158.137 29.6875 159.045C30.3298 159.834 31.2997 160.285 32.3174 160.268C33.4881 160.247 34.8704 159.092 37.6348 156.781L110.621 95.7773C111.324 95.1898 111.676 94.8961 111.928 94.5361C112.151 94.2171 112.317 93.8608 112.417 93.4844C112.53 93.0597 112.527 92.6015 112.523 91.6855L112.33 43.7939C112.315 40.1917 112.308 38.3898 111.569 37.4814C110.927 36.6919 109.957 36.2412 108.939 36.2588Z", 0f),
}

/** The Taku flag's colour on dark (the board's `#f3efe4`) and its dot (ember). */
internal val MARK_FLAG = Color(0xFFF3EFE4)

@Composable
internal fun EntryGlyph(icon: EntryIcon, size: Dp, tint: Color, modifier: Modifier = Modifier) {
  val path = remember(icon) { PathParser().parsePathString(icon.data).toPath() }
  Canvas(modifier.size(size)) {
    val s = this.size.width / icon.viewport
    scale(s, s, pivot = Offset.Zero) {
      if (icon == EntryIcon.Mark) {
        drawPath(path, MARK_FLAG)
        drawCircle(FusionTokens.Light.brand, radius = 42.9f, center = Offset(156.8f, 127.6f))
      } else {
        drawPath(path, tint, style = Stroke(width = icon.stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
      }
    }
  }
}
