package org.haipro.liveos.floatqa;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

/**
 * Transparent offline HTML5/Canvas WebView container sharing the exact Taku Panel Delivery
 * chrome (24dp white shell, 56dp header with 4-dot mark, title, Pin and direct Close buttons).
 */
final class HtmlCardView extends FrameLayout {
    interface Listener {
        void onReady(double contentHeightDp);
        void onPageLoaded(int turn, String sha256);
        void onNext(String label);
        boolean onPin(String metaJson);
        boolean onUnpin();
        void onInputFocusChanged(boolean focused);
        void onClose();
    }

    private static final String BASE_URL = "https://livefloat.local/";
    private static final String SLOT_PATCH_HEAD =
        "<style id=\"__lf_slot_css\">" +
        "[data-slot]:not([data-slot-state=\"ready\"]):not([data-slot-state=\"missing\"]){" +
        "background:rgba(0,0,0,0.06);animation:__lfSlotPulse 1.15s ease-in-out infinite;}" +
        "img[data-slot]:not([data-slot-state=\"ready\"]):not([data-slot-state=\"missing\"]){" +
        "content:url(\"data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7\");" +
        "object-fit:cover;color:transparent;}" +
        "[data-slot][data-slot-state=\"ready\"]{animation:none;background:transparent;}" +
        "img[data-slot][data-slot-state=\"missing\"]{animation:none;display:none !important;}" +
        "[data-slot][data-slot-state=\"missing\"]:empty{animation:none;display:none !important;}" +
        "input,textarea,[contenteditable]{user-select:text !important;-webkit-user-select:text !important;touch-action:manipulation;}" +
        "@keyframes __lfSlotPulse{0%,100%{opacity:0.5}50%{opacity:0.95}}" +
        "</style>" +
        "<script id=\"__lf_slot_js\">" +
        "(function(){" +
        "if(window.__liveFloatPatchImages)return;" +
        "window.__liveFloatSlotImages=window.__liveFloatSlotImages||{};" +
        "function esc(s){return (window.CSS&&CSS.escape)?CSS.escape(s):String(s).replace(/[\"\\\\]/g,'\\\\$&');}" +
        "function reportHeight(){try{var b=document.body,d=document.documentElement;" +
        "var h=Math.max(b?b.scrollHeight:0,d?d.scrollHeight:0);" +
        "if(h>0&&window.LiveFloat&&window.LiveFloat.ready)window.LiveFloat.ready(Math.ceil(h));}catch(e){}}" +
        "window.__liveFloatPatchImages=function(raw){try{" +
        "var p=typeof raw==='string'?JSON.parse(raw):raw;if(!p)return;" +
        "var imgs=p.images||{};var miss=Array.isArray(p.missing)?p.missing:[];" +
        "Object.keys(imgs).forEach(function(id){" +
        "var uri=imgs[id];if(typeof uri!=='string'||uri.indexOf('data:image/')!==0)return;" +
        "window.__liveFloatSlotImages[id]=uri;" +
        "var nodes=document.querySelectorAll('[data-slot=\"'+esc(id)+'\"]');" +
        "nodes.forEach(function(el){" +
        "if(el.tagName==='IMG'){" +
        "el.style.transition='opacity 220ms ease-out';" +
        "el.style.opacity='0';" +
        "el.onerror=function(){el.setAttribute('data-slot-state','missing');reportHeight();};" +
        "el.onload=function(){requestAnimationFrame(function(){el.style.opacity='1';});};" +
        "el.src=uri;el.setAttribute('data-slot-state','ready');" +
        "if(el.complete&&el.naturalWidth>0){requestAnimationFrame(function(){el.style.opacity='1';});}" +
        "}else{" +
        "el.style.backgroundImage='url(\"'+uri+'\")';" +
        "el.style.backgroundSize='cover';el.style.backgroundPosition='center';" +
        "el.style.backgroundRepeat='no-repeat';" +
        "el.setAttribute('data-slot-state','ready');" +
        "}" +
        "});" +
        "});" +
        "miss.forEach(function(id){" +
        "if(window.__liveFloatSlotImages[id])return;" +
        "var nodes=document.querySelectorAll('[data-slot=\"'+esc(id)+'\"]');" +
        "nodes.forEach(function(el){" +
        "if(el.getAttribute('data-slot-state')!=='ready')el.setAttribute('data-slot-state','missing');" +
        "});" +
        "});" +
        "requestAnimationFrame(reportHeight);setTimeout(reportHeight,260);" +
        "}catch(e){}};" +
        "var __lfMo=null;" +
        "function __lfHydrateNew(){if(!window.__liveFloatSlotImages)return;" +
        "var miss=window.__liveFloatSlotMissing||{};" +
        "var imgs=window.__liveFloatSlotImages;" +
        "if(Object.keys(imgs).length||Object.keys(miss).length){" +
        "document.querySelectorAll('[data-slot]:not([data-slot-state])').forEach(function(el){" +
        "var id=el.getAttribute('data-slot');if(!id)return;" +
        "if(imgs[id]){var o={};o[id]=imgs[id];window.__liveFloatPatchImages({images:o,missing:[]});}" +
        "else if(miss[id]){el.setAttribute('data-slot-state','missing');}" +
        "});}}" +
        "var __origPatch=window.__liveFloatPatchImages;" +
        "window.__liveFloatSlotMissing=window.__liveFloatSlotMissing||{};" +
        "window.__liveFloatPatchImages=function(raw){try{" +
        "var p=typeof raw==='string'?JSON.parse(raw):raw;" +
        "if(p&&Array.isArray(p.missing)){p.missing.forEach(function(k){if(!window.__liveFloatSlotImages[k])window.__liveFloatSlotMissing[k]=true;});}" +
        "}catch(e){}__origPatch(raw);" +
        "if(!__lfMo&&window.MutationObserver&&document.body){" +
        "__lfMo=new MutationObserver(function(){__lfHydrateNew();});" +
        "__lfMo.observe(document.body,{childList:true,subtree:true});}" +
        "};" +
        "function __lfEditable(el){if(!el||el.nodeType!==1)return false;" +
        "if(el.isContentEditable)return true;" +
        "var tag=el.tagName;if(tag==='TEXTAREA')return !el.disabled&&!el.readOnly;" +
        "if(tag==='INPUT'){var t=(el.type||'text').toLowerCase();" +
        "return !el.disabled&&!el.readOnly&&t!=='range'&&t!=='checkbox'&&t!=='radio'&&t!=='button'&&t!=='submit'&&t!=='reset'&&t!=='color'&&t!=='file';}" +
        "return false;}" +
        "var __lfBlurTimer=null;" +
        "document.addEventListener('pointerdown',function(e){" +
        "var t=e.target&&e.target.closest?e.target.closest('input,textarea,[contenteditable]'):e.target;" +
        "if(__lfEditable(t)){" +
        "if(__lfBlurTimer){clearTimeout(__lfBlurTimer);__lfBlurTimer=null;}" +
        "if(window.LiveFloat&&window.LiveFloat.setInputFocus)window.LiveFloat.setInputFocus(true);" +
        "setTimeout(function(){try{if(document.activeElement!==t)t.focus();}catch(_){}},60);" +
        "}else if(window.LiveFloat&&window.LiveFloat.setInputFocus&&__lfEditable(document.activeElement)){" +
        "try{document.activeElement.blur();}catch(_){}" +
        "window.LiveFloat.setInputFocus(false);}" +
        "},true);" +
        "document.addEventListener('focusin',function(e){" +
        "if(__lfEditable(e.target)){" +
        "if(__lfBlurTimer){clearTimeout(__lfBlurTimer);__lfBlurTimer=null;}" +
        "if(window.LiveFloat&&window.LiveFloat.setInputFocus)window.LiveFloat.setInputFocus(true);" +
        "}},true);" +
        "document.addEventListener('focusout',function(){" +
        "if(__lfBlurTimer)clearTimeout(__lfBlurTimer);" +
        "__lfBlurTimer=setTimeout(function(){" +
        "if(!__lfEditable(document.activeElement)&&window.LiveFloat&&window.LiveFloat.setInputFocus){" +
        "window.LiveFloat.setInputFocus(false);}},180);" +
        "},true);" +
        "window.addEventListener('load',function(){" +
        "setTimeout(function(){try{window.dispatchEvent(new Event('resize'));}catch(_){}reportHeight();},60);" +
        "});" +
        "})();</script>";
    private static final int INK = 0xff1b1b1b;
    private static final int BRAND = 0xffff5a1f;
    private static final int FILL_INSET = 0x0f000000;
    private static final int BORDER = 0x14000000;
    private static final int TEXT_MUTED = 0xff595c60;

    private final float density;
    private final Listener listener;
    private final String title;
    private final FrameLayout header;
    private final DotMarkView dots;
    private final SpinnerView spinner;
    private final ProgressRail rail;
    private final PinCircleButton pinButton;
    private final DrawingWebView webView;
    private final TextView placeholder;
    private final FrameLayout updatingOverlay;
    private final TextView updatingLabel;
    private final TextView updatingMeta;
    private boolean pinned;
    private boolean destroyed;
    private int currentTurn;
    private int finalLoadedTurn;
    private String currentSha = "";
    private boolean hasLoaded;
    private boolean pageFinished;
    private boolean streamingPreviewActive;
    private String pendingSlotImagesJson;
    private int pendingSlotImagesTurn;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    HtmlCardView(Context context, String title, boolean initialPinned, String initialIconMatrix, Listener listener) {
        super(context);
        this.density = getResources().getDisplayMetrics().density;
        this.title = title;
        this.pinned = initialPinned;
        this.listener = listener;

        GradientDrawable shell = new GradientDrawable();
        shell.setColor(Color.WHITE);
        shell.setCornerRadius(dp(24));
        shell.setStroke(Math.max(1, Math.round(density)), BORDER);
        setBackground(shell);
        setClipChildren(true);
        setClipToOutline(true);

        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        addView(column, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        // 56dp header matching Float RN Header pixel-for-pixel.
        header = new FrameLayout(context);
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(18), 0, dp(10), 0);
        header.addView(row, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        dots = new DotMarkView(context, density);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(14), dp(14));
        dotLp.setMarginEnd(dp(8));
        row.addView(dots, dotLp);
        setIconMatrix(initialIconMatrix);

        TextView heading = new TextView(context);
        heading.setText(title);
        heading.setTextColor(INK);
        heading.setTextSize(15);
        heading.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        heading.setIncludeFontPadding(false);
        heading.setSingleLine(true);
        heading.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
        titleLp.setMarginEnd(dp(6));
        row.addView(heading, titleLp);

        spinner = new SpinnerView(context, density);
        LinearLayout.LayoutParams spinLp = new LinearLayout.LayoutParams(dp(18), dp(18));
        spinLp.setMarginEnd(dp(6));
        row.addView(spinner, spinLp);

        pinButton = new PinCircleButton(context, density);
        pinButton.setPinned(pinned);
        pinButton.setOnClickListener(v -> togglePin());
        LinearLayout.LayoutParams pinLp = new LinearLayout.LayoutParams(dp(42), dp(48));
        row.addView(pinButton, pinLp);

        CloseCircleButton closeButton = new CloseCircleButton(context, density);
        closeButton.setOnClickListener(v -> listener.onClose());
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(dp(42), dp(48));
        row.addView(closeButton, closeLp);

        View divider = new View(context);
        divider.setBackgroundColor(FILL_INSET);
        LayoutParams divLp = new LayoutParams(LayoutParams.MATCH_PARENT, Math.max(1, Math.round(density)), Gravity.BOTTOM);
        header.addView(divider, divLp);

        rail = new ProgressRail(context, density);
        LayoutParams railLp = new LayoutParams(LayoutParams.MATCH_PARENT, dp(3), Gravity.BOTTOM);
        railLp.setMarginStart(dp(18));
        railLp.setMarginEnd(dp(18));
        header.addView(rail, railLp);

        column.addView(header, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(56)));

        FrameLayout body = new FrameLayout(context);
        body.setBackgroundColor(Color.TRANSPARENT);
        column.addView(body, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));

        placeholder = new TextView(context);
        placeholder.setText("正在生成互动界面…");
        placeholder.setTextColor(TEXT_MUTED);
        placeholder.setTextSize(14);
        placeholder.setGravity(Gravity.CENTER);
        placeholder.setIncludeFontPadding(false);
        body.addView(placeholder, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        webView = new DrawingWebView(context);
        webView.setBackgroundColor(Color.TRANSPARENT);
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setVerticalScrollBarEnabled(true);
        webView.setHorizontalScrollBarEnabled(false);
        webView.setClickable(true);
        webView.setFocusable(true);
        webView.setFocusableInTouchMode(true);
        webView.setAlpha(0f);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setBlockNetworkLoads(true);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(false);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setMediaPlaybackRequiresUserGesture(false);

        webView.addJavascriptInterface(new Bridge(), "LiveFloat");
        webView.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onConsoleMessage(ConsoleMessage consoleMessage) {
                return true;
            }
        });
        webView.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String url = request != null && request.getUrl() != null ? request.getUrl().toString() : "";
                return !url.startsWith(BASE_URL);
            }

            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                String url = request != null && request.getUrl() != null ? request.getUrl().toString() : "";
                if (url.startsWith(BASE_URL) || url.startsWith("data:") || url.startsWith("blob:")) {
                    return null;
                }
                return new WebResourceResponse("text/plain", "utf-8", 403, "Offline",
                        java.util.Collections.emptyMap(), new ByteArrayInputStream(new byte[0]));
            }

            @Override public void onPageFinished(WebView view, String url) {
                if (destroyed || !hasLoaded) return;
                pageFinished = true;
                placeholder.setVisibility(View.GONE);
                if (streamingPreviewActive) {
                    webView.setAlpha(0.92f);
                    view.evaluateJavascript(
                        "(function(){var b=document.body,d=document.documentElement;" +
                        "var h=Math.max(b?b.scrollHeight:0,d?d.scrollHeight:0);" +
                        "return String(Math.ceil(h||0));})()",
                        raw -> {
                            if (destroyed) return;
                            double heightDp = 0;
                            if (raw != null) {
                                String cleaned = raw.replace("\"", "").trim();
                                try { heightDp = Double.parseDouble(cleaned); }
                                catch (NumberFormatException ignored) {}
                            }
                            if (heightDp > 0) listener.onReady(heightDp);
                        });
                    return;
                }
                setLoading(false);
                hideUpdatingOverlay();
                webView.animate().cancel();
                webView.animate().alpha(1f).setDuration(180L).start();
                final int finishedTurn = currentTurn;
                final String finishedSha = currentSha;
                if (pendingSlotImagesJson != null && pendingSlotImagesTurn == finishedTurn) {
                    applySlotImages(pendingSlotImagesJson);
                }
                view.evaluateJavascript(
                    "(function(){var b=document.body,d=document.documentElement;" +
                    "var h=Math.max(b?b.scrollHeight:0,d?d.scrollHeight:0);" +
                    "return String(Math.ceil(h||0));})()",
                    raw -> {
                        if (destroyed) return;
                        double heightDp = 0;
                        if (raw != null) {
                            String cleaned = raw.replace("\"", "").trim();
                            try { heightDp = Double.parseDouble(cleaned); }
                            catch (NumberFormatException ignored) {}
                        }
                        if (heightDp > 0) listener.onReady(heightDp);
                        listener.onPageLoaded(finishedTurn, finishedSha);
                    });
            }
        });

        body.addView(webView, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        // Translucent transitional loading / streaming overlay shown immediately during @taku update_widget.
        updatingOverlay = new FrameLayout(context);
        updatingOverlay.setBackgroundColor(0x99FFFFFF);
        updatingOverlay.setVisibility(View.GONE);
        updatingOverlay.setAlpha(0f);
        updatingOverlay.setClickable(false);
        updatingOverlay.setFocusable(false);

        LinearLayout pill = new LinearLayout(context);
        pill.setOrientation(LinearLayout.VERTICAL);
        pill.setGravity(Gravity.CENTER_HORIZONTAL);
        pill.setPadding(dp(16), dp(10), dp(16), dp(10));
        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setColor(0xF21B1B1B);
        pillBg.setCornerRadius(dp(18));
        pill.setBackground(pillBg);
        pill.setElevation(dp(4));

        updatingLabel = new TextView(context);
        updatingLabel.setText("正在更新卡片…");
        updatingLabel.setTextColor(Color.WHITE);
        updatingLabel.setTextSize(13);
        updatingLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        updatingLabel.setSingleLine(true);
        updatingLabel.setEllipsize(TextUtils.TruncateAt.END);
        pill.addView(updatingLabel, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        updatingMeta = new TextView(context);
        updatingMeta.setText("流式渲染准备中…");
        updatingMeta.setTextColor(0xCCFFFFFF);
        updatingMeta.setTextSize(11);
        updatingMeta.setSingleLine(true);
        LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        metaLp.topMargin = dp(2);
        pill.addView(updatingMeta, metaLp);

        LayoutParams pillLp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        pillLp.bottomMargin = dp(12);
        pillLp.leftMargin = dp(16);
        pillLp.rightMargin = dp(16);
        updatingOverlay.addView(pill, pillLp);
        body.addView(updatingOverlay, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        setLoading(true);
    }

    int getHeaderHeightPx() { return header.getHeight() > 0 ? header.getHeight() : dp(56); }

    int getWebViewTopPx() {
        int[] mine = new int[2];
        int[] child = new int[2];
        getLocationOnScreen(mine);
        webView.getLocationOnScreen(child);
        return child[1] - mine[1];
    }

    int getWebViewHeightPx() { return webView.getHeight(); }

    void setLoading(boolean loading) {
        if (destroyed) return;
        spinner.setActive(loading);
        rail.setActive(loading);
    }

    void setPinned(boolean value) {
        pinned = value;
        pinButton.setPinned(value);
    }

    void setIconMatrix(String rawMatrix) {
        if (destroyed) return;
        String matrix = FloatService.normalizeIconMatrix(rawMatrix);
        dots.setMatrix(matrix);
        int sizePx = dp(matrix != null ? 24 : 14);
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) dots.getLayoutParams();
        if (lp != null && (lp.width != sizePx || lp.height != sizePx)) {
            lp.width = sizePx;
            lp.height = sizePx;
            dots.setLayoutParams(lp);
        }
    }

    WebView getWebView() { return webView; }

    void focusForIme() {
        if (destroyed) return;
        webView.requestFocus();
        webView.requestFocusFromTouch();
    }

    void clearInputFocus() {
        if (destroyed) return;
        try {
            webView.evaluateJavascript("if(document.activeElement&&document.activeElement.blur)document.activeElement.blur();", null);
        } catch (RuntimeException ignored) {}
        webView.clearFocus();
    }

    private void showUpdatingOverlay(String titleText, String subText, boolean translucentScrim) {
        if (destroyed) return;
        updatingLabel.setText(titleText);
        updatingMeta.setText(subText);
        updatingOverlay.setBackgroundColor(translucentScrim ? 0x26FFFFFF : 0x88FFFFFF);
        if (updatingOverlay.getVisibility() != View.VISIBLE) {
            updatingOverlay.setVisibility(View.VISIBLE);
            updatingOverlay.setAlpha(0f);
            updatingOverlay.animate().alpha(1f).setDuration(140L).start();
        } else {
            updatingOverlay.setAlpha(1f);
        }
    }

    private void hideUpdatingOverlay() {
        if (destroyed || updatingOverlay.getVisibility() != View.VISIBLE) return;
        updatingOverlay.animate().cancel();
        updatingOverlay.animate().alpha(0f).setDuration(160L).withEndAction(() -> {
            if (!destroyed) updatingOverlay.setVisibility(View.GONE);
        }).start();
    }

    void applyUpdateStatus(int turn, String statusJson) {
        if (destroyed || statusJson == null || statusJson.isEmpty()) return;
        if (turn < currentTurn || turn <= finalLoadedTurn) return;
        try {
            org.json.JSONObject obj = new org.json.JSONObject(statusJson);
            String state = obj.optString("state", "updating");
            String message = obj.optString("message", "正在更新卡片…");
            int chars = obj.optInt("chars", 0);
            String previewHtml = obj.optString("previewHtml", "");
            if ("error".equals(state) || "idle".equals(state)) {
                streamingPreviewActive = false;
                setLoading(false);
                hideUpdatingOverlay();
                webView.setAlpha(1f);
                return;
            }
            setLoading(true);
            String sub = chars > 0 ? ("已流式生成 " + chars + " 字符 · 马上渲染完成") : "正在理解修改要求…";
            if (!previewHtml.isEmpty()) {
                streamingPreviewActive = true;
                hasLoaded = true;
                showUpdatingOverlay(message, sub, true);
                String html = ensureHtmlHead(previewHtml);
                webView.loadDataWithBaseURL(BASE_URL, html, "text/html", "utf-8", null);
            } else {
                showUpdatingOverlay(message, sub, false);
                if (hasLoaded) webView.setAlpha(0.55f);
            }
        } catch (org.json.JSONException ignored) {}
    }

    void loadHtml(String rawHtml, int turn, String sha256) {
        if (destroyed || rawHtml == null) return;
        streamingPreviewActive = false;
        hasLoaded = true;
        pageFinished = false;
        currentTurn = turn;
        if (turn > finalLoadedTurn) finalLoadedTurn = turn;
        currentSha = sha256 == null ? "" : sha256;
        hideUpdatingOverlay();
        if (pendingSlotImagesTurn != turn) {
            pendingSlotImagesJson = null;
        }
        String html = ensureHtmlHead(rawHtml);
        webView.loadDataWithBaseURL(BASE_URL, html, "text/html", "utf-8", null);
    }

    void patchSlotImages(String json, int turn) {
        if (destroyed || json == null || json.isEmpty()) return;
        pendingSlotImagesJson = json;
        pendingSlotImagesTurn = turn;
        if (pageFinished && currentTurn == turn) {
            applySlotImages(json);
        }
    }

    private void applySlotImages(String json) {
        if (destroyed || json == null) return;
        webView.evaluateJavascript(
            "window.__liveFloatPatchImages&&window.__liveFloatPatchImages(JSON.parse(" +
                org.json.JSONObject.quote(json) + "));",
            null
        );
    }

    void showError(String message) {
        if (destroyed) return;
        setLoading(false);
        placeholder.setText(message);
        placeholder.setVisibility(View.VISIBLE);
    }

    void destroy() {
        if (destroyed) return;
        destroyed = true;
        spinner.setActive(false);
        rail.setActive(false);
        try {
            webView.stopLoading();
            webView.removeJavascriptInterface("LiveFloat");
            webView.loadUrl("about:blank");
            webView.clearHistory();
            webView.destroy();
        } catch (RuntimeException ignored) {}
    }

    private void togglePin() {
        if (destroyed) return;
        if (pinned) {
            if (listener.onUnpin()) setPinned(false);
            return;
        }
        String defaultMeta = "{\"title\":" + org.json.JSONObject.quote(title) +
                ",\"engine\":\"html\",\"texts\":[" + org.json.JSONObject.quote("HTML5 互动工具") + "]}";
        if (listener.onPin(defaultMeta)) setPinned(true);
    }

    private static String ensureHtmlHead(String html) {
        String lower = html.toLowerCase();
        String inject = "";
        if (!lower.contains("name=\"viewport\"") && !lower.contains("name='viewport'")) {
            inject += "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no\">";
        }
        if (!lower.contains("<meta charset")) {
            inject += "<meta charset=\"utf-8\">";
        }
        if (!html.contains("__liveFloatPatchImages")) {
            inject += SLOT_PATCH_HEAD;
        }
        if (inject.isEmpty()) return html;
        int headEnd = lower.indexOf("</head>");
        if (headEnd >= 0) {
            return html.substring(0, headEnd) + inject + html.substring(headEnd);
        }
        int htmlOpen = lower.indexOf("<html");
        if (htmlOpen >= 0) {
            int gt = html.indexOf('>', htmlOpen);
            if (gt >= 0) {
                return html.substring(0, gt + 1) + "<head>" + inject + "</head>" + html.substring(gt + 1);
            }
        }
        return "<!DOCTYPE html><html><head>" + inject +
                "<style>html,body{background:transparent;margin:0;padding:0;}</style></head><body>" +
                html + "</body></html>";
    }

    private int dp(float n) { return Math.round(n * density); }

    private final class Bridge {
        @JavascriptInterface public void ready(double heightDp) {
            if (destroyed || !Double.isFinite(heightDp) || heightDp <= 0) return;
            post(() -> {
                if (!destroyed) listener.onReady(heightDp);
            });
        }

        @JavascriptInterface public void next(String label) {
            if (destroyed) return;
            String clean = label == null ? "" : label.trim();
            if (clean.isEmpty()) return;
            post(() -> {
                if (destroyed) return;
                setLoading(true);
                listener.onNext(clean.length() > 120 ? clean.substring(0, 120) : clean);
            });
        }

        @JavascriptInterface public boolean pin(String metaJson) {
            if (destroyed) return false;
            String safe = (metaJson == null || metaJson.trim().isEmpty()) ? "{}" : metaJson;
            post(() -> {
                if (!destroyed && listener.onPin(safe)) setPinned(true);
            });
            return true;
        }

        @JavascriptInterface public void unpin() {
            if (destroyed) return;
            post(() -> {
                if (!destroyed && listener.onUnpin()) setPinned(false);
            });
        }

        @JavascriptInterface public void setInputFocus(boolean focused) {
            if (destroyed) return;
            post(() -> {
                if (!destroyed) listener.onInputFocusChanged(focused);
            });
        }

        @JavascriptInterface public void close() {
            if (destroyed) return;
            post(() -> {
                if (!destroyed) listener.onClose();
            });
        }
    }

    /** Ensures drawing/dragging gestures inside the WebView are never intercepted by parents. */
    private static final class DrawingWebView extends WebView {
        DrawingWebView(Context context) { super(context); }

        @Override public boolean onTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) {
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            }
            return super.onTouchEvent(event);
        }

        @Override public boolean dispatchTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            }
            return super.dispatchTouchEvent(ev);
        }
    }

    private static final class DotMarkView extends View {
        private final float d;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private String[] rows;

        DotMarkView(Context context, float density) {
            super(context);
            this.d = density;
        }

        void setMatrix(String normalized) {
            String[] next = normalized == null ? null : normalized.split("/");
            if (next != null && next.length != 8) next = null;
            this.rows = next;
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            if (rows != null) {
                float size = Math.min(getWidth(), getHeight());
                if (size <= 0f) size = 24f * d;
                float pitch = size / 8f;
                float r = pitch * 0.36f;
                for (int y = 0; y < 8; y++) {
                    String row = rows[y];
                    for (int x = 0; x < 8; x++) {
                        char ch = row.charAt(x);
                        if (ch == '.') continue;
                        paint.setColor(ch == '*' ? BRAND : INK);
                        canvas.drawCircle((x + 0.5f) * pitch, (y + 0.5f) * pitch, r, paint);
                    }
                }
                return;
            }
            float r = 2.25f * d;
            float cx1 = 3.25f * d, cx2 = 10.75f * d;
            float cy1 = 3.25f * d, cy2 = 10.75f * d;
            paint.setColor(INK);
            canvas.drawCircle(cx1, cy1, r, paint);
            paint.setColor(BRAND);
            canvas.drawCircle(cx2, cy1, r, paint);
            paint.setColor(0x7a1b1b1b);
            canvas.drawCircle(cx1, cy2, r, paint);
            paint.setColor(INK);
            canvas.drawCircle(cx2, cy2, r, paint);
        }
    }

    private static final class PinCircleButton extends View {
        private final float d;
        private final Paint circle = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glyph = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean pinned;

        PinCircleButton(Context context, float density) {
            super(context);
            this.d = density;
            setClickable(true);
            setFocusable(true);
            setContentDescription("固定到桌面");
        }

        void setPinned(boolean value) {
            pinned = value;
            setContentDescription(value ? "已固定到桌面" : "固定到桌面");
            invalidate();
        }

        @Override protected void drawableStateChanged() {
            super.drawableStateChanged();
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            float cx = getWidth() * 0.5f, cy = getHeight() * 0.5f;
            float r = 16 * d;
            int state = canvas.save();
            if (isPressed()) canvas.scale(0.94f, 0.94f, cx, cy);
            circle.setColor(pinned ? BRAND : FILL_INSET);
            canvas.drawCircle(cx, cy, r, circle);
            canvas.rotate(35f, cx, cy);
            glyph.setColor(pinned ? Color.WHITE : INK);
            canvas.drawRoundRect(new RectF(cx - 4.5f * d, cy - 6f * d, cx + 4.5f * d, cy - 4f * d), d, d, glyph);
            canvas.drawRoundRect(new RectF(cx - 2.75f * d, cy - 4.5f * d, cx + 2.75f * d, cy + 1f * d), 0.5f * d, 0.5f * d, glyph);
            canvas.drawRoundRect(new RectF(cx - 0.9f * d, cy + 0.5f * d, cx + 0.9f * d, cy + 5.8f * d), 0.8f * d, 0.8f * d, glyph);
            canvas.restoreToCount(state);
        }
    }

    private static final class CloseCircleButton extends View {
        private final float d;
        private final Paint circle = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint xPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        CloseCircleButton(Context context, float density) {
            super(context);
            this.d = density;
            xPaint.setColor(INK);
            xPaint.setStrokeWidth(1.65f * d);
            xPaint.setStrokeCap(Paint.Cap.ROUND);
            setClickable(true);
            setFocusable(true);
            setContentDescription("关闭浮层");
        }

        @Override protected void drawableStateChanged() {
            super.drawableStateChanged();
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            float cx = getWidth() * 0.5f, cy = getHeight() * 0.5f;
            float r = 16 * d;
            int state = canvas.save();
            if (isPressed()) canvas.scale(0.94f, 0.94f, cx, cy);
            circle.setColor(FILL_INSET);
            canvas.drawCircle(cx, cy, r, circle);
            float arm = 4.6f * d;
            canvas.drawLine(cx - arm, cy - arm, cx + arm, cy + arm, xPaint);
            canvas.drawLine(cx + arm, cy - arm, cx - arm, cy + arm, xPaint);
            canvas.restoreToCount(state);
        }
    }

    private static final class SpinnerView extends View {
        private final float d;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean active;
        private long start;

        SpinnerView(Context context, float density) {
            super(context);
            this.d = density;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeWidth(2f * d);
            setVisibility(INVISIBLE);
        }

        void setActive(boolean value) {
            if (active == value) return;
            active = value;
            start = SystemClock.uptimeMillis();
            setVisibility(value ? VISIBLE : INVISIBLE);
            if (value) postInvalidateOnAnimation();
        }

        @Override protected void onDraw(Canvas canvas) {
            if (!active) return;
            float cx = getWidth() * 0.5f, cy = getHeight() * 0.5f, r = 6.5f * d;
            float angle = ((SystemClock.uptimeMillis() - start) % 900) * 0.4f;
            paint.setColor(0x1f000000);
            canvas.drawCircle(cx, cy, r, paint);
            paint.setColor(BRAND);
            canvas.drawArc(cx - r, cy - r, cx + r, cy + r, angle - 90f, 100f, false, paint);
            postInvalidateOnAnimation();
        }
    }

    private static final class ProgressRail extends View {
        private final float d;
        private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean active;
        private long start;

        ProgressRail(Context context, float density) {
            super(context);
            this.d = density;
            track.setColor(FILL_INSET);
            bar.setColor(BRAND);
            setVisibility(INVISIBLE);
        }

        void setActive(boolean value) {
            if (active == value) return;
            active = value;
            start = SystemClock.uptimeMillis();
            setVisibility(value ? VISIBLE : INVISIBLE);
            if (value) postInvalidateOnAnimation();
        }

        @Override protected void onDraw(Canvas canvas) {
            if (!active) return;
            float w = getWidth(), h = getHeight();
            float r = h * 0.5f;
            canvas.drawRoundRect(0, 0, w, h, r, r, track);
            float phase = ((SystemClock.uptimeMillis() - start) % 1200) / 1200f;
            float seg = w * 0.36f;
            float left = (w + seg) * phase - seg;
            canvas.drawRoundRect(Math.max(0, left), 0, Math.min(w, left + seg), h, r, r, bar);
            postInvalidateOnAnimation();
        }
    }
}
