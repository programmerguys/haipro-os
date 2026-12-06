package org.haipro.memory;

import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.haipro.suite.Broker;
import org.haipro.suite.Ui;
import org.haipro.suite.core.Fmt;
import org.haipro.suite.core.People;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 自我镜像: who the owner is, as the assistant reads it. The profile (name, headline, core summary, red lines),
 * then every pillar with the nodes that fill it in; a node opens in full and is edited on its own
 * ({@code assets/profile/node}, guarded by the profile's {@code updatedAt}), the profile header through
 * {@code assets/profile/set}. At the end, the assistant's own persona ({@code soul.md}).
 */
final class SelfScreen {
    private final MainActivity a;
    private final Ui ui;
    private JSONObject self;
    private final Set<String> folded = new HashSet<>();

    SelfScreen(MainActivity activity) { a = activity; ui = activity.ui(); }

    void load() {
        int asked = a.generation();
        if (self == null) a.loading(); else redraw();
        Broker.call(a, "assets/profile/get", Broker.args("includeBodies", true), reply -> {
            if (!a.current(MainActivity.Tab.SELF, asked)) return;
            if (!reply.ok) { if (reply.needsGrant() || self == null) a.failed(reply); else a.refused(reply); return; }
            self = reply.result;
            redraw();
        });
    }

    private JSONArray pillars() { JSONArray p = self == null ? null : self.optJSONArray("pillars"); return p == null ? new JSONArray() : p; }
    private JSONArray nodes() { JSONArray n = self == null ? null : self.optJSONArray("nodes"); return n == null ? new JSONArray() : n; }

    void redraw() {
        if (self == null) return;
        JSONArray pillars = pillars(), nodes = nodes();
        a.subtitle(Ui.t(pillars.length() + " 大支柱 · " + nodes.length() + " 个节点", pillars.length() + " pillars · " + nodes.length() + " nodes"));
        LinearLayout page = ui.column();
        JSONObject profile = self.optJSONObject("profile");
        if (profile == null && pillars.length() == 0 && nodes.length() == 0) {
            page.addView(ui.message(Ui.t("还没有个人档案", "No profile yet"),
                    Ui.t("让 Taku 用 assets/profile/set 导入你的档案、人生支柱与节点。", "Ask Taku to import your profile, pillars and nodes with assets/profile/set."),
                    Ui.t("写下档案", "Write the profile"), v -> editProfile(null)));
        } else {
            page.addView(profileCard(profile), Ui.fill());
        }

        int index = 0;
        Set<String> known = new HashSet<>();
        for (int i = 0; i < pillars.length(); i++) {
            JSONObject p = pillars.optJSONObject(i);
            if (p == null) continue;
            known.add(p.optString("id"));
            List<JSONObject> inside = new ArrayList<>();
            for (int j = 0; j < nodes.length(); j++) { JSONObject n = nodes.optJSONObject(j); if (n != null && p.optString("id").equals(n.optString("pillar"))) inside.add(n); }
            ui.add(page, pillarCard(++index, p.optString("id"), p.optString("title", p.optString("id")), p.optString("subtitle"), inside), index == 1 ? 24 : 12);
        }
        List<JSONObject> loose = new ArrayList<>();
        for (int j = 0; j < nodes.length(); j++) { JSONObject n = nodes.optJSONObject(j); if (n != null && !known.contains(n.optString("pillar"))) loose.add(n); }
        if (!loose.isEmpty()) ui.add(page, pillarCard(0, "", Ui.t("未归入支柱", "Not in a pillar"), "", loose), 12);

        LinearLayout soul = ui.card(v -> openSoul());
        LinearLayout row = ui.row();
        LinearLayout words = ui.column();
        words.addView(ui.heading(Ui.t("灵魂设定", "Soul")), Ui.fill());
        words.addView(ui.text(Ui.t("soul.md · 助理的名字、语气、默认语言与红线", "soul.md · the assistant's name, voice, language and red lines"), 13, ui.text2), ui.gap(Ui.fill(), 4));
        row.addView(words, Ui.weight(1));
        row.addView(ui.text("›", 20, ui.text3));
        soul.addView(row, Ui.fill());
        ui.add(page, soul, 24);
        if (self.optLong("updatedAt") > 0)
            page.addView(ui.text(Ui.t("档案更新于 ", "Profile updated ") + CardsScreen.date(self.optLong("updatedAt")), 11, ui.text3), ui.gap(Ui.fill(), 16));
        a.showBody(ui.scroll(page));
    }

    private View profileCard(JSONObject profile) {
        LinearLayout c = ui.card();
        c.setPadding(ui.dp(20), ui.dp(20), ui.dp(20), ui.dp(18));
        LinearLayout top = ui.row();
        top.addView(ui.label(Ui.t("自我镜像", "Mirror")), Ui.weight(1));
        top.addView(ui.text(Ui.t("编辑", "Edit"), 13, ui.text2));
        top.setOnClickListener(v -> editProfile(profile));
        c.addView(top, Ui.fill());
        if (profile == null) {
            c.addView(ui.text(Ui.t("还没有档案头：名字、一句话介绍与红线。", "No profile header yet: name, headline and red lines."), 14, ui.text2), ui.gap(Ui.fill(), 12));
            return c;
        }
        LinearLayout head = ui.row();
        head.addView(ui.avatar(People.initial(profile.optString("displayName")), 52));
        LinearLayout names = ui.column();
        names.addView(ui.serif(profile.optString("displayName"), 24, ui.text, true), Ui.fill());
        if (!profile.optString("handle").isBlank()) names.addView(ui.mono("@" + profile.optString("handle"), 12, ui.text3), ui.gap(Ui.fill(), 4));
        LinearLayout.LayoutParams np = Ui.weight(1);
        np.leftMargin = ui.dp(14);
        head.addView(names, np);
        c.addView(head, ui.gap(Ui.fill(), 14));
        if (!profile.optString("headline").isBlank()) c.addView(ui.text(profile.optString("headline"), 15, ui.text), ui.gap(Ui.fill(), 14));
        if (!profile.optString("coreSummary").isBlank()) {
            TextView s = ui.text(profile.optString("coreSummary"), 14, ui.text2);
            s.setLineSpacing(ui.dp(4), 1f);
            s.setTextIsSelectable(true);
            c.addView(s, ui.gap(Ui.fill(), 10));
        }
        JSONArray red = profile.optJSONArray("redlines");
        if (red != null && red.length() > 0) {
            c.addView(ui.label(Ui.t("红线", "Red lines")), ui.gap(Ui.fill(), 18));
            for (int i = 0; i < red.length(); i++) {
                LinearLayout r = ui.row();
                r.setGravity(Gravity.TOP);
                r.addView(ui.text("—", 14, ui.text3), new LinearLayout.LayoutParams(ui.dp(18), LinearLayout.LayoutParams.WRAP_CONTENT));
                r.addView(ui.text(red.optString(i), 14, ui.text), Ui.weight(1));
                c.addView(r, ui.gap(Ui.fill(), 8));
            }
        }
        return c;
    }

    private View pillarCard(int index, String id, String title, String subtitle, List<JSONObject> inside) {
        LinearLayout c = ui.card();
        boolean closed = folded.contains(id);
        LinearLayout head = ui.row();
        head.setGravity(Gravity.TOP);
        head.addView(ui.mono(index > 0 ? String.format(Locale.ROOT, "%02d", index) : "··", 13, ui.text3), new LinearLayout.LayoutParams(ui.dp(30), LinearLayout.LayoutParams.WRAP_CONTENT));
        LinearLayout words = ui.column();
        words.addView(ui.heading(title), Ui.fill());
        if (!subtitle.isBlank()) words.addView(ui.text(subtitle, 13, ui.text2), ui.gap(Ui.fill(), 4));
        head.addView(words, Ui.weight(1));
        head.addView(ui.text(inside.size() + (closed ? "  ▸" : "  ▾"), 12, ui.text3));
        head.setOnClickListener(v -> { if (!folded.remove(id)) folded.add(id); redraw(); });
        c.addView(head, Ui.fill());
        if (closed) return c;
        if (inside.isEmpty()) c.addView(ui.text(Ui.t("暂无节点", "No nodes yet"), 13, ui.text3), ui.gap(Ui.fill(), 12));
        for (JSONObject n : inside) {
            c.addView(ui.rule(), ui.gap(Ui.fill(), 12));
            LinearLayout row = ui.row();
            row.setGravity(Gravity.TOP);
            row.setPadding(0, ui.dp(12), 0, 0);
            LinearLayout text = ui.column();
            LinearLayout line = ui.row();
            line.addView(ui.oneLine(ui.text(n.optString("title"), 15, ui.text)), Ui.weight(1));
            if (!n.optString("temporalState").isBlank()) line.addView(ui.status(n.optString("temporalState"), ui.text3));
            text.addView(line, Ui.fill());
            if (!n.optString("summary").isBlank()) {
                TextView s = ui.text(n.optString("summary"), 13, ui.text2);
                s.setMaxLines(2);
                s.setEllipsize(android.text.TextUtils.TruncateAt.END);
                text.addView(s, ui.gap(Ui.fill(), 4));
            }
            row.addView(text, Ui.weight(1));
            row.addView(ui.text("›", 18, ui.text3), new LinearLayout.LayoutParams(ui.dp(18), LinearLayout.LayoutParams.WRAP_CONTENT));
            String nodeId = n.optString("id");
            row.setOnClickListener(v -> openNode(nodeId));
            c.addView(row, Ui.fill());
        }
        return c;
    }

    private JSONObject node(String id) {
        JSONArray nodes = nodes();
        for (int i = 0; i < nodes.length(); i++) { JSONObject n = nodes.optJSONObject(i); if (n != null && id.equals(n.optString("id"))) return n; }
        return null;
    }

    private String pillarTitle(String id) {
        JSONArray pillars = pillars();
        for (int i = 0; i < pillars.length(); i++) { JSONObject p = pillars.optJSONObject(i); if (p != null && id.equals(p.optString("id"))) return p.optString("title", id); }
        return id.isEmpty() ? Ui.t("未归入支柱", "Not in a pillar") : id;
    }

    // ---------------------------------------------------------------- a node

    private void openNode(String id) {
        JSONObject n = node(id);
        if (n != null) a.open(nodePage(n));
    }

    private View nodePage(JSONObject n) {
        LinearLayout root = ui.column();
        LinearLayout bar = ui.topBar(pillarTitle(n.optString("pillar")), v -> a.close());
        ui.topAction(bar, Ui.t("编辑", "Edit"), false, v -> editNode(n));
        root.addView(bar, Ui.fill());
        LinearLayout body = ui.column();
        body.addView(ui.label(pillarTitle(n.optString("pillar"))), ui.gap(Ui.fill(), 8));
        TextView title = ui.serif(n.optString("title"), 24, ui.text, true);
        title.setTextIsSelectable(true);
        body.addView(title, ui.gap(Ui.fill(), 10));
        List<String> when = new ArrayList<>();
        if (!n.optString("temporalState").isBlank()) when.add(n.optString("temporalState"));
        if (!n.optString("validFrom").isBlank() || !n.optString("validUntil").isBlank())
            when.add((n.optString("validFrom").isBlank() ? "…" : n.optString("validFrom")) + " → " + (n.optString("validUntil").isBlank() ? Ui.t("至今", "now") : n.optString("validUntil")));
        if (!when.isEmpty()) body.addView(ui.text(String.join(" · ", when), 12, ui.text3), ui.gap(Ui.fill(), 8));
        JSONArray tags = n.optJSONArray("tags");
        if (tags != null && tags.length() > 0) {
            LinearLayout strip = ui.row();
            for (int i = 0; i < tags.length(); i++) ui.addChip(strip, ui.chip("#" + tags.optString(i), false, null));
            body.addView(ui.chips(strip), ui.gap(Ui.fill(), 12));
        }
        if (!n.optString("summary").isBlank()) {
            LinearLayout quote = ui.row();
            View rule = new View(a);
            rule.setBackgroundColor(ui.text);
            quote.addView(rule, new LinearLayout.LayoutParams(Math.max(1, ui.dp(2)), LinearLayout.LayoutParams.MATCH_PARENT));
            TextView s = ui.text(n.optString("summary"), 15, ui.text2);
            s.setLineSpacing(ui.dp(4), 1f);
            s.setTextIsSelectable(true);
            LinearLayout.LayoutParams sp = Ui.weight(1);
            sp.leftMargin = ui.dp(12);
            quote.addView(s, sp);
            body.addView(quote, ui.gap(Ui.fill(), 20));
        }
        String text = n.optString("body").strip();
        body.addView(ui.section(Ui.t("全文", "Full text"), text.isEmpty() ? "" : text.length() + Ui.t(" 字", " chars")), ui.gap(Ui.fill(), 26));
        TextView full = text.isEmpty() ? ui.text(Ui.t("还没有正文，点「编辑」补充。", "No text yet; add it with Edit."), 13, ui.text3) : ui.serif(text, 16, ui.text, false);
        full.setLineSpacing(ui.dp(7), 1f);
        full.setTextIsSelectable(true);
        body.addView(full, ui.gap(Ui.fill(), 14));
        body.addView(ui.mono(n.optString("id"), 11, ui.text3), ui.gap(Ui.fill(), 28));
        root.addView(ui.scroll(body), new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }

    private void editNode(JSONObject n) {
        LinearLayout root = ui.column();
        LinearLayout bar = ui.topBar(Ui.t("编辑节点", "Edit node"), v -> a.close());
        LinearLayout form = ui.column();
        EditText title = ui.field(Ui.t("标题", "Title"), false);
        EditText summary = ui.field(Ui.t("一句话摘要", "One-line summary"), true);
        EditText body = ui.field(Ui.t("全文", "Full text"), true);
        body.setMinLines(10);
        EditText tags = ui.field(Ui.t("标签，逗号分隔", "Tags, comma separated"), false);
        EditText state = ui.field(Ui.t("时间状态，例如 current / past / goal", "Time state, e.g. current / past / goal"), false);
        title.setText(n.optString("title"));
        summary.setText(n.optString("summary"));
        body.setText(n.optString("body"));
        JSONArray t = n.optJSONArray("tags");
        StringBuilder b = new StringBuilder();
        for (int i = 0; t != null && i < t.length(); i++) b.append(i == 0 ? "" : ", ").append(t.optString(i));
        tags.setText(b);
        state.setText(n.optString("temporalState"));
        field(form, Ui.t("标题", "Title"), title);
        field(form, Ui.t("摘要", "Summary"), summary);
        field(form, Ui.t("全文", "Full text"), body);
        field(form, Ui.t("标签", "Tags"), tags);
        field(form, Ui.t("时间状态", "Time state"), state);
        ui.topAction(bar, Ui.t("保存", "Save"), true, v -> {
            JSONObject args;
            try {
                args = People.nodeArgs(n.optString("id"), self.optLong("updatedAt"), title.getText().toString(), summary.getText().toString(),
                        body.getText().toString(), tags.getText().toString(), state.getText().toString());
            } catch (IllegalArgumentException invalid) {
                ui.toast("ASSET_NODES_INVALID".equals(invalid.getMessage()) ? Ui.t("请填写标题", "A title is required") : Ui.explain(invalid.getMessage()));
                return;
            }
            Broker.call(a, "assets/profile/node", args, reply -> {
                if (!reply.ok) { a.refused(reply); if ("ASSET_PROFILE_STALE".equals(reply.code)) { a.close(); refetch(n.optString("id")); } return; }
                ui.toast(Ui.t("已保存", "Saved"));
                a.close(); // the form
                refetch(n.optString("id"));
            });
        });
        root.addView(bar, Ui.fill());
        root.addView(ui.scroll(form), new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        a.open(root);
    }

    /** Re-reads the profile and replaces the open node page with the saved node. */
    private void refetch(String nodeId) {
        Broker.call(a, "assets/profile/get", Broker.args("includeBodies", true), reply -> {
            if (!reply.ok) { a.refused(reply); return; }
            self = reply.result;
            JSONObject n = nodeId == null ? null : node(nodeId);
            if (n != null) a.reopen(nodePage(n)); else a.refresh(MainActivity.Tab.SELF);
        });
    }

    private void field(LinearLayout form, String label, View input) {
        form.addView(ui.label(label), ui.gap(Ui.fill(), form.getChildCount() == 0 ? 8 : 18));
        form.addView(input, ui.gap(Ui.fill(), 6));
    }

    // ---------------------------------------------------------------- the profile header

    private void editProfile(JSONObject profile) {
        LinearLayout root = ui.column();
        LinearLayout bar = ui.topBar(Ui.t("编辑档案", "Edit profile"), v -> a.close());
        LinearLayout form = ui.column();
        EditText name = ui.field(Ui.t("名字（必填）", "Name (required)"), false);
        EditText handle = ui.field(Ui.t("代号（可选）", "Handle (optional)"), false);
        EditText headline = ui.field(Ui.t("一句话介绍", "Headline"), false);
        EditText summary = ui.field(Ui.t("核心摘要", "Core summary"), true);
        summary.setMinLines(5);
        EditText red = ui.field(Ui.t("红线，每行一条", "Red lines, one per line"), true);
        if (profile != null) {
            name.setText(profile.optString("displayName"));
            handle.setText(profile.optString("handle"));
            headline.setText(profile.optString("headline"));
            summary.setText(profile.optString("coreSummary"));
            JSONArray lines = profile.optJSONArray("redlines");
            StringBuilder b = new StringBuilder();
            for (int i = 0; lines != null && i < lines.length(); i++) b.append(i == 0 ? "" : "\n").append(lines.optString(i));
            red.setText(b);
        }
        field(form, Ui.t("名字", "Name"), name);
        field(form, Ui.t("代号", "Handle"), handle);
        field(form, Ui.t("一句话介绍", "Headline"), headline);
        field(form, Ui.t("核心摘要", "Core summary"), summary);
        field(form, Ui.t("红线", "Red lines"), red);
        ui.topAction(bar, Ui.t("保存", "Save"), true, v -> {
            String n = name.getText().toString().strip();
            if (n.isEmpty()) { ui.toast(Ui.t("请填写名字", "A name is required")); return; }
            JSONArray lines = new JSONArray();
            for (String line : red.getText().toString().split("\n")) if (!line.isBlank()) lines.put(line.strip());
            JSONObject p = Broker.args("displayName", n, "handle", handle.getText().toString().strip(), "headline", headline.getText().toString().strip(),
                    "coreSummary", summary.getText().toString().strip(), "redlines", lines);
            Broker.call(a, "assets/profile/set", Broker.args("profile", p), reply -> {
                if (!reply.ok) { a.refused(reply); return; }
                ui.toast(Ui.t("已保存", "Saved"));
                a.close();
                refetch(null);
            });
        });
        root.addView(bar, Ui.fill());
        root.addView(ui.scroll(form), new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        a.open(root);
    }

    // ---------------------------------------------------------------- soul.md

    private void openSoul() {
        Broker.call(a, "assets/soul/get", new JSONObject(), reply -> {
            if (!reply.ok) { a.refused(reply); return; }
            a.open(soulPage(reply.result.optString("soul"), false));
        });
    }

    private View soulPage(String text, boolean editing) {
        LinearLayout root = ui.column();
        LinearLayout bar = ui.topBar("soul.md", v -> a.close());
        LinearLayout body = ui.column();
        if (editing) {
            EditText input = ui.field(Ui.t("用 Markdown 写下助理的名字、语气、默认语言与红线", "Markdown: the assistant's name, voice, language and red lines"), true);
            input.setMinLines(16);
            input.setText(text);
            body.addView(input, Ui.fill());
            body.addView(ui.text(Ui.t("最多 8000 字；清空保存会删除 soul.md。", "Up to 8000 characters; saving it empty removes soul.md."), 12, ui.text3), ui.gap(Ui.fill(), 8));
            ui.topAction(bar, Ui.t("保存", "Save"), true, v -> {
                Broker.call(a, "assets/soul/set", Broker.args("text", input.getText().toString()), reply -> {
                    if (!reply.ok) { a.refused(reply); return; }
                    ui.toast(Ui.t("已保存", "Saved"));
                    a.reopen(soulPage(input.getText().toString().strip(), false));
                });
            });
        } else {
            ui.topAction(bar, Ui.t("编辑", "Edit"), false, v -> a.reopen(soulPage(text, true)));
            if (text.isBlank()) {
                body.addView(ui.message(Ui.t("还没有灵魂设定", "No soul yet"),
                        Ui.t("soul.md 决定助理的名字、语气、默认语言与红线。", "soul.md sets the assistant's name, voice, default language and red lines."), null, null));
            } else {
                body.addView(ui.label("soul.md · " + text.length() + Ui.t(" 字", " chars")));
                TextView t = ui.serif(text, 16, ui.text, false);
                t.setLineSpacing(ui.dp(7), 1f);
                t.setTextIsSelectable(true);
                body.addView(t, ui.gap(Ui.fill(), 14));
                body.addView(ui.text(Fmt.clip(Ui.t("每一轮对话开头，Taku 都会读到这份设定。", "Taku reads this at the start of every conversation."), 80), 12, ui.text3), ui.gap(Ui.fill(), 20));
            }
        }
        root.addView(bar, Ui.fill());
        root.addView(ui.scroll(body), new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }
}
