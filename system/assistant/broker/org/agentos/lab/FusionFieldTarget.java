// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.IOException;
import java.util.List;

/**
 * Fusion write-back (FM-3, contract §3.4 / §2.7.3): the pure part of finding, re-checking and writing the field a
 * draft goes into. No Android types, so every refusal and every splice edge runs on the JVM
 * ({@code test-fusion-field-host.sh}); {@link FusionFieldHelper} only turns accessibility objects into these records.
 * Modelled on {@link PhoneDraftTarget}, with the same fail-closed rule: anything we cannot verify is a refusal, never
 * a guess, and nothing here ever clicks, presses Enter or triggers an editor action.
 */
final class FusionFieldTarget {
    /** Draft text limit (UTF-16 units), the same as {@code propose_field_text}'s schema. */
    static final int MAX_TEXT = 4000;
    /** Nodes walked in the target window before giving up (the same cap as the other foreground helpers). */
    static final int NODE_LIMIT = 512;
    static final int MAX_TITLE = 200;

    // Refusal codes (references/field.md lists them with what the user sees).
    static final String NO_WINDOW = "FIELD_NO_WINDOW";
    static final String WINDOW_AMBIGUOUS = "FIELD_WINDOW_AMBIGUOUS";
    static final String TARGET_CHANGED = "FIELD_TARGET_CHANGED";
    static final String AMBIGUOUS = "FIELD_AMBIGUOUS";
    static final String PASSWORD = "FIELD_PASSWORD";
    static final String NOT_WRITABLE = "FIELD_NOT_WRITABLE";
    static final String TREE_LIMIT = "FIELD_TREE_LIMIT";
    static final String TEXT_INVALID = "FIELD_TEXT_INVALID";
    static final String TOO_LONG = "FIELD_TOO_LONG";
    static final String SENSITIVE = "FIELD_SENSITIVE_APP";
    static final String READBACK = "FIELD_READBACK_UNVERIFIED";

    /** A refusal: {@link #getMessage()} is the code, {@link #reason} says which check failed (diagnostics, tests). */
    static final class Refusal extends IOException {
        private static final long serialVersionUID = 1L;
        final String reason;
        Refusal(String code, String reason) { super(code); this.reason = reason; }
    }

    static Refusal refuse(String code, String reason) { return new Refusal(code, reason); }

    record Box(int left, int top, int right, int bottom) {
        boolean valid() { return right > left && bottom > top; }
        int height() { return bottom - top; }
        boolean contains(Box o) {
            return valid() && o.valid() && o.left >= left && o.top >= top && o.right <= right && o.bottom <= bottom;
        }
    }

    /** One accessibility window on display 0. */
    record Window(int id, int displayId, int layer, boolean application, boolean ime, String packageName,
                  String title, Box bounds) {}

    /**
     * One node of the target window. {@code text} is read only from the editable candidate and from header-area
     * labels (the title check); everything else is passed as "".
     */
    record Node(int key, String packageName, Box bounds, boolean visible, boolean enabled, boolean editable,
                boolean focused, boolean password, boolean paste, boolean setText, boolean setSelection,
                boolean inScrollable, boolean showingHint, String text, int selectionStart, int selectionEnd,
                int maxTextLength) {}

    /** What the draft was registered against (from Home's AssistStructure, never from the model). */
    record Expected(String packageName, String title) {}

    /** The verified editor: its node key and the text that is really in it (the hint counts as empty). */
    record Editor(int key, Node node, String existing) {}

    // ---- request ---------------------------------------------------------------------------------------------------

    /** The draft text rule: 1–4000 UTF-16 units, not blank, no control characters other than newline and tab. */
    static void validateText(String text) throws Refusal {
        if (text == null || text.isBlank() || text.length() > MAX_TEXT) throw refuse(TEXT_INVALID, "length");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isISOControl(c) && c != '\n' && c != '\t') throw refuse(TEXT_INVALID, "control");
        }
        // A lone surrogate would be split by every writer differently.
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(i + 1))) throw refuse(TEXT_INVALID, "surrogate");
                i++;
            } else if (Character.isLowSurrogate(c)) throw refuse(TEXT_INVALID, "surrogate");
        }
    }

    static void validatePackage(String packageName) throws Refusal {
        if (packageName == null || packageName.length() > 200
                || !packageName.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+"))
            throw refuse(TARGET_CHANGED, "package-invalid");
        if (SensitiveAppPolicy.isSensitivePackage(packageName)) throw refuse(SENSITIVE, "sensitive");
    }

    // ---- window ----------------------------------------------------------------------------------------------------

    /**
     * The topmost application window on display 0 that is not ours and not an input method. Two at that layer is
     * ambiguous. Our own windows (the draft card, the assistant overlay) are never the target.
     */
    static Window selectWindow(List<Window> windows, List<String> ownPackages) throws Refusal {
        Window top = null;
        for (Window w : windows) {
            if (!candidate(w, ownPackages)) continue;
            if (top == null || w.layer() > top.layer()) top = w;
        }
        if (top == null) throw refuse(NO_WINDOW, "none");
        int same = 0;
        for (Window w : windows) if (candidate(w, ownPackages) && w.layer() == top.layer()) same++;
        if (same != 1) throw refuse(WINDOW_AMBIGUOUS, "same-layer");
        if (!top.bounds().valid()) throw refuse(NO_WINDOW, "bounds");
        return top;
    }

    private static boolean candidate(Window w, List<String> own) {
        return w.displayId() == 0 && w.application() && !w.ime() && !own.contains(w.packageName());
    }

    /** The top input-method window's top edge on display 0, or -1 when no keyboard is up. */
    static int imeTop(List<Window> windows) {
        int top = -1;
        for (Window w : windows) {
            if (w.displayId() != 0 || !w.ime() || !w.bounds().valid()) continue;
            if (top < 0 || w.bounds().top() < top) top = w.bounds().top();
        }
        return top;
    }

    // ---- target re-check -------------------------------------------------------------------------------------------

    /**
     * Same package, same window title, exactly one focused, visible, enabled, editable, non-password node that can
     * take at least one of our three actions. Every mismatch is a refusal: the user may have switched field or app
     * between the proposal and the tap, and writing anyway could land the draft in the wrong place.
     */
    static Editor verify(Window window, List<Node> nodes, Expected expected) throws Refusal {
        if (!expected.packageName().equals(window.packageName())) throw refuse(TARGET_CHANGED, "package");
        if (!titleMatches(window, nodes, expected.title())) throw refuse(TARGET_CHANGED, "title");
        if (nodes.size() > NODE_LIMIT) throw refuse(TREE_LIMIT, "nodes");
        Node focused = null;
        int count = 0;
        for (Node n : nodes) {
            if (!n.visible() || !n.editable() || !n.focused()) continue;
            count++;
            focused = n;
        }
        if (count == 0) throw refuse(TARGET_CHANGED, "no-focus");
        if (count > 1) throw refuse(AMBIGUOUS, "focus");
        if (!expected.packageName().equals(focused.packageName())) throw refuse(TARGET_CHANGED, "editor-package");
        if (focused.password()) throw refuse(PASSWORD, "password");
        if (!focused.enabled()) throw refuse(NOT_WRITABLE, "disabled");
        if (!focused.paste() && !focused.setText()) throw refuse(NOT_WRITABLE, "actions");
        if (!window.bounds().contains(focused.bounds())) throw refuse(TARGET_CHANGED, "editor-outside");
        return new Editor(focused.key(), focused, focused.showingHint() ? "" : nullToEmpty(focused.text()));
    }

    /**
     * The registered title is what Home read from the page (the window's title). It matches the accessibility
     * window title, or a label in the top quarter of the window outside any scrolling list (a conversation header,
     * as {@link PhoneDraftTarget#isTitleCandidate} defines it). An empty registered title only checks the package.
     */
    static boolean titleMatches(Window window, List<Node> nodes, String expected) {
        String want = normalize(expected);
        if (want.isEmpty()) return true;
        if (want.equals(normalize(window.title()))) return true;
        for (Node n : nodes) {
            if (n.visible() && !n.editable() && !n.inScrollable() && window.bounds().contains(n.bounds())
                    && n.bounds().bottom() <= window.bounds().top() + window.bounds().height() / 4
                    && want.equals(normalize(n.text()))) return true;
        }
        return false;
    }

    static String normalize(String title) {
        return title == null ? "" : title.replaceAll("[ \\t\\r\\n\\u00a0]+", " ").trim();
    }

    // ---- writing ---------------------------------------------------------------------------------------------------

    /** How the draft goes in. */
    enum Mode { PASTE, SET_TEXT }

    /**
     * {@code paste} (the default) when the node takes ACTION_PASTE and the clipboard may be borrowed; otherwise
     * ACTION_SET_TEXT of the spliced text. Null when the node takes neither (the caller copies and tells the user).
     */
    static Mode mode(Node editor, String preferred, boolean clipboardBorrowable) {
        boolean paste = editor.paste() && clipboardBorrowable;
        if ("setText".equals(preferred) && editor.setText()) return Mode.SET_TEXT;
        if (paste) return Mode.PASTE;
        if (editor.setText()) return Mode.SET_TEXT;
        return null;
    }

    /** Selection as the editor reports it, clamped and ordered; unknown (-1) means "at the end". */
    record Range(int start, int end) {
        int length() { return end - start; }
    }

    static Range range(String existing, int selectionStart, int selectionEnd) {
        int n = existing.length();
        if (selectionStart < 0 || selectionEnd < 0) return new Range(n, n);
        int a = Math.min(Math.max(0, Math.min(selectionStart, selectionEnd)), n);
        int b = Math.min(Math.max(0, Math.max(selectionStart, selectionEnd)), n);
        // A cursor stays a cursor: both ends move to the same safe spot (forward), never widening into a selection
        // that would replace the character it sat inside.
        if (a == b) { int at = safeEnd(existing, a); return new Range(at, at); }
        return new Range(safeStart(existing, a), safeEnd(existing, b));
    }

    /**
     * Moves a selection start back off a surrogate pair's middle and off combining marks / joiners, so a replaced
     * selection takes whole characters.
     */
    private static int safeStart(String s, int i) {
        if (i > 0 && i < s.length() && Character.isLowSurrogate(s.charAt(i)) && Character.isHighSurrogate(s.charAt(i - 1))) i--;
        while (i > 0 && i < s.length() && attaches(s.codePointAt(i))) i -= Character.charCount(s.codePointBefore(i));
        return i;
    }

    /**
     * Moves an end index forward off a surrogate pair's middle and past combining marks / joiners that belong to the
     * character before it, so the inserted text never separates a base character from its accents.
     */
    private static int safeEnd(String s, int i) {
        if (i > 0 && i < s.length() && Character.isLowSurrogate(s.charAt(i)) && Character.isHighSurrogate(s.charAt(i - 1))) i++;
        while (i > 0 && i < s.length()) {
            int cp = s.codePointAt(i);
            if (!attaches(cp)) break;
            i += Character.charCount(cp);
            // A zero-width joiner glues the next character on too (👩‍👧): step over it as well.
            if (cp == 0x200D && i < s.length()) i += Character.charCount(s.codePointAt(i));
        }
        return i;
    }

    private static boolean attaches(int cp) {
        int type = Character.getType(cp);
        return type == Character.NON_SPACING_MARK || type == Character.ENCLOSING_MARK || type == Character.COMBINING_SPACING_MARK
                || cp == 0x200D || (cp >= 0xFE00 && cp <= 0xFE0F) || (cp >= 0x1F3FB && cp <= 0x1F3FF);
    }

    /** The field's text after the draft replaces {@code range}, and where the cursor goes (right after the draft). */
    record Splice(String text, int cursor) {}

    static Splice splice(String existing, Range range, String draft, int maxTextLength) throws Refusal {
        String before = existing.substring(0, range.start());
        String after = existing.substring(range.end());
        String text = before + draft + after;
        if (maxTextLength > 0 && text.length() > maxTextLength) throw refuse(TOO_LONG, "maxTextLength");
        return new Splice(text, before.length() + draft.length());
    }

    /**
     * Read-back: the draft is in the field and the length changed by exactly the draft minus the replaced selection.
     * For ACTION_SET_TEXT the result must be the splice itself.
     */
    static boolean readBack(String before, Range range, String draft, String after, Mode mode) {
        if (after == null) return false;
        if (mode == Mode.SET_TEXT) {
            return after.equals(before.substring(0, range.start()) + draft + before.substring(range.end()));
        }
        return after.contains(draft) && after.length() - before.length() == draft.length() - range.length();
    }

    private static String nullToEmpty(String s) { return s == null ? "" : s; }

    private FusionFieldTarget() {}
}
