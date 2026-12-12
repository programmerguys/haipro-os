// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Fusion FM-1: where the notch's tasks come from (contract §1.3, §3.2). Each {@link Source} reads one origin into
 * {@link FusionTasks.Raw} rows and answers that origin's asks. The live hooks (open phone questions and how to answer
 * them, the event bus, the delegate snapshot) are plain functions handed in by {@code FusionTaskWiring}, so this file
 * compiles and is tested on the JVM without the rest of the broker. A source that throws is left out of one snapshot;
 * the others are published ({@code FusionTaskActions}).
 */
final class FusionTaskSources {
    /** Open tasks older than this are not listed (a turn that never ended is not "running" a day later). */
    static final long OPEN_WINDOW_MS = 24L * 3_600_000L;
    /** Ended tasks stay in the snapshot this long (the -1 page's run strip shows recent results). */
    static final long ENDED_WINDOW_MS = 6L * 3_600_000L;
    static final int MAX_RECORD_BYTES = 256 * 1024;
    static final String ANSWER_UNSUPPORTED = "FUSION_ANSWER_UNSUPPORTED";

    private FusionTaskSources() {}

    /** One origin of tasks. */
    interface Source {
        String name();
        List<FusionTasks.Raw> read(long now) throws Exception;
        /** Answers [askId] of [taskId] with [optionId]; the origin decides what that means. */
        default JSONObject answer(String taskId, String askId, String optionId) throws Exception {
            throw new IllegalStateException(ANSWER_UNSUPPORTED);
        }
        /** Whether [taskId] is one of this source's (for answer routing). */
        default boolean owns(String taskId) { return false; }
        /** Resolve just the two group members. No guess from a title, latest message or UI identifier. */
        default String turnId(String taskId, String threadId) { return null; }
    }

    /** {@code NativeBridge.pendingPhoneQuestions()}: {@code {requests: [{key, method, params: {threadId, arguments}}]}}. */
    interface Questions { JSONObject pending() throws Exception; }
    /** {@code NativeBridge.respond(key, payload)}. */
    interface Responder { JSONObject respond(String key, JSONObject payload) throws Exception; }
    /** {@code ProactiveEvents.shared().control(input)} (the user's surface). */
    interface Events { JSONObject control(JSONObject input) throws Exception; }
    /** Task ids another system surface owns (the background workspace: {@code BackgroundScreenTasks.ownsTask}). */
    interface Excluded { java.util.Set<String> ids() throws Exception; }
    /** {@code RemoteDelegateManager.snapshot()}, or null while delegates are unavailable. */
    interface Delegates { JSONObject snapshot() throws Exception; }

    // ------------------------------------------------------------------ phone tasks and event proposals

    /**
     * TaskBroker's task directories ({@code <id>/request.json}, {@code state.json}, {@code ready}, {@code done}),
     * including event proposals (a job with {@code eventWake} and no {@code ready}). Records are re-read only when
     * {@code state.json} changed; the directory list is filtered by name (a millisecond clock value) before any stat,
     * so a long history costs one listing.
     */
    static final class PhoneTasks implements Source {
        private final File tasks;
        private final Questions questions;
        private final Responder responder;
        private final Events events;
        private final Excluded excluded;
        private final Map<String, Cached> cache = new HashMap<>();

        private static final class Cached {
            long modified, length;
            JSONObject state, request;
        }

        PhoneTasks(File tasks, Questions questions, Responder responder, Events events) {
            this(tasks, questions, responder, events, null);
        }

        /** [excluded]: tasks of the background workspace, which has its own system surface (contract §1.3). */
        PhoneTasks(File tasks, Questions questions, Responder responder, Events events, Excluded excluded) {
            this.tasks = tasks;
            this.questions = questions;
            this.responder = responder;
            this.events = events;
            this.excluded = excluded;
        }

        @Override public String name() { return "task"; }

        @Override public boolean owns(String taskId) { return taskId != null && taskId.matches("[0-9]{1,19}"); }

        @Override
        public synchronized List<FusionTasks.Raw> read(long now) throws Exception {
            List<FusionTasks.Raw> out = new ArrayList<>();
            String[] names = tasks.list();
            if (names == null) return out;
            Map<String, JSONObject> open = openQuestions();
            java.util.Set<String> skip = java.util.Set.of();
            if (excluded != null) {
                try { skip = excluded.ids(); }
                catch (Exception unavailable) { System.err.println("HaiPro Fusion: workspace tasks unknown: " + unavailable); }
            }
            Map<String, Boolean> seen = new HashMap<>();
            List<String> recent = new ArrayList<>();
            for (String name : names) {
                if (!owns(name)) continue;
                long created;
                try { created = Long.parseLong(name); } catch (NumberFormatException notAClock) { continue; }
                if (created < now - OPEN_WINDOW_MS || created > now + 3_600_000L) continue;
                recent.add(name);
            }
            // Newest first, so one thread's open question goes to its newest running task.
            recent.sort((a, b) -> Long.compare(Long.parseLong(b), Long.parseLong(a)));
            for (String name : recent) {
                seen.put(name, true);
                if (skip.contains(name)) continue;
                File directory = new File(tasks, name);
                Cached record = record(directory, name);
                if (record == null || record.state == null) continue;
                FusionTasks.Raw raw = raw(name, directory, record, open, now);
                if (raw != null) out.add(raw);
            }
            cache.keySet().retainAll(seen.keySet());
            return out;
        }

        private FusionTasks.Raw raw(String id, File directory, Cached record, Map<String, JSONObject> open, long now) throws Exception {
            JSONObject state = record.state, request = record.request == null ? new JSONObject() : record.request;
            if ("agent_control".equals(request.optString("kind"))) return null;
            String thread = request.optString("conversationId", "");
            boolean proposal = request.has("eventWake") && "needs_user".equals(state.optString("state"))
                    && !new File(directory, "ready").exists() && !new File(directory, "done").exists();
            if (proposal && state.optLong("snoozeUntil") > now) return null;  // waits for its time; nothing to answer now
            JSONObject question = FusionTasks.RUNNING.equals(FusionTasks.phoneState(state.optString("state"), false)) ? open.remove(thread) : null;
            String mapped = FusionTasks.phoneState(state.optString("state"), question != null);
            if (mapped == null) return null;
            long started = request.optLong("createdAt", Long.parseLong(id));
            long updated = state.optLong("updatedAt", record.modified);
            if (!FusionTasks.open(mapped) && now - updated > ENDED_WINDOW_MS) return null;
            FusionTasks.Raw raw = new FusionTasks.Raw(id, proposal ? "event" : "task", mapped);
            String prompt = request.optString("displayPrompt", "");
            if (prompt.isEmpty()) prompt = state.optString("prompt", request.optString("prompt"));
            raw.title = proposal ? request.optString("foreground", "Taku Events") : prompt;
            raw.threadId = thread;
            raw.startedAt = started;
            raw.updatedAt = updated;
            if (proposal) {
                raw.needs = FusionTasks.proposalNeeds(id, FusionTasks.firstLine(prompt), Map.of());
            } else if (question != null) {
                raw.needs = FusionTasks.questionNeeds(question.getString("key"), question.optString("method"),
                        question.getJSONObject("params").optJSONObject("arguments") == null ? new JSONObject()
                                : question.getJSONObject("params").getJSONObject("arguments"));
                // The Assistant's system question card already shows it over other apps: one card, not two.
                raw.shownElsewhere = true;
            } else if (FusionTasks.NEEDS.equals(mapped)) {
                // Sign-in required and the like: the card says it in the task's own words and only offers to look.
                raw.needs = new JSONObject().put("askId", "task:" + id).put("text", FusionTasks.cut(state.optString("message"), FusionTasks.NEEDS_TEXT_CHARS))
                        .put("options", new JSONArray()).put("answerable", false);
            }
            if (FusionTasks.DONE.equals(mapped) || FusionTasks.FAILED.equals(mapped)) raw.result = state.optString("message", "");
            return raw;
        }

        /** Open questions by thread id (the first per thread: one question at a time per thread). */
        private Map<String, JSONObject> openQuestions() {
            Map<String, JSONObject> out = new HashMap<>();
            if (questions == null) return out;
            try {
                JSONObject pending = questions.pending();
                JSONArray list = pending == null ? null : pending.optJSONArray("requests");
                if (list == null) return out;
                for (int i = 0; i < list.length(); i++) {
                    JSONObject q = list.optJSONObject(i);
                    JSONObject params = q == null ? null : q.optJSONObject("params");
                    if (params == null || q.optString("key").isEmpty()) continue;
                    out.putIfAbsent(params.optString("threadId"), q);
                }
            } catch (Exception unavailable) {
                System.err.println("HaiPro Fusion: phone questions unavailable: " + unavailable);
            }
            return out;
        }

        @Override public String turnId(String taskId, String threadId) {
            if (!owns(taskId) || threadId == null || threadId.isEmpty() || threadId.length() > 128) return null;
            File directory = new File(tasks, taskId);
            File file = new File(directory, "runtime-info.json");
            if (Files.isSymbolicLink(directory.toPath()) || Files.isSymbolicLink(file.toPath())) return null;
            JSONObject runtime = json(file);
            if (runtime == null || !taskId.equals(runtime.opt("taskId")) || !threadId.equals(runtime.opt("threadId"))) return null;
            Object turn = runtime.opt("turnId");
            return turn instanceof String s && !s.isBlank() && s.length() <= 128 ? s : null;
        }

        private Cached record(File directory, String name) {
            File stateFile = new File(directory, "state.json");
            long modified = stateFile.lastModified(), length = stateFile.length();
            if (modified == 0) return null;
            Cached cached = cache.get(name);
            if (cached != null && cached.modified == modified && cached.length == length) return cached;
            Cached next = new Cached();
            next.modified = modified;
            next.length = length;
            // A half-written record is skipped this round and read again when it changes (TaskBroker renames
            // complete files into place, so this only happens with a foreign writer).
            next.state = json(stateFile);
            next.request = cached != null && cached.request != null ? cached.request : json(new File(directory, "request.json"));
            if (next.state == null) return null;
            // A confirmed proposal rewrites its request (permission mode) together with its state: read it again.
            if (next.request != null && next.request.has("eventWake")) next.request = json(new File(directory, "request.json"));
            cache.put(name, next);
            return next;
        }

        @Override
        public JSONObject answer(String taskId, String askId, String optionId) throws Exception {
            if (askId.startsWith(FusionTasks.PROPOSAL)) {
                if (events == null) throw new IllegalStateException(ANSWER_UNSUPPORTED);
                JSONObject input = new JSONObject().put("op", "events").put("taskId", askId.substring(FusionTasks.PROPOSAL.length()));
                switch (optionId) {
                    case "approve": input.put("action", "confirm"); break;
                    case "reject": input.put("action", "decline"); break;
                    case "later": input.put("action", "snooze").put("delayMinutes", 60); break;
                    default: throw new IllegalArgumentException("FUSION_OPTION_INVALID");
                }
                if ("confirm".equals(input.getString("action"))) {
                    Cached record = cache.get(taskId);
                    String mode = record == null || record.request == null ? "" : record.request.optString("permissionMode");
                    if (!mode.isEmpty()) input.put("permissionMode", mode);
                }
                return events.control(input);
            }
            if (askId.startsWith("task:") || responder == null) throw new IllegalStateException(ANSWER_UNSUPPORTED);
            if (!optionId.matches("o[0-7]")) throw new IllegalArgumentException("FUSION_OPTION_INVALID");
            return responder.respond(askId, new JSONObject().put("optionIndex", optionId.charAt(1) - '0'));
        }
    }

    // ------------------------------------------------------------------ Mac delegates

    /** {@code RemoteDelegateManager}'s tasks: open ones, and ended ones of the last {@link #ENDED_WINDOW_MS}. */
    static final class MacDelegates implements Source {
        private final Delegates delegates;

        MacDelegates(Delegates delegates) { this.delegates = delegates; }

        @Override public String name() { return "delegate"; }

        @Override public boolean owns(String taskId) { return taskId != null && taskId.startsWith("dg_"); }

        @Override
        public List<FusionTasks.Raw> read(long now) throws Exception {
            JSONObject snapshot = delegates.snapshot();
            return snapshot == null ? List.of() : rows(snapshot, now);
        }

        // Mac asks (delegate.question) are FM-6B: until then every answer here is ANSWER_UNSUPPORTED (the default).
    }

    /** The delegate rows of [snapshot] (RemoteDelegateManager's state: {@code {tasks: {id: row}}}). Pure. */
    static List<FusionTasks.Raw> rows(JSONObject snapshot, long now) throws Exception {
        List<FusionTasks.Raw> out = new ArrayList<>();
        JSONObject tasks = snapshot.optJSONObject("tasks");
        if (tasks == null) return out;
        for (java.util.Iterator<String> it = tasks.keys(); it.hasNext(); ) {
            String id = it.next();
            JSONObject row = tasks.optJSONObject(id);
            if (row == null) continue;
            String state = FusionTasks.delegateState(row.optString("status"));
            if (state == null) continue;
            long started = row.optLong("startedAtMs", row.optLong("createdAt"));
            long updated = Math.max(row.optLong("updatedAt"), row.optLong("finishedAtMs"));
            if (FusionTasks.open(state) ? now - started > OPEN_WINDOW_MS && now - updated > OPEN_WINDOW_MS
                    : now - updated > ENDED_WINDOW_MS) continue;
            FusionTasks.Raw raw = new FusionTasks.Raw(row.optString("taskId", id), "delegate", state);
            raw.title = row.optString("title");
            raw.node = row.optString("nodeId");
            raw.nodeLabel = row.optString("nodeLabel", raw.node);
            raw.agent = agent(row.optString("provider", row.optString("runner")));
            raw.threadId = row.optString("threadId", "");
            raw.startedAt = started;
            raw.updatedAt = updated;
            if (!FusionTasks.open(state)) raw.result = row.optString("summary", row.optString("error", ""));
            out.add(raw);
        }
        return out;
    }

    /** "claude" → "Claude", "codex" → "Codex"; empty stays empty. */
    static String agent(String provider) {
        if (provider == null || provider.isEmpty()) return "";
        String head = provider.split("[^A-Za-z0-9]", 2)[0];
        if (head.isEmpty()) return provider;
        return head.substring(0, 1).toUpperCase(Locale.ROOT) + head.substring(1);
    }

    /**
     * The background workspace's tasks as the Assistant records them ({@code files/background-screen-tasks.json}:
     * {@code [{task, …}]}, the newest four count, as {@code BackgroundScreenTasks.ownsTask} reads it). Empty when the
     * file is missing or unreadable.
     */
    static java.util.Set<String> workspaceTasks(File file) {
        java.util.Set<String> out = new java.util.HashSet<>();
        try {
            if (!file.isFile() || file.length() > 65_536) return out;
            JSONArray rows = new JSONArray(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            for (int i = 0; i < Math.min(rows.length(), 4); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row != null && !row.optString("task").isEmpty()) out.add(row.optString("task"));
            }
        } catch (Exception unreadable) {
            return out;
        }
        return out;
    }

    static JSONObject json(File file) {
        try {
            if (!file.isFile() || file.length() > MAX_RECORD_BYTES) return null;
            return new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        } catch (Exception unreadable) {
            return null;
        }
    }
}
