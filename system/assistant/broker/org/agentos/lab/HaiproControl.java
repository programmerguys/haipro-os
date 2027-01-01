package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Wires the HaiPro work-item board, heartbeat, remote-node bridge, personal asset library,
 * daily-brief context and hot update ({@code ota/*}, see {@link OtaUpdateManager}) into the broker. One entry point,
 * the `haipro` native op, serves every caller (ambient perception routing, {@code ambient/*}, see {@link AmbientEventHub}, too); NativeBridge admits only root, system and shell (the Agent
 * and ADB), and the open-access provider maps `workitems/*`, `heartbeat/*`, `remote/*`, `delegate/*`, `assets/*`,
 * `pulse/*` and `goals/*` (the owner's life pulse and long-term goals, see {@link PulseStore} and {@link GoalStore}),
 * `sessions/*` (looking up and managing conversations: list, read, create, send, stop, rename, archive, unarchive,
 * delete; see {@link SessionDirectory}),
 * `screen/*` (the Unified Screen Hub over this phone's background screen and opted-in Macs, see {@link ScreenHubManager}),
 * `inkboard/*` (the owner's step-by-step ink boards the HaiPro InkBoard app plays, see {@link InkboardStore}),
 * `projects/*` (v2.0 Projects / Supervisors: isolated project conversations and their work, see {@link ProjectSupervisorStore}),
 * `github/*` (the phone's own GitHub PR / review / CI watcher for the Bots' repositories and its read-only token, see {@link GitHubPoller}),
 * `daily/*` (HaiPro Daily: issues, feedback and sources, see {@link DailyStore}), `engine/*` (which runtime new
 * conversations start on, agy or the phone's own T3 Engine, see {@link T3EngineManager}) and `brief/*` to it behind the
 * `taku.root` scope, so an ordinary third-party app reaches none of it unless the user granted root access
 * in the App Permission Center.
 *
 * <p>State lives under {@code <runtime>/haipro/} as owner-only files: {@code workitems.json} (board and
 * heartbeat), {@code remote.json} (dispatches and replay guard) and the root-written node config
 * {@code remote-nodes.json}, {@code pulse.json} (the owner's life pulse, `pulse/*`), {@code goals.json} (long-term
 * goals, `goals/*`), {@code assets.json} (facts, cards, places, the owner's profile) with {@code soul.md}
 * (the owner's persona for the assistant), {@code daily.json} (HaiPro Daily), {@code engine.json} with
 * {@code t3-threads.json} (the engine switch and the T3-owned conversations), {@code inkboards.json} (ink boards), {@code supervisors.json} (Projects) and {@code connect/identity.json} (the Taku Connect device
 * key and its registrations). A heartbeat timer checks the cron schedule every 15 seconds; a separate poll
 * timer pulls the event queues of nodes configured with {@code pollSeconds}, so network waits never delay
 * the heartbeat.
 *
 * <p>The agent-app's screen workspace reaches {@link ScreenHubManager#GUI_OPERATIONS} through the signed Agent gateway
 * (gateway action `screens`). Apps the owner keeps are native Android APKs (taku-app-development), not hosted pages.
 */
final class HaiproControl {
    /** The actions this class serves itself. {@link #ACTIONS} adds the Live-OS families ({@link LiveOsFamilies}). */
    static final Set<String> CORE_ACTIONS = Set.of("workitems/list", "workitems/get", "workitems/add", "workitems/update", "workitems/done",
            "heartbeat/status", "heartbeat/evaluate", "heartbeat/configure",
            "remote/nodes", "remote/tasks", "remote/dispatch", "remote/ingest", "remote/connect/identity", "remote/events/poll",
            "assets/facts/upsert", "assets/facts/list", "assets/facts/retire",
            "assets/cards/upsert", "assets/cards/get", "assets/cards/list", "assets/cards/search", "assets/cards/delete",
            "assets/places/upsert", "assets/places/list", "assets/places/delete",
            "assets/soul/get", "assets/soul/set", "assets/profile/get", "assets/profile/set", "assets/profile/node",
            "brief/context",
            "daily/front", "daily/editions/list", "daily/editions/get", "daily/editions/publish", "daily/editions/seal", "daily/editions/delete",
            "daily/feedback/set", "daily/feedback/list", "daily/sources/list", "daily/sources/add", "daily/sources/update", "daily/sources/remove",
            "ota/config", "ota/check", "ota/apply", "ota/status",
            "ambient/config", "ambient/ingest", "ambient/recent", "ambient/main-thread",
            "delegate/nodes", "delegate/start", "delegate/status", "delegate/list", "delegate/cancel",
            "delegate/send", "delegate/events", "delegate/cleanup", "delegate/capabilities", "delegate/adopt",
            "sessions/list", "sessions/read", "sessions/create", "sessions/send", "sessions/stop", "sessions/rename",
            "sessions/archive", "sessions/unarchive", "sessions/delete",
            "screen/list", "screen/snapshot", "screen/screenshot", "screen/click", "screen/type", "screen/press", "screen/scroll", "screen/launch",
            "pulse/get", "pulse/set",
            "goals/list", "goals/get", "goals/add", "goals/update", "goals/pause", "goals/resume", "goals/complete", "goals/delete",
            "inkboard/list", "inkboard/get", "inkboard/check", "inkboard/save", "inkboard/archive", "inkboard/unarchive", "inkboard/delete",
            "engine/status", "engine/set",
            "projects/list", "projects/create", "projects/update", "projects/delete", "projects/tasks", "projects/overview",
            "artifacts/publish", "artifacts/mark", "artifacts/list", "artifacts/read", "files/read",
            "github/status", "github/config", "github/token/set", "github/token/clear",
            "invoke", "bundles/status", "bundles/reload", "rollback/get", "rollback/check", "rollback/raise",
            BotEventTriggerRouter.ACTION);
    /** Every `haipro` action: {@link #CORE_ACTIONS} and the Live-OS families, whether or not a family is installed. */
    static final Set<String> ACTIONS = union(CORE_ACTIONS, LiveOsFamilies.ACTIONS);
    static final int BRIEF_ITEMS = 10, BRIEF_CONTACTS = 5, BRIEF_CONTACT_DAYS = 30;
    static final String CHAT_SEND_TOPIC = "chat.send";
    static final int CHAT_SEND_MAX_TEXT = 8000, CHAT_SEND_MAX_LABEL = 80;

    private static volatile HaiproControl shared;
    final WorkItemStore items;
    final HeartbeatEvaluator heartbeat;
    final RemoteNodeBridge remote;
    final PersonalAssetStore assets;
    /** HaiPro hot update (`ota/*`, and `ota.apply` events from push-enabled nodes); null when unavailable. */
    volatile OtaUpdateManager ota;
    /** Delegated agent work on the owner's machines (`delegate/*`, and `delegate.result` events); null when unavailable. */
    volatile RemoteDelegateManager delegates;
    /** Looking up and managing this phone's and the owner's machines' conversations (`sessions/*`); null when unavailable. */
    volatile SessionDirectory sessions;
    /** The Unified Screen Hub (`screen/*`); its `local:bg` driver is attached by TaskBroker on the device. */
    volatile ScreenHubManager screens;
    /** HaiPro Daily (`daily/*`, see {@link DailyStore}); null when unavailable. */
    volatile DailyStore daily;
    /** The owner's ink boards (`inkboard/*`, see {@link InkboardStore}); null when unavailable. */
    volatile InkboardStore inkboards;
    /** HaiPro ambient perception hub (`ambient/*`, see {@link AmbientEventHub}); null when unavailable. */
    volatile AmbientEventHub ambient;
    /** The owner's life pulse (`pulse/*`, see {@link PulseStore}); null when unavailable. */
    volatile PulseStore pulse;
    /** The owner's long-term goals (`goals/*`, see {@link GoalStore}); null when unavailable. */
    volatile GoalStore goals;
    /** The engine switch and T3-owned conversations (`engine/*`, see {@link T3EngineManager}); null when unavailable. */
    volatile T3EngineManager engine;
    /** v2.0 Projects / Supervisors (`projects/*`, see {@link ProjectSupervisorStore}); null when unavailable. */
    volatile ProjectSupervisorStore projects;
    /** Each project's own heartbeat ({@link SupervisorPulseScheduler}), run from the heartbeat timer; null without projects. */
    volatile SupervisorPulseScheduler projectPulses;
    /** The Bots' event triggers ({@link BotEventTriggerRouter}, `projects/trigger-event`); null without projects. */
    volatile BotEventTriggerRouter botTriggers;
    /** Durable Artifact deliverables and controlled read-only file access (`artifacts/*`, `files/read`); null when unavailable. */
    volatile ArtifactStore artifacts;
    /** The GitHub PR / review / CI watcher (`github/*`, see {@link GitHubPoller}); null when unavailable. */
    volatile GitHubPoller github;
    /** Hot-reloaded rule bundles (`bundles/*`, RCU snapshots, see {@link RuleBundleRegistry}); null when unavailable. */
    volatile RuleBundleRegistry bundles;
    /** The broker-held anti-downgrade floor (`rollback/*`, see {@link RollbackIndexStore}); null when unavailable. */
    volatile RollbackIndexStore rollback;
    /** The versioned general instruction bus (`invoke`, see {@link InvokeBus}): always present, rules optional. */
    final InvokeBus invokeBus = new InvokeBus(() -> bundles, ACTIONS);
    private final RemoteNodeBridge.Publisher publisher;
    private final ZoneId zone;

    private static Set<String> union(Set<String> a, Set<String> b) {
        Set<String> all = new HashSet<>(a);
        all.addAll(b);
        if (all.size() != a.size() + b.size()) throw new IllegalStateException("HAIPRO_ACTIONS_OVERLAP");
        return Set.copyOf(all);
    }

    HaiproControl(WorkItemStore items, HeartbeatEvaluator heartbeat, RemoteNodeBridge remote, RemoteNodeBridge.Publisher publisher) {
        this(items, heartbeat, remote, publisher, null, ZoneId.systemDefault());
    }

    HaiproControl(WorkItemStore items, HeartbeatEvaluator heartbeat, RemoteNodeBridge remote, RemoteNodeBridge.Publisher publisher,
                  PersonalAssetStore assets, ZoneId zone) {
        this.items = items;
        this.heartbeat = heartbeat;
        this.remote = remote;
        this.publisher = publisher;
        this.assets = assets;
        this.zone = zone;
        if (remote != null) remote.addEventHook(this::onRemoteChatSend);
    }

    /** Called once by TaskBroker after the event bus. A failure leaves these calls unavailable, not the broker. */
    static synchronized void install(File directory) {
        if (shared != null) return;
        tasksDir = new File(directory.getAbsoluteFile().getParentFile(), "tasks");
        try {
            WorkItemStore items = new WorkItemStore(new HaiproStateFile(directory, "workitems", WorkItemStore.VERSION), System::currentTimeMillis);
            ConnectRelayTransport connect = new ConnectRelayTransport(new File(directory, "connect"), RemoteNodeBridge.HTTP, System::currentTimeMillis);
            RemoteNodeBridge remote = new RemoteNodeBridge(RemoteNodeBridge.file(new File(directory, "remote-nodes.json")), System::getenv,
                    new HaiproStateFile(directory, "remote", RemoteNodeBridge.VERSION), RemoteNodeBridge.HTTP, System::currentTimeMillis, items, connect);
            RemoteNodeBridge.Publisher bus = (source, fields) -> ProactiveEventSources.publish(ProactiveEvents.shared().bus,
                    ProactiveEventSources.BROKER, source, fields, System.currentTimeMillis());
            PersonalAssetStore assets = new PersonalAssetStore(new HaiproStateFile(directory, "assets", PersonalAssetStore.VERSION), System::currentTimeMillis,
                    new PersonalAssetStore.SoulFile(new File(directory, "soul.md")));
            shared = new HaiproControl(items, new HeartbeatEvaluator(items, ZoneId.systemDefault()), remote, bus, assets, ZoneId.systemDefault());
            try { shared.attachDaily(new DailyStore(new HaiproStateFile(directory, "daily", DailyStore.VERSION), System::currentTimeMillis, ZoneId.systemDefault())); }
            catch (Exception unavailable) { System.err.println("HaiPro daily unavailable: " + unavailable.getMessage()); }
            try { shared.attachOta(OtaUpdateManager.obtain(directory)); }
            catch (Exception unavailable) { System.err.println("HaiPro OTA unavailable: " + unavailable.getMessage()); }
            try {
                shared.attachDelegates(new RemoteDelegateManager(new HaiproStateFile(directory, "delegates", RemoteDelegateManager.VERSION), remote,
                        bus, (thread, timeoutMs, note) -> RemoteDelegateManager.busWaker(ProactiveEvents.shared().bus).arm(thread, timeoutMs, note),
                        System::currentTimeMillis));
            } catch (Exception unavailable) { System.err.println("HaiPro delegate unavailable: " + unavailable.getMessage()); }
            // <runtime>/haipro -> <runtime>/agent-view: the chat projection the conversation list reads.
            shared.attachSessions(new SessionDirectory(new File(directory.getAbsoluteFile().getParentFile(), "agent-view"), remote));
            shared.attachScreens(new ScreenHubManager(remote, System::currentTimeMillis));
            try { shared.pulse = new PulseStore(new HaiproStateFile(directory, "pulse", PulseStore.VERSION), System::currentTimeMillis); }
            catch (Exception unavailable) { System.err.println("HaiPro pulse unavailable: " + unavailable.getMessage()); }
            try { shared.goals = new GoalStore(new HaiproStateFile(directory, "goals", GoalStore.VERSION), System::currentTimeMillis); }
            catch (Exception unavailable) { System.err.println("HaiPro goals unavailable: " + unavailable.getMessage()); }
            try {
                shared.attachEngine(new T3EngineManager(new HaiproStateFile(directory, "engine", T3EngineManager.VERSION),
                        new HaiproStateFile(directory, "t3-threads", T3EngineManager.VERSION), null, System::currentTimeMillis));
            } catch (Exception unavailable) { System.err.println("HaiPro engine switch unavailable: " + unavailable.getMessage()); }
            try { shared.attachProjects(new ProjectSupervisorStore(new HaiproStateFile(directory, "supervisors", ProjectSupervisorStore.VERSION), System::currentTimeMillis)); }
            catch (Exception unavailable) { System.err.println("HaiPro projects unavailable: " + unavailable.getMessage()); }
            try {
                GitHubPoller poller = new GitHubPoller(new HaiproStateFile(directory, GitHubPoller.STATE_NAME, GitHubPoller.VERSION),
                        new GitHubPoller.TokenStore(new File(directory, "secrets")), GitHubPoller.HTTP, System::currentTimeMillis, GitHubPoller.API);
                shared.attachGithub(poller);
                poller.start();
            } catch (Exception unavailable) { System.err.println("HaiPro GitHub poller unavailable: " + unavailable.getClass().getSimpleName()); }
            try { shared.attachInkboards(new InkboardStore(new HaiproStateFile(directory, "inkboards", InkboardStore.VERSION), System::currentTimeMillis)); }
            catch (Exception unavailable) { System.err.println("HaiPro ink boards unavailable: " + unavailable.getMessage()); }
            try { shared.attachArtifacts(new ArtifactStore(new File("/data/local/agentos/artifacts"), remote, System::currentTimeMillis)); }
            catch (Exception unavailable) { System.err.println("HaiPro artifacts unavailable: " + unavailable.getMessage()); }
            try { shared.attachBundles(new RuleBundleRegistry(new File(directory, "bundles"), System::currentTimeMillis)); }
            catch (Exception unavailable) { System.err.println("HaiPro rule bundles unavailable: " + unavailable.getMessage()); }
            try { shared.rollback = new RollbackIndexStore(RollbackIndexStore.DEFAULT_DIR, System::currentTimeMillis); }
            catch (Exception unavailable) { System.err.println("HaiPro rollback index unavailable: " + unavailable.getMessage()); }
            try {
                ProactiveEventBus events = null;
                try { events = ProactiveEvents.shared().bus; }
                catch (IOException busUnavailable) { System.err.println("HaiPro ambient: event bus unavailable, recording only"); }
                AmbientEventStore ambientState = new AmbientEventStore(new HaiproStateFile(directory, "ambient", AmbientEventStore.VERSION), System::currentTimeMillis);
                shared.attachAmbient(new AmbientEventHub(ambientState, events, ZoneId.systemDefault()));
            } catch (Exception unavailable) { System.err.println("HaiPro ambient unavailable: " + unavailable.getMessage()); }
        } catch (Exception unavailable) {
            System.err.println("HaiPro work items unavailable: " + unavailable.getMessage());
            return;
        }
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "haipro-heartbeat");
            thread.setDaemon(true);
            return thread;
        });
        timer.scheduleWithFixedDelay(HaiproControl::tickShared, 15, 15, TimeUnit.SECONDS);
        ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "haipro-remote-poll");
            thread.setDaemon(true);
            return thread;
        });
        poller.scheduleWithFixedDelay(HaiproControl::pollShared, 20, 15, TimeUnit.SECONDS);
        // Live-OS families (policy/*, shell/*, state/*, hotpatch/*, evolve/*): each one is optional and isolated.
        try { LiveOsFamilies.install(directory); }
        catch (RuntimeException | LinkageError unavailable) { System.err.println("HaiPro Live-OS unavailable: " + unavailable); }
        try { GlassesActions.attachContextSource(shared::buildGlassesStartupContext); }
        catch (RuntimeException | LinkageError unavailable) { System.err.println("HaiPro glasses context hook unavailable: " + unavailable); }
        try { GlassesActions.attachDispatchHandler(shared::dispatchFromGlasses); }
        catch (RuntimeException | LinkageError unavailable) { System.err.println("HaiPro glasses dispatch hook unavailable: " + unavailable); }
    }

    static void pollShared() {
        HaiproControl value = shared;
        if (value == null) return;
        try { value.remote.pollDue(value.publisher); }
        catch (Exception failure) { System.err.println("HaiPro remote poll: " + failure.getMessage()); }
        RemoteDelegateManager delegates = value.delegates;
        if (delegates != null) delegates.tick();
        OtaUpdateManager ota = value.ota;
        try { if (ota != null) ota.retryReport(); }
        catch (Exception failure) { System.err.println("HaiPro OTA report: " + failure.getMessage()); }
    }

    /**
     * Connects the hot-update engine to the remote bridge both ways: an `ota.apply` event a configured node
     * sent (verified, first seen) reaches {@link OtaUpdateManager#onRemoteEvent}, and the push result goes
     * back to that node as an {@link OtaUpdateManager#REPORT_TASK} dispatch.
     */
    void attachOta(OtaUpdateManager manager) {
        ota = manager;
        remote.addEventHook(manager::onRemoteEvent);
        manager.setReporter((nodeId, result) -> remote.dispatch(new JSONObject().put("nodeId", nodeId)
                .put("task", OtaUpdateManager.REPORT_TASK).put("input", result)));
    }

    /** Loads the rule bundles once and keeps them hot (watcher thread); readers never block on a reload. */
    void attachBundles(RuleBundleRegistry registry) throws Exception {
        registry.reload();
        bundles = registry;
        registry.startWatching();
    }

    /**
     * Trusted direct-message channel ({@code chat.send}) from a configured remote node:
     * verified and deduped by {@link RemoteNodeBridge}, completely bypassing {@code ambient.json}.
     * Routes to Single Chat ({@code main}), a Bot/Project ({@code project:<id-or-name>}), or a
     * local conversation ({@code conversation:<id>}). Never throws or blocks the consumer thread.
     */
    void onRemoteChatSend(String nodeId, JSONObject event) {
        if (event == null || !CHAT_SEND_TOPIC.equals(event.optString("topic"))) return;
        try {
            JSONObject data = event.optJSONObject("data");
            if (data == null) return;
            String rawText = data.optString("text", "").trim();
            if (rawText.isEmpty()) return;
            if (rawText.length() > CHAT_SEND_MAX_TEXT) rawText = rawText.substring(0, CHAT_SEND_MAX_TEXT);
            String target = data.optString("target", "main").trim();
            if (target.isEmpty()) target = "main";
            String sender = cleanChatLabel(data.optString("sender", ""));
            String fromNode = cleanChatLabel(nodeId);
            String prefix;
            if (!fromNode.isEmpty() && !sender.isEmpty()) prefix = "[来自 " + fromNode + " · " + sender + "] ";
            else if (!sender.isEmpty()) prefix = "[来自 " + sender + "] ";
            else if (!fromNode.isEmpty()) prefix = "[来自 " + fromNode + "] ";
            else prefix = "";
            String prompt = prefix + rawText;
            SessionDirectory directory = sessions;
            if (directory == null) {
                System.err.println("HaiPro chat.send: sessions unavailable");
                return;
            }
            String conversationId;
            boolean requireIndexed = false;
            if ("main".equals(target)) {
                conversationId = mainThreadId();
                if ((conversationId == null || conversationId.isEmpty()) && ambient != null) {
                    conversationId = ambient.store.config().optString("targetThreadId");
                }
                if (conversationId == null || conversationId.isEmpty()) {
                    System.err.println("HaiPro chat.send: main thread unknown");
                    return;
                }
            } else if (target.startsWith("project:")) {
                String ref = target.substring("project:".length()).trim();
                ProjectSupervisorStore store = projects;
                if (ref.isEmpty() || store == null) {
                    System.err.println("HaiPro chat.send: project store unavailable or empty ref");
                    return;
                }
                JSONObject project = store.findByIdOrName(ref);
                if (project == null) {
                    System.err.println("HaiPro chat.send: project not found: " + cleanChatLabel(ref));
                    return;
                }
                conversationId = project.optString("conversationId");
                if (conversationId.isEmpty()) {
                    System.err.println("HaiPro chat.send: project has no conversation: " + project.optString("id"));
                    return;
                }
            } else if (target.startsWith("conversation:")) {
                conversationId = target.substring("conversation:".length()).trim();
                if (conversationId.isEmpty()) return;
                requireIndexed = true;
            } else {
                System.err.println("HaiPro chat.send: unsupported target: " + cleanChatLabel(target));
                return;
            }
            JSONObject sent = directory.sendDirect(conversationId, prompt, requireIndexed);
            System.err.println("HaiPro chat.send: queued " + sent.optString("taskId")
                    + " -> " + conversationId + " (target=" + cleanChatLabel(target) + ", node=" + fromNode + ")");
        } catch (Exception failure) {
            System.err.println("HaiPro chat.send (node " + nodeId + "): " + failure.getMessage());
        }
    }

    static String cleanChatLabel(String raw) {
        if (raw == null) return "";
        StringBuilder out = new StringBuilder(Math.min(raw.length(), CHAT_SEND_MAX_LABEL));
        boolean space = false;
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch < 32 || ch == 127 || Character.isWhitespace(ch)) {
                if (out.length() > 0) space = true;
                continue;
            }
            if (space) {
                if (out.length() >= CHAT_SEND_MAX_LABEL) break;
                out.append(' ');
                space = false;
            }
            if (out.length() >= CHAT_SEND_MAX_LABEL) break;
            out.append(ch);
        }
        return out.toString().trim();
    }

    /** Connects delegated work to the remote bridge: a verified `delegate.result` event closes its task and wakes Single Chat. */
    void attachDelegates(RemoteDelegateManager manager) {
        delegates = manager;
        manager.projects = projects;
        remote.addEventHook(manager::onRemoteEvent);
        // Reactive wakeup: every closed turn also reaches the main single chat through the ambient hub (read live, so
        // a hub attached later, or a new main conversation, applies at once).
        manager.mainThread = this::mainThreadId;
        manager.mainWaker = event -> {
            // Single Chat's delegated results may also wake a Bot with a `delegate` trigger (a Bot's own runs never get here).
            BotEventTriggerRouter router = botTriggers;
            if (router != null) {
                JSONObject copy = new JSONObject(event.toString());
                JSONObject meta = copy.optJSONObject("metadata");
                if (meta != null && meta.optString("projectId").isEmpty()) {
                    String botId = callerProjectId(meta.optString("threadId"));
                    if (botId == null) botId = callerProjectId(meta.optString("conversationId"));
                    if (botId != null) meta.put("projectId", botId);
                }
                router.observeDelegate(copy);
            }
            AmbientEventHub hub = ambient;
            if (hub == null) return new JSONObject().put("action", "recorded").put("undelivered", "ambient_unavailable");
            return hub.deliverTaskResult(event);
        };
    }

    void attachSessions(SessionDirectory directory) {
        // Archive/delete never touch the main single chat, and it never sends to or stops itself: the ambient hub's record.
        directory.mainThread = this::mainThreadId;
        sessions = directory;
    }

    /** The main single chat's conversation, as the Assistant last reported it (`ambient/main-thread`); null when unknown. */
    String mainThreadId() {
        AmbientEventHub hub = ambient;
        if (hub == null) return null;
        try { return hub.store.mainThread(); }
        catch (Exception unreadable) { return null; }
    }

    void attachScreens(ScreenHubManager hub) { screens = hub; }

    void attachDaily(DailyStore store) { daily = store; }
    /** Also makes [manager] the one the conversation routing points ask ({@link T3EngineManager#shared()}). */
    void attachEngine(T3EngineManager manager) {
        // The main single chat follows the switch (Phase 2C): T3 needs to know which conversation it is and the
        // owner's personal block its turns carry, both read live, so a later main chat or soul edit applies at once.
        if (manager != null) {
            manager.mainThread = this::mainThreadId;
            manager.personalContext = this::personalContext;
            manager.projectContext = this::projectContext;
        }
        engine = manager;
        T3EngineManager.install(manager);
    }
    void attachInkboards(InkboardStore store) { inkboards = store; }

    void attachArtifacts(ArtifactStore store) { artifacts = store; }

    /**
     * Connects the GitHub watcher to the Bots, both read live (projects attached later apply at once): it polls the
     * repositories active Bots watch, and every change it finds goes to the Bots' event triggers, where each Bot that
     * watches the repository (or has a matching `github` trigger) is woken in its own conversation.
     */
    void attachGithub(GitHubPoller poller) {
        github = poller;
        if (poller == null) return;
        poller.repos = () -> {
            ProjectSupervisorStore store = projects;
            return store == null ? new java.util.TreeMap<>() : store.watchedGithubRepos();
        };
        poller.sink = event -> {
            BotEventTriggerRouter router = botTriggers;
            if (router != null) router.route(event, null);
        };
    }

    /**
     * Connects Projects to what they aggregate and route: each project's own conversation is opened through
     * {@code sessions/create} (titled with the project's name), its delegated runs come from {@link RemoteDelegateManager}
     * (which wakes the project's conversation for them), and its local turns from the chat projection. Everything is read
     * live, so a session runtime or delegate manager attached later applies at once.
     */
    void attachProjects(ProjectSupervisorStore store) {
        projects = store;
        if (store == null) return;
        store.mainThread = this::mainThreadId;
        store.conversations = new ProjectSupervisorStore.Conversations() {
            @Override public String create(String title) throws Exception {
                SessionDirectory directory = sessions;
                if (directory == null) throw new IllegalStateException("SESSIONS_UNAVAILABLE");
                return directory.create(new JSONObject().put("title", title)).getString("sessionId");
            }
            @Override public void rename(String conversationId, String title) throws Exception {
                SessionDirectory directory = sessions;
                if (directory != null) directory.control("sessions/rename", new JSONObject().put("sessionId", conversationId).put("title", title));
            }
        };
        store.remoteTasks = new ProjectSupervisorStore.RemoteTasks() {
            @Override public java.util.List<JSONObject> tasks(String projectId, Set<String> live, int limit) throws Exception {
                RemoteDelegateManager manager = delegates;
                return manager == null ? new java.util.ArrayList<>() : manager.projectTasks(projectId, live, limit);
            }
            @Override public java.util.Map<String, Integer> running() throws Exception {
                RemoteDelegateManager manager = delegates;
                return manager == null ? new java.util.HashMap<>() : manager.runningByProject();
            }
            @Override public java.util.Map<String, Long> latestActivity() throws Exception {
                RemoteDelegateManager manager = delegates;
                return manager == null ? new java.util.HashMap<>() : manager.latestActivityByProject();
            }
        };
        store.localTasks = (conversationId, limit) -> {
            SessionDirectory directory = sessions;
            return directory == null ? new java.util.ArrayList<>() : directory.localTasks(conversationId, limit);
        };
        store.conversationSummaries = conversationId -> {
            SessionDirectory directory = sessions;
            return directory == null ? null : directory.conversationSummary(conversationId);
        };
        RemoteDelegateManager manager = delegates;
        if (manager != null) manager.projects = store;
        // The heartbeat sends through sessions/send (backlog and rate caps, never Single Chat) and reads the reply back
        // from the chat projection; both are read live like everything above.
        SupervisorPulseScheduler pulses = new SupervisorPulseScheduler(store, zone == null ? ZoneId.systemDefault() : zone);
        pulses.delivery = (conversationId, text) -> {
            if (conversationId.equals(mainThreadId())) throw new IllegalStateException("PROJECT_CONVERSATION_UNAVAILABLE");
            SessionDirectory directory = sessions;
            if (directory == null) throw new IllegalStateException("SESSIONS_UNAVAILABLE");
            return directory.control("sessions/send", new JSONObject().put("sessionId", conversationId).put("text", text)).optString("taskId");
        };
        pulses.replies = (conversationId, marker) -> {
            SessionDirectory directory = sessions;
            return directory == null ? null : directory.markedTurn(conversationId, marker);
        };
        // Event triggers wake a Bot through the very same path (its own conversation, never Single Chat) and read the answer
        // back the same way; the heartbeat timer flushes what they buffered.
        BotEventTriggerRouter router = new BotEventTriggerRouter(store, zone == null ? ZoneId.systemDefault() : zone);
        router.delivery = pulses.delivery;
        router.replies = pulses.replies;
        pulses.triggers = router;
        java.util.function.Consumer<JSONObject> botReportSink = report -> {
            AmbientEventHub hub = ambient;
            if (hub != null) {
                try { hub.deliverBotReport(report); }
                catch (Exception failed) { System.err.println("HaiPro bot report delivery: " + failed.getMessage()); }
            }
        };
        pulses.reportSink = botReportSink;
        router.reportSink = botReportSink;
        botTriggers = router;
        projectPulses = pulses;
        AmbientEventHub hub = ambient;
        if (hub != null) hub.botTriggers = this::forwardToBots;
    }

    private static final java.util.concurrent.ExecutorService GLASSES_CALLBACKS =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "taku-glasses-callbacks");
                t.setDaemon(true);
                return t;
            });

    // Keep provider timeouts, retry delays and legacy speech off the Bot/pulse callback thread.
    private static final ScheduledExecutorService GLASSES_DELIVERIES = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "taku-glasses-deliveries");
        t.setDaemon(true);
        return t;
    });
    private static final long[] GLASSES_RETRY_SECONDS = {1, 4, 15};
    // Accessed only on GLASSES_CALLBACKS. A queued running notification can see the same done marker.
    private static final Set<String> recentGlassesTasks = new java.util.LinkedHashSet<>();
    static volatile File tasksDir;

    /** Watch new terminal notifications only. Visor owns durable replay, including when disconnected. */
    static void onTaskFinished(String taskId) {
        File parent = tasksDir;
        if (parent == null || taskId == null || !taskId.matches("[A-Za-z0-9_-]{1,128}")) return;
        GLASSES_CALLBACKS.execute(() -> {
            try {
                File dir = new File(parent, taskId);
                File doneFile = new File(dir, "done");
                if (!doneFile.isFile()) return;
                String outcome = new String(java.nio.file.Files.readAllBytes(doneFile.toPath()), java.nio.charset.StandardCharsets.UTF_8).trim();
                HaiproControl ctrl = shared;
                if (ctrl != null) {
                    BotEventTriggerRouter router = ctrl.botTriggers;
                    if (router != null) router.tickQuietly();
                    SupervisorPulseScheduler pulses = ctrl.projectPulses;
                    if (pulses != null) pulses.tickIfDue();
                }
                if (!"completed".equals(outcome) || recentGlassesTasks.contains(taskId)) return;
                File reqFile = new File(dir, "request.json");
                File resFile = new File(dir, "result.txt");
                if (!reqFile.isFile() || !resFile.isFile()) return;
                JSONObject req = new JSONObject(new String(java.nio.file.Files.readAllBytes(reqFile.toPath()), java.nio.charset.StandardCharsets.UTF_8));
                String prompt = req.optString("prompt");
                if (!prompt.startsWith("[Ray-Ban Meta 眼镜派单") || !taskId.equals(req.optString("id", taskId))) return;
                String spoken = cleanForSpeech(new String(java.nio.file.Files.readAllBytes(resFile.toPath()), java.nio.charset.StandardCharsets.UTF_8));
                if (spoken.isEmpty()) return;
                recentGlassesTasks.add(taskId);
                if (recentGlassesTasks.size() > 256) recentGlassesTasks.remove(recentGlassesTasks.iterator().next());
                GLASSES_DELIVERIES.execute(() -> deliverGlassesResult(taskId, spoken, 0));
            } catch (Exception failed) {
                System.err.println("HaiPro task callback: " + failed.getClass().getSimpleName());
            }
        });
    }

    private static void deliverGlassesResult(String taskId, String spoken, int attempt) {
        try {
            JSONObject receipt = GlassesActions.caller.call("glasses/task_result",
                    new JSONObject().put("taskId", taskId).put("text", spoken), 10L);
            if (receipt != null && Boolean.TRUE.equals(receipt.opt("accepted"))) return;
        } catch (Exception failure) {
            // A lost reply can mean Visor already persisted this ID. Never speak a second copy on timeout.
            if ("UNSUPPORTED_METHOD".equals(failure.getMessage())) {
                try { speakOnLegacyVisor(spoken); }
                catch (Exception ignored) { System.err.println("HaiPro legacy glasses playback unavailable"); }
                return;
            }
        }
        if (attempt < GLASSES_RETRY_SECONDS.length) {
            GLASSES_DELIVERIES.schedule(() -> deliverGlassesResult(taskId, spoken, attempt + 1),
                    GLASSES_RETRY_SECONDS[attempt], TimeUnit.SECONDS);
        } else {
            System.err.println("HaiPro glasses result delivery unconfirmed");
        }
    }

    private static void speakOnLegacyVisor(String spoken) throws Exception {
        JSONObject st = GlassesActions.statusQuietly();
        if (!st.optBoolean("connected")) return;
        if (!"OFF".equals(st.optString("liveAiPhase", "OFF"))) {
            GlassesActions.callQuietly("glasses/inject_live",
                    new JSONObject().put("text", "[Taku 后台任务已完成] " + spoken).put("triggerResponse", true), 10L);
        } else if (Boolean.TRUE.equals(st.opt("worn")) && st.optBoolean("a2dpReady")) {
            GlassesActions.callQuietly("glasses/speak", new JSONObject()
                    .put("text", spoken).put("requireWorn", true).put("requireA2dp", true)
                    .put("livePolicy", "inject").put("collisionPolicy", "wait"), 120L);
        }
    }

    /** Pure Markdown/formatting cleanup for spoken output (never semantic keyword filtering). */
    static String cleanForSpeech(String raw) {
        if (raw == null) return "";
        String s = raw.replaceAll("(?s)```.*?```", " ")
                .replaceAll("(?m)^#{1,6}\\s+", "")
                .replaceAll("(?m)^\\s*[-*+]\\s+", "")
                .replaceAll("\\*\\*([^*]+)\\*\\*", "$1")
                .replaceAll("`([^`]+)`", "$1")
                .replaceAll("\\[btn!?\\:([^\\]]+)]\\([^)]+\\)", "")
                .replaceAll("\\[([^\\]]+)]\\(https?://[^)]+\\)", "$1")
                .replaceAll("\\s+", " ")
                .trim();
        // content call passes one JSON argument to exec. Leave ample space even for escaped text.
        if (s.length() <= 4096) return s;
        String more = "……完整结果请在手机查看。";
        int end = 4096 - more.length();
        if (Character.isHighSurrogate(s.charAt(end - 1))) end--;
        return s.substring(0, end) + more;
    }

    /** The device's background-screen driver for `screen/*` target `local:bg`; called by TaskBroker. */
    static void attachLocalScreen(ScreenHubManager.LocalDriver driver) {
        HaiproControl value = shared;
        ScreenHubManager hub = value == null ? null : value.screens;
        if (hub != null && driver != null) hub.local = driver;
    }

    /** Publishes completed glasses call summary bubbles into Single Chat; called by TaskBroker. */
    static void attachGlassesBubblePublisher(GlassesCallStore.BubblePublisher publisher) {
        GlassesActions.attachBubblePublisher(publisher);
    }

    /** Bounded recent Live AI call summaries for HarnessContext / T3EngineManager. */
    static JSONObject recentGlassesCallsShared() {
        return GlassesActions.recentCallsContextQuietly();
    }

    /**
     * Bounded Personal Agent context for Live AI startup (`glasses/context`):
     * Single Chat recent turns (excluding `glasses-call-*` summary bubbles), open workItems,
     * and recent ambient perception events.
     */
    JSONObject buildGlassesStartupContext(int maxTurns, int maxWorkItems, int maxEvents) throws Exception {
        String mainThreadId = "";
        if (ambient != null) {
            try {
                String reported = ambient.store.mainThread();
                if (reported != null && !reported.isEmpty()) mainThreadId = reported;
                else mainThreadId = ambient.store.config().optString("targetThreadId", "");
            } catch (Exception ignored) {}
        }
        JSONArray recentTurns = new JSONArray();
        if (maxTurns > 0 && sessions != null && !mainThreadId.isEmpty()) {
            try {
                JSONObject read = sessions.control("sessions/read", new JSONObject()
                        .put("scope", "local")
                        .put("sessionId", mainThreadId)
                        .put("limit", Math.min(50, maxTurns + 8))
                        .put("maxCharsPerMessage", 320));
                JSONArray msgs = read.optJSONArray("messages");
                if (msgs != null) {
                    List<JSONObject> kept = new java.util.ArrayList<>();
                    for (int i = msgs.length() - 1; i >= 0 && kept.size() < maxTurns; i--) {
                        JSONObject m = msgs.optJSONObject(i);
                        if (m == null) continue;
                        String turnId = m.optString("turnId", "");
                        String text = m.optString("text", "").trim();
                        if (turnId.startsWith(GlassesCallStore.CALL_TURN_PREFIX)
                                || text.startsWith(GlassesCallStore.BUBBLE_HEADER_PREFIX)) continue;
                        if (text.isEmpty()) continue;
                        kept.add(new JSONObject()
                                .put("role", m.optString("role", "assistant"))
                                .put("text", text)
                                .put("at", m.optLong("at", 0L)));
                    }
                    for (int i = kept.size() - 1; i >= 0; i--) recentTurns.put(kept.get(i));
                }
            } catch (Exception ignored) {}
        }
        JSONArray openItems = new JSONArray();
        if (maxWorkItems > 0 && items != null) {
            try {
                JSONArray all = items.list("");
                for (int i = 0; i < all.length() && openItems.length() < maxWorkItems; i++) {
                    JSONObject item = all.optJSONObject(i);
                    if (item == null || WorkItemStore.DONE.equals(item.optString("status"))) continue;
                    openItems.put(new JSONObject()
                            .put("id", item.optString("id"))
                            .put("title", item.optString("title"))
                            .put("status", item.optString("status"))
                            .put("nextStep", item.optString("nextStep"))
                            .put("priority", item.optInt("priority")));
                }
            } catch (Exception ignored) {}
        }
        JSONArray recentEvents = new JSONArray();
        if (maxEvents > 0 && ambient != null) {
            try {
                JSONArray events = ambient.store.recent(maxEvents, "", "", 0L);
                for (int i = 0; i < events.length() && recentEvents.length() < maxEvents; i++) {
                    JSONObject e = events.optJSONObject(i);
                    if (e == null) continue;
                    JSONObject dec = e.optJSONObject("decision");
                    if (dec != null && "muted".equals(dec.optString("action"))) continue;
                    recentEvents.put(new JSONObject()
                            .put("source", e.optString("source"))
                            .put("sender", e.optString("sender"))
                            .put("title", e.optString("title"))
                            .put("summary", e.optString("summary"))
                            .put("priority", e.optString("priority"))
                            .put("at", e.optLong("timestamp", e.optLong("receivedAt", 0L))));
                }
            } catch (Exception ignored) {}
        }
        String soul = "";
        JSONArray factLines = new JSONArray();
        if (assets != null) {
            try {
                String rawSoul = assets.getSoul(new JSONObject()).optString("soul", "").trim();
                if (!rawSoul.isEmpty()) soul = rawSoul.length() > 1000 ? rawSoul.substring(0, 1000) : rawSoul;
            } catch (Exception ignored) {}
            try {
                JSONArray activeFacts = assets.activeFacts(Set.of());
                for (int i = 0; i < activeFacts.length() && factLines.length() < 20; i++) {
                    JSONObject f = activeFacts.optJSONObject(i);
                    if (f == null) continue;
                    String val = f.opt("value") == null || JSONObject.NULL.equals(f.opt("value")) ? "" : String.valueOf(f.opt("value")).trim();
                    if (val.isEmpty()) continue;
                    String domain = f.optString("domain", "").trim();
                    String key = f.optString("key", "").trim();
                    String prefix = domain.isEmpty() ? key : (key.isEmpty() ? domain : domain + "/" + key);
                    String line = prefix.isEmpty() ? val : prefix + ": " + val;
                    factLines.put(line.length() > 200 ? line.substring(0, 200) : line);
                }
            } catch (Exception ignored) {}
        }
        JSONArray activeProjects = new JSONArray();
        ProjectSupervisorStore projStore = this.projects;
        if (projStore != null) {
            try {
                JSONArray listed = projStore.list();
                for (int i = 0; i < listed.length() && activeProjects.length() < 12; i++) {
                    JSONObject p = listed.optJSONObject(i);
                    if (p == null || p.optBoolean("archived")) continue;
                    String id = p.optString("id", "").trim();
                    String conv = p.optString("conversationId", "").trim();
                    if (id.isEmpty() || conv.isEmpty()) continue;
                    activeProjects.put(new JSONObject()
                            .put("id", id)
                            .put("name", p.optString("name", id))
                            .put("conversationId", conv)
                            .put("running", p.optInt("runningTaskCount", 0))
                            .put("summary", p.optString("latestSummary", "")));
                }
            } catch (Exception ignored) {}
        }
        return new JSONObject()
                .put("mainThreadId", mainThreadId)
                .put("soul", soul)
                .put("facts", factLines)
                .put("projects", activeProjects)
                .put("recentTurns", recentTurns)
                .put("workItems", openItems)
                .put("recentEvents", recentEvents);
    }

    /**
     * Immediate non-blocking task handoff invoked by unified Live Engine (`org.agentos.audio`)
     * via `glasses/dispatch`. Returns an authoritative receipt without waiting for the LLM turn.
     */
    JSONObject dispatchFromGlasses(JSONObject spec) throws Exception {
        String tool = spec.optString("tool", "dispatch_task").trim();
        if (!Set.of("taku_agent", "dispatch_task", "dispatch_project", "delegate_to_mac").contains(tool)) {
            return new JSONObject().put("state", "notSent").put("code", "UNKNOWN_TOOL").put("message", "Unsupported dispatch tool.");
        }
        String text = spec.optString("text", "").trim();
        if (text.isEmpty() || text.length() > 12_000) {
            return new JSONObject().put("state", "notSent").put("code", "INVALID_TEXT").put("message", "Task text must be 1 to 12000 characters.");
        }
        if (sessions == null) {
            return new JSONObject().put("state", "notSent").put("code", "SESSIONS_UNAVAILABLE").put("message", "Session dispatcher is unavailable.");
        }
        String mainThreadId = "";
        if (ambient != null) {
            try {
                String reported = ambient.store.mainThread();
                if (reported != null && !reported.isEmpty()) mainThreadId = reported;
                else mainThreadId = ambient.store.config().optString("targetThreadId", "");
            } catch (Exception ignored) {}
        }
        String targetThreadId = mainThreadId;
        String label = "Personal Agent";
        if ("dispatch_project".equals(tool)) {
            String ref = spec.optString("project", "").trim();
            JSONObject matched = resolveProjectForDispatch(ref);
            if (matched == null) {
                return new JSONObject().put("state", "notSent").put("code", "PROJECT_NOT_FOUND")
                        .put("message", "Project not found. Tell the user plainly.");
            }
            targetThreadId = matched.getString("conversationId");
            label = "project " + matched.optString("name", ref);
        } else if ("delegate_to_mac".equals(tool)) {
            label = "your Mac (through Personal Agent)";
        }
        if (targetThreadId == null || targetThreadId.isEmpty()) {
            return new JSONObject().put("state", "notSent").put("code", "SINGLE_CHAT_UNAVAILABLE")
                    .put("message", "Single Chat is unavailable right now.");
        }
        String title = spec.optString("title", "").trim();
        String action = spec.optString("action", "").trim();
        String message;
        if ("delegate_to_mac".equals(tool)) {
            StringBuilder sb = new StringBuilder("[Ray-Ban Meta 眼镜派单 · Mac]\nDelegate this job to my Mac with your delegate tools");
            String node = spec.optString("node", "").trim();
            String cwd = spec.optString("cwd", "").trim();
            if (!node.isEmpty()) sb.append(" (machine: ").append(node).append(')');
            if (!cwd.isEmpty()) sb.append(" in ").append(cwd);
            sb.append(", then report the outcome here.\n\n").append(text);
            message = sb.toString();
        } else if ("dispatch_project".equals(tool)) {
            message = "[Ray-Ban Meta 眼镜派单 · 项目]\n" + text;
        } else if ("taku_agent".equals(tool) && ("correct".equals(action) || "cancel".equals(action))) {
            message = "[Ray-Ban Meta 眼镜派单 · Live](动作: " + action + ")\n" + text;
        } else if (!title.isEmpty()) {
            message = "[Ray-Ban Meta 眼镜派单 · " + title + "]\n" + text;
        } else {
            message = "[Ray-Ban Meta 眼镜派单 · Live]\n" + text;
        }
        String framePath = spec.optString("framePath", "").trim();
        if (!framePath.isEmpty() && (framePath.startsWith("/data/local/agentos/")
                || framePath.startsWith("/data/user/0/org.agentos.audio/")
                || framePath.startsWith("/data/data/org.agentos.audio/"))) {
            message += "\n\n[Attached keyframe path]: " + framePath;
        }
        try {
            JSONObject sent = sessions.sendDirect(targetThreadId, message, false);
            return new JSONObject()
                    .put("state", "queued")
                    .put("taskId", sent.optString("taskId", ""))
                    .put("threadId", targetThreadId)
                    .put("busy", sent.optBoolean("busy", false))
                    .put("label", label)
                    .put("message", "Handed off to " + label + ". It runs in the background and reports back in chat.");
        } catch (Exception failure) {
            String code = failure.getMessage() == null ? "DISPATCH_FAILED" : failure.getMessage();
            return new JSONObject()
                    .put("state", "notSent")
                    .put("code", code)
                    .put("label", label)
                    .put("message", label + " did not receive this task (" + code + "). Tell the user plainly.");
        }
    }

    private JSONObject resolveProjectForDispatch(String reference) {
        if (reference == null || reference.isEmpty() || projects == null) return null;
        try {
            JSONArray listed = projects.list();
            List<JSONObject> active = new java.util.ArrayList<>();
            for (int i = 0; i < listed.length(); i++) {
                JSONObject p = listed.optJSONObject(i);
                if (p == null || p.optBoolean("archived")) continue;
                String conv = p.optString("conversationId", "").trim();
                if (!conv.isEmpty()) active.add(p);
            }
            for (JSONObject p : active) if (reference.equals(p.optString("id"))) return p;
            List<JSONObject> exact = new java.util.ArrayList<>();
            for (JSONObject p : active) if (reference.equalsIgnoreCase(p.optString("name", ""))) exact.add(p);
            if (exact.size() == 1) return exact.get(0);
            String lower = reference.toLowerCase(java.util.Locale.ROOT);
            List<JSONObject> prefix = new java.util.ArrayList<>();
            for (JSONObject p : active) if (p.optString("name", "").toLowerCase(java.util.Locale.ROOT).startsWith(lower)) prefix.add(p);
            return prefix.size() == 1 ? prefix.get(0) : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * The local write path for `sessions/create|send|stop|rename|archive|unarchive|delete`. Called by TaskBroker, which
     * owns the conversation runtime; until then those calls answer `SESSIONS_CONTROL_UNAVAILABLE`.
     */
    static void controlSessions(SessionDirectory.Actuator actuator) {
        HaiproControl value = shared;
        SessionDirectory directory = value == null ? null : value.sessions;
        if (directory != null && actuator != null) directory.actuator = actuator;
    }

    /**
     * Conversations `sessions/*` must not show or touch (pending removal, the broker's internal threads). Called by TaskBroker,
     * which owns those records; until then nothing is hidden beyond deleted conversations.
     */
    static void hideSessions(java.util.function.Predicate<String> hidden) {
        HaiproControl value = shared;
        SessionDirectory directory = value == null ? null : value.sessions;
        if (directory != null && hidden != null) directory.hidden = hidden;
    }

    /**
     * Connects the ambient hub to its two inputs: phone perception from the first-party bus sources
     * ({@link ProactiveEventSources#ambientSink}) and `ambient.event` connector events from configured
     * nodes (the remote bridge's event hook, shared with hot update). Bindings are brought in line with
     * the stored target once, so a restarted broker delivers again without any call.
     */
    void attachAmbient(AmbientEventHub hub) {
        ambient = hub;
        hub.botTriggers = this::forwardToBots;
        remote.addEventHook(hub::observeRemote);
        ProactiveEventSources.ambientSink = hub::observeBus;
        try { if (hub.adoptMainThread()) System.err.println("HaiPro ambient: bound the recorded main conversation at start"); }
        catch (Exception unavailable) { System.err.println("HaiPro ambient main thread: " + unavailable.getMessage()); }
        try { hub.syncBindings(); }
        catch (Exception unavailable) { System.err.println("HaiPro ambient bindings: " + unavailable.getMessage()); }
    }

    /** A perception event for the Bots' triggers (read live: projects attached later apply at once). */
    private void forwardToBots(JSONObject event) {
        BotEventTriggerRouter router = botTriggers;
        if (router != null) router.observeAmbient(event);
    }

    static HaiproControl shared() throws IOException {
        HaiproControl value = shared;
        if (value == null) throw new IOException("HAIPRO_UNAVAILABLE");
        return value;
    }

    /**
     * The owner's personal block for an Agent turn ({@link PersonalContextInjector}), or null when HaiPro is
     * not installed, holds no soul or personal data, or cannot be read: a turn never fails because of it.
     */
    static JSONObject personalContextShared() {
        HaiproControl value = shared;
        return value == null ? null : value.personalContext();
    }

    /**
     * The identity block of the active project whose own conversation is [conversationId]
     * ({@link ProjectSupervisorStore#contextBlock}), or null: Single Chat, any other conversation, no Projects, or an
     * unreadable store. A turn never fails because of it.
     */
    static JSONObject projectContextShared(String conversationId) {
        HaiproControl value = shared;
        return value == null ? null : value.projectContext(conversationId);
    }

    JSONObject projectContext(String conversationId) {
        ProjectSupervisorStore store = projects;
        if (store == null || conversationId == null || conversationId.isEmpty()) return null;
        try {
            if (conversationId.equals(mainThreadId())) return null;
            return ProjectSupervisorStore.contextBlock(store.byConversation(conversationId));
        } catch (Exception unavailable) {
            System.err.println("HaiPro project context unavailable: " + unavailable.getClass().getSimpleName());
            return null;
        }
    }

    JSONObject personalContext() {
        if (assets == null) return null;
        try { return assets.personalContext(); }
        catch (Exception unavailable) {
            System.err.println("HaiPro personal context unavailable: " + unavailable.getClass().getSimpleName());
            return null;
        }
    }

    static void tickShared() {
        HaiproControl value = shared;
        if (value == null) return;
        try { value.tick(); }
        catch (Exception failure) { System.err.println("HaiPro heartbeat tick: " + failure.getMessage()); }
        SupervisorPulseScheduler pulses = value.projectPulses;
        if (pulses != null) pulses.tickIfDue();
    }

    /** A due cron round: evaluate, then publish its trigger. Returns the round, or null when none was due. */
    JSONObject tick() throws Exception {
        JSONObject round = heartbeat.tick();
        if (round != null) publish(round);
        return round;
    }

    /** Publish an `advance` or `blocked` round on the `heartbeat` source; a bus failure is reported, not thrown. */
    private JSONObject publish(JSONObject round) throws Exception {
        if (!round.has("payload")) return round;
        try { round.put("event", publisher.publish(ProactiveEventSources.HEARTBEAT, round.getJSONObject("payload"))); }
        catch (Exception unavailable) { round.put("event", new JSONObject().put("error", String.valueOf(unavailable.getMessage()))); }
        return round;
    }

    static final Set<String> CALLER_CONTEXT_FIELDS = Set.of("callerConversationId", "callerSessionId", "callerThreadId");

    private static String callerConversation(JSONObject input) {
        for (String key : List.of("callerConversationId", "callerSessionId", "callerThreadId")) {
            Object raw = input.opt(key);
            if (raw instanceof String text && !text.trim().isEmpty()) return text.trim();
        }
        return null;
    }

    String callerProjectId(String conversationId) throws Exception {
        ProjectSupervisorStore store = projects;
        if (store == null || conversationId == null || conversationId.isEmpty()) return null;
        JSONObject project = store.byConversation(conversationId);
        return project == null ? null : project.getString("id");
    }

    private static void stampAmbientOrigin(JSONObject event, String projectId) throws Exception {
        if (event == null || projectId == null || projectId.isEmpty()) return;
        JSONObject meta = event.optJSONObject("metadata");
        if (meta == null) {
            meta = new JSONObject();
            event.put("metadata", meta);
        }
        meta.put("projectId", projectId);
    }

    JSONObject control(JSONObject input) throws Exception {
        return control(input, callerConversation(input));
    }

    JSONObject control(JSONObject input, String callerConversationId) throws Exception {
        String action = input.optString("action");
        if (!ACTIONS.contains(action)) throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        String resolvedCaller = callerConversationId != null && !callerConversationId.isEmpty()
                ? callerConversationId : callerConversation(input);
        JSONObject spec = new JSONObject(input.toString());
        spec.remove("op");
        spec.remove("action");
        for (String key : CALLER_CONTEXT_FIELDS) spec.remove(key);
        if (LiveOsFamilies.owns(action)) return LiveOsFamilies.dispatch(action, spec, resolvedCaller);
        String callerProject = callerProjectId(resolvedCaller);
        switch (action) {
            case "workitems/list":
                WorkItemStore.only(spec, Set.of("status"));
                return new JSONObject().put("items", items.list(spec.optString("status"))).put("counts", items.counts());
            case "workitems/get":
                WorkItemStore.only(spec, Set.of("id"));
                return new JSONObject().put("item", items.get(spec.optString("id")));
            case "workitems/add": return new JSONObject().put("item", items.add(spec));
            case "workitems/update": return new JSONObject().put("item", items.update(spec));
            case "workitems/done": return new JSONObject().put("item", items.done(spec));
            case "heartbeat/status":
                WorkItemStore.only(spec, Set.of());
                return heartbeat.status();
            case "heartbeat/configure": return heartbeat.configure(spec);
            case "heartbeat/evaluate": {
                WorkItemStore.only(spec, Set.of("dryRun"));
                boolean dryRun = spec.optBoolean("dryRun");
                JSONObject round = heartbeat.evaluate("manual", dryRun);
                return dryRun ? round : publish(round);
            }
            case "remote/nodes": return remote.nodes(spec);
            case "remote/tasks": return remote.tasks(spec);
            case "remote/dispatch": return remote.dispatch(spec);
            case "remote/ingest": return remote.ingest(spec, publisher);
            case "remote/connect/identity": return remote.connectIdentity(spec);
            case "remote/events/poll": return remote.poll(spec, publisher);
            case "brief/context": return brief(spec);
            case "invoke": {
                // Routed actions run for the same caller, with their own validation and errors.
                final String caller = resolvedCaller;
                return invokeBus.invoke(spec, (routed, payload) -> {
                    JSONObject call = new JSONObject(payload.toString());
                    for (String key : CALLER_CONTEXT_FIELDS) call.remove(key);
                    return control(call.put("action", routed), caller);
                });
            }
            case "bundles/status": {
                WorkItemStore.only(spec, Set.of());
                RuleBundleRegistry registry = bundles;
                if (registry == null) throw new IllegalStateException("BUNDLES_UNAVAILABLE");
                return registry.status();
            }
            case "bundles/reload": {
                WorkItemStore.only(spec, Set.of());
                RuleBundleRegistry registry = bundles;
                if (registry == null) throw new IllegalStateException("BUNDLES_UNAVAILABLE");
                return registry.reload();
            }
            default: break;
        }
        if (action.startsWith("rollback/")) {
            RollbackIndexStore store = rollback;
            if (store == null) throw new IllegalStateException("ROLLBACK_UNAVAILABLE");
            return store.control(action, spec);
        }
        if (action.startsWith("daily/")) {
            DailyStore store = daily;
            if (store == null) throw new IllegalStateException("DAILY_UNAVAILABLE");
            return store.control(action, spec);
        }
        if (action.startsWith("engine/")) {
            T3EngineManager manager = engine;
            if (manager == null) throw new IllegalStateException("ENGINE_UNAVAILABLE");
            return manager.control(action, spec);
        }
        if (action.startsWith("pulse/")) {
            PulseStore store = pulse;
            if (store == null) throw new IllegalStateException("PULSE_UNAVAILABLE");
            return store.control(action, spec);
        }
        if (action.startsWith("goals/")) {
            GoalStore store = goals;
            if (store == null) throw new IllegalStateException("GOALS_UNAVAILABLE");
            return store.control(action, spec);
        }
        if (BotEventTriggerRouter.ACTION.equals(action)) {
            BotEventTriggerRouter router = botTriggers;
            if (router == null) throw new IllegalStateException("PROJECT_UNAVAILABLE");
            return router.control(spec, resolvedCaller);
        }
        if (action.startsWith("projects/")) {
            ProjectSupervisorStore store = projects;
            if (store == null) throw new IllegalStateException("PROJECT_UNAVAILABLE");
            return store.control(action, spec);
        }
        if (action.startsWith("github/")) {
            GitHubPoller poller = github;
            if (poller == null) throw new IllegalStateException("GITHUB_UNAVAILABLE");
            return poller.control(action, spec);
        }
        if (action.startsWith("inkboard/")) {
            InkboardStore store = inkboards;
            if (store == null) throw new IllegalStateException("INKBOARD_UNAVAILABLE");
            return store.control(action, spec);
        }
        if (action.startsWith("artifacts/") || action.equals("files/read")) {
            ArtifactStore store = artifacts;
            if (store == null) throw new IllegalStateException("ARTIFACTS_UNAVAILABLE");
            return store.control(action, spec);
        }
        if (action.startsWith("screen/")) {
            ScreenHubManager hub = screens;
            if (hub == null) throw new IllegalStateException("SCREEN_UNAVAILABLE");
            return hub.control(action, spec);
        }
        if (action.startsWith("sessions/")) {
            SessionDirectory directory = sessions;
            if (directory == null) throw new IllegalStateException("SESSIONS_UNAVAILABLE");
            return directory.control(action, spec);
        }
        if (action.startsWith("delegate/")) {
            RemoteDelegateManager manager = delegates;
            if (manager == null) throw new IllegalStateException("DELEGATE_UNAVAILABLE");
            if (Set.of("delegate/start", "delegate/adopt", "delegate/send").contains(action)) {
                String botProject = callerProject;
                if (botProject == null && spec.opt("notifyThreadId") instanceof String notifyThread) {
                    botProject = callerProjectId(notifyThread);
                }
                if (botProject != null && (!spec.has("projectId") || spec.isNull("projectId") || "".equals(spec.opt("projectId")))) {
                    spec.put("projectId", botProject);
                }
            }
            return manager.control(action, spec);
        }
        if (action.startsWith("ambient/")) {
            AmbientEventHub hub = ambient;
            if (hub == null) throw new IllegalStateException("AMBIENT_UNAVAILABLE");
            if ("ambient/ingest".equals(action) && callerProject != null) {
                stampAmbientOrigin(spec.optJSONObject("event"), callerProject);
                JSONArray batch = spec.optJSONArray("events");
                for (int i = 0; batch != null && i < batch.length(); i++) {
                    stampAmbientOrigin(batch.optJSONObject(i), callerProject);
                }
            }
            return hub.control(action, spec);
        }
        if (action.startsWith("ota/")) {
            OtaUpdateManager manager = ota;
            if (manager == null) throw new IllegalStateException("OTA_UNAVAILABLE");
            return manager.control(action, spec);
        }
        if (action.startsWith("assets/")) {
            PersonalAssetStore store = assets;
            if (store == null) throw new IllegalStateException("ASSETS_UNAVAILABLE");
            switch (action) {
                case "assets/facts/upsert": return new JSONObject().put("fact", store.upsertFact(spec));
                case "assets/facts/list": return store.listFacts(spec);
                case "assets/facts/retire": return new JSONObject().put("fact", store.retireFact(spec));
                case "assets/cards/upsert": return new JSONObject().put("card", store.upsertCard(spec));
                case "assets/cards/get": return store.getCard(spec);
                case "assets/cards/list": return store.listCards(spec);
                case "assets/cards/search": return store.searchCards(spec);
                case "assets/cards/delete": return store.deleteCard(spec);
                case "assets/places/upsert": return new JSONObject().put("place", store.upsertPlace(spec));
                case "assets/places/list": return store.listPlaces(spec);
                case "assets/soul/get": return store.getSoul(spec);
                case "assets/soul/set": return store.setSoul(spec);
                case "assets/profile/get": return store.getProfile(spec);
                case "assets/profile/set": return store.setProfile(spec);
                case "assets/profile/node": return store.upsertNode(spec);
                default: return store.deletePlace(spec);
            }
        }
        throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
    }

    /**
     * Everything the daily brief needs from the task service in one read: the open work items in board
     * order (blocked and waiting ones flagged), the facts in force, cards due for a check-in and the asset
     * counts. Memory, calendar and the delivery itself stay with the Agent turn the cron binding starts.
     * Options: {@code domains} (fact domains to include, default all), {@code maxItems}, {@code contactDays}.
     */
    JSONObject brief(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("domains", "maxItems", "contactDays"));
        Set<String> domains = new HashSet<>();
        if (spec.has("domains")) {
            if (!(spec.opt("domains") instanceof JSONArray raw) || raw.length() > 20) throw new IllegalArgumentException("BRIEF_DOMAINS_INVALID");
            for (int i = 0; i < raw.length(); i++) domains.add(PersonalAssetStore.pattern(raw.opt(i), PersonalAssetStore.DOMAIN, "BRIEF_DOMAINS_INVALID"));
        }
        int maxItems = bounded(spec, "maxItems", BRIEF_ITEMS, 1, 50);
        int contactDays = bounded(spec, "contactDays", BRIEF_CONTACT_DAYS, 1, 365);
        long now = items.now();
        JSONArray open = new JSONArray(), all = items.list("");
        for (int i = 0; i < all.length() && open.length() < maxItems; i++) {
            JSONObject item = all.getJSONObject(i);
            if (WorkItemStore.DONE.equals(item.getString("status"))) continue;
            JSONObject row = new JSONObject().put("id", item.getString("id")).put("title", item.getString("title"))
                    .put("status", item.getString("status")).put("nextStep", item.optString("nextStep"))
                    .put("priority", item.optInt("priority")).put("stallCount", item.optInt("stallCount"))
                    .put("delegateRef", item.optString("delegateRef")).put("lastProgressAt", item.optLong("lastProgressAt"));
            open.put(row);
        }
        JSONObject out = new JSONObject().put("schema", "haipro.brief-context/1").put("generatedAt", now)
                .put("date", Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString()).put("zone", zone.getId())
                .put("workItems", open).put("workItemCounts", items.counts());
        if (assets != null) {
            out.put("facts", assets.activeFacts(domains)).put("dueContacts", assets.dueContacts(contactDays, BRIEF_CONTACTS))
                    .put("assetCounts", assets.counts());
        } else out.put("facts", new JSONArray()).put("dueContacts", new JSONArray());
        return out;
    }

    private static int bounded(JSONObject spec, String name, int fallback, int min, int max) {
        if (!spec.has(name)) return fallback;
        Object raw = spec.opt(name);
        if (!(raw instanceof Number n) || n.doubleValue() != n.intValue() || n.intValue() < min || n.intValue() > max)
            throw new IllegalArgumentException("BRIEF_FIELD_INVALID");
        return n.intValue();
    }
}
