package org.haipro.daily;

import android.Manifest;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.provider.CalendarContract;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.haipro.suite.Broker;
import org.haipro.suite.SuiteActivity;
import org.haipro.suite.Taku;
import org.haipro.suite.Ui;
import org.haipro.suite.core.Envelope;
import org.haipro.suite.core.Fmt;
import org.haipro.suite.core.Signals;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro Daily: today's brief set like a printed broadsheet. Everything on the page comes from the broker's
 * {@code brief/context} (open work items, facts in force, contacts due, asset counts) plus
 * {@code delegate/list} for work running on the owner's Macs, and today's events from the phone's own
 * calendar. The last good reply is kept locally so the page opens instantly, marked as cached until the
 * fresh one arrives. "Write today's brief" hands the Agent a draft; the owner sends it.
 */
public final class MainActivity extends SuiteActivity {
    private static final int CALENDAR_REQUEST = 7;
    private SharedPreferences cache;
    private JSONObject brief, running;
    private List<String[]> events;
    private boolean fetching, calendarAsked;

    @Override protected String pageTitle() { return Ui.t("今日简报", "Today's brief"); }
    @Override protected String pageSubtitle() { return Ui.t("任务板 · 日程 · 在途 · 待联系", "Board · agenda · in flight · reach out"); }

    @Override protected void onHeader(Ui.Header h) {
        h.action(Ui.t("刷新", "Refresh"), v -> load());
        h.action(Ui.t("生成", "Write"), v -> {
            if (!Taku.draft(this, Ui.t(
                    "请按 HaiPro 日报的分区，为我写今天的晨间简报：先读 brief/context，再看今天的日历、Memory agenda 与 nudges，每条注明来源。",
                    "Write today's morning brief in the HaiPro Daily sections: read brief/context first, then today's calendar and "
                            + "Memory agenda and nudges, and cite the source of each item.")))
                ui.toast(Ui.t("未找到 Taku Agent", "Taku Agent is not installed"));
        });
    }

    @Override protected void load() {
        if (cache == null) {
            cache = getSharedPreferences("brief", MODE_PRIVATE);
            calendarAsked = cache.getBoolean("calendarAsked", false);
            try {
                String raw = cache.getString("context", null);
                if (raw != null) brief = new JSONObject(raw);
                String flight = cache.getString("running", null);
                if (flight != null) running = new JSONObject(flight);
            } catch (Exception corrupt) { brief = null; running = null; }
        }
        if (brief != null) render(true); else showLoading();
        askCalendarOnce();
        readCalendar();
        if (fetching) return;
        fetching = true;
        Broker.call(this, "brief/context", Broker.args("maxItems", 20), reply -> {
            if (!reply.ok) { fetching = false; if (brief == null || reply.needsGrant()) fail(reply); else ui.toast(Ui.explain(reply.code) + " · " + reply.code); return; }
            brief = reply.result;
            Broker.call(this, "delegate/list", Broker.args("status", "running", "limit", 10), flight -> {
                fetching = false;
                // A phone without configured Macs answers with an error here; the brief still stands.
                running = flight.ok ? flight.result : null;
                cache.edit().putString("context", brief.toString())
                        .putString("running", running == null ? null : running.toString())
                        .putLong("fetchedAt", System.currentTimeMillis()).apply();
                render(false);
            });
        });
    }

    // ---------------------------------------------------------------- calendar (on-device, read only)

    private void askCalendarOnce() {
        if (calendarAsked || checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED) return;
        calendarAsked = true;
        cache.edit().putBoolean("calendarAsked", true).apply();
        requestPermissions(new String[]{Manifest.permission.READ_CALENDAR}, CALENDAR_REQUEST);
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == CALENDAR_REQUEST) readCalendar();
    }

    private void readCalendar() {
        if (checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) { events = null; return; }
        Broker.background(() -> {
            List<String[]> rows = new ArrayList<>();
            ZoneId zone = ZoneId.systemDefault();
            long start = LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli(), end = start + 86_400_000L;
            android.net.Uri.Builder uri = CalendarContract.Instances.CONTENT_URI.buildUpon();
            android.content.ContentUris.appendId(uri, start);
            android.content.ContentUris.appendId(uri, end);
            String[] columns = {CalendarContract.Instances.BEGIN, CalendarContract.Instances.TITLE,
                    CalendarContract.Instances.EVENT_LOCATION, CalendarContract.Instances.ALL_DAY};
            try (Cursor c = getContentResolver().query(uri.build(), columns, null, null, CalendarContract.Instances.BEGIN + " ASC")) {
                DateTimeFormatter hm = DateTimeFormatter.ofPattern("HH:mm");
                while (c != null && c.moveToNext() && rows.size() < 12) {
                    String when = c.getInt(3) == 1 ? Ui.t("全天", "All day") : hm.format(Instant.ofEpochMilli(c.getLong(0)).atZone(zone));
                    rows.add(new String[]{when, c.getString(1) == null ? "" : c.getString(1), c.getString(2) == null ? "" : c.getString(2)});
                }
            } catch (Exception unavailable) { /* calendar provider missing: the section says so */ }
            runOnUiThread(() -> { events = rows; if (brief != null && !isDestroyed()) render(fetching); });
        });
    }

    // ---------------------------------------------------------------- the broadsheet

    private void render(boolean cached) {
        boolean zh = Ui.zh();
        long now = System.currentTimeMillis();
        LinearLayout page = ui.column();
        ZoneId zone;
        try { zone = ZoneId.of(brief.optString("zone", ZoneId.systemDefault().getId())); } catch (Exception bad) { zone = ZoneId.systemDefault(); }
        ZonedDateTime made = Instant.ofEpochMilli(brief.optLong("generatedAt", now)).atZone(zone);

        // Masthead.
        page.addView(ui.label("HaiPro Daily · " + (zh ? "第 " + made.getDayOfYear() + " 期" : "No. " + made.getDayOfYear())));
        String date = zh ? DateTimeFormatter.ofPattern("M月d日 EEEE", Locale.CHINA).format(made)
                : DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(Locale.getDefault()).format(made);
        page.addView(ui.serif(date, 30, ui.text, true), ui.gap(Ui.fill(), 10));
        String stamp = Ui.t("更新于 ", "Updated ") + DateTimeFormatter.ofPattern("HH:mm").format(made) + " · " + zone.getId()
                + (cached ? Ui.t(" · 本地缓存", " · cached") : "");
        page.addView(ui.muted(stamp), ui.gap(Ui.fill(), 6));
        page.addView(doubleRule(), ui.gap(Ui.fill(), 16));

        JSONArray items = brief.optJSONArray("workItems");
        JSONObject lead = Signals.lead(items);
        if (lead != null) {
            page.addView(ui.label(Ui.t("头条", "Lead")), ui.gap(Ui.fill(), 18));
            page.addView(ui.serif(lead.optString("title"), 23, ui.text, true), ui.gap(Ui.fill(), 8));
            if (!lead.optString("nextStep").isEmpty())
                page.addView(ui.serif(Ui.t("下一步：", "Next: ") + lead.optString("nextStep"), 16, ui.text2, false), ui.gap(Ui.fill(), 8));
            page.addView(meta(lead, now), ui.gap(Ui.fill(), 10));
        } else {
            page.addView(ui.serif(Ui.t("任务板是空的。今天由你来定头条。", "The board is empty. Today's lead is yours to set."), 20, ui.text2, false), ui.gap(Ui.fill(), 18));
        }

        // Agenda (this phone's calendar).
        section(page, Ui.t("今日日程", "Agenda"));
        if (events == null) {
            LinearLayout r = ui.row();
            r.addView(ui.muted(Ui.t("授权读取日历后，这里显示今天的日程。", "Allow calendar access to see today's events here.")), Ui.weight(1));
            r.addView(ui.button(Ui.t("授权", "Allow"), false, v -> requestPermissions(new String[]{Manifest.permission.READ_CALENDAR}, CALENDAR_REQUEST)));
            page.addView(r, ui.gap(Ui.fill(), 8));
        } else if (events.isEmpty()) {
            page.addView(ui.muted(Ui.t("今天没有日程。", "Nothing on the calendar today.")), ui.gap(Ui.fill(), 8));
        } else for (String[] e : events) page.addView(line(e[0], e[1], e[2]), ui.gap(Ui.fill(), 10));

        // In flight: Mac runs plus work items handed to someone.
        section(page, Ui.t("在途", "In flight"));
        int flying = 0;
        JSONArray tasks = running == null ? null : running.optJSONArray("tasks");
        for (int i = 0; tasks != null && i < tasks.length(); i++) {
            JSONObject t = tasks.optJSONObject(i);
            if (t == null) continue;
            flying++;
            String who = t.optString("nodeLabel", t.optString("nodeId")) + " · " + t.optString("runner");
            page.addView(line(Fmt.ago(t.optLong("createdAt"), now, zh), t.optString("title"), who), ui.gap(Ui.fill(), 10));
        }
        for (JSONObject item : Signals.delegated(items)) {
            flying++;
            page.addView(line(Ui.t("委派", "Handed"), item.optString("title"), item.optString("delegateRef")), ui.gap(Ui.fill(), 10));
        }
        if (flying == 0) page.addView(ui.muted(Ui.t("没有在途的委派。", "Nothing handed off right now.")), ui.gap(Ui.fill(), 8));

        List<JSONObject> owner = Signals.needsOwner(items);
        if (!owner.isEmpty()) {
            section(page, Ui.t("需要你", "Needs you"));
            for (JSONObject item : owner) page.addView(item(item, now), ui.gap(Ui.fill(), 10));
        }

        // The rest of the board.
        section(page, Ui.t("任务板", "Board"));
        JSONObject counts = brief.optJSONObject("workItemCounts");
        if (counts != null) page.addView(ui.muted(Ui.t("进行中 ", "Active ") + counts.optInt("active") + Ui.t(" · 等你 ", " · waiting ")
                + counts.optInt("waiting_user") + Ui.t(" · 受阻 ", " · blocked ") + counts.optInt("blocked")
                + Ui.t(" · 已完成 ", " · done ") + counts.optInt("done")), ui.gap(Ui.fill(), 8));
        int shown = 0;
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null || item == lead || owner.contains(item)) continue;
            page.addView(item(item, now), ui.gap(Ui.fill(), 10));
            shown++;
        }
        if (shown == 0) page.addView(ui.muted(Ui.t("其余无事。", "Nothing else open.")), ui.gap(Ui.fill(), 8));

        JSONArray due = brief.optJSONArray("dueContacts");
        if (due != null && due.length() > 0) {
            section(page, Ui.t("待联系", "Reach out"));
            for (int i = 0; i < due.length(); i++) {
                JSONObject c = due.optJSONObject(i);
                if (c == null) continue;
                long last = c.optLong("lastInteractionAt");
                page.addView(line(last > 0 ? Fmt.ago(last, now, zh) : Ui.t("从未", "never"), c.optString("name"), c.optString("relation")), ui.gap(Ui.fill(), 10));
            }
        }

        JSONArray facts = brief.optJSONArray("facts");
        if (facts != null && facts.length() > 0) {
            section(page, Ui.t("事实速览", "Facts in force"));
            for (int i = 0; i < facts.length() && i < 12; i++) {
                JSONObject f = facts.optJSONObject(i);
                if (f == null) continue;
                page.addView(line(f.optString("domain"), String.valueOf(f.opt("value")), f.optString("key")), ui.gap(Ui.fill(), 10));
            }
            if (facts.length() > 12) page.addView(ui.muted(Ui.t("另有 " + (facts.length() - 12) + " 条，见 HaiPro 记忆。", (facts.length() - 12) + " more in HaiPro Memory.")), ui.gap(Ui.fill(), 8));
        }

        page.addView(doubleRule(), ui.gap(Ui.fill(), 28));
        JSONObject assets = brief.optJSONObject("assetCounts");
        String foot = Ui.t("来源：本机任务服务 brief/context", "Source: brief/context on this phone");
        if (assets != null) foot = Ui.t("名片 ", "Cards ") + assets.optInt("cards") + Ui.t(" · 事实 ", " · facts ") + assets.optInt("facts")
                + Ui.t(" · 地点 ", " · places ") + assets.optInt("places") + "\n" + foot;
        TextView footer = ui.text(foot, 12, ui.text3);
        footer.setGravity(Gravity.CENTER);
        page.addView(footer, ui.gap(Ui.fill(), 12));
        show(ui.scroll(page));
    }

    private View doubleRule() {
        LinearLayout r = ui.column();
        r.addView(ui.rule());
        r.addView(ui.space(2));
        r.addView(ui.rule());
        return r;
    }

    private void section(LinearLayout page, String name) {
        page.addView(ui.rule(), ui.gap(Ui.fill(), 22));
        page.addView(ui.label(name), ui.gap(Ui.fill(), 12));
    }

    /** One print line: a narrow left column (time, status, domain), the text, and a muted note under it. */
    private View line(String left, String main, String note) {
        LinearLayout r = ui.row();
        r.setGravity(Gravity.TOP);
        TextView l = ui.mono(left, 12, ui.text3);
        r.addView(l, new LinearLayout.LayoutParams(ui.dp(66), LinearLayout.LayoutParams.WRAP_CONTENT));
        LinearLayout col = ui.column();
        col.addView(ui.serif(main, 16, ui.text, false));
        if (note != null && !note.isEmpty()) col.addView(ui.muted(note), ui.gap(Ui.fill(), 3));
        r.addView(col, Ui.weight(1));
        return r;
    }

    private View item(JSONObject item, long now) {
        LinearLayout col = ui.column();
        col.addView(ui.serif(item.optString("title"), 16, ui.text, false));
        if (!item.optString("nextStep").isEmpty()) col.addView(ui.muted(item.optString("nextStep")), ui.gap(Ui.fill(), 3));
        col.addView(meta(item, now), ui.gap(Ui.fill(), 6));
        return col;
    }

    private View meta(JSONObject item, long now) {
        LinearLayout r = ui.row();
        String status = item.optString("status");
        int color = status.equals("blocked") ? ui.bad : status.equals("waiting_user") ? ui.warn : ui.good;
        String word = status.equals("blocked") ? Ui.t("受阻", "Blocked") : status.equals("waiting_user") ? Ui.t("等你", "Waiting on you") : Ui.t("进行中", "Active");
        r.addView(ui.status(word, color));
        String extra = "";
        if (item.optInt("priority") != 0) extra += "P" + item.optInt("priority");
        if (item.optInt("stallCount") > 0) extra += (extra.isEmpty() ? "" : " · ") + Ui.t("停滞 ", "stalled ") + item.optInt("stallCount");
        long progress = item.optLong("lastProgressAt");
        if (progress > 0) extra += (extra.isEmpty() ? "" : " · ") + Ui.t("推进于 ", "moved ") + Fmt.ago(progress, now, Ui.zh());
        if (!extra.isEmpty()) {
            LinearLayout.LayoutParams p = Ui.wrap();
            p.leftMargin = ui.dp(10);
            r.addView(ui.text(extra, 12, ui.text3), p);
        }
        return r;
    }
}
