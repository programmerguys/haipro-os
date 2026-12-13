// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Optional navigation hint. Coordinates refer to the complete, hashed source, never to
 * a truncated excerpt. The caller still has to check the hash, preview and publication. */
record LiveAuthorFocus(String path, String hash, int line, int offset, String content) {
    private static final int MAX_SCAN = 2 * 1024 * 1024;
    private static final char TEMPLATE = '`';
    private static final Pattern LABEL = Pattern.compile(
            ">([^<>{}&\\r\\n\\u2028\\u2029]{3,96})</[A-Za-z]|\\baccessibilityLabel[ \\t]*=[ \\t]*([\"'])([^\"'{}<>\\\\&\\r\\n\\u2028\\u2029]{3,96})\\2");
    private static final Pattern EOL = Pattern.compile("\\r\\n|[\\r\\n\\u2028\\u2029]");
    private static final Pattern TAG = Pattern.compile("</?([A-Za-z][\\w.:-]*)");

    static LiveAuthorFocus find(LiveUiWorkspace workspace, LiveUiKit kit, Map<String, String> head,
                                String request) throws Exception {
        int remaining = MAX_SCAN, count = 0;
        LiveAuthorFocus found = null;
        for (String key : head.keySet()) {
            if (!key.endsWith(".tsx") && !key.endsWith(".jsx")) continue;
            if (++count > 8 || Files.size(workspace.file(key).toPath()) > remaining) return null;
            byte[] bytes = workspace.read(key);
            if (bytes == null || (remaining -= bytes.length) < 0) return null;
            String hash = HotPatchSigner.sha256Hex(bytes);
            if (!hash.equals(head.get(key))) return null;
            String src = LiveUiActions.utf8(key, bytes);
            Matcher match = LABEL.matcher(src);
            while (match.find()) {
                String label = match.group(1) != null ? match.group(1) : match.group(3);
                if (!mentioned(request, label)) continue;
                // Ambiguity anywhere in the candidate set invalidates the entire hint.
                if (found != null || request.indexOf(label) != request.lastIndexOf(label)
                        || src.indexOf(label) != src.lastIndexOf(label)) return null;
                found = locate(key, hash, src, match.start(), match.group(1) == null);
                if (found == null) return null;
                if (kit.files.containsKey(key)) {
                    LiveUiWorkspace baseline = kit.baseline();
                    if (Files.size(baseline.file(key).toPath()) > remaining) return null;
                    byte[] original = baseline.read(key);
                    if (original == null || (remaining -= original.length) < 0
                            || !kit.files.get(key).equals(HotPatchSigner.sha256Hex(original))
                            || LiveUiActions.utf8(key, original).contains(label)) return null;
                }
            }
        }
        return found;
    }

    private static boolean mentioned(String request, String label) {
        int at = request.indexOf(label);
        if (at < 0 || !label.equals(label.strip()) || label.codePoints().filter(Character::isLetterOrDigit).count() < 3)
            return false;
        int end = at + label.length();
        return (at == 0 || boundary(request.codePointBefore(at), label.codePointAt(0)))
                && (end == request.length() || boundary(request.codePointAt(end), label.codePointBefore(label.length())));
    }

    private static boolean boundary(int adjacent, int edge) {
        if (adjacent == '_' || adjacent == '-') return false;
        // A Latin label may sit directly between Chinese words, without spaces or quotes.
        return !Character.isLetterOrDigit(adjacent) || (edge < 128 && Character.isIdeographic(adjacent));
    }

    private static LiveAuthorFocus locate(String path, String hash, String source, int position, boolean attribute) {
        Matcher eol = EOL.matcher(source);
        int line = 1, start = 0, end = source.length();
        while (eol.find()) {
            if (eol.start() > position) { end = eol.start(); break; }
            start = eol.end();
            line++;
        }
        if (end - start > 1900 || source.lastIndexOf("/*", start) > source.lastIndexOf("*/", start)) return null;
        int quotes = 0;
        for (int i = 0; i < start; i++) if (source.charAt(i) == TEMPLATE && (i == 0 || source.charAt(i - 1) != '\\')) quotes++;
        if ((quotes & 1) != 0) return null;
        String content = source.substring(start, end);
        if (content.getBytes(StandardCharsets.UTF_8).length > 1900 || !complete(content, position - start, attribute)) return null;
        return new LiveAuthorFocus(path, hash, line, start, content);
    }

    /** Conservative subset of one-line JSX. Reject a partial tag, a string masquerading as
     * an element, multiple sibling roots, comments and incomplete expressions. */
    private static boolean complete(String row, int pos, boolean attribute) {
        int first = 0;
        while (first < row.length() && Character.isWhitespace(row.charAt(first))) first++;
        if (first == row.length() || "<{".indexOf(row.charAt(first)) < 0) return false;
        ArrayDeque<Character> brackets = new ArrayDeque<>();
        ArrayDeque<String> tags = new ArrayDeque<>();
        String opening = null;
        int depth = 0;
        boolean hit = false;
        for (int i = first; i < row.length(); i++) {
            char c = row.charAt(i);
            if (Character.isWhitespace(c)) continue;
            if (i > first && opening == null && tags.isEmpty() && brackets.isEmpty()) return false;
            if (c == TEMPLATE || row.startsWith("//", i) || row.startsWith("/*", i)) return false;
            if (c == '"' || c == '\'') {
                int j = i + 1;
                while (j < row.length() && row.charAt(j) != c) j += row.charAt(j) == '\\' ? 2 : 1;
                if (j >= row.length()) return false;
                i = j;
                continue;
            }
            if (i == pos && opening != null && depth == brackets.size()) {
                hit = attribute ? i > 0 && Character.isWhitespace(row.charAt(i - 1)) : c == '>';
            }
            if (c == '(' || c == '{' || c == '[') brackets.push(c == '(' ? ')' : c == '{' ? '}' : ']');
            else if (c == ')' || c == '}' || c == ']') {
                if (brackets.isEmpty() || brackets.pop() != c) return false;
            } else if (c == '<') {
                if (opening != null) return false;
                Matcher tag = TAG.matcher(row).region(i, row.length());
                if (!tag.lookingAt()) return false;
                String name = tag.group(1);
                boolean closing = row.startsWith("</", i);
                i = tag.end() - 1;
                if (closing) {
                    if (tags.isEmpty() || !name.equals(tags.pop()) || !row.startsWith(">", i + 1)) return false;
                    i++;
                } else {
                    opening = name;
                    depth = brackets.size();
                }
            } else if (c == '>' && opening != null && depth == brackets.size()) {
                if (row.charAt(i - 1) != '/') tags.push(opening);
                opening = null;
            }
        }
        return hit && opening == null && tags.isEmpty() && brackets.isEmpty();
    }
}
