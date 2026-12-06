package org.haipro.pulse;

import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.time.ZoneId;
import java.util.Map;
import org.haipro.suite.Ui;
import org.haipro.suite.core.Envelope;
import org.haipro.suite.core.Fmt;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 钩子: every timed (cron) and event hook on the proactive event bus, the broker port of Renma's hook bindings.
 * Shows name, trigger, on/off, last and next firing; new hooks wake TAKU's main chat; on/off and delete are the
 * user surface's {@code events/set} and {@code events/delete}.
 */
final class HooksTab extends Tab {
    private static final String[] METHODS = {"events/list", "ambient/config"};
    private static final String[] CADENCES = {"immediate", "batch", "silent_buffer"};

    HooksTab(MainActivity deck) { super(deck); }

    @Override String name() { return t("钩子", "HOOKS"); }

    @Override String[] methods() { return METHODS; }

    @Override JSONObject args(String method, long now) { return new JSONObject(); }

    @Override void render(LinearLayout page, Map<String, Envelope> replies, long now) {
        Envelope list = replies.get("events/list"), ambient = replies.get("ambient/config");
        LinearLayout keys = ui.row();
        ink.addInline(keys, ink.key(t("+ 新建钩子", "+ NEW HOOK"), true, v -> create(ambient)), 0);
        ui.add(page, keys, 12);
        if (failed(page, list)) return;
        JSONArray bindings = list.result.optJSONArray("bindings");
        int timed = 0, events = 0, on = 0;
        for (int i = 0; bindings != null && i < bindings.length(); i++) {
            JSONObject b = bindings.optJSONObject(i);
            if (b == null) continue;
            if (Deck.isCron(b)) timed++; else events++;
            if (b.optBoolean("enabled", true)) on++;
        }
        LinearLayout summary = ui.row();
        ink.addInline(summary, ink.block(t("启用 ", "ON ") + on), 0);
        ink.addInline(summary, ink.tag(t("定时 ", "TIMED ") + timed), 8);
        ink.addInline(summary, ink.tag(t("事件 ", "EVENT ") + events), 8);
        ui.add(page, summary, 12);

        section(page, t("定时钩子", "Timed hooks"), null);
        group(page, bindings, true, now);
        section(page, t("事件钩子", "Event hooks"), null);
        group(page, bindings, false, now);
    }

    private void group(LinearLayout page, JSONArray bindings, boolean cron, long now) {
        int shown = 0;
        for (int i = 0; bindings != null && i < bindings.length(); i++) {
            JSONObject b = bindings.optJSONObject(i);
            if (b == null || Deck.isCron(b) != cron) continue;
            ui.add(page, card(b, now), 10);
            shown++;
        }
        if (shown == 0) ui.add(page, ink.empty(cron ? t("没有定时钩子。", "No timed hooks.") : t("没有事件钩子。", "No event hooks.")), 4);
    }

    private LinearLayout card(JSONObject b, long now) {
        boolean enabled = b.optBoolean("enabled", true);
        LinearLayout c = ink.frame();
        LinearLayout top = ui.row();
        top.addView(ink.oneLine(ink.heading(Deck.hookName(b, zh()))), Ui.weight(1));
        LinearLayout.LayoutParams lp = Ui.wrap();
        lp.leftMargin = ui.dp(8);
        top.addView(ink.toggle(enabled, v -> deck.write("events/set",
                args("id", b.optString("id"), "enabled", !enabled, "expectedRevision", b.optLong("revision")), null)), lp);
        c.addView(top);
        c.addView(ink.mono(Deck.hookTrigger(b, zh()), 12, ink.ink), ui.gap(Ui.fill(), 8));
        long last = Deck.lastTriggered(b);
        String line = last > 0 ? t("最近触发 ", "Last fired ") + Fmt.ago(last, now, zh()) : t("从未触发", "Never fired");
        JSONObject cron = b.optJSONObject("cron");
        if (cron != null && enabled && cron.optLong("nextFireAt") > 0) line += t(" · 下次 ", " · next ") + Tab.clock(cron.optLong("nextFireAt"), now);
        c.addView(ink.small(line), ui.gap(Ui.fill(), 6));
        LinearLayout tags = ui.row();
        ink.addInline(tags, ink.tag("preauthorized".equals(b.optString("authorization")) ? t("自动唤醒", "AUTO WAKE") : t("需你确认", "ASKS FIRST")), 0);
        if ("agent".equals(b.optString("createdBy"))) ink.addInline(tags, ink.tag(t("AGENT 建", "BY AGENT")), 6);
        if (b.optInt("pending") > 0) ink.addInline(tags, ink.block(t("待发 ", "PENDING ") + b.optInt("pending")), 6);
        if (b.optInt("buffered") > 0) ink.addInline(tags, ink.block(t("缓存 ", "BUFFERED ") + b.optInt("buffered")), 6);
        c.addView(ink.strip(tags), ui.gap(Ui.fill(), 8));
        String instructions = b.optString("instructions");
        if (!instructions.isEmpty()) {
            TextView d = ink.muted(instructions);
            d.setMaxLines(2);
            c.addView(d, ui.gap(Ui.fill(), 8));
        }
        LinearLayout keys = ui.row();
        ink.addInline(keys, ink.key(t("删除", "DELETE"), false, v -> confirmDelete(b)), 0);
        c.addView(keys, ui.gap(Ui.fill(), 12));
        return c;
    }

    private void confirmDelete(JSONObject b) {
        ink.new Sheet(t("删除钩子？", "Delete hook?"))
                .view(ink.body(Deck.hookName(b, zh())))
                .view(ink.mono(Deck.hookTrigger(b, zh()), 12, ink.ink2))
                .view(ink.muted(t("删除后，等待中和缓存的事件一并丢弃。只想暂停，用开关关掉即可。",
                        "Pending and buffered events are dropped with it. To pause it, switch it off instead.")))
                .key(t("取消", "CANCEL"), false, null)
                .key(t("删除", "DELETE"), true, () -> { deck.write("events/delete", args("id", b.optString("id")), null); return true; })
                .show();
    }

    /** A new hook for TAKU's main chat: timed (cron) or on an event source, preauthorized like any hook the owner sets. */
    private void create(Envelope ambient) {
        Ink.Sheet sheet = ink.new Sheet(t("新建钩子", "New hook"));
        boolean[] cron = {true};
        String[] cadence = {"immediate"};
        EditText label = ink.field(t("名称，如：早间简报", "Name, e.g. Morning brief"), false);
        EditText expr = ink.field("0 9 * * *", false);
        EditText source = ink.field(t("来源，如：notification", "Source, e.g. notification"), false);
        EditText key = ink.field(t("匹配键，* 表示任意", "Match key, * for any"), false);
        EditText instructions = ink.field(t("唤醒时交给 Agent 的说明", "What the Agent should do when it fires"), true);
        LinearLayout cronBox = ui.column(), eventBox = ui.column();
        cronBox.addView(ink.label(t("cron（分 时 日 月 周） · ", "cron (min hour day month weekday) · ") + ZoneId.systemDefault().getId()));
        cronBox.addView(expr, ui.gap(Ui.fill(), 6));
        eventBox.addView(ink.label(t("事件来源", "Event source")));
        eventBox.addView(source, ui.gap(Ui.fill(), 6));
        eventBox.addView(ink.label(t("匹配键", "Match key")), ui.gap(Ui.fill(), 10));
        eventBox.addView(key, ui.gap(Ui.fill(), 6));
        LinearLayout cadences = ui.row();
        TextView[] cadenceChips = new TextView[CADENCES.length];
        for (int i = 0; i < CADENCES.length; i++) {
            String value = CADENCES[i];
            cadenceChips[i] = ink.chip(Deck.cadence(value, zh()), i == 0, v -> {
                cadence[0] = value;
                for (int j = 0; j < CADENCES.length; j++) ink.mark(cadenceChips[j], CADENCES[j].equals(value));
            });
            ink.addInline(cadences, cadenceChips[i], 6);
        }
        eventBox.addView(ink.label(t("节奏", "Cadence")), ui.gap(Ui.fill(), 10));
        eventBox.addView(ink.strip(cadences), ui.gap(Ui.fill(), 6));
        eventBox.setVisibility(View.GONE);
        LinearLayout kinds = ui.row();
        TextView timed = ink.chip(t("定时", "Timed"), true, null), event = ink.chip(t("事件", "Event"), false, null);
        timed.setOnClickListener(v -> { cron[0] = true; ink.mark(timed, true); ink.mark(event, false); cronBox.setVisibility(View.VISIBLE); eventBox.setVisibility(View.GONE); });
        event.setOnClickListener(v -> { cron[0] = false; ink.mark(timed, false); ink.mark(event, true); cronBox.setVisibility(View.GONE); eventBox.setVisibility(View.VISIBLE); });
        ink.addInline(kinds, timed, 0);
        ink.addInline(kinds, event, 6);
        sheet.field(t("类型", "Kind"), kinds).field(t("名称", "Name"), label).view(cronBox).view(eventBox)
                .field(t("说明", "Instructions"), instructions)
                .key(t("取消", "CANCEL"), false, null)
                .key(t("保存", "SAVE"), true, () -> {
                    if (ambient == null || !ambient.ok) { sheet.fail(ambient == null ? "SOURCE_UNAVAILABLE" : ambient.code); return false; }
                    String thread = Deck.hookThread(ambient.result);
                    if (thread.isEmpty()) { sheet.fail("EVENT_THREAD_INVALID"); return false; }
                    deck.write(sheet, "events/set", Deck.newHook(thread, cron[0], label.getText().toString(), expr.getText().toString(),
                            ZoneId.systemDefault().getId(), source.getText().toString(), key.getText().toString(), cadence[0],
                            instructions.getText().toString()));
                    return false;
                }).show();
    }
}
