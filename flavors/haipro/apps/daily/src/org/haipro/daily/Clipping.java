package org.haipro.daily;

import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import org.haipro.daily.core.Paper;
import org.haipro.suite.Broker;
import org.haipro.suite.Sheet;
import org.haipro.suite.Ui;
import org.json.JSONObject;

/**
 * One story cut out and laid over the sheet (剪报): the column and issue, the whole headline, deck and running
 * text, the editor's take, the source with its time and 阅读原文 ↗, and the two verdicts. 喜欢 (多印此类) and
 * 少看这类 (少印此类) go straight to {@code daily/feedback/set}; pressing the one already set takes it back. The
 * broker's answer (where the column's weight now stands) shows under the buttons; a refusal shows its code.
 */
final class Clipping {
    private Clipping() {}

    static void show(MainActivity a, JSONObject edition, JSONObject item) {
        if (edition == null || item == null) return;
        Ui ui = a.ui();
        Press p = a.press;
        boolean zh = Ui.zh();
        Sheet sheet = new Sheet(ui, "✂︎ " + Ui.t("剪报", "Clipping") + " · " + Paper.volLabel(edition.optInt("vol"), zh) + " · " + item.optString("category"));
        LinearLayout body = ui.column();
        body.addView(p.headline(item.optString("title"), 24), Ui.fill());
        if (!item.optString("subtitle").isEmpty()) body.addView(p.deck(item.optString("subtitle")), ui.gap(Ui.fill(), 8));
        body.addView(p.rule(0.8f), ui.gap(Ui.fill(), 12));
        for (String para : Paper.paragraphs(item.optString("body"))) {
            TextView t = p.body(para, 16);
            t.setTextIsSelectable(true);
            body.addView(t, ui.gap(Ui.fill(), 10));
        }
        if (!item.optString("take").isEmpty()) body.addView(FrontPage.take(a, item.optString("take")), ui.gap(Ui.fill(), 16));

        // The source: its name, when the article came out, and the original.
        LinearLayout source = ui.row();
        StringBuilder words = new StringBuilder();
        if (!item.optString("sourceName").isEmpty()) words.append(Ui.t("来源 · ", "Source · ")).append(item.optString("sourceName"));
        long at = item.optLong("articleAt");
        if (at > 0) {
            if (words.length() > 0) words.append("  ");
            words.append(DateTimeFormatter.ofPattern("M/d HH:mm").format(Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault())));
        }
        if (words.length() > 0) source.addView(ui.oneLine(ui.text(words, 12, ui.text3)), Ui.weight(1));
        else source.addView(new View(a), new LinearLayout.LayoutParams(0, 0, 1f));
        String link = Paper.safeLink(item.optString("sourceURL"));
        if (link != null) {
            LinearLayout.LayoutParams lp = Ui.wrap();
            lp.leftMargin = ui.dp(10);
            source.addView(p.link(Ui.t("阅读原文 ↗", "Read the original ↗"), v -> a.openLink(link)), lp);
        }
        body.addView(p.hairline(), ui.gap(Ui.fill(), 16));
        body.addView(source, ui.gap(Ui.fill(), 6));

        // The verdicts.
        LinearLayout verdicts = ui.row();
        verdicts.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        TextView note = ui.text("", 12, ui.text2);
        note.setVisibility(View.GONE);
        String[] current = {Paper.verdict(item)};
        TextView[] buttons = new TextView[2];
        Runnable[] paint = new Runnable[1];
        boolean[] busy = {false};
        View.OnClickListener press = v -> {
            if (busy[0]) return;
            String pressed = v == buttons[0] ? Paper.LIKE : Paper.MUTE;
            String next = Paper.nextVerdict(current[0], pressed);
            busy[0] = true;
            Broker.call(a, "daily/feedback/set", Paper.feedbackArgs(item.optString("id"), next), reply -> {
                busy[0] = false;
                note.setVisibility(View.VISIBLE);
                if (!reply.ok) {
                    note.setTextColor(ui.bad);
                    note.setText("✕ " + MainActivity.why(reply));
                    return;
                }
                current[0] = next;
                note.setTextColor(ui.text2);
                note.setText(Paper.verdictNote(reply.result, zh));
                paint[0].run();
                a.reread();
            });
        };
        paint[0] = () -> {
            verdicts.removeAllViews();
            buttons[0] = ui.button((Paper.LIKE.equals(current[0]) ? "✓ " : "") + Ui.t("喜欢", "Like"), Paper.LIKE.equals(current[0]), press);
            buttons[1] = ui.button((Paper.MUTE.equals(current[0]) ? "✓ " : "") + Ui.t("少看这类", "Less like this"), Paper.MUTE.equals(current[0]), press);
            buttons[0].setContentDescription(Ui.t("喜欢：多印此类", "Like: print more of this kind"));
            buttons[1].setContentDescription(Ui.t("少看这类：少印此类", "Less like this: print less of this kind"));
            verdicts.addView(buttons[0]);
            LinearLayout.LayoutParams lp = Ui.wrap();
            lp.leftMargin = ui.dp(8);
            verdicts.addView(buttons[1], lp);
        };
        paint[0].run();
        body.addView(verdicts, ui.gap(Ui.fill(), 14));
        body.addView(note, ui.gap(Ui.fill(), 8));

        sheet.view(body);
        sheet.action(Ui.t("合上", "Close"), false, () -> true);
        sheet.show();
    }
}
