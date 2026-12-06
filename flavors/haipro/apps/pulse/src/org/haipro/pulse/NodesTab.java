package org.haipro.pulse;

import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.List;
import java.util.Map;
import org.haipro.suite.Broker;
import org.haipro.suite.Ui;
import org.haipro.suite.core.Envelope;
import org.haipro.suite.core.Fmt;
import org.haipro.suite.core.Signals;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 节点: the machines linked to this phone ({@code remote/nodes}: every configured node, its task allow-list and
 * last background poll, joined with {@code delegate/nodes} for delegated runs) and this phone itself (the task
 * service answering, the HaiPro OS build from {@code ota/status}, one-tap {@code ota/check}).
 */
final class NodesTab extends Tab {
    private static final String[] METHODS = {"remote/nodes", "delegate/nodes", "ota/status"};
    private Envelope check;
    private boolean checking;

    NodesTab(MainActivity deck) { super(deck); }

    @Override String name() { return t("节点", "NODES"); }

    @Override String[] methods() { return METHODS; }

    @Override JSONObject args(String method, long now) { return new JSONObject(); }

    @Override void render(LinearLayout page, Map<String, Envelope> replies, long now) {
        Envelope remote = replies.get("remote/nodes"), delegate = replies.get("delegate/nodes"), ota = replies.get("ota/status");
        self(page, replies, ota, now);
        List<JSONObject> rows = remote != null && remote.ok ? Deck.nodes(remote.result, delegate != null && delegate.ok ? delegate.result : null) : List.of();
        int online = 0;
        for (JSONObject n : rows) if (Signals.node(n, now) == Signals.NodeState.ONLINE) online++;
        section(page, t("远端算力节点", "Linked machines"), remote != null && remote.ok ? t("在线 ", "online ") + online + " / " + rows.size() : null);
        if (failed(page, remote)) return;
        JSONArray errors = remote.result.optJSONArray("errors");
        for (int i = 0; errors != null && i < errors.length(); i++) {
            LinearLayout r = ui.row();
            ink.addInline(r, ink.block("! " + Fmt.clip(String.valueOf(errors.opt(i)), 80)), 0);
            ui.add(page, r, 8);
        }
        if (rows.isEmpty()) {
            LinearLayout c = ink.frame();
            c.addView(ink.muted(t("还没有链接任何节点。在 remote-nodes.json 里登记 Mac（Taku Connect 或直连），这里会显示它是否在线、延迟和开放的能力。",
                    "No machine is linked yet. Register a Mac in remote-nodes.json (Taku Connect or direct); it then shows here with its state, latency and capabilities.")));
            ui.add(page, c, 10);
        }
        for (JSONObject n : rows) ui.add(page, node(n, now), 10);
        if (delegate != null && !delegate.ok && !delegate.needsGrant())
            ui.add(page, ink.small(t("委派信息不可用：", "Delegation info unavailable: ") + delegate.code), 8);
    }

    private LinearLayout node(JSONObject n, long now) {
        Signals.NodeState state = Signals.node(n, now);
        String word;
        switch (state) {
            case ONLINE: word = t("在线", "ONLINE"); break;
            case STALE: word = t("久未响应", "QUIET"); break;
            case UNREACHABLE: word = t("不可达", "UNREACHABLE"); break;
            default: word = t("未知", "UNKNOWN"); break;
        }
        LinearLayout c = ink.frame();
        LinearLayout top = ui.row();
        top.addView(ink.oneLine(ink.heading(n.optString("label"))), Ui.weight(1));
        LinearLayout.LayoutParams lp = Ui.wrap();
        lp.leftMargin = ui.dp(8);
        top.addView(state == Signals.NodeState.ONLINE ? ink.block(word) : ink.tag(word), lp);
        c.addView(top);
        String latency = Deck.latency(n);
        String meta = n.optString("transport") + " · " + t("最近 ", "seen ") + Fmt.ago(Signals.lastSeen(n), now, zh())
                + (latency.isEmpty() ? "" : t(" · 延迟 ", " · latency ") + latency);
        c.addView(ink.mono(meta, 12, ink.ink2), ui.gap(Ui.fill(), 6));
        List<String> caps = Deck.capabilities(n);
        if (!caps.isEmpty()) {
            LinearLayout strip = ui.row();
            for (String cap : caps) ink.addInline(strip, "T3".equals(cap) ? ink.block(cap) : ink.tag(cap), 6);
            c.addView(ink.strip(strip), ui.gap(Ui.fill(), 10));
        }
        if (n.has("running")) {
            c.addView(ink.small(t("委派中 ", "Delegated running ") + n.optInt("running") + (n.optBoolean("default") ? t(" · 默认委派节点", " · default for delegation") : "")),
                    ui.gap(Ui.fill(), 8));
        }
        JSONObject poll = n.optJSONObject("lastPoll");
        if (poll != null && !poll.optBoolean("ok") && !poll.optString("error").isEmpty()) {
            LinearLayout r = ui.row();
            ink.addInline(r, ink.block("! " + Fmt.clip(poll.optString("error"), 80)), 0);
            c.addView(r, ui.gap(Ui.fill(), 8));
        }
        if (!n.optBoolean("secretReady", true)) {
            LinearLayout r = ui.row();
            ink.addInline(r, ink.block("! " + (n.optString("secretError").isEmpty() ? "SECRET_MISSING" : n.optString("secretError"))), 0);
            c.addView(r, ui.gap(Ui.fill(), 8));
        }
        return c;
    }

    // ---------------------------------------------------------------- this phone

    private void self(LinearLayout page, Map<String, Envelope> replies, Envelope ota, long now) {
        boolean answered = false;
        for (Envelope e : replies.values()) answered |= e.ok || !java.util.Set.of("SOURCE_UNAVAILABLE", "ASSISTANT_UNAVAILABLE", "PERMISSION_DENIED").contains(e.code);
        section(page, t("本机", "This phone"), null);
        LinearLayout c = ink.frame();
        JSONObject s = ota != null && ota.ok ? ota.result : null;
        JSONObject installed = s == null ? null : s.optJSONObject("installed");
        LinearLayout top = ui.row();
        top.addView(ink.heading("HaiPro OS " + (installed == null ? "" : installed.optString("version"))), Ui.weight(1));
        if (s != null) top.addView(ink.block(s.optString("state", "idle").toUpperCase(java.util.Locale.ROOT)));
        c.addView(top);
        row(c, "Broker", answered ? t("在线", "answering") : t("没有回应", "not answering"));
        if (ota != null && !ota.ok) {
            LinearLayout r = ui.row();
            ink.addInline(r, ink.block("! " + ota.code), 0);
            c.addView(r, ui.gap(Ui.fill(), 8));
            c.addView(ink.muted(Deck.explain(ota.code, zh())), ui.gap(Ui.fill(), 4));
        }
        if (installed != null) {
            row(c, "Build", Fmt.shortSha(installed.optString("gitSha")) + t(" · 安装于 ", " · applied ") + Fmt.ago(installed.optLong("appliedAt"), now, zh()));
        } else if (s != null) {
            row(c, "Build", t("尚未通过 OTA 安装过版本", "nothing installed through OTA yet"));
        }
        JSONObject last = s == null ? null : s.optJSONObject("last");
        if (last != null) {
            row(c, t("上次", "Last"), last.optString("state", last.optString("status")) + (last.optBoolean("rolledBack") ? t(" · 已回滚", " · rolled back") : "")
                    + (last.has("gitSha") ? " · " + Fmt.shortSha(last.optString("gitSha")) : ""));
        }
        if (s != null && !s.optBoolean("configured")) c.addView(ink.small(t("OTA 未配置信任密钥（ota/config）。", "OTA trust is not configured (ota/config).")), ui.gap(Ui.fill(), 6));
        if (check != null) {
            c.addView(ink.hairline(), ui.gap(Ui.fill(), 12));
            if (!check.ok) {
                LinearLayout r = ui.row();
                ink.addInline(r, ink.block("! " + check.code), 0);
                c.addView(r, ui.gap(Ui.fill(), 10));
            } else {
                JSONObject r = check.result;
                boolean update = r.optBoolean("hasUpdate");
                c.addView(ink.body(update ? t("有可用更新 ", "Update available ") + r.optString("version") + " · " + Fmt.shortSha(r.optString("gitSha"))
                        : r.optBoolean("stale") ? t("发布清单已过期，未提供更新", "The published manifest is stale; no update offered")
                        : t("已是最新", "Up to date")), ui.gap(Ui.fill(), 10));
                JSONArray comps = r.optJSONArray("components");
                for (int i = 0; comps != null && i < comps.length(); i++) {
                    JSONObject comp = comps.optJSONObject(i);
                    if (comp == null) continue;
                    c.addView(ink.mono((comp.optBoolean("upToDate") ? "✓ " : "↑ ") + comp.optString("component") + " · " + Fmt.bytes(comp.optLong("size")), 11, ink.ink2), ui.gap(Ui.fill(), 4));
                }
                if (update) c.addView(ink.small(t("在 Taku 中说「检查并更新 HaiPro OS」以应用。", "Say \"check and update HaiPro OS\" in Taku to apply.")), ui.gap(Ui.fill(), 8));
            }
        }
        LinearLayout keys = ui.row();
        TextView button = ink.key(checking ? t("正在检查…", "CHECKING…") : t("检查更新", "CHECK FOR UPDATE"), false, v -> runCheck());
        button.setEnabled(!checking);
        ink.addInline(keys, button, 0);
        c.addView(keys, ui.gap(Ui.fill(), 12));
        ui.add(page, c, 10);
    }

    private void row(LinearLayout c, String name, String value) {
        LinearLayout r = ui.row();
        r.addView(ink.label(name), new LinearLayout.LayoutParams(ui.dp(64), LinearLayout.LayoutParams.WRAP_CONTENT));
        r.addView(ink.oneLine(ink.mono(value, 12, ink.ink)), Ui.weight(1));
        c.addView(r, ui.gap(Ui.fill(), 8));
    }

    private void runCheck() {
        if (checking) return;
        checking = true;
        deck.render();
        Broker.call(deck, "ota/check", new JSONObject(), reply -> {
            checking = false;
            check = reply;
            deck.render();
        });
    }
}
