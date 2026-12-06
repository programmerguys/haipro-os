package org.haipro.daily;

import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.List;
import org.haipro.daily.core.Paper;
import org.haipro.suite.Ui;
import org.json.JSONObject;

/**
 * The paper, set as the Renma Times' pocket edition: the masthead (double rule, kicker ear, the nameplate, the folio
 * line with the issue number, date, the 晨刊/夜刊 capsule and reading time), the editor's leader in its ink box, the
 * lead with a drop cap and the editor's take, the side stories between hairlines, the briefs in two ruled columns,
 * and the colophon with the seal. A story opens as a clipping ({@link Clipping}).
 */
final class FrontPage {
    private FrontPage() {}

    static View build(MainActivity a) {
        Ui ui = a.ui();
        Press p = a.press;
        LinearLayout page = ui.column();
        JSONObject edition = a.current();

        if (a.paperError != null) page.addView(banner(a, "✕ " + a.paperError, true), ui.gap(Ui.fill(), 12));
        else if (a.cached) page.addView(banner(a, Ui.t("本地缓存 · 正在取最新一期", "Cached · fetching the latest"), false), ui.gap(Ui.fill(), 12));

        if (edition == null) {
            empty(a, page);
            return ui.scroll(page);
        }
        masthead(a, page, edition);
        Paper.Sheet sheet = Paper.sheet(edition);

        // The leader first on a narrow sheet, as the pocket paper sets it, then the lead.
        JSONObject editorial = edition.optJSONObject("editorial");
        if (editorial != null && !editorial.optString("body").isEmpty()) page.addView(leader(a, editorial), ui.gap(Ui.fill(), 20));
        if (sheet.lead != null) page.addView(lead(a, sheet.lead), ui.gap(Ui.fill(), 22));
        for (JSONObject side : sheet.sides) {
            page.addView(p.hairline(), ui.gap(Ui.fill(), 20));
            page.addView(side(a, side), ui.gap(Ui.fill(), 16));
        }
        if (!sheet.briefs.isEmpty()) briefs(a, page, sheet.briefs);
        if (sheet.size() == 0)
            page.addView(ui.muted(Ui.t("这一期没有能排上版的稿件。", "This issue has no stories that could be set.")), ui.gap(Ui.fill(), 20));
        footer(a, page, edition, sheet);
        return ui.scroll(page);
    }

    private static View banner(MainActivity a, String words, boolean error) {
        Ui ui = a.ui();
        TextView t = ui.text(words, 13, error ? ui.bad : ui.text2);
        t.setPadding(ui.dp(12), ui.dp(9), ui.dp(12), ui.dp(9));
        t.setBackground(ui.shape(0, error ? ui.bad : ui.stroke, 10));
        t.setTextIsSelectable(error);
        return t;
    }

    private static void empty(MainActivity a, LinearLayout page) {
        Ui ui = a.ui();
        Press p = a.press;
        page.addView(p.doubleRule(), ui.gap(Ui.fill(), 28));
        TextView name = p.headline(Ui.t("HaiPro 日报", "HaiPro Daily"), 34);
        name.setGravity(Gravity.CENTER);
        page.addView(name, ui.gap(Ui.fill(), 18));
        TextView sub = p.kicker("THE HAIPRO TIMES · PRIVATE EDITION");
        sub.setGravity(Gravity.CENTER);
        page.addView(sub, ui.gap(Ui.fill(), 8));
        page.addView(p.rule(0.8f), ui.gap(Ui.fill(), 18));
        int sources = a.front == null ? 0 : a.front.optInt("enabledSourceCount");
        String words = sources == 0
                ? Ui.t("还没有出过刊。先在「信源」里添加要读的信源，再让 Taku 现印第一期。",
                        "No issue yet. Add the feeds you read under Sources, then have Taku print the first issue.")
                : Ui.t("还没有出过刊。已有 " + sources + " 个启用的信源，让 Taku 现印第一期。",
                        "No issue yet. " + sources + " sources are enabled; have Taku print the first issue.");
        TextView t = p.body(words, 16);
        t.setGravity(Gravity.CENTER);
        page.addView(t, ui.gap(Ui.fill(), 24));
        LinearLayout actions = ui.row();
        actions.setGravity(Gravity.CENTER);
        actions.addView(ui.button(Ui.t("现印一期", "Print one now"), true, v -> a.print()));
        LinearLayout.LayoutParams lp = Ui.wrap();
        lp.leftMargin = ui.dp(8);
        actions.addView(ui.button(Ui.t("管理信源", "Sources"), false, v -> a.select(MainActivity.SOURCES)), lp);
        page.addView(actions, ui.gap(Ui.fill(), 20));
    }

    // ---------------------------------------------------------------- masthead

    private static void masthead(MainActivity a, LinearLayout page, JSONObject e) {
        Ui ui = a.ui();
        Press p = a.press;
        boolean zh = Ui.zh();
        page.addView(p.doubleRule(), ui.gap(Ui.fill(), 16));
        String kicker = e.optString("kicker");
        if (!kicker.isEmpty()) {
            TextView ear = p.kicker(kicker);
            ear.setGravity(Gravity.CENTER);
            page.addView(ear, ui.gap(Ui.fill(), 12));
        }
        TextView name = p.headline(Ui.t("HaiPro 日报", "HaiPro Daily"), 36);
        name.setGravity(Gravity.CENTER);
        page.addView(name, ui.gap(Ui.fill(), kicker.isEmpty() ? 14 : 6));
        TextView sub = p.kicker("THE HAIPRO TIMES · PRIVATE EDITION");
        sub.setGravity(Gravity.CENTER);
        sub.setTextSize(9);
        page.addView(sub, ui.gap(Ui.fill(), 6));
        page.addView(p.doubleRule(), ui.gap(Ui.fill(), 12));

        // Folio: the number and the date, then the slot capsule and the reading time.
        LinearLayout folio = ui.row();
        TextView vol = p.type(Paper.volLabel(e.optInt("vol"), zh), 13, ui.text, Typeface.create("sans-serif-medium", Typeface.NORMAL));
        folio.addView(vol, Ui.wrap());
        TextView date = ui.text(Paper.dateLine(e.optString("date"), zh), 13, ui.text2);
        LinearLayout.LayoutParams dp = Ui.weight(1);
        dp.leftMargin = ui.dp(10);
        folio.addView(ui.oneLine(date), dp);
        page.addView(folio, ui.gap(Ui.fill(), 10));

        LinearLayout row = ui.row();
        JSONObject morning = Paper.slotSibling(a.shelf, e, Paper.MORNING), evening = Paper.slotSibling(a.shelf, e, Paper.EVENING);
        boolean isEvening = Paper.EVENING.equals(e.optString("slot"));
        row.addView(p.segmented(new String[]{Paper.slotLabel(Paper.MORNING, zh), Paper.slotLabel(Paper.EVENING, zh)}, isEvening ? 1 : 0,
                new boolean[]{morning != null, evening != null},
                new View.OnClickListener[]{v -> { if (morning != null) a.openEdition(morning.optString("id")); },
                        v -> { if (evening != null) a.openEdition(evening.optString("id")); }}), Ui.wrap());
        View flex = new View(a);
        row.addView(flex, Ui.weight(1));
        row.addView(ui.text(Paper.readingLabel(e.optInt("readMinutes", 1), zh), 12, ui.text3), Ui.wrap());
        page.addView(row, ui.gap(Ui.fill(), 10));
        page.addView(p.rule(0.8f), ui.gap(Ui.fill(), 12));

        if (a.readingPast()) {
            LinearLayout past = ui.row();
            past.addView(ui.text(Ui.t("这是往期 · ", "A past issue · "), 13, ui.text2), Ui.wrap());
            past.addView(p.link(Ui.t("回到最新一期 ▸", "Back to the latest ▸"), v -> a.openEdition(a.front.optJSONObject("latest").optString("id"))), Ui.wrap());
            page.addView(past, ui.gap(Ui.fill(), 4));
        }
    }

    // ---------------------------------------------------------------- stories

    /** The editor's leader in its square ink box: 高定排版框. */
    private static View leader(MainActivity a, JSONObject editorial) {
        Ui ui = a.ui();
        Press p = a.press;
        LinearLayout box = ui.column();
        box.setBackground(p.frame(1.5f, 0));
        box.setPadding(ui.dp(18), ui.dp(16), ui.dp(18), ui.dp(18));
        LinearLayout head = ui.row();
        head.addView(p.kicker(Ui.t("TAKU 社评", "TAKU LEADER")), Ui.wrap());
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(0, Math.max(1, ui.dp(0.8f)), 1);
        rp.leftMargin = ui.dp(10);
        head.addView(p.rule(0.8f), rp);
        box.addView(head, Ui.fill());
        if (!editorial.optString("title").isEmpty()) box.addView(p.title(editorial.optString("title"), 20), ui.gap(Ui.fill(), 10));
        for (String para : Paper.paragraphs(editorial.optString("body"))) box.addView(p.body(para, 15), ui.gap(Ui.fill(), 8));
        return box;
    }

    private static View kicker(MainActivity a, JSONObject item) {
        String mark = Paper.LIKE.equals(Paper.verdict(item)) ? "  ＋" : Paper.MUTE.equals(Paper.verdict(item)) ? "  －" : "";
        return a.press.kicker(item.optString("category") + mark);
    }

    private static View lead(MainActivity a, JSONObject item) {
        Ui ui = a.ui();
        Press p = a.press;
        LinearLayout story = tappable(a, item);
        story.addView(kicker(a, item), Ui.fill());
        story.addView(p.headline(item.optString("title"), 27), ui.gap(Ui.fill(), 8));
        if (!item.optString("subtitle").isEmpty()) story.addView(p.deck(item.optString("subtitle")), ui.gap(Ui.fill(), 8));
        List<String> paras = Paper.paragraphs(item.optString("body"));
        for (int i = 0; i < paras.size() && i < 3; i++) {
            TextView t = p.body(i == 0 ? p.dropCap(paras.get(0)) : paras.get(i), 16);
            story.addView(i == 2 && paras.size() > 3 ? p.clamp(t, 3) : t, ui.gap(Ui.fill(), i == 0 ? 12 : 8));
        }
        if (paras.size() > 3) story.addView(more(a), ui.gap(Ui.fill(), 6));
        if (!item.optString("take").isEmpty()) story.addView(take(a, item.optString("take")), ui.gap(Ui.fill(), 14));
        if (!item.optString("sourceName").isEmpty()) story.addView(credit(a, item), ui.gap(Ui.fill(), 10));
        return story;
    }

    private static View side(MainActivity a, JSONObject item) {
        Ui ui = a.ui();
        Press p = a.press;
        LinearLayout story = tappable(a, item);
        story.addView(kicker(a, item), Ui.fill());
        story.addView(p.title(item.optString("title"), 20), ui.gap(Ui.fill(), 6));
        if (!item.optString("subtitle").isEmpty()) story.addView(p.deck(item.optString("subtitle")), ui.gap(Ui.fill(), 6));
        List<String> paras = Paper.paragraphs(item.optString("body"));
        if (!paras.isEmpty()) story.addView(p.clamp(p.body(paras.get(0), 15), 5), ui.gap(Ui.fill(), 8));
        if (!item.optString("sourceName").isEmpty()) story.addView(credit(a, item), ui.gap(Ui.fill(), 8));
        return story;
    }

    /** 简讯: a ruled section head, then the briefs in two columns with a hairline between. */
    private static void briefs(MainActivity a, LinearLayout page, List<JSONObject> briefs) {
        Ui ui = a.ui();
        Press p = a.press;
        page.addView(p.rule(1.5f), ui.gap(Ui.fill(), 26));
        LinearLayout head = ui.row();
        head.addView(p.kicker(Ui.t("简讯", "BRIEFS")), Ui.wrap());
        View flex = new View(a);
        head.addView(flex, Ui.weight(1));
        head.addView(p.mono(Paper.pad3(briefs.size()), 11, ui.text3), Ui.wrap());
        page.addView(head, ui.gap(Ui.fill(), 10));
        for (int i = 0; i < briefs.size(); i += 2) {
            LinearLayout row = ui.row();
            row.setGravity(Gravity.TOP);
            row.setBaselineAligned(false);
            row.addView(brief(a, briefs.get(i)), Ui.weight(1));
            LinearLayout.LayoutParams rule = new LinearLayout.LayoutParams(Math.max(1, ui.dp(1)), ViewGroup.LayoutParams.MATCH_PARENT);
            rule.leftMargin = ui.dp(12);
            rule.rightMargin = ui.dp(12);
            row.addView(p.columnRule(), rule);
            if (i + 1 < briefs.size()) row.addView(brief(a, briefs.get(i + 1)), Ui.weight(1));
            else row.addView(new View(a), new LinearLayout.LayoutParams(0, 0, 1f));
            if (i > 0) page.addView(p.hairline(), ui.gap(Ui.fill(), 12));
            page.addView(row, ui.gap(Ui.fill(), 12));
        }
    }

    private static View brief(MainActivity a, JSONObject item) {
        Ui ui = a.ui();
        Press p = a.press;
        LinearLayout story = tappable(a, item);
        story.addView(kicker(a, item), Ui.fill());
        story.addView(p.clamp(p.title(item.optString("title"), 15), 3), ui.gap(Ui.fill(), 5));
        List<String> paras = Paper.paragraphs(item.optString("body"));
        if (!paras.isEmpty()) story.addView(p.clamp(p.body(paras.get(0), 13), 3), ui.gap(Ui.fill(), 5));
        return story;
    }

    private static LinearLayout tappable(MainActivity a, JSONObject item) {
        LinearLayout story = a.ui().column();
        story.setOnClickListener(v -> a.openStory(item));
        story.setContentDescription(item.optString("title"));
        android.util.TypedValue ripple = new android.util.TypedValue();
        if (a.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)) story.setForeground(a.getDrawable(ripple.resourceId));
        return story;
    }

    static View take(MainActivity a, String take) {
        Ui ui = a.ui();
        Press p = a.press;
        LinearLayout row = ui.row();
        row.setGravity(Gravity.TOP);
        row.setBaselineAligned(false);
        LinearLayout.LayoutParams bar = new LinearLayout.LayoutParams(Math.max(2, ui.dp(2.5f)), ViewGroup.LayoutParams.MATCH_PARENT);
        View ink = new View(a);
        ink.setBackgroundColor(p.ink());
        row.addView(ink, bar);
        LinearLayout col = ui.column();
        col.addView(p.kicker(Ui.t("TAKU 锐评", "TAKU'S TAKE")), Ui.fill());
        col.addView(p.type(take, 15, ui.text, p.italic), ui.gap(Ui.fill(), 6));
        LinearLayout.LayoutParams cp = Ui.weight(1);
        cp.leftMargin = ui.dp(12);
        row.addView(col, cp);
        return row;
    }

    private static View credit(MainActivity a, JSONObject item) {
        return a.ui().text("— " + item.optString("sourceName"), 12, a.ui().text3);
    }

    private static View more(MainActivity a) {
        return a.ui().text(Ui.t("点开读全文 ▸", "Read on ▸"), 12, a.ui().text2);
    }

    // ---------------------------------------------------------------- colophon and seal

    private static void footer(MainActivity a, LinearLayout page, JSONObject e, Paper.Sheet sheet) {
        Ui ui = a.ui();
        Press p = a.press;
        boolean zh = Ui.zh();
        page.addView(p.doubleRule(), ui.gap(Ui.fill(), 30));
        LinearLayout row = ui.row();
        LinearLayout colophon = ui.column();
        colophon.addView(ui.text("HaiPro 日报 · THE HAIPRO TIMES", 11, ui.text3), Ui.fill());
        colophon.addView(ui.text(Paper.volLabel(e.optInt("vol"), zh) + " · " + Paper.slotLabel(e.optString("slot"), zh) + " · "
                + sheet.size() + Ui.t(" 条", " stories"), 11, ui.text3), ui.gap(Ui.fill(), 4));
        row.addView(colophon, Ui.weight(1));
        row.addView(seal(a, e), Ui.wrap());
        page.addView(row, ui.gap(Ui.fill(), 16));
    }

    /** 落章: an outlined stamp to press; once pressed, a solid ink stamp that says 今日已阅毕. */
    private static View seal(MainActivity a, JSONObject e) {
        Ui ui = a.ui();
        Press p = a.press;
        boolean sealed = Paper.sealed(e);
        LinearLayout stamp = ui.column();
        stamp.setGravity(Gravity.CENTER);
        stamp.setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(8));
        stamp.setBackground(p.frame(1.5f, sealed ? p.ink() : 0));
        int color = sealed ? ui.bg : p.ink();
        TextView top = p.type(sealed ? Ui.t("今日", "READ") : Ui.t("落章", "SEAL"), 12, color, p.bold);
        TextView bottom = p.type(sealed ? Ui.t("已阅毕", "TODAY") : Ui.t("今日已阅毕", "AS READ"), 12, color, p.bold);
        top.setGravity(Gravity.CENTER);
        bottom.setGravity(Gravity.CENTER);
        stamp.addView(top, Ui.wrap());
        stamp.addView(bottom, Ui.wrap());
        stamp.setRotation(sealed ? -4f : 0f);
        stamp.setContentDescription(sealed ? Ui.t("今日已阅毕", "Read today") : Ui.t("落章：今日已阅毕", "Seal as read"));
        if (!sealed) stamp.setOnClickListener(v -> a.seal());
        return stamp;
    }
}
