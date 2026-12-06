package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.haipro.pulse.Deck;
import org.haipro.suite.core.Envelope;
import org.haipro.suite.core.Signals;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The HaiPro Suite against the real broker. Each call goes the way the apps send it, through the
 * open-access provider's mapping ({@code method} + flat arguments → {@code {op:"haipro", action}}, the reply
 * wrapped in {@code {ok, result}} or {@code {ok:false, code}}), into the real {@link HaiproControl} with real
 * stores. The suite's own argument builders and readers are used on both sides, so a renamed field or
 * action in the broker fails here, not on a phone.
 */
public final class HaiproSuiteContractTest {
    static final AtomicLong clock = new AtomicLong(1_800_000_000_000L);
    static int checks;
    static HaiproControl control;
    static ProactiveEvents events;
    static final String THREAD = "aaaaaaaa-0000-4000-8000-000000000001";

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    static final class Memory implements ProactiveEventBus.Persistence {
        JSONObject saved;
        public JSONObject load() { return saved == null ? null : new JSONObject(saved.toString()); }
        public void save(JSONObject state) { saved = new JSONObject(state.toString()); }
    }

    /** {@code AgentOpenAccessProvider} for the haipro families: flat args, no op/action, envelope out. */
    static Envelope call(String method, JSONObject args) {
        String raw;
        try {
            JSONObject input = new JSONObject(args.toString());
            if (input.has("op") || input.has("action")) throw new IllegalArgumentException("UNSUPPORTED_PARAMETER");
            // events/* goes to the proactive event bus's user surface ({op:"proactiveEvents", action:<rest>}), the rest to HaiPro.
            JSONObject result = method.startsWith("events/")
                    ? events.control(input.put("op", "proactiveEvents").put("action", method.substring(7)))
                    : control.control(input.put("op", "haipro").put("action", method));
            raw = new JSONObject().put("ok", true).put("result", result).toString();
        } catch (Exception failure) {
            String code = failure.getMessage();
            if (failure instanceof org.json.JSONException) code = "INVALID_ARGUMENT";
            if (code == null || !code.matches("[A-Z][A-Z_]{2,80}")) code = "SOURCE_UNAVAILABLE";
            raw = new JSONObject().put("ok", false).put("code", code).put("message", code).toString();
        }
        return Envelope.parse(raw);
    }

    static JSONObject ok(String method, JSONObject args) {
        Envelope reply = call(method, args);
        check(reply.ok, method + " failed: " + reply.code);
        return reply.result;
    }

    public static void main(String[] args) throws Exception {
        WorkItemStore items = new WorkItemStore(new Memory(), clock::get);
        RemoteNodeBridge remote = new RemoteNodeBridge(() -> null, name -> null, new Memory(),
                (m, u, h, b) -> { throw new java.io.IOException("offline"); }, clock::get, items);
        PersonalAssetStore assets = new PersonalAssetStore(new Memory(), clock::get);
        control = new HaiproControl(items, new HeartbeatEvaluator(items, ZoneId.of("UTC")), remote, (s, f) -> new JSONObject(),
                assets, ZoneId.of("UTC"));
        File root = Files.createTempDirectory("haipro-suite-contract").toFile();
        ProactiveEventBus bus = new ProactiveEventBus(new Memory(), clock::get, ZoneId.of("UTC"));
        events = new ProactiveEvents(bus, new ProactiveEventJobs(new File(root, "tasks"), task -> {}), clock::get);
        try {
            memory();
            daily();
            pulse();
            goals();
            hooks();
            nodes();
        } finally {
            delete(root);
        }
        System.out.println("HaiproSuiteContractTest: " + checks + " checks passed");
    }

    /** HaiPro Memory: facts by domain, cards with optimistic edits, profile and soul reads. */
    static void memory() throws Exception {
        ok("assets/facts/upsert", Signals.factUpsert("car", "plate", "TEST-0001", "owner"));
        ok("assets/facts/upsert", Signals.factUpsert("home", "wifi-room", "study", "owner"));
        JSONArray facts = ok("assets/facts/list", new JSONObject()).getJSONArray("facts");
        check(Signals.domains(facts).equals(java.util.List.of("car", "home")), "facts/list domains in broker order");
        check(facts.getJSONObject(0).has("updatedAt") && facts.getJSONObject(0).has("value"), "fact row fields the list shows");
        Envelope bad = call("assets/facts/upsert", new JSONObject().put("domain", "Car").put("key", "plate").put("value", "x"));
        check(!bad.ok && bad.code.equals("ASSET_FACT_DOMAIN_INVALID"), "broker refuses what the form refuses, with the same code");
        clock.addAndGet(1000);
        ok("assets/facts/retire", new JSONObject().put("domain", "home").put("key", "wifi-room").put("reason", "retired in HaiPro Memory"));
        check(ok("assets/facts/list", new JSONObject()).getInt("count") == 1, "retired fact leaves the list");

        JSONObject card = ok("assets/cards/upsert", Signals.cardUpsert(null, 0, "Test Person", "mentor", "keep-in-touch, ai", "Met at a meetup", "")).getJSONObject("card");
        String id = card.getString("id");
        long version = card.getLong("updatedAt");
        clock.addAndGet(1000);
        JSONObject edited = ok("assets/cards/upsert", Signals.cardUpsert(id, version, "Test Person", "mentor", "keep-in-touch", "Met at a meetup", "Coffee chat")).getJSONObject("card");
        check(edited.getLong("updatedAt") > version, "edit with the current version is accepted");
        Envelope stale = call("assets/cards/upsert", Signals.cardUpsert(id, version, "Test Person", "", "", "", ""));
        check(!stale.ok && stale.code.equals("ASSET_CARD_STALE"), "edit with an old version is refused, not overwritten");
        JSONObject list = ok("assets/cards/list", new JSONObject().put("limit", 200));
        check(list.getInt("total") == 1 && list.getJSONArray("cards").getJSONObject(0).getString("name").equals("Test Person"), "cards/list");
        check(list.getJSONArray("cards").getJSONObject(0).optLong("lastInteractionAt") > 0, "list row carries lastInteractionAt");
        JSONArray found = ok("assets/cards/search", new JSONObject().put("query", "mentor").put("limit", 25)).getJSONArray("cards");
        check(found.length() == 1, "cards/search");
        JSONObject full = ok("assets/cards/get", new JSONObject().put("id", id)).getJSONObject("card");
        check(full.getJSONArray("interactions").getJSONObject(0).getString("summary").equals("Coffee chat"), "interaction logged");
        JSONObject profile = ok("assets/profile/get", new JSONObject().put("includeBodies", false));
        check(profile.has("pillars") && profile.has("nodes"), "profile/get shape");
        JSONObject soul = ok("assets/soul/get", new JSONObject());
        check(!soul.getBoolean("present") && soul.getString("soul").isEmpty(), "soul/get empty");
    }

    /** HaiPro Daily: brief/context with the fields the broadsheet prints. */
    static void daily() throws Exception {
        ok("workitems/add", new JSONObject().put("title", "Write report").put("nextStep", "Outline").put("priority", 5));
        ok("workitems/add", new JSONObject().put("title", "Renew document").put("status", "waiting_user"));
        clock.addAndGet(31L * 86_400_000L); // past the default 30-day keep-in-touch window
        JSONObject brief = ok("brief/context", new JSONObject().put("maxItems", 20));
        check(brief.getString("schema").equals("haipro.brief-context/1"), "brief schema");
        check(brief.has("generatedAt") && brief.has("zone") && brief.has("workItemCounts") && brief.has("assetCounts"), "brief header fields");
        JSONObject lead = Signals.lead(brief.getJSONArray("workItems"));
        check(lead != null && lead.getString("title").equals("Write report") && lead.getString("nextStep").equals("Outline"), "lead story");
        check(Signals.needsOwner(brief.getJSONArray("workItems")).size() == 1, "waiting item flagged");
        check(brief.getJSONArray("dueContacts").length() == 1, "keep-in-touch card is due after 30 quiet days");
        check(brief.getJSONArray("facts").length() == 1, "facts in force");
        Envelope wrapped = call("brief/context", new JSONObject().put("params", new JSONObject()));
        check(!wrapped.ok && wrapped.code.equals("UNSUPPORTED_PARAMETER"), "arguments are flat, never wrapped in params");
    }

    static void delete(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) delete(child);
        if (!file.delete() && file.exists()) System.err.println("could not delete " + file);
    }

    /** HaiPro Pulse › 脉搏: the state card's edit goes through pulse/set and reads back; a stale edit is refused, not lost. */
    static void pulse() throws Exception {
        check(call("pulse/get", new JSONObject()).code.equals("PULSE_UNAVAILABLE"), "a broker without the pulse store answers its own code");
        control.pulse = new PulseStore(new Memory(), clock::get);
        control.goals = new GoalStore(new Memory(), clock::get);
        JSONObject empty = ok("pulse/get", new JSONObject().put("historyLimit", 12));
        check(empty.optJSONObject("current") == null && empty.getJSONArray("history").length() == 0, "no pulse yet: the card shows its empty state");
        JSONObject first = Deck.pulseEdit(null, "Calm", 4, "Office", "Ship the release", "");
        check(first.getLong("expectedUpdatedAt") == 0 && !first.has("note"), "first edit carries only what was typed");
        JSONObject set = ok("pulse/set", first).getJSONObject("pulse");
        check(set.getString("mood").equals("Calm") && set.getInt("energy") == 4 && set.getString("source").equals("manual"), "pulse/set fields the card reads");
        clock.addAndGet(60_000);
        JSONObject current = ok("pulse/get", new JSONObject().put("historyLimit", 12)).getJSONObject("current");
        check(Deck.pulseEdit(current, "Calm", 4, "Office", "Ship the release", "") == null, "saving an unchanged sheet writes nothing");
        JSONObject quick = new JSONObject().put("energy", 2).put("expectedUpdatedAt", current.getLong("updatedAt"));
        ok("pulse/set", quick);
        Envelope stale = call("pulse/set", Deck.pulseEdit(current, "Tired", 4, "Office", "Ship the release", ""));
        check(!stale.ok && stale.code.equals("PULSE_STALE"), "an edit made on an older pulse is refused with a code");
        JSONObject read = ok("pulse/get", new JSONObject().put("historyLimit", 12));
        check(read.getJSONArray("history").length() == 2 && read.getJSONObject("current").getInt("energy") == 2, "history newest first");
        check(Deck.energyCells(2).equals("■■□□□") && Deck.energyCells(0).equals("□□□□□"), "energy cells");
        JSONObject heartbeat = ok("heartbeat/status", new JSONObject());
        check(heartbeat.has("enabled") && heartbeat.has("lastResult") && heartbeat.has("cron"), "heartbeat/status fields the card reads");
        check(call("ambient/recent", new JSONObject().put("limit", 100).put("since", clock.get() - 86_400_000L)).code.equals("AMBIENT_UNAVAILABLE"),
                "ambient summary shows its own code");
        check(call("work/list", new JSONObject()).code.equals("HAIPRO_ACTION_INVALID"), "there is no work/list action");
        check(call("miniapps/list", new JSONObject()).code.equals("HAIPRO_ACTION_INVALID"), "the HTML mini-app library is gone; apps are native APKs");
    }

    /** HaiPro Pulse › 目标: the goal sheet's arguments, each card's quick actions and the list order. */
    static void goals() throws Exception {
        JSONObject a = ok("goals/add", new JSONObject().put("title", "Run a half marathon").put("milestone", "10 km").put("progress", 30).put("detail", "")).getJSONObject("goal");
        clock.addAndGet(1000);
        ok("goals/add", new JSONObject().put("title", "Read 24 books").put("milestone", "").put("progress", 0).put("detail", "Two a month"));
        for (String state : List.of("active", "paused", "completed"))
            for (String method : Deck.goalActions(state)) check(HaiproControl.ACTIONS.contains(method), "card action " + method + " exists");
        clock.addAndGet(1000);
        JSONObject paused = ok("goals/pause", new JSONObject().put("id", a.getString("id")).put("expectedUpdatedAt", a.getLong("updatedAt"))).getJSONObject("goal");
        check(paused.getString("state").equals("paused") && Deck.goalActions("paused").contains("goals/resume"), "pause, then the card offers resume");
        Envelope stale = call("goals/complete", new JSONObject().put("id", a.getString("id")).put("expectedUpdatedAt", a.getLong("updatedAt")));
        check(!stale.ok && stale.code.equals("GOAL_STALE"), "a card older than the goal is refused");
        clock.addAndGet(1000);
        JSONObject done = ok("goals/complete", new JSONObject().put("id", a.getString("id")).put("expectedUpdatedAt", paused.getLong("updatedAt"))
                .put("summary", "Finished")).getJSONObject("goal");
        check(done.getInt("progress") == 100 && Deck.progressRule(done.getInt("progress")).equals("▰▰▰▰▰▰▰▰▰▰ 100%"), "completed at 100%");
        JSONObject list = ok("goals/list", new JSONObject());
        check(list.getJSONArray("goals").getJSONObject(0).getString("state").equals("active"), "open goals first");
        check(list.getJSONObject("counts").getInt("completed") == 1 && list.getJSONObject("counts").getInt("active") == 1, "count tiles");
        Envelope bad = call("goals/add", new JSONObject().put("title", "").put("milestone", "").put("progress", 0).put("detail", ""));
        check(!bad.ok && bad.code.equals("GOAL_TITLE_INVALID"), "an empty title is refused with the code the sheet shows");
        check(Deck.goalState("paused", true).equals("已暂停") && Deck.goalState("active", false).equals("ACTIVE"), "badges");
    }

    /** HaiPro Pulse › 钩子: new hooks for TAKU's main chat, the list's trigger and last-fired lines, on/off and delete. */
    static void hooks() throws Exception {
        Envelope ambient = call("ambient/config", new JSONObject());
        check(!ambient.ok && ambient.code.equals("AMBIENT_UNAVAILABLE"), "no ambient hub: the new-hook sheet shows this code");
        check(Deck.hookThread(null).isEmpty(), "no main chat known");
        JSONObject status = new JSONObject().put("mainThread", JSONObject.NULL).put("config", new JSONObject().put("targetThreadId", THREAD));
        check(Deck.hookThread(status).equals(THREAD), "falls back to the ambient target");
        check(Deck.hookThread(new JSONObject().put("mainThread", THREAD)).equals(THREAD), "TAKU's main chat first");

        JSONObject cron = ok("events/set", Deck.newHook(THREAD, true, "Morning brief", "0 9 * * *", "UTC", "", "", "immediate", "Write the brief")).getJSONObject("binding");
        check(cron.getJSONObject("cron").getString("expr").equals("0 9 * * *") && cron.getString("authorization").equals("preauthorized"), "timed hook set by the owner");
        JSONObject event = ok("events/set", Deck.newHook(THREAD, false, "", "", "UTC", "test.door", "", "silent_buffer", "")).getJSONObject("binding");
        check(event.getString("matchKey").equals("*") && event.getString("cadence").equals("silent_buffer"), "an empty match key means any");
        Envelope badCron = call("events/set", Deck.newHook(THREAD, true, "x", "61 * * * *", "UTC", "", "", "immediate", ""));
        check(!badCron.ok && badCron.code.startsWith("EVENT_CRON"), "a bad cron is refused with a code, not swallowed: " + badCron.code);

        ok("events/publish", new JSONObject().put("source", "test.door").put("matchKey", "front").put("dedupeKey", "d1").put("payload", new JSONObject()));
        JSONArray bindings = ok("events/list", new JSONObject()).getJSONArray("bindings");
        JSONObject timed = null, door = null;
        for (int i = 0; i < bindings.length(); i++) {
            JSONObject b = bindings.getJSONObject(i);
            if (Deck.isCron(b)) timed = b; else door = b;
        }
        check(timed != null && door != null, "both hooks listed");
        check(Deck.hookTrigger(timed, false).equals("cron 0 9 * * * · UTC") && Deck.hookName(timed, false).equals("Morning brief"), "timed hook lines");
        check(Deck.hookTrigger(door, true).equals("test.door · 任意 · 静默缓存") && Deck.hookName(door, false).equals("test.door · any"), "event hook lines");
        check(Deck.lastTriggered(door) == clock.get() && Deck.lastTriggered(timed) == 0, "last fired comes from the bus");

        JSONObject off = ok("events/set", new JSONObject().put("id", door.getString("id")).put("enabled", false).put("expectedRevision", door.getLong("revision"))).getJSONObject("binding");
        check(!off.getBoolean("enabled"), "switch off");
        Envelope staleToggle = call("events/set", new JSONObject().put("id", door.getString("id")).put("enabled", true).put("expectedRevision", door.getLong("revision")));
        check(!staleToggle.ok && staleToggle.code.equals("EVENT_BINDING_STALE_REVISION"), "a toggle from an old list is refused");
        ok("events/delete", new JSONObject().put("id", door.getString("id")));
        check(ok("events/list", new JSONObject()).getJSONArray("bindings").length() == 1, "deleted");
    }

    /** HaiPro Pulse › 节点: nodes joined with delegation, capability capsules and latency; this phone without OTA. */
    static void nodes() throws Exception {
        JSONObject remote = ok("remote/nodes", new JSONObject());
        check(Deck.nodes(remote, null).isEmpty(), "no remote-nodes.json: no nodes, no invented ones");
        check(call("delegate/nodes", new JSONObject()).code.equals("DELEGATE_UNAVAILABLE"), "delegate code");
        check(call("ota/status", new JSONObject()).code.equals("OTA_UNAVAILABLE"), "ota section code");
        JSONObject listed = new JSONObject().put("nodes", new JSONArray().put(new JSONObject().put("id", "mac-mini").put("label", "Mac mini")
                .put("transport", "connect").put("pollSeconds", 60).put("secretReady", true)
                .put("tasks", new JSONArray().put("delegate.start").put("delegate.status").put("screen.list").put("sessions.list").put("ota.report"))
                .put("poll", new JSONObject().put("at", clock.get() - 30_000).put("ok", true).put("latencyMs", 85))));
        JSONObject delegating = new JSONObject().put("nodes", new JSONArray().put(new JSONObject().put("id", "mac-mini").put("running", 2)
                .put("lastHeardAt", clock.get() - 10_000).put("default", true)));
        List<JSONObject> rows = Deck.nodes(listed, delegating);
        JSONObject row = rows.get(0);
        check(Deck.capabilities(row).equals(List.of("T3", "screen", "sessions", "ota")), "capsules by family");
        check(Signals.node(row, clock.get()) == Signals.NodeState.ONLINE && row.getInt("running") == 2 && row.getBoolean("default"), "joined row");
        check(Deck.latency(row).equals("85 ms"), "latency from the poll round trip");
        row.getJSONObject("lastPoll").put("latencyMs", 1500);
        check(Deck.latency(row).equals("1.5 s"), "seconds from 1000 ms up");
    }
}
