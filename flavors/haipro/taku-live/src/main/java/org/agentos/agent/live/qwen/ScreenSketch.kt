package org.agentos.agent.live.qwen

import org.agentos.agent.live.control.ScreenOutline
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** One picture's brightness, to tell whether the screen moved or an action did anything. */
internal class ScreenSketch(
    luma: ByteBuffer,
    private val stride: Int,
    width: Int,
    height: Int,
) {
    private val columns = width / CELL
    private val cells = ByteArray(columns * (height / CELL))

    private val tileColumns = width / TILE
    private val tileRows = height / TILE
    private val pixels = ByteArray(stride * tileRows * TILE - (stride - width)).also { luma.duplicate().get(it) }

    /** The average brightness of every small tile: no pixel is left out. Most pictures are never asked for it. */
    private val tiles by lazy(LazyThreadSafetyMode.NONE) {
        ByteArray(tileColumns * tileRows) { tile ->
            val corner = tile / tileColumns * TILE * stride + tile % tileColumns * TILE
            var sum = 0
            for (y in 0 until TILE) for (x in 0 until TILE) sum += pixels[corner + y * stride + x].toInt() and 255
            (sum / (TILE * TILE)).toByte()
        }
    }

    init {
        for (i in cells.indices) {
            cells[i] = pixels[(i / columns * CELL + CELL / 2) * stride + i % columns * CELL + CELL / 2]
        }
    }

    /** Cells that differ clearly. */
    private fun changes(other: ScreenSketch): Int {
        if (other.cells.size != cells.size) return cells.size
        return cells.indices.count { abs((cells[it].toInt() and 255) - (other.cells[it].toInt() and 255)) >= CONTRAST }
    }

    /** The same content. A clock that moved on or a blinking cursor still counts as the same. */
    fun same(other: ScreenSketch) = changes(other) <= SMALL

    /** No page is sliding and nothing large is loading. A spinner or a progress bar may still turn. */
    fun still(other: ScreenSketch) = changes(other) <= maxOf(SMALL, cells.size / 200)

    /**
     * Nothing to see again: not a digit, not a tick, not a cursor. Only the clock's line at the top does not count, and the
     * slow glow that the phone itself draws along the edges.
     */
    fun identical(other: ScreenSketch): Boolean {
        if (other.tileRows != tileRows || other.tileColumns != tileColumns) return false
        val edge = tileColumns / EDGE
        for (row in tileRows / STATUS_BAR until tileRows) {
            for (column in 0 until tileColumns) {
                val change = abs((tiles[row * tileColumns + column].toInt() and 255) - (other.tiles[row * tileColumns + column].toInt() and 255))
                val glows = minOf(column, tileColumns - 1 - column, tileRows - 1 - row) < edge
                if (change > if (glows) CONTRAST else FAINT) return false
            }
        }
        return true
    }

    private companion object {
        const val TILE = 4

        /** Of the brightness: less than one thin stroke of grey text changes in a tile. */
        const val FAINT = 3
        const val STATUS_BAR = 20
        const val EDGE = 20
        const val CELL = 8
        const val CONTRAST = 24
        const val SMALL = 4
    }
}

/** What the model decides on. */
internal class ScreenPicture(
    val jpeg: ByteArray,
    val sketch: ScreenSketch,
    /** Wall clock before the capture. */
    val takenAt: Long,
    /** The state of the screen it shows, see [org.agentos.agent.live.control.FrameFence]. */
    val number: Long = 0,
    val outline: ScreenOutline? = null,
    /** The same for less, when [outline] already tells everything that can be read in it. */
    val small: ByteArray? = null,
) {
    companion object {
        /**
         * A picture costs one token for each 32 by 32 pixels, again with every answer while it stays in the conversation.
         * At 384 by 864, half the price of the full picture, the model hit every one of 30 targets, from settings to the
         * keys of a keyboard, and read every line of small print. The service's own way to save, `representation_compact`,
         * costs half of that again, but the model misread three lines of seven.
         */
        private const val MOST_TOKENS = 324

        /**
         * For a picture that comes with a list of its controls. In the same test as without one, with smaller targets, the
         * model hit all that are in the list within 1 pixel of their middle instead of 14, whatever the size of the
         * picture. What is not in the list it still found at this size, but not at 60 tokens.
         */
        const val SMALL_TOKENS = 144
        private const val PATCH = 32

        /** How large to send a picture of this size. */
        fun size(
            width: Int,
            height: Int,
            tokens: Int = MOST_TOKENS,
        ): Pair<Int, Int> {
            val scale = minOf(1.0, sqrt(tokens * PATCH * PATCH / (width.toDouble() * height)))

            fun patches(size: Int) = (size * scale / PATCH).roundToInt().coerceAtLeast(1) * PATCH
            return patches(width) to patches(height)
        }
    }
}
