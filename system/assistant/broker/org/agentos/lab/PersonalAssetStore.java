package org.agentos.lab;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro personal asset library: the owner's dynamic facts, contact cards and frequent places, kept in one
 * owner-only document ({@code <runtime>/haipro/assets.json}).
 *
 * <ul>
 *   <li><b>facts</b> are keyed by {@code (domain, key)}. An upsert with a new value moves the previous value
 *       into {@code history} (newest last, bounded), so the board always shows what is true now and when it
 *       changed. {@code retire} soft-expires a fact; it stays readable with {@code includeRetired}. A fact
 *       whose {@code validUntil} passed is treated like a retired one.</li>
 *   <li><b>cards</b> describe people: name, relation, tags, contact channels, notes and an append-only,
 *       bounded interaction log. Keyword search covers every text field.</li>
 *   <li><b>places</b> are circles ({@code lat}, {@code lng}, {@code radiusMeters}). Their {@code id} is the
 *       same identifier a {@code location_arrival} event carries as {@code placeId}, and {@code list} can
 *       resolve either that id or a coordinate to the places that contain it.</li>
 * </ul>
 *
 * <p>Same commit discipline as {@link WorkItemStore}: mutate a copy, persist it, then publish it. Every
 * input field is validated; unknown parameters are rejected with {@code UNSUPPORTED_PARAMETER}.
 */
final class PersonalAssetStore {
    static final int VERSION = 1;
    static final int MAX_FACTS = 2000, MAX_FACT_HISTORY = 20, MAX_FACT_VALUE = 2000;
    static final int MAX_CARDS = 2000, MAX_TAGS = 20, MAX_TAG = 32, MAX_CHANNELS = 10, MAX_CHANNEL_VALUE = 200;
    static final int MAX_NAME = 120, MAX_RELATION = 80, MAX_NOTES = 4000, MAX_INTERACTIONS = 100, MAX_INTERACTION = 500;
    static final int MAX_PLACES = 200, MIN_RADIUS = 10, MAX_RADIUS = 50_000, DEFAULT_RADIUS = 150;
    static final int MAX_SOURCE = 160, MAX_REASON = 300, DEFAULT_LIMIT = 50, MAX_LIMIT = 500;
    static final String DOMAIN = "[a-z][a-z0-9_-]{0,31}", KEY = "[a-z0-9][a-z0-9_.-]{0,63}", ID = "[a-z0-9][a-z0-9_.-]{0,63}";

    private final ProactiveEventBus.Persistence persistence;
    private final LongSupplier clock;
    private JSONObject state;

    PersonalAssetStore(ProactiveEventBus.Persistence persistence, LongSupplier clock) throws Exception {
        this.persistence = persistence;
        this.clock = clock;
        JSONObject loaded = persistence.load();
        state = loaded == null ? empty() : validate(loaded);
    }

    private static JSONObject empty() throws Exception {
        return new JSONObject().put("version", VERSION).put("nextSeq", 1)
                .put("facts", new JSONObject()).put("cards", new JSONObject()).put("places", new JSONObject());
    }

    private static JSONObject validate(JSONObject loaded) throws Exception {
        if (loaded.optInt("version") != VERSION) throw new IllegalStateException("ASSET_STORE_UNSUPPORTED_VERSION");
        loaded.getLong("nextSeq");
        for (String section : new String[]{"facts", "cards", "places"}) if (!loaded.has(section)) loaded.put(section, new JSONObject());
        loaded.getJSONObject("facts");
        loaded.getJSONObject("cards");
        loaded.getJSONObject("places");
        return loaded;
    }

    private synchronized <T> T change(WorkItemStore.Change<T> operation) throws Exception {
        JSONObject next = new JSONObject(state.toString());
        T result = operation.apply(next);
        persistence.save(next);
        state = next;
        return result;
    }

    // ---------------------------------------------------------------- shared validation

    static String pattern(Object raw, String regex, String code) {
        if (!(raw instanceof String value) || !value.matches(regex)) throw new IllegalArgumentException(code);
        return value;
    }

    static String text(Object raw, int max, boolean required, String code) {
        if (raw == null || raw == JSONObject.NULL) {
            if (required) throw new IllegalArgumentException(code);
            return "";
        }
        if (!(raw instanceof String value)) throw new IllegalArgumentException(code);
        String clean = ProactiveEventBus.line(value, Integer.MAX_VALUE);
        if (clean.length() > max) throw new IllegalArgumentException("ASSET_TEXT_TOO_LONG");
        if (required && clean.isEmpty()) throw new IllegalArgumentException(code);
        return clean;
    }

    /** Multi-line text (notes): control characters other than newline and tab are dropped. */
    static String block(Object raw, int max, String code) {
        if (raw == null || raw == JSONObject.NULL) return "";
        if (!(raw instanceof String value)) throw new IllegalArgumentException(code);
        StringBuilder out = new StringBuilder();
        value.codePoints().forEach(c -> { if (c == '\n' || c == '\t' || !Character.isISOControl(c)) out.appendCodePoint(c); });
        String clean = out.toString().trim();
        if (clean.length() > max) throw new IllegalArgumentException("ASSET_TEXT_TOO_LONG");
        return clean;
    }

    static JSONArray tags(Object raw) throws Exception {
        JSONArray out = new JSONArray();
        if (raw == null || raw == JSONObject.NULL) return out;
        if (!(raw instanceof JSONArray array) || array.length() > MAX_TAGS) throw new IllegalArgumentException("ASSET_TAGS_INVALID");
        List<String> seen = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) {
            String tag = text(array.opt(i), MAX_TAG, true, "ASSET_TAGS_INVALID").toLowerCase(Locale.ROOT);
            if (!seen.contains(tag)) { seen.add(tag); out.put(tag); }
        }
        return out;
    }

    static long time(Object raw, String code) {
        if (!(raw instanceof Number n) || n.doubleValue() != n.longValue() || n.longValue() < 0) throw new IllegalArgumentException(code);
        return n.longValue();
    }

    static double number(Object raw, double min, double max, String code) {
        if (!(raw instanceof Number n)) throw new IllegalArgumentException(code);
        double value = n.doubleValue();
        if (Double.isNaN(value) || value < min || value > max) throw new IllegalArgumentException(code);
        return value;
    }

    static int limit(JSONObject spec) {
        if (!spec.has("limit")) return DEFAULT_LIMIT;
        Object raw = spec.opt("limit");
        if (!(raw instanceof Number n) || n.doubleValue() != n.intValue() || n.intValue() < 1 || n.intValue() > MAX_LIMIT)
            throw new IllegalArgumentException("ASSET_LIMIT_INVALID");
        return n.intValue();
    }

    static boolean flag(JSONObject spec, String name) {
        if (!spec.has(name)) return false;
        if (!(spec.opt(name) instanceof Boolean value)) throw new IllegalArgumentException("ASSET_FIELD_INVALID");
        return value;
    }

    private static boolean hasTag(JSONObject entry, String tag) {
        JSONArray tags = entry.optJSONArray("tags");
        if (tags == null) return false;
        for (int i = 0; i < tags.length(); i++) if (tag.equals(tags.optString(i))) return true;
        return false;
    }

    // ---------------------------------------------------------------- facts

    static String factId(String domain, String key) { return domain + "/" + key; }

    /** Whether a fact is in force now: not retired and not past {@code validUntil}. */
    static boolean active(JSONObject fact, long now) {
        if (fact.optBoolean("retired")) return false;
        long until = fact.optLong("validUntil", 0);
        return until == 0 || until > now;
    }

    static Object factValue(Object raw) {
        if (raw instanceof String text) {
            String clean = block(text, MAX_FACT_VALUE, "ASSET_FACT_VALUE_INVALID");
            if (clean.isEmpty()) throw new IllegalArgumentException("ASSET_FACT_VALUE_INVALID");
            return clean;
        }
        if (raw instanceof Boolean) return raw;
        if (raw instanceof Number n && !Double.isNaN(n.doubleValue()) && !Double.isInfinite(n.doubleValue())) return raw;
        throw new IllegalArgumentException("ASSET_FACT_VALUE_INVALID");
    }

    /** Equal fact values: same kind (text, boolean or number) and value; 2 and 2.0 are the same number. */
    static boolean sameValue(Object a, Object b) {
        if (a instanceof Number x && b instanceof Number y) return Double.compare(x.doubleValue(), y.doubleValue()) == 0;
        return a != null && b != null && a.getClass() == b.getClass() && a.equals(b);
    }

    JSONObject upsertFact(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("domain", "key", "value", "source", "validUntil"));
        String domain = pattern(spec.opt("domain"), DOMAIN, "ASSET_FACT_DOMAIN_INVALID");
        String key = pattern(spec.opt("key"), KEY, "ASSET_FACT_KEY_INVALID");
        Object value = factValue(spec.opt("value"));
        String source = text(spec.opt("source"), MAX_SOURCE, false, "ASSET_FIELD_INVALID");
        long validUntil = spec.has("validUntil") && spec.opt("validUntil") != JSONObject.NULL ? time(spec.opt("validUntil"), "ASSET_FACT_VALID_UNTIL_INVALID") : 0;
        return change(next -> {
            long now = clock.getAsLong();
            JSONObject facts = next.getJSONObject("facts");
            String id = factId(domain, key);
            JSONObject fact = facts.optJSONObject(id);
            boolean changed;
            if (fact == null) {
                if (facts.length() >= MAX_FACTS) throw new IllegalStateException("ASSET_FACT_CAPACITY");
                fact = new JSONObject().put("id", id).put("domain", domain).put("key", key).put("createdAt", now).put("history", new JSONArray());
                changed = true;
            } else {
                changed = !sameValue(fact.opt("value"), value) || fact.optBoolean("retired");
                if (changed) {
                    JSONArray history = fact.getJSONArray("history");
                    JSONObject old = new JSONObject().put("value", fact.opt("value")).put("source", fact.optString("source"))
                            .put("from", fact.optLong("since")).put("to", now);
                    if (fact.optBoolean("retired")) old.put("retiredAt", fact.optLong("retiredAt")).put("reason", fact.optString("reason"));
                    history.put(old);
                    while (history.length() > MAX_FACT_HISTORY) history.remove(0);
                }
            }
            if (changed) fact.put("value", value).put("since", now);
            // A new value replaces its provenance and expiry; repeating the same value only refreshes what is given.
            if (changed || spec.has("source")) fact.put("source", source);
            if (changed || spec.has("validUntil")) fact.put("validUntil", validUntil);
            fact.put("retired", false).put("updatedAt", now);
            fact.remove("retiredAt");
            fact.remove("reason");
            facts.put(id, fact);
            return new JSONObject(fact.toString()).put("changed", changed);
        });
    }

    synchronized JSONObject listFacts(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("domain", "key", "includeHistory", "includeRetired"));
        String domain = spec.has("domain") ? pattern(spec.opt("domain"), DOMAIN, "ASSET_FACT_DOMAIN_INVALID") : "";
        String key = spec.has("key") ? pattern(spec.opt("key"), KEY, "ASSET_FACT_KEY_INVALID") : "";
        boolean history = flag(spec, "includeHistory"), retired = flag(spec, "includeRetired");
        long now = clock.getAsLong();
        List<JSONObject> rows = new ArrayList<>();
        JSONObject facts = state.getJSONObject("facts");
        for (Iterator<String> it = facts.keys(); it.hasNext(); ) {
            JSONObject fact = facts.getJSONObject(it.next());
            if (!domain.isEmpty() && !domain.equals(fact.getString("domain"))) continue;
            if (!key.isEmpty() && !key.equals(fact.getString("key"))) continue;
            boolean inForce = active(fact, now);
            if (!inForce && !retired) continue;
            JSONObject row = new JSONObject(fact.toString()).put("active", inForce);
            if (!history) row.remove("history");
            rows.add(row);
        }
        rows.sort(Comparator.<JSONObject, String>comparing(f -> f.optString("domain")).thenComparing(f -> f.optString("key")));
        return new JSONObject().put("facts", new JSONArray(rows)).put("count", rows.size());
    }

    /** Active facts for the daily brief, optionally restricted to some domains. */
    synchronized JSONArray activeFacts(Set<String> domains) throws Exception {
        long now = clock.getAsLong();
        List<JSONObject> rows = new ArrayList<>();
        JSONObject facts = state.getJSONObject("facts");
        for (Iterator<String> it = facts.keys(); it.hasNext(); ) {
            JSONObject fact = facts.getJSONObject(it.next());
            if (!active(fact, now) || !domains.isEmpty() && !domains.contains(fact.getString("domain"))) continue;
            JSONObject row = new JSONObject(fact.toString());
            row.remove("history");
            rows.add(row);
        }
        rows.sort(Comparator.<JSONObject, String>comparing(f -> f.optString("domain")).thenComparing(f -> f.optString("key")));
        return new JSONArray(rows);
    }

    JSONObject retireFact(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("domain", "key", "reason"));
        String domain = pattern(spec.opt("domain"), DOMAIN, "ASSET_FACT_DOMAIN_INVALID");
        String key = pattern(spec.opt("key"), KEY, "ASSET_FACT_KEY_INVALID");
        String reason = text(spec.opt("reason"), MAX_REASON, false, "ASSET_FIELD_INVALID");
        return change(next -> {
            JSONObject fact = next.getJSONObject("facts").optJSONObject(factId(domain, key));
            if (fact == null) throw new IllegalArgumentException("ASSET_FACT_NOT_FOUND");
            if (fact.optBoolean("retired")) return new JSONObject(fact.toString()).put("alreadyRetired", true);
            long now = clock.getAsLong();
            fact.put("retired", true).put("retiredAt", now).put("reason", reason).put("updatedAt", now);
            return new JSONObject(fact.toString());
        });
    }

    // ---------------------------------------------------------------- cards

    static final Set<String> CARD_FIELDS = Set.of("id", "name", "relation", "tags", "channels", "notes", "interactions", "interaction", "expectedUpdatedAt");

    static JSONArray channels(Object raw) throws Exception {
        JSONArray out = new JSONArray();
        if (raw == null || raw == JSONObject.NULL) return out;
        if (!(raw instanceof JSONArray array) || array.length() > MAX_CHANNELS) throw new IllegalArgumentException("ASSET_CARD_CHANNELS_INVALID");
        for (int i = 0; i < array.length(); i++) {
            if (!(array.opt(i) instanceof JSONObject channel)) throw new IllegalArgumentException("ASSET_CARD_CHANNELS_INVALID");
            WorkItemStore.only(channel, Set.of("type", "value", "label"));
            out.put(new JSONObject().put("type", pattern(channel.opt("type"), DOMAIN, "ASSET_CARD_CHANNELS_INVALID"))
                    .put("value", text(channel.opt("value"), MAX_CHANNEL_VALUE, true, "ASSET_CARD_CHANNELS_INVALID"))
                    .put("label", text(channel.opt("label"), MAX_TAG, false, "ASSET_CARD_CHANNELS_INVALID")));
        }
        return out;
    }

    static JSONObject interaction(Object raw, long now) throws Exception {
        if (!(raw instanceof JSONObject in)) throw new IllegalArgumentException("ASSET_CARD_INTERACTION_INVALID");
        WorkItemStore.only(in, Set.of("at", "summary", "channel"));
        long at = in.has("at") ? time(in.opt("at"), "ASSET_CARD_INTERACTION_INVALID") : now;
        return new JSONObject().put("at", at)
                .put("summary", text(in.opt("summary"), MAX_INTERACTION, true, "ASSET_CARD_INTERACTION_INVALID"))
                .put("channel", in.has("channel") ? pattern(in.opt("channel"), DOMAIN, "ASSET_CARD_INTERACTION_INVALID") : "");
    }

    private static void appendInteraction(JSONObject card, JSONObject entry) throws Exception {
        JSONArray log = card.getJSONArray("interactions");
        List<JSONObject> rows = new ArrayList<>();
        for (int i = 0; i < log.length(); i++) rows.add(log.getJSONObject(i));
        rows.add(entry);
        rows.sort(Comparator.comparingLong(r -> r.optLong("at")));
        while (rows.size() > MAX_INTERACTIONS) rows.remove(0);
        card.put("interactions", new JSONArray(rows));
        card.put("lastInteractionAt", rows.get(rows.size() - 1).optLong("at"));
    }

    /**
     * Create a card (no {@code id}, or a new caller-chosen one) or merge the given fields into an existing
     * card. {@code interaction} appends one log entry; {@code interactions} is accepted only on create.
     */
    JSONObject upsertCard(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, CARD_FIELDS);
        String requested = spec.has("id") ? pattern(spec.opt("id"), ID, "ASSET_CARD_ID_INVALID") : "";
        return change(next -> {
            long now = clock.getAsLong();
            JSONObject cards = next.getJSONObject("cards");
            JSONObject card = requested.isEmpty() ? null : cards.optJSONObject(requested);
            boolean created = card == null;
            if (created) {
                if (cards.length() >= MAX_CARDS) throw new IllegalStateException("ASSET_CARD_CAPACITY");
                if (spec.has("expectedUpdatedAt")) throw new IllegalArgumentException("ASSET_CARD_NOT_FOUND");
                String id = requested;
                if (id.isEmpty()) {
                    long seq = next.getLong("nextSeq");
                    next.put("nextSeq", seq + 1);
                    id = "card_" + seq;
                }
                card = new JSONObject().put("id", id)
                        .put("name", text(spec.opt("name"), MAX_NAME, true, "ASSET_CARD_NAME_REQUIRED"))
                        .put("relation", "").put("tags", new JSONArray()).put("channels", new JSONArray()).put("notes", "")
                        .put("interactions", new JSONArray()).put("lastInteractionAt", 0).put("createdAt", now);
                if (spec.has("interactions")) {
                    if (!(spec.opt("interactions") instanceof JSONArray initial) || initial.length() > MAX_INTERACTIONS)
                        throw new IllegalArgumentException("ASSET_CARD_INTERACTION_INVALID");
                    for (int i = 0; i < initial.length(); i++) appendInteraction(card, interaction(initial.opt(i), now));
                }
            } else {
                if (spec.has("interactions")) throw new IllegalArgumentException("ASSET_CARD_USE_INTERACTION");
                if (spec.has("expectedUpdatedAt") && spec.optLong("expectedUpdatedAt") != card.getLong("updatedAt"))
                    throw new IllegalStateException("ASSET_CARD_STALE");
                if (spec.has("name")) card.put("name", text(spec.opt("name"), MAX_NAME, true, "ASSET_CARD_NAME_REQUIRED"));
            }
            if (spec.has("relation")) card.put("relation", text(spec.opt("relation"), MAX_RELATION, false, "ASSET_FIELD_INVALID"));
            if (spec.has("tags")) card.put("tags", tags(spec.opt("tags")));
            if (spec.has("channels")) card.put("channels", channels(spec.opt("channels")));
            if (spec.has("notes")) card.put("notes", block(spec.opt("notes"), MAX_NOTES, "ASSET_FIELD_INVALID"));
            if (spec.has("interaction")) appendInteraction(card, interaction(spec.opt("interaction"), now));
            card.put("updatedAt", now);
            cards.put(card.getString("id"), card);
            return new JSONObject(card.toString()).put("created", created);
        });
    }

    synchronized JSONObject getCard(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("id"));
        JSONObject card = state.getJSONObject("cards").optJSONObject(pattern(spec.opt("id"), ID, "ASSET_CARD_ID_INVALID"));
        if (card == null) throw new IllegalArgumentException("ASSET_CARD_NOT_FOUND");
        return new JSONObject().put("card", new JSONObject(card.toString()));
    }

    synchronized JSONObject listCards(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("tag", "relation", "limit"));
        String tag = spec.has("tag") ? text(spec.opt("tag"), MAX_TAG, true, "ASSET_TAGS_INVALID").toLowerCase(Locale.ROOT) : "";
        String relation = spec.has("relation") ? text(spec.opt("relation"), MAX_RELATION, true, "ASSET_FIELD_INVALID") : "";
        int limit = limit(spec);
        List<JSONObject> rows = new ArrayList<>();
        JSONObject cards = state.getJSONObject("cards");
        for (Iterator<String> it = cards.keys(); it.hasNext(); ) {
            JSONObject card = cards.getJSONObject(it.next());
            if (!tag.isEmpty() && !hasTag(card, tag)) continue;
            if (!relation.isEmpty() && !relation.equalsIgnoreCase(card.optString("relation"))) continue;
            rows.add(summary(card));
        }
        rows.sort(Comparator.<JSONObject, String>comparing(c -> c.optString("name").toLowerCase(Locale.ROOT)).thenComparing(c -> c.optString("id")));
        return page(rows, limit, "cards");
    }

    /** A card without its interaction log (the last entry is kept as {@code lastInteraction}). */
    private static JSONObject summary(JSONObject card) throws Exception {
        JSONObject row = new JSONObject(card.toString());
        JSONArray log = row.optJSONArray("interactions");
        row.remove("interactions");
        if (log != null && log.length() > 0) row.put("lastInteraction", log.getJSONObject(log.length() - 1));
        return row;
    }

    private static JSONObject page(List<JSONObject> rows, int limit, String name) throws Exception {
        JSONArray out = new JSONArray();
        for (int i = 0; i < rows.size() && i < limit; i++) out.put(rows.get(i));
        return new JSONObject().put(name, out).put("total", rows.size()).put("truncated", rows.size() > limit);
    }

    /**
     * Case-insensitive keyword search. Every whitespace-separated term must occur in some field; a name
     * hit ranks above a tag or relation hit, which ranks above notes, channels and interactions.
     */
    synchronized JSONObject searchCards(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("query", "limit"));
        String query = text(spec.opt("query"), MAX_NAME, true, "ASSET_QUERY_REQUIRED").toLowerCase(Locale.ROOT);
        String[] terms = query.split("\\s+");
        int limit = limit(spec);
        List<JSONObject> rows = new ArrayList<>();
        JSONObject cards = state.getJSONObject("cards");
        for (Iterator<String> it = cards.keys(); it.hasNext(); ) {
            JSONObject card = cards.getJSONObject(it.next());
            String name = card.optString("name").toLowerCase(Locale.ROOT);
            StringBuilder labels = new StringBuilder(card.optString("relation"));
            JSONArray tags = card.optJSONArray("tags");
            for (int i = 0; tags != null && i < tags.length(); i++) labels.append('\n').append(tags.optString(i));
            StringBuilder body = new StringBuilder(card.optString("notes"));
            JSONArray channels = card.optJSONArray("channels");
            for (int i = 0; channels != null && i < channels.length(); i++)
                body.append('\n').append(channels.getJSONObject(i).optString("value")).append('\n').append(channels.getJSONObject(i).optString("label"));
            JSONArray log = card.optJSONArray("interactions");
            for (int i = 0; log != null && i < log.length(); i++) body.append('\n').append(log.getJSONObject(i).optString("summary"));
            String labelText = labels.toString().toLowerCase(Locale.ROOT), bodyText = body.toString().toLowerCase(Locale.ROOT);
            int score = 0;
            boolean all = true;
            for (String term : terms) {
                if (name.contains(term)) score += 100;
                else if (labelText.contains(term)) score += 10;
                else if (bodyText.contains(term)) score += 1;
                else { all = false; break; }
            }
            if (!all) continue;
            rows.add(summary(card).put("score", score));
        }
        rows.sort(Comparator.<JSONObject>comparingInt(c -> c.optInt("score")).reversed().thenComparing(c -> c.optString("id")));
        return page(rows, limit, "cards");
    }

    JSONObject deleteCard(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("id"));
        String id = pattern(spec.opt("id"), ID, "ASSET_CARD_ID_INVALID");
        return change(next -> {
            if (next.getJSONObject("cards").remove(id) == null) throw new IllegalArgumentException("ASSET_CARD_NOT_FOUND");
            return new JSONObject().put("deleted", id);
        });
    }

    /**
     * Cards tagged {@code keep-in-touch} whose last interaction is older than {@code days} (or never
     * happened), oldest first: the brief's "reach out" section.
     */
    synchronized JSONArray dueContacts(int days, int limit) throws Exception {
        long cutoff = clock.getAsLong() - days * 86_400_000L;
        List<JSONObject> rows = new ArrayList<>();
        JSONObject cards = state.getJSONObject("cards");
        for (Iterator<String> it = cards.keys(); it.hasNext(); ) {
            JSONObject card = cards.getJSONObject(it.next());
            if (hasTag(card, "keep-in-touch") && card.optLong("lastInteractionAt") < cutoff) rows.add(summary(card));
        }
        rows.sort(Comparator.<JSONObject>comparingLong(c -> c.optLong("lastInteractionAt")).thenComparing(c -> c.optString("id")));
        JSONArray out = new JSONArray();
        for (int i = 0; i < rows.size() && i < limit; i++) out.put(rows.get(i));
        return out;
    }

    // ---------------------------------------------------------------- places

    JSONObject upsertPlace(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("id", "name", "lat", "lng", "radiusMeters", "tags"));
        String id = pattern(spec.opt("id"), ID, "ASSET_PLACE_ID_INVALID");
        return change(next -> {
            long now = clock.getAsLong();
            JSONObject places = next.getJSONObject("places");
            JSONObject place = places.optJSONObject(id);
            boolean created = place == null;
            if (created) {
                if (places.length() >= MAX_PLACES) throw new IllegalStateException("ASSET_PLACE_CAPACITY");
                if (!spec.has("lat") || !spec.has("lng")) throw new IllegalArgumentException("ASSET_PLACE_COORDINATES_REQUIRED");
                place = new JSONObject().put("id", id).put("radiusMeters", DEFAULT_RADIUS).put("tags", new JSONArray()).put("createdAt", now)
                        .put("name", text(spec.opt("name"), MAX_NAME, true, "ASSET_PLACE_NAME_REQUIRED"));
            } else if (spec.has("name")) place.put("name", text(spec.opt("name"), MAX_NAME, true, "ASSET_PLACE_NAME_REQUIRED"));
            if (spec.has("lat")) place.put("lat", number(spec.opt("lat"), -90, 90, "ASSET_PLACE_LAT_INVALID"));
            if (spec.has("lng")) place.put("lng", number(spec.opt("lng"), -180, 180, "ASSET_PLACE_LNG_INVALID"));
            if (spec.has("radiusMeters")) place.put("radiusMeters", (int) Math.round(number(spec.opt("radiusMeters"), MIN_RADIUS, MAX_RADIUS, "ASSET_PLACE_RADIUS_INVALID")));
            if (spec.has("tags")) place.put("tags", tags(spec.opt("tags")));
            place.put("updatedAt", now);
            places.put(id, place);
            return new JSONObject(place.toString()).put("created", created);
        });
    }

    /** Great-circle distance in meters (haversine, mean Earth radius). */
    static double distanceMeters(double lat1, double lng1, double lat2, double lng2) {
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2), dp = p2 - p1, dl = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * 6_371_000.0 * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    /**
     * Every place, or the ones matching a filter: {@code tag}; {@code placeId} (the identifier of a
     * {@code location_arrival} event); or {@code lat}+{@code lng}, which returns the places whose circle
     * contains that point, nearest first, each with {@code distanceMeters}.
     */
    synchronized JSONObject listPlaces(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("tag", "placeId", "lat", "lng"));
        String tag = spec.has("tag") ? text(spec.opt("tag"), MAX_TAG, true, "ASSET_TAGS_INVALID").toLowerCase(Locale.ROOT) : "";
        String placeId = spec.has("placeId") ? pattern(spec.opt("placeId"), ID, "ASSET_PLACE_ID_INVALID") : "";
        if (spec.has("lat") != spec.has("lng")) throw new IllegalArgumentException("ASSET_PLACE_COORDINATES_REQUIRED");
        boolean near = spec.has("lat");
        double lat = near ? number(spec.opt("lat"), -90, 90, "ASSET_PLACE_LAT_INVALID") : 0;
        double lng = near ? number(spec.opt("lng"), -180, 180, "ASSET_PLACE_LNG_INVALID") : 0;
        List<JSONObject> rows = new ArrayList<>();
        JSONObject places = state.getJSONObject("places");
        for (Iterator<String> it = places.keys(); it.hasNext(); ) {
            JSONObject place = places.getJSONObject(it.next());
            if (!tag.isEmpty() && !hasTag(place, tag)) continue;
            if (!placeId.isEmpty() && !placeId.equals(place.getString("id"))) continue;
            JSONObject row = new JSONObject(place.toString());
            if (near) {
                double distance = distanceMeters(lat, lng, place.getDouble("lat"), place.getDouble("lng"));
                if (distance > place.getInt("radiusMeters")) continue;
                row.put("distanceMeters", Math.round(distance));
            }
            rows.add(row);
        }
        if (near) rows.sort(Comparator.<JSONObject>comparingLong(p -> p.optLong("distanceMeters")).thenComparing(p -> p.optString("id")));
        else rows.sort(Comparator.comparing(p -> p.optString("id")));
        return new JSONObject().put("places", new JSONArray(rows)).put("count", rows.size());
    }

    JSONObject deletePlace(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("id"));
        String id = pattern(spec.opt("id"), ID, "ASSET_PLACE_ID_INVALID");
        return change(next -> {
            if (next.getJSONObject("places").remove(id) == null) throw new IllegalArgumentException("ASSET_PLACE_NOT_FOUND");
            return new JSONObject().put("deleted", id);
        });
    }

    synchronized JSONObject counts() throws Exception {
        long now = clock.getAsLong();
        int active = 0;
        JSONObject facts = state.getJSONObject("facts");
        for (Iterator<String> it = facts.keys(); it.hasNext(); ) if (active(facts.getJSONObject(it.next()), now)) active++;
        return new JSONObject().put("facts", active).put("cards", state.getJSONObject("cards").length())
                .put("places", state.getJSONObject("places").length());
    }
}
