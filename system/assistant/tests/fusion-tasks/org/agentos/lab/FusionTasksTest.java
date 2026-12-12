// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/** FM-1 broker host test (test-fusion-tasks-host.sh): FusionTasks, FusionTaskSources, FusionLedger, FusionTaskActions. */
public final class FusionTasksTest {
    private static int checks;
    static final long NOW = 1_765_339_440_000L; // 2025-12-10T04:04:00Z
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        checks++;
        System.out.println("  ok   " + message);
    }

    interface Body { void run() throws Exception; }

    static void rejects(String code, Body body) {
        try {
            body.run();
        } catch (Throwable t) {
            check(code.equals(t.getMessage()), "refused with " + code + " (got " + t + ")");
            return;
        }
        throw new AssertionError("expected " + code);
    }

    static File tempDir() throws Exception {
        File dir = Files.createTempDirectory("fusion-tasks").toFile();
        dir.deleteOnExit();
        return dir;
    }

    static void write(File file, String text) throws Exception {
        file.getParentFile().mkdirs();
        Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    /** A TaskBroker task directory. */
    static File task(File tasks, long id, JSONObject request, JSONObject state, boolean ready, String done) throws Exception {
        File dir = new File(tasks, Long.toString(id));
        write(new File(dir, "request.json"), request.put("id", Long.toString(id)).toString());
        if (state != null) write(new File(dir, "state.json"), state.put("id", Long.toString(id)).toString());
        if (ready) write(new File(dir, "ready"), "1");
        if (done != null) write(new File(dir, "done"), done);
        return dir;
    }

    static JSONObject byId(JSONArray tasks, String id) throws Exception {
        for (int i = 0; i < tasks.length(); i++) if (id.equals(tasks.getJSONObject(i).getString("id"))) return tasks.getJSONObject(i);
        return null;
    }

    public static void main(String[] args) throws Exception {
        String snapshotOut = args.length > 0 ? args[0] : null;
        mappingTable();
        phoneTasks();
        groupAlerts(snapshotOut);
        delegates();
        ledger();
        actions(snapshotOut);
        answerOnce();
        System.out.println("FusionTasksTest: " + checks + " checks passed");
    }

    private static JSONObject declarativeGroup(String id, String phase, long until, String turn) throws Exception {
        JSONArray members = new JSONArray();
        for (int i = 1; i <= 2; i++) {
            members.put(new JSONObject().put("brokerTaskId", Long.toString(NOW - i))
                    .put("threadId", "th-" + i).put("turnId", i == 1 ? "turn-1" : turn));
        }
        return new JSONObject().put("groups", new JSONArray().put(new JSONObject().put("groupId", id)
                .put("generation", 2).put("phase", phase).put("expiresAtMs", until).put("deferDone", true)
                .put("createdAtMs", NOW - 5_000).put("finishedAtMs", NOW).put("members", members).put("summary", "one difference")));
    }

    static void groupAlerts(String snapshotOut) throws Exception {
        File root = tempDir();
        String a = Long.toString(NOW - 1), b = Long.toString(NOW - 2);
        for (int i = 1; i <= 2; i++) {
            File dir = task(root, NOW - i, new JSONObject().put("conversationId", "th-" + i),
                    new JSONObject().put("state", i == 1 ? "running" : "completed").put("updatedAt", NOW), true, i == 1 ? null : "completed");
            write(new File(dir, "runtime-info.json"), new JSONObject().put("threadId", "th-" + i)
                    .put("turnId", "turn-" + i).put("taskId", Long.toString(NOW - i)).toString());
        }
        FusionTaskActions actions = new FusionTaskActions(new FusionLedger(FusionLedger.memory(), () -> NOW, ZONE), () -> NOW);
        actions.addSource(new FusionTaskSources.PhoneTasks(root, null, null, null));
        JSONArray initial = actions.refresh();
        check(initial.length() == 2 && !byId(initial, a).has("turnId"), "no runtime metadata fetched before grouping");
        actions.groupSource(() -> declarativeGroup("g1", "waiting", NOW + 1000, "turn-2"));
        JSONArray pending = actions.refresh();
        check("turn-1".equals(byId(pending, a).getString("turnId")), "authoritative phone turn for grouping");
        JSONObject left = byId(pending, a).getJSONObject("groupDisposition");
        JSONObject right = byId(pending, b).getJSONObject("groupDisposition");
        JSONArray acknowledgements = new JSONArray().put(left).put(right);
        check(LiveGroupAlerts.matches(pending, acknowledgements, "g1", 2, NOW), "same two bindings and generation confirmed");
        check(!LiveGroupAlerts.matches(pending, new JSONArray().put(left).put(left), "g1", 2, NOW), "one ACK cannot impersonate two");
        check(!LiveGroupAlerts.matches(pending, acknowledgements, "g1", 1, NOW), "no cross-generation ACK");
        check(!LiveGroupAlerts.matches(pending, acknowledgements, "g1", 2, NOW + 1000), "expired ACK");
        check(!byId(pending, b).getBoolean("hidden") && !byId(pending, a).getBoolean("hidden"), "membership does not hide an open question");
        actions.groupSource(() -> declarativeGroup("g1", "waiting", NOW + 1000, "other"));
        check(!byId(actions.refresh(), a).has("groupDisposition"), "stale turn leaves both members alone");
        actions.groupSource(() -> declarativeGroup("g1", "waiting", NOW, "turn-2"));
        check(!byId(actions.refresh(), a).has("groupDisposition"), "expired lease leaves both members alone");
        actions.groupSource(() -> { throw new java.io.IOException("gone"); });
        check(actions.refresh().toString().equals(initial.toString()), "unavailable capability service keeps native feed");
        actions.groupSource(() -> declarativeGroup("g1", "stopped", NOW + 1000, "turn-2"));
        check(!byId(actions.refresh(), a).has("groupDisposition"), "stopping the group removes overrides");
        actions.groupSource(() -> declarativeGroup("g1", "partial", NOW + 1000, "turn-2"));
        JSONArray partial = actions.refresh();
        check(byId(partial, "live-group:g1").getString("title").contains("部分"), "partial result identified");
        actions.groupSource(() -> declarativeGroup("g1", "finished", NOW + 1000, "turn-2"));
        JSONArray done = actions.refresh();
        JSONObject summary = byId(done, "live-group:g1");
        check(done.length() == 3 && summary.getJSONObject("result").getString("text").contains("one difference"),
                "one reusable group result row");
        check(summary.getString("threadId").equals("th-1") && "workspace".equals(summary.getString("source")), "old-client-compatible source and deep link");
        check(done.toString().equals(actions.refresh().toString()), "same group does not generate another alert");
        if (snapshotOut != null) {
            JSONObject snap = new JSONObject().put("schema", "haipro.fusion-feed/1").put("seq", 1).put("at", NOW)
                    .put("boot", "g1").put("tasks", done).put("counts", FusionTasks.counts(done));
            write(new File(snapshotOut + ".group"), snap.toString());
        }
    }

    // ------------------------------------------------------------------ §1.3 table, row by row

    static void mappingTable() throws Exception {
        System.out.println("== mapping table (contract §1.3)");
        check("running".equals(FusionTasks.phoneState("queued", false)), "task queued -> running");
        check("running".equals(FusionTasks.phoneState("running", false)), "task running -> running");
        check("needs".equals(FusionTasks.phoneState("running", true)), "task running with an open question -> needs");
        check("needs".equals(FusionTasks.phoneState("needs_user", false)), "task needs_user -> needs");
        check("done".equals(FusionTasks.phoneState("completed", false)), "task completed -> done");
        check("done".equals(FusionTasks.phoneState("done", false)), "task done -> done");
        check("failed".equals(FusionTasks.phoneState("failed", false)), "task failed -> failed");
        check("stopped".equals(FusionTasks.phoneState("cancelled", false)), "task cancelled -> stopped");
        check(FusionTasks.phoneState("weird", false) == null && FusionTasks.phoneState(null, true) == null, "unknown task state -> left out");
        check("running".equals(FusionTasks.delegateState("queued")) && "running".equals(FusionTasks.delegateState("running")), "delegate queued/running -> running");
        check("done".equals(FusionTasks.delegateState("completed")), "delegate completed -> done");
        check("failed".equals(FusionTasks.delegateState("failed")) && "failed".equals(FusionTasks.delegateState("start_failed")), "delegate failed/start_failed -> failed");
        check("stopped".equals(FusionTasks.delegateState("cancelled")), "delegate cancelled -> stopped");
        check(FusionTasks.delegateState("paused") == null, "unknown delegate status -> left out");

        JSONObject ask = FusionTasks.questionNeeds("k-1", "phone/askUser",
                new JSONObject().put("question", "要把修复推送到 PR #148 吗？").put("options", new JSONArray().put("推送").put("先别")));
        check(ask.getString("text").equals("要把修复推送到 PR #148 吗？"), "R11: the needs text is the question verbatim");
        check(ask.getBoolean("answerable") && ask.getJSONArray("options").length() == 2
                && "o0".equals(ask.getJSONArray("options").getJSONObject(0).getString("id"))
                && ask.getJSONArray("options").getJSONObject(0).getBoolean("primary")
                && "先别".equals(ask.getJSONArray("options").getJSONObject(1).getString("label")), "ask_user options become o0.. with labels verbatim");
        JSONObject four = FusionTasks.questionNeeds("k-2", "phone/askUser", new JSONObject().put("question", "q")
                .put("options", new JSONArray().put("a").put("b").put("c").put("d")));
        check(!four.getBoolean("answerable"), "more than three options -> answerable false");
        JSONObject confirm = FusionTasks.questionNeeds("k-3", "phone/confirmAction", new JSONObject().put("title", "确认付款 ¥32").put("facts", new JSONArray()));
        check(!confirm.getBoolean("answerable") && confirm.getString("text").equals("确认付款 ¥32"), "confirm_action (editable facts) -> answerable false, title verbatim");
        JSONObject proposal = FusionTasks.proposalNeeds("17", "Event wake", Map.of());
        check(proposal.getString("askId").equals("proposal:17") && proposal.getJSONArray("options").length() == 3
                && "approve".equals(proposal.getJSONArray("options").getJSONObject(0).getString("id"))
                && "later".equals(proposal.getJSONArray("options").getJSONObject(2).getString("id")), "proposal -> approve / reject / later");

        FusionTasks.Raw long_ = new FusionTasks.Raw("1", "task", "done");
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 1500; i++) text.append("字");
        long_.result = text.toString();
        long_.title = "first line\nsecond line";
        JSONObject t = FusionTasks.task(long_, false, false, false);
        check(t.getJSONObject("result").getString("text").codePointCount(0, t.getJSONObject("result").getString("text").length()) == 1200, "result.text is the first 1200 code points");
        check("first line".equals(t.getString("title")), "title is the first line");
        check(t.isNull("needs") && t.isNull("progress") && t.isNull("threadId"), "done task: no needs, no progress, null thread");
        FusionTasks.Raw running = new FusionTasks.Raw("2", "task", "running");
        running.result = "partial";
        running.progressDone = 9; running.progressTotal = 5;
        JSONObject r = FusionTasks.task(running, false, false, false);
        check(r.isNull("result") && r.getJSONObject("progress").getInt("done") == 5, "running: no result; progress done clamped to total");

        List<JSONObject> rows = new ArrayList<>();
        String[] states = {"stopped", "done", "running", "needs", "failed"};
        for (int i = 0; i < states.length; i++) {
            FusionTasks.Raw raw = new FusionTasks.Raw("t" + i, "task", states[i]);
            raw.updatedAt = i;
            rows.add(FusionTasks.task(raw, false, false, false));
        }
        JSONArray ordered = FusionTasks.order(rows);
        StringBuilder order = new StringBuilder();
        for (int i = 0; i < ordered.length(); i++) order.append(ordered.getJSONObject(i).getString("state")).append(' ');
        check(order.toString().equals("needs running failed done stopped "), "order: needs, running, failed, done, stopped");
        for (int i = 0; i < 70; i++) rows.add(FusionTasks.task(new FusionTasks.Raw("x" + i, "task", "running"), false, false, false));
        check(FusionTasks.order(rows).length() == FusionTasks.MAX_TASKS, "at most 64 tasks");
        JSONObject counts = FusionTasks.counts(ordered);
        check(counts.getInt("running") == 1 && counts.getInt("needs") == 1 && counts.getInt("done") == 1, "counts");
    }

    // ------------------------------------------------------------------ phone tasks from the task directory

    static void phoneTasks() throws Exception {
        System.out.println("== phone tasks and proposals");
        File tasks = tempDir();
        long id = NOW - 60_000;
        task(tasks, id, new JSONObject().put("prompt", "整理今天的邮件\n细节").put("conversationId", "th-run").put("createdAt", NOW - 25_000),
                new JSONObject().put("state", "running").put("prompt", "整理今天的邮件").put("updatedAt", NOW - 1_000), true, null);
        task(tasks, id + 1, new JSONObject().put("prompt", "订明天的会议室").put("conversationId", "th-ask"),
                new JSONObject().put("state", "running").put("updatedAt", NOW - 2_000), true, null);
        task(tasks, id + 2, new JSONObject().put("prompt", "查天气").put("conversationId", "th-done"),
                new JSONObject().put("state", "completed").put("message", "明天晴，最高 12 度。").put("updatedAt", NOW - 3_000), true, "completed");
        task(tasks, id + 3, new JSONObject().put("prompt", "发周报"),
                new JSONObject().put("state", "failed").put("message", "This turn failed. Please retry.").put("updatedAt", NOW - 4_000), true, "failed");
        task(tasks, id + 4, new JSONObject().put("prompt", "x"), new JSONObject().put("state", "cancelled").put("updatedAt", NOW - 5_000), true, "cancelled");
        task(tasks, id + 5, new JSONObject().put("prompt", "event wake prompt line\nmore").put("foreground", "Taku Events").put("conversationId", "th-ev")
                        .put("eventWake", new JSONObject().put("kind", "proposal")).put("permissionMode", "readOnly"),
                new JSONObject().put("state", "needs_user").put("message", "An event wants to start a turn").put("updatedAt", NOW - 6_000), false, null);
        task(tasks, id + 6, new JSONObject().put("prompt", "snoozed").put("eventWake", new JSONObject()),
                new JSONObject().put("state", "needs_user").put("snoozeUntil", NOW + 600_000).put("updatedAt", NOW - 7_000), false, null);
        task(tasks, id + 7, new JSONObject().put("prompt", "sign in"),
                new JSONObject().put("state", "needs_user").put("message", "Sign in to continue.").put("updatedAt", NOW - 8_000), true, "needs_user");
        task(tasks, id + 8, new JSONObject().put("prompt", "ctl").put("kind", "agent_control"),
                new JSONObject().put("state", "running").put("updatedAt", NOW), true, null);
        task(tasks, NOW - 7 * 3_600_000L, new JSONObject().put("prompt", "old"),
                new JSONObject().put("state", "completed").put("updatedAt", NOW - 7 * 3_600_000L), true, "completed");
        task(tasks, NOW - 30 * 3_600_000L, new JSONObject().put("prompt", "ancient"),
                new JSONObject().put("state", "running").put("updatedAt", NOW), true, null);
        File half = new File(tasks, Long.toString(id + 9));
        write(new File(half, "request.json"), "{\"prompt\":\"half\"}");
        write(new File(half, "state.json"), "{\"state\":\"runn");
        write(new File(tasks, "not-a-task"), "x");

        JSONObject[] events = {null};
        String[] responded = {null, null};
        FusionTaskSources.PhoneTasks phone = new FusionTaskSources.PhoneTasks(tasks,
                () -> new JSONObject().put("requests", new JSONArray().put(new JSONObject().put("key", "q-19").put("method", "phone/askUser")
                        .put("params", new JSONObject().put("threadId", "th-ask").put("turnId", "u")
                                .put("arguments", new JSONObject().put("question", "用 3 楼还是 5 楼？").put("options", new JSONArray().put("3 楼").put("5 楼")))))),
                (key, payload) -> { responded[0] = key; responded[1] = payload.toString(); return new JSONObject(); },
                input -> { events[0] = input; return new JSONObject().put("ok", true); });
        List<FusionTasks.Raw> raws = phone.read(NOW);
        List<JSONObject> rows = new ArrayList<>();
        for (FusionTasks.Raw raw : raws) rows.add(FusionTasks.task(raw, false, false, false));
        JSONArray listed = FusionTasks.order(rows);
        JSONObject run = byId(listed, Long.toString(id));
        check(run != null && "running".equals(run.getString("state")) && "th-run".equals(run.getString("threadId"))
                && run.getLong("startedAt") == NOW - 25_000 && "整理今天的邮件".equals(run.getString("title")), "running phone task: thread, start, first line as title");
        JSONObject asked = byId(listed, Long.toString(id + 1));
        check(asked != null && "needs".equals(asked.getString("state")) && "q-19".equals(asked.getJSONObject("needs").getString("askId"))
                && asked.getJSONObject("needs").getString("text").equals("用 3 楼还是 5 楼？"), "running + open question of its thread -> needs with the question");
        check(raws.stream().anyMatch(r -> r.id.equals(Long.toString(id + 1)) && r.shownElsewhere)
                && !raws.stream().anyMatch(r -> r.id.equals(Long.toString(id + 7)) && r.shownElsewhere),
                "an open phone question has its own system card: hidden from the notch (needs_user is not)");
        FusionTaskActions withQuestion = new FusionTaskActions(new FusionLedger(FusionLedger.memory(), () -> NOW, ZONE), () -> NOW);
        withQuestion.addSource(phone);
        check(byId(withQuestion.refresh(), Long.toString(id + 1)).getBoolean("hidden")
                && !byId(withQuestion.refresh(), Long.toString(id + 7)).getBoolean("hidden"), "... published as hidden: true");
        withQuestion.close();
        JSONObject done = byId(listed, Long.toString(id + 2));
        check(done != null && "done".equals(done.getString("state")) && "明天晴，最高 12 度。".equals(done.getJSONObject("result").getString("text")), "completed -> done with result");
        check("failed".equals(byId(listed, Long.toString(id + 3)).getString("state")), "failed -> failed");
        check("stopped".equals(byId(listed, Long.toString(id + 4)).getString("state")), "cancelled -> stopped");
        JSONObject ev = byId(listed, Long.toString(id + 5));
        check(ev != null && "event".equals(ev.getString("source")) && "needs".equals(ev.getString("state"))
                && ("proposal:" + (id + 5)).equals(ev.getJSONObject("needs").getString("askId")), "event proposal (no ready) -> source event, needs");
        check(byId(listed, Long.toString(id + 6)) == null, "a snoozed proposal waits off the notch");
        JSONObject sign = byId(listed, Long.toString(id + 7));
        check(sign != null && "needs".equals(sign.getString("state")) && !sign.getJSONObject("needs").getBoolean("answerable")
                && "Sign in to continue.".equals(sign.getJSONObject("needs").getString("text")), "needs_user (sign in) -> needs, not answerable, own words");
        check(byId(listed, Long.toString(id + 8)) == null, "agent_control tasks are left out");
        check(byId(listed, Long.toString(NOW - 7 * 3_600_000L)) == null, "ended tasks older than 6 h are left out");
        check(byId(listed, Long.toString(NOW - 30 * 3_600_000L)) == null, "tasks older than a day are left out");
        check(byId(listed, Long.toString(id + 9)) == null, "a half-written state.json is skipped");
        write(new File(half, "state.json"), "{\"state\":\"running\",\"updatedAt\":" + NOW + "}");
        rows.clear();
        for (FusionTasks.Raw raw : phone.read(NOW)) rows.add(FusionTasks.task(raw, false, false, false));
        check(byId(FusionTasks.order(rows), Long.toString(id + 9)) != null, "... and read once it is complete");

        phone.answer(Long.toString(id + 1), "q-19", "o1");
        check("q-19".equals(responded[0]) && responded[1].contains("\"optionIndex\":1"), "answer to a phone question -> NativeBridge.respond(key, optionIndex)");
        phone.answer(Long.toString(id + 5), "proposal:" + (id + 5), "approve");
        check("confirm".equals(events[0].getString("action")) && events[0].getString("taskId").equals(Long.toString(id + 5))
                && "readOnly".equals(events[0].getString("permissionMode")), "approve -> events/confirm with the request's permission mode");
        phone.answer(Long.toString(id + 5), "proposal:" + (id + 5), "reject");
        check("decline".equals(events[0].getString("action")), "reject -> events/decline");
        phone.answer(Long.toString(id + 5), "proposal:" + (id + 5), "later");
        check("snooze".equals(events[0].getString("action")) && events[0].getInt("delayMinutes") == 60, "later -> events/snooze 60 min");
        rejects("FUSION_ANSWER_UNSUPPORTED", () -> phone.answer(Long.toString(id + 7), "task:" + (id + 7), "o0"));

        // The background workspace's tasks have their own surface: left out.
        File owned = new File(tempDir(), "background-screen-tasks.json");
        write(owned, new JSONArray().put(new JSONObject().put("task", Long.toString(id))).toString());
        check(FusionTaskSources.workspaceTasks(owned).equals(java.util.Set.of(Long.toString(id))), "workspace tasks read from the Assistant's record");
        check(FusionTaskSources.workspaceTasks(new File(owned.getParentFile(), "missing.json")).isEmpty(), "no record: nothing excluded");
        FusionTaskSources.PhoneTasks withWorkspace = new FusionTaskSources.PhoneTasks(tasks, null, null, null, () -> FusionTaskSources.workspaceTasks(owned));
        boolean ownedListed = false;
        for (FusionTasks.Raw raw : withWorkspace.read(NOW)) ownedListed |= raw.id.equals(Long.toString(id));
        check(!ownedListed, "a background-workspace task is not on the notch path");
        rejects("FUSION_OPTION_INVALID", () -> phone.answer(Long.toString(id + 1), "q-19", "approve"));
    }

    static void delegates() throws Exception {
        System.out.println("== Mac delegates");
        JSONObject snapshot = new JSONObject().put("tasks", new JSONObject()
                .put("dg_00000001", new JSONObject().put("taskId", "dg_00000001").put("status", "running").put("title", "修好 PR #148 的 3 个测试")
                        .put("nodeId", "mac-mini").put("nodeLabel", "Mac mini").put("provider", "claude").put("threadId", "th-mac")
                        .put("startedAtMs", NOW - 90_000).put("updatedAt", NOW - 1_000))
                .put("dg_00000002", new JSONObject().put("taskId", "dg_00000002").put("status", "completed").put("title", "t2").put("summary", "All 3 fixed")
                        .put("nodeId", "mac-mini").put("startedAtMs", NOW - 600_000).put("updatedAt", NOW - 60_000).put("finishedAtMs", NOW - 60_000))
                .put("dg_00000003", new JSONObject().put("taskId", "dg_00000003").put("status", "start_failed").put("error", "offline")
                        .put("nodeId", "mbp").put("startedAtMs", NOW - 1_000).put("updatedAt", NOW - 1_000))
                .put("dg_00000004", new JSONObject().put("taskId", "dg_00000004").put("status", "completed")
                        .put("startedAtMs", NOW - 10 * 3_600_000L).put("updatedAt", NOW - 9 * 3_600_000L)));
        List<FusionTasks.Raw> rows = FusionTaskSources.rows(snapshot, NOW);
        JSONArray listed = new JSONArray();
        for (FusionTasks.Raw raw : rows) listed.put(FusionTasks.task(raw, false, false, false));
        JSONObject mac = byId(listed, "dg_00000001");
        check(mac != null && "delegate".equals(mac.getString("source")) && "running".equals(mac.getString("state"))
                && "Mac mini".equals(mac.getJSONObject("origin").getString("nodeLabel")) && "Claude".equals(mac.getJSONObject("origin").getString("agent"))
                && "th-mac".equals(mac.getString("threadId")), "running delegate: node label, agent, local thread");
        check("All 3 fixed".equals(byId(listed, "dg_00000002").getJSONObject("result").getString("text")), "completed delegate -> done with its summary");
        check("failed".equals(byId(listed, "dg_00000003").getString("state")), "start_failed -> failed");
        check(byId(listed, "dg_00000004") == null, "old ended delegate left out");
        FusionTaskSources.MacDelegates source = new FusionTaskSources.MacDelegates(() -> null);
        check(source.read(NOW).isEmpty(), "no delegate manager yet -> no rows");
        rejects("FUSION_ANSWER_UNSUPPORTED", () -> source.answer("dg_00000001", "x", "y"));
    }

    // ------------------------------------------------------------------ ledger: budget (R8), hidden (R10)

    static void ledger() throws Exception {
        System.out.println("== ledger");
        AtomicLong clock = new AtomicLong(NOW);
        FusionLedger.Store store = FusionLedger.memory();
        FusionLedger ledger = new FusionLedger(store, clock::get, ZONE);
        check(ledger.budget().getInt("hourLimit") == 2 && ledger.budget().getInt("hourUsed") == 0, "fresh budget: limit 2, used 0");
        check(ledger.shown("a", "needs", 2), "first needs card of a task is stamped");
        check(!ledger.shown("a", "needs", 2), "the same task's needs card again costs nothing (a Home restart)");
        clock.addAndGet(60_000);
        ledger.shown("b", "hint", null);
        ledger.shown("c", "silenced", null);
        JSONObject budget = ledger.budget();
        check(budget.getInt("hourUsed") == 2 && budget.getInt("dayGrown") == 2 && budget.getInt("daySilenced") == 1, "needs + hint spend the hour, silenced does not");
        FusionLedger restarted = new FusionLedger(store, clock::get, ZONE);
        check(restarted.budget().getInt("hourUsed") == 2 && restarted.budget().getInt("daySilenced") == 1, "R8: the budget survives a broker restart");
        clock.set(NOW + FusionLedger.HOUR_MS - 1);
        check(restarted.budget().getInt("hourUsed") == 2, "just inside the hour: both still count");
        clock.set(NOW + FusionLedger.HOUR_MS);
        check(restarted.budget().getInt("hourUsed") == 1, "at one hour the first stamp leaves the window");
        clock.set(NOW - 30 * 60_000L);
        check(restarted.budget().getInt("hourUsed") == 2, "clock set back 30 min: stamps from the future still count (for at most an hour)");
        clock.set(NOW);
        restarted.shown("d", "needs", 5);
        check(restarted.budget().getInt("hourLimit") == 5, "Home's reported hourLimit is published");
        restarted.shown("d", "needs", 0);
        check(restarted.budget().getInt("hourLimit") == 0, "hourLimit 0 (unlimited) is kept, even on a repeated stamp");
        // Midnight in Asia/Shanghai: 16:00Z.
        long beforeMidnight = java.time.ZonedDateTime.of(2025, 12, 10, 23, 59, 0, 0, ZONE).toInstant().toEpochMilli();
        clock.set(beforeMidnight);
        int grownBefore = restarted.budget().getInt("dayGrown");
        check(grownBefore >= 3, "day counts before midnight");
        clock.set(beforeMidnight + 120_000);
        check(restarted.budget().getInt("dayGrown") == 0 && restarted.budget().getInt("daySilenced") == 0, "day counts restart at local midnight");

        check(restarted.hide("t1") && restarted.hidden("t1"), "hide");
        check(new FusionLedger(store, clock::get, ZONE).hidden("t1"), "R10: hidden survives a restart");
        check(restarted.unhide("t1") && !restarted.hidden("t1"), "unhide");
        check(restarted.answer("ask-1", "t2") && !restarted.answer("ask-1", "t2"), "an ask is answered once");
        check(restarted.ack("t2", clock.get()), "answering acks the task");
        check(!restarted.ack("t2", clock.get() + FusionLedger.ACK_WINDOW_MS + 1), "ack expires after the window");
        restarted.reset("budget");
        check(restarted.budget().getInt("hourUsed") == 0, "reset budget");
        rejects("FUSION_ARGUMENT_INVALID", () -> restarted.shown("x", "loud", null));
        rejects("FUSION_ARGUMENT_INVALID", () -> restarted.reset("everything"));
        FusionLedger broken = new FusionLedger(new FusionLedger.Store() {
            @Override public JSONObject load() throws Exception { throw new java.io.IOException("damaged"); }
            @Override public void save(JSONObject state) throws Exception { throw new java.io.IOException("full"); }
        }, clock::get, ZONE);
        check(broken.shown("z", "needs", null) && broken.budget().getInt("hourUsed") == 1, "an unreadable / unwritable store degrades to memory, never throws");
    }

    // ------------------------------------------------------------------ the group: actions, sections, poller

    static void actions(String snapshotOut) throws Exception {
        System.out.println("== FusionTaskActions");
        AtomicLong clock = new AtomicLong(NOW);
        FusionLedger ledger = new FusionLedger(FusionLedger.memory(), clock::get, ZONE);
        FusionTaskActions group = new FusionTaskActions(ledger, clock::get);
        List<FusionTasks.Raw> fixed = new ArrayList<>();
        FusionTasks.Raw mac = new FusionTasks.Raw("dg_00000009", "delegate", "running");
        mac.title = "Mac run";
        mac.startedAt = NOW - 30_000;
        fixed.add(mac);
        boolean[] fail = {false};
        group.addSource(new FusionTaskSources.Source() {
            @Override public String name() { return "delegate"; }
            @Override public List<FusionTasks.Raw> read(long now) throws Exception {
                if (fail[0]) throw new IllegalStateException("bridge down");
                return fixed;
            }
        });
        group.addSource(new FusionTaskSources.Source() {
            @Override public String name() { return "broken"; }
            @Override public List<FusionTasks.Raw> read(long now) { throw new IllegalStateException("always"); }
        });
        FusionFeed feed = new FusionFeed(bytes -> true);
        group.start(feed);
        JSONArray listed = group.refresh();
        check(listed.length() == 1 && "dg_00000009".equals(listed.getJSONObject(0).getString("id")), "a throwing source is left out, the others are listed");

        JSONObject injected = group.control("fusion/task/inject", new JSONObject().put("state", "needs").put("title", "推送 PR #148")
                .put("needs", new JSONObject().put("text", "要把修复推送到 PR #148 吗？").put("options", new JSONArray().put("批准").put("拒绝"))), null);
        JSONObject probe = injected.getJSONObject("task");
        String probeId = probe.getString("id");
        check("probe".equals(probe.getString("source")) && probeId.startsWith("probe-"), "inject -> source probe");
        String askId = probe.getJSONObject("needs").getString("askId");
        rejects("FUSION_OPTION_INVALID", () -> group.control("fusion/task/answer", new JSONObject().put("taskId", probeId).put("askId", askId).put("optionId", "o7"), null));
        rejects("FUSION_ASK_STALE", () -> group.control("fusion/task/answer", new JSONObject().put("taskId", probeId).put("askId", "other").put("optionId", "o0"), null));
        JSONObject answered = group.control("fusion/task/answer", new JSONObject().put("taskId", probeId).put("askId", askId).put("optionId", "o0"), null);
        check("o0".equals(answered.getJSONObject("answer").getString("optionId")), "answer recorded");
        rejects("FUSION_ASK_CLOSED", () -> group.control("fusion/task/answer", new JSONObject().put("taskId", probeId).put("askId", askId).put("optionId", "o1"), null));
        JSONObject got = group.control("fusion/task/get", new JSONObject().put("taskId", probeId), null);
        check(got.getJSONObject("answer").getString("askId").equals(askId) && "running".equals(got.getJSONObject("task").getString("state"))
                && got.getJSONObject("task").getBoolean("ack"), "get shows the answer; the probe runs again, acked");
        clock.addAndGet(FusionLedger.ACK_WINDOW_MS + 1);
        check(!byId(group.refresh(), probeId).getBoolean("ack"), "ack leaves after its window");

        group.control("fusion/task/hide", new JSONObject().put("taskId", probeId), null);
        check(byId(group.refresh(), probeId).getBoolean("hidden"), "hide -> hidden true");
        group.control("fusion/task/inject", new JSONObject().put("id", probeId).put("state", "done").put("result", "ok"), null);
        JSONObject after = byId(group.refresh(), probeId);
        check(after.getBoolean("hidden") && "done".equals(after.getString("state")), "R10: an update after hiding does not bring it back");
        group.control("fusion/task/unhide", new JSONObject().put("taskId", probeId), null);
        check(!byId(group.refresh(), probeId).getBoolean("hidden"), "unhide");

        JSONObject young = group.control("fusion/task/inject", new JSONObject().put("state", "running").put("ageMs", 5_000).put("title", "young"), null);
        String youngId = young.getJSONObject("task").getString("id");
        check(young.getJSONObject("task").getLong("startedAt") == clock.get() - 5_000, "ageMs sets startedAt");
        group.control("fusion/task/track", new JSONObject().put("taskId", youngId), null);
        check(byId(group.refresh(), youngId).getBoolean("tracked"), "track -> tracked");
        JSONObject opened = group.control("fusion/task/open", new JSONObject().put("taskId", probeId), null);
        check("done".equals(opened.getString("state")) && byId(group.refresh(), probeId).getBoolean("hidden"), "opening an ended task hides it from the notch");
        rejects("FUSION_TASK_NOT_FOUND", () -> group.control("fusion/task/get", new JSONObject().put("taskId", "nope"), null));
        rejects("FUSION_ARGUMENT_INVALID", () -> group.control("fusion/task/inject", new JSONObject().put("state", "sleeping"), null));
        rejects("FUSION_ARGUMENT_INVALID", () -> group.control("fusion/task/inject", new JSONObject().put("state", "running").put("id", "dg_1"), null));

        JSONObject shown = group.control("fusion/notch/shown", new JSONObject().put("taskId", youngId).put("kind", "needs").put("hourLimit", 2), null);
        check(shown.getBoolean("recorded") && shown.getJSONObject("budget").getInt("hourUsed") == 1, "notch/shown spends the budget");
        check(!group.control("fusion/notch/shown", new JSONObject().put("taskId", youngId).put("kind", "needs"), null).getBoolean("recorded"), "... once per task");
        check(group.control("fusion/ledger/get", new JSONObject(), null).getJSONArray("stamps").length() == 1, "ledger/get lists the stamps");
        check(group.control("fusion/ledger/reset", new JSONObject(), null).getJSONObject("budget").getInt("hourUsed") == 0, "ledger/reset");

        // Snapshot through the feed: the sections are there and valid (the script checks the schema).
        long seq = feed.seq();
        group.control("fusion/task/inject", new JSONObject().put("state", "running").put("title", "for the feed"), null);
        JSONObject current = feed.await(seq, 2_000);
        for (int i = 0; i < 40 && !current.has("tasks"); i++) current = feed.await(current.getLong("seq"), 200);
        check(current.has("tasks") && current.has("counts") && current.has("budget"), "the feed carries tasks, counts, budget");
        if (snapshotOut != null) write(new File(snapshotOut), current.toString());

        int removed = group.control("fusion/task/clear", new JSONObject(), null).getInt("removed");
        check(removed == 3, "clear removes every probe");
        check(group.polling(), "a running delegate keeps the poller on");
        fail[0] = true;
        group.refresh();
        check(!group.polling(), "no open task, no probe, no ack: the poller sleeps until a signal");
        check(group.control("fusion/task/list", new JSONObject(), null).getJSONArray("tasks").length() == 0, "list after clear");

        // Hooks other groups call by name.
        FusionActions.callHook("task.track", new JSONObject().put("taskId", "dg_00000009"));
        check(ledger.tracked("dg_00000009"), "hook task.track");
        FusionActions.callHook("task.ack", new JSONObject().put("taskId", "dg_00000009"));
        check(ledger.ack("dg_00000009", clock.get()), "hook task.ack");
        group.close();
        feed.close();
        FusionActions.resetForTest();
    }

    // ------------------------------------------------------------------ one answer: claim first, deliver second

    static void answerOnce() throws Exception {
        System.out.println("== answer once (claim before delivery)");
        AtomicLong clock = new AtomicLong(NOW);
        FusionLedger.Store store = FusionLedger.memory();
        FusionLedger ledger = new FusionLedger(store, clock::get, ZONE);
        FusionTaskActions group = new FusionTaskActions(ledger, clock::get);
        FusionTasks.Raw ev = new FusionTasks.Raw("ev_1", "event", "needs");
        ev.title = "invoice";
        ev.startedAt = NOW - 1_000;
        ev.needs = FusionTasks.proposalNeeds("ev_1", "新邮件：发票已到", java.util.Map.of("approve", "批".repeat(200)));
        check(ev.needs.getJSONArray("options").getJSONObject(0).getString("label").codePointCount(0, 80) <= 80
                && ev.needs.getJSONArray("options").getJSONObject(0).getString("label").length() <= 80, "proposal labels are cut like the text");
        int[] delivered = {0};
        boolean[] refuse = {true};
        boolean[] ledgerSawClaim = {false};
        group.addSource(new FusionTaskSources.Source() {
            @Override public String name() { return "event"; }
            @Override public List<FusionTasks.Raw> read(long now) { return List.of(ev); }
            @Override public JSONObject answer(String taskId, String askId, String optionId) {
                if (refuse[0]) throw new IllegalStateException("EVENT_BUSY");
                ledgerSawClaim[0] = ledger.answered(askId);
                delivered[0]++;
                return new JSONObject().put("ok", true);
            }
        });
        group.refresh();
        JSONObject spec = new JSONObject().put("taskId", "ev_1").put("askId", "proposal:ev_1").put("optionId", "approve");
        rejects("EVENT_BUSY", () -> group.control("fusion/task/answer", spec, null));
        check(!ledger.answered("proposal:ev_1") && delivered[0] == 0, "a source that refuses gives the claim back: the ask is open again");
        refuse[0] = false;
        group.control("fusion/task/answer", spec, null);
        check(delivered[0] == 1 && ledgerSawClaim[0], "the ask is claimed (and written) before the source acts");
        rejects("FUSION_ASK_CLOSED", () -> group.control("fusion/task/answer", spec, null));
        check(delivered[0] == 1, "a repeat (the task still lists the ask) is closed, not delivered again");
        FusionTaskActions restarted = new FusionTaskActions(new FusionLedger(store, clock::get, ZONE), clock::get);
        restarted.addSource(new FusionTaskSources.Source() {
            @Override public String name() { return "event"; }
            @Override public List<FusionTasks.Raw> read(long now) { return List.of(ev); }
            @Override public JSONObject answer(String taskId, String askId, String optionId) { delivered[0]++; return new JSONObject(); }
        });
        restarted.refresh();
        rejects("FUSION_ASK_CLOSED", () -> restarted.control("fusion/task/answer", spec, null));
        check(delivered[0] == 1, "a replayed button after a broker restart finds the ask closed (durable claim)");
        group.close();
        restarted.close();
        FusionActions.resetForTest();
    }
}
