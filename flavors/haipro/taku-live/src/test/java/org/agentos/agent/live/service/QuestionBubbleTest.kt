package org.agentos.agent.live.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QuestionBubbleTest {
    private fun top(at: Int) = beside(at, height = 480, screen = 2424, gap = 120, top = 170, bottom = 110)

    @Test fun itStandsBesideWhatItIsAboutAndNeverOnIt() {
        assertEquals("above a button at the bottom", 2300 - 120 - 480, top(2300))
        assertEquals("below one at the top", 200 + 120, top(200))
        for (at in 0..2424 step 8) {
            val y = top(at)
            assertTrue("$at", y >= 170 && y + 480 <= 2424 - 110)
            assertTrue("$at", at <= y - 120 || at >= y + 480 + 120)
        }
    }
}
