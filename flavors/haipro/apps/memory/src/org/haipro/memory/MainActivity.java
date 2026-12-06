package org.haipro.memory;

import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.List;
import org.haipro.suite.Broker;
import org.haipro.suite.Sheet;
import org.haipro.suite.SuiteActivity;
import org.haipro.suite.Ui;
import org.haipro.suite.core.Fmt;
import org.haipro.suite.core.Signals;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro Memory: the owner's personal asset library in the task service, browsed and edited in place.
 * Four tabs over real broker calls: People ({@code assets/cards/list|search|get|upsert}), Facts
 * ({@code assets/facts/list|upsert|retire}, filtered by domain), Pillars ({@code assets/profile/get}) and
 * Soul ({@code assets/soul/get}). Edits go straight back to the broker; a card edit carries its
 * {@code expectedUpdatedAt}, so a change made elsewhere in the meantime is refused rather than overwritten.
 */
public final class MainActivity extends SuiteActivity {
    private enum Tab { PEOPLE, FACTS, PILLARS, SOUL }
    private Tab tab = Tab.PEOPLE;
    private LinearLayout tabs, list;
    private EditText search;
    private String domain = "";
    private JSONArray facts;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable searchLater = this::loadPeople;
    private TextView addButton;
    private int generation;

    @Override protected String pageTitle() { return Ui.t("记忆", "Memory"); }
    @Override protected String pageSubtitle() { return Ui.t("人脉 · 事实 · 人生支柱 · 灵魂设定", "People · facts · pillars · soul"); }

    @Override protected void onHeader(Ui.Header h) {
        addButton = h.action(Ui.t("新增", "Add"), v -> {
            if (tab == Tab.PEOPLE) editCard(null); else if (tab == Tab.FACTS) editFact(null);
        });
        tabs = ui.row();
        h.view.addView(ui.chips(tabs), ui.gap(Ui.fill(), 16));
        drawTabs();
    }

    private void drawTabs() {
        tabs.removeAllViews();
        String[] names = {Ui.t("人脉", "People"), Ui.t("事实", "Facts"), Ui.t("支柱", "Pillars"), Ui.t("灵魂", "Soul")};
        for (Tab t : Tab.values()) ui.addChip(tabs, ui.chip(names[t.ordinal()], t == tab, v -> { tab = t; drawTabs(); load(); }));
        if (addButton != null) addButton.setVisibility(tab == Tab.PEOPLE || tab == Tab.FACTS ? View.VISIBLE : View.GONE);
    }

    @Override protected void load() {
        generation++;
        switch (tab) {
            case PEOPLE: people(); break;
            case FACTS: loadFacts(); break;
            case PILLARS: pillars(); break;
            default: soul(); break;
        }
    }

    /** Drops replies that belong to a tab the owner already left. */
    private boolean stale(int asked) { return asked != generation; }

    // ---------------------------------------------------------------- people

    private void people() {
        LinearLayout page = ui.column();
        if (search == null) {
            search = ui.field(Ui.t("搜索姓名、关系、标签或备注", "Search names, relations, tags or notes"), false);
            search.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
                @Override public void afterTextChanged(Editable s) { main.removeCallbacks(searchLater); main.postDelayed(searchLater, 280); }
            });
        }
        if (search.getParent() != null) ((LinearLayout) search.getParent()).removeView(search);
        page.addView(search, Ui.fill());
        list = ui.column();
        page.addView(list, ui.gap(Ui.fill(), 12));
        list.addView(ui.spinner());
        show(ui.scroll(page));
        loadPeople();
    }

    private void loadPeople() {
        if (tab != Tab.PEOPLE || list == null) return;
        int asked = ++generation; // a newer keystroke's search supersedes this one
        String query = search.getText().toString().trim();
        String method = query.isEmpty() ? "assets/cards/list" : "assets/cards/search";
        // The search endpoint pages at 25: larger replies exceed what one provider answer carries.
        JSONObject args = query.isEmpty() ? Broker.args("limit", 200) : Broker.args("query", query, "limit", 25);
        Broker.call(this, method, args, reply -> {
            if (stale(asked)) return;
            if (!reply.ok) { fail(reply); return; }
            list.removeAllViews();
            JSONArray cards = reply.result.optJSONArray("cards");
            if (cards == null || cards.length() == 0) {
                list.addView(ui.message(query.isEmpty() ? Ui.t("还没有名片", "No cards yet") : Ui.t("没有匹配的人", "No one matches"),
                        query.isEmpty() ? Ui.t("新增一张，或让 Taku 帮你从对话里整理。", "Add one, or ask Taku to file people from your chats.") : query,
                        null, null));
                return;
            }
            long now = System.currentTimeMillis();
            String total = reply.result.has("total") ? Ui.t("共 ", "") + reply.result.optInt("total") + Ui.t(" 人", " people") : cards.length() + Ui.t(" 个结果", " results");
            list.addView(ui.label(total));
            for (int i = 0; i < cards.length(); i++) {
                JSONObject card = cards.optJSONObject(i);
                if (card != null) ui.add(list, personRow(card, now), i == 0 ? 10 : 8);
            }
        });
    }

    private View personRow(JSONObject card, long now) {
        LinearLayout c = ui.card(v -> openCard(card.optString("id")));
        LinearLayout top = ui.row();
        top.addView(ui.oneLine(ui.heading(card.optString("name"))), Ui.weight(1));
        long last = card.optLong("lastInteractionAt");
        if (last > 0) top.addView(ui.text(Fmt.ago(last, now, Ui.zh()), 12, ui.text3));
        c.addView(top);
        if (!card.optString("relation").isEmpty()) c.addView(ui.muted(card.optString("relation")), ui.gap(Ui.fill(), 4));
        JSONArray tags = card.optJSONArray("tags");
        if (tags != null && tags.length() > 0) {
            LinearLayout strip = ui.row();
            for (int i = 0; i < tags.length() && i < 6; i++) ui.addChip(strip, ui.chip(tags.optString(i), false, null));
            c.addView(ui.chips(strip), ui.gap(Ui.fill(), 10));
        }
        return c;
    }

    private void openCard(String id) {
        Broker.call(this, "assets/cards/get", Broker.args("id", id), reply -> {
            if (!reply.ok) { ui.toast(reply.code); return; }
            JSONObject card = reply.result.optJSONObject("card");
            if (card == null) return;
            Sheet s = new Sheet(ui, card.optString("name"));
            if (!card.optString("relation").isEmpty()) s.field(Ui.t("关系", "Relation"), ui.body(card.optString("relation")));
            JSONArray tags = card.optJSONArray("tags");
            if (tags != null && tags.length() > 0) s.field(Ui.t("标签", "Tags"), ui.body(join(tags, " · ")));
            JSONArray channels = card.optJSONArray("channels");
            if (channels != null && channels.length() > 0) {
                StringBuilder b = new StringBuilder();
                for (int i = 0; i < channels.length(); i++) {
                    JSONObject ch = channels.optJSONObject(i);
                    if (ch == null) continue;
                    if (b.length() > 0) b.append('\n');
                    b.append(ch.optString("label", ch.optString("type"))).append("  ").append(ch.optString("value"));
                }
                TextView t = ui.body(b);
                t.setTextIsSelectable(true);
                s.field(Ui.t("联系方式", "Channels"), t);
            }
            if (!card.optString("notes").isEmpty()) s.field(Ui.t("备注", "Notes"), ui.body(card.optString("notes")));
            JSONArray log = card.optJSONArray("interactions");
            if (log != null && log.length() > 0) {
                LinearLayout rows = ui.column();
                long now = System.currentTimeMillis();
                for (int i = log.length() - 1; i >= 0 && i >= log.length() - 8; i--) {
                    JSONObject e = log.optJSONObject(i);
                    if (e == null) continue;
                    rows.addView(ui.text(Fmt.ago(e.optLong("at"), now, Ui.zh()) + (e.optString("channel").isEmpty() ? "" : " · " + e.optString("channel")), 12, ui.text3), ui.gap(Ui.fill(), rows.getChildCount() == 0 ? 0 : 10));
                    rows.addView(ui.body(e.optString("summary")), ui.gap(Ui.fill(), 2));
                }
                s.field(Ui.t("最近互动", "Recent"), rows);
            }
            s.action(Ui.t("关闭", "Close"), false, null);
            s.action(Ui.t("编辑", "Edit"), true, () -> { editCard(card); return true; });
            s.show();
        });
    }

    private void editCard(JSONObject card) {
        boolean create = card == null;
        Sheet s = new Sheet(ui, create ? Ui.t("新名片", "New card") : Ui.t("编辑名片", "Edit card"));
        EditText name = ui.field(Ui.t("姓名（必填）", "Name (required)"), false);
        EditText relation = ui.field(Ui.t("关系，例如 导师 / 同事", "Relation, e.g. mentor / colleague"), false);
        EditText tags = ui.field(Ui.t("标签，逗号分隔；keep-in-touch 会进日报的待联系", "Tags, comma separated; keep-in-touch shows in the brief"), false);
        EditText notes = ui.field(Ui.t("备注", "Notes"), true);
        EditText said = ui.field(Ui.t("记一笔互动（可选）", "Log an interaction (optional)"), false);
        if (!create) {
            name.setText(card.optString("name"));
            relation.setText(card.optString("relation"));
            JSONArray t = card.optJSONArray("tags");
            tags.setText(t == null ? "" : join(t, ", "));
            notes.setText(card.optString("notes"));
        }
        s.field(Ui.t("姓名", "Name"), name).field(Ui.t("关系", "Relation"), relation).field(Ui.t("标签", "Tags"), tags)
                .field(Ui.t("备注", "Notes"), notes).field(Ui.t("互动", "Interaction"), said);
        s.action(Ui.t("取消", "Cancel"), false, null);
        s.action(Ui.t("保存", "Save"), true, () -> {
            JSONObject args;
            try {
                args = Signals.cardUpsert(create ? null : card.optString("id"), create ? 0 : card.optLong("updatedAt"),
                        name.getText().toString(), relation.getText().toString(), tags.getText().toString(),
                        notes.getText().toString(), said.getText().toString());
            } catch (IllegalArgumentException invalid) {
                ui.toast(Ui.t("请填写姓名", "A name is required"));
                return false;
            }
            Broker.call(this, "assets/cards/upsert", args, reply -> {
                if (!reply.ok) {
                    ui.toast("ASSET_CARD_STALE".equals(reply.code) ? Ui.t("这张名片刚被别处修改过，已刷新，请重试", "Changed elsewhere meanwhile; refreshed, try again") : reply.code);
                } else ui.toast(Ui.t("已保存", "Saved"));
                load();
            });
            return true;
        });
        s.show();
    }

    // ---------------------------------------------------------------- facts

    private void loadFacts() {
        showLoading();
        int asked = generation;
        Broker.call(this, "assets/facts/list", new JSONObject(), reply -> {
            if (stale(asked)) return;
            if (!reply.ok) { fail(reply); return; }
            facts = reply.result.optJSONArray("facts");
            drawFacts();
        });
    }

    private void drawFacts() {
        LinearLayout page = ui.column();
        List<String> domains = Signals.domains(facts);
        if (!domain.isEmpty() && !domains.contains(domain)) domain = "";
        LinearLayout strip = ui.row();
        ui.addChip(strip, ui.chip(Ui.t("全部", "All") + " " + (facts == null ? 0 : facts.length()), domain.isEmpty(), v -> { domain = ""; drawFacts(); }));
        for (String d : domains) ui.addChip(strip, ui.chip(d, d.equals(domain), v -> { domain = d; drawFacts(); }));
        page.addView(ui.chips(strip), Ui.fill());
        if (facts == null || facts.length() == 0) {
            page.addView(ui.message(Ui.t("还没有事实", "No facts yet"),
                    Ui.t("事实是按领域记下的稳定信息，例如 car · plate。", "Facts are stable things filed by domain, like car · plate."), null, null));
        } else {
            long now = System.currentTimeMillis();
            String current = "";
            for (int i = 0; i < facts.length(); i++) {
                JSONObject f = facts.optJSONObject(i);
                if (f == null || !domain.isEmpty() && !domain.equals(f.optString("domain"))) continue;
                if (!f.optString("domain").equals(current)) {
                    current = f.optString("domain");
                    page.addView(ui.label(current), ui.gap(Ui.fill(), 20));
                }
                ui.add(page, factRow(f, now), 8);
            }
        }
        show(ui.scroll(page));
    }

    private View factRow(JSONObject f, long now) {
        LinearLayout c = ui.card(v -> editFact(f));
        LinearLayout top = ui.row();
        top.addView(ui.mono(f.optString("key"), 12, ui.text3), Ui.weight(1));
        top.addView(ui.text(Fmt.ago(f.optLong("updatedAt"), now, Ui.zh()), 12, ui.text3));
        c.addView(top);
        c.addView(ui.body(String.valueOf(f.opt("value"))), ui.gap(Ui.fill(), 6));
        String note = f.optString("source");
        if (f.optLong("validUntil") > 0) note += (note.isEmpty() ? "" : " · ") + Ui.t("有效至 ", "valid until ")
                + java.time.Instant.ofEpochMilli(f.optLong("validUntil")).atZone(java.time.ZoneId.systemDefault()).toLocalDate();
        if (!note.isEmpty()) c.addView(ui.text(note, 12, ui.text3), ui.gap(Ui.fill(), 6));
        return c;
    }

    private void editFact(JSONObject fact) {
        boolean create = fact == null;
        Sheet s = new Sheet(ui, create ? Ui.t("新事实", "New fact") : fact.optString("domain") + " · " + fact.optString("key"));
        EditText d = ui.field(Ui.t("领域，例如 car / health / work", "Domain, e.g. car / health / work"), false);
        EditText k = ui.field(Ui.t("键，例如 plate", "Key, e.g. plate"), false);
        EditText v = ui.field(Ui.t("值", "Value"), true);
        if (create) {
            if (!domain.isEmpty()) d.setText(domain);
            s.field(Ui.t("领域", "Domain"), d).field(Ui.t("键", "Key"), k);
        } else {
            d.setText(fact.optString("domain"));
            k.setText(fact.optString("key"));
            v.setText(String.valueOf(fact.opt("value")));
        }
        s.field(Ui.t("值", "Value"), v);
        if (!create) s.action(Ui.t("停用", "Retire"), false, () -> {
            Broker.call(this, "assets/facts/retire", Broker.args("domain", fact.optString("domain"), "key", fact.optString("key"), "reason", "retired in HaiPro Memory"), reply -> {
                ui.toast(reply.ok ? Ui.t("已停用", "Retired") : reply.code);
                load();
            });
            return true;
        });
        s.action(Ui.t("取消", "Cancel"), false, null);
        s.action(Ui.t("保存", "Save"), true, () -> {
            JSONObject args;
            try {
                args = Signals.factUpsert(d.getText().toString(), k.getText().toString(), v.getText().toString(), "owner");
            } catch (IllegalArgumentException invalid) {
                String code = invalid.getMessage();
                ui.toast("ASSET_FACT_DOMAIN_INVALID".equals(code) ? Ui.t("领域只能用小写字母、数字、- 和 _，以字母开头", "Domain: lower-case letters, digits, - and _, starting with a letter")
                        : "ASSET_FACT_KEY_INVALID".equals(code) ? Ui.t("键只能用小写字母、数字、. - _", "Key: lower-case letters, digits, . - _")
                        : Ui.t("请填写值", "A value is required"));
                return false;
            }
            Broker.call(this, "assets/facts/upsert", args, reply -> {
                ui.toast(reply.ok ? Ui.t("已保存", "Saved") : reply.code);
                load();
            });
            return true;
        });
        s.show();
    }

    // ---------------------------------------------------------------- pillars and soul

    private void pillars() {
        showLoading();
        int asked = generation;
        Broker.call(this, "assets/profile/get", Broker.args("includeBodies", false), reply -> {
            if (stale(asked)) return;
            if (!reply.ok) { fail(reply); return; }
            LinearLayout page = ui.column();
            JSONObject profile = reply.result.optJSONObject("profile");
            JSONArray pillars = reply.result.optJSONArray("pillars"), nodes = reply.result.optJSONArray("nodes");
            if (profile == null && (pillars == null || pillars.length() == 0)) {
                page.addView(ui.message(Ui.t("还没有个人档案", "No profile yet"),
                        Ui.t("让 Taku 用 assets/profile/set 导入你的档案与人生支柱。", "Ask Taku to import your profile and pillars with assets/profile/set."), null, null));
                show(ui.scroll(page));
                return;
            }
            if (profile != null) {
                LinearLayout c = ui.card();
                c.addView(ui.title(profile.optString("displayName")));
                if (!profile.optString("headline").isEmpty()) c.addView(ui.muted(profile.optString("headline")), ui.gap(Ui.fill(), 6));
                if (!profile.optString("coreSummary").isEmpty()) c.addView(ui.body(profile.optString("coreSummary")), ui.gap(Ui.fill(), 12));
                JSONArray red = profile.optJSONArray("redlines");
                if (red != null && red.length() > 0) {
                    c.addView(ui.label(Ui.t("红线", "Red lines")), ui.gap(Ui.fill(), 16));
                    for (int i = 0; i < red.length(); i++) c.addView(ui.body("— " + red.optString(i)), ui.gap(Ui.fill(), 6));
                }
                page.addView(c, Ui.fill());
            }
            for (int i = 0; pillars != null && i < pillars.length(); i++) {
                JSONObject p = pillars.optJSONObject(i);
                if (p == null) continue;
                LinearLayout c = ui.card();
                LinearLayout top = ui.row();
                top.addView(ui.dot(i == 0 ? ui.accent : ui.text3, 6));
                LinearLayout.LayoutParams lp = Ui.weight(1);
                lp.leftMargin = ui.dp(10);
                top.addView(ui.heading(p.optString("title", p.optString("id"))), lp);
                c.addView(top);
                if (!p.optString("subtitle").isEmpty()) c.addView(ui.muted(p.optString("subtitle")), ui.gap(Ui.fill(), 4));
                int count = 0;
                for (int j = 0; nodes != null && j < nodes.length(); j++) {
                    JSONObject n = nodes.optJSONObject(j);
                    if (n == null || !p.optString("id").equals(n.optString("pillar"))) continue;
                    count++;
                    LinearLayout row = ui.column();
                    row.addView(ui.text(n.optString("title"), 14, ui.text));
                    if (!n.optString("summary").isEmpty()) row.addView(ui.text(Fmt.clip(n.optString("summary"), 160), 13, ui.text2), ui.gap(Ui.fill(), 2));
                    c.addView(row, ui.gap(Ui.fill(), 12));
                }
                if (count == 0) c.addView(ui.text(Ui.t("暂无节点", "No nodes yet"), 13, ui.text3), ui.gap(Ui.fill(), 10));
                ui.add(page, c, 12);
            }
            show(ui.scroll(page));
        });
    }

    private void soul() {
        showLoading();
        int asked = generation;
        Broker.call(this, "assets/soul/get", new JSONObject(), reply -> {
            if (stale(asked)) return;
            if (!reply.ok) { fail(reply); return; }
            LinearLayout page = ui.column();
            if (!reply.result.optBoolean("present")) {
                page.addView(ui.message(Ui.t("还没有灵魂设定", "No soul yet"),
                        Ui.t("soul.md 写着助理的名字、语气、默认语言与红线。让 Taku 用 assets/soul/set 写下它。",
                                "soul.md holds the assistant's name, voice, default language and red lines. Ask Taku to write it with assets/soul/set."), null, null));
            } else {
                page.addView(ui.label("soul.md · " + reply.result.optInt("length") + Ui.t(" 字", " chars")));
                LinearLayout c = ui.card();
                TextView t = ui.serif(reply.result.optString("soul"), 16, ui.text, false);
                t.setLineSpacing(ui.dp(6), 1f);
                t.setTextIsSelectable(true);
                c.addView(t);
                page.addView(c, ui.gap(Ui.fill(), 10));
            }
            show(ui.scroll(page));
        });
    }

    private static String join(JSONArray values, String glue) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < values.length(); i++) { if (i > 0) b.append(glue); b.append(values.optString(i)); }
        return b.toString();
    }

}
