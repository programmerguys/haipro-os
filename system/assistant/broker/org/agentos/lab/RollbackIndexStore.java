package org.agentos.lab;

import java.io.File;
import java.util.Iterator;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.json.JSONObject;

/**
 * The broker-held anti-downgrade floor ({@code rollback_index}) for hot-updated components ({@code jsBundle},
 * {@code broker}, {@code slot}, ...): {@code rollback/get|check|raise} on the root-only `haipro` native op.
 *
 * <p>It lives in {@code /data/haipro/rollback-index/} (root, 0700), outside the app-writable data directory where
 * M1.1 kept the hot-bundle floor, and outside {@code /data/local/agentos/runtime}, which TaskBroker hands to the
 * system uid on every start. A compromised JS bundle therefore cannot lower its own floor; only uid 0/1000/2000
 * callers reach these actions at all, and even they can only raise it.
 *
 * <p>The floor is monotonic: {@code raise} below the current floor is refused ({@code ROLLBACK_INDEX_DOWNGRADE}), an
 * equal value is a no-op. Two copies are written in turn (temp + fsync + rename each), and loading takes the
 * per-component maximum of every readable copy, so a power cut or a damaged file can never reset a floor while the
 * other copy survives.
 */
final class RollbackIndexStore {
    static final int VERSION = 1;
    static final Pattern COMPONENT = Pattern.compile("[A-Za-z][A-Za-z0-9_.-]{0,63}");
    static final long MAX_INDEX = Long.MAX_VALUE / 2;
    private final HaiproStateFile primary, secondary;
    private final LongSupplier clock;
    private final TreeMap<String, JSONObject> floors = new TreeMap<>();
    private boolean damaged;

    RollbackIndexStore(File directory, LongSupplier clock) throws Exception {
        this.primary = new HaiproStateFile(directory, "rollback-index", VERSION);
        this.secondary = new HaiproStateFile(directory, "rollback-index-b", VERSION);
        this.clock = clock;
        int readable = merge(load(primary)) + merge(load(secondary));
        File[] preserved = directory.listFiles((d, n) -> n.contains(".invalid-"));
        // Both copies unreadable while damaged copies exist: report it (an operator decides), never silently.
        damaged = readable == 0 && preserved != null && preserved.length > 0;
    }

    /** Root-only home, outside every app-writable or system-uid-owned directory. */
    static final File DEFAULT_DIR = new File("/data/haipro/rollback-index");

    private static JSONObject load(HaiproStateFile file) {
        try { return file.load(); } catch (Exception unreadable) { return null; }
    }

    private int merge(JSONObject state) throws Exception {
        if (state == null) return 0;
        JSONObject list = state.optJSONObject("floors");
        if (list == null) return 0;
        for (Iterator<String> it = list.keys(); it.hasNext(); ) {
            String component = it.next();
            JSONObject entry = list.optJSONObject(component);
            if (entry == null || !COMPONENT.matcher(component).matches()) continue;
            long index = entry.optLong("index", -1);
            if (index < 0) continue;
            JSONObject have = floors.get(component);
            if (have == null || have.optLong("index", -1) < index) floors.put(component, new JSONObject(entry.toString()));
        }
        return 1;
    }

    private static String component(JSONObject spec) {
        Object value = spec.opt("component");
        if (!(value instanceof String) || !COMPONENT.matcher((String) value).matches()) throw new IllegalArgumentException("ROLLBACK_COMPONENT_INVALID");
        return (String) value;
    }

    private static long index(JSONObject spec) {
        Object value = spec.opt("index");
        if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() < 0 || ((Number) value).longValue() > MAX_INDEX)
            throw new IllegalArgumentException("ROLLBACK_INDEX_INVALID");
        return ((Number) value).longValue();
    }

    synchronized long floor(String component) {
        JSONObject e = floors.get(component);
        return e == null ? 0 : e.optLong("index", 0);
    }

    private void persist() throws Exception {
        JSONObject list = new JSONObject();
        for (var e : floors.entrySet()) list.put(e.getKey(), e.getValue());
        JSONObject state = new JSONObject().put("version", VERSION).put("floors", list).put("updatedAt", clock.getAsLong());
        primary.save(state);
        secondary.save(state);
    }

    synchronized JSONObject control(String action, JSONObject spec) throws Exception {
        switch (action) {
            case "rollback/get": {
                WorkItemStore.only(spec, Set.of("component"));
                if (!spec.has("component")) {
                    JSONObject all = new JSONObject();
                    for (var e : floors.entrySet()) all.put(e.getKey(), e.getValue());
                    return new JSONObject().put("floors", all).put("damaged", damaged);
                }
                String c = component(spec);
                return new JSONObject().put("component", c).put("floor", floor(c)).put("entry", floors.getOrDefault(c, new JSONObject()));
            }
            case "rollback/check": {
                WorkItemStore.only(spec, Set.of("component", "index"));
                String c = component(spec);
                long index = index(spec), floor = floor(c);
                return new JSONObject().put("component", c).put("index", index).put("floor", floor).put("accepted", index >= floor);
            }
            case "rollback/raise": {
                WorkItemStore.only(spec, Set.of("component", "index", "buildId"));
                String c = component(spec);
                long index = index(spec), floor = floor(c);
                Object build = spec.opt("buildId");
                if (build != null && !(build instanceof String && ((String) build).matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")))
                    throw new IllegalArgumentException("ROLLBACK_BUILD_INVALID");
                if (index < floor) throw new IllegalStateException("ROLLBACK_INDEX_DOWNGRADE:" + c);
                boolean raised = index > floor;
                if (raised) {
                    JSONObject entry = new JSONObject().put("index", index).put("raisedAt", clock.getAsLong());
                    if (build != null) entry.put("buildId", build);
                    JSONObject before = floors.put(c, entry);
                    try { persist(); }
                    catch (Exception failed) {
                        if (before == null) floors.remove(c); else floors.put(c, before);
                        throw new IllegalStateException("ROLLBACK_STORE_WRITE_FAILED");
                    }
                }
                return new JSONObject().put("component", c).put("floor", floor(c)).put("raised", raised);
            }
            default: throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        }
    }
}
