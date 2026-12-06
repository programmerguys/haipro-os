package org.haipro.pulse;

import android.Manifest;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.CalendarContract;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.haipro.suite.Broker;
import org.haipro.suite.SuiteActivity;
import org.haipro.suite.Ui;
import org.haipro.suite.core.Envelope;
import org.haipro.suite.core.Fmt;
import org.json.JSONObject;

/**
 * HaiPro 指挥台 (HaiPro Pulse): the owner's e-ink command deck, four tabs over the task service.
 *
 * <ul>
 *   <li><b>脉搏</b> — the life pulse ({@code pulse/get}, set by hand with {@code pulse/set}), today's calendar
 *       (this app's own {@code READ_CALENDAR}, asked only when the owner taps for it), an ambient summary
 *       ({@code ambient/recent}), the heartbeat ({@code heartbeat/status}) and the pulse history.</li>
 *   <li><b>目标</b> — long-term goals ({@code goals/list}; add, edit, pause, resume, complete, delete).</li>
 *   <li><b>钩子</b> — timed and event hooks on the proactive event bus ({@code events/list}; new hooks wake TAKU's
 *       main chat from {@code ambient/config}; on/off and delete with {@code events/set}, {@code events/delete}).</li>
 *   <li><b>节点</b> — linked machines ({@code remote/nodes} joined with {@code delegate/nodes}: online state,
 *       poll latency, capability capsules) and this phone ({@code ota/status}, one-tap {@code ota/check}).</li>
 * </ul>
 *
 * Only the open tab's sources are read: on open, on refresh, after every write and every 30 s while on screen.
 * All of it sits behind {@code taku.root}; until the owner grants it the access gate shows and nothing is faked.
 */
public final class MainActivity extends SuiteActivity {
    static final long REFRESH_MS = 30_000;
    private static final int CALENDAR_REQUEST = 7;
    Ink ink;
    private Tab[] tabs;
    private int current;
    private final Map<String, Envelope> replies = new HashMap<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable tick = this::load;
    private SharedPreferences prefs;
    private boolean resumed;
    private int round;
    private long refreshedAt;
    /** The last refused write, shown above the tab until the next successful one. */
    private String notice;
    /** Today's calendar rows {time, title, place}; null while this app may not read the calendar. */
    List<String[]> calendar;

    Ui ui() { return ui; }

    @Override protected String pageTitle() { return Ui.t("指挥台", "Pulse"); }
    @Override protected String pageSubtitle() { return Ui.t("脉搏 · 目标 · 钩子 · 节点", "Pulse · goals · hooks · nodes"); }

    @Override protected void onHeader(Ui.Header h) {
        ink = new Ink(ui);
        TextView refresh = ink.key(Ui.t("刷新", "REFRESH"), false, v -> reload());
        refresh.setMinHeight(ui.dp(32));
        h.actions.addView(refresh, Ui.wrap());
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("pulse", MODE_PRIVATE);
        tabs = new Tab[]{new PulseTab(this), new GoalsTab(this), new HooksTab(this), new NodesTab(this)};
        current = Math.max(0, Math.min(tabs.length - 1, state != null ? state.getInt("tab", 0) : prefs.getInt("tab", 0)));
        // The e-ink shell: sage paper (night: ink black) under the shared header, square monospace title.
        View root = (View) body.getParent();
        root.setBackgroundColor(ink.paper);
        getWindow().getDecorView().setBackgroundColor(ink.paper);
        header.view.setBackgroundColor(ink.paper);
        header.title.setTextColor(ink.ink);
        header.title.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        header.subtitle.setTextColor(ink.ink2);
        header.subtitle.setTypeface(Typeface.MONOSPACE);
        readCalendar();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("tab", current);
    }

    @Override protected void onResume() { resumed = true; super.onResume(); }

    @Override protected void onPause() {
        super.onPause();
        resumed = false;
        main.removeCallbacks(tick);
    }

    void reload() { load(); }

    void select(int index) {
        if (index == current) { reload(); return; }
        current = index;
        prefs.edit().putInt("tab", index).apply();
        replies.clear();
        load();
    }

    @Override protected void load() {
        main.removeCallbacks(tick);
        Tab tab = tabs[current];
        if (replies.isEmpty()) frame(ui.spinner());
        int asked = ++round;
        long now = System.currentTimeMillis();
        String[] methods = tab.methods();
        Map<String, Envelope> fresh = new HashMap<>();
        for (String method : methods) {
            Broker.call(this, method, tab.args(method, now), reply -> {
                if (asked != round) return;
                fresh.put(method, reply);
                if (fresh.size() < methods.length) return;
                replies.clear();
                replies.putAll(fresh);
                refreshedAt = System.currentTimeMillis();
                render();
                if (resumed) main.postDelayed(tick, REFRESH_MS);
            });
        }
    }

    void render() {
        if (replies.isEmpty()) return;
        boolean denied = true;
        for (Envelope e : replies.values()) denied &= e.needsGrant();
        if (denied) { show(gate(replies.values().iterator().next())); return; }
        long now = System.currentTimeMillis();
        LinearLayout page = ui.column();
        LinearLayout meta = ui.row();
        meta.addView(ink.small(Ui.t("每 30 秒刷新 · 上次 ", "Refreshes every 30 s · last ") + Fmt.ago(refreshedAt, now, Ui.zh())), Ui.weight(1));
        page.addView(meta, Ui.fill());
        if (notice != null) ui.add(page, ink.problem(notice, null), 10);
        tabs[current].render(page, replies, now);
        frame(ink.scroll(page));
    }

    /** The tab's content above the tab bar (the bar stays while a tab loads). */
    private void frame(View content) {
        LinearLayout column = ui.column();
        column.addView(content, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        String[] names = new String[tabs.length];
        for (int i = 0; i < tabs.length; i++) names[i] = tabs[i].name();
        column.addView(ink.tabs(names, current, this::select), Ui.fill());
        show(column);
    }

    /**
     * One write. A refusal keeps its code on screen (and in a toast) instead of failing silently; either way the
     * tab reloads so it shows the broker's truth. {@code after} runs only on success.
     */
    void write(String method, JSONObject args, Consumer<Envelope> after) {
        Broker.call(this, method, args, reply -> {
            if (reply.ok) {
                notice = null;
                if (after != null) after.accept(reply);
            } else {
                notice = reply.code;
                ui.toast(reply.code + " · " + Deck.explain(reply.code, Ui.zh()));
            }
            load();
        });
    }

    /** A write from a sheet: success closes it and reloads; a refusal stays in the sheet with what was typed. */
    void write(Ink.Sheet sheet, String method, JSONObject args) {
        Broker.call(this, method, args, reply -> {
            if (!reply.ok) { sheet.fail(reply.code); return; }
            notice = null;
            sheet.dialog.dismiss();
            load();
        });
    }

    // ---------------------------------------------------------------- today's calendar

    void askCalendar() {
        if (checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED) { readCalendar(); return; }
        requestPermissions(new String[]{Manifest.permission.READ_CALENDAR}, CALENDAR_REQUEST);
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == CALENDAR_REQUEST) readCalendar();
    }

    private void readCalendar() {
        if (checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) { calendar = null; return; }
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
                while (c != null && c.moveToNext() && rows.size() < 10) {
                    String when = c.getInt(3) == 1 ? Ui.t("全天", "All day") : hm.format(Instant.ofEpochMilli(c.getLong(0)).atZone(zone));
                    rows.add(new String[]{when, c.getString(1) == null ? "" : c.getString(1), c.getString(2) == null ? "" : c.getString(2)});
                }
            } catch (Exception unavailable) { /* no calendar provider: the section says there is nothing today */ }
            runOnUiThread(() -> {
                calendar = rows;
                if (!isDestroyed() && current == 0 && !replies.isEmpty()) render();
            });
        });
    }
}
