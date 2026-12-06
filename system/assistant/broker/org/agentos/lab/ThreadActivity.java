package org.agentos.lab;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * What the conversation list shows about each thread beyond Codex's own metadata
 * ({@code agent-view/thread-activity.json}), the one record the chat sidebar and
 * {@code manageAssistant threads/list} both read:
 *
 * <ul>
 *   <li>{@code lastUserText} / {@code lastUserAt}: the user's most recent message and when it was sent;</li>
 *   <li>{@code lastReplyAt}: when the AI last finished a turn (a reply or an error the user should see);</li>
 *   <li>{@code lastReplyText}: the opening of its latest final answer, one line, for a finished Task's card;</li>
 *   <li>{@code readAt}: when a reader last marked the thread read ({@link #markRead});</li>
 *   <li>{@code title}: a short title System AI wrote after the first round ({@link SessionAutoTitle}),
 *       with {@code firstUserText}, {@code titleSource}, {@code titledAt} and {@code titleLocked}.</li>
 * </ul>
 *
 * A thread is unread when its last finished turn is newer than its read mark. Threads seen before this
 * record existed have neither, so they start read. Times are Unix milliseconds.
 */
final class ThreadActivity {
    private ThreadActivity() {}

    static final File FILE = new File(AgentViews.ROOT, "thread-activity.json");
    /** Oldest records beyond this are dropped; the list itself shows at most 100 threads. */
    static final int MAX_THREADS = 400;
    static final int MAX_TEXT = 280;
    static final int MAX_TITLE = 60;

    private static JSONObject records;
    /** Writes leave the event path: the record is copied under its own lock and written here, coalesced. */
    private static final ScheduledExecutorService writer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "thread-activity");
        t.setDaemon(true);
        return t;
    });
    private static boolean writePending;
    /** Changes within this window go to disk in one write. */
    static final long WRITE_DELAY_MS = 300;
    private static final ExecutorService titles = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "thread-titles");
        t.setDaemon(true);
        return t;
    });
    /** Runs System AI title answers so a slow one cannot hold the title queue past its deadline. */
    private static final ExecutorService titleAnswers = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "thread-title-answer");
        t.setDaemon(true);
        return t;
    });
    static final int MAX_FIRST_REQUEST = 2_000;

    /** First-round titles: the record here, System AI for the text, the conversation's own lane to apply it. */
    private static volatile SessionAutoTitle autoTitle;

    static SessionAutoTitle autoTitle() {
        SessionAutoTitle value = autoTitle;
        if (value != null) return value;
        synchronized (ThreadActivity.class) {
            if (autoTitle == null) autoTitle = new SessionAutoTitle(MemoryGen::titleText, TITLE_NAMES, STORE, ThreadActivity::mainThread,
                    titles, titleAnswers, System::currentTimeMillis);
            return autoTitle;
        }
    }

    /** For tests: replaces the coordinator. */
    static synchronized void useAutoTitle(SessionAutoTitle replacement) { autoTitle = replacement; }

    static final SessionAutoTitle.Store STORE = new SessionAutoTitle.Store() {
        public JSONObject read(String thread) {
            synchronized (ThreadActivity.class) {
                JSONObject one = records().optJSONObject(thread);
                try { return one == null ? new JSONObject() : new JSONObject(one.toString()); }
                catch (Exception unreadable) { return new JSONObject(); }
            }
        }
        public void write(String thread, java.util.function.Consumer<JSONObject> change) {
            synchronized (ThreadActivity.class) {
                try { change.accept(record(thread)); save(); }
                catch (Exception unwritable) { /* the title is cosmetic */ }
            }
        }
    };

    /** A conversation's name as the projection holds it, and the write that reaches its own runtime. */
    static final SessionAutoTitle.Names TITLE_NAMES = new SessionAutoTitle.Names() {
        public String current(String thread) throws Exception {
            JSONObject view = AgentViews.snapshot(thread);
            return hasName(view) ? view.optString("name").trim() : "";
        }
        public void apply(String thread, String title) throws Exception {
            try {
                // An agy conversation is not Codex's: its name lives in the broker's own projection.
                if (NativeBridge.agySessions.agy(thread)) AgyAcpChat.applyTitle(thread, title);
                else MemoryGen.call("thread/name/set", new JSONObject().put("threadId", thread).put("name", title), 30);
            } finally {
                // The list (threads.json) and an open chat (its session/snapshot) show it either way.
                AgentViews.rename(thread, title);
            }
        }
    };

    /** TAKU's main conversation as the Assistant last reported it to the ambient hub; null when unknown. */
    static String mainThread() {
        try {
            AmbientEventHub hub = HaiproControl.shared().ambient;
            return hub == null ? null : hub.store.mainThread();
        } catch (Exception unavailable) {
            return null;
        }
    }

    /** Someone set [thread]'s title by hand (chat, agent or ADB): a generated title never replaces it. */
    static void titleSetByUser(String thread) {
        if (thread != null && thread.matches("[a-f0-9-]{36}")) autoTitle().manual(thread);
    }

    /** {@code thread/name/auto}: generate [thread]'s title again (in the background); see {@link SessionAutoTitle#regenerate}. */
    static JSONObject regenerateTitle(String thread, boolean force) throws Exception {
        if (thread == null || !thread.matches("[a-f0-9-]{36}")) throw new IllegalArgumentException("Invalid conversation identifier");
        if (AgentViews.snapshot(thread) == null && NativeBridge.agySessions.agy(thread)) AgyAcpChat.ensureView(thread);
        if (AgentViews.snapshot(thread) == null) throw new java.io.IOException("THREAD_UNAVAILABLE");
        return autoTitle().regenerate(thread, force);
    }

    /** For tests: replaces the persisted record. */
    static synchronized void reset(JSONObject value) { records = value; }

    private static JSONObject records() {
        if (records == null) {
            try { records = FILE.isFile() ? new JSONObject(TaskBroker.read(FILE)).optJSONObject("threads") : null; }
            catch (Exception unreadable) { records = null; }
            if (records == null) records = new JSONObject();
            if (repair(records)) save();
        }
        return records;
    }

    /**
     * Records written by earlier builds (issue #131): a latest request that still carries a runtime
     * note (a quote, an @plugin, a Panel's context, an attachment path) loses the note; a reply that
     * is the reply protocol rather than its readable text is dropped and rebuilt from the
     * conversation the next time the list is read ({@link #replyPending}). Returns whether anything changed.
     */
    static boolean repair(JSONObject all) {
        boolean changed = false;
        for (Iterator<String> it = all.keys(); it.hasNext(); ) {
            JSONObject one = all.optJSONObject(it.next());
            if (one == null) continue;
            String request = one.optString("lastUserText", null);
            if (request != null) {
                String kept = withoutNotes(request);
                if (!kept.equals(request)) {
                    changed = true;
                    if (kept.isEmpty()) one.remove("lastUserText");
                    else try { one.put("lastUserText", kept); } catch (Exception ignored) { }
                }
            }
            String reply = one.optString("lastReplyText", null);
            if (reply != null && isProtocol(reply)) {
                one.remove("lastReplyText");
                try { one.put("replyPending", true); } catch (Exception ignored) { }
                changed = true;
            }
        }
        return changed;
    }

    /** Where the runtime's own notes begin in text joined from a user message's parts. */
    private static final java.util.regex.Pattern NOTE_START = java.util.regex.Pattern.compile(
            "(^|\\s)(The user's message replies to |The user attached the plugin \"|The user is editing the pinned panel |User-selected attachment: |用户选择的附件：)");

    /** [text] up to the first runtime note in it (a latest request saved before notes were left out). */
    static String withoutNotes(String text) {
        java.util.regex.Matcher note = NOTE_START.matcher(text);
        return note.find() ? text.substring(0, note.start()).trim() : text;
    }

    /** The reply protocol's own text (`@taku.reply/1` and its JSON), never something to show. */
    static boolean isProtocol(String text) {
        String start = text.trim();
        if (start.startsWith("```")) start = start.substring(3).trim();
        return start.startsWith("@taku.reply") || start.startsWith("{\"catalogVersion\"") || start.contains("\"catalogVersion\"");
    }

    private static JSONObject record(String thread) throws Exception {
        JSONObject all = records();
        JSONObject one = all.optJSONObject(thread);
        if (one == null) { one = new JSONObject(); all.put(thread, one); }
        return one;
    }

    /**
     * Schedules the record's write. Called holding this class's lock, often inside AgentViews' event
     * lock, so it never touches the disk itself: the stream of a reply must not wait on a file.
     */
    private static void save() {
        if (writePending) return;
        writePending = true;
        writer.schedule(ThreadActivity::write, WRITE_DELAY_MS, TimeUnit.MILLISECONDS);
    }

    private static void write() {
        String text;
        synchronized (ThreadActivity.class) {
            writePending = false;
            try {
                JSONObject all = records();
                if (all.length() > MAX_THREADS) {
                    List<String> ids = new ArrayList<>();
                    for (Iterator<String> it = all.keys(); it.hasNext(); ) ids.add(it.next());
                    ids.sort((a, b) -> Long.compare(latest(all.optJSONObject(a)), latest(all.optJSONObject(b))));
                    for (int i = 0; i < ids.size() - MAX_THREADS; i++) all.remove(ids.get(i));
                }
                text = new JSONObject().put("schema", "taku.thread-activity/1").put("threads", all).toString();
            } catch (Exception unwritable) {
                return;
            }
        }
        try {
            AgentViews.ROOT.mkdirs();
            TaskBroker.write(FILE, text);
        } catch (Exception ignored) {
            // The list falls back to Codex's own preview; a failed write must not fail the turn that caused it.
        }
    }

    /**
     * Whether a thread (a view or a list row) has a name of its own. Android's org.json returns the
     * text "null" for a JSON null, which Codex sends for an unnamed thread, so that is no name either.
     */
    static boolean hasName(JSONObject thread) {
        if (thread == null || !thread.has("name") || thread.isNull("name")) return false;
        String name = thread.optString("name").trim();
        return !name.isEmpty() && !"null".equals(name);
    }

    private static long latest(JSONObject one) {
        if (one == null) return 0;
        return Math.max(Math.max(one.optLong("lastUserAt"), one.optLong("lastReplyAt")), one.optLong("readAt"));
    }

    /** The text parts of a native userMessage item, or "" when it carries none (an attachment only). */
    static String userText(JSONObject item) {
        if (item == null || !"userMessage".equals(item.optString("type"))) return "";
        StringBuilder out = new StringBuilder();
        JSONArray parts = item.optJSONArray("content");
        for (int i = 0; parts != null && i < parts.length(); i++) {
            JSONObject part = parts.optJSONObject(i);
            if (part == null || !("text".equals(part.optString("type")) || "inputText".equals(part.optString("type")))) continue;
            String text = part.optString("text");
            // The runtime's own notes (a quote, an @plugin, a Panel's context, an attachment's path)
            // are not what the user typed: chat views hide them, and so do the list and the title.
            if (text.isBlank() || ComposerInput.isNote(text)) continue;
            if (out.length() > 0) out.append(' ');
            out.append(text);
            if (out.length() > 4000) break;
        }
        if (out.length() == 0 && item.opt("text") instanceof String && !ComposerInput.isNote(item.optString("text")))
            out.append(item.optString("text"));
        return out.toString().trim();
    }

    /**
     * The readable text of a final answer (or of an agent message without a phase), its Markdown
     * marks and app receipts left out; "" for anything else, including commentary between tools.
     */
    static String replyText(JSONObject item) {
        if (item == null || !"agentMessage".equals(item.optString("type"))) return "";
        String phase = item.isNull("phase") ? "" : item.optString("phase");
        if (!phase.isEmpty() && !"final_answer".equals(phase)) return "";
        return readable(item.optString("text"));
    }

    /**
     * A reply as the list shows it: its Markdown marks and app receipts left out, and nothing at all
     * for the reply protocol's raw text (`@taku.reply/1` with its card JSON), whose readable text the
     * chat's reply pipeline supplies instead.
     */
    static String readable(String raw) {
        if (raw == null || isProtocol(raw)) return "";
        String text = raw.replaceAll("(?m)^taku-menu-app:\\S+\\s*$", "")
                .replaceAll("(?m)^\\s{0,3}(#{1,6}|[-*+]|\\d+[.)]|>)\\s+", "")
                // Emphasis and code marks only, in pairs around words: report_2026_q4.csv and a*b stay as they are.
                .replaceAll("\\*\\*(\\S(?:[^*\\n]*?\\S)?)\\*\\*", "$1")
                .replaceAll("(?<![\\w*])\\*(\\S(?:[^*\\n]*?\\S)?)\\*(?![\\w*])", "$1")
                .replaceAll("(?<!\\w)__(\\S(?:[^_\\n]*?\\S)?)__(?!\\w)", "$1")
                .replaceAll("(?<![\\w_])_(\\S(?:[^_\\n]*?\\S)?)_(?![\\w_])", "$1")
                .replaceAll("`([^`\\n]+)`", "$1");
        return text.trim();
    }

    /**
     * A runtime event of a listed conversation. [named] says whether the conversation already has a
     * title of its own; only an unnamed one gets a generated title, once its first turn completed.
     */
    static void event(String method, JSONObject params, boolean named, long now) {
        event(method, params, named, now, null);
    }

    /**
     * Records a message the user sent; false when [text] is empty. The same message seen twice (a
     * runtime that reports it at turn start and again as an item) only refreshes the latest fields.
     */
    private static boolean userSent(String thread, String text, long now) throws Exception {
        if (text.isEmpty()) return false;
        JSONObject one = record(thread);
        // The first request is kept whole (bounded) for the first-round title.
        if (!one.has("lastUserAt") && !one.has("firstUserText"))
            one.put("firstUserText", text.length() > MAX_FIRST_REQUEST ? text.substring(0, MAX_FIRST_REQUEST) : text);
        one.put("lastUserText", TurnStep.clip(text, MAX_TEXT)).put("lastUserAt", now);
        return true;
    }

    /** As above; for turn/completed, [reply] is that turn's readable reply text (AgentViews.readableTurn). */
    static void event(String method, JSONObject params, boolean named, long now, String reply) {
        String thread = params.optString("threadId");
        if (!thread.matches("[a-f0-9-]{36}") || MemoryGen.owns(thread)) return;
        boolean firstRound = false;
        synchronized (ThreadActivity.class) {
            try {
                if ("item/completed".equals(method)) {
                    JSONObject item = params.optJSONObject("item");
                    String answer = replyText(item);
                    if (!answer.isEmpty()) {
                        record(thread).put("lastReplyText", TurnStep.clip(answer, MAX_TEXT));
                        save();
                        return;
                    }
                    if (userSent(thread, userText(item), now)) save();
                } else if ("turn/started".equals(method)) {
                    // agy announces the user's message only inside turn/started (no item/completed for it).
                    JSONObject turn = params.optJSONObject("turn");
                    JSONArray items = turn == null ? null : turn.optJSONArray("items");
                    boolean changed = false;
                    for (int i = 0; items != null && i < items.length(); i++) changed |= userSent(thread, userText(items.optJSONObject(i)), now);
                    if (changed) save();
                } else if ("turn/completed".equals(method)) {
                    JSONObject turn = params.optJSONObject("turn");
                    String status = turn == null ? "" : turn.optString("status");
                    if (!"completed".equals(status) && !"failed".equals(status)) return;
                    JSONObject one = record(thread).put("lastReplyAt", now);
                    String answer = readable(reply);
                    if (!answer.isEmpty()) { one.put("lastReplyText", TurnStep.clip(answer, MAX_TEXT)); one.remove("replyPending"); }
                    // The first completed round of an unnamed conversation is named (SessionAutoTitle re-checks every guard).
                    firstRound = "completed".equals(status) && !named && !one.has("title") && !one.optBoolean("titleLocked");
                    save();
                } else return;
            } catch (Exception ignored) {
                return;
            }
        }
        // Off the record's lock: naming reads the projection and runs System AI in the background.
        if (firstRound) autoTitle().firstRound(thread);
    }

    /** Whether [thread]'s reply was dropped as unreadable and waits to be rebuilt from the conversation. */
    static synchronized boolean replyPending(String thread) {
        JSONObject one = records().optJSONObject(thread);
        return one != null && one.optBoolean("replyPending");
    }

    /** The rebuilt reply for [thread] (AgentViews.latestReadable), or none: either way it is no longer pending. */
    static synchronized void restoreReply(String thread, String reply) {
        JSONObject one = records().optJSONObject(thread);
        if (one == null) return;
        one.remove("replyPending");
        String answer = readable(reply);
        try { if (!answer.isEmpty()) one.put("lastReplyText", TurnStep.clip(answer, MAX_TEXT)); } catch (Exception ignored) { }
        save();
    }

    /** Marks [thread] read now; returns its row fields. */
    static synchronized JSONObject markRead(String thread, long now) throws Exception {
        if (!thread.matches("[a-f0-9-]{36}")) throw new IllegalArgumentException("Invalid conversation identifier");
        JSONObject one = record(thread);
        one.put("readAt", Math.max(now, one.optLong("lastReplyAt")));
        save();
        return fields(thread, new JSONObject().put("threadId", thread));
    }

    /**
     * Adds this record's list fields to [row] ({@code lastUserText, lastUserAt, lastReplyAt, readAt,
     * unread}); a row without a name of its own takes the generated title.
     */
    static synchronized JSONObject fields(String thread, JSONObject row) throws Exception {
        JSONObject one = records().optJSONObject(thread);
        long reply = one == null ? 0 : one.optLong("lastReplyAt"), read = one == null ? 0 : one.optLong("readAt");
        if (one != null) {
            if (one.has("lastUserText")) row.put("lastUserText", one.getString("lastUserText"));
            if (one.has("lastUserAt")) row.put("lastUserAt", one.getLong("lastUserAt"));
            if (one.has("lastReplyText")) row.put("lastReplyText", one.getString("lastReplyText"));
            if (one.has("title") && !hasName(row)) row.put("name", one.getString("title"));
        }
        if (reply > 0) row.put("lastReplyAt", reply);
        if (read > 0) row.put("readAt", read);
        return row.put("unread", reply > read);
    }

    static synchronized void forget(String thread) {
        if (records().remove(thread) != null) save();
    }
}
