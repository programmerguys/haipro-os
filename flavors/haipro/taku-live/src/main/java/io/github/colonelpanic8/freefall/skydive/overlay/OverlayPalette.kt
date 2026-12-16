package io.github.colonelpanic8.freefall.skydive.overlay

import android.graphics.Color

internal object OverlayPalette {
    // The system's island: near-black cards with white text, and its white counterpart.
    const val SURFACE = 0xFF1B1B1B.toInt()
    const val LIGHT_CARD = 0xFFFFFFFF.toInt()

    const val TEXT = 0xFFFFFFFF.toInt()
    const val DARK_TEXT = 0xFF1B1B1B.toInt()

    const val BLUE = 0xFF73B4FF.toInt()
    private const val ORANGE = 0xFFFF873E.toInt()

    // One accent for every touch: Main/Brand.
    const val FEEDBACK_RING = 0xFFFF5A1F.toInt()
    const val FEEDBACK_DOT = 0xFFFF5A1F.toInt()

    val INK_PALETTE =
        mapOf(
            "primary" to BLUE,
            "cyan" to Color.CYAN,
            "blue" to 0xFF4094FF.toInt(),
            "green" to 0xFF33D973.toInt(),
            "red" to 0xFFFF4040.toInt(),
            "yellow" to 0xFFFFD926.toInt(),
            "orange" to ORANGE,
            "purple" to 0xFFB859FF.toInt(),
            "pink" to 0xFFFF6BB8.toInt(),
            "magenta" to Color.MAGENTA,
            "white" to Color.WHITE,
            "black" to Color.BLACK,
            "gray" to Color.GRAY,
        )
}
