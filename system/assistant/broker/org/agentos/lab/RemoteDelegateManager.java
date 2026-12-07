package org.agentos.lab;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro delegated agent work on the owner's machines (a Mac mini, a MacBook Air): the phone hands a prompt to one
 * machine ({@code delegate/start}), lets go, and hears back when it ends. The caller may name who does it
 * ({@code provider}: claude, codex, gemini or auto; {@code model}; {@code effort}) and how the machine runs it
 * ({@code backend}: its T3 Server, a local agent CLI, or auto); the older form with only {@code runner} reaches an
 * older bridge unchanged. Every answer and the {@code remote_delegate} event carry the same card fields
 * ({@link #card}) the chat's delegation cards show.
 *
 * <p>Every call to a machine is a synchronous signed {@code delegate.*} task over {@link RemoteNodeBridge#call}
 * (direct or through the Connect relay), so each answer is signed by that machine. This class keeps the phone's
 * own record of every delegated run ({@code <runtime>/haipro/delegates.json}, owner-only) so listing and status
 * work while a machine is asleep.
 *
 * <p>When a run ends the machine queues a signed {@code delegate.result} connector event; the phone pulls it with
 * {@code remote/events/poll} (in the background for nodes with {@code pollSeconds}), {@link RemoteNodeBridge#ingest}
 * verifies it and hands it to {@link #onRemoteEvent}. The first terminal state for a task is applied once (later
 * copies, a status refresh that saw the same end, or a replayed event change nothing) and published on the
 * first-party {@code remote_delegate} source. With {@code notifyThreadId} (the Single Chat thread), start also arms
 * a one-shot event wait for that conversation on {@code remote_delegate}, the same mechanism as the agent's own
 * {@code events/wait}, so the result wakes Single Chat by itself; the wait is re-armed while other runs for that
 * thread are still going. Unlike any other wait, that first-party callback wakes the conversation with its normal
 * permission ({@link #WAKE_PERMISSION}) so it can carry the delegated work on.
 *
 * <p><b>Multi-turn native runs.</b> With {@code backend: "native"} a run keeps its provider session on the machine, so
 * {@code delegate/send} continues the same conversation as turn N+1 (idempotent by turn on the machine, and by the
 * caller's {@code requestId} here), {@code delegate/events} reads its structured progress (tool calls, text, status)
 * after a cursor, and {@code delegate/cleanup} removes an isolated worktree ({@code isolation: "worktree"}). A result
 * carries its turn: a late result of an earlier turn never closes a newer one, and every turn closes at most once.
 * {@code delegate/capabilities} asks the online machines what they can run now ({@code capabilities.list}: providers,
 * models, efforts, backends, isolation, and each provider's health with auth / rate-limit degradation), cached briefly.
 *
 * <p><b>Reactive wakeup.</b> Every closed turn of a task that is not already waking its own conversation (no
 * {@code notifyThreadId}, or one other than the main single chat) is also delivered once to the main single chat through
 * the ambient hub's {@code ambient/main-thread} target ({@link MainWaker}), keyed by the result's event ID
 * ({@code dlg-<id>-<status>} or {@code dlg-<id>-t<n>-<status>}): a replayed event, a status refresh that saw the same end
 * or a broker restart never wakes it twice, and a run the owner stopped from the phone does not wake it at all.
 */
final class RemoteDelegateManager {
    static final int VERSION = 1;
    static final String START = "delegate.start", STATUS = "delegate.status", LIST = "delegate.list", CANCEL = "delegate.cancel",
            SEND = "delegate.send", EVENTS = "delegate.events", CLEANUP = "delegate.cleanup", CAPABILITIES = "capabilities.list",
            ADOPT = "delegate.adopt", RESULT_TOPIC = "delegate.result";
    static final Set<String> ACTIONS = Set.of("delegate/nodes", "delegate/start", "delegate/status", "delegate/list", "delegate/cancel",
            "delegate/send", "delegate/events", "delegate/cleanup", "delegate/capabilities", "delegate/adopt");
    /** Where an outside conversation that {@code delegate/adopt} continues was started (the machine's read-only scanners). */
    static final Set<String> ADOPT_SOURCES = Set.of("t3", "codex", "claude");
    static final String SESSION_ID_PATTERN = "[A-Za-z0-9][A-Za-z0-9_.:@-]{0,127}";
    static final Set<String> STATES = Set.of("queued", "running", "completed", "failed", "cancelled");
    /** A run still at work: waiting for a slot or a model on its machine ({@code queued}), or working ({@code running}). */
    static final Set<String> OPEN = Set.of("queued", "running");
    static final Set<String> TERMINAL = Set.of("completed", "failed", "cancelled");
    /** Who does the work: the agent family, independent of the machine's runtime (T3 Server or a local CLI). */
    static final Set<String> PROVIDERS = Set.of("claude", "codex", "gemini", "auto");
    static final Set<String> EFFORTS = Set.of("low", "medium", "high", "max");
    /** How the machine runs it: its T3 Server, a local agent CLI, or {@code auto} (T3 when configured, else the CLI). */
    static final Set<String> BACKENDS = Set.of("t3", "cli", "auto", "native");
    /** Where a native run works: the given directory ({@code shared}) or a new git worktree of {@code repoPath}. */
    static final Set<String> ISOLATIONS = Set.of("shared", "worktree");
    /** A provider's health as a machine reports it ({@code capabilities.list}). */
    static final Set<String> HEALTH = Set.of("ready", "auth_expired", "rate_limited", "unavailable");
    static final String REF_PATTERN = "[A-Za-z0-9][A-Za-z0-9._/-]{0,199}", REQUEST_PATTERN = "[A-Za-z0-9_.:-]{8,128}",
            WORKTREE_STATE_PATTERN = "[a-z_]{1,20}";
    static final int MAX_TURNS = 200, MAX_PROGRESS = 160, MAX_SEND_RECORDS = 20, MAX_EVENTS_WAIT_MS = 8000;
    static final long CAPABILITIES_TTL_MS = 60_000L, CAPABILITIES_WAIT_MS = 12_000L;
    static final String MODEL_PATTERN = "[A-Za-z0-9][A-Za-z0-9_.:/@-]{0,79}", REMOTE_THREAD_PATTERN = "[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}";
    static final int MAX_TASKS = 300, MAX_PROMPT = 16_000, MAX_TITLE = 120, MAX_SUMMARY = 1000;
    static final long DEFAULT_TIMEOUT_SEC = 1800, WAIT_MARGIN_MS = 10 * 60_000L;
    static final int MAX_DELIVERY_ATTEMPTS = 10;
    /**
     * What a record keeps for the work-order sheet: the initial prompt (clipped) and the owner's mid-run steers
     * ({@code delegate/send}), newest {@link #MAX_STEERS}. Old closed records shed both first when the file nears its cap.
     */
    static final int MAX_STORED_PROMPT = 4000, MAX_STEER_TEXT = 2000, MAX_STEERS = 20;
    /**
     * The prompt's opening a chat timeline card shows in 2–3 lines ({@code promptPreview} on {@code delegate/list}). It is
     * stored on the record when the run is created, so it outlives {@link #shed} dropping the full prompt.
     */
    static final int MAX_PROMPT_PREVIEW = 240;
    static final long DETAIL_BUDGET_BYTES = 2L * 1024 * 1024;
    /**
     * The permission mode of the turn a delegate result wakes: the conversation's normal mode, so it can carry the
     * work on (read delegate/status, update work items, start the next step). Only this first-party callback runs
     * above `readOnly`; ambient, notification and every other wake stay `readOnly` (see {@link ProactiveEventBus#waitForDelegate}).
     * Consequential writes still need confirm_action. Deliberately not a runtime setting: every `delegate/*` caller,
     * agents included, reaches this class, so a setting here could be raised by the agent it governs.
     * A run never wakes above the turn that started it ({@link #startPermission}).
     */
    static final String WAKE_PERMISSION = "full";
    /** Permission modes from least to most capable; a shared wait takes the least of its runs. */
    static final List<String> PERMISSION_ORDER = List.of("readOnly", "ask", "full");
    /**
     * The permission mode of the turn now running in a conversation, or null when unknown. TaskBroker installs the
     * phone's live value on the device ({@code NativeBridge.phonePermission}); hosts leave it unknown.
     */
    static volatile Function<String, String> turnPermission = thread -> null;

    /** Arms the Single Chat wake for one conversation with a permission mode; production uses {@link #busWaker}. Returns {armed, via, reason?}. */
    interface Waker { JSONObject arm(String threadId, long timeoutMs, String note, String permissionMode) throws Exception; }

    /**
     * Delivers one closed turn to the main single chat (production: {@link AmbientEventHub#deliverTaskResult}); the
     * answer says {@code action} (wake | inject | recorded) and, when it reached no conversation, {@code undelivered}.
     */
    interface MainWaker { JSONObject wake(JSONObject event) throws Exception; }

    /** Main single chat delivery, wired by {@link HaiproControl}; null leaves results to {@code notifyThreadId} alone. */
    volatile MainWaker mainWaker;
    /** The main single chat's conversation ID as the Assistant last reported it; null when unknown. */
    volatile Supplier<String> mainThread;
    /**
     * v2.0 Projects: a run tagged with {@code projectId} wakes that project's own conversation instead of Single Chat and
     * leaves its outcome as the project's {@code latestSummary}. Wired by {@link HaiproControl}; null refuses {@code projectId}.
     */
    volatile ProjectSupervisorStore projects;
    private final Map<String, JSONObject> capabilityCache = new HashMap<>();
    private static final ExecutorService PROBES = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "haipro-delegate-capabilities");
        thread.setDaemon(true);
        return thread;
    });

    private final ProactiveEventBus.Persistence persistence;
    private final RemoteNodeBridge remote;
    private final RemoteNodeBridge.Publisher publisher;
    private final Waker waker;
    private final LongSupplier clock;
    private final SecureRandom random = new SecureRandom();
    private JSONObject state;

    RemoteDelegateManager(ProactiveEventBus.Persistence persistence, RemoteNodeBridge remote, RemoteNodeBridge.Publisher publisher,
                          Waker waker, LongSupplier clock) throws Exception {
        this.persistence = persistence;
        this.remote = remote;
        this.publisher = publisher;
        this.waker = waker;
        this.clock = clock;
        JSONObject loaded = persistence.load();
        if (loaded != null && loaded.optInt("version") != VERSION) throw new IllegalStateException("DELEGATE_STORE_UNSUPPORTED_VERSION");
        state = loaded == null ? new JSONObject().put("version", VERSION).put("tasks", new JSONObject()) : loaded;
    }

    // ---------------------------------------------------------------- state

    private interface Change<T> { T apply(JSONObject next) throws Exception; }

    private synchronized <T> T change(Change<T> operation) throws Exception {
        JSONObject next = new JSONObject(state.toString());
        T result = operation.apply(next);
        prune(next);
        persistence.save(next);
        state = next;
        return result;
    }

    private static void prune(JSONObject next) throws Exception {
        shed(next);
        JSONObject tasks = next.getJSONObject("tasks");
        if (tasks.length() <= MAX_TASKS) return;
        List<JSONObject> closed = new ArrayList<>();
        for (Iterator<String> it = tasks.keys(); it.hasNext(); ) {
            JSONObject row = tasks.getJSONObject(it.next());
            if (TERMINAL.contains(row.optString("status")) || "start_failed".equals(row.optString("status"))) closed.add(row);
        }
        closed.sort(Comparator.comparingLong(r -> r.optLong("updatedAt")));
        for (int i = 0; i < closed.size() && tasks.length() > MAX_TASKS; i++) tasks.remove(closed.get(i).getString("taskId"));
    }

    /**
     * Keeps the record file well under its cap: past {@link #DETAIL_BUDGET_BYTES}, the oldest closed records give up
     * their stored prompt and steers (cards, statuses and wake bookkeeping stay).
     */
    static void shed(JSONObject next) throws Exception {
        long size = next.toString().getBytes(StandardCharsets.UTF_8).length;
        if (size <= DETAIL_BUDGET_BYTES) return;
        JSONObject tasks = next.getJSONObject("tasks");
        List<JSONObject> closed = new ArrayList<>();
        for (Iterator<String> it = tasks.keys(); it.hasNext(); ) {
            JSONObject row = tasks.getJSONObject(it.next());
            if (!OPEN.contains(row.optString("status")) && (row.has("prompt") || row.has("steers"))) closed.add(row);
        }
        closed.sort(Comparator.comparingLong(r -> r.optLong("updatedAt")));
        for (JSONObject row : closed) {
            if (size <= DETAIL_BUDGET_BYTES) break;
            for (String key : List.of("prompt", "steers")) {
                Object removed = row.remove(key);
                if (removed != null) size -= String.valueOf(removed).getBytes(StandardCharsets.UTF_8).length;
            }
            row.put("detailShed", true);
        }
    }

    /** Creation order, so tasks started in the same millisecond still list newest first. */
    private static long seq(JSONObject next) throws Exception {
        long value = next.optLong("nextSeq", 1);
        next.put("nextSeq", value + 1);
        return value;
    }

    synchronized JSONObject snapshot() throws Exception { return new JSONObject(state.toString()); }

    private synchronized JSONObject row(String taskId) throws Exception {
        JSONObject row = state.getJSONObject("tasks").optJSONObject(taskId == null ? "" : taskId);
        return row == null ? null : new JSONObject(row.toString());
    }

    private JSONObject requireRow(String taskId) throws Exception {
        if (taskId == null || !taskId.matches("dg_[0-9a-f]{8,32}")) throw new IllegalArgumentException("DELEGATE_ID_INVALID");
        JSONObject row = row(taskId);
        if (row == null) throw new IllegalArgumentException("DELEGATE_NOT_FOUND");
        return row;
    }

    // ---------------------------------------------------------------- providers and models

    /**
     * The provider family a caller (or a machine) named, normalized: T3 Server instance names ({@code claudeAgent},
     * {@code antigravity}) and runner names ({@code agy}) fold into {@code claude | codex | gemini | auto}; anything
     * else is null.
     */
    static String provider(String raw) {
        String value = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
        return switch (value) {
            case "claude", "claudeagent", "claudecode", "anthropic" -> "claude";
            case "codex", "openai", "gpt" -> "codex";
            case "gemini", "antigravity", "agy", "google" -> "gemini";
            case "auto", "" -> value.isEmpty() ? null : "auto";
            default -> null;
        };
    }

    /** The provider of an older record that only named a runner or a model ({@code claude}, {@code gpt-6.2-sol}…); "" when unknown. */
    static String inferProvider(String runner, String model) {
        String named = provider(runner);
        if (named != null && !"auto".equals(named)) return named;
        String m = model == null ? "" : model.toLowerCase(Locale.ROOT);
        if (m.startsWith("claude") || m.contains("opus") || m.contains("sonnet") || m.contains("fable") || m.contains("haiku")) return "claude";
        if (m.startsWith("gpt") || m.startsWith("codex") || m.matches("o[0-9].*")) return "codex";
        if (m.startsWith("gemini")) return "gemini";
        String r = runner == null ? "" : runner.toLowerCase(Locale.ROOT);
        if (r.contains("claude")) return "claude";
        if (r.contains("codex")) return "codex";
        if (r.contains("gemini") || r.contains("agy")) return "gemini";
        return "";
    }

    /**
     * One task as the chat's delegation card and the agent read it: the same fields in every answer
     * ({@code start}, {@code status}, {@code list}, {@code cancel}) and on the {@code remote_delegate} event. Older
     * records (before provider and backend existed) get their provider from the runner or model and {@code cli}.
     */
    static JSONObject card(JSONObject row) throws Exception {
        String status = row.optString("status");
        if ("start_failed".equals(status)) status = "failed";
        String provider = row.optString("provider");
        if (provider.isEmpty() || "auto".equals(provider)) {
            String inferred = inferProvider(row.optString("runner"), row.optString("model"));
            if (!inferred.isEmpty()) provider = inferred;
        }
        long started = row.optLong("startedAtMs", row.optLong("createdAt"));
        long finished = row.optLong("finishedAtMs", row.optLong("finishedAt"));
        JSONObject out = new JSONObject().put("taskId", row.optString("taskId")).put("title", row.optString("title"))
                .put("nodeId", row.optString("nodeId")).put("nodeLabel", row.optString("nodeLabel", row.optString("nodeId")))
                .put("provider", provider.isEmpty() ? "auto" : provider).put("model", row.optString("model"))
                .put("effort", row.optString("effort")).put("backend", row.optString("backend", "cli"))
                .put("remoteThreadId", row.optString("remoteThreadId")).put("status", status)
                .put("startedAtMs", started).put("finishedAtMs", TERMINAL.contains(status) ? finished : 0)
                .put("summary", row.optString("summary"));
        if (TERMINAL.contains(status) && row.has("elapsedMs")) out.put("elapsedMs", Math.max(0, row.optLong("elapsedMs")));
        // Multi-turn native runs: which turn this is, its latest step while open, and whether it can be continued.
        int turn = Math.max(1, row.optInt("turn", 1));
        out.put("turn", turn);
        if (OPEN.contains(status) && !row.optString("lastProgress").isEmpty()) out.put("lastProgress", row.optString("lastProgress"));
        if ("native".equals(row.optString("backend"))) {
            out.put("isolation", row.optString("isolation", "shared")).put("canContinue", TERMINAL.contains(status) && row.optBoolean("canContinue"));
            if (row.has("worktree")) out.put("worktree", row.getJSONObject("worktree"));
        }
        // A run that continues an outside conversation (delegate/adopt): where it came from.
        if (row.optBoolean("adopted")) out.put("adopted", true).put("originSource", row.optString("originSource"))
                .put("sourceSessionId", row.optString("sourceSessionId"));
        if (!row.optString("projectId").isEmpty()) out.put("projectId", row.optString("projectId"));
        return out;
    }

    // ---------------------------------------------------------------- projects

    /**
     * The project a call names ({@code projectId}): absent or empty → null (Single Chat's work); otherwise an existing,
     * active project, or {@code PROJECT_ID_INVALID} / {@code PROJECT_NOT_FOUND} / {@code PROJECT_ARCHIVED} /
     * {@code PROJECT_UNAVAILABLE}.
     */
    private JSONObject project(JSONObject spec) throws Exception {
        if (!spec.has("projectId") || spec.isNull("projectId") || "".equals(spec.opt("projectId"))) return null;
        ProjectSupervisorStore store = projects;
        if (store == null) throw new IllegalStateException("PROJECT_UNAVAILABLE");
        JSONObject project = store.require(spec.opt("projectId"));
        if (project.optBoolean("archived")) throw new IllegalStateException("PROJECT_ARCHIVED");
        return project;
    }

    /** The project a stored run still belongs to (null when untagged, or its project was deleted). */
    private JSONObject liveProject(JSONObject row) throws Exception {
        String id = row.optString("projectId");
        ProjectSupervisorStore store = projects;
        return id.isEmpty() || store == null ? null : store.get(id);
    }

    /** The prompt a record keeps for the work-order sheet's top block, and the timeline card's preview. */
    private static void keepPrompt(JSONObject row, String prompt) throws Exception {
        row.put("prompt", prompt.length() > MAX_STORED_PROMPT ? prompt.substring(0, MAX_STORED_PROMPT) : prompt);
        if (prompt.length() > MAX_STORED_PROMPT) row.put("promptTruncated", true);
        row.put("promptPreview", promptPreview(prompt));
    }

    /**
     * The first {@link #MAX_PROMPT_PREVIEW} UTF-16 characters of a prompt (trimmed), never cutting a surrogate pair in
     * half; a cut preview ends with "…" inside the same budget.
     */
    static String promptPreview(String prompt) {
        String text = prompt == null ? "" : prompt.strip();
        if (text.length() <= MAX_PROMPT_PREVIEW) return text;
        int end = MAX_PROMPT_PREVIEW - 1;
        if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end).stripTrailing() + "\u2026";
    }

    /**
     * Where a stored run sits in the chat: the conversation its results wake ({@code threadId}, a project's
     * {@code conversationId} for older tagged records), or null for Single Chat.
     */
    private String conversationId(JSONObject row) throws Exception {
        String thread = row.optString("threadId");
        if (!thread.isEmpty()) return thread;
        JSONObject project = liveProject(row);
        String conversation = project == null ? "" : project.optString("conversationId");
        return conversation.isEmpty() ? null : conversation;
    }

    /** How long a run took (closed) or has been going (open); null before it started. */
    private Long durationMs(JSONObject row, JSONObject card) {
        long started = card.optLong("startedAtMs");
        if (TERMINAL.contains(card.optString("status"))) return row.has("elapsedMs") ? Math.max(0, row.optLong("elapsedMs"))
                : Math.max(0, card.optLong("finishedAtMs") - started);
        return started > 0 ? Math.max(0, clock.getAsLong() - started) : null;
    }

    /** 1-based positions of the machines that take delegated work, in config order (stable across restarts). */
    private Map<String, Integer> nodeIndexes() {
        Map<String, Integer> out = new HashMap<>();
        try {
            for (JSONObject node : remote.configuredNodes())
                if (lists(node, START) || lists(node, ADOPT)) out.putIfAbsent(node.getString("id"), out.size() + 1);
        } catch (Exception unreadable) { /* No config: cards go without an index. */ }
        return out;
    }

    /**
     * One {@code delegate/list} row: the stored record with its card fields, plus what a chat timeline card needs to
     * place and draw itself without another call ({@code promptPreview}, {@code nodeIndex}, {@code projectId} and
     * {@code conversationId} (null: Single Chat), {@code createdAtMs}, {@code updatedAtMs}, {@code durationMs},
     * {@code turnCount}). The full prompt and the steers stay with {@code delegate/status} / {@code delegate/events}.
     */
    private JSONObject listed(JSONObject row, Map<String, Integer> indexes) throws Exception {
        JSONObject out = withCard(row), card = card(row);
        out.remove("prompt");
        out.remove("steers");
        String preview = row.has("promptPreview") ? row.optString("promptPreview") : promptPreview(row.optString("prompt"));
        long created = row.optLong("createdAt"), started = card.optLong("startedAtMs");
        long updated = Math.max(Math.max(row.optLong("updatedAt"), row.optLong("lastHeardAt")), Math.max(created, started));
        String conversation = conversationId(row);
        out.put("promptPreview", preview).put("status", card.getString("status")).put("summary", card.optString("summary"))
                .put("provider", card.getString("provider")).put("nodeLabel", card.getString("nodeLabel"))
                .put("projectId", row.optString("projectId").isEmpty() ? JSONObject.NULL : row.optString("projectId"))
                .put("conversationId", conversation == null ? JSONObject.NULL : conversation)
                .put("createdAtMs", created > 0 ? created : started).put("updatedAtMs", updated).put("turnCount", card.getInt("turn"));
        if ("start_failed".equals(row.optString("status"))) out.put("startFailed", true);
        Integer index = indexes.get(row.optString("nodeId"));
        if (index != null) out.put("nodeIndex", index);
        Long duration = durationMs(row, card);
        if (duration != null) out.put("durationMs", duration);
        return out;
    }

    /** One stored run as the Projects surface's {@code ProjectTaskSummary} input. */
    JSONObject projectTask(JSONObject row) throws Exception {
        JSONObject card = card(row);
        String status = card.getString("status");
        long started = card.optLong("startedAtMs"), updated = Math.max(row.optLong("updatedAt"), row.optLong("lastHeardAt"));
        JSONObject out = new JSONObject().put("id", row.optString("taskId")).put("kind", row.optBoolean("adopted") ? "imported" : "remote_delegate")
                .put("title", row.optString("title")).put("prompt", row.optString("prompt")).put("status", status)
                .put("nodeId", row.optString("nodeId")).put("nodeLabel", card.optString("nodeLabel")).put("provider", card.optString("provider"))
                .put("model", row.optString("model")).put("projectId", row.optString("projectId")).put("startedAtMs", started)
                .put("updatedAtMs", Math.max(updated, started));
        Long duration = durationMs(row, card);
        if (duration != null) out.put("durationMs", duration);
        return out;
    }

    /** Runs of one project (null: untagged runs, and runs whose project is no longer in {@code liveProjects}), newest first. */
    List<JSONObject> projectTasks(String projectId, Set<String> liveProjects, int limit) throws Exception {
        List<JSONObject> picked = new ArrayList<>();
        synchronized (this) {
            JSONObject tasks = state.getJSONObject("tasks");
            for (Iterator<String> it = tasks.keys(); it.hasNext(); ) {
                JSONObject t = tasks.getJSONObject(it.next());
                String tagged = t.optString("projectId");
                boolean mine = projectId == null ? tagged.isEmpty() || !liveProjects.contains(tagged) : projectId.equals(tagged);
                if (mine) picked.add(new JSONObject(t.toString()));
            }
        }
        picked.sort(Comparator.<JSONObject>comparingLong(t -> t.optLong("createdAt")).thenComparingLong(t -> t.optLong("seq")).reversed());
        List<JSONObject> out = new ArrayList<>();
        for (JSONObject row : picked.subList(0, Math.min(limit, picked.size()))) out.add(projectTask(row));
        return out;
    }

    /** Open runs per project ID ("" for untagged ones). */
    synchronized Map<String, Integer> runningByProject() throws Exception {
        Map<String, Integer> out = new HashMap<>();
        JSONObject tasks = state.getJSONObject("tasks");
        for (Iterator<String> it = tasks.keys(); it.hasNext(); ) {
            JSONObject t = tasks.getJSONObject(it.next());
            if (OPEN.contains(t.optString("status"))) out.merge(t.optString("projectId"), 1, Integer::sum);
        }
        return out;
    }

    /** A stored row with its card fields filled in (older rows carry none of them). */
    private static JSONObject withCard(JSONObject row) throws Exception {
        if (row == null) return null;
        JSONObject card = card(row), out = new JSONObject(row.toString());
        for (String key : List.of("provider", "backend", "startedAtMs", "finishedAtMs", "effort", "remoteThreadId", "turn")) out.put(key, card.get(key));
        return out;
    }

    // ---------------------------------------------------------------- dispatch

    JSONObject control(String action, JSONObject spec) throws Exception {
        switch (action) {
            case "delegate/nodes": return nodes(spec);
            case "delegate/start": return start(spec);
            case "delegate/status": return status(spec);
            case "delegate/list": return list(spec);
            case "delegate/cancel": return cancel(spec);
            case "delegate/send": return send(spec);
            case "delegate/events": return events(spec);
            case "delegate/cleanup": return cleanup(spec);
            case "delegate/capabilities": return capabilities(spec);
            case "delegate/adopt": return adopt(spec);
            default: throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        }
    }

    private static boolean lists(JSONObject node, String task) {
        JSONArray tasks = node.optJSONArray("tasks");
        for (int i = 0; tasks != null && i < tasks.length(); i++) if (task.equals(tasks.optString(i))) return true;
        return false;
    }

    /** The node delegated work goes to: the requested one, else {@code delegateDefaultNode}, else the first that can run it. */
    private JSONObject pickNode(String requested) throws Exception {
        if (requested != null && !requested.isEmpty()) {
            JSONObject node = remote.configuredNode(requested);
            if (!lists(node, START)) throw new SecurityException("DELEGATE_NODE_NOT_ENABLED");
            return node;
        }
        String preferred = remote.delegateDefaultNode();
        JSONObject first = null;
        for (JSONObject node : remote.configuredNodes()) {
            if (!lists(node, START)) continue;
            if (node.getString("id").equals(preferred)) return node;
            if (first == null) first = node;
        }
        if (first == null) throw new IllegalStateException("DELEGATE_NO_NODE");
        return first;
    }

    // ---------------------------------------------------------------- operations

    /** `delegate/nodes`: the machines that accept delegated work, with labels, readiness, last pull and local load. */
    JSONObject nodes(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of());
        JSONObject all = remote.nodes(new JSONObject());
        String preferred = remote.delegateDefaultNode(), fallback = "";
        JSONArray rows = new JSONArray(), source = all.getJSONArray("nodes");
        for (int i = 0; i < source.length(); i++) {
            JSONObject node = source.getJSONObject(i);
            if (!lists(node, START)) continue;
            String id = node.getString("id");
            if (fallback.isEmpty()) fallback = id;
            JSONArray delegateTasks = new JSONArray();
            for (String task : List.of(START, STATUS, LIST, CANCEL, SEND, EVENTS, CLEANUP, CAPABILITIES, ADOPT)) if (lists(node, task)) delegateTasks.put(task);
            JSONObject row = new JSONObject().put("id", id).put("label", node.optString("label", id))
                    .put("labels", node.optJSONArray("labels") == null ? new JSONArray() : node.getJSONArray("labels"))
                    .put("transport", node.optString("transport", "direct")).put("tasks", delegateTasks)
                    .put("secretReady", node.optBoolean("secretReady")).put("pollSeconds", node.optInt("pollSeconds", 0));
            if (node.has("poll")) row.put("lastPoll", node.getJSONObject("poll"));
            if (node.has("connect")) row.put("connect", node.getJSONObject("connect"));
            int running = 0;
            long lastSeen = 0;
            synchronized (this) {
                JSONObject tasks = state.getJSONObject("tasks");
                for (Iterator<String> it = tasks.keys(); it.hasNext(); ) {
                    JSONObject t = tasks.getJSONObject(it.next());
                    if (!id.equals(t.optString("nodeId"))) continue;
                    if (OPEN.contains(t.optString("status"))) running++;
                    lastSeen = Math.max(lastSeen, t.optLong("lastHeardAt"));
                }
            }
            rows.put(row.put("running", running).put("lastHeardAt", lastSeen));
        }
        String chosen = "";
        for (int i = 0; i < rows.length(); i++) if (rows.getJSONObject(i).getString("id").equals(preferred)) chosen = preferred;
        if (chosen.isEmpty()) chosen = fallback;
        for (int i = 0; i < rows.length(); i++) rows.getJSONObject(i).put("default", rows.getJSONObject(i).getString("id").equals(chosen));
        return new JSONObject().put("nodes", rows).put("defaultNode", chosen).put("errors", all.getJSONArray("errors"));
    }

    /**
     * `delegate/start`: hand one prompt to a runner on one machine. Returns at once with the task ID; the outcome
     * arrives later as a `remote_delegate` event (and wakes {@code notifyThreadId} when given).
     */
    JSONObject start(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("nodeId", "title", "prompt", "runner", "provider", "model", "effort", "backend", "cwd", "workspace",
                "timeoutSec", "notifyThreadId", "isolation", "repoPath", "baseRef", "branch", "cleanupOnFinish", "projectId"));
        String title = ProactiveEventSources.clip(spec.optString("title"), MAX_TITLE + 1, false);
        if (title.isEmpty() || title.length() > MAX_TITLE) throw new IllegalArgumentException("DELEGATE_TITLE_INVALID");
        String prompt = spec.optString("prompt");
        if (prompt.trim().isEmpty() || prompt.length() > MAX_PROMPT) throw new IllegalArgumentException("DELEGATE_PROMPT_INVALID");
        String runner = spec.optString("runner");
        if (!runner.isEmpty() && !runner.matches("[a-z][a-z0-9_.-]{0,63}")) throw new IllegalArgumentException("DELEGATE_RUNNER_INVALID");
        String requestedProvider = spec.optString("provider").trim();
        String provider = requestedProvider.isEmpty() ? null : provider(requestedProvider);
        if (!requestedProvider.isEmpty() && provider == null) throw new IllegalArgumentException("DELEGATE_PROVIDER_INVALID");
        // A call with neither runner nor provider lets the machine choose (provider "auto").
        if (provider == null && runner.isEmpty()) provider = "auto";
        String model = spec.optString("model").trim();
        if (!model.isEmpty() && !model.matches(MODEL_PATTERN)) throw new IllegalArgumentException("DELEGATE_MODEL_INVALID");
        String effort = spec.optString("effort").trim().toLowerCase(Locale.ROOT);
        if (!effort.isEmpty() && !EFFORTS.contains(effort)) throw new IllegalArgumentException("DELEGATE_EFFORT_INVALID");
        String backend = spec.optString("backend").trim().toLowerCase(Locale.ROOT);
        if (!backend.isEmpty() && !BACKENDS.contains(backend)) throw new IllegalArgumentException("DELEGATE_BACKEND_INVALID");
        String cwd = spec.optString("cwd"), workspace = spec.optString("workspace");
        if (!cwd.isEmpty() && !workspace.isEmpty() && !cwd.equals(workspace)) throw new IllegalArgumentException("DELEGATE_CWD_INVALID");
        if (cwd.isEmpty()) cwd = workspace;
        if (!cwd.isEmpty() && (!cwd.startsWith("/") || cwd.length() > 1024)) throw new IllegalArgumentException("DELEGATE_CWD_INVALID");
        long timeoutSec = 0;
        if (spec.has("timeoutSec")) {
            Object raw = spec.opt("timeoutSec");
            if (!(raw instanceof Number n) || n.doubleValue() != n.longValue() || n.longValue() < 30 || n.longValue() > 4 * 3600)
                throw new IllegalArgumentException("DELEGATE_TIMEOUT_INVALID");
            timeoutSec = n.longValue();
        }
        String requestedThread = spec.optString("notifyThreadId");
        if (!requestedThread.isEmpty() && !requestedThread.matches("[a-f0-9-]{36}")) throw new IllegalArgumentException("DELEGATE_THREAD_INVALID");
        // A project's run wakes the project's own conversation, never Single Chat (projectId wins over notifyThreadId).
        JSONObject project = project(spec);
        String projectId = project == null ? "" : project.getString("id");
        String thread = project == null ? requestedThread : project.getString("conversationId");
        // Isolation is a native-engine feature: a worktree of repoPath (optionally from baseRef, on a named branch).
        String isolation = spec.optString("isolation").trim().toLowerCase(Locale.ROOT);
        if (!isolation.isEmpty() && !ISOLATIONS.contains(isolation)) throw new IllegalArgumentException("DELEGATE_ISOLATION_INVALID");
        boolean worktreeFields = spec.has("repoPath") || spec.has("baseRef") || spec.has("branch") || spec.has("cleanupOnFinish");
        if (("worktree".equals(isolation) || worktreeFields) && !"native".equals(backend))
            throw new IllegalArgumentException("DELEGATE_ISOLATION_UNSUPPORTED");
        String repoPath = spec.optString("repoPath"), baseRef = spec.optString("baseRef"), branch = spec.optString("branch");
        if ("worktree".equals(isolation)) {
            if (repoPath.isEmpty() || !repoPath.startsWith("/") || repoPath.length() > 1024 || !cwd.isEmpty())
                throw new IllegalArgumentException("DELEGATE_REPO_INVALID");
        } else if (!repoPath.isEmpty() || !baseRef.isEmpty() || !branch.isEmpty()) throw new IllegalArgumentException("DELEGATE_ISOLATION_UNSUPPORTED");
        for (String ref : List.of(baseRef, branch))
            if (!ref.isEmpty() && (!ref.matches(REF_PATTERN) || ref.contains("..") || ref.endsWith("/") || ref.endsWith(".lock")))
                throw new IllegalArgumentException("DELEGATE_REF_INVALID");
        if (spec.has("cleanupOnFinish") && !(spec.opt("cleanupOnFinish") instanceof Boolean)) throw new IllegalArgumentException("DELEGATE_FIELD_INVALID");
        JSONObject node = pickNode(spec.optString("nodeId"));
        String nodeId = node.getString("id"), label = node.optString("label", nodeId);
        byte[] nonce = new byte[12];
        random.nextBytes(nonce);
        String taskId = "dg_" + RemoteNodeBridge.hex(nonce);
        // Only fields the caller used go to the machine, so a call in the older shape (runner, model) reaches an older bridge unchanged.
        JSONObject input = new JSONObject().put("taskId", taskId).put("title", title).put("prompt", prompt);
        if (!runner.isEmpty()) input.put("runner", runner);
        if (provider != null) input.put("provider", provider);
        if (!model.isEmpty()) input.put("model", model);
        if (!effort.isEmpty()) input.put("effort", effort);
        if (!backend.isEmpty()) input.put("backend", backend);
        if (!cwd.isEmpty()) input.put("cwd", cwd);
        if (timeoutSec > 0) input.put("timeoutSec", timeoutSec);
        if (!isolation.isEmpty()) input.put("isolation", isolation);
        if (!repoPath.isEmpty()) input.put("repoPath", repoPath);
        if (!baseRef.isEmpty()) input.put("baseRef", baseRef);
        if (!branch.isEmpty()) input.put("branch", branch);
        if (spec.has("cleanupOnFinish")) input.put("cleanupOnFinish", spec.getBoolean("cleanupOnFinish"));
        String chosenProvider = provider != null ? provider : inferProvider(runner, model);
        String requestedBackend = backend.isEmpty() ? (runner.isEmpty() ? "auto" : "cli") : backend;
        long now = clock.getAsLong();
        JSONObject answer;
        try {
            answer = remote.call(nodeId, START, input);
        } catch (Exception refused) {
            String error = String.valueOf(refused.getMessage());
            change(next -> next.getJSONObject("tasks").put(taskId, new JSONObject().put("taskId", taskId).put("seq", seq(next)).put("nodeId", nodeId)
                    .put("nodeLabel", label).put("title", title).put("runner", runner).put("provider", chosenProvider).put("model", model)
                    .put("effort", effort).put("backend", requestedBackend).put("status", "start_failed").put("error", error)
                    .put("threadId", thread).put("createdAt", now).put("updatedAt", now).put("startedAtMs", now).put("finishedAtMs", now)
                    .put("projectId", projectId).put("prompt", prompt.length() > MAX_STORED_PROMPT ? prompt.substring(0, MAX_STORED_PROMPT) : prompt)
                    .put("promptPreview", promptPreview(prompt))));
            throw refused;
        }
        if (!taskId.equals(answer.optString("taskId"))) throw new SecurityException("DELEGATE_ANSWER_MISMATCH");
        String status = STATES.contains(answer.optString("status")) ? answer.getString("status") : "running";
        // The machine's answer says what it actually chose (the T3 Server or a CLI, the provider and model behind "auto").
        String ranBackend = Set.of("t3", "cli", "native").contains(answer.optString("backend")) ? answer.getString("backend") : requestedBackend;
        String answeredProvider = provider(answer.optString("provider"));
        String ranProvider = answeredProvider != null && !"auto".equals(answeredProvider) ? answeredProvider : chosenProvider;
        String ranModel = answer.optString("model").matches(MODEL_PATTERN) ? answer.getString("model") : model;
        String ranEffort = EFFORTS.contains(answer.optString("effort")) ? answer.getString("effort") : effort;
        String remoteThread = answer.optString("remoteThreadId").matches(REMOTE_THREAD_PATTERN) ? answer.getString("remoteThreadId") : "";
        String ranRunner = answer.optString("runner").matches("[a-z][a-z0-9_.-]{0,63}") ? answer.getString("runner") : runner;
        long timeout = timeoutSec > 0 ? timeoutSec : DEFAULT_TIMEOUT_SEC;
        String finalCwd = answer.optString("cwd", cwd);
        String wakePermission = callPermission(requestedThread, thread, project != null);
        change(next -> {
            JSONObject row = new JSONObject().put("taskId", taskId).put("seq", seq(next)).put("nodeId", nodeId).put("nodeLabel", label)
                    .put("title", title).put("runner", ranRunner).put("provider", ranProvider).put("model", ranModel).put("effort", ranEffort)
                    .put("backend", ranBackend).put("remoteThreadId", remoteThread).put("cwd", finalCwd)
                    .put("status", "queued".equals(status) ? "queued" : "running")
                    .put("timeoutSec", timeout).put("threadId", thread).put("wakePermission", wakePermission).put("promptChars", prompt.length())
                    .put("createdAt", now).put("updatedAt", now).put("lastHeardAt", now).put("startedAtMs", now)
                    .put("turn", Math.max(1, Math.min(MAX_TURNS, answer.optInt("turn", 1))));
            if (!projectId.isEmpty()) row.put("projectId", projectId);
            keepPrompt(row, prompt);
            if ("native".equals(ranBackend)) {
                row.put("isolation", ISOLATIONS.contains(answer.optString("isolation")) ? answer.getString("isolation") : isolation.isEmpty() ? "shared" : isolation);
                JSONObject worktree = worktree(answer);
                if (worktree != null) row.put("worktree", worktree);
            }
            next.getJSONObject("tasks").put(taskId, row);
            return null;
        });
        if (TERMINAL.contains(status)) apply(nodeId, answer, "start");  // A run that ended before the answer left the machine.
        JSONObject record = row(taskId);
        JSONObject out = card(record).put("runner", record.optString("runner")).put("cwd", record.optString("cwd"));
        if (!thread.isEmpty()) out.put("notify", TERMINAL.contains(status)
                ? new JSONObject().put("threadId", thread).put("armed", false).put("reason", "already_finished") : arm(thread, waitTimeout(thread)));
        return out;
    }

    /**
     * `delegate/adopt`: continue one of the owner's conversations from another tool on a machine (Claude Code, Codex or
     * T3, as {@code sessions/list} shows it there with {@code adopted:false}) as a new HaiPro native run on that machine.
     * The machine only reads the original conversation, imports its history as context, starts the run in the
     * conversation's own directory with the owner's new {@code prompt}, and remembers the mapping; nothing is ever sent
     * to the original tool. A conversation is adopted once: asking again answers with the existing run
     * ({@code alreadyAdopted:true}), which {@code delegate/send} continues. Returns the card (plus {@code adopted},
     * {@code originSource}, {@code sourceSessionId}, {@code importedMessages}) at once; turns close like any native run.
     */
    JSONObject adopt(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("nodeId", "source", "sourceSessionId", "prompt", "provider", "model", "effort", "title", "isolation", "cwd",
                "timeoutSec", "notifyThreadId", "projectId"));
        String source = spec.optString("source");
        if (!ADOPT_SOURCES.contains(source)) throw new IllegalArgumentException("DELEGATE_SOURCE_INVALID");
        String sourceSession = spec.optString("sourceSessionId");
        if (!sourceSession.matches(SESSION_ID_PATTERN)) throw new IllegalArgumentException("DELEGATE_SESSION_INVALID");
        String prompt = spec.optString("prompt");
        if (prompt.trim().isEmpty() || prompt.length() > MAX_PROMPT) throw new IllegalArgumentException("DELEGATE_PROMPT_INVALID");
        String title = spec.has("title") ? ProactiveEventSources.clip(spec.optString("title"), MAX_TITLE + 1, false) : "";
        if (spec.has("title") && (title.isEmpty() || title.length() > MAX_TITLE || title.startsWith("-")))
            throw new IllegalArgumentException("DELEGATE_TITLE_INVALID");
        String requestedProvider = spec.optString("provider").trim();
        String provider = requestedProvider.isEmpty() ? null : provider(requestedProvider);
        if (!requestedProvider.isEmpty() && (provider == null || "auto".equals(provider))) throw new IllegalArgumentException("DELEGATE_PROVIDER_INVALID");
        String model = spec.optString("model").trim();
        if (!model.isEmpty() && !model.matches(MODEL_PATTERN)) throw new IllegalArgumentException("DELEGATE_MODEL_INVALID");
        String effort = spec.optString("effort").trim().toLowerCase(Locale.ROOT);
        if (!effort.isEmpty() && !EFFORTS.contains(effort)) throw new IllegalArgumentException("DELEGATE_EFFORT_INVALID");
        String isolation = spec.optString("isolation").trim().toLowerCase(Locale.ROOT);
        if (!isolation.isEmpty() && !ISOLATIONS.contains(isolation)) throw new IllegalArgumentException("DELEGATE_ISOLATION_INVALID");
        String cwd = spec.optString("cwd");
        if (!cwd.isEmpty() && (!cwd.startsWith("/") || cwd.length() > 1024)) throw new IllegalArgumentException("DELEGATE_CWD_INVALID");
        int timeoutSec = bounded(spec, "timeoutSec", 0, 30, 4 * 3600, "DELEGATE_TIMEOUT_INVALID");
        String requestedThread = spec.optString("notifyThreadId");
        if (!requestedThread.isEmpty() && !requestedThread.matches("[a-f0-9-]{36}")) throw new IllegalArgumentException("DELEGATE_THREAD_INVALID");
        JSONObject project = project(spec);
        String projectId = project == null ? "" : project.getString("id");
        String thread = project == null ? requestedThread : project.getString("conversationId");
        String wakePermission = callPermission(requestedThread, thread, project != null);
        JSONObject node = adoptNode(spec.optString("nodeId"));
        String nodeId = node.getString("id"), label = node.optString("label", nodeId);
        byte[] nonce = new byte[12];
        random.nextBytes(nonce);
        String taskId = "dg_" + RemoteNodeBridge.hex(nonce);
        JSONObject input = new JSONObject().put("taskId", taskId).put("source", source).put("sourceSessionId", sourceSession).put("prompt", prompt);
        if (!title.isEmpty()) input.put("title", title);
        if (provider != null) input.put("provider", provider);
        if (!model.isEmpty()) input.put("model", model);
        if (!effort.isEmpty()) input.put("effort", effort);
        if (!isolation.isEmpty()) input.put("isolation", isolation);
        if (!cwd.isEmpty()) input.put("cwd", cwd);
        if (timeoutSec > 0) input.put("timeoutSec", timeoutSec);
        JSONObject answer = remote.call(nodeId, ADOPT, input);
        // A conversation adopted before answers with its existing run (another ID); a fresh adoption with ours.
        boolean already = answer.optBoolean("alreadyAdopted");
        String ranId = answer.optString("taskId");
        if (!ranId.matches("dg_[0-9a-f]{8,32}") || (!already && !taskId.equals(ranId))) throw new SecurityException("DELEGATE_ANSWER_MISMATCH");
        if (!answer.optBoolean("adopted") || !source.equals(answer.optString("originSource")) || !sourceSession.equals(answer.optString("sourceSessionId")))
            throw new SecurityException("DELEGATE_ANSWER_MISMATCH");
        long now = clock.getAsLong();
        String status = STATES.contains(answer.optString("status")) ? answer.getString("status") : "running";
        JSONObject known = row(ranId);
        if (known == null || !nodeId.equals(known.optString("nodeId"))) {
            String ranProvider = provider(answer.optString("provider")) == null || "auto".equals(provider(answer.optString("provider")))
                    ? (provider == null ? "auto" : provider) : provider(answer.optString("provider"));
            String ranModel = answer.optString("model").matches(MODEL_PATTERN) ? answer.getString("model") : model;
            String ranEffort = EFFORTS.contains(answer.optString("effort")) ? answer.getString("effort") : effort;
            String ranRunner = answer.optString("runner").matches("[a-z][a-z0-9_.-]{0,63}") ? answer.getString("runner") : "";
            String ranTitle = ProactiveEventSources.clip(answer.optString("title", title), MAX_TITLE, false);
            int turn = Math.max(1, Math.min(MAX_TURNS, answer.optInt("turn", 1)));
            String finalCwd = answer.optString("cwd", cwd);
            change(next -> {
                JSONObject row = new JSONObject().put("taskId", ranId).put("seq", seq(next)).put("nodeId", nodeId).put("nodeLabel", label)
                        .put("title", ranTitle.isEmpty() ? "Adopted " + source + " session" : ranTitle).put("runner", ranRunner)
                        .put("provider", ranProvider).put("model", ranModel).put("effort", ranEffort).put("backend", "native").put("remoteThreadId", "")
                        .put("cwd", finalCwd).put("status", OPEN.contains(status) ? status : "running")
                        .put("timeoutSec", timeoutSec > 0 ? timeoutSec : DEFAULT_TIMEOUT_SEC).put("threadId", thread).put("wakePermission", wakePermission)
                        .put("promptChars", prompt.length()).put("createdAt", now).put("updatedAt", now).put("lastHeardAt", now).put("startedAtMs", now)
                        .put("turn", turn).put("adopted", true).put("originSource", source).put("sourceSessionId", sourceSession)
                        .put("isolation", ISOLATIONS.contains(answer.optString("isolation")) ? answer.getString("isolation") : isolation.isEmpty() ? "shared" : isolation)
                        .put("canContinue", answer.optBoolean("canContinue"));
                if (!projectId.isEmpty()) row.put("projectId", projectId);
                keepPrompt(row, prompt);
                JSONObject worktree = worktree(answer);
                if (worktree != null) row.put("worktree", worktree);
                next.getJSONObject("tasks").put(ranId, row);
                return null;
            });
            if (TERMINAL.contains(status)) apply(nodeId, answer, "adopt");  // An existing run that has ended (or a very fast first turn).
        } else if (project != null && !projectId.equals(known.optString("projectId"))) {
            // Adopting again from a project files the existing run under it (and its next result wakes the project).
            change(next -> {
                JSONObject mine = next.getJSONObject("tasks").optJSONObject(ranId);
                // Never above what the run already had: adopting again from a fuller turn does not raise it.
                if (mine != null) mine.put("projectId", projectId).put("threadId", thread)
                        .put("wakePermission", least(storedPermission(mine), wakePermission));
                return null;
            });
        }
        JSONObject record = row(ranId);
        JSONObject out = card(record).put("runner", record.optString("runner")).put("cwd", record.optString("cwd"))
                .put("importedMessages", Math.max(0, answer.optInt("importedMessages")));
        if (already) out.put("alreadyAdopted", true);
        for (String key : List.of("contextMessages", "digestedMessages")) if (answer.has(key)) out.put(key, Math.max(0, answer.optInt(key)));
        if (answer.has("contextTruncated")) out.put("contextTruncated", answer.optBoolean("contextTruncated"));
        if (!thread.isEmpty() && !already) out.put("notify", TERMINAL.contains(record.optString("status"))
                ? new JSONObject().put("threadId", thread).put("armed", false).put("reason", "already_finished") : arm(thread, waitTimeout(thread)));
        return out.put("card", card(record));
    }

    /** The machine an adoption goes to: the named one (it must offer {@code delegate.adopt}), else the default, else the first. */
    private JSONObject adoptNode(String requested) throws Exception {
        if (requested != null && !requested.isEmpty()) {
            JSONObject node = remote.configuredNode(requested);
            if (!lists(node, ADOPT)) throw new SecurityException("DELEGATE_NODE_NOT_ENABLED");
            return node;
        }
        String preferred = remote.delegateDefaultNode();
        JSONObject first = null;
        for (JSONObject node : remote.configuredNodes()) {
            if (!lists(node, ADOPT)) continue;
            if (node.getString("id").equals(preferred)) return node;
            if (first == null) first = node;
        }
        if (first == null) throw new IllegalStateException("DELEGATE_NO_NODE");
        return first;
    }

    /** `delegate/status`: the phone's record, refreshed from the machine while the run is open (unless {@code refresh:false}). */
    JSONObject status(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("taskId", "refresh"));
        JSONObject row = requireRow(spec.optString("taskId"));
        JSONObject live = null;
        String refreshError = null;
        if (spec.optBoolean("refresh", true) && OPEN.contains(row.optString("status"))) {
            try {
                live = remote.call(row.getString("nodeId"), STATUS, new JSONObject().put("taskId", row.getString("taskId")));
                heard(row.getString("taskId"), live);
                if (TERMINAL.contains(live.optString("status"))) apply(row.getString("nodeId"), live, "status");
            } catch (Exception unreachable) { refreshError = String.valueOf(unreachable.getMessage()); }
        }
        JSONObject task = withCard(row(row.getString("taskId")));
        JSONObject out = new JSONObject().put("task", task).put("card", card(task)).put("prompt", task.optString("prompt"))
                .put("steers", steers(task));
        if (task.optBoolean("promptTruncated")) out.put("promptTruncated", true);
        if (live != null) out.put("live", new JSONObject().put("status", live.optString("status")).put("elapsedMs", live.optLong("elapsedMs"))
                .put("summary", ProactiveEventSources.clip(live.optString("summary"), MAX_SUMMARY, true))
                .put("outputTail", ProactiveEventSources.clip(live.optString("outputTail"), 1000, true)));
        if (refreshError != null) out.put("refreshError", refreshError);
        return out;
    }

    /**
     * `delegate/list`: the phone's records, newest first ({@link #listed} rows, the chat timeline cards' contract);
     * {@code refresh:true} also asks each machine with open runs.
     */
    JSONObject list(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("nodeId", "status", "limit", "refresh"));
        String nodeFilter = spec.optString("nodeId"), statusFilter = spec.optString("status");
        if (!statusFilter.isEmpty() && !STATES.contains(statusFilter) && !"start_failed".equals(statusFilter))
            throw new IllegalArgumentException("DELEGATE_STATUS_INVALID");
        int limit = Math.max(1, Math.min(100, spec.optInt("limit", 20)));
        JSONArray refreshErrors = new JSONArray();
        if (spec.optBoolean("refresh")) {
            Set<String> open = new LinkedHashSet<>();
            synchronized (this) {
                JSONObject tasks = state.getJSONObject("tasks");
                for (Iterator<String> it = tasks.keys(); it.hasNext(); ) {
                    JSONObject t = tasks.getJSONObject(it.next());
                    if (OPEN.contains(t.optString("status")) && (nodeFilter.isEmpty() || nodeFilter.equals(t.optString("nodeId")))) open.add(t.getString("nodeId"));
                }
            }
            for (String nodeId : open) {
                try {
                    JSONArray rows = remote.call(nodeId, LIST, new JSONObject().put("limit", 50)).optJSONArray("tasks");
                    for (int i = 0; rows != null && i < rows.length(); i++) {
                        JSONObject live = rows.getJSONObject(i);
                        JSONObject mine = row(live.optString("taskId"));
                        if (mine == null || !nodeId.equals(mine.optString("nodeId"))) continue;
                        heard(mine.getString("taskId"), live);
                        if (TERMINAL.contains(live.optString("status"))) apply(nodeId, live, "list");
                    }
                } catch (Exception unreachable) {
                    refreshErrors.put(new JSONObject().put("nodeId", nodeId).put("error", String.valueOf(unreachable.getMessage())));
                }
            }
        }
        List<JSONObject> rows = new ArrayList<>();
        int running = 0;
        Map<String, Integer> indexes = nodeIndexes();
        synchronized (this) {
            JSONObject tasks = state.getJSONObject("tasks");
            for (Iterator<String> it = tasks.keys(); it.hasNext(); ) {
                JSONObject t = tasks.getJSONObject(it.next());
                if (!nodeFilter.isEmpty() && !nodeFilter.equals(t.optString("nodeId"))) continue;
                if (OPEN.contains(t.optString("status"))) running++;
                if (!statusFilter.isEmpty() && !statusFilter.equals(t.optString("status"))) continue;
                rows.add(new JSONObject(t.toString()));
            }
        }
        // Rows are built outside the lock: a tagged row reads the project store, which reads this manager's counts.
        rows.sort(Comparator.<JSONObject>comparingLong(t -> t.optLong("createdAt")).thenComparingLong(t -> t.optLong("seq")).reversed());
        JSONArray page = new JSONArray();
        for (JSONObject row : rows.subList(0, Math.min(limit, rows.size()))) page.put(listed(row, indexes));
        JSONObject out = new JSONObject().put("tasks", page).put("running", running)
                .put("total", rows.size());
        if (refreshErrors.length() > 0) out.put("refreshErrors", refreshErrors);
        return out;
    }

    /** `delegate/cancel`: stop an open run on its machine (SIGTERM, then SIGKILL, to its whole process group). */
    JSONObject cancel(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("taskId"));
        JSONObject row = requireRow(spec.optString("taskId"));
        if (!OPEN.contains(row.optString("status"))) return new JSONObject().put("task", withCard(row)).put("card", card(row)).put("alreadyFinished", true);
        // The owner stopped it: its cancelled result is not news to wake the main single chat with.
        int turn = Math.max(1, row.optInt("turn", 1));
        change(next -> {
            JSONObject mine = next.getJSONObject("tasks").optJSONObject(row.getString("taskId"));
            if (mine != null) mine.put("cancelRequestedTurn", turn);
            return null;
        });
        JSONObject answer = remote.call(row.getString("nodeId"), CANCEL, new JSONObject().put("taskId", row.getString("taskId")));
        heard(row.getString("taskId"), answer);
        if (TERMINAL.contains(answer.optString("status"))) apply(row.getString("nodeId"), answer, "cancel");
        JSONObject task = withCard(row(row.getString("taskId")));
        return new JSONObject().put("task", task).put("card", card(task)).put("alreadyFinished", answer.optBoolean("alreadyFinished"));
    }

    /** A whole number field within bounds, or the fallback when absent. */
    private static int bounded(JSONObject spec, String name, int fallback, int min, int max, String code) {
        if (!spec.has(name)) return fallback;
        Object raw = spec.opt(name);
        if (!(raw instanceof Number n) || n.doubleValue() != n.longValue() || n.longValue() < min || n.longValue() > max)
            throw new IllegalArgumentException(code);
        return n.intValue();
    }

    private static String digest(String text) throws Exception {
        return RemoteNodeBridge.hex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))).substring(0, 32);
    }

    private JSONObject nativeRow(String taskId) throws Exception {
        JSONObject row = requireRow(taskId);
        if (!"native".equals(row.optString("backend"))) throw new IllegalStateException("DELEGATE_NOT_NATIVE");
        return row;
    }

    /**
     * A run whose steps the machine records: a native run (its stream parsed live) or a T3-backed run (the machine
     * mirrors the T3 thread's activity into the same events). A plain CLI run records none ({@code DELEGATE_NOT_NATIVE});
     * any other record (an older one that kept {@code auto}) is asked for, and the machine, which knows, answers.
     */
    private JSONObject streamedRow(String taskId) throws Exception {
        JSONObject row = requireRow(taskId);
        if ("cli".equals(row.optString("backend", "cli"))) throw new IllegalStateException("DELEGATE_NOT_NATIVE");
        return row;
    }

    /**
     * `delegate/send`: the next turn of a finished native run, in the same provider session on the same machine (and
     * worktree). The machine dedupes by turn number; {@code requestId} makes a retried call here return the first
     * answer without a second call (the same ID with a different prompt is refused). A run that is still open refuses
     * ({@code DELEGATE_BUSY}): turns never overlap. The task opens again at turn N+1 and its result wakes as any other.
     */
    JSONObject send(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("taskId", "prompt", "timeoutSec", "requestId", "notifyThreadId", "projectId"));
        JSONObject row = nativeRow(spec.optString("taskId"));
        String taskId = row.getString("taskId"), prompt = spec.optString("prompt");
        if (prompt.trim().isEmpty() || prompt.length() > MAX_PROMPT) throw new IllegalArgumentException("DELEGATE_PROMPT_INVALID");
        String requestId = spec.optString("requestId");
        if (!requestId.isEmpty() && !requestId.matches(REQUEST_PATTERN)) throw new IllegalArgumentException("DELEGATE_REQUEST_INVALID");
        int timeoutSec = bounded(spec, "timeoutSec", 0, 30, 4 * 3600, "DELEGATE_TIMEOUT_INVALID");
        String requestedThread = spec.optString("notifyThreadId"), thread = requestedThread;
        if (!thread.isEmpty() && !thread.matches("[a-f0-9-]{36}")) throw new IllegalArgumentException("DELEGATE_THREAD_INVALID");
        // projectId: a project files the run under it from this turn on (its conversation wakes); null or "" files it back
        // under Single Chat; absent keeps what the record says.
        boolean moveProject = spec.has("projectId");
        JSONObject project = project(spec);
        String projectId = project == null ? "" : project.getString("id");
        if (project != null) thread = project.getString("conversationId");
        String fingerprint = digest(prompt);
        JSONObject sent = row.optJSONObject("sends") == null ? null : row.getJSONObject("sends").optJSONObject(requestId);
        if (!requestId.isEmpty() && sent != null) {
            if (!fingerprint.equals(sent.optString("prompt"))) throw new IllegalStateException("DELEGATE_REQUEST_CONFLICT");
            JSONObject task = withCard(row);
            return card(task).put("duplicate", true).put("sentTurn", sent.optInt("turn"));
        }
        if (OPEN.contains(row.optString("status"))) throw new IllegalStateException("DELEGATE_BUSY");
        if ("start_failed".equals(row.optString("status"))) throw new IllegalStateException("DELEGATE_NOT_STARTED");
        int turn = Math.max(1, row.optInt("turn", 1)) + 1;
        if (turn > MAX_TURNS) throw new IllegalStateException("DELEGATE_TURNS_EXHAUSTED");
        JSONObject input = new JSONObject().put("taskId", taskId).put("prompt", prompt).put("turn", turn);
        if (timeoutSec > 0) input.put("timeoutSec", timeoutSec);
        JSONObject answer = remote.call(row.getString("nodeId"), SEND, input);
        if (!taskId.equals(answer.optString("taskId"))) throw new SecurityException("DELEGATE_ANSWER_MISMATCH");
        // The machine's answer for this turn (or for this turn retried: duplicate). Anything else did not open turn N+1.
        int answered = answer.optInt("turn", 0);
        if (answered != turn) throw new IllegalStateException("DELEGATE_TURN_MISMATCH");
        String status = STATES.contains(answer.optString("status")) ? answer.getString("status") : "running";
        long now = clock.getAsLong();
        String keptThread = moveProject && project == null && liveProject(row) != null ? "" : row.optString("threadId");
        String notify = thread.isEmpty() ? keptThread : thread;
        // Turn N+1 is the sending turn's work: its callback takes that turn's mode (a readOnly turn's steer wakes readOnly).
        String wakePermission = callPermission(requestedThread, notify, project != null);
        change(next -> {
            JSONObject mine = next.getJSONObject("tasks").getJSONObject(taskId);
            // The owner's steer, recorded once per opened turn for the work-order sheet (a retried requestId never got here).
            JSONArray steers = mine.optJSONArray("steers") == null ? new JSONArray() : mine.getJSONArray("steers");
            boolean seen = false;
            for (int i = 0; i < steers.length(); i++) seen |= steers.getJSONObject(i).optInt("turn") == turn;
            if (!seen) {
                steers.put(new JSONObject().put("kind", "steer").put("turn", turn).put("timestampMs", now)
                        .put("text", prompt.length() > MAX_STEER_TEXT ? prompt.substring(0, MAX_STEER_TEXT) : prompt));
                while (steers.length() > MAX_STEERS) steers.remove(0);
                mine.put("steers", steers);
            }
            if (moveProject) {
                if (projectId.isEmpty()) mine.remove("projectId"); else mine.put("projectId", projectId);
                mine.put("threadId", notify);
            }
            if (mine.optInt("turn", 1) < turn) mine.put("wakePermission", wakePermission);
            JSONObject sends = mine.optJSONObject("sends") == null ? new JSONObject() : mine.getJSONObject("sends");
            if (!requestId.isEmpty()) {
                sends.put(requestId, new JSONObject().put("turn", turn).put("prompt", fingerprint).put("at", now));
                while (sends.length() > MAX_SEND_RECORDS) {  // Oldest first out.
                    String oldest = null;
                    for (Iterator<String> it = sends.keys(); it.hasNext(); ) {
                        String key = it.next();
                        if (oldest == null || sends.getJSONObject(key).optLong("at") < sends.getJSONObject(oldest).optLong("at")) oldest = key;
                    }
                    sends.remove(oldest);
                }
                mine.put("sends", sends);
            }
            // A result of this turn may already have arrived (a fast turn): then the record is not reopened.
            if (mine.optInt("turn", 1) >= turn) return null;
            mine.put("turn", turn).put("status", "queued".equals(status) ? "queued" : "running").put("summary", "")
                    .put("startedAtMs", now).put("updatedAt", now).put("lastHeardAt", now).put("threadId", notify)
                    .put("promptChars", prompt.length()).put("canContinue", false);
            if (timeoutSec > 0) mine.put("timeoutSec", timeoutSec);
            for (String stale : List.of("finishedAt", "finishedAtMs", "elapsedMs", "exitCode", "timedOut", "resultVia", "notified", "notice",
                    "lastProgress", "resultEventId", "cancelRequestedTurn"))
                mine.remove(stale);
            JSONObject worktree = worktree(answer);
            if (worktree != null) mine.put("worktree", worktree);
            return null;
        });
        JSONObject task = withCard(row(taskId));
        JSONObject out = card(task).put("duplicate", answer.optBoolean("duplicate"));
        if (!notify.isEmpty()) out.put("notify", TERMINAL.contains(task.optString("status"))
                ? new JSONObject().put("threadId", notify).put("armed", false).put("reason", "already_finished") : arm(notify, waitTimeout(notify)));
        return out;
    }

    /**
     * `delegate/events`: a native or T3-backed run's structured progress after {@code afterSeq} (text, tool calls, status, errors, and
     * each turn's {@code done}), waiting up to {@code waitMs} for the first new one. A {@code done} of the current turn
     * closes the phone's record at once (same rules as the result event). {@code cursorReset} says the cursor was past
     * the machine's newest event (a restored phone, a reused ID): read again from 0.
     */
    JSONObject events(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("taskId", "afterSeq", "waitMs", "limit"));
        JSONObject row = streamedRow(spec.optString("taskId"));
        String taskId = row.getString("taskId"), nodeId = row.getString("nodeId");
        int after = bounded(spec, "afterSeq", 0, 0, 1_000_000_000, "DELEGATE_FIELD_INVALID");
        int waitMs = bounded(spec, "waitMs", 0, 0, MAX_EVENTS_WAIT_MS, "DELEGATE_FIELD_INVALID");
        int limit = bounded(spec, "limit", 100, 1, 200, "DELEGATE_FIELD_INVALID");
        JSONObject input = new JSONObject().put("taskId", taskId).put("afterSeq", after).put("limit", limit);
        if (waitMs > 0 && OPEN.contains(row.optString("status"))) input.put("waitMs", waitMs);  // A finished run never waits.
        JSONObject answer = remote.call(nodeId, EVENTS, input);
        if (!taskId.equals(answer.optString("taskId"))) throw new SecurityException("DELEGATE_ANSWER_MISMATCH");
        JSONArray source = answer.optJSONArray("events"), events = new JSONArray();
        String progress = "";
        long lastSeq = Math.max(0, answer.optLong("lastSeq")), nextSeq = Math.max(after, answer.optLong("nextSeq", after));
        JSONObject done = null;
        for (int i = 0; source != null && i < source.length(); i++) {
            JSONObject event = source.optJSONObject(i);
            if (event == null || event.optLong("seq") <= after) continue;  // Never hand back what the cursor already covers.
            String kind = event.optString("kind");
            JSONObject data = event.optJSONObject("data") == null ? new JSONObject() : event.getJSONObject("data");
            events.put(new JSONObject().put("seq", event.optLong("seq")).put("turn", event.optInt("turn", 1)).put("kind", kind).put("data", data)
                    .put("at", event.optLong("at", event.optLong("createdAt"))));
            String line = eventLine(kind, data);
            if (!line.isEmpty()) progress = line;
            if ("done".equals(kind) && TERMINAL.contains(data.optString("status"))) done = new JSONObject(data.toString()).put("taskId", taskId)
                    .put("turn", data.optInt("turn", event.optInt("turn", 1)));
        }
        events = withSteers(taskId, row, events, after, nextSeq);
        String live = answer.optString("status");
        JSONObject seen = new JSONObject().put("lastEventSeq", nextSeq).put("lastProgress", progress).put("turn", answer.optInt("turn", row.optInt("turn", 1)));
        if (OPEN.contains(live)) seen.put("status", live);
        heard(taskId, seen);
        if (done != null) apply(nodeId, done.put("lastEventSeq", nextSeq), "events");
        JSONObject task = withCard(row(taskId));
        JSONObject out = new JSONObject().put("taskId", taskId).put("nodeId", nodeId).put("status", task.optString("status"))
                .put("turn", answer.optInt("turn", task.optInt("turn", 1))).put("events", events).put("nextSeq", nextSeq).put("lastSeq", lastSeq)
                .put("done", answer.optBoolean("done")).put("card", card(task)).put("prompt", task.optString("prompt"))
                .put("steers", steers(task));
        if (task.optBoolean("promptTruncated")) out.put("promptTruncated", true);
        if (!progress.isEmpty()) out.put("progress", progress);
        if (after > lastSeq && events.length() == 0) out.put("cursorReset", true);
        return out;
    }

    /** A record's steers as the sheet reads them: {@code {kind: "steer", turn, text, timestampMs}}, oldest first. */
    static JSONArray steers(JSONObject row) throws Exception {
        JSONArray out = new JSONArray(), stored = row.optJSONArray("steers");
        for (int i = 0; stored != null && i < stored.length(); i++) {
            JSONObject steer = stored.optJSONObject(i);
            if (steer == null) continue;
            out.put(new JSONObject().put("kind", "steer").put("turn", steer.optInt("turn")).put("text", steer.optString("text"))
                    .put("timestampMs", steer.optLong("timestampMs")));
        }
        return out;
    }

    /**
     * The machine's events with the owner's steers placed in the stream: each steer sits right before the first event of
     * the turn it opened ({@code kind: "steer"}, {@code data: {text, timestampMs}}, {@code local: true}, and that event's
     * {@code seq}), so a cursor that passed it never sees it again. The first event of a steer's turn is remembered the
     * first time a read returns one. A read from the start also lists steers whose turn has produced nothing yet, last.
     */
    private JSONArray withSteers(String taskId, JSONObject row, JSONArray events, long after, long nextSeq) throws Exception {
        JSONArray stored = row.optJSONArray("steers");
        if (stored == null || stored.length() == 0) return events;
        Map<Integer, Long> learned = new HashMap<>();
        for (int i = 0; i < stored.length(); i++) {
            JSONObject steer = stored.getJSONObject(i);
            if (steer.optLong("anchorSeq") > 0) continue;
            for (int j = 0; j < events.length(); j++) {
                JSONObject event = events.getJSONObject(j);
                if (event.optInt("turn") == steer.optInt("turn")) { learned.put(steer.optInt("turn"), event.optLong("seq")); break; }
            }
        }
        if (!learned.isEmpty()) change(next -> {
            JSONObject mine = next.getJSONObject("tasks").optJSONObject(taskId);
            JSONArray kept = mine == null ? null : mine.optJSONArray("steers");
            for (int i = 0; kept != null && i < kept.length(); i++) {
                JSONObject steer = kept.getJSONObject(i);
                Long anchor = learned.get(steer.optInt("turn"));
                if (anchor != null && steer.optLong("anchorSeq") <= 0) steer.put("anchorSeq", anchor);
            }
            return null;
        });
        JSONArray out = new JSONArray(), pending = new JSONArray();
        for (int j = 0; j < events.length(); j++) {
            JSONObject event = events.getJSONObject(j);
            for (int i = 0; i < stored.length(); i++) {
                JSONObject steer = stored.getJSONObject(i);
                long anchor = steer.optLong("anchorSeq") > 0 ? steer.optLong("anchorSeq") : learned.getOrDefault(steer.optInt("turn"), 0L);
                if (anchor == event.optLong("seq")) out.put(steerEvent(steer, anchor));
            }
            out.put(event);
        }
        if (after == 0) for (int i = 0; i < stored.length(); i++) {
            JSONObject steer = stored.getJSONObject(i);
            if (steer.optLong("anchorSeq") <= 0 && !learned.containsKey(steer.optInt("turn"))) pending.put(steerEvent(steer, nextSeq));
        }
        for (int i = 0; i < pending.length(); i++) out.put(pending.get(i));
        return out;
    }

    private static JSONObject steerEvent(JSONObject steer, long seq) throws Exception {
        return new JSONObject().put("seq", seq).put("turn", steer.optInt("turn")).put("kind", "steer").put("local", true)
                .put("data", new JSONObject().put("text", steer.optString("text")).put("timestampMs", steer.optLong("timestampMs")))
                .put("at", steer.optLong("timestampMs"));
    }

    /** One event as a progress line for the card (the bridge's own wording, clipped): tool calls, statuses, errors. */
    static String eventLine(String kind, JSONObject data) {
        return switch (kind) {
            case "tool_call" -> progressOf((data.optString("name", "tool") + " " + toolDetail(data.opt("input"))).trim());
            case "status" -> Set.of("", "init", "running").contains(data.optString("phase")) ? "" : progressOf(data.optString("phase"));
            case "error" -> progressOf(data.optString("code", "error") + ": " + data.optString("message"));
            case "text_delta" -> {
                String text = data.optString("text").replaceAll("\\s+", " ").trim();
                yield progressOf(text.length() > MAX_PROGRESS ? "…" + text.substring(text.length() - MAX_PROGRESS + 1) : text);
            }
            default -> "";
        };
    }

    private static String toolDetail(Object input) {
        String text = input instanceof String plain ? plain : input == null ? "" : input.toString();
        try {
            JSONObject parsed = new JSONObject(text);
            for (String key : List.of("command", "cmd", "file_path", "path", "pattern", "query", "url", "description", "title"))
                if (!parsed.optString(key).isEmpty()) return parsed.optString(key);
        } catch (Exception notAnObject) { /* A command line or a preview cut mid-JSON: shown as it is. */ }
        return text.startsWith("\"") && text.endsWith("\"") && text.length() > 1 ? text.substring(1, text.length() - 1) : text;
    }

    /** `delegate/cleanup`: remove a finished native run's worktree now (even with uncommitted work); {@code deleteBranch} too. */
    JSONObject cleanup(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("taskId", "deleteBranch"));
        JSONObject row = nativeRow(spec.optString("taskId"));
        if (spec.has("deleteBranch") && !(spec.opt("deleteBranch") instanceof Boolean)) throw new IllegalArgumentException("DELEGATE_FIELD_INVALID");
        if (OPEN.contains(row.optString("status"))) throw new IllegalStateException("DELEGATE_BUSY");
        if (row.has("isolation") && !"worktree".equals(row.optString("isolation"))) throw new IllegalStateException("DELEGATE_NO_WORKTREE");
        String taskId = row.getString("taskId");
        JSONObject input = new JSONObject().put("taskId", taskId);
        if (spec.optBoolean("deleteBranch")) input.put("deleteBranch", true);
        JSONObject answer = remote.call(row.getString("nodeId"), CLEANUP, input);
        if (!taskId.equals(answer.optString("taskId"))) throw new SecurityException("DELEGATE_ANSWER_MISMATCH");
        // The bridge answers the task's view with {cleanup: {worktree, branchDeleted, branchKept?}}; its worktree.state is final.
        JSONObject outcome = answer.optJSONObject("cleanup") != null ? answer.getJSONObject("cleanup") : answer;
        JSONObject viewed = worktree(answer);
        String removed = outcome.opt("worktree") instanceof String text ? text : "";
        String state = viewed != null && viewed.has("state") ? viewed.getString("state") : removed;
        boolean branchDeleted = outcome.optBoolean("branchDeleted");
        String branchKept = outcome.optString("branchKept").matches("[A-Z_]{1,32}") ? outcome.optString("branchKept") : "";
        long now = clock.getAsLong();
        change(next -> {
            JSONObject mine = next.getJSONObject("tasks").getJSONObject(taskId);
            JSONObject worktree = mine.optJSONObject("worktree") == null ? new JSONObject() : mine.getJSONObject("worktree");
            if (state.matches(WORKTREE_STATE_PATTERN)) worktree.put("state", state);
            if (branchDeleted) worktree.put("branchDeleted", true);
            mine.put("worktree", worktree).put("updatedAt", now).put("lastHeardAt", now);
            // Without its worktree (and branch) the conversation cannot go on where it was.
            if ("deleted".equals(state) || branchDeleted) mine.put("canContinue", false);
            return null;
        });
        JSONObject task = withCard(row(taskId));
        JSONObject out = new JSONObject().put("taskId", taskId).put("worktree", state).put("branchDeleted", branchDeleted).put("card", card(task));
        if (!branchKept.isEmpty()) out.put("branchKept", branchKept);
        return out;
    }

    /**
     * `delegate/capabilities`: what each machine can run now, asked of every machine that offers `capabilities.list`
     * (or {@code nodeId} alone) at the same time, each answer kept {@link #CAPABILITIES_TTL_MS} ({@code refresh:true}
     * asks again, {@code probe:true} also runs the machines' sign-in checks). The answer lists every provider of every
     * machine with its health ({@code available}, and for a degraded one {@code status} auth_expired | rate_limited |
     * unavailable with a short reason and when it lapses), and {@code recommended}: the first available provider on the
     * default machine first, so Single Chat can pick a machine and model without configuration. A machine that is away
     * keeps its last answer marked {@code stale}.
     */
    JSONObject capabilities(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("nodeId", "refresh", "probe"));
        for (String flag : List.of("refresh", "probe"))
            if (spec.has(flag) && !(spec.opt(flag) instanceof Boolean)) throw new IllegalArgumentException("DELEGATE_FIELD_INVALID");
        boolean refresh = spec.optBoolean("refresh") || spec.optBoolean("probe"), probe = spec.optBoolean("probe");
        String requested = spec.optString("nodeId"), preferred = remote.delegateDefaultNode();
        List<JSONObject> targets = new ArrayList<>();
        if (!requested.isEmpty()) {
            JSONObject node = remote.configuredNode(requested);
            if (!lists(node, START) && !lists(node, CAPABILITIES)) throw new SecurityException("DELEGATE_NODE_NOT_ENABLED");
            targets.add(node);
        } else for (JSONObject node : remote.configuredNodes()) if (lists(node, START)) targets.add(node);
        // The default machine first, so the recommendation prefers it.
        targets.sort(Comparator.comparingInt(node -> node.optString("id").equals(preferred) ? 0 : 1));
        long now = clock.getAsLong();
        Map<String, CompletableFuture<JSONObject>> asked = new java.util.LinkedHashMap<>();
        for (JSONObject node : targets) {
            String id = node.getString("id");
            JSONObject cached;
            synchronized (capabilityCache) { cached = capabilityCache.get(id); }
            if (!lists(node, CAPABILITIES)) asked.put(id, CompletableFuture.completedFuture(null));
            else if (!refresh && cached != null && now - cached.optLong("fetchedAt") < CAPABILITIES_TTL_MS)
                asked.put(id, CompletableFuture.completedFuture(new JSONObject(cached.toString()).put("cached", true)));
            else {
                JSONObject input = probe ? new JSONObject().put("probe", true) : new JSONObject();
                asked.put(id, CompletableFuture.supplyAsync(() -> {
                    try { return new JSONObject().put("answer", remote.call(id, CAPABILITIES, input)); }
                    catch (Exception unreachable) {
                        try { return new JSONObject().put("error", String.valueOf(unreachable.getMessage())); }
                        catch (Exception impossible) { return null; }
                    }
                }, PROBES));
            }
        }
        JSONArray nodes = new JSONArray(), providers = new JSONArray(), degraded = new JSONArray();
        JSONObject recommended = null;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CAPABILITIES_WAIT_MS);
        for (JSONObject node : targets) {
            String id = node.getString("id"), label = node.optString("label", id);
            JSONObject row = new JSONObject().put("nodeId", id).put("nodeLabel", label).put("default", id.equals(preferred));
            JSONObject result;
            try { result = asked.get(id).get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS); }
            catch (java.util.concurrent.TimeoutException slow) { result = new JSONObject().put("error", "REMOTE_CALL_TIMEOUT"); }
            JSONObject entry;
            if (result == null) {
                nodes.put(row.put("supported", false).put("reachable", true).put("reason", "capabilities.list not enabled on this machine"));
                continue;
            } else if (result.has("answer")) {
                entry = nodeCapabilities(result.getJSONObject("answer"));
                entry.put("fetchedAt", now);
                synchronized (capabilityCache) { capabilityCache.put(id, new JSONObject(entry.toString())); }
                row.put("reachable", true);
            } else if (result.optBoolean("cached")) {
                entry = result;
                row.put("reachable", true).put("cached", true);
            } else {
                JSONObject stale;
                synchronized (capabilityCache) { stale = capabilityCache.get(id); }
                row.put("reachable", false).put("error", result.optString("error"));
                if (stale == null) { nodes.put(row.put("supported", true)); continue; }
                entry = new JSONObject(stale.toString());
                row.put("stale", true);
            }
            row.put("supported", true).put("fetchedAt", entry.optLong("fetchedAt")).put("isolation", entry.getJSONArray("isolation"))
                    .put("multiTurn", entry.optBoolean("multiTurn")).put("events", entry.optBoolean("events"))
                    .put("backends", entry.getJSONArray("backends")).put("running", entry.optInt("running")).put("maxRunning", entry.optInt("maxRunning"));
            JSONArray list = entry.getJSONArray("providers");
            for (int i = 0; i < list.length(); i++) {
                JSONObject provider = new JSONObject(list.getJSONObject(i).toString()).put("nodeId", id).put("nodeLabel", label);
                // A machine that is away cannot run anything now, whatever it said last.
                if (row.optBoolean("stale")) provider.put("available", false).put("stale", true);
                providers.put(provider);
                if (!provider.optBoolean("available")) degraded.put(new JSONObject().put("nodeId", id).put("provider", provider.getString("provider"))
                        .put("status", row.optBoolean("stale") ? "unreachable" : provider.getString("status")).put("reason", row.optBoolean("stale")
                                ? "the machine did not answer" : provider.optString("reason")));
                else if (recommended == null && !"auto".equals(provider.getString("provider")))
                    recommended = new JSONObject().put("nodeId", id).put("provider", provider.getString("provider"))
                            .put("model", provider.optString("defaultModel")).put("backend", contains(provider.getJSONArray("backends"), "native")
                                    ? "native" : provider.getJSONArray("backends").optString(0, "auto"));
            }
            nodes.put(row);
        }
        JSONObject out = new JSONObject().put("schema", "haipro.delegate-capabilities/1").put("nodes", nodes).put("providers", providers)
                .put("degraded", degraded).put("defaultNode", preferred == null ? "" : preferred);
        out.put("recommended", recommended == null ? JSONObject.NULL : recommended);
        return out;
    }

    /** One machine's `capabilities.list`, kept to the fields and shapes the phone knows (untrusted input otherwise). */
    static JSONObject nodeCapabilities(JSONObject answer) throws Exception {
        JSONArray providers = new JSONArray(), source = answer.optJSONArray("providers");
        for (int i = 0; source != null && i < source.length() && i < 16; i++) {
            JSONObject p = source.optJSONObject(i);
            if (p == null) continue;
            String family = provider(p.optString("provider"));
            if (family == null) continue;
            String status = HEALTH.contains(p.optString("status")) ? p.getString("status") : "unavailable";
            JSONObject row = new JSONObject().put("provider", family).put("status", status).put("available", "ready".equals(status))
                    .put("defaultModel", p.optString("defaultModel").matches(MODEL_PATTERN) ? p.getString("defaultModel") : "")
                    .put("models", strings(p.optJSONArray("models"), MODEL_PATTERN, 20))
                    .put("efforts", strings(p.optJSONArray("efforts"), "low|medium|high|max", 4))
                    .put("backends", strings(p.optJSONArray("backends"), "t3|cli|native", 3));
            if (!"ready".equals(status)) {
                row.put("reason", ProactiveEventSources.clip(p.optString("reason"), 200, false));
                if (p.optLong("until") > 0) row.put("until", p.optLong("until"));
            }
            JSONArray runners = p.optJSONArray("runners");
            boolean resumable = false;
            for (int j = 0; runners != null && j < runners.length(); j++) {
                JSONObject r = runners.optJSONObject(j);
                resumable |= r != null && r.optBoolean("binary") && r.optBoolean("resume");
            }
            providers.put(row.put("multiTurn", resumable));
        }
        return new JSONObject().put("providers", providers).put("isolation", strings(answer.optJSONArray("isolation"), "shared|worktree", 2))
                .put("backends", strings(answer.optJSONArray("backends"), "t3|cli|native", 3)).put("multiTurn", answer.optBoolean("multiTurn"))
                .put("events", answer.optBoolean("events")).put("running", Math.max(0, answer.optInt("running")))
                .put("maxRunning", Math.max(0, answer.optInt("maxRunning")));
    }

    private static boolean contains(JSONArray values, String wanted) {
        for (int i = 0; values != null && i < values.length(); i++) if (wanted.equals(values.optString(i))) return true;
        return false;
    }

    private static JSONArray strings(JSONArray source, String pattern, int max) {
        JSONArray out = new JSONArray();
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; source != null && i < source.length() && seen.size() < max; i++) {
            String value = source.optString(i);
            if (value.matches(pattern) && seen.add(value)) out.put(value);
        }
        return out;
    }

    // ---------------------------------------------------------------- results

    /**
     * Event hook for accepted connector events: a `delegate.result` from the machine that runs the task closes the
     * phone's record once and wakes the requesting conversation. Must not throw (it runs on the ingesting thread).
     */
    void onRemoteEvent(String nodeId, JSONObject event) {
        if (!RESULT_TOPIC.equals(event.optString("topic"))) return;
        try {
            JSONObject data = event.optJSONObject("data");
            if (data == null) return;
            apply(nodeId, data, "event", event.optString("eventId"));
        } catch (Exception failed) {
            System.err.println("HaiPro delegate result: " + failed.getMessage());
        }
    }

    /** Last contact with the machine about a task, and its live summary; never changes the status. */
    private void heard(String taskId, JSONObject live) throws Exception {
        long now = clock.getAsLong();
        change(next -> {
            JSONObject row = next.getJSONObject("tasks").optJSONObject(taskId);
            if (row == null) return null;
            row.put("lastHeardAt", now);
            if (!OPEN.contains(row.optString("status"))) return null;
            if (live.has("summary")) row.put("summary", ProactiveEventSources.clip(live.optString("summary"), MAX_SUMMARY, true));
            // Waiting for a slot and working are both open; the machine says which one it is now.
            if (OPEN.contains(live.optString("status"))) row.put("status", live.getString("status"));
            if (live.optString("remoteThreadId").matches(REMOTE_THREAD_PATTERN)) row.put("remoteThreadId", live.getString("remoteThreadId"));
            // A native turn's latest step ("Bash pytest -q", the reply so far): shown on the card while it runs.
            String progress = progressOf(live.opt("lastProgress"));
            if (!progress.isEmpty() && live.optInt("turn", row.optInt("turn", 1)) >= row.optInt("turn", 1)) row.put("lastProgress", progress);
            if (live.optLong("lastEventSeq") > row.optLong("lastEventSeq")) row.put("lastEventSeq", live.optLong("lastEventSeq"));
            return null;
        });
    }

    /** One line of progress out of a machine's {@code lastProgress} ({@code {kind, text}} or a plain string); "" otherwise. */
    static String progressOf(Object raw) {
        String text = raw instanceof JSONObject object ? object.optString("text") : raw instanceof String plain ? plain : "";
        return ProactiveEventSources.clip(text.replaceAll("[\\u0000-\\u001f\\u007f]+", " ").trim(), MAX_PROGRESS, false);
    }

    /** The worktree a machine reports ({@code worktree: {branch, state}} or the result's flat fields); null without one. */
    static JSONObject worktree(JSONObject data) throws Exception {
        JSONObject nested = data.optJSONObject("worktree");
        String branch = nested != null ? nested.optString("branch") : data.optString("worktreeBranch");
        String state = nested != null ? nested.optString("state") : data.optString("worktreeState");
        if (branch.isEmpty() && state.isEmpty()) return null;
        JSONObject out = new JSONObject();
        if (branch.matches(REF_PATTERN)) out.put("branch", branch);
        if (state.matches(WORKTREE_STATE_PATTERN)) out.put("state", state);
        return out.length() == 0 ? null : out;
    }

    /**
     * Apply a terminal state reported by the machine (event, status, list or cancel answer). Returns the
     * published notification, or null when the task is unknown, belongs to another machine, or already ended.
     */
    JSONObject apply(String nodeId, JSONObject data, String via) throws Exception { return apply(nodeId, data, via, ""); }

    /**
     * The result event ID of one closed turn, exactly as the bridge names it: {@code dlg-<id>-<status>} for the first
     * turn, {@code dlg-<id>-t<n>-<status>} for later ones. The main single chat is woken at most once per ID.
     */
    static String resultEventId(String taskId, int turn, String status) {
        return turn > 1 ? "dlg-" + taskId + "-t" + turn + "-" + status : "dlg-" + taskId + "-" + status;
    }

    JSONObject apply(String nodeId, JSONObject data, String via, String eventId) throws Exception {
        String taskId = data.optString("taskId"), status = data.optString("status");
        if (!TERMINAL.contains(status)) return null;
        long now = clock.getAsLong();
        Object rawTurn = data.opt("turn");
        int reported = rawTurn instanceof Number n && n.intValue() == n.doubleValue() ? n.intValue() : 1;
        if (reported < 1 || reported > MAX_TURNS) return null;
        JSONObject closed = change(next -> {
            JSONObject row = next.getJSONObject("tasks").optJSONObject(taskId);
            // Only the machine that runs the task may close it, and only once per turn.
            if (row == null || !nodeId.equals(row.optString("nodeId"))) return null;
            int turn = Math.max(1, row.optInt("turn", 1));
            // A late result of an earlier turn never closes a newer one (it is stale once delegate/send moved on).
            if (reported < turn) return null;
            if (reported == turn && !OPEN.contains(row.optString("status"))) return null;
            // A result of a turn the phone has not recorded yet: delegate/send's answer is still on its way back, and the
            // turn already ended; take the turn from the machine so that answer does not reopen it afterwards.
            if (reported > turn) row.put("turn", reported);
            String id = resultEventId(taskId, reported, status);
            if (!eventId.isEmpty() && !eventId.equals(id)) return null;  // An event that names another turn or state than its data.
            row.put("resultEventId", id);
            if (data.has("canContinue")) row.put("canContinue", data.optBoolean("canContinue"));
            if (data.optLong("lastEventSeq") > row.optLong("lastEventSeq")) row.put("lastEventSeq", data.optLong("lastEventSeq"));
            JSONObject worktree = worktree(data);
            if (worktree != null) row.put("worktree", worktree);
            row.remove("lastProgress");
            if (data.optString("remoteThreadId").matches(REMOTE_THREAD_PATTERN)) row.put("remoteThreadId", data.getString("remoteThreadId"));
            row.put("finishedAtMs", now);
            row.put("status", status).put("summary", ProactiveEventSources.clip(data.optString("summary"), MAX_SUMMARY, true))
                    .put("elapsedMs", Math.max(0, data.optLong("elapsedMs"))).put("finishedAt", now).put("updatedAt", now)
                    .put("lastHeardAt", now).put("resultVia", via);
            if (data.has("exitCode") && !data.isNull("exitCode")) row.put("exitCode", data.optInt("exitCode"));
            if (data.optBoolean("timedOut")) row.put("timedOut", true);
            return new JSONObject(row.toString());
        });
        if (closed == null) return null;
        // A project's run: its outcome becomes the project's latest summary (once per closed turn, like the wake).
        ProjectSupervisorStore store = projects;
        if (store != null && !closed.optString("projectId").isEmpty()) {
            String summary = closed.optString("summary");
            store.recordResult(closed.getString("projectId"), summary.isEmpty() ? notice(closed) : notice(closed) + "\n" + summary);
        }
        return deliver(taskId);
    }

    /**
     * Publish one closed task's outcome on `remote_delegate`. For a task with a conversation to wake, a live wait is
     * made sure of first; when the event still reached nobody (two results in one pull consumed the one-shot wait),
     * {@link #tick} delivers it again later, so every result reaches Single Chat once.
     */
    private JSONObject deliver(String taskId) throws Exception {
        JSONObject closed = row(taskId);
        String thread = closed.optString("threadId"), status = closed.optString("status"), notice = notice(closed);
        long now = clock.getAsLong();
        if (!thread.isEmpty()) arm(thread, waitTimeout(thread));
        JSONObject published;
        try {
            published = publisher == null ? new JSONObject().put("skipped", true).put("reason", "no_publisher")
                    : publisher.publish(ProactiveEventSources.REMOTE_DELEGATE, card(closed).put("notice", notice)
                    .put("elapsedMs", closed.optLong("elapsedMs")).put("runner", closed.optString("runner")).put("threadId", thread)
                    .put("finishedAt", closed.optLong("finishedAt")));
        } catch (Exception unavailable) {
            published = new JSONObject().put("error", String.valueOf(unavailable.getMessage()));
        }
        JSONObject delivered = published;
        change(next -> {
            JSONObject row = next.getJSONObject("tasks").optJSONObject(taskId);
            if (row == null) return null;
            JSONObject before = row.optJSONObject("notified");
            int attempts = (before == null ? 0 : before.optInt("attempts")) + 1;
            boolean reached = delivered.optInt("deliveries") > 0 || delivered.optBoolean("duplicate");
            row.put("notice", notice).put("notified", new JSONObject().put("at", now).put("attempts", attempts)
                    .put("deliveries", delivered.optInt("deliveries")).put("reached", reached).put("error", delivered.optString("error")));
            return null;
        });
        JSONObject out = new JSONObject().put("taskId", taskId).put("status", status).put("notice", notice).put("event", published);
        JSONObject main = wakeMain(taskId);
        if (main != null) out.put("mainWake", main);
        return out;
    }

    /**
     * Reactive wakeup: deliver one closed turn to the main single chat, once per result event ID. Skipped when the task
     * already wakes the main chat itself (its {@code notifyThreadId}), when the owner stopped it from the phone, and when
     * no main chat or hub is known. A delivery that reached no conversation is tried again by {@link #tick}. Returns
     * the attempt, or null when nothing was due.
     */
    JSONObject wakeMain(String taskId) throws Exception {
        MainWaker waker = mainWaker;
        JSONObject row = row(taskId);
        if (waker == null || row == null || !TERMINAL.contains(row.optString("status"))) return null;
        int turn = Math.max(1, row.optInt("turn", 1));
        String status = row.optString("status"), eventId = row.optString("resultEventId", resultEventId(taskId, turn, status));
        JSONObject before = row.optJSONObject("mainWake");
        if (before != null && eventId.equals(before.optString("eventId")) && (before.optBoolean("reached") || before.has("skipped"))) return null;
        String main = mainThread == null ? null : mainThread.get();
        String skip = null;
        if ("cancelled".equals(status) && row.optInt("cancelRequestedTurn") == turn) skip = "stopped_by_owner";
        else if (main != null && !main.isEmpty() && main.equals(row.optString("threadId"))) skip = "thread_wakes_itself";
        // Reactive wakeup routing: a project's run wakes the project's conversation (its notify wait), not Single Chat.
        else if (liveProject(row) != null) skip = "project_conversation";
        else if (main == null || main.isEmpty()) skip = "no_main_thread";
        long now = clock.getAsLong();
        JSONObject attempt;
        if (skip != null) attempt = new JSONObject().put("eventId", eventId).put("skipped", skip).put("at", now);
        else {
            JSONObject answer;
            try { answer = waker.wake(mainEvent(row, eventId)); }
            catch (Exception unavailable) { answer = new JSONObject().put("action", "recorded").put("undelivered", "error:" + unavailable.getMessage()); }
            String action = answer.optString("action"), undelivered = answer.optString("undelivered");
            boolean reached = Set.of("wake", "inject").contains(action);
            int attempts = (before != null && eventId.equals(before.optString("eventId")) ? before.optInt("attempts") : 0) + 1;
            attempt = new JSONObject().put("eventId", eventId).put("at", now).put("attempts", attempts).put("reached", reached).put("action", action);
            if (!undelivered.isEmpty()) attempt.put("undelivered", undelivered);
            if (!answer.optString("downgraded").isEmpty()) attempt.put("downgraded", answer.optString("downgraded"));
            // The owner's own choice (hub or task source switched off, quiet hours that only record) is final, never retried;
            // only a delivery that could not happen (no target yet, bus or hub away, an error) is tried again by tick().
            if (!reached && (undelivered.isEmpty() || Set.of("hub_disabled", "source_disabled").contains(undelivered)))
                attempt.put("skipped", undelivered.isEmpty() ? answer.optString("downgraded", "recorded") : undelivered);
        }
        JSONObject recorded = attempt;
        change(next -> {
            JSONObject mine = next.getJSONObject("tasks").optJSONObject(taskId);
            if (mine != null) mine.put("mainWake", recorded);
            return null;
        });
        return attempt;
    }

    /** The structured completion event for the main single chat: conclusion first, then who, which turn, what next. */
    static JSONObject mainEvent(JSONObject row, String eventId) throws Exception {
        int turn = Math.max(1, row.optInt("turn", 1));
        String status = row.optString("status"), title = row.optString("title");
        String headline = notice(row) + (turn > 1 ? " (turn " + turn + ")" : "");
        JSONObject metadata = new JSONObject().put("taskId", row.optString("taskId")).put("nodeId", row.optString("nodeId"))
                .put("status", status).put("turn", turn).put("eventId", eventId).put("elapsedMs", Math.max(0, row.optLong("elapsedMs")))
                .put("canContinue", "native".equals(row.optString("backend")) && row.optBoolean("canContinue"));
        JSONObject card = card(row);
        if (!card.optString("provider").isEmpty()) metadata.put("provider", card.optString("provider"));
        if (!row.optString("model").isEmpty()) metadata.put("model", row.optString("model"));
        if (!row.optString("backend").isEmpty()) metadata.put("backend", row.optString("backend"));
        JSONObject worktree = row.optJSONObject("worktree");
        if (worktree != null && !worktree.optString("branch").isEmpty()) metadata.put("worktreeBranch", worktree.optString("branch"));
        if (worktree != null && !worktree.optString("state").isEmpty()) metadata.put("worktreeState", worktree.optString("state"));
        String summary = row.optString("summary");
        return new JSONObject().put("source", "task").put("category", "delegate_result").put("sender", row.optString("nodeLabel", row.optString("nodeId")))
                .put("channel", row.optString("taskId")).put("title", ProactiveEventSources.clip(headline, AmbientEventHub.MAX_TITLE, false))
                .put("summary", ProactiveEventSources.clip(summary.isEmpty() ? title + ": " + status : summary, AmbientEventHub.MAX_SUMMARY, true))
                .put("priority", "failed".equals(status) ? "high" : "normal").put("dedupeKey", eventId)
                .put("timestamp", row.optLong("finishedAt", row.optLong("finishedAtMs"))).put("metadata", metadata);
    }

    /**
     * Poll-timer step: keep a wait armed for every conversation with open runs, and deliver again any result that
     * reached nobody yet (at most {@link #MAX_DELIVERY_ATTEMPTS} times, within a day of the result).
     */
    void tick() {
        try {
            long now = clock.getAsLong();
            Set<String> waiting = new LinkedHashSet<>();
            List<String> undelivered = new ArrayList<>(), mainRetry = new ArrayList<>();
            synchronized (this) {
                JSONObject tasks = state.getJSONObject("tasks");
                for (Iterator<String> it = tasks.keys(); it.hasNext(); ) {
                    JSONObject t = tasks.getJSONObject(it.next());
                    String thread = t.optString("threadId");
                    if (thread.isEmpty()) continue;
                    if (OPEN.contains(t.optString("status"))) waiting.add(thread);
                    JSONObject notified = t.optJSONObject("notified");
                    if (TERMINAL.contains(t.optString("status")) && notified != null && !notified.optBoolean("reached")
                            && notified.optInt("attempts") < MAX_DELIVERY_ATTEMPTS && now - t.optLong("finishedAt") < 86_400_000L)
                        undelivered.add(t.getString("taskId"));
                }
                for (Iterator<String> it = tasks.keys(); it.hasNext(); ) {
                    JSONObject t = tasks.getJSONObject(it.next());
                    JSONObject main = t.optJSONObject("mainWake");
                    if (TERMINAL.contains(t.optString("status")) && main != null && !main.optBoolean("reached") && !main.has("skipped")
                            && main.optInt("attempts") < MAX_DELIVERY_ATTEMPTS && now - t.optLong("finishedAt") < 86_400_000L
                            && !undelivered.contains(t.getString("taskId")))
                        mainRetry.add(t.getString("taskId"));
                }
            }
            for (String taskId : undelivered) deliver(taskId);
            for (String taskId : mainRetry) wakeMain(taskId);
            for (String thread : waiting) arm(thread, waitTimeout(thread));
        } catch (Exception failed) {
            System.err.println("HaiPro delegate tick: " + failed.getMessage());
        }
    }

    /** How long a conversation's wait should last: the longest remaining run time of its open runs, plus a margin. */
    private synchronized long waitTimeout(String thread) throws Exception {
        long longest = 0, now = clock.getAsLong();
        JSONObject tasks = state.getJSONObject("tasks");
        for (Iterator<String> it = tasks.keys(); it.hasNext(); ) {
            JSONObject t = tasks.getJSONObject(it.next());
            if (!thread.equals(t.optString("threadId")) || !OPEN.contains(t.optString("status"))) continue;
            longest = Math.max(longest, t.optLong("createdAt") + t.optLong("timeoutSec", DEFAULT_TIMEOUT_SEC) * 1000L - now);
        }
        return longest + WAIT_MARGIN_MS;
    }

    /** One line for the conversation, conclusion first: who, what, how it ended, how long. */
    static String notice(JSONObject row) {
        String who = row.optString("nodeLabel", row.optString("nodeId")), title = row.optString("title");
        String verb = switch (row.optString("status")) {
            case "completed" -> "finished";
            case "cancelled" -> "cancelled";
            default -> row.optBoolean("timedOut") ? "timed out on" : "failed";
        };
        return ProactiveEventSources.clip(who + " " + verb + " “" + title + "” after " + duration(row.optLong("elapsedMs")), 300, false);
    }

    static String duration(long ms) {
        long seconds = Math.max(0, ms / 1000);
        if (seconds < 60) return seconds + "s";
        long minutes = seconds / 60;
        if (minutes < 60) return minutes + "m " + (seconds % 60) + "s";
        return (minutes / 60) + "h " + (minutes % 60) + "m";
    }

    // ---------------------------------------------------------------- waking Single Chat

    /**
     * The callback permission a run started now from {@code thread} earns: never more than the turn that started it.
     * A `readOnly` turn (an ambient or other event wake reading untrusted input) that reaches `delegate/start` gets a
     * `readOnly` callback, so outside text can never launder itself into a `full` turn through the owner's Macs.
     * An unknown mode (no live turn record) earns {@link #WAKE_PERMISSION}.
     */
    static String startPermission(String thread) {
        String mode;
        try { mode = turnPermission.apply(thread); } catch (RuntimeException unavailable) { mode = "readOnly"; }
        return mode == null ? WAKE_PERMISSION : PERMISSION_ORDER.contains(mode) ? least(mode, WAKE_PERMISSION) : "readOnly";
    }

    /**
     * The callback mode of a {@code start}/{@code adopt}/{@code send} that wakes {@code thread}: never above the calling
     * turn nor the woken conversation's own. A project run wakes the project's conversation, not the caller's, so it takes
     * the least of the caller ({@code notifyThreadId}, else the main single chat, where project work is driven from) and
     * the project conversation: a `readOnly` Single Chat turn cannot launder itself into `full` through a project.
     * "" when nothing wakes.
     */
    String callPermission(String requestedThread, String thread, boolean project) {
        if (thread.isEmpty()) return "";
        String mode = startPermission(thread);
        String caller = requestedThread;
        if (project && caller.isEmpty()) {
            Supplier<String> main = mainThread;
            try { caller = main == null ? null : main.get(); } catch (RuntimeException unknown) { caller = null; }
            if (caller == null) caller = "";
        }
        if (project && !caller.isEmpty() && !caller.equals(thread)) mode = least(mode, startPermission(caller));
        return mode;
    }

    /** A record's callback mode; one without (written before modes were kept) earns {@link #WAKE_PERMISSION}, an unknown value readOnly. */
    static String storedPermission(JSONObject row) {
        String own = row.optString("wakePermission", WAKE_PERMISSION);
        return PERMISSION_ORDER.contains(own) ? own : "readOnly";
    }

    static String least(String a, String b) { return PERMISSION_ORDER.indexOf(a) <= PERMISSION_ORDER.indexOf(b) ? a : b; }

    /** The least callback permission among the runs of {@code thread} whose result has not reached it yet. */
    private synchronized String wakePermission(String thread) throws Exception {
        String mode = WAKE_PERMISSION;
        JSONObject tasks = state.getJSONObject("tasks");
        for (Iterator<String> it = tasks.keys(); it.hasNext(); ) {
            JSONObject t = tasks.getJSONObject(it.next());
            if (!thread.equals(t.optString("threadId"))) continue;
            JSONObject notified = t.optJSONObject("notified");
            boolean pending = OPEN.contains(t.optString("status")) || TERMINAL.contains(t.optString("status")) && (notified == null || !notified.optBoolean("reached"));
            if (!pending) continue;
            mode = least(mode, storedPermission(t));
        }
        return mode;
    }

    private JSONObject arm(String thread, long timeoutMs) throws Exception {
        if (waker == null) return new JSONObject().put("threadId", thread).put("armed", false).put("reason", "no_waker");
        long bounded = Math.max(ProactiveEventBus.MIN_WAIT_MS, Math.min(ProactiveEventBus.MAX_WAIT_MS, timeoutMs));
        try {
            return waker.arm(thread, bounded, "Delegated work on your machines", wakePermission(thread)).put("threadId", thread);
        } catch (Exception failed) {
            return new JSONObject().put("threadId", thread).put("armed", false).put("reason", String.valueOf(failed.getMessage()));
        }
    }

    /**
     * The production waker: the first-party delegate callback ({@link ProactiveEventBus#waitForDelegate}), a one-shot
     * `remote_delegate` wait for the conversation with the same limits and daily wake budget as its own `events/wait`,
     * but running with the given mode ({@link #WAKE_PERMISSION} unless a pending run was started from a lesser turn). The conversation's open wait on this source becomes that callback; a
     * standing binding for this source covers it with the binding's own permission and is left as it is.
     */
    static Waker busWaker(ProactiveEventBus bus) {
        return (thread, timeoutMs, note, permissionMode) -> {
            try {
                JSONObject wait = bus.waitForDelegate(thread, timeoutMs, note, permissionMode);
                return new JSONObject().put("armed", true).put("via", wait.getBoolean("reused") ? "existing_wait" : "wait").put("waitId", wait.getString("id"))
                        .put("permissionMode", wait.getString("permissionMode"));
            } catch (IllegalStateException busy) {
                String code = String.valueOf(busy.getMessage());
                JSONArray bindings = bus.listBindings(ProactiveEventBus.Caller.agent(thread), thread);
                for (int i = 0; i < bindings.length(); i++) {
                    JSONObject b = bindings.getJSONObject(i);
                    if (!ProactiveEventSources.REMOTE_DELEGATE.equals(b.optString("source")) || !b.optBoolean("enabled", true) || b.optBoolean("once")) continue;
                    return new JSONObject().put("armed", true).put("via", "binding").put("bindingId", b.getString("id"))
                            .put("authorization", b.optString("authorization")).put("permissionMode", b.optString("permissionMode"));
                }
                // Another wait (on a different source) holds the conversation's one wait slot.
                return new JSONObject().put("armed", false).put("reason", code.toLowerCase(Locale.ROOT));
            }
        };
    }
}
