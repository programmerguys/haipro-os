package org.haipro.memory;

import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.haipro.suite.Broker;
import org.haipro.suite.Sheet;
import org.haipro.suite.Ui;
import org.haipro.suite.core.Fmt;
import org.haipro.suite.core.People;
import org.haipro.suite.core.Signals;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 动态事实: the things that are true about the owner's life right now, filed by domain (居住, 财务, 人脉, 项目,
 * 偏好…). One read ({@code assets/facts/list} with retired facts and history) serves both views: in force,
 * and the archive of retired or expired facts. Domains fold; a fact opens a page with its full history and
 * can be changed, retired or restored ({@code assets/facts/upsert|retire}).
 */
final class FactsScreen {
    private final MainActivity a;
    private final Ui ui;
    private JSONArray all;
    private boolean archive;
    private String domain = "";
    private final Set<String> folded = new HashSet<>();

    FactsScreen(MainActivity activity) { a = activity; ui = activity.ui(); }

    void load() {
        int asked = a.generation();
        if (all == null) a.loading(); else redraw();
        fetch(asked);
    }

    private void fetch(int asked) {
        Broker.call(a, "assets/facts/list", Broker.args("includeRetired", true, "includeHistory", true), reply -> {
            if (asked >= 0 && !a.current(MainActivity.Tab.FACTS, asked)) return;
            if (!reply.ok) { if (reply.needsGrant() || all == null) a.failed(reply); else a.refused(reply); return; }
            all = reply.result.optJSONArray("facts");
            if (all == null) all = new JSONArray();
            if (asked >= 0) redraw(); else a.refresh(MainActivity.Tab.FACTS);
        });
    }

    private List<JSONObject> shown() {
        List<JSONObject> out = new ArrayList<>();
        for (int i = 0; all != null && i < all.length(); i++) {
            JSONObject f = all.optJSONObject(i);
            if (f != null && f.optBoolean("active", true) != archive) out.add(f);
        }
        return out;
    }

    private int count(boolean active) {
        int n = 0;
        for (int i = 0; all != null && i < all.length(); i++) { JSONObject f = all.optJSONObject(i); if (f != null && f.optBoolean("active", true) == active) n++; }
        return n;
    }

    void redraw() {
        if (all == null) return;
        List<JSONObject> facts = shown();
        JSONArray view = new JSONArray(facts);
        List<String> domains = Signals.domains(view);
        if (!domain.isEmpty() && !domains.contains(domain)) domain = "";
        a.subtitle(Ui.t("当前有效 " + count(true) + " 条 · " + Signals.domains(all).size() + " 个领域",
                count(true) + " in force · " + Signals.domains(all).size() + " domains"));

        LinearLayout page = ui.column();
        LinearLayout controls = ui.column();
        controls.setPadding(ui.dp(20), 0, ui.dp(20), ui.dp(6));
        controls.addView(ui.segmented(new String[]{Ui.t("当前有效 ", "In force ") + count(true), Ui.t("历史归档 ", "Archive ") + count(false)},
                archive ? 1 : 0, i -> { archive = i == 1; redraw(); }), Ui.fill());
        LinearLayout strip = ui.row();
        ui.addChip(strip, ui.chip(Ui.t("全部 ", "All ") + facts.size(), domain.isEmpty(), v -> { domain = ""; redraw(); }));
        for (String d : domains) {
            int n = 0;
            for (JSONObject f : facts) if (d.equals(f.optString("domain"))) n++;
            ui.addChip(strip, ui.chip(People.domainName(d, Ui.zh()) + " " + n, d.equals(domain), v -> { domain = d.equals(domain) ? "" : d; redraw(); }));
        }
        controls.addView(ui.chips(strip), ui.gap(Ui.fill(), 12));
        page.addView(controls, Ui.fill());

        LinearLayout list = ui.column();
        long now = System.currentTimeMillis();
        if (facts.isEmpty()) {
            list.addView(archive
                    ? ui.message(Ui.t("归档是空的", "The archive is empty"), Ui.t("停用或过期的事实会留在这里，随时可以恢复。", "Retired or expired facts stay here and can be restored."), null, null)
                    : ui.message(Ui.t("还没有事实", "No facts yet"), Ui.t("事实是按领域记下、会随时间变化的信息，例如 居住 · 城市。点「+ 新建」写下一条。",
                    "Facts are things that change over time, filed by domain, like living · city. Tap + New."), null, null));
        }
        boolean first = true;
        for (String d : domains) {
            if (!domain.isEmpty() && !domain.equals(d)) continue;
            List<JSONObject> rows = new ArrayList<>();
            for (JSONObject f : facts) if (d.equals(f.optString("domain"))) rows.add(f);
            boolean closed = folded.contains(d) && domain.isEmpty();
            LinearLayout head = ui.row();
            head.setPadding(0, ui.dp(6), 0, ui.dp(6));
            head.addView(ui.text(closed ? "▸" : "▾", 12, ui.text3), new LinearLayout.LayoutParams(ui.dp(18), LinearLayout.LayoutParams.WRAP_CONTENT));
            TextView title = ui.heading(People.domainName(d, Ui.zh()));
            head.addView(title, Ui.wrap());
            if (!People.domainName(d, Ui.zh()).equals(d)) {
                LinearLayout.LayoutParams mp = Ui.wrap();
                mp.leftMargin = ui.dp(8);
                head.addView(ui.mono(d, 11, ui.text3), mp);
            }
            head.addView(new View(a), new LinearLayout.LayoutParams(0, 0, 1f));
            head.addView(ui.text(String.valueOf(rows.size()), 13, ui.text3));
            head.setOnClickListener(v -> { if (!folded.remove(d)) folded.add(d); redraw(); });
            ui.add(list, head, first ? 4 : 22);
            list.addView(ui.rule(), ui.gap(Ui.fill(), 4));
            first = false;
            if (closed) continue;
            for (JSONObject f : rows) ui.add(list, row(f, now), 8);
        }
        page.addView(ui.scroll(list), new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        a.showBody(page);
    }

    private View row(JSONObject f, long now) {
        LinearLayout c = ui.card(v -> a.open(page(f)));
        LinearLayout top = ui.row();
        top.addView(ui.mono(f.optString("key"), 12, ui.text3), Ui.weight(1));
        top.addView(ui.text(Fmt.ago(f.optLong("updatedAt"), now, Ui.zh()), 12, ui.text3));
        c.addView(top, Ui.fill());
        TextView value = ui.text(String.valueOf(f.opt("value")), 16, f.optBoolean("active", true) ? ui.text : ui.text2);
        value.setMaxLines(4);
        value.setEllipsize(android.text.TextUtils.TruncateAt.END);
        c.addView(value, ui.gap(Ui.fill(), 6));
        String meta = meta(f);
        if (!meta.isEmpty()) c.addView(ui.oneLine(ui.text(meta, 12, ui.text3)), ui.gap(Ui.fill(), 8));
        return c;
    }

    private static String meta(JSONObject f) {
        List<String> parts = new ArrayList<>();
        if (!f.optString("source").isBlank()) parts.add(Ui.t("来源 ", "from ") + f.optString("source").strip());
        if (f.optLong("validUntil") > 0) parts.add(Ui.t("有效至 ", "until ") + CardsScreen.date(f.optLong("validUntil")));
        JSONArray history = f.optJSONArray("history");
        if (history != null && history.length() > 0) parts.add(Ui.t("改过 " + history.length() + " 次", history.length() + " earlier values"));
        if (f.optBoolean("retired")) parts.add(Ui.t("已停用 ", "retired ") + CardsScreen.date(f.optLong("retiredAt")));
        else if (!f.optBoolean("active", true)) parts.add(Ui.t("已过期", "expired"));
        return String.join(" · ", parts);
    }

    // ---------------------------------------------------------------- one fact

    private View page(JSONObject f) {
        LinearLayout root = ui.column();
        LinearLayout bar = ui.topBar(People.domainName(f.optString("domain"), Ui.zh()) + " · " + f.optString("key"), v -> a.close());
        boolean active = f.optBoolean("active", true);
        ui.topAction(bar, Ui.t("修改", "Change"), false, v -> edit(f));
        root.addView(bar, Ui.fill());
        LinearLayout body = ui.column();
        long now = System.currentTimeMillis();
        LinearLayout card = ui.card();
        card.setPadding(ui.dp(20), ui.dp(18), ui.dp(20), ui.dp(18));
        card.addView(ui.label(People.domainName(f.optString("domain"), Ui.zh()) + " · " + f.optString("key")));
        TextView value = ui.serif(String.valueOf(f.opt("value")), 20, ui.text, false);
        value.setLineSpacing(ui.dp(5), 1f);
        value.setTextIsSelectable(true);
        card.addView(value, ui.gap(Ui.fill(), 12));
        card.addView(ui.status(active ? Ui.t("生效中", "In force") : f.optBoolean("retired") ? Ui.t("已停用", "Retired") : Ui.t("已过期", "Expired"),
                active ? ui.good : ui.text3), ui.gap(Ui.wrap(), 14));
        body.addView(card, Ui.fill());

        body.addView(ui.section(Ui.t("资料", "Details"), ""), ui.gap(Ui.fill(), 26));
        detail(body, Ui.t("领域", "Domain"), f.optString("domain"));
        detail(body, Ui.t("键", "Key"), f.optString("key"));
        detail(body, Ui.t("来源", "Source"), f.optString("source").isBlank() ? "—" : f.optString("source"));
        detail(body, Ui.t("当前值始于", "Value since"), CardsScreen.date(f.optLong("since")));
        detail(body, Ui.t("最后更新", "Updated"), CardsScreen.date(f.optLong("updatedAt")) + " · " + Fmt.ago(f.optLong("updatedAt"), now, Ui.zh()));
        if (f.optLong("validUntil") > 0) detail(body, Ui.t("有效至", "Valid until"), CardsScreen.date(f.optLong("validUntil")));
        if (f.optBoolean("retired")) detail(body, Ui.t("停用原因", "Retired because"), f.optString("reason").isBlank() ? "—" : f.optString("reason"));
        detail(body, Ui.t("首次记录", "First filed"), CardsScreen.date(f.optLong("createdAt")));

        JSONArray history = f.optJSONArray("history");
        int n = history == null ? 0 : history.length();
        body.addView(ui.section(Ui.t("历史版本", "History"), n == 0 ? "" : String.valueOf(n)), ui.gap(Ui.fill(), 26));
        if (n == 0) body.addView(ui.text(Ui.t("还没有改过。改值时旧值会自动归档到这里。", "Never changed. An old value is archived here when it changes."), 13, ui.text3), ui.gap(Ui.fill(), 10));
        for (int i = n - 1; i >= 0; i--) {
            JSONObject h = history.optJSONObject(i);
            if (h == null) continue;
            LinearLayout entry = ui.column();
            String span = CardsScreen.date(h.optLong("from")) + " → " + CardsScreen.date(h.optLong("to"));
            if (!h.optString("source").isBlank()) span += " · " + h.optString("source");
            if (h.has("retiredAt")) span += Ui.t(" · 曾停用", " · was retired") + (h.optString("reason").isBlank() ? "" : "：" + h.optString("reason"));
            entry.addView(ui.text(span, 12, ui.text3), Ui.fill());
            TextView old = ui.text(String.valueOf(h.opt("value")), 15, ui.text2);
            old.setTextIsSelectable(true);
            entry.addView(old, ui.gap(Ui.fill(), 4));
            ui.add(body, entry, 14);
        }

        LinearLayout actions = ui.row();
        if (active) {
            TextView retire = ui.button(Ui.t("归档失效", "Retire"), false, v -> retire(f));
            actions.addView(retire);
        } else {
            actions.addView(ui.button(Ui.t("恢复为有效", "Restore"), true, v -> restore(f)));
        }
        body.addView(actions, ui.gap(Ui.fill(), 30));
        root.addView(ui.scroll(body), new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }

    private void detail(LinearLayout body, String label, String value) {
        LinearLayout r = ui.row();
        r.setGravity(Gravity.TOP);
        r.setPadding(0, ui.dp(10), 0, ui.dp(10));
        r.addView(ui.text(label, 13, ui.text3), new LinearLayout.LayoutParams(ui.dp(96), LinearLayout.LayoutParams.WRAP_CONTENT));
        TextView v = ui.text(value, 14, ui.text);
        v.setTextIsSelectable(true);
        r.addView(v, Ui.weight(1));
        body.addView(r, Ui.fill());
        body.addView(ui.rule());
    }

    // ---------------------------------------------------------------- writes

    /** New fact (domain, key, value, source) or a new value for an existing one. */
    void edit(JSONObject fact) {
        boolean create = fact == null;
        Sheet s = new Sheet(ui, create ? Ui.t("新事实", "New fact") : People.domainName(fact.optString("domain"), Ui.zh()) + " · " + fact.optString("key"));
        EditText d = ui.field(Ui.t("领域，例如 living / finance / projects", "Domain, e.g. living / finance / projects"), false);
        EditText k = ui.field(Ui.t("键，例如 city 或 car.plate", "Key, e.g. city or car.plate"), false);
        EditText v = ui.field(Ui.t("值", "Value"), true);
        EditText src = ui.field(Ui.t("来源（可选），例如 本人确认", "Source (optional), e.g. owner"), false);
        if (create) {
            if (!domain.isEmpty()) d.setText(domain);
            s.field(Ui.t("领域", "Domain"), d);
            LinearLayout picks = ui.row();
            for (String known : Signals.domains(all)) ui.addChip(picks, ui.chip(People.domainName(known, Ui.zh()), false, x -> d.setText(known)));
            if (picks.getChildCount() > 0) s.view(ui.chips(picks));
            s.field(Ui.t("键", "Key"), k);
            src.setText("owner");
        } else {
            d.setText(fact.optString("domain"));
            k.setText(fact.optString("key"));
            v.setText(String.valueOf(fact.opt("value")));
            src.setText(fact.optString("source"));
            s.text(Ui.t("保存新值后，旧值会自动归档到历史版本。", "The old value moves to History when you save a new one."));
        }
        s.field(Ui.t("值", "Value"), v).field(Ui.t("来源", "Source"), src);
        s.action(Ui.t("取消", "Cancel"), false, null);
        s.action(Ui.t("保存", "Save"), true, () -> {
            JSONObject args;
            try {
                args = Signals.factUpsert(d.getText().toString(), k.getText().toString(), v.getText().toString(), src.getText().toString());
            } catch (IllegalArgumentException invalid) {
                String code = invalid.getMessage();
                ui.toast("ASSET_FACT_DOMAIN_INVALID".equals(code) ? Ui.t("领域只能用小写字母、数字、- 和 _，以字母开头", "Domain: lower-case letters, digits, - and _, starting with a letter")
                        : "ASSET_FACT_KEY_INVALID".equals(code) ? Ui.t("键只能用小写字母、数字、. - _", "Key: lower-case letters, digits, . - _")
                        : Ui.t("请填写值", "A value is required"));
                return false;
            }
            Broker.call(a, "assets/facts/upsert", args, reply -> {
                if (!reply.ok) { a.refused(reply); return; }
                ui.toast(Ui.t("已保存", "Saved"));
                afterWrite(reply.result.optJSONObject("fact"), !create);
            });
            return true;
        });
        s.show();
    }

    private void retire(JSONObject f) {
        Sheet s = new Sheet(ui, Ui.t("归档这条事实？", "Retire this fact?"));
        s.text(Ui.t("它会移到「历史归档」，不再进入 Taku 的个人上下文，之后可以随时恢复。",
                "It moves to the Archive and leaves Taku's personal context; you can restore it any time."));
        EditText reason = ui.field(Ui.t("原因（可选），例如 已搬家", "Reason (optional), e.g. moved"), false);
        s.field(Ui.t("原因", "Reason"), reason);
        s.action(Ui.t("取消", "Cancel"), false, null);
        s.action(Ui.t("归档", "Retire"), true, () -> {
            JSONObject args = Broker.args("domain", f.optString("domain"), "key", f.optString("key"));
            String why = reason.getText().toString().strip();
            if (!why.isEmpty()) { try { args.put("reason", why); } catch (Exception impossible) { throw new IllegalStateException(impossible); } }
            Broker.call(a, "assets/facts/retire", args, reply -> {
                if (!reply.ok) { a.refused(reply); return; }
                ui.toast(Ui.t("已归档", "Retired"));
                afterWrite(reply.result.optJSONObject("fact"), true);
            });
            return true;
        });
        s.show();
    }

    /** An upsert of the same value brings a retired fact back and archives the retirement. */
    private void restore(JSONObject f) {
        JSONObject args = Broker.args("domain", f.optString("domain"), "key", f.optString("key"), "value", f.opt("value"));
        try { if (!f.optString("source").isBlank()) args.put("source", f.optString("source")); } catch (Exception impossible) { throw new IllegalStateException(impossible); }
        Broker.call(a, "assets/facts/upsert", args, reply -> {
            if (!reply.ok) { a.refused(reply); return; }
            ui.toast(Ui.t("已恢复", "Restored"));
            afterWrite(reply.result.optJSONObject("fact"), true);
        });
    }

    /** Re-reads the facts; the open page (if any) is replaced by the fresh one. */
    private void afterWrite(JSONObject written, boolean pageOpen) {
        Broker.call(a, "assets/facts/list", Broker.args("includeRetired", true, "includeHistory", true), reply -> {
            if (!reply.ok) return;
            all = reply.result.optJSONArray("facts");
            if (all == null) all = new JSONArray();
            JSONObject fresh = null;
            for (int i = 0; written != null && i < all.length(); i++) {
                JSONObject f = all.optJSONObject(i);
                if (f != null && f.optString("id").equals(written.optString("id"))) fresh = f;
            }
            if (pageOpen && fresh != null) a.reopen(page(fresh));
            else a.refresh(MainActivity.Tab.FACTS);
        });
    }
}
