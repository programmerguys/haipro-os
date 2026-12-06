package org.haipro.pulse;

import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.Map;
import org.haipro.suite.Ui;
import org.haipro.suite.core.Envelope;
import org.haipro.suite.core.Fmt;
import org.json.JSONArray;
import org.json.JSONObject;

/** 目标: the owner's long-term goals, in progress and done, with pause / resume / complete / new / edit. */
final class GoalsTab extends Tab {
    private static final String[] METHODS = {"goals/list"};

    GoalsTab(MainActivity deck) { super(deck); }

    @Override String name() { return t("目标", "GOALS"); }

    @Override String[] methods() { return METHODS; }

    @Override JSONObject args(String method, long now) { return new JSONObject(); }

    @Override void render(LinearLayout page, Map<String, Envelope> replies, long now) {
        Envelope reply = replies.get("goals/list");
        LinearLayout keys = ui.row();
        ink.addInline(keys, ink.key(t("+ 新建目标", "+ NEW GOAL"), true, v -> edit(null)), 0);
        ui.add(page, keys, 12);
        if (failed(page, reply)) return;
        JSONObject counts = reply.result.optJSONObject("counts");
        LinearLayout tiles = ui.row();
        String[][] kinds = {{"active", t("进行中", "Active")}, {"paused", t("已暂停", "Paused")}, {"completed", t("已完成", "Done")}};
        for (int i = 0; i < kinds.length; i++) {
            LinearLayout tile = ink.frame();
            int n = counts == null ? 0 : counts.optInt(kinds[i][0]);
            tile.addView(ink.display(String.valueOf(n), 26));
            tile.addView(ink.label(kinds[i][1]), ui.gap(Ui.fill(), 4));
            LinearLayout.LayoutParams p = Ui.weight(1);
            if (i > 0) p.leftMargin = ui.dp(8);
            tiles.addView(tile, p);
        }
        ui.add(page, tiles, 12);

        JSONArray goals = reply.result.optJSONArray("goals");
        int open = 0, done = 0;
        for (int i = 0; goals != null && i < goals.length(); i++) {
            if ("completed".equals(goals.optJSONObject(i).optString("state"))) done++; else open++;
        }
        section(page, t("进行中", "In progress"), open == 0 ? null : String.valueOf(open));
        if (open == 0) ui.add(page, ink.empty(t("没有进行中的长期目标。用「新建目标」写下一个，Agent 也会按它推进。",
                "No goals in progress. Add one with New goal; the Agent works toward it too.")), 4);
        for (int i = 0; goals != null && i < goals.length(); i++) {
            JSONObject g = goals.optJSONObject(i);
            if (g != null && !"completed".equals(g.optString("state"))) ui.add(page, card(g, now), 10);
        }
        if (done > 0) {
            section(page, t("已完成", "Completed"), String.valueOf(done));
            for (int i = 0; goals != null && i < goals.length(); i++) {
                JSONObject g = goals.optJSONObject(i);
                if (g != null && "completed".equals(g.optString("state"))) ui.add(page, card(g, now), 10);
            }
        }
    }

    private LinearLayout card(JSONObject g, long now) {
        String state = g.optString("state");
        LinearLayout c = ink.frame();
        LinearLayout top = ui.row();
        TextView title = ink.heading(g.optString("title"));
        top.addView(title, Ui.weight(1));
        LinearLayout.LayoutParams lp = Ui.wrap();
        lp.leftMargin = ui.dp(8);
        top.addView("active".equals(state) ? ink.block(Deck.goalState(state, zh())) : ink.tag(Deck.goalState(state, zh())), lp);
        c.addView(top);
        c.addView(ink.mono(Deck.progressRule(g.optInt("progress")), 14, ink.ink), ui.gap(Ui.fill(), 10));
        String milestone = g.optString("milestone");
        if (!milestone.isEmpty()) c.addView(ink.body(t("里程碑 · ", "Milestone · ") + milestone), ui.gap(Ui.fill(), 6));
        String detail = g.optString("detail");
        if (!detail.isEmpty()) {
            TextView d = ink.muted(detail);
            d.setMaxLines(3);
            c.addView(d, ui.gap(Ui.fill(), 6));
        }
        String summary = g.optString("summary");
        if (!summary.isEmpty()) c.addView(ink.muted(t("总结 · ", "Summary · ") + summary), ui.gap(Ui.fill(), 6));
        String when = "completed".equals(state) ? t("完成于 ", "Completed ") + Fmt.ago(g.optLong("completedAt"), now, zh())
                : "paused".equals(state) ? t("暂停于 ", "Paused ") + Fmt.ago(g.optLong("pausedAt"), now, zh())
                : t("更新于 ", "Updated ") + Fmt.ago(g.optLong("updatedAt"), now, zh());
        c.addView(ink.small(when), ui.gap(Ui.fill(), 8));
        LinearLayout keys = ui.row();
        for (String method : Deck.goalActions(state)) {
            switch (method) {
                case "goals/pause": ink.addInline(keys, ink.key(t("暂停", "PAUSE"), false, v -> move(g, method)), 8); break;
                case "goals/resume": ink.addInline(keys, ink.key(t("恢复", "RESUME"), false, v -> move(g, method)), 8); break;
                default: ink.addInline(keys, ink.key(t("标记完成", "COMPLETE"), true, v -> complete(g)), 8); break;
            }
        }
        ink.addInline(keys, ink.key(t("编辑", "EDIT"), false, v -> edit(g)), 8);
        c.addView(ink.strip(keys), ui.gap(Ui.fill(), 12));
        return c;
    }

    private void move(JSONObject g, String method) {
        deck.write(method, args("id", g.optString("id"), "expectedUpdatedAt", g.optLong("updatedAt")), null);
    }

    private void complete(JSONObject g) {
        Ink.Sheet sheet = ink.new Sheet(t("标记完成：", "Complete: ") + g.optString("title"));
        EditText summary = ink.field(t("一句话总结（可不填）", "One-line summary (optional)"), true);
        sheet.field(t("总结", "Summary"), summary)
                .key(t("取消", "CANCEL"), false, null)
                .key(t("完成", "COMPLETE"), true, () -> {
                    JSONObject a = args("id", g.optString("id"), "expectedUpdatedAt", g.optLong("updatedAt"));
                    String s = summary.getText().toString().trim();
                    if (!s.isEmpty()) Deck.put(a, "summary", s);
                    deck.write(sheet, "goals/complete", a);
                    return false;
                }).show();
    }

    /** New goal (g == null) or an edit of g's title, milestone, progress and detail; delete lives here too. */
    private void edit(JSONObject g) {
        boolean create = g == null;
        Ink.Sheet sheet = ink.new Sheet(create ? t("新建目标", "New goal") : t("编辑目标", "Edit goal"));
        EditText title = ink.field(t("想达成什么，如：跑完半马", "What you are working toward"), false);
        EditText milestone = ink.field(t("当前里程碑，如：连续跑 10 公里", "Current milestone"), false);
        EditText progress = ink.field("0–100", false);
        progress.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditText detail = ink.field(t("为什么、怎么做（可不填）", "Why and how (optional)"), true);
        if (!create) {
            title.setText(g.optString("title"));
            milestone.setText(g.optString("milestone"));
            progress.setText(String.valueOf(g.optInt("progress")));
            detail.setText(g.optString("detail"));
        }
        sheet.field(t("标题", "Title"), title).field(t("里程碑", "Milestone"), milestone)
                .field(t("进度 %", "Progress %"), progress).field(t("说明", "Detail"), detail);
        if (!create) sheet.key(t("删除", "DELETE"), false, () -> { confirmDelete(g); return true; });
        sheet.key(t("取消", "CANCEL"), false, null).key(t("保存", "SAVE"), true, () -> {
            JSONObject a = new JSONObject();
            String p = progress.getText().toString().trim();
            int value;
            try { value = p.isEmpty() ? 0 : Integer.parseInt(p); }
            catch (NumberFormatException bad) { sheet.fail("GOAL_PROGRESS_INVALID"); return false; }
            Deck.put(a, "title", title.getText().toString().trim());
            Deck.put(a, "milestone", milestone.getText().toString().trim());
            Deck.put(a, "progress", value);
            Deck.put(a, "detail", detail.getText().toString().trim());
            if (!create) {
                Deck.put(a, "id", g.optString("id"));
                Deck.put(a, "expectedUpdatedAt", g.optLong("updatedAt"));
            }
            deck.write(sheet, create ? "goals/add" : "goals/update", a);
            return false;
        }).show();
    }

    private void confirmDelete(JSONObject g) {
        ink.new Sheet(t("删除目标？", "Delete goal?"))
                .view(ink.body(g.optString("title")))
                .view(ink.muted(t("删除后不能恢复。只是暂时不做，可以用「暂停」。", "This cannot be undone. To set it aside for now, pause it instead.")))
                .key(t("取消", "CANCEL"), false, null)
                .key(t("删除", "DELETE"), true, () -> {
                    deck.write("goals/delete", args("id", g.optString("id"), "expectedUpdatedAt", g.optLong("updatedAt")), null);
                    return true;
                }).show();
    }
}
