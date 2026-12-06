package org.haipro.suite.core;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * What HaiPro Memory shows from the asset library, as pure Java over org.json so it runs in host tests: the
 * card filter behind the instant search, relation shelves, the printed line of a card, display names for
 * channel types and fact domains, and the request bodies for {@code assets/cards/upsert} and
 * {@code assets/profile/node}. Field names and limits are those of the broker's {@code PersonalAssetStore}.
 */
public final class People {
    private People() {}

    public static final int MAX_NAME = 120, MAX_ORGANIZATION = 200, MAX_ROLE = 120, MAX_RELATION = 80, MAX_NOTES = 4000;
    public static final int MAX_CHANNELS = 10, MAX_INTERACTION = 500, MAX_NODE_SUMMARY = 1000, MAX_NODE_BODY = 4000;
    /** The channel types the owner picks from; the broker accepts any {@code [a-z][a-z0-9_-]{0,31}}. */
    public static final String[] CHANNELS = {"wechat", "phone", "email", "meet", "xianyu", "other"};

    // ------------------------------------------------------------------ search and shelves

    /** Everything a card says, lower-cased, for the search: name, firm, role, relation, tags, notes, channels, last contact. */
    static String haystack(JSONObject card) {
        StringBuilder b = new StringBuilder();
        for (String field : new String[]{"name", "organization", "role", "relation", "notes"}) b.append(card.optString(field)).append('\n');
        JSONArray tags = card.optJSONArray("tags");
        for (int i = 0; tags != null && i < tags.length(); i++) b.append(tags.optString(i)).append('\n');
        JSONArray channels = card.optJSONArray("channels");
        for (int i = 0; channels != null && i < channels.length(); i++) {
            JSONObject c = channels.optJSONObject(i);
            if (c != null) b.append(c.optString("value")).append('\n').append(c.optString("label")).append('\n');
        }
        JSONObject last = card.optJSONObject("lastInteraction");
        if (last != null) b.append(last.optString("summary"));
        return b.toString().toLowerCase(Locale.ROOT);
    }

    /** Every whitespace-separated term of {@code query} occurs somewhere in the card (case-insensitive); a blank query matches. */
    public static boolean matches(JSONObject card, String query) {
        String q = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return true;
        String text = haystack(card);
        for (String term : q.split("\\s+")) if (!text.contains(term)) return false;
        return true;
    }

    /** Cards matching the query, the relation ("" = any) and the tag ("" = any), in the broker's order. */
    public static List<JSONObject> filter(JSONArray cards, String query, String relation, String tag) {
        List<JSONObject> out = new ArrayList<>();
        for (int i = 0; cards != null && i < cards.length(); i++) {
            JSONObject card = cards.optJSONObject(i);
            if (card == null) continue;
            if (relation != null && !relation.isEmpty() && !relation.equals(card.optString("relation").strip())) continue;
            if (tag != null && !tag.isEmpty() && !hasTag(card, tag)) continue;
            if (matches(card, query)) out.add(card);
        }
        return out;
    }

    static boolean hasTag(JSONObject card, String tag) {
        JSONArray tags = card.optJSONArray("tags");
        for (int i = 0; tags != null && i < tags.length(); i++) if (tag.equals(tags.optString(i))) return true;
        return false;
    }

    /** Relations with their card counts, most used first (ties by name); cards without one are not counted. */
    public static List<Map.Entry<String, Integer>> relations(JSONArray cards) {
        return counted(cards, card -> List.of(card.optString("relation").strip()));
    }

    /** The {@code max} most used tags with their counts. */
    public static List<Map.Entry<String, Integer>> topTags(JSONArray cards, int max) {
        List<Map.Entry<String, Integer>> all = counted(cards, card -> {
            List<String> out = new ArrayList<>();
            JSONArray tags = card.optJSONArray("tags");
            for (int i = 0; tags != null && i < tags.length(); i++) out.add(tags.optString(i));
            return out;
        });
        return all.size() > max ? new ArrayList<>(all.subList(0, max)) : all;
    }

    private interface Keys { List<String> of(JSONObject card); }

    private static List<Map.Entry<String, Integer>> counted(JSONArray cards, Keys keys) {
        LinkedHashMap<String, Integer> counts = new LinkedHashMap<>();
        for (int i = 0; cards != null && i < cards.length(); i++) {
            JSONObject card = cards.optJSONObject(i);
            if (card == null) continue;
            for (String key : keys.of(card)) if (!key.isEmpty()) counts.merge(key, 1, Integer::sum);
        }
        List<Map.Entry<String, Integer>> out = new ArrayList<>(counts.entrySet());
        out.sort(Comparator.<Map.Entry<String, Integer>>comparingInt(Map.Entry::getValue).reversed().thenComparing(Map.Entry::getKey));
        return out;
    }

    /**
     * Cards grouped into shelves by relation, the fullest shelf first (ties by name), each shelf in the given
     * order; cards without a relation go to the last shelf under {@code unfiled}.
     */
    public static LinkedHashMap<String, List<JSONObject>> shelves(List<JSONObject> cards, String unfiled) {
        LinkedHashMap<String, List<JSONObject>> byRelation = new LinkedHashMap<>();
        List<JSONObject> loose = new ArrayList<>();
        for (JSONObject card : cards) {
            String relation = card.optString("relation").strip();
            if (relation.isEmpty()) loose.add(card); else byRelation.computeIfAbsent(relation, k -> new ArrayList<>()).add(card);
        }
        List<Map.Entry<String, List<JSONObject>>> order = new ArrayList<>(byRelation.entrySet());
        order.sort(Comparator.<Map.Entry<String, List<JSONObject>>>comparingInt(e -> e.getValue().size()).reversed().thenComparing(Map.Entry::getKey));
        LinkedHashMap<String, List<JSONObject>> out = new LinkedHashMap<>();
        for (Map.Entry<String, List<JSONObject>> e : order) out.put(e.getKey(), e.getValue());
        if (!loose.isEmpty()) out.put(unfiled, loose);
        return out;
    }

    // ------------------------------------------------------------------ how a card reads

    /** The badge letter: the first character of the name (a Chinese surname, or an upper-cased Latin initial). */
    public static String initial(String name) {
        String n = name == null ? "" : name.strip();
        if (n.isEmpty()) return "·";
        return new String(Character.toChars(n.codePointAt(0))).toUpperCase(Locale.ROOT);
    }

    /** "role · organization" as printed under the name; either alone when the other is empty. */
    public static String printedLine(JSONObject card) {
        String role = card.optString("role").strip(), firm = card.optString("organization").strip();
        if (!role.isEmpty() && !firm.isEmpty()) return role + " · " + firm;
        return role.isEmpty() ? firm : role;
    }

    /** One line of background: the first non-blank line of the notes, clipped. */
    public static String background(JSONObject card, int max) {
        for (String line : card.optString("notes").split("\n")) if (!line.isBlank()) return Fmt.clip(line, max);
        return "";
    }

    public static String channelName(String type, boolean zh) {
        switch (type == null ? "" : type) {
            case "wechat": return zh ? "微信" : "WeChat";
            case "phone": return zh ? "电话" : "Phone";
            case "email": return zh ? "邮箱" : "Email";
            case "meet": return zh ? "见面" : "In person";
            case "xianyu": return zh ? "闲鱼" : "Xianyu";
            case "other": return zh ? "其他" : "Other";
            default: return type == null ? "" : type;
        }
    }

    /** A display name for the fact domains the owner uses; anything else shows as stored. */
    public static String domainName(String domain, boolean zh) {
        switch (domain == null ? "" : domain) {
            case "living": return zh ? "居住" : "Living";
            case "finance": return zh ? "财务" : "Finance";
            case "people": return zh ? "人脉" : "People";
            case "projects": return zh ? "项目" : "Projects";
            case "preferences": return zh ? "偏好" : "Preferences";
            case "health": return zh ? "健康" : "Health";
            case "work": return zh ? "工作" : "Work";
            case "car": return zh ? "车辆" : "Car";
            case "home": return zh ? "家" : "Home";
            default: return domain == null ? "" : domain;
        }
    }

    // ------------------------------------------------------------------ request bodies

    /** One contact channel as typed: {@code type} from {@link #CHANNELS} (or any valid type) and its value. */
    public static final class Channel {
        public final String type, value, label;
        public Channel(String type, String value, String label) { this.type = type; this.value = value; this.label = label; }
    }

    /** The channels for an upsert: blank values dropped, at most 10, each type checked like the broker does. */
    public static JSONArray channels(List<Channel> rows) {
        JSONArray out = new JSONArray();
        for (Channel row : rows) {
            String value = row.value == null ? "" : row.value.strip();
            if (value.isEmpty()) continue;
            String type = row.type == null ? "" : row.type.strip();
            if (!Signals.DOMAIN.matcher(type).matches()) throw new IllegalArgumentException("ASSET_CARD_CHANNELS_INVALID");
            try {
                JSONObject c = new JSONObject().put("type", type).put("value", value);
                String label = row.label == null ? "" : row.label.strip();
                if (!label.isEmpty()) c.put("label", label);
                out.put(c);
            } catch (Exception impossible) { throw new IllegalStateException(impossible); }
        }
        if (out.length() > MAX_CHANNELS) throw new IllegalArgumentException("ASSET_CARD_CHANNELS_INVALID");
        return out;
    }

    /**
     * {@code assets/cards/upsert} for the card form: a new card without {@code id}; an edit with its {@code id}
     * and {@code expectedUpdatedAt}, so a change made elsewhere meanwhile is refused ({@code ASSET_CARD_STALE}).
     * {@code channels} null leaves the stored channels alone.
     */
    public static JSONObject cardArgs(String id, long expectedUpdatedAt, String name, String organization, String role,
                                      String relation, String tags, String notes, JSONArray channels) {
        String n = strip(name);
        if (n.isEmpty()) throw new IllegalArgumentException("ASSET_CARD_NAME_REQUIRED");
        if (n.length() > MAX_NAME || strip(organization).length() > MAX_ORGANIZATION || strip(role).length() > MAX_ROLE
                || strip(relation).length() > MAX_RELATION || strip(notes).length() > MAX_NOTES) throw new IllegalArgumentException("ASSET_TEXT_TOO_LONG");
        try {
            JSONObject out = new JSONObject().put("name", n).put("organization", strip(organization)).put("role", strip(role))
                    .put("relation", strip(relation)).put("tags", new JSONArray(Fmt.tags(tags))).put("notes", strip(notes));
            if (channels != null) out.put("channels", channels);
            if (id != null && !id.isEmpty()) {
                out.put("id", id);
                if (expectedUpdatedAt > 0) out.put("expectedUpdatedAt", expectedUpdatedAt);
            }
            return out;
        } catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }

    /**
     * Logging one contact: {@code assets/cards/upsert} with only {@code id} and {@code interaction}. Appending
     * never loses anyone else's edit, so it carries no {@code expectedUpdatedAt}. {@code at} 0 means now.
     */
    public static JSONObject logArgs(String id, String summary, String channel, long at) {
        String s = strip(summary);
        if (s.isEmpty()) throw new IllegalArgumentException("ASSET_CARD_INTERACTION_INVALID");
        if (s.length() > MAX_INTERACTION) throw new IllegalArgumentException("ASSET_TEXT_TOO_LONG");
        try {
            JSONObject entry = new JSONObject().put("summary", s);
            String c = strip(channel);
            if (!c.isEmpty()) {
                if (!Signals.DOMAIN.matcher(c).matches()) throw new IllegalArgumentException("ASSET_CARD_INTERACTION_INVALID");
                entry.put("channel", c);
            }
            if (at > 0) entry.put("at", at);
            return new JSONObject().put("id", id).put("interaction", entry);
        } catch (IllegalArgumentException invalid) { throw invalid; }
        catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }

    /** {@code assets/profile/node} for editing one node; {@code expectedUpdatedAt} is the profile's {@code updatedAt} as read. */
    public static JSONObject nodeArgs(String id, long expectedUpdatedAt, String title, String summary, String body, String tags, String temporalState) {
        String t = strip(title);
        if (t.isEmpty()) throw new IllegalArgumentException("ASSET_NODES_INVALID");
        if (t.length() > MAX_NAME || strip(summary).length() > MAX_NODE_SUMMARY || strip(body).length() > MAX_NODE_BODY) throw new IllegalArgumentException("ASSET_TEXT_TOO_LONG");
        try {
            JSONObject out = new JSONObject().put("id", id).put("title", t).put("summary", strip(summary)).put("body", strip(body))
                    .put("tags", new JSONArray(Fmt.tags(tags))).put("temporalState", strip(temporalState));
            if (expectedUpdatedAt > 0) out.put("expectedUpdatedAt", expectedUpdatedAt);
            return out;
        } catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }

    private static String strip(String value) { return value == null ? "" : value.strip(); }
}
