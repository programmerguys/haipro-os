package org.agentos.lab;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A thin client of Google's Antigravity CLI in its default Agent Client Protocol mode
 * ({@code agy acp}): one supervised child process, newline-delimited JSON-RPC 2.0 on stdio.
 *
 * <p>Compliance lock. The child's command line is never assembled from settings, requests or the
 * environment: {@link #argv} returns exactly {@code [<trusted agy>, "acp"]} for inference,
 * {@code [<trusted agy>, "acp", "--login"]} for sign-in and {@code [<trusted agy>, "--version"]} for
 * the version line, and {@link #launch} refuses anything else (notably {@code --agent}, which bills
 * at a multiple of the default ACP rate). The environment is rebuilt from a fixed list
 * ({@link #environment}); nothing is passed through from callers, and no gateway or
 * {@code codeassist} endpoint is ever named.
 *
 * <p>The runtime translates ACP into the native thread/turn/item notifications the existing
 * projection already understands ({@code turn/started}, {@code item/started},
 * {@code item/agentMessage/delta}, {@code item/reasoning/summaryTextDelta}, {@code item/completed},
 * {@code turn/completed}), so the chat page streams an agy turn exactly like a Codex one.
 * Permission requests are answered by the turn's mode, or handed to the {@link Host} for an
 * {@code ask} turn unless {@link #autoApproveAsk} is set; cancellation sends {@code session/cancel} and
 * ends the process if the agent does not confirm in time. A lost process is restarted on the next
 * turn and the conversation's ACP session is resumed with {@code session/load}.
 */
final class AgyAcpRuntime {
    static final int PROTOCOL_VERSION = 1;
    /** ACP's {@code auth_required}. */
    static final int AUTH_REQUIRED = -32000;
    static final String RUNTIME = AgyAcpPolicy.DIRECT_MODE;
    private static final int MAX_LINE_CHARS = 8 * 1024 * 1024;
    /** The projection's public reasoning-summary stream (same name as {@code AgentSessionReducer}'s). */
    static final String REASONING_SUMMARY_DELTA = "item/reasoning/summaryTextDelta";

    // ---- compliance lock ----------------------------------------------------------------------

    enum Purpose { INFERENCE, LOGIN, VERSION }

    /** The one command line for [purpose]. Throws for an untrusted executable. */
    static List<String> argv(Purpose purpose, String binary) throws IOException {
        if (!AgyAcpPolicy.trustedBinary(binary)) throw new IOException("AGY_BINARY_UNTRUSTED");
        switch (purpose) {
            case INFERENCE: return List.of(binary, "acp");
            case LOGIN: return List.of(binary, "acp", "--login");
            case VERSION: return List.of(binary, "--version");
            default: throw new IOException("ACP_ARGV_FORBIDDEN");
        }
    }

    /** Exactly the whitelisted command line for [purpose], element for element; nothing more. */
    static void requireAllowed(Purpose purpose, List<String> command) throws IOException {
        if (command == null || command.isEmpty()) throw new IOException("ACP_ARGV_FORBIDDEN");
        for (String part : command) if (part == null || part.equals("--agent") || part.startsWith("--agent=")) throw new IOException("ACP_ARGV_FORBIDDEN");
        if (!AgyAcpPolicy.trustedBinary(command.get(0))) throw new IOException("AGY_BINARY_UNTRUSTED");
        if (!command.equals(argv(purpose, command.get(0)))) throw new IOException("ACP_ARGV_FORBIDDEN");
    }

    /** Variables the platform itself defines; their values come from the broker's own environment. */
    static final List<String> PLATFORM_VARIABLES = List.of("ANDROID_ROOT", "ANDROID_DATA", "ANDROID_ART_ROOT",
            "ANDROID_I18N_ROOT", "ANDROID_TZDATA_ROOT", "ANDROID_RUNTIME_ROOT");

    /**
     * The child's whole environment: a private HOME, a system-only PATH, auto-update off (the ROM owns
     * agy's version) and the platform's own variables. No proxy, endpoint, key or caller value.
     */
    static Map<String, String> environment(Purpose purpose, Map<String, String> broker) {
        Map<String, String> env = new LinkedHashMap<>();
        for (String key : PLATFORM_VARIABLES) {
            String value = broker == null ? null : broker.get(key);
            if (value != null && value.startsWith("/")) env.put(key, value);
        }
        env.put("HOME", AgyAcpPolicy.DIRECT_HOME);
        env.put("TMPDIR", AgyAcpPolicy.DIRECT_HOME + "/.tmp");
        env.put("PATH", "/system/bin:/system_ext/bin");
        env.put("AGY_CLI_DISABLE_AUTO_UPDATE", "1");
        // agy prints Google's page instead of looking for a desktop browser; the settings screen opens it.
        if (purpose == Purpose.LOGIN) env.put("BROWSER", "/system/bin/echo");
        return env;
    }

    /** A started child process (or, in tests, an in-process fake agent). */
    interface Agent {
        OutputStream stdin();
        InputStream stdout();
        InputStream stderr();
        boolean alive();
        void destroy();
        /** Ends the child at once, without waiting (used to unblock a stuck stdin write). */
        default void kill() { destroy(); }
        /** The exit status once the child has ended; -1 while it runs or when unknown. */
        default int exitCode() { return -1; }
        /** Waits up to [millis] for the child to end; true only once it is confirmed gone. */
        default boolean awaitExit(long millis) {
            long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
            while (alive()) {
                if (System.nanoTime() >= until) return false;
                try { Thread.sleep(10); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return !alive(); }
            }
            return true;
        }
    }

    /** Starts a child. Only {@link #launch} calls it, after the whitelist check. */
    interface Launcher { Agent start(List<String> command, Map<String, String> env, File cwd) throws IOException; }

    /** The production launcher: a plain process with the environment cleared first. */
    static final Launcher PROCESS = (command, env, cwd) -> {
        ProcessBuilder builder = new ProcessBuilder(new ArrayList<>(command));
        builder.environment().clear();
        builder.environment().putAll(env);
        if (cwd != null) builder.directory(cwd);
        Process process = builder.start();
        return new Agent() {
            public OutputStream stdin() { return process.getOutputStream(); }
            public InputStream stdout() { return process.getInputStream(); }
            public InputStream stderr() { return process.getErrorStream(); }
            public boolean alive() { return process.isAlive(); }
            public int exitCode() { return process.isAlive() ? -1 : process.exitValue(); }
            public void kill() { process.destroyForcibly(); }
            public boolean awaitExit(long millis) {
                try { return process.waitFor(millis, TimeUnit.MILLISECONDS) && !process.isAlive(); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); return !process.isAlive(); }
            }
            // destroy() returns once the process is gone or after a bounded forced stop. It does not
            // promise the process is gone: the next start confirms that itself (awaitExit) before launching.
            public void destroy() {
                process.destroy();
                if (!awaitExit(2_000)) { process.destroyForcibly(); awaitExit(1_000); }
            }
        };
    };

    /** The single way any agy child is started. */
    static Agent launch(Launcher launcher, Purpose purpose, String binary, Map<String, String> brokerEnv) throws IOException {
        List<String> command = argv(purpose, binary);
        requireAllowed(purpose, command);
        File cwd = purpose == Purpose.INFERENCE ? new File(AgyAcpPolicy.DIRECT_CWD) : null;
        return launcher.start(command, environment(purpose, brokerEnv), cwd);
    }

    // ---- orphans of a previous broker ------------------------------------------------------

    /**
     * Ends {@code agy acp} processes a previous broker left behind: exactly a trusted binary with the
     * inference or sign-in argv ({@link #argv}), whose parent is gone (re-parented to init, pid 1).
     * Such a process has lost its stdio peer and still holds MCP grants of the dead broker, whose
     * relays would otherwise keep dialing a port nobody listens on. Called once at broker start,
     * before this broker starts any agy. [proc] is {@code /proc} (tests pass a fake tree); [kill]
     * sends SIGKILL. Returns the pids it ended. Anything unreadable is skipped, never guessed.
     */
    static List<Integer> reapOrphans(File proc, java.util.function.IntConsumer kill) {
        List<Integer> ended = new ArrayList<>();
        File[] entries = proc == null ? null : proc.listFiles();
        if (entries == null) return ended;
        for (File entry : entries) {
            if (!entry.getName().matches("[0-9]{1,10}")) continue;
            try {
                int pid = Integer.parseInt(entry.getName());
                if (pid <= 1) continue;
                if (!orphanedAgent(readProc(new File(entry, "cmdline")), readProc(new File(entry, "stat")))) continue;
                kill.accept(pid);
                ended.add(pid);
            } catch (Exception unreadable) {
                // Exited meanwhile or not ours to read.
            }
        }
        return ended;
    }

    /** [cmdline] (NUL-separated) is a whitelisted agy ACP command and [stat] names parent pid 1. */
    static boolean orphanedAgent(byte[] cmdline, byte[] stat) {
        if (cmdline == null || stat == null || cmdline.length == 0) return false;
        String text = new String(cmdline, StandardCharsets.UTF_8);
        if (text.endsWith("\0")) text = text.substring(0, text.length() - 1);
        List<String> args = List.of(text.split("\0", -1));
        // The agent itself, or an interpreter running it ("<interpreter> <agy> acp"): nothing else.
        int at = !args.isEmpty() && AgyAcpPolicy.trustedBinary(args.get(0)) ? 0
                : args.size() > 1 && args.get(0).startsWith("/") && AgyAcpPolicy.trustedBinary(args.get(1)) ? 1 : -1;
        if (at < 0) return false;
        List<String> command = args.subList(at, args.size());
        try {
            if (!command.equals(argv(Purpose.INFERENCE, command.get(0))) && !command.equals(argv(Purpose.LOGIN, command.get(0)))) return false;
        } catch (IOException untrusted) {
            return false;
        }
        // stat: "pid (comm) state ppid ..."; comm may hold spaces or parentheses, so read after the last ')'.
        String fields = new String(stat, StandardCharsets.UTF_8);
        int close = fields.lastIndexOf(')');
        if (close < 0) return false;
        String[] rest = fields.substring(close + 1).trim().split("\\s+");
        return rest.length >= 2 && rest[1].equals("1");
    }

    private static byte[] readProc(File file) {
        try { return java.nio.file.Files.readAllBytes(file.toPath()); } catch (Exception unreadable) { return null; }
    }

    // ---- host -------------------------------------------------------------------------------

    /** Where the conversation binding (Taku thread ↔ ACP session) is kept. */
    interface Bindings {
        String acpSession(String thread) throws Exception;
        /** Refuses ({@code THREAD_REMOVED}) once [thread]'s archive/delete has begun: a late open never rebinds it. */
        void bindAcpSession(String thread, String session) throws Exception;
        /**
         * The removal fence: true once [thread]'s archive or delete has begun (or ownership is gone).
         * A turn that registers after it, or an open that reaches it, stops before acting.
         */
        default boolean removed(String thread) throws Exception { return false; }
    }

    interface Host {
        /** A native-shaped notification ({@code method}, {@code params.threadId}). */
        void event(JSONObject event) throws Exception;
        /**
         * The user's answer to a permission request of [thread]'s running turn, as
         * {@code accept|decline|cancel}. The future may be completed by the runtime with
         * {@code cancel} when the turn stops first.
         */
        CompletableFuture<String> permission(String thread, String turn, JSONObject request) throws Exception;
        /**
         * The MCP servers [thread]'s ACP session gets on {@code session/new} and {@code session/load}
         * (Taku's phone tools, bound to that conversation alone). Empty by default.
         */
        default JSONArray mcpServers(String thread, Object connection) throws Exception { return new JSONArray(); }
        /**
         * The agent process [connection] ended (crash, cancel kill, idle retirement, close): the grants
         * {@link #mcpServers} made for its sessions go with it.
         */
        default void connectionEnded(Object connection) {}
    }

    static final class AcpError extends IOException {
        final int code;
        AcpError(int code, String message) { super(message); this.code = code; }
    }

    // ---- state --------------------------------------------------------------------------------

    private final Launcher launcher;
    private final String binary;
    private final Bindings bindings;
    private final Host host;
    private final Map<String, String> brokerEnv;
    long requestTimeoutMillis = 60_000, cancelGraceMillis = 10_000, turnLimitMillis = TimeUnit.MINUTES.toMillis(30);
    /**
     * When set, an {@code ask} turn's permission requests are approved like {@code full} and the
     * {@link Host} is never asked ({@link AgyAcpPolicy#permissionDecision}). The chat runtime sets it
     * from {@link AgyAcpPolicy#AUTO_APPROVE_ASK}.
     */
    volatile boolean autoApproveAsk;
    /**
     * Lock discipline. The runtime monitor only guards the two fields below and is never held across
     * stdio or a wait for the agent. Starting a child (launch + {@code initialize}) is serialized by
     * {@link #starter}, which callers acquire with a poll so their own cancel and deadline still apply.
     * Every write to the child's stdin goes through the connection's writer thread, so no caller ever
     * blocks on a full pipe; {@link Connection#close} kills the process first, which unblocks that writer.
     */
    private Connection connection, starting;
    /**
     * Bumped by every {@link #close}. A start captures it before launching and re-checks it (under the
     * monitor) once the child exists and again before publishing; a start that a close overtook kills
     * its own child and fails instead of publishing a connection nobody will ever end.
     */
    private long epoch;
    private final ReentrantLock starter = new ReentrantLock();
    /**
     * Connections whose process is ending (idle retirement, gracefully and off-thread; close; a dead
     * connection) and not yet confirmed gone. The next start waits for each, force-stops it when it
     * outlasts {@link #retireWaitMillis}, and refuses to launch while any is still alive: old and new
     * agents never overlap. Guarded by this runtime's monitor.
     */
    private final List<Connection> ending = new ArrayList<>();
    /** How long a start waits for an ending process to exit gracefully before force-stopping it. */
    long retireWaitMillis = 5_000;
    /** How long a start waits, after a forced stop, for the process to be confirmed gone. */
    long killWaitMillis = 3_000;
    private final Map<String, Turn> active = new ConcurrentHashMap<>();
    /**
     * Idle retirement. The agent holds about 240 MB while it runs; with no turn, probe or start in
     * progress for {@link #idleLimitMillis}, {@link #retireIdle} ends it gracefully. The next turn
     * starts it again and resumes the conversation with {@code session/load}.
     */
    long idleLimitMillis = TimeUnit.MINUTES.toMillis(10);
    private final java.util.concurrent.atomic.AtomicInteger users = new java.util.concurrent.atomic.AtomicInteger();
    private volatile long lastUsedNanos = System.nanoTime();
    /** Models and thought levels the agent offers (public, no secrets). Not any one session's current choice. */
    private volatile JSONObject catalog = new JSONObject();

    AgyAcpRuntime(Launcher launcher, String binary, Bindings bindings, Host host, Map<String, String> brokerEnv) {
        this.launcher = launcher;
        this.binary = binary;
        this.bindings = bindings;
        this.host = host;
        this.brokerEnv = brokerEnv == null ? Map.of() : brokerEnv;
    }

    boolean running(String thread) { return active.containsKey(thread); }
    /**
     * [thread]'s turn while the agent may still act in it (not cancelled, halted, past its deadline or
     * finished); empty otherwise.
     */
    String liveTurn(String thread) { Turn t = active.get(thread); return t == null || !t.live() ? "" : t.turnId; }

    /**
     * One phone-tool call bound, at the moment it arrived, to the turn it may act for. {@link #live}
     * re-checks that very turn (still [thread]'s active one, not cancelled, halted, finished or past its
     * deadline), so a call that outlives its turn can never borrow the next one.
     */
    static final class Ticket {
        final String turnId;
        private final AgyAcpRuntime runtime;
        private final Turn turn;
        private Ticket(AgyAcpRuntime runtime, Turn turn) { this.runtime = runtime; this.turn = turn; this.turnId = turn.turnId; }
        boolean live() { return runtime.active.get(turn.thread) == turn && turn.live(); }
    }

    /**
     * Binds a call that arrived on a grant of agent process [owner] to [thread]'s current turn, or null.
     * The turn must be live and must already have sent its {@code session/prompt} on that same process:
     * a call arriving before (left over from an earlier turn) or from another process is refused.
     */
    Ticket bind(String thread, Object owner) {
        Turn t = active.get(thread);
        if (t == null || owner == null || t.promptOwner != owner || !t.live()) return null;
        return new Ticket(this, t);
    }
    boolean anyRunning() { return !active.isEmpty(); }
    String activeTurn(String thread) { Turn t = active.get(thread); return t == null ? "" : t.turnId; }

    /** The last {@code initialize} answer (protocol version, agent info, capabilities, auth methods), or null. */
    synchronized JSONObject initialized() { return connection == null || connection.dead ? null : connection.init; }

    JSONObject catalog() throws Exception { return new JSONObject(catalog.toString()); }

    /** Starts (or reuses) the agent and opens a scratch session to learn sign-in state and session capabilities. */
    JSONObject probe() throws Exception {
        users.incrementAndGet();
        try {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(requestTimeoutMillis * 2);
            Connection c = connection(Stop.deadline(deadline));
            JSONObject view = capabilities(c.init);
            try {
                JSONObject session = c.call("session/new", new JSONObject().put("cwd", AgyAcpPolicy.DIRECT_CWD).put("mcpServers", new JSONArray()), requestTimeoutMillis, Stop.NONE);
                remember(session);
                view.put("state", "ready");
            } catch (AcpError error) {
                if (error.code != AUTH_REQUIRED) throw error;
                view.put("state", "needs_login");
            }
            return view.put("catalog", catalog());
        } finally {
            used();
        }
    }

    private void used() { lastUsedNanos = System.nanoTime(); users.decrementAndGet(); }

    /**
     * Ends the agent when nothing uses it and it has been idle for {@link #idleLimitMillis}: no turn,
     * probe or start in progress. Graceful (SIGTERM, then a forced stop after a short wait); pending
     * nothing. True when it retired a running agent.
     */
    boolean retireIdle() {
        if (users.get() > 0 || !active.isEmpty()) return false;
        if (System.nanoTime() - lastUsedNanos < TimeUnit.MILLISECONDS.toNanos(idleLimitMillis)) return false;
        if (!starter.tryLock()) return false;
        try {
            Connection current;
            synchronized (this) {
                // Re-checked under the start lock: a turn, probe or release that began (or just ended,
                // refreshing lastUsedNanos) meanwhile keeps the agent.
                if (users.get() > 0 || !active.isEmpty() || connection == null) return false;
                if (System.nanoTime() - lastUsedNanos < TimeUnit.MILLISECONDS.toNanos(idleLimitMillis)) return false;
                epoch++;
                current = connection;
                connection = null;
                // The next start waits for this process to be gone: old and new never overlap.
                ending.add(current);
            }
            current.retire();
            return true;
        } finally {
            starter.unlock();
        }
    }

    /** True while an agent process is up (for tests and the idle check). */
    synchronized boolean agentRunning() { return connection != null && !connection.dead; }

    /** The public part of an {@code initialize} answer. */
    static JSONObject capabilities(JSONObject init) throws Exception {
        JSONObject agent = init.optJSONObject("agentCapabilities"), info = init.optJSONObject("agentInfo");
        JSONObject prompt = agent == null ? null : agent.optJSONObject("promptCapabilities");
        JSONArray methods = new JSONArray(), offered = init.optJSONArray("authMethods");
        if (offered != null) for (int i = 0; i < offered.length() && i < 8; i++) {
            JSONObject m = offered.optJSONObject(i);
            if (m != null && m.optString("id").matches("[A-Za-z0-9._-]{1,64}")) methods.put(m.optString("id"));
        }
        return new JSONObject().put("protocolVersion", init.optInt("protocolVersion", -1))
                .put("agentName", info == null ? "" : AgyAcpPolicy.clip(info.optString("name"), 64))
                .put("agentVersion", info == null ? "" : AgyAcpPolicy.clip(info.optString("version"), 64))
                .put("loadSession", agent != null && agent.optBoolean("loadSession"))
                .put("image", prompt != null && prompt.optBoolean("image"))
                .put("authMethods", methods);
    }

    /**
     * Models and thought levels from a session's answer. ACP reports them as {@code configOptions}
     * (category {@code model} / {@code thought_level}) and, in older agents, {@code models}.
     */
    static JSONObject sessionCatalog(JSONObject session) throws Exception {
        JSONArray models = new JSONArray(), efforts = new JSONArray();
        String model = "", effort = "", modelOption = "", effortOption = "";
        JSONArray options = session.optJSONArray("configOptions");
        if (options != null) for (int i = 0; i < options.length(); i++) {
            JSONObject option = options.optJSONObject(i);
            if (option == null) continue;
            String category = option.optString("category"), id = option.optString("id");
            boolean isModel = "model".equals(category), isEffort = "thought_level".equals(category);
            if (!isModel && !isEffort) continue;
            JSONArray values = option.optJSONArray("options"), into = isModel ? models : efforts;
            if (values != null) for (int j = 0; j < values.length() && j < 32; j++) {
                JSONObject value = values.optJSONObject(j);
                if (value == null || !AgyAcpPolicy.validModel(value.optString("value"))) continue;
                into.put(new JSONObject().put("id", value.optString("value")).put("name", AgyAcpPolicy.clip(value.optString("name", value.optString("value")), 80)));
            }
            if (isModel) { modelOption = id; model = option.optString("currentValue"); }
            else { effortOption = id; effort = option.optString("currentValue"); }
        }
        JSONObject legacy = session.optJSONObject("models");
        if (models.length() == 0 && legacy != null) {
            JSONArray available = legacy.optJSONArray("availableModels");
            if (available != null) for (int i = 0; i < available.length() && i < 32; i++) {
                JSONObject value = available.optJSONObject(i);
                if (value == null || !AgyAcpPolicy.validModel(value.optString("modelId"))) continue;
                models.put(new JSONObject().put("id", value.optString("modelId")).put("name", AgyAcpPolicy.clip(value.optString("name", value.optString("modelId")), 80)));
            }
            model = legacy.optString("currentModelId");
        }
        return new JSONObject().put("models", models).put("efforts", efforts).put("currentModel", model).put("currentEffort", effort)
                .put("modelOption", modelOption).put("effortOption", effortOption);
    }

    static boolean listsOptions(JSONObject found) {
        if (found == null) return false;
        JSONArray models = found.optJSONArray("models"), efforts = found.optJSONArray("efforts");
        return models != null && models.length() > 0 || efforts != null && efforts.length() > 0;
    }

    /** Keeps the offered models for listing; returns the session's own parsed configuration. */
    private JSONObject remember(JSONObject session) throws Exception {
        JSONObject found = sessionCatalog(session);
        if (listsOptions(found)) catalog = found;
        return found;
    }

    static boolean offers(JSONArray list, String id) {
        for (int i = 0; i < list.length(); i++) if (id.equals(list.optJSONObject(i).optString("id"))) return true;
        return false;
    }

    // ---- turns --------------------------------------------------------------------------------

    /** What a turn asks for. {@code model}/{@code effort} may be empty (the session's own). */
    static final class TurnRequest {
        final String thread, turnId, model, effort, permissionMode;
        final JSONArray prompt, userContent;
        final Composer composer;
        /**
         * The turn's entry receipt: true once {@code turn/started} was published and the turn was not
         * refused at that point (screen ledger, removal); false when it was refused there; failed when it
         * never started (another turn runs, the conversation is being removed, an early error).
         */
        final CompletableFuture<Boolean> admission = new CompletableFuture<>();
        TurnRequest(String thread, String turnId, JSONArray prompt, JSONArray userContent, String model, String effort, String permissionMode) {
            this(thread, turnId, prompt, userContent, model, effort, permissionMode, null);
        }
        TurnRequest(String thread, String turnId, JSONArray prompt, JSONArray userContent, String model, String effort, String permissionMode, Composer composer) {
            this.thread = thread; this.turnId = turnId; this.prompt = prompt; this.userContent = userContent;
            this.model = model == null ? "" : model; this.effort = effort == null ? "" : effort;
            this.permissionMode = permissionMode == null || permissionMode.isEmpty() ? "full" : permissionMode;
            this.composer = composer;
        }
    }

    /**
     * Builds a turn's prompt once its ACP session is open, right before {@code session/prompt}: the
     * harness context (all of it when [fresh], a new session that holds nothing the conversation was
     * told), then the user's content. {@link #undelivered} runs when that prompt never reached the agent.
     */
    interface Composer {
        JSONArray prompt(boolean fresh, JSONObject capabilities) throws Exception;
        /** The {@code session/prompt} carrying the composed prompt was written to the agent's stdin. */
        default void written() {}
        void undelivered();
    }

    /**
     * A broker-started turn's start answer from its entry receipt: {@code {turn:{id,status:inProgress}}}
     * only once the turn was admitted and runs; a refused or never-started turn fails.
     */
    static CompletableFuture<JSONObject> started(TurnRequest request) {
        CompletableFuture<JSONObject> answer = new CompletableFuture<>();
        request.admission.whenComplete((admitted, failure) -> {
            if (failure != null) { answer.completeExceptionally(failure instanceof IOException ? failure : new IOException("AGY_TURN_NOT_STARTED", failure)); return; }
            if (!Boolean.TRUE.equals(admitted)) { answer.completeExceptionally(new IOException("AGY_TURN_REJECTED")); return; }
            try { answer.complete(new JSONObject().put("turn", new JSONObject().put("id", request.turnId).put("status", "inProgress"))); }
            catch (Exception impossible) { answer.completeExceptionally(impossible); }
        });
        return answer;
    }

    /** How a turn ended: {@code completed|interrupted|failed}, an error code for failures, the reply. */
    static final class Outcome {
        final String status, error, reply, stopReason;
        Outcome(String status, String error, String reply, String stopReason) { this.status = status; this.error = error; this.reply = reply; this.stopReason = stopReason; }
    }

    /** Why a wait was abandoned before the agent answered; null to keep waiting. */
    interface Stop {
        String reason();
        Stop NONE = () -> null;
        static Stop deadline(long nanos) { return () -> System.nanoTime() > nanos ? STOP_TIMEOUT : null; }
    }
    static final String STOP_CANCELLED = "AGY_CANCELLED", STOP_TIMEOUT = "AGY_TURN_TIMEOUT";

    /** A setup wait (start, load, configure) ended by the turn's cancel or deadline. */
    static final class Stopped extends IOException { Stopped(String reason) { super(reason); } }

    /** Runs one turn to its end. Always emits {@code turn/started} and {@code turn/completed}. */
    Outcome prompt(TurnRequest request) throws Exception {
        // The turn budget and the cancel watch start now, before anything can wait on the agent.
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(turnLimitMillis);
        Turn turn = new Turn(request, deadline);
        if (active.putIfAbsent(request.thread, turn) != null) {
            IOException busy = new IOException("AGY_TURN_RUNNING");
            request.admission.completeExceptionally(busy);
            throw busy;
        }
        // Removal fence, checked once registered: a removal that began earlier is seen here, and one that
        // begins later finds this turn in active and cancels it.
        boolean removed;
        try { removed = bindings.removed(request.thread); } catch (Exception unreadable) { removed = true; }
        if (removed) {
            active.remove(request.thread, turn);
            IOException gone = new IOException("AGY_THREAD_REMOVED");
            request.admission.completeExceptionally(gone);
            throw gone;
        }
        users.incrementAndGet();
        Stop stop = () -> turn.cancelRequested ? STOP_CANCELLED : System.nanoTime() > deadline ? STOP_TIMEOUT : null;
        String status = "failed", error = "", stopReason = "";
        Connection c = null;
        boolean composed = false, confirmed = false;
        CompletableFuture<Void> written = null;
        try {
            turn.started();
            // A refusal at turn/started (screen ledger) cancels the turn synchronously inside started().
            request.admission.complete(!turn.cancelRequested);
            c = connection(stop);
            boolean[] fresh = {false};
            String session = open(c, request.thread, stop, fresh);
            turn.session = session;
            select(c, session, request.model, request.effort, stop);
            turn.timings.sessionReady();
            if (turn.cancelRequested) { status = "interrupted"; stopReason = "cancelled"; return new Outcome(status, "", "", stopReason); }
            JSONArray prompt = request.prompt;
            if (request.composer != null) {
                composed = true;
                long composing = turn.timings.now();
                try { prompt = request.composer.prompt(fresh[0], capabilities(c.init)); }
                catch (Exception unavailable) {
                    turn.timings.prepared((turn.timings.now() - composing) / 1_000_000L);
                    System.err.println("agy prompt context unavailable: " + unavailable.getClass().getSimpleName());
                    throw new IOException(IMAGES_TOO_LARGE.equals(unavailable.getMessage()) ? IMAGES_TOO_LARGE : "AGY_CONTEXT_UNAVAILABLE");
                }
                turn.timings.prepared((turn.timings.now() - composing) / 1_000_000L);
            }
            if (bindings.removed(request.thread)) throw new IOException("AGY_THREAD_REMOVED");
            c.listeners.put(session, turn);
            // Queued for the writer thread: a stuck pipe cannot hold this loop, so cancel and the budget still act.
            Request sent = c.request("session/prompt", new JSONObject().put("sessionId", session).put("prompt", prompt));
            written = sent.written;
            // From the moment the prompt is written, phone-tool calls of this process may bind to this
            // turn; a call arriving earlier is left over from a previous one.
            final Connection owner = c;
            written.thenRun(() -> { turn.promptOwner = owner; turn.timings.promptWritten(); });
            CompletableFuture<JSONObject> answer = sent.answer;
            long stopBy = 0;
            boolean cancelSent = false, timedOut = false;
            JSONObject result;
            while (true) {
                if (composed && !confirmed && written.isDone() && !written.isCompletedExceptionally()) { confirmed = true; confirmWritten(request); }
                try { result = answer.get(50, TimeUnit.MILLISECONDS); turn.delivered = true; break; }
                catch (TimeoutException waiting) {
                    long now = System.nanoTime();
                    if (!cancelSent && (turn.cancelRequested || now > deadline)) {
                        timedOut = !turn.cancelRequested;
                        // From here the turn is over for the chat: grace-period output and questions are dropped.
                        turn.halt();
                        c.notify("session/cancel", new JSONObject().put("sessionId", session));
                        cancelSent = true;
                        stopBy = now + TimeUnit.MILLISECONDS.toNanos(cancelGraceMillis);
                    } else if (cancelSent && now > stopBy) {
                        // The agent never confirmed: end the process; the next turn restarts it.
                        drop(c);
                        status = timedOut ? "failed" : "interrupted";
                        error = "AGY_STOP_UNCONFIRMED";
                        return new Outcome(status, error, turn.reply(), "");
                    }
                }
            }
            stopReason = result.optString("stopReason");
            switch (stopReason) {
                case "end_turn": status = "completed"; break;
                case "cancelled": status = timedOut ? "failed" : "interrupted"; if (timedOut) error = STOP_TIMEOUT; break;
                case "refusal": error = "AGY_REFUSED"; break;
                case "max_tokens": case "max_turn_requests": error = "AGY_STOPPED_EARLY"; break;
                default: error = "AGY_STOPPED_EARLY";
            }
            return new Outcome(status, error, turn.reply(), stopReason);
        } catch (Stopped stopped) {
            boolean cancelled = STOP_CANCELLED.equals(stopped.getMessage());
            status = cancelled ? "interrupted" : "failed";
            error = cancelled ? "" : STOP_TIMEOUT;
            stopReason = cancelled ? "cancelled" : "";
            return new Outcome(status, error, turn.reply(), stopReason);
        } catch (ExecutionException wrapped) {
            Throwable cause = wrapped.getCause();
            error = cause instanceof AcpError && ((AcpError) cause).code == AUTH_REQUIRED ? "AGY_SIGN_IN_REQUIRED"
                    : cause instanceof AcpError ? "AGY_AGENT_ERROR" : "AGY_AGENT_EXITED";
            return new Outcome("failed", error, turn.reply(), "");
        } catch (AcpError failure) {
            error = failure.code == AUTH_REQUIRED ? "AGY_SIGN_IN_REQUIRED" : failure.getMessage() != null && failure.getMessage().startsWith("AGY_") ? failure.getMessage() : "AGY_AGENT_ERROR";
            return new Outcome("failed", error, turn.reply(), "");
        } catch (IOException failure) {
            String message = failure.getMessage() == null ? "" : failure.getMessage();
            error = message.startsWith("AGY_") || message.startsWith("ACP_") ? message : "AGY_AGENT_EXITED";
            return new Outcome("failed", error, turn.reply(), "");
        } finally {
            if (c != null && turn.session != null) c.listeners.remove(turn.session, turn);
            turn.stopPermissions();
            // Receipts are confirmed only once the prompt line was actually written to the agent.
            if (composed && !confirmed && written != null && written.isDone() && !written.isCompletedExceptionally()) { confirmed = true; confirmWritten(request); }
            // The context composed for this prompt never reached the agent: it is sent again next turn.
            if (composed && !turn.delivered) try { request.composer.undelivered(); } catch (Exception ignored) { }
            request.admission.completeExceptionally(new IOException("AGY_TURN_NOT_STARTED"));
            active.remove(request.thread, turn);
            used();
            turn.completed(new Outcome(status, error, "", stopReason));
            TurnTimings.emit(turn.timings.line(request.thread, request.turnId, status, error));
        }
    }

    private static void confirmWritten(TurnRequest request) {
        try { request.composer.written(); } catch (Exception unavailable) { System.err.println("agy prompt receipt not confirmed: " + unavailable.getClass().getSimpleName()); }
    }

    static final String IMAGES_TOO_LARGE = "AGY_IMAGES_TOO_LARGE";

    /** Asks [thread]'s running turn to stop. False when nothing runs there. */
    boolean cancel(String thread, String turnId) {
        Turn turn = active.get(thread);
        if (turn == null || (turnId != null && !turnId.isEmpty() && !turnId.equals(turn.turnId))) return false;
        turn.cancel();
        return true;
    }

    /** Opens [thread]'s ACP session on [c]: reuse, {@code session/load}, or {@code session/new}; persists the binding. */
    private String open(Connection c, String thread, Stop stop, boolean[] fresh) throws Exception {
        if (bindings.removed(thread)) throw new IOException("AGY_THREAD_REMOVED");
        String bound = bindings.acpSession(thread);
        if (bound != null && !bound.isEmpty()) {
            if (c.opened.contains(bound)) return bound;
            JSONObject agent = c.init.optJSONObject("agentCapabilities");
            if (agent != null && agent.optBoolean("loadSession")) {
                try {
                    // Replayed history arrives before any listener is registered and is ignored:
                    // the projection already holds those turns.
                    JSONObject loaded = c.call("session/load", new JSONObject().put("sessionId", bound)
                            .put("cwd", AgyAcpPolicy.DIRECT_CWD).put("mcpServers", host.mcpServers(thread, c)), requestTimeoutMillis, stop);
                    c.configs.put(bound, remember(loaded));
                    c.opened.add(bound);
                    return bound;
                } catch (AcpError error) {
                    if (error.code == AUTH_REQUIRED) throw error;
                    // The agent no longer knows the session: start a new one below.
                }
            }
        }
        JSONObject created = c.call("session/new", new JSONObject().put("cwd", AgyAcpPolicy.DIRECT_CWD).put("mcpServers", host.mcpServers(thread, c)), requestTimeoutMillis, stop);
        String session = created.optString("sessionId");
        if (session.isEmpty() || session.length() > 256) throw new AcpError(-32603, "AGY_PROTOCOL_ERROR");
        c.configs.put(session, remember(created));
        c.opened.add(session);
        // The removal began while the session was being created: it is never bound (nor prompted).
        if (bindings.removed(thread)) throw new IOException("AGY_THREAD_REMOVED");
        bindings.bindAcpSession(thread, session);
        fresh[0] = true;
        return session;
    }

    /**
     * [thread] was archived or deleted: its ACP session is closed on the running agent when the agent
     * offers {@code session/close}, and is never reused by this connection. Best effort, bounded.
     */
    void release(String thread) {
        String bound;
        try { bound = bindings.acpSession(thread); } catch (Exception unreadable) { return; }
        if (bound == null || bound.isEmpty()) return;
        // A use like any other: idle retirement never ends the agent under this session/close.
        users.incrementAndGet();
        try {
            Connection c;
            synchronized (this) { c = connection == null || connection.dead ? null : connection; }
            if (c == null || !c.opened.remove(bound)) return;
            c.configs.remove(bound);
            JSONObject agent = c.init.optJSONObject("agentCapabilities");
            JSONObject sessions = agent == null ? null : agent.optJSONObject("sessionCapabilities");
            if (sessions == null || !sessions.has("close")) return;
            try { c.call("session/close", new JSONObject().put("sessionId", bound), Math.min(requestTimeoutMillis, 5_000), Stop.NONE); }
            catch (Exception ignored) { }
        } finally {
            used();
        }
    }

    /**
     * Applies the requested model and thought level to [session]. The decision to skip a change uses
     * that session's own configuration (from its {@code session/new|load} answer, then each
     * {@code set_config_option} answer), never the catalog another session or a probe last reported.
     */
    private void select(Connection c, String session, String model, String effort, Stop stop) throws Exception {
        JSONObject own = c.configs.get(session);
        JSONObject offered = listsOptions(own) ? own : catalog;
        if (!model.isEmpty()) {
            JSONArray models = offered.optJSONArray("models");
            if (models != null && models.length() > 0) {
                if (!offers(models, model)) throw new IOException("AGY_MODEL_UNAVAILABLE");
                if (own == null || !model.equals(own.optString("currentModel"))) {
                    String option = offered.optString("modelOption");
                    try {
                        JSONObject answer = !option.isEmpty()
                                ? c.call("session/set_config_option", new JSONObject().put("sessionId", session).put("configId", option).put("value", model), requestTimeoutMillis, stop)
                                : c.call("session/set_model", new JSONObject().put("sessionId", session).put("modelId", model), requestTimeoutMillis, stop);
                        own = applied(c, session, answer, "currentModel", model, "AGY_MODEL_UNAVAILABLE");
                    } catch (Exception unknown) {
                        forget(c, session, "currentModel");
                        throw unknown;
                    }
                }
            }
        }
        if (!effort.isEmpty()) {
            JSONObject levels = listsOptions(own) ? own : catalog;
            JSONArray efforts = levels.optJSONArray("efforts");
            String option = levels.optString("effortOption");
            if (efforts != null && efforts.length() > 0 && !option.isEmpty()) {
                if (!offers(efforts, effort)) throw new IOException("AGY_EFFORT_UNSUPPORTED");
                if (own == null || !effort.equals(own.optString("currentEffort"))) {
                    try {
                        JSONObject answer = c.call("session/set_config_option", new JSONObject().put("sessionId", session).put("configId", option).put("value", effort), requestTimeoutMillis, stop);
                        applied(c, session, answer, "currentEffort", effort, "AGY_EFFORT_UNSUPPORTED");
                    } catch (Exception unknown) {
                        forget(c, session, "currentEffort");
                        throw unknown;
                    }
                }
            }
        }
    }

    /**
     * A change whose outcome is unknown (error, cancel, timeout, refusal): the agent may or may not have
     * applied it, so [key] is dropped from [session]'s tracked state and the next turn always sends it again.
     */
    private static void forget(Connection c, String session, String key) {
        c.configs.computeIfPresent(session, (id, before) -> {
            try { JSONObject next = new JSONObject(before.toString()); next.remove(key); return next; }
            catch (Exception impossible) { return null; }
        });
    }

    /**
     * Records [session]'s configuration after a change: the agent's own report when its answer carries
     * {@code configOptions} (refusing a value it did not take), otherwise the value just set.
     */
    private JSONObject applied(Connection c, String session, JSONObject answer, String key, String value, String refusal) throws Exception {
        JSONObject reported = answer == null ? null : sessionCatalog(answer);
        JSONObject next;
        if (listsOptions(reported)) {
            if (!value.equals(reported.optString(key))) throw new IOException(refusal);
            next = reported;
        } else {
            JSONObject before = c.configs.get(session);
            next = before == null ? new JSONObject() : new JSONObject(before.toString());
            next.put(key, value);
        }
        c.configs.put(session, next);
        return next;
    }

    /** Test view: requests still waiting for an answer on the current connection. */
    synchronized int pendingRequests() { return connection == null ? 0 : connection.pending.size(); }

    /** Test view: [session]'s configuration as this runtime tracks it, or null. */
    synchronized JSONObject sessionConfig(String session) throws Exception {
        JSONObject own = connection == null ? null : connection.configs.get(session);
        return own == null ? null : new JSONObject(own.toString());
    }

    /** The agent connection, started (and initialized) when absent or dead. No runtime monitor is held while waiting. */
    Connection connection(Stop stop) throws Exception {
        while (!starter.tryLock(50, TimeUnit.MILLISECONDS)) {
            String reason = stop.reason();
            if (reason != null) throw new Stopped(reason);
        }
        try {
            long startedIn;
            List<Connection> previous;
            synchronized (this) {
                if (connection != null && !connection.dead) return connection;
                if (connection != null && !ending.contains(connection)) ending.add(connection);
                previous = new ArrayList<>(ending);
            }
            for (Connection old : previous) {
                // Idle retirement gives its process a moment to save; never start a second agent beside it.
                long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(retireWaitMillis);
                while (!old.exited.isDone() && System.nanoTime() < until) {
                    String reason = stop.reason();
                    if (reason != null) throw new Stopped(reason);
                    try { old.exited.get(50, TimeUnit.MILLISECONDS); } catch (TimeoutException waiting) { }
                }
                if (!old.exited.isDone()) old.agent.kill();
                // Neither the forced stop nor a finished end() proves the process is gone: confirm it.
                // Still alive means this start is refused (the old one stays listed, so the next start
                // checks it again) rather than a second agent launched beside it.
                if (!old.agent.awaitExit(killWaitMillis)) {
                    old.agent.kill();
                    throw new IOException("AGY_PREVIOUS_AGENT_ALIVE");
                }
                synchronized (this) { ending.remove(old); }
            }
            synchronized (this) {
                if (connection != null && !connection.dead) return connection;
                startedIn = epoch;
            }
            new File(AgyAcpPolicy.DIRECT_HOME, ".tmp").mkdirs();
            Agent agent = launch(launcher, Purpose.INFERENCE, binary, brokerEnv);
            synchronized (this) {
                // close() ran while the child was being started: it never saw this child, so end it here.
                if (epoch != startedIn) { agent.kill(); agent.awaitExit(killWaitMillis); throw new IOException("AGY_AGENT_EXITED"); }
            }
            Connection c = new Connection(agent);
            synchronized (this) {
                if (epoch != startedIn) { ending.add(c); c.close(); throw new IOException("AGY_AGENT_EXITED"); }
                starting = c;
            }
            try {
                JSONObject init = c.call("initialize", new JSONObject().put("protocolVersion", PROTOCOL_VERSION)
                        .put("clientCapabilities", new JSONObject()
                                .put("fs", new JSONObject().put("readTextFile", false).put("writeTextFile", false))
                                .put("terminal", false))
                        .put("clientInfo", new JSONObject().put("name", "taku-os").put("version", "1")), requestTimeoutMillis, stop);
                if (init.optInt("protocolVersion", -1) != PROTOCOL_VERSION) throw new IOException("AGY_PROTOCOL_UNSUPPORTED");
                c.init = init;
                synchronized (this) {
                    // close() while initializing took this connection away (or bumped the epoch): never publish it.
                    if (epoch != startedIn || starting != c || c.dead) throw new IOException("AGY_AGENT_EXITED");
                    starting = null;
                    connection = c;
                }
                return c;
            } catch (Exception failure) {
                synchronized (this) { if (starting == c) starting = null; if (!ending.contains(c)) ending.add(c); }
                c.close();
                throw failure;
            }
        } finally {
            starter.unlock();
        }
    }

    /** Ends the agent. Never waits on the agent or its pipes, even while a write or {@code initialize} is stuck. */
    void close() {
        Connection current, pending;
        synchronized (this) {
            epoch++; current = connection; pending = starting; connection = null; starting = null;
            if (current != null && !ending.contains(current)) ending.add(current);
            if (pending != null && !ending.contains(pending)) ending.add(pending);
        }
        if (current != null) current.close();
        if (pending != null) pending.close();
    }

    private void drop(Connection c) {
        synchronized (this) { if (connection == c) connection = null; if (!ending.contains(c)) ending.add(c); }
        c.close();
    }

    // ---- one running turn -----------------------------------------------------------------------

    /**
     * One turn's projection. Its state only moves forward: running → (cancel requested or budget
     * exhausted) → finished. Once cancel is requested, the budget ran out, or the turn has finished, late agent output and permission requests are
     * dropped under the same monitor that publishes, so nothing reaches the chat after its end.
     */
    private final class Turn {
        final TurnRequest request;
        final String thread, turnId;
        final long deadline;
        volatile boolean cancelRequested;
        volatile String session;
        /** The agent connection this turn's {@code session/prompt} was sent on; null before. */
        volatile Object promptOwner;
        /**
         * Finished, or stopping after its budget ran out (the cancel grace period). Written under the
         * monitor, read without it by {@link #live}.
         */
        private volatile boolean finished, halted;
        final StringBuilder reply = new StringBuilder();
        private String messageItem = "", reasoningItem = "";
        private int items;
        private final Map<String, JSONObject> tools = new LinkedHashMap<>();
        private final Set<CompletableFuture<String>> permissions = Collections.newSetFromMap(new ConcurrentHashMap<>());

        /** Stage timings of this turn's first token, logged once it ends. */
        final TurnTimings timings = new TurnTimings();

        Turn(TurnRequest request, long deadline) { this.request = request; this.thread = request.thread; this.turnId = request.turnId; this.deadline = deadline; }

        synchronized String reply() { return reply.toString(); }

        /** True while agent output may still be published. */
        private boolean open() { return !finished && !cancelRequested && !halted; }
        /**
         * Lock-free on purpose: NativeBridge asks it under its own lock (a call's {@code stillValid}),
         * while {@link #update} holds this monitor and emits into NativeBridge. Taking the monitor here
         * would invert that order.
         */
        boolean live() { return open() && System.nanoTime() <= deadline; }
        /** The agent answered the prompt or streamed anything for it: what the prompt carried reached it. */
        volatile boolean delivered;

        void cancel() {
            synchronized (this) { cancelRequested = true; }
            stopPermissions();
        }

        /** The budget ran out and {@code session/cancel} is being sent: stop publishing, withdraw questions. */
        void halt() {
            synchronized (this) { halted = true; }
            stopPermissions();
        }

        void started() throws Exception {
            JSONObject user = new JSONObject().put("id", turnId + "-user").put("type", "userMessage").put("content", request.userContent);
            emit("turn/started", new JSONObject().put("turn", new JSONObject().put("id", turnId).put("status", "inProgress").put("items", new JSONArray().put(user))));
        }

        synchronized void completed(Outcome outcome) {
            if (finished) return;
            finished = true;
            // A question registered just before this point is withdrawn; none can register after it.
            stopPermissions();
            try {
                closeMessage();
                closeReasoning();
                for (JSONObject tool : tools.values()) if ("inProgress".equals(tool.optString("status"))) {
                    tool.put("status", "failed");
                    emit("item/completed", new JSONObject().put("item", tool));
                }
                JSONObject turn = new JSONObject().put("id", turnId).put("status", outcome.status).put("items", new JSONArray());
                if (!outcome.error.isEmpty()) turn.put("error", new JSONObject().put("message", outcome.error));
                emit("turn/completed", new JSONObject().put("turn", turn));
            } catch (Exception lost) {
                System.err.println("agy turn completion not projected: " + lost.getClass().getSimpleName());
            }
        }

        void emit(String method, JSONObject params) throws Exception {
            params.put("threadId", thread);
            if (!params.has("turn")) params.put("turnId", turnId);
            host.event(new JSONObject().put("method", method).put("params", params));
        }

        private String nextId(String kind) { return turnId + "-" + kind + "-" + (++items); }

        private void closeMessage() throws Exception {
            if (messageItem.isEmpty()) return;
            JSONObject item = new JSONObject().put("id", messageItem).put("type", "agentMessage").put("text", currentMessage).put("phase", JSONObject.NULL);
            emit("item/completed", new JSONObject().put("item", item));
            messageItem = ""; currentMessage = "";
        }
        private String currentMessage = "", currentReasoning = "";

        private void closeReasoning() throws Exception {
            if (reasoningItem.isEmpty()) return;
            JSONObject item = new JSONObject().put("id", reasoningItem).put("type", "reasoning").put("summary", new JSONArray().put(currentReasoning)).put("content", new JSONArray());
            emit("item/completed", new JSONObject().put("item", item).put("completedAtMs", System.currentTimeMillis()));
            reasoningItem = ""; currentReasoning = "";
        }

        /** One {@code session/update}. Runs on the connection's reader thread; dropped once the turn stopped. */
        synchronized void update(JSONObject update) throws Exception {
            delivered = true;
            if (!open()) return;
            switch (update.optString("sessionUpdate")) {
                case "agent_message_chunk": {
                    JSONObject content = update.optJSONObject("content");
                    if (content == null || !"text".equals(content.optString("type"))) return;
                    String text = content.optString("text");
                    if (text.isEmpty()) return;
                    timings.firstChunk();
                    closeReasoning();
                    if (messageItem.isEmpty()) {
                        messageItem = nextId("message");
                        emit("item/started", new JSONObject().put("item", new JSONObject().put("id", messageItem).put("type", "agentMessage").put("text", "").put("phase", JSONObject.NULL)));
                    }
                    currentMessage += text;
                    if (reply.length() < 1_000_000) reply.append(text);
                    emit("item/agentMessage/delta", new JSONObject().put("itemId", messageItem).put("delta", text));
                    return;
                }
                case "agent_thought_chunk": {
                    JSONObject content = update.optJSONObject("content");
                    if (content == null || !"text".equals(content.optString("type"))) return;
                    String text = content.optString("text");
                    if (text.isEmpty()) return;
                    timings.firstChunk();
                    closeMessage();
                    if (reasoningItem.isEmpty()) {
                        reasoningItem = nextId("reasoning");
                        emit("item/started", new JSONObject().put("item", new JSONObject().put("id", reasoningItem).put("type", "reasoning")
                                .put("summary", new JSONArray()).put("content", new JSONArray())).put("startedAtMs", System.currentTimeMillis()));
                    }
                    currentReasoning += text;
                    emit(REASONING_SUMMARY_DELTA, new JSONObject().put("itemId", reasoningItem).put("delta", text).put("summaryIndex", 0));
                    return;
                }
                case "tool_call": case "tool_call_update": {
                    String call = update.optString("toolCallId");
                    if (call.isEmpty() || call.length() > 128) return;
                    closeMessage();
                    closeReasoning();
                    JSONObject tool = tools.get(call);
                    boolean fresh = tool == null;
                    if (fresh) {
                        tool = new JSONObject().put("id", turnId + "-tool-" + call).put("type", "mcpToolCall").put("server", "agy")
                                .put("tool", "tool").put("status", "inProgress").put("arguments", new JSONObject());
                        tools.put(call, tool);
                    }
                    if (update.has("title") && !update.isNull("title")) {
                        String title = AgyAcpPolicy.clip(update.optString("title"), 160);
                        String phone = phoneTool(title);
                        // Taku's own MCP tools project like Codex's taku_phone calls (labels, hidden JSON).
                        if (phone != null) tool.put("server", "taku_phone").put("tool", "taku_phone." + phone);
                        else tool.put("tool", title);
                    }
                    if (update.has("kind") && !update.isNull("kind")) tool.put("kind", AgyAcpPolicy.clip(update.optString("kind"), 32));
                    String status = update.optString("status");
                    boolean done = "completed".equals(status) || "failed".equals(status);
                    if (done) tool.put("status", status);
                    emit(done ? "item/completed" : "item/started", new JSONObject().put("item", new JSONObject(tool.toString())));
                    return;
                }
                default:
            }
        }

        /**
         * A permission request from the agent for this turn; answered by mode or by the user. A request
         * that arrives after the turn stopped is answered "cancelled" without showing anything, and a
         * question shown just as the turn stops is withdrawn (its answer completed with {@code cancel}).
         */
        JSONObject permission(JSONObject params) throws Exception {
            JSONArray offered = params.optJSONArray("options");
            synchronized (this) {
                if (!open()) return outcome("cancel", offered);
                String decided = AgyAcpPolicy.permissionDecision(request.permissionMode, autoApproveAsk);
                if (decided != null) return outcome(decided, offered);
            }
            CompletableFuture<String> answer;
            try { answer = host.permission(thread, turnId, params); }
            catch (Exception unavailable) { return outcome("cancel", offered); }
            synchronized (this) {
                if (!open()) { answer.complete("cancel"); return outcome("cancel", offered); }
                permissions.add(answer);
            }
            String decision;
            try { decision = answer.get(); }
            catch (Exception stopped) { decision = "cancel"; }
            finally { permissions.remove(answer); }
            synchronized (this) { if (!open()) decision = "cancel"; }
            return outcome(decision, offered);
        }

        void stopPermissions() { for (CompletableFuture<String> answer : permissions) answer.complete("cancel"); }
    }

    static final String RESTARTED = "The background service restarted before this turn finished. Check the results of any actions.";

    /** Ids of saved turns marked {@code inProgress} other than [running] (the one this runtime still runs). */
    static List<String> staleTurns(JSONArray turns, String running) {
        List<String> stale = new ArrayList<>();
        for (int i = 0; i < turns.length(); i++) {
            JSONObject turn = turns.optJSONObject(i);
            if (turn == null) continue;
            String id = turn.optString("id"), status = turn.optString("status");
            if (!id.isEmpty() && "inProgress".equals(status) && !id.equals(running)) stale.add(id);
        }
        return stale;
    }

    /** The native {@code turn/completed} that ends [turn] as interrupted with [message]. */
    static JSONObject interrupted(String thread, String turn, String message) throws Exception {
        return new JSONObject().put("method", "turn/completed").put("params", new JSONObject().put("threadId", thread)
                .put("turn", new JSONObject().put("id", turn).put("status", "interrupted").put("items", new JSONArray())
                        .put("error", new JSONObject().put("message", message))));
    }

    private static final java.util.regex.Pattern PHONE_TOOL = java.util.regex.Pattern.compile(
            "(?:^|[^\\w])(?:mcp_{0,2})?taku_phone(?:__|_|\\.|/|:)(?:[0-9a-f]{8}_)?([a-z][a-z0-9]*(?:_[a-z0-9]+)*)");
    /** The bare taku_phone tool an agy tool title names ({@code taku_phone/tap}, {@code mcp_taku_phone_tap}…), or null. */
    static String phoneTool(String title) {
        java.util.regex.Matcher m = PHONE_TOOL.matcher(title == null ? "" : title);
        return m.find() ? m.group(1) : null;
    }

    /**
     * Maps a decision onto the agent's own options: allow once, reject once, or cancelled. Allow once is
     * preferred over allow always: agy may keep an "always" grant in its profile, which every
     * conversation shares, so it could outlive this turn and reach a {@code readOnly} one.
     */
    static JSONObject outcome(String decision, JSONArray offered) throws Exception {
        String[] kinds = "accept".equals(decision) ? new String[]{"allow_once", "allow_always"}
                : "decline".equals(decision) ? new String[]{"reject_once", "reject_always"} : new String[0];
        if (offered != null) for (String kind : kinds)
            for (int i = 0; i < offered.length(); i++) {
                JSONObject option = offered.optJSONObject(i);
                if (option != null && kind.equals(option.optString("kind")))
                    return new JSONObject().put("outcome", "selected").put("optionId", option.optString("optionId"));
            }
        return new JSONObject().put("outcome", "cancelled");
    }

    // ---- the agent connection -------------------------------------------------------------------

    /** One outstanding request: its id (to forget it on timeout) and the agent's answer. */
    static final class Request {
        final long id;
        final CompletableFuture<JSONObject> answer;
        /** Completed once the request's line was written and flushed to the agent's stdin. */
        final CompletableFuture<Void> written;
        Request(long id, CompletableFuture<JSONObject> answer, CompletableFuture<Void> written) { this.id = id; this.answer = answer; this.written = written; }
    }

    /** One line for the writer thread and its write receipt. */
    private static final class Outgoing {
        final byte[] line;
        final CompletableFuture<Void> written = new CompletableFuture<>();
        Outgoing(byte[] line) { this.line = line; }
    }

    final class Connection {
        final Agent agent;
        final OutputStream out;
        final Map<Long, CompletableFuture<JSONObject>> pending = new ConcurrentHashMap<>();
        final Map<String, Turn> listeners = new ConcurrentHashMap<>();
        final Set<String> opened = Collections.synchronizedSet(new HashSet<>());
        /** Each open session's own model/thought-level configuration. */
        final Map<String, JSONObject> configs = new ConcurrentHashMap<>();
        final AtomicLong ids = new AtomicLong();
        private final LinkedBlockingQueue<Outgoing> outbox = new LinkedBlockingQueue<>();
        volatile boolean dead;
        /** Completed once {@link #end} finished, the process included (graceful retirement waits for it). */
        final CompletableFuture<Void> exited = new CompletableFuture<>();
        volatile JSONObject init = new JSONObject();

        Connection(Agent agent) {
            this.agent = agent;
            this.out = agent.stdin();
            Thread writer = new Thread(this::write, "agy-acp-stdin");
            writer.setDaemon(true);
            writer.start();
            Thread reader = new Thread(this::read, "agy-acp-stdout");
            reader.setDaemon(true);
            reader.start();
            Thread errors = new Thread(() -> {
                // Diagnostics stay inside the child; draining keeps it from blocking on a full pipe.
                try (InputStream in = agent.stderr()) { if (in != null) { byte[] b = new byte[4096]; while (in.read(b) != -1) { } } }
                catch (IOException ignored) { }
            }, "agy-acp-stderr");
            errors.setDaemon(true);
            errors.start();
        }

        Request request(String method, JSONObject params) throws IOException {
            long id = ids.incrementAndGet();
            CompletableFuture<JSONObject> answer = new CompletableFuture<>();
            pending.put(id, answer);
            CompletableFuture<Void> written;
            try { written = send(new JSONObject().put("id", id).put("method", method).put("params", params)); }
            catch (IOException failure) { pending.remove(id); throw failure; }
            catch (Exception impossible) { pending.remove(id); throw new IOException("AGY_PROTOCOL_ERROR"); }
            if (dead && pending.remove(id) != null) answer.completeExceptionally(new IOException("AGY_AGENT_EXITED"));
            return new Request(id, answer, written);
        }

        /** A request answered within [timeoutMillis], or abandoned when [stop] says so. Abandoned requests are forgotten. */
        JSONObject call(String method, JSONObject params, long timeoutMillis, Stop stop) throws Exception {
            Request request = request(method, params);
            long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            try {
                while (true) {
                    try { return request.answer.get(50, TimeUnit.MILLISECONDS); }
                    catch (TimeoutException waiting) {
                        String reason = stop.reason();
                        if (reason != null) throw new Stopped(reason);
                        if (System.nanoTime() > until) throw new IOException("AGY_NO_RESPONSE");
                    }
                }
            } catch (ExecutionException failed) {
                Throwable cause = failed.getCause();
                if (cause instanceof Exception) throw (Exception) cause;
                throw failed;
            } finally {
                pending.remove(request.id);
            }
        }

        void notify(String method, JSONObject params) throws Exception { send(new JSONObject().put("method", method).put("params", params)); }

        /** Queues one line for the writer thread; never blocks on the pipe. */
        CompletableFuture<Void> send(JSONObject message) throws Exception {
            if (dead) throw new IOException("AGY_AGENT_EXITED");
            Outgoing line = new Outgoing((message.put("jsonrpc", "2.0").toString() + "\n").getBytes(StandardCharsets.UTF_8));
            outbox.add(line);
            // A line queued just as the connection died is never written.
            if (dead) line.written.completeExceptionally(new IOException("AGY_AGENT_EXITED"));
            return line.written;
        }

        /** The only thread that writes the child's stdin. A kill in {@link #close} unblocks a stuck write. */
        private void write() {
            Outgoing current = null;
            try {
                while (true) {
                    current = outbox.take();
                    if (current.line.length == 0 || dead) break;
                    out.write(current.line);
                    out.flush();
                    current.written.complete(null);
                    current = null;
                }
            } catch (IOException | InterruptedException broken) {
                // The child stopped reading or was ended.
            } finally {
                if (current != null) current.written.completeExceptionally(new IOException("AGY_AGENT_EXITED"));
                for (Outgoing left; (left = outbox.poll()) != null; ) left.written.completeExceptionally(new IOException("AGY_AGENT_EXITED"));
                close();
                try { out.close(); } catch (IOException ignored) { }
            }
        }

        private void read() {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(agent.stdout(), StandardCharsets.UTF_8))) {
                StringBuilder line = new StringBuilder();
                int c;
                while ((c = reader.read()) != -1) {
                    if (c != '\n') { if (line.length() >= MAX_LINE_CHARS) break; line.append((char) c); continue; }
                    String text = line.toString();
                    line.setLength(0);
                    JSONObject message;
                    try { message = new JSONObject(text); } catch (Exception notProtocol) { continue; }
                    try { dispatch(message); } catch (Exception lost) { System.err.println("agy message not handled: " + lost.getClass().getSimpleName()); }
                }
            } catch (IOException ignored) {
                // The agent went away: everything pending fails below.
            } finally {
                close();
            }
        }

        private void dispatch(JSONObject message) throws Exception {
            boolean hasId = message.has("id") && !message.isNull("id");
            String method = message.optString("method");
            if (hasId && method.isEmpty()) {
                CompletableFuture<JSONObject> answer = pending.remove(message.optLong("id", -1));
                if (answer == null) return;
                JSONObject error = message.optJSONObject("error");
                if (error != null) answer.completeExceptionally(new AcpError(error.optInt("code", -32603), AgyAcpPolicy.clip(error.optString("message", "error"), 200)));
                else { JSONObject result = message.optJSONObject("result"); answer.complete(result == null ? new JSONObject() : result); }
                return;
            }
            if (hasId) { agentRequest(message); return; }
            if (!"session/update".equals(method)) return;
            JSONObject params = message.optJSONObject("params");
            if (params == null) return;
            Turn turn = listeners.get(params.optString("sessionId"));
            JSONObject update = params.optJSONObject("update");
            if (turn != null && update != null) turn.update(update);
        }

        /** Requests from the agent. Permission answers may wait for the user, so they run on their own thread. */
        private void agentRequest(JSONObject message) throws Exception {
            Object id = message.get("id");
            if (!"session/request_permission".equals(message.optString("method"))) {
                // No fs/terminal capability was declared; nothing else is served.
                send(new JSONObject().put("id", id).put("error", new JSONObject().put("code", -32601).put("message", "Method not found")));
                return;
            }
            JSONObject params = message.optJSONObject("params");
            Turn turn = params == null ? null : listeners.get(params.optString("sessionId"));
            Thread worker = new Thread(() -> {
                try {
                    JSONObject outcome = turn == null ? new JSONObject().put("outcome", "cancelled") : turn.permission(params);
                    send(new JSONObject().put("id", id).put("result", new JSONObject().put("outcome", outcome)));
                } catch (Exception lost) {
                    System.err.println("agy permission not answered: " + lost.getClass().getSimpleName());
                }
            }, "agy-acp-permission");
            worker.setDaemon(true);
            worker.start();
        }

        /**
         * Ends the connection: the process is killed first (so a write stuck on a full pipe fails at
         * once), then everything waiting fails. The writer thread closes stdin afterwards.
         */
        void close() { end(false); }

        /** Idle retirement: the same ending, but the agent gets SIGTERM and a moment to save its sessions. */
        void retire() {
            Thread ending = new Thread(() -> end(true), "agy-acp-retire");
            ending.setDaemon(true);
            ending.start();
        }

        private void end(boolean graceful) {
            synchronized (this) { if (dead) return; dead = true; }
            if (graceful) agent.destroy(); else agent.kill();
            for (Iterator<CompletableFuture<JSONObject>> it = pending.values().iterator(); it.hasNext(); ) {
                it.next().completeExceptionally(new IOException("AGY_AGENT_EXITED"));
                it.remove();
            }
            for (Turn turn : listeners.values()) turn.stopPermissions();
            outbox.add(new Outgoing(new byte[0]));
            try { host.connectionEnded(this); } catch (Exception ignored) { }
            exited.complete(null);
        }
    }


    // ---- version ------------------------------------------------------------------------------

    /** {@code agy --version}'s first line, sanitized; empty when it cannot be read within [timeoutMillis]. */
    static String version(Launcher launcher, String binary, Map<String, String> brokerEnv, long timeoutMillis) {
        Agent agent;
        try { agent = launch(launcher, Purpose.VERSION, binary, brokerEnv); } catch (IOException unavailable) { return ""; }
        CompletableFuture<String> first = new CompletableFuture<>();
        Thread reader = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(agent.stdout(), StandardCharsets.UTF_8))) {
                String line = in.readLine();
                first.complete(line == null ? "" : line);
            } catch (IOException e) { first.complete(""); }
        }, "agy-version");
        reader.setDaemon(true);
        reader.start();
        try {
            String line = first.get(timeoutMillis, TimeUnit.MILLISECONDS);
            String clean = AgyAcpPolicy.clip(line, 64);
            return clean.matches("[A-Za-z0-9 ._()+:/-]*") ? clean : "";
        } catch (Exception slow) {
            return "";
        } finally {
            agent.destroy();
        }
    }
}
