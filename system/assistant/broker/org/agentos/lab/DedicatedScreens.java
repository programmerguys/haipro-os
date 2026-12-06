package org.agentos.lab;

import org.json.*;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Dedicated screens: every session that uses the phone gets a background screen of its own, and
 * holds the Apps it uses, one holder per App. The only door: phone tools, Codex events and UI
 * requests all come through here. The ledger (one entry per screen) and the waiting room live in
 * memory only.
 */
final class DedicatedScreens implements PhoneExecutionScreens.Ledger {
    private final java.util.concurrent.locks.ReentrantLock stateLock = new java.util.concurrent.locks.ReentrantLock();
    private final java.util.concurrent.locks.Condition changed = stateLock.newCondition();
    CleanupWork.Held lock() { return CleanupWork.lock(stateLock); }
    boolean lockHeld() { return stateLock.isHeldByCurrentThread(); }

    static final int MAX_APPS_PER_REQUEST = 5;

    /** Requests that may wait for one App at a time. */
    static final int MAX_WAITING_PER_APP = 3;

    /**
     * From this many QUEUE_FULL refusals in a row, the session is told to give up and tell the
     * user, rather than keep retrying.
     */
    static final int GIVE_UP_AFTER = 5;

    /** The user's own screen (Display.DEFAULT_DISPLAY). */
    static final int MAIN_DISPLAY = 0;

    /**
     * A card keeps the session's Apps this long before they can be handed over, so a quick answer
     * costs no page; an empty screen can be taken only this long after its last App went, so a
     * session that releases one App before requesting the next keeps its screen.
     */
    static final long HOLD_MS = 30_000;

    /**
     * An idle screen is closed after this long: each one keeps a display and a process alive, and a
     * new one starts in about a second.
     */
    static final long IDLE_MS = 2 * 60 * 60 * 1000L;

    /** A failed turn-end close retains its resources and retries on a worker after this delay. */
    static final long CLEANUP_RETRY_MS = 30_000;

    /** emptySince until the session first lets its last App go. */
    private static final long NEVER = Long.MAX_VALUE;
    static final String SURF_PACKAGE = "org.taku.surf";

    private final PhoneExecutionScreens.Host host;
    private final PhoneTasks tasks;
    private final Clock clock;
    private final PhoneSubAgents.Rpc codex;

    /**
     * Which runtime owns a session. Only a Codex session has a Codex spawn tree to read; a direct
     * agy conversation is its own whole family. Asking Codex about an agy session is not merely
     * wasted: it starts the Codex app-server (NativeBridge.askCodex), which on an agy-only phone
     * fails ("Cannot establish runtime process owner") and fails the agy session's request_apps.
     * Unreadable ownership throws, failing the call rather than guessing a runtime.
     */
    interface Owners {
        boolean codex(String session) throws IOException;
    }

    private final Owners owners;

    interface AppRelease {
        void release(String allocationId, int userId, long controlRevision, Collection<String> packages) throws Exception;
    }
    private AppRelease appRelease;
    void appRelease(AppRelease release) { appRelease = release; }

    /** The system language ("zh", "en", ...), for the waitReason sentences. */
    private final Supplier<String> systemLanguage;

    /**
     * Where failures nobody waits for are written: Android's log on the device (the broker's own
     * output goes nowhere), standard error in host tests.
     */
    private final Consumer<String> warn;

    /** Cards the user has not answered yet, by session. */
    private final Map<String, Question> questions = new HashMap<>();

    private final List<DedicatedScreen> ledger = new ArrayList<>();

    /**
     * The waiting room: requests not granted yet, in arrival order, at most one per session. Only
     * grantReady hands Apps out.
     */
    private final List<Ticket> waiting = new ArrayList<>();

    /** Main sessions looked up so far, by session: who spawned a session never changes. */
    private final Map<String, String> mainSessions = new HashMap<>();

    /** Immutable spawn ancestry, recorded before allocation so deletion cannot erase it. */
    private final Map<String, List<String>> sessionFamilies = new ConcurrentHashMap<>();
    private final Map<String, Long> cacheTimes = new LinkedHashMap<>();
    private final Map<String, Integer> cacheRequests = new HashMap<>();
    private static final long CACHE_CHECK_MS = 60 * 60 * 1000L, CACHE_DAY_MS = 24 * CACHE_CHECK_MS;
    private volatile java.util.function.Predicate<String> removalFence = session -> false;
    private final Set<String> endingSessions = ConcurrentHashMap.newKeySet();

    /** Native turns can start before they acquire an allocation. */
    private final Map<String, String> activeTurns = new HashMap<>();

    /** For a closed sub-agent: its parent, and what the parent is told when it wakes it. */
    record ParentNote(String parent, String text) {}

    record RevokedScreen(
            String thread, String key, String generation, int userId,
            String taskTitle, List<String> packages, boolean userControlled) {}

    /**
     * Sub-agents whose screen the user closed; every turn they start is refused. Cleared when their
     * main session is archived or deleted.
     */
    private final Map<String, ParentNote> closedSubAgents = new HashMap<>();

    /** QUEUE_FULL refusals in a row, per session; cleared once it gets in line or its turn ends. */
    private final Map<String, Integer> refusals = new HashMap<>();

    /** New screens being started outside the table lock; they count toward the limit. */
    private int opening;

    /**
     * How many times Codex has gone away. A new screen started before the latest time closes once
     * it is up: the session that asked for it is gone.
     */
    private int codexRestarts;

    /** How long a screen stays idle before it is closed; scripts shorten it. */
    private volatile long idleMs = IDLE_MS;

    /** What a screen tool does on the session's execution display. */
    enum Use {
        LOOK,
        LOOK_HELD,
        READ_LINK,
        PRESENT,
        ACT,
        ACT_HELD,
        OPEN,
        OPEN_LINK;

        boolean opensApp() {
            return this == OPEN || this == OPEN_LINK;
        }

        boolean requiresNamedApp() {
            return opensApp() || this == ACT_HELD || this == LOOK_HELD || this == READ_LINK;
        }
    }

    private enum CompletionDisposition {
        RELEASE, RETURN_PENDING, RETURNED, OPEN_ONLY, READ_ONLY, READY
    }

    /** What happened to a screen, as far as keeping it after its turn is concerned. */
    private enum Retention {
        /** It went to a session (idle or reclaimed). */
        ALLOCATED,
        /** The user paused it or took it over. */
        PAUSED,
        /** returnAndResume began: the next handback turn keeps the screen. */
        RETURN_BEGUN,
        /** A begun return did not give control back to the Agent (it stayed with the user, paused, or failed). */
        CONTROL_NOT_RETURNED,
        /** The broker queued a turn for its session. */
        QUEUED,
        /** An ordinary turn started. */
        TURN_STARTED,
        /** The turn a returnAndResume admitted started. */
        HANDBACK_STARTED,
        /** The Agent tapped, swiped, typed or opened something on it. */
        AGENT_ACTED,
        /** More Apps were granted to it. */
        APPS_GRANTED,
        /** The Agent opened an App and did nothing else (so far). */
        APP_OPENED,
        /** hand_over_screen: the user must finish something on it. */
        HANDED_TO_USER,
        /** Apps on it were released. */
        APPS_RELEASED,
        /** Its Apps were handed to another session that asked for them. */
        APPS_HANDED_AWAY,
        /** The user launched an App on it themselves (Open With BScreen). */
        USER_LAUNCHED,
        /** Its turn ended and it is kept. */
        KEPT_AFTER_TURN,
        /** A pending close decision was settled. */
        DECISION_SETTLED,
        /** It is being released. */
        LEAVING
    }

    /**
     * The one place that changes whether a screen is kept after its turn: {@code completion},
     * {@code heldForUser} and a pending {@code closeDecision} (code review: these were set ad hoc in
     * about 13 places, which let a failed handback's RETURN_PENDING leak into an unrelated turn).
     * Hold the ledger lock.
     */
    private static void transition(DedicatedScreen screen, Retention event) {
        switch (event) {
            case ALLOCATED, PAUSED, APPS_HANDED_AWAY, LEAVING -> {
                clearPresentation(screen);
                screen.completion = CompletionDisposition.RELEASE;
                screen.heldForUser = false;
                screen.closeDecision = null;
                screen.handbackGranted = false;
                if (event != Retention.PAUSED) screen.requestTurn = "";
            }
            case RETURN_BEGUN -> screen.completion = CompletionDisposition.RETURN_PENDING;
            case CONTROL_NOT_RETURNED -> {
                screen.handbackGranted = false;
                if (screen.completion == CompletionDisposition.RETURN_PENDING)
                    screen.completion = CompletionDisposition.RELEASE;
            }
            case QUEUED, DECISION_SETTLED -> screen.closeDecision = null;
            case TURN_STARTED, HANDBACK_STARTED -> {
                screen.presentationReady = false;
                screen.closeDecision = null;
                screen.heldForUser = false;
                screen.handbackGranted = false;
                screen.completion = switch (screen.completion) {
                    // Only the turn the return admitted is a handback; any other turn is ordinary.
                    case RETURN_PENDING -> event == Retention.HANDBACK_STARTED
                            ? CompletionDisposition.RETURNED : CompletionDisposition.RELEASE;
                    case READY -> screen.apps.isEmpty() || screen.presentationOnly
                            ? CompletionDisposition.RELEASE : CompletionDisposition.READ_ONLY;
                    default -> CompletionDisposition.RELEASE;
                };
            }
            case AGENT_ACTED -> {
                screen.closeDecision = null;
                screen.heldForUser = false;
                // RETURNED stays: a resumed turn acts on the screen the user gave back, and keeps it.
                if (screen.completion == CompletionDisposition.OPEN_ONLY || screen.completion == CompletionDisposition.READ_ONLY)
                    screen.completion = CompletionDisposition.RELEASE;
            }
            case APPS_GRANTED -> {
                screen.closeDecision = null;
                if (screen.completion == CompletionDisposition.READ_ONLY)
                    screen.completion = CompletionDisposition.RELEASE;
            }
            case APP_OPENED -> {
                if (screen.completion != CompletionDisposition.RETURNED)
                    screen.completion = CompletionDisposition.OPEN_ONLY;
            }
            case HANDED_TO_USER -> {
                screen.heldForUser = true;
                screen.closeDecision = null;
                screen.completion = CompletionDisposition.OPEN_ONLY;
            }
            case APPS_RELEASED -> {
                screen.closeDecision = null;
                screen.heldForUser = false;
                if (screen.completion != CompletionDisposition.READY)
                    screen.completion = CompletionDisposition.RELEASE;
            }
            case USER_LAUNCHED, KEPT_AFTER_TURN -> screen.completion = CompletionDisposition.READY;
        }
    }

    /** The other write to this state: a Jev close decision is now pending for the kept screen. */
    private static Object awaitDecision(DedicatedScreen screen) {
        Object token = new Object();
        screen.closeDecision = token;
        return token;
    }

    /**
     * One dedicated screen in the ledger: which session uses it, what it holds, who controls it.
     */
    private static final class DedicatedScreen implements PhoneExecutionScreens.Lease {
        final String key, generation;
        final int display, userId;

        /**
         * Held while a tool works on the screen; a release waits for it, so a task is never removed
         * in the middle of a step.
         */
        final ReentrantLock input = new ReentrantLock();

        /** The session using the screen; null while idle. */
        String session;

        /** One allocation to a session, even when its next turn reuses this physical screen. */
        Object occupancy;

        /** A close invalidates the allocation before interrupting its turn; restore on failure. */
        Object closingOccupancy;

        /**
         * The session's turn ended; its tasks are being removed. Neither the screen nor its Apps
         * are handed out yet.
         */
        volatile boolean releasing;

        /** Persists the ownership evidence independently of the invalidated ticket marker. */
        String allocationId = "";

        String turnId = "";
        CompletionDisposition completion = CompletionDisposition.RELEASE;
        Object closeDecision;
        /**
         * hand_over_screen: the user must act in an App here (log in, a verification code, a
         * payment). Kept after the turn, without the Jev close check, so the conversation shows the
         * screen's card to open and take over (BUG-0006). A later screen action cancels it.
         */
        boolean heldForUser;

        /** Task cleanup and physical close both failed; keep the entry until close confirms. */
        String cleanupError = "";

        final Set<String> apps = new LinkedHashSet<>();

        /**
         * Apps handed over while the session's card waits: held by nobody, and handed out only once
         * the screen's tasks are gone. Android moves an App's task to the screen that opens it, so
         * handing an App out earlier would move this session's page to the next holder.
         */
        final Set<String> handing = new LinkedHashSet<>();

        /** When the session let its last App go (clock time); NEVER until it does. */
        long emptySince = NEVER;

        /** The name the user sees for each App granted on this screen, by package. */
        final Map<String, String> labels = new HashMap<>();

        /** What the session said the screen is doing, from its latest request (shown in the UI). */
        String taskTitle = "";

        /** Held for a whole user control action (take over, pause, give back). */
        final ReentrantLock control = new ReentrantLock();

        /** agent, user (taken over) or paused. */
        String controlOwner = "agent";

        /** Counts every control change; a user's tap or a give-back names the one it saw. */
        volatile long controlRevision;

        /**
         * Counts Surf releases on this allocation. A browser lease names controlRevision plus this
         * count, so releasing Surf fences the leases issued so far without a control change.
         */
        long browserReleases;

        /** A pause has started; its control change is not made yet. */
        boolean stopping;

        /** The pause under way is the user closing the screen: refusals say that instead. */
        boolean closing;

        /**
         * Taken over or paused since the broker last let a turn in. Until then only a turn the
         * broker starts (or lets in, for a sub-agent) runs, and a turn that ends releases nothing:
         * it is the one the takeover stopped, or one refused since.
         */
        boolean resumeRequired;
        /**
         * A sub-agent's screen was given back (resumeGranted): its parent wakes it inside Codex,
         * so no broker ticket carries the handback. The sub-agent's next turn is that resume.
         */
        boolean handbackGranted;
        /**
         * The turn whose request_apps made this allocation, from the tool call itself: a turn whose
         * turn/started was never seen still ends its own allocation (turnEnded), and only that.
         */
        String requestTurn = "";

        long presentationUntil;
        boolean presentationReady;
        boolean presentationOnly;
        int presentationEpoch;

        /** A one-way Agent handoff: the same page is retained until explicit user control. */
        JSONObject review;

        /** Why the last control change failed, for the UI. */
        String lastError = "";

        /**
         * How many times the screen has gone idle. The timer set when it goes idle closes it only
         * if this has not changed, so a screen taken and freed again meanwhile gets its full time.
         */
        int timesIdle;

        DedicatedScreen(String key, String generation, int display, int userId) {
            this.key = key;
            this.generation = generation;
            this.display = display;
            this.userId = userId;
        }

        /** What screen tools act on: the screen's key, generation and display. */
        public PhoneExecutionScreens.Screen screenHandle() {
            return new PhoneExecutionScreens.Screen(key, generation, display, false, "", userId);
        }

        public ReentrantLock controlLock() {
            return control;
        }

        public ReentrantLock inputLock() {
            return input;
        }
    }

    /** A request_apps call not granted yet. */
    private static final class Ticket {
        final String session, taskTitle;

        /** Package to label, in request order. */
        final Map<String, String> apps;

        /** The session's screen; null while a new one is being started. */
        DedicatedScreen screen;

        /** The screen occupancy in which this ticket was granted, never the host generation. */
        Object occupancy;

        String allocationTurn = "";
        boolean granted, withdrawn;
        Exception failure;

        /** codexRestarts when its new screen started. */
        int codexRestarts;

        /** The session runs on Codex: a Codex restart while its screen starts stops that screen. */
        boolean onCodex = true;

        /** Set when the request is sent back: the held Apps a newcomer wants. */
        List<String> wanted;

        Ticket(String session, Map<String, String> apps, String taskTitle) {
            this.session = session;
            this.apps = apps;
            this.taskTitle = taskTitle;
        }
    }

    /** A card (ask_user, confirm_action) waiting for the user. */
    private static final class Question {
        /** text: the card's question or title, for the UI list; returnTo: where the session was. */
        final String text, returnTo;

        /** Its 30 seconds are up: the Apps go once somebody waits for one. */
        boolean due;

        /** The Apps handed over meanwhile; null while none were. */
        List<String> handedOver;

        Question(String text, String returnTo) {
            this.text = text;
            this.returnTo = returnTo;
        }
    }

    /** Time and delayed callbacks. */
    interface Clock {
        long now();

        void after(long ms, Runnable run);
    }

    /** Host fixtures in which every session runs on Codex. */
    DedicatedScreens(
            PhoneExecutionScreens.Host host,
            PhoneTasks tasks,
            Clock clock,
            PhoneSubAgents.Rpc codex,
            Supplier<String> systemLanguage,
            Consumer<String> warn) {
        this(host, tasks, clock, session -> true, codex, systemLanguage, warn);
    }

    /** The broker builds its one instance in DedicatedScreensOnDevice; host tests pass fakes. */
    DedicatedScreens(
            PhoneExecutionScreens.Host host,
            PhoneTasks tasks,
            Clock clock,
            Owners owners,
            PhoneSubAgents.Rpc codex,
            Supplier<String> systemLanguage,
            Consumer<String> warn) {
        this.host = host;
        this.tasks = tasks;
        this.clock = clock;
        this.owners = owners;
        this.codex = codex;
        this.systemLanguage = systemLanguage;
        this.warn = warn;
        clock.after(CACHE_CHECK_MS, this::maintainCaches);
    }

    private void maintainCaches() {
        try { sweepCaches(); }
        finally { clock.after(CACHE_CHECK_MS, this::maintainCaches); }
    }

    /** Both maps belong to one session entry. Bytes are a conservative string/object budget. */
    private long cacheBytes(String session) {
        long bytes = 192L + 2L * session.length();
        String main = mainSessions.get(session);
        if (main != null) bytes += 64L + 2L * main.length();
        for (String ancestor : sessionFamilies.getOrDefault(session, List.of()))
            bytes += 48L + 2L * ancestor.length();
        return bytes;
    }

    private boolean cacheProtected(String session) {
        if (cacheRequests.containsKey(session) || endingSessions.contains(session) || questions.containsKey(session)) return true;
        for (DedicatedScreen screen : ledger) if (session.equals(screen.session)) return true;
        for (Ticket ticket : waiting) if (!ticket.withdrawn && session.equals(ticket.session)) return true;
        if (removalFence.test(session)) return true;
        for (String ancestor : sessionFamilies.getOrDefault(session, List.of()))
            if (removalFence.test(ancestor)) return true;
        return false;
    }

    /** Called with the ledger lock, including when the cache is populated outside admission. */
    private void cached(String session) {
        cacheTimes.putIfAbsent(session, clock.now());
        sweepCaches();
    }

    private void sweepCaches() {
        try (CleanupWork.Held held = lock()) {
            List<String> eligible = new ArrayList<>();
            long bytes = 0, now = clock.now();
            for (String session : cacheTimes.keySet()) if (!cacheProtected(session)) {
                eligible.add(session); bytes += cacheBytes(session);
            }
            eligible.sort(Comparator.comparingLong(cacheTimes::get));
            if (eligible.isEmpty()) return;
            if (eligible.size() < 200 && bytes < 2_000_000 && now - cacheTimes.get(eligible.get(0)) < 7 * CACHE_DAY_MS) return;
            int remaining = eligible.size();
            for (String session : eligible) {
                if (remaining <= 120 && bytes <= 1_200_000 && now - cacheTimes.get(session) < 5 * CACHE_DAY_MS) break;
                bytes -= cacheBytes(session); remaining--;
                cacheTimes.remove(session); sessionFamilies.remove(session); mainSessions.remove(session);
            }
        }
    }

    /** The session's screen with this key and generation, for a user control action. */
    public PhoneExecutionScreens.Lease exact(
            String session, String key, String generation) throws Exception { try (CleanupWork.Held held1 = lock()) {
        return exactScreen(session, key, generation);
    } }

    PhoneExecutionScreens.Lease exact(String session, String key, String generation, String allocation)
            throws IOException {
        try (CleanupWork.Held held = lock()) {
            return exactScreen(session, key, generation, allocation);
        }
    }

    private DedicatedScreen exactScreen(String session, String key, String generation)
            throws IOException {
        PhoneExecutionScreens.thread(session);
        DedicatedScreen screen = own(session);
        if (screen == null) throw new IOException("SCREEN_NOT_BOUND");
        if (!screen.key.equals(key) || !screen.generation.equals(generation))
            throw new IOException("SCREEN_OWNER_MISMATCH");
        return screen;
    }

    private DedicatedScreen exactScreen(String session, String key, String generation, String allocation)
            throws IOException {
        DedicatedScreen screen = exactScreen(session, key, generation);
        if (allocation != null && !allocation.equals(screen.allocationId))
            throw new IOException("SCREEN_LEASE_CHANGED");
        return screen;
    }

    /**
     * The session's screen with its control fields, from the ledger alone: checked right before a
     * turn is sent, on the app-server pump, so it neither asks Android nor Codex.
     */
    public JSONObject describe(String session) throws Exception { try (CleanupWork.Held held2 = lock()) {
        DedicatedScreen screen = own(session);
        if (screen == null)
            for (DedicatedScreen candidate : ledger)
                if (session.equals(candidate.session) && !candidate.cleanupError.isEmpty()) {
                    screen = candidate;
                    break;
                }
        return screen == null ? new JSONObject().put("bound", false) : item(screen);
    } }

    private DedicatedScreen actionScreen(String session, String turn) throws Exception {
        DedicatedScreen screen = allowed(session, Use.ACT, "");
        if (screen.resumeRequired || sessionUnavailable(session) || turn.isEmpty()
                || !turn.equals(screen.turnId) || !turn.equals(activeTurns.get(session)))
            throw new IOException("ACTION_CONTROL_CHANGED");
        return screen;
    }

    JSONObject actionTarget(String session, String turn) throws Exception {
        try (CleanupWork.Held held = lock()) {
            DedicatedScreen screen = actionScreen(session, turn);
            return new JSONObject().put("generation", screen.generation).put("allocationId", screen.allocationId)
                    .put("controlRevision", screen.controlRevision);
        }
    }

    BooleanSupplier requireActionControl(String session, String turn, PhoneExecutionScreens.Screen handle, JSONObject target) throws Exception {
        try (CleanupWork.Held held = lock()) {
            DedicatedScreen screen = actionScreen(session, turn);
            long revision = target.getLong("controlRevision");
            if (!screen.input.isHeldByCurrentThread() || !screen.key.equals(handle.screenKey)
                    || !screen.generation.equals(handle.generation) || !screen.generation.equals(target.getString("generation"))
                    || !screen.allocationId.equals(target.getString("allocationId"))
                    || screen.controlRevision != revision)
                throw new IOException("ACTION_CONTROL_CHANGED");
            return () -> screen.controlRevision == revision && !screen.releasing && !sessionUnavailable(session);
        }
    }

    JSONObject browserLease(String session, String turnId) throws Exception {
        try (CleanupWork.Held held = lock()) {
            DedicatedScreen screen = allowed(session, Use.OPEN, SURF_PACKAGE);
            if (screen.resumeRequired || sessionUnavailable(session)) throw agentPaused(screen);
            if (turnId.isEmpty() || !turnId.equals(activeTurns.get(session)) || !turnId.equals(screen.turnId))
                throw new IOException("TURN_NOT_ACTIVE");
            return screen.screenHandle().json().put("threadId", session).put("turnId", turnId)
                    .put("allocationId", screen.allocationId).put("controlRevision", browserRevision(screen));
        }
    }

    /** The browser revision Surf fences at for this session's allocation, or null when unbound. */
    JSONObject browserFence(String session) throws Exception {
        try (CleanupWork.Held held = lock()) {
            for (DedicatedScreen screen : ledger) if (session.equals(screen.session) && !screen.allocationId.isEmpty())
                return new JSONObject().put("allocationId", screen.allocationId).put("controlRevision", browserRevision(screen));
            return null;
        }
    }

    /** Rises with every control change and every Surf release; never falls within an allocation. */
    private static long browserRevision(DedicatedScreen screen) {
        return screen.controlRevision + screen.browserReleases;
    }

    /** Policy writes and App grants share the ledger lock. Work that waits runs outside it. */
    List<RevokedScreen> configurePolicy(JSONObject patch) throws Exception { try (CleanupWork.Held held3 = lock()) {
        JSONObject policy = WorkspacePolicy.configure(patch);
        if (!patch.has("blockedPackages")) return List.of();
        grantReady();
        Set<String> blocked = WorkspacePolicy.blockedPackages(policy);
        List<RevokedScreen> affected = new ArrayList<>();
        for (DedicatedScreen screen : ledger) {
            if (screen.session == null || screen.releasing) continue;
            RevokedScreen revoked = revokedScreen(screen, blocked);
            if (revoked != null) affected.add(revoked);
        }
        return affected;
    } }

    private static RevokedScreen revokedScreen(DedicatedScreen screen, Set<String> blocked) {
        List<String> packages = new ArrayList<>(screen.apps);
        packages.retainAll(blocked);
        if (packages.isEmpty()) return null;
        return new RevokedScreen(screen.session, screen.key, screen.generation, screen.userId,
                screen.taskTitle, List.copyOf(packages), screen.controlOwner.equals("user"));
    }

    /** Recheck after acquiring the control lock. An intervening takeover keeps the user's screen. */
    RevokedScreen beginRevocation(RevokedScreen target) throws Exception { try (CleanupWork.Held held4 = lock()) {
        DedicatedScreen screen = own(target.thread());
        if (screen == null || !screen.key.equals(target.key())
                || !screen.generation.equals(target.generation())) return null;
        RevokedScreen revoked = revokedScreen(
                screen, WorkspacePolicy.blockedPackages(WorkspacePolicy.snapshot()));
        return revoked;
    } }

    /** Revoke Apps, not the turn or screen. The caller holds the screen's control lock. */
    JSONObject releaseRevoked(RevokedScreen target, PhoneExecutionScreens.Action quiesce)
            throws Exception {
        DedicatedScreen screen;
        try (CleanupWork.Held held20 = lock()) {
            screen = own(target.thread());
            if (screen == null || !screen.key.equals(target.key())
                    || !screen.generation.equals(target.generation()))
                return revocationState(target, List.of()).put("status", "superseded");
        }
        if (!screen.input.tryLock(30, TimeUnit.SECONDS))
            throw new IOException("SCREEN_INPUT_NOT_QUIESCENT");
        try {
            RevokedScreen current = beginRevocation(target);
            if (current == null)
                return revocationState(target, List.of()).put("status", "superseded");
            if (current.userControlled())
                return revocationState(target, List.of()).put("status", "retained");
            validate(screen);
            quiesce.run(screen.screenHandle());
            validate(screen);
            // Policy and turn ownership may have changed while input was being drained.
            current = beginRevocation(target);
            if (current == null)
                return revocationState(target, List.of()).put("status", "superseded");
            if (current.userControlled())
                return revocationState(target, List.of()).put("status", "retained");
            JSONObject result = release(screen, current.packages());
            List<String> released = new ArrayList<>();
            JSONArray packages = result.getJSONArray("released");
            for (int i = 0; i < packages.length(); i++) released.add(packages.getString(i));
            return revocationState(target, released)
                    .put("packageNames", new JSONArray(current.packages()))
                    .put("status", released.isEmpty() ? "superseded" : "released");
        } finally {
            screen.input.unlock();
        }
    }

    /** Ownership at receipt publication, including when cleanup failed or the screen moved on. */
    JSONObject revocationState(RevokedScreen target, List<String> released)
            throws Exception { try (CleanupWork.Held held5 = lock()) {
        DedicatedScreen screen = null;
        for (DedicatedScreen candidate : ledger)
            if (target.thread().equals(candidate.session) && candidate.key.equals(target.key())
                    && candidate.generation.equals(target.generation())) screen = candidate;
        // A turn finishing concurrently still holds its Apps until finishTurn completes cleanup.
        return released(released, screen == null ? List.of() : screen.apps)
                .put("screenRetained", screen != null);
    } }

    /** The screen process is still the one in the ledger. */
    public void validate(PhoneExecutionScreens.Lease lease) throws Exception {
        DedicatedScreen screen = (DedicatedScreen) lease;
        PhoneExecutionScreens.Screen live =
                PhoneExecutionScreens.descriptor(
                        screen.key, host.status(screen.key), false);
        if (live.displayId != screen.display
                || !live.generation.equals(screen.generation)
                || host.currentUser() != screen.userId)
            throw new IOException("SCREEN_GENERATION_CHANGED");
    }

    /**
     * A takeover or pause starts: the agent loses control at once. The session keeps its screen and
     * Apps (the user only borrows them), and gives up what it was still waiting for: its request in
     * line and its card.
     */
    public void beginPause(String session, String key, String generation) throws Exception {
        try (CleanupWork.Held held = lock()) {
            beginPause(exactScreen(session, key, generation));
        }
    }

    String beginControl(String session, String key, String generation, String allocationId,
            long controlRevision, boolean close) throws Exception {
        try (CleanupWork.Held held = lock()) {
            DedicatedScreen screen = exactScreen(session, key, generation, allocationId);
            if (controlRevision >= 0 && (screen.controlRevision != controlRevision || screen.stopping))
                throw new IOException("SCREEN_CONTROL_CHANGED");
            beginPause(screen);
            if (close) {
                screen.closing = true;
                screen.closingOccupancy = screen.occupancy;
                screen.occupancy = null;
            }
            return screen.allocationId;
        }
    }

    private void beginPause(DedicatedScreen screen) throws Exception {
        String session = screen.session;
        screen.controlOwner = "paused";
        screen.controlRevision++;
        screen.stopping = true;
        screen.closing = false;
        screen.resumeRequired = true;
        transition(screen, Retention.PAUSED);
        screen.lastError = "";
        questions.remove(session);
        Ticket ticket = pending(session);
        if (ticket != null) withdraw(ticket);
    }

    void beginReturn(String session, String key, String generation) throws Exception { try (CleanupWork.Held held7 = lock()) {
        DedicatedScreen screen = exactScreen(session, key, generation);
        if (screen.review != null) throw new IOException("WORKSPACE_REVIEW_REQUIRED");
        requireAppsAllowed(screen);
        beginPause(session, key, generation);
        transition(screen, Retention.RETURN_BEGUN);
    } }

    /**
     * The user starts closing the screen: as for a pause, except the session is told its screen is
     * closing. close follows once the session has stopped.
     */
    public void beginClose(String session, String key, String generation) throws Exception {
        beginControl(session, key, generation, null, -1, true);
    }

    /**
     * The control change, once the session has stopped: owner agent (given back), user or paused.
     */
    public JSONObject finishControl(String session, String key, String generation, String owner)
            throws Exception {
        return finishControl(session, key, generation, null, owner);
    }

    JSONObject finishControl(String session, String key, String generation, String allocation, String owner)
            throws Exception {
        if (!Set.of("agent", "user", "paused").contains(owner))
            throw new IOException("INVALID_SCREEN_CONTROL_OWNER");
        DedicatedScreen screen;
        try (CleanupWork.Held held21 = lock()) {
            screen = exactScreen(session, key, generation, allocation);
        }
        if (!screen.input.tryLock(2, TimeUnit.SECONDS))
            throw new IOException("SCREEN_INPUT_NOT_QUIESCENT");
        try {
            validate(screen);
            try (CleanupWork.Held held22 = lock()) {
                if (exactScreen(session, key, generation, allocation) != screen)
                    throw new IOException("SCREEN_BINDING_CHANGED");
                if (owner.equals("agent")) requireAppsAllowed(screen);
                else transition(screen, Retention.CONTROL_NOT_RETURNED);
                if (owner.equals("agent") || owner.equals("user")) screen.review = null;
                screen.controlOwner = owner;
                screen.controlRevision++;
                screen.stopping = false;
                screen.resumeRequired = true;
                screen.lastError = "";
                return item(screen);
            }
        } finally {
            screen.input.unlock();
        }
    }

    @FunctionalInterface
    interface ReviewCommit {
        void persist(long controlRevision) throws Exception;
    }

    /** The caller holds its input lease. No turn is stopped while waiting on its own tool. */
    JSONObject handoffForReview(String session, String key, String generation, String title,
            String summary, ReviewCommit commit) throws Exception {
        if (title == null || title.isBlank() || title.length() > 120 || summary == null
                || summary.isBlank() || summary.length() > 300
                || title.codePoints().anyMatch(Character::isISOControl)
                || summary.codePoints().anyMatch(Character::isISOControl))
            throw new IOException("INVALID_REVIEW_PRESENTATION");
        DedicatedScreen screen;
        try (CleanupWork.Held held = lock()) { screen = exactScreen(session, key, generation); }
        // User controls acquire control before input; never wait in the opposite order.
        if (!screen.control.tryLock()) throw new IOException("WORKSPACE_CONTROL_BUSY");
        try {
            if (!screen.input.tryLock()) throw new IOException("SCREEN_INPUT_NOT_QUIESCENT");
            try {
                validate(screen);
                try (CleanupWork.Held held = lock()) {
                    if (exactScreen(session, key, generation) != screen || !agentControls(screen)
                            || screen.releasing || screen.apps.isEmpty())
                        throw new IOException("SCREEN_AGENT_PAUSED");
                    if (questions.containsKey(session)) throw new IOException("WORKSPACE_WAITING_FOR_USER");
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    // A failed evidence write leaves the original lease and control revision intact.
                    commit.persist(screen.controlRevision + 1);
                    screen.controlOwner = "paused";
                    screen.controlRevision++;
                    screen.resumeRequired = true;
                    screen.review = new JSONObject().put("status", "awaiting_review")
                            .put("title", title).put("summary", summary).put("userAccepted", false);
                    screen.lastError = "";
                    Ticket ticket = pending(session);
                    if (ticket != null) withdraw(ticket);
                    return item(screen);
                }
            } finally { screen.input.unlock(); }
        } finally { screen.control.unlock(); }
    }

    /**
     * The session could not be stopped. Paused rather than left stopping: a give-back stops it
     * again before handing control back.
     */
    public void controlFailed(
            String session, String key, String generation, String error) throws Exception {
        controlFailed(session, key, generation, null, error);
    }

    void controlFailed(String session, String key, String generation, String allocation, String error)
            throws Exception { try (CleanupWork.Held held9 = lock()) {
        DedicatedScreen screen = exactScreen(session, key, generation, allocation);
        if (screen.closing) {
            screen.occupancy = screen.closingOccupancy;
            screen.closingOccupancy = null;
        }
        screen.controlOwner = "paused";
        screen.controlRevision++;
        screen.stopping = false;
        screen.closing = false;
        screen.resumeRequired = true;
        screen.lastError = error;
        transition(screen, Retention.CONTROL_NOT_RETURNED);
    } }

    /** The user's own tap, swipe or back key while the screen is taken over. */
    public JSONObject userInput(
            String session,
            String key,
            String generation,
            long controlRevision,
            PhoneExecutionScreens.Action action)
            throws Exception {
        DedicatedScreen screen;
        try (CleanupWork.Held held23 = lock()) {
            screen = exactScreen(session, key, generation);
        }
        screen.input.lockInterruptibly();
        try {
            try (CleanupWork.Held held24 = lock()) {
                if (exactScreen(session, key, generation) != screen
                        || screen.stopping
                        || !screen.controlOwner.equals("user"))
                    throw new IOException("SCREEN_USER_CONTROL_REQUIRED");
                if (screen.controlRevision != controlRevision)
                    throw new IOException("SCREEN_CONTROL_CHANGED");
            }
            validate(screen);
            return action.run(screen.screenHandle());
        } finally {
            screen.input.unlock();
        }
    }

    /**
     * A sub-agent's screen was given back. Its parent wakes it inside Codex, so the broker does not
     * start that turn: let it in.
     */
    public void resumeGranted(String session, String key, String generation)
            throws Exception { try (CleanupWork.Held held10 = lock()) {
        DedicatedScreen screen = exactScreen(session, key, generation);
        screen.resumeRequired = false;
        // The handback credential goes with the sub-agent's own resumed turn, not the parent's relay.
        screen.handbackGranted = screen.completion == CompletionDisposition.RETURN_PENDING;
    } }

    /** The session may run a turn: its screen, if it has one, is under the agent's control. */
    public boolean agentAdmitted(String session) { try (CleanupWork.Held held11 = lock()) {
        if (sessionUnavailable(session)) return false;
        DedicatedScreen screen = own(session);
        if (screen == null) return true;
        if (!agentControls(screen)) return false;
        try {
            requireAppsAllowed(screen);
            return true;
        } catch (Exception blocked) {
            return false;
        }
    } }

    /** Policy covers every held App, including Apps that are not currently on top. */
    private void requireAppsAllowed(DedicatedScreen screen) throws Exception {
        for (String pkg : screen.apps) WorkspacePolicy.requireAppAllowed(pkg);
    }

    void requireAppsAllowed(String session, String key, String generation)
            throws Exception { try (CleanupWork.Held held12 = lock()) {
        requireAppsAllowed(exactScreen(session, key, generation));
    } }

    /** For a turn the broker queues: what its screen looked like, checked again when it starts. */
    public PhoneExecutionScreens.Admission admission(String session) throws Exception { try (CleanupWork.Held held13 = lock()) {
        PhoneExecutionScreens.thread(session);
        if (!agentAdmitted(session)) throw new IOException("SCREEN_AGENT_PAUSED");
        DedicatedScreen screen = own(session);
        if (screen != null) transition(screen, Retention.QUEUED);
        return screen == null
                ? new PhoneExecutionScreens.Admission(session, "", "", -1)
                : new PhoneExecutionScreens.Admission(
                        session, screen.key, screen.generation, screen.controlRevision);
    } }

    /**
     * A turn queued under this grant may still run: its screen has not changed control since. A
     * screen released or taken meanwhile does not count: screens come and go with turns.
     */
    public boolean admissionCurrent(PhoneExecutionScreens.Admission grant) { try (CleanupWork.Held held14 = lock()) {
        if (grant == null || !agentAdmitted(grant.thread)) return false;
        DedicatedScreen screen = own(grant.thread);
        return screen == null
                || !screen.key.equals(grant.key)
                || screen.controlRevision == grant.revision;
    } }

    /**
     * A turn of the session started; false refuses it. grant: from admission when the broker queued
     * it, null for one it did not (a sub-agent's, one Codex queued). After a takeover only a turn
     * with a grant, or one let in, runs; it ends the takeover.
     */
    public boolean turnStarted(String session, PhoneExecutionScreens.Admission grant) { try (CleanupWork.Held held15 = lock()) {
        if (closedSubAgents.containsKey(session)) return false;
        if (grant != null ? !admissionCurrent(grant) : !agentAdmitted(session)) return false;
        DedicatedScreen screen = own(session);
        if (screen != null && screen.resumeRequired) {
            if (grant == null) return false;
            screen.resumeRequired = false;
        }
        return true;
    } }

    void nativeTurnStarted(String session, String turnId) {
        nativeTurnStarted(session, turnId, false);
    }

    /**
     * [handback]: the turn a returnAndResume admitted through a broker ticket; a sub-agent's first
     * turn after resumeGranted is one too. Only such a turn keeps the screen as a handback.
     */
    void nativeTurnStarted(String session, String turnId, boolean handback) { try (CleanupWork.Held held = lock()) {
        if (turnId.equals(activeTurns.put(session, turnId))) return;
        DedicatedScreen screen = own(session);
        if (screen != null) {
            screen.turnId = turnId;
            transition(screen, handback || screen.handbackGranted ? Retention.HANDBACK_STARTED : Retention.TURN_STARTED);
        }
    } }

    /** Nobody has taken the screen over or paused it. */
    private static boolean agentControls(DedicatedScreen screen) {
        return screen.controlOwner.equals("agent") && !screen.stopping;
    }

    /** The refusal for a screen tool while the user has the screen, or is closing it. */
    private static IOException agentPaused(DedicatedScreen screen) {
        if (screen.closing)
            return new IOException(
                    "SCREEN_CLOSED: The user closed your screen; this turn is being stopped.");
        return new IOException(
                "SCREEN_AGENT_PAUSED: The user has taken over your screen; you resume when they"
                        + " give it back.");
    }

    /**
     * The session shows a card (ask_user, confirm_action) and waits for the user. Its Apps stay its
     * own for 30 seconds, then are handed over once somebody waits for one: the user may take long
     * to answer, and the others should not wait that long.
     */
    void asked(String session, String text, String returnTo) {
        Question q = new Question(text, returnTo);
        try (CleanupWork.Held held25 = lock()) {
            questions.put(session, q);
        }
        clock.after(
                HOLD_MS,
                () -> {
                    try (CleanupWork.Held held26 = lock()) {
                        // answered meanwhile, or this timer is an earlier card's
                        if (questions.get(session) != q) return;
                        q.due = true;
                        handOverIfWanted(session);
                    }
                });
    }

    /**
     * The session's card is answered or gone. Returns what the answer adds when its Apps were
     * handed over meanwhile, else null. Under the table lock, where the hand-over is decided too,
     * so either it was handed over and the answer says so, or it was answered first and kept.
     */
    JSONObject questionEnded(String session) throws Exception { try (CleanupWork.Held held16 = lock()) {
        Question q = questions.remove(session);
        if (q == null || q.handedOver == null) return null;
        return new JSONObject()
                .put("packageNames", new JSONArray(q.handedOver))
                .put("returnTo", q.returnTo)
                .put(
                        "advice",
                        "Your Apps went to a session waiting for them while the user decided. The"
                                + " answer stands: request_apps them, get back to returnTo, check"
                                + " its details match, then act on the answer.");
    } }

    /**
     * Hands all of a waiting session's Apps over once its 30 seconds are up and somebody waits for
     * one: out of its hands at once, out to others when its screen is cleared. The screen stays its
     * own.
     */
    private void handOverIfWanted(String session) {
        Question q = questions.get(session);
        DedicatedScreen screen = own(session);
        if (q == null || !q.due || screen == null || screen.apps.isEmpty() || screen.review != null) return;
        boolean wanted = false;
        for (Ticket t : waiting)
            wanted |= !t.session.equals(session) && !wants(t, screen.apps).isEmpty();
        if (!wanted) return;
        q.handedOver = new ArrayList<>(screen.apps);
        screen.handing.addAll(screen.apps);
        screen.apps.clear();
        transition(screen, Retention.APPS_HANDED_AWAY);
        Thread clear =
                new Thread(
                        () -> handOver(screen, session),
                        "dedicated-screens-hand-over " + screen.key + " " + session);
        clear.setDaemon(true);
        clear.start();
    }

    /** Removes every task on the screen after the step in flight, then hands the Apps out. */
    private void handOver(DedicatedScreen screen, String session) {
        screen.input.lock();
        try {
            boolean mine;
            try (CleanupWork.Held held27 = lock()) {
                // its turn may have ended meanwhile: that release clears the screen instead
                mine = session.equals(screen.session) && !screen.releasing;
            }
            if (mine) closeTasks(screen, null);
        } catch (Exception error) {
            warn.accept("dedicated screen tasks not removed: " + error.getMessage());
        } finally {
            try (CleanupWork.Held held28 = lock()) {
                screen.handing.clear();
                if (session.equals(screen.session)) screen.emptySince = clock.now();
                grantReady();
            }
            screen.input.unlock();
        }
    }

    /**
     * request_apps: a screen for the session and all of the Apps, or none of them. apps: package to
     * label. Waits in line while another session holds one of them or an earlier request wants one:
     * first come, first served, so a request for several Apps is never overtaken. A session holding
     * Apps waits only while nobody waits for one of them, and is sent back once somebody does, so
     * holders never wait for each other and cannot deadlock.
     */
    JSONObject request(String session, Map<String, String> apps, String taskTitle)
            throws Exception {
        return request(session, apps, taskTitle, false, "");
    }

    /** request_apps from a native turn: the allocation remembers that turn (see requestTurn). */
    JSONObject request(String session, Map<String, String> apps, String taskTitle, String turnId)
            throws Exception {
        return request(session, apps, taskTitle, false, turnId);
    }

    private JSONObject request(String session, Map<String, String> apps, String taskTitle,
            boolean immediate, String turnId) throws Exception {
        PhoneExecutionScreens.thread(session);
        try (CleanupWork.Held held = lock()) { cacheRequests.merge(session, 1, Integer::sum); }
        try { return requestPinned(session, apps, taskTitle, immediate, turnId); }
        finally {
            try (CleanupWork.Held held = lock()) {
                cacheRequests.computeIfPresent(session, (key, count) -> count == 1 ? null : count - 1);
                sweepCaches();
            }
        }
    }

    JSONObject launch(String session, String pkg, String label, PhoneExecutionScreens.Action action)
            throws Exception {
        try {
            JSONObject allocation = request(session, Map.of(pkg, label), label.substring(0, Math.min(80, label.length())), true, "");
            DedicatedScreen screen;
            try (CleanupWork.Held held = lock()) {
                screen = exactScreen(session, allocation.getString("screenKey"), allocation.getString("generation"));
            }
            screen.control.lockInterruptibly();
            try {
                screen.input.lockInterruptibly();
                try {
                    withScreen(session, "", Use.OPEN, pkg, action, true);
                    try (CleanupWork.Held held = lock()) {
                        if (allowed(session, Use.OPEN, pkg) != screen) throw new IOException("SCREEN_BINDING_CHANGED");
                        if (!WorkspacePolicy.snapshot().getBoolean("allowBackground"))
                            throw new IOException("BACKGROUND_WORK_DISABLED");
                        transition(screen, Retention.USER_LAUNCHED);
                        return item(screen);
                    }
                } finally {
                    screen.input.unlock();
                }
            } finally {
                screen.control.unlock();
            }
        } catch (Exception failure) {
            boolean interrupted = Thread.interrupted() || failure instanceof InterruptedException;
            try {
                DedicatedScreen screen = leave(session, true);
                if (screen != null && !finishTurn(screen)) {
                    IOException cleanup = new IOException("WORKSPACE_LAUNCH_CLEANUP_FAILED");
                    cleanup.addSuppressed(failure);
                    throw cleanup;
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
            throw failure;
        }
    }

    private JSONObject requestPinned(String session, Map<String, String> apps, String taskTitle,
            boolean immediate, String turnId) throws Exception {
        if (apps.isEmpty() || apps.size() > MAX_APPS_PER_REQUEST)
            throw new IOException("INVALID_SCREEN_PACKAGE");
        for (String pkg : apps.keySet()) PhoneExecutionScreens.packageName(pkg);
        if (taskTitle == null || taskTitle.isBlank() || taskTitle.length() > 80)
            throw new IOException("INVALID_TASK_TITLE");
        boolean onCodex = owners.codex(session);
        family(session, onCodex);
        Ticket ticket = new Ticket(session, new LinkedHashMap<>(apps), taskTitle);
        ticket.onCodex = onCodex;
        List<DedicatedScreen> retired = new ArrayList<>();
        try {
            try (CleanupWork.Held held29 = lock()) {
                if (sessionUnavailable(session)) throw new IOException("SCREEN_SESSION_REMOVING");
                JSONObject policy = WorkspacePolicy.snapshot();
                if (!policy.getBoolean("allowBackground"))
                    throw new IOException("BACKGROUND_WORK_DISABLED");
                Set<String> blocked = WorkspacePolicy.blockedPackages(policy);
                if (!Collections.disjoint(blocked, apps.keySet())) throw new IOException("APP_NOT_ALLOWED");
                if (immediate && (own(session) != null || activeTurns.containsKey(session)))
                    throw new IOException("WORKSPACE_EXECUTION_BUSY");
                if (immediate && blocker(ticket) != null) throw new IOException("APP_IN_USE");
                if (pending(session) != null)
                    throw new IOException(
                            "REQUEST_PENDING: another request_apps call of yours is still pending.");
                ticket.screen = own(session);
                if (ticket.screen != null && !agentControls(ticket.screen))
                    throw agentPaused(ticket.screen);
                if (ticket.screen != null) {
                    if (!Collections.disjoint(blocked, ticket.screen.apps))
                        throw new IOException("APP_NOT_ALLOWED");
                    ticket.apps.keySet().removeAll(ticket.screen.apps);
                    Set<String> wanted = new LinkedHashSet<>();
                    for (Ticket t : waiting) wanted.addAll(wants(t, ticket.screen.apps));
                    if (!wanted.isEmpty()) throw heldAppWanted(wanted);
                }
                refuseIfQueueFull(session, ticket.apps.keySet());
                if (ticket.screen == null) {
                    ticket.allocationTurn = turnId;
                    int max = policy.getInt("maxActiveScreens");
                    Iterator<DedicatedScreen> idle = ledger.iterator();
                    while (ledger.size() + opening > max && idle.hasNext()) {
                        DedicatedScreen screen = idle.next();
                        if (screen.session != null || screen.releasing) continue;
                        idle.remove();
                        screen.occupancy = null;
                        retired.add(screen);
                    }
                    int count = ledger.size() + opening;
                    if (count <= max) ticket.screen = idle(session);
                    if (ticket.screen == null && count == max) ticket.screen = reclaim(session);
                    if (ticket.screen == null && count >= max)
                        throw new IOException(
                                "SCREEN_LIMIT_REACHED: retry in 30 seconds, or tell the user the phone"
                                        + " is busy.");
                }
                if (ticket.screen == null) {
                    opening++;
                    ticket.codexRestarts = codexRestarts;
                }
                refusals.remove(session);
                // a holder waiting for more is sent back once the newcomer wants what it holds; one
                // granted meanwhile by sending another back keeps its Apps
                for (Ticket t : new ArrayList<>(waiting)) {
                    List<String> wanted =
                            t.screen == null || t.granted ? List.of() : wants(ticket, t.screen.apps);
                    if (wanted.isEmpty()) continue;
                    t.wanted = wanted;
                    withdraw(t);
                }
                waiting.add(ticket);
                for (String asking : new ArrayList<>(questions.keySet())) handOverIfWanted(asking);
                grantReady();
            }
        } finally {
            // The selection is final even if this acquisition fails. Close every selected host
            // outside the ledger lock, and defer cancellation until the whole batch is attempted.
            boolean interrupted = Thread.interrupted();
            try {
                for (DedicatedScreen screen : retired) {
                    try {
                        host.stop(screen.key, screen.generation);
                    } catch (Exception error) {
                        interrupted |= error instanceof InterruptedException;
                        warn.accept("excess idle dedicated screen " + screen.key + " "
                                + screen.generation + " not closed: " + error.getMessage());
                    } finally {
                        interrupted |= Thread.interrupted();
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
        if (ticket.screen == null) start(ticket, immediate);
        return await(ticket);
    }

    /** The held Apps the ticket wants. */
    private static List<String> wants(Ticket ticket, Set<String> held) {
        List<String> out = new ArrayList<>();
        for (String pkg : held) if (ticket.apps.containsKey(pkg)) out.add(pkg);
        return out;
    }

    private static IOException heldAppWanted(Collection<String> apps) throws Exception {
        return new IOException(
                "HELD_APP_WANTED: "
                        + new JSONObject()
                                .put("packageNames", new JSONArray(apps))
                                .put(
                                        "advice",
                                        "You can queue for more Apps only while nobody waits for"
                                                + " one you hold. You still hold these."
                                                + " release_apps them when done, then request_apps"
                                                + " what the step needs."));
    }

    private void refuseIfQueueFull(String session, Set<String> apps) throws Exception {
        for (String pkg : apps) {
            int queued = 0;
            for (Ticket t : waiting) if (t.apps.containsKey(pkg)) queued++;
            if (queued < MAX_WAITING_PER_APP) continue;
            int attempt = refusals.merge(session, 1, Integer::sum);
            String advice =
                    attempt < GIVE_UP_AFTER
                            ? "Retry in 30 seconds."
                            : "Give up; tell the user this App is busy.";
            throw new IOException(
                    "QUEUE_FULL: "
                            + new JSONObject()
                                    .put("packageName", pkg)
                                    .put("attempt", attempt)
                                    .put("advice", advice));
        }
    }

    /**
     * Starts the ticket's new screen outside the table lock, so other sessions go on meanwhile. A
     * session stopped meanwhile leaves the screen idle for the next one.
     */
    private void start(Ticket ticket, boolean immediate) throws Exception {
        String key = "task-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        DedicatedScreen screen = null;
        Exception failed = null;
        boolean cut = false;
        try {
            screen = fromHost(key, host.start(key));
        } catch (InterruptedException interrupted) {
            // The stop cut short the wait for the command to exit, after the screen was up
            // (TaskBroker.command reads the output to the end first): read the screen back.
            cut = true;
            screen = readBack(key);
        } catch (Exception error) {
            failed = error;
            if (immediate) screen = readBack(key);
        }
        boolean stopped = cut || Thread.interrupted();
        boolean codexWentAway;
        try (CleanupWork.Held held30 = lock()) {
            opening--;
            // codexGone keeps an agy session's screens, the one it is starting too
            codexWentAway = ticket.onCodex && ticket.codexRestarts != codexRestarts;
            if (screen != null && !codexWentAway) ledger.add(screen);
            if (screen != null && !codexWentAway && (immediate || !stopped && !ticket.withdrawn)) {
                screen.session = ticket.session;
                screen.occupancy = new Object();
                screen.allocationId = UUID.randomUUID().toString();
                screen.turnId = activeTurns.getOrDefault(ticket.session, "");
                ticket.screen = screen;
            } else {
                waiting.remove(ticket);
                if (screen != null && !codexWentAway) wentIdle(screen);
            }
            grantReady();
        }
        if (screen != null && codexWentAway)
            try {
                host.stop(screen.key, screen.generation);
            } catch (Exception error) {
                warn.accept("dedicated screen not stopped: " + error.getMessage());
            }
        if (failed != null) throw failed;
        if (stopped) throw new InterruptedException();
    }

    private DedicatedScreen fromHost(String key, JSONObject info) throws Exception {
        PhoneExecutionScreens.Screen card =
                PhoneExecutionScreens.descriptor(key, info, false);
        return new DedicatedScreen(key, card.generation, card.displayId, host.currentUser());
    }

    /**
     * The screen behind key after a stop cut its start short, or null if it is not up. A stop
     * interrupts the tool thread twice (turn/interrupt, then turn/completed), so an interrupted
     * read is tried again.
     */
    private DedicatedScreen readBack(String key) {
        for (int attempt = 0; attempt < 3; attempt++)
            try {
                return fromHost(key, host.status(key));
            } catch (InterruptedException again) {
                // the same stop's second interrupt: ask once more
            } catch (Exception notUp) {
                return null;
            }
        return null;
    }

    /**
     * Waits until the ticket is granted or sent back. Stopped meanwhile (interrupted, or its turn
     * ended): out of line at once; Apps granted at that very moment are given back at once.
     */
    private JSONObject await(Ticket ticket) throws Exception { try (CleanupWork.Held held17 = lock()) {
        try {
            while (!ticket.granted && !ticket.withdrawn) changed.await();
            if (Thread.interrupted()) throw new InterruptedException();
        } catch (InterruptedException stopped) {
            withdraw(ticket);
            throw stopped;
        }
        if (ticket.failure != null) throw ticket.failure;
        if (ticket.granted && ticket.occupancy != ticket.screen.occupancy) throw new IOException("TURN_ENDED");
        if (ticket.wanted != null) throw heldAppWanted(ticket.wanted);
        if (!ticket.granted && ticket.screen != null && !agentControls(ticket.screen))
            throw agentPaused(ticket.screen);
        if (!ticket.granted) throw new IOException("TURN_ENDED");
        Set<String> blocked = WorkspacePolicy.blockedPackages(WorkspacePolicy.snapshot());
        if (!Collections.disjoint(blocked, ticket.apps.keySet())
                || !Collections.disjoint(blocked, ticket.screen.apps))
            throw new IOException("APP_NOT_ALLOWED");
        JSONObject allocation = granted(ticket.screen);
        if (!ticket.allocationTurn.isEmpty()) ticket.screen.requestTurn = ticket.allocationTurn;
        return allocation;
    } }

    private void withdraw(Ticket ticket) {
        if (ticket.granted && ticket.occupancy != null
                && ticket.occupancy == ticket.screen.occupancy)
            ticket.screen.apps.removeAll(ticket.apps.keySet());
        ticket.withdrawn = true;
        waiting.remove(ticket);
        grantReady();
    }

    /**
     * The only place Apps are handed out: walks the waiting room in arrival order and grants every
     * request whose Apps nobody holds and no earlier request wants, so a request for several Apps
     * is never overtaken. Called after every change.
     */
    private void grantReady() {
        if (waiting.isEmpty()) {
            changed.signalAll();
            return;
        }
        Set<String> blocked;
        try {
            blocked = WorkspacePolicy.blockedPackages(WorkspacePolicy.snapshot());
        } catch (Exception failure) {
            for (Ticket ticket : waiting) {
                ticket.failure = failure;
                ticket.withdrawn = true;
            }
            waiting.clear();
            changed.signalAll();
            return;
        }
        for (Iterator<Ticket> it = waiting.iterator(); it.hasNext(); ) {
            Ticket t = it.next();
            if (!Collections.disjoint(blocked, t.apps.keySet())
                    || (t.screen != null && !Collections.disjoint(blocked, t.screen.apps))) {
                t.failure = new IOException("APP_NOT_ALLOWED");
                t.withdrawn = true;
                it.remove();
                continue;
            }
            if (sessionUnavailable(t.session) || t.screen == null || blocker(t) != null) continue;
            t.screen.apps.addAll(t.apps.keySet());
            if (!t.apps.isEmpty()) transition(t.screen, Retention.APPS_GRANTED);
            t.screen.labels.putAll(t.apps);
            t.screen.taskTitle = t.taskTitle;
            t.occupancy = t.screen.occupancy;
            t.granted = true;
            it.remove();
        }
        changed.signalAll();
    }

    /** The first of the ticket's Apps it cannot have yet, or null. */
    private String blocker(Ticket ticket) {
        for (String pkg : ticket.apps.keySet()) {
            if (ahead(ticket, pkg) > 0) return pkg;
            for (DedicatedScreen screen : ledger)
                if ((screen != ticket.screen && screen.apps.contains(pkg))
                        || screen.handing.contains(pkg)) return pkg;
        }
        return null;
    }

    /** Requests in line before the ticket that want pkg. */
    private int ahead(Ticket ticket, String pkg) {
        int n = 0;
        for (Ticket t : waiting) {
            if (t == ticket) break;
            if (t.apps.containsKey(pkg)) n++;
        }
        return n;
    }

    private static JSONObject granted(DedicatedScreen screen) throws Exception {
        return new JSONObject()
                .put("screenKey", screen.key)
                .put("generation", screen.generation)
                .put("displayId", screen.display)
                .put("heldApps", new JSONArray(screen.apps));
    }

    /**
     * A first grant reads ancestry outside the ledger lock; subsequent calls reuse it. Only a Codex
     * session has ancestors; an agy session is never asked of Codex.
     */
    private List<String> family(String session) throws Exception {
        return family(session, owners.codex(session));
    }

    private List<String> family(String session, boolean onCodex) throws Exception {
        try (CleanupWork.Held held31 = lock()) {
            List<String> known = sessionFamilies.get(session);
            if (known != null) return known;
        }
        List<String> chain = onCodex ? PhoneSubAgents.ancestors(codex, session) : List.of(session);
        try (CleanupWork.Held held32 = lock()) {
            sessionFamilies.put(session, chain);
            cached(session);
        }
        return chain;
    }

    private boolean sessionUnavailable(String session) {
        if (endingSessions.contains(session)) return true;
        List<String> chain = sessionFamilies.getOrDefault(session, List.of());
        for (String member : chain) if (removalFence.test(member)) return true;
        if (removalFence.test(session)) return true;
        return false;
    }

    private Set<String> knownFamily(String root) {
        Set<String> sessions = new LinkedHashSet<>(List.of(root));
        for (Map.Entry<String, List<String>> entry : sessionFamilies.entrySet())
            if (entry.getValue().contains(root)) sessions.add(entry.getKey());
        return sessions;
    }

    void removalFence(java.util.function.Predicate<String> predicate) { removalFence = predicate; }

    /** Native thread metadata fences newly spawned descendants without RPC on the event pump. */
    void observeRemovalThread(JSONObject thread) throws Exception {
        String parent = PhoneSubAgents.parent(new JSONObject().put("thread", thread));
        if (parent.isEmpty()) return;
        String session = thread.getString("id");
        try (CleanupWork.Held held = lock()) {
            List<String> chain = new ArrayList<>(List.of(session));
            chain.addAll(sessionFamilies.getOrDefault(parent, List.of(parent)));
            for (String member : chain) if (removalFence.test(member)) {
                sessionFamilies.put(session, List.copyOf(chain)); cached(session); return;
            }
        }
    }

    Set<String> removalFamily(String root) {
        try (CleanupWork.Held held = lock()) { return knownFamily(root); }
    }

    /** Resource identity survives the destruction of upstream session metadata. */
    JSONArray removalResources(Set<String> sessions) throws Exception {
        try (CleanupWork.Held held = lock()) {
            JSONArray result = new JSONArray();
            for (DedicatedScreen screen : ledger) if (sessions.contains(screen.session))
                result.put(new JSONObject().put("session", screen.session).put("screenKey", screen.key)
                        .put("generation", screen.generation).put("allocationId", screen.allocationId)
                        .put("displayId", screen.display).put("userId", screen.userId)
                        .put("surfHeld", holdsSurf(screen))
                        .put("resourceId", screen.key + "/" + screen.generation + "/" + screen.allocationId));
            return result;
        }
    }

    void removalCancelled(String session) {
        try (CleanupWork.Held held = lock()) {
            questions.remove(session); refusals.remove(session);
            activeTurns.remove(session);
            Ticket ticket = pending(session); if (ticket != null) withdraw(ticket);
        }
    }

    /** Runs inline in the bounded worker. A stale receipt can never touch a new occupancy. */
    void cleanupRemoval(JSONObject resource) throws Exception {
        DedicatedScreen found = null;
        try (CleanupWork.Held held = lock()) {
            for (DedicatedScreen screen : ledger) if (screen.key.equals(resource.getString("screenKey"))) {
                if (!screen.generation.equals(resource.getString("generation"))
                        || !Objects.equals(screen.session, resource.getString("session"))
                        || !screen.allocationId.equals(resource.getString("allocationId"))) return;
                // Keep the exact allocation even when an earlier cleanup left it releasing.
                removalCancelled(screen.session);
                screen.releasing = true;
                screen.occupancy = null;
                found = screen;
                break;
            }
        }
        if (found != null) {
            if (!finishTurn(found, resource.getString("allocationId"))) throw new IOException("SCREEN_CLEANUP_FAILED");
        } else {
            // Broker restart: there is no ledger entry, but the durable key/generation remains.
            String key = resource.getString("screenKey"), generation = resource.getString("generation");
            if (appRelease != null && resource.optBoolean("surfHeld")) {
                // Best effort, as in releaseBrowser: the host must still be stopped.
                try {
                    appRelease.release(resource.getString("allocationId"), resource.getInt("userId"), Long.MAX_VALUE, null);
                } catch (Exception unconfirmed) {
                    warn.accept("Surf revocation not confirmed: " + unconfirmed.getMessage());
                }
            }
            String state = host.removalState(key, generation);
            if (state.equals("current")) host.stopRemoval(key, generation);
            else if (!state.equals("gone") && !state.equals("replaced")) throw new IOException("SCREEN_HOST_UNVERIFIED");
        }
    }

    void forgetRemoved(Set<String> sessions) {
        try (CleanupWork.Held held = lock()) {
            sessionFamilies.entrySet().removeIf(entry -> !Collections.disjoint(entry.getValue(), sessions));
            mainSessions.keySet().removeAll(sessions);
            cacheTimes.keySet().removeIf(session -> !sessionFamilies.containsKey(session) && !mainSessions.containsKey(session));
            closedSubAgents.keySet().removeAll(sessions); questions.keySet().removeAll(sessions);
            refusals.keySet().removeAll(sessions);
            activeTurns.keySet().removeAll(sessions);
        }
    }

    /**
     * A screen tool for the session: only on its own screen, never the default one. LOOK needs the
     * screen; LOOK_HELD requires the specified App but never grants Agent input. READ_LINK reads a
     * held browser only when it is on top of an agent-controlled screen. PRESENT opens the viewer
     * for an agent-controlled screen with a held App and preserves its completion state. ACT needs
     * an App held; ACT_HELD, OPEN and OPEN_LINK need the specified App held. PRESENT and actions
     * require the App on top of the screen to be held (an in-App jump may have opened another one).
     *
     * <p>The same App open on the main screen or in Recents never blocks the session (the user's
     * decision: the agent may take an App over at any time). OPEN lands the App on the session's
     * screen: see {@link #settleOpen}.
     */
    JSONObject withScreen(String session, Use use, String pkg, PhoneExecutionScreens.Action action)
            throws Exception {
        return withScreen(session, "", use, pkg, action);
    }

    JSONObject withScreen(String session, String turnId, Use use, String pkg,
            PhoneExecutionScreens.Action action) throws Exception {
        return withScreen(session, turnId, use, pkg, action, false);
    }

    private JSONObject withScreen(String session, String turnId, Use use, String pkg,
            PhoneExecutionScreens.Action action, boolean requirePlacement) throws Exception {
        DedicatedScreen screen;
        try (CleanupWork.Held held33 = lock()) {
            screen = allowed(session, use, pkg);
        }
        if (use == Use.ACT_HELD || use == Use.LOOK_HELD || use == Use.READ_LINK) {
            if (!screen.input.tryLock(3, TimeUnit.SECONDS)) throw new IOException("SCREEN_INPUT_BUSY");
        } else {
            screen.input.lockInterruptibly();
        }
        try {
            List<PhoneTasks.Task> now = use == Use.LOOK || use == Use.LOOK_HELD ? List.of() : tasks.list();
            try (CleanupWork.Held held34 = lock()) {
                if (allowed(session, use, pkg) != screen)
                    throw new IOException(
                            "SCREEN_CHANGED: Your screen changed while this step waited, so it did"
                                    + " not run. observe_background, then retry it.");
                String top = topApps(now).get(screen.display);
                if (top != null && !screen.apps.contains(top))
                    throw new IOException(
                            "UNHELD_APP_ON_TOP: "
                                    + new JSONObject()
                                            .put("packageName", top)
                                            .put(
                                                    "advice",
                                                    "The App on top of your screen is not one you"
                                                            + " hold. request_apps it, then use it"
                                                            + " or release_apps it to close it."));
                if (use == Use.READ_LINK && !Objects.equals(pkg, top))
                    throw new IOException("BROWSER_NOT_ON_TOP: observe_background and return to the held browser first");
                if (use == Use.ACT || use == Use.ACT_HELD || use.opensApp())
                    transition(screen, Retention.AGENT_ACTED);
            }
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            try {
                PhoneExecutionScreens.Screen handle = screen.screenHandle();
                JSONObject result = action.run(handle);
                if (use.opensApp() && pkg != null && !pkg.isEmpty())
                    result = settleOpen(screen, session, turnId, pkg, now, () -> action.run(handle), result,
                            requirePlacement, use == Use.OPEN_LINK);
                return result;
            } catch (InterruptedException stopped) {
                throw stopped;
            } catch (Exception failed) {
                // Asked only now: asking costs a phone-display run (about half a second)
                // A held-app read cannot retire a workspace as a side effect of a failed read.
                if (use == Use.LOOK_HELD || use == Use.READ_LINK || alive(screen)) throw failed;
                lost(screen);
                throw new IOException(
                        "SCREEN_LOST: Your screen crashed; its pages are gone and your Apps are"
                                + " released. request_apps again, open_app to start over, and redo"
                                + " only the steps that did not take effect.");
            }
        } finally {
            screen.input.unlock();
        }
    }

    /**
     * hand_over_screen: keep this turn's screen, as it is now, for the user after the turn ends, so
     * the conversation shows it as a card to open and take over instead of only telling the user to
     * go and act (BUG-0006). Only for the turn that holds it, while the Agent controls it, with an
     * App held; a later screen action cancels it, like an App left open.
     */
    JSONObject keepForUser(String session, String turnId) throws Exception {
        PhoneExecutionScreens.thread(session);
        try (CleanupWork.Held held = lock()) {
            DedicatedScreen screen = own(session);
            if (screen == null || screen.apps.isEmpty())
                throw new IOException("APPS_NOT_REQUESTED: request_apps and open_app the App the user must use first");
            if (!agentControls(screen)) throw agentPaused(screen);
            if (turnId.isEmpty() || !turnId.equals(screen.turnId) || !turnId.equals(activeTurns.get(session)))
                throw new IOException("TURN_NOT_ACTIVE: hand_over_screen only works during the turn that holds the screen");
            transition(screen, Retention.HANDED_TO_USER);
            return new JSONObject().put("handedOver", true).put("screenKey", screen.key).put("generation", screen.generation)
                .put("apps", new JSONArray(screen.apps))
                .put("advice", "End your turn now without further screen actions. The screen stays open and the"
                    + " conversation shows it as a card: tell the user to open it and finish there, then to tell you"
                    + " when done so you can check the result.");
        }
    }

    private void retainOpenedApp(DedicatedScreen screen, String session, String turnId) {
        if (turnId.isEmpty()) return;
        try (CleanupWork.Held held = lock()) {
            if (own(session) == screen && !screen.resumeRequired && agentControls(screen)
                    && turnId.equals(screen.turnId) && turnId.equals(activeTurns.get(session)))
                transition(screen, Retention.APP_OPENED);
        }
    }

    /** After a failed step: the screen process is still the one in the ledger. */
    private boolean alive(DedicatedScreen screen) throws InterruptedException {
        try {
            validate(screen);
            return true;
        } catch (InterruptedException stopped) {
            throw stopped;
        } catch (Exception gone) {
            return false;
        }
    }

    /**
     * The screen process died, or could not be read: the screen closes as if its session had let it
     * go for good. A request the session made meanwhile is dropped, so nothing is granted on it.
     */
    private void lost(DedicatedScreen screen) {
        try (CleanupWork.Held held35 = lock()) {
            screen.releasing = true;
            screen.occupancy = null;
            Ticket ticket = pending(screen.session);
            if (ticket != null) withdraw(ticket);
        }
        closeScreen(screen);
    }

    /**
     * Closes a screen nobody may take any more (marked releasing): its tasks go after the step in
     * flight (closing a screen with tasks on it leaves empty entries in Recents), then its entry,
     * which frees its Apps, then its process.
     */
    private void closeScreen(DedicatedScreen screen) {
        boolean inLedger;
        screen.input.lock();
        try {
            closeTasks(screen, null);
        } catch (Exception error) {
            warn.accept("dedicated screen tasks not removed: " + error.getMessage());
        } finally {
            try (CleanupWork.Held held36 = lock()) {
                screen.occupancy = null;
                inLedger = ledger.remove(screen);
                grantReady();
            }
            screen.input.unlock();
        }
        // out of the ledger already: whoever took it out stops it
        if (!inLedger) return;
        try {
            host.stop(screen.key, screen.generation);
        } catch (Exception error) {
            warn.accept("dedicated screen not stopped: " + error.getMessage());
        }
    }

    /**
     * Never closed to make room: the home screen and Taku's own chat. Their tasks on the main screen
     * are the user's way back, so a takeover leaves them alone even if a session holds them.
     */
    static final Set<String> PROTECTED_PACKAGES =
            Set.of(
                    "org.agentos.assistant",
                    "org.agentos.agent",
                    "com.android.launcher3",
                    "com.google.android.apps.nexuslauncher");

    /** How long OPEN waits for Android to place the App when it was already on the main screen. */
    long openSettleMs = 2_000;

    interface Launch {
        JSONObject run() throws Exception;
    }

    /**
     * OPEN, after the launch (started with --activity-multiple-task, so a normal App gets a new
     * task on the session's screen and the user's copy stays put): the App must end up on the
     * session's screen. A singleTask/singleInstance App reuses its one task instead; if that task
     * stays on the main screen, it is closed and the App launched again, now on the session's
     * screen. The input lock is held. Nothing to settle when the App had no task on the main
     * screen and still has none.
     */
    private JSONObject settleOpen(
            DedicatedScreen screen,
            String session,
            String turnId,
            String pkg,
            List<PhoneTasks.Task> before,
            Launch launch,
            JSONObject result,
            boolean requirePlacement,
            boolean linkOnly)
            throws Exception {
        boolean onMainBefore = false;
        for (PhoneTasks.Task t : before)
            if (t.displayId() == MAIN_DISPLAY && t.packageName().equals(pkg)) onMainBefore = true;
        Set<Integer> existing = new HashSet<>();
        for (PhoneTasks.Task t : before) existing.add(t.id());
        // A missing task is a failure for a native turn or a required placement, so give Android
        // openSettleMs to create it first rather than judging one snapshot taken right after
        // `am start` (code review: slow-starting Apps failed with APP_NOT_OPENED_ON_SCREEN).
        boolean judged = requirePlacement || linkOnly || !turnId.isEmpty();
        for (int attempt = 0; ; attempt++) {
            List<PhoneTasks.Task> now = placed(screen, pkg, onMainBefore || judged);
            List<Integer> onMain = new ArrayList<>();
            boolean onScreen = false, newOnScreen = false;
            for (PhoneTasks.Task t : now) {
                if (t.displayId() == screen.display && !existing.contains(t.id())) newOnScreen = true;
                if (!t.packageName().equals(pkg)) continue;
                if (t.displayId() == screen.display) onScreen = true;
                else if (t.displayId() == MAIN_DISPLAY) onMain.add(t.id());
            }
            if (onScreen) {
                retainOpenedApp(screen, session, turnId);
                return result;
            }
            if (onMain.isEmpty()) {
                // A launcher that redirects into another package still opened on this screen: as
                // before, that is success, but it is not clearly the App asked for, so it does not
                // keep the screen after the turn. An App that landed on another display fails.
                if (newOnScreen && !linkOnly) return result;
                if (judged) throw new IOException("APP_NOT_OPENED_ON_SCREEN");
                return result;
            }
            // A web link must never close the user's existing main-screen browser as a fallback.
            if (linkOnly || attempt > 0 || PROTECTED_PACKAGES.contains(pkg))
                throw new IOException(
                        "OPEN_LANDED_ON_MAIN: "
                                + new JSONObject()
                                        .put("packageName", pkg)
                                        .put(
                                                "advice",
                                                "Android kept this App on the main screen. Do not"
                                                        + " act in it; tell the user it cannot run"
                                                        + " in the background."));
            // a single-instance App reused the main screen's task: close it, launch again
            for (int id : onMain) tasks.remove(id);
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            result = launch.run();
            if (result != null) result.put("takenOverFromMain", true);
        }
    }

    /**
     * The tasks once Android has placed pkg: on the session's screen at once if it is there, else
     * (only when it was on the main screen before, where a reused task shows up late) up to
     * openSettleMs.
     */
    private List<PhoneTasks.Task> placed(DedicatedScreen screen, String pkg, boolean wait)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(wait ? openSettleMs : 0);
        for (; ; ) {
            List<PhoneTasks.Task> now = tasks.list();
            for (PhoneTasks.Task t : now)
                if (t.packageName().equals(pkg) && t.displayId() == screen.display) return now;
            if (System.nanoTime() >= deadline) return now;
            Thread.sleep(150);
        }
    }

    /**
     * release_apps: waits for the step in flight, closes these Apps' tasks on the session's screen
     * (every task when the last App goes, so the screen is clean for whoever may take it), then
     * gives the Apps back. The screen stays with the session until its turn ends, unless taken
     * meanwhile. Apps it does not hold are ignored.
     */
    JSONObject release(String session, List<String> packages) throws Exception {
        PhoneExecutionScreens.thread(session);
        DedicatedScreen screen;
        try (CleanupWork.Held held37 = lock()) {
            screen = own(session);
        }
        List<String> released = new ArrayList<>();
        if (screen == null) return released(released, List.of());
        screen.input.lockInterruptibly();
        try {
            try (CleanupWork.Held held38 = lock()) {
                if (own(session) != screen) return released(released, List.of());
                if (!agentControls(screen)) throw agentPaused(screen);
            }
            return release(screen, packages);
        } finally {
            screen.input.unlock();
        }
    }

    /** Shared cleanup for voluntary release and policy revocation; the input lock is held. */
    private JSONObject release(DedicatedScreen screen, List<String> packages) throws Exception {
        List<String> released = new ArrayList<>();
        boolean last;
        try (CleanupWork.Held held39 = lock()) {
            for (String pkg : packages) if (screen.apps.contains(pkg)) released.add(pkg);
            if (released.isEmpty()) return released(released, screen.apps);
            transition(screen, Retention.APPS_RELEASED);
            last = released.containsAll(screen.apps);
        }
        closeTasks(screen, last ? null : released);
        try (CleanupWork.Held held40 = lock()) {
            screen.apps.removeAll(released);
            if (screen.apps.isEmpty()) {
                screen.emptySince = clock.now();
                clearPresentation(screen);
            }
            grantReady();
            return released(released, screen.apps);
        }
    }

    interface CloseDecision {
        void request(Runnable close);
    }

    Thread turnEnded(String session, String turnId, boolean successful) {
        return turnEnded(session, turnId, successful, null);
    }

    Thread turnEnded(String session, String turnId, boolean successful, CloseDecision decision) {
        try (CleanupWork.Held held = lock()) {
            if (!activeTurns.containsKey(session)) {
                // Its turn/started was never seen (a lost event, a reconnect). End only the
                // allocation this very turn requested and that no recorded turn holds; a newer
                // turn's screen, or one kept from an earlier turn, is not this turn's to end.
                DedicatedScreen lost = own(session);
                if (lost == null || turnId.isEmpty() || !lost.turnId.isEmpty() || !turnId.equals(lost.requestTurn))
                    return null;
                activeTurns.put(session, turnId);
                lost.turnId = turnId;
            }
            if (!turnId.equals(activeTurns.get(session))) return null;
            activeTurns.remove(session);
            DedicatedScreen screen = own(session);
            if (screen == null || !turnId.equals(screen.turnId) || !canComplete(screen))
                return turnEnded(session);

            screen.turnId = "";

            long policyRevision = screen.apps.isEmpty() ? -1 : jevCloseRevision();
            boolean handback = screen.completion == CompletionDisposition.RETURNED;
            // Waiting for the user is not "finished": no Jev close check for a handed-over screen.
            boolean forUser = screen.heldForUser;
            boolean retain = successful && (handback || screen.completion == CompletionDisposition.OPEN_ONLY
                    || screen.completion == CompletionDisposition.READ_ONLY);
            // Jev close keeps a screen only while it decides: a successful turn with a decision to
            // ask and a readable policy. A failed or stopped turn, an internal steer (no decision)
            // or an unreadable policy releases as with Jev off; nothing would ever close it otherwise.
            boolean jevDecides = successful && !handback && !forUser && decision != null
                    && policyRevision >= 0 && policyRevision != Long.MAX_VALUE;
            if (successful && !screen.releasing && !screen.apps.isEmpty()
                    && screen.presentationUntil > clock.now()) {
                screen.presentationReady = true;
                screen.presentationOnly = !retain;
                retainAfterTurn(screen);
                return null;
            }
            clearPresentation(screen);
            if (retain || jevDecides) {
                retainAfterTurn(screen);
                if (jevDecides) {
                    Object token = awaitDecision(screen);
                    long controlRevision = screen.controlRevision;
                    decision.request(() -> closeAfterDecision(session, token, controlRevision, policyRevision));
                }
                return null;
            }
            return turnEnded(session);
        }
    }

    private static boolean canComplete(DedicatedScreen screen) {
        return !screen.resumeRequired && !screen.closing && agentControls(screen);
    }

    private void retainAfterTurn(DedicatedScreen screen) {
        refusals.remove(screen.session);
        questions.remove(screen.session);
        Ticket ticket = pending(screen.session);
        if (ticket != null) withdraw(ticket);
        transition(screen, Retention.KEPT_AFTER_TURN);
    }

    private static long jevCloseRevision() {
        try {
            JSONObject policy = WorkspacePolicy.snapshot();
            return policy.getBoolean("jevCloseEnabled") ? policy.getLong("revision") : -1;
        } catch (Exception unavailable) {
            return Long.MAX_VALUE;
        }
    }

    private void closeAfterDecision(String session, Object token, long controlRevision, long policyRevision) {
        try (CleanupWork.Held held = lock()) {
            DedicatedScreen screen = own(session);
            if (screen == null || screen.closeDecision != token || activeTurns.containsKey(session)
                    || !canComplete(screen) || screen.controlRevision != controlRevision || sessionUnavailable(session)) return;
            transition(screen, Retention.DECISION_SETTLED);
            if (jevCloseRevision() == policyRevision && policyRevision != Long.MAX_VALUE)
                turnEnded(session);
        }
    }

    Thread turnEnded(String session) {
        try (CleanupWork.Held held = lock()) { activeTurns.remove(session); }
        DedicatedScreen screen = leave(session, false);
        if (screen == null) return null;
        // Named after the screen (one release per screen at a time) and its session.
        Thread release =
                new Thread(
                        () -> finishTurn(screen),
                        "dedicated-screens-release " + screen.key + " " + session);
        release.setDaemon(true);
        release.start();
        return release;
    }

    /** The caller holds the input lock for the same screen lease. */
    JSONObject present(String session, String key, String generation, int seconds) throws Exception {
        try (CleanupWork.Held held = lock()) {
            if (seconds < 10 || seconds > 1800) throw new IOException("INVALID_PRESENTATION_DURATION");
            DedicatedScreen screen = exactScreen(session, key, generation);
            if (!agentControls(screen) || screen.resumeRequired) throw agentPaused(screen);
            if (screen.apps.isEmpty()) throw new IOException("APPS_NOT_REQUESTED");
            requireAppsAllowed(screen);
            long durationMs = seconds * 1000L;
            screen.presentationUntil = clock.now() + durationMs;
            int epoch = ++screen.presentationEpoch;
            clock.after(durationMs, () -> expirePresentation(screen, epoch));
            return item(screen).put("presentationSeconds", seconds);
        }
    }

    void cancelPresentation(String session, String key, String generation, String allocationId) {
        try (CleanupWork.Held held = lock()) {
            DedicatedScreen screen = own(session);
            if (screen != null && screen.key.equals(key) && screen.generation.equals(generation)
                    && screen.allocationId.equals(allocationId))
                clearPresentation(screen);
        }
    }

    private static void clearPresentation(DedicatedScreen screen) {
        screen.presentationUntil = 0;
        screen.presentationReady = false;
        screen.presentationOnly = false;
        screen.presentationEpoch++;
    }

    private void expirePresentation(DedicatedScreen screen, int epoch) {
        try (CleanupWork.Held held = lock()) {
            if (screen.presentationEpoch != epoch || !ledger.contains(screen)
                    || screen.session == null || screen.releasing) return;
            boolean release = screen.presentationReady && screen.presentationOnly
                    && !activeTurns.containsKey(screen.session) && agentControls(screen) && !screen.resumeRequired;
            clearPresentation(screen);
            if (release) turnEnded(screen.session);
        }
    }

    /**
     * The session was archived or deleted. Neither it nor any session it spawned runs another turn,
     * so their screens and Apps are freed now, those the user has taken over too: there is nobody
     * left to give them back to. Asks Codex for a Codex session's spawned sessions (an agy session
     * spawns none), so it runs on a thread of its
     * own, never on the app-server pump; returns that thread.
     */
    Thread sessionGone(String session) {
        Thread gone =
                new Thread(
                        () -> {
                            Set<String> sessions;
                            try (CleanupWork.Held held41 = lock()) { sessions = knownFamily(session); }
                            try {
                                if (owners.codex(session))
                                    sessions.addAll(PhoneSubAgents.gone(codex, session));
                            } catch (Exception unknown) {
                                // Saved ancestry still identifies every session that acquired a screen.
                                warn.accept(
                                        "sessions spawned by an archived session not listed: "
                                                + unknown.getMessage());
                            }
                            Thread cleanup;
                            try (CleanupWork.Held held42 = lock()) { cleanup = freeFamily(sessions); }
                            try { cleanup.join(); }
                            catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
                        },
                        "dedicated-screens-gone " + session);
        gone.setDaemon(true);
        gone.start();
        return gone;
    }

    /** The caller holds the ledger lock; retire every family member before granting freed Apps. */
    private Thread freeFamily(Collection<String> sessions) {
        endingSessions.addAll(sessions);
        closedSubAgents.keySet().removeAll(sessions);
        List<DedicatedScreen> freed = new ArrayList<>();
        try {
            for (String session : sessions) {
                DedicatedScreen screen = leave(session, true);
                if (screen != null) freed.add(screen);
            }
        } finally {
            endingSessions.removeAll(sessions);
            grantReady();
        }
        Thread cleanup = new Thread(() -> {
            for (DedicatedScreen screen : freed) finishTurn(screen);
        }, "dedicated-screens-family-cleanup");
        cleanup.setDaemon(true);
        cleanup.start();
        return cleanup;
    }

    /**
     * Codex went away (stopped or restarting): no turn running now ever ends, so nothing else would
     * free their screens. Every screen closes, those the user has taken over too; every request in
     * line fails and no card holds Apps any more. Out of everyone's reach at once, closed on a
     * thread of its own (the caller holds NativeBridge's lock); returns that thread. A screen
     * already releasing ends idle and closes in idleMs.
     */
    Thread codexGone() {
        return codexGone(session -> false);
    }

    /**
     * As {@link #codexGone()}, except for sessions [keep] names: those do not run on Codex (direct agy
     * conversations, or ones whose owner cannot be read), so their turns, cards, line and screens stay.
     */
    Thread codexGone(java.util.function.Predicate<String> keep) {
        List<DedicatedScreen> closing = new ArrayList<>();
        try (CleanupWork.Held held43 = lock()) {
            codexRestarts++;
            // none is granted what another one frees on the way out
            for (Iterator<Ticket> it = waiting.iterator(); it.hasNext(); ) {
                Ticket t = it.next();
                if (keep.test(t.session)) continue;
                t.withdrawn = true;
                it.remove();
            }
            questions.keySet().removeIf(session -> !keep.test(session));
            refusals.keySet().removeIf(session -> !keep.test(session));
            activeTurns.keySet().removeIf(session -> !keep.test(session));
            for (DedicatedScreen screen : ledger)
                if (!screen.releasing && !keep.test(screen.session)) {
                    screen.releasing = true;
                    screen.occupancy = null;
                    closing.add(screen);
                }
            changed.signalAll();
        }
        Thread close =
                new Thread(
                        () -> {
                            for (DedicatedScreen screen : closing) closeScreen(screen);
                        },
                        "dedicated-screens-codex-gone");
        close.setDaemon(true);
        close.start();
        return close;
    }

    /**
     * Takes the session out of line and off its card, and marks its screen releasing for
     * finishTurn. Returns that screen, or null when it has none, or when the user has the screen
     * and evenTakenOver is false: the session keeps a screen it lent to the user.
     */
    private DedicatedScreen leave(String session, boolean evenTakenOver) { try (CleanupWork.Held held18 = lock()) {
        activeTurns.remove(session);
        refusals.remove(session);
        questions.remove(session);
        Ticket ticket = pending(session);
        if (ticket != null) withdraw(ticket);
        DedicatedScreen screen = own(session);
        if (screen == null) return null;
        clearPresentation(screen);
        if (screen.resumeRequired && !evenTakenOver) return null;
        screen.releasing = true;
        screen.occupancy = null;
        screen.turnId = "";
        transition(screen, Retention.LEAVING);
        return screen;
    } }

    private boolean finishTurn(DedicatedScreen screen) {
        return finishTurn(screen, null);
    }

    private boolean finishTurn(DedicatedScreen screen, String expectedAllocation) {
        CleanupWork.acquire(screen.input);
        try {
            if (CleanupWork.active()) {
                try (CleanupWork.Held held = lock()) {
                    if (!ledger.contains(screen) || !screen.releasing) return true;
                    if (expectedAllocation != null && !screen.allocationId.equals(expectedAllocation)) return true;
                }
                String state = host.removalState(screen.key, screen.generation);
                if (state.equals("gone") || state.equals("replaced")) {
                    releaseBrowser(screen, null);
                    try (CleanupWork.Held held = lock()) {
                        ledger.remove(screen); screen.apps.clear(); screen.handing.clear();
                        screen.session = null; grantReady();
                    }
                    return true;
                }
                if (!state.equals("current")) throw new IOException("SCREEN_HOST_UNVERIFIED");
            }
            // Once a close was attempted, retry that close: its previous error may have arrived
            // after the host exited. Never publish that uncertain physical screen as idle.
            String failure = screen.cleanupError;
            if (failure.isEmpty()) {
                for (int attempt = 0; attempt < 2; attempt++) {
                    try {
                        closeTasks(screen, null);
                        failure = "";
                        break;
                    } catch (Exception error) {
                        CleanupWork.rethrowTimeout(error);
                        failure = "task cleanup: " + error.getMessage();
                        warn.accept("dedicated screen " + screen.key + " " + failure);
                    }
                }
            }
            if (!failure.isEmpty()) {
                try {
                    // Retain the entry, Apps and capacity throughout the confirmed physical stop.
                    if (CleanupWork.active()) host.stopRemoval(screen.key, screen.generation);
                    else host.stop(screen.key, screen.generation);
                } catch (Exception error) {
                    CleanupWork.rethrowTimeout(error);
                    try (CleanupWork.Held held44 = lock()) {
                        screen.cleanupError = "SCREEN_CLEANUP_FAILED: task cleanup failed twice; "
                                + "host stop is unconfirmed: " + error.getMessage();
                    }
                    warn.accept("dedicated screen " + screen.key + " " + screen.generation
                            + " " + screen.cleanupError + "; retry in " + CLEANUP_RETRY_MS + "ms");
                    if (!CleanupWork.active()) clock.after(CLEANUP_RETRY_MS, () -> {
                        try (CleanupWork.Held held45 = lock()) {
                            if (!ledger.contains(screen) || !screen.releasing) return;
                        }
                        Thread retry = new Thread(() -> finishTurn(screen),
                                "dedicated-screens-retry-close " + screen.key);
                        retry.setDaemon(true);
                        retry.start();
                    });
                    return false;
                }
                try (CleanupWork.Held held46 = lock()) {
                    ledger.remove(screen);
                    screen.apps.clear();
                    screen.handing.clear();
                    screen.session = null;
                    screen.cleanupError = "";
                    grantReady();
                }
                return true;
            }
            try (CleanupWork.Held held47 = lock()) {
                screen.apps.clear();
                screen.handing.clear();
                screen.session = null;
                screen.releasing = false;
                // An archived session's screen is freed even while the user has it; the next
                // session gets it under the agent's control.
                screen.controlOwner = "agent";
                screen.review = null;
                screen.stopping = false;
                screen.resumeRequired = false;
                screen.lastError = "";
                wentIdle(screen);
                grantReady();
            }
            return true;
        } catch (Exception failure) {
            if (CleanupWork.active()) throw new CleanupWork.WaitFailed(failure);
            warn.accept("dedicated screen cleanup incomplete: " + failure);
            return false;
        } finally {
            screen.input.unlock();
        }
    }

    /**
     * The user closes the session's screen, after beginClose and a confirmed stop. Its tasks go
     * before the screen: closing a screen with tasks on it leaves empty entries in Recents. Codex
     * keeps a sub-agent (the broker cannot end one), so every turn a sub-agent starts from now on
     * is refused. subAgent: its parent and what to tell it, or null for a session that is not one.
     */
    void close(String session, String key, String generation, ParentNote subAgent)
            throws Exception {
        close(session, key, generation, subAgent, false);
    }

    void close(String session, String key, String generation, ParentNote subAgent,
            boolean confirmHostStopped) throws Exception {
        close(session, key, generation, null, subAgent, confirmHostStopped);
    }

    void close(String session, String key, String generation, String allocation, ParentNote subAgent,
            boolean confirmHostStopped) throws Exception {
        DedicatedScreen screen;
        Object occupancy = null;
        boolean retiring = false;
        try (CleanupWork.Held held48 = lock()) {
            screen = exactScreen(session, key, generation, allocation);
        }
        screen.input.lockInterruptibly();
        try {
            try (CleanupWork.Held held49 = lock()) {
                if (exactScreen(session, key, generation, allocation) != screen)
                    throw new IOException("SCREEN_BINDING_CHANGED");
                occupancy = screen.occupancy;
                screen.occupancy = null;
                retiring = true;
            }
            if (confirmHostStopped) {
                boolean live = true;
                try {
                    validate(screen);
                } catch (IOException unavailable) {
                    String state = host.removalState(screen.key, screen.generation);
                    if (!state.equals("gone") && !state.equals("replaced")) throw unavailable;
                    live = false;
                }
                if (live) {
                    closeTasks(screen, null);
                    host.stop(screen.key, screen.generation);
                } else releaseBrowser(screen, null);
            } else {
                try {
                    closeTasks(screen, null);
                } catch (Exception error) {
                    warn.accept("dedicated screen tasks not removed: " + error.getMessage());
                }
            }
            try (CleanupWork.Held held50 = lock()) {
                if (exactScreen(session, key, generation, allocation) != screen)
                    throw new IOException("SCREEN_BINDING_CHANGED");
                ledger.remove(screen);
                screen.occupancy = null;
                screen.closingOccupancy = null;
                screen.session = null;
                if (subAgent != null) closedSubAgents.put(session, subAgent);
                grantReady();
            }
        } finally {
            try (CleanupWork.Held held51 = lock()) {
                // A confirmed-close failure retains the same paused allocation for retry.
                if (retiring && ledger.contains(screen)) screen.occupancy = occupancy;
            }
            screen.input.unlock();
        }
        if (confirmHostStopped) return;
        try {
            host.stop(screen.key, screen.generation);
        } catch (Exception error) {
            warn.accept("closed dedicated screen not stopped: " + error.getMessage());
        }
    }

    /**
     * For a refused turn of a closed sub-agent: what to tell its parent, else null. Whoever woke it
     * (its parent, nearly always) runs a turn right now, and nothing else tells it why the
     * sub-agent never answers.
     */
    ParentNote closedNote(String session) { try (CleanupWork.Held held19 = lock()) {
        return closedSubAgents.get(session);
    } }

    /** The screen has just gone idle: unless a session takes it meanwhile, it closes in idleMs. */
    private void wentIdle(DedicatedScreen screen) {
        int spell = ++screen.timesIdle;
        clock.after(idleMs, () -> closeIfIdle(screen, spell));
    }

    /** Out of the ledger first, so nobody takes it while it closes. */
    private void closeIfIdle(DedicatedScreen screen, int spell) {
        try (CleanupWork.Held held52 = lock()) {
            if (screen.session != null || screen.timesIdle != spell || !ledger.remove(screen))
                return;
            screen.occupancy = null;
        }
        try {
            host.stop(screen.key, screen.generation);
        } catch (Exception error) {
            warn.accept("idle dedicated screen not closed: " + error.getMessage());
        }
    }

    /** For scripted tests: screens that go idle from now on close after ms. */
    void idleTimeout(long ms) throws IOException {
        if (ms <= 0) throw new IOException("INVALID_IDLE_TIMEOUT");
        idleMs = ms;
    }

    private static JSONObject released(List<String> released, Collection<String> held)
            throws Exception {
        return new JSONObject()
                .put("released", new JSONArray(released))
                .put("heldApps", new JSONArray(held));
    }

    /** Removes the tasks on the screen: those of these Apps, or every one if apps is null. */
    private void closeTasks(DedicatedScreen screen, Collection<String> apps) throws Exception {
        if (apps != null && apps.isEmpty()) return;
        releaseBrowser(screen, apps);
        for (PhoneTasks.Task t : tasks.list())
            if (t.displayId() == screen.display && (apps == null || apps.contains(t.packageName())))
                tasks.remove(t.id());
    }

    private static boolean holdsSurf(DedicatedScreen screen) {
        return screen.apps.contains(SURF_PACKAGE) || screen.handing.contains(SURF_PACKAGE);
    }

    /**
     * Tells Surf to drop the agent's leases on this allocation. Best effort: a Surf that cannot
     * confirm (locked user, hung or slow process) must not keep the screen's tasks or its cleanup
     * alive. The broker issues no further lease for the released Surf, and removing the task ends
     * Surf's activity on this display, which drops the agent's pages there.
     */
    private void releaseBrowser(DedicatedScreen screen, Collection<String> apps) {
        if (appRelease == null || screen.allocationId.isEmpty() || !holdsSurf(screen)
                || apps != null && !apps.contains(SURF_PACKAGE)) return;
        long revision;
        try (CleanupWork.Held held = lock()) {
            // Only the browser revision moves: queued turns and composer requests name the
            // control revision, and releasing Surf is not a control change.
            if (screen.releasing || screen.closing) revision = Long.MAX_VALUE;
            else revision = browserRevision(screen);
            if (revision != Long.MAX_VALUE) screen.browserReleases++;
        }
        try {
            appRelease.release(screen.allocationId, screen.userId, revision, apps);
        } catch (Exception unconfirmed) {
            warn.accept("Surf revocation not confirmed: " + unconfirmed.getMessage());
        }
    }

    /**
     * The UI list: occupied screens and failed turn-end cleanup. Normal releases and idle screens
     * are left out. packageName is read from Android when available, never guessed after failure.
     */
    JSONArray list() throws Exception {
        return list(null);
    }

    /** A single session's UI item; unrelated sessions need no Android or Codex inspection. */
    JSONArray list(String session) throws Exception {
        List<JSONObject> items = new ArrayList<>();
        List<Integer> displays = new ArrayList<>();
        List<Waiting> waiting = new ArrayList<>();
        List<Asking> asking = new ArrayList<>();
        try (CleanupWork.Held held53 = lock()) {
            for (DedicatedScreen screen : ledger) {
                if (screen.session == null || (screen.releasing && screen.cleanupError.isEmpty())) continue;
                if (session != null && !session.equals(screen.session)) continue;
                Question asks = screen.releasing ? null : questions.get(screen.session);
                Ticket waits = screen.releasing ? null : pending(screen.session);
                String blocked = waits == null ? null : blocker(waits);
                items.add(item(screen));
                displays.add(screen.display);
                if (asks != null) asking.add(new Asking(items.get(items.size() - 1), asks.text));
                else if (blocked != null)
                    waiting.add(
                            new Waiting(
                                    items.get(items.size() - 1),
                                    waits.apps.get(blocked),
                                    ahead(waits, blocked)));
            }
        }
        if (!waiting.isEmpty() || !asking.isEmpty()) {
            String language = systemLanguage.get();
            for (Waiting w : waiting)
                w.item.put("waitReason", waitReason(w.app, w.ahead, language));
            for (Asking a : asking) a.item.put("waitReason", userReason(a.text, language));
        }
        if (items.isEmpty()) return new JSONArray();
        Map<Integer, Set<String>> packages = new HashMap<>();
        for (int display : displays) packages.putIfAbsent(display, new LinkedHashSet<>());
        for (PhoneTasks.Task task : listedTasks(items)) {
            Set<String> onScreen = packages.get(task.displayId());
            if (onScreen != null) onScreen.add(task.packageName());
        }
        for (int i = 0; i < items.size(); i++) {
            JSONObject item = items.get(i);
            item.put("mainThreadId", mainSession(item.getString("threadId")));
            Set<String> onScreen = packages.get(displays.get(i));
            item.put("packageName", onScreen.isEmpty() ? "" : onScreen.iterator().next());
            item.put("taskPackages", new JSONArray(onScreen));
        }
        // A session can acquire another screen while its previous turn finishes cleanup.
        items.sort(Comparator.comparing(item -> item.optString("status").equals("cleanup_failed")));
        return new JSONArray(items);
    }

    /** A screen's UI list item from the ledger alone; list adds what Android and Codex know. */
    private JSONObject item(DedicatedScreen screen) throws Exception {
        Ticket waits = screen.releasing ? null : pending(screen.session);
        JSONObject item = screen.screenHandle()
                .json()
                .put("threadId", screen.session)
                .put("allocationId", screen.allocationId)
                .put("taskTitle", waits == null ? screen.taskTitle : waits.taskTitle)
                .put("label", "")
                .put("status", status(screen))
                .put("waitReason", JSONObject.NULL)
                .put("controlOwner", screen.controlOwner)
                .put("controlRevision", screen.controlRevision)
                .put("admitted", !screen.releasing)
                .put("homePreviewEligible", screen.session != null && !screen.releasing)
                .put("stopping", screen.stopping || screen.releasing)
                .put("resumeRequired", screen.resumeRequired)
                .put("presentationReady", screen.presentationReady)
                .put("presentationRemainingMs", Math.max(0, screen.presentationUntil - clock.now()))
                .put("canResume", screen.review == null && !screen.releasing
                        && !screen.controlOwner.equals("agent") && !screen.stopping)
                .put("lastError", screen.cleanupError.isEmpty() ? screen.lastError : screen.cleanupError);
        if (screen.review != null) item.put("review", new JSONObject(screen.review.toString()));
        if (!screen.cleanupError.isEmpty())
            item.put("heldApps", new JSONArray(screen.apps))
                    .put("cleanupRetryDelayMs", CLEANUP_RETRY_MS);
        return item;
    }

    /**
     * The session at the top of this one's spawn chain (itself unless it is a sub-agent), asked of
     * Codex once per session, outside the table lock: Codex answers through the app-server pump.
     * An agy session is its own main session and is never asked of Codex.
     * When Codex cannot tell, the session itself, and it is asked again next time.
     */
    private String mainSession(String session) {
        try (CleanupWork.Held held54 = lock()) {
            String known = mainSessions.get(session);
            if (known != null) return known;
        }
        String main = session;
        try {
            for (int depth = 0; depth < 8 && owners.codex(main); depth++) {
                String parent =
                        PhoneSubAgents.parent(
                                codex.call("thread/read", new JSONObject().put("threadId", main)));
                if (parent.isEmpty()) break;
                main = parent;
            }
        } catch (Exception unknown) {
            return session;
        }
        try (CleanupWork.Held held55 = lock()) {
            mainSessions.put(session, main);
            cached(session);
        }
        return main;
    }

    /** A UI list item waiting for an App: the App it waits for and how many are ahead of it. */
    private record Waiting(JSONObject item, String app, int ahead) {}

    /** A UI list item waiting for the user: its card's question or title. */
    private record Asking(JSONObject item, String text) {}

    private String status(DedicatedScreen screen) {
        if (!screen.cleanupError.isEmpty()) return "cleanup_failed";
        if (screen.stopping) return "stopping";
        if (screen.controlOwner.equals("user")) return "user_control";
        if (screen.review != null && screen.controlOwner.equals("paused")) return "awaiting_review";
        if (screen.controlOwner.equals("paused")) return "paused";
        if (questions.containsKey(screen.session)) return "waiting_for_user";
        if (pending(screen.session) != null) return "waiting_for_app";
        return screen.completion == CompletionDisposition.READY ? "ready" : "running";
    }

    /**
     * The waitReason sentences per system language: waiting for an App without and with people
     * ahead, then waiting for the user (the card's own words go after it, in whatever language the
     * session wrote them). A language not listed gets English. The App's own UI languages: English
     * and Chinese.
     */
    private static final Map<String, String[]> WAIT_TEXT =
            Map.of(
                    "en",
                    new String[] {
                        "Waiting for %s", "Waiting for %s, %d ahead", "Waiting for your answer: %s"
                    },
                    "zh",
                    new String[] {"在等%s", "在等%s，前面还有 %d 个", "在等你回答：%s"});

    /** waitReason for a request in line (docs/dedicated-screens-ui-fields.md). */
    private static JSONObject waitReason(String app, int ahead, String language) throws Exception {
        String[] text = WAIT_TEXT.getOrDefault(language, WAIT_TEXT.get("en"));
        return new JSONObject()
                .put("code", "WAITING_FOR_APP")
                .put(
                        "text",
                        ahead == 0
                                ? String.format(Locale.ROOT, text[0], app)
                                : String.format(Locale.ROOT, text[1], app, ahead));
    }

    /** waitReason for a card waiting for the user (docs/dedicated-screens-ui-fields.md). */
    private static JSONObject userReason(String text, String language) throws Exception {
        String[] sentences = WAIT_TEXT.getOrDefault(language, WAIT_TEXT.get("en"));
        return new JSONObject()
                .put("code", "WAITING_FOR_USER")
                .put("text", String.format(Locale.ROOT, sentences[2], text));
    }

    /**
     * screen_status, straight from the ledger and the waiting room: who uses each screen, who holds
     * each App and how many wait for it. Releasing screens are unavailable, never idle;
     * failed cleanup stays visible without inspecting Android tasks.
     */
    JSONObject status(String session) throws Exception {
        int max = WorkspacePolicy.snapshot().getInt("maxActiveScreens");
        List<JSONObject> screens = new ArrayList<>();
        List<Integer> displays = new ArrayList<>();
        Map<String, JSONObject> apps = new LinkedHashMap<>();
        int idle = 0;
        try (CleanupWork.Held held56 = lock()) {
            for (DedicatedScreen screen : ledger) {
                for (String pkg : screen.apps) app(apps, pkg).put("heldBy", screen.session);
                if (screen.session == null && !screen.releasing) idle++;
                if (screen.session == null || (screen.releasing && screen.cleanupError.isEmpty())) continue;
                Ticket waits = screen.releasing ? null : pending(screen.session);
                screens.add(
                        new JSONObject()
                                .put("threadId", screen.session)
                                .put(
                                        "taskTitle",
                                        waits == null ? screen.taskTitle : waits.taskTitle)
                                .put("status", status(screen))
                                .put("lastError", screen.cleanupError)
                                .put("cleanupRetryDelayMs", screen.cleanupError.isEmpty() ? 0 : CLEANUP_RETRY_MS)
                                .put("reclaimable", reclaimable(screen)));
                displays.add(screen.display);
            }
            for (Ticket t : waiting)
                for (String pkg : t.apps.keySet()) {
                    JSONObject app = app(apps, pkg);
                    app.put("waiting", app.getInt("waiting") + 1);
                }
        }
        Map<Integer, String> top = topApps(listedTasks(screens));
        for (int i = 0; i < screens.size(); i++)
            screens.get(i).put("topApp", top.getOrDefault(displays.get(i), ""));
        return new JSONObject()
                .put("you", session)
                .put("maxScreens", max)
                .put("idleScreens", idle)
                .put("screens", new JSONArray(screens))
                .put("apps", new JSONArray(apps.values()));
    }

    private static JSONObject app(Map<String, JSONObject> apps, String pkg) throws Exception {
        JSONObject app = apps.get(pkg);
        if (app == null) {
            app = new JSONObject().put("packageName", pkg).put("heldBy", JSONObject.NULL);
            apps.put(pkg, app.put("waiting", 0));
        }
        return app;
    }

    /** The App of each display's top task. */
    private static Map<Integer, String> topApps(List<PhoneTasks.Task> now) {
        Map<Integer, String> top = new HashMap<>();
        for (PhoneTasks.Task t : now) top.putIfAbsent(t.displayId(), t.packageName());
        return top;
    }

    /** Cleanup failures stay queryable even when Android cannot report the current pages. */
    private List<PhoneTasks.Task> listedTasks(List<JSONObject> items) throws Exception {
        if (items.stream().allMatch(item -> item.optString("status").equals("cleanup_failed")))
            return List.of();
        try {
            return tasks.list();
        } catch (Exception unavailable) {
            if (items.stream().noneMatch(item -> item.optString("status").equals("cleanup_failed")))
                throw unavailable;
            return List.of();
        }
    }

    private DedicatedScreen allowed(String session, Use use, String pkg) throws Exception {
        DedicatedScreen screen = own(session);
        if (screen == null) throw new IOException("APPS_NOT_REQUESTED: call request_apps first");
        boolean readOnly = use == Use.LOOK || use == Use.LOOK_HELD;
        if (!readOnly && !agentControls(screen)) throw agentPaused(screen);
        if (!readOnly && screen.apps.isEmpty())
            throw new IOException("APPS_NOT_REQUESTED: call request_apps first");
        if (use.requiresNamedApp() && !screen.apps.contains(pkg)) throw new IOException("APP_NOT_HELD");
        if (use != Use.LOOK) requireAppsAllowed(screen);
        return screen;
    }

    private DedicatedScreen own(String session) {
        for (DedicatedScreen screen : ledger)
            if (session.equals(screen.session) && !screen.releasing) return screen;
        return null;
    }

    private DedicatedScreen idle(String session) {
        for (DedicatedScreen screen : ledger)
            if (screen.session == null && !screen.releasing) {
                screen.session = session;
                screen.review = null;
                screen.occupancy = new Object();
                screen.allocationId = UUID.randomUUID().toString();
                screen.turnId = activeTurns.getOrDefault(session, "");
                transition(screen, Retention.ALLOCATED);
                screen.emptySince = NEVER;
                return screen;
            }
        return null;
    }

    /**
     * At the limit: a screen whose session holds no App and waits for none, 30 seconds after it let
     * its last App go, goes to this session; null if there is none. Its tasks are gone already. A
     * screen taken over is never taken: the user is using it.
     */
    private DedicatedScreen reclaim(String session) {
        for (DedicatedScreen screen : ledger)
            if (reclaimable(screen)) {
                screen.session = session;
                screen.occupancy = new Object();
                screen.allocationId = UUID.randomUUID().toString();
                screen.turnId = activeTurns.getOrDefault(session, "");
                transition(screen, Retention.ALLOCATED);
                screen.emptySince = NEVER;
                return screen;
            }
        return null;
    }

    private boolean reclaimable(DedicatedScreen screen) {
        return screen.session != null
                && !screen.releasing
                && screen.apps.isEmpty()
                && screen.handing.isEmpty()
                && pending(screen.session) == null
                && !screen.resumeRequired
                && clock.now() - screen.emptySince >= HOLD_MS;
    }

    /** The session's request still in line (or starting its screen), if any. */
    private Ticket pending(String session) {
        for (Ticket t : waiting) if (t.session.equals(session)) return t;
        return null;
    }
}
