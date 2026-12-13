// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/** Literal, bounded source operations. LiveUiActions owns the workspace lock and all writes. */
final class LiveUiSource {
    private LiveUiSource() {}
    private static final int MAX_SCAN_BYTES = 16 * 1024 * 1024;
    private static final int MAX_EDIT_BYTES = 32 * 1024;

    private static final Pattern STATIC_ID = Pattern.compile(
            "\\btestID[\\t ]*=[\\t ]*([\"'])([A-Za-z][A-Za-z_-]{2,47})\\1");

    /** Navigational hints only. Emit no view contents, unknown ids or ambiguous locations.
     * A source match never grants edit rights or establishes that this code is active. */
    static List<String> locate(LiveUiWorkspace ws, List<String> controls) throws Exception {
        if (controls.isEmpty() || controls.size() > 12) return List.of();
        Set<String> want = new HashSet<>(controls);
        Map<String, String> found = new HashMap<>();
        Set<String> ambiguous = new HashSet<>();
        int scanned = 0;
        for (String path : ws.paths("")) {
            if (!(path.endsWith(".tsx") || path.endsWith(".jsx"))) continue;
            byte[] data = ws.read(path);
            if (data == null) return List.of();
            scanned += data.length;
            if (scanned > MAX_SCAN_BYTES) return List.of();
            String source = LiveUiActions.utf8(path, data);
            if (!source.contains("testID")) continue;
            var match = STATIC_ID.matcher(source);
            int pos = 0, line = 1;
            while (match.find()) {
                String id = match.group(2);
                if (!want.contains(id)) continue;
                while (pos < match.start()) {
                    char c = source.charAt(pos++);
                    if (newline(c) && !(c == '\n' && pos > 1 && source.charAt(pos - 2) == '\r')) line++;
                }
                if (found.put(id, path + ":" + line) != null) ambiguous.add(id);
            }
        }
        List<String> result = new ArrayList<>();
        for (String id : controls) {
            if (!ambiguous.contains(id) && found.containsKey(id)) result.add(id + " " + found.remove(id));
        }
        return result;
    }

    private static HotPatchRejected invalid(String detail) {
        return new HotPatchRejected("LIVE_UI_ARG_INVALID", detail);
    }

    private static void only(JSONObject args, String... fields) throws Exception {
        Set<String> allowed = Set.of(fields);
        for (var keys = args.keys(); keys.hasNext();) {
            if (!allowed.contains(keys.next())) throw invalid("unexpected source parameter");
        }
    }

    private static String string(JSONObject args, String key) throws Exception {
        Object v = args.opt(key);
        if (!(v instanceof String s) || !StandardCharsets.UTF_8.newEncoder().canEncode(s)) throw invalid(key);
        return s;
    }

    static String path(JSONObject args) throws Exception {
        return LiveUiWorkspace.checkPath(string(args, "path"));
    }

    private static int number(JSONObject args, String key, int low, int high, int fallback) throws Exception {
        if (!args.has(key)) return fallback;
        Object v = args.opt(key);
        if (!(v instanceof Integer || v instanceof Long)) throw invalid(key);
        long n = ((Number) v).longValue();
        if (n < low || n > high) throw invalid(key);
        return (int) n;
    }

    private static int budget(JSONObject args) throws Exception {
        return number(args, "maxBytes", 512, 8192, 4096);
    }

    private static boolean newline(int c) {
        return c == '\n' || c == '\r' || c == 0x2028 || c == 0x2029;
    }

    private static int nextLine(String s, int i) {
        while (i < s.length() && !newline(s.charAt(i))) i++;
        if (i == s.length()) return i;
        return i + (s.startsWith("\r\n", i) ? 2 : 1);
    }

    static JSONObject search(LiveUiWorkspace ws, JSONObject args) throws Exception {
        only(args, "query", "prefix", "limit", "maxBytes");
        String q = string(args, "query");
        if (q.isEmpty() || q.getBytes(StandardCharsets.UTF_8).length > 128
                || q.chars().anyMatch(LiveUiSource::newline)) throw invalid("query");
        int limit = number(args, "limit", 1, 40, 8);
        int remaining = budget(args);
        String prefix = args.has("prefix") ? string(args, "prefix") : "";
        int scanned = 0;
        JSONArray matches = new JSONArray();
        JSONObject result = new JSONObject().put("matches", matches);
        for (String key : ws.paths(prefix)) {
            byte[] data = ws.read(key);
            if (data == null) throw new HotPatchRejected("LIVE_UI_FILE_MISSING", key);
            scanned += data.length;
            if (scanned > MAX_SCAN_BYTES)
                throw new HotPatchRejected("LIVE_UI_SEARCH_TOO_WIDE", "narrow the directory prefix");
            String text = LiveUiActions.utf8(key, data);
            int line = 1, from = 0;
            // Advance directly between matching lines. Never interpret the query as code or a pattern.
            for (int at = text.indexOf(q); at >= 0; at = text.indexOf(q, from)) {
                if (matches.length() == limit) return result.put("truncated", true);
                int next = nextLine(text, from);
                while (at >= next) {
                    from = next;
                    next = nextLine(text, from);
                    line++;
                }
                int end = next;
                while (end > from && newline(text.charAt(end - 1))) end--;
                int left = text.offsetByCodePoints(at, -Math.min(30, text.codePointCount(from, at)));
                int after = at + q.length();
                int right = text.offsetByCodePoints(after, Math.min(52, text.codePointCount(after, end)));
                String snippet = text.substring(left, right);
                remaining -= snippet.getBytes(StandardCharsets.UTF_8).length;
                if (remaining < 0) return result.put("truncated", true);
                JSONObject row = new JSONObject().put("path", key).put("line", line).put("text", snippet);
                if (left != from || right != end) row.put("clipped", true);
                matches.put(row);
                from = next;
                line++;
            }
        }
        return result.put("truncated", false);
    }

    static JSONObject slice(String key, String text, String sha, JSONObject args) throws Exception {
        only(args, "path", "start", "count", "offset", "maxBytes");
        int start = number(args, "start", 1, LiveUiWorkspace.MAX_FILE_BYTES, 1);
        int count = number(args, "count", 1, 200, 40);
        int offset = number(args, "offset", 0, LiveUiWorkspace.MAX_FILE_BYTES, 0);
        int remaining = budget(args);
        int total = 0, from = -1;
        for (int i = 0; i < text.length(); i = nextLine(text, i)) {
            if (++total == start) from = i;
        }
        if (text.isEmpty() && start == 1 && offset == 0) from = 0;
        int pos = from + offset;
        if (from < 0 || (offset > 0 && (pos >= nextLine(text, from) || Character.isLowSurrogate(text.charAt(pos))
                || text.startsWith("\r\n", pos - 1)))) throw invalid("invalid start or offset");
        int cursor = pos, line = start, lineStart = from;
        while (cursor < text.length() && line < start + count) {
            int c = text.codePointAt(cursor);
            boolean crlf = text.startsWith("\r\n", cursor);
            int bytes = crlf ? 2 : c < 0x80 ? 1 : c < 0x800 ? 2 : c < 0x10000 ? 3 : 4;
            if (bytes > remaining) break;
            remaining -= bytes;
            cursor += crlf ? 2 : Character.charCount(c);
            if (newline(c)) {
                lineStart = cursor;
                line++;
            }
        }
        JSONObject result = new JSONObject().put("path", key).put("sha256", sha).put("start", start)
                .put("totalLines", total).put("content", text.substring(pos, cursor)).put("truncated", cursor < text.length());
        if (cursor < text.length()) result.put("nextStart", line).put("nextOffset", cursor - lineStart);
        return result;
    }

    private record Span(int start, int end, String replacement) {}

    static String edit(String text, String sha, JSONObject args) throws Exception {
        only(args, "path", "expectSha256", "edits");
        String expected = string(args, "expectSha256");
        if (!expected.matches("[0-9a-f]{64}")) throw invalid("expectSha256");
        if (!expected.equals(sha)) throw new HotPatchRejected("LIVE_UI_WRITE_CONFLICT", "read the current file again");
        JSONArray edits = args.optJSONArray("edits");
        if (edits == null || edits.length() < 1 || edits.length() > 32) throw invalid("edits");
        List<Span> spans = new ArrayList<>();
        int remaining = MAX_EDIT_BYTES;
        for (int i = 0; i < edits.length(); i++) {
            JSONObject edit = edits.optJSONObject(i);
            if (edit == null) throw invalid("edit");
            only(edit, "before", "after");
            String before = string(edit, "before"), after = string(edit, "after");
            remaining -= before.getBytes(StandardCharsets.UTF_8).length + after.getBytes(StandardCharsets.UTF_8).length;
            if (before.isEmpty() || remaining < 0) throw invalid("empty before or edit payload too large");
            int at = text.indexOf(before);
            if (at < 0) throw new HotPatchRejected("LIVE_UI_MATCH_MISSING", "edit " + i);
            if (text.indexOf(before, at + 1) >= 0) throw new HotPatchRejected("LIVE_UI_MATCH_AMBIGUOUS", "edit " + i);
            spans.add(new Span(at, at + before.length(), after));
        }
        spans.sort(Comparator.comparingInt(Span::start));
        StringBuilder out = new StringBuilder(text.length());
        int cursor = 0;
        for (Span span : spans) {
            if (span.start < cursor) throw new HotPatchRejected("LIVE_UI_EDITS_OVERLAP", "specify disjoint edits");
            out.append(text, cursor, span.start).append(span.replacement);
            cursor = span.end;
        }
        return out.append(text, cursor, text.length()).toString();
    }
}
