package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.ZoneId;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/** HaiPro personal asset library (facts, cards, places), the daily-brief context and their RPC surface. */
public final class HaiproAssetsTest {
    private static int checks;
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    static final AtomicLong clock = new AtomicLong(1_800_000_000_000L);
    static final long DAY = 86_400_000L;

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    interface Action { void run() throws Exception; }

    static void rejects(String code, Action action) throws Exception {
        try { action.run(); }
        catch (IllegalArgumentException | IllegalStateException | SecurityException expected) {
            check(expected.getMessage() != null && expected.getMessage().equals(code), "Expected " + code + " but got " + expected.getMessage());
            return;
        }
        throw new AssertionError("Expected rejection " + code);
    }

    static final class Memory implements ProactiveEventBus.Persistence {
        JSONObject saved; boolean fail;
        public JSONObject load() { return saved == null ? null : new JSONObject(saved.toString()); }
        public void save(JSONObject state) throws Exception { if (fail) throw new java.io.IOException("disk full"); saved = new JSONObject(state.toString()); }
    }

    static PersonalAssetStore store(ProactiveEventBus.Persistence persistence) throws Exception { return new PersonalAssetStore(persistence, clock::get); }
    static void tick(long ms) { clock.addAndGet(ms); }

    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("haipro-assets").toFile();
        try {
            persistence(root);
            facts();
            cards();
            places();
            commitDiscipline();
            controlSurface();
        } finally {
            HaiproWorkItemsTest.deleteTree(root);
        }
        System.out.println("HaiproAssetsTest passed (" + checks + " checks)");
    }

    static void persistence(File root) throws Exception {
        File dir = new File(root, "assets");
        PersonalAssetStore first = store(new HaiproStateFile(dir, "assets", PersonalAssetStore.VERSION));
        first.upsertFact(new JSONObject().put("domain", "home").put("key", "wifi-router").put("value", "Living room shelf"));
        first.upsertCard(new JSONObject().put("name", "Lin Wei").put("relation", "colleague"));
        first.upsertPlace(new JSONObject().put("id", "office").put("name", "Office").put("lat", 31.2304).put("lng", 121.4737));
        File file = new File(dir, "assets.json");
        check(file.isFile() && !new File(dir, "assets.json.tmp").exists(), "Atomic rename leaves no temporary file");
        check(PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())).equals("rw-------"), "Asset file is owner-only");
        check(PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.toPath())).equals("rwx------"), "Asset directory is owner-only");
        PersonalAssetStore second = store(new HaiproStateFile(dir, "assets", PersonalAssetStore.VERSION));
        check(second.counts().getInt("facts") == 1 && second.counts().getInt("cards") == 1 && second.counts().getInt("places") == 1, "Restart restores all sections");
        check(second.upsertCard(new JSONObject().put("name", "Second")).getString("id").equals("card_2"), "Restart keeps the card sequence");
        Files.write(file.toPath(), "{broken".getBytes(StandardCharsets.UTF_8));
        PersonalAssetStore recovered = store(new HaiproStateFile(dir, "assets", PersonalAssetStore.VERSION));
        check(recovered.counts().getInt("cards") == 0, "Damaged asset file starts empty");
        String[] preserved = dir.list((d, name) -> name.startsWith("assets.invalid-"));
        check(preserved != null && preserved.length == 1, "Damaged asset file preserved beside the store");
        Memory foreign = new Memory();
        foreign.saved = new JSONObject().put("version", 99).put("nextSeq", 1);
        rejects("ASSET_STORE_UNSUPPORTED_VERSION", () -> store(foreign));
    }

    static void facts() throws Exception {
        PersonalAssetStore store = store(new Memory());
        JSONObject first = store.upsertFact(new JSONObject().put("domain", "car").put("key", "plate").put("value", "A-12345").put("source", "user"));
        check(first.getBoolean("changed") && first.getJSONArray("history").length() == 0 && first.getString("id").equals("car/plate"), "New fact");
        tick(1000);
        JSONObject same = store.upsertFact(new JSONObject().put("domain", "car").put("key", "plate").put("value", "A-12345"));
        check(!same.getBoolean("changed") && same.getJSONArray("history").length() == 0 && same.getString("source").equals("user"), "Same value is not a new version and keeps its source");
        tick(1000);
        JSONObject moved = store.upsertFact(new JSONObject().put("domain", "car").put("key", "plate").put("value", "B-67890").put("source", "dmv letter"));
        JSONObject archived = moved.getJSONArray("history").getJSONObject(0);
        check(moved.getBoolean("changed") && moved.getString("value").equals("B-67890") && archived.getString("value").equals("A-12345")
                && archived.getLong("to") == clock.get() && archived.getString("source").equals("user") && moved.getString("source").equals("dmv letter"), "Overwrite archives the previous value with its source");
        check(store.upsertFact(new JSONObject().put("domain", "car").put("key", "plate").put("value", "C-1")).getString("source").isEmpty(), "A new value without a source clears the old provenance");
        store.upsertFact(new JSONObject().put("domain", "car").put("key", "plate").put("value", "B-67890").put("source", "dmv letter"));
        store.upsertFact(new JSONObject().put("domain", "car").put("key", "mileage").put("value", 12000));
        check(!store.upsertFact(new JSONObject().put("domain", "car").put("key", "mileage").put("value", 12000.0)).getBoolean("changed"), "2 and 2.0 are equal numbers");
        check(store.upsertFact(new JSONObject().put("domain", "car").put("key", "mileage").put("value", "12000")).getBoolean("changed"), "Text differs from number");
        store.upsertFact(new JSONObject().put("domain", "health").put("key", "allergy").put("value", "peanuts"));
        for (int i = 0; i < 25; i++) store.upsertFact(new JSONObject().put("domain", "health").put("key", "weight").put("value", 60 + i));
        JSONObject listed = store.listFacts(new JSONObject().put("domain", "health").put("includeHistory", true));
        check(listed.getInt("count") == 2, "Domain filter");
        JSONObject weight = listed.getJSONArray("facts").getJSONObject(1);
        check(weight.getString("key").equals("weight") && weight.getJSONArray("history").length() == PersonalAssetStore.MAX_FACT_HISTORY, "History is bounded");
        check(!store.listFacts(new JSONObject().put("domain", "health")).getJSONArray("facts").getJSONObject(0).has("history"), "History hidden by default");
        check(store.listFacts(new JSONObject()).getInt("count") == 4, "List all domains");
        // Retire is soft: hidden by default, readable on request, revived by a new upsert.
        JSONObject retired = store.retireFact(new JSONObject().put("domain", "health").put("key", "allergy").put("reason", "Outgrown"));
        check(retired.getBoolean("retired") && retired.getString("reason").equals("Outgrown"), "Retire marks the fact");
        check(store.retireFact(new JSONObject().put("domain", "health").put("key", "allergy")).getBoolean("alreadyRetired"), "Retire is idempotent");
        check(store.listFacts(new JSONObject().put("domain", "health")).getInt("count") == 1, "Retired fact hidden");
        JSONObject withRetired = store.listFacts(new JSONObject().put("domain", "health").put("includeRetired", true));
        check(withRetired.getInt("count") == 2 && !withRetired.getJSONArray("facts").getJSONObject(0).getBoolean("active"), "Retired fact readable");
        JSONObject revived = store.upsertFact(new JSONObject().put("domain", "health").put("key", "allergy").put("value", "peanuts"));
        JSONArray revivedHistory = revived.getJSONArray("history");
        check(revived.getBoolean("changed") && !revived.getBoolean("retired") && !revived.has("reason")
                && revivedHistory.getJSONObject(revivedHistory.length() - 1).getString("reason").equals("Outgrown"), "Upsert revives and archives the retirement");
        // validUntil expires a fact without a retire call.
        store.upsertFact(new JSONObject().put("domain", "travel").put("key", "hotel").put("value", "Riverside").put("validUntil", clock.get() + DAY));
        check(store.listFacts(new JSONObject().put("domain", "travel")).getInt("count") == 1, "Fact valid before expiry");
        tick(DAY + 1);
        check(store.listFacts(new JSONObject().put("domain", "travel")).getInt("count") == 0, "Fact expires at validUntil");
        check(store.activeFacts(Set.of("car")).length() == 2 && store.activeFacts(Set.of()).length() == 4, "Active facts for the brief");
        rejects("ASSET_FACT_DOMAIN_INVALID", () -> store.upsertFact(new JSONObject().put("domain", "Car").put("key", "x").put("value", "y")));
        rejects("ASSET_FACT_KEY_INVALID", () -> store.upsertFact(new JSONObject().put("domain", "car").put("key", "has space").put("value", "y")));
        rejects("ASSET_FACT_VALUE_INVALID", () -> store.upsertFact(new JSONObject().put("domain", "car").put("key", "x").put("value", new JSONObject())));
        rejects("ASSET_FACT_VALUE_INVALID", () -> store.upsertFact(new JSONObject().put("domain", "car").put("key", "x").put("value", "   ")));
        rejects("ASSET_TEXT_TOO_LONG", () -> store.upsertFact(new JSONObject().put("domain", "car").put("key", "x").put("value", "v".repeat(2001))));
        rejects("ASSET_FACT_VALID_UNTIL_INVALID", () -> store.upsertFact(new JSONObject().put("domain", "car").put("key", "x").put("value", "y").put("validUntil", "soon")));
        rejects("ASSET_FACT_NOT_FOUND", () -> store.retireFact(new JSONObject().put("domain", "car").put("key", "missing")));
        rejects("UNSUPPORTED_PARAMETER", () -> store.upsertFact(new JSONObject().put("domain", "car").put("key", "x").put("value", "y").put("history", new JSONArray())));
        rejects("ASSET_FIELD_INVALID", () -> store.listFacts(new JSONObject().put("includeHistory", "yes")));
    }

    static void cards() throws Exception {
        PersonalAssetStore store = store(new Memory());
        JSONObject created = store.upsertCard(new JSONObject().put("name", "Zhang Min").put("relation", "Mentor")
                .put("tags", new JSONArray().put("Keep-In-Touch").put("keep-in-touch").put("AI"))
                .put("channels", new JSONArray().put(new JSONObject().put("type", "wechat").put("value", "zhangmin_ai")))
                .put("notes", "Met at the robotics meetup.\nLikes green tea.")
                .put("interactions", new JSONArray().put(new JSONObject().put("at", clock.get() - 40 * DAY).put("summary", "Coffee chat about agents"))));
        check(created.getBoolean("created") && created.getString("id").equals("card_1"), "Generated card id");
        check(created.getJSONArray("tags").length() == 2 && created.getJSONArray("tags").getString(0).equals("keep-in-touch"), "Tags are lower-cased and deduplicated");
        check(created.getString("notes").contains("\n"), "Notes keep line breaks");
        JSONObject chosen = store.upsertCard(new JSONObject().put("id", "li-na").put("name", "Li Na").put("relation", "friend")
                .put("tags", new JSONArray().put("keep-in-touch")));
        check(chosen.getString("id").equals("li-na") && chosen.getLong("lastInteractionAt") == 0, "Caller-chosen id");
        tick(1000);
        JSONObject updated = store.upsertCard(new JSONObject().put("id", "card_1").put("interaction", new JSONObject().put("summary", "Sent the paper").put("channel", "wechat"))
                .put("expectedUpdatedAt", created.getLong("updatedAt")));
        check(!updated.getBoolean("created") && updated.getJSONArray("interactions").length() == 2 && updated.getString("name").equals("Zhang Min")
                && updated.getLong("lastInteractionAt") == clock.get(), "Merge appends one interaction and keeps other fields");
        rejects("ASSET_CARD_STALE", () -> store.upsertCard(new JSONObject().put("id", "card_1").put("notes", "x").put("expectedUpdatedAt", created.getLong("updatedAt"))));
        rejects("ASSET_CARD_USE_INTERACTION", () -> store.upsertCard(new JSONObject().put("id", "card_1").put("interactions", new JSONArray())));
        rejects("ASSET_CARD_NOT_FOUND", () -> store.upsertCard(new JSONObject().put("id", "ghost").put("name", "G").put("expectedUpdatedAt", 1)));
        rejects("ASSET_CARD_NAME_REQUIRED", () -> store.upsertCard(new JSONObject().put("relation", "x")));
        rejects("ASSET_CARD_ID_INVALID", () -> store.upsertCard(new JSONObject().put("id", "Bad Id").put("name", "x")));
        rejects("ASSET_CARD_CHANNELS_INVALID", () -> store.upsertCard(new JSONObject().put("name", "x").put("channels", new JSONArray().put("raw"))));
        rejects("UNSUPPORTED_PARAMETER", () -> store.upsertCard(new JSONObject().put("name", "x").put("channels", new JSONArray().put(new JSONObject().put("type", "tel").put("value", "1").put("secret", true)))));
        rejects("ASSET_TAGS_INVALID", () -> store.upsertCard(new JSONObject().put("name", "x").put("tags", "a,b")));
        JSONArray many = new JSONArray();
        for (int i = 0; i < 21; i++) many.put("t" + i);
        rejects("ASSET_TAGS_INVALID", () -> store.upsertCard(new JSONObject().put("name", "x").put("tags", many)));
        rejects("ASSET_CARD_INTERACTION_INVALID", () -> store.upsertCard(new JSONObject().put("id", "card_1").put("interaction", new JSONObject().put("summary", ""))));
        // Interactions are bounded and kept in time order even when entered out of order.
        for (int i = 0; i < 105; i++) store.upsertCard(new JSONObject().put("id", "li-na").put("interaction", new JSONObject().put("at", clock.get() - DAY + i).put("summary", "ping " + i)));
        JSONObject full = store.getCard(new JSONObject().put("id", "li-na")).getJSONObject("card");
        JSONArray log = full.getJSONArray("interactions");
        check(log.length() == PersonalAssetStore.MAX_INTERACTIONS && log.getJSONObject(log.length() - 1).getString("summary").equals("ping 104"), "Interaction log bounded, newest kept");
        store.upsertCard(new JSONObject().put("name", "Wang Lei").put("relation", "colleague").put("notes", "Owns the payments service"));
        JSONObject listed = store.listCards(new JSONObject());
        check(listed.getInt("total") == 3 && listed.getJSONArray("cards").getJSONObject(0).getString("name").equals("Li Na")
                && !listed.getJSONArray("cards").getJSONObject(0).has("interactions") && listed.getJSONArray("cards").getJSONObject(0).has("lastInteraction"), "List sorted by name, log summarized");
        check(store.listCards(new JSONObject().put("tag", "KEEP-in-touch")).getInt("total") == 2, "Tag filter is case-insensitive");
        check(store.listCards(new JSONObject().put("relation", "colleague")).getInt("total") == 1, "Relation filter");
        JSONObject limited = store.listCards(new JSONObject().put("limit", 1));
        check(limited.getJSONArray("cards").length() == 1 && limited.getBoolean("truncated"), "Limit truncates");
        rejects("ASSET_LIMIT_INVALID", () -> store.listCards(new JSONObject().put("limit", 0)));
        // Search: name beats tag/relation beats notes; every term must match.
        check(store.searchCards(new JSONObject().put("query", "payments")).getJSONArray("cards").getJSONObject(0).getString("name").equals("Wang Lei"), "Search in notes");
        check(store.searchCards(new JSONObject().put("query", "zhangmin_ai")).getInt("total") == 1, "Search in channels");
        check(store.searchCards(new JSONObject().put("query", "paper")).getInt("total") == 1, "Search in interactions");
        check(store.searchCards(new JSONObject().put("query", "zhang mentor")).getInt("total") == 1, "All terms must match");
        check(store.searchCards(new JSONObject().put("query", "zhang nobody")).getInt("total") == 0, "A missing term excludes");
        store.upsertCard(new JSONObject().put("name", "Mentor Club").put("relation", "group"));
        JSONArray ranked = store.searchCards(new JSONObject().put("query", "mentor")).getJSONArray("cards");
        check(ranked.getJSONObject(0).getString("name").equals("Mentor Club") && ranked.getJSONObject(0).getInt("score") > ranked.getJSONObject(1).getInt("score"), "Name hits rank first");
        rejects("ASSET_QUERY_REQUIRED", () -> store.searchCards(new JSONObject().put("query", " ")));
        // Due contacts: keep-in-touch cards without an interaction in N days, oldest first.
        tick(31 * DAY);
        JSONArray due = store.dueContacts(30, 5);
        check(due.length() == 2, "Both keep-in-touch cards are due after 31 days");
        store.upsertCard(new JSONObject().put("id", "card_1").put("interaction", new JSONObject().put("summary", "Called")));
        check(store.dueContacts(30, 5).length() == 1 && store.dueContacts(30, 5).getJSONObject(0).getString("id").equals("li-na"), "A fresh interaction clears the reminder");
        check(store.deleteCard(new JSONObject().put("id", "li-na")).getString("deleted").equals("li-na"), "Delete card");
        rejects("ASSET_CARD_NOT_FOUND", () -> store.getCard(new JSONObject().put("id", "li-na")));
        rejects("ASSET_CARD_NOT_FOUND", () -> store.deleteCard(new JSONObject().put("id", "li-na")));
    }

    static void places() throws Exception {
        PersonalAssetStore store = store(new Memory());
        JSONObject home = store.upsertPlace(new JSONObject().put("id", "home").put("name", "Home").put("lat", 31.2000).put("lng", 121.5000).put("tags", new JSONArray().put("private")));
        check(home.getBoolean("created") && home.getInt("radiusMeters") == PersonalAssetStore.DEFAULT_RADIUS, "Default radius");
        store.upsertPlace(new JSONObject().put("id", "gym").put("name", "Gym").put("lat", 31.2010).put("lng", 121.5000).put("radiusMeters", 200));
        store.upsertPlace(new JSONObject().put("id", "airport").put("name", "Airport").put("lat", 31.1443).put("lng", 121.8083).put("radiusMeters", 3000));
        JSONObject renamed = store.upsertPlace(new JSONObject().put("id", "home").put("name", "Apartment"));
        check(!renamed.getBoolean("created") && renamed.getString("name").equals("Apartment") && renamed.getDouble("lat") == 31.2, "Partial update keeps coordinates");
        // A point 90 m north of home: inside home (150 m) and the gym (200 m, 111 m away), not the airport.
        JSONObject near = store.listPlaces(new JSONObject().put("lat", 31.2008).put("lng", 121.5000));
        check(near.getInt("count") == 2 && near.getJSONArray("places").getJSONObject(0).getString("id").equals("gym")
                && near.getJSONArray("places").getJSONObject(0).getLong("distanceMeters") < near.getJSONArray("places").getJSONObject(1).getLong("distanceMeters"), "Containing places, nearest first");
        check(store.listPlaces(new JSONObject().put("lat", 0).put("lng", 0)).getInt("count") == 0, "No place contains a far point");
        // An arrival event's placeId resolves to the saved place.
        check(store.listPlaces(new JSONObject().put("placeId", "airport")).getJSONArray("places").getJSONObject(0).getString("name").equals("Airport"), "Arrival placeId lookup");
        check(store.listPlaces(new JSONObject().put("tag", "private")).getInt("count") == 1, "Tag filter");
        check(store.listPlaces(new JSONObject()).getInt("count") == 3, "List all places");
        double d = PersonalAssetStore.distanceMeters(31.2000, 121.5000, 31.2010, 121.5000);
        check(d > 105 && d < 117, "Haversine distance of 0.001 degree latitude is about 111 m");
        rejects("ASSET_PLACE_COORDINATES_REQUIRED", () -> store.upsertPlace(new JSONObject().put("id", "new").put("name", "New")));
        rejects("ASSET_PLACE_LAT_INVALID", () -> store.upsertPlace(new JSONObject().put("id", "new").put("name", "New").put("lat", 91).put("lng", 0)));
        rejects("ASSET_PLACE_LNG_INVALID", () -> store.upsertPlace(new JSONObject().put("id", "new").put("name", "New").put("lat", 0).put("lng", "east")));
        rejects("ASSET_PLACE_RADIUS_INVALID", () -> store.upsertPlace(new JSONObject().put("id", "home").put("radiusMeters", 5)));
        rejects("ASSET_PLACE_RADIUS_INVALID", () -> store.upsertPlace(new JSONObject().put("id", "home").put("radiusMeters", 50_001)));
        rejects("ASSET_PLACE_NAME_REQUIRED", () -> store.upsertPlace(new JSONObject().put("id", "new").put("lat", 0).put("lng", 0)));
        rejects("ASSET_PLACE_ID_INVALID", () -> store.upsertPlace(new JSONObject().put("id", "../etc").put("name", "x").put("lat", 0).put("lng", 0)));
        rejects("ASSET_PLACE_COORDINATES_REQUIRED", () -> store.listPlaces(new JSONObject().put("lat", 1)));
        check(store.deletePlace(new JSONObject().put("id", "gym")).getString("deleted").equals("gym"), "Delete place");
        rejects("ASSET_PLACE_NOT_FOUND", () -> store.deletePlace(new JSONObject().put("id", "gym")));
        for (int i = store.counts().getInt("places"); i < PersonalAssetStore.MAX_PLACES; i++)
            store.upsertPlace(new JSONObject().put("id", "p" + i).put("name", "P").put("lat", 0).put("lng", 0));
        rejects("ASSET_PLACE_CAPACITY", () -> store.upsertPlace(new JSONObject().put("id", "overflow").put("name", "x").put("lat", 0).put("lng", 0)));
    }

    /** A failed save leaves the committed library in force. */
    static void commitDiscipline() throws Exception {
        Memory memory = new Memory();
        PersonalAssetStore store = store(memory);
        store.upsertFact(new JSONObject().put("domain", "home").put("key", "door").put("value", "1234-hint"));
        memory.fail = true;
        try { store.upsertFact(new JSONObject().put("domain", "home").put("key", "door").put("value", "changed")); throw new AssertionError("save must fail"); }
        catch (java.io.IOException expected) { check(true, "Save failure surfaces"); }
        memory.fail = false;
        check(store.listFacts(new JSONObject()).getJSONArray("facts").getJSONObject(0).getString("value").equals("1234-hint"), "Failed commit not published");
    }

    static void controlSurface() throws Exception {
        WorkItemStore items = new WorkItemStore(new Memory(), clock::get);
        RemoteNodeBridge remote = new RemoteNodeBridge(() -> null, name -> null, new Memory(), (m, u, h, b) -> { throw new java.io.IOException("offline"); }, clock::get, items);
        PersonalAssetStore assets = store(new Memory());
        HaiproControl control = new HaiproControl(items, new HeartbeatEvaluator(items, ZONE), remote, (s, f) -> new JSONObject(), assets, null, ZONE);
        JSONObject fact = control.control(new JSONObject().put("op", "haipro").put("action", "assets/facts/upsert").put("domain", "work").put("key", "manager").put("value", "Chen"));
        check(fact.getJSONObject("fact").getString("id").equals("work/manager"), "assets/facts/upsert");
        check(control.control(new JSONObject().put("action", "assets/facts/list").put("domain", "work")).getInt("count") == 1, "assets/facts/list");
        check(control.control(new JSONObject().put("action", "assets/facts/retire").put("domain", "work").put("key", "manager")).getJSONObject("fact").getBoolean("retired"), "assets/facts/retire");
        control.control(new JSONObject().put("action", "assets/facts/upsert").put("domain", "work").put("key", "desk").put("value", "4F-12"));
        control.control(new JSONObject().put("action", "assets/facts/upsert").put("domain", "home").put("key", "plant").put("value", "Water on Sundays"));
        String id = control.control(new JSONObject().put("action", "assets/cards/upsert").put("name", "Qian").put("tags", new JSONArray().put("keep-in-touch")))
                .getJSONObject("card").getString("id");
        check(control.control(new JSONObject().put("action", "assets/cards/get").put("id", id)).getJSONObject("card").getString("name").equals("Qian"), "assets/cards/get");
        check(control.control(new JSONObject().put("action", "assets/cards/list")).getInt("total") == 1, "assets/cards/list");
        check(control.control(new JSONObject().put("action", "assets/cards/search").put("query", "qian")).getInt("total") == 1, "assets/cards/search");
        control.control(new JSONObject().put("action", "assets/places/upsert").put("id", "cafe").put("name", "Cafe").put("lat", 1).put("lng", 2));
        check(control.control(new JSONObject().put("action", "assets/places/list").put("placeId", "cafe")).getInt("count") == 1, "assets/places/list");
        items.add(new JSONObject().put("title", "File taxes").put("nextStep", "Collect receipts").put("priority", 3));
        items.add(new JSONObject().put("title", "Fix bike").put("status", "blocked"));
        JSONObject done = items.add(new JSONObject().put("title", "Old"));
        items.done(new JSONObject().put("id", done.getString("id")));
        JSONObject brief = control.control(new JSONObject().put("action", "brief/context"));
        check(brief.getString("schema").equals("haipro.brief-context/1") && brief.getString("date").equals(java.time.Instant.ofEpochMilli(clock.get()).atZone(ZONE).toLocalDate().toString()) && brief.getString("zone").equals("Asia/Shanghai"), "Brief header in owner zone");
        check(brief.getJSONArray("workItems").length() == 2 && brief.getJSONArray("workItems").getJSONObject(0).getString("title").equals("File taxes"), "Brief lists open items in board order");
        check(brief.getJSONArray("facts").length() == 2 && brief.getJSONArray("dueContacts").length() == 1 && brief.getJSONObject("assetCounts").getInt("places") == 1, "Brief facts, contacts and counts");
        JSONObject scoped = control.control(new JSONObject().put("action", "brief/context").put("domains", new JSONArray().put("home")).put("maxItems", 1));
        check(scoped.getJSONArray("facts").length() == 1 && scoped.getJSONArray("workItems").length() == 1, "Brief domain and item limits");
        rejects("BRIEF_FIELD_INVALID", () -> control.control(new JSONObject().put("action", "brief/context").put("maxItems", 0)));
        rejects("BRIEF_DOMAINS_INVALID", () -> control.control(new JSONObject().put("action", "brief/context").put("domains", "home")));
        rejects("UNSUPPORTED_PARAMETER", () -> control.control(new JSONObject().put("action", "brief/context").put("threadId", "x")));
        check(control.control(new JSONObject().put("action", "assets/cards/delete").put("id", id)).getString("deleted").equals(id), "assets/cards/delete");
        check(control.control(new JSONObject().put("action", "assets/places/delete").put("id", "cafe")).getString("deleted").equals("cafe"), "assets/places/delete");
        rejects("MINIAPPS_UNAVAILABLE", () -> control.control(new JSONObject().put("action", "miniapps/list")));
        rejects("HAIPRO_ACTION_INVALID", () -> control.control(new JSONObject().put("action", "assets/facts/delete")));
        // The Phase 2 constructor still works and reports the library as unavailable.
        HaiproControl legacy = new HaiproControl(items, new HeartbeatEvaluator(items, ZONE), remote, (s, f) -> new JSONObject());
        rejects("ASSETS_UNAVAILABLE", () -> legacy.control(new JSONObject().put("action", "assets/facts/list")));
        check(legacy.control(new JSONObject().put("action", "brief/context")).getJSONArray("facts").length() == 0, "Brief without assets");
    }
}
