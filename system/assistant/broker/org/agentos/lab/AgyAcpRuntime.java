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
        /**
         * A detached child ({@link TurnChildren}) that outlives the broker: its output is read from this
         * journal instead of {@link #stdout}, and its turns can be picked up by the next broker
         * ({@link #reattach}). Null for a plain child over pipes.
         */
        default Durable durable() { return null; }
    }

    /**
     * The durable side of a detached child: its stdout journal with a saved cursor, small named records
     * (each in-flight turn, the agent's {@code initialize} answer) and its {@link ToolIntentLog}. Defined
     * here so this runtime never depends on how the child was started.
     */
    interface Durable {
        /** The next complete journal line, waiting up to [waitMillis]; null when none (yet). */
        String nextLine(long waitMillis) throws IOException;
        /** Byte offset just after the last line returned (always a line boundary). */
        long offset();
        void seek(long offset) throws IOException;
        /** The cursor saved by the broker that handled this child before (0 for a new child). */
        long cursor();
        /** Saves [offset] (every frame before it was fully handled) as the cursor. */
        void checkpoint(long offset, long frames) throws IOException;
        void put(String name, JSONObject value) throws IOException;
        JSONObject get(String name);
        void remove(String name);
        List<JSONObject> records(String prefix);
        void intent(String callId, String tool, boolean mutating, JSONObject context) throws IOException;
        void result(String callId) throws IOException;
        boolean resolved(String callId) throws IOException;
        /** Intents without a result: {@code {callId, tool, mutating, context}}. */
        List<JSONObject> unresolved() throws IOException;
        /** The journal outgrew its limit: retire the child as soon as no turn uses it. */
        boolean rotationDue();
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
    static List<Integer> reapOrphans(File proc, java.util.function.IntConsumer kill) { return reapOrphans(proc, kill, Set.of()); }

    /** The same, sparing [keep]: detached children this broker just re-attached ({@link #reattach}). */
    static List<Integer> reapOrphans(File proc, java.util.function.IntConsumer kill, Set<Integer> keep) {
        List<Integer> ended = new ArrayList<>();
        File[] entries = proc == null ? null : proc.listFiles();
        if (entries == null) return ended;
        for (File entry : entries) {
            if (!entry.getName().matches("[0-9]{1,10}")) continue;
            try {
                int pid = Integer.parseInt(entry.getName());
                if (pid <= 1 || keep.contains(pid)) continue;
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
        /**
         * What the projection shows now for one streaming item of [turn] (an {@code agentMessage}'s text, a
         * {@code reasoning} item's first summary part): "" when the item is not there, null when this host
         * keeps no projection. A re-attached turn uses it to send exactly the missing tail of a reply.
         */
        default String projected(String thread, String turn, String item) { return null; }
        /**
         * Live UI auto hot reload ({@link LiveUiEdits}): where [thread]'s turn [turn] reports every file agy's own
         * edit tools finished writing. Null (the default) ignores them. Asked once per turn, when it starts (or on its
         * first finished edit for a turn this broker re-attached).
         */
        default LiveUiEdits liveUiEdits(String thread, String turn) { return null; }
    }

    /**
     * The files agy's own file tools changed in one turn: {@code tool_call}/{@code tool_call_update} with an editing
     * kind ({@link #editingTool}) that ended {@code completed}, each reported once with every target path the call
     * named ({@link #toolPaths}). The host decides what a path means (LiveUiAutoApplyQueue hot-cuts the live-UI
     * workspace's sources). Called on the connection's reader thread under the turn's monitor: an implementation only
     * queues, never blocks, and a throw is logged and ignored (the turn never depends on it).
     */
    interface LiveUiEdits {
        void edited(String path);
        /** The turn ended with [status] (completed, interrupted, failed…): last chance to record the round. */
        void finished(String status);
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

        /**
         * Logs that this call is about to act ({@link ToolIntentLog}) on a detached child, so a broker
         * restart before {@link #result} reports a [mutating] one as {@code INTERRUPTED_UNKNOWN} instead of
         * repeating it. A no-op over pipes.
         */
        void intent(String callId, String tool, boolean mutating) {
            // In memory first, durable or not: a live-steer yield never cancels the turn while this runs.
            turn.toolIntent(callId, mutating);
            Durable d = durable();
            if (d == null) return;
            try { d.intent(callId, tool, mutating, new JSONObject().put("thread", turn.thread).put("turn", turn.turnId)); }
            catch (Exception unavailable) { System.err.println("agy tool intent not logged: " + unavailable.getClass().getSimpleName()); }
        }

        /** The call's effect is complete (it returned, or was refused before acting). */
        void result(String callId) {
            turn.toolResult(callId);
            Durable d = durable();
            if (d == null) return;
            try { d.result(callId); } catch (Exception unavailable) { System.err.println("agy tool result not logged: " + unavailable.getClass().getSimpleName()); }
        }

        private Durable durable() { return turn.promptOwner instanceof Connection ? ((Connection) turn.promptOwner).agent.durable() : null; }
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

    /**
     * Live steer for agy, the protocol-honest way. ACP v1 (and {@code agy acp} 1.5.28, whose {@code initialize}
     * advertises no such capability) has no call that adds input to a running {@code session/prompt}: one prompt
     * runs per session, and {@code session/cancel} is the only mid-turn control. So a steer is delivered as the
     * next prompt of the same session, right after [thread]'s running turn [turnId] yields: once no
     * non-read-only tool call of it is in flight (agy's own edits/commands as reported by
     * {@code tool_call(_update)}, and every mutating Taku phone-tool call, see {@link Ticket#intent}) and tool
     * activity has been quiet for {@link #YIELD_QUIET_MS}, {@link #await} sends {@code session/cancel}.
     * Nothing is ever killed for a yield: the agent's own answer ends the turn ({@code stopReason
     * "steered"}), and only the turn's normal budget can still end it as before. The caller must already have
     * queued the continuation durably (the message itself); this only asks the turn to make room for it.
     * False when [turnId] is not the live turn (it already ended: the continuation simply runs next).
     */
    boolean yieldAtBoundary(String thread, String turnId) {
        Turn t = active.get(thread);
        if (t == null || turnId == null || !turnId.equals(t.turnId) || !t.live()) return false;
        t.yieldRequested = true;
        return true;
    }

    /** What a yield waits for on [thread]'s live turn (titles of the unsafe in-flight tool calls); null when none runs. */
    JSONObject boundary(String thread) throws Exception {
        Turn t = active.get(thread);
        if (t == null) return null;
        JSONArray waiting = t.unsafeTools();
        return new JSONObject().put("turnId", t.turnId).put("yieldRequested", t.yieldRequested).put("waitingFor", waiting)
                .put("safe", t.safeBoundary(System.nanoTime()));
    }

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
    boolean retireIdle() { return retire(false); }

    /** Right after a turn: retires only a connection that is due ({@link #retireNow}), never merely idle. */
    private void retireIfDue() { retire(true); }

    private boolean retire(boolean dueOnly) {
        if (users.get() > 0 || !active.isEmpty()) return false;
        Connection seen;
        synchronized (this) { seen = connection; }
        if (!retireNow(seen) && (dueOnly || System.nanoTime() - lastUsedNanos < TimeUnit.MILLISECONDS.toNanos(idleLimitMillis))) return false;
        if (!starter.tryLock()) return false;
        try {
            Connection current;
            synchronized (this) {
                // Re-checked under the start lock: a turn, probe or release that began (or just ended,
                // refreshing lastUsedNanos) meanwhile keeps the agent.
                if (users.get() > 0 || !active.isEmpty() || connection == null) return false;
                if (!retireNow(connection) && (dueOnly || System.nanoTime() - lastUsedNanos < TimeUnit.MILLISECONDS.toNanos(idleLimitMillis))) return false;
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

    /**
     * A connection that should end as soon as nothing uses it, without the idle wait: one re-attached
     * from a previous broker (its sessions' phone-tool grants died with that broker, so it only finishes
     * the turns it was running), or a detached child whose journal outgrew its limit (rotation: the next
     * turn starts a fresh child with a fresh journal and resumes the conversation with session/load).
     */
    private static boolean retireNow(Connection c) {
        if (c == null) return false;
        if (c.adopted) return true;
        Durable d = c.agent.durable();
        return d != null && d.rotationDue();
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
        /** The broker task this turn answers ("" for a workspace turn), kept in the turn's durable record. */
        volatile String taskId = "";
        /**
         * Further user messages this one turn carries, in order, each its own {@code userMessage} item after
         * the first: live-steer continuations sent while the turn they redirect was still yielding (see
         * {@code AgyAcpChat#absorbSteers}). Their content is already part of [prompt].
         */
        final List<JSONArray> extraUserContents = new ArrayList<>();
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
    /** The stop reason of a turn that yielded to a live steer ({@link #yieldAtBoundary}). */
    static final String STEERED = "steered";
    /** Tool activity must be this quiet before a yield cancels: a tool batch still starting is never cut. */
    static final long YIELD_QUIET_MS = 300;

    /**
     * True for an in-flight agent tool call a yield must wait for. ACP tool kinds {@code read}, {@code search},
     * {@code think} and {@code fetch} change nothing; anything else (edit, delete, move, execute, other, or no
     * kind) may. Taku's own phone tools are judged by their actual intent instead ({@link Ticket#intent}): a
     * mutating one is tracked exactly while it acts, and one that only arrives after the yield is refused
     * before it acts (its turn is no longer live).
     */
    static boolean unsafeKind(String kind, String tool) {
        if (tool != null && tool.startsWith("taku_phone.")) return false;
        switch (kind == null ? "" : kind) {
            case "read": case "search": case "think": case "fetch": return false;
            default: return true;
        }
    }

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
        boolean composed = false;
        final boolean[] confirmed = {false};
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
            long requestId = c.ids.incrementAndGet();
            c.listen(session, turn);
            // A detached child gets the turn's durable record before the prompt line can reach it, so a
            // broker that dies from here on leaves enough for the next one to pick the turn up (reattach).
            turn.record(c, session, requestId);
            // Queued for the writer thread: a stuck pipe cannot hold this loop, so cancel and the budget still act.
            Request sent = c.request("session/prompt", new JSONObject().put("sessionId", session).put("prompt", prompt), requestId);
            written = sent.written;
            // From the moment the prompt is written, phone-tool calls of this process may bind to this
            // turn; a call arriving earlier is left over from a previous one.
            final Connection owner = c;
            written.thenRun(() -> { turn.promptOwner = owner; turn.timings.promptWritten(); });
            final CompletableFuture<Void> line = written;
            final boolean confirms = composed;
            Outcome ended = await(turn, c, session, sent.answer, deadline, () -> {
                if (confirms && !confirmed[0] && line.isDone() && !line.isCompletedExceptionally()) { confirmed[0] = true; confirmWritten(request); }
            });
            status = ended.status; error = ended.error; stopReason = ended.stopReason;
            return ended;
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
            if (composed && !confirmed[0] && written != null && written.isDone() && !written.isCompletedExceptionally()) { confirmed[0] = true; confirmWritten(request); }
            // The context composed for this prompt never reached the agent: it is sent again next turn.
            if (composed && !turn.delivered) try { request.composer.undelivered(); } catch (Exception ignored) { }
            request.admission.completeExceptionally(new IOException("AGY_TURN_NOT_STARTED"));
            active.remove(request.thread, turn);
            // A broker task's record stays until its owner saved the task's end (settled); a turn without
            // a task is done here.
            if (request.taskId.isEmpty()) settled(request.turnId);
            used();
            turn.completed(new Outcome(status, error, "", stopReason));
            TurnTimings.emit(turn.timings.line(request.thread, request.turnId, status, error));
            // A rotated journal (or a re-attached child) ends once nothing uses it.
            retireIfDue();
        }
    }

    /**
     * Waits for [turn]'s {@code session/prompt} answer while honouring its cancel and deadline: on either,
     * {@code session/cancel} and a grace period, then the process is ended. Shared by a turn this broker
     * started and one it re-attached ({@link #finishAdopted}). [poll] runs on every wait step.
     */
    private Outcome await(Turn turn, Connection c, String session, CompletableFuture<JSONObject> answer, long deadline, Runnable poll) throws Exception {
        long stopBy = 0;
        boolean cancelSent = false, timedOut = false;
        JSONObject result;
        while (true) {
            poll.run();
            try { result = answer.get(50, TimeUnit.MILLISECONDS); turn.delivered = true; break; }
            catch (TimeoutException waiting) {
                long now = System.nanoTime();
                if (!cancelSent && !turn.cancelRequested && now <= deadline && turn.yieldRequested && turn.safeBoundary(now)) {
                    // Live steer: a cooperative stop at a safe boundary. The agent keeps its process and session
                    // (the steer is that session's next prompt); grace output is dropped like any stop's. No
                    // escalation: the budget below is the only thing that may still end the process.
                    turn.yielding = true;
                    turn.halt();
                    c.notify("session/cancel", new JSONObject().put("sessionId", session));
                    cancelSent = true;
                    stopBy = deadline;
                } else if (cancelSent && turn.yielding && turn.cancelRequested && stopBy > now + TimeUnit.MILLISECONDS.toNanos(cancelGraceMillis)) {
                    // The user pressed stop while it yielded: from now on it is an ordinary stop.
                    stopBy = now + TimeUnit.MILLISECONDS.toNanos(cancelGraceMillis);
                } else if (cancelSent && turn.yielding && now > deadline && stopBy == deadline) {
                    timedOut = true;
                    stopBy = now + TimeUnit.MILLISECONDS.toNanos(cancelGraceMillis);
                } else if (!cancelSent && (turn.cancelRequested || now > deadline)) {
                    timedOut = !turn.cancelRequested;
                    // From here the turn is over for the chat: grace-period output and questions are dropped.
                    turn.halt();
                    c.notify("session/cancel", new JSONObject().put("sessionId", session));
                    cancelSent = true;
                    stopBy = now + TimeUnit.MILLISECONDS.toNanos(cancelGraceMillis);
                } else if (cancelSent && now > stopBy) {
                    // The agent never confirmed: end the process; the next turn restarts it.
                    drop(c);
                    return new Outcome(timedOut ? "failed" : "interrupted", "AGY_STOP_UNCONFIRMED", turn.reply(), "");
                }
            }
        }
        String stopReason = result.optString("stopReason"), status = "failed", error = "";
        // A yield the agent confirmed (or that the model's own end beat): the turn is over and its reply
        // stands; the user's steer runs next as this session's following prompt.
        if (turn.yielding && !timedOut && !turn.cancelRequested && ("cancelled".equals(stopReason) || "end_turn".equals(stopReason)))
            return new Outcome("completed", "", turn.reply(), STEERED);
        switch (stopReason) {
            case "end_turn": status = "completed"; break;
            case "cancelled": status = timedOut ? "failed" : "interrupted"; if (timedOut) error = STOP_TIMEOUT; break;
            case "refusal": error = "AGY_REFUSED"; break;
            case "max_tokens": case "max_turn_requests": error = "AGY_STOPPED_EARLY"; break;
            default: error = "AGY_STOPPED_EARLY";
        }
        return new Outcome(status, error, turn.reply(), stopReason);
    }

    /** How a failed wait ends a turn, the same way {@link #prompt} maps it. */
    static Outcome failure(Exception failure, String reply) {
        if (failure instanceof Stopped) {
            boolean cancelled = STOP_CANCELLED.equals(failure.getMessage());
            return new Outcome(cancelled ? "interrupted" : "failed", cancelled ? "" : STOP_TIMEOUT, reply, cancelled ? "cancelled" : "");
        }
        if (failure instanceof ExecutionException) {
            Throwable cause = failure.getCause();
            return new Outcome("failed", cause instanceof AcpError && ((AcpError) cause).code == AUTH_REQUIRED ? "AGY_SIGN_IN_REQUIRED"
                    : cause instanceof AcpError ? "AGY_AGENT_ERROR" : "AGY_AGENT_EXITED", reply, "");
        }
        if (failure instanceof AcpError) {
            AcpError e = (AcpError) failure;
            return new Outcome("failed", e.code == AUTH_REQUIRED ? "AGY_SIGN_IN_REQUIRED" : e.getMessage() != null && e.getMessage().startsWith("AGY_") ? e.getMessage() : "AGY_AGENT_ERROR", reply, "");
        }
        String message = failure.getMessage() == null ? "" : failure.getMessage();
        return new Outcome("failed", failure instanceof IOException && (message.startsWith("AGY_") || message.startsWith("ACP_")) ? message : "AGY_AGENT_EXITED", reply, "");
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

    // ---- re-attach after a broker restart (detached children) ------------------------------------

    static final String RECORD_PREFIX = "turn-", INIT_RECORD = "init", RECORD_SCHEMA = "haipro.turn-record/1";
    /** Tool name of an agent-to-client JSON-RPC request in a child's intent log ({@code acp:<id>}). */
    static final String INTERRUPTED_UNKNOWN = "INTERRUPTED_UNKNOWN";

    static String recordName(String turnId) { return RECORD_PREFIX + turnId; }

    /** Turn records written on a detached child, by turn id, until their owner settles them. */
    private final Map<String, Durable> recorded = new ConcurrentHashMap<>();

    /**
     * The broker task of [turnId] recorded its end (state, result, done): the turn's durable record is
     * removed. Until then a broker restart picks the turn up again, so no turn can end twice or never.
     */
    void settled(String turnId) {
        Durable d = turnId == null ? null : recorded.remove(turnId);
        if (d != null) d.remove(recordName(turnId));
    }

    /** One turn a previous broker left running on a detached child, re-attached by this one. */
    static final class Adopted {
        final String taskId, thread, turnId;
        /** How the turn ended, once it has. */
        final CompletableFuture<Outcome> outcome = new CompletableFuture<>();
        Adopted(String taskId, String thread, String turnId) { this.taskId = taskId; this.thread = thread; this.turnId = turnId; }
    }

    /** The connection {@link #reattach} rebuilt, and its turns, until {@link #resumeAdopted}. */
    private Connection adopting;
    private List<Turn> adoptedTurns = new ArrayList<>();

    /**
     * Broker start, before anything else uses this runtime: picks up the turns a previous broker left
     * running on detached [child]. Each turn record the [wanted] test keeps becomes a running turn of
     * this runtime again (so {@link #running}, {@link #cancel} and stale-turn settling see it), and the
     * child's journal is re-read from the earliest such turn's start in replay mode: the turn's state
     * (reply, open message and reasoning items, tools) is rebuilt by the same reducer that streamed it,
     * with nothing published, agent requests held back and answers kept for later. Nothing is sent to the
     * chat until {@link #resumeAdopted}. Returns the adopted turns; empty means nothing to resume here
     * (the caller then ends the child). Records [wanted] refuses are deleted.
     */
    List<Adopted> reattach(Agent child, java.util.function.Predicate<JSONObject> wanted) throws Exception {
        Durable d = child == null ? null : child.durable();
        if (d == null) return new ArrayList<>();
        synchronized (this) { if (connection != null || starting != null || adopting != null) throw new IOException("AGY_ALREADY_RUNNING"); }
        List<JSONObject> records = new ArrayList<>();
        for (JSONObject r : d.records(RECORD_PREFIX)) {
            boolean keep;
            try { keep = validRecord(r) && wanted.test(r); } catch (Exception unreadable) { keep = false; }
            if (keep) records.add(r);
            else try { d.remove(recordName(r.optString("turnId"))); } catch (Exception ignored) { }
        }
        if (records.isEmpty()) return new ArrayList<>();
        Connection c = new Connection(child, true);
        JSONObject init = d.get(INIT_RECORD);
        c.init = init == null ? new JSONObject() : init;
        // Request ids above anything the previous broker sent, so its late answers never match ours.
        long base = System.currentTimeMillis() * 1000L, from = Long.MAX_VALUE, cursor = d.cursor();
        List<Turn> turns = new ArrayList<>();
        List<Adopted> handles = new ArrayList<>();
        try {
            for (JSONObject r : records) {
                String thread = r.getString("thread"), turnId = r.getString("turnId");
                TurnRequest request = new TurnRequest(thread, turnId, new JSONArray(), new JSONArray(), "", "", r.optString("permissionMode", "full"));
                request.taskId = r.optString("taskId");
                long left = Math.max(0, r.optLong("deadlineAtMs") - System.currentTimeMillis());
                Turn turn = new Turn(request, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(left));
                if (active.putIfAbsent(thread, turn) != null) { d.remove(recordName(turnId)); continue; }
                turns.add(turn);
                users.incrementAndGet();
                turn.session = r.getString("session");
                turn.requestId = r.getLong("requestId");
                turn.fromOffset = r.optLong("fromOffset", 0);
                turn.stopAt = r.optLong("stopAt", -1);
                turn.recordOn(c, d, r);
                turn.quiet = true;
                turn.replayCursor = cursor;
                turn.answer = new CompletableFuture<>();
                turn.adopted = new Adopted(request.taskId, thread, turnId);
                c.pending.put(turn.requestId, turn.answer);
                c.listeners.put(turn.session, turn);
                base = Math.max(base, turn.requestId + 1);
                from = Math.min(from, turn.fromOffset);
                handles.add(turn.adopted);
            }
            if (turns.isEmpty()) { c.detach(); return handles; }
            c.ids.set(base);
            c.replaying = true;
            d.seek(Math.max(0, from));
            long start = d.offset();
            for (String line; (line = d.nextLine(0)) != null; ) {
                long end = d.offset();
                JSONObject message = null;
                try { message = new JSONObject(line); } catch (Exception notProtocol) { /* skipped, like the live reader */ }
                if (message != null) synchronized (c.dispatchLock) {
                    c.frameStart = start; c.frameEnd = end;
                    try { c.dispatch(message); } catch (Exception lost) { System.err.println("agy replay frame not handled: " + lost.getClass().getSimpleName()); }
                }
                start = end;
            }
            c.processed = d.offset();
        } catch (Exception failed) {
            // Never leave a half re-attached turn registered: it would hold its conversation "running" forever.
            for (Turn turn : turns) { active.remove(turn.thread, turn); recorded.remove(turn.turnId); users.decrementAndGet(); }
            c.detach();
            throw failed;
        }
        synchronized (this) { connection = c; adopting = c; adoptedTurns = turns; }
        return handles;
    }

    private static boolean validRecord(JSONObject r) {
        return RECORD_SCHEMA.equals(r.optString("schema")) && AgyAcpSessions.validThread(r.optString("thread"))
                && r.optString("turnId").matches("[A-Za-z0-9._-]{1,128}") && !r.optString("session").isEmpty()
                && r.optLong("requestId", 0) > 0 && r.optLong("fromOffset", -1) >= 0;
    }

    /**
     * Second half of a re-attach, once the chat side is up: each adopted turn first brings the chat in line
     * with the journal ({@link Turn#resync}: what was published after the cursor again, minus streamed
     * deltas, then exactly the missing tail of its open message), then the agent requests the previous
     * broker never finished answering are answered (they change nothing, so they are simply run again),
     * phone tools that were in flight are reported (a mutating one as {@code INTERRUPTED_UNKNOWN}, never
     * repeated), answers already in the journal end their turns, and the journal is read on live from
     * where the replay stopped.
     */
    void resumeAdopted() {
        Connection c;
        List<Turn> turns;
        synchronized (this) { c = adopting; turns = adoptedTurns; adopting = null; adoptedTurns = new ArrayList<>(); }
        if (c == null) return;
        Durable d = c.agent.durable();
        for (Turn turn : turns) {
            try { turn.resync(); } catch (Exception lost) { System.err.println("agy re-attached turn not resynced: " + lost.getClass().getSimpleName()); }
            if (turn.stopAt >= 0) turn.cancelRequested = true;
        }
        List<JSONObject> requests, answers;
        synchronized (c.dispatchLock) {
            c.replaying = false;
            requests = new ArrayList<>(c.deferredRequests); answers = new ArrayList<>(c.deferredAnswers);
            c.deferredRequests.clear(); c.deferredAnswers.clear();
        }
        Set<String> again = new HashSet<>();
        for (JSONObject request : requests) {
            String callId = "acp:" + request.opt("id");
            boolean done;
            try { done = d.resolved(callId); } catch (IOException unreadable) { done = false; }
            if (done) continue;
            again.add(callId);
            try { c.agentRequest(request); } catch (Exception lost) { System.err.println("agy request not answered after re-attach: " + lost.getClass().getSimpleName()); }
        }
        try {
            for (JSONObject open : d.unresolved()) {
                String callId = open.optString("callId");
                if (again.contains(callId)) continue;
                if (!callId.startsWith("acp:") && open.optBoolean("mutating", true)) {
                    JSONObject context = open.optJSONObject("context");
                    String turnId = context == null ? "" : context.optString("turn");
                    for (Turn turn : turns) if (turn.turnId.equals(turnId)) turn.interrupted(open.optString("tool"), callId);
                }
                d.result(callId);
            }
        } catch (Exception unreadable) {
            System.err.println("agy intents not settled after re-attach: " + unreadable.getClass().getSimpleName());
        }
        for (JSONObject answer : answers) c.answer(answer);
        for (Turn turn : turns) {
            Thread waiter = new Thread(() -> finishAdopted(turn, c), "agy-acp-adopted-turn");
            waiter.setDaemon(true);
            waiter.start();
        }
        c.startReader();
    }

    /** The rest of a re-attached turn: the same wait and ending as {@link #prompt}. */
    private void finishAdopted(Turn turn, Connection c) {
        Outcome outcome = null;
        try { outcome = await(turn, c, turn.session, turn.answer, turn.deadline, () -> { }); }
        catch (Exception failed) { outcome = failure(failed, turn.reply()); }
        finally {
            c.listeners.remove(turn.session, turn);
            turn.stopPermissions();
            active.remove(turn.thread, turn);
            if (turn.request.taskId.isEmpty()) settled(turn.turnId);
            used();
            if (outcome == null) outcome = new Outcome("failed", "AGY_AGENT_EXITED", turn.reply(), "");
            turn.completed(new Outcome(outcome.status, outcome.error, "", outcome.stopReason));
            turn.adopted.outcome.complete(outcome);
            retireIfDue();
        }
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
                // A later broker that re-attaches this child needs its capabilities (loadSession) without asking again.
                Durable durable = agent.durable();
                if (durable != null) try { durable.put(INIT_RECORD, init); } catch (IOException unavailable) { System.err.println("agy initialize not recorded: " + unavailable.getClass().getSimpleName()); }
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
        /** A live steer waits for this turn's next safe boundary ({@link #yieldAtBoundary}). */
        volatile boolean yieldRequested;
        /** {@code session/cancel} was sent for a steer yield: the turn ends "steered", never killed for it. */
        volatile boolean yielding;
        /** Mutating Taku phone-tool calls between their intent and their result ({@link Ticket#intent}). */
        private final Set<String> mutatingCalls = ConcurrentHashMap.newKeySet();
        /** Agent tool calls held at a permission question: not started, so a yield may cancel them. */
        private final Set<String> awaitingPermission = ConcurrentHashMap.newKeySet();
        /** Last tool start/finish seen ({@link System#nanoTime}); a yield needs it quiet for {@link #YIELD_QUIET_MS}. */
        private volatile long lastToolEvent;
        private final Set<CompletableFuture<String>> permissions = Collections.newSetFromMap(new ConcurrentHashMap<>());

        /** Stage timings of this turn's first token, logged once it ends. */
        final TurnTimings timings = new TurnTimings();
        /** Where finished file edits go ({@link Host#liveUiEdits}); null when the host has none. */
        private LiveUiEdits edits;
        private boolean editsAsked;
        /** Target paths seen per tool call (a {@code tool_call} names them, its {@code tool_call_update} completes it). */
        private final Map<String, Set<String>> toolTargets = new LinkedHashMap<>();
        /** Tool calls whose finished edit was already reported (a repeated {@code completed} reports nothing again). */
        private final Set<String> editsReported = new HashSet<>();

        // ---- durability (detached children only) ----
        /** Journal offset from which this turn's session updates belong to it. */
        long fromOffset;
        /** Journal offset at which the previous broker stopped publishing it (cancel or budget); -1 if it never did. */
        long stopAt = -1;
        long requestId;
        /** Where its record lives, and the record itself (rewritten once when it stops). */
        private Durable recordStore;
        private JSONObject record;
        private Connection recordConnection;
        private final Object recordLock = new Object();
        /** Re-attached: its {@code session/prompt} answer, and the handle its owner waits on. */
        CompletableFuture<JSONObject> answer;
        Adopted adopted;
        /** Replay mode: state is rebuilt from the journal and nothing reaches the host. */
        boolean quiet;
        long replayCursor;
        /** The frame being replayed lies (at least partly) after the cursor: it was never fully published. */
        private boolean afterCursor;
        /** What replay would have published for frames after the cursor, in order. */
        private final List<JSONObject> held = new ArrayList<>();
        /** The open items as of the cursor (what the chat showed when the previous broker last saved it). */
        private String cursorMessageItem = "", cursorMessage = "", cursorReasoningItem = "", cursorReasoning = "";

        Turn(TurnRequest request, long deadline) { this.request = request; this.thread = request.thread; this.turnId = request.turnId; this.deadline = deadline; }

        synchronized String reply() { return reply.toString(); }

        void toolIntent(String callId, boolean mutating) {
            lastToolEvent = System.nanoTime();
            if (mutating && callId != null) mutatingCalls.add(callId);
        }

        void toolResult(String callId) {
            if (callId != null) mutatingCalls.remove(callId);
            lastToolEvent = System.nanoTime();
        }

        /** Titles of agent tool calls in flight that may change something (not held at a permission question). */
        synchronized JSONArray unsafeTools() {
            JSONArray out = new JSONArray();
            for (Map.Entry<String, JSONObject> entry : tools.entrySet()) {
                JSONObject tool = entry.getValue();
                if (!"inProgress".equals(tool.optString("status")) || awaitingPermission.contains(entry.getKey())) continue;
                if (!unsafeKind(tool.optString("kind"), tool.optString("tool"))) continue;
                out.put(tool.optString("tool"));
            }
            for (int i = 0; i < mutatingCalls.size(); i++) out.put("taku_phone");
            return out;
        }

        /** No side-effecting call is in flight and tool activity has been quiet: cancelling now interrupts no write. */
        boolean safeBoundary(long now) {
            if (!mutatingCalls.isEmpty()) return false;
            if (lastToolEvent != 0 && now - lastToolEvent < TimeUnit.MILLISECONDS.toNanos(YIELD_QUIET_MS)) return false;
            return unsafeTools().length() == 0;
        }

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
            markStopped();
        }

        /** The budget ran out and {@code session/cancel} is being sent: stop publishing, withdraw questions. */
        void halt() {
            synchronized (this) { halted = true; }
            stopPermissions();
            markStopped();
        }

        /**
         * Writes this turn's durable record on a detached child: enough for a later broker to find the turn
         * again ({@link #reattach}). Best effort: a record that cannot be written only means this turn
         * would not survive a broker restart, never that it fails.
         */
        void record(Connection c, String session, long requestId) {
            Durable d = c.agent.durable();
            if (d == null || !turnId.matches("[A-Za-z0-9._-]{1,128}")) return;
            try {
                long left = Math.max(0, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                JSONObject r = new JSONObject().put("schema", RECORD_SCHEMA).put("thread", thread).put("turnId", turnId)
                        .put("taskId", request.taskId).put("session", session).put("requestId", requestId).put("fromOffset", fromOffset)
                        .put("permissionMode", request.permissionMode).put("deadlineAtMs", System.currentTimeMillis() + left)
                        .put("createdAtMs", System.currentTimeMillis());
                d.put(recordName(turnId), r);
                this.requestId = requestId;
                recordOn(c, d, r);
            } catch (Exception unavailable) {
                System.err.println("agy turn not recorded for re-attach: " + unavailable.getClass().getSimpleName());
            }
        }

        void recordOn(Connection c, Durable d, JSONObject r) {
            synchronized (recordLock) { recordConnection = c; recordStore = d; record = r; }
            recorded.put(turnId, d);
        }

        /** The previous broker's publishing stopped here: a replay never publishes past it. */
        private void markStopped() {
            synchronized (recordLock) {
                if (recordStore == null || record == null || record.has("stopAt")) return;
                try { record.put("stopAt", recordConnection.processed); recordStore.put(recordName(turnId), record); }
                catch (Exception unavailable) { System.err.println("agy turn stop not recorded: " + unavailable.getClass().getSimpleName()); }
            }
        }

        /** One replayed {@code session/update}: the same reduction as live, published only after the cursor (held). */
        synchronized void replay(JSONObject update, long frameEnd) throws Exception {
            afterCursor = frameEnd > replayCursor;
            update(update);
            if (!afterCursor) { cursorMessageItem = messageItem; cursorMessage = currentMessage; cursorReasoningItem = reasoningItem; cursorReasoning = currentReasoning; }
        }

        /**
         * Leaves replay mode and brings the chat in line with the journal. Held events (frames after the
         * cursor) are published again except streamed deltas: every one of them is a complete item state
         * ({@code item/started}, {@code item/completed}), so publishing one twice changes nothing. Then each
         * open streaming item gets exactly what the chat is missing: the projection's own text when the host
         * keeps one, otherwise the text as of the cursor. When the chat shows something that is not a
         * prefix of the journal's text, the item is completed with the exact text and the next chunk opens
         * a new item. Either way the reply is neither cut nor doubled.
         */
        synchronized void resync() throws Exception {
            quiet = false;
            List<JSONObject> again = new ArrayList<>(held);
            held.clear();
            for (JSONObject event : again) {
                String method = event.optString("method");
                if ("item/agentMessage/delta".equals(method) || REASONING_SUMMARY_DELTA.equals(method)) continue;
                try { host.event(event); } catch (Exception lost) { System.err.println("agy replayed event not projected: " + lost.getClass().getSimpleName()); }
            }
            if (!messageItem.isEmpty()) {
                String shown = host.projected(thread, turnId, messageItem);
                if (shown == null) shown = messageItem.equals(cursorMessageItem) ? cursorMessage : "";
                if (currentMessage.startsWith(shown)) {
                    emit("item/started", new JSONObject().put("item", new JSONObject().put("id", messageItem).put("type", "agentMessage").put("text", "").put("phase", JSONObject.NULL)));
                    String rest = currentMessage.substring(shown.length());
                    if (!rest.isEmpty()) emit("item/agentMessage/delta", new JSONObject().put("itemId", messageItem).put("delta", rest));
                } else closeMessage();
            }
            if (!reasoningItem.isEmpty()) {
                String shown = host.projected(thread, turnId, reasoningItem);
                if (shown == null) shown = reasoningItem.equals(cursorReasoningItem) ? cursorReasoning : "";
                if (currentReasoning.startsWith(shown)) {
                    emit("item/started", new JSONObject().put("item", new JSONObject().put("id", reasoningItem).put("type", "reasoning")
                            .put("summary", new JSONArray()).put("content", new JSONArray())).put("startedAtMs", System.currentTimeMillis()));
                    String rest = currentReasoning.substring(shown.length());
                    if (!rest.isEmpty()) emit(REASONING_SUMMARY_DELTA, new JSONObject().put("itemId", reasoningItem).put("delta", rest).put("summaryIndex", 0));
                } else closeReasoning();
            }
        }

        /** A mutating phone tool was running for this turn when the previous broker died: it may or may not have acted. */
        synchronized void interrupted(String tool, String callId) {
            try {
                String name = tool == null || tool.isEmpty() ? "tool" : AgyAcpPolicy.clip(tool, 120);
                emit("item/completed", new JSONObject().put("item", new JSONObject().put("id", turnId + "-interrupted-" + (++items))
                        .put("type", "mcpToolCall").put("server", "taku_phone").put("tool", name).put("status", "failed")
                        .put("arguments", new JSONObject()).put("callId", AgyAcpPolicy.clip(callId, 128))
                        .put("error", new JSONObject().put("message", INTERRUPTED_UNKNOWN))));
            } catch (Exception lost) {
                System.err.println("agy interrupted tool not projected: " + lost.getClass().getSimpleName());
            }
        }

        /** The host's edit sink for this turn, asked once ({@link Host#liveUiEdits}). */
        private synchronized LiveUiEdits edits() {
            if (!editsAsked) {
                editsAsked = true;
                try { edits = host.liveUiEdits(thread, turnId); }
                catch (Exception unavailable) { System.err.println("agy live-UI edits unavailable: " + unavailable.getClass().getSimpleName()); }
            }
            return edits;
        }

        /** Every target of [call] goes to the host once the call finished as an edit; anything else is ignored. */
        private void editFinished(String call, JSONObject tool, String status) {
            if (!"completed".equals(status) || !editingTool(tool.optString("kind"), tool.optString("tool"))) return;
            Set<String> targets = toolTargets.get(call);
            if (targets == null || targets.isEmpty() || !editsReported.add(call)) return;
            LiveUiEdits sink = edits();
            if (sink == null) return;
            for (String path : targets) {
                try { sink.edited(path); }
                catch (Exception lost) { System.err.println("agy live-UI edit not reported: " + lost.getClass().getSimpleName()); }
            }
        }

        void started() throws Exception {
            edits(); // made now, so explicit liveui/write calls of this turn find it too
            JSONObject user = new JSONObject().put("id", turnId + "-user").put("type", "userMessage").put("content", request.userContent);
            JSONArray users = new JSONArray().put(user);
            for (int i = 0; i < request.extraUserContents.size(); i++)
                users.put(new JSONObject().put("id", turnId + "-user-" + (i + 2)).put("type", "userMessage").put("content", request.extraUserContents.get(i)));
            emit("turn/started", new JSONObject().put("turn", new JSONObject().put("id", turnId).put("status", "inProgress").put("items", users)));
        }

        synchronized void completed(Outcome outcome) {
            if (finished) return;
            finished = true;
            // A question registered just before this point is withdrawn; none can register after it.
            stopPermissions();
            if (edits != null) {
                try { edits.finished(outcome.status); }
                catch (Exception lost) { System.err.println("agy live-UI round not closed: " + lost.getClass().getSimpleName()); }
            }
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
            JSONObject event = new JSONObject().put("method", method).put("params", params);
            if (quiet) { if (afterCursor) held.add(new JSONObject(event.toString())); return; }
            host.event(event);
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
                    lastToolEvent = System.nanoTime();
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
                    Set<String> targets = toolTargets.computeIfAbsent(call, k -> new java.util.LinkedHashSet<>());
                    toolPaths(update, targets);
                    if (done) editFinished(call, tool, status);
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
            JSONObject asked = params.optJSONObject("toolCall");
            String held = asked == null ? "" : asked.optString("toolCallId");
            if (!held.isEmpty()) awaitingPermission.add(held);
            try { return decide(params); }
            finally { if (!held.isEmpty()) { awaitingPermission.remove(held); lastToolEvent = System.nanoTime(); } }
        }

        private JSONObject decide(JSONObject params) throws Exception {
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

    // ---- finished file edits (Live UI auto hot reload) ---------------------------------------------

    /** At most this many target paths are kept per tool call; longer paths are ignored. */
    static final int MAX_TOOL_TARGETS = 16;
    static final int MAX_TARGET_CHARS = 1024;
    /** {@code rawInput} keys agy and other ACP agents name a file with (Antigravity: TargetFile; others: path…). */
    static final List<String> TARGET_KEYS = List.of("Path", "path", "file_path", "filePath", "filepath", "TargetFile", "targetFile",
            "target_file", "AbsolutePath", "absolutePath", "absolute_path", "file", "File", "destination", "Destination",
            "new_path", "newPath", "old_path", "oldPath", "source", "Source");

    /**
     * True when a tool call of ACP [kind] (titled [title]) writes files: kinds {@code edit}, {@code delete} and
     * {@code move}; with no kind (or {@code other}) a title that names a write. A wrong guess costs nothing: only a
     * path inside the live-UI workspace's sources ever leads anywhere.
     */
    static boolean editingTool(String kind, String title) {
        String k = kind == null ? "" : kind.trim().toLowerCase(java.util.Locale.ROOT);
        if (k.equals("edit") || k.equals("delete") || k.equals("move")) return true;
        if (!k.isEmpty() && !k.equals("other")) return false;
        String t = title == null ? "" : title.toLowerCase(java.util.Locale.ROOT);
        for (String word : new String[] {"write", "edit", "replace", "create", "delete", "remove", "rename", "move", "patch", "save"})
            if (t.contains(word)) return true;
        return false;
    }

    /**
     * Adds every file path a {@code tool_call}/{@code tool_call_update} names to [into]: {@code locations[].path},
     * {@code content[].path} of a {@code diff}, and the usual {@code rawInput} keys ({@link #TARGET_KEYS}; a
     * {@code rawInput} sent as a JSON string is read too). Paths are taken verbatim (no resolving): the host checks them.
     */
    static void toolPaths(JSONObject update, Set<String> into) {
        JSONArray locations = update.optJSONArray("locations");
        if (locations != null) for (int i = 0; i < locations.length(); i++) {
            JSONObject location = locations.optJSONObject(i);
            if (location != null) addTarget(location.opt("path"), into);
        }
        JSONArray content = update.optJSONArray("content");
        if (content != null) for (int i = 0; i < content.length(); i++) {
            JSONObject part = content.optJSONObject(i);
            if (part != null && "diff".equals(part.optString("type"))) addTarget(part.opt("path"), into);
        }
        Object raw = update.opt("rawInput");
        if (raw instanceof String && ((String) raw).trim().startsWith("{")) {
            try { raw = new JSONObject((String) raw); } catch (Exception notJson) { raw = null; }
        }
        if (raw instanceof JSONObject) {
            JSONObject input = (JSONObject) raw;
            for (String key : TARGET_KEYS) {
                Object value = input.opt(key);
                if (value instanceof JSONArray) {
                    JSONArray many = (JSONArray) value;
                    for (int i = 0; i < many.length(); i++) addTarget(many.opt(i), into);
                } else addTarget(value, into);
            }
        }
    }

    private static void addTarget(Object value, Set<String> into) {
        if (!(value instanceof String) || into.size() >= MAX_TOOL_TARGETS) return;
        String path = ((String) value).trim();
        if (!path.isEmpty() && path.length() <= MAX_TARGET_CHARS) into.add(path);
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
        /** Picked up from a previous broker ({@link #reattach}): it finishes its turns, then retires. */
        final boolean adopted;
        /**
         * Journal bookkeeping (detached children). Each frame is dispatched under this lock, and a turn's
         * start offset is taken under it too, so a frame is either before a turn or belongs to it.
         */
        final Object dispatchLock = new Object();
        /** Offset just after the last frame fully handled (its effects done): what a checkpoint saves. */
        volatile long processed;
        private long frames;
        /** Replay mode ({@link #reattach}): updates are reduced quietly, requests and answers are held. */
        volatile boolean replaying;
        long frameStart, frameEnd;
        final List<JSONObject> deferredRequests = new ArrayList<>(), deferredAnswers = new ArrayList<>();
        private boolean checkpointFailed;

        Connection(Agent agent) { this(agent, false); }

        /** [adopted]: built by {@link #reattach}; its reader starts only once {@link #resumeAdopted} runs. */
        Connection(Agent agent, boolean adopted) {
            this.agent = agent;
            this.adopted = adopted;
            this.out = agent.stdin();
            Thread writer = new Thread(this::write, "agy-acp-stdin");
            writer.setDaemon(true);
            writer.start();
            if (!adopted) startReader();
            Thread errors = new Thread(() -> {
                // Diagnostics stay inside the child; draining keeps it from blocking on a full pipe.
                try (InputStream in = agent.stderr()) { if (in != null) { byte[] b = new byte[4096]; while (in.read(b) != -1) { } } }
                catch (IOException ignored) { }
            }, "agy-acp-stderr");
            errors.setDaemon(true);
            errors.start();
        }

        void startReader() {
            Thread reader = new Thread(agent.durable() != null ? this::readJournal : this::read, "agy-acp-stdout");
            reader.setDaemon(true);
            reader.start();
        }

        /** Registers [turn] for [session]'s updates, from the current journal position on. */
        void listen(String session, Turn turn) {
            synchronized (dispatchLock) { listeners.put(session, turn); turn.fromOffset = processed; }
        }

        /** A re-attach that kept nothing: lets go of the child without ending it (the caller decides). */
        void detach() { dead = true; outbox.add(new Outgoing(new byte[0])); }

        Request request(String method, JSONObject params) throws IOException { return request(method, params, ids.incrementAndGet()); }

        Request request(String method, JSONObject params, long id) throws IOException {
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

        /**
         * A detached child's output: the journal, from the cursor on. A frame counts as handled once its
         * effects are done (published, request answered or queued, answer delivered); the cursor is saved
         * after that, at most every 50 ms while frames stream, at every pause and after every answer. Once
         * the child has exited, what it wrote is all on disk, so the journal is read to its end first.
         */
        private void readJournal() {
            Durable d = agent.durable();
            long saved = System.nanoTime();
            boolean unsaved = false;
            try {
                while (!dead) {
                    String line = d.nextLine(50);
                    if (line == null) {
                        if (unsaved) { checkpoint(d); unsaved = false; saved = System.nanoTime(); }
                        if (agent.alive()) continue;
                        while (!dead && (line = d.nextLine(0)) != null) handle(d, line);
                        if (!dead) checkpoint(d);
                        break;
                    }
                    boolean answered = handle(d, line);
                    unsaved = true;
                    if (answered || System.nanoTime() - saved > TimeUnit.MILLISECONDS.toNanos(50)) { checkpoint(d); unsaved = false; saved = System.nanoTime(); }
                }
            } catch (IOException ignored) {
                // The journal went away or was truncated under us: everything pending fails below.
            } finally {
                if (unsaved) checkpoint(d);
                close();
            }
        }

        /** One journal frame, dispatched live; true when it answered one of our requests. */
        private boolean handle(Durable d, String line) {
            JSONObject message = null;
            try { message = new JSONObject(line); } catch (Exception notProtocol) { /* skipped */ }
            synchronized (dispatchLock) {
                frameStart = processed;
                frameEnd = d.offset();
                if (message != null) {
                    try { dispatch(message); } catch (Exception lost) { System.err.println("agy message not handled: " + lost.getClass().getSimpleName()); }
                }
                processed = frameEnd;
                frames++;
            }
            return message != null && message.has("id") && message.optString("method").isEmpty();
        }

        private void checkpoint(Durable d) {
            try { d.checkpoint(processed, frames); checkpointFailed = false; }
            catch (IOException unavailable) {
                if (!checkpointFailed) System.err.println("agy journal cursor not saved: " + unavailable.getClass().getSimpleName());
                checkpointFailed = true;
            }
        }

        private void dispatch(JSONObject message) throws Exception {
            boolean hasId = message.has("id") && !message.isNull("id");
            String method = message.optString("method");
            if (hasId && method.isEmpty()) {
                if (replaying) { if (pending.containsKey(message.optLong("id", -1))) deferredAnswers.add(message); return; }
                answer(message);
                return;
            }
            if (hasId) { if (replaying) deferredRequests.add(message); else agentRequest(message); return; }
            if (!"session/update".equals(method)) return;
            JSONObject params = message.optJSONObject("params");
            if (params == null) return;
            Turn turn = listeners.get(params.optString("sessionId"));
            JSONObject update = params.optJSONObject("update");
            if (turn == null || update == null) return;
            if (replaying) {
                // Only the frames that were this turn's when it ran, and none past where its publishing stopped.
                if (frameStart >= turn.fromOffset && (turn.stopAt < 0 || frameStart < turn.stopAt)) turn.replay(update, frameEnd);
                return;
            }
            turn.update(update);
        }

        /** An answer to one of our requests. */
        void answer(JSONObject message) {
            CompletableFuture<JSONObject> answer = pending.remove(message.optLong("id", -1));
            if (answer == null) return;
            JSONObject error = message.optJSONObject("error");
            if (error != null) answer.completeExceptionally(new AcpError(error.optInt("code", -32603), AgyAcpPolicy.clip(error.optString("message", "error"), 200)));
            else { JSONObject result = message.optJSONObject("result"); answer.complete(result == null ? new JSONObject() : result); }
        }

        /**
         * Requests from the agent. Permission answers may wait for the user, so they run on their own thread.
         * On a detached child each is logged as an intent first and resolved once its answer was written,
         * so a broker restart in between answers it again (answering changes nothing by itself).
         */
        void agentRequest(JSONObject message) throws Exception {
            Object id = message.get("id");
            String method = message.optString("method");
            String callId = "acp:" + id;
            Durable d = agent.durable();
            if (d != null) {
                try { d.intent(callId, method, false, null); }
                catch (IOException unavailable) { System.err.println("agy request intent not logged: " + unavailable.getClass().getSimpleName()); }
            }
            if (!"session/request_permission".equals(method)) {
                // No fs/terminal capability was declared; nothing else is served.
                resolveOnWrite(d, callId, send(new JSONObject().put("id", id).put("error", new JSONObject().put("code", -32601).put("message", "Method not found"))));
                return;
            }
            JSONObject params = message.optJSONObject("params");
            Turn turn = params == null ? null : listeners.get(params.optString("sessionId"));
            Thread worker = new Thread(() -> {
                try {
                    JSONObject outcome = turn == null ? new JSONObject().put("outcome", "cancelled") : turn.permission(params);
                    resolveOnWrite(d, callId, send(new JSONObject().put("id", id).put("result", new JSONObject().put("outcome", outcome))));
                } catch (Exception lost) {
                    System.err.println("agy permission not answered: " + lost.getClass().getSimpleName());
                }
            }, "agy-acp-permission");
            worker.setDaemon(true);
            worker.start();
        }

        private void resolveOnWrite(Durable d, String callId, CompletableFuture<Void> written) {
            if (d == null) return;
            written.thenRun(() -> {
                try { d.result(callId); } catch (IOException unavailable) { System.err.println("agy request result not logged: " + unavailable.getClass().getSimpleName()); }
            });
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
