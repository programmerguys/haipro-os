package org.agentos.lab;

import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicLong;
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
            JSONObject result = control.control(input.put("op", "haipro").put("action", method));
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
        memory();
        daily();
        pulse();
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

    /** HaiPro Pulse: the board reads; a phone without delegates, ambient or OTA gets clean codes per section. */
    static void pulse() throws Exception {
        JSONObject board = ok("workitems/list", new JSONObject());
        check(board.getJSONArray("items").length() == 2 && board.getJSONObject("counts").getInt("active") == 1, "workitems/list");
        check(call("delegate/nodes", new JSONObject()).code.equals("DELEGATE_UNAVAILABLE"), "delegate section code");
        check(call("ambient/recent", new JSONObject().put("limit", 40)).code.equals("AMBIENT_UNAVAILABLE"), "ambient section code");
        check(call("ota/status", new JSONObject()).code.equals("OTA_UNAVAILABLE"), "ota section code");
        check(call("work/list", new JSONObject()).code.equals("HAIPRO_ACTION_INVALID"), "there is no work/list action");
        check(call("miniapps/list", new JSONObject()).code.equals("HAIPRO_ACTION_INVALID"), "the HTML mini-app library is gone; apps are native APKs");
    }
}
