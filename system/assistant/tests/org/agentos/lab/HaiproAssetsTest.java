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

/**
 * HaiPro personal asset library (facts, cards, places, the owner profile and soul), the layered personal
 * context block, the daily-brief context and their RPC surface.
 */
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
            soul(root);
            profile();
            factVersionsForContext();
            personalContext();
            personalControlSurface(root);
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
        // Organization and role, as printed on the card: merged like any field, searchable, empty for old cards.
        JSONObject printed = store.upsertCard(new JSONObject().put("id", "card_1").put("organization", "Robotics Lab").put("role", "Research lead"));
        check(printed.getString("organization").equals("Robotics Lab") && printed.getString("role").equals("Research lead")
                && printed.getString("name").equals("Zhang Min") && printed.getJSONArray("interactions").length() == 2, "Organization and role merge into the card");
        check(chosen.getString("organization").isEmpty() && chosen.getString("role").isEmpty(), "A new card starts with empty organization and role");
        JSONArray byFirm = store.searchCards(new JSONObject().put("query", "robotics lab")).getJSONArray("cards");
        check(byFirm.length() == 1 && byFirm.getJSONObject(0).getString("id").equals("card_1") && byFirm.getJSONObject(0).getInt("score") == 20, "Organization is searched like relation and tags");
        check(store.searchCards(new JSONObject().put("query", "research")).getJSONArray("cards").length() == 1, "Role is searchable");
        rejects("ASSET_TEXT_TOO_LONG", () -> store.upsertCard(new JSONObject().put("id", "card_1").put("organization", "o".repeat(PersonalAssetStore.MAX_ORGANIZATION + 1))));
        rejects("ASSET_FIELD_INVALID", () -> store.upsertCard(new JSONObject().put("id", "card_1").put("role", 7)));
        Memory legacy = new Memory();
        legacy.saved = new JSONObject().put("version", 1).put("nextSeq", 2).put("facts", new JSONObject()).put("places", new JSONObject())
                .put("cards", new JSONObject().put("old", new JSONObject().put("id", "old").put("name", "Old Card").put("relation", "").put("tags", new JSONArray())
                        .put("channels", new JSONArray()).put("notes", "").put("interactions", new JSONArray()).put("lastInteractionAt", 0).put("createdAt", 1).put("updatedAt", 1)));
        PersonalAssetStore old = store(legacy);
        JSONObject oldCard = old.getCard(new JSONObject().put("id", "old")).getJSONObject("card");
        JSONObject oldRow = old.listCards(new JSONObject()).getJSONArray("cards").getJSONObject(0);
        check(oldCard.getString("organization").isEmpty() && oldRow.has("role"), "A card stored before organization/role reads them as empty");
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
        HaiproControl control = new HaiproControl(items, new HeartbeatEvaluator(items, ZONE), remote, (s, f) -> new JSONObject(), assets, ZONE);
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
        rejects("HAIPRO_ACTION_INVALID", () -> control.control(new JSONObject().put("action", "miniapps/list")));
        rejects("HAIPRO_ACTION_INVALID", () -> control.control(new JSONObject().put("action", "assets/facts/delete")));
        // The Phase 2 constructor still works and reports the library as unavailable.
        HaiproControl legacy = new HaiproControl(items, new HeartbeatEvaluator(items, ZONE), remote, (s, f) -> new JSONObject());
        rejects("ASSETS_UNAVAILABLE", () -> legacy.control(new JSONObject().put("action", "assets/facts/list")));
        check(legacy.control(new JSONObject().put("action", "brief/context")).getJSONArray("facts").length() == 0, "Brief without assets");
    }

    // ---------------------------------------------------------------- soul, profile and the context block

    static final String SOUL = "# Persona\nYou are Nova. Reply in short lines.\nNever pay without asking.";

    static JSONObject sampleProfile() throws Exception {
        return new JSONObject()
                .put("profile", new JSONObject().put("displayName", "Alex Example").put("handle", "alex").put("headline", "Builds small tools")
                        .put("coreSummary", "Ships fast.\nKeeps promises.").put("redlines", new JSONArray().put("No surprise payments").put("")))
                .put("pillars", new JSONArray().put(new JSONObject().put("id", "craft").put("title", "Craft").put("subtitle", "Tools that last"))
                        .put(new JSONObject().put("id", "health").put("title", "Health")))
                .put("nodes", new JSONArray().put(new JSONObject().put("id", "n1").put("pillar", "craft").put("title", "Current project")
                        .put("summary", "Phone OS").put("body", "Long details").put("tags", new JSONArray().put("Work")).put("validFrom", "2026-01-01")));
    }

    static void soul(File root) throws Exception {
        File dir = new File(root, "soul");
        File file = new File(dir, "soul.md");
        PersonalAssetStore store = new PersonalAssetStore(new HaiproStateFile(dir, "assets", PersonalAssetStore.VERSION), clock::get, new PersonalAssetStore.SoulFile(file));
        JSONObject empty = store.getSoul(new JSONObject());
        check(empty.getString("soul").isEmpty() && !empty.getBoolean("present") && store.soulText().isEmpty(), "A missing soul.md is an empty soul");
        check(store.personalContext() == null, "No soul and no data: no context block");
        JSONObject set = store.setSoul(new JSONObject().put("text", SOUL + "\u0007"));
        check(set.getBoolean("present") && set.getInt("length") == SOUL.length(), "Soul saved without control characters");
        check(PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())).equals("rw-------") && !new File(dir, "soul.md.tmp").exists(), "soul.md is owner-only and atomically replaced");
        check(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).equals(SOUL), "soul.md holds the text as Markdown");
        PersonalAssetStore restarted = new PersonalAssetStore(new HaiproStateFile(dir, "assets", PersonalAssetStore.VERSION), clock::get, new PersonalAssetStore.SoulFile(file));
        check(restarted.getSoul(new JSONObject()).getString("soul").equals(SOUL), "Soul survives a restart");
        Files.write(file.toPath(), "  Edited by hand\n".getBytes(StandardCharsets.UTF_8));
        check(restarted.soulText().equals("Edited by hand"), "A hand edit is read on the next turn");
        rejects("ASSET_TEXT_TOO_LONG", () -> store.setSoul(new JSONObject().put("text", "x".repeat(PersonalAssetStore.MAX_SOUL + 1))));
        rejects("ASSET_SOUL_TEXT_REQUIRED", () -> store.setSoul(new JSONObject()));
        rejects("ASSET_SOUL_TEXT_REQUIRED", () -> store.setSoul(new JSONObject().put("text", 3)));
        rejects("UNSUPPORTED_PARAMETER", () -> store.setSoul(new JSONObject().put("text", "a").put("path", "/etc/passwd")));
        check(!store.setSoul(new JSONObject().put("text", "")).getBoolean("present") && !file.exists(), "An empty text removes soul.md");
        rejects("ASSET_SOUL_UNAVAILABLE", () -> store(new Memory()).setSoul(new JSONObject().put("text", "x")));
        check(store(new Memory()).getSoul(new JSONObject()).getString("soul").isEmpty(), "Without a soul file the soul reads empty");
        // An unreadable soul never breaks a turn.
        PersonalAssetStore broken = new PersonalAssetStore(new Memory(), clock::get, new PersonalAssetStore.Soul() {
            public String read() throws java.io.IOException { throw new java.io.IOException("EIO"); }
            public void write(String text) {}
        });
        check(broken.soulText().isEmpty() && broken.personalContext() == null, "Unreadable soul degrades to none");
    }

    static void profile() throws Exception {
        Memory memory = new Memory();
        PersonalAssetStore store = store(memory);
        JSONObject none = store.getProfile(new JSONObject());
        check(none.isNull("profile") && none.getJSONArray("pillars").length() == 0 && none.getJSONArray("nodes").length() == 0, "Empty profile by default");
        JSONObject set = store.setProfile(sampleProfile());
        check(set.getInt("pillars") == 2 && set.getInt("nodes") == 1 && set.getBoolean("hasProfile"), "Profile, pillars and nodes saved");
        JSONObject read = store(memory).getProfile(new JSONObject());
        JSONObject profile = read.getJSONObject("profile");
        check(profile.getString("displayName").equals("Alex Example") && profile.getJSONArray("redlines").length() == 1
                && profile.getString("coreSummary").equals("Ships fast.\nKeeps promises."), "Profile survives a restart; blank red lines dropped");
        JSONObject node = read.getJSONArray("nodes").getJSONObject(0);
        check(node.getString("body").equals("Long details") && node.getJSONArray("tags").getString(0).equals("work"), "Node fields kept, tags lower-cased");
        check(!store.getProfile(new JSONObject().put("includeBodies", false)).getJSONArray("nodes").getJSONObject(0).has("body"), "includeBodies:false drops bodies");
        // Each set replaces only the sections it carries.
        store.setProfile(new JSONObject().put("nodes", new JSONArray()));
        JSONObject partial = store.getProfile(new JSONObject());
        check(partial.getJSONArray("nodes").length() == 0 && partial.getJSONArray("pillars").length() == 2 && partial.getJSONObject("profile").getString("handle").equals("alex"), "Partial set keeps the other sections");
        rejects("ASSET_NODE_PILLAR_UNKNOWN", () -> store.setProfile(new JSONObject().put("nodes", new JSONArray().put(new JSONObject().put("id", "x").put("pillar", "ghost").put("title", "T")))));
        rejects("ASSET_PROFILE_NAME_REQUIRED", () -> store.setProfile(new JSONObject().put("profile", new JSONObject().put("headline", "h"))));
        rejects("ASSET_PROFILE_EMPTY", () -> store.setProfile(new JSONObject()));
        rejects("ASSET_PILLARS_INVALID", () -> store.setProfile(new JSONObject().put("pillars", new JSONArray().put(new JSONObject().put("id", "a").put("title", "A")).put(new JSONObject().put("id", "a").put("title", "B")))));
        rejects("UNSUPPORTED_PARAMETER", () -> store.setProfile(new JSONObject().put("profile", new JSONObject().put("displayName", "A").put("email", "a@example.invalid"))));
        rejects("ASSET_TEXT_TOO_LONG", () -> store.setProfile(new JSONObject().put("profile", new JSONObject().put("displayName", "A").put("headline", "h".repeat(PersonalAssetStore.MAX_HEADLINE + 1)))));
        check(store.getProfile(new JSONObject()).getJSONArray("pillars").length() == 2, "A rejected set changes nothing");
        profileNode();
    }

    /** assets/profile/node: create or merge one node without resending the others, guarded by the profile's updatedAt. */
    static void profileNode() throws Exception {
        Memory memory = new Memory();
        PersonalAssetStore store = store(memory);
        store.setProfile(sampleProfile());
        long version = store.getProfile(new JSONObject()).getLong("updatedAt");
        tick(1000);
        JSONObject edited = store.upsertNode(new JSONObject().put("id", "n1").put("summary", "Phone OS, shipped").put("expectedUpdatedAt", version));
        check(!edited.getBoolean("created") && edited.getJSONObject("node").getString("summary").equals("Phone OS, shipped")
                && edited.getJSONObject("node").getString("body").equals("Long details") && edited.getJSONObject("node").getString("pillar").equals("craft"), "Node edit merges only the given fields");
        check(edited.getLong("updatedAt") == clock.get(), "Node edit bumps the profile's updatedAt");
        rejects("ASSET_PROFILE_STALE", () -> store.upsertNode(new JSONObject().put("id", "n1").put("summary", "x").put("expectedUpdatedAt", version)));
        JSONObject added = store.upsertNode(new JSONObject().put("id", "n2").put("pillar", "health").put("title", "Sleep").put("body", "Lights out at 23:30").put("tags", new JSONArray().put("Habit")));
        check(added.getBoolean("created") && added.getJSONObject("node").getJSONArray("tags").getString(0).equals("habit"), "A new node is appended");
        JSONObject read = store(memory).getProfile(new JSONObject());
        check(read.getJSONArray("nodes").length() == 2 && read.getJSONArray("pillars").length() == 2 && read.getJSONObject("profile").getString("displayName").equals("Alex Example"), "Other sections and nodes are untouched and persisted");
        rejects("ASSET_NODES_INVALID", () -> store.upsertNode(new JSONObject().put("id", "n3").put("pillar", "health")));
        rejects("ASSET_NODE_PILLAR_UNKNOWN", () -> store.upsertNode(new JSONObject().put("id", "n1").put("pillar", "ghost")));
        rejects("ASSET_NODES_INVALID", () -> store.upsertNode(new JSONObject().put("id", "n1").put("title", "")));
        rejects("ASSET_TEXT_TOO_LONG", () -> store.upsertNode(new JSONObject().put("id", "n1").put("body", "b".repeat(PersonalAssetStore.MAX_NODE_BODY + 1))));
        rejects("UNSUPPORTED_PARAMETER", () -> store.upsertNode(new JSONObject().put("id", "n1").put("owner", "x")));
        check(store.getProfile(new JSONObject()).getJSONArray("nodes").getJSONObject(0).getString("pillar").equals("craft"), "A rejected node edit changes nothing");
    }

    /** Versioned facts as the context block sees them: one current value per key, retired ones gone. */
    static void factVersionsForContext() throws Exception {
        PersonalAssetStore store = store(new Memory());
        store.upsertFact(new JSONObject().put("domain", "work").put("key", "employer").put("value", "Old Co"));
        tick(1000);
        store.upsertFact(new JSONObject().put("domain", "work").put("key", "employer").put("value", "New Co"));
        store.upsertFact(new JSONObject().put("domain", "home").put("key", "city").put("value", "Somewhere"));
        store.retireFact(new JSONObject().put("domain", "home").put("key", "city"));
        String text = store.personalContext().getString("text");
        check(text.contains("work/employer: New Co") && !text.contains("Old Co"), "Only the current value is injected; the old one stays in history");
        check(!text.contains("home/city"), "A retired fact is not injected");
        check(store.listFacts(new JSONObject().put("domain", "work").put("includeHistory", true)).getJSONArray("facts").getJSONObject(0)
                .getJSONArray("history").getJSONObject(0).getString("value").equals("Old Co"), "The overwritten value is archived");
    }

    static void personalContext() throws Exception {
        check(PersonalContextInjector.context("", null, new JSONArray(), new JSONArray()) == null, "Nothing personal: no block");
        check(PersonalContextInjector.context("  \n ", new JSONObject().put("profile", JSONObject.NULL).put("pillars", new JSONArray()).put("nodes", new JSONArray()), null, null) == null, "Blank soul and empty profile: no block");
        PersonalAssetStore store = store(new Memory());
        store.setProfile(sampleProfile());
        store.upsertFact(new JSONObject().put("domain", "car").put("key", "plate").put("value", "A-1\nB"));
        store.upsertCard(new JSONObject().put("id", "lin").put("name", "Lin Wei").put("relation", "colleague").put("notes", "Secret note").put("channels",
                new JSONArray().put(new JSONObject().put("type", "phone").put("value", "+10000000000"))));
        store.upsertCard(new JSONObject().put("name", "Bo"));
        JSONObject block = PersonalContextInjector.context(SOUL, store.self(), store.activeFacts(Set.of()), store.peopleIndex());
        String text = block.getString("text");
        check(block.getString("note").contains("replaces the default assistant name") && block.getString("note").contains("assets/cards/search"), "The note sets precedence and the lookup path");
        int soulAt = text.indexOf("## Soul"), ownerAt = text.indexOf("## Owner"), factsAt = text.indexOf("## Facts"), peopleAt = text.indexOf("## People");
        check(soulAt == 0 && soulAt < ownerAt && ownerAt < factsAt && factsAt < peopleAt, "Layers in order: soul, owner, facts, people");
        check(text.contains("You are Nova.") && text.contains("Name: Alex Example (alex)") && text.contains("Headline: Builds small tools")
                && text.contains("Summary: Ships fast. Keeps promises.") && text.contains("Red line: No surprise payments"), "Soul and identity");
        check(text.contains("- Craft: Tools that last") && text.contains("- Health") && text.contains("(1 profile nodes: assets/profile/get)") && !text.contains("Long details"), "Pillars condensed, node bodies left out");
        check(text.contains("car/plate: A-1 B"), "Facts as one-line key-value pairs");
        check(text.contains("Lin Wei（colleague）") && text.contains("Bo") && !text.contains("Secret note") && !text.contains("+10000000000"), "People index holds only name and relation");
        check(text.equals(PersonalContextInjector.compose(SOUL, store.self(), store.activeFacts(Set.of()), store.peopleIndex())), "Equal data, equal block (no churn in context updates)");
        // Budget: every layer at its maximum still fits, each cut says so, and the soul always leads.
        PersonalAssetStore big = store(new Memory());
        JSONArray pillars = new JSONArray();
        for (int i = 0; i < PersonalAssetStore.MAX_PILLARS; i++) pillars.put(new JSONObject().put("id", "p" + i).put("title", "支柱" + i).put("subtitle", "说明".repeat(100)));
        big.setProfile(new JSONObject().put("profile", new JSONObject().put("displayName", "名").put("headline", "标".repeat(300)).put("coreSummary", "概".repeat(2000))
                .put("redlines", new JSONArray().put("红线".repeat(100)).put("红线二"))).put("pillars", pillars));
        for (int i = 0; i < 300; i++) big.upsertFact(new JSONObject().put("domain", "d").put("key", "k" + i).put("value", "值".repeat(500)));
        for (int i = 0; i < 400; i++) big.upsertCard(new JSONObject().put("name", "人" + i).put("relation", "关系" + i));
        String full = PersonalContextInjector.compose("魂".repeat(PersonalAssetStore.MAX_SOUL), big.self(), big.activeFacts(Set.of()), big.peopleIndex());
        check(full.length() <= PersonalContextInjector.BUDGET, "Block within budget: " + full.length());
        check(full.getBytes(StandardCharsets.UTF_8).length <= 3 * PersonalContextInjector.BUDGET, "≈ 3–4 K characters, bounded in bytes too");
        check(full.startsWith("## Soul\n魂") && full.contains("## Owner") && full.contains("## Facts") && full.contains("## People"), "Every layer keeps a share");
        check(full.contains("…(truncated)") && full.contains("more: assets/cards/list)"), "Cuts are marked and point at the full lists");
        check(!full.contains("值".repeat(FACT_LIMIT_PROBE)), "A long fact value is shortened");
    }

    static final int FACT_LIMIT_PROBE = PersonalContextInjector.FACT_VALUE + 1;

    static void personalControlSurface(File root) throws Exception {
        WorkItemStore items = new WorkItemStore(new Memory(), clock::get);
        RemoteNodeBridge remote = new RemoteNodeBridge(() -> null, name -> null, new Memory(), (m, u, h, b) -> { throw new java.io.IOException("offline"); }, clock::get, items);
        File dir = new File(root, "control-soul");
        PersonalAssetStore assets = new PersonalAssetStore(new Memory(), clock::get, new PersonalAssetStore.SoulFile(new File(dir, "soul.md")));
        HaiproControl control = new HaiproControl(items, new HeartbeatEvaluator(items, ZONE), remote, (s, f) -> new JSONObject(), assets, ZONE);
        check(!control.control(new JSONObject().put("op", "haipro").put("action", "assets/soul/get")).getBoolean("present"), "assets/soul/get empty");
        check(control.control(new JSONObject().put("action", "assets/soul/set").put("text", SOUL)).getBoolean("present"), "assets/soul/set");
        check(control.control(new JSONObject().put("action", "assets/soul/get")).getString("soul").equals(SOUL), "assets/soul/get reads it back");
        check(control.control(new JSONObject().put("action", "assets/profile/set").put("profile", sampleProfile().getJSONObject("profile"))).getBoolean("hasProfile"), "assets/profile/set");
        check(control.control(new JSONObject().put("action", "assets/profile/get")).getJSONObject("profile").getString("displayName").equals("Alex Example"), "assets/profile/get");
        check(control.control(new JSONObject().put("action", "brief/context")).getJSONObject("assetCounts").getInt("nodes") == 0, "Counts include profile nodes");
        JSONObject node = control.control(new JSONObject().put("action", "assets/profile/node").put("id", "solo").put("title", "Loose thought"));
        check(node.getBoolean("created") && node.getJSONObject("node").getString("pillar").isEmpty(), "assets/profile/node creates a node");
        check(control.control(new JSONObject().put("action", "brief/context")).getJSONObject("assetCounts").getInt("nodes") == 1, "Node counted");
        rejects("UNSUPPORTED_PARAMETER", () -> control.control(new JSONObject().put("action", "assets/soul/get").put("x", 1)));
        // HarnessContext reads the shared instance; without one installed there is no block and no failure.
        check(HaiproControl.personalContextShared() == null, "No installed HaiPro: no personal context");
    }
}
