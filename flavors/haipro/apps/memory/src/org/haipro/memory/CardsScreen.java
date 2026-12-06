package org.haipro.memory;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.haipro.suite.Broker;
import org.haipro.suite.Sheet;
import org.haipro.suite.Ui;
import org.haipro.suite.core.Fmt;
import org.haipro.suite.core.People;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 名片夹: the owner's people, as Renma's address book lays them out. The whole list is read once
 * ({@code assets/cards/list}, up to 500) and filtered on the phone as the owner types, so search is instant;
 * a library larger than that falls back to the broker's ranked search. Cards sit on shelves by relation; a
 * card opens a full page (channels to copy, background, the contact timeline) with edit, delete and
 * "log a contact", each written straight back to the broker.
 */
final class CardsScreen {
    private static final int PAGE = 500;
    private final MainActivity a;
    private final Ui ui;
    private final Handler main = new Handler(Looper.getMainLooper());
    private JSONArray cards;
    private int total;
    private boolean truncated;
    private String query = "", relation = "", tag = "";
    private EditText search;
    private LinearLayout list;
    private JSONArray searched; // broker search results when the local list is truncated
    private final Runnable filterLater = this::drawList;

    CardsScreen(MainActivity activity) { a = activity; ui = activity.ui(); }

    // ---------------------------------------------------------------- list

    void load() {
        int asked = a.generation();
        if (cards == null) a.loading(); else redraw();
        Broker.call(a, "assets/cards/list", Broker.args("limit", PAGE), reply -> {
            if (!a.current(MainActivity.Tab.CARDS, asked)) return;
            if (!reply.ok) { if (reply.needsGrant() || cards == null) a.failed(reply); else a.refused(reply); return; }
            cards = reply.result.optJSONArray("cards");
            if (cards == null) cards = new JSONArray();
            total = reply.result.optInt("total", cards.length());
            truncated = reply.result.optBoolean("truncated");
            redraw();
        });
    }

    /** Rebuilds the tab from the cached list (after a page closes, or a reload). */
    void redraw() {
        if (cards == null) return;
        a.subtitle(Ui.t("共 " + total + " 人 · " + People.relations(cards).size() + " 种关系",
                total + " people · " + People.relations(cards).size() + " relations"));
        LinearLayout page = ui.column();
        LinearLayout controls = ui.column();
        controls.setPadding(ui.dp(20), 0, ui.dp(20), ui.dp(6));
        if (search == null) {
            search = ui.field(Ui.t("搜索姓名、公司、职位、标签或备注", "Search name, company, title, tag or notes"), false);
            search.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int x, int y, int z) {}
                @Override public void onTextChanged(CharSequence s, int x, int y, int z) {}
                @Override public void afterTextChanged(Editable s) {
                    query = s.toString();
                    main.removeCallbacks(filterLater);
                    main.postDelayed(filterLater, 120);
                }
            });
        }
        if (search.getParent() != null) ((LinearLayout) search.getParent()).removeView(search);
        controls.addView(search, Ui.fill());
        controls.addView(ui.chips(filterChips()), ui.gap(Ui.fill(), 12));
        page.addView(controls, Ui.fill());
        list = ui.column();
        android.widget.ScrollView scroll = ui.scroll(list);
        page.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        a.showBody(page);
        drawList();
    }

    private LinearLayout filterChips() {
        LinearLayout strip = ui.row();
        ui.addChip(strip, ui.chip(Ui.t("全部 ", "All ") + total, relation.isEmpty() && tag.isEmpty(), v -> { relation = ""; tag = ""; redraw(); }));
        for (Map.Entry<String, Integer> r : People.relations(cards))
            ui.addChip(strip, ui.chip(r.getKey() + " " + r.getValue(), r.getKey().equals(relation), v -> {
                relation = r.getKey().equals(relation) ? "" : r.getKey(); redraw();
            }));
        for (Map.Entry<String, Integer> t : People.topTags(cards, 10))
            ui.addChip(strip, ui.chip("#" + t.getKey(), t.getKey().equals(tag), v -> {
                tag = t.getKey().equals(tag) ? "" : t.getKey(); redraw();
            }));
        return strip;
    }

    private void drawList() {
        if (list == null || cards == null) return;
        list.removeAllViews();
        long now = System.currentTimeMillis();
        boolean filtering = !query.isBlank() || !relation.isEmpty() || !tag.isEmpty();
        List<JSONObject> found = People.filter(cards, query, relation, tag);
        if (cards.length() == 0) {
            list.addView(ui.message(Ui.t("名片夹还是空的", "No cards yet"),
                    Ui.t("点右上角「+ 新建」，或者让 Taku 从对话里帮你整理人脉。", "Tap + New, or ask Taku to file people from your chats."), null, null));
            return;
        }
        if (truncated && !query.isBlank()) remoteSearch(query.strip());
        if (found.isEmpty() && (searched == null || !truncated)) {
            list.addView(ui.message(Ui.t("没有找到", "No one matches"), query.isBlank() ? null : "「" + query.strip() + "」", null, null));
            return;
        }
        if (filtering) {
            list.addView(ui.text(found.size() + Ui.t(" 个结果", " results"), 12, ui.text3), Ui.fill());
            for (int i = 0; i < found.size(); i++) ui.add(list, row(found.get(i), now, true), i == 0 ? 10 : 8);
            return;
        }
        LinkedHashMap<String, List<JSONObject>> shelves = People.shelves(found, Ui.t("未分类", "Unfiled"));
        boolean first = true;
        for (Map.Entry<String, List<JSONObject>> shelf : shelves.entrySet()) {
            ui.add(list, ui.section(shelf.getKey(), String.valueOf(shelf.getValue().size())), first ? 6 : 26);
            first = false;
            for (JSONObject card : shelf.getValue()) ui.add(list, row(card, now, false), 8);
        }
    }

    private void remoteSearch(String q) {
        Broker.call(a, "assets/cards/search", Broker.args("query", q, "limit", 25), reply -> {
            if (!reply.ok || !q.equals(query.strip())) return;
            searched = reply.result.optJSONArray("cards");
            // Add what the local page did not hold, after the local matches.
            List<JSONObject> local = People.filter(cards, query, relation, tag);
            for (int i = 0; searched != null && i < searched.length(); i++) {
                JSONObject c = searched.optJSONObject(i);
                boolean known = false;
                for (JSONObject l : local) known |= l.optString("id").equals(c.optString("id"));
                if (!known) ui.add(list, row(c, System.currentTimeMillis(), true), 8);
            }
        });
    }

    /** A printed card in the list: initial badge, name with title, firm, one line of background, relation, tags, last contact. */
    private View row(JSONObject card, long now, boolean showRelation) {
        LinearLayout c = ui.card(v -> open(card.optString("id")));
        LinearLayout top = ui.row();
        top.setGravity(Gravity.TOP);
        top.addView(ui.avatar(People.initial(card.optString("name")), 42));
        LinearLayout text = ui.column();
        LinearLayout nameLine = ui.row();
        TextView name = ui.oneLine(ui.serif(card.optString("name"), 17, ui.text, true));
        nameLine.addView(name, Ui.wrap());
        String role = card.optString("role").strip(), firm = card.optString("organization").strip();
        if (!role.isEmpty() && !firm.isEmpty()) {
            TextView r = ui.oneLine(ui.text(role, 12, ui.text3));
            LinearLayout.LayoutParams lp = Ui.weight(1);
            lp.leftMargin = ui.dp(8);
            nameLine.addView(r, lp);
        }
        text.addView(nameLine, Ui.fill());
        String line = firm.isEmpty() ? role : firm;
        if (!line.isEmpty()) text.addView(ui.oneLine(ui.text(line, 13, ui.text2)), ui.gap(Ui.fill(), 4));
        String background = People.background(card, 60);
        if (!background.isEmpty()) {
            TextView b = ui.text(background, 13, ui.text2);
            b.setMaxLines(2);
            b.setEllipsize(android.text.TextUtils.TruncateAt.END);
            text.addView(b, ui.gap(Ui.fill(), 6));
        }
        LinearLayout.LayoutParams tp = Ui.weight(1);
        tp.leftMargin = ui.dp(12);
        top.addView(text, tp);
        c.addView(top, Ui.fill());
        LinearLayout foot = ui.row();
        StringBuilder marks = new StringBuilder();
        if (showRelation && !card.optString("relation").isBlank()) marks.append(card.optString("relation").strip());
        JSONArray tags = card.optJSONArray("tags");
        for (int i = 0; tags != null && i < tags.length() && i < 3; i++) marks.append(marks.length() == 0 ? "" : "  ").append('#').append(tags.optString(i));
        foot.addView(ui.oneLine(ui.text(marks, 12, ui.text3)), Ui.weight(1));
        long last = card.optLong("lastInteractionAt");
        foot.addView(ui.text(last > 0 ? Fmt.ago(last, now, Ui.zh()) : Ui.t("未联系", "No contact yet"), 12, last > 0 ? ui.text2 : ui.text3));
        c.addView(foot, ui.gap(Ui.fill(), 12));
        return c;
    }

    // ---------------------------------------------------------------- the card page

    private void open(String id) { fetch(id, false); }

    /** Reads the full card (with its log) and shows its page; {@code replace} swaps the open page after an edit. */
    private void fetch(String id, boolean replace) {
        Broker.call(a, "assets/cards/get", Broker.args("id", id), reply -> {
            if (!reply.ok) { a.refused(reply); return; }
            JSONObject card = reply.result.optJSONObject("card");
            if (card == null) return;
            View page = page(card);
            if (replace) a.reopen(page); else a.open(page);
        });
    }

    private View page(JSONObject card) {
        LinearLayout root = ui.column();
        LinearLayout bar = ui.topBar(Ui.t("名片", "Card"), v -> a.close());
        ui.topAction(bar, Ui.t("编辑", "Edit"), false, v -> edit(card));
        root.addView(bar, Ui.fill());
        LinearLayout body = ui.column();
        long now = System.currentTimeMillis();

        // The card itself: printed face.
        LinearLayout face = ui.card();
        face.setPadding(ui.dp(20), ui.dp(20), ui.dp(20), ui.dp(18));
        LinearLayout head = ui.row();
        head.addView(ui.avatar(People.initial(card.optString("name")), 56));
        LinearLayout names = ui.column();
        TextView name = ui.serif(card.optString("name"), 24, ui.text, true);
        name.setTextIsSelectable(true);
        names.addView(name, Ui.fill());
        String printed = People.printedLine(card);
        if (!printed.isEmpty()) names.addView(ui.text(printed, 14, ui.text2), ui.gap(Ui.fill(), 6));
        LinearLayout.LayoutParams np = Ui.weight(1);
        np.leftMargin = ui.dp(14);
        head.addView(names, np);
        face.addView(head, Ui.fill());
        View rule = new View(a);
        rule.setBackgroundColor(ui.text);
        face.addView(rule, ui.gap(new LinearLayout.LayoutParams(ui.dp(28), Math.max(1, ui.dp(1.5f))), 16));
        LinearLayout marks = ui.row();
        if (!card.optString("relation").isBlank()) ui.addChip(marks, ui.chip(card.optString("relation").strip(), true, null));
        JSONArray tags = card.optJSONArray("tags");
        for (int i = 0; tags != null && i < tags.length(); i++) ui.addChip(marks, ui.chip("#" + tags.optString(i), false, null));
        if (marks.getChildCount() > 0) face.addView(ui.chips(marks), ui.gap(Ui.fill(), 14));
        long last = card.optLong("lastInteractionAt");
        face.addView(ui.text(last > 0 ? Ui.t("最近联系 ", "Last contact ") + Fmt.ago(last, now, Ui.zh()) + " · " + date(last)
                : Ui.t("还没有联系记录", "No contact logged yet"), 12, ui.text3), ui.gap(Ui.fill(), 14));
        body.addView(face, Ui.fill());

        LinearLayout actions = ui.row();
        actions.addView(ui.button(Ui.t("记一笔联系", "Log a contact"), true, v -> log(card)));
        body.addView(actions, ui.gap(Ui.fill(), 14));

        // Channels: tap to copy.
        JSONArray channels = card.optJSONArray("channels");
        body.addView(ui.section(Ui.t("联系方式", "Channels"), channels == null || channels.length() == 0 ? "" : String.valueOf(channels.length())), ui.gap(Ui.fill(), 28));
        if (channels == null || channels.length() == 0) body.addView(ui.text(Ui.t("还没有联系方式，点「编辑」添加。", "No channels yet; add them with Edit."), 13, ui.text3), ui.gap(Ui.fill(), 10));
        for (int i = 0; channels != null && i < channels.length(); i++) {
            JSONObject ch = channels.optJSONObject(i);
            if (ch == null) continue;
            LinearLayout r = ui.row();
            r.setPadding(ui.dp(4), ui.dp(12), ui.dp(4), ui.dp(12));
            String label = ch.optString("label").isBlank() ? People.channelName(ch.optString("type"), Ui.zh()) : People.channelName(ch.optString("type"), Ui.zh()) + " · " + ch.optString("label");
            r.addView(ui.text(label, 14, ui.text2), new LinearLayout.LayoutParams(ui.dp(96), LinearLayout.LayoutParams.WRAP_CONTENT));
            TextView value = ui.oneLine(ui.text(ch.optString("value"), 15, ui.text));
            value.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            r.addView(value, Ui.weight(1));
            r.addView(ui.text(Ui.t("复制", "Copy"), 12, ui.text3));
            String copied = ch.optString("value");
            r.setOnClickListener(v -> copy(label, copied));
            r.setBackground(ui.shape(android.graphics.Color.TRANSPARENT, 0, 10));
            body.addView(r, Ui.fill());
            body.addView(ui.rule());
        }

        // Background and portrait.
        body.addView(ui.section(Ui.t("背景与画像", "Background"), ""), ui.gap(Ui.fill(), 28));
        String notes = card.optString("notes").strip();
        TextView n = notes.isEmpty() ? ui.text(Ui.t("还没有背景，点「编辑」写下你对这个人的了解。", "No background yet; write what you know with Edit."), 13, ui.text3) : ui.serif(notes, 15, ui.text, false);
        n.setLineSpacing(ui.dp(5), 1f);
        n.setTextIsSelectable(true);
        body.addView(n, ui.gap(Ui.fill(), 12));

        // Contact timeline, newest first.
        JSONArray log = card.optJSONArray("interactions");
        int count = log == null ? 0 : log.length();
        body.addView(ui.section(Ui.t("往来记录", "Timeline"), count == 0 ? "" : String.valueOf(count)), ui.gap(Ui.fill(), 28));
        if (count == 0) body.addView(ui.text(Ui.t("每次见面、通话或聊天后，点「记一笔联系」留下一句话。", "After each meeting, call or chat, log one line with Log a contact."), 13, ui.text3), ui.gap(Ui.fill(), 10));
        for (int i = count - 1; i >= 0; i--) {
            JSONObject e = log.optJSONObject(i);
            if (e == null) continue;
            LinearLayout entry = ui.row();
            entry.setGravity(Gravity.TOP);
            LinearLayout rail = ui.column();
            rail.setGravity(Gravity.CENTER_HORIZONTAL);
            rail.addView(ui.dot(i == count - 1 ? ui.text : ui.text3, 7));
            View stem = new View(a);
            stem.setBackgroundColor(ui.stroke);
            if (i > 0) rail.addView(stem, ui.gap(new LinearLayout.LayoutParams(Math.max(1, ui.dp(1)), ui.dp(44)), 6));
            entry.addView(rail, new LinearLayout.LayoutParams(ui.dp(14), LinearLayout.LayoutParams.WRAP_CONTENT));
            LinearLayout words = ui.column();
            String channel = e.optString("channel");
            words.addView(ui.text(date(e.optLong("at")) + (channel.isEmpty() ? "" : " · " + People.channelName(channel, Ui.zh())) + " · " + Fmt.ago(e.optLong("at"), now, Ui.zh()), 12, ui.text3), Ui.fill());
            TextView said = ui.body(e.optString("summary"));
            said.setTextIsSelectable(true);
            words.addView(said, ui.gap(Ui.fill(), 4));
            LinearLayout.LayoutParams wp = Ui.weight(1);
            wp.leftMargin = ui.dp(12);
            entry.addView(words, wp);
            ui.add(body, entry, 14);
        }

        body.addView(ui.text(Ui.t("建档 ", "Filed ") + date(card.optLong("createdAt")) + Ui.t(" · 更新 ", " · updated ") + date(card.optLong("updatedAt")) + " · " + card.optString("id"), 11, ui.text3), ui.gap(Ui.fill(), 30));
        root.addView(ui.scroll(body), new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }

    private void copy(String label, String value) {
        ClipboardManager clip = (ClipboardManager) a.getSystemService(Context.CLIPBOARD_SERVICE);
        if (clip != null) clip.setPrimaryClip(ClipData.newPlainText(label, value));
        ui.toast(Ui.t("已复制 ", "Copied ") + label);
    }

    // ---------------------------------------------------------------- log a contact

    private void log(JSONObject card) {
        Sheet s = new Sheet(ui, Ui.t("记一笔：", "Log: ") + card.optString("name"));
        EditText said = ui.field(Ui.t("聊了什么、约定了什么", "What you talked about or agreed"), true);
        String[] channel = {"wechat"};
        LinearLayout kinds = ui.row();
        Runnable[] drawKinds = new Runnable[1];
        drawKinds[0] = () -> {
            kinds.removeAllViews();
            for (String k : new String[]{"wechat", "phone", "meet", "email", "other"})
                ui.addChip(kinds, ui.chip(People.channelName(k, Ui.zh()), k.equals(channel[0]), v -> { channel[0] = k; drawKinds[0].run(); }));
        };
        drawKinds[0].run();
        int[] daysAgo = {0};
        LinearLayout when = ui.row();
        Runnable[] drawWhen = new Runnable[1];
        drawWhen[0] = () -> {
            when.removeAllViews();
            String[] words = {Ui.t("今天", "Today"), Ui.t("昨天", "Yesterday"), Ui.t("前天", "2 days ago"), Ui.t("一周前", "A week ago")};
            int[] days = {0, 1, 2, 7};
            for (int i = 0; i < words.length; i++) {
                int d = days[i];
                ui.addChip(when, ui.chip(words[i], d == daysAgo[0], v -> { daysAgo[0] = d; drawWhen[0].run(); }));
            }
        };
        drawWhen[0].run();
        s.field(Ui.t("内容", "What"), said).field(Ui.t("方式", "How"), ui.chips(kinds)).field(Ui.t("时间", "When"), ui.chips(when));
        s.action(Ui.t("取消", "Cancel"), false, null);
        s.action(Ui.t("记下", "Log"), true, () -> {
            JSONObject args;
            try {
                long at = daysAgo[0] == 0 ? 0 : System.currentTimeMillis() - daysAgo[0] * 86_400_000L;
                args = People.logArgs(card.optString("id"), said.getText().toString(), channel[0], at);
            } catch (IllegalArgumentException invalid) {
                ui.toast(Ui.t("写一句内容", "Write one line first"));
                return false;
            }
            Broker.call(a, "assets/cards/upsert", args, reply -> {
                if (!reply.ok) { a.refused(reply); return; }
                ui.toast(Ui.t("已记下", "Logged"));
                fetch(card.optString("id"), true);
                reloadQuietly(); // the list's "last contact" changed
            });
            return true;
        });
        s.show();
    }

    // ---------------------------------------------------------------- new / edit / delete

    /** The card form as a full page: name, title, firm, relation, tags, background and channels. */
    void edit(JSONObject card) {
        boolean create = card == null;
        LinearLayout root = ui.column();
        LinearLayout bar = ui.topBar(create ? Ui.t("新建名片", "New card") : Ui.t("编辑名片", "Edit card"), v -> a.close());
        LinearLayout form = ui.column();
        EditText name = ui.field(Ui.t("姓名（必填）", "Name (required)"), false);
        EditText role = ui.field(Ui.t("职位，例如 创始人 / 产品负责人", "Title, e.g. founder / head of product"), false);
        EditText firm = ui.field(Ui.t("公司或单位", "Company or organization"), false);
        EditText relation = ui.field(Ui.t("关系，例如 导师 / 客户 / 朋友", "Relation, e.g. mentor / client / friend"), false);
        EditText tags = ui.field(Ui.t("标签，逗号分隔；keep-in-touch 会进日报的待联系", "Tags, comma separated; keep-in-touch shows in the brief"), false);
        EditText notes = ui.field(Ui.t("背景与画像：怎么认识的、能办什么事、性格偏好", "Background: how you met, what they can do, what they like"), true);
        notes.setMinLines(5);
        if (!create) {
            name.setText(card.optString("name"));
            role.setText(card.optString("role"));
            firm.setText(card.optString("organization"));
            relation.setText(card.optString("relation"));
            JSONArray t = card.optJSONArray("tags");
            StringBuilder b = new StringBuilder();
            for (int i = 0; t != null && i < t.length(); i++) b.append(i == 0 ? "" : ", ").append(t.optString(i));
            tags.setText(b);
            notes.setText(card.optString("notes"));
        }
        field(form, Ui.t("姓名", "Name"), name);
        field(form, Ui.t("职位", "Title"), role);
        field(form, Ui.t("公司", "Company"), firm);
        field(form, Ui.t("关系", "Relation"), relation);
        if (cards != null && cards.length() > 0) {
            LinearLayout picks = ui.row();
            List<Map.Entry<String, Integer>> rel = People.relations(cards);
            for (int i = 0; i < rel.size() && i < 12; i++) {
                String r = rel.get(i).getKey();
                ui.addChip(picks, ui.chip(r, false, v -> relation.setText(r)));
            }
            if (picks.getChildCount() > 0) form.addView(ui.chips(picks), ui.gap(Ui.fill(), 8));
        }
        field(form, Ui.t("标签", "Tags"), tags);
        field(form, Ui.t("背景与画像", "Background"), notes);

        // Channels: one row per channel, the type cycles on tap.
        form.addView(ui.label(Ui.t("联系方式", "Channels")), ui.gap(Ui.fill(), 18));
        LinearLayout rows = ui.column();
        List<String[]> types = new ArrayList<>();
        List<EditText> values = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        JSONArray existing = create ? null : card.optJSONArray("channels");
        for (int i = 0; existing != null && i < existing.length(); i++) {
            JSONObject ch = existing.optJSONObject(i);
            if (ch != null) channelRow(rows, types, values, labels, ch.optString("type"), ch.optString("value"), ch.optString("label"));
        }
        if (create) channelRow(rows, types, values, labels, "wechat", "", "");
        form.addView(rows, ui.gap(Ui.fill(), 6));
        TextView more = ui.button("+ " + Ui.t("添加联系方式", "Add a channel"), false, v -> {
            if (values.size() >= People.MAX_CHANNELS) { ui.toast(Ui.t("最多 10 个", "At most 10")); return; }
            channelRow(rows, types, values, labels, "wechat", "", "");
        });
        form.addView(more, ui.gap(Ui.wrap(), 10));

        if (!create) {
            TextView delete = ui.button(Ui.t("删除这张名片", "Delete this card"), false, v -> confirmDelete(card));
            delete.setTextColor(ui.bad);
            form.addView(delete, ui.gap(Ui.wrap(), 36));
        }

        ui.topAction(bar, Ui.t("保存", "Save"), true, v -> {
            JSONObject args;
            try {
                List<People.Channel> list = new ArrayList<>();
                for (int i = 0; i < values.size(); i++) list.add(new People.Channel(types.get(i)[0], values.get(i).getText().toString(), labels.get(i)));
                args = People.cardArgs(create ? null : card.optString("id"), create ? 0 : card.optLong("updatedAt"),
                        name.getText().toString(), firm.getText().toString(), role.getText().toString(), relation.getText().toString(),
                        tags.getText().toString(), notes.getText().toString(), People.channels(list));
            } catch (IllegalArgumentException invalid) {
                ui.toast("ASSET_CARD_NAME_REQUIRED".equals(invalid.getMessage()) ? Ui.t("请填写姓名", "A name is required") : Ui.explain(invalid.getMessage()));
                return;
            }
            Broker.call(a, "assets/cards/upsert", args, reply -> {
                if (!reply.ok) {
                    a.refused(reply);
                    if ("ASSET_CARD_STALE".equals(reply.code) && !create) { a.close(); fetch(card.optString("id"), true); }
                    return;
                }
                ui.toast(Ui.t("已保存", "Saved"));
                JSONObject saved = reply.result.optJSONObject("card");
                a.close(); // the form
                if (saved != null) fetch(saved.optString("id"), !create);
                reloadQuietly();
            });
        });
        root.addView(bar, Ui.fill());
        root.addView(ui.scroll(form), new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        a.open(root);
    }

    private void field(LinearLayout form, String label, View input) {
        form.addView(ui.label(label), ui.gap(Ui.fill(), form.getChildCount() == 0 ? 8 : 18));
        form.addView(input, ui.gap(Ui.fill(), 6));
    }

    private void channelRow(LinearLayout rows, List<String[]> types, List<EditText> values, List<String> labels, String type, String value, String label) {
        LinearLayout r = ui.row();
        String[] kind = {type.isEmpty() ? "wechat" : type};
        TextView chip = ui.chip(People.channelName(kind[0], Ui.zh()), true, null);
        chip.setOnClickListener(v -> {
            int at = 0;
            for (int i = 0; i < People.CHANNELS.length; i++) if (People.CHANNELS[i].equals(kind[0])) at = i + 1;
            kind[0] = People.CHANNELS[at % People.CHANNELS.length];
            chip.setText(People.channelName(kind[0], Ui.zh()));
        });
        chip.setMinWidth(ui.dp(64));
        r.addView(chip);
        EditText input = ui.field(Ui.t("号码、微信号或邮箱", "Number, handle or address"), false);
        input.setText(value);
        LinearLayout.LayoutParams ip = Ui.weight(1);
        ip.leftMargin = ui.dp(8);
        r.addView(input, ip);
        TextView remove = ui.text("×", 20, ui.text3);
        remove.setPadding(ui.dp(12), ui.dp(4), ui.dp(4), ui.dp(4));
        r.addView(remove);
        types.add(kind);
        values.add(input);
        labels.add(label);
        remove.setOnClickListener(v -> {
            int i = values.indexOf(input);
            if (i >= 0) { types.remove(i); values.remove(i); labels.remove(i); }
            rows.removeView(r);
        });
        ui.add(rows, r, rows.getChildCount() == 0 ? 0 : 8);
    }

    private void confirmDelete(JSONObject card) {
        Sheet s = new Sheet(ui, Ui.t("删除名片？", "Delete card?"));
        s.text(Ui.t("「" + card.optString("name") + "」的名片和全部往来记录会从本机删除，不能恢复。",
                card.optString("name") + "'s card and its whole timeline will be removed from this phone. This cannot be undone."));
        s.action(Ui.t("取消", "Cancel"), false, null);
        s.action(Ui.t("删除", "Delete"), true, () -> {
            Broker.call(a, "assets/cards/delete", Broker.args("id", card.optString("id")), reply -> {
                if (!reply.ok) { a.refused(reply); return; }
                ui.toast(Ui.t("已删除", "Deleted"));
                a.close(); // the form
                a.close(); // the card page
                reloadQuietly();
            });
            return true;
        });
        s.show();
    }

    /** Re-reads the list after a write without blanking the screen. */
    private void reloadQuietly() {
        Broker.call(a, "assets/cards/list", Broker.args("limit", PAGE), reply -> {
            if (!reply.ok) return;
            cards = reply.result.optJSONArray("cards");
            if (cards == null) cards = new JSONArray();
            total = reply.result.optInt("total", cards.length());
            truncated = reply.result.optBoolean("truncated");
            a.refresh(MainActivity.Tab.CARDS);
        });
    }

    static String date(long at) {
        if (at <= 0) return "—";
        return Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).toLocalDate().toString();
    }
}
