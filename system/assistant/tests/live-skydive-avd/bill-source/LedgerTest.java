package org.haipro.liveos.ledger;

import java.time.LocalDate;
import java.util.List;

public final class LedgerTest {
    public static void main(String[] args) {
        // Include month and year changes, a leap day and short months.
        LocalDate start = LocalDate.of(2026, 12, 1);
        for (int offset = 0; offset < 800; offset++) {
            LocalDate today = start.plusDays(offset);
            List<Ledger> entries = Ledger.payments(today);
            check(entries.stream().filter(row -> today.equals(row.day)).count() == 3, today);
            check(entries.get(0).title.startsWith("早餐") && entries.get(0).displayAmount().equals("−¥38.00"), today);
            check(entries.get(1).title.startsWith("打车") && entries.get(1).displayAmount().equals("−¥26.00"), today);
            check(entries.get(2).title.startsWith("晚餐") && entries.get(2).displayAmount().equals("−¥268.00"), today);
            check(entries.get(3).displayAmount().equals("−¥18.50"), today);
            LocalDate last = today;
            String lastTime = "";
            for (Ledger row : entries) {
                check(!row.day.isAfter(last) && row.cents > 0, today);
                if (last.equals(row.day)) check(row.time.compareTo(lastTime) > 0, today);
                last = row.day;
                lastTime = row.time;
            }
            check(!last.isAfter(today.minusMonths(1)), today);
        }
        System.out.println("LedgerTest passed for 800 local dates");
    }

    private static void check(boolean condition, LocalDate day) {
        if (!condition) throw new AssertionError(day);
    }
}
