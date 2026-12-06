package org.haipro.tools;

import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import org.haipro.suite.Broker;
import org.haipro.suite.SuiteActivity;
import org.haipro.suite.Ui;
import org.haipro.suite.core.Fmt;
import org.haipro.suite.core.MiniAppGuard;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro Tools: every offline mini app the owner (or Taku) published with {@code miniapps/publish}, as cards
 * on its own launcher icon. The list comes from {@code miniapps/list}; opening one starts
 * {@link SandboxActivity}, which reads the page with {@code miniapps/read} and runs it in the same sandbox and
 * {@code window.haipro.storage} bridge as the Taku Agent's {@code MiniAppActivity}. The last list is kept
 * locally so the grid opens at once.
 */
public final class MainActivity extends SuiteActivity {
    private SharedPreferences cache;
    private JSONArray apps;

    @Override protected String pageTitle() { return Ui.t("工具库", "Tools"); }
    @Override protected String pageSubtitle() { return Ui.t("离线小工具 · 隔离沙箱运行", "Offline mini apps · sandboxed"); }

    @Override protected void onHeader(Ui.Header h) { h.action(Ui.t("刷新", "Refresh"), v -> load()); }

    @Override protected void load() {
        if (cache == null) {
            cache = getSharedPreferences("tools", MODE_PRIVATE);
            try {
                String raw = cache.getString("apps", null);
                if (raw != null) apps = new JSONArray(raw);
            } catch (Exception corrupt) { apps = null; }
        }
        if (apps != null) render(); else showLoading();
        Broker.call(this, "miniapps/list", new JSONObject(), reply -> {
            if (!reply.ok) {
                if (apps == null || reply.needsGrant()) fail(reply); else ui.toast(Ui.explain(reply.code) + " · " + reply.code);
                return;
            }
            apps = live(reply.result.optJSONArray("apps"));
            cache.edit().putString("apps", apps.toString()).apply();
            render();
        });
    }

    /** Live apps with a valid slug, most recently updated first (the broker already sorts newest first). */
    static JSONArray live(JSONArray raw) {
        List<JSONObject> rows = new ArrayList<>();
        for (int i = 0; raw != null && i < raw.length(); i++) {
            JSONObject app = raw.optJSONObject(i);
            if (app != null && !app.optBoolean("archived") && MiniAppGuard.isSlug(app.optString("slug"))) rows.add(app);
        }
        rows.sort((a, b) -> Long.compare(b.optLong("updatedAt"), a.optLong("updatedAt")));
        return new JSONArray(rows);
    }

    private void render() {
        LinearLayout page = ui.column();
        if (apps.length() == 0) {
            page.addView(ui.message(Ui.t("还没有小工具", "No mini apps yet"),
                    Ui.t("对 Taku 说「做一个番茄钟小工具」，它会用 miniapps/publish 发布到这里。",
                            "Ask Taku to \"make a focus-timer mini app\"; it publishes with miniapps/publish and it appears here."), null, null));
            show(ui.scroll(page));
            return;
        }
        page.addView(ui.label(apps.length() + Ui.t(" 个工具", " tools")));
        long now = System.currentTimeMillis();
        LinearLayout row = null;
        for (int i = 0; i < apps.length(); i++) {
            JSONObject app = apps.optJSONObject(i);
            if (i % 2 == 0) {
                row = ui.row();
                row.setGravity(Gravity.TOP);
                row.setBaselineAligned(false);
                ui.add(page, row, i == 0 ? 12 : 10);
            }
            LinearLayout tile = tile(app, now);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
            if (i % 2 == 1) p.leftMargin = ui.dp(10);
            row.addView(tile, p);
        }
        if (apps.length() % 2 == 1) {
            LinearLayout.LayoutParams p = Ui.weight(1);
            p.leftMargin = ui.dp(10);
            row.addView(ui.space(1), p);
        }
        show(ui.scroll(page));
    }

    private LinearLayout tile(JSONObject app, long now) {
        String slug = app.optString("slug"), title = app.optString("title", slug);
        LinearLayout c = ui.card(v -> startActivity(new Intent(this, SandboxActivity.class)
                .putExtra(SandboxActivity.EXTRA_SLUG, slug).putExtra(SandboxActivity.EXTRA_TITLE, title)));
        c.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14));
        TextView glyph = ui.text(Fmt.monogram(title), 20, ui.text);
        glyph.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        glyph.setGravity(Gravity.CENTER);
        glyph.setBackground(ui.shape(ui.bg, ui.stroke, 12));
        c.addView(glyph, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
        TextView name = ui.heading(title);
        name.setMaxLines(2);
        c.addView(name, ui.gap(Ui.fill(), 14));
        if (!app.optString("subtitle").isEmpty()) {
            TextView sub = ui.muted(app.optString("subtitle"));
            sub.setMaxLines(2);
            c.addView(sub, ui.gap(Ui.fill(), 4));
        }
        c.addView(ui.text("v" + app.optInt("version") + " · " + Fmt.bytes(app.optLong("bytes")) + " · " + Fmt.ago(app.optLong("updatedAt"), now, Ui.zh()), 11, ui.text3), ui.gap(Ui.fill(), 10));
        return c;
    }
}
