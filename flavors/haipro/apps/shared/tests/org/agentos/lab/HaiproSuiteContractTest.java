package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicLong;
import org.haipro.suite.core.Envelope;
import org.haipro.suite.core.MiniAppGuard;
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
        File dir = Files.createTempDirectory("haipro-suite-contract").toFile();
        try {
            WorkItemStore items = new WorkItemStore(new Memory(), clock::get);
            RemoteNodeBridge remote = new RemoteNodeBridge(() -> null, name -> null, new Memory(),
                    (m, u, h, b) -> { throw new java.io.IOException("offline"); }, clock::get, items);
            PersonalAssetStore assets = new PersonalAssetStore(new Memory(), clock::get);
            MiniAppStore miniapps = new MiniAppStore(MiniAppStore.directory(dir), clock::get);
            control = new HaiproControl(items, new HeartbeatEvaluator(items, ZoneId.of("UTC")), remote, (s, f) -> new JSONObject(),
                    assets, miniapps, ZoneId.of("UTC"));
            memory();
            daily();
            pulse();
            tools();
            System.out.println("HaiproSuiteContractTest: " + checks + " checks passed");
        } finally {
            deleteTree(dir);
        }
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

    /** HaiPro Pulse: the board reads; a phone without delegates, ambient or OTA gets clean codes per section. */
    static void pulse() throws Exception {
        JSONObject board = ok("workitems/list", new JSONObject());
        check(board.getJSONArray("items").length() == 2 && board.getJSONObject("counts").getInt("active") == 1, "workitems/list");
        check(call("delegate/nodes", new JSONObject()).code.equals("DELEGATE_UNAVAILABLE"), "delegate section code");
        check(call("ambient/recent", new JSONObject().put("limit", 40)).code.equals("AMBIENT_UNAVAILABLE"), "ambient section code");
        check(call("ota/status", new JSONObject()).code.equals("OTA_UNAVAILABLE"), "ota section code");
        check(call("work/list", new JSONObject()).code.equals("HAIPRO_ACTION_INVALID"), "there is no work/list action");
    }

    /** HaiPro Tools: list, read, and the sandbox's storage bridge bound to one slug. */
    static void tools() throws Exception {
        String html = "<!doctype html><html><head><title>t</title></head><body><script>haipro.storage.get('k')</script></body></html>";
        control.control(new JSONObject().put("action", "miniapps/publish").put("slug", "focus-timer").put("title", "Focus").put("html", html));
        control.control(new JSONObject().put("action", "miniapps/publish").put("slug", "other-app").put("title", "Other").put("html", html));
        JSONArray apps = ok("miniapps/list", new JSONObject()).getJSONArray("apps");
        JSONObject app = apps.getJSONObject(0);
        check(apps.length() == 2 && MiniAppGuard.isSlug(app.getString("slug")) && app.has("title") && app.has("version") && app.has("bytes") && app.has("updatedAt"), "miniapps/list fields");
        JSONObject read = ok("miniapps/read", new JSONObject().put("slug", "focus-timer"));
        check(read.getString("html").equals(html) && MiniAppGuard.wrap(read.getString("html")).contains("window.__haiproNative"), "miniapps/read + shim");
        check(call("miniapps/get", new JSONObject().put("slug", "focus-timer")).code.equals("HAIPRO_ACTION_INVALID"), "there is no miniapps/get action");

        MiniAppGuard.Call set = MiniAppGuard.request("focus-timer", "{\"id\":1,\"method\":\"set\",\"key\":\"minutes\",\"value\":\"25\"}");
        JSONObject setReply = new JSONObject(MiniAppGuard.reply(1, call(set.method, set.args)));
        check(setReply.getBoolean("ok"), "storage set through the guard");
        MiniAppGuard.Call get = MiniAppGuard.request("focus-timer", "{\"id\":2,\"method\":\"get\",\"key\":\"minutes\"}");
        JSONObject got = new JSONObject(MiniAppGuard.reply(2, call(get.method, get.args)));
        check(got.getJSONObject("result").getBoolean("found") && got.getJSONObject("result").getString("value").equals("25"), "storage get: {found, value} as the shim reads it");
        MiniAppGuard.Call list = MiniAppGuard.request("focus-timer", "{\"id\":3,\"method\":\"list\"}");
        JSONObject keys = new JSONObject(MiniAppGuard.reply(3, call(list.method, list.args)));
        check(keys.getJSONObject("result").getJSONArray("keys").getJSONObject(0).getString("key").equals("minutes"), "storage list: keys[].key");
        MiniAppGuard.Call other = MiniAppGuard.request("other-app", "{\"id\":4,\"method\":\"get\",\"key\":\"minutes\"}");
        check(!new JSONObject(MiniAppGuard.reply(4, call(other.method, other.args))).getJSONObject("result").getBoolean("found"), "apps never share storage");
        MiniAppGuard.Call delete = MiniAppGuard.request("focus-timer", "{\"id\":5,\"method\":\"delete\",\"key\":\"minutes\"}");
        check(new JSONObject(MiniAppGuard.reply(5, call(delete.method, delete.args))).getJSONObject("result").getBoolean("deleted"), "storage delete: {deleted}");
    }

    static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        file.delete();
    }
}
