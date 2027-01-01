package org.agentos.agent.live.control

import org.agentos.agent.live.control.FrameFence.Cause
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameFenceTest {
    private var clock = 1_000L
    private val fence = FrameFence { clock }

    /** A physical screen of 800 by 1600 in pictures of half that size: 50 by 100 cells. */
    private val scale = 0.5
    private val grey = ByteArray(50 * 100) { 120 }

    private fun ByteArray.with(
        area: ScreenBox,
        shade: Int,
    ) = copyOf().also { cells ->
        for (y in area.top / 16 until area.bottom / 16) for (x in area.left / 16 until area.right / 16) cells[y * 50 + x] = shade.toByte()
    }

    /** Takes a picture and returns its number. */
    private fun picture(
        cells: ByteArray = grey,
        meanwhile: () -> Unit = {},
    ): Long {
        clock += 400
        val takenAt = clock
        val begun = fence.begin()
        meanwhile()
        return fence.pictured(takenAt, begun, cells, 50, scale)
    }

    private fun late(
        seen: Long,
        x: Int,
        y: Int,
    ) = fence.late(seen, ScreenPoint(x, y), scale)

    @Test fun theNumberNeverGoesBackAndStaysWhileNothingHappens() {
        val numbers = List(5) { picture() }
        assertEquals(1, numbers.distinct().size)
        fence.windowChanged()
        val next = picture()
        assertTrue(next > numbers.last())
        assertEquals(next, picture())
        assertNull(late(next, 400, 800))
    }

    @Test fun severalChangesBetweenTwoPicturesAreOneStep() {
        val first = picture()
        repeat(4) { fence.windowChanged() }
        assertEquals(first + 1, picture())
    }

    @Test fun anotherWindowLocksTheWholeScreenUntilThereIsAPictureOfIt() {
        val seen = picture()
        fence.windowChanged()
        assertEquals(Cause.WINDOW, late(seen, 10, 10))
        assertEquals(Cause.WINDOW, late(seen, 790, 1_590))
        assertNull(late(picture(), 10, 10))
    }

    @Test fun aWindowThatOpensWhileThePictureIsTakenIsNotInIt() {
        picture()
        val seen = picture { fence.windowChanged() }
        assertEquals(Cause.WINDOW, late(seen, 400, 800))
    }

    @Test fun aScrollLocksOnlyWhatScrolled() {
        val seen = picture()
        val located = fence.scrolled()
        assertEquals("nobody knows yet where", Cause.SCROLL, late(seen, 400, 1_500))
        located(ScreenBox(0, 400, 800, 1_200))
        assertEquals(Cause.SCROLL, late(seen, 400, 800))
        assertNull(late(seen, 400, 1_500))
        assertNull(late(picture(), 400, 800))
    }

    @Test fun anAppThatDoesNotSayWhereItScrolledIsJudgedByThePictures() {
        val seen = picture()
        fence.scrolled()(null)
        assertNull(late(seen, 400, 800))
    }

    @Test fun aClearChangeLocksItsPlace() {
        val dialog = ScreenBox(160, 480, 640, 960)
        val seen = picture()
        val shows = picture(grey.with(dialog, 250))
        assertEquals(seen + 1, shows)
        assertEquals(Cause.CONTENT, late(seen, 400, 720))
        assertNull("next to it", late(seen, 400, 1_400))
        assertNull("decided on the new picture", late(shows, 400, 720))
    }

    @Test fun aCursorOrAClockIsNoChange() {
        val seen = picture()
        assertEquals(seen, picture(grey.with(ScreenBox(0, 0, 64, 32), 250)))
        assertNull(late(seen, 30, 16))
    }

    @Test fun aVideoDoesNotLockItsOwnButtonForGood() {
        val video = ScreenBox(0, 320, 800, 800)
        var seen = 0L
        repeat(10) { seen = picture(grey.with(video, if (it % 2 == 0) 20 else 220)) }
        val later = picture(grey.with(video, 20))
        assertEquals("a moving picture is no news any more", seen, later)
        assertNull(late(seen, 400, 560))
        picture(grey.with(video, 20).with(ScreenBox(160, 960, 640, 1_280), 250))
        assertEquals("but a dialog below it is", Cause.CONTENT, late(seen, 400, 1_100))
    }

    @Test fun whatThePhoneDrawsItselfIsNoChange() {
        val ring = ScreenBox(160, 480, 480, 800)
        val seen = picture()
        fence.drawing(ring, 2_000)
        assertEquals(seen, picture(grey.with(ring, 250)))
        assertNull(late(seen, 300, 640))
        clock += 5_000
        assertTrue("much later it would be the app", picture(grey) > seen)
    }

    @Test fun whatIsReportedWhileTheFingerIsDownSpoilsTheTap() {
        val tap = ScreenPoint(400, 800)
        picture()
        fence.windowChanged()
        picture()
        val reports = fence.reports
        assertNull("what was known before", fence.disturbed(reports, tap))
        val located = fence.scrolled()
        assertEquals(Cause.SCROLL, fence.disturbed(reports, tap))
        located(ScreenBox(0, 1_000, 800, 1_600))
        assertNull("another part of the screen", fence.disturbed(reports, tap))
        fence.windowChanged()
        assertEquals(Cause.WINDOW, fence.disturbed(reports, tap))
        assertNull(fence.disturbed(fence.reports, tap))
    }

    @Test fun anActionIsTracedToThePictureItWasDecidedOn() {
        val first = picture()
        val firstAt = clock
        fence.windowChanged()
        val second = picture()
        assertEquals(first, fence.at(firstAt))
        assertEquals(second, fence.at(clock))
        assertNull(fence.at(firstAt - 1))
    }

    @Test fun anotherScreenSizeStartsAnew() {
        val seen = picture()
        clock += 400
        val number = fence.pictured(clock, fence.begin(), ByteArray(30 * 60) { 1 }, 30, scale)
        assertNull(late(number, 400, 800))
        assertTrue(number >= seen)
    }
}
