// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Makes esbuild's output mean on the phone what it means in the source, under the app's Hermes.
 *
 * <p>The app's Hermes compiles {@code let}/{@code const} without ES6 block scoping (hermesc's
 * {@code -Xes6-block-scoping} is off): a block-scoped binding is one slot of its function, which is right everywhere
 * except in a loop, where the language gives every iteration its own binding. A closure made in a loop that captures
 * such a binding then reads the value of the <em>last</em> iteration. Metro never shows this because the RN Babel
 * preset lowers block scoping; esbuild cannot lower {@code let}/{@code const} at all, so {@link LiveUiCompiler} does
 * two things instead:
 * <ul>
 *   <li>{@link #lowerHelpers} rewrites the one esbuild 0.25.10 runtime helper that relies on it, {@code __copyProps}
 *   ({@code for (let key of …)} with a {@code get: () => from[key]} closure; it backs {@code __toCommonJS},
 *   {@code __toESM} and {@code __reExport}, so without the rewrite every export of every compiled module reads the
 *   module's last export), into a {@code forEach} whose callback gives each key its own scope;</li>
 *   <li>{@link #loopCaptures} finds any remaining closure (arrow, function, method, class) made inside a loop that
 *   reads a {@code let}/{@code const} declared in that loop, so the compile refuses it ({@code
 *   LIVE_UI_HERMES_LOOP_CAPTURE}) instead of shipping code that misbehaves only on the phone. It also guards the
 *   rewrite: a helper that no longer matches is reported here, not shipped.</li>
 * </ul>
 * The scan is token-level over esbuild's printed output (strings, templates, regular expressions and comments are
 * skipped) and errs towards reporting: it does not know whether a closure runs at once (a {@code .find(x => …)} in
 * the loop is reported too). Names a closure binds itself (parameters, its own declarations) shadow the loop's.
 * The host test checks both against hermesc's own IR ({@code LiveUiHermesHostTest}).
 */
final class LiveUiHermes {
    /** esbuild 0.25.10 {@code --target=es2020}: {@code __copyProps}' loop, exactly as printed. */
    static final String COPY_PROPS_LOOP =
            "    for (let key of __getOwnPropNames(from))\n"
            + "      if (!__hasOwnProp.call(to, key) && key !== except)\n"
            + "        __defProp(to, key, { get: () => from[key], enumerable: !(desc = __getOwnPropDesc(from, key)) || desc.enumerable });\n";
    /** The same loop with one callback call per key: {@code key} is a parameter, so each getter keeps its own. */
    static final String COPY_PROPS_LOOP_HERMES =
            "    __getOwnPropNames(from).forEach((key) => {\n"
            + "      if (!__hasOwnProp.call(to, key) && key !== except)\n"
            + "        __defProp(to, key, { get: () => from[key], enumerable: !(desc = __getOwnPropDesc(from, key)) || desc.enumerable });\n"
            + "    });\n";

    private static final Set<String> REGEX_AFTER = Set.of("return", "typeof", "case", "do", "else", "in", "of", "new",
            "delete", "void", "throw", "instanceof", "yield", "await");
    private static final Set<String> NOT_A_METHOD = Set.of("if", "for", "while", "switch", "catch", "with", "function");
    private static final Set<String> DECLARE = Set.of("let", "const");

    /** A block-scoped binding of a loop read by a closure made in that loop. */
    static final class Capture {
        final String name;
        /** 1-based lines in esbuild's output (not the source). */
        final int loopLine;
        final int useLine;

        Capture(String name, int loopLine, int useLine) { this.name = name; this.loopLine = loopLine; this.useLine = useLine; }

        @Override public String toString() { return name + " (loop at line " + loopLine + ", read at line " + useLine + ")"; }
    }

    private LiveUiHermes() {}

    /** esbuild's CommonJS output with its block-scoping helper made Hermes-safe (see the class comment). */
    static String lowerHelpers(String compiled) {
        return compiled.replace(COPY_PROPS_LOOP, COPY_PROPS_LOOP_HERMES);
    }

    /** Every loop-scoped binding a closure made in the loop reads, at most one per name and loop. */
    static List<Capture> loopCaptures(String code) {
        Tokens t = new Tokens(code);
        List<Capture> out = new ArrayList<>();
        for (int i = 0; i < t.size(); i++) {
            String w = t.text(i);
            if (!(w.equals("for") || w.equals("while") || w.equals("do")) || t.kind(i) != Tokens.WORD || t.isMember(i)
                    || t.is(i + 1, ":")) continue;
            int end = t.statementEnd(i);
            if (end <= i) continue;
            List<int[]> closures = t.closures(i, end);
            Set<String> declared = new HashSet<>();
            for (int k = i; k <= end; k++) {
                if (t.kind(k) == Tokens.WORD && DECLARE.contains(t.text(k)) && !t.isMember(k) && !inside(closures, k)) {
                    t.declaredNames(k, end, declared);
                }
            }
            if (declared.isEmpty()) continue;
            Set<String> seen = new LinkedHashSet<>();
            for (int[] c : closures) {
                for (int k = c[0]; k <= c[1]; k++) {
                    String name = t.text(k);
                    if (t.kind(k) != Tokens.WORD || !declared.contains(name) || seen.contains(name) || !t.isReference(k)) continue;
                    if (shadowed(t, closures, k, name)) continue;
                    seen.add(name);
                    out.add(new Capture(name, t.line(i), t.line(k)));
                }
            }
        }
        return out;
    }

    private static boolean inside(List<int[]> regions, int k) {
        for (int[] r : regions) if (r[0] <= k && k <= r[1]) return true;
        return false;
    }

    /** Is {@code name} at {@code k} bound by one of the closures around it (a parameter or its own declaration)? */
    private static boolean shadowed(Tokens t, List<int[]> closures, int k, String name) {
        for (int[] c : closures) {
            if (c[0] <= k && k <= c[1] && c[2] >= 0 && t.bindsInside(c, name)) return true;
        }
        return false;
    }

    /** A small JavaScript tokenizer and statement/closure finder for esbuild's printed output. */
    static final class Tokens {
        static final int WORD = 0;
        static final int PUNCT = 1;
        static final int LITERAL = 2;

        private final List<String> text = new ArrayList<>();
        private final List<Integer> kinds = new ArrayList<>();
        private final List<Integer> lines = new ArrayList<>();
        private int[] match;

        Tokens(String s) {
            Deque<Boolean> braces = new ArrayDeque<>();
            int line = 1;
            int n = s.length();
            int i = 0;
            while (i < n) {
                char c = s.charAt(i);
                if (c == '\n' || c == 0x2028 || c == 0x2029) { line++; i++; continue; }
                if (Character.isWhitespace(c) || c == 0xFEFF) { i++; continue; }
                if (c == '/' && i + 1 < n && s.charAt(i + 1) == '/') {
                    while (i < n && s.charAt(i) != '\n' && s.charAt(i) != 0x2028 && s.charAt(i) != 0x2029) i++;
                    continue;
                }
                if (c == '/' && i + 1 < n && s.charAt(i + 1) == '*') {
                    int close = s.indexOf("*/", i + 2);
                    int stop = close < 0 ? n : close + 2;
                    for (int k = i; k < stop; k++) if (s.charAt(k) == '\n') line++;
                    i = stop;
                    continue;
                }
                int start = i;
                int startLine = line;
                if (c == '"' || c == '\'') {
                    i++;
                    while (i < n && s.charAt(i) != c) { if (s.charAt(i) == '\\') i++; i++; }
                    add(s.substring(start, Math.min(i + 1, n)), LITERAL, startLine);
                    i++;
                    continue;
                }
                if (c == '`' || (c == '}' && Boolean.TRUE.equals(braces.peek()))) {
                    if (c == '}') braces.pop();
                    i++;
                    boolean opened = false;
                    while (i < n) {
                        char d = s.charAt(i);
                        if (d == '\\') { i += 2; continue; }
                        if (d == '`') { i++; break; }
                        if (d == '$' && i + 1 < n && s.charAt(i + 1) == '{') { i += 2; opened = true; break; }
                        if (d == '\n') line++;
                        i++;
                    }
                    if (opened) braces.push(Boolean.TRUE);
                    add(s.substring(start, Math.min(i, n)), LITERAL, startLine);
                    continue;
                }
                if (c == '/' && regexAllowed()) {
                    i++;
                    boolean cls = false;
                    while (i < n) {
                        char d = s.charAt(i);
                        if (d == '\\') { i += 2; continue; }
                        if (d == '\n') break;
                        if (d == '[') cls = true;
                        else if (d == ']') cls = false;
                        else if (d == '/' && !cls) break;
                        i++;
                    }
                    i++;
                    while (i < n && Character.isLetter(s.charAt(i))) i++;
                    add(s.substring(start, Math.min(i, n)), LITERAL, startLine);
                    continue;
                }
                if (Character.isJavaIdentifierStart(c) || c == '\\') {
                    while (i < n && (Character.isJavaIdentifierPart(s.charAt(i)) || s.charAt(i) == '\\')) {
                        if (s.charAt(i) == '\\') i += 6; else i++;
                    }
                    add(s.substring(start, Math.min(i, n)), WORD, startLine);
                    continue;
                }
                if (Character.isDigit(c) || (c == '.' && i + 1 < n && Character.isDigit(s.charAt(i + 1)))) {
                    while (i < n) {
                        char d = s.charAt(i);
                        boolean exponentSign = (d == '+' || d == '-') && (s.charAt(i - 1) == 'e' || s.charAt(i - 1) == 'E')
                                && !s.substring(start, i).startsWith("0x") && !s.substring(start, i).startsWith("0X");
                        if (!(Character.isLetterOrDigit(d) || d == '_' || d == '.' || exponentSign)) break;
                        i++;
                    }
                    add(s.substring(start, i), LITERAL, startLine);
                    continue;
                }
                String p;
                if (s.startsWith("=>", i)) p = "=>";
                else if (s.startsWith("...", i)) p = "...";
                else if (s.startsWith("?.", i) && !(i + 2 < n && Character.isDigit(s.charAt(i + 2)))) p = "?.";
                else p = String.valueOf(c);
                if (p.equals("{")) braces.push(Boolean.FALSE);
                else if (p.equals("}") && !braces.isEmpty()) braces.pop();
                add(p, PUNCT, startLine);
                i += p.length();
            }
            matchBrackets();
        }

        private void add(String s, int kind, int line) { text.add(s); kinds.add(kind); lines.add(line); }

        private boolean regexAllowed() {
            if (text.isEmpty()) return true;
            int last = text.size() - 1;
            String prev = text.get(last);
            if (kinds.get(last) == LITERAL) return false;
            if (kinds.get(last) == WORD) return REGEX_AFTER.contains(prev);
            return !(prev.equals(")") || prev.equals("]") || prev.equals("}"));
        }

        private void matchBrackets() {
            match = new int[text.size()];
            java.util.Arrays.fill(match, -1);
            Deque<Integer> open = new ArrayDeque<>();
            for (int k = 0; k < text.size(); k++) {
                if (kinds.get(k) != PUNCT) continue;
                String s = text.get(k);
                if (s.equals("(") || s.equals("[") || s.equals("{")) open.push(k);
                else if ((s.equals(")") || s.equals("]") || s.equals("}")) && !open.isEmpty()) {
                    int o = open.pop();
                    match[o] = k;
                    match[k] = o;
                }
            }
        }

        int size() { return text.size(); }
        String text(int k) { return k >= 0 && k < text.size() ? text.get(k) : ""; }
        int kind(int k) { return k >= 0 && k < kinds.size() ? kinds.get(k) : -1; }
        int line(int k) { return lines.get(Math.max(0, Math.min(k, lines.size() - 1))); }
        boolean is(int k, String s) { return kind(k) == PUNCT && text(k).equals(s); }
        boolean isWord(int k, String s) { return kind(k) == WORD && text(k).equals(s); }
        int match(int k) { return k >= 0 && k < match.length && match[k] >= 0 ? match[k] : size() - 1; }

        /** After {@code .} or {@code ?.}: a property name, not a binding. */
        boolean isMember(int k) { return is(k - 1, ".") || is(k - 1, "?."); }

        /** A name read as a binding: not a property name, not an object-literal key. */
        boolean isReference(int k) {
            if (isMember(k)) return false;
            return !(is(k + 1, ":") && (is(k - 1, "{") || is(k - 1, ",")));
        }

        /** The last token of the statement that starts at {@code i}. */
        int statementEnd(int i) {
            if (i >= size()) return size() - 1;
            if (is(i, "{")) return match(i);
            if (is(i, ";")) return i;
            if (kind(i) == WORD) {
                switch (text(i)) {
                    case "if": {
                        int e = statementEnd(match(i + 1) + 1);
                        return isWord(e + 1, "else") ? statementEnd(e + 2) : e;
                    }
                    case "for": {
                        int head = isWord(i + 1, "await") ? i + 2 : i + 1;
                        return statementEnd(match(head) + 1);
                    }
                    case "while":
                    case "with":
                        return statementEnd(match(i + 1) + 1);
                    case "do": {
                        int e = statementEnd(i + 1);
                        if (!isWord(e + 1, "while")) return e;
                        int c = match(e + 2);
                        return is(c + 1, ";") ? c + 1 : c;
                    }
                    case "try": {
                        int e = match(i + 1);
                        if (isWord(e + 1, "catch")) {
                            int b = is(e + 2, "(") ? match(e + 2) + 1 : e + 2;
                            e = match(b);
                        }
                        if (isWord(e + 1, "finally")) e = match(e + 2);
                        return e;
                    }
                    case "switch":
                        return match(match(i + 1) + 1);
                    case "function": {
                        int p = i + 1;
                        while (p < size() && !is(p, "(")) p++;
                        return match(match(p) + 1);
                    }
                    case "class": {
                        int b = i + 1;
                        while (b < size() && !is(b, "{")) b++;
                        return match(b);
                    }
                    default:
                        if (is(i + 1, ":")) return statementEnd(i + 2);
                }
            }
            int depth = 0;
            for (int k = i; k < size(); k++) {
                if (kind(k) != PUNCT) continue;
                String s = text(k);
                if (s.equals("(") || s.equals("[") || s.equals("{")) depth++;
                else if (s.equals(")") || s.equals("]") || s.equals("}")) { if (--depth < 0) return k - 1; }
                else if (s.equals(";") && depth == 0) return k;
            }
            return size() - 1;
        }

        /**
         * Closures that start in [from, to]: {start, end, paramsEnd} (paramsEnd is -1 for a class), for arrows,
         * {@code function}s, object/class methods and classes.
         */
        List<int[]> closures(int from, int to) {
            List<int[]> out = new ArrayList<>();
            for (int k = from; k <= to; k++) {
                if (is(k, "=>")) {
                    int start = is(k - 1, ")") ? match(k - 1) : k - 1;
                    if (isWord(start - 1, "async")) start--;
                    out.add(new int[] {start, arrowEnd(k + 1), k});
                } else if (isWord(k, "function") && !isMember(k)) {
                    int p = k + 1;
                    while (p < size() && !is(p, "(")) p++;
                    int close = match(p);
                    out.add(new int[] {k, match(close + 1), close});
                } else if (isWord(k, "class") && !isMember(k)) {
                    int b = k + 1;
                    while (b < size() && !is(b, "{")) b++;
                    out.add(new int[] {k, match(b), -1});
                } else if (is(k, "(") && is(match(k) + 1, "{") && k > 0
                        && (kind(k - 1) == WORD && !NOT_A_METHOD.contains(text(k - 1)) && !isWord(k - 2, "function")
                            || is(k - 1, "]") || kind(k - 1) == LITERAL)) {
                    int close = match(k);
                    out.add(new int[] {k - 1, match(close + 1), close});
                }
            }
            return out;
        }

        /** The last token of an arrow body that starts at {@code b}. */
        private int arrowEnd(int b) {
            if (is(b, "{")) return match(b);
            int depth = 0;
            int ternary = 0;
            for (int k = b; k < size(); k++) {
                if (kind(k) != PUNCT) continue;
                String s = text(k);
                if (s.equals("(") || s.equals("[") || s.equals("{")) depth++;
                else if (s.equals(")") || s.equals("]") || s.equals("}")) { if (--depth < 0) return k - 1; }
                else if (depth == 0 && (s.equals(",") || s.equals(";"))) return k - 1;
                else if (depth == 0 && s.equals("?")) ternary++;
                else if (depth == 0 && s.equals(":")) { if (ternary == 0) return k - 1; ternary--; }
            }
            return size() - 1;
        }

        /** Does the closure {@code c} bind {@code name} itself (a parameter, or a declaration in its body)? */
        boolean bindsInside(int[] c, String name) {
            for (int k = c[0]; k <= c[2]; k++) if (isWord(k, name)) return true;
            for (int k = c[2] + 1; k <= c[1]; k++) {
                if (kind(k) == WORD && (DECLARE.contains(text(k)) || text(k).equals("var")) && !isMember(k)) {
                    Set<String> names = new HashSet<>();
                    declaredNames(k, c[1], names);
                    if (names.contains(name)) return true;
                }
                if (isWord(k, "function") && isWord(k + 1, name)) return true;
            }
            return false;
        }

        /** The names a {@code let}/{@code const}/{@code var} at {@code k} declares (patterns read generously). */
        void declaredNames(int k, int limit, Set<String> into) {
            int p = k + 1;
            while (p <= limit) {
                if (kind(p) == WORD) { into.add(text(p)); p++; }
                else if (is(p, "{") || is(p, "[")) {
                    int close = match(p);
                    for (int q = p + 1; q < close; q++) {
                        if (kind(q) == WORD && !isMember(q) && !is(q + 1, ":")) into.add(text(q));
                    }
                    p = close + 1;
                } else return;
                if (is(p, "=")) {
                    int depth = 0;
                    p++;
                    for (; p <= limit; p++) {
                        String s = text(p);
                        if (kind(p) == PUNCT && (s.equals("(") || s.equals("[") || s.equals("{"))) depth++;
                        else if (kind(p) == PUNCT && (s.equals(")") || s.equals("]") || s.equals("}"))) { if (--depth < 0) return; }
                        else if (depth == 0 && (is(p, ",") || is(p, ";") || isWord(p, "of") || isWord(p, "in"))) break;
                    }
                }
                if (!is(p, ",")) return;
                p++;
            }
        }
    }
}
