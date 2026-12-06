package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.haipro.daily.core.Paper;
import org.haipro.pulse.Deck;
import org.haipro.suite.core.Envelope;
import org.haipro.suite.core.People;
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
            brief();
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

        JSONObject card = ok("assets/cards/upsert", People.cardArgs(null, 0, "Test Person", "Example Lab", "Researcher", "mentor", "keep-in-touch, ai", "Met at a meetup",
                People.channels(java.util.List.of(new People.Channel("wechat", "test_handle", ""))))).getJSONObject("card");
        String id = card.getString("id");
        long version = card.getLong("updatedAt");
        check(card.getString("organization").equals("Example Lab") && card.getString("role").equals("Researcher") && card.getJSONArray("channels").length() == 1, "card form fields land in the broker");
        clock.addAndGet(1000);
        JSONObject logged = ok("assets/cards/upsert", People.logArgs(id, "Coffee chat", "meet", 0)).getJSONObject("card");
        check(logged.getString("organization").equals("Example Lab") && logged.getJSONArray("interactions").length() == 1, "logging a contact appends and keeps every other field");
        Envelope stale = call("assets/cards/upsert", People.cardArgs(id, version, "Test Person", "", "", "", "", "", null));
        check(!stale.ok && stale.code.equals("ASSET_CARD_STALE"), "an edit from before the contact was logged is refused, not overwritten");
        clock.addAndGet(1000);
        JSONObject edited = ok("assets/cards/upsert", People.cardArgs(id, logged.getLong("updatedAt"), "Test Person", "Example Lab", "Lead", "mentor", "keep-in-touch", "Met at a meetup", null)).getJSONObject("card");
        check(edited.getString("role").equals("Lead") && edited.getJSONArray("channels").length() == 1, "edit with the current version is accepted; null channels keep the stored ones");
        Envelope badChannel = call("assets/cards/upsert", new JSONObject().put("id", id).put("channels", new JSONArray().put(new JSONObject().put("type", "Bad Type").put("value", "x"))));
        check(!badChannel.ok && badChannel.code.equals("ASSET_CARD_CHANNELS_INVALID"), "broker refuses a channel type the form would refuse");
        JSONObject list = ok("assets/cards/list", new JSONObject().put("limit", 500));
        JSONObject row = list.getJSONArray("cards").getJSONObject(0);
        check(list.getInt("total") == 1 && row.getString("name").equals("Test Person") && row.getString("organization").equals("Example Lab"), "cards/list carries organization and role");
        check(row.optLong("lastInteractionAt") > 0 && row.getJSONObject("lastInteraction").getString("summary").equals("Coffee chat"), "list row carries the last contact");
        check(People.filter(list.getJSONArray("cards"), "example lab", "mentor", "ai").isEmpty() && People.filter(list.getJSONArray("cards"), "example lab", "mentor", "").size() == 1, "the phone-side filter reads the broker's rows");
        JSONArray found = ok("assets/cards/search", new JSONObject().put("query", "example lab").put("limit", 25)).getJSONArray("cards");
        check(found.length() == 1, "cards/search finds the organization");
        JSONObject full = ok("assets/cards/get", new JSONObject().put("id", id)).getJSONObject("card");
        check(full.getJSONArray("interactions").getJSONObject(0).getString("channel").equals("meet"), "interaction logged with its channel");
        String gone = ok("assets/cards/upsert", People.cardArgs(null, 0, "Throwaway", "", "", "", "", "", null)).getJSONObject("card").getString("id");
        ok("assets/cards/delete", new JSONObject().put("id", gone));
        check(!call("assets/cards/get", new JSONObject().put("id", gone)).ok, "cards/delete");
        check(ok("assets/facts/list", new JSONObject().put("includeRetired", true).put("includeHistory", true)).getInt("count") == 2, "archive view reads retired facts too");

        ok("assets/profile/set", new JSONObject().put("pillars", new JSONArray().put(new JSONObject().put("id", "vital").put("title", "Vitality")))
                .put("nodes", new JSONArray().put(new JSONObject().put("id", "sleep").put("pillar", "vital").put("title", "Sleep").put("body", "Long text"))));
        JSONObject self = ok("assets/profile/get", new JSONObject().put("includeBodies", true));
        long selfVersion = self.getLong("updatedAt");
        clock.addAndGet(1000);
        JSONObject node = ok("assets/profile/node", People.nodeArgs("sleep", selfVersion, "Sleep rhythm", "Lights out 23:30", "Long text, edited", "habit", "current")).getJSONObject("node");
        check(node.getString("pillar").equals("vital") && node.getString("summary").equals("Lights out 23:30"), "node edit keeps its pillar");
        Envelope staleNode = call("assets/profile/node", People.nodeArgs("sleep", selfVersion, "Sleep", "", "", "", ""));
        check(!staleNode.ok && staleNode.code.equals("ASSET_PROFILE_STALE"), "a node edit from an old read is refused");
        JSONObject profile = ok("assets/profile/get", new JSONObject().put("includeBodies", false));
        check(profile.has("pillars") && profile.has("nodes"), "profile/get shape");
        JSONObject soul = ok("assets/soul/get", new JSONObject());
        check(!soul.getBoolean("present") && soul.getString("soul").isEmpty(), "soul/get empty");
    }

    /** brief/context: the Agent's morning brief reads it (the Daily app now prints the paper from daily/*). */
    static void brief() throws Exception {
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

    /**
     * HaiPro Daily against the real {@link DailyStore}: a phone without it answers DAILY_UNAVAILABLE (which the app
     * explains); then the app's own builders and readers on an issue the Agent published: front, sheet layout, the
     * slot capsule's sibling, seal, verdicts both ways, the shelf, and sources added, toggled, edited and removed.
     */
    static void daily() throws Exception {
        Envelope off = call("daily/front", Paper.frontArgs());
        check(!off.ok && off.code.equals("DAILY_UNAVAILABLE") && Paper.explain(off.code, true) != null, "no daily store: explained code");
        control.attachDaily(new DailyStore(new Memory(), clock::get, ZoneId.of("UTC")));
        JSONObject empty = ok("daily/front", Paper.frontArgs());
        check(empty.getBoolean("available") && empty.isNull("latest") && empty.getJSONArray("editions").length() == 0, "empty paper");

        JSONObject source = ok("daily/sources/add", Paper.sourceAdd("Example Feed", "https://example.org/feed.xml", "AI", "")).getJSONObject("source");
        String sourceId = source.getString("id");
        Envelope dup = call("daily/sources/add", Paper.sourceAdd("Again", "https://example.org/feed.xml", "AI", ""));
        check(!dup.ok && dup.code.equals("DAILY_SOURCE_DUPLICATE") && Paper.explain(dup.code, true) != null, "duplicate source code the form explains");
        Envelope badWeight = call("daily/sources/add", Paper.sourceAdd("W", "https://example.org/w", "AI", "lots"));
        check(!badWeight.ok && badWeight.code.equals("DAILY_WEIGHT_INVALID"), "a weight that is not a number is named by the broker");

        // The Agent prints a morning and an evening issue (what the press draft asks for).
        JSONArray morning = new JSONArray()
                .put(new JSONObject().put("position", "lead").put("sourceId", sourceId).put("title", "Morning lead").put("body", "P1.\n\nP2.")
                        .put("take", "Read this.").put("sourceURL", "https://example.org/a"))
                .put(new JSONObject().put("position", "side").put("category", "Dev").put("title", "Side story").put("body", "S."))
                .put(new JSONObject().put("position", "brief").put("category", "Life").put("title", "A brief").put("body", "B."));
        ok("daily/editions/publish", new JSONObject().put("slot", "morning").put("editorial", "Leader text.").put("editorialTitle", "Leader")
                .put("items", morning));
        ok("daily/editions/publish", new JSONObject().put("slot", "evening").put("items", new JSONArray()
                .put(new JSONObject().put("position", "lead").put("category", "AI").put("title", "Evening lead").put("body", "E."))
                .put(new JSONObject().put("position", "side").put("category", "AI").put("title", "Evening side").put("body", "E2."))));

        JSONObject front = ok("daily/front", Paper.frontArgs());
        JSONObject latest = front.getJSONObject("latest");
        check(latest.getString("slot").equals("evening") && front.getInt("editionCount") == 2 && front.getInt("enabledSourceCount") == 1, "front");
        JSONObject sibling = Paper.slotSibling(front.getJSONArray("editions"), latest, Paper.MORNING);
        check(sibling != null && sibling.getString("headline").equals("Morning lead"), "the slot capsule finds the morning issue");
        JSONObject edition = ok("daily/editions/get", Paper.editionArgs(sibling.getString("id"))).getJSONObject("edition");
        Paper.Sheet sheet = Paper.sheet(edition);
        check(sheet.lead.getString("title").equals("Morning lead") && sheet.sides.size() == 1 && sheet.briefs.size() == 1, "sheet layout");
        check(sheet.lead.getString("category").equals("AI") && sheet.lead.getString("sourceName").equals("Example Feed"), "story from its source");
        check(Paper.paragraphs(sheet.lead.getString("body")).size() == 2 && Paper.safeLink(sheet.lead.getString("sourceURL")) != null, "body and link");
        check(edition.getJSONObject("editorial").getString("title").equals("Leader"), "leader");

        String lead = sheet.lead.getString("id");
        JSONObject liked = ok("daily/feedback/set", Paper.feedbackArgs(lead, Paper.nextVerdict(Paper.verdict(sheet.lead), Paper.LIKE)));
        check(liked.getString("feedback").equals("like") && Paper.verdictNote(liked, true).contains("×1.25"), "喜欢 written back");
        JSONObject again = ok("daily/editions/get", Paper.editionArgs(edition.getString("id"))).getJSONObject("edition");
        JSONObject relead = Paper.item(again, lead);
        check(Paper.LIKE.equals(Paper.verdict(relead)), "verdict on the story");
        JSONObject cleared = ok("daily/feedback/set", Paper.feedbackArgs(lead, Paper.nextVerdict(Paper.verdict(relead), Paper.LIKE)));
        check(cleared.isNull("feedback"), "pressing it again takes it back");
        ok("daily/feedback/set", Paper.feedbackArgs(sheet.sides.get(0).getString("id"), Paper.MUTE));
        check(ok("daily/feedback/list", new JSONObject()).getJSONObject("profile").getJSONObject("categories").getDouble("Dev") < 1, "少看这类 lowers the column");

        JSONObject sealed = ok("daily/editions/seal", Paper.sealArgs(edition.getString("id")));
        check(sealed.getLong("sealedAt") > 0 && ok("daily/front", Paper.frontArgs()).getInt("unsealedCount") == 1, "sealed");
        JSONObject older = ok("daily/editions/list", Paper.olderArgs(latest.getInt("vol")));
        check(older.getJSONArray("editions").length() == 1 && Paper.sealed(older.getJSONArray("editions").getJSONObject(0)), "shelf paging");

        ok("daily/sources/update", Paper.sourceToggle(sourceId, false));
        check(ok("daily/front", Paper.frontArgs()).getInt("enabledSourceCount") == 0, "source switched off");
        JSONObject edited = ok("daily/sources/update", Paper.sourceEdit(sourceId, "Renamed", "https://example.org/feed2.xml", "AI", "2")).getJSONObject("source");
        check(edited.getString("name").equals("Renamed") && edited.getDouble("weight") == 2.0, "source edited");
        check(Paper.fetchLine(edited, clock.get(), true).equals("尚未抓取"), "a moved feed starts over");
        check(Paper.byColumn(ok("daily/sources/list", new JSONObject()).getJSONArray("sources")).size() == 1, "sources by column");
        ok("daily/sources/remove", Paper.sourceRemove(sourceId));
        Envelope gone = call("daily/sources/remove", Paper.sourceRemove(sourceId));
        check(!gone.ok && gone.code.equals("DAILY_SOURCE_NOT_FOUND"), "removed");
        Envelope wrapped = call("daily/front", new JSONObject().put("params", new JSONObject()));
        check(!wrapped.ok && wrapped.code.equals("UNSUPPORTED_PARAMETER"), "daily arguments are flat too");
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
