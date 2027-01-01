// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/** Development emulator only. One fresh hierarchy and a tri-state observation. Never return screen data. */
final class LiveAuthorSurface {
    private LiveAuthorSurface() {}
    private static final String APP = "org.agentos.agent";
    private static final int MAX_BYTES = 3 * 1024 * 1024;
    private static final Pattern FOCUS = Pattern.compile("(?m)^\\s*mCurrentFocus=(\\S[^\\r\\n]*)$");
    private static final Pattern COMPONENT = Pattern.compile("Window\\{[a-fA-F0-9]+ u0 org\\.agentos\\.agent/[A-Za-z0-9_.$]+\\}");
    private static final Pattern BOUNDS = Pattern.compile("\\[(\\d{1,6}),(\\d{1,6})\\]\\[(\\d{1,6}),(\\d{1,6})\\]");
    static final Set<String> BUTTONS = Set.of("android.widget.Button", "android.widget.ImageButton",
            "android.widget.Switch", "android.widget.CheckBox", "android.widget.ToggleButton", "android.widget.RadioButton");
    private static final Pattern EXCLUDED = Pattern.compile(".*(?:user-message|message-time|reply-body|assistant-message|task-turn|"
            + "run-block|steer-block|turn-artifacts|task-prompt|pending-submission|conversation-row|history-row|keyboard|password).*",
            Pattern.CASE_INSENSITIVE);

    private static final int MAX_IDS = 12;
    private static final Pattern STATIC_ID = Pattern.compile("[a-zA-Z][a-zA-Z_-]{2,47}");
    private static final Set<String> INPUTS = Set.of("android.widget.EditText", "android.widget.AutoCompleteTextView");
    // Dynamic IDs and sensitive subtrees are never usable as editor hints, even when a slug has no digits.
    private static final Pattern PRIVATE = Pattern.compile(
            ".*(?:account|login|log-in|sign-in|signin|credential|auth|passcode|passwd|secret|token|private|"
            + "password|otp|two-factor|verification|phone-number|profile|e-mail|email|recipient|contact|"
            + "address|payment|card-number|biometric|clipboard|session|conversation|attachment|"
            + "message-body|user-name|username|user-id|user-avatar|message-list|chat-row|pin-entry).*",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DYNAMIC = Pattern.compile(
            "(?:all-task|artifact|attach|audio-live-provider|avatar|bot|connect|delegation|delivery|device-icon|"
            + "event-wake|external|filter|gallery|genui|imported|inline|jump-highlight|live-engine|live-home-menu|"
            + "live-tab|live-theme|menu|message-time|origin-icon|outbound|outgoing|permission|plugin|proposal|provider|"
            + "quick-start|reaction|remote|reply|run|schedule|screen|sent|shot|source|standalone|steer|strip|"
            + "subscription|task-turn|time|trace|turn|user|waiting|wake|dynamic|item|row|thread|draft)[-_].*",
            Pattern.CASE_INSENSITIVE);

    /** Pipe to a short-lived reader. Pass no user text in process arguments or files. */
    static String query(String target) throws Exception {
        Path cwd = Files.createTempDirectory(Path.of("/data/local/tmp"), ".live-author-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try {
            if (!"1".equals(run(cwd, 1200, null, "/system/bin/getprop", "ro.kernel.qemu").trim())) return "";
            String before = focus(run(cwd, 2000, null, "/system/bin/dumpsys", "window"));
            if (before == null) return "";
            String result = run(cwd, 6500, target, "/system/bin/app_process", "/system/bin",
                    "org.agentos.lab.LiveAuthorWindow");
            return before.equals(focus(run(cwd, 2000, null, "/system/bin/dumpsys", "window"))) ? result.strip() : "";
        } finally {
            try { Files.deleteIfExists(cwd); } catch (IOException ignored) {}
        }
    }

    private static String run(Path cwd, int ms, String target, String... argv) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(argv).directory(cwd.toFile()).redirectError(new File("/dev/null"));
        if (target != null) pb.environment().put("CLASSPATH", System.getProperty("java.class.path"));
        Process process = pb.start();
        try {
            try (var stdin = process.getOutputStream()) {
                if (target != null) stdin.write(target.getBytes(StandardCharsets.UTF_8));
            }
            FutureTask<String> output = new FutureTask<>(() -> {
                try (InputStream in = process.getInputStream()) {
                    byte[] chunk = new byte[8192];
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    for (int n; (n = in.read(chunk)) >= 0;) {
                        if (n > MAX_BYTES - bytes.size()) throw new IOException("UI_LIMIT");
                        bytes.write(chunk, 0, n);
                    }
                    return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes.toByteArray())).toString();
                }
            });
            Thread reader = new Thread(output, "live-author-read");
            reader.setDaemon(true);
            reader.start();
            if (!process.waitFor(ms, TimeUnit.MILLISECONDS) || process.exitValue() != 0) throw new IOException("UI_UNAVAILABLE");
            return output.get(500, TimeUnit.MILLISECONDS);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
            process.getInputStream().close();
        }
    }

    static String focus(String windows) {
        Matcher m = FOCUS.matcher(windows);
        if (!m.find()) return null;
        String value = m.group(1).trim();
        return !m.find() && COMPONENT.matcher(value).matches() ? value : null;
    }

    private record Box(int l, int t, int r, int b) {
        static Box intersect(String bounds, Box parent) {
            if (bounds == null || parent == null) return null;
            Matcher m = BOUNDS.matcher(bounds);
            if (!m.matches()) return null;
            int l = Math.max(parent.l, Integer.parseInt(m.group(1)));
            int t = Math.max(parent.t, Integer.parseInt(m.group(2)));
            int r = Math.min(parent.r, Integer.parseInt(m.group(3)));
            int b = Math.min(parent.b, Integer.parseInt(m.group(4)));
            return r > l && b > t ? new Box(l, t, r, b) : null;
        }
    }

    /** Keep only structural flags until the common parent closes. No composer text is retained. */
    private static final class Node {
        final Box area;
        final boolean button;
        int inputs;
        boolean hasSend, hasEmptyAction, mirroredHint, hintMatched;
        Node(Box area, boolean button) { this.area = area; this.button = button; }
    }

    static boolean matches(String dump, String expected) {
        return Boolean.TRUE.equals(inspect(dump, expected));
    }

    static List<String> controlIds(String dump) {
        Set<String> ids = new LinkedHashSet<>();
        return Boolean.TRUE.equals(parse(dump, null, ids)) ? List.copyOf(ids) : List.of();
    }

    static Boolean inspect(String dump, String expected) {
        if (expected == null || expected.trim().isEmpty() || expected.length() > 160) return null;
        return parse(dump, expected, null);
    }

    static final class Reader extends DefaultHandler {
        final String expected;
        final Set<String> ids;
        final Set<String> ambiguous = new LinkedHashSet<>();
        Reader(String expected, Set<String> ids) {
            this.expected = expected;
            this.ids = ids;
        }
        boolean accepted() { return !stack.isEmpty() && stack.peek().area != null; }
        boolean inButton() { return accepted() && stack.peek().button; }
        Boolean result() {
            if (!stack.isEmpty() || ids != null && roots != 1) return null;
            if (ids != null) {
                ids.removeAll(ambiguous);
                return true;
            }
            return observed ? matched : null;
        }
        final ArrayDeque<Node> stack = new ArrayDeque<>();
        boolean matched, observed;
        int seen, roots;
        @Override public InputSource resolveEntity(String publicId, String systemId) throws SAXException {
            throw new SAXException("UI_ENTITY");
        }
        @Override public void startElement(String uri, String local, String name, Attributes a) throws SAXException {
            if (++seen > 12000 || stack.size() > 128) throw new SAXException("UI_LIMIT");
            if ("hierarchy".equals(name) && stack.isEmpty()) {
                stack.push(new Node(new Box(0, 0, 999999, 999999), false));
                return;
            }
            if (!"node".equals(name) || stack.isEmpty()) throw new SAXException("UI_INVALID");
            if (ids != null && stack.size() == 1 && ++roots > 1) throw new SAXException("UI_ROOT");
            Node parent = stack.peek();
            Box area = Box.intersect(a.getValue("bounds"), parent.area);
            String id = value(a, "resource-id"), type = value(a, "class");
            if (!APP.equals(value(a, "package")) || !"false".equals(value(a, "password"))
                    || !"true".equals(value(a, "enabled")) || "false".equals(value(a, "visible-to-user"))
                    || "false".equals(value(a, "displayed")) || EXCLUDED.matcher(id).matches()
                    || type.contains("Keyboard") || type.contains("WebView")) area = null;
            boolean editor = type.endsWith("EditText") || type.endsWith("AutoCompleteTextView") || "true".equals(value(a, "editable"));
            if (ids != null) {
                // ID-only traversal never examines text, hints, descriptions, or editable content.
                // Parse to the very end even at the limit. A partial or mixed dump yields nothing.
                if (!APP.equals(value(a, "package"))) throw new SAXException("UI_PACKAGE");
                if (PRIVATE.matcher(id).matches() || DYNAMIC.matcher(id).matches()) area = null;
                boolean actionable = BUTTONS.contains(type) && "true".equals(value(a, "clickable"));
                boolean editable = INPUTS.contains(type) && "true".equals(value(a, "focusable"))
                        && !"false".equals(value(a, "editable"));
                // A repeated interactive ID is ambiguous, including when its second
                // occurrence appears after the candidate budget has filled.
                if (area != null && STATIC_ID.matcher(id).matches() && (actionable || editable)) {
                    if (ids.contains(id)) ambiguous.add(id);
                    else if (ids.size() < MAX_IDS) ids.add(id);
                }
                stack.push(new Node(editor ? null : area, false));
                return;
            }
            if ("send-message".equals(id)) parent.hasSend = true;
            if ("message-input".equals(id)) parent.inputs++;
            if (area != null && editor) {
                String hint = value(a, "hint"), desc = value(a, "content-desc");
                String showing = value(a, "showing-hint-text");
                if (showing.isEmpty()) showing = value(a, "showing-hint");
                if (showing.isEmpty()) showing = value(a, "showingHintText");
                if ("".equals(a.getValue("text"))) {
                    observed |= !hint.isBlank() || !desc.isBlank();
                    matched |= expected.equals(hint) || expected.equals(desc);
                } else if (!hint.isBlank() && hint.equals(value(a, "text"))) {
                    // A generic positive Android flag is enough. Never use editor text itself as evidence.
                    if ("true".equals(showing)) {
                        observed = true;
                        matched |= expected.equals(hint);
                    } else if (showing.isEmpty() && "message-input".equals(id)
                            && "android.widget.EditText".equals(type) && "false".equals(value(a, "focused"))
                            && hint.equals(desc)) {
                        // AOSP's dump may mirror a placeholder into text and omit isShowingHintText.
                        // Only AgentChatScreen has this fallback: its empty composer renders a sibling
                        // live-talk action instead of Send. Triple equality by itself is ambiguous.
                        parent.mirroredHint = true;
                        parent.hintMatched = expected.equals(hint);
                    }
                }
            }
            if (editor) area = null; // No editor text or descendant can prove a visible action.
            boolean button = area != null && ((BUTTONS.contains(type) && "true".equals(value(a, "clickable")))
                    || (parent.button && "android.widget.TextView".equals(type)));
            if (button) {
                if ("live-talk-start".equals(id) && "android.widget.Button".equals(type)
                        && "true".equals(value(a, "clickable"))) parent.hasEmptyAction = true;
                observed |= !value(a, "text").isBlank() || !value(a, "content-desc").isBlank();
                matched |= expected.equals(value(a, "text")) || expected.equals(value(a, "content-desc"));
            }
            stack.push(new Node(area, button));
        }
        @Override public void endElement(String uri, String local, String name) {
            Node parent = stack.pop();
            if (parent.mirroredHint && parent.inputs == 1 && parent.hasEmptyAction && !parent.hasSend) {
                observed = true;
                matched |= parent.hintMatched;
            }
        }
        String value(Attributes a, String k) { return a.getValue(k) == null ? "" : a.getValue(k); }
    }

    private static Boolean parse(String dump, String expected, Set<String> ids) {
        if (dump == null || dump.length() > MAX_BYTES) return null;
        int start = dump.indexOf("<hierarchy");
        String endTag = "</hierarchy>";
        int end = dump.indexOf(endTag);
        if (start < 0 || end < start || dump.indexOf("<hierarchy", start + 1) >= 0 || dump.contains("<!")) return null;
        try {
            Reader reader = new Reader(expected, ids);
            SAXParserFactory.newInstance().newSAXParser().parse(
                    new InputSource(new StringReader(dump.substring(start, end + endTag.length()))), reader);
            return reader.result();
        } catch (Exception malformed) {
            return null;
        }
    }
}
