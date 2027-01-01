package org.agentos.agent.live.control

import kotlin.math.abs

/**
 * Numbers the states of the screen, so that a touch only lands on what the model saw when it decided.
 *
 * [generation] goes up when another window comes to the front, when something scrolls, and when a picture shows a clear
 * change. Every picture carries the number that was valid when it was taken, and so does every action that was decided on
 * it. One number for the whole screen would lock out every app that has a video or a moving banner, so each change also
 * remembers its place: an action is late only when something changed under the finger since.
 *
 * A number goes up only once a picture carries it. In between nobody could tell the states apart.
 *
 * Thread-safe.
 */
internal class FrameFence(
    private val now: () -> Long = System::currentTimeMillis,
) {
    enum class Cause(
        /** For the model and the log. */
        val words: String,
    ) {
        WINDOW("another window came to the front"),
        SCROLL("this part scrolled"),
        CONTENT("this part changed"),
    }

    @Volatile var generation = 1L
        private set

    /** When another window last came to the front, and the first number after it. */
    @Volatile var windowSince = 0L
        private set

    @Volatile var window = 1L
        private set

    private var carried = false

    /** How many windows and scrolls Android has reported. It does so about a tenth of a second late, see [disturbed]. */
    @Volatile var reports = 0L
        private set
    private var windowReport = 0L

    private class Scroll(
        /** Null until it is known, which counts as everywhere. */
        var area: ScreenBox?,
        val generation: Long,
        val report: Long,
    )

    private val scrolls = ArrayDeque<Scroll>()

    /** When each of the last pictures was taken, and its number. */
    private val pictures = ArrayDeque<Pair<Long, Long>>()

    private var cells: ByteArray? = null
    private var columns = 1

    /** For each cell the number since which it looks the way it does, and for how many pictures in a row it has been changing. */
    private var changed = LongArray(0)
    private var restless = IntArray(0)

    /** Where the phone itself is drawing, and until when. */
    private val own = mutableListOf<Pair<ScreenBox, Long>>()

    private fun next() {
        if (!carried) return
        carried = false
        generation++
    }

    @Synchronized
    fun windowChanged() {
        next()
        window = generation
        windowSince = now()
        windowReport = ++reports
        scrolls.clear()
    }

    /** Returns what to call as soon as the area is known, which takes a question to the app. */
    @Synchronized
    fun scrolled(): (ScreenBox?) -> Unit {
        next()
        val scroll = Scroll(null, generation, ++reports)
        scrolls.addLast(scroll)
        if (scrolls.size > MOST_SCROLLS) scrolls.removeFirst()
        return { area -> located(scroll, area) }
    }

    /** An app that does not say where it scrolled is judged by the pictures alone. */
    @Synchronized
    private fun located(
        scroll: Scroll,
        area: ScreenBox?,
    ) {
        if (area == null) scrolls.remove(scroll) else scroll.area = area
        // The same list goes on scrolling: the last time is the one that counts.
        scrolls.removeAll { it !== scroll && it.area == area && it.generation <= scroll.generation }
    }

    /** The phone shows something of its own there for [millis]. That is not the app changing. */
    @Synchronized
    fun drawing(
        area: ScreenBox,
        millis: Long,
    ) {
        val time = now()
        own.removeAll { it.second < time }
        own += area to time + millis
    }

    /** A picture is being taken. Give the result to [pictured]. */
    @Synchronized
    fun begin(): Long {
        carried = true
        return generation
    }

    /**
     * The picture that was [begun] at that number, as the average brightness of cells of [CELL] pixels, with [scale] of
     * them to a physical pixel. Returns the number that the picture carries.
     */
    @Synchronized
    fun pictured(
        takenAt: Long,
        begun: Long,
        cells: ByteArray,
        columns: Int,
        scale: Double,
    ): Long {
        val before = this.cells
        this.cells = cells
        var carries = begun
        if (before == null || before.size != cells.size || this.columns != columns) {
            this.columns = columns
            changed = LongArray(cells.size) { begun }
            restless = IntArray(cells.size)
        } else {
            val news = news(before, cells, takenAt, scale)
            if (news.size >= CLEAR) {
                carried = true
                // Unless the screen changed again while it was being taken, this picture shows the change.
                if (generation == begun) carries = begun + 1
                next()
                for (cell in news) changed[cell] = generation
            }
        }
        carried = true
        pictures.addLast(takenAt to carries)
        if (pictures.size > MOST_PICTURES) pictures.removeFirst()
        return carries
    }

    /** The cells that changed, without those that never rest and those that the phone itself is drawing on. */
    private fun news(
        before: ByteArray,
        after: ByteArray,
        takenAt: Long,
        scale: Double,
    ): List<Int> {
        val ours = own.filter { it.second >= takenAt }.map { it.first }
        return after.indices.filter { cell ->
            val differs = abs((after[cell].toInt() and 255) - (before[cell].toInt() and 255)) >= CONTRAST
            val used = restless[cell] >= RESTLESS
            restless[cell] = if (differs) minOf(restless[cell] + 1, RESTLESS) else maxOf(restless[cell] - 1, 0)
            differs && !used &&
                ours.none { it.contains(ScreenPoint(((cell % columns + 0.5) * CELL / scale).toInt(), ((cell / columns + 0.5) * CELL / scale).toInt())) }
        }
    }

    /** The number of the newest picture that was taken by then. Null when that is too long ago to remember. */
    @Synchronized
    fun at(takenAt: Long): Long? = pictures.lastOrNull { it.first <= takenAt }?.second

    /**
     * Why an action that was decided on a picture with the number [seen] may no longer touch [point], or null.
     * [scale]: see [pictured].
     */
    @Synchronized
    fun late(
        seen: Long,
        point: ScreenPoint,
        scale: Double,
    ): Cause? =
        when {
            seen >= generation -> null
            window > seen -> Cause.WINDOW
            scrolls.any { it.generation > seen && it.area?.contains(point) != false } -> Cause.SCROLL
            redrawn(seen, point, scale) -> Cause.CONTENT
            else -> null
        }

    /**
     * What has been reported for [point] since there were [reports] reports. For a finger that is already down: by now the
     * reports are there of what happened before it came down.
     */
    @Synchronized
    fun disturbed(
        reports: Long,
        point: ScreenPoint,
    ): Cause? =
        when {
            windowReport > reports -> Cause.WINDOW
            scrolls.any { it.report > reports && it.area?.contains(point) != false } -> Cause.SCROLL
            else -> null
        }

    private fun redrawn(
        seen: Long,
        point: ScreenPoint,
        scale: Double,
    ): Boolean {
        if (changed.isEmpty()) return false
        val column = (point.x * scale / CELL).toInt()
        val row = (point.y * scale / CELL).toInt()
        val rows = changed.size / columns
        var all = 0
        var new = 0
        for (y in maxOf(row - REACH, 0)..minOf(row + REACH, rows - 1)) {
            for (x in maxOf(column - REACH, 0)..minOf(column + REACH, columns - 1)) {
                all++
                if (changed[y * columns + x] > seen) new++
            }
        }
        return new * 4 >= all && all > 0
    }

    companion object {
        /** Of a picture as the model gets it, about one letter. */
        const val CELL = 8

        private const val CONTRAST = 12

        /** Fewer changed cells than in a small button are a cursor or a clock. */
        private const val CLEAR = 20

        /** What changed in this many pictures in a row is a video or an animation, and no news. */
        private const val RESTLESS = 3

        /** Cells around the finger that count, in each direction. */
        private const val REACH = 3
        private const val MOST_SCROLLS = 16
        private const val MOST_PICTURES = 32
    }
}
