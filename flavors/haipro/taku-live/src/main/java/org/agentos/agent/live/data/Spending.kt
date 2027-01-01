package org.agentos.agent.live.data

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate

/** What the answers of one day cost at list prices, in billionths of a yuan, see `Rates`. Another day starts from nothing. */
data class Spending(
    val day: LocalDate = LocalDate.MIN,
    val billionths: Long = 0,
) {
    fun on(today: LocalDate) = if (day == today) billionths else 0

    fun plus(
        billionths: Long,
        today: LocalDate,
    ) = Spending(today, on(today) + billionths)

    companion object {
        /** In yuan a day. 0 is no limit. */
        val LIMITS = listOf(1, 3, 5, 10, 0)
        const val LIMIT = 5
        private const val YUAN = 1_000_000_000L

        /** Told once, while there is still something left. */
        private const val SOON_PERCENT = 80

        fun reached(
            limit: Int,
            billionths: Long,
        ) = limit > 0 && billionths >= limit * YUAN

        /** This answer brought the limit into sight. */
        fun nearly(
            limit: Int,
            before: Long,
            after: Long,
        ) = limit > 0 && (limit * YUAN / 100 * SOON_PERCENT).let { before < it && after >= it }

        fun yuan(billionths: Long): String = "¥" + BigDecimal.valueOf(billionths, 9).setScale(2, RoundingMode.HALF_UP)
    }
}
