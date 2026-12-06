package org.haipro.suite;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import org.haipro.suite.core.Envelope;

/**
 * The common frame of every suite app: header on top, one body area below that shows content, a spinner,
 * an error, or the {@link #gate access gate}. Subclasses build their header in {@link #onHeader} and load
 * in {@link #load}; {@link #onResume} reloads, so returning from the permission page picks up a new grant.
 */
public abstract class SuiteActivity extends Activity {
    protected Ui ui;
    protected Ui.Header header;
    protected FrameLayout body;
    private boolean started;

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
        ui.install(root);
    }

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

    /** Shows the right screen for a failed reply: the grant page for PERMISSION_DENIED, else an error with retry. */
    protected void fail(Envelope reply) {
        if (reply.needsGrant()) { show(gate()); return; }
        show(ui.scroll(wrap(ui.message(Ui.explain(reply.code), reply.code, Ui.t("重试", "Retry"), v -> { showLoading(); load(); }))));
    }

    private LinearLayout wrap(View child) {
        LinearLayout l = ui.column();
        l.addView(child, Ui.fill());
        return l;
    }

    /**
     * The access gate. HaiPro data sits behind the {@code taku.root} scope; Taku never grants it on its own,
     * so the owner switches it on for this app in the App Permission Center. Nothing here fakes data meanwhile.
     */
    protected View gate() {
        String app = getApplicationInfo().loadLabel(getPackageManager()).toString();
        LinearLayout page = ui.column();
        LinearLayout card = ui.card();
        card.addView(ui.label(Ui.t("需要授权", "Access needed")));
        card.addView(ui.heading(Ui.t(app + " 需要读取你的 HaiPro 数据", app + " needs your HaiPro data")), ui.gap(Ui.fill(), 10));
        card.addView(ui.muted(Ui.t(
                "数据直接来自本机任务服务，不经过任何服务器。任务服务把 HaiPro 数据放在 taku.root 范围之后：请在 Taku Agent › 应用权限 › "
                        + app + " 中打开「Root 与底层插件执行」，返回后自动刷新。",
                "Everything comes straight from the task service on this phone, never a server. The task service keeps HaiPro data behind "
                        + "the taku.root scope: in Taku Agent › App permissions › " + app
                        + ", switch on Root & native plugin execution; this page refreshes when you come back.")), ui.gap(Ui.fill(), 8));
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
