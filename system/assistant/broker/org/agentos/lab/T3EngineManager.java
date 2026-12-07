package org.agentos.lab;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The phone's engine switch ({@code engine/*} under {@code taku.root}): which runtime new conversations
 * start on, {@code agy} (the default, unchanged behaviour) or {@code t3} (the phone's own T3 Engine through
 * {@link T3EngineBackend}), plus the record of which conversations T3 owns.
 *
 * <p>Switch semantics. The setting only decides where <em>new</em> conversations go; a conversation keeps
 * the runtime it was created on, as agy and Codex conversations already do ({@link AgyAcpSessions}). Turning
 * {@code t3} on first proves the local server answers (optionally starting it, {@code autoStart}); turning it
 * back to {@code agy} is a single local write that never calls T3, so the rollback cannot fail on T3.
 *
 * <p>State, under {@code <runtime>/haipro/}: {@code engine.json} {@code {"version":1,"engine":"agy|t3",
 * "autoStart":bool,"updatedAt":…,"t3":{config}}} and {@code t3-threads.json} {@code {"version":1,"threads":
 * {"<taku uuid>":{"t3ThreadId":"…","createdAt":…,"removed"?:"archive|delete"}}}}, both owner-only (0600)
 * through {@link HaiproStateFile}. Identifiers only, never prompts or replies.
 *
 * <p>Fail-safe default. Without this manager (HaiPro not installed, state unreadable) every question here
 * answers "agy, owns nothing", so the default path is exactly the one before this class existed.
 */
final class T3EngineManager {
    static final int VERSION = 1;
    static final String AGY = "agy", T3 = "t3";
    static final Set<String> ACTIONS = Set.of("engine/status", "engine/set");
    private static final Set<String> SET_FIELDS = Set.of("engine", "autoStart");

    private static volatile T3EngineManager shared;

    private final HaiproStateFile settingsFile, threadsFile;
    private final LongSupplier clock;
    final T3EngineBackend backend;
    /** Guarded by this. Never mutated once published. */
    private volatile JSONObject settings, threads;
    private volatile JSONObject lastHealth;

    T3EngineManager(HaiproStateFile settingsFile, HaiproStateFile threadsFile, T3EngineBackend backend, LongSupplier clock) throws Exception {
        this.settingsFile = settingsFile;
        this.threadsFile = threadsFile;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        JSONObject loaded = settingsFile.load();
        this.settings = loaded == null ? defaults() : loaded;
        JSONObject owned = threadsFile.load();
        this.threads = owned == null ? new JSONObject().put("version", VERSION).put("threads", new JSONObject()) : owned;
        if (this.threads.optJSONObject("threads") == null) this.threads.put("threads", new JSONObject());
        this.backend = backend != null ? backend : new T3EngineBackend(T3EngineBackend.Config.from(this.settings.optJSONObject("t3")));
    }

    static boolean validThread(String thread) { return thread != null && thread.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"); }

    /** Installed once by HaiproControl on the device; tests construct their own. */
    static void install(T3EngineManager manager) { shared = manager; }

    /**
     * The device's chat side of T3 conversations ({@link T3EngineChat}), installed by TaskBroker. The routing
     * points (NativeBridge, CodexAppServer, the sessions actuator) reach it only through here, so they compile
     * and behave exactly as before wherever it is absent.
     */
    interface Chat {
        JSONObject control(String method, JSONObject params) throws Exception;
        JSONObject rpc(String method, JSONObject params) throws Exception;
        void restoreViews();
        String activeTurn(String thread);
    }

    static volatile Chat chat;

    /** {@code agent_control} for T3: null when not a T3 call (or no chat side is installed). */
    static JSONObject chatControl(String method, JSONObject params) throws Exception {
        Chat c = chat;
        return c == null ? null : c.control(method, params);
    }

    /** A native call on a T3-owned conversation: null when not one (or no chat side is installed). */
    static JSONObject chatRpc(String method, JSONObject params) throws Exception {
        Chat c = chat;
        return c == null ? null : c.rpc(method, params);
    }

    static void chatRestoreViews() {
        Chat c = chat;
        if (c != null) c.restoreViews();
    }

    static String chatActiveTurn(String thread) {
        Chat c = chat;
        return c == null ? "" : c.activeTurn(thread);
    }

    /** The installed manager, or null (then everything is agy). */
    static T3EngineManager shared() { return shared; }

    private JSONObject defaults() throws Exception {
        return new JSONObject().put("version", VERSION).put("engine", AGY).put("autoStart", false).put("updatedAt", 0);
    }

    // ---- the switch -----------------------------------------------------------------------------

    /** The active engine for new conversations: {@code agy} unless {@code t3} was set and recorded. */
    String engine() { return T3.equals(settings.optString("engine")) ? T3 : AGY; }

    /** True when new conversations start on the T3 Engine. Static: false without a manager. */
    static boolean t3Active() {
        T3EngineManager value = shared;
        return value != null && T3.equals(value.engine());
    }

    JSONObject control(String action, JSONObject spec) throws Exception {
        switch (action) {
            case "engine/status":
                WorkItemStore.only(spec, Set.of("refresh"));
                return status(!spec.has("refresh") || spec.optBoolean("refresh", true));
            case "engine/set":
                WorkItemStore.only(spec, SET_FIELDS);
                return set(spec);
            default: throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        }
    }

    /** {@code engine/status}: the active engine, the local T3 server's health and the choices. */
    JSONObject status(boolean refresh) throws Exception {
        JSONObject health;
        if (refresh) lastHealth = health = backend.health();
        else health = lastHealth != null ? lastHealth
                // Not checked yet and not asked to: say so instead of calling T3 (engine/set agy must never reach it).
                : new JSONObject().put("installed", false).put("running", false).put("port", backend.config.port).put("checkedAt", 0).put("checked", false);
        JSONArray options = new JSONArray()
                .put(new JSONObject().put("id", AGY).put("label", "Antigravity (agy)").put("available", true).put("default", true))
                .put(new JSONObject().put("id", T3).put("label", "Local T3 Engine").put("available", health.optBoolean("installed"))
                        .put("default", false).put("ready", health.optBoolean("running")));
        int owned = 0;
        JSONObject all = threads.getJSONObject("threads");
        for (Iterator<String> it = all.keys(); it.hasNext(); ) if (all.getJSONObject(it.next()).optString("removed").isEmpty()) owned++;
        return new JSONObject().put("engine", engine()).put("default", AGY).put("autoStart", settings.optBoolean("autoStart"))
                .put("updatedAt", settings.optLong("updatedAt")).put("options", options)
                .put("t3", new JSONObject(health.toString()).put("runtime", T3EngineBackend.RUNTIME).put("conversations", owned));
    }

    /**
     * {@code engine/set {engine, autoStart?}}. To {@code t3}: the server must answer (or start, with
     * autoStart) before anything is written, else {@code T3_ENGINE_UNREACHABLE} and nothing changes.
     * To {@code agy}: recorded at once, T3 is not called.
     */
    synchronized JSONObject set(JSONObject spec) throws Exception {
        Object raw = spec.opt("engine");
        if (!(raw instanceof String) || !(AGY.equals(raw) || T3.equals(raw))) throw new IllegalArgumentException("ENGINE_INVALID");
        boolean autoStart = settings.optBoolean("autoStart");
        if (spec.has("autoStart")) {
            if (!(spec.opt("autoStart") instanceof Boolean)) throw new IllegalArgumentException("ENGINE_AUTOSTART_INVALID");
            autoStart = spec.getBoolean("autoStart");
        }
        String engine = (String) raw;
        if (T3.equals(engine)) {
            JSONObject health = backend.health();
            if (!health.optBoolean("installed")) throw new IllegalStateException("T3_ENGINE_NOT_INSTALLED");
            if (!health.optBoolean("running") && autoStart) {
                try { backend.start(); } catch (IOException failed) { /* reported by the health check below */ }
                health = backend.health();
            }
            lastHealth = health;
            if (!health.optBoolean("running")) throw new IllegalStateException("T3_ENGINE_UNREACHABLE");
        }
        JSONObject next = new JSONObject(settings.toString()).put("engine", engine).put("autoStart", autoStart).put("updatedAt", clock.getAsLong());
        settingsFile.save(next);
        settings = next;
        return status(false).put("changed", true);
    }

    // ---- conversations T3 owns ------------------------------------------------------------------

    /** True when [thread] (a Taku conversation id) was created on the T3 Engine and is not removed. */
    boolean owns(String thread) {
        if (!validThread(thread)) return false;
        JSONObject entry = threads.optJSONObject("threads") == null ? null : threads.optJSONObject("threads").optJSONObject(thread);
        return entry != null && entry.optString("removed").isEmpty();
    }

    /** Static form for the routing points: false without a manager. */
    static boolean ownedByT3(String thread) {
        T3EngineManager value = shared;
        return value != null && value.owns(thread);
    }

    /** The T3 thread bound to [thread]; empty until its first turn created one. */
    String t3Thread(String thread) {
        JSONObject all = threads.optJSONObject("threads");
        JSONObject entry = all == null ? null : all.optJSONObject(thread);
        return entry == null ? "" : entry.optString("t3ThreadId");
    }

    /** Records a new T3-owned conversation; refuses one already registered. */
    synchronized void register(String thread) throws Exception {
        if (!validThread(thread)) throw new IOException("INVALID_THREAD_ID");
        JSONObject next = new JSONObject(threads.toString());
        JSONObject all = next.getJSONObject("threads");
        if (all.has(thread)) throw new IOException("THREAD_ALREADY_BOUND");
        long now = clock.getAsLong();
        all.put(thread, new JSONObject().put("t3ThreadId", "").put("createdAt", now).put("updatedAt", now));
        threadsFile.save(next);
        threads = next;
    }

    /** Binds the T3 thread its first turn created. A bound conversation is never rebound to another thread. */
    synchronized void bind(String thread, String t3Thread) throws Exception {
        T3EngineBackend.thread(t3Thread);
        JSONObject next = new JSONObject(threads.toString());
        JSONObject entry = next.getJSONObject("threads").optJSONObject(thread);
        if (entry == null || !entry.optString("removed").isEmpty()) throw new IOException("THREAD_NOT_T3");
        String bound = entry.optString("t3ThreadId");
        if (bound.equals(t3Thread)) return;
        if (!bound.isEmpty()) throw new IOException("THREAD_ALREADY_BOUND");
        entry.put("t3ThreadId", t3Thread).put("updatedAt", clock.getAsLong());
        threadsFile.save(next);
        threads = next;
    }

    /** Marks [thread] archived or deleted: it stops being owned (and routed) at once. */
    synchronized void markRemoved(String thread, String target) throws Exception {
        if (!"archive".equals(target) && !"delete".equals(target)) throw new IllegalArgumentException("REMOVAL_TARGET_INVALID");
        JSONObject next = new JSONObject(threads.toString());
        JSONObject all = next.getJSONObject("threads");
        JSONObject entry = all.optJSONObject(thread);
        if (entry == null) return;
        if ("delete".equals(target)) all.remove(thread);
        else entry.put("removed", target).put("updatedAt", clock.getAsLong());
        threadsFile.save(next);
        threads = next;
    }

    /** The live T3-owned conversations, oldest first. */
    List<String> ownedThreads() {
        List<String> out = new ArrayList<>();
        JSONObject all = threads.optJSONObject("threads");
        if (all == null) return out;
        for (Iterator<String> it = all.keys(); it.hasNext(); ) {
            String id = it.next();
            JSONObject entry = all.optJSONObject(id);
            if (entry != null && entry.optString("removed").isEmpty()) out.add(id);
        }
        out.sort((a, b) -> {
            int byTime = Long.compare(all.optJSONObject(a).optLong("createdAt"), all.optJSONObject(b).optLong("createdAt"));
            return byTime != 0 ? byTime : a.compareTo(b);
        });
        return out;
    }
}
