// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;

/**
 * The resident micro-linker (Live-OS spec §4.3): turns one evolve-kit module source back into the
 * {@code __d(function(g,r,i,a,m,e,d){…},id,[deps]);} line Metro would emit for it, against the base build's link
 * table. It is the exact inverse of {@code build-evolve-kit.cjs} (which turned {@code r(d[N])} into
 * {@code r("path key")}); {@code system/agent-app/scripts/build-evolve-kit.cjs} carries the same algorithm in
 * JavaScript and the golden vectors in {@code flavors/haipro/tests/fixtures/liveos-hotpatch/} pin both.
 *
 * <p>Module source format (one file per first-party module in the kit, or written by the Agent):
 * <pre>
 * // @module src/minusone/MinusOneFeedRoot.tsx
 * // @factory function(g,r,i,a,m,e,d)          optional; Metro's minifier renames unused parameters (_r, _e, _d)
 * // @deps ["node_modules/react/index.js",…]   optional; the base's dependency order, kept so ids stay put
 * …body: production JS where a dependency is written r("path key") (call) or d["path key"] (bare map entry)…
 * </pre>
 *
 * <p>Only three structural gates (owner's 2026-12-10 decision, no syntax checker): brackets and quotes balance,
 * the output is a single {@code __d(} line, and every dependency is in the link table or the overlay set. A
 * {@code r("…")} inside a string, template text, comment or regular expression is text, never a link. Newlines
 * in the body are kept as U+2028 (a JavaScript line terminator, so ASI and {@code //} comments behave exactly as
 * before) or, inside template text, as the escape {@code \n}: the overlay stays one line per module, which is
 * what {@code overlayTextCheck} requires.
 */
final class MicroLinker {
    static final int SEGMENT_MASK = (1 << 30) - 1;
    static final long APP_BASE = 1L << 30;
    static final String DEFAULT_FACTORY = "function(g,r,i,a,m,e,d)";
    private static final int MAX_SALT = 64;
    private static final int MAX_SOURCE_CHARS = 4 * 1024 * 1024;

    /** The base build's {@code path key → module id} map (vendor + app). */
    static final class LinkTable {
        final Map<String, Long> ids;
        private final Map<Long, String> owners = new HashMap<>();

        LinkTable(Map<String, Long> ids) {
            this.ids = Collections.unmodifiableMap(new LinkedHashMap<>(ids));
            for (Map.Entry<String, Long> e : ids.entrySet()) owners.put(e.getValue(), e.getKey());
        }

        Long id(String key) { return ids.get(key); }
        String owner(long id) { return owners.get(id); }
        boolean has(String key) { return ids.containsKey(key); }
        int size() { return ids.size(); }
    }

    /** Overlay-set lookups a link needs: new modules the set already defines, and their ids. */
    interface Overlay {
        /** Id of a module the overlay set defines that the base does not, or null. */
        Long newModuleId(String key);
        /** Key of the overlay's new module that owns {@code id}, or null. */
        String newModuleOwner(long id);
    }

    static final Overlay NO_OVERLAY = new Overlay() {
        public Long newModuleId(String key) { return null; }
        public String newModuleOwner(long id) { return null; }
    };

    /** One linked module. {@code definition} has no trailing newline. */
    static final class Linked {
        final String key;
        final long id;
        final boolean isNew;
        final List<String> depKeys;
        final long[] depIds;
        final String definition;

        Linked(String key, long id, boolean isNew, List<String> depKeys, long[] depIds, String definition) {
            this.key = key; this.id = id; this.isNew = isNew;
            this.depKeys = Collections.unmodifiableList(depKeys); this.depIds = depIds; this.definition = definition;
        }
    }

    /** The parsed header of a module source. */
    static final class Source {
        final String key;
        final String factory;
        final String[] params;
        final List<String> deps;   // null when the source has no @deps line
        final String body;

        Source(String key, String factory, String[] params, List<String> deps, String body) {
            this.key = key; this.factory = factory; this.params = params; this.deps = deps; this.body = body;
        }

        String requireName() { return params[1]; }
        String depMapName() { return params[6]; }
    }

    private final LinkTable table;

    MicroLinker(LinkTable table) { this.table = table; }

    LinkTable table() { return table; }

    Linked link(String moduleSource) throws HotPatchRejected { return link(moduleSource, table, NO_OVERLAY); }

    /** Single module: parse the header, link {@code r("key")} to {@code r(d[i])}, wrap in {@code __d(…)}. */
    static Linked link(String moduleSource, LinkTable table) throws HotPatchRejected {
        return link(moduleSource, table, NO_OVERLAY);
    }

    static Linked link(String moduleSource, LinkTable table, Overlay overlay) throws HotPatchRejected {
        Source source = parse(moduleSource);
        String key = source.key;
        boolean isNew = !table.has(key);
        long selfId;
        if (!isNew) {
            selfId = table.id(key);
        } else {
            if (isVendorKey(key)) {
                throw new HotPatchRejected("HOTPATCH_NEW_VENDOR_MODULE", key + " is a third-party module the base does not have: that needs a full build");
            }
            Long known = overlay.newModuleId(key);
            selfId = known != null ? known : placeNewModule(key, table, overlay);
        }
        List<String> deps = new ArrayList<>();
        Map<String, Integer> index = new HashMap<>();
        if (source.deps != null) {
            for (String dep : source.deps) {
                if (index.containsKey(dep)) throw new HotPatchRejected("HOTPATCH_MODULE_HEADER", "@deps lists " + dep + " twice");
                index.put(dep, deps.size());
                deps.add(dep);
            }
        }
        Rewrite rewrite = new Rewrite(source.requireName(), source.depMapName(), Mode.LINK);
        rewrite.linkKey = dep -> {
            Integer at = index.get(dep);
            if (at == null) {
                at = deps.size();
                index.put(dep, at);
                deps.add(dep);
            }
            return at;
        };
        String body = rewrite.run(source.body);
        long[] depIds = new long[deps.size()];
        for (int k = 0; k < deps.size(); k++) {
            String dep = deps.get(k);
            Long id = table.id(dep);
            if (id == null) id = dep.equals(key) && isNew ? Long.valueOf(selfId) : overlay.newModuleId(dep);
            if (id == null) {
                throw new HotPatchRejected("HOTPATCH_DEP_UNKNOWN", key + " depends on " + dep + ", which is neither in the base nor in the overlay set");
            }
            depIds[k] = id;
        }
        for (int n : rewrite.numericIndexes) {
            if (n >= deps.size()) throw new HotPatchRejected("HOTPATCH_DEP_INDEX", key + " uses " + source.depMapName() + "[" + n + "] but has " + deps.size() + " dependencies");
        }
        StringBuilder out = new StringBuilder(body.length() + 64 + deps.size() * 12);
        out.append("__d(").append(source.factory).append('{').append(body).append("},").append(selfId).append(",[");
        for (int k = 0; k < depIds.length; k++) {
            if (k > 0) out.append(',');
            out.append(depIds[k]);
        }
        out.append("]);");
        String definition = out.toString();
        if (definition.indexOf('\n') >= 0 || definition.indexOf('\r') >= 0) {
            throw new HotPatchRejected("HOTPATCH_NOT_DEFINITION", key + ": the linked definition is not a single line");
        }
        return new Linked(key, selfId, isNew, deps, depIds, definition);
    }

    /** Parses the {@code // @module}, {@code // @factory} and {@code // @deps} header. */
    static Source parse(String moduleSource) throws HotPatchRejected {
        if (moduleSource == null || moduleSource.isEmpty()) throw new HotPatchRejected("HOTPATCH_MODULE_HEADER", "empty module source");
        if (moduleSource.length() > MAX_SOURCE_CHARS) throw new HotPatchRejected("HOTPATCH_MODULE_TOO_LARGE", moduleSource.length() + " chars");
        String text = normalizeNewlines(moduleSource);
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        String key = null, factory = DEFAULT_FACTORY;
        List<String> deps = null;
        int pos = 0;
        boolean first = true;
        while (pos < text.length()) {
            int end = text.indexOf('\n', pos);
            String line = end < 0 ? text.substring(pos) : text.substring(pos, end);
            if (first) {
                if (!line.startsWith("// @module ")) throw new HotPatchRejected("HOTPATCH_MODULE_HEADER", "the first line must be '// @module <path key>'");
                key = stripTrailing(line.substring("// @module ".length()));
                first = false;
            } else if (line.startsWith("// @factory ")) {
                factory = stripTrailing(line.substring("// @factory ".length()));
            } else if (line.startsWith("// @deps ")) {
                deps = parseDeps(line.substring("// @deps ".length()));
            } else {
                break;
            }
            pos = end < 0 ? text.length() : end + 1;
        }
        checkKey(key);
        String[] params = parseFactory(factory);
        String body = text.substring(pos);
        if (body.endsWith("\n")) body = body.substring(0, body.length() - 1);
        return new Source(key, "function(" + String.join(",", params) + ")", params, deps, body);
    }

    static void checkKey(String key) throws HotPatchRejected {
        if (key == null || key.isEmpty() || key.length() > 1024) throw new HotPatchRejected("HOTPATCH_MODULE_HEADER", "missing path key");
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '"' || c == '\\' || c == '\u2028' || c == '\u2029') {
                throw new HotPatchRejected("HOTPATCH_MODULE_HEADER", "path key has a control, quote or backslash character");
            }
        }
        // Project-relative ("../assistant/design-system/…" is a real watch-folder key); never a file path here.
        if (key.startsWith("/")) throw new HotPatchRejected("HOTPATCH_MODULE_HEADER", "path key must be project-relative: " + key);
    }

    private static List<String> parseDeps(String json) throws HotPatchRejected {
        try {
            JSONArray array = new JSONArray(json.trim());
            List<String> deps = new ArrayList<>(array.length());
            for (int k = 0; k < array.length(); k++) {
                Object value = array.get(k);
                if (!(value instanceof String)) throw new HotPatchRejected("HOTPATCH_MODULE_HEADER", "@deps entries must be path keys");
                checkKey((String) value);
                deps.add((String) value);
            }
            return deps;
        } catch (JSONException bad) {
            throw new HotPatchRejected("HOTPATCH_MODULE_HEADER", "@deps is not a JSON array of path keys");
        }
    }

    private static String[] parseFactory(String factory) throws HotPatchRejected {
        String f = factory.replace(" ", "");
        if (!f.startsWith("function(") || !f.endsWith(")")) throw new HotPatchRejected("HOTPATCH_MODULE_HEADER", "@factory must be function(g,r,i,a,m,e,d)");
        String[] params = f.substring("function(".length(), f.length() - 1).split(",", -1);
        if (params.length != 7) throw new HotPatchRejected("HOTPATCH_MODULE_HEADER", "@factory takes exactly 7 parameters");
        Set<String> seen = new java.util.HashSet<>();
        for (String p : params) {
            if (!isIdentifier(p) || !seen.add(p)) throw new HotPatchRejected("HOTPATCH_MODULE_HEADER", "@factory parameter '" + p + "' is not a distinct identifier");
        }
        return params;
    }

    static boolean isVendorKey(String key) { return key.startsWith("node_modules/") || key.startsWith("\0"); }

    static long fnv1a32(String s) {
        long h = 0x811c9dc5L;
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) { h ^= (b & 0xff); h = (h * 0x01000193L) & 0xffffffffL; }
        return h;
    }

    /** The id the Mac build gives a new first-party module at salt 0: {@code APP_BASE + (fnv1a32(key) & 0x3fffffff)}. */
    static long pathHashId(String key) {
        return (isVendorKey(key) ? 0 : APP_BASE) + (fnv1a32(key) & SEGMENT_MASK);
    }

    /** Mac rule ({@code split-bundle.cjs}): on a collision re-hash {@code key#1}, {@code key#2}, … until free. */
    static long placeNewModule(String key, LinkTable table, Overlay overlay) throws HotPatchRejected {
        for (int salt = 0; salt <= MAX_SALT; salt++) {
            long id = APP_BASE + (fnv1a32(salt == 0 ? key : key + "#" + salt) & SEGMENT_MASK);
            String owner = table.owner(id);
            if (owner == null) owner = overlay.newModuleOwner(id);
            if (owner == null || owner.equals(key)) return id;
        }
        throw new HotPatchRejected("HOTPATCH_ID_COLLISION", "cannot place new module " + key);
    }

    // ------------------------------------------------------------------------------------------------ scanner

    enum Mode { LINK, INVERT }

    interface KeyIndex { int indexOf(String key) throws HotPatchRejected; }
    interface IndexKey { String keyOf(int index) throws HotPatchRejected; }

    /**
     * One pass over a factory body that knows strings, template literals (and their {@code ${…}} code), comments
     * and regular expression literals. In {@link Mode#LINK} it rewrites {@code R("key")} → {@code R(D[i])} and
     * {@code D["key"]} → {@code D[i]} and normalises newlines; in {@link Mode#INVERT} (tests; the kit builder
     * does this in JavaScript) {@code R(D[N])} → {@code R("key")} and {@code D[N]} → {@code D["key"]}. Only code
     * context is rewritten, and a name after {@code .} is a property, never the factory parameter.
     */
    static final class Rewrite {
        private final String require, depMap;
        private final Mode mode;
        KeyIndex linkKey;
        IndexKey invertKey;
        final List<Integer> numericIndexes = new ArrayList<>();

        private String s;
        private int i;
        private StringBuilder out;
        /** Kind of the last significant token, for regex-versus-division. */
        private int lastKind = K_NONE;
        private String lastWord = "";
        private String lastPunct = "";

        private static final int K_NONE = 0, K_WORD = 1, K_NUMBER = 2, K_PUNCT = 3, K_LITERAL = 4, K_CLOSE = 5;
        private static final Set<String> REGEX_KEYWORDS = Set.of("return", "typeof", "instanceof", "in", "of", "new", "delete",
                "void", "throw", "case", "do", "else", "yield", "await");

        Rewrite(String require, String depMap, Mode mode) {
            this.require = require; this.depMap = depMap; this.mode = mode;
        }

        String run(String body) throws HotPatchRejected {
            s = mode == Mode.LINK ? normalizeNewlines(body) : body;
            i = 0;
            out = new StringBuilder(s.length() + 32);
            // Bracket stack: '(' '[' '{' and '$' for a template substitution's opening "${".
            Deque<Character> stack = new ArrayDeque<>();
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == '\n') { out.append(mode == Mode.LINK ? '\u2028' : '\n'); i++; continue; }
                if (isSpace(c)) { out.append(c); i++; continue; }
                if (c == '/' && peek(1) == '/') { lineComment(); continue; }
                if (c == '/' && peek(1) == '*') { blockComment(); continue; }
                if (c == '\'' || c == '"') { string(c); lastKind = K_LITERAL; continue; }
                if (c == '`') { out.append(c); i++; if (template(stack)) continue; lastKind = K_LITERAL; continue; }
                if (c == '/') {
                    if (regexAllowed()) { regex(); lastKind = K_LITERAL; continue; }
                    punct(c); continue;
                }
                if (isIdentStart(c)) { word(); continue; }
                if (c >= '0' && c <= '9' || (c == '.' && isDigit(peek(1)))) { number(); continue; }
                if (c == '(' || c == '[' || c == '{') { stack.push(c); out.append(c); i++; lastKind = K_PUNCT; lastPunct = String.valueOf(c); continue; }
                if (c == ')' || c == ']' || c == '}') {
                    if (stack.isEmpty()) throw unbalanced("unexpected '" + c + "'");
                    char open = stack.pop();
                    if (open == '$') {
                        if (c != '}') throw unbalanced("template substitution closed by '" + c + "'");
                        out.append(c); i++;
                        // Back in template text: continue that literal.
                        if (template(stack)) continue;
                        lastKind = K_LITERAL;
                        continue;
                    }
                    if ((c == ')' && open != '(') || (c == ']' && open != '[') || (c == '}' && open != '{')) {
                        throw unbalanced("'" + open + "' closed by '" + c + "'");
                    }
                    out.append(c); i++;
                    lastKind = c == '}' ? K_PUNCT : K_CLOSE;
                    lastPunct = String.valueOf(c);
                    continue;
                }
                punct(c);
            }
            if (!stack.isEmpty()) throw unbalanced("unclosed '" + (stack.peek() == '$' ? "${" : String.valueOf(stack.peek())) + "'");
            return out.toString();
        }

        private char peek(int ahead) { return i + ahead < s.length() ? s.charAt(i + ahead) : '\0'; }

        private void punct(char c) {
            // Operator runs ("++", "=>", "&&") are tracked so "a++ / b" stays a division.
            if (lastKind == K_PUNCT && i > 0 && s.charAt(i - 1) == lastPunct.charAt(lastPunct.length() - 1)) lastPunct += c;
            else lastPunct = String.valueOf(c);
            out.append(c); i++;
            lastKind = K_PUNCT;
        }

        private boolean regexAllowed() {
            switch (lastKind) {
                case K_NONE: return true;
                case K_WORD: return REGEX_KEYWORDS.contains(lastWord);
                case K_NUMBER: case K_LITERAL: case K_CLOSE: return false;
                default:
                    return !(lastPunct.endsWith("++") || lastPunct.endsWith("--"));
            }
        }

        private void lineComment() {
            int end = i;
            while (end < s.length() && s.charAt(end) != '\n') end++;
            out.append(s, i, end);
            i = end; // the newline itself is emitted by the main loop (U+2028 still ends the comment)
        }

        private void blockComment() throws HotPatchRejected {
            int end = s.indexOf("*/", i + 2);
            if (end < 0) throw unbalanced("unterminated comment");
            String text = s.substring(i, end + 2);
            out.append(mode == Mode.LINK ? text.replace('\n', '\u2028') : text);
            i = end + 2;
        }

        private void string(char quote) throws HotPatchRejected {
            int start = i;
            i++;
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == '\\') { i += 2; continue; }
                if (c == quote) { i++; String text = s.substring(start, i); out.append(mode == Mode.LINK ? text.replace('\n', '\u2028') : text); return; }
                if (c == '\n' && (i == 0 || s.charAt(i - 1) != '\\')) throw unbalanced("unterminated string");
                i++;
            }
            throw unbalanced("unterminated string");
        }

        /**
         * Template text up to the closing backtick (returns false) or a {@code ${} (pushes '$', returns true so the
         * main loop scans the substitution as code).
         */
        private boolean template(Deque<Character> stack) throws HotPatchRejected {
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == '\\') {
                    out.append(c);
                    if (i + 1 < s.length()) out.append(mode == Mode.LINK && s.charAt(i + 1) == '\n' ? '\u2028' : s.charAt(i + 1));
                    i += 2;
                    continue;
                }
                if (c == '`') { out.append(c); i++; return false; }
                if (c == '$' && peek(1) == '{') { out.append("${"); i += 2; stack.push('$'); lastKind = K_PUNCT; lastPunct = "{"; return true; }
                if (c == '\n' && mode == Mode.LINK) { out.append("\\n"); i++; continue; }
                out.append(c); i++;
            }
            throw unbalanced("unterminated template literal");
        }

        private void regex() throws HotPatchRejected {
            int start = i;
            i++;
            boolean inClass = false;
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == '\n') throw unbalanced("unterminated regular expression");
                if (c == '\\') { i += 2; continue; }
                if (c == '[') inClass = true;
                else if (c == ']') inClass = false;
                else if (c == '/' && !inClass) {
                    i++;
                    while (i < s.length() && isIdentPart(s.charAt(i))) i++;
                    out.append(s, start, i);
                    return;
                }
                i++;
            }
            throw unbalanced("unterminated regular expression");
        }

        private void number() {
            int start = i;
            while (i < s.length() && (isIdentPart(s.charAt(i)) || s.charAt(i) == '.'
                    || ((s.charAt(i) == '+' || s.charAt(i) == '-') && (s.charAt(i - 1) == 'e' || s.charAt(i - 1) == 'E') && !isHexPrefix(start)))) i++;
            out.append(s, start, i);
            lastKind = K_NUMBER;
        }

        private boolean isHexPrefix(int start) {
            return start + 1 < s.length() && s.charAt(start) == '0' && (s.charAt(start + 1) == 'x' || s.charAt(start + 1) == 'X');
        }

        private void word() throws HotPatchRejected {
            int start = i;
            while (i < s.length() && isIdentPart(s.charAt(i))) i++;
            String name = s.substring(start, i);
            boolean property = lastKind == K_PUNCT && lastPunct.endsWith(".") && !lastPunct.endsWith("...");
            boolean done = false;
            if (!property) {
                if (name.equals(require)) done = mode == Mode.LINK ? linkCall(name) : invertCall(name);
                if (!done && name.equals(depMap)) done = mode == Mode.LINK ? linkIndex(name) : invertIndex(name);
            }
            if (!done) out.append(name);
            lastKind = K_WORD;
            lastWord = name;
            if (done) { lastKind = K_CLOSE; }
        }

        private int skipSpaces(int at) {
            while (at < s.length() && isSpace(s.charAt(at))) at++;
            return at;
        }

        /** {@code R ( "key" )} at {@link #i} (after the name). */
        private boolean linkCall(String name) throws HotPatchRejected {
            int at = skipSpaces(i);
            if (at >= s.length() || s.charAt(at) != '(') return false;
            at = skipSpaces(at + 1);
            if (at < s.length() && (s.charAt(at) == '"' || s.charAt(at) == '\'')) {
                int[] end = new int[1];
                String key = literalKey(at, end);
                int close = skipSpaces(end[0]);
                if (close >= s.length() || s.charAt(close) != ')') return false;
                int index = linkKey.indexOf(key);
                out.append(name).append('(').append(depMap).append('[').append(index).append("])");
                i = close + 1;
                return true;
            }
            // r(d[N]) left numeric: kept, but the index must exist once linked.
            if (s.startsWith(depMap, at) && !isIdentPart(charAt(at + depMap.length()))) {
                int after = skipSpaces(at + depMap.length());
                if (charAt(after) == '[') {
                    int digits = skipSpaces(after + 1), d = digits;
                    while (isDigit(charAt(d))) d++;
                    if (d > digits) {
                        int close = skipSpaces(d);
                        if (charAt(close) == ']') numericIndexes.add(Integer.parseInt(s.substring(digits, d)));
                    }
                }
            }
            return false;
        }

        /** {@code D [ "key" ]} or a numeric {@code D[N]} at {@link #i}. */
        private boolean linkIndex(String name) throws HotPatchRejected {
            int at = skipSpaces(i);
            if (charAt(at) != '[') return false;
            at = skipSpaces(at + 1);
            if (charAt(at) == '"' || charAt(at) == '\'') {
                int[] end = new int[1];
                String key = literalKey(at, end);
                int close = skipSpaces(end[0]);
                if (charAt(close) != ']') return false;
                int index = linkKey.indexOf(key);
                out.append(name).append('[').append(index).append(']');
                i = close + 1;
                return true;
            }
            int d = at;
            while (isDigit(charAt(d))) d++;
            if (d > at && charAt(skipSpaces(d)) == ']') numericIndexes.add(Integer.parseInt(s.substring(at, d)));
            return false;
        }

        private String literalKey(int at, int[] end) throws HotPatchRejected {
            char quote = s.charAt(at);
            int close = at + 1;
            while (close < s.length() && s.charAt(close) != quote) {
                char c = s.charAt(close);
                if (c == '\\' || c == '\n') throw new HotPatchRejected("HOTPATCH_DEP_KEY_INVALID", "a dependency key must be a plain string");
                close++;
            }
            if (close >= s.length()) throw unbalanced("unterminated string");
            String key = s.substring(at + 1, close);
            checkKey(key);
            end[0] = close + 1;
            return key;
        }

        /** Exactly {@code R(D[N])} (no spaces: Metro's output). */
        private boolean invertCall(String name) throws HotPatchRejected {
            String head = "(" + depMap + "[";
            if (!s.startsWith(head, i)) return false;
            int d = i + head.length(), start = d;
            while (isDigit(charAt(d))) d++;
            if (d == start || !s.startsWith("])", d)) return false;
            String key = invertKey.keyOf(Integer.parseInt(s.substring(start, d)));
            out.append(name).append("(\"").append(key).append("\")");
            i = d + 2;
            return true;
        }

        private boolean invertIndex(String name) throws HotPatchRejected {
            if (charAt(i) != '[') return false;
            int d = i + 1, start = d;
            while (isDigit(charAt(d))) d++;
            if (d == start || charAt(d) != ']') return false;
            String key = invertKey.keyOf(Integer.parseInt(s.substring(start, d)));
            out.append(name).append("[\"").append(key).append("\"]");
            i = d + 1;
            return true;
        }

        private char charAt(int at) { return at >= 0 && at < s.length() ? s.charAt(at) : '\0'; }

        private static HotPatchRejected unbalanced(String why) {
            return new HotPatchRejected("HOTPATCH_MODULE_UNBALANCED", why);
        }
    }

    /** The kit builder's inverse ({@code r(d[N])} → {@code r("key")}), here for the round-trip host test. */
    static String invert(String factoryParams, String body, List<String> depKeys) throws HotPatchRejected {
        String[] params = parseFactory(factoryParams);
        Rewrite rewrite = new Rewrite(params[1], params[6], Mode.INVERT);
        rewrite.invertKey = n -> {
            if (n < 0 || n >= depKeys.size()) throw new HotPatchRejected("HOTPATCH_DEP_INDEX", "index " + n);
            return depKeys.get(n);
        };
        return rewrite.run(body);
    }

    static String normalizeNewlines(String text) {
        return text.indexOf('\r') < 0 ? text : text.replace("\r\n", "\n").replace('\r', '\n');
    }

    private static String stripTrailing(String text) {
        int end = text.length();
        while (end > 0 && (text.charAt(end - 1) == ' ' || text.charAt(end - 1) == '\t')) end--;
        return text.substring(0, end);
    }

    static boolean isSpace(char c) {
        return c == ' ' || c == '\t' || c == '\u000b' || c == '\f' || c == '\u00a0' || c == '\uFEFF' || c == '\u2028' || c == '\u2029'
                || (c > 0x7f && Character.getType(c) == Character.SPACE_SEPARATOR);
    }

    static boolean isDigit(char c) { return c >= '0' && c <= '9'; }

    static boolean isIdentStart(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_' || c == '$' || c == '\\'
                || (c > 0x7f && !isSpace(c) && Character.isJavaIdentifierStart(c));
    }

    static boolean isIdentPart(char c) {
        return isIdentStart(c) || isDigit(c) || (c > 0x7f && !isSpace(c) && Character.isJavaIdentifierPart(c)) || c == '\u200c' || c == '\u200d';
    }

    static boolean isIdentifier(String name) {
        if (name.isEmpty() || !isIdentStart(name.charAt(0)) || name.charAt(0) == '\\') return false;
        for (int k = 1; k < name.length(); k++) if (!isIdentPart(name.charAt(k)) || name.charAt(k) == '\\') return false;
        return true;
    }
}
