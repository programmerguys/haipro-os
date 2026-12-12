// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Fusion FM-1: one task of any source normalised into the {@code tasks[]} item of {@code haipro.fusion-feed/1}
 * (spec/fusion/feed.schema.json, Fusion contract §1.3). Pure: no I/O, no clock, so the mapping table is tested row by
 * row on the JVM ({@code test-fusion-tasks-host.sh}).
 *
 * <p>The five states and where they come from:
 * <pre>
 *   phone task (TaskBroker)   queued running → running (needs while it has an open ask_user / confirm_action)
 *                             needs_user → needs · completed done → done · failed → failed · cancelled → stopped
 *   event proposal            needs_user without ready (request.eventWake) → needs, options approve reject later
 *   Mac delegate              queued running → running · completed → done · failed start_failed → failed
 *                             cancelled → stopped
 * </pre>
 */
final class FusionTasks {
    static final int MAX_TASKS = 64, RESULT_CODEPOINTS = 1200, TITLE_CHARS = 240, NEEDS_TEXT_CHARS = 600;
    static final String RUNNING = "running", NEEDS = "needs", DONE = "done", FAILED = "failed", STOPPED = "stopped";
    /** Order in the snapshot: what wants the user first, then what runs, then what ended. */
    private static final List<String> ORDER = List.of(NEEDS, RUNNING, FAILED, DONE, STOPPED);
    /** The ask id prefix of an event proposal; the rest is its task id. */
    static final String PROPOSAL = "proposal:";

    private FusionTasks() {}

    /** One task as a source sees it, before the ledger's flags. */
    static final class Raw {
        String id, source, state, title = "";
        String node = "phone", nodeLabel = "", agent = "Taku";
        String threadId;
        String turnId;
        long startedAt, updatedAt;
        int progressDone = -1, progressTotal = -1;
        /** The schema's needs object (askId text options answerable), or null. */
        JSONObject needs;
        String result;
        /**
         * Another system surface shows this task's ask (an open phone question has its own card,
         * ConversationQuestionCardsService): listed as needs, but hidden from the notch while that surface owns it.
         */
        boolean shownElsewhere;

        Raw(String id, String source, String state) { this.id = id; this.source = source; this.state = state; }
    }

    /** A phone task's state; {@code hasQuestion} = its thread has an open ask_user / confirm_action card. Null: skip. */
    static String phoneState(String state, boolean hasQuestion) {
        if (state == null) return null;
        switch (state) {
            case "queued": case "running": return hasQuestion ? NEEDS : RUNNING;
            case "needs_user": return NEEDS;
            case "completed": case "done": return DONE;
            case "failed": return FAILED;
            case "cancelled": return STOPPED;
            default: return null;
        }
    }

    /** A Mac delegate's status; null for one this table does not know (it is left out). */
    static String delegateState(String status) {
        if (status == null) return null;
        switch (status) {
            case "queued": case "running": return RUNNING;
            case "completed": return DONE;
            case "failed": case "start_failed": return FAILED;
            case "cancelled": return STOPPED;
            default: return null;
        }
    }

    /**
     * The needs card of an open phone question ({@code phone/askUser} or {@code phone/confirmAction}), from its own
     * words (red line R11: the card's text is the source's text, cut, never rewritten). A confirmation carries facts
     * the card cannot show, so it is not answerable on the notch: its card only offers to look.
     */
    static JSONObject questionNeeds(String key, String method, JSONObject arguments) throws Exception {
        boolean confirmation = "phone/confirmAction".equals(method);
        String text = confirmation ? arguments.optString("title") : arguments.optString("question");
        JSONArray options = new JSONArray();
        JSONArray labels = confirmation ? null : arguments.optJSONArray("options");
        boolean answerable = !confirmation && labels != null && labels.length() >= 1 && labels.length() <= 3;
        if (labels != null) for (int i = 0; i < labels.length() && i < 8; i++) {
            Object label = labels.opt(i);
            if (!(label instanceof String)) { answerable = false; continue; }
            JSONObject option = new JSONObject().put("id", "o" + i).put("label", cut((String) label, 80));
            if (i == 0) option.put("primary", true);
            options.put(option);
        }
        return new JSONObject().put("askId", cut(key, 128)).put("text", cut(text, NEEDS_TEXT_CHARS))
                .put("options", options).put("answerable", answerable && options.length() > 0);
    }

    /** The needs card of an event proposal: approve, decline, later (events/confirm, decline, snooze). */
    static JSONObject proposalNeeds(String taskId, String text, Map<String, String> labels) throws Exception {
        JSONArray options = new JSONArray()
                .put(new JSONObject().put("id", "approve").put("label", cut(labels.getOrDefault("approve", "批准"), 80)).put("primary", true))
                .put(new JSONObject().put("id", "reject").put("label", cut(labels.getOrDefault("reject", "拒绝"), 80)))
                .put(new JSONObject().put("id", "later").put("label", cut(labels.getOrDefault("later", "稍后"), 80)));
        return new JSONObject().put("askId", PROPOSAL + taskId).put("text", cut(text, NEEDS_TEXT_CHARS))
                .put("options", options).put("answerable", true);
    }

    /** The schema's task object: [raw] plus the ledger's flags. */
    static JSONObject task(Raw raw, boolean ack, boolean tracked, boolean hidden) throws Exception {
        JSONObject origin = new JSONObject().put("node", cut(raw.node, 128)).put("nodeLabel", cut(raw.nodeLabel, 128))
                .put("agent", cut(raw.agent, 64));
        Object progress = raw.progressTotal >= 1 && raw.progressDone >= 0
                ? new JSONObject().put("done", Math.min(raw.progressDone, raw.progressTotal)).put("total", raw.progressTotal)
                : JSONObject.NULL;
        boolean needs = NEEDS.equals(raw.state) && raw.needs != null;
        Object result = (DONE.equals(raw.state) || FAILED.equals(raw.state)) && raw.result != null && !raw.result.isEmpty()
                ? new JSONObject().put("text", codePoints(raw.result, RESULT_CODEPOINTS)) : JSONObject.NULL;
        long started = Math.max(0, raw.startedAt);
        return new JSONObject().put("id", cut(raw.id, 128)).put("source", raw.source).put("state", raw.state)
                .put("turnId", raw.turnId)
                .put("title", cut(firstLine(raw.title), TITLE_CHARS)).put("origin", origin)
                .put("threadId", raw.threadId == null || raw.threadId.isEmpty() ? JSONObject.NULL : cut(raw.threadId, 128))
                .put("startedAt", started).put("updatedAt", Math.max(started, raw.updatedAt))
                .put("progress", progress).put("needs", needs ? raw.needs : JSONObject.NULL).put("result", result)
                .put("ack", ack).put("tracked", tracked).put("hidden", hidden);
    }

    /** Snapshot order (needs, running, failed, done, stopped; newest first within one), at most {@link #MAX_TASKS}. */
    static JSONArray order(List<JSONObject> tasks) {
        List<JSONObject> sorted = new ArrayList<>(tasks);
        sorted.sort(Comparator.<JSONObject>comparingInt(t -> rank(t.optString("state")))
                .thenComparing(Comparator.<JSONObject>comparingLong(t -> t.optLong("updatedAt")).reversed())
                .thenComparing(t -> t.optString("id")));
        JSONArray out = new JSONArray();
        for (int i = 0; i < sorted.size() && i < MAX_TASKS; i++) out.put(sorted.get(i));
        return out;
    }

    /** {@code counts}: running, needs, done over the published tasks (hidden ones count: they are still in -1). */
    static JSONObject counts(JSONArray tasks) throws Exception {
        int running = 0, needs = 0, done = 0;
        for (int i = 0; i < tasks.length(); i++) {
            String state = tasks.getJSONObject(i).optString("state");
            if (RUNNING.equals(state)) running++;
            else if (NEEDS.equals(state)) needs++;
            else if (DONE.equals(state)) done++;
        }
        return new JSONObject().put("running", running).put("needs", needs).put("done", done);
    }

    static boolean open(String state) { return RUNNING.equals(state) || NEEDS.equals(state); }

    private static int rank(String state) {
        int index = ORDER.indexOf(state);
        return index < 0 ? ORDER.size() : index;
    }

    static String firstLine(String text) {
        if (text == null) return "";
        String trimmed = text.strip();
        int newline = trimmed.indexOf('\n');
        return newline < 0 ? trimmed : trimmed.substring(0, newline).strip();
    }

    /** At most [max] chars, never splitting a surrogate pair. */
    static String cut(String text, int max) {
        if (text == null) return "";
        if (text.length() <= max) return text;
        int end = max;
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end);
    }

    /** The first [max] code points. */
    static String codePoints(String text, int max) {
        if (text == null) return "";
        int count = text.codePointCount(0, text.length());
        return count <= max ? text : text.substring(0, text.offsetByCodePoints(0, max));
    }
}
