package org.agentos.lab;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Taku's phone tools for {@code agy acp}, as one MCP server per ACP session: a thin transport over the
 * very tools Codex gets. {@link Backend#tools} is {@link PhoneNativeTools#definitions}' schema and
 * {@link Backend#call} goes through {@link NativeBridge#phoneCall} (active-turn check, read-only/ask
 * modes, question cards, dedicated-screen authorization, {@link PhoneNativeTools#execute}); nothing
 * here decides what a tool may do.
 *
 * <p>Transport. agy {@code 1.5.x} offers no MCP-over-HTTP capability, so each session gets ACP's
 * mandatory stdio form: agy starts {@link AgyMcpRelay} (the broker's own jar under
 * {@code /system/bin/app_process}), which connects to this listener on {@code 127.0.0.1} (random port)
 * and relays MCP's newline-delimited JSON-RPC both ways. The port changes with every broker start, so
 * the relay reads the live one from {@link #endpointFile} first and treats the grant's port as a
 * fallback; it retries a refused connection briefly and otherwise answers MCP errors, never crashing.
 *
 * <p>Binding. Every {@link #grant} is a fresh 256-bit token bound to one Taku conversation and to the
 * agent process it was issued for. The relay's first line must carry it (compared in constant time);
 * the conversation a call acts for is the grant's, never anything in the call. A grant ends with its
 * agent process ({@link #revokeOwner}) or its conversation ({@link #revokeThread}); its connections are
 * closed and its calls in flight are answered as stopped. Calls arriving with no live turn of that
 * conversation are refused at once, on the connection's reader thread, without taking a worker: each
 * call is bound to its turn there ({@link Backend#bind}) and its worker acts for that fixed turn only.
 * Tokens are never logged.
 *
 * <p>Resource bounds. At most {@link #maxConnections} sockets exist at once, authenticated or not;
 * a connection must present its token within one overall {@link #handshakeMillis} deadline (not a
 * per-read timeout a slow sender could keep renewing) and in at most {@link #MAX_HELLO_CHARS}
 * characters. Every accepted socket is tracked, so {@link #close} closes them all, handshaking ones
 * included. A call holds an in-flight slot (per grant and overall) for its whole worker lifetime,
 * reply write included. A connection that drops stops its calls still in flight, which withdraws
 * their cards (the backend reacts to the answer completing).
 */
final class AgyMcpServer implements AutoCloseable {
    static final String NAME = "taku_phone";
    static final String RELAY_CLASS = "org.agentos.lab.AgyMcpRelay";
    static final String APP_PROCESS = "/system/bin/app_process";
    static final String BROKER_JAR = "/system_ext/framework/agentos-task-broker.jar";
    static final String PORT_VARIABLE = "TAKU_MCP_PORT", TOKEN_VARIABLE = "TAKU_MCP_TOKEN";
    /** Where the relay reads the running broker's port ({@link #endpointFile}); see {@link AgyMcpRelay}. */
    static final String ENDPOINT_VARIABLE = "TAKU_MCP_ENDPOINT";
    /** Platform variables app_process needs to start the relay; values come from the broker's own environment. */
    static final List<String> RELAY_PLATFORM_VARIABLES = List.of("ANDROID_ROOT", "ANDROID_DATA", "ANDROID_ART_ROOT",
            "ANDROID_I18N_ROOT", "ANDROID_TZDATA_ROOT", "ANDROID_RUNTIME_ROOT", "BOOTCLASSPATH", "DEX2OATBOOTCLASSPATH");
    static final String PROTOCOL_VERSION = "2025-06-18";
    private static final int MAX_LINE_CHARS = 4 * 1024 * 1024;
    /** The relay's first line is {@code {"token":"<64 hex>"}}: anything longer is not a relay. */
    static final int MAX_HELLO_CHARS = 256;
    /** Bounds (package-visible so tests can make them small). */
    int maxConnections = 32, maxInFlightPerGrant = 8, maxInFlightTotal = 16;
    long handshakeMillis = 5_000;
    /** Starts a call's worker (tests replace it to run workers late). */
    java.util.function.Consumer<Thread> workers = Thread::start;

    /** The one turn a call was bound to when it arrived; {@link #live} re-checks that very turn. */
    interface Binding { boolean live(); }

    /** The tool surface: the shared schema and the shared executor path. */
    interface Backend {
        /** {@link PhoneNativeTools#definitions}' tools ({@code name}, {@code description}, {@code inputSchema}). */
        JSONArray tools() throws Exception;
        /**
         * Binds a call of [thread] that just arrived on a grant of agent process [owner] to that
         * process's live turn, or null when there is none. Called on the connection's reader thread the
         * moment the request is read, before any worker exists, so a worker that runs late can never
         * bind the call to a turn that started after it arrived.
         */
        Binding bind(String thread, Object owner) throws Exception;
        /**
         * Runs [tool] for [thread] within the turn [turn] it was bound to on arrival and completes
         * [answer] with a {@link PhoneNativeTools}-shaped result ({@code success}, {@code contentItems}).
         * [granted] stays true while the grant is unrevoked, the conversation is not being removed, the
         * call is still wanted (its connection is up) and [turn] is still live; the backend re-checks it
         * right before acting.
         */
        void call(String thread, Binding turn, String tool, JSONObject arguments, BooleanSupplier granted, CompletableFuture<JSONObject> answer) throws Exception;
    }

    private final Backend backend;
    private final Map<String, String> brokerEnv;
    /**
     * The file naming this broker's listener port ({@code {"port":N}}), rewritten whenever a listener
     * starts. A relay reads it on every connection attempt, so one started with a previous broker's
     * port (an agy process that outlived it, a replayed session entry) still finds the live listener
     * instead of failing with ECONNREFUSED. Null: no file (the grant's port is the only source).
     */
    private final File endpointFile;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Grant> grants = new ConcurrentHashMap<>();
    private ServerSocket listener;
    private volatile boolean closed;
    /** Every accepted socket until its connection ends, handshaking ones included. */
    private final Set<Socket> accepted = ConcurrentHashMap.newKeySet();
    private final Object slots = new Object();
    private int inFlight;
    /** The removal fence: no grant is issued for, and no call acts for, a conversation being removed. */
    private volatile Predicate<String> removed = thread -> false;

    void removalFence(Predicate<String> fence) { removed = fence == null ? thread -> false : fence; }

    private static final class Grant {
        final String token, thread;
        final Object owner;
        final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
        final Set<CompletableFuture<JSONObject>> calls = ConcurrentHashMap.newKeySet();
        int inFlight;
        volatile boolean revoked;
        Grant(String token, String thread, Object owner) { this.token = token; this.thread = thread; this.owner = owner; }
    }

    AgyMcpServer(Backend backend, Map<String, String> brokerEnv) { this(backend, brokerEnv, null); }

    AgyMcpServer(Backend backend, Map<String, String> brokerEnv, File endpointFile) {
        this.backend = backend;
        this.brokerEnv = brokerEnv == null ? Map.of() : brokerEnv;
        this.endpointFile = endpointFile;
    }

    /** Publishes [port] atomically (write a sibling, then rename); a failure only loses the hint. */
    private void publishEndpoint(int port) {
        if (endpointFile == null) return;
        try {
            File dir = endpointFile.getAbsoluteFile().getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs()) throw new IOException("no directory");
            File next = new File(dir, endpointFile.getName() + ".next");
            Files.write(next.toPath(), ("{\"port\":" + port + "}\n").getBytes(StandardCharsets.UTF_8));
            Files.move(next.toPath(), endpointFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception unavailable) {
            System.err.println("agy mcp endpoint not published: " + unavailable.getClass().getSimpleName());
        }
    }

    /** Removes the endpoint file if it still names [port] (a newer broker's file is left alone). */
    private void withdrawEndpoint(int port) {
        if (endpointFile == null) return;
        try {
            String text = new String(Files.readAllBytes(endpointFile.toPath()), StandardCharsets.UTF_8);
            if (new JSONObject(text).optInt("port", -1) == port) Files.deleteIfExists(endpointFile.toPath());
        } catch (Exception gone) {
            // Already removed or replaced.
        }
    }

    /**
     * At broker start, before any listener exists: a previous broker's endpoint file names a dead port.
     * Removing it makes stale relays fall back at once instead of trying it (they fail either way).
     */
    static void clearStaleEndpoint(File endpointFile) {
        if (endpointFile == null) return;
        try { Files.deleteIfExists(endpointFile.toPath()); } catch (Exception ignored) { }
    }

    /** The listening port (started on first use). */
    synchronized int port() throws IOException {
        if (closed) throw new IOException("AGY_MCP_CLOSED");
        if (listener == null) {
            ServerSocket socket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            listener = socket;
            Thread accept = new Thread(() -> accept(socket), "agy-mcp-accept");
            accept.setDaemon(true);
            accept.start();
            // Published once accepting: a relay that reads it can connect at once.
            publishEndpoint(socket.getLocalPort());
        }
        return listener.getLocalPort();
    }

    /**
     * A new grant for [thread] on agent process [owner]: the ACP {@code McpServerStdio} entry to put in
     * that session's {@code session/new|load} {@code mcpServers}.
     */
    JSONObject grant(String thread, Object owner) throws Exception {
        if (thread == null || thread.isEmpty() || owner == null) throw new IOException("AGY_MCP_GRANT_INVALID");
        int port = port();
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        StringBuilder token = new StringBuilder();
        for (byte b : bytes) token.append(String.format("%02x", b & 0xff));
        if (removed.test(thread)) throw new IOException("AGY_MCP_THREAD_REMOVED");
        Grant grant = new Grant(token.toString(), thread, owner);
        grants.put(grant.token, grant);
        // Re-checked once published: a removal that began meanwhile either sees this grant when it
        // revokes the conversation's grants, or is seen here.
        if (removed.test(thread)) { grants.remove(grant.token); grant.revoked = true; throw new IOException("AGY_MCP_THREAD_REMOVED"); }
        JSONArray env = new JSONArray();
        for (String key : RELAY_PLATFORM_VARIABLES) {
            String value = brokerEnv.get(key);
            if (value != null && value.startsWith("/")) env.put(new JSONObject().put("name", key).put("value", value));
        }
        env.put(new JSONObject().put("name", "CLASSPATH").put("value", BROKER_JAR));
        env.put(new JSONObject().put("name", PORT_VARIABLE).put("value", Integer.toString(port)));
        if (endpointFile != null) env.put(new JSONObject().put("name", ENDPOINT_VARIABLE).put("value", endpointFile.getAbsolutePath()));
        env.put(new JSONObject().put("name", TOKEN_VARIABLE).put("value", grant.token));
        return new JSONObject().put("name", NAME).put("command", APP_PROCESS)
                .put("args", new JSONArray().put("/system/bin").put(RELAY_CLASS)).put("env", env);
    }

    /** Grants alive for [thread] (tests and diagnostics). */
    int grants(String thread) { int n = 0; for (Grant g : grants.values()) if (g.thread.equals(thread) && !g.revoked) n++; return n; }

    /** The agent process [owner] ended: every grant issued for its sessions ends. */
    void revokeOwner(Object owner) { revoke(g -> g.owner == owner); }

    /** [thread] was archived or deleted: its grants end on every agent process. */
    void revokeThread(String thread) { revoke(g -> g.thread.equals(thread)); }

    /** [thread]'s turn ended: its calls still in flight are answered as stopped (their cards are already gone). */
    void settle(String thread) {
        for (Grant g : grants.values()) if (g.thread.equals(thread)) stopCalls(g);
    }

    private interface Match { boolean test(Grant g); }

    private void revoke(Match match) {
        for (Iterator<Grant> it = grants.values().iterator(); it.hasNext(); ) {
            Grant g = it.next();
            if (!match.test(g)) continue;
            it.remove();
            g.revoked = true;
            stopCalls(g);
            for (Socket socket : g.sockets) try { socket.close(); } catch (IOException ignored) { }
        }
    }

    private static void stopCalls(Grant g) {
        for (CompletableFuture<JSONObject> call : g.calls) {
            try { call.complete(failure("This execution turn has stopped; the phone operation was not performed")); }
            catch (Exception impossible) { call.completeExceptionally(impossible); }
        }
    }

    @Override
    public void close() {
        ServerSocket socket;
        synchronized (this) { closed = true; socket = listener; listener = null; }
        if (socket != null) { withdrawEndpoint(socket.getLocalPort()); try { socket.close(); } catch (IOException ignored) { } }
        revoke(g -> true);
        synchronized (accepted) { for (Socket open : accepted) try { open.close(); } catch (IOException ignored) { } }
    }

    /** Sockets currently open (tests and diagnostics). */
    int connections() { return accepted.size(); }

    /** Calls holding an in-flight slot (tests and diagnostics). */
    int inFlight() { synchronized (slots) { return inFlight; } }

    // ---- connections ---------------------------------------------------------------------------

    private void accept(ServerSocket socket) {
        while (!socket.isClosed()) {
            Socket client;
            try { client = socket.accept(); } catch (IOException stopped) { break; }
            boolean admitted;
            synchronized (accepted) {
                // Unauthenticated connections count too: a flood of idle sockets cannot exhaust the broker.
                admitted = !closed && accepted.size() < maxConnections;
                if (admitted) accepted.add(client);
            }
            if (!admitted) { try { client.close(); } catch (IOException ignored) { } continue; }
            Thread serve = new Thread(() -> serve(client), "agy-mcp-connection");
            serve.setDaemon(true);
            try { serve.start(); }
            catch (Throwable unavailable) { accepted.remove(client); try { client.close(); } catch (IOException ignored) { } }
        }
    }

    private void serve(Socket client) {
        Grant grant = null;
        // This connection's calls still in flight; stopped when it ends.
        Set<CompletableFuture<JSONObject>> mine = ConcurrentHashMap.newKeySet();
        try (Socket socket = client) {
            if (closed) return;
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            OutputStream out = socket.getOutputStream();
            grant = authenticate(readHello(socket, in, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(handshakeMillis)));
            if (grant == null) return;
            grant.sockets.add(socket);
            if (grant.revoked) return;
            socket.setSoTimeout(0);
            String line;
            while ((line = readLine(in)) != null) {
                JSONObject message;
                try { message = new JSONObject(line); } catch (Exception notJson) { continue; }
                handle(grant, message, out, mine);
            }
        } catch (IOException ended) {
            // The relay or the agent went away.
        } finally {
            if (grant != null) grant.sockets.remove(client);
            accepted.remove(client);
            // Nobody is left to receive these answers: stop the calls (their cards are withdrawn).
            for (CompletableFuture<JSONObject> call : mine) {
                try { call.complete(failure("The phone tool connection ended; the phone operation was not performed")); }
                catch (Exception impossible) { call.completeExceptionally(impossible); }
            }
        }
    }

    /**
     * The relay's first line, read within one overall deadline (each read's timeout is what is left of
     * it) and at most {@link #MAX_HELLO_CHARS} long. Null at end of stream.
     */
    private static String readHello(Socket socket, BufferedReader in, long until) throws IOException {
        StringBuilder line = new StringBuilder();
        while (true) {
            long left = TimeUnit.NANOSECONDS.toMillis(until - System.nanoTime());
            if (left <= 0) throw new IOException("handshake timed out");
            socket.setSoTimeout((int) Math.min(Integer.MAX_VALUE, Math.max(1, left)));
            int c = in.read();
            if (c == -1) return null;
            if (c == '\n') return line.toString();
            if (line.length() >= MAX_HELLO_CHARS) throw new IOException("handshake too long");
            line.append((char) c);
        }
    }

    /** The relay's first line: {@code {"token":"…"}} naming a live grant, compared in constant time. */
    private Grant authenticate(String hello) {
        if (hello == null) return null;
        String token;
        try { token = new JSONObject(hello).optString("token"); } catch (Exception notJson) { return null; }
        if (token.length() != 64) return null;
        byte[] offered = token.getBytes(StandardCharsets.UTF_8);
        Grant found = null;
        for (Grant g : grants.values())
            if (MessageDigest.isEqual(offered, g.token.getBytes(StandardCharsets.UTF_8))) found = g;
        return found == null || found.revoked || removed.test(found.thread) ? null : found;
    }

    private static String readLine(BufferedReader in) throws IOException {
        StringBuilder line = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') return line.toString();
            if (line.length() >= MAX_LINE_CHARS) throw new IOException("line too long");
            line.append((char) c);
        }
        return line.length() == 0 ? null : line.toString();
    }

    private void handle(Grant grant, JSONObject message, OutputStream out, Set<CompletableFuture<JSONObject>> mine) throws IOException {
        Object id = message.opt("id");
        String method = message.optString("method");
        if (id == null || JSONObject.NULL.equals(id)) return; // notifications (initialized, cancelled) need no answer
        try {
            switch (method) {
                case "initialize": {
                    JSONObject params = message.optJSONObject("params");
                    String version = params == null ? "" : params.optString("protocolVersion");
                    reply(out, id, new JSONObject().put("protocolVersion", version.matches("\\d{4}-\\d{2}-\\d{2}") ? version : PROTOCOL_VERSION)
                            .put("capabilities", new JSONObject().put("tools", new JSONObject().put("listChanged", false)))
                            .put("serverInfo", new JSONObject().put("name", NAME).put("version", "1")));
                    return;
                }
                case "ping": reply(out, id, new JSONObject()); return;
                case "tools/list": reply(out, id, new JSONObject().put("tools", mcpTools(backend.tools()))); return;
                case "tools/call": call(grant, id, message.optJSONObject("params"), out, mine); return;
                default: error(out, id, -32601, "Method not found");
            }
        } catch (IOException transport) {
            throw transport;
        } catch (Exception failure) {
            error(out, id, -32603, "Tool server error");
        }
    }

    private void call(Grant grant, Object id, JSONObject params, OutputStream out, Set<CompletableFuture<JSONObject>> mine) throws Exception {
        String tool = params == null ? "" : params.optString("name");
        JSONObject arguments = params == null ? null : params.optJSONObject("arguments");
        if (arguments == null) arguments = new JSONObject();
        if (!offered(mcpTools(backend.tools()), tool)) { error(out, id, -32602, "Unknown tool"); return; }
        // Bound here, on the reader thread, the moment the request is read: the worker below may run
        // late (after this process's next turn wrote its prompt) and must still act for this turn only.
        Binding turn = grant.revoked || closed || removed.test(grant.thread) ? null : backend.bind(grant.thread, grant.owner);
        if (turn == null) { reply(out, id, mcpResult(failure("This execution turn has stopped; the late phone operation was not performed"))); return; }
        if (!reserve(grant)) { reply(out, id, mcpResult(failure("Too many phone operations at once; wait for one to finish"))); return; }
        CompletableFuture<JSONObject> answer = new CompletableFuture<>();
        mine.add(answer);
        grant.calls.add(answer);
        if (grant.revoked) stopCalls(grant);
        final JSONObject args = arguments;
        BooleanSupplier granted = () -> !grant.revoked && !closed && !answer.isDone() && !removed.test(grant.thread) && turn.live();
        Thread worker = new Thread(() -> {
            try {
                if (!answer.isDone()) {
                    if (!granted.getAsBoolean()) answer.complete(failure("This execution turn has stopped; the phone operation was not performed"));
                    else backend.call(grant.thread, turn, tool, args, granted, answer);
                }
                JSONObject result = answer.get();
                reply(out, id, mcpResult(result));
            } catch (Exception failure) {
                try { reply(out, id, mcpResult(failure("The phone operation failed"))); } catch (Exception ignored) { }
            } finally {
                // The slot is held until the reply was written (or could not be).
                grant.calls.remove(answer);
                mine.remove(answer);
                release(grant);
            }
        }, "agy-mcp-call");
        worker.setDaemon(true);
        try { workers.accept(worker); }
        catch (Throwable unavailable) { grant.calls.remove(answer); mine.remove(answer); release(grant); throw new IOException("AGY_MCP_BUSY"); }
    }

    /** Takes an in-flight slot for [grant] (per grant and overall); false when either is exhausted. */
    private boolean reserve(Grant grant) {
        synchronized (slots) {
            if (grant.inFlight >= maxInFlightPerGrant || inFlight >= maxInFlightTotal) return false;
            grant.inFlight++;
            inFlight++;
            return true;
        }
    }

    private void release(Grant grant) {
        synchronized (slots) { grant.inFlight--; inFlight--; }
    }

    private static boolean offered(JSONArray tools, String name) {
        if (name == null || name.isEmpty() || tools == null) return false;
        for (int i = 0; i < tools.length(); i++) {
            JSONObject tool = tools.optJSONObject(i);
            if (tool != null && name.equals(tool.optString("name"))) return true;
        }
        return false;
    }

    private static void reply(OutputStream out, Object id, JSONObject result) throws IOException {
        try { write(out, new JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result)); }
        catch (IOException e) { throw e; } catch (Exception e) { throw new IOException("encode"); }
    }

    private static void error(OutputStream out, Object id, int code, String message) throws IOException {
        try { write(out, new JSONObject().put("jsonrpc", "2.0").put("id", id).put("error", new JSONObject().put("code", code).put("message", message))); }
        catch (IOException e) { throw e; } catch (Exception e) { throw new IOException("encode"); }
    }

    private static void write(OutputStream out, JSONObject message) throws IOException {
        byte[] line = (message.toString() + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (out) { out.write(line); out.flush(); }
    }

    // ---- shape conversion (pure) ------------------------------------------------------------

    /** {@link PhoneNativeTools#definitions}' namespace (or a plain tool list) as MCP {@code tools/list} entries. */
    static JSONArray mcpTools(JSONArray definitions) throws Exception {
        JSONArray tools = new JSONArray();
        if (definitions == null) return tools;
        for (int i = 0; i < definitions.length(); i++) {
            JSONObject entry = definitions.optJSONObject(i);
            if (entry == null) continue;
            if ("namespace".equals(entry.optString("type"))) {
                JSONArray inner = mcpTools(entry.optJSONArray("tools"));
                for (int j = 0; j < inner.length(); j++) tools.put(inner.get(j));
                continue;
            }
            String name = entry.optString("name");
            if (name.isEmpty()) continue;
            JSONObject schema = entry.optJSONObject("inputSchema");
            tools.put(new JSONObject().put("name", name).put("description", entry.optString("description"))
                    .put("inputSchema", schema == null ? new JSONObject().put("type", "object") : schema));
        }
        return tools;
    }

    /** A {@link PhoneNativeTools} result ({@code success}, {@code contentItems}) as an MCP {@code CallToolResult}. */
    static JSONObject mcpResult(JSONObject result) throws Exception {
        JSONArray content = new JSONArray();
        JSONArray items = result == null ? null : result.optJSONArray("contentItems");
        if (items != null) for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            String type = item.optString("type");
            if ("inputText".equals(type)) content.put(new JSONObject().put("type", "text").put("text", item.optString("text")));
            else if ("inputImage".equals(type)) {
                String url = item.optString("imageUrl");
                int comma = url.indexOf(',');
                String header = comma < 0 ? "" : url.substring(0, comma);
                if (header.startsWith("data:") && header.endsWith(";base64")) {
                    content.put(new JSONObject().put("type", "image").put("data", url.substring(comma + 1))
                            .put("mimeType", header.substring(5, header.length() - 7)));
                }
            }
        }
        if (content.length() == 0 && result != null && result.has("text")) content.put(new JSONObject().put("type", "text").put("text", result.optString("text")));
        return new JSONObject().put("content", content).put("isError", result == null || !result.optBoolean("success", false));
    }

    static JSONObject failure(String text) throws Exception {
        return new JSONObject().put("success", false)
                .put("contentItems", new JSONArray().put(new JSONObject().put("type", "inputText").put("text", text)));
    }

    /** For tests: waits until no call of [thread] is in flight. */
    boolean idle(String thread, long timeoutMillis) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < until) {
            boolean busy = false;
            for (Grant g : new ArrayList<>(grants.values())) if (g.thread.equals(thread) && !g.calls.isEmpty()) busy = true;
            if (!busy) return true;
            Thread.sleep(10);
        }
        return false;
    }
}
