package org.haipro.liveos.ledger;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Synthetic payments only. The device supplies the local calendar date. */
final class Ledger {
    enum Icon { TOAST, TAXI, BOWL, SHOPPING, COFFEE, METRO }

    final LocalDate day;
    final String title, time, method;
    final Icon icon;
    final int cents;

    private Ledger(LocalDate day, Icon icon, String title, String time, String method, int cents) {
        this.day = day;
        this.icon = icon;
        this.title = title;
        this.time = time;
        this.method = method;
        this.cents = cents;
    }

    String displayAmount() {
        return String.format(Locale.ROOT, "−¥%d.%02d", cents / 100, cents % 100);
    }

    static List<Ledger> payments(LocalDate today) {
        List<Ledger> entries = new ArrayList<>();
        entries.add(new Ledger(today, Icon.TOAST, "早餐 · 麦田烘焙", "08:24", "付款码", 3800));
        entries.add(new Ledger(today, Icon.TAXI, "打车 · 畅行出行", "10:16", "免密支付", 2600));
        entries.add(new Ledger(today, Icon.BOWL, "晚餐 · 山间小馆", "19:32", "扫码支付", 26800));
        entries.add(new Ledger(today.minusDays(1), Icon.COFFEE, "青禾咖啡", "09:12", "付款码", 1850));
        entries.add(new Ledger(today.minusDays(1), Icon.SHOPPING, "小满便利店", "16:45", "付款码", 1290));
        entries.add(new Ledger(today.minusDays(2), Icon.METRO, "城市地铁", "08:53", "乘车码", 400));
        entries.add(new Ledger(today.minusDays(2), Icon.BOWL, "木里面馆", "12:30", "扫码支付", 2450));
        entries.add(new Ledger(today.minusDays(2), Icon.SHOPPING, "时蔬生鲜", "17:55", "付款码", 4280));
        entries.add(new Ledger(today.minusDays(3), Icon.TOAST, "巷口面包房", "07:40", "付款码", 1600));
        entries.add(new Ledger(today.minusDays(3), Icon.SHOPPING, "森野花店", "14:08", "扫码支付", 5800));
        entries.add(new Ledger(today.minusDays(4), Icon.COFFEE, "半日茶社", "11:24", "付款码", 2200));
        entries.add(new Ledger(today.minusDays(5), Icon.METRO, "城市地铁", "08:38", "乘车码", 500));
        entries.add(new Ledger(today.minusDays(5), Icon.TAXI, "畅行出行", "21:16", "免密支付", 3200));
        entries.add(new Ledger(today.minusMonths(1), Icon.SHOPPING, "纸间书店", "11:06", "扫码支付", 3950));
        entries.add(new Ledger(today.minusMonths(1).minusDays(1), Icon.COFFEE, "云朵咖啡", "13:50", "付款码", 2400));
        return entries;
    }
}
