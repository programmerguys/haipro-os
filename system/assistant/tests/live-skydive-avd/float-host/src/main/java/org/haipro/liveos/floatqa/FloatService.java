package org.haipro.liveos.floatqa;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.Rect;
import android.graphics.Insets;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowManager.LayoutParams;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.Toast;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import com.facebook.react.bridge.JSBundleLoader;
import com.facebook.react.bridge.JSBundleLoaderDelegate;
import com.facebook.react.interfaces.TaskInterface;
import com.facebook.react.runtime.ReactHostImpl;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import com.facebook.react.ReactHost;
import com.facebook.react.interfaces.fabric.ReactSurface;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** One foreground QA session, without a background Activity or a full-screen touch shield. */
public final class FloatService extends Service {
    private static final long SESSION_MS = 30 * 60_000L, LOAD_MS = 15_000;
    private static final int TYPE = LayoutParams.TYPE_APPLICATION_OVERLAY;
    private static final int FLAGS = LayoutParams.FLAG_NOT_FOCUSABLE | LayoutParams.FLAG_NOT_TOUCH_MODAL |
            LayoutParams.FLAG_HARDWARE_ACCELERATED | LayoutParams.FLAG_LAYOUT_IN_SCREEN;
    private static final int FLAGS_FOCUSED = LayoutParams.FLAG_NOT_TOUCH_MODAL | LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH |
            LayoutParams.FLAG_HARDWARE_ACCELERATED | LayoutParams.FLAG_LAYOUT_IN_SCREEN;
    private boolean panelInputFocused;
    private String pendingUpdateStatusJson;
    private int pendingUpdateStatusSlot = -1;
    private int pendingUpdateStatusTurn;
    private final Handler main = new Handler(Looper.getMainLooper());
    private FloatApp app;
    private Context display;
    private WindowManager windows;
    private KeyguardManager lock;
    private ReactHost host;
    private ReactSurface surface;
    private FrameLayout root;
    private LayoutParams panel;
    private PhaseView phase;
    private volatile boolean expanded = true;
    private ValueAnimator transition;
    private final List<ButtonPlacement.Box> targets = new ArrayList<>();
    private final List<TriggerButton> buttons = new ArrayList<>();
    private final List<JSONObject> widgetMeta = new ArrayList<>();
    private final ExecutorService pinIo = Executors.newSingleThreadExecutor();
    private static final Uri PINNED_PANELS_URI = Uri.parse("content://org.agentos.agent.pinned-panels");
    private boolean multiple;
    private boolean interactiveTurns;
    private boolean pendingEntryReady;
    private boolean autoOpenFirst;
    private final java.util.ArrayDeque<String> selections = new java.util.ArrayDeque<>();

    private volatile int selection = -1;
    private volatile int placementVersion;
    private volatile int viewportDp;
    private int panelTop;
    private int panelSlot = -1;
    private View cover;
    private HtmlCardView htmlCard;
    private int htmlSlot = -1;
    private int htmlTurn;
    private String htmlSha = "";
    private String pendingHtml;
    private int pendingHtmlSlot = -1;
    private int pendingHtmlTurn;
    private String pendingHtmlSha = "";
    private final String[] slotImagesJson = new String[4];
    private final int[] slotImagesTurn = new int[4];
    private static final java.util.regex.Pattern SLOT_ID_PATTERN =
            java.util.regex.Pattern.compile("^[A-Za-z0-9_-]{1,32}$");
    private static final java.util.regex.Pattern DATA_IMAGE_PATTERN =
            java.util.regex.Pattern.compile("^data:image/(?:jpeg|jpg|png|webp);base64,[A-Za-z0-9+/=]+$");
    private static final int MAX_SLOT_IMAGE_URI_LEN = 256 * 1024;
    private static final int MAX_SLOT_IMAGE_ENTRIES = 8;
    private long opened;
    private TaskInterface<Boolean> splitLoad;
    private String lastPhase = "";
    private volatile String digest = "";
    private long expires, loadingUntil, layoutVersion;
    volatile long revision;
    private volatile boolean stopped;
    private boolean registered;
    private volatile FastLane fast;
    private int openedMask;
    private long program;
    private long measuredProgram = -1;
    private int measuredSlot = -1;
    private String pendingTree;
    private long pendingBatch;


    private final BroadcastReceiver screenOff = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) { shutdown("SCREEN_OFF"); }
    };

    @Override public IBinder onBind(Intent intent) { return null; }
    @Override public void onCreate() {
        super.onCreate();
        app = (FloatApp)getApplication();
        app.current = this;
        expires = SystemClock.elapsedRealtime() + SESSION_MS;
        NotificationManager notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel("float", "短时悬浮实验",
                NotificationManager.IMPORTANCE_LOW));
        startForeground(1, new Notification.Builder(this, "float")
            .setContentTitle("LiveOS · 悬浮工具").setContentText("点击胶囊打开可交互卡片")
            .setSmallIcon(android.R.drawable.ic_dialog_info).setOngoing(true).build());
        clear("fast-socket", "generation-mode", "selections.json", "layer.json", "buttons.json", "selection.json", "first-open.json",
              "trigger", "button.json", "open.json", "split.js", "split-ready", "active-split.js",
              "error", "closed", "stop", "mic", "ready", "armed", "visible", "tree.json",
              "tree-time.json", "frame.json", "ready-frame.json", "touch.json", "active.js", "index.android.bundle");
        lock = getSystemService(KeyguardManager.class);
        display = createDisplayContext(getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY))
                .createWindowContext(TYPE, null);
        windows = display.getSystemService(WindowManager.class);
        IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenOff, filter, RECEIVER_NOT_EXPORTED);
        else registerReceiver(screenOff, filter);
        registered = true;
        if (!Settings.canDrawOverlays(this) || lock.isKeyguardLocked()) {
            shutdown("UNAVAILABLE");
            return;
        }
        android.os.ParcelFileDescriptor peerFd = app.pendingPeerSocket.getAndSet(null);
        if (peerFd != null) {
            app.file("fast-enable").delete();
            try { fast = new FastLane(app, this, peerFd); }
            catch (IOException e) {
                try { peerFd.close(); } catch (IOException ignored) {}
                app.write("error", "FAST_SETUP");
                shutdown("FAST_SETUP");
                return;
            }
        } else if (app.file("fast-enable").delete()) {
            try { fast = new FastLane(app, this); }
            catch (IOException e) {
                app.write("error", "FAST_SETUP");
                shutdown("FAST_SETUP");
                return;
            }
        }
        app.write("armed", "{" + clock() + "}");
        main.post(poll);
    }

    String fastSocketName() {
        FastLane lane = fast;
        return (!stopped && lane != null) ? lane.socketName() : null;
    }

    void pokePoll() {
        main.post(() -> {
            if (stopped) return;
            main.removeCallbacks(poll);
            poll.run();
        });
    }

    void requestStop() {
        main.post(() -> {
            if (!stopped) shutdown("STOP");
        });
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        return START_NOT_STICKY;
    }
    @Override public void onTimeout(int startId) { shutdown("TIMEOUT"); }
    @Override public void onTimeout(int startId, int type) { shutdown("TIMEOUT"); }
    @Override public void onDestroy() {
        shutdown("DESTROYED");
        super.onDestroy();
    }

    private void clear(String... names) {
        for (String name : names) app.file(name).delete();
    }

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (stopped) return;
            long now = SystemClock.elapsedRealtime();
            if (now >= expires) { shutdown("TIMEOUT"); return; }
            if (app.file("stop").exists()) { shutdown("STOP"); return; }
            if (lock.isKeyguardLocked() || !Settings.canDrawOverlays(FloatService.this)) {
                shutdown("UNAVAILABLE");
                return;
            }
            if (loadingUntil > 0 && now >= loadingUntil) { fail("LOAD_TIMEOUT"); return; }
            try {
                phase(app.file("mic").exists() ? app.readSmall("mic") : "");
                if (app.file("trigger").isFile()) {
                    trigger();
                    if (stopped) return;
                }
                if (splitLoad != null && splitLoad.isCompleted()) {
                    if (splitLoad.isFaulted() || !Boolean.TRUE.equals(splitLoad.getResult())) {
                        fail("SPLIT_LOAD");
                        return;
                    }
                    splitLoad = null;
                }
                // A group can preload its empty RN shell. Module installs never
                // select a tool or make the hidden panel touchable.
                if ((multiple || buttons.isEmpty() || root != null) && loadingUntil == 0 && splitLoad == null) {
                    if ((fast == null || surface == null) && app.file("ready").isFile()) stage(false);
                    else if (fast == null && surface != null && app.file("split-ready").isFile()) stage(true);
                }
            } catch (Exception e) {
                fail("WINDOW_" + e.getClass().getSimpleName());
                return;
            }
            main.postDelayed(this, 40);
        }
    };

    private int dp(double value) {
        return (int)Math.round(value * display.getResources().getDisplayMetrics().density);
    }

    private void phase(String value) {
        if (value.equals(lastPhase)) return;
        lastPhase = value;
        String label = switch (value) {
            case "listening" -> "Skydive · 在听";
            case "thinking" -> "正在理解";
            case "writing" -> "DeepSeek · 编写中";
            case "loading" -> "正在显示";
            default -> "";
        };
        if (label.isEmpty()) {
            remove(phase);
            phase = null;
            return;
        }
        if (phase == null) phase = new PhaseView(display);
        LayoutParams p = new LayoutParams(phase.setLabel(label), dp(32), TYPE,
            FLAGS | LayoutParams.FLAG_NOT_TOUCHABLE, PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        p.y = dp(5);
        p.setFitInsetsTypes(WindowInsets.Type.statusBars() | WindowInsets.Type.displayCutout());
        p.alpha = 0.79f;
        p.setTitle("LiveFloatPhase");
        if (phase.isAttachedToWindow()) windows.updateViewLayout(phase, p);
        else windows.addView(phase, p);
    }

    private void trigger() {
        if (!buttons.isEmpty() || root != null) {
            clear("trigger");
            return;
        }
        try {
            if (app.file("trigger").length() > 16384) throw new IOException("SIZE");
            String json = new String(Files.readAllBytes(app.file("trigger").toPath()), StandardCharsets.UTF_8);
            JSONObject spec = new JSONObject(json);
            multiple = spec.has("widgets");
            if (multiple && !app.write("generation-mode", GenerationSettings.read(display))) {
                throw new IOException("GENERATION_MODE");
            }
            JSONArray items = multiple ? spec.getJSONArray("widgets") : new JSONArray().put(spec);
            if (items.length() < 1 || items.length() > 4) throw new JSONException("COUNT");
            widgetMeta.clear();
            autoOpenFirst = false;
            pendingHtml = null;
            pendingHtmlSlot = -1;
            pendingHtmlTurn = 0;
            pendingHtmlSha = "";
            pendingUpdateStatusJson = null;
            pendingUpdateStatusSlot = -1;
            pendingUpdateStatusTurn = 0;
            java.util.Arrays.fill(slotImagesJson, null);
            java.util.Arrays.fill(slotImagesTurn, 0);
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.getJSONObject(i);
                if (i == 0 && item.optBoolean("autoOpen", false)) {
                    autoOpenFirst = true;
                }
                TriggerButton candidate = new TriggerButton(display, item, multiple);
                candidate.setOnClickListener(v -> open(candidate));
                buttons.add(candidate);
                JSONObject meta = new JSONObject();
                meta.put("id", item.optString("id", ""));
                meta.put("sessionId", item.optString("sessionId", ""));
                meta.put("label", candidate.label);
                meta.put("request", item.optString("request", ""));
                meta.put("actionViews", item.optBoolean("actionViews", true));
                meta.put("engine", "html".equals(item.optString("engine", "rn")) ? "html" : "rn");
                meta.put("pinned", item.optBoolean("pinned", false));
                String iconMatrix = normalizeIconMatrix(item.optString("iconMatrix", ""));
                if (iconMatrix != null) meta.put("iconMatrix", iconMatrix);
                widgetMeta.add(meta);
            }
            clear("error");
            placeButtons();
            anchorPanel(0);
            showButtons();
        } catch (JSONException | IOException | IllegalArgumentException e) {
            app.write("error", "REJECTED_TRIGGER");
            shutdown("REJECTED_TRIGGER");
        } finally {
            clear("trigger");
        }
    }

    private void showButtons() {
        expanded = true;
        for (TriggerButton button : buttons) {
            button.setVisibility(View.VISIBLE);
            button.setEnabled(false);
        }
        transition = ValueAnimator.ofFloat(0f, 1f);
        transition.setDuration(buttons.isEmpty() ? 0 : 180);
        transition.setInterpolator(new android.view.animation.DecelerateInterpolator());
        transition.addUpdateListener(a -> {
            if (stopped) return;
            float progress = (float)a.getAnimatedValue();
            for (int i = 0; i < buttons.size(); i++) {
                TriggerButton b = buttons.get(i);
                ButtonPlacement.Box to = targets.get(i);
                LayoutParams w = (LayoutParams)b.getLayoutParams();
                w.x = to.x();
                w.y = to.y();
                w.alpha = progress;
                w.flags = FLAGS | LayoutParams.FLAG_NOT_TOUCHABLE;
                if (b.isAttachedToWindow()) windows.updateViewLayout(b, w);
            }
        });
        transition.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                transition = null;
                if (stopped) return;
                for (TriggerButton b : buttons) {
                    b.setVisibility(View.VISIBLE);
                    b.setEnabled(true);
                    LayoutParams w = (LayoutParams)b.getLayoutParams();
                    w.alpha = 1f;
                    w.flags = FLAGS;
                    if (b.isAttachedToWindow()) windows.updateViewLayout(b, w);
                }
                if (!buttons.isEmpty()) scheduleButtonReceipt();
                if (autoOpenFirst && !buttons.isEmpty() && root == null) {
                    autoOpenFirst = false;
                    TriggerButton first = buttons.get(0);
                    main.post(() -> {
                        if (!stopped && root == null && expanded && buttons.contains(first)) {
                            open(first);
                        }
                    });
                }
            }
        });
        transition.start();
    }

    private void placeButtons() {
        if (buttons.isEmpty()) return;
        android.view.WindowMetrics metrics = windows.getMaximumWindowMetrics();
        Rect screen = metrics.getBounds();
        Insets safe = metrics.getWindowInsets().getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        int left = safe.left + dp(12), right = screen.width() - safe.right - dp(12);
        int top = safe.top + dp(8), gap = dp(6), h = dp(48);
        int bottom = screen.height() - safe.bottom - dp(8);
        int columns = Math.min(buttons.size(), 2);
        int cellWidth = (right - left - (columns - 1) * gap) / columns;
        ButtonPlacement placement = new ButtonPlacement(left, top, right, bottom, gap);
        ButtonPlacement.Box[] boxes = new ButtonPlacement.Box[buttons.size()];
        boolean packed = false;
        for (int i = 0; i < buttons.size(); i++) {
            TriggerButton candidate = buttons.get(i);
            candidate.measure(View.MeasureSpec.makeMeasureSpec(cellWidth, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
            int w = candidate.getMeasuredWidth();
            boxes[i] = placement.place(Math.round(candidate.centerX * screen.width() - w * .5f),
                    Math.round(candidate.centerY * screen.height() - h * .5f), w, h);
            packed |= boxes[i] == null;
        }
        targets.clear();
        // Only a very crowded viewport needs the guaranteed two-column packing.
        for (int i = 0; i < buttons.size(); i++) {
            TriggerButton candidate = buttons.get(i);
            int w = candidate.getMeasuredWidth();
            LayoutParams p = new LayoutParams(w, h, TYPE, FLAGS, PixelFormat.TRANSLUCENT);
            p.gravity = Gravity.TOP | Gravity.LEFT;
            p.setFitInsetsTypes(0);
            p.x = packed ? left + (i % columns) * (cellWidth + gap) : boxes[i].x();
            p.y = packed ? top + (i / columns) * (h + gap) : boxes[i].y();
            targets.add(new ButtonPlacement.Box(p.x, p.y, w, h));
            p.setTitle(multiple ? "LiveFloatTrigger-" + i : "LiveFloatTrigger");
            p.alpha = 0;
            p.flags |= LayoutParams.FLAG_NOT_TOUCHABLE;
            windows.addView(candidate, p);
        }
    }

    private void anchorPanel(int index) {
        if (panelSlot == index) return;
        var metrics = windows.getMaximumWindowMetrics();
        Insets safe = metrics.getWindowInsets().getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        int top = safe.top + dp(8);
        int bottom = metrics.getBounds().height() - safe.bottom - dp(8);
        float density = display.getResources().getDisplayMetrics().density;
        int safeHeightDp = Math.max(240, Math.round((bottom - top) / density));
        int limitDp = Math.min(500, Math.max(360, (int)Math.round(safeHeightDp * 0.68)));
        PanelPlacement placement = PanelPlacement.choose(
            top, bottom, dp(6), dp(limitDp), dp(128), targets, index);
        panelTop = placement.top();
        viewportDp = Math.min(limitDp, Math.round(placement.height() / density));
        if (dp(viewportDp) > placement.height()) viewportDp--;
        panelSlot = index;
        if (panel != null) {
            panel.y = panelTop;
            panel.height = Math.min(panel.height, dp(viewportDp));
        }
    }

    private void scheduleButtonReceipt() {
        int version = ++placementVersion;
        TriggerButton first = buttons.get(0);
        first.postOnAnimation(() -> first.postOnAnimation(() -> buttonReceipt(version)));
    }

    private void buttonReceipt(int version) {
        if (stopped || transition != null || !expanded || version != placementVersion || buttons.isEmpty()) return;
        StringJoiner rows = new StringJoiner(",", "[", "]");
        int[] xy = new int[2];
        for (int i = 0; i < buttons.size(); i++) {
            TriggerButton candidate = buttons.get(i);
            if (!candidate.isAttachedToWindow()) return;
            candidate.getLocationOnScreen(xy);
            String row = "{" + clock() + ",\"x\":" + xy[0] + ",\"y\":" + xy[1] +
                    ",\"w\":" + candidate.getWidth() + ",\"h\":" + candidate.getHeight() +
                    (multiple ? ",\"index\":" + i : "") + ",\"label\":" + JSONObject.quote(candidate.label) + "}";
            if (!multiple) app.write("button.json", row);
            rows.add(row);
        }
        if (multiple) {
            String snapshot = rows.toString();
            evidence(() -> {
                if (expanded && !stopped && placementVersion == version) app.write("buttons.json", snapshot);
            });
        }
    }

    private boolean isHtmlSlot(int index) {
        return index >= 0 && index < widgetMeta.size() &&
                "html".equals(widgetMeta.get(index).optString("engine", "rn"));
    }

    private void select(int index, float x, float y) {
        String clicked = clock();
        expires = SystemClock.elapsedRealtime() + SESSION_MS;
        selection = index;
        for (int i = 0; i < buttons.size(); i++) {
            TriggerButton button = buttons.get(i);
            button.highlight(i == index);
            button.setWaiting((interactiveTurns || isHtmlSlot(i)) && i == index && (openedMask & (1 << i)) == 0);
        }
        String event = "{" + clicked + ",\"index\":" + index + ",\"x\":" + x + ",\"y\":" + y + "}";
        if (index >= 0) openedMask |= 1 << index;
        if (fast != null) {
            if (measuredSlot != index) {
                pendingTree = null;
                measuredProgram = -1;
            }
            fast.send("selection", event.substring(1, event.length()-1));
            if (host != null) {
                var context = host.getCurrentReactContext();
                if (context != null && context.hasActiveReactInstance()) {
                    context.emitDeviceEvent("LiveFloatSelection", index);
                }
            }
        }
        if (selections.size() >= 128) selections.removeFirst();
        selections.addLast(event);
        String journal = "[" + String.join(",", selections) + "]";
        evidence(() -> {
            app.write("selection.json", event);
            app.write("selections.json", journal);
            if (index >= 0) {
                if (!app.file("first-open.json").exists()) app.write("first-open.json", event);
                app.write("open.json", event);
            }
        });
    }

    private void open(TriggerButton source) {
        if (transition != null || !expanded) return;
        int index = buttons.indexOf(source);
        if (stopped || index < 0) return;
        // Re-selecting the open slot would cancel its active model turn.
        if ((interactiveTurns || isHtmlSlot(index)) && selection == index) return;
        int[] xy = new int[2];
        source.getLocationOnScreen(xy);
        float x = Float.isFinite(source.tapX) ? source.tapX : xy[0] + source.getWidth() * .5f;
        float y = Float.isFinite(source.tapY) ? source.tapY : xy[1] + source.getHeight() * .5f;
        if (!multiple && root != null) return;
        // Establish the viewport before notifying JS, even for a prewarmed root.
        anchorPanel(index);
        if (multiple) {
            select(index, x, y);
        } else {
            app.write("open.json", "{" + clock() + ",\"x\":" + x + ",\"y\":" + y + "}");
            source.highlight(true);
        }
        try {
            if (isHtmlSlot(index)) {
                openHtmlPanel(index, source.label);
                return;
            }
            if (root == null) {
                createPanel(true);
                opened = SystemClock.uptimeMillis();
                cover = new OpeningDrawer(display, source.label, this::dismiss);
                root.addView(cover, new FrameLayout.LayoutParams(-1, -1));
            } else {
                if (cover instanceof OpeningDrawer drawer) drawer.setTitle(source.label);
                panel.alpha = 1;
                panel.flags = FLAGS;
                windows.updateViewLayout(root, panel);
            }
        } catch (RuntimeException e) { fail("DRAWER_" + e.getClass().getSimpleName()); }
    }

    private void openHtmlPanel(int index, String label) {
        if (revision == 0) revision = 1;
        final long htmlRev = revision;
        if (root == null) createPanel(true);
        if (htmlCard != null) {
            root.removeView(htmlCard);
            htmlCard.destroy();
            htmlCard = null;
        }
        boolean initialPinned = index >= 0 && index < widgetMeta.size() &&
                widgetMeta.get(index).optBoolean("pinned", false);
        String initialIcon = index >= 0 && index < widgetMeta.size()
                ? normalizeIconMatrix(widgetMeta.get(index).optString("iconMatrix", "")) : null;
        htmlSlot = index;
        htmlCard = new HtmlCardView(display, label, initialPinned, initialIcon, new HtmlCardView.Listener() {
            @Override public void onReady(double contentHeightDp) {
                resizeHtml(htmlRev, contentHeightDp);
            }
            @Override public void onPageLoaded(int turn, String sha256) {
                if (!active(htmlRev)) return;
                htmlTurn = turn;
                htmlSha = sha256 == null ? "" : sha256;
                if (htmlSlot >= 0 && htmlSlot < buttons.size()) buttons.get(htmlSlot).setWaiting(false);
                if (root != null) {
                    root.postOnAnimation(() -> emitHtmlReady(htmlRev));
                }
            }
            @Override public void onNext(String nextLabel) {
                if (!active(htmlRev) || fast == null) return;
                expires = SystemClock.elapsedRealtime() + SESSION_MS;
                fast.send("html_next", clock() + ",\"slot\":" + htmlSlot +
                        ",\"turn\":" + htmlTurn + ",\"label\":" + JSONObject.quote(nextLabel));
            }
            @Override public boolean onPin(String metaJson) {
                return pin(htmlRev, enrichHtmlPinJson(index, metaJson));
            }
            @Override public boolean onUnpin() {
                String cardId = index >= 0 && index < widgetMeta.size()
                        ? widgetMeta.get(index).optString("id", "") : "";
                return unpin(htmlRev, cardId);
            }
            @Override public void onInputFocusChanged(boolean focused) {
                if (!active(htmlRev)) return;
                setPanelInputFocused(focused);
            }
            @Override public void onClose() { dismiss(); }
        });
        root.addView(htmlCard, new FrameLayout.LayoutParams(-1, -1));
        panel.alpha = 1;
        panel.flags = activePanelFlags();
        windows.updateViewLayout(root, panel);
        if (pendingHtml != null && pendingHtmlSlot == index) {
            String html = pendingHtml;
            int turn = pendingHtmlTurn;
            String sha = pendingHtmlSha;
            pendingHtml = null;
            htmlTurn = turn;
            htmlSha = sha;
            htmlCard.loadHtml(html, turn, sha);
            if (index >= 0 && index < slotImagesJson.length &&
                    slotImagesJson[index] != null && slotImagesTurn[index] == turn) {
                htmlCard.patchSlotImages(slotImagesJson[index], turn);
            }
        }
        if (pendingUpdateStatusJson != null && pendingUpdateStatusSlot == index) {
            String status = pendingUpdateStatusJson;
            int statusTurn = pendingUpdateStatusTurn;
            pendingUpdateStatusJson = null;
            pendingUpdateStatusSlot = -1;
            if (statusTurn > htmlTurn) {
                htmlCard.applyUpdateStatus(statusTurn, status);
            }
        }
    }

    private int activePanelFlags() {
        return panelInputFocused ? FLAGS_FOCUSED : FLAGS;
    }

    private void setPanelInputFocused(boolean focused) {
        if (stopped || root == null || panel == null || !root.isAttachedToWindow()) {
            panelInputFocused = false;
            return;
        }
        if (panelInputFocused == focused) {
            if (focused && htmlCard != null) htmlCard.focusForIme();
            return;
        }
        panelInputFocused = focused;
        panel.flags = activePanelFlags();
        panel.softInputMode = focused
                ? (LayoutParams.SOFT_INPUT_ADJUST_PAN | LayoutParams.SOFT_INPUT_STATE_VISIBLE)
                : (LayoutParams.SOFT_INPUT_ADJUST_NOTHING | LayoutParams.SOFT_INPUT_STATE_UNCHANGED);
        try {
            windows.updateViewLayout(root, panel);
        } catch (RuntimeException ignored) {}
        InputMethodManager imm = getSystemService(InputMethodManager.class);
        if (focused) {
            if (htmlCard != null) {
                root.post(() -> {
                    if (!stopped && panelInputFocused && htmlCard != null) {
                        htmlCard.focusForIme();
                        if (imm != null) imm.showSoftInput(htmlCard.getWebView(), InputMethodManager.SHOW_IMPLICIT);
                    }
                });
            }
        } else {
            if (imm != null && root.getWindowToken() != null) {
                imm.hideSoftInputFromWindow(root.getWindowToken(), 0);
            }
            if (htmlCard != null) htmlCard.clearInputFocus();
        }
    }

    private String enrichHtmlPinJson(int index, String metaJson) {
        try {
            JSONObject obj = new JSONObject(metaJson == null || metaJson.isEmpty() ? "{}" : metaJson);
            obj.put("slot", index);
            obj.put("engine", "html");
            return obj.toString();
        } catch (JSONException e) {
            return "{\"slot\":" + index + ",\"engine\":\"html\"}";
        }
    }

    private void resizeHtml(long id, double contentHeightDp) {
        if (!active(id) || htmlCard == null || root == null ||
                !Double.isFinite(contentHeightDp) || contentHeightDp <= 0 || contentHeightDp > 4096) return;
        int maxPx = Math.min(dp(viewportDp), dp(500));
        int minPx = Math.min(dp(176), maxPx);
        int target = Math.min(Math.max(minPx, dp(56 + contentHeightDp)), maxPx);
        if (panel.height != target) {
            panel.height = target;
            if (expanded && (!multiple || selection >= 0)) {
                panel.alpha = 1;
                panel.flags = activePanelFlags();
            }
            windows.updateViewLayout(root, panel);
        }
        root.postOnAnimation(() -> emitHtmlReady(id));
    }

    private void emitHtmlReady(long id) {
        if (!active(id) || htmlCard == null || root == null || !root.isAttachedToWindow()) return;
        int[] xy = new int[2];
        root.getLocationOnScreen(xy);
        int headerH = htmlCard.getHeaderHeightPx();
        int bodyTop = htmlCard.getWebViewTopPx();
        int bodyH = htmlCard.getWebViewHeightPx();
        float density = display.getResources().getDisplayMetrics().density;
        String fields = clock() +
                ",\"slot\":" + htmlSlot +
                ",\"turn\":" + htmlTurn +
                ",\"sha256\":" + JSONObject.quote(htmlSha) +
                ",\"x\":" + xy[0] +
                ",\"y\":" + xy[1] +
                ",\"w\":" + root.getWidth() +
                ",\"h\":" + root.getHeight() +
                ",\"headerH\":" + headerH +
                ",\"bodyY\":" + (xy[1] + bodyTop) +
                ",\"bodyH\":" + bodyH +
                ",\"density\":" + density +
                ",\"viewportDp\":" + viewportDp;
        if (fast != null) fast.send("html_ready", fields);
        evidence(() -> {
            if (!stopped) app.write("html-ready.json", "{" + fields + "}");
        });
    }

    void fastHtml(FastLane lane, int slot, int turn, String html, String sha) {
        main.post(() -> {
            if (stopped || lane != fast) return;
            if (lock.isKeyguardLocked() || !Settings.canDrawOverlays(this) ||
                    SystemClock.elapsedRealtime() >= expires || app.file("stop").exists()) {
                shutdown("UNAVAILABLE");
                return;
            }
            expires = SystemClock.elapsedRealtime() + SESSION_MS;
            if (pendingUpdateStatusSlot == slot && pendingUpdateStatusTurn <= turn) {
                pendingUpdateStatusJson = null;
                pendingUpdateStatusSlot = -1;
            }
            if (htmlCard != null && htmlSlot == slot) {
                htmlTurn = turn;
                htmlSha = sha;
                htmlCard.loadHtml(html, turn, sha);
                if (slot >= 0 && slot < slotImagesJson.length &&
                        slotImagesJson[slot] != null && slotImagesTurn[slot] == turn) {
                    htmlCard.patchSlotImages(slotImagesJson[slot], turn);
                }
            } else {
                pendingHtml = html;
                pendingHtmlSlot = slot;
                pendingHtmlTurn = turn;
                pendingHtmlSha = sha;
            }
        });
    }

    void fastUpdateStatus(FastLane lane, int slot, int turn, String statusJson) {
        if (statusJson == null || statusJson.isEmpty()) return;
        main.post(() -> {
            if (stopped || lane != fast) return;
            expires = SystemClock.elapsedRealtime() + SESSION_MS;
            if (htmlCard != null && htmlSlot == slot) {
                htmlCard.applyUpdateStatus(turn, statusJson);
            } else {
                if (pendingHtml != null && pendingHtmlSlot == slot && turn <= pendingHtmlTurn) return;
                pendingUpdateStatusJson = statusJson;
                pendingUpdateStatusSlot = slot;
                pendingUpdateStatusTurn = turn;
            }
        });
    }

    static String normalizeIconMatrix(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > 256) return null;
        String[] rows = trimmed.split("/");
        if (rows.length != 8) return null;
        int lit = 0;
        StringBuilder sb = new StringBuilder(71);
        for (int r = 0; r < 8; r++) {
            String row = rows[r];
            if (row.length() != 8) return null;
            if (r > 0) sb.append('/');
            for (int c = 0; c < 8; c++) {
                char ch = row.charAt(c);
                if (ch == '.') sb.append('.');
                else if (ch == '#' || ch == '*') { sb.append(ch); lit++; }
                else return null;
            }
        }
        return lit > 0 ? sb.toString() : null;
    }

    void fastIcon(FastLane lane, int slot, String rawMatrix) {
        String matrix = normalizeIconMatrix(rawMatrix);
        if (matrix == null) return;
        main.post(() -> {
            if (stopped || lane != fast) return;
            if (slot >= 0 && slot < widgetMeta.size()) {
                try { widgetMeta.get(slot).put("iconMatrix", matrix); }
                catch (JSONException ignored) {}
            }
            if (htmlCard != null && htmlSlot == slot) {
                htmlCard.setIconMatrix(matrix);
            }
            if (host != null) {
                var context = host.getCurrentReactContext();
                if (context != null && context.hasActiveReactInstance()) {
                    context.emitDeviceEvent("LiveFloatIcon", slot + ":" + matrix);
                }
            }
        });
    }

    static String[] sanitizeSlotImages(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        try {
            JSONObject input = new JSONObject(raw);
            JSONObject imagesOut = new JSONObject();
            JSONObject imagesIn = input.optJSONObject("images");
            if (imagesIn != null) {
                java.util.Iterator<String> keys = imagesIn.keys();
                while (keys.hasNext() && imagesOut.length() < MAX_SLOT_IMAGE_ENTRIES) {
                    String key = keys.next();
                    if (!SLOT_ID_PATTERN.matcher(key).matches()) continue;
                    String uri = imagesIn.optString(key, "");
                    if (uri.length() > MAX_SLOT_IMAGE_URI_LEN) continue;
                    if (!DATA_IMAGE_PATTERN.matcher(uri).matches()) continue;
                    imagesOut.put(key, uri);
                }
            }
            JSONArray missingOut = new JSONArray();
            java.util.HashSet<String> seenMissing = new java.util.HashSet<>();
            JSONArray missingIn = input.optJSONArray("missing");
            if (missingIn != null) {
                for (int i = 0; i < missingIn.length() && missingOut.length() < MAX_SLOT_IMAGE_ENTRIES; i++) {
                    String key = missingIn.optString(i, "");
                    if (!SLOT_ID_PATTERN.matcher(key).matches()) continue;
                    if (imagesOut.has(key) || !seenMissing.add(key)) continue;
                    missingOut.put(key);
                }
            }
            if (imagesOut.length() == 0 && missingOut.length() == 0) return null;
            JSONObject out = new JSONObject();
            out.put("images", imagesOut);
            out.put("missing", missingOut);
            return new String[]{
                out.toString(),
                String.valueOf(imagesOut.length()),
                String.valueOf(missingOut.length()),
            };
        } catch (JSONException e) {
            return null;
        }
    }

    private static String mergeSlotImagesJson(String existingJson, String incomingJson) {
        if (existingJson == null || existingJson.isEmpty()) return incomingJson;
        try {
            JSONObject base = new JSONObject(existingJson);
            JSONObject add = new JSONObject(incomingJson);
            JSONObject images = base.optJSONObject("images");
            if (images == null) images = new JSONObject();
            JSONObject addImages = add.optJSONObject("images");
            if (addImages != null) {
                java.util.Iterator<String> keys = addImages.keys();
                while (keys.hasNext() && images.length() < MAX_SLOT_IMAGE_ENTRIES) {
                    String k = keys.next();
                    images.put(k, addImages.getString(k));
                }
            }
            java.util.LinkedHashSet<String> missingSet = new java.util.LinkedHashSet<>();
            JSONArray baseMissing = base.optJSONArray("missing");
            if (baseMissing != null) {
                for (int i = 0; i < baseMissing.length(); i++) {
                    String k = baseMissing.optString(i, "");
                    if (!k.isEmpty() && !images.has(k)) missingSet.add(k);
                }
            }
            JSONArray addMissing = add.optJSONArray("missing");
            if (addMissing != null) {
                for (int i = 0; i < addMissing.length(); i++) {
                    String k = addMissing.optString(i, "");
                    if (!k.isEmpty() && !images.has(k)) missingSet.add(k);
                }
            }
            JSONArray missing = new JSONArray();
            for (String k : missingSet) {
                if (missing.length() >= MAX_SLOT_IMAGE_ENTRIES) break;
                missing.put(k);
            }
            JSONObject merged = new JSONObject();
            merged.put("images", images);
            merged.put("missing", missing);
            return merged.toString();
        } catch (JSONException e) {
            return incomingJson;
        }
    }

    void fastSlotImages(FastLane lane, int slot, int turn, String sanitizedJson) {
        if (sanitizedJson == null || slot < 0 || slot >= slotImagesJson.length) return;
        main.post(() -> {
            if (stopped || lane != fast) return;
            if (turn < slotImagesTurn[slot]) return;
            String merged = (turn == slotImagesTurn[slot])
                ? mergeSlotImagesJson(slotImagesJson[slot], sanitizedJson)
                : sanitizedJson;
            slotImagesTurn[slot] = turn;
            slotImagesJson[slot] = merged;
            if (htmlCard != null && htmlSlot == slot) {
                htmlCard.patchSlotImages(merged, turn);
            }
            if (host != null) {
                var context = host.getCurrentReactContext();
                if (context != null && context.hasActiveReactInstance()) {
                    try {
                        JSONObject event = new JSONObject(merged);
                        event.put("slot", slot);
                        event.put("turn", turn);
                        context.emitDeviceEvent("LiveFloatSlotImages", event.toString());
                    } catch (JSONException ignored) {}
                }
            }
        });
    }

    String slotImages(long id, int slot) {
        if (!active(id) || slot < 0 || slot >= slotImagesJson.length) return "";
        String cached = slotImagesJson[slot];
        if (cached == null || cached.isEmpty()) return "";
        try {
            JSONObject out = new JSONObject(cached);
            out.put("slot", slot);
            out.put("turn", slotImagesTurn[slot]);
            return out.toString();
        } catch (JSONException e) {
            return "";
        }
    }

    private void dismiss() {
        // Clear/close always destroys the card and its entry pill(s); never collapse to a capsule.
        shutdown("CLOSE");
    }

    String meta(long id) {
        if (!active(id)) return "{}";
        int idx = selection >= 0 ? selection : 0;
        if (idx >= 0 && idx < widgetMeta.size()) return widgetMeta.get(idx).toString();
        return "{}";
    }

    boolean pin(long id, String jsonString) {
        if (!active(id) || jsonString == null || jsonString.length() > 65536) return false;
        final JSONObject payload;
        try {
            payload = new JSONObject(jsonString);
            int idx = payload.optInt("slot", selection >= 0 ? selection : 0);
            if (idx >= 0 && idx < widgetMeta.size()) {
                JSONObject meta = widgetMeta.get(idx);
                if (payload.optString("id").isEmpty() && !meta.optString("id").isEmpty()) {
                    payload.put("id", meta.optString("id"));
                }
                if (payload.optString("sessionId").isEmpty() && !meta.optString("sessionId").isEmpty()) {
                    payload.put("sessionId", meta.optString("sessionId"));
                }
                if (payload.optString("title").isEmpty()) {
                    payload.put("title", meta.optString("label"));
                }
                if (payload.optString("request").isEmpty()) {
                    payload.put("request", meta.optString("request"));
                }
                if (!payload.has("actionViews")) {
                    payload.put("actionViews", meta.optBoolean("actionViews", true));
                }
                if (normalizeIconMatrix(payload.optString("iconMatrix", "")) == null) {
                    String metaIcon = normalizeIconMatrix(meta.optString("iconMatrix", ""));
                    if (metaIcon != null) payload.put("iconMatrix", metaIcon);
                }
            }
            if (payload.optString("id").isEmpty()) {
                String seed = payload.optString("title") + "|" + payload.optString("request");
                payload.put("id", "pin-" + Integer.toHexString(seed.hashCode()));
            }
            if (!payload.has("pinnedAt")) {
                payload.put("pinnedAt", System.currentTimeMillis());
            }
        } catch (JSONException e) {
            return false;
        }
        final String encoded = payload.toString();
        if (fast != null) {
            fast.send("pin", clock() + ",\"payload\":" + encoded);
        }
        if (!pinIo.isShutdown()) {
            pinIo.execute(() -> {
                boolean saved = false;
                try {
                    var res = getContentResolver().call(PINNED_PANELS_URI, "pin", encoded, null);
                    String raw = res == null ? null : res.getString("result");
                    saved = raw != null && new JSONObject(raw).optBoolean("ok", false);
                } catch (Exception ignored) { }
                final boolean ok = saved;
                main.post(() -> {
                    if (!stopped) {
                        Toast.makeText(FloatService.this,
                            ok ? "已固定到桌面 Panel" : "已发送固定请求",
                            Toast.LENGTH_SHORT).show();
                    }
                });
            });
        }
        return true;
    }

    boolean unpin(long id, String cardId) {
        if (!active(id) || cardId == null || cardId.isEmpty() || cardId.length() > 128) return false;
        JSONObject payload = new JSONObject();
        try {
            payload.put("id", cardId);
        } catch (JSONException e) {
            return false;
        }
        final String encoded = payload.toString();
        if (fast != null) {
            fast.send("unpin", clock() + ",\"id\":" + JSONObject.quote(cardId));
        }
        if (!pinIo.isShutdown()) {
            pinIo.execute(() -> {
                try {
                    getContentResolver().call(PINNED_PANELS_URI, "unpin", encoded, null);
                } catch (Exception ignored) { }
                main.post(() -> {
                    if (!stopped) {
                        Toast.makeText(FloatService.this, "已从桌面 Panel 取消固定", Toast.LENGTH_SHORT).show();
                    }
                });
            });
        }
        return true;
    }

    int viewport(long id) { return active(id) ? viewportDp : 0; }

    int selected(long id) { return active(id) ? selection : -1; }

    private void evidence(Runnable task) {
        if (fast != null) fast.evidence(task);
        else task.run();
    }

    void fastTurnStarted(FastLane lane, int slot, int turn) {
        main.post(() -> {
            if (stopped || lane != fast || !interactiveTurns || selection != slot ||
                    !expanded || (openedMask & (1 << slot)) == 0 || host == null) return;
            var context = host.getCurrentReactContext();
            if (context != null && context.hasActiveReactInstance()) {
                context.emitDeviceEvent("LiveFloatStarted", slot + ":" + turn);
            }
        });
    }

    void fastSplit(FastLane lane, int slot, String sha) {
        main.post(() -> {
            if (stopped || lane != fast) return;
            if (lock.isKeyguardLocked() || !Settings.canDrawOverlays(this) ||
                    SystemClock.elapsedRealtime() >= expires || app.file("stop").exists()) {
                shutdown("UNAVAILABLE");
                return;
            }
            if (!multiple || surface == null || (openedMask & (1 << slot)) == 0) {
                fast.accepted();
                fast.send("error", clock()+",\"reason\":\"UNOPENED_SLOT\"");
                return;
            }
            expires = SystemClock.elapsedRealtime() + SESSION_MS;
            if (splitLoad != null) {
                if (!splitLoad.isCompleted()) {
                    main.postDelayed(() -> fastSplit(lane, slot, sha), 2);
                    return;
                }
                if (splitLoad.isFaulted() || !Boolean.TRUE.equals(splitLoad.getResult())) {
                    fail("SPLIT_LOAD");
                    return;
                }
                splitLoad = null;
            }
            if (loadingUntil != 0) {
                main.postDelayed(() -> fastSplit(lane, slot, sha), 2);
                return;
            }
            program++;
            pendingTree = null;
            measuredProgram = -1;
            try { stageVerified(true, sha); }
            catch (RuntimeException e) { fail("FAST_MOUNT"); }
        });
    }

    private void stage(boolean split) {
        String id;
        try { id = app.install(split); }
        catch (IOException e) {
            app.write("error", split ? "REJECTED_SPLIT" : "REJECTED_BUNDLE");
            return;
        } finally {
            clear(split ? "split-ready" : "ready");
        }
        stageVerified(split,id);
    }

    private void stageVerified(boolean split, String id) {
        layoutVersion++;
        digest = id;
        loadingUntil = SystemClock.elapsedRealtime() + LOAD_MS;
        if (fast == null || !split) {
            clear("visible", "error", "frame.json", "ready-frame.json", "touch.json", "tree.json", "tree-time.json");
        }
        if (split) {
            // RN 0.88.1 queues the private local script on the existing Hermes runtime.
            // Keep the existing Fabric root, module revision and touch handlers alive.
            String path = app.file("active-split.js").getAbsolutePath();
            String source = "file:///LiveFloat/" + id + ".js";
            splitLoad = ((ReactHostImpl)host).loadBundle$ReactAndroid(new JSBundleLoader() {
                @Override public String loadScript(JSBundleLoaderDelegate delegate) {
                    delegate.loadSplitBundleFromFile(path, source);
                    return source;
                }
            });
            return;
        }
        revision++;
        if (surface != null) {
            // A full replacement restarts Hermes. Hold only our own frame until the new mount.
            Bitmap previous = Bitmap.createBitmap(root.getWidth(), root.getHeight(), Bitmap.Config.ARGB_8888);
            root.draw(new Canvas(previous));
            ImageView frozen = new ImageView(display);
            frozen.setImageBitmap(previous);
            frozen.setScaleType(ImageView.ScaleType.FIT_XY);
            frozen.setClickable(true);
            cover = frozen;
            root.addView(cover, new FrameLayout.LayoutParams(-1, -1));
            host.reload("LiveFloat update");
            return;
        }
        host = app.getReactHost();
        host.onHostResume(null);
        surface = host.createSurface(display, "LiveFloat", null);
        if (root == null) createPanel(false);
        root.addView(surface.getView(), 0, new FrameLayout.LayoutParams(-1, -1));
        surface.start();
    }

    private void createPanel(boolean show) {
        root = new TouchFrame(display);
        root.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline out) {
                out.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(24));
            }
        });
        root.setClipToOutline(true);
        root.setElevation(dp(12));
        root.setOutlineAmbientShadowColor(0xff292929);
        root.setOutlineSpotShadowColor(0xff494949);
        var metrics = windows.getMaximumWindowMetrics();
        Insets safe = metrics.getWindowInsets().getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        int width = metrics.getBounds().width() - safe.left - safe.right - 2 * dp(16);
        int height = targets.isEmpty() ? dp(352) :
                dp(Math.min(viewportDp, 280));
        panel = new LayoutParams(width, height, TYPE,
                show ? FLAGS : FLAGS | LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT);
        panel.gravity = (targets.isEmpty() ? Gravity.BOTTOM : Gravity.TOP) | Gravity.LEFT;
        panel.x = safe.left + dp(16);
        panel.y = targets.isEmpty() ? dp(52) : panelTop;
        panel.alpha = show ? 1 : 0;
        panel.setTitle("LiveFloat");
        panel.setFitInsetsTypes(0);
        windows.addView(root, panel);
    }

    private static String clock() {
        return "\"ms\":" + System.currentTimeMillis() + ",\"ns\":" + SystemClock.elapsedRealtimeNanos();
    }

    private String bounds() {
        int[] xy = new int[2];
        root.getLocationOnScreen(xy);
        return "{" + clock() + ",\"x\":" + xy[0] + ",\"y\":" + xy[1] +
                ",\"w\":" + root.getWidth() + ",\"h\":" + root.getHeight() +
                ",\"density\":" + display.getResources().getDisplayMetrics().density +
                ",\"viewportDp\":" + viewportDp +
                ",\"sha256\":\"" + digest + "\"}";
    }

    private boolean active(long id) { return !stopped && id == revision && id > 0; }

    boolean ready(long id, double heightDp) {
        return readyAt(id, heightDp, -1, -1);
    }

    boolean readyAt(long id, double heightDp, long version, int slot) {
        if (!active(id) || !Double.isFinite(heightDp) || heightDp <= 0 || heightDp > 4096) return false;
        return main.post(() -> {
            if (!active(id)) return;
            try {
                boolean onLane = fast != null && multiple && version >= 0;
                if (onLane && (program != version || slot != selection)) return;
                if (!onLane && !app.file("ready-frame.json").exists()) app.write("ready-frame.json", bounds());
                // Never reflow anchored controls as the MDX document grows.
                // Only the bottom edge of a multi-tool panel may change.
                int max = targets.isEmpty() ? windows.getMaximumWindowMetrics().getBounds().height() - dp(112) : dp(viewportDp);
                panel.height = Math.min(Math.max(dp(120), dp(heightDp)), max);
                if (expanded && (!multiple || selection >= 0)) {
                    panel.alpha = 1;
                    panel.flags = FLAGS;
                }
                windows.updateViewLayout(root, panel);
                long layout = ++layoutVersion;
                if (onLane) {
                    measuredProgram = version;
                    measuredSlot = slot;
                    // Layout may change independently of the JS tree report.
                    // A dirty root yields a draw tied to this new measurement.
                    tryFastCommit(false);
                } else {
                    root.postOnAnimation(() -> root.postOnAnimation(() -> acknowledge(id, layout)));
                }
            } catch (RuntimeException e) { fail("RESIZE_" + e.getClass().getSimpleName()); }
        });
    }

    private void acknowledge(long id, long version) {
        if (!active(id) || layoutVersion != version || !root.isAttachedToWindow()) return;
        if (root.getHeight() != panel.height && loadingUntil > SystemClock.elapsedRealtime()) {
            root.postOnAnimation(() -> acknowledge(id, version));
            return;
        }
        if (cover != null) {
            if (cover instanceof OpeningDrawer && SystemClock.uptimeMillis() - opened < 270) {
                root.postOnAnimation(() -> acknowledge(id, version));
                return;
            }
            cover.animate().cancel();
            root.removeView(cover);
            cover = null;
            root.postOnAnimation(() -> root.postOnAnimation(() -> acknowledge(id, version)));
            return;
        }
        if (loadingUntil != 0) {
            clear("mic");
            phase("");
        }
        if (!app.write("frame.json", bounds()) || !app.write("visible", digest + "\n")) {
            fail("ACK_WRITE");
            return;
        }
        loadingUntil = 0;
    }

    private static boolean entryReady(JSONObject tree) {
        if (tree.optBoolean("complete") || tree.optBoolean("failed")) return true;
        JSONArray items = tree.optJSONArray("items");
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null || !"button".equals(item.optString("type")) || item.optBoolean("disabled")) continue;
            String label = item.optString("label");
            if (!label.isEmpty() && !label.equals("关闭浮层") && !label.equals("收起浮层") &&
                !label.equals("固定到桌面") && !label.equals("已固定到桌面")) return true;
        }
        return false;
    }

    boolean report(long id, String json) {
        if (!active(id) || json == null || json.length() > 131072) return false;
        JSONObject tree;
        try { tree = new JSONObject(json); }
        catch (JSONException e) { return false; }
        if (fast != null && multiple) {
            long treeVersion = tree.optLong("revision", -1);
            int slot = tree.optInt("slot", -2);
            long batch = tree.optLong("batch",-1);
            boolean turns = tree.optBoolean("interactiveTurns");
            boolean ready = turns && slot >= 0 && entryReady(tree);
            return main.post(() -> {
                if (!active(id) || treeVersion != program || slot != selection || batch < pendingBatch) return;
                // The warm tree normally announces the mode while hidden. Also handle
                // a first tap that reached the shell before its initial tree was ready.
                if (turns && !interactiveTurns && slot >= 0 && !ready) buttons.get(slot).setWaiting(true);
                interactiveTurns = turns;
                pendingEntryReady = ready;
                pendingBatch = batch;
                pendingTree = json;
                tryFastCommit(false);
            });
        }
        String stamp = "{" + clock() + ",\"sha256\":\"" + digest + "\"}";
        return app.write("tree-time.json", stamp) && app.write("tree.json", json);
    }

    private void tryFastCommit(boolean drew) {
        if (fast == null || stopped || root == null || pendingTree == null ||
                measuredProgram != program || measuredSlot != selection || !root.isAttachedToWindow()) return;
        boolean visible = panel.alpha > 0 && expanded && selection >= 0;
        if (visible && (!drew || root.getHeight() != panel.height || cover != null)) {
            if (cover != null) {
                cover.animate().cancel();
                root.removeView(cover);
                cover = null;
            }
            if (drew) root.postInvalidateOnAnimation();
            else root.invalidate();
            return;
        }
        String at = clock();
        String fr = bounds();
        String tree = pendingTree;
        pendingTree = null;
        if (visible && drew && pendingEntryReady) buttons.get(selection).setWaiting(false);
        String id = digest;
        String stamp = at + ",\"revision\":" + program + ",\"batch\":" + pendingBatch
                + ",\"slot\":" + selection + ",\"sha256\":\"" + id + "\"";
        if (loadingUntil != 0) {
            loadingUntil = 0;
            fast.accepted();
        }
        if (visible && drew) fast.send("draw", stamp + ",\"frame\":" + fr);
        fast.send("frame", fr.substring(1, fr.length()-1) + ",\"revision\":" + program
                + ",\"slot\":" + selection + ",\"batch\":" + pendingBatch);
        fast.send("tree", stamp + ",\"frame\":" + fr + ",\"tree\":" + tree);
        evidence(() -> {
            if (stopped) return;
            if (!app.write("ready-frame.json", fr) || !app.write("frame.json", fr) ||
                    !app.write("tree-time.json", "{"+stamp+"}") || !app.write("tree.json",tree) ||
                    !app.write("visible", id+"\n")) fail("ACK_WRITE");
        });
    }

    boolean close(long id) {
        return active(id) && main.post(() -> { if (active(id)) dismiss(); });
    }

    void fail(String reason) {
        main.post(() -> {
            if (stopped) return;
            if (fast != null) fast.send("error", clock()+",\"reason\":"+JSONObject.quote(reason));
            app.write("error", reason);
            shutdown(reason);
        });
    }

    private final class TouchFrame extends FrameLayout {
        private String down;
        TouchFrame(Context context) { super(context); }
        @Override protected void dispatchDraw(Canvas canvas) {
            super.dispatchDraw(canvas);
            tryFastCommit(true);
        }
        @Override public boolean dispatchTouchEvent(MotionEvent event) {
            int kind = event.getActionMasked();
            if (kind == MotionEvent.ACTION_OUTSIDE) {
                if (panelInputFocused) setPanelInputFocused(false);
                return false;
            }
            if (kind == MotionEvent.ACTION_DOWN || kind == MotionEvent.ACTION_UP || kind == MotionEvent.ACTION_CANCEL) {
                String point = "{" + clock() + ",\"x\":" + event.getRawX() + ",\"y\":" + event.getRawY() + "}";
                if (kind == MotionEvent.ACTION_DOWN) down = point;
                String json = "{\"down\":" + down +
                    (kind == MotionEvent.ACTION_DOWN ? "" :
                        (kind == MotionEvent.ACTION_UP ? ",\"up\":" : ",\"cancel\":") + point) + "}";
                if (fast != null) {
                    fast.send("touch", clock()+",\"revision\":"+program+",\"slot\":"+selection+","+json.substring(1,json.length()-1));
                    evidence(() -> app.write("touch.json", json));
                } else main.post(() -> app.write("touch.json", json));
            }
            return super.dispatchTouchEvent(event);
        }
    }

    private void remove(View view) {
        if (view != null && view.isAttachedToWindow()) {
            try { windows.removeViewImmediate(view); }
            catch (RuntimeException ignored) { }
        }
    }

    private void shutdown(String reason) {
        if (stopped) return;
        if (panelInputFocused) setPanelInputFocused(false);
        stopped = true;
        if (fast != null) fast.close();
        app.current = null;
        main.removeCallbacksAndMessages(null);
        if (registered) unregisterReceiver(screenOff);
        if (transition != null) transition.cancel();
        pinIo.shutdown();
        remove(phase);
        for (TriggerButton button : buttons) remove(button);
        buttons.clear();
        if (htmlCard != null) {
            htmlCard.destroy();
            htmlCard = null;
        }
        pendingHtml = null;
        java.util.Arrays.fill(slotImagesJson, null);
        java.util.Arrays.fill(slotImagesTurn, 0);
        remove(root);
        if (surface != null) surface.stop();
        if (host != null) {
            host.onHostPause();
            host.onHostDestroy();
            host.destroy("LiveFloat end", null);
        }
        clear("armed", "stop", "ready", "mic", "visible", "active.js", "index.android.bundle",
              "trigger", "split-ready", "split.js", "active-split.js");
        app.write("closed", reason);
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }
}
