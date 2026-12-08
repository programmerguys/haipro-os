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
 * The single chat's conversation desk: looking conversations up ({@code sessions/list}, {@code sessions/read}) and
 * managing them ({@code sessions/create}, {@code sessions/send}, {@code sessions/stop}, {@code sessions/rename},
 * {@code sessions/archive}, {@code sessions/unarchive}, {@code sessions/delete}).
 *
 * <p>{@code scope:"local"} reads this phone's conversations from the chat projection the conversation list
 * itself shows ({@code agent-view/threads.json} and {@code agent-view/<id>.json}, see {@code AgentViews}). It
 * keeps only what a person said and what the assistant answered (role, time, text); reasoning, tool calls,
 * commentary and harness context blocks are left out. {@code scope:"remote"} asks one of the owner's machines
 * through the signed synchronous call of {@link RemoteNodeBridge#call} ({@code sessions.list}, {@code sessions.read},
 * {@code sessions.send}, {@code sessions.stop}, each opt-in on the machine and in its phone-side node entry).
 * {@code scope:"all"} (list only) merges both, newest first; a machine that cannot be reached is reported in
 * {@code errors} instead of failing the list.
 *
 * <p>Local writes go through an {@link Actuator} the broker installs ({@code BrokerSessionActuator}): the same paths
 * the conversation list and composer use, so a conversation created, renamed, sent to, stopped, archived or deleted
 * here looks exactly as if the owner had done it by hand. A message is always queued as an ordinary task, never run
 * inside the call, so the caller's own turn can never wait on itself. Guard rails: the main single chat (and any
 * conversation with a running turn) cannot be archived or deleted, the main single chat cannot send to or stop
 * itself while it runs, and sends are capped per conversation (queued backlog and a rolling rate) so two
 * conversations can never drive each other in a loop.
 *
 * <p>Everything a machine returns is untrusted outside content: it is re-validated and clipped here.
 */
final class SessionDirectory {
    static final String LIST_TASK = "sessions.list", READ_TASK = "sessions.read", SEND_TASK = "sessions.send", STOP_TASK = "sessions.stop";
    static final Set<String> WRITE_ACTIONS = Set.of("sessions/create", "sessions/send", "sessions/stop", "sessions/rename",
            "sessions/archive", "sessions/unarchive", "sessions/delete");
    static final String LOCAL_PROVIDER = "phone";
    static final int DEFAULT_LIMIT = 20, MAX_LIMIT = 50;
    /**
     * {@code maxCharsPerMessage}: absent or 0 returns every message whole; a positive value clips each text to it
     * (an opt-in skim, any size).
     */
    static final int FULL_MESSAGES = 0;
    /**
     * One read's messages as sent back (JSON, UTF-8 bytes). It keeps the whole answer under the 6,000,000-byte cap of
     * the app's native socket ({@code NativeClient}) and the 8 MiB open-access / gateway result caps. Older messages
     * past it wait for the next page; only a single message larger than it on its own is cut (a memory-bomb floor).
     */
    static final int MAX_PAGE_BYTES = 4_000_000;
    /**
     * The signed answer this phone accepts from a Mac's {@code sessions.read} ({@code maxResponseBytes}), below
     * {@link RemoteNodeBridge#MAX_RESPONSE_BYTES}. A bridge that predates it answers {@code INPUT_INVALID}; the read is
     * then asked again in the legacy form ({@link #LEGACY_MAX_MESSAGE_CHARS}, 64 KiB answers).
     */
    static final int REMOTE_READ_BYTES = 6 * 1024 * 1024;
    static final int LEGACY_MIN_MESSAGE_CHARS = 80, LEGACY_MAX_MESSAGE_CHARS = 8000;
    static final int MAX_QUERY_CHARS = 200, TITLE_CHARS = 200, PREVIEW_CHARS = 300;
    /** Conversation files a content search opens at most (the list itself is never cut short by it). */
    static final int MAX_CONTENT_SCAN = 200;
    static final int MAX_REMOTE_NODES = 8;
    /** One message (the composer's own cap) and one title (the native rename's cap). */
    static final int MAX_TEXT_CHARS = 16_000, MAX_TITLE_CHARS = 120;
    /**
     * Messages sent here that may wait unstarted in one conversation at once: a memory guard only (each is at most
     * {@link #MAX_TEXT_CHARS}), high enough that a coordinating Bot can hand one worker conversation a whole batch.
     */
    static final int MAX_PENDING_SENDS = 50;
    /**
     * Rolling send budget: per conversation and in all, over {@link #SEND_WINDOW_MS}. A runaway guard against two
     * conversations driving each other forever, sized so a coordinating Bot can fan work out to many Bots in parallel.
     */
    static final int MAX_SENDS_PER_TARGET = 60, MAX_SENDS_TOTAL = 400;
    static final long SEND_WINDOW_MS = 10 * 60_000L;
    private static final Pattern LOCAL_ID = Pattern.compile("[a-f0-9-]{36}");
    private static final Pattern REMOTE_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:@-]{0,127}");
    private static final Pattern PROVIDER = Pattern.compile("[a-z][a-z0-9_.-]{0,63}");
    private static final Pattern NODE = Pattern.compile("[a-z0-9][a-z0-9_-]{0,31}");
    private static final Pattern MODEL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:/@+-]{0,127}");
    /** A user-message part that is only a harness context block such as {@code <environment_context>...</environment_context>}. */
    private static final Pattern CONTEXT_BLOCK = Pattern.compile("\\A\\s*<([a-z][a-z0-9_-]{2,63})>[\\s\\S]*</\\1>\\s*\\z");
    private static final Set<String> LIST_FIELDS = Set.of("scope", "query", "limit", "nodeId", "provider", "source", "includeArchived");
    private static final Set<String> READ_FIELDS = Set.of("scope", "sessionId", "limit", "beforeSeq", "maxCharsPerMessage", "nodeId", "provider", "source");
    /** A machine-side native run ID ({@code adoptedTaskId}). */
    private static final Pattern TASK_ID = Pattern.compile("dg_[0-9a-f]{8,32}");
    private static final Set<String> CREATE_FIELDS = Set.of("title", "prompt", "model");
    private static final Set<String> SEND_FIELDS = Set.of("scope", "sessionId", "text", "model", "nodeId", "provider");
    private static final Set<String> STOP_FIELDS = Set.of("scope", "sessionId", "nodeId", "provider");
    private static final Set<String> RENAME_FIELDS = Set.of("sessionId", "title");
    private static final Set<String> ID_FIELDS = Set.of("sessionId");

    /**
     * This phone's conversation runtime, as the conversation list and composer drive it. Installed by TaskBroker
     * ({@code BrokerSessionActuator}); host tests use a fake. Every ID passed in is a validated local ID.
     */
    interface Actuator {
        /** A new, empty conversation on the default connection; its ID. */
        String create() throws Exception;
        /** The owner's own rename: the title is locked against generated titles. */
        void rename(String sessionId, String title) throws Exception;
        /** {@code archive} or {@code delete} through the shared removal store; its receipt. */
        JSONObject remove(String sessionId, String target) throws Exception;
        /** Brings an archived conversation back to the list. */
        void unarchive(String sessionId) throws Exception;
        /** The running turn's ID, "" when idle. */
        String activeTurn(String sessionId) throws Exception;
        /** Interrupts that running turn. */
        void interrupt(String sessionId, String turnId) throws Exception;
        /** Queues one message as an ordinary task in that conversation ({@code model} may be ""); its task ID. */
        String queue(String sessionId, String text, String model) throws Exception;
        /** Cancels that conversation's tasks that have not started; how many. */
        int cancelQueued(String sessionId) throws Exception;
        /** Messages queued through {@link #queue} in that conversation that have not started yet. */
        int pendingSends(String sessionId) throws Exception;
    }

    /** The chat projection directory ({@code <runtime>/agent-view}); its parent holds {@code thread-availability/}. */
    final File views;
    final RemoteNodeBridge remote;
    /** Conversations that must not be shown (pending removal, the broker's own internal threads); set by TaskBroker. */
    volatile Predicate<String> hidden = id -> false;
    /** The local write path; null leaves only the lookups available ({@code SESSIONS_CONTROL_UNAVAILABLE}). */
    volatile Actuator actuator;
    /** The main single chat's conversation ID (the ambient hub's record), or null when unknown; set by HaiproControl. */
    volatile java.util.function.Supplier<String> mainThread = () -> null;
    java.util.function.LongSupplier clock = System::currentTimeMillis;
    /** Recent sends ({@code [time, target]}), for the rolling budget; guarded by itself. */
    private final java.util.ArrayDeque<Object[]> sends = new java.util.ArrayDeque<>();

    SessionDirectory(File views, RemoteNodeBridge remote) {
        this.views = views;
        this.remote = remote;
    }

    JSONObject control(String action, JSONObject spec) throws Exception {
        switch (action) {
            case "sessions/list": return list(spec);
            case "sessions/read": return read(spec);
            case "sessions/create": return create(spec);
            case "sessions/send": return send(spec);
            case "sessions/stop": return stop(spec);
            case "sessions/rename": return rename(spec);
            case "sessions/archive": return archive(spec, true);
            case "sessions/unarchive": return archive(spec, false);
            case "sessions/delete": return delete(spec);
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
        String provider = providerOrSource(spec);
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
        row.put("updatedAtMs", row.getLong("updatedAt"));
        origin(raw, row, provider);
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
        int chars = integer(spec, "maxCharsPerMessage", FULL_MESSAGES, 0, Integer.MAX_VALUE, "SESSIONS_CHARS_INVALID");
        String nodeId = optionalId(spec, "nodeId", NODE, "SESSIONS_NODE_INVALID");
        String provider = providerOrSource(spec);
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
        JSONObject input = new JSONObject().put("provider", provider).put("sessionId", sessionId).put("limit", limit)
                .put("maxResponseBytes", REMOTE_READ_BYTES);
        if (chars > 0) input.put("maxCharsPerMessage", chars);
        if (before > 0) input.put("beforeSeq", before);
        JSONObject answer;
        try {
            answer = remote.call(node.getString("id"), READ_TASK, input);
        } catch (IllegalStateException refused) {
            // A bridge that predates maxResponseBytes refuses the unknown field: ask once more the way it understands
            // (it clips at 8000 characters and fits a 64 KiB answer; its truncated/chars flags are passed on).
            if (!"REMOTE_CALL_REJECTED:INPUT_INVALID".equals(refused.getMessage())) throw refused;
            input.remove("maxResponseBytes");
            input.put("maxCharsPerMessage", chars > 0 ? Math.max(LEGACY_MIN_MESSAGE_CHARS, Math.min(LEGACY_MAX_MESSAGE_CHARS, chars)) : LEGACY_MAX_MESSAGE_CHARS);
            answer = remote.call(node.getString("id"), READ_TASK, input);
        }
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
            if (at <= 0) at = millis(one.opt("timestampMs"));
            if (at > 0) message.put("at", at).put("timestampMs", at);
            // The Mac already cut it (an explicit maxCharsPerMessage, a legacy bridge or its own size floor): say so.
            if (one.optBoolean("truncated")) {
                message.put("truncated", true);
                if (one.opt("chars") instanceof Number && one.optInt("chars") > 0) message.put("chars", one.optInt("chars"));
            }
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
        origin(answer, result, provider);
        return result.put("scope", "remote").put("nodeId", node.getString("id")).put("nodeLabel", node.optString("label"))
                .put("provider", provider).put("sessionId", sessionId).put("title", clip(text(answer.opt("title")), TITLE_CHARS).text)
                .put("readOnly", true).put("untrusted", true);
    }

    /**
     * The newest {@code limit} messages before {@code beforeSeq} (0: the end), oldest first. {@code maxChars} > 0 clips
     * each text to it; 0 keeps texts whole. Older messages past {@link #MAX_PAGE_BYTES} wait for the next page.
     * A source message may already carry {@code truncated} and its original {@code chars} (cut on a Mac).
     */
    static JSONObject page(List<JSONObject> all, int limit, int beforeSeq, int maxChars) throws Exception {
        return page(all, limit, beforeSeq, maxChars, MAX_PAGE_BYTES);
    }

    static JSONObject page(List<JSONObject> all, int limit, int beforeSeq, int maxChars, int maxBytes) throws Exception {
        List<JSONObject> picked = new ArrayList<>();
        long budget = maxBytes;
        int end = all.size();
        while (end > 0 && beforeSeq > 0 && all.get(end - 1).getInt("seq") >= beforeSeq) end--;
        int start = end;
        boolean truncatedAny = false;
        while (start > 0 && picked.size() < limit) {
            JSONObject source = all.get(start - 1);
            String original = source.getString("text");
            Clip clipped = maxChars > 0 ? clip(original, maxChars) : new Clip(original, false);
            JSONObject message = new JSONObject(source.toString()).put("text", clipped.text)
                    .put("chars", source.optBoolean("truncated") ? source.optInt("chars", original.length()) : original.length());
            long size = bytes(message);
            if (size > budget && !picked.isEmpty()) break;
            if (size > budget) { // One message larger than a whole page on its own: the only cut made without being asked.
                clipped = fitBytes(message, clipped.text, budget);
                message.put("text", clipped.text);
                size = bytes(message);
            }
            budget -= size;
            if (clipped.truncated || source.optBoolean("truncated")) { message.put("truncated", true); truncatedAny = true; }
            else message.remove("truncated");
            picked.add(0, message);
            start--;
        }
        JSONObject result = new JSONObject().put("messages", new JSONArray(picked)).put("hasMore", start > 0);
        if (start > 0 && !picked.isEmpty()) result.put("nextBeforeSeq", picked.get(0).getInt("seq"));
        if (truncatedAny) result.put("truncated", true);
        return result;
    }

    /** UTF-8 bytes of {@code message} as JSON, with room for its {@code "truncated":true,} flag. */
    private static long bytes(JSONObject message) {
        return message.toString().getBytes(StandardCharsets.UTF_8).length + 20L;
    }

    /** The longest clip of {@code text} whose message fits {@code budget} bytes (binary search over the length). */
    private static Clip fitBytes(JSONObject message, String text, long budget) throws Exception {
        int low = 1, high = text.length();
        Clip best = clip(text, 1);
        JSONObject probe = new JSONObject(message.toString());
        while (low <= high) {
            int mid = (low + high) >>> 1;
            Clip candidate = clip(text, mid);
            if (bytes(probe.put("text", candidate.text)) <= budget) { best = candidate; low = mid + 1; }
            else high = mid - 1;
        }
        return new Clip(best.text, true);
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

    /**
     * v2.0 Projects: one local conversation's turns as {@code local_task} rows (newest first): the owner's words that
     * opened each turn as its title and prompt, and the turn's state ({@code inProgress} → running, {@code interrupted}
     * → cancelled). A missing or unreadable conversation has none.
     */
    List<JSONObject> localTasks(String sessionId, int limit) throws Exception {
        List<JSONObject> out = new ArrayList<>();
        if (sessionId == null || !LOCAL_ID.matcher(sessionId).matches() || hidden(sessionId)) return out;
        JSONObject view = readJson(new File(views, sessionId + ".json"));
        JSONArray turns = view == null ? null : view.optJSONArray("turns");
        for (int t = turns == null ? -1 : turns.length() - 1; t >= 0 && out.size() < limit; t--) {
            JSONObject turn = turns.optJSONObject(t);
            if (turn == null || turn.optString("id").isEmpty()) continue;
            String prompt = "";
            JSONArray items = turn.optJSONArray("items");
            for (int i = 0; items != null && i < items.length() && prompt.isEmpty(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null || !"userMessage".equals(item.optString("type"))) continue;
                JSONArray parts = item.optJSONArray("content");
                for (int p = 0; parts != null && p < parts.length(); p++) {
                    JSONObject part = parts.optJSONObject(p);
                    if (part == null || !(part.optString("type").equals("text") || part.optString("type").equals("inputText"))) continue;
                    String value = text(part.opt("text"));
                    if (value.isBlank() || CONTEXT_BLOCK.matcher(value).matches()) continue;
                    prompt = prompt.isEmpty() ? value.strip() : prompt + "\n" + value.strip();
                }
            }
            String status = switch (turn.optString("status")) {
                case "inProgress" -> "running";
                case "completed" -> "completed";
                case "interrupted", "cancelled" -> "cancelled";
                case "queued" -> "queued";
                default -> "failed";
            };
            long started = Math.max(millis(turn.opt("startedAt")), millis(turn.opt("createdAt")));
            long finished = Math.max(millis(turn.opt("completedAt")), millis(turn.opt("updatedAt")));
            String title = prompt.replaceAll("\\s+", " ").trim();
            JSONObject row = new JSONObject().put("id", turn.getString("id")).put("kind", "local_task")
                    .put("title", clip(title.isEmpty() ? "Turn" : title, 120).text).put("prompt", clip(prompt, 4000).text).put("status", status)
                    .put("nodeId", "phone").put("nodeLabel", "Phone").put("startedAtMs", started).put("updatedAtMs", Math.max(started, finished));
            if (finished > started && !"running".equals(status) && started > 0) row.put("durationMs", finished - started);
            out.add(row);
        }
        return out;
    }

    /**
     * Project heartbeat ({@link SupervisorPulseScheduler}): the newest turn of a local conversation whose owner-side message
     * carries {@code marker}, as {@code {turnId, status, text}} (status as in {@link #localTasks}; {@code text} the turn's
     * last final answer, "" until there is one), or null while no such turn is in the conversation yet.
     */
    JSONObject markedTurn(String sessionId, String marker) throws Exception {
        if (sessionId == null || !LOCAL_ID.matcher(sessionId).matches() || marker == null || marker.isEmpty()) return null;
        JSONObject view = readJson(new File(views, sessionId + ".json"));
        JSONArray turns = view == null ? null : view.optJSONArray("turns");
        for (int t = turns == null ? -1 : turns.length() - 1; t >= 0; t--) {
            JSONObject turn = turns.optJSONObject(t);
            JSONArray items = turn == null ? null : turn.optJSONArray("items");
            boolean marked = false;
            String reply = "";
            for (int i = 0; items != null && i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) continue;
                if ("userMessage".equals(item.optString("type"))) {
                    JSONArray parts = item.optJSONArray("content");
                    for (int p = 0; parts != null && p < parts.length(); p++) {
                        JSONObject part = parts.optJSONObject(p);
                        if (part != null && text(part.opt("text")).contains(marker)) marked = true;
                    }
                } else if ("agentMessage".equals(item.optString("type"))
                        && !"commentary".equals(item.isNull("phase") ? "" : item.optString("phase"))
                        && !text(item.opt("text")).isBlank()) reply = text(item.opt("text")).strip();
            }
            if (!marked) continue;
            String status = switch (turn.optString("status")) {
                case "inProgress", "" -> "running";
                case "completed" -> "completed";
                case "interrupted", "cancelled" -> "cancelled";
                case "queued" -> "queued";
                default -> "failed";
            };
            return new JSONObject().put("turnId", turn.optString("id")).put("status", status).put("text", clip(reply, MAX_TEXT_CHARS).text);
        }
        return null;
    }

    private static final Pattern FEED_ENVELOPE = Pattern.compile("^\\s*(?:```\\w*\\s*)?(?:@taku\\.reply/|\\{[^\\n]*\"catalogVersion\")");
    private static final Pattern REASONING_HEADING = Pattern.compile("^\\s*\\*\\*([^*\\n]{1,200})\\*\\*");
    private static final Pattern WEB_TOOL = Pattern.compile("web|search|browse|browser|url|fetch|surf|internet");
    private static final Pattern PHONE_TOOL = Pattern.compile("phone|screen|tap|swipe|open_app|android");
    private static final Pattern COMPUTER_TOOL = Pattern.compile("delegate|remote|mac|runtime|node");
    private static final Pattern MEMORY_TOOL = Pattern.compile("memory|recall|remember|history|session|conversation|asset|fact|profile|soul");
    private static final Pattern WRITE_TOOL = Pattern.compile("write|edit|replace|patch|create_file|save|apply|insert|delete_file|move_file");
    private static final Pattern READ_TOOL = Pattern.compile("read|view|open_file|cat|list_dir|ls|grep|find|glob");
    private static final Set<String> READ_CMDS = Set.of("cat", "head", "tail", "less", "more", "nl", "bat", "sed", "awk", "rg", "grep", "ls", "find", "fd", "wc", "jq", "file", "stat", "tree", "diff");
    private static final Set<String> WRITE_CMDS = Set.of("apply_patch", "applypatch", "tee", "touch", "mkdir", "mv", "cp", "rm", "chmod", "truncate", "patch");
    private static final Set<String> WEB_CMDS = Set.of("curl", "wget", "http", "https");

    /**
     * v2.0 Projects sidebar summary for one local conversation: its newest plain-text message ({@code lastMessagePreview},
     * {@code lastMessageAt}), its newest activity of any kind ({@code lastActivityAt}: that message or its latest turn's last
     * moment, whichever is newer) and, while its latest turn is running or queued, what it is doing right now
     * ({@code activeActivity} and optional {@code activeStatusText}). Returns null when the view is missing.
     */
    JSONObject conversationSummary(String sessionId) throws Exception {
        if (sessionId == null || !LOCAL_ID.matcher(sessionId).matches() || hidden(sessionId)) return null;
        JSONObject view = readJson(new File(views, sessionId + ".json"));
        if (view == null) return null;
        JSONObject out = new JSONObject();
        List<JSONObject> all = messages(view);
        for (int i = all.size() - 1; i >= 0; i--) {
            JSONObject message = all.get(i);
            String body = text(message.opt("text")).replaceAll("\\s+", " ").trim();
            if (body.isEmpty() || FEED_ENVELOPE.matcher(body).find()) continue;
            out.put("lastMessagePreview", clip(body, 160).text);
            long at = message.optLong("at");
            if (at > 0) out.put("lastMessageAt", at).put("lastActivityAt", at);
            break;
        }
        JSONArray turns = view.optJSONArray("turns");
        if (turns != null && turns.length() > 0) {
            JSONObject latest = turns.optJSONObject(turns.length() - 1);
            if (latest != null) {
                long turnAt = Math.max(millis(latest.opt("completedAt")), Math.max(millis(latest.opt("updatedAt")),
                        Math.max(millis(latest.opt("startedAt")), millis(latest.opt("createdAt")))));
                if (turnAt > out.optLong("lastMessageAt") && out.has("lastMessagePreview")) out.put("lastMessageAt", turnAt);
                // Any turn counts as activity, even one with no plain-text message yet (a Bot still at work on its first reply).
                if (turnAt > out.optLong("lastActivityAt")) out.put("lastActivityAt", turnAt);
                String status = latest.optString("status");
                if ("inProgress".equals(status) || "queued".equals(status)) {
                    String activity = "thinking";
                    String statusText = "";
                    JSONArray items = latest.optJSONArray("items");
                    for (int i = items == null ? -1 : items.length() - 1; i >= 0; i--) {
                        JSONObject item = items.optJSONObject(i);
                        if (item == null) continue;
                        String type = item.optString("type");
                        if ("userMessage".equals(type) || type.isEmpty()) continue;
                        activity = classifyActiveItem(item);
                        if ("reasoning".equals(type)) {
                            String raw = text(item.opt("summary"));
                            if (raw.isEmpty()) raw = text(item.opt("text"));
                            java.util.regex.Matcher heading = REASONING_HEADING.matcher(raw);
                            if (heading.find()) statusText = clip(heading.group(1).replaceAll("\\s+", " ").trim(), 60).text;
                        }
                        break;
                    }
                    out.put("activeActivity", activity);
                    if (!statusText.isEmpty()) out.put("activeStatusText", statusText);
                }
            }
        }
        return out.length() == 0 ? null : out;
    }

    private static String classifyActiveItem(JSONObject item) {
        String type = item.optString("type");
        switch (type) {
            case "reasoning":
            case "agentMessage":
                return "thinking";
            case "webSearch":
                return "browsing";
            case "fileChange":
                return "writing";
            case "collabAgentToolCall":
            case "collabToolCall":
                return "computer";
            case "commandExecution": {
                String cmd = text(item.opt("command"));
                if (cmd.isEmpty()) cmd = text(item.opt("text"));
                String first = cmd.split("\\n", 2)[0].trim().toLowerCase(Locale.ROOT);
                if (first.contains("delegate/") || first.contains("remote/")) return "computer";
                if (first.contains("sessions/") || first.contains("assets/") || first.contains("org.agentos.memory")) return "recalling";
                String[] tokens = first.split("\\s+");
                String bin = tokens.length > 0 ? tokens[0].replaceAll("^.*/", "") : "";
                if (WEB_CMDS.contains(bin)) return "browsing";
                if (WRITE_CMDS.contains(bin)) return "writing";
                if (READ_CMDS.contains(bin)) return "reading";
                return "working";
            }
            default: {
                String joined = (item.optString("tool") + " " + item.optString("name") + " "
                        + item.optString("server") + " " + item.optString("namespace") + " " + type).toLowerCase(Locale.ROOT);
                if (WEB_TOOL.matcher(joined).find()) return "browsing";
                if (PHONE_TOOL.matcher(joined).find()) return "phone";
                if (COMPUTER_TOOL.matcher(joined).find()) return "computer";
                if (MEMORY_TOOL.matcher(joined).find()) return "recalling";
                if (WRITE_TOOL.matcher(joined).find()) return "writing";
                if (READ_TOOL.matcher(joined).find()) return "reading";
                return "working";
            }
        }
    }

    // ---------------------------------------------------------------- manage

    /**
     * {@code sessions/create}: a new conversation on this phone, at once. With {@code title} it is renamed (and the
     * title locked); with {@code prompt} that first message is queued and runs in the background ({@code model} picks
     * the model for it). The new ID is returned even when the title or the message could not be applied; those
     * failures are named in {@code titleError} / {@code sendError}.
     */
    JSONObject create(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, CREATE_FIELDS);
        String title = optionalTitle(spec);
        String prompt = spec.has("prompt") ? message(spec, "prompt") : "";
        String model = optionalId(spec, "model", MODEL, "SESSIONS_MODEL_INVALID");
        if (!model.isEmpty() && prompt.isEmpty()) throw new IllegalArgumentException("SESSIONS_MODEL_NEEDS_PROMPT");
        Actuator act = actuator();
        Object[] reserved = prompt.isEmpty() ? null : reserve("*new*");
        String id;
        try { id = act.create(); }
        catch (Exception failure) { release(reserved); throw failure; }
        if (id == null || !LOCAL_ID.matcher(id).matches()) throw new IllegalStateException("SESSIONS_CREATE_FAILED");
        JSONObject result = new JSONObject().put("scope", "local").put("provider", LOCAL_PROVIDER).put("sessionId", id).put("created", true);
        if (!title.isEmpty()) {
            try { act.rename(id, title); result.put("title", title).put("titleLocked", true); }
            catch (Exception failure) { result.put("titleError", code(failure, "SESSIONS_RENAME_FAILED")); }
        }
        if (!prompt.isEmpty()) {
            try {
                String task = act.queue(id, prompt, model);
                result.put("queued", true).put("taskId", task);
                if (!model.isEmpty()) result.put("model", model);
            } catch (Exception failure) {
                release(reserved);
                result.put("queued", false).put("sendError", code(failure, "SESSIONS_SEND_FAILED"));
            }
        } else result.put("queued", false);
        return result;
    }

    /**
     * {@code sessions/send}: one message to a conversation, which then runs it. Local: queued as an ordinary task in
     * that conversation (after its running turn, if any); never run inside this call. Remote: {@code sessions.send}
     * on the machine, which starts it there.
     */
    JSONObject send(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, SEND_FIELDS);
        String scope = writeScope(spec);
        String text = message(spec, "text");
        String sessionId = string(spec, "sessionId", "", "SESSIONS_ID_INVALID");
        if (scope.equals("remote")) {
            if (spec.has("model")) throw new IllegalArgumentException("UNSUPPORTED_PARAMETER");
            RemoteTarget target = remoteTarget(spec, sessionId, SEND_TASK);
            Object[] reserved = reserve("remote:" + target.node.getString("id") + "/" + target.provider + "/" + sessionId);
            JSONObject answer;
            try {
                answer = remote.call(target.node.getString("id"), SEND_TASK,
                        new JSONObject().put("provider", target.provider).put("sessionId", sessionId).put("text", text));
            } catch (Exception failure) { release(reserved); throw failure; }
            return target.header(new JSONObject().put("sent", true).put("accepted", answer.optBoolean("accepted", true)), sessionId)
                    .put("chars", text.length()).put("untrusted", true);
        }
        String model = optionalId(spec, "model", MODEL, "SESSIONS_MODEL_INVALID");
        localTarget(spec, sessionId);
        String availability = availability(sessionId);
        if (availability.equals("archived")) throw new IllegalStateException("SESSIONS_ARCHIVED");
        Actuator act = actuator();
        String active = act.activeTurn(sessionId);
        if (active == null) active = "";
        // The main single chat running this very call would only queue a message to itself: refuse, never loop.
        if (!active.isEmpty() && sessionId.equals(mainThread())) throw new IllegalStateException("SESSIONS_SELF_SEND");
        if (act.pendingSends(sessionId) >= MAX_PENDING_SENDS) throw new IllegalStateException("SESSIONS_SEND_BACKLOG");
        Object[] reserved = reserve(sessionId);
        String task;
        try { task = act.queue(sessionId, text, model); }
        catch (Exception failure) { release(reserved); throw failure; }
        JSONObject result = new JSONObject().put("scope", "local").put("provider", LOCAL_PROVIDER).put("sessionId", sessionId)
                .put("sent", true).put("queued", true).put("taskId", task).put("busy", !active.isEmpty()).put("chars", text.length());
        if (!model.isEmpty()) result.put("model", model);
        return result;
    }

    /**
     * {@code sessions/stop}: interrupts the running turn and cancels the messages still waiting in that conversation.
     * Idle is not an error ({@code stopped:false}). The main single chat cannot stop itself while it runs.
     */
    JSONObject stop(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, STOP_FIELDS);
        String scope = writeScope(spec);
        String sessionId = string(spec, "sessionId", "", "SESSIONS_ID_INVALID");
        if (scope.equals("remote")) {
            RemoteTarget target = remoteTarget(spec, sessionId, STOP_TASK);
            JSONObject answer = remote.call(target.node.getString("id"), STOP_TASK,
                    new JSONObject().put("provider", target.provider).put("sessionId", sessionId));
            return target.header(new JSONObject().put("stopped", answer.optBoolean("stopped", true)), sessionId).put("untrusted", true);
        }
        localTarget(spec, sessionId);
        Actuator act = actuator();
        String active = act.activeTurn(sessionId);
        if (active == null) active = "";
        if (!active.isEmpty() && sessionId.equals(mainThread())) throw new IllegalStateException("SESSIONS_SELF_STOP");
        int cancelled = act.cancelQueued(sessionId);
        JSONObject result = new JSONObject().put("scope", "local").put("provider", LOCAL_PROVIDER).put("sessionId", sessionId)
                .put("cancelledQueued", cancelled);
        if (!active.isEmpty()) {
            act.interrupt(sessionId, active);
            result.put("interruptedTurnId", active);
        }
        return result.put("stopped", !active.isEmpty() || cancelled > 0);
    }

    /** {@code sessions/rename}: the owner's own rename, so a generated title never replaces it. */
    JSONObject rename(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, RENAME_FIELDS);
        String sessionId = string(spec, "sessionId", "", "SESSIONS_ID_INVALID");
        String title = optionalTitle(spec);
        if (title.isEmpty()) throw new IllegalArgumentException("SESSIONS_TITLE_INVALID");
        localTarget(spec, sessionId);
        actuator().rename(sessionId, title);
        return new JSONObject().put("scope", "local").put("provider", LOCAL_PROVIDER).put("sessionId", sessionId)
                .put("title", title).put("titleLocked", true);
    }

    /** {@code sessions/archive} ({@code archive} true) and {@code sessions/unarchive}. */
    JSONObject archive(JSONObject spec, boolean archive) throws Exception {
        WorkItemStore.only(spec, ID_FIELDS);
        String sessionId = string(spec, "sessionId", "", "SESSIONS_ID_INVALID");
        localTarget(spec, sessionId);
        boolean archived = availability(sessionId).equals("archived");
        JSONObject result = new JSONObject().put("scope", "local").put("provider", LOCAL_PROVIDER).put("sessionId", sessionId);
        if (!archive) {
            if (!archived) throw new IllegalStateException("SESSIONS_NOT_ARCHIVED");
            actuator().unarchive(sessionId);
            return result.put("archived", false);
        }
        if (archived) return result.put("archived", true).put("already", true);
        protect(sessionId);
        return result.put("archived", true).put("receipt", actuator().remove(sessionId, "archive"));
    }

    /** {@code sessions/delete}: final. Never the main single chat, never a conversation whose turn is running. */
    JSONObject delete(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, ID_FIELDS);
        String sessionId = string(spec, "sessionId", "", "SESSIONS_ID_INVALID");
        localTarget(spec, sessionId);
        protect(sessionId);
        return new JSONObject().put("scope", "local").put("provider", LOCAL_PROVIDER).put("sessionId", sessionId)
                .put("deleted", true).put("receipt", actuator().remove(sessionId, "delete"));
    }

    /** Archive and delete guard: the main single chat, and any conversation in the middle of a turn (stop it first). */
    private void protect(String sessionId) throws Exception {
        if (sessionId.equals(mainThread())) throw new SecurityException("SESSIONS_MAIN_THREAD_PROTECTED");
        String active = actuator().activeTurn(sessionId);
        if (active != null && !active.isEmpty()) throw new IllegalStateException("SESSIONS_BUSY");
    }

    private Actuator actuator() {
        Actuator act = actuator;
        if (act == null) throw new IllegalStateException("SESSIONS_CONTROL_UNAVAILABLE");
        return act;
    }

    private String mainThread() {
        try {
            String id = mainThread.get();
            return id == null || id.isEmpty() ? null : id;
        } catch (RuntimeException unknown) { return null; }
    }

    /** A visible conversation on this phone: valid ID, not internal or being removed, not deleted, and known to the projection. */
    private void localTarget(JSONObject spec, String sessionId) {
        if (!string(spec, "provider", LOCAL_PROVIDER, "SESSIONS_PROVIDER_INVALID").equals(LOCAL_PROVIDER) || spec.has("nodeId"))
            throw new IllegalArgumentException("SESSIONS_SCOPE_INVALID");
        if (!LOCAL_ID.matcher(sessionId).matches()) throw new IllegalArgumentException("SESSIONS_ID_INVALID");
        if (hidden(sessionId) || availability(sessionId).equals("deleted")) throw new IllegalArgumentException("SESSIONS_NOT_FOUND");
        JSONObject view = readJson(new File(views, sessionId + ".json"));
        if (view != null && sessionId.equals(view.optString("id"))) return;
        JSONObject index = readJson(new File(views, "threads.json"));
        JSONArray data = index == null ? null : index.optJSONArray("data");
        for (int i = 0; data != null && i < data.length(); i++) {
            JSONObject row = data.optJSONObject(i);
            if (row != null && sessionId.equals(row.optString("id"))) return;
        }
        throw new IllegalArgumentException("SESSIONS_NOT_FOUND");
    }

    private static String writeScope(JSONObject spec) {
        String scope = string(spec, "scope", "local", "SESSIONS_SCOPE_INVALID");
        if (!scope.equals("local") && !scope.equals("remote")) throw new IllegalArgumentException("SESSIONS_SCOPE_INVALID");
        return scope;
    }

    private static String message(JSONObject spec, String key) {
        String value = string(spec, key, "", "SESSIONS_TEXT_INVALID");
        if (value.isBlank() || value.length() > MAX_TEXT_CHARS) throw new IllegalArgumentException("SESSIONS_TEXT_INVALID");
        return value;
    }

    private static String optionalTitle(JSONObject spec) {
        if (!spec.has("title")) return "";
        String title = string(spec, "title", "", "SESSIONS_TITLE_INVALID").strip();
        if (title.isEmpty() || title.length() > MAX_TITLE_CHARS || title.chars().anyMatch(c -> c < 32))
            throw new IllegalArgumentException("SESSIONS_TITLE_INVALID");
        return title;
    }

    /**
     * Takes one send from the per-conversation and overall rolling budgets, atomically, before anything is queued or
     * sent; refuses past either. {@link #release} gives it back when the send then fails.
     */
    private Object[] reserve(String target) {
        synchronized (sends) {
            long now = clock.getAsLong();
            while (!sends.isEmpty() && (long) sends.peekFirst()[0] <= now - SEND_WINDOW_MS) sends.pollFirst();
            int mine = 0;
            for (Object[] sent : sends) if (target.equals(sent[1])) mine++;
            if (mine >= MAX_SENDS_PER_TARGET || sends.size() >= MAX_SENDS_TOTAL) throw new IllegalStateException("SESSIONS_SEND_RATE_LIMITED");
            Object[] entry = {now, target};
            sends.addLast(entry);
            return entry;
        }
    }

    private void release(Object[] entry) {
        if (entry == null) return;
        synchronized (sends) { sends.remove(entry); }
    }

    /** A machine-side conversation to write to: its validated ID and provider, on a machine that enabled the task. */
    private final class RemoteTarget {
        final JSONObject node;
        final String provider;
        RemoteTarget(JSONObject node, String provider) { this.node = node; this.provider = provider; }
        JSONObject header(JSONObject result, String sessionId) throws Exception {
            return result.put("scope", "remote").put("nodeId", node.getString("id")).put("nodeLabel", node.optString("label"))
                    .put("provider", provider).put("sessionId", sessionId);
        }
    }

    private RemoteTarget remoteTarget(JSONObject spec, String sessionId, String task) throws Exception {
        String nodeId = optionalId(spec, "nodeId", NODE, "SESSIONS_NODE_INVALID");
        String provider = optionalId(spec, "provider", PROVIDER, "SESSIONS_PROVIDER_INVALID");
        if (!REMOTE_ID.matcher(sessionId).matches()) throw new IllegalArgumentException("SESSIONS_ID_INVALID");
        if (provider.isEmpty() || provider.equals(LOCAL_PROVIDER)) throw new IllegalArgumentException("SESSIONS_PROVIDER_INVALID");
        return new RemoteTarget(nodeId.isEmpty() ? defaultNode(task) : enabledNode(nodeId, task), provider);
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

    /**
     * The conversation's provider: {@code provider}, or {@code source} (the same thing, as a machine names its built-in
     * scanners {@code claude}, {@code codex}, {@code t3} and adopted runs {@code haipro}); both at once must agree.
     */
    private static String providerOrSource(JSONObject spec) {
        String provider = optionalId(spec, "provider", PROVIDER, "SESSIONS_PROVIDER_INVALID");
        String source = optionalId(spec, "source", PROVIDER, "SESSIONS_PROVIDER_INVALID");
        if (!provider.isEmpty() && !source.isEmpty() && !provider.equals(source)) throw new IllegalArgumentException("SESSIONS_PROVIDER_INVALID");
        return provider.isEmpty() ? source : provider;
    }

    /**
     * Where a machine-side conversation lives and whether it already became a HaiPro native run, as the machine says:
     * {@code originSource}, {@code adopted}, {@code adoptedTaskId} (null unless adopted), {@code cwd} and, when the
     * conversation only mirrors another one, {@code mirrorOf}. Untrusted: each value is re-checked here.
     */
    private static void origin(JSONObject raw, JSONObject row, String provider) throws Exception {
        String origin = raw.optString("originSource");
        row.put("originSource", PROVIDER.matcher(origin).matches() && !origin.equals(LOCAL_PROVIDER) ? origin : provider);
        String task = raw.optString("adoptedTaskId");
        boolean adopted = Boolean.TRUE.equals(raw.opt("adopted")) && TASK_ID.matcher(task).matches();
        row.put("adopted", adopted).put("adoptedTaskId", adopted ? task : JSONObject.NULL);
        String cwd = raw.optString("cwd");
        if (cwd.startsWith("/") && cwd.length() <= 1024 && cwd.indexOf('\0') < 0) row.put("cwd", cwd);
        JSONObject mirror = raw.optJSONObject("mirrorOf");
        if (mirror != null && PROVIDER.matcher(mirror.optString("source")).matches() && REMOTE_ID.matcher(mirror.optString("sessionId")).matches())
            row.put("mirrorOf", new JSONObject().put("source", mirror.getString("source")).put("sessionId", mirror.getString("sessionId")));
        JSONObject from = raw.optJSONObject("importedFrom");
        if (adopted && from != null && PROVIDER.matcher(from.optString("source")).matches() && REMOTE_ID.matcher(from.optString("sessionId")).matches())
            row.put("importedFrom", new JSONObject().put("source", from.getString("source")).put("sessionId", from.getString("sessionId")));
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

    private static String code(Exception failure) { return code(failure, "REMOTE_NODE_UNREACHABLE"); }

    private static String code(Exception failure, String fallback) {
        return ErrorCodes.publicCode(failure.getMessage(), fallback);
    }
}
