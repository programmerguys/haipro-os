package org.haipro.suite;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import java.util.ArrayDeque;
import org.haipro.suite.core.Envelope;

/**
 * The common frame of every suite app: header on top, one body area below that shows content, a spinner,
 * an error, or the {@link #gate access gate}. Subclasses build their header in {@link #onHeader} and load
 * in {@link #load}; {@link #onResume} reloads, so returning from the permission page picks up a new grant.
 * An app may add a bottom bar ({@link #footer}) and push full-screen pages over the frame ({@link #push});
 * system back (predictive back on SDK 36) pops them.
 */
public abstract class SuiteActivity extends Activity {
    protected Ui ui;
    protected Ui.Header header;
    protected FrameLayout body;
    private FrameLayout stage;
    private final ArrayDeque<View> pages = new ArrayDeque<>();
    private final OnBackInvokedCallback back = this::pop;
    private boolean started, backRegistered;

    protected abstract String pageTitle();
    protected abstract String pageSubtitle();
    protected abstract void onHeader(Ui.Header header);
    /** Fetch and render; called on first resume and on every later resume. */
    protected abstract void load();

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        ui = Ui.of(this);
        LinearLayout root = ui.column();
        header = ui.header(pageTitle(), pageSubtitle());
        onHeader(header);
        root.addView(header.view, Ui.fill());
        body = new FrameLayout(this);
        root.addView(body, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        View bar = footer();
        if (bar != null) root.addView(bar, Ui.fill());
        stage = new FrameLayout(this);
        stage.addView(root, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        ui.install(stage);
    }

    /** An optional bar under the body (a tab bar); null by default. Built once, after {@link #onHeader}. */
    protected View footer() { return null; }

    /** Shows a full-screen page over the frame (a detail view); back or {@link #pop} returns. */
    protected void push(View page) {
        page.setBackgroundColor(ui.bg);
        page.setClickable(true); // nothing underneath takes a tap meant for the page
        stage.addView(page, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        pages.push(page);
        if (!backRegistered) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back);
            backRegistered = true;
        }
    }

    /** Replaces the top page (after an edit), or pushes when none is shown. */
    protected void replaceTop(View page) {
        if (!pages.isEmpty()) stage.removeView(pages.pop());
        push(page);
    }

    /** Removes the top page; true when there was one. */
    protected boolean pop() {
        if (pages.isEmpty()) return false;
        android.view.inputmethod.InputMethodManager ime = getSystemService(android.view.inputmethod.InputMethodManager.class);
        if (ime != null) ime.hideSoftInputFromWindow(stage.getWindowToken(), 0); // a closed form leaves no keyboard behind
        stage.removeView(pages.pop());
        if (pages.isEmpty() && backRegistered) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(back);
            backRegistered = false;
        }
        onPagesChanged();
        return true;
    }

    protected boolean hasPage() { return !pages.isEmpty(); }

    /** Called after a page was popped, so the screen underneath can refresh what the page changed. */
    protected void onPagesChanged() {}

    @Override protected void onResume() {
        super.onResume();
        if (started) onReturn(); else { started = true; load(); }
    }

    /** A later resume; reloads by default. */
    protected void onReturn() { load(); }

    protected void show(View view) {
        body.removeAllViews();
        body.addView(view, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
    }

    protected void showLoading() { show(ui.spinner()); }

    /**
     * Shows the right screen for a failed reply: the grant page for PERMISSION_DENIED, else a diagnosis
     * (what failed, what to check, the raw code) with retry. Never a silent empty list.
     */
    protected void fail(Envelope reply) {
        if (reply.needsGrant()) { show(gate(reply)); return; }
        LinearLayout page = ui.column();
        LinearLayout card = ui.card();
        card.addView(ui.label(Ui.t("连接诊断", "Connection check")));
        card.addView(ui.heading(Ui.explain(reply.code)), ui.gap(Ui.fill(), 10));
        card.addView(ui.muted(Ui.hint(reply.code)), ui.gap(Ui.fill(), 8));
        card.addView(ui.mono(reply.code, 12, ui.text3), ui.gap(Ui.fill(), 12));
        card.addView(ui.button(Ui.t("重试", "Retry"), true, v -> { showLoading(); load(); }), ui.gap(Ui.wrap(), 16));
        page.addView(card, Ui.fill());
        show(ui.scroll(page));
    }

    /**
     * The access gate. HaiPro data sits behind the {@code taku.root} scope; Taku never grants it on its own,
     * so the owner switches it on for this app in the App Permission Center. Nothing here fakes data meanwhile.
     */
    protected View gate(Envelope reply) {
        String app = getApplicationInfo().loadLabel(getPackageManager()).toString();
        LinearLayout page = ui.column();
        LinearLayout card = ui.card();
        card.addView(ui.label(Ui.t("需要授权", "Access needed")));
        card.addView(ui.heading(Ui.t(app + " 需要读取你的 HaiPro 数据", app + " needs your HaiPro data")), ui.gap(Ui.fill(), 10));
        card.addView(ui.muted(Ui.t(
                "数据直接来自本机任务服务，不经过任何服务器。任务服务把名片、事实和个人档案放在 taku.root 范围之后，授权之前不会显示任何内容。",
                "Everything comes straight from the task service on this phone, never a server. Cards, facts and your profile sit behind "
                        + "the taku.root scope; nothing shows until it is granted.")), ui.gap(Ui.fill(), 8));
        // The provider says why (Block mode, not granted, switched off); older Assistants say nothing, so list every step.
        String reason = reply == null ? "" : reply.reason;
        card.addView(ui.label(Ui.t("诊断", "Diagnosis")), ui.gap(Ui.fill(), 18));
        card.addView(ui.body(Ui.denial(reason)), ui.gap(Ui.fill(), 6));
        card.addView(ui.label(Ui.t("怎么打开", "How to turn it on")), ui.gap(Ui.fill(), 18));
        String[] steps = "BLOCKED".equals(reason) || reason.isEmpty()
                ? new String[]{Ui.t("点下面「打开应用权限」，进入 Taku Agent › 应用权限", "Tap Open App permissions below (Taku Agent › App permissions)"),
                        Ui.t("页面顶部若显示「第三方应用当前全部被禁止」，点「切换到手动授权」（禁止模式下单个应用的授权不生效）",
                                "If the top says third-party apps are blocked, tap Allow manual approval (in Block mode a per-app grant does nothing)"),
                        Ui.t("在列表里找到「" + app + "」，打开「Root 与底层插件执行」并确认", "Find " + app + " and switch on Root & native plugin execution, then confirm"),
                        Ui.t("返回这里，页面会自动刷新", "Come back here; this page refreshes by itself")}
                : new String[]{Ui.t("点下面「打开应用权限」，进入 Taku Agent › 应用权限", "Tap Open App permissions below (Taku Agent › App permissions)"),
                        Ui.t("在列表里找到「" + app + "」，打开「Root 与底层插件执行」并确认", "Find " + app + " and switch on Root & native plugin execution, then confirm"),
                        Ui.t("返回这里，页面会自动刷新", "Come back here; this page refreshes by itself")};
        for (int i = 0; i < steps.length; i++) {
            LinearLayout row = ui.row();
            row.setGravity(android.view.Gravity.TOP);
            row.addView(ui.mono((i + 1) + "", 13, ui.text3), new LinearLayout.LayoutParams(ui.dp(20), LinearLayout.LayoutParams.WRAP_CONTENT));
            row.addView(ui.text(steps[i], 14, ui.text), Ui.weight(1));
            card.addView(row, ui.gap(Ui.fill(), 10));
        }
        card.addView(ui.text(Ui.t("授权绑定这款应用的签名证书；用另一把密钥重新安装后需要再授权一次。",
                "The grant is tied to this app's signing certificate; reinstalling with another key needs it again."), 12, ui.text3), ui.gap(Ui.fill(), 14));
        LinearLayout actions = ui.row();
        actions.addView(ui.button(Ui.t("打开应用权限", "Open App permissions"), true, v -> {
            if (!Taku.openAppPermissions(this)) ui.toast(Ui.t("未找到 Taku Agent", "Taku Agent is not installed"));
        }));
        LinearLayout.LayoutParams p = Ui.wrap();
        p.leftMargin = ui.dp(8);
        actions.addView(ui.button(Ui.t("重试", "Retry"), false, v -> { showLoading(); load(); }), p);
        card.addView(actions, ui.gap(Ui.fill(), 16));
        page.addView(card, Ui.fill());
        return ui.scroll(page);
    }
}
