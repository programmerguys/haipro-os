package org.agentos.lab;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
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
 * <p>The main single chat (Phase 2C). TAKU's one persistent conversation was created on agy and keeps its
 * id, history and agy session. While the switch is {@code t3} and {@code includeMainThread} is on (the
 * default), its new turns are <em>mirrored</em> to one persistent T3 thread instead ({@link #mirrors}): the
 * first turn creates that thread and the binding is saved, later turns reuse it, and every turn carries the
 * owner's personal block (soul, profile, facts, people index: {@link PersonalContextInjector}) whenever it
 * changed, plus the turns the other engine ran since T3 last saw the conversation. Switching back to
 * {@code agy} stops the mirroring at the next turn; agy then gets the turns T3 ran as a context update
 * ({@link #handback}), so neither engine loses what was said while the other one answered.
 *
 * <p>Self-healing. While the switch is {@code t3}, the Broker starts the server in the background when it
 * boots ({@link #warmUp}), and a turn that finds the server gone before its message was delivered starts it
 * once ({@link #heal}, at most one start per {@link #HEAL_DEBOUNCE_MS}) and goes on with the same turn.
 *
 * <p>State, under {@code <runtime>/haipro/}: {@code engine.json} {@code {"version":1,"engine":"agy|t3",
 * "autoStart":bool,"includeMainThread":bool,"updatedAt":…,"t3":{"provider":…,"model":…}}} and
 * {@code t3-threads.json} {@code {"version":1,"threads":{"<taku uuid>":{"t3ThreadId":"…","createdAt":…,
 * "removed"?:"archive|delete","contextDigest"?:…}},"mirrors":{"<main chat uuid>":{"t3ThreadId":"…",
 * "createdAt":…,"t3Turns":["<turn id>",…],"contextDigest"?:…}}}}, both owner-only (0600) through
 * {@link HaiproStateFile}. Identifiers and digests only, never prompts or replies.
 *
 * <p>Fail-safe default. Without this manager (HaiPro not installed, state unreadable) every question here
 * answers "agy, owns nothing", so the default path is exactly the one before this class existed.
 */
final class T3EngineManager {
    static final int VERSION = 1;
    static final String AGY = "agy", T3 = "t3";
    static final Set<String> ACTIONS = Set.of("engine/status", "engine/set");
    private static final Set<String> SET_FIELDS = Set.of("engine", "autoStart", "provider", "model", "includeMainThread");
    /** At most one self-healing start per this window, however many turns find the server gone. */
    static final long HEAL_DEBOUNCE_MS = 30_000;
    /** Turn ids a mirror remembers as T3's; older ones have long left any recap or handback window. */
    static final int MIRROR_TURNS = 64;
    /** Recaps and handbacks: at most this many turns, each message clipped, the whole block bounded. */
    static final int RECAP_TURNS = 8, RECAP_MESSAGE = 1_200, RECAP_BUDGET = 12_000;
    static final String TOOLS_NOTE = "HaiPro Local MCP tools (haipro_*) reach this phone: screens, memory and cards, daily, "
            + "boards, goals, sessions, delegation, artifacts and status. Use them instead of guessing about the owner's phone or data.";
    static final String ARTIFACT_NOTE = "Reply style & Artifacts: keep chat replies concise and conclusion-first (key takeaway + next step). "
            + "For any long report, plan, multi-project inventory, code analysis, comparison table or detailed list, write it as a .md document "
            + "and publish it via `artifacts/publish` (with title and one-line summary) instead of dumping long walls of text into the narrow chat bubble.";

    private static volatile T3EngineManager shared;

    private final HaiproStateFile settingsFile, threadsFile;
    private final LongSupplier clock;
    final T3EngineBackend backend;
    /** Guarded by this. Never mutated once published. */
    private volatile JSONObject settings, threads;
    private volatile JSONObject lastHealth;
    /** The main single chat's id (HaiproControl's ambient record on the device); null when unknown. */
    volatile Supplier<String> mainThread = () -> null;
    /** The owner's personal block ({@link HaiproControl#personalContextShared}); null when there is none. */
    volatile Supplier<JSONObject> personalContext = () -> null;
    /** The identity block of the project whose own conversation a thread is ({@link HaiproControl#projectContextShared}); null for any other. */
    volatile java.util.function.Function<String, JSONObject> projectContext = thread -> null;
    private final Object healLock = new Object();
    /** Guarded by healLock. */
    private long lastHealAt = Long.MIN_VALUE / 2;
    private boolean lastHealOk;
    private int healAttempts;
    private String lastHealError = "";

    T3EngineManager(HaiproStateFile settingsFile, HaiproStateFile threadsFile, T3EngineBackend backend, LongSupplier clock) throws Exception {
        this.settingsFile = settingsFile;
        this.threadsFile = threadsFile;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        JSONObject loaded = settingsFile.load();
        this.settings = loaded == null ? defaults() : loaded;
        JSONObject owned = threadsFile.load();
        this.threads = owned == null ? new JSONObject().put("version", VERSION).put("threads", new JSONObject()) : owned;
        if (this.threads.optJSONObject("threads") == null) this.threads.put("threads", new JSONObject());
        if (this.threads.optJSONObject("mirrors") == null) this.threads.put("mirrors", new JSONObject());
        this.backend = backend != null ? backend : new T3EngineBackend(T3EngineBackend.Config.from(this.settings.optJSONObject("t3")));
        applyModel(this.settings);
    }

    /** The recorded provider and model, onto the backend (absent = the built-in defaults). */
    private void applyModel(JSONObject from) {
        JSONObject t3 = from.optJSONObject("t3");
        if (t3 == null) return;
        if (t3.has("provider")) backend.config.provider = t3.optString("provider");
        if (t3.has("model")) backend.config.model = t3.optString("model");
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
        /** The turns T3 ran on [thread] that the other engine has not seen ({@link #handback}); null when none. */
        default JSONObject handback(String thread) { return null; }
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

    /**
     * For {@link HarnessContext}: what T3 said on [thread] while it answered there, for the engine that runs the
     * conversation now. Null without a chat side, for every conversation T3 never mirrored, and on any failure.
     */
    static JSONObject chatHandback(String thread) {
        Chat c = chat;
        if (c == null || thread == null || thread.isEmpty()) return null;
        try { return c.handback(thread); }
        catch (RuntimeException unreadable) { return null; }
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

    /** True when the main single chat follows the switch to {@code t3} (the default). */
    boolean includeMainThread() { return settings.optBoolean("includeMainThread", true); }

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
        String main = mainThreadId();
        JSONObject mainChat = new JSONObject().put("threadId", main.isEmpty() ? JSONObject.NULL : main)
                .put("routed", !main.isEmpty() && mirrors(main)).put("t3ThreadId", main.isEmpty() ? "" : t3Thread(main));
        JSONObject heal;
        synchronized (healLock) {
            heal = new JSONObject().put("attempts", healAttempts).put("lastAt", healAttempts == 0 ? 0 : lastHealAt).put("ok", lastHealOk);
            if (!lastHealError.isEmpty()) heal.put("error", lastHealError);
        }
        return new JSONObject().put("engine", engine()).put("default", AGY).put("autoStart", settings.optBoolean("autoStart"))
                .put("includeMainThread", includeMainThread()).put("mainChat", mainChat)
                .put("updatedAt", settings.optLong("updatedAt")).put("options", options)
                .put("t3", new JSONObject(health.toString()).put("runtime", T3EngineBackend.RUNTIME).put("conversations", owned)
                        .put("provider", backend.config.provider).put("model", backend.config.model).put("selfHeal", heal));
    }

    /**
     * {@code engine/set {engine?, autoStart?, includeMainThread?, provider?, model?}}. To {@code t3}: the server
     * must answer (or start, with autoStart) before anything is written, else {@code T3_ENGINE_UNREACHABLE} and
     * nothing changes. To {@code agy}: recorded at once, T3 is not called. Without {@code engine} the active
     * engine stays and only the other fields change (no T3 call). {@code provider} and {@code model} are what new
     * T3 threads start with ({@code ""} = the project's default); a provider needs a model.
     */
    synchronized JSONObject set(JSONObject spec) throws Exception {
        boolean other = spec.has("autoStart") || spec.has("includeMainThread") || spec.has("provider") || spec.has("model");
        Object raw = spec.has("engine") || !other ? spec.opt("engine") : engine();
        if (!(raw instanceof String) || !(AGY.equals(raw) || T3.equals(raw))) throw new IllegalArgumentException("ENGINE_INVALID");
        boolean autoStart = settings.optBoolean("autoStart");
        if (spec.has("autoStart")) {
            if (!(spec.opt("autoStart") instanceof Boolean)) throw new IllegalArgumentException("ENGINE_AUTOSTART_INVALID");
            autoStart = spec.getBoolean("autoStart");
        }
        boolean includeMain = includeMainThread();
        if (spec.has("includeMainThread")) {
            if (!(spec.opt("includeMainThread") instanceof Boolean)) throw new IllegalArgumentException("ENGINE_MAIN_THREAD_INVALID");
            includeMain = spec.getBoolean("includeMainThread");
        }
        String provider = backend.config.provider, model = backend.config.model;
        if (spec.has("provider")) provider = modelField(spec.opt("provider"), "ENGINE_PROVIDER_INVALID");
        if (spec.has("model")) model = modelField(spec.opt("model"), "ENGINE_MODEL_INVALID");
        if (!provider.isEmpty() && model.isEmpty()) throw new IllegalArgumentException("ENGINE_MODEL_REQUIRED");
        String engine = (String) raw;
        boolean switching = spec.has("engine") || !other;
        if (T3.equals(engine) && switching) {
            JSONObject health = backend.health();
            if (!health.optBoolean("installed")) throw new IllegalStateException("T3_ENGINE_NOT_INSTALLED");
            if (!health.optBoolean("running") && autoStart) {
                try { backend.start(); } catch (IOException failed) { /* reported by the health check below */ }
                health = backend.health();
            }
            lastHealth = health;
            if (!health.optBoolean("running")) throw new IllegalStateException("T3_ENGINE_UNREACHABLE");
        }
        JSONObject next = new JSONObject(settings.toString()).put("engine", engine).put("autoStart", autoStart)
                .put("includeMainThread", includeMain).put("updatedAt", clock.getAsLong());
        JSONObject t3 = next.optJSONObject("t3") == null ? new JSONObject() : next.getJSONObject("t3");
        next.put("t3", t3.put("provider", provider).put("model", model));
        settingsFile.save(next);
        settings = next;
        backend.config.provider = provider;
        backend.config.model = model;
        return status(false).put("changed", true);
    }

    private static String modelField(Object value, String code) {
        if (!(value instanceof String)) throw new IllegalArgumentException(code);
        String text = ((String) value).trim();
        if (text.isEmpty()) return "";
        if (!T3EngineBackend.SLUG.matcher(text).matches() || text.length() > 128) throw new IllegalArgumentException(code);
        return text;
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

    /** The T3 thread bound to [thread] (a T3-owned conversation or a mirrored main chat); empty until its first turn created one. */
    String t3Thread(String thread) {
        JSONObject entry = entry(threads, thread);
        return entry == null ? "" : entry.optString("t3ThreadId");
    }

    /** [thread]'s live record: its T3-owned entry, else its mirror entry; null when it has neither. */
    private static JSONObject entry(JSONObject state, String thread) {
        JSONObject all = state.optJSONObject("threads");
        JSONObject owned = all == null ? null : all.optJSONObject(thread);
        if (owned != null && owned.optString("removed").isEmpty()) return owned;
        JSONObject mirrors = state.optJSONObject("mirrors");
        return mirrors == null ? null : mirrors.optJSONObject(thread);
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

    // ---- the main single chat (Phase 2C) --------------------------------------------------------

    private String mainThreadId() {
        try {
            String id = mainThread.get();
            return id == null ? "" : id;
        } catch (RuntimeException unknown) {
            return "";
        }
    }

    /**
     * True when [thread] is the main single chat and its turns go to T3 now: the switch is {@code t3},
     * {@code includeMainThread} is on, and the conversation is not one T3 created (those are {@link #owns}).
     * Calls nothing outside this process: the routing points ask it for every queued chat turn.
     */
    boolean mirrors(String thread) {
        return validThread(thread) && T3.equals(engine()) && includeMainThread() && !owns(thread) && thread.equals(mainThreadId());
    }

    /** True when a chat turn of [thread] runs on the T3 Engine: a T3-owned conversation or the mirrored main chat. */
    boolean routes(String thread) { return owns(thread) || mirrors(thread); }

    /** Static form for the routing points: false without a manager. */
    static boolean routedToT3(String thread) {
        T3EngineManager value = shared;
        return value != null && value.routes(thread);
    }

    /** The turn ids T3 ran on mirrored [thread], oldest first. */
    Set<String> mirrorTurns(String thread) {
        Set<String> out = new HashSet<>();
        JSONObject mirrors = threads.optJSONObject("mirrors");
        JSONObject entry = mirrors == null ? null : mirrors.optJSONObject(thread);
        JSONArray turns = entry == null ? null : entry.optJSONArray("t3Turns");
        if (turns != null) for (int i = 0; i < turns.length(); i++) out.add(turns.optString(i));
        return out;
    }

    /** Records [turnId] as a T3 turn of mirrored [thread], creating the mirror record on its first turn. */
    synchronized void recordMirrorTurn(String thread, String turnId) throws Exception {
        if (!validThread(thread)) throw new IOException("INVALID_THREAD_ID");
        JSONObject next = new JSONObject(threads.toString());
        JSONObject mirrors = next.getJSONObject("mirrors");
        long now = clock.getAsLong();
        JSONObject entry = mirrors.optJSONObject(thread);
        if (entry == null) mirrors.put(thread, entry = new JSONObject().put("t3ThreadId", "").put("createdAt", now).put("t3Turns", new JSONArray()));
        JSONArray turns = entry.optJSONArray("t3Turns") == null ? new JSONArray() : entry.getJSONArray("t3Turns");
        turns.put(turnId);
        while (turns.length() > MIRROR_TURNS) turns.remove(0);
        entry.put("t3Turns", turns).put("updatedAt", now);
        threadsFile.save(next);
        threads = next;
    }

    /** Binds mirrored [thread] to the T3 thread its first turn created; a bound mirror is never rebound unless unbound. */
    synchronized void bindMirror(String thread, String t3Thread) throws Exception {
        T3EngineBackend.thread(t3Thread);
        JSONObject next = new JSONObject(threads.toString());
        JSONObject entry = next.getJSONObject("mirrors").optJSONObject(thread);
        if (entry == null) throw new IOException("THREAD_NOT_T3");
        String bound = entry.optString("t3ThreadId");
        if (bound.equals(t3Thread)) return;
        if (!bound.isEmpty()) throw new IOException("THREAD_ALREADY_BOUND");
        entry.put("t3ThreadId", t3Thread).put("updatedAt", clock.getAsLong());
        threadsFile.save(next);
        threads = next;
    }

    /** Forgets the T3 thread of mirrored [thread] (it is gone in T3): the next turn starts a new one with the full recap. */
    synchronized void unbindMirror(String thread) throws Exception {
        JSONObject next = new JSONObject(threads.toString());
        JSONObject entry = next.getJSONObject("mirrors").optJSONObject(thread);
        if (entry == null) return;
        entry.put("t3ThreadId", "").put("t3Turns", new JSONArray()).remove("contextDigest");
        entry.put("updatedAt", clock.getAsLong());
        threadsFile.save(next);
        threads = next;
    }

    /** Records that [thread]'s T3 thread has the personal block with [digest]. */
    synchronized void noteContext(String thread, String digest) throws Exception {
        JSONObject next = new JSONObject(threads.toString());
        JSONObject entry = entry(next, thread);
        if (entry == null || digest.equals(entry.optString("contextDigest"))) return;
        entry.put("contextDigest", digest);
        threadsFile.save(next);
        threads = next;
    }

    private String contextDigest(String thread) {
        JSONObject entry = entry(threads, thread);
        return entry == null ? "" : entry.optString("contextDigest");
    }

    /**
     * One chat turn of [thread] on T3, from the message to the settled outcome: the T3 thread is created (and
     * bound) by the first turn and reused after; the message carries the owner's personal block when T3 has not
     * seen this version of it, and, for the mirrored main chat, the turns the other engine ran since T3 last
     * answered ([viewTurns]: the conversation's projected turns, [turnId]: this turn, not among them yet or
     * still in progress). A server found gone before the message was delivered is started once ({@link #heal})
     * and the turn goes on; a mirror whose T3 thread was deleted starts a new one.
     */
    T3EngineBackend.Outcome runTurn(String thread, String turnId, String prompt, JSONArray viewTurns,
                                    T3EngineBackend.Listener listener, BooleanSupplier cancelled) throws Exception {
        return runTurn(thread, turnId, prompt, viewTurns, null, null, null, listener, cancelled);
    }

    T3EngineBackend.Outcome runTurn(String thread, String turnId, String prompt, JSONArray viewTurns,
                                    JSONObject proactiveEvents, JSONObject glassesContext,
                                    T3EngineBackend.Listener listener, BooleanSupplier cancelled) throws Exception {
        return runTurn(thread, turnId, prompt, viewTurns, proactiveEvents, glassesContext, null, listener, cancelled);
    }

    T3EngineBackend.Outcome runTurn(String thread, String turnId, String prompt, JSONArray viewTurns,
                                    JSONObject proactiveEvents, JSONObject glassesContext, JSONObject recentGlassesCalls,
                                    T3EngineBackend.Listener listener, BooleanSupplier cancelled) throws Exception {
        boolean mirror = !owns(thread);
        if (mirror) recordMirrorTurn(thread, turnId);
        boolean healed = false, rebound = false;
        while (true) {
            JSONObject personal = personalBlock();
            // The main chat is mirrored, never a project's conversation: it carries no project identity.
            JSONObject project = mirror ? null : projectBlock(thread);
            String digest = contextDigestOf(personal, project);
            boolean withContext = !digest.isEmpty() && !digest.equals(contextDigest(thread));
            String recap = mirror ? recap(viewTurns, mirrorTurns(thread), turnId, t3Thread(thread).isEmpty()) : "";
            String message = compose(withContext ? personal : null, withContext ? project : null, recap, prompt);
            if (recentGlassesCalls != null) {
                message = "<haipro_recent_glasses_calls>\n" + recentGlassesCalls.toString() + "\n</haipro_recent_glasses_calls>\n\n" + message;
            }
            if (glassesContext != null) {
                message = "<haipro_glasses_context>\n" + glassesContext.toString() + "\n</haipro_glasses_context>\n\n" + message;
            }
            if (proactiveEvents != null) {
                message = "<haipro_proactive_events>\n" + proactiveEvents.toString() + "\n</haipro_proactive_events>\n\n" + message;
            }
            boolean[] sent = {false};
            T3EngineBackend.Listener wrapped = new T3EngineBackend.Listener() {
                @Override public void bound(String t3Thread) throws Exception {
                    if (mirror) bindMirror(thread, t3Thread); else bind(thread, t3Thread);
                    listener.bound(t3Thread);
                }
                @Override public void sent() throws Exception {
                    sent[0] = true;
                    if (withContext) noteContext(thread, digest);
                    if (proactiveEvents != null) {
                        ProactiveEvents.surfacedShared(thread, proactiveEvents, turnId);
                    }
                    listener.sent();
                }
                @Override public void status(String status) throws Exception { listener.status(status); }
                @Override public void reply(String delta, String full, boolean replace) throws Exception { listener.reply(delta, full, replace); }
            };
            try {
                return backend.run(t3Thread(thread), titleOf(prompt), message, wrapped, cancelled);
            } catch (IOException failure) {
                String code = T3EngineBackend.code(failure);
                if (!sent[0] && !healed && "T3_ENGINE_UNAVAILABLE".equals(code)) {
                    healed = true;
                    if (heal()) continue;
                } else if (!sent[0] && !rebound && mirror && "T3_ENGINE_THREAD_NOT_FOUND".equals(code)) {
                    rebound = true;
                    unbindMirror(thread);
                    recordMirrorTurn(thread, turnId);
                    continue;
                } else if (sent[0] && "T3_ENGINE_UNAVAILABLE".equals(code)) {
                    // Delivered, then the server went away: this turn's run is lost, the next one finds it up again.
                    heal();
                }
                throw failure;
            }
        }
    }

    /** The first line of [prompt], clipped, as a new T3 thread's title. */
    static String titleOf(String prompt) {
        String line = prompt == null ? "" : prompt.trim().split("\n", 2)[0].replaceAll("[\\p{Cntrl}]", " ").trim();
        while (line.startsWith("-")) line = line.substring(1).trim();
        return line.length() > 80 ? line.substring(0, 80).trim() : line;
    }

    private JSONObject personalBlock() {
        try { return personalContext.get(); }
        catch (RuntimeException unavailable) { return null; }
    }

    private JSONObject projectBlock(String thread) {
        try { return projectContext.apply(thread); }
        catch (RuntimeException unavailable) { return null; }
    }

    /**
     * What a T3 thread has seen: the personal block's digest as before when there is no project (so existing threads
     * are not sent it again), else one over both, so a change to either (a filled-in directory) is sent once.
     */
    static String contextDigestOf(JSONObject personal, JSONObject project) {
        if (project == null) return personal == null ? "" : digest(personal.toString());
        return digest((personal == null ? "" : personal.toString()) + "\u0000project\u0000" + project);
    }

    static String digest(String text) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < 12; i++) out.append(String.format("%02x", hash[i] & 0xff));
            return out.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            return Integer.toHexString(text.hashCode());
        }
    }

    /**
     * The message T3 receives: the prompt alone when there is nothing to add, else the personal block and the
     * recap as tagged reference sections ahead of the owner's message.
     */
    static String compose(JSONObject personal, String recap, String prompt) { return compose(personal, null, recap, prompt); }

    /** As {@link #compose(JSONObject, String, String)}, with the project identity block ([project]) after the personal one. */
    static String compose(JSONObject personal, JSONObject project, String recap, String prompt) {
        if (personal == null && project == null && (recap == null || recap.isEmpty())) return prompt;
        StringBuilder out = new StringBuilder();
        if (personal != null) {
            out.append("<haipro_personal_context>\n").append(personal.optString("note")).append("\n\n")
                    .append(personal.optString("text")).append("\n\n").append(TOOLS_NOTE).append("\n\n").append(ARTIFACT_NOTE)
                    .append("\n</haipro_personal_context>\n\n");
        }
        if (project != null) {
            out.append("<haipro_project_context>\n").append(ProjectSupervisorStore.contextText(project));
            if (personal == null) out.append("\n\n").append(ARTIFACT_NOTE);
            out.append("\n</haipro_project_context>\n\n");
        }
        if (recap != null && !recap.isEmpty()) {
            out.append("<haipro_recent_conversation note=\"Earlier turns of this same conversation that you did not answer "
                    + "(another engine did). Reference only; continue from them.\">\n").append(recap).append("\n</haipro_recent_conversation>\n\n");
        }
        return out.append("<owner_message>\n").append(prompt).append("\n</owner_message>").toString();
    }

    /**
     * The other engine's turns T3 has not seen: the settled turns after T3's last one that are not T3's. For a
     * T3 thread not created yet ([fresh]) with no T3 turn before, that is the conversation's recent history.
     * At most {@link #RECAP_TURNS} turns, newest kept.
     */
    static String recap(JSONArray turns, Set<String> t3Turns, String currentTurn, boolean fresh) {
        if (turns == null) return "";
        int last = -1;
        for (int i = 0; i < turns.length(); i++) {
            JSONObject turn = turns.optJSONObject(i);
            if (turn != null && t3Turns.contains(turn.optString("id")) && !turn.optString("id").equals(currentTurn)) last = i;
        }
        if (last < 0 && !fresh && t3Turns.size() > 1) last = turns.length(); // T3's turns were trimmed from the view: nothing known to recap
        List<JSONObject> picked = new ArrayList<>();
        for (int i = last + 1; i < turns.length(); i++) {
            JSONObject turn = turns.optJSONObject(i);
            if (turn == null || settledOut(turn, currentTurn) || t3Turns.contains(turn.optString("id"))) continue;
            picked.add(turn);
        }
        return transcript(picked);
    }

    /**
     * {@code engineHandback} for the engine that runs mirrored [thread] now: T3's settled turns after the last
     * turn that engine ran. Null while T3 still runs the conversation, for conversations never mirrored, and
     * once the other engine has answered after them.
     */
    JSONObject handback(String thread, JSONArray turns) throws Exception {
        if (turns == null || routes(thread)) return null;
        Set<String> t3Turns = mirrorTurns(thread);
        if (t3Turns.isEmpty()) return null;
        int last = -1;
        for (int i = 0; i < turns.length(); i++) {
            JSONObject turn = turns.optJSONObject(i);
            if (turn != null && !t3Turns.contains(turn.optString("id")) && !settledOut(turn, "")) last = i;
        }
        List<JSONObject> picked = new ArrayList<>();
        for (int i = last + 1; i < turns.length(); i++) {
            JSONObject turn = turns.optJSONObject(i);
            if (turn != null && t3Turns.contains(turn.optString("id")) && !settledOut(turn, "")) picked.add(turn);
        }
        String text = transcript(picked);
        return text.isEmpty() ? null : new JSONObject().put("engine", "Local T3 Engine")
                .put("note", "While the owner had switched this conversation to the phone's local T3 Engine, these turns happened there. "
                        + "They are part of this conversation: continue from them.").put("text", text);
    }

    /** A turn that is still running (or is [currentTurn]) is not history yet. */
    private static boolean settledOut(JSONObject turn, String currentTurn) {
        return "inProgress".equals(turn.optString("status")) || turn.optString("id").equals(currentTurn);
    }

    /** "Owner: …" / "Assistant: …" lines of [turns], newest kept within the bounds. */
    static String transcript(List<JSONObject> turns) {
        List<String> blocks = new ArrayList<>();
        int used = 0;
        for (int i = turns.size() - 1; i >= 0 && blocks.size() < RECAP_TURNS; i--) {
            StringBuilder block = new StringBuilder();
            JSONArray items = turns.get(i).optJSONArray("items");
            if (items != null) for (int k = 0; k < items.length(); k++) {
                JSONObject item = items.optJSONObject(k);
                if (item == null) continue;
                String text = "";
                String who = "";
                if ("userMessage".equals(item.optString("type"))) {
                    who = "Owner";
                    JSONArray content = item.optJSONArray("content");
                    StringBuilder joined = new StringBuilder();
                    if (content != null) for (int c = 0; c < content.length(); c++) {
                        JSONObject part = content.optJSONObject(c);
                        if (part != null && "text".equals(part.optString("type"))) joined.append(joined.length() > 0 ? "\n" : "").append(part.optString("text"));
                    }
                    text = joined.toString();
                } else if ("agentMessage".equals(item.optString("type"))) {
                    who = "Assistant";
                    text = item.optString("text");
                }
                text = text.trim();
                if (text.isEmpty()) continue;
                if (text.length() > RECAP_MESSAGE) text = text.substring(0, RECAP_MESSAGE) + " …";
                if (block.length() > 0) block.append('\n');
                block.append(who).append(": ").append(text);
            }
            if (block.length() == 0) continue;
            if (used + block.length() > RECAP_BUDGET) break;
            used += block.length() + 2;
            blocks.add(0, block.toString());
        }
        return String.join("\n\n", blocks);
    }

    // ---- self-healing ---------------------------------------------------------------------------

    /**
     * Starts the local server once while the switch is {@code t3}, then reports whether it answers. Debounced:
     * within {@link #HEAL_DEBOUNCE_MS} of the last attempt the result of that attempt is returned without
     * another start, so a burst of failing turns causes one start, not a storm.
     */
    boolean heal() {
        if (!T3.equals(engine())) return false;
        synchronized (healLock) {
            long now = clock.getAsLong();
            if (now - lastHealAt < HEAL_DEBOUNCE_MS) return lastHealOk;
            lastHealAt = now;
            healAttempts++;
            lastHealError = "";
            try { backend.start(); }
            catch (IOException failed) { lastHealError = T3EngineBackend.code(failed); }
            try {
                JSONObject health = backend.health();
                lastHealth = health;
                lastHealOk = health.optBoolean("running");
                if (!lastHealOk && lastHealError.isEmpty()) lastHealError = health.optString("error", "T3_ENGINE_UNAVAILABLE");
            } catch (Exception unreadable) {
                lastHealOk = false;
            }
            if (!lastHealOk) System.err.println("t3 engine self-heal failed: " + lastHealError);
            return lastHealOk;
        }
    }

    /** At Broker start: with the switch at {@code t3}, a server that is installed but not running is started. */
    boolean warmUp() {
        if (!T3.equals(engine())) return false;
        try {
            JSONObject health = backend.health();
            lastHealth = health;
            if (health.optBoolean("running")) return true;
            if (!health.optBoolean("installed")) return false;
        } catch (Exception unreadable) {
            return false;
        }
        return heal();
    }

    /** {@link #warmUp} on a daemon thread: never delays the Broker's start or touches agy. */
    static Thread warmUpInBackground() {
        T3EngineManager value = shared;
        if (value == null || !T3.equals(value.engine())) return null;
        Thread worker = new Thread(() -> {
            try { if (value.warmUp()) System.err.println("t3 engine ready at broker start"); }
            catch (RuntimeException failure) { System.err.println("t3 engine warm-up: " + failure.getClass().getSimpleName()); }
        }, "t3-engine-warmup");
        worker.setDaemon(true);
        worker.start();
        return worker;
    }
}
