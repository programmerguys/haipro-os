package org.agentos.agent.live.skydive.overlay

import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.ColorUtils
import org.agentos.agent.home.design.TakuColors

/** Colours of everything Taku Live draws over other apps, by their roles in the design system. */
internal object OverlayPalette {
    // What floats over other apps is the island's material, which is dark in both themes.
    private val taku = TakuColors.light

    /** Opaque, so that the words of the app never show through the label. */
    val CARD = ColorUtils.compositeColors(taku.islandSurface.toArgb(), taku.canvas.toArgb())
    val CARD_TEXT = taku.islandTextStrong.toArgb()
    val CARD_RIM = taku.strokeFrosted.toArgb()
    val LIGHT_CARD = taku.islandAction.toArgb()
    val LIGHT_CARD_TEXT = taku.islandActionText.toArgb()

    /** The one accent: what the assistant marks and touches. */
    val BRAND = taku.accentSend.toArgb()

    private val SKY = taku.workingGlow[1].toArgb()
    private val INDIGO = taku.workingGlow[3].toArgb()
    private val VIOLET = ColorUtils.blendARGB(INDIGO, taku.accentDestructive.toArgb(), 0.4f)
    private val ROSE = ColorUtils.blendARGB(taku.accentDestructive.toArgb(), taku.islandInk.toArgb(), 0.4f)

    /** A model asks for colours by name. Each name gets the nearest colour the system has. */
    val INK =
        mapOf(
            "primary" to BRAND,
            "orange" to BRAND,
            "red" to taku.accentDestructive.toArgb(),
            "green" to taku.accentPositive.toArgb(),
            "blue" to INDIGO,
            "cyan" to SKY,
            "yellow" to taku.voiceAurora[0].toArgb(),
            "purple" to VIOLET,
            "pink" to ROSE,
            "magenta" to ROSE,
            "white" to taku.islandInk.toArgb(),
            "black" to taku.surfaceInverse.toArgb(),
            "gray" to ColorUtils.blendARGB(taku.surfaceInverse.toArgb(), taku.islandInk.toArgb(), 0.5f),
        )

    /** Edge that keeps a mark visible on any app: light around dark colours, dark around light ones. */
    fun edge(color: Int) = if (ColorUtils.calculateLuminance(color) < LIGHT_INK) EDGE_LIGHT else EDGE_DARK

    private val EDGE_LIGHT = taku.islandTextStrong.toArgb()
    private val EDGE_DARK = taku.textPlaceholder.toArgb()
    private const val LIGHT_INK = 0.45
}
