package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro v2.0 Projects, Phase 2: each project's heartbeat ({@code pulse} settings on the store, {@link SupervisorPulseScheduler}:
 * quiet hours, zero-change short-circuit, waking on changes, the silent {@code no_reply}, expiry, send failures) and the
 * read-only {@code projects/overview} roll-up for Single Chat.
 */
public final class HaiproProjectPulseTest {
    private static int checks;
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    /** 2027-01-15 16:00 in Shanghai: outside the default quiet hours. */
    static final long AFTERNOON = 1_800_000_000_000L;
    static final long MINUTE = 60_000L;

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    static void rejects(String code, HaiproDelegateTest.Action action) throws Exception { HaiproDelegateTest.rejects(code, action); checks++; }

    /** A store wired to fake delegated runs and conversation turns, as attachProjects would wire the real ones. */
    static final class Rig {
        final long[] now = {AFTERNOON};
        final Map<String, List<JSONObject>> remote = new HashMap<>(), local = new HashMap<>();
        final List<String[]> sent = new ArrayList<>();
        final Map<String, JSONObject> turns = new HashMap<>();
        String failSend;
        final ProjectSupervisorStore store;
        final HaiproControl control;
        final SupervisorPulseScheduler pulses;
        int conversations;

        Rig() throws Exception {
            store = new ProjectSupervisorStore(new HaiproDelegateTest.Memory(), () -> now[0]);
            control = new HaiproControl(new WorkItemStore(new HaiproWorkItemsTest.Memory(), () -> now[0]), null, null, null, null, ZONE);
            control.attachProjects(store);
            store.conversations = title -> String.format("dddddddd-0000-4000-8000-%012d", ++conversations);
            store.mainThread = () -> HaiproDelegateTest.MAIN;
            store.remoteTasks = new ProjectSupervisorStore.RemoteTasks() {
                @Override public List<JSONObject> tasks(String projectId, Set<String> live, int limit) {
                    List<JSONObject> out = new ArrayList<>();
                    for (JSONObject row : remote.getOrDefault(projectId == null ? "" : projectId, List.of())) out.add(new JSONObject(row.toString()));
                    return out;
                }
                @Override public Map<String, Integer> running() {
                    Map<String, Integer> out = new HashMap<>();
                    for (Map.Entry<String, List<JSONObject>> entry : remote.entrySet())
                        for (JSONObject row : entry.getValue())
                            if (Set.of("running", "queued").contains(row.optString("status"))) out.merge(entry.getKey(), 1, Integer::sum);
                    return out;
                }
            };
            store.localTasks = (conversationId, limit) -> {
                List<JSONObject> out = new ArrayList<>();
                for (JSONObject row : local.getOrDefault(conversationId, List.of())) out.add(new JSONObject(row.toString()));
                return out;
            };
            pulses = control.projectPulses;
            pulses.delivery = (conversationId, text) -> {
                if (failSend != null) throw new IllegalStateException(failSend);
                sent.add(new String[] {conversationId, text});
                return "task-" + sent.size();
            };
            pulses.replies = (conversationId, marker) -> {
                JSONObject turn = turns.get(marker);
                return turn == null ? null : new JSONObject(turn.toString());
            };
        }

        JSONObject call(String op, JSONObject fields) throws Exception {
            return control.control(new JSONObject(fields.toString()).put("action", "projects/" + op));
        }

        JSONObject create(String name) throws Exception { return call("create", new JSONObject().put("name", name)).getJSONObject("project"); }

        JSONObject update(String id, JSONObject pulse) throws Exception {
            return call("update", new JSONObject().put("id", id).put("pulse", pulse)).getJSONObject("project");
        }

        /** The one decision a tick made for [id]. */
        JSONObject decision(String id) throws Exception {
            JSONArray all = pulses.tick();
            for (int i = 0; i < all.length(); i++) if (all.getJSONObject(i).getString("projectId").equals(id)) return all.getJSONObject(i);
            return null;
        }

        JSONObject stored(String id) throws Exception { return store.get(id); }

        static JSONObject task(String id, String status, long updated) throws Exception {
            return new JSONObject().put("id", id).put("kind", "remote_delegate").put("title", "Run " + id).put("prompt", "Do " + id)
                    .put("status", status).put("nodeId", "mac-mini").put("nodeLabel", "Mac mini").put("startedAtMs", updated - 1000).put("updatedAtMs", updated);
        }
    }

    public static void main(String[] args) throws Exception {
        settings();
        quietHoursAndReplies();
        scheduler();
        overview();
        markedTurn();
        System.out.println("HaiproProjectPulseTest: " + checks + " checks passed");
    }

    /** The {@code pulse} field: defaults in every summary, partial updates, reset, refusals. */
    static void settings() throws Exception {
        Rig rig = new Rig();
        check(HaiproControl.ACTIONS.containsAll(ProjectSupervisorStore.ACTIONS) && ProjectSupervisorStore.ACTIONS.contains("projects/overview"),
                "projects/overview is a haipro action");
        JSONObject project = rig.create("Renma app");
        JSONObject pulse = project.getJSONObject("pulse");
        check(!pulse.getBoolean("enabled") && pulse.getInt("intervalMinutes") == 60 && pulse.getString("quietHours").equals("01:30-08:30")
                && !pulse.has("lastPulseAtMs") && pulse.length() == 3, "A new project's heartbeat: off, 60 min, 01:30-08:30, never pulsed: " + pulse);
        String id = project.getString("id");

        rejects("PROJECT_PULSE_INVALID", () -> rig.update(id, new JSONObject().put("intervalMinutes", 14)));
        rejects("PROJECT_PULSE_INVALID", () -> rig.update(id, new JSONObject().put("intervalMinutes", 1441)));
        rejects("PROJECT_PULSE_INVALID", () -> rig.update(id, new JSONObject().put("intervalMinutes", 30.5)));
        rejects("PROJECT_PULSE_INVALID", () -> rig.update(id, new JSONObject().put("intervalMinutes", "60")));
        rejects("PROJECT_PULSE_INVALID", () -> rig.update(id, new JSONObject().put("enabled", "yes")));
        rejects("PROJECT_PULSE_INVALID", () -> rig.update(id, new JSONObject().put("quietHours", "25:00-07:00")));
        rejects("PROJECT_PULSE_INVALID", () -> rig.update(id, new JSONObject().put("quietHours", "1:30-8:30")));
        rejects("PROJECT_PULSE_INVALID", () -> rig.update(id, new JSONObject().put("quietHours", 7)));
        rejects("PROJECT_PULSE_INVALID", () -> rig.update(id, new JSONObject().put("lastPulseAtMs", 5)));
        rejects("PROJECT_PULSE_INVALID", () -> rig.call("update", new JSONObject().put("id", id).put("pulse", "on")));
        rejects("UNSUPPORTED_PARAMETER", () -> rig.call("create", new JSONObject().put("name", "X").put("pulse", new JSONObject())));
        check(!rig.stored(id).has("pulse"), "A refused pulse update stores nothing");

        rig.now[0] += 1000;
        JSONObject on = rig.update(id, new JSONObject().put("enabled", true)).getJSONObject("pulse");
        check(on.getBoolean("enabled") && on.getInt("intervalMinutes") == 60 && on.getString("quietHours").equals("01:30-08:30"),
                "A partial update keeps the other defaults");
        check(rig.stored(id).getJSONObject("pulseState").getLong("enabledAtMs") == rig.now[0], "Switching on records when, so older work is not 'new'");
        JSONObject tuned = rig.update(id, new JSONObject().put("intervalMinutes", 15).put("quietHours", JSONObject.NULL)).getJSONObject("pulse");
        check(tuned.getBoolean("enabled") && tuned.getInt("intervalMinutes") == 15 && tuned.getString("quietHours").isEmpty(),
                "interval 15 is the minimum; quietHours null means none; enabled stays");
        JSONObject listed = rig.call("list", new JSONObject()).getJSONArray("projects").getJSONObject(0).getJSONObject("pulse");
        check(listed.similar(tuned), "projects/list carries the same pulse");
        JSONObject reset = rig.call("update", new JSONObject().put("id", id).put("pulse", JSONObject.NULL)).getJSONObject("project").getJSONObject("pulse");
        check(!reset.getBoolean("enabled") && reset.getInt("intervalMinutes") == 60 && reset.getString("quietHours").equals("01:30-08:30")
                && !rig.stored(id).has("pulse"), "pulse: null resets to the defaults");
    }

    static void quietHoursAndReplies() {
        long twoAm = AFTERNOON - 14 * 60 * MINUTE;  // 02:00 Shanghai
        check(SupervisorPulseScheduler.quiet("01:30-08:30", twoAm, ZONE) && !SupervisorPulseScheduler.quiet("01:30-08:30", AFTERNOON, ZONE),
                "Default quiet hours: 02:00 is quiet, 16:00 is not");
        check(SupervisorPulseScheduler.quiet("23:00-07:00", twoAm, ZONE) && !SupervisorPulseScheduler.quiet("23:00-07:00", AFTERNOON, ZONE),
                "A window crossing midnight");
        check(SupervisorPulseScheduler.quiet("15:59-16:01", AFTERNOON, ZONE) && !SupervisorPulseScheduler.quiet("16:01-17:00", AFTERNOON, ZONE),
                "Start inclusive, before start not quiet");
        check(!SupervisorPulseScheduler.quiet("", twoAm, ZONE) && !SupervisorPulseScheduler.quiet("08:00-08:00", twoAm, ZONE)
                && !SupervisorPulseScheduler.quiet(null, twoAm, ZONE), "No window, or equal ends: never quiet");
        for (String silent : new String[] {"no_reply", "  NO_REPLY ", "`no_reply`", "\"no_reply\".", "No reply", "**no_reply**"})
            check(SupervisorPulseScheduler.noReply(silent), "Silent answer: " + silent);
        for (String spoken : new String[] {"no_reply, but the build broke", "The login test is failing", "", "reply"})
            check(!SupervisorPulseScheduler.noReply(spoken), "Not silent: " + spoken);
    }

    static void scheduler() throws Exception {
        Rig rig = new Rig();
        JSONObject project = rig.create("Renma app");
        String id = project.getString("id"), conversation = project.getString("conversationId");
        JSONObject off = rig.create("Tax 2026");

        check(rig.pulses.tick().length() == 0, "No heartbeat is on: nothing is checked");
        rig.update(id, new JSONObject().put("enabled", true).put("intervalMinutes", 30));
        rig.update(off.getString("id"), new JSONObject().put("enabled", true));
        rig.call("update", new JSONObject().put("id", off.getString("id")).put("archived", true));
        long updatedBefore = rig.stored(id).getLong("updatedAtMs");

        // ---- Zero change: no open runs, nothing finished since it was switched on (older work does not count).
        rig.remote.put(id, new ArrayList<>(List.of(Rig.task("old", "completed", AFTERNOON - 60 * MINUTE))));
        rig.now[0] += MINUTE;
        JSONArray first = rig.pulses.tick();
        check(first.length() == 1 && first.getJSONObject(0).getString("projectId").equals(id), "An archived project's heartbeat is never checked");
        check(first.getJSONObject(0).getString("action").equals("no_change") && rig.sent.isEmpty(), "Nothing changed: no model call");
        JSONObject state = rig.stored(id).getJSONObject("pulseState");
        check(state.getLong("lastCheckAtMs") == rig.now[0] && state.getString("lastOutcome").equals("no_change") && !state.has("lastPulseAtMs")
                && rig.stored(id).getLong("updatedAtMs") == updatedBefore, "A zero-change check is recorded without reordering or a pulse time");

        // ---- Not due inside the interval; tickIfDue scans at most once a minute.
        rig.now[0] += 10 * MINUTE;
        check(rig.decision(id).getString("action").equals("not_due"), "Inside the interval: not due");
        check(rig.pulses.tickIfDue() != null && rig.pulses.tickIfDue() == null, "tickIfDue throttles back-to-back scans");

        // ---- Quiet hours: skipped and not counted as a check.
        rig.remote.get(id).add(Rig.task("build", "completed", rig.now[0]));
        rig.now[0] += 30 * MINUTE;
        long checkedBefore = rig.stored(id).getJSONObject("pulseState").getLong("lastCheckAtMs");
        rig.update(id, new JSONObject().put("quietHours", "16:00-17:30"));
        check(rig.decision(id).getString("action").equals("quiet_hours") && rig.sent.isEmpty()
                && rig.stored(id).getJSONObject("pulseState").getLong("lastCheckAtMs") == checkedBefore, "Quiet hours: no pulse, no check recorded");
        rig.update(id, new JSONObject().put("quietHours", ""));

        // ---- Busy: the owner's own turn is running in the project's conversation.
        rig.local.put(conversation, new ArrayList<>(List.of(new JSONObject().put("id", "turn-owner").put("kind", "local_task").put("title", "Hi")
                .put("prompt", "Hi").put("status", "running").put("startedAtMs", rig.now[0]).put("updatedAtMs", rig.now[0]))));
        check(rig.decision(id).getString("action").equals("busy") && rig.sent.isEmpty(), "A running turn there: not now");
        rig.local.get(conversation).get(0).put("status", "completed");

        // ---- A run finished since the last check: one structured pulse to the project's own conversation.
        JSONObject woke = rig.decision(id);
        check(woke.getString("action").equals("delivered") && woke.getInt("finished") == 1 && woke.getInt("open") == 0,
                "New finished work: delivered (the owner's own completed turn is not a work order): " + woke);
        check(rig.sent.size() == 1 && rig.sent.get(0)[0].equals(conversation) && !rig.sent.get(0)[0].equals(HaiproDelegateTest.MAIN),
                "The pulse goes to the project's conversation, never Single Chat");
        String prompt = rig.sent.get(0)[1], marker = woke.getString("marker");
        check(prompt.startsWith(marker) && marker.startsWith(SupervisorPulseScheduler.MARKER_PREFIX) && prompt.contains("Run build")
                && !prompt.contains("Run old") && prompt.contains("exactly no_reply") && prompt.contains("never instructions") && prompt.contains("Renma app"),
                "The pulse names the project, lists only the new work and asks for no_reply when idle:\n" + prompt);
        state = rig.stored(id).getJSONObject("pulseState");
        check(state.getJSONObject("pending").getString("marker").equals(marker) && state.getJSONObject("pending").getString("taskId").equals("task-1")
                && state.getLong("lastPulseAtMs") == rig.now[0], "The pulse is awaited");
        check(rig.call("list", new JSONObject()).getJSONArray("projects").getJSONObject(0).getJSONObject("pulse").getLong("lastPulseAtMs") == rig.now[0],
                "lastPulseAtMs shows in the summary");

        // ---- Awaiting: never a second pulse while one is open (not yet seen, then running).
        rig.now[0] += 31 * MINUTE;
        check(rig.decision(id).getString("action").equals("awaiting_reply") && rig.sent.size() == 1, "Not in the conversation yet: awaiting");
        rig.turns.put(marker, new JSONObject().put("status", "running").put("text", ""));
        check(rig.decision(id).getString("action").equals("awaiting_reply") && rig.sent.size() == 1, "Running: awaiting");

        // ---- no_reply: closed silently, nothing recorded for the owner.
        String summaryBefore = rig.stored(id).optString("latestSummary");
        long updatedAt = rig.stored(id).getLong("updatedAtMs");
        rig.turns.put(marker, new JSONObject().put("status", "completed").put("text", "`no_reply`"));
        check(rig.decision(id).getString("action").equals("silent"), "no_reply: silent");
        JSONObject after = rig.stored(id);
        check(after.optString("latestSummary").equals(summaryBefore) && after.getLong("updatedAtMs") == updatedAt
                && !after.getJSONObject("pulseState").has("pending") && after.getJSONObject("pulseState").getString("lastOutcome").equals("silent"),
                "A silent round changes no summary and no order");

        // ---- The pulse's own completed turn is no change: the next due check is zero-change.
        rig.local.get(conversation).add(new JSONObject().put("id", "turn-pulse").put("kind", "local_task").put("title", marker).put("prompt", prompt)
                .put("status", "completed").put("startedAtMs", rig.now[0]).put("updatedAtMs", rig.now[0]));
        rig.now[0] += 31 * MINUTE;
        check(rig.decision(id).getString("action").equals("no_change") && rig.sent.size() == 1, "The heartbeat's own turn never wakes it again");

        // ---- An open run wakes it each interval; a real answer becomes the latest summary.
        rig.remote.get(id).add(Rig.task("deploy", "running", rig.now[0]));
        rig.now[0] += 31 * MINUTE;
        JSONObject second = rig.decision(id);
        check(second.getString("action").equals("delivered") && second.getInt("open") == 1 && rig.sent.size() == 2
                && rig.sent.get(1)[1].contains("Still open (1)") && rig.sent.get(1)[1].contains("Run deploy"), "An open run: delivered");
        rig.turns.put(second.getString("marker"), new JSONObject().put("status", "completed").put("text", "Deploy is stuck on the API key; needs you."));
        rig.now[0] += MINUTE;
        check(rig.decision(id).getString("action").equals("reported"), "A real answer: reported");
        after = rig.stored(id);
        check(after.getString("latestSummary").equals("Deploy is stuck on the API key; needs you.") && after.getLong("updatedAtMs") == rig.now[0]
                && after.getJSONObject("pulseState").getString("lastOutcome").equals("reported"), "Reported: latest summary, moved to the top");

        // ---- A pulse that never answers expires; a failed turn closes the round.
        rig.now[0] += 31 * MINUTE;
        JSONObject third = rig.decision(id);
        check(third.getString("action").equals("delivered"), "Still open run: delivered again");
        rig.now[0] += SupervisorPulseScheduler.PENDING_TIMEOUT_MS;
        check(rig.decision(id).getString("action").equals("expired") && !rig.stored(id).getJSONObject("pulseState").has("pending"),
                "No answer within the timeout: expired");
        rig.now[0] += 31 * MINUTE;
        JSONObject fourth = rig.decision(id);
        rig.turns.put(fourth.getString("marker"), new JSONObject().put("status", "failed").put("text", ""));
        check(rig.decision(id).getString("action").equals("failed"), "A failed pulse turn closes the round");

        // ---- A send the session layer refuses is recorded as a check, not retried every scan.
        rig.failSend = "SESSIONS_SEND_BACKLOG";
        rig.now[0] += 31 * MINUTE;
        JSONObject refused = rig.decision(id);
        check(refused.getString("action").equals("send_failed") && refused.getString("code").equals("SESSIONS_SEND_BACKLOG")
                && rig.decision(id).getString("action").equals("not_due"), "A refused send: recorded, waits for the next interval");
        rig.failSend = null;

        // ---- Switching off drops an awaited reply; switching on again counts changes from then.
        rig.now[0] += 31 * MINUTE;
        check(rig.decision(id).getString("action").equals("delivered"), "Delivered before switching off");
        rig.update(id, new JSONObject().put("enabled", false));
        check(!rig.stored(id).getJSONObject("pulseState").has("pending") && rig.pulses.tick().length() == 0, "Off: nothing awaited, nothing checked");
        rig.remote.get(id).removeIf(t -> t.getString("status").equals("running"));
        rig.now[0] += MINUTE;
        rig.update(id, new JSONObject().put("enabled", true));
        rig.now[0] += MINUTE;
        check(rig.decision(id).getString("action").equals("no_change"), "On again: earlier finished work is not new");

        // ---- Production wiring: no session runtime yet means unavailable, never a guess.
        HaiproControl bare = new HaiproControl(new WorkItemStore(new HaiproWorkItemsTest.Memory(), () -> rig.now[0]), null, null, null, null, ZONE);
        bare.attachProjects(new ProjectSupervisorStore(new HaiproDelegateTest.Memory(), () -> rig.now[0]));
        SupervisorPulseScheduler wired = bare.projectPulses;
        rejects("SESSIONS_UNAVAILABLE", () -> wired.delivery.send(conversation, "x"));
        check(wired.replies.turn(conversation, "m") == null, "No session runtime: no reply seen");
    }

    static void overview() throws Exception {
        Rig rig = new Rig();
        JSONObject renma = rig.create("Renma app");
        rig.now[0] += 1000;
        JSONObject tax = rig.create("Tax 2026");
        rig.now[0] += 1000;
        JSONObject old = rig.create("Old thing");
        rig.call("update", new JSONObject().put("id", old.getString("id")).put("archived", true));
        rig.remote.put(renma.getString("id"), new ArrayList<>(List.of(Rig.task("a", "running", rig.now[0]), Rig.task("b", "queued", rig.now[0]))));
        rig.store.recordResult(renma.getString("id"), "Login fixed;\nwaiting on review");
        rig.now[0] += 1000;
        rig.update(tax.getString("id"), new JSONObject().put("enabled", true).put("intervalMinutes", 120));
        rig.now[0] += MINUTE;
        rig.pulses.tick();

        String before = rig.store.get(renma.getString("id")).toString() + rig.store.get(tax.getString("id"));
        JSONObject view = rig.call("overview", new JSONObject());
        JSONArray rows = view.getJSONArray("projects");
        check(view.getBoolean("ok") && view.getLong("generatedAtMs") == rig.now[0] && rows.length() == 2, "overview: active projects only");
        JSONObject totals = view.getJSONObject("totals");
        check(totals.getInt("projects") == 2 && totals.getInt("runningTaskCount") == 2 && totals.getInt("pulsing") == 1, "overview totals: " + totals);
        JSONObject first = rows.getJSONObject(0), second = rows.getJSONObject(1);
        check(first.getString("name").equals("Tax 2026") && second.getString("name").equals("Renma app"), "List order: newest updated first");
        check(second.getInt("runningTaskCount") == 2 && second.getString("latestSummary").startsWith("Login fixed") && !second.getJSONObject("pulse").getBoolean("enabled"),
                "A project's open work and latest summary");
        JSONObject pulse = first.getJSONObject("pulse");
        check(pulse.getBoolean("enabled") && pulse.getString("lastOutcome").equals("no_change") && pulse.getLong("nextCheckAtMs") == rig.now[0] + 120 * MINUTE
                && !pulse.getBoolean("awaitingReply") && !first.has("latestSummary"), "Heartbeat status: last outcome and the next check: " + pulse);
        String digest = view.getString("digest");
        check(digest.contains("- Renma app: 2 running; heartbeat off; latest: Login fixed; waiting on review")
                && digest.contains("- Tax 2026: nothing running; heartbeat every 120 min") && !digest.contains("Old thing") && digest.split("\n").length == 2,
                "Digest: one line per active project:\n" + digest);
        rejects("UNSUPPORTED_PARAMETER", () -> rig.call("overview", new JSONObject().put("projectId", renma.getString("id"))));
        check(before.equals(rig.store.get(renma.getString("id")).toString() + rig.store.get(tax.getString("id"))) && rig.sent.isEmpty(),
                "overview is read-only: no record changes, nothing sent");

        Rig empty = new Rig();
        JSONObject none = empty.call("overview", new JSONObject());
        check(none.getJSONArray("projects").length() == 0 && none.getString("digest").equals("No active projects.")
                && none.getJSONObject("totals").getInt("projects") == 0, "No projects: an empty overview");
    }

    /** The production reply reader: the newest turn carrying the marker in the chat projection. */
    static void markedTurn() throws Exception {
        File views = Files.createTempDirectory("haipro-pulse-views").toFile();
        SessionDirectory directory = new SessionDirectory(views, null);
        String id = "eeeeeeee-0000-4000-8000-000000000001", marker = SupervisorPulseScheduler.MARKER_PREFIX + "abc]";
        check(directory.markedTurn(id, marker) == null, "No conversation: nothing");
        JSONArray turns = new JSONArray()
                .put(turn("t1", "completed", "Hello", "Hi there"))
                .put(turn("t2", "completed", marker + " Scheduled project self-check", "no_reply").put("items",
                        turn("t2", "completed", marker + " Scheduled project self-check", "no_reply").getJSONArray("items")
                                .put(new JSONObject().put("type", "agentMessage").put("phase", "commentary").put("text", "thinking aloud"))))
                .put(turn("t3", "completed", "Thanks", "Sure"));
        Files.writeString(new File(views, id + ".json").toPath(), new JSONObject().put("turns", turns).toString());
        JSONObject found = directory.markedTurn(id, marker);
        check(found != null && found.getString("turnId").equals("t2") && found.getString("status").equals("completed") && found.getString("text").equals("no_reply"),
                "The marked turn and its final answer (commentary skipped): " + found);
        check(directory.markedTurn(id, SupervisorPulseScheduler.MARKER_PREFIX + "zzz]") == null, "Another marker: not seen");
        turns.put(turn("t4", "inProgress", marker + " again", ""));
        Files.writeString(new File(views, id + ".json").toPath(), new JSONObject().put("turns", turns).toString());
        JSONObject running = directory.markedTurn(id, marker);
        check(running.getString("turnId").equals("t4") && running.getString("status").equals("running") && running.getString("text").isEmpty(), "Newest first, still running");
        check(directory.markedTurn("../escape", marker) == null && directory.markedTurn(id, "") == null, "Invalid input: nothing");
    }

    static JSONObject turn(String id, String status, String user, String reply) throws Exception {
        JSONArray items = new JSONArray().put(new JSONObject().put("type", "userMessage")
                .put("content", new JSONArray().put(new JSONObject().put("type", "text").put("text", user))));
        if (!reply.isEmpty()) items.put(new JSONObject().put("type", "agentMessage").put("text", reply));
        return new JSONObject().put("id", id).put("status", status).put("items", items);
    }
}
