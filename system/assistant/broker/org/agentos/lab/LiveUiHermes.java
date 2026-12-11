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
 * three things instead:
 * <ul>
 *   <li>{@link #lowerHelpers} rewrites the one esbuild 0.25.10 runtime helper that relies on it, {@code __copyProps}
 *   ({@code for (let key of …)} with a {@code get: () => from[key]} closure; it backs {@code __toCommonJS},
 *   {@code __toESM} and {@code __reExport}, so without the rewrite every export of every compiled module reads the
 *   module's last export), into a {@code forEach} whose callback gives each key its own scope;</li>
 *   <li>{@link #lowerLoops} does the same for every other loop whose {@code let}/{@code const} a closure made in it
 *   reads (including {@code __copyProps} printed with renamed locals, {@code to2}, when the module has its own
 *   {@code to}): the body runs as an arrow called once per iteration, as Babel's block-scoping transform does for
 *   the base build, so every screen of {@code src/} compiles as written;</li>
 *   <li>{@link #loopCaptures} finds any closure (arrow, function, method, class) made inside a loop that reads a
 *   {@code let}/{@code const} declared in that loop and is still there afterwards (a loop {@link #lowerLoops} leaves
 *   alone: a jump to an outer label, {@code yield}, {@code var}), so the compile
 *   refuses it ({@code LIVE_UI_HERMES_LOOP_CAPTURE}) instead of shipping code that misbehaves only on the phone.</li>
 * </ul>
 * The scan is token-level over esbuild's printed output (strings, templates, regular expressions and comments are
 * skipped) and errs towards reporting: it does not know whether a closure runs at once (a {@code .find(x => …)} in
 * the loop is reported, and lowered, too). Names a closure binds itself (parameters, its own declarations) shadow
 * the loop's. The host test checks all three against hermesc's own IR and against Node run with Hermes' scoping
 * ({@code LiveUiHermesHostTest}).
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
        List<Capture> out = new ArrayList<>();
        for (LoopScan scan : scan(new Tokens(code))) out.addAll(scan.captures);
        return out;
    }

    /** One loop whose let/const a closure made in it reads: the loop's first token and what is captured. */
    static final class LoopScan {
        final int loop;
        final List<Capture> captures = new ArrayList<>();
        final Set<String> names = new LinkedHashSet<>();

        LoopScan(int loop) { this.loop = loop; }
    }

    private static List<LoopScan> scan(Tokens t) {
        List<LoopScan> out = new ArrayList<>();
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
            LoopScan loop = new LoopScan(i);
            for (int[] c : closures) {
                // A function called where it is made (the arrow lowerLoops writes, an IIFE) runs in this iteration: its
                // own reads are no capture. Closures made inside it are entries of their own and are checked.
                if (t.invokedAtOnce(c)) continue;
                for (int k = c[0]; k <= c[1]; k++) {
                    String name = t.text(k);
                    if (t.kind(k) != Tokens.WORD || !declared.contains(name) || loop.names.contains(name) || !t.isReference(k)) continue;
                    if (shadowed(t, closures, k, name)) continue;
                    loop.names.add(name);
                    loop.captures.add(new Capture(name, t.line(i), t.line(k)));
                }
            }
            if (!loop.captures.isEmpty()) out.add(loop);
        }
        return out;
    }

    /**
     * Names the module declares at its top level ({@code var}/{@code let}/{@code const}, {@code function},
     * {@code class}). A module that declares one of Metro's factory parameters ({@code const global = globalThis})
     * cannot keep that parameter's name: Hermes refuses to redeclare it ({@link LiveUiCompiler#factoryFor}).
     */
    static Set<String> topLevelNames(String code) {
        Tokens t = new Tokens(code);
        Set<String> out = new LinkedHashSet<>();
        int depth = 0;
        for (int k = 0; k < t.size(); k++) {
            if (t.kind(k) == Tokens.PUNCT) {
                String s = t.text(k);
                if (s.equals("(") || s.equals("[") || s.equals("{")) depth++;
                else if (s.equals(")") || s.equals("]") || s.equals("}")) depth--;
                continue;
            }
            if (depth != 0 || t.kind(k) != Tokens.WORD || t.isMember(k)) continue;
            String w = t.text(k);
            if (w.equals("var") || DECLARE.contains(w)) t.declaredNames(k, t.size() - 1, out);
            else if ((w.equals("function") || w.equals("class")) && t.kind(k + 1) == Tokens.WORD) out.add(t.text(k + 1));
        }
        return out;
    }

    // ------------------------------------------------------------------------------------------------ lowering

    /** {@link #lowerLoops}' answer: the code, and why a capturing loop was left as it was (null when none was). */
    static final class Lowered {
        final String code;
        final int loops;
        final String refused;

        Lowered(String code, int loops, String refused) { this.code = code; this.loops = loops; this.refused = refused; }
    }

    /**
     * Gives every iteration of a capturing loop its own scope, the way Babel's block-scoping transform does for the
     * base build: the loop body becomes an arrow called once per iteration, so the body's {@code let}/{@code const}
     * are that call's own on the phone's Hermes too, and a captured binding of the loop head is passed in as a
     * parameter.
     * <pre>
     * for (const item of items) { if (!item.on) continue; rows.push(() =&gt; pick(item)); if (rows.length &gt; 9) return rows; }
     * for (const item of items) { const r = ((item) =&gt; { if (!item.on) return 1; rows.push(() =&gt; pick(item)); if (rows.length &gt; 9) return { v: (rows) }; })(item); if (r !== void 0) { if (r === 0) break; if (r === 1) continue; return r.v; } }
     * </pre>
     * {@code break}/{@code continue} of the loop become {@code return 0}/{@code return 1} and a {@code return} of the
     * enclosing function returns {@code {v}}, re-dispatched after the call; a body that awaits becomes an async arrow
     * that is awaited, so the order of effects is the source's. A loop is left alone (and stays a
     * {@code LIVE_UI_HERMES_LOOP_CAPTURE}) when the body jumps to another loop's label, yields, declares a
     * {@code var}; a counter of a {@code for (let i …; …; i++)} head that the body assigns is carried back out after
 * each call. Arrows keep {@code this}
     * and {@code arguments}. Loops are lowered outermost first until none captures; the output stays on the same
     * lines.
     */
    static Lowered lowerLoops(String code) {
        String out = code;
        int lowered = 0;
        for (int round = 0; round < 500; round++) {
            Tokens t = new Tokens(out);
            List<LoopScan> loops = scan(t);
            if (loops.isEmpty()) return new Lowered(out, lowered, null);
            LoopScan first = loops.get(0);
            String why = refusal(t, first);
            if (why != null) return new Lowered(out, lowered, why + " (loop at compiled line " + t.line(first.loop) + ")");
            out = wrap(t, out, first);
            lowered++;
        }
        return new Lowered(out, lowered, "more than 500 loops to lower");
    }

    private static final Set<String> LOOP_WORDS = Set.of("for", "while", "do");

    /** The parts of a loop at token {@code i}: {bodyStart, bodyEnd, headOpen (-1 for do/while), classic (1/0)}. */
    private static int[] loopParts(Tokens t, int i) {
        String w = t.text(i);
        if (w.equals("do")) return new int[] {i + 1, t.statementEnd(i + 1), -1, 0};
        int head = w.equals("for") && t.isWord(i + 1, "await") ? i + 2 : i + 1;
        int close = t.match(head);
        int body = close + 1;
        boolean classic = false;
        if (w.equals("for")) {
            int depth = 0;
            for (int k = head + 1; k < close; k++) {
                String s = t.text(k);
                if (t.kind(k) != Tokens.PUNCT) continue;
                if (s.equals("(") || s.equals("[") || s.equals("{")) depth++;
                else if (s.equals(")") || s.equals("]") || s.equals("}")) depth--;
                else if (s.equals(";") && depth == 0) classic = true;
            }
        }
        return new int[] {body, t.statementEnd(body), w.equals("for") ? head : -1, classic ? 1 : 0};
    }

    /** The loop's own label ({@code L: for …}), or null. */
    private static String labelOf(Tokens t, int i) {
        if (!t.is(i - 1, ":") || t.kind(i - 2) != Tokens.WORD || t.isWord(i - 2, "default") || t.isWord(i - 3, "case") || t.is(i - 3, "?")) return null;
        return t.text(i - 2);
    }

    /** What the body of {@code loop} does that the arrow must carry: jumps, returns, awaits; or why it cannot. */
    private static final class Body {
        final List<Integer> breaks = new ArrayList<>();
        final List<Integer> continues = new ArrayList<>();
        final List<Integer> returns = new ArrayList<>();
        boolean awaits;
        String refused;
    }

    private static Body body(Tokens t, int loop) {
        int[] parts = loopParts(t, loop);
        int from = parts[0];
        int to = parts[1];
        String label = labelOf(t, loop);
        Body b = new Body();
        List<int[]> closures = t.closures(from, to);
        List<int[]> loops = new ArrayList<>();
        List<int[]> switches = new ArrayList<>();
        Set<String> innerLabels = new HashSet<>();
        Set<Integer> doTails = new HashSet<>();
        for (int k = from; k <= to; k++) {
            if (t.kind(k) != Tokens.WORD || t.isMember(k) || inside(closures, k)) continue;
            String w = t.text(k);
            if (LOOP_WORDS.contains(w) && !t.is(k + 1, ":") && !doTails.contains(k)) {
                int end = t.statementEnd(k);
                loops.add(new int[] {k, end});
                if (w.equals("do")) doTails.add(t.statementEnd(k + 1) + 1);
            } else if (w.equals("switch")) {
                switches.add(new int[] {k, t.statementEnd(k)});
            } else if (t.is(k + 1, ":") && (t.is(k - 1, ";") || t.is(k - 1, "{") || t.is(k - 1, "}")) && !w.equals("default")) {
                innerLabels.add(w);
            }
        }
        for (int k = from; k <= to; k++) {
            if (t.kind(k) != Tokens.WORD || t.isMember(k) || inside(closures, k) || t.is(k + 1, ":") && !t.isWord(k, "default")) continue;
            String w = t.text(k);
            switch (w) {
                case "break":
                case "continue": {
                    boolean labelled = t.kind(k + 1) == Tokens.WORD && t.line(k + 1) == t.line(k);
                    String target = labelled ? t.text(k + 1) : null;
                    if (target != null && innerLabels.contains(target)) break;
                    if (target != null && !target.equals(label)) {
                        b.refused = "the body jumps to label '" + target + "' outside the loop";
                        return b;
                    }
                    if (target == null && (inside(loops, k) || w.equals("break") && inside(switches, k))) break;
                    (w.equals("break") ? b.breaks : b.continues).add(k);
                    break;
                }
                case "return": b.returns.add(k); break;
                case "await": b.awaits = true; break;
                case "yield": b.refused = "the body yields"; return b;
                case "var": b.refused = "the body declares a var"; return b;
                default: break;
            }
        }
        return b;
    }

    /** Why {@code loop} cannot be lowered, or null. */
    private static String refusal(Tokens t, LoopScan loop) {
        return body(t, loop.loop).refused;
    }

    /** Every name a let/const loop head declares. */
    private static Set<String> headNames(Tokens t, int[] parts) {
        Set<String> names = new LinkedHashSet<>();
        int head = parts[2];
        if (head >= 0 && t.kind(head + 1) == Tokens.WORD && DECLARE.contains(t.text(head + 1))) t.declaredNames(head + 1, t.match(head) - 1, names);
        return names;
    }

    /** Does [from, to] write {@code name} ({@code name = …}, {@code name += …}, {@code name++}, {@code --name})? */
    private static boolean assigns(Tokens t, String name, int from, int to) {
        for (int k = from; k <= to; k++) {
            if (!t.isWord(k, name) || t.isMember(k)) continue;
            if (t.is(k + 1, "+") && t.is(k + 2, "+") || t.is(k + 1, "-") && t.is(k + 2, "-")) return true;
            if (t.is(k - 1, "+") && t.is(k - 2, "+") || t.is(k - 1, "-") && t.is(k - 2, "-")) return true;
            int q = k + 1;
            StringBuilder op = new StringBuilder();
            while (q <= to && t.kind(q) == Tokens.PUNCT && "+-*/%&|^<>?".contains(t.text(q)) && op.length() < 3) op.append(t.text(q++));
            if (!t.is(q, "=") || t.is(q + 1, "=")) continue; // not an assignment, or == / ===
            String o = op.toString();
            if (o.equals("<") || o.equals(">")) continue; // <= and >= compare
            return true;
        }
        return false;
    }

    private static String wrap(Tokens t, String code, LoopScan loop) {
        int[] parts = loopParts(t, loop.loop);
        int from = parts[0];
        int to = parts[1];
        Body b = body(t, loop.loop);
        String r = "__liveUiIter";
        for (int n = 0; code.contains(r); n++) r = "__liveUiIter" + n;
        // Head bindings the body reads come in as parameters (each iteration's own). A counter of a classic
        // for (let i …; …; i++) that the body moves goes back out through a carrier (try/finally covers every exit),
        // so the loop's update and test see it, as with the language's copy at the end of each iteration.
        List<String> params = new ArrayList<>();
        for (String name : headNames(t, parts)) {
            for (int k = from; k <= to; k++) if (t.isWord(k, name) && t.isReference(k)) { params.add(name); break; }
        }
        List<String> moved = new ArrayList<>();
        if (parts[3] == 1) for (String name : params) if (assigns(t, name, from, to)) moved.add(name);
        StringBuilder declare = new StringBuilder();
        StringBuilder save = new StringBuilder();
        StringBuilder restore = new StringBuilder();
        for (int n = 0; n < moved.size(); n++) {
            String carrier = r + "$" + n;
            declare.append(n == 0 ? "let " : ", ").append(carrier);
            save.append(carrier).append(" = ").append(moved.get(n)).append("; ");
            restore.append(' ').append(moved.get(n)).append(" = ").append(carrier).append(';');
        }
        if (declare.length() > 0) declare.append("; ");
        String args = String.join(", ", params);
        boolean dispatch = !b.breaks.isEmpty() || !b.continues.isEmpty() || !b.returns.isEmpty();
        String call = (b.awaits ? "await (async (" : "((") + args + ") => {" + (moved.isEmpty() ? "" : " try {");
        String open = "{ " + declare + (dispatch ? "const " + r + " = " : "") + call;
        String close = (moved.isEmpty() ? "" : "} finally { " + save + "}") + "})(" + args + ");" + restore
                + (dispatch ? " if (" + r + " !== void 0) { " + (b.breaks.isEmpty() ? "" : "if (" + r + " === 0) break; ")
                + (b.continues.isEmpty() ? "" : "if (" + r + " === 1) continue; ") + (b.returns.isEmpty() ? "" : "return " + r + ".v; ") + "}" : "") + " }";
        List<int[]> spans = new ArrayList<>(); // {start, end, index into texts}
        List<String> texts = new ArrayList<>();
        java.util.function.BiConsumer<int[], String> edit = (span, text) -> { spans.add(new int[] {span[0], span[1], texts.size()}); texts.add(text); };
        if (t.is(from, "{") && t.match(from) == to) {
            edit.accept(new int[] {t.start(from), t.end(from)}, open);
            edit.accept(new int[] {t.start(to), t.end(to)}, close);
        } else {
            edit.accept(new int[] {t.start(from), t.start(from)}, open + " ");
            edit.accept(new int[] {t.end(to), t.end(to)}, " " + close);
        }
        for (int k : b.breaks) edit.accept(new int[] {t.start(k), t.end(t.kind(k + 1) == Tokens.WORD && t.line(k + 1) == t.line(k) ? k + 1 : k)}, "return 0");
        for (int k : b.continues) edit.accept(new int[] {t.start(k), t.end(t.kind(k + 1) == Tokens.WORD && t.line(k + 1) == t.line(k) ? k + 1 : k)}, "return 1");
        for (int k : b.returns) {
            if (t.is(k + 1, ";") || t.is(k + 1, "}") || t.line(k + 1) != t.line(k) || k + 1 > to) {
                edit.accept(new int[] {t.start(k), t.end(k)}, "return { v: void 0 }");
            } else {
                int e = t.statementEnd(k);
                int last = t.is(e, ";") ? e - 1 : e;
                edit.accept(new int[] {t.end(k), t.end(k)}, " { v: (");
                edit.accept(new int[] {t.end(last), t.end(last)}, ") }");
            }
        }
        // Last first; at one offset a replacement goes before an insertion, so the insertion lands in front of it.
        spans.sort((x, y) -> x[0] != y[0] ? Integer.compare(y[0], x[0]) : Integer.compare(y[1] - y[0], x[1] - x[0]));
        StringBuilder out = new StringBuilder(code);
        for (int[] span : spans) out.replace(span[0], span[1], texts.get(span[2]));
        return out.toString();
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
        private final List<Integer> offsets = new ArrayList<>();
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
                    add(s.substring(start, Math.min(i + 1, n)), LITERAL, startLine, start);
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
                    add(s.substring(start, Math.min(i, n)), LITERAL, startLine, start);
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
                    add(s.substring(start, Math.min(i, n)), LITERAL, startLine, start);
                    continue;
                }
                if (Character.isJavaIdentifierStart(c) || c == '\\') {
                    while (i < n && (Character.isJavaIdentifierPart(s.charAt(i)) || s.charAt(i) == '\\')) {
                        if (s.charAt(i) == '\\') i += 6; else i++;
                    }
                    add(s.substring(start, Math.min(i, n)), WORD, startLine, start);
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
                    add(s.substring(start, i), LITERAL, startLine, start);
                    continue;
                }
                String p;
                if (s.startsWith("=>", i)) p = "=>";
                else if (s.startsWith("...", i)) p = "...";
                else if (s.startsWith("?.", i) && !(i + 2 < n && Character.isDigit(s.charAt(i + 2)))) p = "?.";
                else p = String.valueOf(c);
                if (p.equals("{")) braces.push(Boolean.FALSE);
                else if (p.equals("}") && !braces.isEmpty()) braces.pop();
                add(p, PUNCT, startLine, start);
                i += p.length();
            }
            matchBrackets();
        }

        private void add(String s, int kind, int line, int offset) { text.add(s); kinds.add(kind); lines.add(line); offsets.add(offset); }

        /** Character offset of token {@code k} in the source, and the offset just after it. */
        int start(int k) { return offsets.get(k); }
        int end(int k) { return offsets.get(k) + text.get(k).length(); }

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

        /** Is closure {@code c} called where it is made: {@code (c)(…)}, {@code await (async (…) => {…})(…)}? */
        boolean invokedAtOnce(int[] c) {
            int open = c[0] - 1;
            if (!is(open, "(") || match(open) != c[1] + 1) return false;
            return is(c[1] + 2, "(");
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
