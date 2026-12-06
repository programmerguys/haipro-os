package org.agentos.lab;

import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro life pulse ({@code pulse/*}), long-term goals ({@code goals/*}) through the real {@link HaiproControl},
 * and the hook list's "last triggered" times on the event bus that HaiPro Pulse's Hooks tab reads.
 */
public final class HaiproPulseGoalsTest {
    private static int checks;
    static final AtomicLong clock = new AtomicLong(1_800_000_000_000L);
    static final String THREAD = "aaaaaaaa-0000-4000-8000-000000000001";

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    interface Action { void run() throws Exception; }

    static void rejects(String code, Action action) throws Exception {
        try { action.run(); }
        catch (IllegalArgumentException | IllegalStateException | SecurityException expected) {
            check(code.equals(expected.getMessage()), "Expected " + code + " but got " + expected.getMessage());
            return;
        }
        throw new AssertionError("Expected rejection " + code);
    }

    static HaiproControl control;

    static JSONObject call(String action, JSONObject args) throws Exception {
        return control.control(new JSONObject(args.toString()).put("op", "haipro").put("action", action));
    }

    public static void main(String[] args) throws Exception {
        WorkItemStore items = new WorkItemStore(new HaiproWorkItemsTest.Memory(), clock::get);
        RemoteNodeBridge remote = new RemoteNodeBridge(() -> null, name -> null, new HaiproWorkItemsTest.Memory(),
                (m, u, h, b) -> { throw new java.io.IOException("offline"); }, clock::get, items);
        control = new HaiproControl(items, new HeartbeatEvaluator(items, ZoneId.of("UTC")), remote, (s, f) -> new JSONObject());
        unavailable();
        HaiproWorkItemsTest.Memory pulseState = new HaiproWorkItemsTest.Memory(), goalState = new HaiproWorkItemsTest.Memory();
        control.pulse = new PulseStore(pulseState, clock::get);
        control.goals = new GoalStore(goalState, clock::get);
        pulse(pulseState);
        goals(goalState);
        hooks();
        skill();
        System.out.println("HaiproPulseGoalsTest passed (" + checks + " checks)");
    }

    static void unavailable() throws Exception {
        check(HaiproControl.ACTIONS.containsAll(java.util.Set.of("pulse/get", "pulse/set")), "pulse actions registered");
        check(HaiproControl.ACTIONS.containsAll(GoalStore.ACTIONS), "every goal action registered");
        rejects("PULSE_UNAVAILABLE", () -> call("pulse/get", new JSONObject()));
        rejects("GOALS_UNAVAILABLE", () -> call("goals/list", new JSONObject()));
        rejects("HAIPRO_ACTION_INVALID", () -> call("goals/archive", new JSONObject()));
    }

    static void pulse(HaiproWorkItemsTest.Memory saved) throws Exception {
        JSONObject empty = call("pulse/get", new JSONObject());
        check(empty.isNull("current") && empty.getJSONArray("history").length() == 0, "no pulse until first set");

        JSONObject first = call("pulse/set", new JSONObject().put("mood", "calm").put("energy", 4).put("scene", "office").put("focus", "ship the release"));
        JSONObject p = first.getJSONObject("pulse");
        check(p.getString("mood").equals("calm") && p.getInt("energy") == 4 && p.getString("source").equals("manual"), "manual by default");
        check(p.getLong("updatedAt") == clock.get() && p.getString("note").isEmpty(), "stamped; unset text is empty");
        check(first.getJSONArray("changed").length() == 4, "four fields changed");
        check(saved.saved.getJSONObject("current").getString("scene").equals("office"), "persisted before published");

        clock.addAndGet(60_000);
        long version = p.getLong("updatedAt");
        JSONObject second = call("pulse/set", new JSONObject().put("energy", 2).put("note", "slept badly").put("source", "agent").put("expectedUpdatedAt", version));
        check(second.getJSONObject("pulse").getString("mood").equals("calm"), "omitted fields keep their value");
        check(second.getJSONObject("pulse").getString("source").equals("agent"), "agent source recorded");
        check(second.getJSONArray("changed").toList().equals(java.util.List.of("note", "energy")), "only changed fields reported");
        rejects("PULSE_STALE", () -> call("pulse/set", new JSONObject().put("mood", "x").put("expectedUpdatedAt", version)));
        clock.addAndGet(1000);
        JSONObject cleared = call("pulse/set", new JSONObject().put("scene", "").put("energy", 0)).getJSONObject("pulse");
        check(cleared.getString("scene").isEmpty() && cleared.getInt("energy") == 0, "empty text and energy 0 clear");

        JSONObject read = call("pulse/get", new JSONObject().put("historyLimit", 2));
        JSONArray history = read.getJSONArray("history");
        check(read.getInt("historyCount") == 3 && history.length() == 2, "history limited on read");
        check(history.getJSONObject(0).getLong("updatedAt") > history.getJSONObject(1).getLong("updatedAt"), "newest first");
        check(history.getJSONObject(1).getString("note").equals("slept badly"), "history holds whole states");

        rejects("PULSE_EMPTY_UPDATE", () -> call("pulse/set", new JSONObject().put("source", "manual")));
        rejects("PULSE_ENERGY_INVALID", () -> call("pulse/set", new JSONObject().put("energy", 6)));
        rejects("PULSE_ENERGY_INVALID", () -> call("pulse/set", new JSONObject().put("energy", 2.5)));
        rejects("PULSE_TEXT_TOO_LONG", () -> call("pulse/set", new JSONObject().put("mood", "m".repeat(PulseStore.MAX_MOOD + 1))));
        rejects("PULSE_FIELD_INVALID", () -> call("pulse/set", new JSONObject().put("focus", 3)));
        rejects("PULSE_SOURCE_INVALID", () -> call("pulse/set", new JSONObject().put("mood", "ok").put("source", "cron")));
        rejects("UNSUPPORTED_PARAMETER", () -> call("pulse/set", new JSONObject().put("mood", "ok").put("weather", "rain")));
        rejects("PULSE_FIELD_INVALID", () -> call("pulse/get", new JSONObject().put("historyLimit", 51)));

        for (int i = 0; i < PulseStore.MAX_HISTORY + 5; i++) { clock.addAndGet(1); call("pulse/set", new JSONObject().put("focus", "step " + i)); }
        check(call("pulse/get", new JSONObject()).getInt("historyCount") == PulseStore.MAX_HISTORY, "history bounded");

        PulseStore reopened = new PulseStore(saved, clock::get);
        check(reopened.get(new JSONObject()).getJSONObject("current").getString("focus").equals("step " + (PulseStore.MAX_HISTORY + 4)), "survives a restart");
    }

    static void goals(HaiproWorkItemsTest.Memory saved) throws Exception {
        JSONObject a = call("goals/add", new JSONObject().put("title", "Run a half marathon").put("milestone", "10 km without stopping").put("progress", 30)).getJSONObject("goal");
        check(a.getString("id").equals("goal_1") && a.getString("state").equals("active") && a.getInt("progress") == 30, "added active");
        clock.addAndGet(1000);
        JSONObject b = call("goals/add", new JSONObject().put("title", "Read 24 books").put("detail", "Two a month")).getJSONObject("goal");
        check(b.getInt("progress") == 0 && b.getString("milestone").isEmpty(), "defaults");
        rejects("GOAL_TITLE_INVALID", () -> call("goals/add", new JSONObject().put("title", "  ")));
        rejects("GOAL_PROGRESS_INVALID", () -> call("goals/add", new JSONObject().put("title", "x").put("progress", 101)));
        rejects("GOAL_TEXT_TOO_LONG", () -> call("goals/add", new JSONObject().put("title", "t".repeat(GoalStore.MAX_TITLE + 1))));
        rejects("UNSUPPORTED_PARAMETER", () -> call("goals/add", new JSONObject().put("title", "x").put("state", "completed")));

        clock.addAndGet(1000);
        JSONObject paused = call("goals/pause", new JSONObject().put("id", a.getString("id"))).getJSONObject("goal");
        check(paused.getString("state").equals("paused") && paused.getLong("pausedAt") == clock.get(), "paused");
        check(call("goals/pause", new JSONObject().put("id", a.getString("id"))).getJSONObject("goal").getLong("updatedAt") == paused.getLong("updatedAt"),
                "pausing again changes nothing");
        JSONObject list = call("goals/list", new JSONObject());
        check(list.getJSONArray("goals").getJSONObject(0).getString("id").equals(b.getString("id")), "active before paused");
        check(list.getJSONObject("counts").getInt("active") == 1 && list.getJSONObject("counts").getInt("paused") == 1, "counts");

        clock.addAndGet(1000);
        JSONObject resumed = call("goals/resume", new JSONObject().put("id", a.getString("id"))).getJSONObject("goal");
        check(resumed.getString("state").equals("active") && resumed.getLong("pausedAt") == 0, "resumed");
        long version = resumed.getLong("updatedAt");
        clock.addAndGet(1000);
        JSONObject edited = call("goals/update", new JSONObject().put("id", a.getString("id")).put("progress", 55).put("milestone", "15 km")
                .put("expectedUpdatedAt", version)).getJSONObject("goal");
        check(edited.getInt("progress") == 55 && edited.getString("milestone").equals("15 km") && edited.getString("title").equals("Run a half marathon"), "partial edit");
        rejects("GOAL_STALE", () -> call("goals/update", new JSONObject().put("id", a.getString("id")).put("progress", 60).put("expectedUpdatedAt", version)));
        rejects("GOAL_EMPTY_UPDATE", () -> call("goals/update", new JSONObject().put("id", a.getString("id"))));

        clock.addAndGet(1000);
        JSONObject done = call("goals/complete", new JSONObject().put("id", a.getString("id")).put("summary", "Finished in 2:05")).getJSONObject("goal");
        check(done.getString("state").equals("completed") && done.getInt("progress") == 100 && done.getLong("completedAt") == clock.get(), "completed");
        check(done.getString("summary").equals("Finished in 2:05"), "summary kept");
        rejects("GOAL_ALREADY_COMPLETED", () -> call("goals/pause", new JSONObject().put("id", a.getString("id"))));
        JSONObject filtered = call("goals/list", new JSONObject().put("state", "completed"));
        check(filtered.getJSONArray("goals").length() == 1 && filtered.getJSONObject("counts").getInt("completed") == 1, "filter by state");
        rejects("GOAL_STATE_INVALID", () -> call("goals/list", new JSONObject().put("state", "done")));

        clock.addAndGet(1000);
        JSONObject reopened = call("goals/resume", new JSONObject().put("id", a.getString("id"))).getJSONObject("goal");
        check(reopened.getString("state").equals("active") && reopened.getLong("completedAt") == 0, "resume undoes completion");

        check(call("goals/get", new JSONObject().put("id", b.getString("id"))).getJSONObject("goal").getString("detail").equals("Two a month"), "get");
        rejects("GOAL_ID_INVALID", () -> call("goals/get", new JSONObject().put("id", "wi_1")));
        rejects("GOAL_NOT_FOUND", () -> call("goals/get", new JSONObject().put("id", "goal_99")));
        check(call("goals/delete", new JSONObject().put("id", b.getString("id"))).getString("deleted").equals(b.getString("id")), "deleted");
        rejects("GOAL_NOT_FOUND", () -> call("goals/delete", new JSONObject().put("id", b.getString("id"))));

        GoalStore again = new GoalStore(saved, clock::get);
        check(again.list("").getJSONArray("goals").length() == 1, "survives a restart");
        JSONObject next = again.add(new JSONObject().put("title", "Learn to swim"));
        check(next.getString("id").equals("goal_3"), "ids never reused after delete");
    }

    /** The Agent learns the calls from the built-in workflow skill; its index must name them and still fit Codex's limit. */
    static void skill() throws Exception {
        String skill = java.nio.file.Files.readString(java.nio.file.Path.of("system/assistant/assets/skills/haipro-personal-workflow/SKILL.md"));
        for (String needle : new String[]{"pulse/get", "pulse/set", "goals/list", "goals/add", "goals/update", "goals/pause", "goals/resume",
                "goals/complete", "goals/delete", "PULSE_STALE", "GOAL_STALE", "\"source\":\"agent\""})
            check(skill.contains(needle), "Built-in skill documents " + needle);
        java.util.regex.Matcher description = java.util.regex.Pattern.compile("(?m)^description: (.*)$").matcher(skill);
        check(description.find() && description.group(1).contains("pulse/*") && description.group(1).contains("goals/*"), "skill index names pulse/* and goals/*");
        check(description.group(1).length() <= 1024, "skill description fits 1024 characters: " + description.group(1).length());
    }

    /** The Hooks tab's "last triggered": newest delivery for event bindings, cron.lastFiredAt for cron ones. */
    static void hooks() throws Exception {
        ProactiveEventBus bus = new ProactiveEventBus(new HaiproWorkItemsTest.Memory(), clock::get, ZoneId.of("UTC"));
        ProactiveEventBus.Caller user = ProactiveEventBus.Caller.user();
        JSONObject binding = bus.setBinding(user, new JSONObject().put("threadId", THREAD).put("source", "test.hook").put("matchKey", "door")
                .put("cadence", "silent_buffer").put("label", "Front door"));
        JSONObject row = bus.listBindings(user, "").getJSONObject(0);
        check(row.getLong("lastTriggeredAt") == 0 && row.getLong("lastDeliveredAt") == 0, "never triggered");
        clock.addAndGet(5000);
        bus.publish(ProactiveEventBus.Producer.system(), "test.hook", "door", "d1", new JSONObject().put("open", true));
        row = bus.listBindings(user, "").getJSONObject(0);
        check(row.getLong("lastTriggeredAt") == clock.get() && row.getInt("buffered") == 1, "delivery stamps last triggered");
        JSONObject off = bus.setBinding(user, new JSONObject().put("id", binding.getString("id")).put("enabled", false));
        check(!off.getBoolean("enabled") && off.getString("source").equals("test.hook"), "toggle keeps the rest of the binding");
        JSONObject cron = bus.setBinding(user, new JSONObject().put("threadId", THREAD).put("cron", new JSONObject().put("expr", "0 9 * * *").put("timeZone", "UTC")));
        check(bus.listBindings(user, "").getJSONObject(1).getLong("lastTriggeredAt") == 0 && cron.getJSONObject("cron").getLong("nextFireAt") > clock.get(),
                "cron binding without a fire");
    }
}
