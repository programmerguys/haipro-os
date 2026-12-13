// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.UiAutomation;
import android.graphics.Rect;
import android.os.HandlerThread;
import android.os.Looper;
import android.system.Os;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.xml.sax.helpers.AttributesImpl;

/** Read one currently focused window. A running turn animates, so never wait for global UI idle.
 * Only a tri-state observation or bounded static control id candidates leave this process. */
public final class LiveAuthorWindow {
    private LiveAuthorWindow() {}

    private static String query(String target) {
        if (!PhoneTextInput.AUTOMATION_LOCK.tryLock()) return "";
        try {
            return LiveAuthorSurface.query(target);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return "";
        } catch (Exception unavailable) {
            return "";
        } finally {
            PhoneTextInput.AUTOMATION_LOCK.unlock();
        }
    }

    static List<String> controlIds() {
        String answer = query("");
        return answer.matches("ids ([A-Za-z][A-Za-z_-]{2,47})( [A-Za-z][A-Za-z_-]{2,47}){0,11}")
                ? List.of(answer.substring(4).split(" ")) : List.of();
    }

    static Boolean observe(String target) {
        if (target == null || target.isBlank() || target.length() > 160) return null;
        return switch (query(target)) {
            case "seen" -> Boolean.TRUE;
            case "absent" -> Boolean.FALSE;
            default -> null;
        };
    }

    @SuppressWarnings("deprecation")
    public static void main(String[] args) {
        int exit = 1;
        try {
            if (args.length != 0 || android.os.Process.myUid() != 0 || !"ranchu".equals(android.os.Build.HARDWARE)) return;
            byte[] input = System.in.readNBytes(641);
            if (input.length > 640) return;
            Os.setgid(2000);
            Os.setuid(2000);
            Looper.prepareMainLooper();
            String result = snapshot(new String(input, StandardCharsets.UTF_8));
            System.out.println(result);
            exit = 0;
        } catch (Exception unavailable) {
            // Never print content, identifiers or exception details on failure.
        } finally {
            System.exit(exit);
        }
    }

    private static String snapshot(String expected) throws Exception {
        HandlerThread callbacks = new HandlerThread("live-author-window");
        callbacks.start();
        UiAutomation ui = null;
        try {
            Class<?> binder = Class.forName("android.app.IUiAutomationConnection");
            Object connection = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance();
            var constructor = UiAutomation.class.getDeclaredConstructor(Looper.class, binder);
            constructor.setAccessible(true);
            ui = constructor.newInstance(callbacks.getLooper(), connection);
            UiAutomation.class.getMethod("connect", int.class).invoke(ui, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
            AccessibilityServiceInfo service = ui.getServiceInfo();
            service.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            ui.setServiceInfo(service);
            // A new accessibility connection can take a frame to register its window.
            // Wait only for that initial notification, not for the page to stop animating.
            AccessibilityWindowInfo window = active(ui);
            for (int attempt = 0; window == null && attempt < 6; attempt++) {
                Thread.sleep(65);
                window = active(ui);
            }
            if (window == null) return "";
            AccessibilityNodeInfo root = window.getRoot();
            if (root == null) throw new IOException();
            Set<String> ids = expected.isEmpty() ? new LinkedHashSet<>() : null;
            LiveAuthorSurface.Reader reader = new LiveAuthorSurface.Reader(expected, ids);
            reader.startElement("", "", "hierarchy", new AttributesImpl());
            visit(reader, root);
            reader.endElement("", "", "hierarchy");
            AccessibilityWindowInfo after = active(ui);
            if (after == null || after.getId() != window.getId()) return "";
            Boolean result = reader.result();
            if (result == null) return "";
            if (ids != null) return "ids " + String.join(" ", ids);
            return result ? "seen" : "absent";
        } finally {
            if (ui != null) try { UiAutomation.class.getMethod("disconnect").invoke(ui); }
            catch (Exception ignored) { }
            callbacks.quitSafely();
        }
    }

    private static AccessibilityWindowInfo active(UiAutomation ui) throws IOException {
        AccessibilityWindowInfo selected = null;
        for (AccessibilityWindowInfo window : ui.getWindows()) {
            if (window.getDisplayId() != 0 || !(window.isFocused() || window.isActive())) continue;
            if (selected != null || window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION
                    || !window.isFocused() || !window.isActive() || window.isInPictureInPictureMode()) throw new IOException();
            selected = window;
        }
        return selected;
    }

    private static void set(AttributesImpl attributes, String name, Object value) {
        if (value != null) attributes.addAttribute("", name, name, "CDATA", value.toString());
    }

    private static void visit(LiveAuthorSurface.Reader reader, AccessibilityNodeInfo node) throws Exception {
        if (node == null || !"org.agentos.agent".contentEquals(String.valueOf(node.getPackageName()))) throw new IOException();
        if (!node.isVisibleToUser() || node.isPassword() || !node.isEnabled()) return;
        AttributesImpl fields = new AttributesImpl();
        String type = String.valueOf(node.getClassName());
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        set(fields, "bounds", "[" + bounds.left + "," + bounds.top + "][" + bounds.right + "," + bounds.bottom + "]");
        set(fields, "class", type);
        set(fields, "package", node.getPackageName());
        set(fields, "resource-id", node.getViewIdResourceName());
        set(fields, "password", false);
        set(fields, "enabled", true);
        set(fields, "clickable", node.isClickable());
        set(fields, "editable", node.isEditable());
        set(fields, "focusable", node.isFocusable());
        if (reader.ids == null) {
            // Ignore all editor values, including ones which happen to equal the expected label.
            if (node.isEditable() || type.endsWith("EditText") || type.endsWith("AutoCompleteTextView")) {
                if (node.isShowingHintText()) {
                    set(fields, "text", "");
                    set(fields, "hint", node.getHintText());
                }
            } else if (LiveAuthorSurface.BUTTONS.contains(type) || reader.inButton()) {
                set(fields, "text", node.getText());
                set(fields, "content-desc", node.getContentDescription());
            }
        }
        reader.startElement("", "", "node", fields);
        if (reader.accepted()) {
            int count = node.getChildCount();
            if (count > 12000) throw new IOException();
            for (int i = 0; i < count; i++) visit(reader, node.getChild(i));
        }
        reader.endElement("", "", "node");
    }
}
