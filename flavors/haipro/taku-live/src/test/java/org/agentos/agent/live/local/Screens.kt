package org.agentos.agent.live.local

import org.agentos.agent.live.control.ScreenBox
import org.agentos.agent.live.control.ScreenOutline
import org.agentos.agent.live.control.ScreenOutline.Element
import org.agentos.agent.live.control.ScreenOutline.Kind
import org.agentos.agent.live.control.UiNode
import org.agentos.agent.live.qwen.QwenDialog
import org.agentos.agent.live.qwen.ScreenPicture
import org.agentos.agent.live.qwen.ScreenSketch
import java.nio.ByteBuffer

/** Screens of 1000 by 2000, with one control below the other. */
internal object Screens {
    private val sketch = ScreenSketch(ByteBuffer.allocateDirect(100 * 200), 100, 100, 200)

    fun row(
        index: Int,
        name: String,
        on: Boolean? = null,
        field: Boolean = false,
        focused: Boolean = false,
        words: Boolean = false,
    ): UiNode {
        val box = ScreenBox(0, 100 + index * 100, 1_000, 200 + index * 100)
        return when {
            words -> UiNode(box, text = name)
            field -> UiNode(box, text = name, editable = true, focused = focused, clickable = true)
            on != null -> UiNode(box, text = name, clickable = true, checkable = true, checked = on)
            else -> UiNode(box, text = name, clickable = true)
        }
    }

    fun outline(vararg rows: UiNode): ScreenOutline = ScreenOutline.of(listOf(UiNode(ScreenBox(0, 0, 1_000, 2_000), children = rows.toList())), 1_000, 2_000)

    fun picture(outline: ScreenOutline? = null) = ScreenPicture(byteArrayOf(1, 2, 3), sketch, 0, 1, outline)

    fun question(
        request: String,
        outline: ScreenOutline? = null,
        vararg steps: String,
        earlier: String? = null,
        news: List<String> = emptyList(),
    ) = QwenDialog.Question(picture(outline), request, steps.toList(), earlier, news)

    fun ScreenOutline.find(name: String): Element = elements.first { it.name == name && it.kind != Kind.WORDS || it.name == name }
}
