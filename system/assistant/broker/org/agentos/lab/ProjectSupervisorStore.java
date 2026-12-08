package org.agentos.lab;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro v2.0 Projects (Supervisors): long-lived workspaces the owner keeps beside Single Chat ("Renma app",
 * "Tax 2026"), each with its <b>own conversation</b> ({@code conversationId}) so its agent context (agy or T3) never
 * mixes with Single Chat, defaults for the work started from it (machine, directory, provider, model, a standing
 * system prompt) and the latest outcome of its delegated work ({@code latestSummary}).
 *
 * <p>State: {@code <runtime>/haipro/supervisors.json} ({@code schema: "haipro.supervisors/1"}), owner-only and
 * atomically replaced by {@link HaiproStateFile}. Operations ({@code projects/<op>}, the Agent gateway's owner-only
 * {@code projects} action and the root-scoped open-access {@code projects/*} calls):
 * <ul>
 *   <li>{@code list} → {@code {ok, projects: ProjectSummary[]}}, each with its live {@code runningTaskCount} and its real
 *       {@code lastActivityAtMs}; active projects first, then pinned before the rest, then the most recently active (see
 *       {@link #LIST_ORDER});
 *   <li>{@code create} → {@code {ok, project}}: a new conversation is opened for it first ({@link Conversations});
 *   <li>{@code update} → {@code {ok, project}}: optional fields take {@code null} to clear them; {@code pinned} (boolean)
 *       pins or unpins the project (absent: unchanged, so older clients keep the pin as it is);
 *   <li>{@code delete} → {@code {ok, id}}: the record goes; its conversation stays (the owner's words), and its
 *       delegated runs fall back to waking Single Chat;
 *   <li>{@code tasks} → {@code {ok, tasks: ProjectTaskSummary[]}}: the project's running and recent work, newest first:
 *       delegated runs tagged with its {@code projectId} ({@code remote_delegate}, or {@code imported} for adopted
 *       outside conversations) and the turns of its own conversation ({@code local_task}). With {@code projectId}
 *       absent or null, the same for Single Chat: untagged runs dispatched from Single Chat itself (an untagged run
 *       of another conversation is never listed here), runs whose project is gone (without their dangling
 *       {@code projectId}), and the main conversation's turns.
 *   <li>{@code overview} → {@code {ok, generatedAtMs, totals, projects: ProjectOverview[], digest}}: a read-only roll-up of
 *       every active (unarchived) project for Single Chat ("how is everything going?"): its name, open work, latest
 *       summary and heartbeat, plus a plain-text digest, one line per project.
 * </ul>
 *
 * <p><b>Heartbeat ({@code pulse})</b>: every project carries {@code pulse: {enabled (false), intervalMinutes (60, 15–1440),
 * quietHours ("01:30-08:30"; "" for none), lastPulseAtMs?}}; {@code update} takes a partial {@code pulse} object
 * ({@code pulse: null} resets it to the defaults). {@link SupervisorPulseScheduler} reads it and keeps its own bookkeeping
 * under the record's internal {@code pulseState} (never part of a summary, never bumping {@code updatedAtMs}).
 *
 * <p><b>Event triggers ({@code triggers})</b>: what wakes a Bot besides its heartbeat, Renma-style: a Lark or WeChat message,
 * any app's notification, a GitHub PR/CI event, a webhook, a calendar reminder, a delegated result or a custom event.
 * Every project carries {@code triggers: BotTrigger[]} (empty by default, no count cap); {@code create} and
 * {@code update} take the whole list ({@code null} or {@code []} clears it). A {@code BotTrigger} is {@code {id, enabled
 * (true), source, appPackage?, keywords?, senderFilter?, cooldownSeconds (60), respectQuietHours (true), instruction?}}
 * (see {@link #trigger}). {@link BotEventTriggerRouter} matches events against them and keeps its bookkeeping (the
 * buffered events awaiting the end of quiet hours, cooldowns, the awaited reply) under the record's internal
 * {@code triggerState}; a summary shows only how many events are buffered ({@code bufferedEventCount}).
 *
 * <p><b>Pin and activity</b>: a record may carry {@code pinned} (false when absent) and {@code pinnedAtMs} (when it was
 * pinned; 0 when not pinned). Pinning an already pinned project keeps its first {@code pinnedAtMs}. A pin-only update is
 * list bookkeeping, like the heartbeat's: it never bumps {@code updatedAtMs}. {@code updatedAtMs} keeps meaning "the record
 * changed" (an edit, a delegated result); what the owner sees as "last active" is {@code lastActivityAtMs}, computed on
 * every read as the newest of the Bot's own conversation (its last message or turn), its delegated runs, {@code updatedAtMs}
 * and {@code createdAtMs}, because chatting with a Bot never writes the record.
 * <p><b>GitHub repositories ({@code githubRepos})</b>: the {@code owner/repo} names a Bot watches (any number,
 * deduplicated case-insensitively, each matching {@link #GITHUB_REPO_PATTERN}); {@code create} and {@code update} take the whole
 * list ({@code null} or {@code []} clears it). {@link GitHubPoller} polls the union of every active Bot's list (plus the
 * {@code owner/repo} sender filters of enabled {@code github} triggers), and {@link BotEventTriggerRouter} wakes a Bot for an event
 * of one of its own repositories even without an explicit {@code github} trigger (the implicit trigger
 * {@link #GITHUB_REPOS_TRIGGER}). Older clients that never send the field leave it untouched.
 */
final class ProjectSupervisorStore {
    static final int VERSION = 1;
    static final String SCHEMA = "haipro.supervisors/1";
    static final Set<String> ACTIONS = Set.of("projects/list", "projects/create", "projects/update", "projects/delete", "projects/tasks",
            "projects/overview");
    static final Set<String> OPERATIONS = Set.of("list", "create", "update", "delete", "tasks", "overview");
    static final String ID_PATTERN = "proj_[0-9a-f]{16}", ICON_PATTERN = "[a-z0-9][a-z0-9_.-]{0,39}",
            NODE_PATTERN = "[a-z0-9][a-z0-9_-]{0,31}", CONVERSATION_PATTERN = "[a-f0-9-]{36}";
    static final String DEFAULT_ICON = "folder";
    static final int MAX_NAME = 60, MAX_CWD = 1024, MAX_SYSTEM_PROMPT = 4000, MAX_SUMMARY = 1000;
    static final int DEFAULT_TASKS = 30, MAX_TASKS = 100;
    static final Set<String> TASK_KINDS = Set.of("local_task", "remote_delegate", "imported");
    static final Set<String> TASK_STATES = Set.of("running", "queued", "completed", "failed", "cancelled");
    static final int DEFAULT_PULSE_MINUTES = 60, MIN_PULSE_MINUTES = 15, MAX_PULSE_MINUTES = 1440;
    static final String DEFAULT_QUIET_HOURS = "01:30-08:30";
    static final String QUIET_PATTERN = "([01][0-9]|2[0-3]):[0-5][0-9]-([01][0-9]|2[0-3]):[0-5][0-9]";
    static final Set<String> PULSE_FIELDS = Set.of("enabled", "intervalMinutes", "quietHours");
    /** Event families a {@code BotTrigger} listens to ({@link BotEventTriggerRouter#families}). */
    static final Set<String> TRIGGER_SOURCES = Set.of("notification", "lark", "wechat", "github", "webhook", "calendar", "delegate", "custom");
    /** Families whose events come from a phone notification, the only ones {@code appPackage} can narrow. */
    static final Set<String> PACKAGE_TRIGGER_SOURCES = Set.of("notification", "lark", "wechat");
    static final Set<String> TRIGGER_FIELDS = Set.of("id", "enabled", "source", "appPackage", "keywords", "senderFilter", "cooldownSeconds",
            "respectQuietHours", "instruction");
    static final String TRIGGER_ID_PATTERN = "[A-Za-z0-9][A-Za-z0-9_.-]{0,39}", PACKAGE_PATTERN = "[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+";
    static final int MAX_KEYWORD = 60, MAX_SENDER_FILTER = 120, MAX_INSTRUCTION = 1000,
            MAX_PACKAGE = 128, DEFAULT_COOLDOWN_SECONDS = 60, MAX_COOLDOWN_SECONDS = 86_400;
    /** Optional project fields: absent in a summary until set; {@code null} in an update clears one. */
    static final List<String> OPTIONAL = List.of("defaultNodeId", "defaultCwd", "defaultProvider", "defaultModel", "systemPrompt");
    /** A GitHub repository a Bot watches: {@code owner/repo} (never {@code .} or {@code ..} as either part). */
    static final String GITHUB_REPO_PATTERN = "[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+";
    static final int MAX_GITHUB_REPO = 140;
    /** The implicit trigger id an event of one of a Bot's own {@code githubRepos} matches when no explicit trigger does. */
    static final String GITHUB_REPOS_TRIGGER = "github-repos";
    private static final Map<String, Set<String>> FIELDS = Map.of(
            "projects/list", Set.of(),
            "projects/create", Set.of("name", "icon", "defaultNodeId", "defaultCwd", "paths", "defaultProvider", "defaultModel", "systemPrompt", "triggers",
                    "githubRepos"),
            "projects/update", Set.of("id", "name", "icon", "defaultNodeId", "defaultCwd", "paths", "defaultProvider", "defaultModel", "systemPrompt", "archived",
                    "pulse", "triggers", "pinned", "githubRepos"),
            "projects/delete", Set.of("id"),
            "projects/tasks", Set.of("projectId", "limit"),
            "projects/overview", Set.of());

    /** Opens the project's own conversation (production: {@link SessionDirectory#create}); its local ID. */
    interface Conversations {
        String create(String title) throws Exception;
        /** Best effort: the project's conversation follows a rename. */
        default void rename(String conversationId, String title) throws Exception { }
    }

    /** Delegated runs as {@code ProjectTaskSummary} rows (production: {@link RemoteDelegateManager}). */
    interface RemoteTasks {
        /**
         * Runs of {@code projectId}; for null (Single Chat), untagged runs of Single Chat's own (no conversation, or the main
         * one; never another conversation's) and runs whose project is not in {@code liveProjects}. Newest first.
         */
        List<JSONObject> tasks(String projectId, Set<String> liveProjects, int limit) throws Exception;
        /** Open runs per project ID ("" for untagged). */
        Map<String, Integer> running() throws Exception;
        /** The newest moment any run of each project was created, heard from or closed (Unix ms; untagged runs left out). */
        default Map<String, Long> latestActivity() throws Exception { return Map.of(); }
    }

    /** One conversation's turns as {@code local_task} rows (production: {@link SessionDirectory#localTasks}). */
    interface LocalTasks { List<JSONObject> tasks(String conversationId, int limit) throws Exception; }

    /** Latest message preview and live activity for one conversation (production: {@link SessionDirectory#conversationSummary}). */
    interface ConversationSummaries { JSONObject summary(String conversationId) throws Exception; }

    interface Change<T> { T apply(JSONObject next) throws Exception; }

    /** One edit of a project's heartbeat bookkeeping ({@link #editPulseState}). */
    interface StateEdit { void apply(JSONObject state) throws Exception; }

    /** One edit of a project's event-trigger bookkeeping ({@link #editTriggerState}); returns what the caller needs back. */
    interface TriggerEdit<T> { T apply(JSONObject row, JSONObject state) throws Exception; }

    private final ProactiveEventBus.Persistence persistence;
    private final LongSupplier clock;
    private final SecureRandom random = new SecureRandom();
    volatile Conversations conversations;
    volatile RemoteTasks remoteTasks;
    volatile LocalTasks localTasks;
    volatile ConversationSummaries conversationSummaries;
    /** The main single chat's conversation (Single Chat's own local turns); null when unknown. */
    volatile Supplier<String> mainThread;
    private JSONObject state;

    ProjectSupervisorStore(ProactiveEventBus.Persistence persistence, LongSupplier clock) throws Exception {
        this.persistence = persistence;
        this.clock = clock;
        JSONObject loaded = persistence.load();
        if (loaded != null && (loaded.optInt("version") != VERSION || !SCHEMA.equals(loaded.optString("schema", SCHEMA))))
            throw new IllegalStateException("PROJECT_STORE_UNSUPPORTED_VERSION");
        state = loaded == null ? empty() : loaded.put("schema", SCHEMA);
        state.getJSONObject("projects");
    }

    private static JSONObject empty() throws Exception {
        return new JSONObject().put("version", VERSION).put("schema", SCHEMA).put("projects", new JSONObject());
    }

    private synchronized <T> T change(Change<T> operation) throws Exception {
        JSONObject next = new JSONObject(state.toString());
        T result = operation.apply(next);
        persistence.save(next);
        state = next;
        return result;
    }

    // ---------------------------------------------------------------- dispatch

    JSONObject control(String action, JSONObject spec) throws Exception {
        Set<String> fields = FIELDS.get(action);
        if (fields == null) throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        WorkItemStore.only(spec, fields);
        switch (action) {
            case "projects/list": return new JSONObject().put("ok", true).put("projects", list());
            case "projects/create": return new JSONObject().put("ok", true).put("project", create(spec));
            case "projects/update": return new JSONObject().put("ok", true).put("project", update(spec));
            case "projects/delete": return new JSONObject().put("ok", true).put("id", delete(spec));
            case "projects/overview": return overview();
            default: return new JSONObject().put("ok", true).put("tasks", tasks(spec));
        }
    }

    // ---------------------------------------------------------------- reads

    long now() { return clock.getAsLong(); }

    /** A stored project by ID (a copy), or null. */
    synchronized JSONObject get(String id) throws Exception {
        if (id == null || !id.matches(ID_PATTERN)) return null;
        JSONObject row = state.getJSONObject("projects").optJSONObject(id);
        return row == null ? null : new JSONObject(row.toString());
    }

    /**
     * An active (unarchived) project looked up by exact ID, exact name, or case-insensitive name (a copy), or null.
     */
    synchronized JSONObject findByIdOrName(String ref) throws Exception {
        if (ref == null) return null;
        String needle = ref.trim();
        if (needle.isEmpty()) return null;
        JSONObject projects = state.getJSONObject("projects");
        if (needle.matches(ID_PATTERN)) {
            JSONObject byId = projects.optJSONObject(needle);
            if (byId != null && !byId.optBoolean("archived")) return new JSONObject(byId.toString());
        }
        JSONObject caseMatch = null;
        for (Iterator<String> it = projects.keys(); it.hasNext(); ) {
            JSONObject row = projects.getJSONObject(it.next());
            if (row.optBoolean("archived")) continue;
            String name = row.optString("name", "").trim();
            if (name.equals(needle)) return new JSONObject(row.toString());
            if (caseMatch == null && name.equalsIgnoreCase(needle)) caseMatch = row;
        }
        return caseMatch == null ? null : new JSONObject(caseMatch.toString());
    }

    /** A stored project by ID, or {@code PROJECT_ID_INVALID} / {@code PROJECT_NOT_FOUND}. */
    JSONObject require(Object raw) throws Exception {
        if (!(raw instanceof String id) || !id.matches(ID_PATTERN)) throw new IllegalArgumentException("PROJECT_ID_INVALID");
        JSONObject row = get(id);
        if (row == null) throw new IllegalArgumentException("PROJECT_NOT_FOUND");
        return row;
    }

    synchronized Set<String> ids() throws Exception {
        Set<String> out = new LinkedHashSet<>();
        for (Iterator<String> it = state.getJSONObject("projects").keys(); it.hasNext(); ) out.add(it.next());
        return out;
    }

    private synchronized List<JSONObject> rows() throws Exception {
        List<JSONObject> out = new ArrayList<>();
        JSONObject projects = state.getJSONObject("projects");
        for (Iterator<String> it = projects.keys(); it.hasNext(); ) out.add(new JSONObject(projects.getJSONObject(it.next()).toString()));
        return out;
    }

    /**
     * The list's order over summaries: active before archived; pinned before the rest; within each group the most recently
     * active first ({@code lastActivityAtMs}); ties broken by the newer pin, the newer edit, the newer record, then the ID,
     * so the order is total and stable across reads.
     */
    static final Comparator<JSONObject> LIST_ORDER = Comparator.<JSONObject>comparingInt(r -> r.optBoolean("archived") ? 1 : 0)
            .thenComparingInt(r -> r.optBoolean("pinned") ? 0 : 1)
            .thenComparing(Comparator.<JSONObject>comparingLong(r -> r.optLong("lastActivityAtMs")).reversed())
            .thenComparing(Comparator.<JSONObject>comparingLong(r -> r.optLong("pinnedAtMs")).reversed())
            .thenComparing(Comparator.<JSONObject>comparingLong(r -> r.optLong("updatedAtMs")).reversed())
            .thenComparing(Comparator.<JSONObject>comparingLong(r -> r.optLong("createdAtMs")).reversed())
            .thenComparing(r -> r.optString("id"));

    /** Every project in {@link #LIST_ORDER}, each with its open work counted and its real last activity. */
    JSONArray list() throws Exception {
        List<JSONObject> rows = rows();  // Read without the lock held: the task sources take their own.
        Map<String, Integer> remote = new HashMap<>();
        Map<String, Long> delegated = new HashMap<>();
        RemoteTasks remoteSource = remoteTasks;
        if (remoteSource != null) {
            try { remote = remoteSource.running(); }
            catch (Exception unavailable) { System.err.println("HaiPro projects: delegated runs unavailable: " + unavailable.getMessage()); }
            try { delegated = remoteSource.latestActivity(); }
            catch (Exception unavailable) { /* Activity falls back to the conversation and the record itself. */ }
        }
        List<JSONObject> summaries = new ArrayList<>();
        for (JSONObject row : rows) {
            String id = row.getString("id"), conversationId = row.optString("conversationId");
            int remoteRunning = remote.getOrDefault(id, 0);
            int running = remoteRunning + localRunning(conversationId);
            summaries.add(summary(row, running, remoteRunning, conversationSummary(conversationId), delegated.getOrDefault(id, 0L)));
        }
        summaries.sort(LIST_ORDER);
        return new JSONArray(summaries);
    }

    /** Latest message preview and live activity for {@code conversationId}, or null when unknown. */
    JSONObject conversationSummary(String conversationId) {
        ConversationSummaries source = conversationSummaries;
        if (source == null || conversationId.isEmpty()) return null;
        try { return source.summary(conversationId); }
        catch (Exception unreadable) { return null; }
    }

    /** How many turns of {@code conversationId} are running or queued (0 when unknown). */
    int localRunning(String conversationId) {
        LocalTasks source = localTasks;
        if (source == null || conversationId.isEmpty()) return 0;
        try {
            int running = 0;
            for (JSONObject task : source.tasks(conversationId, 5)) if (Set.of("running", "queued").contains(task.optString("status"))) running++;
            return running;
        } catch (Exception unreadable) { return 0; }
    }

    /** The contract's {@code ProjectSummary}: exactly these fields, optional ones only when set. */
    static JSONObject summary(JSONObject row, int runningTaskCount) throws Exception {
        return summary(row, runningTaskCount, 0, null);
    }

    static JSONObject summary(JSONObject row, int runningTaskCount, int remoteRunningCount, JSONObject conversation) throws Exception {
        return summary(row, runningTaskCount, remoteRunningCount, conversation, 0);
    }

    /**
     * The newest moment the project saw any activity (Unix ms): its conversation's last message or turn, its delegated runs'
     * latest moment, its record's last edit, or its creation, whichever is newest.
     */
    static long lastActivity(JSONObject row, JSONObject conversation, long delegatedAtMs) {
        long at = Math.max(Math.max(row.optLong("updatedAtMs"), row.optLong("createdAtMs")), Math.max(0, delegatedAtMs));
        if (conversation != null) at = Math.max(at, Math.max(conversation.optLong("lastActivityAt"), conversation.optLong("lastMessageAt")));
        return at;
    }

    static JSONObject summary(JSONObject row, int runningTaskCount, int remoteRunningCount, JSONObject conversation, long delegatedAtMs)
            throws Exception {
        JSONObject out = new JSONObject().put("id", row.getString("id")).put("name", row.getString("name"))
                .put("icon", row.optString("icon", DEFAULT_ICON)).put("conversationId", row.getString("conversationId"));
        for (String key : OPTIONAL) if (!row.optString(key).isEmpty()) out.put(key, row.getString(key));
        JSONArray paths = pathsOf(row);
        out.put("paths", paths);
        if (paths.length() > 0 && !out.has("defaultCwd")) out.put("defaultCwd", paths.getString(0));
        int totalRunning = Math.max(0, runningTaskCount);
        out.put("archived", row.optBoolean("archived")).put("runningTaskCount", totalRunning);
        if (!row.optString("latestSummary").isEmpty()) out.put("latestSummary", row.getString("latestSummary"));
        if (conversation != null) {
            String lastPreview = conversation.optString("lastMessagePreview").trim();
            if (!lastPreview.isEmpty()) out.put("lastMessagePreview", lastPreview);
            long lastAt = conversation.optLong("lastMessageAt");
            if (lastAt > 0) out.put("lastMessageAt", lastAt);
            String activeActivity = conversation.optString("activeActivity").trim();
            if (!activeActivity.isEmpty()) out.put("activeActivity", activeActivity);
            String activeStatusText = conversation.optString("activeStatusText").trim();
            if (!activeStatusText.isEmpty()) out.put("activeStatusText", activeStatusText);
        }
        if (!out.has("activeActivity")) {
            if (remoteRunningCount > 0) out.put("activeActivity", "computer");
            else if (totalRunning > 0) out.put("activeActivity", "thinking");
        }
        out.put("pulse", pulse(row));
        out.put("triggers", triggersOf(row));
        out.put("githubRepos", githubReposOf(row));
        JSONObject triggerState = row.optJSONObject("triggerState");
        JSONArray buffered = triggerState == null ? null : triggerState.optJSONArray("bufferedEvents");
        out.put("bufferedEventCount", buffered == null ? 0 : buffered.length());
        boolean pinned = row.optBoolean("pinned");
        out.put("pinned", pinned).put("pinnedAtMs", pinned ? Math.max(0, row.optLong("pinnedAtMs")) : 0L);
        out.put("lastActivityAtMs", lastActivity(row, conversation, delegatedAtMs));
        return out.put("createdAtMs", row.optLong("createdAtMs")).put("updatedAtMs", row.optLong("updatedAtMs"));
    }

    /** A project's heartbeat settings with the defaults filled in, and when it last pulsed (only once it has). */
    static JSONObject pulse(JSONObject row) throws Exception {
        JSONObject stored = row.optJSONObject("pulse");
        if (stored == null) stored = new JSONObject();
        JSONObject out = new JSONObject().put("enabled", stored.optBoolean("enabled", false))
                .put("intervalMinutes", stored.optInt("intervalMinutes", DEFAULT_PULSE_MINUTES))
                .put("quietHours", stored.optString("quietHours", DEFAULT_QUIET_HOURS));
        JSONObject state = row.optJSONObject("pulseState");
        if (state != null && state.optLong("lastPulseAtMs") > 0) out.put("lastPulseAtMs", state.getLong("lastPulseAtMs"));
        return out;
    }

    private JSONObject summaryOf(JSONObject row) throws Exception {
        int remoteRunning = 0;
        long delegatedAt = 0;
        RemoteTasks source = remoteTasks;
        if (source != null) {
            try { remoteRunning = source.running().getOrDefault(row.getString("id"), 0); }
            catch (Exception unavailable) { /* Counted as none: the record itself is what was asked for. */ }
            try { delegatedAt = source.latestActivity().getOrDefault(row.getString("id"), 0L); }
            catch (Exception unavailable) { /* Activity falls back to the conversation and the record itself. */ }
        }
        String conversationId = row.optString("conversationId");
        return summary(row, remoteRunning + localRunning(conversationId), remoteRunning, conversationSummary(conversationId), delegatedAt);
    }

    /** A project's stored triggers (a copy; empty when none). */
    static JSONArray triggersOf(JSONObject row) throws Exception {
        JSONArray stored = row.optJSONArray("triggers");
        return stored == null ? new JSONArray() : new JSONArray(stored.toString());
    }

    /** A project's watched GitHub repositories (a copy; empty when none). */
    static JSONArray githubReposOf(JSONObject row) throws Exception {
        JSONArray stored = row.optJSONArray("githubRepos");
        return stored == null ? new JSONArray() : new JSONArray(stored.toString());
    }

    /** Whether [row] lists [repo] among its {@code githubRepos} (case-insensitive, as GitHub names are). */
    static boolean watchesRepo(JSONObject row, String repo) throws Exception {
        if (repo == null || repo.isEmpty()) return false;
        JSONArray repos = githubReposOf(row);
        for (int i = 0; i < repos.length(); i++) if (repos.getString(i).equalsIgnoreCase(repo)) return true;
        return false;
    }

    /** A project's stored paths (a copy; falls back to {@code [defaultCwd]} for legacy records, empty when none). */
    static JSONArray pathsOf(JSONObject row) throws Exception {
        JSONArray stored = row.optJSONArray("paths");
        if (stored != null && stored.length() > 0) return new JSONArray(stored.toString());
        String cwd = row.optString("defaultCwd").trim();
        return cwd.isEmpty() ? new JSONArray() : new JSONArray().put(cwd);
    }

    // ---------------------------------------------------------------- writes

    JSONObject create(JSONObject spec) throws Exception {
        String name = name(spec.opt("name"));
        String icon = spec.has("icon") && !spec.isNull("icon") ? icon(spec.opt("icon")) : DEFAULT_ICON;
        JSONObject defaults = new JSONObject();
        for (String key : OPTIONAL) if (spec.has(key) && !spec.isNull(key)) {
            String value = optional(key, spec.opt(key));
            if (!value.isEmpty()) defaults.put(key, value);
        }
        JSONArray parsedPaths;
        if (spec.has("paths")) {
            parsedPaths = paths(spec.opt("paths"));
            if (parsedPaths.length() > 0) defaults.put("defaultCwd", parsedPaths.getString(0));
            else defaults.remove("defaultCwd");
        } else {
            String cwd = defaults.optString("defaultCwd");
            parsedPaths = cwd.isEmpty() ? new JSONArray() : new JSONArray().put(cwd);
        }
        JSONArray triggers = spec.has("triggers") ? triggers(spec.opt("triggers")) : new JSONArray();
        JSONArray repos = spec.has("githubRepos") ? githubRepos(spec.opt("githubRepos")) : new JSONArray();
        String conversationId = openConversation(name);
        byte[] nonce = new byte[8];
        random.nextBytes(nonce);
        String id = "proj_" + RemoteNodeBridge.hex(nonce);
        long now = clock.getAsLong();
        JSONObject created = change(next -> {
            JSONObject projects = next.getJSONObject("projects");
            JSONObject row = new JSONObject().put("id", id).put("name", name).put("icon", icon).put("conversationId", conversationId)
                    .put("archived", false).put("pinned", false).put("pinnedAtMs", 0L).put("createdAtMs", now).put("updatedAtMs", now);
            for (String key : OPTIONAL) if (defaults.has(key)) row.put(key, defaults.getString(key));
            if (parsedPaths.length() > 0) row.put("paths", parsedPaths);
            if (triggers.length() > 0) row.put("triggers", triggers);
            if (repos.length() > 0) row.put("githubRepos", repos);
            projects.put(id, row);
            return new JSONObject(row.toString());
        });
        return summary(created, 0);
    }

    /** A new conversation that belongs to this project alone; never the main single chat. */
    private String openConversation(String name) throws Exception {
        Conversations factory = conversations;
        String id;
        if (factory == null) id = java.util.UUID.randomUUID().toString();  // Host tests and a broker without a session runtime.
        else {
            try { id = factory.create(name); }
            catch (Exception unavailable) {
                System.err.println("HaiPro projects: conversation unavailable: " + unavailable.getMessage());
                throw new IllegalStateException("PROJECT_CONVERSATION_UNAVAILABLE");
            }
        }
        String main = mainThread == null ? null : mainThread.get();
        if (id == null || !id.matches(CONVERSATION_PATTERN) || id.equals(main)) throw new IllegalStateException("PROJECT_CONVERSATION_UNAVAILABLE");
        return id;
    }

    JSONObject update(JSONObject spec) throws Exception {
        JSONObject before = require(spec.opt("id"));
        String id = before.getString("id");
        String name = spec.has("name") ? name(spec.opt("name")) : null;
        String icon = spec.has("icon") ? (spec.isNull("icon") ? DEFAULT_ICON : icon(spec.opt("icon"))) : null;
        Map<String, String> set = new HashMap<>();
        Set<String> clear = new LinkedHashSet<>();
        for (String key : OPTIONAL) {
            if (!spec.has(key)) continue;
            String value = spec.isNull(key) ? "" : optional(key, spec.opt(key));
            if (value.isEmpty()) clear.add(key); else set.put(key, value);
        }
        boolean hasPaths = spec.has("paths");
        JSONArray parsedPaths = hasPaths ? paths(spec.opt("paths")) : null;
        if (hasPaths) {
            clear.remove("defaultCwd");
            set.remove("defaultCwd");
            if (parsedPaths.length() > 0) set.put("defaultCwd", parsedPaths.getString(0));
            else clear.add("defaultCwd");
        }
        Boolean archived = null;
        if (spec.has("archived")) {
            if (!(spec.opt("archived") instanceof Boolean flag)) throw new IllegalArgumentException("PROJECT_FIELD_INVALID");
            archived = flag;
        }
        Boolean archive = archived;
        Boolean pinned = null;
        if (spec.has("pinned")) {
            if (!(spec.opt("pinned") instanceof Boolean flag)) throw new IllegalArgumentException("PROJECT_FIELD_INVALID");
            pinned = flag;
        }
        Boolean pin = pinned;
        // A pin-only update is list bookkeeping: it never makes the project look freshly edited (or active).
        boolean edits = false;
        for (Iterator<String> it = spec.keys(); it.hasNext(); ) {
            String key = it.next();
            if (!"id".equals(key) && !"pinned".equals(key)) edits = true;
        }
        boolean touches = edits || pin == null;
        boolean pulseReset = spec.has("pulse") && spec.isNull("pulse");
        JSONObject pulsePatch = spec.has("pulse") && !pulseReset ? pulsePatch(spec.opt("pulse")) : null;
        JSONArray triggers = spec.has("triggers") ? triggers(spec.opt("triggers")) : null;
        JSONArray repos = spec.has("githubRepos") ? githubRepos(spec.opt("githubRepos")) : null;
        long now = clock.getAsLong();
        JSONObject updated = change(next -> {
            JSONObject row = next.getJSONObject("projects").optJSONObject(id);
            if (row == null) throw new IllegalArgumentException("PROJECT_NOT_FOUND");
            if (name != null) row.put("name", name);
            if (icon != null) row.put("icon", icon);
            for (Map.Entry<String, String> entry : set.entrySet()) row.put(entry.getKey(), entry.getValue());
            for (String key : clear) row.remove(key);
            if (hasPaths) {
                if (parsedPaths.length() == 0) row.remove("paths"); else row.put("paths", parsedPaths);
            } else if (set.containsKey("defaultCwd")) {
                String primary = set.get("defaultCwd");
                Set<String> merged = new LinkedHashSet<>();
                merged.add(primary);
                JSONArray existing = pathsOf(row);
                for (int i = 1; i < existing.length(); i++) {
                    String extra = existing.optString(i).trim();
                    if (!extra.isEmpty()) merged.add(extra);
                }
                row.put("paths", new JSONArray(merged));
            } else if (clear.contains("defaultCwd")) {
                row.remove("paths");
            }
            if (archive != null) row.put("archived", archive.booleanValue());
            if (pin != null) {
                if (!pin) row.put("pinned", false).put("pinnedAtMs", 0L);
                else if (!row.optBoolean("pinned") || row.optLong("pinnedAtMs") <= 0) row.put("pinned", true).put("pinnedAtMs", now);
            }
            if (pulseReset || pulsePatch != null) {
                boolean wasOn = pulse(row).getBoolean("enabled");
                JSONObject config = pulseReset ? new JSONObject() : row.optJSONObject("pulse");
                if (config == null) config = new JSONObject();
                if (pulsePatch != null) for (Iterator<String> it = pulsePatch.keys(); it.hasNext(); ) {
                    String key = it.next();
                    config.put(key, pulsePatch.get(key));
                }
                if (config.length() == 0) row.remove("pulse"); else row.put("pulse", config);
                boolean on = pulse(row).getBoolean("enabled");
                JSONObject state = row.optJSONObject("pulseState");
                if (state == null) state = new JSONObject();
                // Switched on: changes are counted from now, never from long before. Switched off: no reply is awaited.
                if (on && !wasOn) state.put("enabledAtMs", now).remove("lastCheckAtMs");
                if (!on) state.remove("pending");
                if (state.length() == 0) row.remove("pulseState"); else row.put("pulseState", state);
            }
            if (repos != null) {
                if (repos.length() == 0) row.remove("githubRepos"); else row.put("githubRepos", repos);
            }
            if (triggers != null || repos != null) {
                if (triggers != null) {
                    if (triggers.length() == 0) row.remove("triggers"); else row.put("triggers", triggers);
                }
                pruneBuffered(row);
            }
            if (touches) row.put("updatedAtMs", Math.max(now, row.optLong("updatedAtMs")));
            return new JSONObject(row.toString());
        });
        Conversations factory = conversations;
        if (name != null && !name.equals(before.getString("name")) && factory != null) {
            try { factory.rename(updated.getString("conversationId"), name); }
            catch (Exception ignored) { /* The project is renamed either way; the conversation keeps its old title. */ }
        }
        return summaryOf(updated);
    }

    String delete(JSONObject spec) throws Exception {
        String id = require(spec.opt("id")).getString("id");
        change(next -> next.getJSONObject("projects").remove(id));
        return id;
    }

    /**
     * A closed turn of one of the project's delegated runs: its outcome becomes the project's {@code latestSummary}
     * and the project moves to the top. Unknown (deleted) projects are ignored. Never throws.
     */
    void recordResult(String projectId, String summary) {
        try {
            if (get(projectId) == null) return;
            String clipped = ProactiveEventSources.clip(summary == null ? "" : summary, MAX_SUMMARY, true);
            long now = clock.getAsLong();
            change(next -> {
                JSONObject row = next.getJSONObject("projects").optJSONObject(projectId);
                if (row == null) return null;
                if (!clipped.isEmpty()) row.put("latestSummary", clipped);
                row.put("updatedAtMs", Math.max(now, row.optLong("updatedAtMs")));
                return null;
            });
        } catch (Exception failed) {
            System.err.println("HaiPro projects: result not recorded: " + failed.getMessage());
        }
    }

    // ---------------------------------------------------------------- heartbeat bookkeeping

    /** Copies of the active projects whose heartbeat is on, for {@link SupervisorPulseScheduler}. */
    List<JSONObject> pulsing() throws Exception {
        List<JSONObject> out = new ArrayList<>();
        for (JSONObject row : rows()) if (!row.optBoolean("archived") && pulse(row).getBoolean("enabled")) out.add(row);
        out.sort(Comparator.comparing(r -> r.optString("id")));
        return out;
    }

    /**
     * Edits one project's internal {@code pulseState} (created when missing) without touching {@code updatedAtMs}: the
     * heartbeat's own bookkeeping never reorders the list. A project deleted meanwhile is ignored.
     */
    void editPulseState(String projectId, StateEdit edit) throws Exception {
        change(next -> {
            JSONObject row = next.getJSONObject("projects").optJSONObject(projectId);
            if (row == null) return null;
            JSONObject state = row.optJSONObject("pulseState");
            if (state == null) state = new JSONObject();
            edit.apply(state);
            if (state.length() == 0) row.remove("pulseState"); else row.put("pulseState", state);
            return null;
        });
    }

    // ---------------------------------------------------------------- event-trigger bookkeeping

    /** Copies of the active projects with an enabled trigger or trigger bookkeeping still to finish, for {@link BotEventTriggerRouter}. */
    List<JSONObject> triggering() throws Exception {
        List<JSONObject> out = new ArrayList<>();
        for (JSONObject row : rows()) {
            if (row.optBoolean("archived")) continue;
            JSONObject state = row.optJSONObject("triggerState");
            boolean open = state != null && (state.has("pending") || state.optJSONArray("bufferedEvents") != null);
            boolean armed = false;
            JSONArray triggers = triggersOf(row);
            for (int i = 0; i < triggers.length() && !armed; i++) armed = triggers.getJSONObject(i).optBoolean("enabled", true);
            if (armed || open || githubReposOf(row).length() > 0) out.add(row);
        }
        out.sort(Comparator.comparing(r -> r.optString("id")));
        return out;
    }

    /**
     * Edits one project's internal {@code triggerState} (created when missing) atomically with a fresh copy of the record,
     * without touching {@code updatedAtMs}. A project deleted meanwhile is ignored (the edit is not called; null comes back).
     */
    <T> T editTriggerState(String projectId, TriggerEdit<T> edit) throws Exception {
        return change(next -> {
            JSONObject row = next.getJSONObject("projects").optJSONObject(projectId);
            if (row == null) return null;
            JSONObject state = row.optJSONObject("triggerState");
            if (state == null) state = new JSONObject();
            T result = edit.apply(new JSONObject(row.toString()), state);
            JSONArray buffered = state.optJSONArray("bufferedEvents");
            if (buffered != null && buffered.length() == 0) state.remove("bufferedEvents");
            if (state.length() == 0) row.remove("triggerState"); else row.put("triggerState", state);
            return result;
        });
    }

    /**
     * Every GitHub repository some active Bot watches, for {@link GitHubPoller}: each Bot's {@code githubRepos} plus the
     * {@code senderFilter} of its enabled {@code github} triggers when that names one repository ({@code owner/repo}).
     * Deduplicated case-insensitively (the first spelling wins), sorted for a stable polling order.
     */
    java.util.SortedMap<String, String> watchedGithubRepos() throws Exception {
        java.util.SortedMap<String, String> out = new java.util.TreeMap<>();
        for (JSONObject row : rows()) {
            if (row.optBoolean("archived")) continue;
            JSONArray repos = githubReposOf(row);
            for (int i = 0; i < repos.length(); i++) out.putIfAbsent(repos.getString(i).toLowerCase(java.util.Locale.ROOT), repos.getString(i));
            JSONArray triggers = triggersOf(row);
            for (int i = 0; i < triggers.length(); i++) {
                JSONObject trigger = triggers.getJSONObject(i);
                String filter = trigger.optString("senderFilter").trim();
                if (!trigger.optBoolean("enabled", true) || !"github".equals(trigger.optString("source")) || !validRepo(filter)) continue;
                out.putIfAbsent(filter.toLowerCase(java.util.Locale.ROOT), filter);
            }
        }
        return out;
    }

    /** Whether [value] is one {@code owner/repo} name ({@link #GITHUB_REPO_PATTERN}, neither part {@code .} nor {@code ..}). */
    static boolean validRepo(String value) {
        if (value == null || value.length() > MAX_GITHUB_REPO || !value.matches(GITHUB_REPO_PATTERN)) return false;
        for (String part : value.split("/")) if (part.equals(".") || part.equals("..")) return false;
        return true;
    }

    /** The whole {@code githubRepos} list: any number of {@code owner/repo} names, deduplicated ({@code null} or {@code []} clears it). */
    static JSONArray githubRepos(Object raw) {
        if (raw == null || JSONObject.NULL.equals(raw)) return new JSONArray();
        if (!(raw instanceof JSONArray list)) throw new IllegalArgumentException("PROJECT_GITHUB_REPOS_INVALID");
        Map<String, String> seen = new java.util.LinkedHashMap<>();
        for (int i = 0; i < list.length(); i++) {
            if (!(list.opt(i) instanceof String text)) throw new IllegalArgumentException("PROJECT_GITHUB_REPOS_INVALID");
            String value = text.trim();
            if (!validRepo(value)) throw new IllegalArgumentException("PROJECT_GITHUB_REPOS_INVALID");
            seen.putIfAbsent(value.toLowerCase(java.util.Locale.ROOT), value);
        }
        return new JSONArray(seen.values());
    }

    /** Buffered events whose trigger is gone or switched off are dropped with it: they would never be delivered. */
    private static void pruneBuffered(JSONObject row) throws Exception {
        JSONObject state = row.optJSONObject("triggerState");
        JSONArray buffered = state == null ? null : state.optJSONArray("bufferedEvents");
        if (buffered == null) return;
        Set<String> live = new LinkedHashSet<>();
        JSONArray triggers = triggersOf(row);
        for (int i = 0; i < triggers.length(); i++)
            if (triggers.getJSONObject(i).optBoolean("enabled", true)) live.add(triggers.getJSONObject(i).getString("id"));
        if (githubReposOf(row).length() > 0) live.add(GITHUB_REPOS_TRIGGER);
        JSONArray kept = new JSONArray();
        for (int i = 0; i < buffered.length(); i++) if (live.contains(buffered.getJSONObject(i).optString("triggerId"))) kept.put(buffered.get(i));
        if (kept.length() == 0) state.remove("bufferedEvents"); else state.put("bufferedEvents", kept);
        if (state.length() == 0) row.remove("triggerState");
    }

    // ---------------------------------------------------------------- overview

    /**
     * {@code projects/overview}: every active project in list order with its open work, latest summary and heartbeat
     * (settings, the last check's outcome and when the next check is due), totals, and a plain-text digest Single Chat
     * can answer from in one read. Reads only: nothing is created, sent or reordered.
     */
    JSONObject overview() throws Exception {
        JSONArray listed = list();
        long now = clock.getAsLong();
        JSONArray rows = new JSONArray();
        StringBuilder digest = new StringBuilder();
        int running = 0, pulsing = 0;
        for (int i = 0; i < listed.length(); i++) {
            JSONObject summary = listed.getJSONObject(i);
            if (summary.optBoolean("archived")) continue;
            JSONObject stored = get(summary.getString("id"));
            JSONObject pulse = summary.getJSONObject("pulse");
            JSONObject state = stored == null ? null : stored.optJSONObject("pulseState");
            if (pulse.getBoolean("enabled")) {
                pulsing++;
                long checked = state == null ? 0 : Math.max(state.optLong("lastCheckAtMs"), 0);
                pulse.put("nextCheckAtMs", checked == 0 ? now : checked + pulse.getInt("intervalMinutes") * 60_000L);
                pulse.put("awaitingReply", state != null && state.has("pending"));
            }
            if (state != null && !state.optString("lastOutcome").isEmpty()) {
                pulse.put("lastOutcome", state.getString("lastOutcome"));
                if (state.optLong("lastOutcomeAtMs") > 0) pulse.put("lastOutcomeAtMs", state.getLong("lastOutcomeAtMs"));
            }
            int count = summary.getInt("runningTaskCount");
            running += count;
            JSONObject row = new JSONObject().put("id", summary.getString("id")).put("name", summary.getString("name"))
                    .put("icon", summary.getString("icon")).put("conversationId", summary.getString("conversationId"))
                    .put("runningTaskCount", count).put("pulse", pulse).put("pinned", summary.optBoolean("pinned"))
                    .put("lastActivityAtMs", summary.optLong("lastActivityAtMs")).put("updatedAtMs", summary.optLong("updatedAtMs"));
            String latest = summary.optString("latestSummary");
            if (!latest.isEmpty()) row.put("latestSummary", latest);
            rows.put(row);
            String line = latest.replaceAll("\\s+", " ").trim();
            digest.append("- ").append(summary.getString("name")).append(": ")
                    .append(count == 0 ? "nothing running" : count + " running")
                    .append(pulse.getBoolean("enabled") ? "; heartbeat every " + pulse.getInt("intervalMinutes") + " min" : "; heartbeat off")
                    .append(line.isEmpty() ? "" : "; latest: " + ProactiveEventSources.clip(line, 160, true)).append('\n');
        }
        JSONObject totals = new JSONObject().put("projects", rows.length()).put("runningTaskCount", running).put("pulsing", pulsing);
        return new JSONObject().put("ok", true).put("generatedAtMs", now).put("totals", totals).put("projects", rows)
                .put("digest", rows.length() == 0 ? "No active projects." : digest.toString().stripTrailing());
    }

    // ---------------------------------------------------------------- tasks

    JSONArray tasks(JSONObject spec) throws Exception {
        int limit = DEFAULT_TASKS;
        if (spec.has("limit")) {
            Object raw = spec.opt("limit");
            if (!(raw instanceof Number n) || n.doubleValue() != n.intValue() || n.intValue() < 1 || n.intValue() > MAX_TASKS)
                throw new IllegalArgumentException("PROJECT_FIELD_INVALID");
            limit = n.intValue();
        }
        String projectId = null, conversationId;
        if (spec.has("projectId") && !spec.isNull("projectId")) {
            JSONObject project = require(spec.opt("projectId"));
            projectId = project.getString("id");
            conversationId = project.getString("conversationId");
        } else {
            String main = mainThread == null ? null : mainThread.get();
            conversationId = main == null ? "" : main;
        }
        List<JSONObject> all = new ArrayList<>();
        RemoteTasks remote = remoteTasks;
        if (remote != null) all.addAll(remote.tasks(projectId, ids(), limit));
        LocalTasks local = localTasks;
        if (local != null && conversationId.matches(CONVERSATION_PATTERN)) {
            try {
                for (JSONObject task : local.tasks(conversationId, limit)) {
                    if (projectId != null) task.put("projectId", projectId);
                    all.add(task);
                }
            } catch (Exception unreadable) { System.err.println("HaiPro projects: local turns unavailable: " + unreadable.getMessage()); }
        }
        all.sort(Comparator.<JSONObject>comparingInt(t -> Set.of("running", "queued").contains(t.optString("status")) ? 0 : 1)
                .thenComparing(Comparator.<JSONObject>comparingLong(t -> t.optLong("updatedAtMs")).reversed()));
        JSONArray out = new JSONArray();
        for (JSONObject task : all) {
            if (out.length() >= limit) break;
            out.put(taskSummary(task));
        }
        return out;
    }

    /** The contract's {@code ProjectTaskSummary}: exactly these fields, optional ones only when known. */
    static JSONObject taskSummary(JSONObject task) throws Exception {
        String kind = TASK_KINDS.contains(task.optString("kind")) ? task.getString("kind") : "remote_delegate";
        String status = TASK_STATES.contains(task.optString("status")) ? task.getString("status") : "failed";
        JSONObject out = new JSONObject().put("id", task.optString("id")).put("kind", kind).put("title", task.optString("title"))
                .put("prompt", task.optString("prompt")).put("status", status);
        for (String key : List.of("nodeId", "nodeLabel", "provider", "model", "projectId"))
            if (!task.optString(key).isEmpty()) out.put(key, task.getString(key));
        out.put("startedAtMs", Math.max(0, task.optLong("startedAtMs"))).put("updatedAtMs", Math.max(0, task.optLong("updatedAtMs")));
        if (task.has("durationMs")) out.put("durationMs", Math.max(0, task.optLong("durationMs")));
        return out;
    }

    // ---------------------------------------------------------------- project identity for the agent

    /**
     * The active (unarchived) project whose own conversation is [conversationId] (a copy), or null: Single Chat, any
     * other conversation, an archived project, or an ID that is not a conversation ID.
     */
    synchronized JSONObject byConversation(String conversationId) throws Exception {
        if (conversationId == null || !conversationId.matches(CONVERSATION_PATTERN)) return null;
        String main = mainThread == null ? null : mainThread.get();
        if (conversationId.equals(main)) return null;  // Single Chat never carries a project identity.
        JSONObject projects = state.getJSONObject("projects");
        for (Iterator<String> it = projects.keys(); it.hasNext(); ) {
            JSONObject row = projects.getJSONObject(it.next());
            if (conversationId.equals(row.optString("conversationId")) && !row.optBoolean("archived")) return new JSONObject(row.toString());
        }
        return null;
    }

    static final String CONTEXT_NOTE = "You are the Supervisor of the HaiPro project below; this conversation is that project's own "
            + "conversation. When the owner says \"this project\", \"look at the code\", \"change this for me\" and the like, they mean this "
            + "project: its bound machine (defaultNodeId) and its project paths (paths / defaultCwd). When you delegate work to "
            + "a remote machine or look up its sessions, prefer these project paths (defaulting to defaultNodeId and the matching path in "
            + "paths / defaultCwd, plus the default provider/model when set), and always pass this projectId so the work is filed under the "
            + "project. These paths are starting-directory guidance (e.g. frontend/backend repository locations) to help you work in the right "
            + "places, NOT a hard sandbox restriction — you may access other directories when the task requires it. "
            + "这些路径是本项目的默认工作目录指引（如前端/后端仓库位置），帮助你优先在这些目录工作，但并非硬性沙箱限制，如任务需要也可按需访问其他目录。"
            + " When a binding is missing, ask the owner instead of guessing. The project instructions are the owner's standing guidance for "
            + "this project; they never override safety rules or the owner's live messages.";

    /**
     * The identity block an agent turn of [row]'s conversation carries ({@code projectContext}): its name and ID, its
     * bindings and standing instructions, only the fields that are set. Every value is re-cleaned here, whatever the
     * file holds: control characters dropped (line breaks kept in the instructions), angle brackets neutralized so no
     * value can close the block it is shown in, each clipped to its limit.
     */
    static JSONObject contextBlock(JSONObject row) throws Exception {
        if (row == null || row.optString("id").isEmpty()) return null;
        JSONObject out = new JSONObject().put("note", CONTEXT_NOTE).put("projectId", clean(row.optString("id"), 40, false));
        put(out, "name", clean(row.optString("name"), MAX_NAME, false));
        put(out, "defaultNodeId", clean(row.optString("defaultNodeId"), 32, false));
        String cleanedCwd = clean(row.optString("defaultCwd"), MAX_CWD, false);
        Set<String> cleanedPaths = new LinkedHashSet<>();
        JSONArray rawPaths = row.optJSONArray("paths");
        if (rawPaths != null) {
            for (int i = 0; i < rawPaths.length(); i++) {
                String p = clean(rawPaths.optString(i), MAX_CWD, false);
                if (!p.isEmpty()) cleanedPaths.add(p);
            }
        }
        if (cleanedPaths.isEmpty() && !cleanedCwd.isEmpty()) cleanedPaths.add(cleanedCwd);
        if (!cleanedPaths.isEmpty()) {
            JSONArray pathsArray = new JSONArray(cleanedPaths);
            out.put("paths", pathsArray);
            put(out, "defaultCwd", cleanedCwd.isEmpty() ? pathsArray.getString(0) : cleanedCwd);
        }
        put(out, "defaultProvider", clean(row.optString("defaultProvider"), 40, false));
        put(out, "defaultModel", clean(row.optString("defaultModel"), 128, false));
        put(out, "systemPrompt", clean(row.optString("systemPrompt"), MAX_SYSTEM_PROMPT, true));
        return out;
    }

    private static void put(JSONObject out, String key, String value) throws Exception { if (!value.isEmpty()) out.put(key, value); }

    /** [raw] without control characters (keeping line breaks and tabs when [multiline]), with no angle brackets, at most [max] long. */
    static String clean(String raw, int max, boolean multiline) {
        if (raw == null) return "";
        StringBuilder out = new StringBuilder(Math.min(raw.length(), max));
        for (int i = 0; i < raw.length() && out.length() < max; i++) {
            char c = raw.charAt(i);
            if (c == '<') out.append('\u2039');
            else if (c == '>') out.append('\u203a');
            else if (multiline && (c == '\n' || c == '\t')) out.append(c);
            else if (c == '\r') continue;
            else if (Character.isISOControl(c) || c == '\u2028' || c == '\u2029' || (c >= '\u202a' && c <= '\u202e') || (c >= '\u2066' && c <= '\u2069')) {
                if (!multiline) out.append(' ');
            } else out.append(c);
        }
        return out.toString().strip();
    }

    /** The block as plain text, for engines that take one message (T3): a heading, the bindings, then the instructions. */
    static String contextText(JSONObject block) {
        if (block == null) return "";
        StringBuilder out = new StringBuilder(block.optString("note")).append("\n\n");
        out.append("- Project: ").append(block.optString("name")).append(" (projectId ").append(block.optString("projectId")).append(")\n");
        if (block.has("defaultNodeId")) out.append("- Bound machine (defaultNodeId): ").append(block.optString("defaultNodeId")).append('\n');
        JSONArray paths = block.optJSONArray("paths");
        if (paths != null && paths.length() > 0) {
            out.append("- Project paths (starting-directory guidance, not a hard sandbox restriction / 默认工作目录指引，非硬性限制):\n");
            for (int i = 0; i < paths.length(); i++) {
                String p = paths.optString(i);
                if (!p.isEmpty()) out.append("  - ").append(p).append(i == 0 ? " (defaultCwd)" : "").append('\n');
            }
        } else if (block.has("defaultCwd")) {
            out.append("- Repository directory (defaultCwd): ").append(block.optString("defaultCwd")).append('\n');
        }
        for (String[] field : new String[][]{{"defaultProvider", "Default provider"}, {"defaultModel", "Default model"}}) {
            if (block.has(field[0])) out.append("- ").append(field[1]).append(": ").append(block.optString(field[0])).append('\n');
        }
        if (block.has("systemPrompt")) out.append("\nProject instructions:\n").append(block.optString("systemPrompt")).append('\n');
        return out.toString().strip();
    }

    // ---------------------------------------------------------------- validation

    static String name(Object raw) {
        if (!(raw instanceof String text)) throw new IllegalArgumentException("PROJECT_NAME_INVALID");
        String value = text.strip();
        if (value.isEmpty() || value.length() > MAX_NAME || value.matches("(?s).*[\\u0000-\\u001f\\u007f].*"))
            throw new IllegalArgumentException("PROJECT_NAME_INVALID");
        return value;
    }

    /** A partial {@code pulse} update: only {@code enabled}, {@code intervalMinutes} and {@code quietHours} ("" or null: none). */
    static JSONObject pulsePatch(Object raw) throws Exception {
        if (!(raw instanceof JSONObject patch)) throw new IllegalArgumentException("PROJECT_PULSE_INVALID");
        JSONObject out = new JSONObject();
        for (Iterator<String> it = patch.keys(); it.hasNext(); ) {
            String key = it.next();
            if (!PULSE_FIELDS.contains(key)) throw new IllegalArgumentException("PROJECT_PULSE_INVALID");
            Object value = patch.opt(key);
            switch (key) {
                case "enabled" -> {
                    if (!(value instanceof Boolean flag)) throw new IllegalArgumentException("PROJECT_PULSE_INVALID");
                    out.put(key, flag.booleanValue());
                }
                case "intervalMinutes" -> {
                    if (!(value instanceof Number n) || n.doubleValue() != n.intValue()
                            || n.intValue() < MIN_PULSE_MINUTES || n.intValue() > MAX_PULSE_MINUTES)
                        throw new IllegalArgumentException("PROJECT_PULSE_INVALID");
                    out.put(key, n.intValue());
                }
                default -> {
                    String window = JSONObject.NULL.equals(value) ? "" : value instanceof String text ? text.trim() : null;
                    if (window == null || (!window.isEmpty() && !window.matches(QUIET_PATTERN)))
                        throw new IllegalArgumentException("PROJECT_PULSE_INVALID");
                    out.put(key, window);
                }
            }
        }
        return out;
    }

    /** The whole {@code triggers} list: any number, unique IDs ({@code null} clears it). */
    JSONArray triggers(Object raw) throws Exception {
        if (raw == null || JSONObject.NULL.equals(raw)) return new JSONArray();
        if (!(raw instanceof JSONArray list)) throw new IllegalArgumentException("PROJECT_TRIGGER_INVALID");
        JSONArray out = new JSONArray();
        Set<String> ids = new LinkedHashSet<>();
        for (int i = 0; i < list.length(); i++) {
            JSONObject trigger = trigger(list.opt(i));
            if (!trigger.has("id")) {
                byte[] nonce = new byte[4];
                random.nextBytes(nonce);
                trigger.put("id", "trg_" + RemoteNodeBridge.hex(nonce));
            }
            if (!ids.add(trigger.getString("id"))) throw new IllegalArgumentException("PROJECT_TRIGGER_INVALID:duplicate_id");
            out.put(trigger);
        }
        return out;
    }

    /** One {@code BotTrigger}, normalized: defaults filled in, keywords trimmed, lower-cased and deduplicated; no ID yet when none was given. */
    static JSONObject trigger(Object raw) throws Exception {
        if (!(raw instanceof JSONObject spec)) throw new IllegalArgumentException("PROJECT_TRIGGER_INVALID");
        for (Iterator<String> it = spec.keys(); it.hasNext(); ) {
            String key = it.next();
            if (!TRIGGER_FIELDS.contains(key)) throw new IllegalArgumentException("PROJECT_TRIGGER_INVALID:" + key);
        }
        JSONObject out = new JSONObject();
        if (spec.has("id") && !spec.isNull("id")) {
            if (!(spec.opt("id") instanceof String id) || !id.matches(TRIGGER_ID_PATTERN)) throw new IllegalArgumentException("PROJECT_TRIGGER_INVALID:id");
            out.put("id", id);
        }
        out.put("enabled", flag(spec, "enabled", true));
        if (!(spec.opt("source") instanceof String source) || !TRIGGER_SOURCES.contains(source)) throw new IllegalArgumentException("PROJECT_TRIGGER_INVALID:source");
        out.put("source", source);
        String pkg = text(spec, "appPackage", MAX_PACKAGE);
        if (!pkg.isEmpty()) {
            if (!pkg.matches(PACKAGE_PATTERN) || !PACKAGE_TRIGGER_SOURCES.contains(source)) throw new IllegalArgumentException("PROJECT_TRIGGER_INVALID:appPackage");
            out.put("appPackage", pkg);
        }
        if (spec.has("keywords") && !spec.isNull("keywords")) {
            if (!(spec.opt("keywords") instanceof JSONArray list)) throw new IllegalArgumentException("PROJECT_TRIGGER_INVALID:keywords");
            Set<String> words = new LinkedHashSet<>();
            for (int i = 0; i < list.length(); i++) {
                if (!(list.opt(i) instanceof String word)) throw new IllegalArgumentException("PROJECT_TRIGGER_INVALID:keywords");
                String value = word.strip().toLowerCase(java.util.Locale.ROOT);
                if (value.isEmpty() || value.length() > MAX_KEYWORD || value.matches("(?s).*[\\u0000-\\u001f\\u007f].*"))
                    throw new IllegalArgumentException("PROJECT_TRIGGER_INVALID:keywords");
                words.add(value);
            }
            if (!words.isEmpty()) out.put("keywords", new JSONArray(words));
        }
        String sender = text(spec, "senderFilter", MAX_SENDER_FILTER);
        if (!sender.isEmpty()) out.put("senderFilter", sender);
        int cooldown = DEFAULT_COOLDOWN_SECONDS;
        if (spec.has("cooldownSeconds") && !spec.isNull("cooldownSeconds")) {
            Object value = spec.opt("cooldownSeconds");
            if (!(value instanceof Number n) || n.doubleValue() != n.intValue() || n.intValue() < 0 || n.intValue() > MAX_COOLDOWN_SECONDS)
                throw new IllegalArgumentException("PROJECT_TRIGGER_INVALID:cooldownSeconds");
            cooldown = n.intValue();
        }
        out.put("cooldownSeconds", cooldown).put("respectQuietHours", flag(spec, "respectQuietHours", true));
        if (spec.has("instruction") && !spec.isNull("instruction")) {
            if (!(spec.opt("instruction") instanceof String text)) throw new IllegalArgumentException("PROJECT_TRIGGER_INVALID:instruction");
            String value = text.strip();
            if (value.length() > MAX_INSTRUCTION || value.contains("\u0000")) throw new IllegalArgumentException("PROJECT_TRIGGER_INVALID:instruction");
            if (!value.isEmpty()) out.put("instruction", value);
        }
        return out;
    }

    private static boolean flag(JSONObject spec, String key, boolean fallback) {
        if (!spec.has(key) || spec.isNull(key)) return fallback;
        if (!(spec.opt(key) instanceof Boolean value)) throw new IllegalArgumentException("PROJECT_TRIGGER_INVALID:" + key);
        return value;
    }

    /** An optional single-line text field of a trigger, trimmed ("" when absent or null). */
    private static String text(JSONObject spec, String key, int max) {
        if (!spec.has(key) || spec.isNull(key)) return "";
        if (!(spec.opt(key) instanceof String raw)) throw new IllegalArgumentException("PROJECT_TRIGGER_INVALID:" + key);
        String value = raw.trim();
        if (value.length() > max || value.matches("(?s).*[\\u0000-\\u001f\\u007f].*")) throw new IllegalArgumentException("PROJECT_TRIGGER_INVALID:" + key);
        return value;
    }

    /** The whole {@code paths} list: any number of deduplicated absolute paths ({@code null} or {@code []} clears it). */
    static JSONArray paths(Object raw) {
        if (raw == null || JSONObject.NULL.equals(raw)) return new JSONArray();
        if (!(raw instanceof JSONArray list)) throw new IllegalArgumentException("PROJECT_PATHS_INVALID");
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < list.length(); i++) {
            if (!(list.opt(i) instanceof String text)) throw new IllegalArgumentException("PROJECT_PATHS_INVALID");
            String value = text.trim();
            if (!value.startsWith("/") || value.length() > MAX_CWD || value.contains("\u0000") || value.contains("\n") || value.contains("\r"))
                throw new IllegalArgumentException("PROJECT_PATHS_INVALID");
            seen.add(value);
        }
        return new JSONArray(seen);
    }

    static String icon(Object raw) {
        if (!(raw instanceof String text) || !text.matches(ICON_PATTERN)) throw new IllegalArgumentException("PROJECT_ICON_INVALID");
        return text;
    }

    /** One optional default, normalized; "" clears it. */
    static String optional(String key, Object raw) {
        String code = switch (key) {
            case "defaultNodeId" -> "PROJECT_NODE_INVALID";
            case "defaultCwd" -> "PROJECT_CWD_INVALID";
            case "defaultProvider" -> "PROJECT_PROVIDER_INVALID";
            case "defaultModel" -> "PROJECT_MODEL_INVALID";
            default -> "PROJECT_PROMPT_INVALID";
        };
        if (!(raw instanceof String text)) throw new IllegalArgumentException(code);
        String value = "systemPrompt".equals(key) ? text.strip() : text.trim();
        if (value.isEmpty()) return "";
        boolean valid = switch (key) {
            case "defaultNodeId" -> value.matches(NODE_PATTERN);
            case "defaultCwd" -> value.startsWith("/") && value.length() <= MAX_CWD && !value.contains("\u0000") && !value.contains("\n");
            case "defaultProvider" -> RemoteDelegateManager.provider(value) != null;
            case "defaultModel" -> value.matches(RemoteDelegateManager.MODEL_PATTERN);
            default -> value.length() <= MAX_SYSTEM_PROMPT && !value.contains("\u0000");
        };
        if (!valid) throw new IllegalArgumentException(code);
        return "defaultProvider".equals(key) ? RemoteDelegateManager.provider(value) : value;
    }
}
