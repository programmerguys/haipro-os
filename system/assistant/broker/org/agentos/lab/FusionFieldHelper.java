// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.AppOpsManager;
import android.app.UiAutomation;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.pm.PackageManager;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.Process;
import android.system.Os;
import android.util.SparseArray;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * The write-back helper (FM-3): a short {@code app_process} child of the broker that holds the one UiAutomation
 * connection Android allows, for {@code probe} (where is the focused field, what does it accept) or {@code insert}
 * (put the draft in at the cursor). Everything is checked again inside this one connection, right before the write.
 *
 * <p>Red line R7 (contract §2.8, {@code redline_scan.py}): the only accessibility actions in this file are paste,
 * set text and set selection. Nothing here clicks, presses Enter or fires an editor action, so a write is never a
 * send. The parent side ({@link #run}) takes {@link PhoneTextInput#AUTOMATION_LOCK} (shared with the background
 * text input and the foreground draft helper) and kills the child after 12 s.
 */
public final class FusionFieldHelper {
    private static final int INPUT_LIMIT = 32768, OUTPUT_LIMIT = 8192;
    static final long DEADLINE_MS = 12_000, LOCK_WAIT_MS = 4_000, READBACK_MS = 1_000;
    static final String BUSY = "FIELD_HELPER_BUSY", TIMEOUT = "FIELD_TIMEOUT", UNVERIFIED = "FIELD_STATE_UNVERIFIED",
            COPIED = "FIELD_COPIED", CLIPBOARD = "FIELD_CLIPBOARD_PROTECTED";
    /** Our own packages: their windows (the draft card, the assistant overlay) are never the target. */
    static final List<String> OWN = List.of("org.agentos.agent", "org.agentos.assistant", "com.android.systemui");

    // ---- parent side (broker) --------------------------------------------------------------------------------------

    /**
     * Runs one helper command and returns its JSON answer; a refusal is an {@link IOException} whose message is the
     * code. {@code op} is {@code probe} or {@code insert}.
     */
    static JSONObject run(String op, JSONObject request) throws Exception {
        if (!PhoneTextInput.AUTOMATION_LOCK.tryLock(LOCK_WAIT_MS, TimeUnit.MILLISECONDS)) throw new IOException(BUSY);
        try { return spawn(op, request); }
        finally { PhoneTextInput.AUTOMATION_LOCK.unlock(); }
    }

    private static JSONObject spawn(String op, JSONObject request) throws Exception {
        byte[] input = new JSONObject(request.toString()).put("op", op).toString().getBytes(StandardCharsets.UTF_8);
        if (input.length > INPUT_LIMIT) throw new IOException(FusionFieldTarget.TEXT_INVALID);
        ProcessBuilder builder = new ProcessBuilder("/system/bin/app_process", "/system/bin", FusionFieldHelper.class.getName());
        builder.environment().put("CLASSPATH", System.getProperty("java.class.path"));
        java.lang.Process helper = builder.redirectErrorStream(true).start();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Thread writer = new Thread(() -> {
            try (OutputStream in = helper.getOutputStream()) { in.write(input); } catch (IOException ignored) {}
        }, "fusion-field-request");
        Thread reader = new Thread(() -> {
            try (InputStream out = helper.getInputStream()) {
                byte[] chunk = new byte[1024];
                int read;
                while ((read = out.read(chunk)) != -1) {
                    synchronized (output) {
                        if (output.size() < OUTPUT_LIMIT + 1) output.write(chunk, 0, Math.min(read, OUTPUT_LIMIT + 1 - output.size()));
                    }
                }
            } catch (IOException ignored) {}
        }, "fusion-field-result");
        writer.setDaemon(true);
        reader.setDaemon(true);
        try {
            writer.start();
            reader.start();
            if (!helper.waitFor(DEADLINE_MS, TimeUnit.MILLISECONDS)) throw new IOException(TIMEOUT);
            reader.join(1000);
            String result;
            synchronized (output) { result = output.toString(StandardCharsets.UTF_8).trim(); }
            return parseResult(result, helper.exitValue());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(UNVERIFIED);
        } finally {
            boolean interrupted = Thread.interrupted();
            try {
                if (helper.isAlive()) {
                    helper.destroyForcibly();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                    while (helper.isAlive() && System.nanoTime() < deadline) {
                        try { helper.waitFor(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS); }
                        catch (InterruptedException ignored) { interrupted = true; }
                    }
                }
                try { helper.getOutputStream().close(); } catch (IOException ignored) {}
                try { helper.getInputStream().close(); } catch (IOException ignored) {}
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    /** The child's last line: {@code OK {json}} or {@code ERROR CODE}. Anything else is unverified. */
    static JSONObject parseResult(String output, int exit) throws IOException {
        String last = output;
        int newline = output.lastIndexOf('\n');
        if (newline >= 0) last = output.substring(newline + 1).trim();
        if (exit == 0 && last.startsWith("OK ")) {
            try { return new JSONObject(last.substring(3)); }
            catch (Exception malformed) { throw new IOException(UNVERIFIED); }
        }
        if (last.matches("ERROR [A-Z_]+")) throw new IOException(last.substring(6));
        throw new IOException(UNVERIFIED);
    }

    // ---- child side (app_process) ----------------------------------------------------------------------------------

    @SuppressWarnings("deprecation") // prepareMainLooper and setuid: what every app_process helper here does
    public static void main(String[] args) {
        int exit = 1;
        String line;
        try {
            Looper.prepareMainLooper();
            byte[] bytes = System.in.readNBytes(INPUT_LIMIT + 1);
            if (bytes.length > INPUT_LIMIT) throw new IOException(FusionFieldTarget.TEXT_INVALID);
            JSONObject request = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            // The clipboard service takes calls from the shell or system user only (as PhoneTextInput's web path).
            if (Process.myUid() == Process.ROOT_UID) Os.setuid(Process.SHELL_UID);
            line = "OK " + new FusionFieldHelper().execute(request);
            exit = 0;
        } catch (Exception error) {
            String code = error.getMessage();
            line = "ERROR " + (code != null && code.matches("[A-Z_]+") ? code : UNVERIFIED);
        }
        System.out.println(line);
        System.exit(exit);
    }

    private JSONObject execute(JSONObject request) throws Exception {
        String op = request.getString("op");
        if (!op.equals("probe") && !op.equals("insert")) throw new IOException("FIELD_OP_INVALID");
        FusionFieldTarget.Expected expected = new FusionFieldTarget.Expected(request.getString("pkg"), request.optString("title"));
        FusionFieldTarget.validatePackage(expected.packageName());
        String text = op.equals("insert") ? request.getString("text") : "";
        if (op.equals("insert")) FusionFieldTarget.validateText(text);
        HandlerThread callbacks = new HandlerThread("fusion-field-accessibility");
        callbacks.start();
        UiAutomation automation = null;
        try {
            Class<?> binder = Class.forName("android.app.IUiAutomationConnection");
            Object connection = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance();
            var constructor = UiAutomation.class.getDeclaredConstructor(Looper.class, binder);
            constructor.setAccessible(true);
            automation = constructor.newInstance(callbacks.getLooper(), connection);
            UiAutomation.class.getMethod("connect", int.class).invoke(automation, 1);
            AccessibilityServiceInfo service = automation.getServiceInfo();
            service.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
            automation.setServiceInfo(service);
            try { automation.waitForIdle(100, 1500); } catch (java.util.concurrent.TimeoutException ignored) {}
            try (Snapshot snapshot = inspect(automation, expected)) {
                return op.equals("probe") ? probe(snapshot) : insert(snapshot, text, request.optString("mode", "paste"));
            }
        } finally {
            if (automation != null) try { UiAutomation.class.getMethod("disconnect").invoke(automation); } catch (Exception ignored) {}
            callbacks.quitSafely();
        }
    }

    /** Where the field is and what it takes; never its text (only lengths leave this process). */
    private JSONObject probe(Snapshot s) throws Exception {
        FusionFieldTarget.Node n = s.editor.node();
        return new JSONObject().put("pkg", s.window.packageName()).put("windowTitle", s.window.title())
                .put("field", new JSONObject().put("left", n.bounds().left()).put("top", n.bounds().top())
                        .put("right", n.bounds().right()).put("bottom", n.bounds().bottom()))
                .put("imeTop", s.imeTop).put("screenWidth", s.screenRight).put("screenHeight", s.screenBottom)
                .put("paste", n.paste()).put("setText", n.setText()).put("setSelection", n.setSelection())
                .put("chars", s.editor.existing().length()).put("hint", n.showingHint())
                .put("selectionStart", n.selectionStart()).put("selectionEnd", n.selectionEnd())
                .put("webEditor", s.webEditor);
    }

    private JSONObject insert(Snapshot s, String draft, String preferred) throws Exception {
        AccessibilityNodeInfo editor = s.nodes.get(s.editor.key());
        // Re-read right before writing: the user may be typing. Same node, still focused, editable, not a password.
        if (!editor.refresh() || !editor.isFocused() || !editor.isEditable() || !editor.isEnabled() || editor.isPassword()
                || !editor.isVisibleToUser())
            throw FusionFieldTarget.refuse(FusionFieldTarget.TARGET_CHANGED, "refresh");
        String before = editor.isShowingHintText() ? "" : value(editor.getText());
        FusionFieldTarget.Range range = FusionFieldTarget.range(before, editor.getTextSelectionStart(), editor.getTextSelectionEnd());
        Clipboard clipboard = new Clipboard(0);
        ClipData saved = null;
        boolean borrowable;
        ClipDescription original = null;
        try {
            original = clipboard.borrowable();
            saved = original == null ? null : clipboard.content();
            borrowable = original == null || plainAndOpen(original, saved);
        } catch (IOException protectedOrUnavailable) {
            borrowable = false;
        }
        FusionFieldTarget.Mode mode = FusionFieldTarget.mode(s.editor.node(), preferred, borrowable);
        if (mode == null) {
            // Neither action works: leave the draft on the clipboard for a manual paste, unless that would destroy
            // something the user protected (a sensitive or non-text clip) — then refuse and touch nothing.
            if (!borrowable) throw new IOException(FusionFieldTarget.NOT_WRITABLE);
            clipboard.write(ClipData.newPlainText("Taku draft", draft));
            throw new IOException(COPIED);
        }
        if (mode == FusionFieldTarget.Mode.SET_TEXT) {
            FusionFieldTarget.Splice splice = FusionFieldTarget.splice(before, range, draft, editor.getMaxTextLength());
            Bundle values = new Bundle();
            values.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, splice.text());
            if (!editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, values))
                throw new IOException(FusionFieldTarget.NOT_WRITABLE);
            if (s.editor.node().setSelection()) {
                Bundle cursor = new Bundle();
                cursor.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, splice.cursor());
                cursor.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, splice.cursor());
                editor.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, cursor);
            }
            awaitReadBack(editor, before, range, draft, mode);
            return new JSONObject().put("inserted", true).put("sent", false).put("mode", "setText");
        }
        // Paste at the cursor: borrow the clipboard for this one paste and give it back.
        String label = "Taku draft " + UUID.randomUUID();
        ClipData temporary = ClipData.newPlainText(label, draft);
        PersistableBundle extras = new PersistableBundle();
        extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
        temporary.getDescription().setExtras(extras);
        if (!sameClip(original, clipboard.borrowable())) throw new IOException(CLIPBOARD);
        try {
            clipboard.write(temporary);
            if (!editor.refresh() || !editor.isFocused() || !editor.isEditable() || editor.isPassword())
                throw FusionFieldTarget.refuse(FusionFieldTarget.TARGET_CHANGED, "before-paste");
            if (!owns(label, clipboard.description())) throw new IOException(CLIPBOARD);
            if (!editor.performAction(AccessibilityNodeInfo.ACTION_PASTE)) throw new IOException(FusionFieldTarget.NOT_WRITABLE);
            awaitReadBack(editor, before, range, draft, mode);
            return new JSONObject().put("inserted", true).put("sent", false).put("mode", "paste");
        } finally {
            if (owns(label, clipboard.description())) clipboard.write(saved);
        }
    }

    /** Read back within 1 s; no retry and no rollback (either could overwrite what the user just typed). */
    private static void awaitReadBack(AccessibilityNodeInfo editor, String before, FusionFieldTarget.Range range,
                                      String draft, FusionFieldTarget.Mode mode) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(READBACK_MS);
        do {
            if (editor.refresh() && FusionFieldTarget.readBack(before, range, draft,
                    editor.isShowingHintText() ? "" : value(editor.getText()), mode)) return;
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);
        throw new IOException(FusionFieldTarget.READBACK);
    }

    private static boolean plainAndOpen(ClipDescription description, ClipData clip) {
        if (description.getMimeTypeCount() != 1 || !description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN)) return false;
        if (description.getExtras() != null && description.getExtras().getBoolean(ClipDescription.EXTRA_IS_SENSITIVE)) return false;
        if (clip == null || clip.getItemCount() != 1) return false;
        ClipData.Item item = clip.getItemAt(0);
        return item.getText() != null && item.getHtmlText() == null && item.getUri() == null && item.getIntent() == null;
    }

    // ---- inspection ------------------------------------------------------------------------------------------------

    private Snapshot inspect(UiAutomation automation, FusionFieldTarget.Expected expected) throws Exception {
        try { UiAutomation.class.getMethod("clearCache").invoke(automation); } catch (Exception ignored) {}
        Snapshot s = new Snapshot();
        try {
            SparseArray<List<AccessibilityWindowInfo>> all = automation.getWindowsOnAllDisplays();
            List<AccessibilityWindowInfo> windows = all.get(0);
            if (windows == null) throw FusionFieldTarget.refuse(FusionFieldTarget.NO_WINDOW, "display");
            s.windows.addAll(windows);
            List<FusionFieldTarget.Window> facts = new ArrayList<>();
            List<AccessibilityNodeInfo> roots = new ArrayList<>();
            for (AccessibilityWindowInfo w : windows) {
                boolean application = w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION;
                AccessibilityNodeInfo root = application ? w.getRoot() : null;
                if (root != null) s.owned.add(root);
                roots.add(root);
                Rect bounds = new Rect();
                w.getBoundsInScreen(bounds);
                s.screenRight = Math.max(s.screenRight, bounds.right);
                s.screenBottom = Math.max(s.screenBottom, bounds.bottom);
                facts.add(new FusionFieldTarget.Window(w.getId(), w.getDisplayId(), w.getLayer(), application,
                        w.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD,
                        root == null ? "" : value(root.getPackageName()), value(w.getTitle()), box(bounds)));
            }
            s.window = FusionFieldTarget.selectWindow(facts, OWN);
            s.imeTop = FusionFieldTarget.imeTop(facts);
            AccessibilityNodeInfo root = roots.get(facts.indexOf(s.window));
            if (root == null) throw FusionFieldTarget.refuse(FusionFieldTarget.NO_WINDOW, "root");
            ArrayDeque<Visit> queue = new ArrayDeque<>();
            Set<AccessibilityNodeInfo> seen = new HashSet<>();
            queue.add(new Visit(root, false, false));
            List<FusionFieldTarget.Node> nodes = new ArrayList<>();
            Rect windowBounds = new Rect(s.window.bounds().left(), s.window.bounds().top(), s.window.bounds().right(), s.window.bounds().bottom());
            int headerLine = windowBounds.top + windowBounds.height() / 4;
            while (!queue.isEmpty()) {
                Visit visit = queue.removeFirst();
                AccessibilityNodeInfo node = visit.node();
                if (!seen.add(node)) continue;
                if (seen.size() > FusionFieldTarget.NODE_LIMIT) throw FusionFieldTarget.refuse(FusionFieldTarget.TREE_LIMIT, "walk");
                Rect bounds = new Rect();
                node.getBoundsInScreen(bounds);
                boolean scrolling = visit.scrolling() || node.isScrollable();
                boolean web = visit.web() || "android.webkit.WebView".contentEquals(node.getClassName() == null ? "" : node.getClassName());
                boolean editable = node.isEditable();
                boolean focused = editable && node.isFocused();
                List<AccessibilityNodeInfo.AccessibilityAction> actions = node.getActionList();
                // Text only from the focused editor and from header labels (the title check); nothing else is read.
                String text = focused ? value(node.getText())
                        : (!editable && !scrolling && bounds.bottom <= headerLine ? value(node.getText()) : "");
                nodes.add(new FusionFieldTarget.Node(s.nodes.size(), value(node.getPackageName()), box(bounds),
                        node.isVisibleToUser(), node.isEnabled(), editable, focused, node.isPassword(),
                        actions.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_PASTE),
                        actions.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_TEXT),
                        actions.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_SELECTION),
                        scrolling, focused && node.isShowingHintText(), text,
                        focused ? node.getTextSelectionStart() : -1, focused ? node.getTextSelectionEnd() : -1,
                        focused ? node.getMaxTextLength() : -1));
                if (focused) s.webEditor = web;
                s.nodes.add(node);
                int children = node.getChildCount();
                if (queue.size() + seen.size() + children > FusionFieldTarget.NODE_LIMIT)
                    throw FusionFieldTarget.refuse(FusionFieldTarget.TREE_LIMIT, "children");
                for (int i = 0; i < children; i++) {
                    AccessibilityNodeInfo child = node.getChild(i);
                    if (child != null) { s.owned.add(child); queue.add(new Visit(child, scrolling, web)); }
                }
            }
            s.editor = FusionFieldTarget.verify(s.window, nodes, expected);
            return s;
        } catch (Exception error) {
            s.close();
            throw error;
        }
    }

    private record Visit(AccessibilityNodeInfo node, boolean scrolling, boolean web) {}

    private static String value(CharSequence v) { return v == null ? "" : v.toString(); }

    private static FusionFieldTarget.Box box(Rect r) { return new FusionFieldTarget.Box(r.left, r.top, r.right, r.bottom); }

    private static final class Snapshot implements AutoCloseable {
        final List<AccessibilityWindowInfo> windows = new ArrayList<>();
        final List<AccessibilityNodeInfo> owned = new ArrayList<>();
        final List<AccessibilityNodeInfo> nodes = new ArrayList<>();
        FusionFieldTarget.Window window;
        FusionFieldTarget.Editor editor;
        int imeTop = -1, screenRight, screenBottom;
        boolean webEditor;

        @SuppressWarnings("deprecation")
        @Override public void close() {
            for (AccessibilityNodeInfo node : owned) node.recycle();
            for (AccessibilityWindowInfo window : windows) window.recycle();
        }
    }

    // ---- clipboard (the same borrow rules as PhoneTextInput's web paste) -------------------------------------------

    private static boolean owns(String label, ClipDescription description) {
        return description != null && label.equals(Objects.toString(description.getLabel(), ""));
    }

    private static boolean sameClip(ClipDescription first, ClipDescription second) {
        if (first == null || second == null) return first == second;
        return first.getTimestamp() == second.getTimestamp()
                && Objects.equals(Objects.toString(first.getLabel(), null), Objects.toString(second.getLabel(), null));
    }

    private static Object systemService(String name, Class<?> contract) throws ReflectiveOperationException {
        var serviceManager = Class.forName("android.os.ServiceManager");
        var binder = serviceManager.getMethod("getService", String.class).invoke(null, name);
        return Class.forName(contract.getName() + "$Stub").getMethod("asInterface", IBinder.class).invoke(null, binder);
    }

    private static final class Clipboard {
        private static final Class<?>[] CALLER = {String.class, String.class, int.class, int.class};
        private static final String BACKGROUND = "android.permission.READ_CLIPBOARD_IN_BACKGROUND";
        private final String callingPackage;
        private final int user;
        private final Object[] caller;
        private final Object remote;
        private final Method describe, read, set, clear;

        Clipboard(int user) throws Exception {
            this.user = user;
            callingPackage = switch (Process.myUid()) {
                case Process.SYSTEM_UID -> "android";
                case Process.SHELL_UID -> "com.android.shell";
                default -> throw new IOException(CLIPBOARD);
            };
            // Android can mirror a clipboard write into associated profiles: never borrow it there.
            var users = Class.forName("android.os.IUserManager");
            int[] profiles = (int[]) users.getMethod("getProfileIds", int.class, boolean.class).invoke(systemService("user", users), user, false);
            if (profiles.length != 1 || profiles[0] != user) throw new IOException(CLIPBOARD);
            caller = new Object[]{callingPackage, null, user, 0};
            var contract = Class.forName("android.content.IClipboard");
            remote = systemService("clipboard", contract);
            describe = contract.getMethod("getPrimaryClipDescription", CALLER);
            read = contract.getMethod("getPrimaryClip", CALLER);
            set = contract.getMethod("setPrimaryClip", ClipData.class, String.class, String.class, int.class, int.class);
            clear = contract.getMethod("clearPrimaryClip", CALLER);
        }

        /** The current clip's description (null: empty), after proving a null really means empty. */
        ClipDescription borrowable() throws Exception {
            readable();
            ClipDescription description = description();
            if (description == null) readable();
            return description;
        }

        private void readable() throws IOException {
            try {
                var packages = Class.forName("android.content.pm.IPackageManager");
                Object service = systemService("package", packages);
                int permission = (int) packages.getMethod("checkPermission", String.class, String.class, int.class)
                        .invoke(service, BACKGROUND, callingPackage, user);
                if (permission != PackageManager.PERMISSION_GRANTED) throw new IOException(CLIPBOARD);
                int uid = (int) packages.getMethod("getPackageUid", String.class, long.class, int.class).invoke(service, callingPackage, 0L, user);
                if (uid < 0) throw new IOException(CLIPBOARD);
                var appOps = Class.forName("com.android.internal.app.IAppOpsService");
                int op = AppOpsManager.class.getField("OP_READ_CLIPBOARD").getInt(null);
                int mode = (int) appOps.getMethod("checkOperation", int.class, int.class, String.class)
                        .invoke(systemService("appops", appOps), op, uid, callingPackage);
                var trust = Class.forName("android.app.trust.ITrustManager");
                boolean locked = (boolean) trust.getMethod("isDeviceLocked", int.class, int.class).invoke(systemService("trust", trust), user, 0);
                if (mode != AppOpsManager.MODE_ALLOWED || locked) throw new IOException(CLIPBOARD);
            } catch (ReflectiveOperationException | SecurityException unavailable) {
                throw new IOException(CLIPBOARD, unavailable);
            }
        }

        ClipDescription description() throws Exception { return (ClipDescription) describe.invoke(remote, caller); }
        ClipData content() throws Exception { return (ClipData) read.invoke(remote, caller); }
        void write(ClipData clip) throws Exception {
            if (clip == null) clear.invoke(remote, caller);
            else set.invoke(remote, clip, caller[0], caller[1], caller[2], caller[3]);
        }
    }
}
