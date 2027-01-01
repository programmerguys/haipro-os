package org.agentos.agent.live.control

/** An area of the screen in physical pixels. [right] and [bottom] are no longer part of it. */
internal data class ScreenBox(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width get() = right - left
    val height get() = bottom - top
    val center get() = ScreenPoint((left + right) / 2, (top + bottom) / 2)
    private val size get() = maxOf(width, 0).toLong() * maxOf(height, 0)

    fun contains(point: ScreenPoint) = point.x in left until right && point.y in top until bottom

    /** Null when they have nothing in common. */
    fun cut(other: ScreenBox): ScreenBox? =
        ScreenBox(maxOf(left, other.left), maxOf(top, other.top), minOf(right, other.right), minOf(bottom, other.bottom))
            .takeIf { it.width > 0 && it.height > 0 }

    /** From 0 for apart to 1 for equal. */
    fun likeness(other: ScreenBox): Double {
        val common = cut(other)?.size ?: return 0.0
        return common.toDouble() / (size + other.size - common)
    }

    fun grown(by: Int) = ScreenBox(left - by, top - by, right + by, bottom + by)

    companion object {
        fun around(
            point: ScreenPoint,
            reach: Int,
        ) = ScreenBox(point.x - reach, point.y - reach, point.x + reach + 1, point.y + reach + 1)
    }
}

/** One visible node of the tree in which an app describes its screen to Android's accessibility services. */
internal class UiNode(
    val box: ScreenBox,
    /** The last part of the resource name, which only developers were meant to read. */
    val id: String = "",
    val text: String = "",
    val description: String = "",
    val hint: String = "",
    /** The app's own words for the state. */
    val state: String = "",
    val clickable: Boolean = false,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val editable: Boolean = false,
    val focused: Boolean = false,
    val password: Boolean = false,
    val enabled: Boolean = true,
    val selected: Boolean = false,
    /** How far a slider is, from 0 to 100. A bar that only shows progress has none, as nobody can move it. */
    val slider: Int? = null,
    val children: List<UiNode> = emptyList(),
)
