// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.json.JSONObject;

/**
 * The {@code fusion/*} family of the {@code haipro} op (Fusion contract §3.1, docs/fusion/README.md), loaded by
 * {@link LiveOsFamilies}. It owns the one {@link FusionFeed} and answers {@code fusion/status} itself; every other
 * action belongs to a group a later PR adds to this package, found by the second path segment in {@link #GROUPS}
 * and loaded by name, the way {@link LiveOsFamilies} loads families. A group class not in the jar, of the wrong
 * shape, or whose constructor throws is skipped: its actions answer {@code FUSION_GROUP_UNAVAILABLE} and nothing
 * else changes. That is FM-0's whole behaviour: no group ships with it.
 *
 * <p>A group is package-private, implements {@link Group}, and has a {@code (File haiproDirectory)} or a no-argument
 * constructor. One class may serve several segments (FM-1's {@code task}, {@code notch}, {@code ledger}); it is
 * created once. Its {@link Group#start} runs on the broker's start thread, right after the feed exists: register
 * feed sections and hooks there, nothing slow. Groups never reference each other's classes: they call by name
 * through {@link #hook}/{@link #callHook}, so any subset of them can be in the jar.
 */
final class FusionActions implements LiveOsFamilies.Family {
    static final String GROUP_UNAVAILABLE = "FUSION_GROUP_UNAVAILABLE";
    static final String INVALID = "FUSION_ARGUMENT_INVALID";
    private static final String PACKAGE = "org.agentos.lab.";

    /** One action group. */
    interface Group {
        JSONObject control(String action, JSONObject spec, String callerConversationId) throws Exception;
        /** Called once on the broker's start thread after construction: only registration, nothing slow. */
        default void start(FusionFeed feed) throws Exception {}
    }

    /** A named cross-group call (see the class comment). */
    interface Hook { JSONObject call(JSONObject spec) throws Exception; }

    /** Second path segment → class in this package (the contract's action table). */
    static final Map<String, String> GROUPS = Collections.unmodifiableMap(groups());

    private static Map<String, String> groups() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("task", "FusionTaskActions"); m.put("notch", "FusionTaskActions"); m.put("ledger", "FusionTaskActions");
        m.put("sidekey", "FusionSideKeyActions");
        m.put("field", "FusionFieldActions"); m.put("tools", "FusionFieldActions");
        m.put("saved", "FusionSavedActions"); m.put("entry", "FusionSavedActions");
        m.put("rules", "FusionPageActions"); m.put("apps", "FusionPageActions");
        m.put("wheel", "FusionWheelActions");
        m.put("fleet", "FusionFleetActions");
        return m;
    }

    /** Overridable class lookup, so host tests can stand in a group that is or is not "in the jar". */
    static volatile LiveOsFamilies.ClassResolver resolver = name -> Class.forName(PACKAGE + name);
    private static final Map<String, Hook> hooks = new ConcurrentHashMap<>();
    /** The instance the broker runs (tests reset it); groups reach the feed through {@link Group#start}. */
    private static volatile FusionActions running;

    private final File directory;
    private final FusionFeed feed;
    /** Loaded groups by segment; segments of a class that did not load are absent. */
    private final Map<String, Group> loaded;

    FusionActions(File haiproDirectory) { this(haiproDirectory, new FusionFeed()); }

    FusionActions(File haiproDirectory, FusionFeed feed) {
        this.directory = haiproDirectory;
        this.feed = feed;
        // One instance per class, created then started in contract order; a class that fails either step serves
        // none of its segments.
        Map<String, Group> byClass = new LinkedHashMap<>();
        for (String type : new java.util.LinkedHashSet<>(GROUPS.values())) {
            Group group = create(type);
            if (group == null) continue;
            try {
                group.start(feed);
                byClass.put(type, group);
            } catch (Exception | LinkageError startFailed) {
                System.err.println("HaiPro Fusion group " + type + " failed to start: " + startFailed);
            }
        }
        Map<String, Group> bySegment = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : GROUPS.entrySet()) {
            Group group = byClass.get(entry.getValue());
            if (group != null) bySegment.put(entry.getKey(), group);
        }
        this.loaded = Collections.unmodifiableMap(bySegment);
        running = this;
    }

    /** A group instance, or null when the class is absent, of the wrong shape or its constructor throws. */
    private Group create(String type) {
        Class<?> c;
        try { c = resolver.resolve(type); }
        catch (ClassNotFoundException | LinkageError missing) { return null; }
        if (!Group.class.isAssignableFrom(c)) return null;
        try {
            Constructor<?> constructor;
            Object instance;
            try {
                constructor = c.getDeclaredConstructor(File.class);
                constructor.setAccessible(true);
                instance = constructor.newInstance(directory);
            } catch (NoSuchMethodException noFileConstructor) {
                constructor = c.getDeclaredConstructor();
                constructor.setAccessible(true);
                instance = constructor.newInstance();
            }
            return (Group) instance;
        } catch (NoSuchMethodException wrongShape) {
            return null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failedToCreate) {
            Throwable cause = failedToCreate instanceof InvocationTargetException wrapped && wrapped.getCause() != null
                    ? wrapped.getCause() : failedToCreate;
            System.err.println("HaiPro Fusion group " + type + " unavailable: " + cause);
            return null;
        }
    }

    @Override
    public JSONObject control(String action, JSONObject spec, String callerConversationId) throws Exception {
        if (action == null || !action.startsWith("fusion/") || !LiveOsFamilies.ACTIONS.contains(action))
            throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        if (action.equals("fusion/status")) return status(spec == null ? new JSONObject() : spec);
        String rest = action.substring("fusion/".length());
        int slash = rest.indexOf('/');
        Group group = slash < 0 ? null : loaded.get(rest.substring(0, slash));
        if (group == null) throw new IllegalStateException(GROUP_UNAVAILABLE);
        return group.control(action, spec == null ? new JSONObject() : spec, callerConversationId);
    }

    /**
     * {@code fusion/status}: the snapshot now, or (with {@code afterSeq}) once a newer one exists, ≤ waitMs. A caller
     * that names the {@code boot} its {@code afterSeq} came from gets the current snapshot at once when the broker
     * has restarted since (its seq started again), instead of waiting out the poll.
     */
    private JSONObject status(JSONObject spec) throws Exception {
        if (spec.has("boot") && !(spec.get("boot") instanceof String)) throw new IllegalArgumentException(INVALID);
        if (spec.has("boot") && !feed.boot().equals(spec.getString("boot"))) return feed.current();
        long after = -1, wait = 0;
        if (spec.has("afterSeq")) after = wholeNumber(spec.get("afterSeq"), Long.MAX_VALUE);
        if (spec.has("waitMs")) wait = wholeNumber(spec.get("waitMs"), FusionFeed.MAX_WAIT_MS);
        if (after < 0 || wait == 0) return feed.current();
        return feed.await(after, wait);
    }

    private static long wholeNumber(Object value, long max) {
        if (!(value instanceof Integer || value instanceof Long)) throw new IllegalArgumentException(INVALID);
        long n = ((Number) value).longValue();
        if (n < 0 || n > max) throw new IllegalArgumentException(INVALID);
        return n;
    }

    FusionFeed feed() { return feed; }

    /** Segments whose group is loaded (diagnostics and tests). */
    Set<String> loadedGroups() { return loaded.keySet(); }

    /** The running instance's feed, or null before the family loaded (a group never needs this: it gets start()). */
    static FusionFeed runningFeed() {
        FusionActions current = running;
        return current == null ? null : current.feed;
    }

    /** Registers (or replaces) a named cross-group call. */
    static void hook(String name, Hook hook) {
        if (name == null || name.isEmpty() || hook == null) throw new IllegalArgumentException(INVALID);
        hooks.put(name, hook);
    }

    /** Calls a named hook; null when no group registered it (that group is not in the jar). */
    static JSONObject callHook(String name, JSONObject spec) throws Exception {
        Hook hook = name == null ? null : hooks.get(name);
        return hook == null ? null : hook.call(spec == null ? new JSONObject() : spec);
    }

    /** Host tests only: stop the running feed, forget hooks, the running instance and the class lookup override. */
    static void resetForTest() {
        FusionActions current = running;
        running = null;
        if (current != null) current.feed.close();
        hooks.clear();
        resolver = name -> Class.forName(PACKAGE + name);
    }
}
