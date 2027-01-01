package org.agentos.agent.live.skydive

import org.junit.Assert.assertEquals
import org.junit.Test

class CaptureClockTest {
    private var wall = 1_700_000_000_000L
    private var awake = 5_000L
    private val clock = CaptureClock({ wall }, { awake })

    /** What WebRTC says now: the wall clock when it first looked, and the time awake since then. */
    private var webRtc = 0L

    private fun pass(
        ms: Long,
        asleep: Boolean = false,
    ) {
        wall += ms
        if (asleep) return
        awake += ms
        webRtc += ms
    }

    private fun connect() {
        clock.connecting()
        if (webRtc == 0L) webRtc = wall
    }

    @Test
    fun `a picture is as old as it is, however long the phone slept`() {
        connect()
        pass(20_000)
        assertEquals(0, clock.behind())
        pass(6 * 3_600_000L, asleep = true)
        connect()
        pass(3_000)
        val first = wall
        pass(4_000)
        val taken = wall
        val told = webRtc
        pass(1_300)
        assertEquals(6 * 3_600_000L, clock.behind())
        assertEquals(taken, clock.phoneTime(told, first))
    }

    @Test
    fun `the network may set the clock right in either direction`() {
        for (step in listOf(90_000L, -1_500L, -90_000L)) {
            connect()
            wall += step
            val first = wall
            pass(2_000)
            val taken = wall
            val told = webRtc
            pass(800)
            assertEquals("a step of $step ms", taken, clock.phoneTime(told, first))
        }
    }

    @Test
    fun `a service that uses the right time is believed`() {
        connect()
        pass(3_600_000, asleep = true)
        val first = wall
        pass(5_000)
        assertEquals(wall - 700, clock.phoneTime(wall - 700, first))
    }

    @Test
    fun `an impossible time never blocks a session`() {
        connect()
        val first = wall
        pass(30_000)
        for (told in listOf(first - 60_000, wall + 60_000, 1L)) {
            assertEquals(wall - CaptureClock.USUAL_MS, clock.phoneTime(told, first))
        }
    }
}
