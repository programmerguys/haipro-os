// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Every module changed relative to one base build (Live-OS spec §4.3): cumulative, so each apply renders the
 * complete overlay ({@code overlay.hbc}) and an undo is just a smaller set. Not thread-safe: the service copies,
 * edits and swaps it under its own lock.
 */
final class OverlaySet implements MicroLinker.Overlay {
    /** One module of the set: the source the Agent wrote and what it linked to. */
    static final class Entry {
        final String source;
        final MicroLinker.Linked linked;

        Entry(String source, MicroLinker.Linked linked) { this.source = source; this.linked = linked; }
    }

    final String baseBuildId;
    private final TreeMap<String, Entry> modules = new TreeMap<>();

    OverlaySet(String baseBuildId) { this.baseBuildId = baseBuildId; }

    OverlaySet copy() {
        OverlaySet copy = new OverlaySet(baseBuildId);
        copy.modules.putAll(modules);
        return copy;
    }

    /** Spec signature: a definition alone (tests and tools); the service uses {@link #put(String, Entry)}. */
    void put(String key, String linkedDefinition) {
        checkDefinition(key, linkedDefinition);
        modules.put(key, new Entry(null, new MicroLinker.Linked(key, -1, false, List.of(), new long[0], linkedDefinition)));
    }

    void put(String key, Entry entry) {
        if (!key.equals(entry.linked.key)) throw new IllegalArgumentException("entry for " + entry.linked.key + " put under " + key);
        checkDefinition(key, entry.linked.definition);
        modules.put(key, entry);
    }

    void remove(String key) { modules.remove(key); }

    void clear() { modules.clear(); }

    boolean contains(String key) { return modules.containsKey(key); }

    Entry get(String key) { return modules.get(key); }

    boolean isEmpty() { return modules.isEmpty(); }

    int size() { return modules.size(); }

    List<String> keys() { return Collections.unmodifiableList(new ArrayList<>(modules.keySet())); }

    /** Sorted by path key, one {@code __d(} line per module, each ending in a newline. */
    byte[] render() {
        StringBuilder out = new StringBuilder();
        for (Entry e : modules.values()) out.append(e.linked.definition).append('\n');
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    @Override public Long newModuleId(String key) {
        Entry e = modules.get(key);
        return e != null && e.linked.isNew ? Long.valueOf(e.linked.id) : null;
    }

    @Override public String newModuleOwner(long id) {
        for (Entry e : modules.values()) if (e.linked.isNew && e.linked.id == id) return e.linked.key;
        return null;
    }

    /** Every module's dependencies resolve to the base table or to a new module of this set. */
    void checkClosed(MicroLinker.LinkTable table) throws HotPatchRejected {
        for (Entry e : modules.values()) {
            for (String dep : e.linked.depKeys) {
                if (!table.has(dep) && newModuleId(dep) == null) {
                    throw new HotPatchRejected("HOTPATCH_DEP_UNKNOWN", e.linked.key + " depends on " + dep + ", which is neither in the base nor in the overlay set");
                }
            }
        }
    }

    private static void checkDefinition(String key, String definition) {
        if (definition == null || !definition.startsWith("__d(") || definition.indexOf('\n') >= 0 || definition.indexOf('\r') >= 0) {
            throw new IllegalArgumentException(key + ": an overlay holds only single-line __d( definitions");
        }
    }

    // ------------------------------------------------------------------------------------------ persistence

    JSONObject toJson() throws org.json.JSONException {
        JSONObject list = new JSONObject();
        for (Map.Entry<String, Entry> m : modules.entrySet()) {
            MicroLinker.Linked l = m.getValue().linked;
            JSONArray depIds = new JSONArray();
            for (long id : l.depIds) depIds.put(id);
            list.put(m.getKey(), new JSONObject().put("source", m.getValue().source == null ? JSONObject.NULL : m.getValue().source)
                    .put("definition", l.definition).put("id", l.id).put("isNew", l.isNew)
                    .put("deps", new JSONArray(l.depKeys)).put("depIds", depIds));
        }
        return new JSONObject().put("baseBuildId", baseBuildId).put("modules", list);
    }

    static OverlaySet fromJson(JSONObject json) throws org.json.JSONException {
        OverlaySet set = new OverlaySet(json.getString("baseBuildId"));
        JSONObject list = json.optJSONObject("modules");
        if (list == null) return set;
        for (java.util.Iterator<String> it = list.keys(); it.hasNext(); ) {
            String key = it.next();
            JSONObject m = list.getJSONObject(key);
            JSONArray deps = m.getJSONArray("deps"), ids = m.getJSONArray("depIds");
            List<String> depKeys = new ArrayList<>();
            long[] depIds = new long[ids.length()];
            for (int k = 0; k < deps.length(); k++) depKeys.add(deps.getString(k));
            for (int k = 0; k < ids.length(); k++) depIds[k] = ids.getLong(k);
            MicroLinker.Linked linked = new MicroLinker.Linked(key, m.getLong("id"), m.getBoolean("isNew"), depKeys, depIds, m.getString("definition"));
            set.put(key, new Entry(m.isNull("source") ? null : m.getString("source"), linked));
        }
        return set;
    }
}
