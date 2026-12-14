// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.taku.island;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

/** A permutation of a local, anonymous subset. The signed program cannot add, hide or act on an activity. */
final class IslandOrder {
    static final String TARGET = "systemui.islandOrder";
    static final int LIMIT = 32768;
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern UUID = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");

    // Positions, keys and revisions never leave SystemUI. Primarily a guard against updates
    // which retain the same number of rows, including removal followed by a same-key post.
    record Row(int position, String key, long revision, long triggeredAtMs, boolean ongoing, boolean hasProgress) {}
    record Decision(String revision, String activation, List<Integer> order) {}

    static boolean eligible(boolean unlockedOwner, int tier, boolean publicNotification,
            boolean alert, boolean current, boolean stale) {
        return unlockedOwner && tier == IslandStore.TIER_ACTIVITY && publicNotification && !alert && current && !stale;
    }

    /** A program-only reorder isn't a user action or an incoming activity. */
    static boolean protectSelection(boolean orderOnly, boolean manualChoice, boolean expanded) {
        return orderOnly && (manualChoice || expanded);
    }

    static String encode(List<Row> rows) throws JSONException {
        JSONObject request = new JSONObject().put("target", TARGET);
        if (rows.isEmpty()) return request.toString();
        if (rows.size() < 2 || rows.size() > IslandStore.MAX_ITEMS) throw new JSONException("invalid size");
        JSONArray items = new JSONArray();
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            items.put(new JSONObject().put("id", i).put("triggeredAtMs", Math.max(0L, row.triggeredAtMs()))
                    .put("ongoing", row.ongoing()).put("hasProgress", row.hasProgress()));
        }
        return request.put("facts", new JSONObject().put("items", items)).toString();
    }

    /** Parse exactly one complete reply. No numeric/string coercion or partial application. */
    static Decision decode(String text, int count) {
        if (text == null || text.isEmpty() || text.length() > LIMIT || text.indexOf(0) >= 0 ||
                text.getBytes(StandardCharsets.UTF_8).length > LIMIT || count < 2 || count > IslandStore.MAX_ITEMS)
            return null;
        try {
            JSONTokener reader = new JSONTokener(text);
            Object value = reader.nextValue();
            if (reader.nextClean() != 0 || !(value instanceof JSONObject reply) || reply.length() != 2 ||
                    !Boolean.TRUE.equals(reply.opt("ok"))) return null;
            JSONObject result = reply.optJSONObject("result");
            if (result == null || result.length() != 3 ||
                    !(result.opt("revision") instanceof String revision) || !SHA.matcher(revision).matches() ||
                    !(result.opt("activation") instanceof String activation) || !UUID.matcher(activation).matches())
                return null;
            JSONObject output = result.optJSONObject("output");
            if (output == null || output.length() != 1) return null;
            JSONArray ids = output.optJSONArray("order");
            if (ids == null || ids.length() != count) return null;
            boolean[] used = new boolean[count];
            List<Integer> order = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                if (!(ids.opt(i) instanceof Integer id) || id < 0 || id >= count || used[id]) return null;
                used[id] = true;
                order.add(id);
            }
            return new Decision(revision, activation, List.copyOf(order));
        } catch (Exception malformed) {
            return null;
        }
    }

    /** Never modify the lifetime store. Protected rows keep their exact native positions. */
    static <T> List<IslandStore.Entry<T>> project(List<IslandStore.Entry<T>> nativeRows,
            List<Row> frame, Decision decision, long now) {
        if (decision == null || frame.size() != decision.order().size()) return nativeRows;
        int previous = -1;
        for (Row row : frame) {
            if (row.position() <= previous || row.position() >= nativeRows.size()) return nativeRows;
            previous = row.position();
            IslandStore.Entry<T> entry = nativeRows.get(previous);
            if (!entry.key.equals(row.key()) || entry.revision != row.revision() ||
                    entry.tier != IslandStore.TIER_ACTIVITY || !entry.active(now) || entry.stale(now) ||
                    entry.alertUntil > now || entry.triggeredAt != row.triggeredAtMs()) return nativeRows;
        }
        List<IslandStore.Entry<T>> result = new ArrayList<>(nativeRows);
        for (int i = 0; i < frame.size(); i++) {
            int from = frame.get(decision.order().get(i)).position();
            result.set(frame.get(i).position(), nativeRows.get(from));
        }
        return result;
    }

    private IslandOrder() {}
}
