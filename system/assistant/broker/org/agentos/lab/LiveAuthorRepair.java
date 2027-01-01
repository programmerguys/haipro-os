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
    private record Examples(String source, String guide) {}
    private final Examples examples;
    final boolean callback;
    final String path, operation, prompt;

    // An AST-confirmed original has no failed draft or compiler error.
    static LiveAuthorRepair selected(String request, LiveAuthorTarget target, String source) throws IOException {
        int start = target.start();
        if (start < 0 || target.end() > source.length() || target.end() <= start
                || !source.substring(start,target.end()).equals(target.body())
                || source.indexOf(target.body()) != start || source.lastIndexOf(target.body()) != start)
            throw new IOException("LIVE_UI_WRITE_CONFLICT");
        return new LiveAuthorRepair(request,target,source);
    }

    private LiveAuthorRepair(String request, LiveAuthorTarget target, String source) {
        callback = true;
        operation = "rewrite";
        draft = source;
        path = target.path();
        lineEnding = source.contains("\r\n") ? "\r\n" : "\n";
        change = new Change(target.start(),target.body(),target.body(),"",false);
        examples = null;
        prompt = LiveAuthorLanguage.selected(request,target);
    }

    static LiveAuthorRepair bind(String request, JSONObject error, String draft, Change change) {
        return bind(request, error, draft, change, null);
    }

    static LiveAuthorRepair bind(String request, JSONObject error, String draft, Change change, LiveAuthorRepair prior) {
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
        if (prior != null && prior.callback) {
            // A syntax error has no trustworthy new AST. Carry over only the exact
            // body splice and its unchanged surroundings. Publication still requires
            // a fresh parse and exact callbackSpan verification on the next draft.
            if (!prior.path.equals(error.optString("file")) || !prior.revised(change.replacement()).equals(change)
                    || !prior.splice(change.replacement()).equals(draft)
                    || !change.replacement().startsWith("{") || !change.replacement().endsWith("}")) return null;
            return new LiveAuthorRepair(request, error, draft, change, true, prior.examples);
        }
        Change body = callback(error, draft, change);
        return new LiveAuthorRepair(request, error, draft, body == null ? change : body, body != null, null);
    }

    // Narrow only when the parser found a single callback inside the generated change
    // and the original selection has exactly the same wrapper on both sides.
    private static Change callback(JSONObject error, String draft, Change original) {
        if (original.insertionOnly() || !"LIVE_UI_TYPE_ERROR".equals(error.opt("code"))) return null;
        var span = error.optJSONArray("callback");
        if (span == null || span.length() != 2 || !(span.opt(0) instanceof Integer start)
                || !(span.opt(1) instanceof Integer end) || start < original.offset()
                || end > original.offset()+original.replacement().length() || end <= start
                || draft.charAt(start)!='{' || draft.charAt(end-1)!='}') return null;
        String prefix = draft.substring(original.offset(),start);
        String suffix = draft.substring(end,original.offset()+original.replacement().length());
        String before = original.original();
        if (!draft.substring(Math.max(0,start-64), start).stripTrailing().endsWith("=>")
                || !before.startsWith(prefix) || !before.endsWith(suffix)
                || before.length() <= prefix.length()+suffix.length()) return null;
        return new Change(start,before.substring(prefix.length(),before.length()-suffix.length()),
                draft.substring(start,end),original.context(),false);
    }

    private LiveAuthorRepair(String request, JSONObject error, String draft, Change change, boolean callback, Examples priorExamples) {
        this.callback = callback;
        this.path = error.optString("file");
        this.draft = draft;
        this.change = change;
        int left = change.offset(), right = left + change.replacement().length();
        lineEnding = draft.contains("\r\n") ? "\r\n" : "\n";
        String prefix = callback ? prior(draft, left, 2, 560) : prior(draft, left, 10, 1600);
        boolean typed = "LIVE_UI_TYPE_ERROR".equals(error.opt("code"));
        String suffix = callback ? following(draft, right, 4, 400) : typed
                ? following(draft, right, 15, 1900) : following(draft, right, 7, 1350);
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
        Examples current = typed ? uses(draft, error.optJSONArray("contextLines"), error.optJSONArray("readBindings"), left, right) : null;
        examples = current == null ? priorExamples : current;
        if (examples != null) diagnostic += examples.source();
        if (callback && examples != null && !examples.guide().isEmpty()) {
            String retry = priorExamples == null ? "" : "Rejected draft:\n" + head(change.replacement(), 1400)
                    + "\nCompiler: " + head(error.optString("message"), 240) + "\n";
            prompt = LiveAuthorLanguage.guidedBody(request, original, examples.guide(), retry);
            return;
        }
        if (callback) {
            // The reported column alone is meaningless if the generated draft
            // is missing. Label it explicitly so it cannot be mistaken for a
            // working example or the current contents of the user interface.
            String rejected = head(change.replacement(), 1800);
            diagnostic = "Rejected function body (contains errors, do not repeat):\n" + rejected + "\n" + diagnostic;
            prompt = LiveAuthorLanguage.callbackRepair(request, prefix, suffix, diagnostic, original);
            return;
        }
        prompt = LiveAuthorLanguage.repair(request, path, operation, available, change.context(),
                prefix + region + suffix, change.replacement(), diagnostic, typed);
    }

    /** Read-only examples do not grant additional edit ranges. Never cut a source line
     * in half. All examples are passed through the same chat delimiter escaping as code. */
    private static Examples uses(String source, org.json.JSONArray locations, org.json.JSONArray bindings, int left, int right) {
        if (locations == null || locations.length() > 10) return null;
        var lines = new java.util.TreeMap<Integer,String>();
        for (int i=0; i<locations.length(); i++) {
            if (locations.opt(i) instanceof Integer n && n>0) lines.put(n,"");
        }
        Matcher breaks = BREAK.matcher(source);
        int index = 1, from = 0;
        while (from < source.length()) {
            int to = breaks.find() ? breaks.end() : source.length();
            if (lines.containsKey(index) && (to <= left || from >= right) && to-from <= 360) {
                String text = source.substring(from,to).stripTrailing();
                if (!text.stripLeading().startsWith("//") && !text.isBlank()) lines.put(index,text);
            }
            index++;
            from = to;
        }
        StringBuilder examples = new StringBuilder();
        int last = -1;
        for (var entry : lines.entrySet()) {
            String line = entry.getValue();
            if (line.isEmpty()) return null;
            String label = last+1 == entry.getKey() ? "" : "\nAt line " + entry.getKey() + ":";
            if (examples.length() + label.length() + line.length() + 1 > 1600) return null;
            examples.append(label).append('\n').append(line);
            last = entry.getKey();
        }
        return examples.length() == 0 ? null : new Examples("\nIndependent examples from other handlers (read only). Each example defines its own locals. "
                + "Reuse the outer bindings directly. Adapt the computation to the request." + examples,
                LiveAuthorExamples.project(lines, locations, bindings));
    }

    String corrected(JSONObject cmd) throws Exception {
        if (!operation.equals(cmd.opt("tool")) || cmd.length() != (callback ? 2 : 3)
                || (!callback && (!(cmd.opt("checks") instanceof String checks) || checks.isBlank()))
                || !(cmd.opt("content") instanceof String content) || content.isBlank()
                || !StandardCharsets.UTF_8.newEncoder().canEncode(content)
                || content.contains(">>>HERE<<<") || content.contains(">>>START<<<") || content.contains(">>>END<<<"))
            throw new IOException("LIVE_AUTHOR_INVALID_REPAIR");
        if (content.getBytes(StandardCharsets.UTF_8).length > 32 * 1024)
            throw new IOException("LIVE_AUTHOR_LIMIT");
        if (callback && !(content.startsWith("{") && content.endsWith("}")))
            throw new IOException("LIVE_AUTHOR_INVALID_REPAIR");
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

    String review(String command) {
        if (!callback) return command;
        return "Original callback body (read only):\n" + change.original()
                + "\nPreserve original effects unless the owner requested a change.\nProposed patch:\n" + command;
    }

    LiveAuthorTypes.Span requiredSpan(String replacement) {
        return callback ? new LiveAuthorTypes.Span(path, change.offset(), change.offset() + replacement.length()) : null;
    }

    boolean preservesScope(LiveAuthorRepair prior) {
        return operation.equals(prior.operation) && (!prior.callback || callback);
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
