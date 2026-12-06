package org.haipro.daily;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import java.util.HashMap;
import java.util.Map;
import org.haipro.daily.core.Paper;
import org.haipro.suite.Broker;
import org.haipro.suite.SuiteActivity;
import org.haipro.suite.Taku;
import org.haipro.suite.Ui;
import org.haipro.suite.core.Envelope;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro Daily (HaiPro 日报): the owner's private newspaper, after the Renma Times. Three tabs over the broker's
 * {@code daily/*}: the paper (masthead with the 晨刊/夜刊 capsule, the leader, the lead, side stories and briefs, a
 * story opening as a clipping with its whole text, the original's link and 喜欢 / 少看这类 written straight back),
 * the shelf of past issues (one tap switches the paper; issues already read are kept, so switching back is instant)
 * and the sources (switch on and off, add, edit, remove). The phone has no press: 现印 hands the Agent a draft that
 * reads the sources and publishes the issue with {@code daily/editions/publish}; the owner sends it.
 *
 * <p>The last front page is kept on the phone, so the paper opens with something to read while the fresh one is
 * fetched. Every failure says what went wrong with its code; nothing on the page is ever made up.
 */
public final class MainActivity extends SuiteActivity {
    static final int PAPER = 0, SHELF = 1, SOURCES = 2;

    Press press;
    private SharedPreferences cache;
    private LinearLayout frame, tabs;
    private FrameLayout content;
    int tab = PAPER;

    /** {@code daily/front}: the newest issue whole, the shelf, counts. Null until the first answer (or the cached one). */
    JSONObject front;
    /** The shelf as far as it has been read: the front's list, then older pages. */
    JSONArray shelf = new JSONArray();
    boolean shelfComplete;
    /** The issue being read; null follows the newest. */
    JSONObject reading;
    /** Issues already fetched, by id: switching between them needs no round trip. */
    final Map<String, JSONObject> editions = new HashMap<>();
    /** {@code daily/sources/list}, and why it failed when it did. */
    JSONObject sources;
    String sourcesError;
    /** A failure to show on the paper above the cached page (the code stays visible). */
    String paperError;
    boolean cached, fetching;

    /** The suite's design system for this activity's pages (the field itself is protected in SuiteActivity). */
    Ui ui() { return ui; }

    @Override protected String pageTitle() { return Ui.t("HaiPro 日报", "HaiPro Daily"); }
    @Override protected String pageSubtitle() { return "THE HAIPRO TIMES"; }

    @Override protected void onHeader(Ui.Header h) {
        h.action(Ui.t("刷新", "Refresh"), v -> { paperError = null; load(); });
        h.action(Ui.t("现印", "Print"), v -> print());
    }

    @Override protected void load() {
        if (press == null) press = new Press(ui);
        if (cache == null) {
            cache = getSharedPreferences("daily", MODE_PRIVATE);
            String raw = cache.getString("front", null);
            if (raw != null) {
                try { adopt(new JSONObject(raw)); cached = true; }
                catch (Exception corrupt) { front = null; }
            }
        }
        if (front != null) render(); else showLoading();
        if (fetching) return;
        fetching = true;
        Broker.call(this, "daily/front", Paper.frontArgs(), reply -> {
            fetching = false;
            if (!reply.ok) {
                if (front == null || reply.needsGrant()) failWithReason(reply);
                else { paperError = why(reply); render(); }
                return;
            }
            cached = false;
            paperError = null;
            adopt(reply.result);
            cache.edit().putString("front", reply.result.toString()).apply();
            render();
            if (tab == SOURCES) loadSources();
        });
    }

    private void adopt(JSONObject value) {
        front = value;
        JSONArray list = value.optJSONArray("editions");
        shelf = list == null ? new JSONArray() : list;
        shelfComplete = shelf.length() >= value.optInt("editionCount");
        JSONObject latest = value.optJSONObject("latest");
        if (latest != null) editions.put(latest.optString("id"), latest);
        // A past issue being read stays on the page; a refreshed copy of it replaces the old one.
        if (reading != null) {
            JSONObject fresh = editions.get(reading.optString("id"));
            reading = fresh != null && latest != null && !fresh.optString("id").equals(latest.optString("id")) ? fresh : null;
        }
        updateSubtitle();
    }

    /** The issue on the page: the one being read, else the newest. */
    JSONObject current() { return reading != null ? reading : front == null ? null : front.optJSONObject("latest"); }

    boolean readingPast() {
        JSONObject latest = front == null ? null : front.optJSONObject("latest");
        return reading != null && latest != null && !reading.optString("id").equals(latest.optString("id"));
    }

    private void updateSubtitle() {
        JSONObject e = current();
        boolean zh = Ui.zh();
        header.subtitle.setText(e == null ? "THE HAIPRO TIMES"
                : "THE HAIPRO TIMES · " + Paper.volLabel(e.optInt("vol"), zh) + " · " + Paper.slotLabel(e.optString("slot"), zh));
    }

    // ---------------------------------------------------------------- frame and tabs

    void render() {
        if (frame == null || frame.getParent() == null) {
            frame = ui.column();
            tabs = ui.row();
            tabs.setPadding(ui.dp(20), 0, ui.dp(20), ui.dp(10));
            frame.addView(ui.chips(tabs), Ui.fill());
            frame.addView(press.hairline());
            content = new FrameLayout(this);
            frame.addView(content, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
            show(frame);
        }
        tabs.removeAllViews();
        int unsealed = front == null ? 0 : front.optInt("unsealedCount");
        String[] names = {Ui.t("报刊", "Paper"), Ui.t("往期", "Archive") + (unsealed > 1 ? " · " + unsealed : ""),
                Ui.t("信源", "Sources") + (front != null ? " · " + front.optInt("sourceCount") : "")};
        for (int i = 0; i < names.length; i++) {
            int which = i;
            ui.addChip(tabs, ui.chip(names[i], tab == i, v -> select(which)));
        }
        updateSubtitle();
        content.removeAllViews();
        View page;
        switch (tab) {
            case SHELF: page = ShelfPage.build(this); break;
            case SOURCES: page = SourcesPage.build(this); break;
            default: page = FrontPage.build(this); break;
        }
        content.addView(page, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
    }

    void select(int which) {
        tab = which;
        render();
        if (which == SOURCES && sources == null) loadSources();
        if (which == SHELF) ShelfPage.prefetch(this);
    }

    // ---------------------------------------------------------------- actions

    /** Switches the paper to an issue: at once when it was read before, else after one {@code daily/editions/get}. */
    void openEdition(String id) {
        JSONObject latest = front == null ? null : front.optJSONObject("latest");
        tab = PAPER;
        paperError = null;
        if (latest != null && latest.optString("id").equals(id)) { reading = null; render(); return; }
        JSONObject known = editions.get(id);
        if (known != null) { reading = known; render(); return; }
        showLoading();
        Broker.call(this, "daily/editions/get", Paper.editionArgs(id), reply -> {
            if (!reply.ok) {
                if (reply.needsGrant()) { failWithReason(reply); return; }
                paperError = why(reply);
                frame = null;
                render();
                return;
            }
            JSONObject edition = reply.result.optJSONObject("edition");
            if (edition == null) { paperError = why(Envelope.failure("SOURCE_UNAVAILABLE")); frame = null; render(); return; }
            editions.put(edition.optString("id"), edition);
            reading = edition;
            frame = null;
            render();
        });
    }

    /** Re-reads the issue on the page after something about it changed (a verdict, the seal). */
    void reread() {
        JSONObject e = current();
        if (e == null) return;
        String id = e.optString("id");
        Broker.call(this, "daily/editions/get", Paper.editionArgs(id), reply -> {
            if (!reply.ok) { ui.toast(why(reply)); return; }
            JSONObject edition = reply.result.optJSONObject("edition");
            if (edition == null) return;
            editions.put(id, edition);
            if (reading != null && reading.optString("id").equals(id)) reading = edition;
            else if (front != null) {
                try { front.put("latest", edition); cache.edit().putString("front", front.toString()).apply(); } catch (Exception ignored) { /* kept as it was */ }
            }
            if (tab == PAPER) render();
        });
    }

    void seal() {
        JSONObject e = current();
        if (e == null || Paper.sealed(e)) return;
        Broker.call(this, "daily/editions/seal", Paper.sealArgs(e.optString("id")), reply -> {
            if (!reply.ok) { ui.toast(why(reply)); return; }
            ui.toast(Ui.t("已落章：今日已阅毕", "Sealed: read today"));
            load();
            reread();
        });
    }

    void openStory(JSONObject item) { Clipping.show(this, current(), item); }

    /** 现印: the Agent is the press. It gets a draft; nothing is sent until the owner sends it. */
    void print() {
        String slot = front == null ? Paper.MORNING : front.optString("slotNow", Paper.MORNING);
        if (front != null && front.optInt("enabledSourceCount") == 0)
            ui.toast(Ui.t("还没有启用的信源：先在「信源」里添加", "No enabled sources yet: add one under Sources"));
        if (!Taku.draft(this, Paper.pressDraft(slot, Ui.zh()))) ui.toast(Ui.t("未找到 Taku Agent", "Taku Agent is not installed"));
    }

    void openLink(String url) {
        String safe = Paper.safeLink(url);
        if (safe == null) return;
        try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(safe)).addCategory(Intent.CATEGORY_BROWSABLE)); }
        catch (ActivityNotFoundException | SecurityException none) { ui.toast(Ui.t("没有可以打开网页的应用", "No app can open web pages")); }
    }

    void loadSources() {
        Broker.call(this, "daily/sources/list", new JSONObject(), reply -> {
            if (!reply.ok) {
                if (reply.needsGrant()) { failWithReason(reply); return; }
                sourcesError = why(reply);
            } else { sources = reply.result; sourcesError = null; }
            if (tab == SOURCES) render();
        });
    }

    /** After a source changed: the list and the front's counts. */
    void sourcesChanged() {
        loadSources();
        load();
    }

    // ---------------------------------------------------------------- errors

    /** The human sentence and the code, so the owner (and support) always see what failed. */
    static String why(Envelope reply) {
        String sentence = Paper.explain(reply.code, Ui.zh());
        return (sentence != null ? sentence : Ui.explain(reply.code)) + " · " + reply.code;
    }

    /** A full-page failure: the grant gate, or the reason with its code and a retry. */
    private void failWithReason(Envelope reply) {
        frame = null;
        if (reply.needsGrant()) { fail(reply); return; }
        String sentence = Paper.explain(reply.code, Ui.zh());
        show(ui.scroll(wrap(ui.message(sentence != null ? sentence : Ui.explain(reply.code), reply.code, Ui.t("重试", "Retry"),
                v -> { showLoading(); load(); }))));
    }

    private LinearLayout wrap(View child) {
        LinearLayout l = ui.column();
        l.addView(child, Ui.fill());
        return l;
    }

    @Override protected void showLoading() { frame = null; super.showLoading(); }
}
