package org.haipro.daily;

import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.haipro.daily.core.Paper;
import org.haipro.suite.Broker;
import org.haipro.suite.Ui;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 往期: every issue on the shelf, newest first — its number, headline, date, slot and kicker, and whether it was
 * sealed. One tap puts it on the paper. The first issues are fetched in the background when the shelf opens, so
 * those switch at once; older pages come with 更早的.
 */
final class ShelfPage {
    static final int PREFETCH = 8;

    private ShelfPage() {}

    static View build(MainActivity a) {
        Ui ui = a.ui();
        Press p = a.press;
        boolean zh = Ui.zh();
        LinearLayout page = ui.column();
        JSONObject on = a.current();
        int total = a.front == null ? 0 : a.front.optInt("editionCount");
        LinearLayout head = ui.row();
        head.addView(p.kicker(Ui.t("报架", "THE SHELF")), Ui.wrap());
        View flex = new View(a);
        head.addView(flex, Ui.weight(1));
        head.addView(ui.text(Ui.t("共 " + total + " 期 · 未阅 ", total + " issues · unread ")
                + (a.front == null ? 0 : a.front.optInt("unsealedCount")), 12, ui.text3), Ui.wrap());
        page.addView(head, ui.gap(Ui.fill(), 14));
        page.addView(p.rule(1.5f), ui.gap(Ui.fill(), 10));

        if (a.shelf.length() == 0) {
            page.addView(ui.message(Ui.t("报架是空的", "The shelf is empty"),
                    Ui.t("出过的每一期都会在这里，按期号倒序。", "Every issue printed lands here, newest first."), null, null), Ui.fill());
            return ui.scroll(page);
        }
        String lastDate = null;
        for (int i = 0; i < a.shelf.length(); i++) {
            JSONObject e = a.shelf.optJSONObject(i);
            if (e == null) continue;
            if (!e.optString("date").equals(lastDate)) {
                lastDate = e.optString("date");
                page.addView(ui.text(Paper.dateLine(lastDate, zh), 12, ui.text2), ui.gap(Ui.fill(), 18));
            }
            page.addView(row(a, e, on != null && on.optString("id").equals(e.optString("id"))), ui.gap(Ui.fill(), 8));
        }
        if (!a.shelfComplete) {
            LinearLayout more = ui.row();
            more.setGravity(Gravity.CENTER);
            more.addView(ui.button(Ui.t("更早的", "Older"), false, v -> older(a)));
            page.addView(more, ui.gap(Ui.fill(), 20));
        }
        return ui.scroll(page);
    }

    private static View row(MainActivity a, JSONObject e, boolean selected) {
        Ui ui = a.ui();
        Press p = a.press;
        boolean zh = Ui.zh();
        LinearLayout row = ui.row();
        row.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12));
        row.setBackground(selected ? p.frame(1.5f, 0) : ui.shape(0, ui.stroke, 0));
        row.setOnClickListener(v -> a.openEdition(e.optString("id")));
        TextView vol = p.type(Paper.pad3(e.optInt("vol")), 22, ui.text, p.heavy);
        row.addView(vol, new LinearLayout.LayoutParams(ui.dp(58), LinearLayout.LayoutParams.WRAP_CONTENT));
        LinearLayout what = ui.column();
        String headline = e.optString("headline");
        what.addView(p.clamp(p.title(headline.isEmpty() ? "—" : headline, 16), 2), Ui.fill());
        String sub = Paper.slotLabel(e.optString("slot"), zh) + " · " + Paper.shortDate(e.optString("date"), zh) + " · "
                + e.optInt("itemCount") + Ui.t(" 条", " stories") + (e.optString("kicker").isEmpty() ? "" : " · " + e.optString("kicker"));
        what.addView(ui.oneLine(ui.text(sub, 12, ui.text3)), ui.gap(Ui.fill(), 5));
        row.addView(what, Ui.weight(1));
        LinearLayout.LayoutParams sp = Ui.wrap();
        sp.leftMargin = ui.dp(10);
        if (Paper.sealed(e)) {
            TextView read = ui.label(Ui.t("已阅", "Read"));
            read.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            row.addView(read, sp);
        } else {
            View dot = ui.dot(ui.accent, 7);
            dot.setContentDescription(Ui.t("未阅", "Unread"));
            row.addView(dot, sp);
        }
        row.setContentDescription(Paper.volLabel(e.optInt("vol"), zh) + " " + headline);
        return row;
    }

    private static void older(MainActivity a) {
        JSONObject last = a.shelf.optJSONObject(a.shelf.length() - 1);
        if (last == null) return;
        Broker.call(a, "daily/editions/list", Paper.olderArgs(last.optInt("vol")), reply -> {
            if (!reply.ok) { a.ui().toast(MainActivity.why(reply)); return; }
            JSONArray page = reply.result.optJSONArray("editions");
            for (int i = 0; page != null && i < page.length(); i++) a.shelf.put(page.opt(i));
            a.shelfComplete = page == null || page.length() == 0 || a.shelf.length() >= reply.result.optInt("total");
            if (a.tab == MainActivity.SHELF) a.render();
        });
    }

    /** Fetches the first issues on the shelf that are not held yet, quietly: a failure only means a slower switch. */
    static void prefetch(MainActivity a) {
        int asked = 0;
        for (int i = 0; i < a.shelf.length() && asked < PREFETCH; i++) {
            JSONObject e = a.shelf.optJSONObject(i);
            if (e == null || a.editions.containsKey(e.optString("id"))) continue;
            asked++;
            String id = e.optString("id");
            Broker.call(a, "daily/editions/get", Paper.editionArgs(id), reply -> {
                JSONObject edition = reply.ok ? reply.result.optJSONObject("edition") : null;
                if (edition != null) a.editions.put(id, edition);
            });
        }
    }
}
