package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Read-only access to conversations, for looking something up and comparing it, never for writing:
 * {@code sessions/list} and {@code sessions/read}.
 *
 * <p>{@code scope:"local"} reads this phone's conversations from the chat projection the conversation list
 * itself shows ({@code agent-view/threads.json} and {@code agent-view/<id>.json}, see {@code AgentViews}). It
 * keeps only what a person said and what the assistant answered (role, time, text); reasoning, tool calls,
 * commentary and harness context blocks are left out. {@code scope:"remote"} asks one of the owner's machines
 * through the signed synchronous call of {@link RemoteNodeBridge#call} ({@code sessions.list} and
 * {@code sessions.read}, both opt-in on the machine, both read-only there). {@code scope:"all"} (list only) merges
 * both, newest first; a machine that cannot be reached is reported in {@code errors} instead of failing the list.
 *
 * <p>Everything a machine returns is untrusted outside content: it is re-validated and clipped here.
 */
final class SessionDirectory {
    static final String LIST_TASK = "sessions.list", READ_TASK = "sessions.read";
    static final String LOCAL_PROVIDER = "phone";
    static final int DEFAULT_LIMIT = 20, MAX_LIMIT = 50;
    static final int DEFAULT_MESSAGE_CHARS = 1200, MIN_MESSAGE_CHARS = 80, MAX_MESSAGE_CHARS = 8000;
    /** Every message text in one read together; older messages past it are left for the next page. */
    static final int MAX_TOTAL_CHARS = 24_000;
    static final int MAX_QUERY_CHARS = 200, TITLE_CHARS = 200, PREVIEW_CHARS = 300;
    /** Conversation files a content search opens at most (the list itself is never cut short by it). */
    static final int MAX_CONTENT_SCAN = 200;
    static final int MAX_REMOTE_NODES = 8;
    private static final Pattern LOCAL_ID = Pattern.compile("[a-f0-9-]{36}");
    private static final Pattern REMOTE_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:@-]{0,127}");
    private static final Pattern PROVIDER = Pattern.compile("[a-z][a-z0-9_.-]{0,63}");
    private static final Pattern NODE = Pattern.compile("[a-z0-9][a-z0-9_-]{0,31}");
    /** A user-message part that is only a harness context block such as {@code <environment_context>...</environment_context>}. */
    private static final Pattern CONTEXT_BLOCK = Pattern.compile("\\A\\s*<([a-z][a-z0-9_-]{2,63})>[\\s\\S]*</\\1>\\s*\\z");
    private static final Set<String> LIST_FIELDS = Set.of("scope", "query", "limit", "nodeId", "provider", "includeArchived");
    private static final Set<String> READ_FIELDS = Set.of("scope", "sessionId", "limit", "beforeSeq", "maxCharsPerMessage", "nodeId", "provider");

    /** The chat projection directory ({@code <runtime>/agent-view}); its parent holds {@code thread-availability/}. */
    final File views;
    final RemoteNodeBridge remote;
    /** Conversations that must not be shown (pending removal, the broker's own internal threads); set by TaskBroker. */
    volatile Predicate<String> hidden = id -> false;

    SessionDirectory(File views, RemoteNodeBridge remote) {
        this.views = views;
        this.remote = remote;
    }

    JSONObject control(String action, JSONObject spec) throws Exception {
        switch (action) {
            case "sessions/list": return list(spec);
            case "sessions/read": return read(spec);
            default: throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        }
    }

    // ---------------------------------------------------------------- list

    JSONObject list(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, LIST_FIELDS);
        String scope = string(spec, "scope", "all", "SESSIONS_SCOPE_INVALID");
        if (!scope.equals("local") && !scope.equals("remote") && !scope.equals("all")) throw new IllegalArgumentException("SESSIONS_SCOPE_INVALID");
        String query = string(spec, "query", "", "SESSIONS_QUERY_INVALID").trim();
        if (query.length() > MAX_QUERY_CHARS) throw new IllegalArgumentException("SESSIONS_QUERY_INVALID");
        int limit = integer(spec, "limit", DEFAULT_LIMIT, 1, MAX_LIMIT, "SESSIONS_LIMIT_INVALID");
        String nodeId = optionalId(spec, "nodeId", NODE, "SESSIONS_NODE_INVALID");
        String provider = optionalId(spec, "provider", PROVIDER, "SESSIONS_PROVIDER_INVALID");
        Object archivedFlag = spec.opt("includeArchived");
        if (archivedFlag != null && !(archivedFlag instanceof Boolean)) throw new IllegalArgumentException("SESSIONS_FLAG_INVALID");
        boolean includeArchived = Boolean.TRUE.equals(archivedFlag);

        List<JSONObject> rows = new ArrayList<>();
        JSONArray errors = new JSONArray(), nodes = new JSONArray();
        // A named machine or a machine-side provider narrows the list to the machines.
        boolean local = !scope.equals("remote") && (provider.isEmpty() || provider.equals(LOCAL_PROVIDER)) && nodeId.isEmpty();
        if (local) rows.addAll(localList(query, limit, includeArchived));
        boolean remoteWanted = !scope.equals("local") && !provider.equals(LOCAL_PROVIDER);
        if (remoteWanted) {
            List<JSONObject> targets = new ArrayList<>();
            if (!nodeId.isEmpty()) targets.add(enabledNode(nodeId, LIST_TASK));
            else {
                List<JSONObject> configured;
                try { configured = configuredNodes(); }
                catch (Exception broken) {
                    // A broken node config must not hide this phone's own conversations.
                    if (scope.equals("remote")) throw broken;
                    configured = List.of();
                    errors.put(new JSONObject().put("nodeId", "*").put("code", code(broken)));
                }
                for (JSONObject node : configured) if (lists(node, LIST_TASK) && targets.size() < MAX_REMOTE_NODES) targets.add(node);
            }
            if (targets.isEmpty() && scope.equals("remote")) throw new IllegalStateException("SESSIONS_NO_NODE");
            for (JSONObject node : targets) {
                String id = node.getString("id");
                nodes.put(id);
                JSONObject input = new JSONObject().put("limit", limit);
                if (!query.isEmpty()) input.put("query", query);
                if (!provider.isEmpty()) input.put("provider", provider);
                if (includeArchived) input.put("includeArchived", true);
                try {
                    JSONArray remoteRows = remote.call(id, LIST_TASK, input).optJSONArray("sessions");
                    for (int i = 0; remoteRows != null && i < remoteRows.length() && i < MAX_LIMIT; i++) {
                        JSONObject row = remoteRow(remoteRows.optJSONObject(i), node);
                        if (row != null) rows.add(row);
                    }
                } catch (Exception failure) {
                    // One named machine is the whole answer, so its failure is the error; otherwise the rest still list.
                    if (!nodeId.isEmpty()) throw failure;
                    errors.put(new JSONObject().put("nodeId", id).put("code", code(failure)));
                }
            }
        }
        rows.sort((a, b) -> Long.compare(b.optLong("updatedAt"), a.optLong("updatedAt")));
        JSONArray out = new JSONArray();
        for (int i = 0; i < rows.size() && i < limit; i++) out.put(rows.get(i));
        JSONObject result = new JSONObject().put("scope", scope).put("sessions", out).put("total", rows.size())
                .put("readOnly", true).put("untrusted", true);
        if (!query.isEmpty()) result.put("query", query);
        if (remoteWanted) result.put("nodes", nodes);
        if (errors.length() > 0) result.put("errors", errors);
        return result;
    }

    /** This phone's conversations, newest first; with a query, title and preview first, then the messages themselves. */
    List<JSONObject> localList(String query, int limit, boolean includeArchived) throws Exception {
        Map<String, JSONObject> rows = new LinkedHashMap<>();
        JSONObject index = readJson(new File(views, "threads.json"));
        JSONArray data = index == null ? null : index.optJSONArray("data");
        for (int i = 0; data != null && i < data.length(); i++) {
            JSONObject raw = data.optJSONObject(i);
            String id = raw == null ? "" : raw.optString("id");
            if (!LOCAL_ID.matcher(id).matches() || hidden(id) || rows.containsKey(id) || availability(id).equals("deleted")) continue;
            rows.put(id, localRow(raw, false));
        }
        if (includeArchived) {
            File[] markers = new File(views.getParentFile(), "thread-availability").listFiles();
            for (int i = 0; markers != null && i < markers.length; i++) {
                String name = markers[i].getName();
                if (!name.endsWith(".json")) continue;
                String id = name.substring(0, name.length() - 5);
                if (!LOCAL_ID.matcher(id).matches() || rows.containsKey(id) || hidden(id) || !availability(id).equals("archived")) continue;
                JSONObject view = readJson(new File(views, id + ".json"));
                if (view != null && id.equals(view.optString("id"))) rows.put(id, localRow(view, true));
            }
        }
        List<JSONObject> sorted = new ArrayList<>(rows.values());
        sorted.sort((a, b) -> Long.compare(b.optLong("updatedAt"), a.optLong("updatedAt")));
        if (query.isEmpty()) {
            for (JSONObject row : sorted) row.remove("lastReply");
            return sorted;
        }
        String[] terms = query.toLowerCase(Locale.ROOT).split("\\s+");
        List<JSONObject> matched = new ArrayList<>();
        List<JSONObject> rest = new ArrayList<>();
        for (JSONObject row : sorted) {
            String haystack = (row.optString("title") + "\n" + row.optString("preview") + "\n" + row.optString("lastReply")).toLowerCase(Locale.ROOT);
            if (containsAll(haystack, terms)) matched.add(row.put("match", "title"));
            else rest.add(row);
        }
        int scanned = 0;
        for (JSONObject row : rest) {
            if (matched.size() >= limit || scanned >= MAX_CONTENT_SCAN) break;
            scanned++;
            JSONObject view = readJson(new File(views, row.getString("sessionId") + ".json"));
            if (view == null) continue;
            StringBuilder text = new StringBuilder();
            for (JSONObject message : messages(view)) text.append(message.getString("text")).append('\n');
            if (containsAll(text.toString().toLowerCase(Locale.ROOT), terms)) matched.add(row.put("match", "content"));
        }
        matched.sort((a, b) -> Long.compare(b.optLong("updatedAt"), a.optLong("updatedAt")));
        for (JSONObject row : matched) row.remove("lastReply");
        return matched;
    }

    private static JSONObject localRow(JSONObject raw, boolean archived) throws Exception {
        String title = text(raw.opt("name"));
        String preview = text(raw.opt("lastUserText"));
        if (preview.isEmpty()) preview = text(raw.opt("preview"));
        if (title.isEmpty()) title = clip(preview, 60).text;
        long updated = Math.max(millis(raw.opt("updatedAt")), Math.max(millis(raw.opt("lastUserAt")), millis(raw.opt("lastReplyAt"))));
        JSONObject row = new JSONObject().put("scope", "local").put("provider", LOCAL_PROVIDER).put("sessionId", raw.getString("id"))
                .put("title", clip(title, TITLE_CHARS).text).put("preview", clip(preview, PREVIEW_CHARS).text)
                .put("updatedAt", updated).put("createdAt", millis(raw.opt("createdAt"))).put("archived", archived);
        Object status = raw.opt("status");
        if (status instanceof JSONObject) status = ((JSONObject) status).optString("type");
        if (status instanceof String && !((String) status).isEmpty()) row.put("status", status);
        String reply = text(raw.opt("lastReplyText"));
        if (!reply.isEmpty()) row.put("lastReply", clip(reply, 2000).text);
        return row;
    }

    private static JSONObject remoteRow(JSONObject raw, JSONObject node) throws Exception {
        if (raw == null) return null;
        String id = raw.optString("sessionId"), provider = raw.optString("provider");
        if (!REMOTE_ID.matcher(id).matches() || !PROVIDER.matcher(provider).matches() || provider.equals(LOCAL_PROVIDER)) return null;
        JSONObject row = new JSONObject().put("scope", "remote").put("nodeId", node.getString("id")).put("nodeLabel", node.optString("label"))
                .put("provider", provider).put("sessionId", id)
                .put("title", clip(text(raw.opt("title")), TITLE_CHARS).text).put("preview", clip(text(raw.opt("preview")), PREVIEW_CHARS).text)
                .put("updatedAt", millis(raw.opt("updatedAt"))).put("archived", raw.optBoolean("archived"));
        String match = raw.optString("match");
        if (match.equals("title") || match.equals("content")) row.put("match", match);
        return row;
    }

    // ---------------------------------------------------------------- read

    JSONObject read(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, READ_FIELDS);
        String scope = string(spec, "scope", "local", "SESSIONS_SCOPE_INVALID");
        if (!scope.equals("local") && !scope.equals("remote")) throw new IllegalArgumentException("SESSIONS_SCOPE_INVALID");
        int limit = integer(spec, "limit", DEFAULT_LIMIT, 1, MAX_LIMIT, "SESSIONS_LIMIT_INVALID");
        int before = integer(spec, "beforeSeq", 0, 1, Integer.MAX_VALUE, "SESSIONS_BEFORE_INVALID");
        int chars = integer(spec, "maxCharsPerMessage", DEFAULT_MESSAGE_CHARS, MIN_MESSAGE_CHARS, MAX_MESSAGE_CHARS, "SESSIONS_CHARS_INVALID");
        String nodeId = optionalId(spec, "nodeId", NODE, "SESSIONS_NODE_INVALID");
        String provider = optionalId(spec, "provider", PROVIDER, "SESSIONS_PROVIDER_INVALID");
        String sessionId = string(spec, "sessionId", "", "SESSIONS_ID_INVALID");
        if (scope.equals("local")) {
            if (!nodeId.isEmpty() || !provider.isEmpty() && !provider.equals(LOCAL_PROVIDER)) throw new IllegalArgumentException("SESSIONS_SCOPE_INVALID");
            if (!LOCAL_ID.matcher(sessionId).matches()) throw new IllegalArgumentException("SESSIONS_ID_INVALID");
            if (hidden(sessionId) || availability(sessionId).equals("deleted")) throw new IllegalArgumentException("SESSIONS_NOT_FOUND");
            JSONObject view = readJson(new File(views, sessionId + ".json"));
            if (view == null || !sessionId.equals(view.optString("id"))) throw new IllegalArgumentException("SESSIONS_NOT_FOUND");
            JSONObject result = page(messages(view), limit, before, chars)
                    .put("scope", "local").put("provider", LOCAL_PROVIDER).put("sessionId", sessionId)
                    .put("title", clip(text(view.opt("name")), TITLE_CHARS).text).put("archived", availability(sessionId).equals("archived"));
            if (view.optBoolean("historyNotLoaded")) result.put("historyIncomplete", true);
            return result.put("readOnly", true);
        }
        if (!REMOTE_ID.matcher(sessionId).matches()) throw new IllegalArgumentException("SESSIONS_ID_INVALID");
        if (provider.isEmpty() || provider.equals(LOCAL_PROVIDER)) throw new IllegalArgumentException("SESSIONS_PROVIDER_INVALID");
        JSONObject node = nodeId.isEmpty() ? defaultNode(READ_TASK) : enabledNode(nodeId, READ_TASK);
        JSONObject input = new JSONObject().put("provider", provider).put("sessionId", sessionId).put("limit", limit).put("maxCharsPerMessage", chars);
        if (before > 0) input.put("beforeSeq", before);
        JSONObject answer = remote.call(node.getString("id"), READ_TASK, input);
        List<JSONObject> messages = new ArrayList<>();
        JSONArray raw = answer.optJSONArray("messages");
        for (int i = 0; raw != null && i < raw.length() && messages.size() < MAX_LIMIT; i++) {
            JSONObject one = raw.optJSONObject(i);
            if (one == null || !(one.opt("seq") instanceof Number) || one.optInt("seq") < 1) continue;
            if (before > 0 && one.optInt("seq") >= before) continue;
            String role = one.optString("role");
            if (!role.equals("user") && !role.equals("assistant") && !role.equals("system")) role = "other";
            JSONObject message = new JSONObject().put("seq", one.getInt("seq")).put("role", role).put("text", text(one.opt("text")));
            long at = millis(one.opt("at"));
            if (at > 0) message.put("at", at);
            messages.add(message);
        }
        messages.sort((a, b) -> Integer.compare(a.optInt("seq"), b.optInt("seq")));
        JSONObject result = page(messages, limit, 0, chars);
        // The machine already paged; its own "more" flag is what counts across pages.
        if (answer.optBoolean("hasMore")) {
            result.put("hasMore", true);
            JSONArray kept = result.getJSONArray("messages");
            if (kept.length() > 0) result.put("nextBeforeSeq", kept.getJSONObject(0).getInt("seq"));
        }
        return result.put("scope", "remote").put("nodeId", node.getString("id")).put("nodeLabel", node.optString("label"))
                .put("provider", provider).put("sessionId", sessionId).put("title", clip(text(answer.opt("title")), TITLE_CHARS).text)
                .put("readOnly", true).put("untrusted", true);
    }

    /** The newest {@code limit} messages before {@code beforeSeq} (0: the end), oldest first, within the character budgets. */
    static JSONObject page(List<JSONObject> all, int limit, int beforeSeq, int maxChars) throws Exception {
        List<JSONObject> picked = new ArrayList<>();
        int budget = MAX_TOTAL_CHARS, end = all.size();
        while (end > 0 && beforeSeq > 0 && all.get(end - 1).getInt("seq") >= beforeSeq) end--;
        int start = end;
        boolean truncatedAny = false;
        while (start > 0 && picked.size() < limit) {
            JSONObject source = all.get(start - 1);
            Clip clipped = clip(source.getString("text"), maxChars);
            if (clipped.text.length() > budget && !picked.isEmpty()) break;
            if (clipped.text.length() > budget) clipped = clip(source.getString("text"), Math.max(MIN_MESSAGE_CHARS, budget));
            budget -= clipped.text.length();
            JSONObject message = new JSONObject(source.toString()).put("text", clipped.text).put("chars", source.getString("text").length());
            if (clipped.truncated) { message.put("truncated", true); truncatedAny = true; }
            picked.add(0, message);
            start--;
        }
        JSONObject result = new JSONObject().put("messages", new JSONArray(picked)).put("hasMore", start > 0);
        if (start > 0 && !picked.isEmpty()) result.put("nextBeforeSeq", picked.get(0).getInt("seq"));
        if (truncatedAny) result.put("truncated", true);
        return result;
    }

    /**
     * A projected conversation as messages: the user's words and the assistant's answers, numbered from 1 in order.
     * Reasoning, tool calls, commentary, images and harness context blocks are not messages.
     */
    static List<JSONObject> messages(JSONObject view) throws Exception {
        List<JSONObject> out = new ArrayList<>();
        JSONArray turns = view.optJSONArray("turns");
        for (int t = 0; turns != null && t < turns.length(); t++) {
            JSONObject turn = turns.optJSONObject(t);
            JSONArray items = turn == null ? null : turn.optJSONArray("items");
            long at = turn == null ? 0 : Math.max(millis(turn.opt("startedAt")), millis(turn.opt("createdAt")));
            for (int i = 0; items != null && i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) continue;
                String type = item.optString("type"), role, text;
                if (type.equals("userMessage")) {
                    role = "user";
                    StringBuilder joined = new StringBuilder();
                    JSONArray parts = item.optJSONArray("content");
                    for (int p = 0; parts != null && p < parts.length(); p++) {
                        JSONObject part = parts.optJSONObject(p);
                        if (part == null || !(part.optString("type").equals("text") || part.optString("type").equals("inputText"))) continue;
                        String value = text(part.opt("text"));
                        if (value.isBlank() || CONTEXT_BLOCK.matcher(value).matches()) continue;
                        if (joined.length() > 0) joined.append('\n');
                        joined.append(value);
                    }
                    text = joined.toString();
                } else if (type.equals("agentMessage")) {
                    role = "assistant";
                    String phase = item.isNull("phase") ? "" : item.optString("phase");
                    if (phase.equals("commentary")) continue;
                    text = text(item.opt("text"));
                } else continue;
                if (text.isBlank()) continue;
                JSONObject message = new JSONObject().put("seq", out.size() + 1).put("role", role).put("text", text.strip());
                if (turn != null && !turn.optString("id").isEmpty()) message.put("turnId", turn.optString("id"));
                if (at > 0) message.put("at", at);
                out.add(message);
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- nodes

    private List<JSONObject> configuredNodes() throws Exception {
        if (remote == null) return List.of();
        return remote.configuredNodes();
    }

    private JSONObject enabledNode(String id, String task) throws Exception {
        if (remote == null) throw new IllegalStateException("SESSIONS_NO_NODE");
        JSONObject node = remote.configuredNode(id);
        if (!lists(node, task)) throw new SecurityException("SESSIONS_NODE_NOT_ENABLED");
        return node;
    }

    /** The machine to read from: {@code delegateDefaultNode} when it serves the task, else the first that does. */
    private JSONObject defaultNode(String task) throws Exception {
        String preferred = remote == null ? "" : remote.delegateDefaultNode();
        JSONObject first = null;
        for (JSONObject node : configuredNodes()) {
            if (!lists(node, task)) continue;
            if (node.getString("id").equals(preferred)) return node;
            if (first == null) first = node;
        }
        if (first == null) throw new IllegalStateException("SESSIONS_NO_NODE");
        return first;
    }

    private static boolean lists(JSONObject node, String task) {
        JSONArray tasks = node.optJSONArray("tasks");
        for (int i = 0; tasks != null && i < tasks.length(); i++) if (task.equals(tasks.optString(i))) return true;
        return false;
    }

    // ---------------------------------------------------------------- helpers

    private boolean hidden(String id) {
        try { return hidden.test(id); }
        catch (RuntimeException unknown) { return true; }
    }

    /** {@code current}, {@code archived} or {@code deleted} from {@code thread-availability/<id>.json}; "" when unknown. */
    private String availability(String id) {
        JSONObject marker = readJson(new File(new File(views.getParentFile(), "thread-availability"), id + ".json"));
        return marker == null ? "" : marker.optString("state");
    }

    private static JSONObject readJson(File file) {
        try {
            if (!file.isFile()) return null;
            return new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        } catch (Exception unreadable) {  // IOException, or org.json's (checked on Android) JSONException.
            return null;
        }
    }

    private static boolean containsAll(String haystack, String[] terms) {
        for (String term : terms) if (!term.isEmpty() && !haystack.contains(term)) return false;
        return true;
    }

    private static String text(Object value) { return value instanceof String ? (String) value : ""; }

    /** Seconds or milliseconds since the epoch, as milliseconds; 0 when absent. */
    static long millis(Object value) {
        if (!(value instanceof Number)) return 0;
        long raw = ((Number) value).longValue();
        if (raw <= 0) return 0;
        return raw < 100_000_000_000L ? raw * 1000 : raw;
    }

    static final class Clip {
        final String text;
        final boolean truncated;
        Clip(String text, boolean truncated) { this.text = text; this.truncated = truncated; }
    }

    /** At most {@code max} characters, never splitting a surrogate pair; a cut ends with "…". */
    static Clip clip(String value, int max) {
        if (value == null) return new Clip("", false);
        if (value.length() <= max) return new Clip(value, false);
        int cut = Math.max(0, max - 1);
        if (cut > 0 && Character.isHighSurrogate(value.charAt(cut - 1))) cut--;
        return new Clip(value.substring(0, cut) + "…", true);
    }

    private static String string(JSONObject spec, String key, String fallback, String code) {
        if (!spec.has(key)) return fallback;
        Object value = spec.opt(key);
        if (!(value instanceof String)) throw new IllegalArgumentException(code);
        return (String) value;
    }

    private static String optionalId(JSONObject spec, String key, Pattern pattern, String code) {
        String value = string(spec, key, "", code);
        if (!value.isEmpty() && !pattern.matcher(value).matches()) throw new IllegalArgumentException(code);
        return value;
    }

    private static int integer(JSONObject spec, String key, int fallback, int min, int max, String code) {
        if (!spec.has(key)) return fallback;
        Object value = spec.opt(key);
        if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() < min || ((Number) value).longValue() > max)
            throw new IllegalArgumentException(code);
        return ((Number) value).intValue();
    }

    private static String code(Exception failure) {
        String message = failure.getMessage();
        return message != null && message.matches("[A-Z][A-Z0-9_:]{2,96}") ? message : "REMOTE_NODE_UNREACHABLE";
    }
}
