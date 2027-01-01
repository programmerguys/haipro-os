package org.agentos.agent.live.skydive

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProactiveScreenPulseTest {
    @Test
    fun `emits pulse after window switch settles outside startup grace and cooldown`() {
        val pulse = ProactiveScreenPulse(startupGraceMs = 4_000L, settleMs = 1_500L, cooldownMs = 8_000L)
        assertNull(pulse.onFrame(nowMs = 0L, window = 1L, generation = 1L, inputGeneration = 0L))
        // Window switch at t=5000
        assertNull(pulse.onFrame(nowMs = 5_000L, window = 2L, generation = 2L, inputGeneration = 0L))
        // Still settling at t=6000
        assertNull(pulse.onFrame(nowMs = 6_000L, window = 2L, generation = 2L, inputGeneration = 0L))
        // Settled at t=6600 -> fires
        val prompt = pulse.onFrame(nowMs = 6_600L, window = 2L, generation = 2L, inputGeneration = 0L)
        assertNotNull(prompt)
        assertTrue(prompt!!.contains("[HaiPro Screen Updated]"))
        assertTrue(prompt.contains("window_switch"))
        // Immediately after firing, no duplicate
        assertNull(pulse.onFrame(nowMs = 7_000L, window = 2L, generation = 2L, inputGeneration = 0L))
    }

    @Test
    fun `respects cooldown and resets settle timer while user is scrolling`() {
        val pulse = ProactiveScreenPulse(startupGraceMs = 1_000L, settleMs = 1_500L, cooldownMs = 8_000L)
        assertNull(pulse.onFrame(0L, 1L, 1L, 0L))
        // Scrolling updates generation repeatedly
        assertNull(pulse.onFrame(2_000L, 1L, 2L, 0L))
        assertNull(pulse.onFrame(2_400L, 1L, 3L, 0L))
        assertNull(pulse.onFrame(2_800L, 1L, 4L, 0L))
        // Not settled yet (only 1000ms since 2800)
        assertNull(pulse.onFrame(3_800L, 1L, 4L, 0L))
        // Settled at 4400 -> fires content_settled
        val first = pulse.onFrame(4_400L, 1L, 4L, 0L)
        assertNotNull(first)
        assertTrue(first!!.contains("content_settled"))

        // Another window switch during cooldown (t=6000) waits until cooldown elapses (4400 + 8000 = 12400)
        assertNull(pulse.onFrame(6_000L, 2L, 5L, 0L))
        assertNull(pulse.onFrame(8_000L, 2L, 5L, 0L))
        val second = pulse.onFrame(12_500L, 2L, 5L, 0L)
        assertNotNull(second)
        assertTrue(second!!.contains("window_switch"))
    }

    @Test
    fun `suppresses content_settled pulses while a floating widget is actively interacted with`() {
        val pulse = ProactiveScreenPulse(startupGraceMs = 1_000L, settleMs = 1_000L, cooldownMs = 5_000L)
        assertNull(pulse.onFrame(0L, 1L, 1L, 0L, widgetActive = true))
        assertNull(pulse.onFrame(2_000L, 1L, 5L, 0L, widgetActive = true))
        assertNull(pulse.onFrame(4_000L, 1L, 5L, 0L, widgetActive = true))
    }

    @Test
    fun `ignores screen changes caused by model own input and user option clicks`() {
        val pulse = ProactiveScreenPulse(startupGraceMs = 1_000L, settleMs = 1_000L, cooldownMs = 5_000L)
        assertNull(pulse.onFrame(0L, 1L, 1L, 0L))
        // Model tapped something (inputGeneration increments to 1)
        assertNull(pulse.onFrame(2_000L, 2L, 5L, 1L))
        assertNull(pulse.onFrame(3_500L, 2L, 5L, 1L))

        // User switches window then clicks an option button before pulse fires
        assertNull(pulse.onFrame(9_000L, 3L, 6L, 1L))
        pulse.onInteraction(9_500L)
        assertNull(pulse.onFrame(11_000L, 3L, 6L, 1L))
    }

    @Test
    fun `disabled pulse never fires`() {
        val pulse = ProactiveScreenPulse(enabled = { false }, startupGraceMs = 0L, settleMs = 0L, cooldownMs = 0L)
        assertNull(pulse.onFrame(0L, 1L, 1L, 0L))
        assertNull(pulse.onFrame(1_000L, 2L, 2L, 0L))
        assertNull(pulse.onFrame(5_000L, 2L, 2L, 0L))
    }
}
