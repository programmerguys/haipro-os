package org.haipro.liveos.stageprobe;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Context;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Base64;
import android.util.Xml;
import android.view.accessibility.AccessibilityNodeInfo;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import org.xmlpull.v1.XmlSerializer;

/** Single foreground snapshot for the signed LiveOS Home test, without waiting for a quiet clock. */
public final class StageProbe extends Instrumentation {
    private static final String HOME = "org.agentos.agent";
    private static final String SELF = "org.haipro.liveos.stageprobe";
    private static final String STAGE = "org.haipro.liveos.stagehost";
    private String target;
    private final Rect frame = new Rect();
    private long deadline;
    private int windowId;
    private int count;
    private final StringWriter text = new StringWriter();
    private final XmlSerializer xml = Xml.newSerializer();

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        String id = args == null ? null : args.getString("serial");
        if ("emulator-5588".equals(id) && "ranchu".equals(Build.HARDWARE)
                && !"tokay".equals(Build.DEVICE)) {
            target = HOME;
        } else if ("Pixel9QA".equals(id) && "tokay".equals(Build.DEVICE)
                && !"ranchu".equals(Build.HARDWARE)) {
            target = STAGE;
        } else {
            deny("TARGET");
            return;
        }
        start();
    }

    private void deny(String code) {
        Bundle result = new Bundle();
        result.putString("stage_error", code);
        finish(Activity.RESULT_CANCELED, result);
    }

    private boolean allowed(Context c) {
        if (!SELF.equals(c.getPackageName()) || android.os.Process.myUid() >= 100000) return false;
        if (STAGE.equals(target)) return "tokay".equals(Build.DEVICE) && !"ranchu".equals(Build.HARDWARE);
        return HOME.equals(target) && "ranchu".equals(Build.HARDWARE) && !"tokay".equals(Build.DEVICE)
            && Settings.Secure.getInt(c.getContentResolver(), "taku_onboarding_test_mode", 0) == 1;
    }

    @Override public void onStart() {
        try {
            if (!allowed(getTargetContext())) { deny("TARGET"); return; }
            UiAutomation automation = getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
            if (automation == null) { deny("NO_AUTOMATION"); return; }
            deadline = SystemClock.elapsedRealtime() + 3500;
            long before = System.currentTimeMillis();
            AccessibilityNodeInfo root = automation.getRootInActiveWindow();
            while (root == null && SystemClock.elapsedRealtime() < deadline - 900) {
                SystemClock.sleep(45);
                root = automation.getRootInActiveWindow();
            }
            if (root == null) { deny("NO_ROOT"); return; }
            before = System.currentTimeMillis();
            windowId = root.getWindowId();
            if (root.getPackageName() == null || !target.contentEquals(root.getPackageName())) {
                deny("WRONG_APP"); return;
            }
            if (!sameWindow(root)) { deny("PROTECTED_ROOT"); return; }
            root.getBoundsInScreen(frame);
            if (frame.isEmpty() || frame.left < 0 || frame.top < 0
                    || frame.right > 8192 || frame.bottom > 8192) {
                deny("ROOT_BOUNDS"); return;
            }
            xml.setOutput(text);
            xml.startTag(null, "hierarchy");
            node(root, 0);
            xml.endTag(null, "hierarchy");
            xml.flush();
            AccessibilityNodeInfo end = automation.getRootInActiveWindow();
            if (!sameWindow(end) || !allowed(getTargetContext())) { deny("WINDOW_CHANGED"); return; }
            long after = System.currentTimeMillis();
            if (SystemClock.elapsedRealtime() > deadline || text.getBuffer().length() > 98304) {
                deny("LIMIT"); return;
            }
            String body = "QA_TIME=" + before + "000000\n" + text + "\nQA_TIME=" + after + "000000";
            byte[] raw = body.getBytes(StandardCharsets.UTF_8);
            if (raw.length > 131072) { deny("LIMIT"); return; }
            Bundle result = new Bundle();
            result.putString("stage_tree", Base64.encodeToString(raw, Base64.NO_WRAP));
            finish(Activity.RESULT_OK, result);
        } catch (SecurityException e) {
            deny("ACCESS_DENIED");
        } catch (Exception e) {
            deny("SNAPSHOT_FAILED");
        }
    }

    private boolean sameWindow(AccessibilityNodeInfo n) {
        return n != null && n.getPackageName() != null && target.contentEquals(n.getPackageName())
            && n.getWindowId() == windowId && !n.isPassword() && !n.isEditable();
    }

    private void value(String key, CharSequence s) throws Exception {
        if (s != null && s.length() > 0 && s.length() <= 180) xml.attribute(null, key, s.toString());
    }

    private void node(AccessibilityNodeInfo n, int depth) throws Exception {
        if (SystemClock.elapsedRealtime() > deadline || depth > 36 || ++count > 384
            || text.getBuffer().length() > 98304) throw new IllegalStateException();
        // RN can expose null children, empty layout boxes and clipped containers.
        // Never read labels from any of those, or descend into a foreign / protected subtree.
        if (n == null || n.getWindowId() != windowId || n.isPassword() || n.isEditable()) return;
        CharSequence pkg = n.getPackageName();
        if (pkg != null && pkg.length() > 0 && !target.contentEquals(pkg)) return;
        boolean owned = pkg != null && target.contentEquals(pkg);
        Rect box = new Rect();
        n.getBoundsInScreen(box);
        boolean visible = owned && n.isVisibleToUser() && box.intersect(frame) && !box.isEmpty();
        boolean emit = depth == 0 || visible;
        if (emit) {
            if (depth == 0) box.set(frame);
            xml.startTag(null, "node");
            xml.attribute(null, "package", target);
            xml.attribute(null, "bounds", "[" + box.left + "," + box.top + "][" + box.right + "," + box.bottom + "]");
            xml.attribute(null, "clickable", Boolean.toString(visible && n.isClickable()));
            xml.attribute(null, "enabled", Boolean.toString(n.isEnabled()));
            if (visible) {
                value("text", n.getText());
                value("content-desc", n.getContentDescription());
            }
        }
        int children = n.getChildCount();
        if (children > 128) throw new IllegalStateException();
        for (int i = 0; i < children; i++) node(n.getChild(i), depth + 1);
        if (emit) xml.endTag(null, "node");
    }
}
