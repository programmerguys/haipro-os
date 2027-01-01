package org.agentos.agent.live.data

import org.agentos.agent.live.log.Usage
import org.agentos.agent.live.ui.spendingStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class SpendingTest {
    private val today = LocalDate.of(2026, 12, 17)
    private val yuan = 1_000_000_000L

    @Test fun eachDayStartsFromNothing() {
        val spent = Spending().plus(3 * yuan, today).plus(yuan / 2, today)
        assertEquals("¥3.50", Spending.yuan(spent.on(today)))
        assertEquals(0, spent.on(today.plusDays(1)))
        assertEquals(yuan, spent.plus(yuan, today.plusDays(1)).on(today.plusDays(1)))
    }

    @Test fun theLimitIsReachedExactlyAndNoneNeverIs() {
        assertFalse(Spending.reached(5, 5 * yuan - 1))
        assertTrue(Spending.reached(5, 5 * yuan))
        assertFalse(Spending.reached(0, 500 * yuan))
        assertTrue(Spending.LIMIT in Spending.LIMITS)
    }

    @Test fun theLimitHoldsForTheServiceThatBillsThePhonesUser() {
        val spent = SettingsSnapshot(backend = LiveBackend.QWEN, dailyLimit = 3, spending = Spending(today, 3 * yuan))
        assertTrue("¥3" in spent.overLimit(today)!!)
        assertNull("a new day", spent.overLimit(today.plusDays(1)))
        assertNull("raised", spent.copy(dailyLimit = 5).overLimit(today))
        assertNull("no limit", spent.copy(dailyLimit = 0).overLimit(today))
        assertNull("no price", spent.copy(backend = LiveBackend.SKYDIVE).overLimit(today))
    }

    @Test fun theUsersOwnComputerCostsNothing() {
        val local = SettingsSnapshot(backend = LiveBackend.LOCAL, dailyLimit = 3, spending = Spending(today, 30 * yuan))
        assertNull("what the other service cost does not stop it", local.overLimit(today))
        assertFalse(LiveBackend.LOCAL.bills)
        assertEquals(0L, LiveBackend.LOCAL.rates?.cost(Usage(9_000, 9_000, 0, 900, 0, 18_900)))
        assertTrue("免费" in LiveBackend.LOCAL.label && "¥0" in LiveBackend.LOCAL.detail)
        assertEquals("http://192.168.1.4:18082/v1", local.localUrl)
    }

    @Test fun itIsAnnouncedOnce() {
        assertFalse(Spending.nearly(5, 0, 4 * yuan - 1))
        assertTrue(Spending.nearly(5, 4 * yuan - 1, 4 * yuan))
        assertFalse(Spending.nearly(5, 4 * yuan, 4 * yuan + 1))
        assertFalse(Spending.nearly(0, 0, 400 * yuan))
    }

    @Test fun thePanelTellsWhatTheDayCost() {
        val settings = SettingsSnapshot(spending = Spending(today, 314_000_000))
        assertTrue(spendingStatus(settings, today).startsWith("今天已花约 ¥0.31。"))
        assertTrue("自动结束" in spendingStatus(settings, today))
        assertFalse("自动结束" in spendingStatus(settings.copy(dailyLimit = 0), today))
    }
}
