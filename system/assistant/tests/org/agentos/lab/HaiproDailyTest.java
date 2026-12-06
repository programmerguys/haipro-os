package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro Daily ({@link DailyStore}, {@code daily/*}): publishing rules (one lead, 1–4 side, up to 12 briefs, unique
 * headlines, dates within two days), idempotent retries, the shelf and paging, sealing, one verdict a story with the
 * fading interest profile, sources (add, slug, duplicates, limit, enable, fetch reports, a moved feed starting over,
 * remove), persistence through the owner-only state file, trimming and the RPC surface through {@link HaiproControl}.
 */
public final class HaiproDailyTest {
    private static int checks;
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    // 2027-01-15 01:00 UTC = 09:00 in Shanghai: a morning issue.
    static final AtomicLong clock = new AtomicLong(1_800_000_000_000L - 7 * 3_600_000L);
    static final long DAY = 86_400_000L, HOUR = 3_600_000L;

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    static void tick(long ms) { clock.addAndGet(ms); }

    interface Action { void run() throws Exception; }

    static void rejects(String code, Action action) throws Exception {
        try { action.run(); }
        catch (IllegalArgumentException | IllegalStateException expected) {
            check(code.equals(expected.getMessage()), "Expected " + code + " but got " + expected.getMessage());
            return;
        }
        throw new AssertionError("Expected rejection " + code);
    }

    static final class Memory implements ProactiveEventBus.Persistence {
        JSONObject saved; boolean fail;
        public JSONObject load() { return saved == null ? null : new JSONObject(saved.toString()); }
        public void save(JSONObject state) throws Exception { if (fail) throw new java.io.IOException("disk full"); saved = new JSONObject(state.toString()); }
    }

    static JSONObject item(String position, String category, String title) {
        return new JSONObject().put("position", position).put("category", category).put("title", title)
                .put("body", "First paragraph of " + title + ".\n\nSecond paragraph.");
    }

    static JSONObject issue(String lead, String... sides) {
        JSONArray items = new JSONArray().put(item("lead", "AI", lead).put("subtitle", "A deck").put("take", "Worth a look.")
                .put("sourceName", "Example Feed").put("sourceURL", "https://example.org/a/1"));
        for (String side : sides) items.put(item("side", "Dev", side));
        return new JSONObject().put("kicker", "Test kicker").put("editorialTitle", "Leader").put("editorial", "Line one.\nLine two.")
                .put("items", items);
    }

    public static void main(String[] args) throws Exception {
        publishing();
        shelfAndSeal();
        feedback();
        sources();
        persistence();
        controlSurface();
        skill();
        System.out.println("HaiproDailyTest: " + checks + " checks passed");
    }

    static void publishing() throws Exception {
        DailyStore store = new DailyStore(new Memory(), clock::get, ZONE);
        JSONObject empty = store.front(new JSONObject());
        check(empty.getBoolean("available") && empty.isNull("latest") && empty.getInt("editionCount") == 0, "empty paper");
        check(empty.getString("slotNow").equals("morning") && empty.getString("today").equals("2027-01-15"), "today and slot in the paper's zone");
        rejects("DAILY_EDITION_NOT_FOUND", () -> store.getEdition(new JSONObject()));

        JSONObject published = store.publish(issue("Lead story", "Side one", "Side two"));
        check(published.getInt("vol") == 1 && published.getString("slot").equals("morning") && !published.getBoolean("already"), "first issue");
        JSONObject edition = store.getEdition(new JSONObject()).getJSONObject("edition");
        check(edition.getString("schema").equals(DailyStore.SCHEMA) && edition.getString("headline").equals("Lead story"), "issue wire");
        check(edition.getJSONObject("editorial").getString("body").equals("Line one.\n\nLine two."), "leader keeps paragraphs");
        JSONArray items = edition.getJSONArray("items");
        check(items.length() == 3 && items.getJSONObject(0).getString("position").equals("lead"), "lead first");
        JSONObject lead = items.getJSONObject(0);
        check(lead.getString("take").equals("Worth a look.") && lead.getString("sourceURL").equals("https://example.org/a/1")
                && lead.isNull("feedback") && lead.getString("id").startsWith("it"), "story fields");
        check(edition.getInt("readMinutes") >= 1 && edition.getLong("sealedAt") == 0, "read time, unsealed");

        JSONObject retry = store.publish(issue("Lead story", "Side two", "Side one"));
        check(retry.getBoolean("already") && retry.getInt("vol") == 1, "a retried issue is not printed twice");

        // Sides before the lead in the input: the sheet still reads lead, side, brief.
        JSONObject mixed = new JSONObject().put("slot", "evening").put("items", new JSONArray()
                .put(item("brief", "Life", "Brief one")).put(item("side", "Dev", "Side x")).put(item("lead", "AI", "Evening lead")));
        check(store.publish(mixed).getInt("vol") == 2, "evening issue numbered next");
        JSONArray order = store.getEdition(new JSONObject().put("vol", 2)).getJSONObject("edition").getJSONArray("items");
        check(order.getJSONObject(0).getString("position").equals("lead") && order.getJSONObject(2).getString("position").equals("brief")
                && order.getJSONObject(2).getInt("ordinal") == 2, "sheet order");
        check(store.getEdition(new JSONObject().put("vol", 2)).getJSONObject("edition").isNull("editorial"), "no leader is null");

        rejects("DAILY_ITEMS_INVALID", () -> store.publish(new JSONObject().put("items", new JSONArray().put(item("side", "a", "only side")))));
        rejects("DAILY_ITEMS_INVALID", () -> store.publish(new JSONObject().put("items", new JSONArray().put(item("lead", "a", "only lead")))));
        rejects("DAILY_ITEMS_INVALID", () -> store.publish(issue("L", "s1", "s2", "s3", "s4", "s5")));
        rejects("DAILY_ITEMS_INVALID", () -> store.publish(new JSONObject().put("items", new JSONArray())));
        rejects("DAILY_ITEMS_DUPLICATE", () -> store.publish(issue("Same", "Same")));
        rejects("DAILY_SLOT_INVALID", () -> store.publish(issue("L2", "S2").put("slot", "noon")));
        rejects("DAILY_DATE_INVALID", () -> store.publish(issue("L2", "S2").put("date", "2027-01-20")));
        rejects("DAILY_DATE_INVALID", () -> store.publish(issue("L2", "S2").put("date", "15/01/2027")));
        check(store.publish(issue("L2", "S2").put("date", "2027-01-13")).getString("date").equals("2027-01-13"), "two days back is fine");
        rejects("DAILY_TEXT_TOO_LONG", () -> store.publish(issue("x".repeat(81), "S")));
        rejects("DAILY_TITLE_INVALID", () -> store.publish(issue("   ", "S")));
        rejects("DAILY_TITLE_INVALID", () -> store.publish(issue("Bad\u0007title", "S")));
        rejects("DAILY_URL_INVALID", () -> store.publish(new JSONObject().put("items", new JSONArray()
                .put(item("lead", "a", "L3").put("sourceURL", "javascript:alert(1)")).put(item("side", "a", "S3")))));
        rejects("DAILY_URL_INVALID", () -> store.publish(new JSONObject().put("items", new JSONArray()
                .put(item("lead", "a", "L3").put("sourceURL", "https://user:pw@example.org/x")).put(item("side", "a", "S3")))));
        rejects("UNSUPPORTED_PARAMETER", () -> store.publish(issue("L3", "S3").put("voiceScript", "x")));
        rejects("UNSUPPORTED_PARAMETER", () -> store.publish(new JSONObject().put("items", new JSONArray()
                .put(item("lead", "a", "L3").put("imageURL", "https://example.org/i.jpg")).put(item("side", "a", "S3")))));
        rejects("DAILY_CATEGORY_INVALID", () -> store.publish(new JSONObject().put("items", new JSONArray()
                .put(new JSONObject().put("position", "lead").put("title", "No column").put("body", "b")).put(item("side", "a", "S3")))));
        check(store.front(new JSONObject()).getInt("editionCount") == 3, "refused issues print nothing");
    }

    static void shelfAndSeal() throws Exception {
        DailyStore store = new DailyStore(new Memory(), clock::get, ZONE);
        for (int i = 1; i <= 5; i++) store.publish(issue("Lead " + i, "Side " + i).put("slot", i % 2 == 0 ? "evening" : "morning"));
        JSONObject front = store.front(new JSONObject().put("limit", 3));
        check(front.getJSONArray("editions").length() == 3 && front.getJSONArray("editions").getJSONObject(0).getInt("vol") == 5, "shelf newest first");
        check(front.getJSONObject("latest").getInt("vol") == 5 && front.getInt("unsealedCount") == 5, "latest whole, all unsealed");
        JSONObject page = store.listEditions(new JSONObject().put("before", 3).put("limit", 10));
        check(page.getJSONArray("editions").length() == 2 && page.getJSONArray("editions").getJSONObject(0).getInt("vol") == 2
                && page.getInt("total") == 5, "paging back by number");
        rejects("DAILY_LIMIT_INVALID", () -> store.listEditions(new JSONObject().put("limit", 0)));
        String id = front.getJSONObject("latest").getString("id");
        tick(1000);
        JSONObject sealed = store.seal(new JSONObject().put("id", id));
        check(!sealed.getBoolean("already") && sealed.getLong("sealedAt") == clock.get(), "sealed now");
        tick(1000);
        check(store.seal(new JSONObject().put("id", id)).getBoolean("already"), "sealed once");
        check(store.getEdition(new JSONObject().put("id", id)).getJSONObject("edition").getLong("sealedAt") == sealed.getLong("sealedAt"), "stamp kept");
        check(store.front(new JSONObject()).getInt("unsealedCount") == 4, "unsealed count");
        rejects("DAILY_EDITION_NOT_FOUND", () -> store.seal(new JSONObject().put("id", "ed999")));
        rejects("DAILY_EDITION_NOT_FOUND", () -> store.seal(new JSONObject()));
        rejects("DAILY_EDITION_NOT_FOUND", () -> store.getEdition(new JSONObject().put("id", "../x")));
        rejects("DAILY_FIELD_INVALID", () -> store.getEdition(new JSONObject().put("id", id).put("vol", 1)));
        check(store.deleteEdition(new JSONObject().put("id", id)).getBoolean("deleted"), "issue withdrawn");
        check(store.front(new JSONObject()).getJSONObject("latest").getInt("vol") == 4, "the one before is latest again");
        check(store.publish(issue("Lead 6", "Side 6")).getInt("vol") == 6, "numbers are never reused");
    }

    static void feedback() throws Exception {
        DailyStore store = new DailyStore(new Memory(), clock::get, ZONE);
        store.publish(issue("Feedback lead", "Feedback side"));
        JSONArray items = store.getEdition(new JSONObject()).getJSONObject("edition").getJSONArray("items");
        String lead = items.getJSONObject(0).getString("id"), side = items.getJSONObject(1).getString("id");
        JSONObject liked = store.setFeedback(new JSONObject().put("itemId", lead).put("verdict", "like"));
        check(liked.getString("feedback").equals("like") && liked.getString("category").equals("AI") && liked.getDouble("categoryWeight") == 1.25, "like raises the column");
        check(store.getEdition(new JSONObject()).getJSONObject("edition").getJSONArray("items").getJSONObject(0).getString("feedback").equals("like"), "verdict on the story");
        JSONObject muted = store.setFeedback(new JSONObject().put("itemId", lead).put("verdict", "mute"));
        check(muted.getDouble("categoryWeight") == 0.625, "the newer verdict replaces the older");
        check(store.listFeedback(new JSONObject()).getJSONArray("feedback").length() == 1, "one verdict a story");
        JSONObject cleared = store.setFeedback(new JSONObject().put("itemId", lead).put("verdict", JSONObject.NULL));
        check(cleared.isNull("feedback") && cleared.getDouble("categoryWeight") == 1.0, "verdict taken back");
        store.setFeedback(new JSONObject().put("itemId", side).put("verdict", "like"));
        tick(30 * DAY);
        JSONObject listed = store.listFeedback(new JSONObject().put("days", 60));
        check(listed.getJSONObject("profile").getJSONObject("categories").getDouble("Dev") == 1.125, "a verdict fades by half in thirty days");
        JSONObject row = listed.getJSONArray("feedback").getJSONObject(0);
        check(row.getString("title").equals("Feedback side") && row.getInt("vol") == 1 && row.getString("action").equals("like"), "feedback row keeps the story");
        check(store.listFeedback(new JSONObject().put("days", 7)).getJSONArray("feedback").length() == 0, "days window");
        store.deleteEdition(new JSONObject().put("id", store.front(new JSONObject()).getJSONObject("latest").getString("id")));
        check(store.listFeedback(new JSONObject().put("days", 60)).getJSONObject("profile").getInt("feedbackCount") == 1, "feedback outlives its issue");
        rejects("DAILY_ITEM_NOT_FOUND", () -> store.setFeedback(new JSONObject().put("itemId", side).put("verdict", "like")));
        rejects("DAILY_ACTION_INVALID", () -> store.setFeedback(new JSONObject().put("itemId", lead).put("verdict", "clip")));
        rejects("DAILY_ITEM_NOT_FOUND", () -> store.setFeedback(new JSONObject().put("verdict", "like")));
    }

    static void sources() throws Exception {
        DailyStore store = new DailyStore(new Memory(), clock::get, ZONE);
        JSONObject a = store.addSource(new JSONObject().put("name", "Example News").put("url", "https://example.org/feed.xml").put("category", "AI")).getJSONObject("source");
        check(a.getString("slug").equals("example-news") && a.getBoolean("enabled") && a.getDouble("weight") == 1.0 && a.getString("id").startsWith("src"), "added");
        JSONObject b = store.addSource(new JSONObject().put("name", "示例日志").put("url", "https://www.example.net/atom.xml").put("category", "开发者").put("weight", 1.234)).getJSONObject("source");
        check(b.getString("slug").equals("example-net") && b.getDouble("weight") == 1.23, "CJK name takes its slug from the host; weight rounded");
        JSONObject c = store.addSource(new JSONObject().put("name", "Example News").put("url", "https://example.org/other.xml").put("category", "AI")).getJSONObject("source");
        check(c.getString("slug").equals("example-news-2"), "slug made unique");
        rejects("DAILY_SOURCE_DUPLICATE", () -> store.addSource(new JSONObject().put("name", "Again").put("url", "https://example.org/feed.xml").put("category", "AI")));
        rejects("DAILY_SOURCE_DUPLICATE", () -> store.addSource(new JSONObject().put("name", "Again").put("url", "https://example.org/x.xml").put("category", "AI").put("slug", "example-news")));
        rejects("DAILY_SLUG_INVALID", () -> store.addSource(new JSONObject().put("name", "Again").put("url", "https://example.org/x.xml").put("category", "AI").put("slug", "Bad--Slug")));
        rejects("DAILY_URL_INVALID", () -> store.addSource(new JSONObject().put("name", "Bad").put("url", "ftp://example.org/feed").put("category", "AI")));
        rejects("DAILY_URL_INVALID", () -> store.addSource(new JSONObject().put("name", "Bad").put("url", "http://localhost/feed").put("category", "AI")));
        rejects("DAILY_WEIGHT_INVALID", () -> store.addSource(new JSONObject().put("name", "Bad").put("url", "https://example.org/w").put("category", "AI").put("weight", 9)));
        rejects("DAILY_CATEGORY_INVALID", () -> store.addSource(new JSONObject().put("name", "Bad").put("url", "https://example.org/w").put("category", "")));
        rejects("DAILY_TEXT_TOO_LONG", () -> store.addSource(new JSONObject().put("name", "Bad").put("url", "https://example.org/w").put("category", "x".repeat(13))));
        rejects("DAILY_SOURCE_NAME_INVALID", () -> store.addSource(new JSONObject().put("url", "https://example.org/w").put("category", "AI")));
        rejects("UNSUPPORTED_PARAMETER", () -> store.addSource(new JSONObject().put("name", "x").put("url", "https://example.org/w").put("category", "AI").put("builtin", true)));

        JSONArray listed = store.listSources(new JSONObject()).getJSONArray("sources");
        check(listed.length() == 3 && listed.getJSONObject(0).getString("category").equals("AI")
                && store.listSources(new JSONObject()).getInt("limit") == DailyStore.MAX_SOURCES, "listed by column then name");

        tick(1000);
        JSONObject off = store.updateSource(new JSONObject().put("id", "example-news").put("enabled", false)).getJSONObject("source");
        check(!off.getBoolean("enabled") && off.getString("id").equals(a.getString("id")), "found by slug, switched off");
        check(store.front(new JSONObject()).getInt("enabledSourceCount") == 2 && store.front(new JSONObject()).getInt("sourceCount") == 3, "front counts sources");
        JSONObject reported = store.updateSource(new JSONObject().put("id", b.getString("id")).put("lastStatus", "failed").put("lastError", "timeout").put("lastEntryCount", 0)).getJSONObject("source");
        check(reported.getString("lastStatus").equals("failed") && reported.getString("lastError").equals("timeout") && reported.getLong("lastFetchedAt") == clock.get(), "fetch report");
        JSONObject moved = store.updateSource(new JSONObject().put("id", b.getString("id")).put("url", "https://example.net/new.xml")).getJSONObject("source");
        check(moved.getString("lastStatus").isEmpty() && moved.getLong("lastFetchedAt") == 0, "a moved feed starts over");
        rejects("DAILY_SOURCE_DUPLICATE", () -> store.updateSource(new JSONObject().put("id", b.getString("id")).put("url", "https://example.org/feed.xml")));
        rejects("DAILY_FIELD_INVALID", () -> store.updateSource(new JSONObject().put("id", b.getString("id")).put("enabled", "no")));
        rejects("DAILY_FIELD_INVALID", () -> store.updateSource(new JSONObject().put("id", b.getString("id")).put("lastError", "orphan")));
        rejects("DAILY_FIELD_INVALID", () -> store.updateSource(new JSONObject().put("id", b.getString("id")).put("lastStatus", "great")));
        rejects("DAILY_SOURCE_NOT_FOUND", () -> store.updateSource(new JSONObject().put("id", "nope").put("enabled", true)));
        rejects("DAILY_SOURCE_NOT_FOUND", () -> store.updateSource(new JSONObject().put("enabled", true)));

        // A story can name its source: the column and the name come from it when not given.
        JSONObject sourced = new JSONObject().put("items", new JSONArray()
                .put(new JSONObject().put("position", "lead").put("sourceId", a.getString("id")).put("title", "Sourced lead").put("body", "b"))
                .put(item("side", "Dev", "Plain side")));
        store.publish(sourced);
        JSONObject first = store.getEdition(new JSONObject()).getJSONObject("edition").getJSONArray("items").getJSONObject(0);
        check(first.getString("category").equals("AI") && first.getString("sourceName").equals("Example News") && first.getString("sourceId").equals(a.getString("id")), "story from a source");
        rejects("DAILY_SOURCE_NOT_FOUND", () -> store.publish(new JSONObject().put("items", new JSONArray()
                .put(item("lead", "a", "Ghost").put("sourceId", "src999")).put(item("side", "a", "S")))));

        check(store.removeSource(new JSONObject().put("id", c.getString("id"))).getBoolean("removed"), "removed");
        rejects("DAILY_SOURCE_NOT_FOUND", () -> store.removeSource(new JSONObject().put("id", c.getString("id"))));
        check(store.listSources(new JSONObject()).getInt("count") == 2, "two left");
        JSONObject profile = store.listFeedback(new JSONObject()).getJSONObject("profile");
        check(profile.getJSONArray("sources").length() == 2 && profile.getJSONArray("sources").getJSONObject(0).getDouble("effective") == 1.0, "profile lists sources");

        DailyStore full = new DailyStore(new Memory(), clock::get, ZONE);
        for (int i = 0; i < DailyStore.MAX_SOURCES; i++)
            full.addSource(new JSONObject().put("name", "Feed " + i).put("url", "https://example.org/f/" + i).put("category", "AI"));
        rejects("DAILY_SOURCES_FULL", () -> full.addSource(new JSONObject().put("name", "One more").put("url", "https://example.org/more").put("category", "AI")));
    }

    static void persistence() throws Exception {
        File root = Files.createTempDirectory("haipro-daily").toFile();
        try {
            HaiproStateFile file = new HaiproStateFile(root, "daily", DailyStore.VERSION);
            DailyStore store = new DailyStore(file, clock::get, ZONE);
            store.addSource(new JSONObject().put("name", "Kept").put("url", "https://example.org/kept").put("category", "AI"));
            store.publish(issue("Kept lead", "Kept side"));
            DailyStore reopened = new DailyStore(new HaiproStateFile(root, "daily", DailyStore.VERSION), clock::get, ZONE);
            check(reopened.front(new JSONObject()).getJSONObject("latest").getString("headline").equals("Kept lead")
                    && reopened.listSources(new JSONObject()).getInt("count") == 1, "survives a restart");
            if (!System.getProperty("os.name", "").startsWith("Windows")) {
                String mode = java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(new File(root, "daily.json").toPath()));
                check(mode.equals("rw-------"), "owner-only state file: " + mode);
            }

            Memory memory = new Memory();
            DailyStore failing = new DailyStore(memory, clock::get, ZONE);
            failing.publish(issue("Saved", "Side"));
            memory.fail = true;
            try { failing.publish(issue("Lost", "Side")); throw new AssertionError("save failure must surface"); }
            catch (java.io.IOException expected) { check(true, "save failure surfaces"); }
            check(failing.front(new JSONObject()).getInt("editionCount") == 1, "a failed save changes nothing");

            // Trimming: long issues push the oldest out before the document outgrows its file.
            DailyStore big = new DailyStore(new Memory(), clock::get, ZONE);
            String body = "字".repeat(5900);
            for (int i = 0; i < 60; i++) {
                JSONArray items = new JSONArray().put(item("lead", "AI", "Big " + i).put("body", body));
                for (int s = 0; s < 4; s++) items.put(item("side", "AI", "Big " + i + " side " + s).put("body", body));
                for (int s = 0; s < 12; s++) items.put(item("brief", "AI", "Big " + i + " brief " + s).put("body", body));
                big.publish(new JSONObject().put("items", items).put("slot", i % 2 == 0 ? "morning" : "evening"));
                tick(HOUR);
            }
            JSONObject front = big.front(new JSONObject().put("limit", 100));
            check(front.getInt("editionCount") < 60 && front.getJSONObject("latest").getInt("vol") == 60, "oldest issues trimmed, newest kept");
        } finally {
            HaiproWorkItemsTest.deleteTree(root);
        }
    }

    static void controlSurface() throws Exception {
        WorkItemStore items = new WorkItemStore(new Memory(), clock::get);
        RemoteNodeBridge remote = new RemoteNodeBridge(() -> null, name -> null, new Memory(),
                (m, u, h, b) -> { throw new java.io.IOException("offline"); }, clock::get, items);
        HaiproControl control = new HaiproControl(items, new HeartbeatEvaluator(items, ZONE), remote, (s, f) -> new JSONObject(), null, ZONE);
        rejects("DAILY_UNAVAILABLE", () -> control.control(new JSONObject().put("action", "daily/front")));
        control.attachDaily(new DailyStore(new Memory(), clock::get, ZONE));
        for (String action : new String[]{"daily/front", "daily/editions/list", "daily/editions/get", "daily/editions/publish", "daily/editions/seal",
                "daily/editions/delete", "daily/feedback/set", "daily/feedback/list", "daily/sources/list", "daily/sources/add",
                "daily/sources/update", "daily/sources/remove"})
            check(HaiproControl.ACTIONS.contains(action), "action registered: " + action);
        check(control.control(new JSONObject().put("op", "haipro").put("action", "daily/front")).getBoolean("available"), "front through the op");
        JSONObject published = control.control(issue("Op lead", "Op side").put("op", "haipro").put("action", "daily/editions/publish"));
        check(published.getInt("vol") == 1, "publish through the op");
        rejects("UNSUPPORTED_PARAMETER", () -> control.control(new JSONObject().put("action", "daily/front").put("params", new JSONObject())));
        rejects("HAIPRO_ACTION_INVALID", () -> control.control(new JSONObject().put("action", "daily/press/print")));
        JSONObject front = control.control(new JSONObject().put("action", "daily/front"));
        String lead = front.getJSONObject("latest").getJSONArray("items").getJSONObject(0).getString("id");
        // The verdict travels as "verdict": "action" is the op's own routing key.
        check(control.control(new JSONObject().put("action", "daily/feedback/set").put("itemId", lead).put("verdict", "like"))
                .getString("feedback").equals("like"), "feedback through the op");
    }

    /** The built-in skill documents every daily/* call and code the Agent needs to be the press. */
    static void skill() throws Exception {
        String skill = Files.readString(java.nio.file.Path.of("system/assistant/assets/skills/haipro-personal-workflow/SKILL.md"));
        for (String action : HaiproControl.ACTIONS) if (action.startsWith("daily/")) check(skill.contains(action), "skill documents " + action);
        for (String needle : new String[]{"DAILY_ITEMS_INVALID", "DAILY_SOURCE_DUPLICATE", "\"verdict\"", "lastStatus", "already"})
            check(skill.contains(needle), "skill documents " + needle);
        java.util.regex.Matcher description = java.util.regex.Pattern.compile("(?m)^description: (.*)$").matcher(skill);
        check(description.find() && description.group(1).contains("daily/*") && description.group(1).length() <= 1024, "skill index names daily/*");
    }
}
