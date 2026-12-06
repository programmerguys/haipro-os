package org.haipro.pulse;

import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.LinkedHashMap;
import java.util.Map;
import org.haipro.suite.Ui;
import org.haipro.suite.core.Envelope;
import org.haipro.suite.core.Fmt;
import org.json.JSONArray;
import org.json.JSONObject;

/** 脉搏: how the owner is right now, today's calendar and surroundings, the heartbeat and the pulse history. */
final class PulseTab extends Tab {
    private static final String[] METHODS = {"pulse/get", "ambient/recent", "heartbeat/status"};

    PulseTab(MainActivity deck) { super(deck); }

    @Override String name() { return t("脉搏", "PULSE"); }

    @Override String[] methods() { return METHODS; }

    @Override JSONObject args(String method, long now) {
        switch (method) {
            case "pulse/get": return args("historyLimit", 12);
            case "ambient/recent": return args("limit", 100, "since", now - 86_400_000L);
            default: return new JSONObject();
        }
    }

    @Override void render(LinearLayout page, Map<String, Envelope> replies, long now) {
        Envelope pulse = replies.get("pulse/get");
        JSONObject current = pulse != null && pulse.ok ? pulse.result.optJSONObject("current") : null;
        section(page, t("此刻", "Right now"), current == null ? null : t("更新于 ", "Updated ") + Fmt.ago(current.optLong("updatedAt"), now, zh()));
        if (!failed(page, pulse)) state(page, current);
        section(page, t("今日", "Today"), java.time.LocalDate.now().toString());
        today(page, replies.get("ambient/recent"), now);
        section(page, t("心跳", "Heartbeat"), null);
        heartbeat(page, replies.get("heartbeat/status"), now);
        if (pulse != null && pulse.ok) history(page, pulse.result.optJSONArray("history"), now);
    }

    // ---------------------------------------------------------------- the state card

    private void state(LinearLayout page, JSONObject current) {
        LinearLayout c = ink.frame();
        LinearLayout top = ui.row();
        String mood = current == null ? "" : current.optString("mood");
        top.addView(ink.oneLine(ink.display(mood.isEmpty() ? "—" : mood, 30)), Ui.weight(1));
        if (current != null) top.addView(ink.block("agent".equals(current.optString("source")) ? "AGENT" : t("手动", "MANUAL")));
        c.addView(top);
        int energy = current == null ? 0 : current.optInt("energy");
        LinearLayout energyRow = ui.row();
        energyRow.addView(ink.label(t("精力", "Energy")));
        LinearLayout.LayoutParams lp = Ui.wrap();
        lp.leftMargin = ui.dp(10);
        energyRow.addView(ink.mono(Deck.energyCells(energy), 18, ink.ink), lp);
        LinearLayout.LayoutParams lp2 = Ui.wrap();
        lp2.leftMargin = ui.dp(8);
        energyRow.addView(ink.small(energy == 0 ? t("未记", "unset") : energy + "/" + Deck.ENERGY_MAX), lp2);
        c.addView(energyRow, ui.gap(Ui.fill(), 10));
        if (current == null) {
            c.addView(ink.muted(t("还没有记录此刻的状态。点「更新脉搏」写下第一条，Agent 也能在你说起时替你记。",
                    "Nothing recorded yet. Tap Update pulse for the first entry; the Agent can also note it when you tell it.")), ui.gap(Ui.fill(), 10));
        } else {
            field(c, t("场景", "Scene"), current.optString("scene"));
            field(c, t("焦点", "Focus"), current.optString("focus"));
            String note = current.optString("note");
            if (!note.isEmpty()) {
                TextView n = ink.muted(note);
                n.setMaxLines(4);
                c.addView(n, ui.gap(Ui.fill(), 8));
            }
        }
        LinearLayout keys = ui.row();
        ink.addInline(keys, ink.key(t("更新脉搏", "UPDATE PULSE"), true, v -> edit(current)), 0);
        c.addView(keys, ui.gap(Ui.fill(), 14));
        ui.add(page, c, 10);

        // One-tap rows: a mood or an energy level is written at once.
        LinearLayout moods = ui.row();
        for (String[] m : Deck.MOODS) {
            String word = t(m[0], m[1]);
            ink.addInline(moods, ink.chip(word, word.equals(mood), v -> quick("mood", word, current)), 6);
        }
        ui.add(page, ink.label(t("一键心情", "One-tap mood")), 12);
        ui.add(page, ink.strip(moods), 6);
        LinearLayout levels = ui.row();
        for (int i = 1; i <= Deck.ENERGY_MAX; i++) {
            int level = i;
            ink.addInline(levels, ink.chip(Deck.energyCells(level).substring(0, level), level == energy, v -> quick("energy", level, current)), 6);
        }
        ui.add(page, ink.label(t("一键精力", "One-tap energy")), 10);
        ui.add(page, ink.strip(levels), 6);
    }

    private void field(LinearLayout c, String name, String value) {
        LinearLayout r = ui.row();
        TextView l = ink.label(name);
        r.addView(l, new LinearLayout.LayoutParams(ui.dp(56), LinearLayout.LayoutParams.WRAP_CONTENT));
        r.addView(ink.oneLine(ink.body(value.isEmpty() ? "—" : value)), Ui.weight(1));
        c.addView(r, ui.gap(Ui.fill(), 6));
    }

    private void quick(String field, Object value, JSONObject current) {
        JSONObject a = args(field, value);
        if (current != null) Deck.put(a, "expectedUpdatedAt", current.optLong("updatedAt"));
        deck.write("pulse/set", a, null);
    }

    private void edit(JSONObject current) {
        JSONObject base = current == null ? new JSONObject() : current;
        Ink.Sheet sheet = ink.new Sheet(t("更新脉搏", "Update pulse"));
        EditText mood = ink.field(t("情绪，如：平静", "Mood, e.g. calm"), false);
        mood.setText(base.optString("mood"));
        LinearLayout moodKeys = ui.row();
        for (String[] m : Deck.MOODS) { String w = t(m[0], m[1]); ink.addInline(moodKeys, ink.chip(w, false, v -> mood.setText(w)), 6); }
        int[] energy = {base.optInt("energy")};
        LinearLayout energyKeys = ui.row();
        TextView[] cells = new TextView[Deck.ENERGY_MAX + 1];
        for (int i = 0; i <= Deck.ENERGY_MAX; i++) {
            int level = i;
            cells[i] = ink.chip(i == 0 ? t("不记", "none") : String.valueOf(i), i == energy[0], v -> {
                energy[0] = level;
                for (int j = 0; j < cells.length; j++) ink.mark(cells[j], j == level);
            });
            ink.addInline(energyKeys, cells[i], 6);
        }
        EditText scene = ink.field(t("场景，如：公司", "Scene, e.g. office"), false);
        scene.setText(base.optString("scene"));
        LinearLayout sceneKeys = ui.row();
        for (String[] s : Deck.SCENES) { String w = t(s[0], s[1]); ink.addInline(sceneKeys, ink.chip(w, false, v -> scene.setText(w)), 6); }
        EditText focus = ink.field(t("此刻最重要的一件事", "The one thing that matters now"), false);
        focus.setText(base.optString("focus"));
        EditText note = ink.field(t("备注", "Note"), true);
        note.setText(base.optString("note"));
        sheet.field(t("情绪", "Mood"), mood).view(ink.strip(moodKeys))
                .field(t("精力", "Energy"), ink.strip(energyKeys))
                .field(t("场景", "Scene"), scene).view(ink.strip(sceneKeys))
                .field(t("焦点", "Focus"), focus)
                .field(t("备注", "Note"), note)
                .key(t("取消", "CANCEL"), false, null)
                .key(t("保存", "SAVE"), true, () -> {
                    JSONObject change = Deck.pulseEdit(current, mood.getText().toString(), energy[0], scene.getText().toString(),
                            focus.getText().toString(), note.getText().toString());
                    if (change == null) return true;
                    deck.write(sheet, "pulse/set", change);
                    return false;
                })
                .show();
    }

    // ---------------------------------------------------------------- today

    private void today(LinearLayout page, Envelope ambient, long now) {
        LinearLayout c = ink.frame();
        c.addView(ink.label(t("日程", "Calendar")));
        if (deck.calendar == null) {
            c.addView(ink.muted(t("读取今日日程需要日历权限，只在本机读取。", "Today's calendar needs calendar access; it is read on this phone only.")), ui.gap(Ui.fill(), 6));
            LinearLayout keys = ui.row();
            ink.addInline(keys, ink.key(t("读取今日日程", "READ TODAY'S CALENDAR"), false, v -> deck.askCalendar()), 0);
            c.addView(keys, ui.gap(Ui.fill(), 10));
        } else if (deck.calendar.isEmpty()) {
            c.addView(ink.muted(t("今天没有日程。", "Nothing on the calendar today.")), ui.gap(Ui.fill(), 6));
        } else {
            for (String[] e : deck.calendar) {
                LinearLayout r = ui.row();
                r.addView(ink.mono(e[0], 13, ink.ink), new LinearLayout.LayoutParams(ui.dp(64), LinearLayout.LayoutParams.WRAP_CONTENT));
                r.addView(ink.oneLine(ink.body(e[1] + (e[2].isEmpty() ? "" : " · " + e[2]))), Ui.weight(1));
                c.addView(r, ui.gap(Ui.fill(), 6));
            }
        }
        c.addView(ink.hairline(), ui.gap(Ui.fill(), 12));
        c.addView(ink.label(t("环境感知 · 24 小时", "Ambient · 24 h")), ui.gap(Ui.fill(), 12));
        if (ambient == null || !ambient.ok) {
            String code = ambient == null ? "SOURCE_UNAVAILABLE" : ambient.code;
            LinearLayout r = ui.row();
            ink.addInline(r, ink.block("! " + code), 0);
            c.addView(r, ui.gap(Ui.fill(), 8));
            c.addView(ink.muted(Deck.explain(code, zh())), ui.gap(Ui.fill(), 4));
        } else {
            JSONArray events = ambient.result.optJSONArray("events");
            int n = events == null ? 0 : events.length();
            if (n == 0) {
                c.addView(ink.muted(t("最近 24 小时没有感知事件（缓冲只在内存里，Broker 重启后清空）。",
                        "No events in the last 24 h (the buffer is memory-only and empties on a broker restart).")), ui.gap(Ui.fill(), 6));
            } else {
                Map<String, Integer> bySource = new LinkedHashMap<>();
                for (int i = 0; i < n; i++) {
                    JSONObject e = events.optJSONObject(i);
                    if (e != null) bySource.merge(e.optString("source", "?"), 1, Integer::sum);
                }
                LinearLayout tags = ui.row();
                ink.addInline(tags, ink.block(n + t(" 条", " events")), 0);
                bySource.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(4)
                        .forEach(en -> ink.addInline(tags, ink.tag(en.getKey() + " ×" + en.getValue()), 6));
                c.addView(ink.strip(tags), ui.gap(Ui.fill(), 8));
                for (int i = 0; i < n && i < 3; i++) {
                    JSONObject e = events.optJSONObject(i);
                    if (e == null) continue;
                    String line = e.optString("title");
                    if (!e.optString("summary").isEmpty()) line += (line.isEmpty() ? "" : " — ") + e.optString("summary");
                    LinearLayout r = ui.row();
                    r.addView(ink.mono(Tab.clock(e.optLong("receivedAt", e.optLong("timestamp")), now), 12, ink.ink3),
                            new LinearLayout.LayoutParams(ui.dp(64), LinearLayout.LayoutParams.WRAP_CONTENT));
                    r.addView(ink.oneLine(ink.text(e.optString("source") + " · " + Fmt.clip(line, 120), 13, ink.ink)), Ui.weight(1));
                    c.addView(r, ui.gap(Ui.fill(), 6));
                }
            }
        }
        ui.add(page, c, 10);
    }

    // ---------------------------------------------------------------- heartbeat and history

    private void heartbeat(LinearLayout page, Envelope reply, long now) {
        if (failed(page, reply)) return;
        JSONObject h = reply.result;
        LinearLayout c = ink.frame();
        LinearLayout top = ui.row();
        ink.addInline(top, h.optBoolean("enabled") ? ink.block(t("心跳 开", "HEARTBEAT ON")) : ink.tag(t("心跳 关", "HEARTBEAT OFF")), 0);
        JSONObject cron = h.optJSONObject("cron");
        if (cron != null) ink.addInline(top, ink.mono("cron " + cron.optString("expr"), 12, ink.ink2), 10);
        c.addView(top);
        if (cron != null && h.optBoolean("enabled"))
            c.addView(ink.small(t("下一次 ", "Next ") + Tab.clock(cron.optLong("nextFireAt"), now) + " · " + cron.optString("timeZone")), ui.gap(Ui.fill(), 6));
        JSONObject last = h.optJSONObject("lastResult");
        if (last != null) {
            c.addView(ink.mono(t("第 ", "Round ") + last.optLong("round") + t(" 轮 · ", " · ") + last.optString("action") + " · " + last.optString("reason")
                    + " · " + Fmt.ago(last.optLong("at"), now, zh()), 12, ink.ink), ui.gap(Ui.fill(), 6));
        } else {
            c.addView(ink.muted(t("心跳还没有跑过一轮。", "The heartbeat has not run a round yet.")), ui.gap(Ui.fill(), 6));
        }
        ui.add(page, c, 10);
    }

    private void history(LinearLayout page, JSONArray history, long now) {
        section(page, t("最近心跳记录", "Recent pulse log"), history == null ? null : String.valueOf(history.length()));
        if (history == null || history.length() == 0) { ui.add(page, ink.empty(t("还没有记录。", "Nothing logged yet.")), 4); return; }
        LinearLayout c = ink.frame();
        for (int i = 0; i < history.length(); i++) {
            JSONObject h = history.optJSONObject(i);
            if (h == null) continue;
            if (c.getChildCount() > 0) c.addView(ink.hairline(), ui.gap(Ui.fill(), 8));
            LinearLayout r = ui.row();
            r.addView(ink.mono(Tab.clock(h.optLong("updatedAt"), now), 12, ink.ink2), new LinearLayout.LayoutParams(ui.dp(84), LinearLayout.LayoutParams.WRAP_CONTENT));
            String mood = h.optString("mood");
            r.addView(ink.oneLine(ink.body((mood.isEmpty() ? "—" : mood) + "  " + Deck.energyCells(h.optInt("energy")))), Ui.weight(1));
            if ("agent".equals(h.optString("source"))) r.addView(ink.tag("AGENT"));
            c.addView(r, ui.gap(Ui.fill(), c.getChildCount() == 0 ? 0 : 8));
            String detail = join(h.optString("scene"), h.optString("focus"));
            if (!detail.isEmpty()) c.addView(ink.oneLine(ink.small(detail)), ui.gap(Ui.fill(), 2));
        }
        ui.add(page, c, 10);
    }

    private static String join(String a, String b) {
        if (a.isEmpty()) return b;
        return b.isEmpty() ? a : a + " · " + b;
    }
}
