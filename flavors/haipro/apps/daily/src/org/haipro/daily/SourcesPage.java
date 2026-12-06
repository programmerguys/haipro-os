package org.haipro.daily;

import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import java.util.List;
import org.haipro.daily.core.Paper;
import org.haipro.suite.Broker;
import org.haipro.suite.Sheet;
import org.haipro.suite.Ui;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 信源: the feeds the press reads, by column — each with its address, weight and what its last fetch reported. A
 * switch turns one on or off ({@code daily/sources/update}); tapping it edits it or removes it; 新增信源 adds one
 * ({@code daily/sources/add}). The broker validates everything; a refusal stays in the form with its reason and code.
 */
final class SourcesPage {
    private SourcesPage() {}

    static View build(MainActivity a) {
        Ui ui = a.ui();
        Press p = a.press;
        boolean zh = Ui.zh();
        LinearLayout page = ui.column();
        JSONObject list = a.sources;
        LinearLayout head = ui.row();
        head.addView(p.kicker(Ui.t("订阅信源", "SUBSCRIBED SOURCES")), Ui.wrap());
        View flex = new View(a);
        head.addView(flex, Ui.weight(1));
        if (list != null) {
            JSONArray rows = list.optJSONArray("sources");
            int enabled = 0;
            for (int i = 0; rows != null && i < rows.length(); i++) if (rows.optJSONObject(i) != null && rows.optJSONObject(i).optBoolean("enabled")) enabled++;
            head.addView(ui.text(list.optInt("count") + "/" + list.optInt("limit", 80) + Ui.t(" · 启用 ", " · on ") + enabled, 12, ui.text3), Ui.wrap());
        }
        page.addView(head, ui.gap(Ui.fill(), 14));
        page.addView(p.rule(1.5f), ui.gap(Ui.fill(), 10));
        LinearLayout actions = ui.row();
        actions.addView(ui.button(Ui.t("＋ 新增信源", "＋ Add source"), true, v -> form(a, null)));
        LinearLayout.LayoutParams lp = Ui.wrap();
        lp.leftMargin = ui.dp(8);
        actions.addView(ui.button(Ui.t("刷新", "Refresh"), false, v -> a.loadSources()), lp);
        page.addView(actions, ui.gap(Ui.fill(), 14));

        if (a.sourcesError != null) {
            TextView error = ui.text("✕ " + a.sourcesError, 13, ui.bad);
            error.setTextIsSelectable(true);
            page.addView(error, ui.gap(Ui.fill(), 14));
        }
        if (list == null) {
            if (a.sourcesError == null) page.addView(ui.spinner(), Ui.fill());
            return ui.scroll(page);
        }
        List<List<JSONObject>> groups = Paper.byColumn(list.optJSONArray("sources"));
        if (groups.isEmpty()) {
            page.addView(ui.message(Ui.t("还没有信源", "No sources yet"),
                    Ui.t("添加你想每天读的 RSS / Atom 信源：名称、地址和栏目。Taku 现印时只读启用的信源。",
                            "Add the RSS / Atom feeds you want to read every day: a name, the address and a column. Taku reads only enabled sources when it prints."),
                    null, null), Ui.fill());
            return ui.scroll(page);
        }
        long now = System.currentTimeMillis();
        for (List<JSONObject> group : groups) {
            page.addView(p.kicker(group.get(0).optString("category") + "  ·  " + group.size()), ui.gap(Ui.fill(), 22));
            page.addView(p.hairline(), ui.gap(Ui.fill(), 8));
            for (JSONObject s : group) {
                page.addView(row(a, s, now, zh), ui.gap(Ui.fill(), 2));
                page.addView(p.hairline());
            }
        }
        return ui.scroll(page);
    }

    private static View row(MainActivity a, JSONObject s, long now, boolean zh) {
        Ui ui = a.ui();
        Press p = a.press;
        LinearLayout row = ui.row();
        row.setPadding(0, ui.dp(10), 0, ui.dp(10));
        LinearLayout col = ui.column();
        boolean on = s.optBoolean("enabled");
        TextView name = p.title(s.optString("name"), 16);
        if (!on) name.setTextColor(ui.text3);
        col.addView(ui.oneLine(name), Ui.fill());
        col.addView(ui.oneLine(p.mono(s.optString("url"), 11, ui.text3)), ui.gap(Ui.fill(), 4));
        String fetch = Paper.fetchLine(s, now, zh);
        String meta = Ui.t("权重 ", "weight ") + Paper.weightText(s.optDouble("weight", 1.0)) + " · " + fetch;
        TextView m = ui.text(meta, 12, "failed".equals(s.optString("lastStatus")) ? ui.bad : ui.text2);
        col.addView(m, ui.gap(Ui.fill(), 4));
        if (!s.optString("note").isEmpty()) col.addView(ui.text(s.optString("note"), 12, ui.text3), ui.gap(Ui.fill(), 3));
        col.setOnClickListener(v -> form(a, s));
        row.addView(col, Ui.weight(1));
        Switch toggle = new Switch(a);
        toggle.setChecked(on);
        toggle.setContentDescription((on ? Ui.t("停用 ", "Disable ") : Ui.t("启用 ", "Enable ")) + s.optString("name"));
        toggle.setOnCheckedChangeListener((button, checked) -> {
            button.setEnabled(false);
            Broker.call(a, "daily/sources/update", Paper.sourceToggle(s.optString("id"), checked), reply -> {
                button.setEnabled(true);
                if (!reply.ok) {
                    button.setOnCheckedChangeListener(null);
                    button.setChecked(!checked);
                    a.ui().toast(MainActivity.why(reply));
                    a.render();
                    return;
                }
                a.sourcesChanged();
            });
        });
        LinearLayout.LayoutParams tp = Ui.wrap();
        tp.leftMargin = ui.dp(10);
        row.addView(toggle, tp);
        return row;
    }

    /** Add ({@code source} null) or edit a source; edit also offers removal behind a confirmation. */
    static void form(MainActivity a, JSONObject source) {
        Ui ui = a.ui();
        boolean adding = source == null;
        Sheet sheet = new Sheet(ui, adding ? Ui.t("新增信源", "Add source") : Ui.t("编辑信源", "Edit source"));
        EditText name = ui.field(Ui.t("例如：某某博客", "e.g. A blog"), false);
        EditText url = ui.field(Ui.t("RSS / Atom 订阅地址", "RSS / Atom feed address"), false);
        url.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        EditText category = ui.field(Ui.t("例如：AI 前沿、开发者", "e.g. AI, Dev"), false);
        EditText weight = ui.field(Ui.t("1（平常）· 0.1–5", "1 (normal) · 0.1–5"), false);
        weight.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        if (!adding) {
            name.setText(source.optString("name"));
            url.setText(source.optString("url"));
            category.setText(source.optString("category"));
            weight.setText(String.valueOf(source.optDouble("weight", 1.0)));
        }
        sheet.field(Ui.t("名称", "Name"), name).field(Ui.t("地址（RSS / Atom）", "Address (RSS / Atom)"), url)
                .field(Ui.t("栏目（12 字以内）", "Column (12 characters)"), category).field(Ui.t("权重", "Weight"), weight);
        TextView error = ui.text("", 13, ui.bad);
        error.setVisibility(View.GONE);
        sheet.view(error);
        if (!adding) {
            LinearLayout danger = ui.row();
            danger.setGravity(Gravity.START);
            danger.addView(a.press.link(Ui.t("删除这个信源", "Remove this source"), v -> confirmRemove(a, sheet, source)));
            sheet.view(danger);
        }
        boolean[] busy = {false};
        sheet.action(Ui.t("取消", "Cancel"), false, () -> true);
        sheet.action(adding ? Ui.t("添加", "Add") : Ui.t("保存", "Save"), true, () -> {
            if (busy[0]) return false;
            busy[0] = true;
            JSONObject args = adding
                    ? Paper.sourceAdd(name.getText().toString(), url.getText().toString(), category.getText().toString(), weight.getText().toString())
                    : Paper.sourceEdit(source.optString("id"), name.getText().toString(), url.getText().toString(), category.getText().toString(),
                            weight.getText().toString());
            Broker.call(a, adding ? "daily/sources/add" : "daily/sources/update", args, reply -> {
                busy[0] = false;
                if (!reply.ok) {
                    error.setText("✕ " + MainActivity.why(reply));
                    error.setVisibility(View.VISIBLE);
                    return;
                }
                sheet.dialog.dismiss();
                a.ui().toast(adding ? Ui.t("已添加", "Added") : Ui.t("已保存", "Saved"));
                a.sourcesChanged();
            });
            return false;
        });
        sheet.show();
    }

    private static void confirmRemove(MainActivity a, Sheet form, JSONObject source) {
        Ui ui = a.ui();
        Sheet confirm = new Sheet(ui, Ui.t("删除信源？", "Remove source?"));
        confirm.text(Ui.t("删除「" + source.optString("name") + "」后，Taku 现印时不再读它。已经印出的稿件和你的反馈都会保留。",
                "Taku stops reading \"" + source.optString("name") + "\". Stories already printed and your feedback stay."));
        confirm.action(Ui.t("取消", "Cancel"), false, () -> true);
        confirm.action(Ui.t("删除", "Remove"), true, () -> {
            Broker.call(a, "daily/sources/remove", Paper.sourceRemove(source.optString("id")), reply -> {
                if (!reply.ok) { a.ui().toast(MainActivity.why(reply)); return; }
                form.dialog.dismiss();
                a.ui().toast(Ui.t("已删除", "Removed"));
                a.sourcesChanged();
            });
            return true;
        });
        confirm.show();
    }
}
