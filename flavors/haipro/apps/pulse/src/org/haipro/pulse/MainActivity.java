package org.haipro.pulse;

import android.os.Handler;
import android.os.Looper;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.HashMap;
import java.util.Map;
import org.haipro.suite.Broker;
import org.haipro.suite.SuiteActivity;
import org.haipro.suite.Ui;
import org.haipro.suite.core.Envelope;
import org.haipro.suite.core.Fmt;
import org.haipro.suite.core.Signals;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro Pulse: the owner's command deck. One glance over five live broker reads, refreshed every 30 s while
 * on screen: Mac nodes and whether they answer ({@code delegate/nodes}), delegated runs
 * ({@code delegate/list}), the work-item board ({@code workitems/list}, the {@code WorkItemStore}), the
 * perception stream ({@code ambient/recent}) and the signed hot-update state ({@code ota/status}), with a
 * one-tap {@code ota/check}. Each section stands alone: one failing source shows its own code.
 */
public final class MainActivity extends SuiteActivity {
    private static final String[] SOURCES = {"delegate/nodes", "delegate/list", "workitems/list", "ambient/recent", "ota/status"};
    private static final long REFRESH_MS = 30_000;
    private final Map<String, Envelope> replies = new HashMap<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable tick = this::load;
    private Envelope check;
    private boolean checking, resumed;
    private int round;
    private long refreshedAt;

    @Override protected String pageTitle() { return Ui.t("指挥台", "Pulse"); }
    @Override protected String pageSubtitle() { return Ui.t("节点 · 委派 · 任务板 · 感知 · 系统", "Nodes · delegated · board · ambient · system"); }

    @Override protected void onHeader(Ui.Header h) { h.action(Ui.t("刷新", "Refresh"), v -> load()); }

    @Override protected void onResume() { resumed = true; super.onResume(); }

    @Override protected void onPause() {
        super.onPause();
        resumed = false;
        main.removeCallbacks(tick);
    }

    @Override protected void load() {
        main.removeCallbacks(tick);
        if (replies.isEmpty()) showLoading();
        int asked = ++round;
        Map<String, Envelope> fresh = new HashMap<>();
        JSONObject[] args = {new JSONObject(), Broker.args("limit", 20), new JSONObject(), Broker.args("limit", 40), new JSONObject()};
        for (int i = 0; i < SOURCES.length; i++) {
            String source = SOURCES[i];
            Broker.call(this, source, args[i], reply -> {
                if (asked != round) return;
                fresh.put(source, reply);
                if (fresh.size() < SOURCES.length) return;
                replies.clear();
                replies.putAll(fresh);
                refreshedAt = System.currentTimeMillis();
                render();
                if (resumed) main.postDelayed(tick, REFRESH_MS);
            });
        }
    }

    private void render() {
        if (replies.isEmpty()) return;
        boolean denied = true;
        for (Envelope e : replies.values()) denied &= e.needsGrant();
        if (denied) { show(gate(replies.values().iterator().next())); return; }
        long now = System.currentTimeMillis();
        LinearLayout page = ui.column();
        page.addView(ui.text(Ui.t("每 30 秒自动刷新 · ", "Auto-refresh every 30 s · ") + Fmt.ago(refreshedAt, now, Ui.zh()), 12, ui.text3));
        nodes(page, replies.get("delegate/nodes"), now);
        delegated(page, replies.get("delegate/list"), now);
        board(page, replies.get("workitems/list"), now);
        ambient(page, replies.get("ambient/recent"), now);
        system(page, replies.get("ota/status"), now);
        show(ui.scroll(page));
    }

    private void section(LinearLayout page, String name, String note) {
        LinearLayout r = ui.row();
        r.addView(ui.label(name), Ui.weight(1));
        if (note != null) r.addView(ui.text(note, 12, ui.text3));
        page.addView(r, ui.gap(Ui.fill(), 26));
    }

    private boolean failed(LinearLayout page, Envelope reply) {
        if (reply != null && reply.ok) return false;
        String code = reply == null ? "SOURCE_UNAVAILABLE" : reply.code;
        LinearLayout c = ui.card();
        c.addView(ui.muted(reply != null && reply.needsGrant() ? Ui.t("未授权", "Not granted") : Ui.explain(code)));
        c.addView(ui.mono(code, 11, ui.text3), ui.gap(Ui.fill(), 4));
        ui.add(page, c, 10);
        return true;
    }

    // ---------------------------------------------------------------- nodes

    private void nodes(LinearLayout page, Envelope reply, long now) {
        section(page, Ui.t("节点", "Nodes"), null);
        if (failed(page, reply)) return;
        JSONArray rows = reply.result.optJSONArray("nodes");
        if (rows == null || rows.length() == 0) {
            LinearLayout c = ui.card();
            c.addView(ui.muted(Ui.t("还没有可委派的 Mac。在 remote-nodes.json 里登记节点并开启 delegate.start。",
                    "No Mac is set up for delegation yet. Register a node in remote-nodes.json with delegate.start.")));
            ui.add(page, c, 10);
            return;
        }
        for (int i = 0; i < rows.length(); i++) {
            JSONObject n = rows.optJSONObject(i);
            if (n == null) continue;
            Signals.NodeState state = Signals.node(n, now);
            int color; String word;
            switch (state) {
                case ONLINE: color = ui.good; word = Ui.t("在线", "Online"); break;
                case STALE: color = ui.warn; word = Ui.t("久未响应", "Quiet"); break;
                case UNREACHABLE: color = ui.bad; word = Ui.t("不可达", "Unreachable"); break;
                default: color = ui.text3; word = Ui.t("未知", "Unknown"); break;
            }
            LinearLayout c = ui.card();
            LinearLayout top = ui.row();
            top.addView(ui.heading(n.optString("label", n.optString("id"))), Ui.weight(1));
            top.addView(ui.status(word, color));
            c.addView(top);
            long seen = Signals.lastSeen(n);
            String meta = Ui.t("最近 ", "Seen ") + Fmt.ago(seen, now, Ui.zh()) + " · " + n.optString("transport")
                    + " · " + Ui.t("运行中 ", "running ") + n.optInt("running") + (n.optBoolean("default") ? Ui.t(" · 默认", " · default") : "");
            c.addView(ui.muted(meta), ui.gap(Ui.fill(), 6));
            JSONObject poll = n.optJSONObject("lastPoll");
            if (poll != null && !poll.optBoolean("ok") && !poll.optString("error").isEmpty())
                c.addView(ui.mono(Fmt.clip(poll.optString("error"), 120), 11, ui.bad), ui.gap(Ui.fill(), 6));
            if (!n.optBoolean("secretReady", true)) c.addView(ui.mono("secret missing", 11, ui.warn), ui.gap(Ui.fill(), 6));
            ui.add(page, c, 10);
        }
    }

    // ---------------------------------------------------------------- delegated runs

    private void delegated(LinearLayout page, Envelope reply, long now) {
        String note = reply != null && reply.ok ? Ui.t("运行中 ", "running ") + reply.result.optInt("running") + " / " + reply.result.optInt("total") : null;
        section(page, Ui.t("委派任务", "Delegated"), note);
        if (failed(page, reply)) return;
        JSONArray tasks = reply.result.optJSONArray("tasks");
        if (tasks == null || tasks.length() == 0) {
            ui.add(page, ui.muted(Ui.t("还没有委派过任务。", "Nothing delegated yet.")), 8);
            return;
        }
        LinearLayout c = ui.card();
        for (int i = 0; i < tasks.length() && i < 12; i++) {
            JSONObject t = tasks.optJSONObject(i);
            if (t == null) continue;
            if (c.getChildCount() > 0) { c.addView(ui.space(12)); c.addView(ui.rule()); c.addView(ui.space(12)); }
            String status = t.optString("status");
            LinearLayout top = ui.row();
            top.addView(ui.oneLine(ui.body(t.optString("title"))), Ui.weight(1));
            top.addView(ui.status(statusWord(status), statusColor(status)));
            c.addView(top);
            long elapsed = status.equals("running") ? now - t.optLong("createdAt") : t.optLong("elapsedMs");
            c.addView(ui.muted(t.optString("nodeLabel", t.optString("nodeId")) + " · " + t.optString("runner") + " · " + Fmt.duration(elapsed)
                    + " · " + Fmt.ago(t.optLong("createdAt"), now, Ui.zh())), ui.gap(Ui.fill(), 4));
            String summary = t.optString("summary", t.optString("error"));
            if (!summary.isEmpty()) c.addView(ui.text(Fmt.clip(summary, 180), 13, ui.text2), ui.gap(Ui.fill(), 6));
        }
        ui.add(page, c, 10);
    }

    private String statusWord(String s) {
        switch (s) {
            case "running": return Ui.t("运行中", "Running");
            case "succeeded": case "completed": case "done": return Ui.t("完成", "Done");
            case "failed": case "start_failed": return Ui.t("失败", "Failed");
            case "cancelled": case "canceled": return Ui.t("已取消", "Cancelled");
            case "timeout": case "timed_out": return Ui.t("超时", "Timed out");
            default: return s;
        }
    }

    private int statusColor(String s) {
        if (s.equals("running")) return ui.accent;
        if (s.equals("succeeded") || s.equals("completed") || s.equals("done")) return ui.good;
        if (s.contains("fail") || s.contains("time")) return ui.bad;
        return ui.text3;
    }

    // ---------------------------------------------------------------- work board

    private void board(LinearLayout page, Envelope reply, long now) {
        section(page, Ui.t("任务板", "Board"), null);
        if (failed(page, reply)) return;
        JSONObject counts = reply.result.optJSONObject("counts");
        LinearLayout tiles = ui.row();
        String[][] kinds = {{"active", Ui.t("进行中", "Active")}, {"waiting_user", Ui.t("等你", "Waiting")}, {"blocked", Ui.t("受阻", "Blocked")}, {"done", Ui.t("完成", "Done")}};
        for (int i = 0; i < kinds.length; i++) {
            LinearLayout tile = ui.card();
            tile.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12));
            int n = counts == null ? 0 : counts.optInt(kinds[i][0]);
            TextView big = ui.text(String.valueOf(n), 24, kinds[i][0].equals("blocked") && n > 0 ? ui.bad : ui.text);
            big.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
            tile.addView(big);
            tile.addView(ui.text(kinds[i][1], 12, ui.text3), ui.gap(Ui.fill(), 4));
            LinearLayout.LayoutParams p = Ui.weight(1);
            if (i > 0) p.leftMargin = ui.dp(8);
            tiles.addView(tile, p);
        }
        ui.add(page, tiles, 10);
        JSONArray items = reply.result.optJSONArray("items");
        LinearLayout c = ui.card();
        int shown = 0;
        for (int i = 0; items != null && i < items.length() && shown < 6; i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null || "done".equals(item.optString("status"))) continue;
            if (shown++ > 0) c.addView(ui.space(10));
            LinearLayout r = ui.row();
            String s = item.optString("status");
            r.addView(ui.dot(s.equals("blocked") ? ui.bad : s.equals("waiting_user") ? ui.warn : ui.good, 6));
            LinearLayout col = ui.column();
            col.addView(ui.oneLine(ui.body(item.optString("title"))));
            String sub = item.optString("nextStep");
            if (!item.optString("delegateRef").isEmpty()) sub = "→ " + item.optString("delegateRef") + (sub.isEmpty() ? "" : " · " + sub);
            if (!sub.isEmpty()) col.addView(ui.oneLine(ui.text(sub, 12, ui.text3)), ui.gap(Ui.fill(), 2));
            LinearLayout.LayoutParams lp = Ui.weight(1);
            lp.leftMargin = ui.dp(10);
            r.addView(col, lp);
            r.addView(ui.text(Fmt.ago(item.optLong("lastProgressAt", item.optLong("updatedAt")), now, Ui.zh()), 11, ui.text3));
            c.addView(r);
        }
        if (shown > 0) ui.add(page, c, 8);
    }

    // ---------------------------------------------------------------- ambient stream

    private void ambient(LinearLayout page, Envelope reply, long now) {
        section(page, Ui.t("感知事件流", "Ambient"), null);
        if (failed(page, reply)) return;
        JSONArray events = reply.result.optJSONArray("events");
        if (events == null || events.length() == 0) {
            ui.add(page, ui.muted(Ui.t("最近没有感知事件（缓冲只在内存中，Broker 重启后清空）。", "No recent events (the buffer is memory-only and empties on a broker restart).")), 8);
            return;
        }
        LinearLayout c = ui.card();
        for (int i = 0; i < events.length() && i < 25; i++) {
            JSONObject e = events.optJSONObject(i);
            if (e == null) continue;
            if (c.getChildCount() > 0) c.addView(ui.space(12));
            String pr = e.optString("priority");
            LinearLayout top = ui.row();
            top.addView(ui.dot(pr.equals("urgent") ? ui.bad : pr.equals("high") ? ui.accent : ui.text3, 6));
            LinearLayout.LayoutParams lp = Ui.weight(1);
            lp.leftMargin = ui.dp(10);
            String who = e.optString("sender");
            if (!e.optString("channel").isEmpty()) who += (who.isEmpty() ? "" : " · ") + e.optString("channel");
            top.addView(ui.oneLine(ui.text(e.optString("source") + (who.isEmpty() ? "" : " · " + who), 12, ui.text3)), lp);
            int repeats = e.optInt("repeats");
            top.addView(ui.text((repeats > 1 ? "×" + repeats + " · " : "") + Fmt.ago(e.optLong("receivedAt", e.optLong("timestamp")), now, Ui.zh()), 11, ui.text3));
            c.addView(top);
            String line = e.optString("title");
            if (!e.optString("summary").isEmpty()) line += (line.isEmpty() ? "" : " — ") + e.optString("summary");
            TextView body = ui.text(Fmt.clip(line, 200), 14, ui.text);
            body.setMaxLines(3);
            c.addView(body, ui.gap(Ui.fill(), 4));
            JSONObject decision = e.optJSONObject("decision");
            if (decision != null) c.addView(ui.mono(decision.optString("action") + (decision.optString("reason").isEmpty() ? "" : " · " + decision.optString("reason")), 10, ui.text3), ui.gap(Ui.fill(), 4));
        }
        ui.add(page, c, 10);
    }

    // ---------------------------------------------------------------- system version (OTA)

    private void system(LinearLayout page, Envelope reply, long now) {
        section(page, Ui.t("系统版本", "System"), null);
        if (failed(page, reply)) return;
        JSONObject s = reply.result;
        LinearLayout c = ui.card();
        JSONObject installed = s.optJSONObject("installed");
        LinearLayout top = ui.row();
        top.addView(ui.heading("HaiPro OS " + (installed == null ? "" : installed.optString("version"))), Ui.weight(1));
        String phase = s.optString("state", "idle");
        top.addView(ui.status(phase, phase.equals("idle") ? ui.good : ui.accent));
        c.addView(top);
        if (installed != null) {
            c.addView(ui.mono("git " + Fmt.shortSha(installed.optString("gitSha")) + " · " + Ui.t("安装于 ", "applied ")
                    + Fmt.ago(installed.optLong("appliedAt"), now, Ui.zh()), 12, ui.text2), ui.gap(Ui.fill(), 6));
        } else {
            c.addView(ui.muted(Ui.t("尚未通过 OTA 安装过版本。", "No version installed through OTA yet.")), ui.gap(Ui.fill(), 6));
        }
        JSONObject last = s.optJSONObject("last");
        if (last != null) {
            String result = last.optString("state", last.optString("status"));
            c.addView(ui.text(Ui.t("上次更新：", "Last update: ") + result + (last.optBoolean("rolledBack") ? Ui.t(" · 已回滚", " · rolled back") : "")
                    + (last.has("gitSha") ? " · " + Fmt.shortSha(last.optString("gitSha")) : ""), 12, ui.text3), ui.gap(Ui.fill(), 4));
        }
        if (!s.optBoolean("configured")) c.addView(ui.text(Ui.t("OTA 未配置信任密钥（ota/config）。", "OTA trust is not configured (ota/config)."), 12, ui.warn), ui.gap(Ui.fill(), 6));

        if (check != null) {
            c.addView(ui.space(12));
            c.addView(ui.rule());
            if (!check.ok) {
                c.addView(ui.mono(check.code, 12, ui.bad), ui.gap(Ui.fill(), 12));
            } else {
                JSONObject r = check.result;
                boolean update = r.optBoolean("hasUpdate");
                c.addView(ui.body(update ? Ui.t("有可用更新 ", "Update available ") + r.optString("version") + " · " + Fmt.shortSha(r.optString("gitSha"))
                        : r.optBoolean("stale") ? Ui.t("发布清单已过期，未提供更新", "The published manifest is stale; no update offered")
                        : Ui.t("已是最新", "Up to date")), ui.gap(Ui.fill(), 12));
                JSONArray comps = r.optJSONArray("components");
                for (int i = 0; comps != null && i < comps.length(); i++) {
                    JSONObject comp = comps.optJSONObject(i);
                    if (comp == null) continue;
                    c.addView(ui.mono((comp.optBoolean("upToDate") ? "✓ " : "↑ ") + comp.optString("component") + " · " + Fmt.bytes(comp.optLong("size")), 11, ui.text3), ui.gap(Ui.fill(), 4));
                }
                if (update) c.addView(ui.text(Ui.t("在 Taku 中说「检查并更新 HaiPro OS」以应用。", "Say \"check and update HaiPro OS\" in Taku to apply."), 12, ui.text3), ui.gap(Ui.fill(), 8));
            }
        }
        LinearLayout actions = ui.row();
        TextView button = ui.button(checking ? Ui.t("正在检查…", "Checking…") : Ui.t("检查更新", "Check for update"), true, v -> runCheck());
        button.setEnabled(!checking);
        actions.addView(button);
        c.addView(actions, ui.gap(Ui.fill(), 14));
        ui.add(page, c, 10);
    }

    private void runCheck() {
        if (checking) return;
        checking = true;
        render();
        Broker.call(this, "ota/check", new JSONObject(), reply -> {
            checking = false;
            check = reply;
            render();
        });
    }

}
