// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.json.JSONObject;

/**
 * The Live-OS seam in the {@code haipro} op (docs/live-os/README.md): action families, each served by a
 * class a later PR adds to this package. {@link HaiproControl} knows only this class, so adding a family never
 * touches it, the host-test compile lists or {@code build.sh} again.
 *
 * <ul>
 *   <li>{@code livecap/*} → {@code LiveCapabilityActions} (scoped object capabilities)</li>
 *   <li>{@code policy/*} → {@code LivePolicyActions} (PR A3, Live Policy Bus)</li>
 *   <li>{@code shell/*} → {@code ShellLaneActions} (PR B4, the phone entry to the shell warm-cut lane)</li>
 *   <li>{@code state/*} → {@code StateActions} (reserved: no broker actions yet; the app reaches StateCells
 *       through {@code liveOsCall})</li>
 *   <li>{@code hotpatch/*} → {@code HotPatchActions} (PR B3, OnDeviceHotPatchService)</li>
 *   <li>{@code evolve/*} → {@code EvolveActions} (PR B4, the evolve ledger)</li>
 *   <li>{@code fusion/*} → {@code FusionActions} (Fusion FM-0, docs/fusion/README.md: phone Fusion Mode; its own
 *       groups load by name the same way, see {@link FusionActions})</li>
 *   <li>{@code liveui/*} → {@code LiveUiActions} (on-device self-evolve: edit any screen of TakuAgent from its
 *       TypeScript source under {@code src/}, compiled on the phone and shipped through {@code hotpatch/*}, with a
 *       personal version history: undo, checkout, tag, export)</li>
 *   <li>{@code livedata/*} → {@code LiveDataActions} (the Living OS live data bus: the values live surfaces show,
 *       delivered to TakuAgent's {@code files/live_data/bus.json})</li>
 *   <li>{@code livemorph/*} → {@code LiveMorphActions} (Proactive context triggers: a scene becomes {@code morph.*}
 *       live data, SystemUI's camera-cutout island and, when asked, an ambient signal to the on-device Agent)</li>
 * </ul>
 *
 * <p>A family class is package-private, has a {@code (File haiproDirectory)} constructor and implements
 * {@link Family}. It is loaded by name: {@link #install} tries every family once at broker start (so a family
 * can resume work at boot, e.g. re-deliver pending tables), and {@link #dispatch} loads one on first use when
 * {@link #install} has not reached it. When the class is not in the jar, or its constructor fails, that family's
 * actions answer {@code LIVE_FAMILY_UNAVAILABLE}; no other action is affected. Errors a family throws while
 * serving a call reach the caller unchanged. A constructor runs on the broker's start thread under this class's
 * lock: keep it short and start a thread of its own for boot-time work. {@code control} runs on the caller's
 * thread with no lock held, so a family serves concurrent calls itself.
 *
 * <p>There is no permission ring here (the owner's 2026-12-10 decision): whoever reaches the {@code haipro} op
 * reaches every family. Reliability comes from each lane's own watchdog and rollback.
 */
final class LiveOsFamilies {
    static final String UNAVAILABLE = "LIVE_FAMILY_UNAVAILABLE";
    private static final String PACKAGE = "org.agentos.lab.";

    interface Family {
        JSONObject control(String action, JSONObject spec, String callerConversationId) throws Exception;
    }

    // Kept off the public haipro action registry. Only NativeBridge's system-UID branch
    // accepts this identity, derived directly by Assistant from the Android package manager.
    interface InstalledBase {
        JSONObject installedBase(File apk, String mode, JSONObject runtime) throws Exception;
    }

    static JSONObject installedBase(int uid, JSONObject request) throws Exception {
        if (uid != 1000) throw new SecurityException("PERMISSION_DENIED");
        Family family = installedFamily("liveui/");
        if (!(family instanceof InstalledBase)) throw new IllegalStateException(UNAVAILABLE);
        return ((InstalledBase) family).installedBase(new File(request.getString("apk")),
                request.getString("mode"), request.optJSONObject("runtime"));
    }

    interface Rescue {
        void cleanCapabilities() throws Exception;
    }

    static void cleanCapabilities() throws Exception {
        Family service;
        synchronized (LiveOsFamilies.class) {
            if (directory == null) return;
            // Rescue can be interrupted after it quarantines current.json and before its replacement.
            File store = new File(directory, "livecap/0");
            if (!new File(store, "current.json").exists() && !new File(store, "previous.json").exists()
                    && !new File(store, "clean.pending").exists()) return;
            service = family("livecap/");
        }
        if (!(service instanceof Rescue)) throw new IllegalStateException("LIVE_CAP_RESCUE_UNAVAILABLE");
        ((Rescue) service).cleanCapabilities();
    }

    /** Prefix → class name in this package. */
    static final Map<String, String> FAMILIES = Map.of(
            "policy/", "LivePolicyActions", "shell/", "ShellLaneActions", "state/", "StateActions",
            "hotpatch/", "HotPatchActions", "evolve/", "EvolveActions", "fusion/", "FusionActions",
            "liveui/", "LiveUiActions", "livedata/", "LiveDataActions", "livemorph/", "LiveMorphActions",
            "livecap/", "LiveCapabilityActions");

    /**
     * Every Live-OS action, written once here (spec §1.6, §2.8, §4.3, §4.5; Fusion contract §3.1 for {@code fusion/*})
     * so no later PR edits a shared list.
     */
    static final Set<String> ACTIONS = Set.of(
            // Frozen across N1–N8. describe lists only installed operations.
            "livecap/describe", "livecap/status", "livecap/receipt", "livecap/resolve", "livecap/list", "livecap/get",
            "livecap/plan", "livecap/apply", "livecap/invoke", "livecap/state", "livecap/snapshot", "livecap/changes",
            "livecap/inspect", "livecap/preview", "livecap/history", "livecap/diff", "livecap/disable", "livecap/enable",
            "livecap/undo", "livecap/export", "livecap/import-preview", "livecap/group/get", "livecap/group/retry", "livecap/group/stop",
            // §1.6 Live Policy Bus (A3)
            "policy/ports", "policy/list", "policy/get", "policy/lint", "policy/put", "policy/revert",
            "policy/reset", "policy/status", "policy/trace", "policy/replay",
            // §2.8 shell warm-cut lane, phone entry (B4)
            "shell/units", "shell/status", "shell/stage", "shell/cut", "shell/rollback",
            // §4.3 OnDeviceHotPatchService (B3)
            "hotpatch/status", "hotpatch/enable", "hotpatch/kit/install", "hotpatch/module/get",
            "hotpatch/apply", "hotpatch/reset",
            // On-device self-evolve from source (LiveUiActions), on top of §4.3
            "liveui/status", "liveui/kit/install", "liveui/list", "liveui/read", "liveui/write", "liveui/apply",
            "liveui/search", "liveui/slice", "liveui/edit",
            "liveui/revert", "liveui/history", "liveui/undo", "liveui/checkout", "liveui/tag", "liveui/export",
            // The Living OS live data bus (LiveDataActions): a live surface's numbers, without touching its code
            "livedata/set", "livedata/get", "livedata/list", "livedata/clear", "livedata/status",
            // Proactive context triggers (LiveMorphActions): a scene → morph.* live data + SystemUI's island + an Agent signal
            "livemorph/trigger", "livemorph/status", "livemorph/schedule", "livemorph/clear",
            // §4.5 evolve ledger (B4)
            "evolve/status", "evolve/log", "evolve/show", "evolve/commit", "evolve/undo", "evolve/checkout",
            "evolve/clean", "evolve/diff",
            // Fusion contract §3.1 (FM-0 registers all of them; a group not in the jar answers FUSION_GROUP_UNAVAILABLE)
            "fusion/status",
            "fusion/task/list", "fusion/task/get", "fusion/task/answer", "fusion/task/hide", "fusion/task/unhide",
            "fusion/task/open", "fusion/task/track", "fusion/task/inject", "fusion/task/clear", "fusion/notch/shown",
            "fusion/ledger/get", "fusion/ledger/reset",
            "fusion/sidekey/state", "fusion/sidekey/arm",
            "fusion/field/propose", "fusion/field/get", "fusion/field/insert", "fusion/field/discard", "fusion/field/probe",
            "fusion/tools/list", "fusion/tools/call",
            "fusion/saved/add", "fusion/saved/list", "fusion/saved/get", "fusion/saved/delete", "fusion/saved/read",
            "fusion/entry/oneshot",
            "fusion/rules/get", "fusion/rules/set", "fusion/rules/recent", "fusion/apps/list",
            "fusion/wheel/recommend",
            "fusion/fleet/status", "fusion/fleet/handoff");

    private static File directory;
    /** Loaded families by prefix. */
    private static final Map<String, Family> loaded = new ConcurrentHashMap<>();
    /** Prefixes whose class is not in this jar: the jar cannot change without a broker restart. */
    private static final Set<String> absent = new java.util.HashSet<>();
    /** Overridable class lookup, so host tests can stand in a class that is or is not "in the jar". */
    static volatile ClassResolver resolver = name -> Class.forName(PACKAGE + name);

    interface ClassResolver { Class<?> resolve(String simpleName) throws ClassNotFoundException; }

    private LiveOsFamilies() {}

    /** The family prefix for an action, or null. */
    static String prefixOf(String action) {
        if (action == null) return null;
        for (String prefix : FAMILIES.keySet()) if (action.startsWith(prefix)) return prefix;
        return null;
    }

    /** True for a registered Live-OS action (whether or not its family is installed). */
    static boolean owns(String action) {
        return action != null && ACTIONS.contains(action) && prefixOf(action) != null;
    }

    /**
     * Called once by {@link HaiproControl#install} with {@code <runtime>/haipro}. Idempotent: the first directory
     * wins. Each family is tried in isolation; a missing or failing one is logged and left unavailable.
     */
    static synchronized void install(File haiproDirectory) {
        if (directory != null || haiproDirectory == null) return;
        directory = haiproDirectory;
        for (String prefix : FAMILIES.keySet()) {
            // A class not in this jar is the normal case until its PR lands: silent. A constructor failure is
            // logged by family() and retried on first use.
            try { family(prefix); }
            catch (Exception unavailable) { /* LIVE_FAMILY_UNAVAILABLE for now */ }
        }
    }

    /** Serves one Live-OS action. {@code LIVE_FAMILY_UNAVAILABLE} when its family is not installed. */
    static JSONObject dispatch(String action, JSONObject spec, String caller) throws Exception {
        if (!owns(action)) throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        String prefix = prefixOf(action);
        Family family = loaded.get(prefix); // lock-free once loaded: a slow start elsewhere never stalls this call
        if (family == null) {
            synchronized (LiveOsFamilies.class) { family = family(prefix); }
        }
        return family.control(action, spec, caller);
    }

    /** Internal use by collaborating families. Do not call out to the service while holding the registry lock. */
    static synchronized Family installedFamily(String prefix) throws Exception {
        if (!FAMILIES.containsKey(prefix)) throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        return family(prefix);
    }

    /** Loaded families' prefixes (diagnostics and tests). */
    static synchronized Set<String> installed() { return Set.copyOf(loaded.keySet()); }

    private static Family family(String prefix) throws Exception {
        Family cached = loaded.get(prefix);
        if (cached != null) return cached;
        if (directory == null || absent.contains(prefix)) throw new IllegalStateException(UNAVAILABLE);
        Class<?> type;
        try { type = resolver.resolve(FAMILIES.get(prefix)); }
        catch (ClassNotFoundException | LinkageError missing) {
            absent.add(prefix);
            throw new IllegalStateException(UNAVAILABLE);
        }
        if (!Family.class.isAssignableFrom(type)) {
            absent.add(prefix);
            throw new IllegalStateException(UNAVAILABLE);
        }
        Family created;
        try {
            Constructor<?> constructor = type.getDeclaredConstructor(File.class);
            constructor.setAccessible(true);
            created = (Family) constructor.newInstance(directory);
        } catch (NoSuchMethodException wrongShape) {
            absent.add(prefix);
            throw new IllegalStateException(UNAVAILABLE);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failed) {
            // A constructor failure (e.g. its directory is not there yet) is retried on the next call.
            Throwable cause = failed instanceof InvocationTargetException wrapped && wrapped.getCause() != null ? wrapped.getCause() : failed;
            System.err.println("HaiPro Live-OS family " + prefix + "* failed to start: " + cause);
            throw new IllegalStateException(UNAVAILABLE);
        }
        loaded.put(prefix, created);
        return created;
    }

    /** Host tests only: forget the directory, every loaded family and the class lookup override. */
    static synchronized void resetForTest() {
        directory = null;
        loaded.clear();
        absent.clear();
        resolver = name -> Class.forName(PACKAGE + name);
    }
}
