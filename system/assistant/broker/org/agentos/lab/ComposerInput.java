package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.Iterator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

public final class ComposerInput {
    private ComposerInput() {}

    /** Longest card JSON a panel note carries before it is cut with {@link #PANEL_TRUNCATED}. */
    public static final int PANEL_CONTENT_LIMIT = 24_000;
    /** Longest whole panel note (first line plus content) a task request may carry. */
    public static final int PANEL_CONTEXT_LIMIT = 25_000;
    public static final String PANEL_TRUNCATED = "\n[panel content truncated]";
    /**
     * First line of the panel note, then a newline and the card JSON. Chat projections hide a text
     * input that matches this, as they hide {@link #appendPlugins}'s note: it is not user-typed text.
     */
    public static final Pattern PANEL_NOTE = Pattern.compile(
            "The user is editing the pinned panel \".*\" \\(panelId: [0-9a-f-]{36}, matterId: [0-9a-f-]{36}/[a-z0-9-]{1,64}, "
                    + "sourceVersion: [0-9]{1,16}\\)\\. Update this panel in your reply\\. Its current content:\n(?s:.*)");
    private static final Pattern ORDERING_SPEECH = Pattern.compile("(?i)help\\s+me\\s+(build|beard)\\s+(an|in)\\s+ordering\\s+(app|nap)[.!?]*");
    /** {@link #turnParams}'s note for a file that is not an image (the older Chinese wording included). */
    private static final Pattern COMPOSER_ATTACHMENT_NOTE = Pattern.compile(
            "(?:User-selected attachment: |用户选择的附件：)[^\n]*\n(?:Local path: |本机路径：)/[^\n]*/composer-attachments/[^\n]*");
    private static final Pattern UUID = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Pattern MATTER = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/[a-z0-9-]{1,64}");

    /**
     * The model-facing note for a panel update: which panel is edited and its current card
     * ({@code content}, compact JSON). Capability refs ({@code actionRef}) are dropped, control
     * characters other than newlines are removed and the JSON is cut at {@link #PANEL_CONTENT_LIMIT}.
     */
    public static String panelContext(String title, String panelId, String matterId, long sourceVersion, JSONObject content) throws Exception {
        if (!UUID.matcher(panelId).matches() || !MATTER.matcher(matterId).matches() || sourceVersion < 0 || sourceVersion > 9_007_199_254_740_991L)
            throw new IOException("INVALID_ARGUMENT");
        String name = clean(title, false).trim();
        if (name.isEmpty()) name = "Panel";
        if (name.codePointCount(0, name.length()) > 120) name = name.substring(0, name.offsetByCodePoints(0, 120));
        String json = clean(withoutCapabilities(new JSONObject(content.toString())).toString(), true);
        if (json.length() > PANEL_CONTENT_LIMIT)
            json = json.substring(0, cut(json, PANEL_CONTENT_LIMIT - PANEL_TRUNCATED.length())) + PANEL_TRUNCATED;
        return "The user is editing the pinned panel \"" + name + "\" (panelId: " + panelId + ", matterId: " + matterId
                + ", sourceVersion: " + sourceVersion + "). Update this panel in your reply. Its current content:\n" + json;
    }

    /** Validates a request's {@code panelContext}: a bounded, clean string in the {@link #PANEL_NOTE} format. */
    public static String checkPanelContext(Object value) throws IOException {
        if (!(value instanceof String)) throw new IOException("INVALID_ARGUMENT");
        String text = (String) value;
        if (text.length() > PANEL_CONTEXT_LIMIT || !text.equals(clean(text, true)) || !isPanelContext(text)) throw new IOException("INVALID_ARGUMENT");
        return text;
    }

    /** Copies a validated {@code panelContext} into a task request; only a panel update carries one, describing that same target. */
    public static void copyPanelContext(JSONObject options, JSONObject request) throws Exception {
        if (!options.has("panelContext")) return;
        JSONObject target = options.optJSONObject("panelUpdate");
        if (target == null) throw new IOException("INVALID_ARGUMENT");
        String text = checkPanelContext(options.get("panelContext"));
        String bound = "\" (panelId: " + target.optString("panelId") + ", matterId: " + target.optString("matterId") + ", sourceVersion: "
                + target.opt("sourceVersion") + "). Update this panel in your reply. Its current content:";
        if (!text.substring(0, text.indexOf('\n')).endsWith(bound)) throw new IOException("INVALID_ARGUMENT");
        request.put("panelContext", text);
    }

    public static boolean isPanelContext(String text) {
        return text != null && PANEL_NOTE.matcher(text).matches();
    }

    /** {@link #appendPlugins}'s note, which is not user-typed text either. */
    public static boolean isPluginNote(String text) {
        return text != null && PLUGIN_NOTE.matcher(text).matches();
    }

    /** A text item the composer adds after the user's words (panel, plugin or file attachment note), not words the user typed. */
    public static boolean isComposerNote(String text) {
        return isPanelContext(text) || isPluginNote(text) || (text != null && COMPOSER_ATTACHMENT_NOTE.matcher(text).matches());
    }

    /** One text item with the edited panel's context, right after the user's text; nothing for ordinary turns. */
    public static void appendPanelContext(JSONArray input, String context) throws Exception {
        if (context == null || context.isEmpty()) return;
        input.put(new JSONObject().put("type", "text").put("text", checkPanelContext(context)));
    }

    private static Object withoutCapabilities(Object value) throws Exception {
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            object.remove("actionRef");
            for (Iterator<String> keys = object.keys(); keys.hasNext(); ) withoutCapabilities(object.get(keys.next()));
        } else if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            for (int index = 0; index < array.length(); index++) withoutCapabilities(array.get(index));
        }
        return value;
    }

    /**
     * Drops ISO control characters (newlines kept only when {@code newlines}, else a space), format
     * controls such as bidi overrides (ZWJ kept for emoji) and lone surrogates; line/paragraph separators become spaces.
     */
    public static String clean(String text, boolean newlines) {
        StringBuilder out = new StringBuilder(text.length());
        for (int index = 0; index < text.length(); index++) {
            char c = text.charAt(index);
            if (Character.isHighSurrogate(c) && index + 1 < text.length() && Character.isLowSurrogate(text.charAt(index + 1))) {
                out.append(c).append(text.charAt(++index));
            } else if (c == '\n') {
                out.append(newlines ? '\n' : ' ');
            } else if (c == '\u2028' || c == '\u2029') {
                out.append(' ');
            } else if (!Character.isISOControl(c) && !Character.isSurrogate(c) && (c == '\u200d' || Character.getType(c) != Character.FORMAT)) {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** A cut point at or below {@code limit} that does not split a surrogate pair. */
    private static int cut(String text, int limit) {
        return limit > 0 && Character.isHighSurrogate(text.charAt(limit - 1)) ? limit - 1 : limit;
    }

    public static JSONArray text(String text) throws Exception {
        JSONArray input = new JSONArray();
        if (!text.isBlank()) input.put(new JSONObject().put("type", "text").put("text", text));
        return input;
    }

    /**
     * The note for a message that quotes an earlier item (long press → Quote), right after the
     * user's text: what was quoted, its id, then the quoted text. Chat projections show it as the
     * message's quote, not as typed text.
     */
    public static final Pattern QUOTE_NOTE = Pattern.compile(
            "The user's message replies to (?:their earlier message|an earlier reply from Taku|the task \".*\"|the card \".*\"|the task|the card"
                    + "|text they selected in \".*\"|text they selected in another app) "
                    + "\\(quote: (message|reply|task|card|selection), id: [A-Za-z0-9_.:/@-]{1,200}\\)\\. Quoted:\n(?s:.*)");

    public static boolean isQuote(String text) {
        return text != null && QUOTE_NOTE.matcher(text).matches();
    }

    /** {@link #appendPlugins}'s note, as chat projections recognise it. */
    public static final Pattern PLUGIN_NOTE = Pattern.compile(
            "The user attached the plugin \".*\" \\(id: [A-Za-z0-9_.@:-]{1,128}\\) to this message\\."
                    + "( Prefer this plugin's tools for this request: .*\\.)?");
    private static final Pattern CHAT_ATTACHMENT_NOTE = Pattern.compile(
            "(?s)(User-selected attachment: .*\nLocal path: |用户选择的附件：.*\n本机路径：)/data/user/0/org\\.agentos\\.assistant/files/composer-attachments/.*");

    /**
     * A text item the runtime adds to a user message, not words the user typed: an attachment's
     * path, an `@` plugin, a quote or a Panel's context. Chat lists and titles leave these out.
     */
    public static boolean isNote(String text) {
        return text != null && (isQuote(text) || isPanelContext(text) || isPluginNote(text)
                || CHAT_ATTACHMENT_NOTE.matcher(text).matches());
    }

    /** The model-facing quote note for a stored `{id, kind, text, title?}`; nothing without a quote. */
    public static void appendQuote(JSONArray input, JSONObject quote) throws Exception {
        if (quote == null) return;
        String kind = quote.getString("kind"), title = clean(quote.optString("title"), false).replace("\"", "'").trim();
        String what;
        switch (kind) {
            case "message": what = "their earlier message"; break;
            case "reply": what = "an earlier reply from Taku"; break;
            case "task": what = title.isEmpty() ? "the task" : "the task \"" + title + "\""; break;
            case "card": what = title.isEmpty() ? "the card" : "the card \"" + title + "\""; break;
            case "selection": what = title.isEmpty() ? "text they selected in another app" : "text they selected in \"" + title + "\""; break;
            default: throw new IOException("INVALID_ARGUMENT");
        }
        String id = quote.getString("id");
        if (!id.matches("[A-Za-z0-9_.:/@-]{1,200}")) throw new IOException("INVALID_ARGUMENT");
        String text = clean(quote.getString("text"), true).trim();
        if (text.isEmpty()) throw new IOException("INVALID_ARGUMENT");
        input.put(new JSONObject().put("type", "text").put("text",
                "The user's message replies to " + what + " (quote: " + kind + ", id: " + id + "). Quoted:\n" + text));
    }

    /** One text item per plugin the user attached with `@`, after the user's own text. */
    public static void appendPlugins(JSONArray input, JSONArray plugins) throws Exception {
        if (plugins == null) return;
        if (plugins.length() > 4) throw new IOException("PLUGIN_LIMIT");
        for (int index = 0; index < plugins.length(); index++) {
            JSONObject item = plugins.getJSONObject(index);
            StringBuilder text = new StringBuilder("The user attached the plugin \"").append(item.getString("name"))
                    .append("\" (id: ").append(item.getString("id")).append(") to this message.");
            JSONArray tools = item.optJSONArray("tools");
            if (tools != null && tools.length() > 0) {
                text.append(" Prefer this plugin's tools for this request: ");
                for (int tool = 0; tool < tools.length(); tool++) text.append(tool == 0 ? "" : ", ").append(tools.getString(tool));
                text.append('.');
            }
            input.put(new JSONObject().put("type", "text").put("text", text.toString()));
        }
    }

    /**
     * The model-only lines a text-only runtime (the T3 Engine) gets after the user's words: the app the user invoked Taku from (the request's
     * {@code foreground}, when it names a real app), and that [images] images are attached in the chat but this
     * engine receives text only. Empty when there is neither. Never shown as the user's text: the projection keeps
     * the prompt alone.
     */
    public static String textOnlyContext(JSONObject request, int images) {
        String foreground = request.optString("foreground");
        int slash = foreground.indexOf('/');
        String app = (slash >= 0 ? foreground.substring(0, slash) : foreground).trim();
        if (!app.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")) app = "";
        boolean known = !app.isEmpty() && !app.equals("org.agentos.agent") && !app.equals("org.agentos.assistant");
        if (!known && images == 0) return "";
        StringBuilder note = new StringBuilder("\n\n[Context, not typed by the user]");
        if (known) note.append("\nThe user invoked Taku while using the app ").append(app)
                .append(" (").append(request.optString("foreground").replaceAll("[\\p{Cntrl}]", " ")).append(").");
        if (images > 0) note.append("\n").append(images == 1 ? "An image is" : images + " images are")
                .append(" attached to this message in the chat, but this engine receives text only and cannot see ")
                .append(images == 1 ? "it." : "them.");
        String skip = request.optString("invocationScreenshotSkip");
        if (!skip.isEmpty()) note.append("\nNo screenshot of that screen was attached (").append(skip.replaceAll("[^a-z_]", "")).append(").");
        return note.toString();
    }

    /**
     * Where the composer stores the files the user attached: the shared runtime folder the Assistant writes to
     * whenever it exists (taku-runtime.rc creates it), and the Assistant's own files folder that held them before.
     */
    static final File RUNTIME_ATTACHMENTS = new File("/data/local/agentos/runtime/composer-attachments");
    static final File ATTACHMENTS = new File("/data/user/0/org.agentos.assistant/files/composer-attachments");
    static final long MAX_ATTACHMENT_BYTES = 20_000_000;

    /**
     * The one trusted-path check every composer file goes through (attachments and the opted-in
     * screenshot): [path] resolved canonically (symlinks followed to their real target) must be a
     * readable regular file of at most [max] bytes directly inside [directory], itself resolved
     * canonically. A link pointing outside the trusted directory therefore never passes. Null otherwise.
     */
    static File trustedFile(File directory, String path, long max) {
        if (directory == null || path == null || path.isEmpty()) return null;
        try {
            File root = directory.getCanonicalFile();
            File file = new File(path).getCanonicalFile();
            if (!root.equals(file.getParentFile()) || !file.isFile() || !file.canRead() || file.length() > max) return null;
            return file;
        } catch (IOException unresolvable) {
            return null;
        }
    }

    /**
     * The opted-in screenshot's canonical path, or null: the {@code context.png} the assistant wrote in
     * [taskDirectory], which must itself be a direct child of [tasksRoot] (both resolved canonically).
     */
    public static String trustedScreenshot(File tasksRoot, File taskDirectory, String path) {
        if (tasksRoot == null || taskDirectory == null) return null;
        try {
            File task = taskDirectory.getCanonicalFile();
            if (!tasksRoot.getCanonicalFile().equals(task.getParentFile())) return null;
            File file = trustedFile(task, path, MAX_ATTACHMENT_BYTES);
            return file != null && file.getName().equals("context.png") ? file.getPath() : null;
        } catch (IOException unresolvable) {
            return null;
        }
    }

    /**
     * Attachments for the direct agy lane (no menu-scan context): the same trusted-path check, against either
     * attachments folder (images picked since the runtime folder exists live there; older ones in the app's files).
     */
    public static void appendAttachments(JSONArray input, JSONArray attachments) throws Exception {
        appendAttachments(input, attachments, RUNTIME_ATTACHMENTS, ATTACHMENTS);
    }

    static void appendAttachments(JSONArray input, JSONArray attachments, File... directories) throws Exception {
        if (attachments == null) return;
        turnParams(directories, "", "", input, attachments, false);
    }

    /**
     * The message's images as {@code localImage} items, for a runtime that only shows them (the T3 Engine's chat):
     * each attachment with an {@code image/} type that passes the trusted-path check; anything else is left out.
     */
    public static JSONArray imageItems(JSONArray attachments) throws Exception {
        return imageItems(attachments, RUNTIME_ATTACHMENTS, ATTACHMENTS);
    }

    static JSONArray imageItems(JSONArray attachments, File... directories) throws Exception {
        JSONArray images = new JSONArray();
        if (attachments == null) return images;
        for (int index = 0; index < attachments.length() && images.length() < 8; index++) {
            JSONObject item = attachments.optJSONObject(index);
            if (item == null || !item.optString("mime").startsWith("image/")) continue;
            File file = trustedFile(directories, item.optString("path"));
            if (file != null) images.put(new JSONObject().put("type", "localImage").put("path", file.getPath()));
        }
        return images;
    }

    private static File trustedFile(File[] directories, String path) {
        for (File directory : directories) {
            File file = trustedFile(directory, path, MAX_ATTACHMENT_BYTES);
            if (file != null) return file;
        }
        return null;
    }

    /** Materialize the selected files and their model-only context from the same frozen attachment list. */
    public static JSONObject turnParams(File filesDir, String thread, String text, JSONArray input, JSONArray attachments) throws Exception {
        return turnParams(new File[]{new File(filesDir, "composer-attachments")}, thread, text, input, attachments, true);
    }

    private static JSONObject turnParams(File[] directories, String thread, String text, JSONArray input, JSONArray attachments, boolean menuContext) throws Exception {
        JSONObject params = new JSONObject().put("threadId", thread).put("input", input);
        if (attachments == null || attachments.length() == 0) return params;
        if (attachments.length() > 8) throw new IOException("ATTACHMENT_LIMIT");
        JSONObject context = new JSONObject();
        for (int index = 0; index < attachments.length(); index++) {
            JSONObject item = attachments.getJSONObject(index);
            File file = trustedFile(directories, item.getString("path"));
            if (file == null) throw new IOException("ATTACHMENT_UNAVAILABLE");
            boolean image = item.optString("mime").startsWith("image/");
            input.put(image ? new JSONObject().put("type", "localImage").put("path", file.getPath())
                    : new JSONObject().put("type", "text").put("text", "User-selected attachment: " + item.getString("name") + "\nLocal path: " + file.getPath()));
            JSONObject scan = menuContext ? item.optJSONObject("menuContext") : null;
            if (image && scan != null) context.put("taku-menu-photo-" + (index + 1),
                    new JSONObject().put("kind", "untrusted").put("value", scan.toString()));
        }
        if (context.length() > 0) {
            String guidance = "The user spoke while viewing the attached menu. Use the photo and scan for the current request. "
                    + "For an app request without another purpose, follow the Menu Scan ordering workflow in the built-in "
                    + "taku-app-development skill and return its installer receipt. Handle other requests as stated. "
                    + "If the speech is incomplete, clarify before starting a build.";
            Matcher speech = ORDERING_SPEECH.matcher(text);
            if (speech.matches() && !(speech.group(1).equalsIgnoreCase("build") && speech.group(2).equalsIgnoreCase("an")
                    && speech.group(3).equalsIgnoreCase("app")))
                guidance += " Interpret this known transcription as: Help me build an ordering app.";
            context.put("taku-menu-workflow", new JSONObject().put("kind", "application").put("value", guidance));
            params.put("additionalContext", context);
        }
        return params;
    }
}
