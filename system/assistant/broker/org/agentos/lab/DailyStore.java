package org.agentos.lab;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro Daily (HaiPro 日报): a private newspaper printed from the owner's own feeds, kept in one owner-only
 * document ({@code <runtime>/haipro/daily.json}). The phone has no press of its own: the Agent reads the enabled
 * sources ({@code daily/sources/list}), writes an issue and publishes it here ({@code daily/editions/publish});
 * the HaiPro Daily app reads, seals and gives feedback through the open-access provider ({@code taku.root}).
 *
 * <ul>
 *   <li><b>editions</b>: one issue each, numbered ({@code vol}) in publishing order, with its date, slot
 *       ({@code morning} 晨刊 / {@code evening} 夜刊), an optional kicker, the editor's leader ({@code editorial})
 *       and its stories. A story has a place on the sheet ({@code lead} exactly one, {@code side} 1–4,
 *       {@code brief} up to 12), a column ({@code category}), headline, deck, running text, the editor's take
 *       and its source. An issue is sealed once ({@code sealedAt}, 今日已阅毕).</li>
 *   <li><b>feedback</b>: 多印此类 ({@code like}) / 少印此类 ({@code mute}), one verdict a story, the newer replacing
 *       the older. Each row keeps the story's column, source and headline, so the interest profile outlives the
 *       issue; a verdict fades by half every thirty days.</li>
 *   <li><b>sources</b>: the feeds the press reads (name, address, column, weight 0.1–5, enabled), with what the
 *       last fetch reported ({@code lastStatus}, {@code lastError}, {@code lastEntryCount}).</li>
 * </ul>
 *
 * <p>The rules follow the Renma Times (server/aiteam/daily_paper.py) so issues written for one read the same in
 * the other. Same commit discipline as {@link WorkItemStore}: mutate a copy, persist it, then publish it; unknown
 * parameters are refused with {@code UNSUPPORTED_PARAMETER}. When the document would outgrow the state file, the
 * oldest issues leave first; their feedback stays.
 */
final class DailyStore {
    static final int VERSION = 1;
    static final String SCHEMA = "haipro.daily/1";
    static final int MAX_SIDE = 4, MAX_BRIEF = 12, MAX_SOURCES = 80, MAX_EDITIONS = 200, MAX_FEEDBACK = 2000;
    static final int MAX_CATEGORY = 12, MAX_TITLE = 80, MAX_SUBTITLE = 120, MAX_BODY = 6000, MAX_TAKE = 600;
    static final int MAX_KICKER = 24, MAX_EDITORIAL_TITLE = 40, MAX_EDITORIAL = 2000, MAX_SOURCE_NAME = 40;
    static final int MAX_NOTE = 200, MAX_URL = 2000, MAX_ERROR = 80;
    static final long KEEP_BYTES = 3L * 1024 * 1024;
    static final double HALF_LIFE_DAYS = 30.0;
    static final Set<String> SLOTS = Set.of("morning", "evening"), POSITIONS_SET = Set.of("lead", "side", "brief");
    static final List<String> POSITIONS = List.of("lead", "side", "brief");
    static final Set<String> FETCH_STATUSES = Set.of("ok", "empty", "failed");
    static final Set<String> PUBLISH_FIELDS = Set.of("slot", "date", "kicker", "editorialTitle", "editorial", "items");
    static final Set<String> ITEM_FIELDS = Set.of("position", "category", "title", "subtitle", "body", "take", "sourceId",
            "sourceName", "sourceURL", "articleAt");
    static final Set<String> SOURCE_ADD_FIELDS = Set.of("name", "url", "category", "weight", "note", "slug");
    static final Set<String> SOURCE_UPDATE_FIELDS = Set.of("id", "name", "url", "category", "weight", "enabled", "note",
            "lastStatus", "lastError", "lastEntryCount");
    private static final String SLUG = "[a-z0-9](?:[a-z0-9]|-(?=[a-z0-9])){1,47}";

    private final ProactiveEventBus.Persistence persistence;
    private final LongSupplier clock;
    private final ZoneId zone;
    private JSONObject state;

    DailyStore(ProactiveEventBus.Persistence persistence, LongSupplier clock, ZoneId zone) throws Exception {
        this.persistence = persistence;
        this.clock = clock;
        this.zone = zone;
        JSONObject loaded = persistence.load();
        state = loaded == null ? empty() : validate(loaded);
    }

    private static JSONObject empty() throws Exception {
        return new JSONObject().put("version", VERSION).put("nextSeq", 1).put("nextVol", 1)
                .put("editions", new JSONArray()).put("feedback", new JSONArray()).put("sources", new JSONObject());
    }

    private static JSONObject validate(JSONObject loaded) throws Exception {
        if (loaded.optInt("version") != VERSION) throw new IllegalStateException("DAILY_STORE_UNSUPPORTED_VERSION");
        loaded.getLong("nextSeq");
        loaded.getLong("nextVol");
        loaded.getJSONArray("editions");
        loaded.getJSONArray("feedback");
        loaded.getJSONObject("sources");
        return loaded;
    }

    long now() { return clock.getAsLong(); }

    private synchronized <T> T change(WorkItemStore.Change<T> operation) throws Exception {
        JSONObject next = new JSONObject(state.toString());
        T result = operation.apply(next);
        trim(next);
        persistence.save(next);
        state = next;
        return result;
    }

    private synchronized JSONObject snapshot() { return state; }

    /** Oldest issues leave first once there are too many or the document would outgrow its file; feedback stays. */
    private static void trim(JSONObject next) throws Exception {
        JSONArray editions = next.getJSONArray("editions");
        while (editions.length() > MAX_EDITIONS) editions.remove(0);
        JSONArray feedback = next.getJSONArray("feedback");
        while (feedback.length() > MAX_FEEDBACK) feedback.remove(0);
        while (editions.length() > 1 && next.toString().getBytes(StandardCharsets.UTF_8).length > KEEP_BYTES) editions.remove(0);
    }

    JSONObject control(String action, JSONObject spec) throws Exception {
        switch (action) {
            case "daily/front": return front(spec);
            case "daily/editions/list": return listEditions(spec);
            case "daily/editions/get": return getEdition(spec);
            case "daily/editions/publish": return publish(spec);
            case "daily/editions/seal": return seal(spec);
            case "daily/editions/delete": return deleteEdition(spec);
            case "daily/feedback/set": return setFeedback(spec);
            case "daily/feedback/list": return listFeedback(spec);
            case "daily/sources/list": return listSources(spec);
            case "daily/sources/add": return addSource(spec);
            case "daily/sources/update": return updateSource(spec);
            case "daily/sources/remove": return removeSource(spec);
            default: throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        }
    }

    // ---------------------------------------------------------------- validation

    /** One line of type: NFC, whitespace collapsed, no control or format characters (ZWJ and VS15 kept). */
    static String line(Object raw, int max, boolean required, String code) {
        if (raw == null || raw == JSONObject.NULL) {
            if (required) throw new IllegalArgumentException(code);
            return "";
        }
        if (!(raw instanceof String value)) throw new IllegalArgumentException(code);
        String text = String.join(" ", Normalizer.normalize(value, Normalizer.Form.NFC).trim().split("\\s+"));
        if (hasControl(text, false)) throw new IllegalArgumentException(code);
        if (required && text.isEmpty()) throw new IllegalArgumentException(code);
        if (text.codePointCount(0, text.length()) > max) throw new IllegalArgumentException("DAILY_TEXT_TOO_LONG");
        return text;
    }

    /** Running text: paragraphs kept (a blank line between them), everything inside a paragraph collapsed. */
    static String text(Object raw, int max, boolean required, String code) {
        if (raw == null || raw == JSONObject.NULL) {
            if (required) throw new IllegalArgumentException(code);
            return "";
        }
        if (!(raw instanceof String value)) throw new IllegalArgumentException(code);
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFC).replace("\r\n", "\n").replace('\r', '\n');
        if (hasControl(normalized, true)) throw new IllegalArgumentException(code);
        List<String> paragraphs = new ArrayList<>();
        for (String part : normalized.split("\n")) {
            String p = String.join(" ", part.trim().split("\\s+")).trim();
            if (!p.isEmpty()) paragraphs.add(p);
        }
        String clean = String.join("\n\n", paragraphs);
        if (required && clean.isEmpty()) throw new IllegalArgumentException(code);
        if (clean.codePointCount(0, clean.length()) > max) throw new IllegalArgumentException("DAILY_TEXT_TOO_LONG");
        return clean;
    }

    private static boolean hasControl(String text, boolean newlines) {
        for (int i = 0; i < text.length(); ) {
            int c = text.codePointAt(i);
            i += Character.charCount(c);
            if (newlines && (c == '\n' || c == '\t')) continue;
            if (c == 0x200D || c == 0xFE0E) continue;
            int type = Character.getType(c);
            if (type == Character.CONTROL || type == Character.FORMAT) return true;
        }
        return false;
    }

    /** A public web address: http or https, a named host with a dot, no credentials, no spaces. Nothing is fetched. */
    static String url(Object raw, boolean required) {
        if (raw == null || raw == JSONObject.NULL || "".equals(raw)) {
            if (required) throw new IllegalArgumentException("DAILY_URL_INVALID");
            return "";
        }
        if (!(raw instanceof String value) || value.length() < 10 || value.length() > MAX_URL) throw new IllegalArgumentException("DAILY_URL_INVALID");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '\\') throw new IllegalArgumentException("DAILY_URL_INVALID");
        }
        java.net.URI uri;
        try { uri = new java.net.URI(value); }
        catch (java.net.URISyntaxException bad) { throw new IllegalArgumentException("DAILY_URL_INVALID"); }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost();
        if (!(scheme.equals("http") || scheme.equals("https")) || !host.contains(".") || uri.getUserInfo() != null)
            throw new IllegalArgumentException("DAILY_URL_INVALID");
        return value;
    }

    static double weight(Object raw) {
        if (!(raw instanceof Number n) || raw instanceof Boolean) throw new IllegalArgumentException("DAILY_WEIGHT_INVALID");
        double value = n.doubleValue();
        if (Double.isNaN(value) || Double.isInfinite(value) || value < 0.1 || value > 5) throw new IllegalArgumentException("DAILY_WEIGHT_INVALID");
        return Math.round(value * 100) / 100.0;
    }

    static int bounded(JSONObject spec, String name, int fallback, int min, int max, String code) {
        if (!spec.has(name)) return fallback;
        Object raw = spec.opt(name);
        if (!(raw instanceof Number n) || n.doubleValue() != n.intValue() || n.intValue() < min || n.intValue() > max)
            throw new IllegalArgumentException(code);
        return n.intValue();
    }

    private static String id(Object raw, String code) {
        if (!(raw instanceof String value) || !value.matches("[a-z]{1,4}[0-9]{1,12}")) throw new IllegalArgumentException(code);
        return value;
    }

    private String nextId(JSONObject next, String prefix) throws Exception {
        long seq = next.getLong("nextSeq");
        next.put("nextSeq", seq + 1);
        return prefix + seq;
    }

    LocalDate today() { return Instant.ofEpochMilli(now()).atZone(zone).toLocalDate(); }

    /** The morning issue until 15:00, the evening one after (the Renma Times rule). */
    String slotNow() { return Instant.ofEpochMilli(now()).atZone(zone).getHour() < 15 ? "morning" : "evening"; }

    // ---------------------------------------------------------------- editions

    private static JSONObject summary(JSONObject edition) throws Exception {
        JSONArray items = edition.getJSONArray("items");
        String headline = "";
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.getJSONObject(i);
            if (item.getString("position").equals("lead")) { headline = item.getString("title"); break; }
        }
        return new JSONObject().put("id", edition.getString("id")).put("vol", edition.getInt("vol"))
                .put("date", edition.getString("date")).put("slot", edition.getString("slot"))
                .put("kicker", edition.optString("kicker")).put("headline", headline).put("itemCount", items.length())
                .put("origin", edition.optString("origin", "agent")).put("publishedAt", edition.getLong("publishedAt"))
                .put("sealedAt", edition.optLong("sealedAt", 0));
    }

    private static JSONObject wire(JSONObject state, JSONObject edition) throws Exception {
        Map<String, String> verdicts = verdicts(state);
        JSONObject out = summary(edition).put("schema", SCHEMA).put("readMinutes", edition.optInt("readMinutes", 1));
        String editorial = edition.optString("editorial");
        out.put("editorial", editorial.isEmpty() ? JSONObject.NULL
                : new JSONObject().put("title", edition.optString("editorialTitle")).put("body", editorial));
        JSONArray items = new JSONArray();
        JSONArray stored = edition.getJSONArray("items");
        for (int i = 0; i < stored.length(); i++) {
            JSONObject item = new JSONObject(stored.getJSONObject(i).toString());
            String verdict = verdicts.get(item.getString("id"));
            item.put("feedback", verdict == null ? JSONObject.NULL : verdict);
            items.put(item);
        }
        return out.put("items", items);
    }

    private static Map<String, String> verdicts(JSONObject state) throws Exception {
        Map<String, String> out = new HashMap<>();
        JSONArray feedback = state.getJSONArray("feedback");
        for (int i = 0; i < feedback.length(); i++) {
            JSONObject row = feedback.getJSONObject(i);
            out.put(row.getString("itemId"), row.getString("action"));
        }
        return out;
    }

    private static JSONObject findEdition(JSONObject state, JSONObject spec) throws Exception {
        JSONArray editions = state.getJSONArray("editions");
        if (spec.has("id") && spec.has("vol")) throw new IllegalArgumentException("DAILY_FIELD_INVALID");
        if (spec.has("id")) {
            String wanted = id(spec.opt("id"), "DAILY_EDITION_NOT_FOUND");
            for (int i = 0; i < editions.length(); i++) if (editions.getJSONObject(i).getString("id").equals(wanted)) return editions.getJSONObject(i);
            throw new IllegalArgumentException("DAILY_EDITION_NOT_FOUND");
        }
        if (spec.has("vol")) {
            int vol = bounded(spec, "vol", 0, 1, Integer.MAX_VALUE, "DAILY_EDITION_NOT_FOUND");
            for (int i = 0; i < editions.length(); i++) if (editions.getJSONObject(i).getInt("vol") == vol) return editions.getJSONObject(i);
            throw new IllegalArgumentException("DAILY_EDITION_NOT_FOUND");
        }
        if (editions.length() == 0) throw new IllegalArgumentException("DAILY_EDITION_NOT_FOUND");
        return editions.getJSONObject(editions.length() - 1);
    }

    /** The paper as the app first needs it: the newest issue whole, the shelf of past ones, the counts. */
    JSONObject front(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("limit"));
        int limit = bounded(spec, "limit", 40, 1, 100, "DAILY_LIMIT_INVALID");
        JSONObject state = snapshot();
        JSONArray editions = state.getJSONArray("editions");
        JSONArray shelf = new JSONArray();
        int unsealed = 0;
        for (int i = editions.length() - 1; i >= 0; i--) {
            JSONObject e = editions.getJSONObject(i);
            if (e.optLong("sealedAt", 0) == 0) unsealed++;
            if (shelf.length() < limit) shelf.put(summary(e));
        }
        int enabled = 0;
        JSONObject sources = state.getJSONObject("sources");
        for (Iterator<String> it = sources.keys(); it.hasNext(); ) if (sources.getJSONObject(it.next()).optBoolean("enabled", true)) enabled++;
        return new JSONObject().put("schema", SCHEMA).put("available", true)
                .put("latest", editions.length() == 0 ? JSONObject.NULL : wire(state, editions.getJSONObject(editions.length() - 1)))
                .put("editions", shelf).put("editionCount", editions.length()).put("unsealedCount", unsealed)
                .put("sourceCount", sources.length()).put("enabledSourceCount", enabled)
                .put("today", today().toString()).put("slotNow", slotNow()).put("zone", zone.getId());
    }

    /** Past issues, newest first; {@code before} pages back by issue number. */
    JSONObject listEditions(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("before", "limit"));
        int before = bounded(spec, "before", Integer.MAX_VALUE, 1, Integer.MAX_VALUE, "DAILY_FIELD_INVALID");
        int limit = bounded(spec, "limit", 30, 1, 100, "DAILY_LIMIT_INVALID");
        JSONArray editions = snapshot().getJSONArray("editions"), out = new JSONArray();
        for (int i = editions.length() - 1; i >= 0 && out.length() < limit; i--) {
            JSONObject e = editions.getJSONObject(i);
            if (e.getInt("vol") < before) out.put(summary(e));
        }
        return new JSONObject().put("editions", out).put("total", editions.length());
    }

    /** One issue whole by {@code id} or {@code vol}; the newest without either. */
    JSONObject getEdition(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("id", "vol"));
        JSONObject state = snapshot();
        return new JSONObject().put("edition", wire(state, findEdition(state, spec)));
    }

    JSONObject seal(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("id"));
        if (!spec.has("id")) throw new IllegalArgumentException("DAILY_EDITION_NOT_FOUND");
        return change(next -> {
            JSONObject edition = findEdition(next, spec);
            boolean already = edition.optLong("sealedAt", 0) > 0;
            if (!already) edition.put("sealedAt", now());
            return new JSONObject().put("id", edition.getString("id")).put("vol", edition.getInt("vol"))
                    .put("sealedAt", edition.getLong("sealedAt")).put("already", already);
        });
    }

    JSONObject deleteEdition(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("id"));
        if (!spec.has("id")) throw new IllegalArgumentException("DAILY_EDITION_NOT_FOUND");
        return change(next -> {
            JSONObject edition = findEdition(next, spec);
            JSONArray editions = next.getJSONArray("editions");
            for (int i = 0; i < editions.length(); i++) if (editions.getJSONObject(i) == edition) { editions.remove(i); break; }
            return new JSONObject().put("deleted", true).put("id", edition.getString("id")).put("vol", edition.getInt("vol"));
        });
    }

    /**
     * Prints one issue and gives it the next number. A retry of the same issue (same date, slot and headlines)
     * answers the issue already printed with {@code already: true} instead of printing it twice.
     */
    JSONObject publish(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, PUBLISH_FIELDS);
        String slot = spec.has("slot") ? slot(spec.opt("slot")) : slotNow();
        LocalDate day = today();
        if (spec.has("date")) {
            if (!(spec.opt("date") instanceof String raw)) throw new IllegalArgumentException("DAILY_DATE_INVALID");
            try { day = LocalDate.parse(raw); } catch (DateTimeParseException bad) { throw new IllegalArgumentException("DAILY_DATE_INVALID"); }
            if (Math.abs(day.toEpochDay() - today().toEpochDay()) > 2) throw new IllegalArgumentException("DAILY_DATE_INVALID");
        }
        String kicker = line(spec.opt("kicker"), MAX_KICKER, false, "DAILY_FIELD_INVALID");
        String editorial = text(spec.opt("editorial"), MAX_EDITORIAL, false, "DAILY_FIELD_INVALID");
        String editorialTitle = editorial.isEmpty() ? "" : line(spec.opt("editorialTitle"), MAX_EDITORIAL_TITLE, false, "DAILY_FIELD_INVALID");
        if (!(spec.opt("items") instanceof JSONArray raw) || raw.length() == 0 || raw.length() > 1 + MAX_SIDE + MAX_BRIEF)
            throw new IllegalArgumentException("DAILY_ITEMS_INVALID");
        String date = day.toString();
        return change(next -> {
            JSONObject sources = next.getJSONObject("sources");
            List<JSONObject> items = new ArrayList<>();
            for (int i = 0; i < raw.length(); i++) items.add(cleanItem(raw.opt(i), sources));
            int[] counts = new int[3];
            for (JSONObject item : items) counts[POSITIONS.indexOf(item.getString("position"))]++;
            if (counts[0] != 1 || counts[1] < 1 || counts[1] > MAX_SIDE || counts[2] > MAX_BRIEF) throw new IllegalArgumentException("DAILY_ITEMS_INVALID");
            items.sort((a, b) -> POSITIONS.indexOf(a.optString("position")) - POSITIONS.indexOf(b.optString("position")));
            Set<String> titles = new HashSet<>();
            for (JSONObject item : items) if (!titles.add(item.getString("title"))) throw new IllegalArgumentException("DAILY_ITEMS_DUPLICATE");
            JSONArray editions = next.getJSONArray("editions");
            for (int i = 0; i < editions.length(); i++) {
                JSONObject old = editions.getJSONObject(i);
                if (!old.getString("date").equals(date) || !old.getString("slot").equals(slot)) continue;
                Set<String> oldTitles = new HashSet<>();
                JSONArray oldItems = old.getJSONArray("items");
                for (int j = 0; j < oldItems.length(); j++) oldTitles.add(oldItems.getJSONObject(j).getString("title"));
                if (oldTitles.equals(titles)) return publishResult(old, true);
            }
            int vol = next.getInt("nextVol");
            next.put("nextVol", vol + 1);
            JSONObject edition = new JSONObject().put("id", nextId(next, "ed")).put("vol", vol).put("date", date).put("slot", slot)
                    .put("kicker", kicker).put("editorialTitle", editorialTitle).put("editorial", editorial)
                    .put("origin", "agent").put("publishedAt", now()).put("sealedAt", 0);
            JSONArray stored = new JSONArray();
            int chars = editorial.length();
            for (int ordinal = 0; ordinal < items.size(); ordinal++) {
                JSONObject item = items.get(ordinal).put("id", nextId(next, "it")).put("ordinal", ordinal);
                chars += item.getString("body").length();
                stored.put(item);
            }
            edition.put("readMinutes", Math.max(1, Math.min(90, (int) Math.ceil(chars / 500.0)))).put("items", stored);
            editions.put(edition);
            return publishResult(edition, false);
        });
    }

    private static JSONObject publishResult(JSONObject edition, boolean already) throws Exception {
        return new JSONObject().put("published", true).put("already", already).put("id", edition.getString("id"))
                .put("vol", edition.getInt("vol")).put("date", edition.getString("date")).put("slot", edition.getString("slot"))
                .put("itemCount", edition.getJSONArray("items").length());
    }

    static String slot(Object raw) {
        if (!(raw instanceof String value) || !SLOTS.contains(value)) throw new IllegalArgumentException("DAILY_SLOT_INVALID");
        return value;
    }

    private JSONObject cleanItem(Object raw, JSONObject sources) throws Exception {
        if (!(raw instanceof JSONObject in)) throw new IllegalArgumentException("DAILY_ITEMS_INVALID");
        WorkItemStore.only(in, ITEM_FIELDS);
        if (!(in.opt("position") instanceof String position) || !POSITIONS_SET.contains(position)) throw new IllegalArgumentException("DAILY_ITEMS_INVALID");
        JSONObject source = null;
        if (in.has("sourceId")) source = findSource(sources, in.opt("sourceId"));
        String category = in.has("category") || source == null ? line(in.opt("category"), MAX_CATEGORY, true, "DAILY_CATEGORY_INVALID")
                : source.getString("category");
        String sourceName = line(in.opt("sourceName"), MAX_SOURCE_NAME, false, "DAILY_FIELD_INVALID");
        if (sourceName.isEmpty() && source != null) sourceName = source.getString("name");
        JSONObject item = new JSONObject().put("position", position).put("category", category)
                .put("title", line(in.opt("title"), MAX_TITLE, true, "DAILY_TITLE_INVALID"))
                .put("subtitle", line(in.opt("subtitle"), MAX_SUBTITLE, false, "DAILY_FIELD_INVALID"))
                .put("body", text(in.opt("body"), MAX_BODY, true, "DAILY_BODY_INVALID"))
                .put("take", text(in.opt("take"), MAX_TAKE, false, "DAILY_FIELD_INVALID"))
                .put("sourceId", source == null ? "" : source.getString("id"))
                .put("sourceName", sourceName).put("sourceURL", url(in.opt("sourceURL"), false));
        if (in.has("articleAt")) item.put("articleAt", PersonalAssetStore.time(in.opt("articleAt"), "DAILY_FIELD_INVALID"));
        else item.put("articleAt", 0);
        return item;
    }

    // ---------------------------------------------------------------- feedback

    JSONObject setFeedback(JSONObject spec) throws Exception {
        // "verdict", not "action": "action" is the haipro op's routing key and the open-access provider refuses it.
        WorkItemStore.only(spec, Set.of("itemId", "verdict"));
        String itemId = id(spec.opt("itemId"), "DAILY_ITEM_NOT_FOUND");
        Object rawAction = spec.opt("verdict");
        String action;
        if (rawAction == null || rawAction == JSONObject.NULL) action = null;
        else if (rawAction instanceof String value && (value.equals("like") || value.equals("mute"))) action = value;
        else throw new IllegalArgumentException("DAILY_ACTION_INVALID");
        return change(next -> {
            JSONObject item = null, edition = null;
            JSONArray editions = next.getJSONArray("editions");
            for (int i = 0; i < editions.length() && item == null; i++) {
                JSONArray items = editions.getJSONObject(i).getJSONArray("items");
                for (int j = 0; j < items.length(); j++) {
                    if (items.getJSONObject(j).getString("id").equals(itemId)) { item = items.getJSONObject(j); edition = editions.getJSONObject(i); break; }
                }
            }
            if (item == null) throw new IllegalArgumentException("DAILY_ITEM_NOT_FOUND");
            JSONArray feedback = next.getJSONArray("feedback");
            for (int i = feedback.length() - 1; i >= 0; i--) if (feedback.getJSONObject(i).getString("itemId").equals(itemId)) feedback.remove(i);
            if (action != null) {
                feedback.put(new JSONObject().put("id", nextId(next, "fb")).put("itemId", itemId).put("editionId", edition.getString("id"))
                        .put("vol", edition.getInt("vol")).put("action", action).put("category", item.getString("category"))
                        .put("sourceName", item.optString("sourceName")).put("title", item.getString("title")).put("at", now()));
            }
            JSONObject profile = profile(next, now());
            return new JSONObject().put("itemId", itemId).put("feedback", action == null ? JSONObject.NULL : action)
                    .put("category", item.getString("category"))
                    .put("categoryWeight", profile.getJSONObject("categories").optDouble(item.getString("category"), 1.0));
        });
    }

    /** Recent verdicts, newest first, and the profile they add up to. */
    JSONObject listFeedback(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("days", "limit"));
        int days = bounded(spec, "days", 30, 1, 365, "DAILY_FIELD_INVALID");
        int limit = bounded(spec, "limit", 60, 1, 200, "DAILY_LIMIT_INVALID");
        JSONObject state = snapshot();
        long now = now(), since = now - days * 86_400_000L;
        JSONArray rows = state.getJSONArray("feedback"), out = new JSONArray();
        for (int i = rows.length() - 1; i >= 0 && out.length() < limit; i--) {
            JSONObject row = rows.getJSONObject(i);
            if (row.getLong("at") >= since) out.put(new JSONObject(row.toString()));
        }
        return new JSONObject().put("feedback", out).put("profile", profile(state, now));
    }

    /**
     * Each column's standing (多印 raises it, 少印 lowers it: {@code clamp(1 + 0.25·score, 0.25, 2.5)}) and each
     * source's ({@code clamp(1 + 0.15·score, 0.4, 2)} times its own weight); a verdict fades by half every thirty days.
     */
    static JSONObject profile(JSONObject state, long now) throws Exception {
        Map<String, Double> categories = new HashMap<>(), sources = new HashMap<>();
        JSONArray rows = state.getJSONArray("feedback");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            double age = Math.max(0, (now - row.getLong("at")) / 86_400_000.0);
            double value = (row.getString("action").equals("like") ? 1.0 : -1.5) * Math.pow(0.5, age / HALF_LIFE_DAYS);
            categories.merge(row.getString("category"), value, Double::sum);
            if (!row.optString("sourceName").isEmpty()) sources.merge(row.getString("sourceName"), value, Double::sum);
        }
        JSONObject cats = new JSONObject();
        for (Map.Entry<String, Double> e : categories.entrySet()) cats.put(e.getKey(), round3(clamp(1 + 0.25 * e.getValue(), 0.25, 2.5)));
        JSONArray feeds = new JSONArray();
        JSONObject all = state.getJSONObject("sources");
        for (JSONObject s : sortedSources(all)) {
            double feedback = round3(clamp(1 + 0.15 * sources.getOrDefault(s.getString("name"), 0.0), 0.4, 2.0));
            feeds.put(new JSONObject().put("id", s.getString("id")).put("name", s.getString("name")).put("category", s.getString("category"))
                    .put("enabled", s.getBoolean("enabled")).put("weight", s.getDouble("weight")).put("feedback", feedback)
                    .put("effective", round3(s.getDouble("weight") * feedback)));
        }
        return new JSONObject().put("categories", cats).put("sources", feeds).put("feedbackCount", rows.length())
                .put("halfLifeDays", HALF_LIFE_DAYS);
    }

    private static double clamp(double v, double lo, double hi) { return Math.max(lo, Math.min(hi, v)); }
    private static double round3(double v) { return Math.round(v * 1000) / 1000.0; }

    // ---------------------------------------------------------------- sources

    private static List<JSONObject> sortedSources(JSONObject sources) throws Exception {
        List<JSONObject> out = new ArrayList<>();
        for (Iterator<String> it = sources.keys(); it.hasNext(); ) out.add(sources.getJSONObject(it.next()));
        out.sort((a, b) -> {
            int c = a.optString("category").compareTo(b.optString("category"));
            return c != 0 ? c : a.optString("name").compareTo(b.optString("name"));
        });
        return out;
    }

    /** A source by its id or its slug. */
    private static JSONObject findSource(JSONObject sources, Object raw) throws Exception {
        if (!(raw instanceof String value) || value.isEmpty() || value.length() > 64) throw new IllegalArgumentException("DAILY_SOURCE_NOT_FOUND");
        if (sources.has(value)) return sources.getJSONObject(value);
        for (Iterator<String> it = sources.keys(); it.hasNext(); ) {
            JSONObject s = sources.getJSONObject(it.next());
            if (s.getString("slug").equals(value)) return s;
        }
        throw new IllegalArgumentException("DAILY_SOURCE_NOT_FOUND");
    }

    JSONObject listSources(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of());
        JSONArray out = new JSONArray();
        for (JSONObject s : sortedSources(snapshot().getJSONObject("sources"))) out.put(new JSONObject(s.toString()));
        return new JSONObject().put("sources", out).put("count", out.length()).put("limit", MAX_SOURCES);
    }

    static String slugFrom(String name, String url) {
        String ascii = Normalizer.normalize(name, Normalizer.Form.NFKD).replaceAll("[^\\p{ASCII}]", "").toLowerCase(Locale.ROOT);
        String base = ascii.replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        if (base.length() < 2) {
            String host;
            try { host = new java.net.URI(url).getHost().toLowerCase(Locale.ROOT); } catch (Exception bad) { host = "feed"; }
            if (host.startsWith("www.")) host = host.substring(4);
            base = host.replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        }
        base = base.replaceAll("-{2,}", "-");
        if (base.length() > 40) base = base.substring(0, 40).replaceAll("-+$", "");
        if (base.isEmpty()) base = "feed";
        return base.length() >= 2 ? base : base + "-feed";
    }

    JSONObject addSource(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, SOURCE_ADD_FIELDS);
        String name = line(spec.opt("name"), MAX_SOURCE_NAME, true, "DAILY_SOURCE_NAME_INVALID");
        String address = url(spec.opt("url"), true);
        String category = line(spec.opt("category"), MAX_CATEGORY, true, "DAILY_CATEGORY_INVALID");
        double weight = spec.has("weight") && spec.opt("weight") != JSONObject.NULL ? weight(spec.opt("weight")) : 1.0;
        String note = line(spec.opt("note"), MAX_NOTE, false, "DAILY_FIELD_INVALID");
        String wanted = null;
        if (spec.has("slug")) {
            if (!(spec.opt("slug") instanceof String raw) || !raw.matches(SLUG)) throw new IllegalArgumentException("DAILY_SLUG_INVALID");
            wanted = raw;
        }
        String explicit = wanted;
        return change(next -> {
            JSONObject sources = next.getJSONObject("sources");
            if (sources.length() >= MAX_SOURCES) throw new IllegalArgumentException("DAILY_SOURCES_FULL");
            Set<String> slugs = new HashSet<>();
            for (JSONObject s : sortedSources(sources)) {
                if (s.getString("url").equals(address)) throw new IllegalArgumentException("DAILY_SOURCE_DUPLICATE");
                slugs.add(s.getString("slug"));
            }
            String base = explicit != null ? explicit : slugFrom(name, address), slug = base;
            for (int n = 2; slugs.contains(slug); n++) {
                if (explicit != null) throw new IllegalArgumentException("DAILY_SOURCE_DUPLICATE");
                slug = (base.length() > 44 ? base.substring(0, 44) : base) + "-" + n;
            }
            long now = now();
            JSONObject source = new JSONObject().put("id", nextId(next, "src")).put("slug", slug).put("name", name).put("url", address)
                    .put("category", category).put("enabled", true).put("weight", weight).put("note", note)
                    .put("createdAt", now).put("updatedAt", now).put("lastFetchedAt", 0).put("lastStatus", "")
                    .put("lastError", "").put("lastEntryCount", 0);
            sources.put(source.getString("id"), source);
            return new JSONObject().put("source", new JSONObject(source.toString()));
        });
    }

    JSONObject updateSource(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, SOURCE_UPDATE_FIELDS);
        if (!spec.has("id")) throw new IllegalArgumentException("DAILY_SOURCE_NOT_FOUND");
        String name = spec.has("name") ? line(spec.opt("name"), MAX_SOURCE_NAME, true, "DAILY_SOURCE_NAME_INVALID") : null;
        String address = spec.has("url") ? url(spec.opt("url"), true) : null;
        String category = spec.has("category") ? line(spec.opt("category"), MAX_CATEGORY, true, "DAILY_CATEGORY_INVALID") : null;
        Double weight = spec.has("weight") ? weight(spec.opt("weight")) : null;
        Boolean enabled = null;
        if (spec.has("enabled")) {
            if (!(spec.opt("enabled") instanceof Boolean b)) throw new IllegalArgumentException("DAILY_FIELD_INVALID");
            enabled = b;
        }
        String note = spec.has("note") ? line(spec.opt("note"), MAX_NOTE, false, "DAILY_FIELD_INVALID") : null;
        String status = null;
        if (spec.has("lastStatus")) {
            if (!(spec.opt("lastStatus") instanceof String s) || !FETCH_STATUSES.contains(s)) throw new IllegalArgumentException("DAILY_FIELD_INVALID");
            status = s;
        } else if (spec.has("lastError") || spec.has("lastEntryCount")) throw new IllegalArgumentException("DAILY_FIELD_INVALID");
        String error = spec.has("lastError") ? line(spec.opt("lastError"), MAX_ERROR, false, "DAILY_FIELD_INVALID") : "";
        int count = bounded(spec, "lastEntryCount", 0, 0, 100_000, "DAILY_FIELD_INVALID");
        Boolean on = enabled;
        String report = status;
        return change(next -> {
            JSONObject sources = next.getJSONObject("sources");
            JSONObject source = findSource(sources, spec.opt("id"));
            if (address != null && !address.equals(source.getString("url"))) {
                for (JSONObject s : sortedSources(sources))
                    if (s != source && s.getString("url").equals(address)) throw new IllegalArgumentException("DAILY_SOURCE_DUPLICATE");
                // A moved feed starts over: what the old address reported says nothing about the new one.
                source.put("url", address).put("lastFetchedAt", 0).put("lastStatus", "").put("lastError", "").put("lastEntryCount", 0);
            }
            if (name != null) source.put("name", name);
            if (category != null) source.put("category", category);
            if (weight != null) source.put("weight", weight.doubleValue());
            if (on != null) source.put("enabled", on.booleanValue());
            if (note != null) source.put("note", note);
            long now = now();
            if (report != null) source.put("lastStatus", report).put("lastError", report.equals("failed") ? error : "")
                    .put("lastEntryCount", count).put("lastFetchedAt", now);
            else source.put("updatedAt", now);
            return new JSONObject().put("source", new JSONObject(source.toString()));
        });
    }

    JSONObject removeSource(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("id"));
        if (!spec.has("id")) throw new IllegalArgumentException("DAILY_SOURCE_NOT_FOUND");
        return change(next -> {
            JSONObject sources = next.getJSONObject("sources");
            JSONObject source = findSource(sources, spec.opt("id"));
            sources.remove(source.getString("id"));
            return new JSONObject().put("removed", true).put("id", source.getString("id")).put("slug", source.getString("slug"))
                    .put("name", source.getString("name"));
        });
    }
}
