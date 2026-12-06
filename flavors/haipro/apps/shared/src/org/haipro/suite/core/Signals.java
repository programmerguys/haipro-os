package org.haipro.suite.core;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Reading the broker's replies into what the screens show: whether a Mac node is reachable, which work item
 * leads the brief, which entries are in flight, and the asset-library input rules. Pure Java + org.json.
 */
public final class Signals {
    private Signals() {}

    /** Same patterns as {@code PersonalAssetStore.DOMAIN} / {@code KEY}. */
    public static final Pattern DOMAIN = Pattern.compile("[a-z][a-z0-9_-]{0,31}");
    public static final Pattern KEY = Pattern.compile("[a-z0-9][a-z0-9_.-]{0,63}");

    public enum NodeState { ONLINE, STALE, UNREACHABLE, UNKNOWN }

    /**
     * A {@code delegate/nodes} row: online when its last poll succeeded within three poll periods (at least
     * three minutes), unreachable when the last poll failed, stale when the last success is older, and unknown
     * when the broker has not polled it yet (then the newest delegate heartbeat decides).
     */
    public static NodeState node(JSONObject row, long now) {
        long window = Math.max(180_000L, row.optLong("pollSeconds", 60) * 3_000L);
        JSONObject poll = row.optJSONObject("lastPoll");
        if (poll != null && poll.optLong("at") > 0) {
            if (!poll.optBoolean("ok")) return NodeState.UNREACHABLE;
            return now - poll.optLong("at") <= window ? NodeState.ONLINE : NodeState.STALE;
        }
        long heard = row.optLong("lastHeardAt");
        if (heard > 0) return now - heard <= window ? NodeState.ONLINE : NodeState.STALE;
        return NodeState.UNKNOWN;
    }

    /** The most recent moment the node was seen (poll or delegate heartbeat), 0 when never. */
    public static long lastSeen(JSONObject row) {
        JSONObject poll = row.optJSONObject("lastPoll");
        long at = poll != null && poll.optBoolean("ok") ? poll.optLong("at") : 0;
        return Math.max(at, row.optLong("lastHeardAt"));
    }

    /**
     * The brief's lead: the first {@code active} item in board order (the broker already sorts open items by
     * priority, then the longest without progress), else the first open one, else null.
     */
    public static JSONObject lead(JSONArray workItems) {
        if (workItems == null) return null;
        for (int i = 0; i < workItems.length(); i++) {
            JSONObject item = workItems.optJSONObject(i);
            if (item != null && "active".equals(item.optString("status"))) return item;
        }
        return workItems.length() > 0 ? workItems.optJSONObject(0) : null;
    }

    /** Work items handed to someone else (a {@code delegateRef}), in board order. */
    public static List<JSONObject> delegated(JSONArray workItems) {
        List<JSONObject> out = new ArrayList<>();
        for (int i = 0; workItems != null && i < workItems.length(); i++) {
            JSONObject item = workItems.optJSONObject(i);
            if (item != null && !item.optString("delegateRef").isEmpty()) out.add(item);
        }
        return out;
    }

    /** Items that need the owner: blocked or waiting for them. */
    public static List<JSONObject> needsOwner(JSONArray workItems) {
        List<JSONObject> out = new ArrayList<>();
        for (int i = 0; workItems != null && i < workItems.length(); i++) {
            JSONObject item = workItems.optJSONObject(i);
            String status = item == null ? "" : item.optString("status");
            if (status.equals("blocked") || status.equals("waiting_user")) out.add(item);
        }
        return out;
    }

    /** Distinct fact domains in the order the broker sorted them (domain, key). */
    public static List<String> domains(JSONArray facts) {
        List<String> out = new ArrayList<>();
        for (int i = 0; facts != null && i < facts.length(); i++) {
            JSONObject fact = facts.optJSONObject(i);
            String domain = fact == null ? "" : fact.optString("domain");
            if (!domain.isEmpty() && !out.contains(domain)) out.add(domain);
        }
        return out;
    }

    /** The {@code assets/facts/upsert} arguments, or the broker's own error code for a bad field. */
    public static JSONObject factUpsert(String domain, String key, String value, String source) throws IllegalArgumentException {
        String d = domain == null ? "" : domain.strip(), k = key == null ? "" : key.strip(), v = value == null ? "" : value.strip();
        if (!DOMAIN.matcher(d).matches()) throw new IllegalArgumentException("ASSET_FACT_DOMAIN_INVALID");
        if (!KEY.matcher(k).matches()) throw new IllegalArgumentException("ASSET_FACT_KEY_INVALID");
        if (v.isEmpty()) throw new IllegalArgumentException("ASSET_FACT_VALUE_INVALID");
        try {
            JSONObject out = new JSONObject().put("domain", d).put("key", k).put("value", v);
            String s = source == null ? "" : source.strip();
            if (!s.isEmpty()) out.put("source", s);
            return out;
        } catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }

    /**
     * The {@code assets/cards/upsert} arguments. A new card sends {@code name} (+ fields); an edit sends its
     * {@code id} and {@code expectedUpdatedAt}, so a concurrent change is refused ({@code ASSET_CARD_STALE})
     * rather than overwritten. A non-empty {@code interaction} appends one log entry.
     */
    public static JSONObject cardUpsert(String id, long expectedUpdatedAt, String name, String relation, String tags,
                                        String notes, String interaction) throws IllegalArgumentException {
        String n = name == null ? "" : name.strip();
        if (n.isEmpty()) throw new IllegalArgumentException("ASSET_CARD_NAME_REQUIRED");
        try {
            JSONObject out = new JSONObject().put("name", n)
                    .put("relation", relation == null ? "" : relation.strip())
                    .put("tags", new JSONArray(Fmt.tags(tags)))
                    .put("notes", notes == null ? "" : notes.strip());
            if (id != null && !id.isEmpty()) {
                out.put("id", id);
                if (expectedUpdatedAt > 0) out.put("expectedUpdatedAt", expectedUpdatedAt);
            }
            String said = interaction == null ? "" : interaction.strip();
            if (!said.isEmpty()) out.put("interaction", new JSONObject().put("summary", said));
            return out;
        } catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }
}
