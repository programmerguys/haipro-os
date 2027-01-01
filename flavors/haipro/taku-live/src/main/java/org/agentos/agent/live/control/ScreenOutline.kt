package org.agentos.agent.live.control

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * What the apps in front say about their screen, cut down to what helps a model: every control with its name, its state
 * and its place, and the words between the controls. Layout containers are gone, and so is everything that cannot be seen.
 * What a password field holds is never read.
 *
 * All names come from the app. Whoever passes them on has to say so.
 */
internal class ScreenOutline private constructor(
    /** From top to bottom, then from left to right. */
    val elements: List<Element>,
    val width: Int,
    val height: Int,
) {
    enum class Kind { CONTROL, SWITCH, SLIDER, FIELD, WORDS }

    data class Element(
        val kind: Kind,
        val name: String,
        /** What can change while it stays the same control. */
        val state: String,
        val box: ScreenBox,
        /** What the developers call it. Tells two controls apart that have no name. */
        val id: String,
    ) {
        /** Where a tap on it goes. */
        val point get() = box.center
    }

    val controls get() = elements.filter { it.kind != Kind.WORDS }

    /** Enough of the screen is described to go by it. Games, maps and videos draw theirs without a word. */
    val rich get() = controls.count { it.name.isNotEmpty() } >= ENOUGH

    private val beside by lazy(LazyThreadSafetyMode.PUBLICATION) { rows().filter { row -> row.all { it.kind == Kind.WORDS } }.flatten() }

    /** [list] leaves nothing out that can be read on the screen, so a small picture will do. Long texts need a sharp one. */
    val complete get() = rich && controls.size <= MOST && beside.sumOf { it.name.length } <= FEW_WORDS

    /** The innermost control at [point]. */
    fun at(point: ScreenPoint): Element? =
        controls.filter { it.box.contains(point) }.minByOrNull { it.box.width.toLong() * it.box.height }

    /**
     * Whether a touch at [point] still meets what it met in [before]. Looks at everything next to it as well: in a list
     * that moved by one row, the button under the finger has the same name and belongs to something else.
     *
     * Numbers count for nothing: a download goes on and a clock ticks without becoming another button. [exactly]: they do,
     * because something is known to have moved.
     */
    fun still(
        point: ScreenPoint,
        before: ScreenOutline,
        exactly: Boolean = false,
    ): Boolean = before.row(point, exactly) == row(point, exactly)

    private fun row(
        point: ScreenPoint,
        exactly: Boolean,
    ): List<Any> {
        val target = at(point)
        val beside = elements.filter { point.y in it.box.top until it.box.bottom && it.box.height < height / 4 }
        return (listOfNotNull(target) + beside).map { Triple(it.kind, it.id, if (exactly) it.name else it.name.filterNot(Char::isDigit)) }
    }

    /**
     * One line for each row of the screen: every control in it with its name, its state and its center, counted from 0 to
     * [scaleX] and to [scaleY]. Words have no place of their own. Those beside a control tell which of ten "Delete" is
     * which, all others are only there when it is [complete].
     */
    fun list(
        scaleX: Int = THOUSAND,
        scaleY: Int = THOUSAND,
    ): String {
        var left = MOST
        val lines = mutableListOf<String>()
        for (row in rows()) {
            val named = row.filter { it.kind != Kind.WORDS && (it.name.isNotEmpty() || it.kind != Kind.CONTROL) }
            if (named.isEmpty()) {
                if (complete) lines += row.map { it.name }.distinct().joinToString(" | ")
                continue
            }
            val names = named.map { it.name }
            val beside = row.filter { it.kind == Kind.WORDS && it.name !in names }.distinctBy { it.name }
            if (named.size <= left) lines += (named + beside).sortedBy { it.point.x }.joinToString(" | ") { it.line(scaleX, scaleY) }
            left -= named.size
        }
        if (left < 0) lines += "（下面还有）"
        return lines.joinToString("\n")
    }

    private fun rows(): List<List<Element>> {
        val rows = mutableListOf<MutableList<Element>>()
        for (element in elements.sortedBy { it.point.y }) {
            val row = rows.lastOrNull()?.takeIf { element.point.y - it.first().point.y <= ROW } ?: mutableListOf<Element>().also(rows::add)
            row += element
        }
        return rows.map { row -> row.sortedBy { it.point.x } }
    }

    private fun Element.line(
        scaleX: Int,
        scaleY: Int,
    ) = when (kind) {
        Kind.WORDS -> name
        Kind.SLIDER -> "${shown()} 从${ScreenPoint(box.left, point.y).at(scaleX, scaleY)}到${ScreenPoint(box.right, point.y).at(scaleX, scaleY)}"
        else -> "${shown()} ${point.at(scaleX, scaleY)}"
    }

    private fun Element.shown() = name.ifEmpty { if (kind == Kind.FIELD) "" else UNNAMED } + if (state.isEmpty()) "" else "[$state]"

    private fun ScreenPoint.at(
        scaleX: Int,
        scaleY: Int,
    ) = "${(x * scaleX.toDouble() / width).roundToInt()},${(y * scaleY.toDouble() / height).roundToInt()}"

    /** The difference from one outline to the next. */
    class Changes(
        /** Short sentences. Empty when nothing changed, or when it is another page: then only the new one counts. */
        val lines: List<String>,
        val otherPage: Boolean,
        /** Everywhere that something changed. */
        val boxes: List<ScreenBox>,
    ) {
        val none get() = lines.isEmpty() && !otherPage && boxes.isEmpty()
    }

    fun changesSince(before: ScreenOutline): Changes {
        val old = before.elements.toMutableList()
        val new = mutableListOf<Element>()
        // First those that stayed as they were, in order, so that each twin finds its own.
        for (element in elements) if (!old.remove(element)) new += element

        fun pair(fits: (Element, Element) -> Boolean): List<Pair<Element, Element>> =
            new.toList().mapNotNull { now ->
                val then = old.filter { it.kind == now.kind && fits(it, now) }.minByOrNull { it.box.away(now.box) } ?: return@mapNotNull null
                old.remove(then)
                new.remove(now)
                then to now
            }
        val moved = pair { then, now -> then.name == now.name && then.state == now.state && then.id == now.id }
        val switched = pair { then, now -> then.name == now.name && then.id == now.id }
        val renamed = pair { then, now -> then.id == now.id && then.box.likeness(now.box) >= SAME_PLACE }

        val touched = moved.filter { (then, now) -> then.box.away(now.box) > STILL } + switched + renamed
        val boxes = touched.flatMap { (then, now) -> listOf(then.box, now.box) } + (old + new).map { it.box }
        // Two pages of the same app often have their rows in the same places.
        val gone = old.size + renamed.size
        if (gone > before.elements.size - gone && gone + renamed.size + new.size > FEW) return Changes(emptyList(), otherPage = true, boxes)
        val lines =
            (switched + renamed).map { (then, now) ->
                if (then.name == now.name) "${now.name.ifEmpty { now.id.ifEmpty { UNNAMED } }}：${then.state.quoted()}变成${now.state.quoted()}" else "${then.shown().quoted()}变成${now.shown().quoted()}"
            } + listOfNotNull(
                new.named()?.let { "出现了$it" },
                old.named()?.let { "没有了$it" },
                "${touched.size - switched.size - renamed.size} 处移动了位置".takeIf { touched.size - switched.size - renamed.size > 0 },
            )
        return Changes(lines, otherPage = false, boxes)
    }

    private fun List<Element>.named(): String? {
        val names = filter { it.name.isNotEmpty() || it.state.isNotEmpty() }.map { it.shown().quoted() }.distinct()
        if (names.isEmpty()) return null
        return names.take(FEW).joinToString("") + if (names.size > FEW) "等 ${names.size} 项" else ""
    }

    private fun String.quoted() = if (isEmpty()) "空" else "“$this”"

    private fun ScreenBox.away(other: ScreenBox) = abs(center.x - other.center.x) + abs(center.y - other.center.y)

    /** Something that a control around it may use as its name. */
    private class Loose(
        val words: String,
        val box: ScreenBox,
        val id: String,
        /** Of a check mark that only shows the state of the row it stands in. */
        val mark: String? = null,
    )

    private class Builder(
        private val screen: ScreenBox,
    ) {
        private val found = mutableListOf<Element>()
        private val covers = mutableListOf<ScreenBox>()

        /** From the top window to the bottom one. */
        fun window(root: UiNode) {
            val start = found.size
            val loose = visit(root, screen)
            loose.filter { it.mark == null && it.words.isNotEmpty() }.mapTo(found) { Element(Kind.WORDS, it.words, "", it.box, it.id) }
            val behind = found.subList(start, found.size)
            behind.removeAll { element -> covers.any { it.contains(element.point) } }
            root.box.cut(screen)?.let { covers += it }
        }

        /** Adds the controls in [node] and returns what is left over. */
        private fun visit(
            node: UiNode,
            clip: ScreenBox,
        ): List<Loose> {
            val box = node.box.cut(clip)?.takeIf { it.width >= THIN && it.height >= THIN } ?: return emptyList()
            val start = found.size
            val loose = node.children.flatMap { visit(it, box) }
            val own = node.name()
            val mark = if (node.checkable) node.state.clean().ifEmpty { if (node.checked) "开" else "关" } else null
            if (node.slider != null) {
                found.add(start, Element(Kind.SLIDER, own.ifEmpty { node.id.replace('_', ' ') }, "滑块 ${node.slider}%", box, node.id))
                return loose
            }
            if (!node.clickable && !node.editable) {
                if (mark != null) return listOf(Loose(own, box, node.id, mark)) + loose
                return if (own.isEmpty()) loose else listOf(Loose(own, box, node.id)) + loose
            }
            val marks = listOfNotNull(mark) + loose.mapNotNull { it.mark }
            val name = if (node.editable) own else own.ifEmpty { loose.map { it.words }.filter { it.isNotEmpty() }.distinct().joinToString(" ").short() }
            // Without a name it is either an icon, or a container that only passes the touch on.
            if (name.isEmpty() && marks.isEmpty() && !node.editable && (found.size > start || !box.small())) return loose
            val kind = if (node.editable) Kind.FIELD else if (marks.isNotEmpty()) Kind.SWITCH else Kind.CONTROL
            val state =
                listOfNotNull(
                    "输入框".takeIf { node.editable },
                    "有光标".takeIf { node.editable && node.focused },
                    "密码".takeIf { node.password },
                    node.text.clean().short().takeIf { node.editable && !node.password && it.isNotEmpty() }?.let { "内容：$it" },
                    marks.firstOrNull(),
                    node.state.clean().takeIf { marks.isEmpty() && !node.editable && it.isNotEmpty() && it != name },
                    "当前".takeIf { node.selected },
                    "不可用".takeIf { !node.enabled },
                ).joinToString("，")
            found.add(start, Element(kind, name.ifEmpty { if (node.editable) "" else node.id.replace('_', ' ') }, state, box, node.id))
            return emptyList()
        }

        private fun ScreenBox.small() = width * 4 <= screen.width && height * 8 <= screen.height

        /** A field is called after what belongs in it, not after what is in it. */
        private fun UiNode.name(): String {
            val words = if (editable || password) listOf(hint, description) else listOf(text, description, hint)
            return words.map { it.clean() }.firstOrNull { it.isNotEmpty() }.orEmpty().short()
        }

        fun build() = ScreenOutline(found.sortedWith(compareBy({ it.box.center.y / ROW }, { it.box.center.x }, { it.box.top })), screen.width, screen.height)
    }

    companion object {
        /** [windows] from the top one to the bottom one. Each hides what is behind it. */
        fun of(
            windows: List<UiNode>,
            width: Int,
            height: Int,
        ): ScreenOutline = Builder(ScreenBox(0, 0, width, height)).apply { windows.forEach(::window) }.build()

        private const val THOUSAND = 1000
        private const val ENOUGH = 4

        /** More would cost more than the picture does. */
        private const val MOST = 60

        /** Characters outside of controls. A dialog has fewer, an article more. */
        private const val FEW_WORDS = 160

        /** Names in one sentence about what changed. */
        private const val FEW = 6

        /** Thinner than this it is a separator. */
        private const val THIN = 8
        private const val ROW = 24
        private const val STILL = 6
        private const val SAME_PLACE = 0.3
        private const val LONGEST = 24
        private const val UNNAMED = "图标"
        private val SPACES = Regex("[\\s\\p{C}\\p{Co}]+")

        private fun String.clean() = replace(SPACES, " ").trim()

        private fun String.short() = if (length > LONGEST) take(LONGEST - 1) + "…" else this
    }
}
