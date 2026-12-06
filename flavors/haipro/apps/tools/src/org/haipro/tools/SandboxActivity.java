package org.haipro.tools;

import android.annotation.SuppressLint;
import android.util.TypedValue;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.io.ByteArrayInputStream;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.haipro.suite.Broker;
import org.haipro.suite.SuiteActivity;
import org.haipro.suite.Ui;
import org.haipro.suite.core.Envelope;
import org.haipro.suite.core.MiniAppGuard;
import org.json.JSONObject;

/**
 * The HaiPro Tools mini-app sandbox, the same contract as the Taku Agent's {@code MiniAppActivity}: one
 * WebView per opened app with every way out switched off. No network (all loads blocked and answered 403),
 * no cookies, no DOM storage, no file or content access, no geolocation, camera or microphone grants, no
 * new windows, no navigation, and an opaque origin ({@code loadDataWithBaseURL(null, …)}) so nothing is
 * shared between apps. Its one capability is {@code window.haipro.storage}: every page message passes
 * {@link MiniAppGuard#request}, which binds it to this activity's slug, and becomes one
 * {@code miniapps/storage/*} call. The page never sees a credential, thread or account. Not exported.
 */
public final class SandboxActivity extends SuiteActivity {
    static final String EXTRA_SLUG = "org.haipro.tools.extra.SLUG", EXTRA_TITLE = "org.haipro.tools.extra.TITLE";
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private WebView web;
    private String slug = "";

    @Override protected String pageTitle() { return getIntent().getStringExtra(EXTRA_TITLE) == null ? "" : getIntent().getStringExtra(EXTRA_TITLE); }
    @Override protected String pageSubtitle() { return Ui.t("隔离沙箱 · 离线运行", "Sandboxed · offline"); }

    @Override protected void onHeader(Ui.Header h) {
        h.title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        h.action(Ui.t("关闭", "Close"), v -> finish());
    }

    /** A running page keeps its own state; coming back only reloads when no page is open (e.g. after a grant). */
    @Override protected void onReturn() { if (web == null) load(); }

    @Override protected void load() {
        slug = getIntent().getStringExtra(EXTRA_SLUG);
        if (!MiniAppGuard.isSlug(slug)) { finish(); return; }
        if (web != null) { web.destroy(); web = null; }
        showLoading();
        Broker.call(this, "miniapps/read", Broker.args("slug", slug), reply -> {
            if (!reply.ok) { fail(reply); return; }
            String html = reply.result.optString("html", null);
            if (html == null) { fail(Envelope.failure("MINIAPP_READ_INVALID")); return; }
            JSONObject app = reply.result.optJSONObject("app");
            if (app != null) header.subtitle.setText("v" + reply.result.optInt("version") + " · " + Ui.t("隔离沙箱 · 离线运行", "sandboxed · offline"));
            open(MiniAppGuard.wrap(html));
        });
    }

    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    private void open(String document) {
        WebView view = new WebView(this);
        WebSettings s = view.getSettings();
        s.setJavaScriptEnabled(true);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setDomStorageEnabled(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setBlockNetworkLoads(true);
        s.setBlockNetworkImage(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setGeolocationEnabled(false);
        s.setSupportMultipleWindows(false);
        s.setMediaPlaybackRequiresUserGesture(true);
        CookieManager.getInstance().setAcceptCookie(false);
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, false);
        view.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) { return true; }
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest request) {
                String scheme = request.getUrl().getScheme();
                if ("data".equals(scheme) || "blob".equals(scheme)) return null;
                return new WebResourceResponse("text/plain", "utf-8", 403, "Blocked", Map.of(), new ByteArrayInputStream(new byte[0]));
            }
        });
        view.setWebChromeClient(new WebChromeClient() {
            @Override public void onPermissionRequest(PermissionRequest request) { request.deny(); }
        });
        view.setBackgroundColor(ui.bg);
        view.setOverScrollMode(View.OVER_SCROLL_NEVER);
        view.addJavascriptInterface(new Bridge(), "__haiproNative");
        web = view;
        show(view);
        view.loadDataWithBaseURL(null, document, "text/html", "utf-8", null);
    }

    /** The page's only handle. Every message is validated and bound to {@link #slug} before it leaves. */
    private final class Bridge {
        @JavascriptInterface
        public void postMessage(String message) {
            long id = MiniAppGuard.id(message);
            if (id <= 0) return;
            String bound = slug;
            worker.execute(() -> {
                String reply;
                try {
                    MiniAppGuard.Call call = MiniAppGuard.request(bound, message);
                    reply = MiniAppGuard.reply(id, Broker.call(getApplicationContext(), call.method, call.args));
                } catch (MiniAppGuard.Refused refused) {
                    reply = MiniAppGuard.failure(id, refused.code);
                }
                String script = "window.__haiproBridgeReply(" + JSONObject.quote(reply) + ")";
                runOnUiThread(() -> { if (web != null) web.evaluateJavascript(script, null); });
            });
        }
    }

    @Override protected void onDestroy() {
        worker.shutdownNow();
        if (web != null) {
            web.removeJavascriptInterface("__haiproNative");
            web.clearHistory();
            web.clearCache(true);
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
