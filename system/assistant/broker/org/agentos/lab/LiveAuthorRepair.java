// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;

/**
 * Keep the exact splice, not a line number into the pre-edit file. On a syntax failure the
 * compiler can point at the first untouched token AFTER the generated text. Never let a
 * repair consume those tokens. Other edits, other files and the committed tree are immutable.
 */
final class LiveAuthorRepair {
    record Change(int offset, String original, String replacement, String context, boolean insertionOnly) {
        static Change capture(int offset, String original, String replacement, List<String> reads) {
            String context = "";
            for (String read : reads) {
                if (!read.contains(original)) {
                    context = head(read, 1800);
                    break;
                }
            }
            return new Change(offset, original, replacement, context, false);
        }
    }

    private static final Pattern COMPONENT = Pattern.compile("[ \\t]*<[a-zA-Z][.\\w:-]*(?:\\s[^<>]*)?");
    private static final Pattern IMPORTS = Pattern.compile("(?m)^import [^\\r\\n]{1,550} from ['\"]react-native['\"];?\\r?$");
    private static final Pattern BREAK = Pattern.compile("\\r\\n|[\\r\\n\\u2028\\u2029]");
    private final Change change;
    private final String draft;
    private final String lineEnding;
    final String path, operation, prompt;

    static LiveAuthorRepair bind(String request, JSONObject error, String draft, Change change) {
        if (change == null || draft == null || !("LIVE_UI_SYNTAX_ERROR".equals(error.opt("code"))
                || "LIVE_UI_TYPE_ERROR".equals(error.opt("code")))) return null;
        int at = change.offset(), line = error.optInt("line");
        if (line < 1 || at < 0 || !draft.startsWith(change.replacement(), at)) return null;
        int start = 1, end = 1, lines = 1;
        Matcher breaks = BREAK.matcher(draft);
        while (breaks.find()) {
            if (breaks.end() <= at) start++;
            if (breaks.end() <= at + change.replacement().length()) end++;
            lines++;
        }
        if (line < start - 1 || line > end + 6 || line > lines) return null;
        if (change.original().length() > 2600 || change.replacement().length() > 3600) return null;
        return new LiveAuthorRepair(request, error, draft, change);
    }

    private LiveAuthorRepair(String request, JSONObject error, String draft, Change change) {
        this.path = error.optString("file");
        this.draft = draft;
        this.change = change;
        int left = change.offset(), right = left + change.replacement().length();
        lineEnding = draft.contains("\r\n") ? "\r\n" : "\n";
        String prefix = prior(draft, left, 10, 1600);
        String suffix = following(draft, right, 7, 1350);
        String original = change.original();
        boolean partial = "LIVE_UI_SYNTAX_ERROR".equals(error.opt("code"))
                && (path.endsWith(".tsx") || path.endsWith(".jsx"))
                && COMPONENT.matcher(original).matches()
                && change.replacement().startsWith(original) && change.replacement().contains(">")
                && !suffix.isBlank() && Character.isWhitespace(suffix.charAt(0));
        // Later candidates contain the inserted sibling BEFORE the anchor. Do not infer
        // its ownership again from the new text, even if syntax recovery moves the error.
        partial |= change.insertionOnly();
        operation = partial ? "insertBefore" : "rewrite";
        Matcher imports = IMPORTS.matcher(head(draft, 5000));
        String available = imports.find() ? imports.group() : "";
        String region = partial ? ">>>HERE<<<" + original : ">>>START<<<" + original + ">>>END<<<";
        String diagnostic = "Compiler line " + error.optInt("line") + ", column " + error.optInt("column")
                + ": " + head(error.optString("message"), 280);
        prompt = LiveAuthorLanguage.repair(request, path, operation, available, change.context(),
                prefix + region + suffix, change.replacement(), diagnostic, "LIVE_UI_TYPE_ERROR".equals(error.opt("code")));
    }

    String corrected(JSONObject cmd) throws Exception {
        if (!operation.equals(cmd.opt("tool")) || cmd.length() != 3
                || !(cmd.opt("checks") instanceof String checks) || checks.isBlank()
                || !(cmd.opt("content") instanceof String content) || content.isBlank()
                || !StandardCharsets.UTF_8.newEncoder().canEncode(content)
                || content.contains(">>>HERE<<<") || content.contains(">>>START<<<") || content.contains(">>>END<<<"))
            throw new IOException("LIVE_AUTHOR_INVALID_REPAIR");
        if (content.getBytes(StandardCharsets.UTF_8).length > 32 * 1024)
            throw new IOException("LIVE_AUTHOR_LIMIT");
        String next = content;
        if ("insertBefore".equals(operation)) {
            if (!content.startsWith("{") || !content.endsWith("}"))
                throw new IOException("LIVE_AUTHOR_INVALID_REPAIR");
            if (content.contains(change.original().stripLeading()))
                throw new IOException("LIVE_AUTHOR_DUPLICATE_ANCHOR");
            if (!next.endsWith("\n")) next += lineEnding;
            next += change.original();
        }
        if (next.equals(change.replacement()) || next.equals(change.original()))
            throw new IOException("LIVE_AUTHOR_UNCHANGED_REPAIR");
        return next;
    }

    String splice(String replacement) {
        int index = change.offset();
        return draft.substring(0, index) + replacement + draft.substring(index + change.replacement().length());
    }

    Change revised(String replacement) {
        return new Change(change.offset(), change.original(), replacement, change.context(), "insertBefore".equals(operation));
    }

    private static String prior(String source, int end, int lines, int chars) {
        int from = Math.max(0, end - chars);
        if (from < end && Character.isLowSurrogate(source.charAt(from))) from++;
        String s = source.substring(from, end);
        Matcher matcher = BREAK.matcher(s);
        int skip = 0;
        while (matcher.find()) skip++;
        int start = 0;
        matcher.reset();
        while (skip-- > lines && matcher.find()) start = matcher.end();
        return s.substring(start);
    }

    private static String following(String source, int from, int lines, int chars) {
        String s = head(source.substring(from, Math.min(source.length(), from + chars + 1)), chars);
        Matcher matcher = BREAK.matcher(s);
        while (matcher.find()) if (--lines == 0) return s.substring(0, matcher.end());
        return s;
    }

    private static String head(String text, int count) {
        if (text.length() <= count) return text;
        return text.substring(0, Character.isHighSurrogate(text.charAt(count - 1)) ? count - 1 : count);
    }
}
