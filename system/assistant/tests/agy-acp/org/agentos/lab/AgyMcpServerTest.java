package org.agentos.lab;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * AgyMcpServer over real loopback sockets (and AgyMcpRelay as a real child process): per-grant token
 * authentication, the grant's conversation as the only one a call can act for, the shared tool schema,
 * result conversion, revocation by process / conversation / turn end, and the stdio entry shape.
 */
public final class AgyMcpServerTest {
    private static int checks;
    private static void check(boolean ok, String what) { checks++; if (!ok) throw new AssertionError(what); }

    static final String A = "a1b2c3d4-0000-4000-8000-0000000000a1", B = "a1b2c3d4-0000-4000-8000-0000000000b1";

    /** Stands in for NativeBridge.phoneCall: records who asked, answers at once or holds the call. */
    static final class Backend implements AgyMcpServer.Backend {
        final List<String> calls = new CopyOnWriteArrayList<>();
        final List<CompletableFuture<JSONObject>> held = new CopyOnWriteArrayList<>();
        volatile boolean refuse;
        public JSONArray tools() throws Exception {
            // The shape PhoneNativeTools.definitions() returns: one namespace of function tools.
            JSONArray tools = new JSONArray()
                    .put(new JSONObject().put("type", "function").put("name", "observe_background").put("description", "Observe")
                            .put("inputSchema", new JSONObject().put("type", "object").put("properties", new JSONObject())))
                    .put(new JSONObject().put("type", "function").put("name", "tap").put("description", "Tap")
                            .put("inputSchema", new JSONObject().put("type", "object").put("properties", new JSONObject().put("x", new JSONObject().put("type", "integer")))))
                    .put(new JSONObject().put("type", "function").put("name", "ask_user").put("description", "Ask")
                            .put("inputSchema", new JSONObject().put("type", "object")));
            return new JSONArray().put(new JSONObject().put("type", "namespace").put("name", "taku_phone").put("tools", tools));
        }
        final List<Object> owners = new CopyOnWriteArrayList<>();
        final List<java.util.function.BooleanSupplier> granted = new CopyOnWriteArrayList<>();
        /** The agent process's current turn; a binding stays live only while it is unchanged. */
        final java.util.concurrent.atomic.AtomicInteger turn = new java.util.concurrent.atomic.AtomicInteger(1);
        /** The thread each bind ran on, and the turn it bound. */
        final List<String> bindThreads = new CopyOnWriteArrayList<>();
        final List<Integer> boundTurns = new CopyOnWriteArrayList<>();
        public AgyMcpServer.Binding bind(String thread, Object owner) {
            owners.add(owner);
            bindThreads.add(Thread.currentThread().getName());
            if (refuse) return null; // no live turn of that process
            int mine = turn.get();
            boundTurns.add(mine);
            return () -> turn.get() == mine;
        }
        public void call(String thread, AgyMcpServer.Binding bound, String tool, JSONObject arguments, java.util.function.BooleanSupplier stillGranted, CompletableFuture<JSONObject> answer) throws Exception {
            calls.add(thread + " " + tool + " " + arguments);
            granted.add(stillGranted);
            if (tool.equals("ask_user")) { held.add(answer); return; }
            if (tool.equals("observe_background")) {
                answer.complete(new JSONObject().put("success", true).put("contentItems", new JSONArray()
                        .put(new JSONObject().put("type", "inputText").put("text", "{\"displayId\":7}"))
                        .put(new JSONObject().put("type", "inputImage").put("imageUrl", "data:image/png;base64,iVBORw0KGgo="))));
                return;
            }
            answer.complete(new JSONObject().put("success", true).put("contentItems", new JSONArray().put(new JSONObject().put("type", "inputText").put("text", "tapped"))));
        }
    }

    /** One relay-side connection speaking MCP lines. */
    static final class Client implements AutoCloseable {
        @Override public void close() throws java.io.IOException { socket.close(); }
        final Socket socket;
        final BufferedReader in;
        final OutputStream out;
        int ids;
        Client(int port, String token) throws Exception {
            socket = new Socket(InetAddress.getByName("127.0.0.1"), port);
            socket.setSoTimeout(5000);
            in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            out = socket.getOutputStream();
            send(new JSONObject().put("token", token));
        }
        void send(JSONObject line) throws Exception { out.write((line + "\n").getBytes(StandardCharsets.UTF_8)); out.flush(); }
        JSONObject call(String method, JSONObject params) throws Exception {
            int id = ++ids;
            send(new JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method).put("params", params));
            String line = in.readLine();
            if (line == null) return null;
            JSONObject answer = new JSONObject(line);
            check(answer.getInt("id") == id, "answer matches its request");
            return answer;
        }
        boolean closedByServer() { try { return in.readLine() == null; } catch (Exception e) { return true; } }
    }

    static String token(JSONObject entry) {
        JSONArray env = entry.getJSONArray("env");
        for (int i = 0; i < env.length(); i++) if (env.getJSONObject(i).getString("name").equals(AgyMcpServer.TOKEN_VARIABLE)) return env.getJSONObject(i).getString("value");
        return "";
    }
    static Map<String, String> env(JSONObject entry) {
        java.util.Map<String, String> out = new java.util.LinkedHashMap<>();
        JSONArray env = entry.getJSONArray("env");
        for (int i = 0; i < env.length(); i++) out.put(env.getJSONObject(i).getString("name"), env.getJSONObject(i).getString("value"));
        return out;
    }

    public static void main(String[] args) throws Exception {
        grantShape();
        authenticationAndTools();
        conversationBinding();
        revocation();
        conversion();
        relayProcess();
        connectionLimits();
        handshakeBounds();
        inFlightSlots();
        disconnectStopsCalls();
        removalFence();
        bindOnArrival();
        System.out.println("AgyMcpServerTest: " + checks + " checks passed (loopback MCP, per-session tokens, relay process)");
    }

    static void grantShape() throws Exception {
        Map<String, String> broker = Map.of("ANDROID_ROOT", "/system", "BOOTCLASSPATH", "/apex/a.jar:/apex/b.jar", "ANDROID_DATA", "relative",
                "HTTPS_PROXY", "http://proxy", "HOME", "/root");
        try (AgyMcpServer server = new AgyMcpServer(new Backend(), broker)) {
            Object owner = new Object();
            JSONObject entry = server.grant(A, owner);
            check(entry.getString("name").equals("taku_phone") && entry.getString("command").equals("/system/bin/app_process")
                    && entry.getJSONArray("args").toString().equals("[\"/system/bin\",\"org.agentos.lab.AgyMcpRelay\"]"), "ACP McpServerStdio entry: " + entry);
            Map<String, String> env = env(entry);
            check(env.get("CLASSPATH").equals("/system_ext/framework/agentos-task-broker.jar"), "the relay runs from the broker jar");
            check(env.get(AgyMcpServer.PORT_VARIABLE).equals(Integer.toString(server.port())), "the relay is told the loopback port");
            check(token(entry).matches("[0-9a-f]{64}"), "a 256-bit token");
            check(env.get("ANDROID_ROOT").equals("/system") && env.get("BOOTCLASSPATH").startsWith("/apex/"), "app_process gets the platform variables it needs");
            check(!env.containsKey("ANDROID_DATA") && !env.containsKey("HTTPS_PROXY") && !env.containsKey("HOME"), "nothing else from the broker environment: " + env.keySet());
            check(!token(server.grant(A, owner)).equals(token(entry)), "every grant is a new token");
            check(server.grants(A) == 2 && server.grants(B) == 0, "grants are per conversation");
            try { server.grant("", owner); throw new AssertionError("empty thread granted"); } catch (java.io.IOException expected) { check(true, "no grant without a conversation"); }
        }
    }

    static void authenticationAndTools() throws Exception {
        Backend backend = new Backend();
        try (AgyMcpServer server = new AgyMcpServer(backend, Map.of())) {
            JSONObject entry = server.grant(A, new Object());
            int port = server.port();
            try (Client stranger = new Client(port, "0".repeat(64))) {
                check(stranger.closedByServer(), "an unknown token is disconnected without an answer");
            }
            try (Client noToken = new Client(port, "")) {
                check(noToken.closedByServer(), "a missing token is disconnected");
            }
            try (Client relay = new Client(port, token(entry))) {
                JSONObject init = relay.call("initialize", new JSONObject().put("protocolVersion", "2025-03-26").put("capabilities", new JSONObject()));
                check(init.getJSONObject("result").getString("protocolVersion").equals("2025-03-26")
                        && init.getJSONObject("result").getJSONObject("serverInfo").getString("name").equals("taku_phone")
                        && init.getJSONObject("result").getJSONObject("capabilities").has("tools"), "initialize: " + init);
                relay.send(new JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized"));
                JSONArray tools = relay.call("tools/list", new JSONObject()).getJSONObject("result").getJSONArray("tools");
                check(tools.length() == 3 && tools.getJSONObject(1).getString("name").equals("tap")
                        && tools.getJSONObject(1).getJSONObject("inputSchema").getJSONObject("properties").has("x")
                        && !tools.getJSONObject(1).has("type"), "the shared schema, flattened to MCP tools: " + tools);
                JSONObject unknown = relay.call("tools/call", new JSONObject().put("name", "shell").put("arguments", new JSONObject()));
                check(unknown.getJSONObject("error").getInt("code") == -32602 && backend.calls.isEmpty(), "a tool outside the shared schema never reaches the executor");
                check(relay.call("ping", new JSONObject()).has("result"), "ping");
                check(relay.call("resources/list", new JSONObject()).getJSONObject("error").getInt("code") == -32601, "nothing else is served");
            }
        }
    }

    static void conversationBinding() throws Exception {
        Backend backend = new Backend();
        try (AgyMcpServer server = new AgyMcpServer(backend, Map.of())) {
            JSONObject forA = server.grant(A, new Object()), forB = server.grant(B, new Object());
            try (Client a = new Client(server.port(), token(forA)); Client b = new Client(server.port(), token(forB))) {
                // The model cannot pick a conversation: arguments naming another thread change nothing.
                JSONObject tapped = a.call("tools/call", new JSONObject().put("name", "tap").put("arguments", new JSONObject().put("x", 3).put("threadId", B)));
                check(!tapped.getJSONObject("result").getBoolean("isError"), "call answered");
                check(backend.calls.get(0).startsWith(A + " tap "), "a call acts for its grant's conversation only: " + backend.calls);
                b.call("tools/call", new JSONObject().put("name", "tap").put("arguments", new JSONObject().put("x", 4)));
                check(backend.calls.get(1).startsWith(B + " tap "), "the other grant acts for the other conversation");
                // No live turn: the backend refuses, the refusal reaches the model as a tool error.
                backend.refuse = true;
                JSONObject late = a.call("tools/call", new JSONObject().put("name", "tap").put("arguments", new JSONObject().put("x", 1)));
                check(late.getJSONObject("result").getBoolean("isError")
                        && late.getJSONObject("result").getJSONArray("content").getJSONObject(0).getString("text").contains("turn has stopped"), "late call refused: " + late);
            }
        }
    }

    static void revocation() throws Exception {
        Backend backend = new Backend();
        try (AgyMcpServer server = new AgyMcpServer(backend, Map.of())) {
            Object processOne = new Object(), processTwo = new Object();
            JSONObject a1 = server.grant(A, processOne), b2 = server.grant(B, processTwo);
            Client a = new Client(server.port(), token(a1));
            // A call waiting for the user (ask_user card) when the turn ends: answered as stopped.
            a.send(new JSONObject().put("jsonrpc", "2.0").put("id", 41).put("method", "tools/call").put("params", new JSONObject().put("name", "ask_user").put("arguments", new JSONObject())));
            AgyAcpRuntimeTest.waitFor(() -> backend.held.size() == 1, "question held");
            server.settle(A);
            JSONObject stopped = new JSONObject(a.in.readLine());
            check(stopped.getInt("id") == 41 && stopped.getJSONObject("result").getBoolean("isError")
                    && stopped.getJSONObject("result").getJSONArray("content").getJSONObject(0).getString("text").contains("turn has stopped"), "turn end answers the held call: " + stopped);
            check(server.idle(A, 2000), "no call left in flight");
            check(server.grants(A) == 1, "the grant itself survives the turn (the session keeps its relay)");

            // The process ends: only its grants end, their connections close, their tokens stop working.
            server.revokeOwner(processOne);
            check(a.closedByServer(), "the relay of the ended process is disconnected");
            try (Client again = new Client(server.port(), token(a1))) { check(again.closedByServer(), "a revoked token no longer authenticates"); }
            check(server.grants(A) == 0 && server.grants(B) == 1, "other processes' grants stay");

            // The conversation is removed: its grants end everywhere.
            Client b = new Client(server.port(), token(b2));
            check(b.call("ping", new JSONObject()).has("result"), "connected");
            b.send(new JSONObject().put("jsonrpc", "2.0").put("id", 9).put("method", "tools/call").put("params", new JSONObject().put("name", "ask_user").put("arguments", new JSONObject())));
            AgyAcpRuntimeTest.waitFor(() -> backend.held.size() == 2, "second question held");
            server.revokeThread(B);
            String line = b.in.readLine();
            check(line == null || new JSONObject(line).getJSONObject("result").getBoolean("isError"), "the removed conversation's call is stopped or its relay closed");
            check(server.grants(B) == 0, "no grant left for the removed conversation");
            b.close();
        }
    }

    static void conversion() throws Exception {
        JSONObject result = AgyMcpServer.mcpResult(new JSONObject().put("success", true).put("contentItems", new JSONArray()
                .put(new JSONObject().put("type", "inputText").put("text", "frame"))
                .put(new JSONObject().put("type", "inputImage").put("imageUrl", "data:image/png;base64,QUJD"))
                .put(new JSONObject().put("type", "inputImage").put("imageUrl", "https://example.invalid/x.png"))));
        JSONArray content = result.getJSONArray("content");
        check(!result.getBoolean("isError") && content.length() == 2, "text and data image kept, remote URL dropped: " + content);
        check(content.getJSONObject(0).getString("type").equals("text") && content.getJSONObject(1).getString("type").equals("image")
                && content.getJSONObject(1).getString("mimeType").equals("image/png") && content.getJSONObject(1).getString("data").equals("QUJD"), "MCP content shapes");
        check(AgyMcpServer.mcpResult(AgyMcpServer.failure("blocked")).getBoolean("isError"), "a failure is a tool error");
        check(AgyMcpServer.mcpTools(new JSONArray().put(new JSONObject().put("type", "function").put("name", "x"))).getJSONObject(0).getJSONObject("inputSchema").getString("type").equals("object"),
                "a tool without a schema gets an empty object schema");
    }

    /** The relay as the child agy would start: stdin/stdout ↔ the broker listener. */
    static void relayProcess() throws Exception {
        Backend backend = new Backend();
        try (AgyMcpServer server = new AgyMcpServer(backend, Map.of())) {
            JSONObject entry = server.grant(A, new Object());
            ProcessBuilder builder = new ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-cp", System.getProperty("java.class.path"), AgyMcpServer.RELAY_CLASS);
            builder.environment().clear();
            builder.environment().put(AgyMcpServer.PORT_VARIABLE, Integer.toString(server.port()));
            builder.environment().put(AgyMcpServer.TOKEN_VARIABLE, token(entry));
            Process relay = builder.start();
            OutputStream stdin = relay.getOutputStream();
            BufferedReader stdout = new BufferedReader(new InputStreamReader(relay.getInputStream(), StandardCharsets.UTF_8));
            stdin.write((new JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call")
                    .put("params", new JSONObject().put("name", "observe_background").put("arguments", new JSONObject())) + "\n").getBytes(StandardCharsets.UTF_8));
            stdin.flush();
            JSONObject answer = new JSONObject(stdout.readLine());
            JSONArray content = answer.getJSONObject("result").getJSONArray("content");
            check(content.getJSONObject(0).getString("text").contains("displayId") && content.getJSONObject(1).getString("type").equals("image"), "a tool call through the relay process: " + answer);
            check(backend.calls.get(0).startsWith(A + " observe_background"), "relayed for the grant's conversation");
            stdin.close();
            check(relay.waitFor(5, TimeUnit.SECONDS) && relay.exitValue() == 0, "the relay ends when agy closes its stdin");

            Process bad = new ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-cp", System.getProperty("java.class.path"), AgyMcpServer.RELAY_CLASS).start();
            check(bad.waitFor(5, TimeUnit.SECONDS) && bad.exitValue() == 2, "a relay without configuration refuses to start");
        }
    }

    /** Raw socket that has not (yet) authenticated. */
    static Socket raw(int port) throws Exception {
        Socket socket = new Socket(InetAddress.getByName("127.0.0.1"), port);
        socket.setSoTimeout(5000);
        return socket;
    }
    static boolean closedByPeer(Socket socket) { try { return socket.getInputStream().read() == -1; } catch (Exception e) { return true; } }

    /** At most maxConnections sockets, unauthenticated ones included; close() closes every one of them. */
    static void connectionLimits() throws Exception {
        AgyMcpServer server = new AgyMcpServer(new Backend(), Map.of());
        server.maxConnections = 3;
        server.handshakeMillis = 60_000;
        int port = server.port();
        List<Socket> idle = new java.util.ArrayList<>();
        for (int i = 0; i < 3; i++) idle.add(raw(port));
        AgyAcpRuntimeTest.waitFor(() -> server.connections() == 3, "three handshaking sockets tracked");
        Socket fourth = raw(port);
        check(closedByPeer(fourth), "a connection over the limit is closed at once, even before any token");
        check(server.connections() == 3, "the refused one is not tracked");
        server.close();
        for (Socket s : idle) check(closedByPeer(s), "close() also closes sockets still in their handshake");
        AgyAcpRuntimeTest.waitFor(() -> server.connections() == 0, "nothing tracked after close");
        fourth.close();
        for (Socket s : idle) s.close();
    }

    /** One overall handshake deadline (a trickling sender cannot renew it) and a bounded hello line. */
    static void handshakeBounds() throws Exception {
        try (AgyMcpServer server = new AgyMcpServer(new Backend(), Map.of())) {
            server.handshakeMillis = 400;
            int port = server.port();
            Socket slow = raw(port);
            long began = System.nanoTime();
            boolean cut = false;
            // One byte every 100 ms keeps any per-read timeout alive; the overall deadline still ends it.
            for (int i = 0; i < 40 && !cut; i++) {
                try { slow.getOutputStream().write('{'); slow.getOutputStream().flush(); } catch (Exception closed) { cut = true; break; }
                Thread.sleep(100);
                slow.setSoTimeout(1);
                try { if (slow.getInputStream().read() == -1) cut = true; } catch (java.net.SocketTimeoutException alive) { } catch (Exception closed) { cut = true; }
            }
            long tookMs = (System.nanoTime() - began) / 1_000_000;
            check(cut && tookMs < 2_000, "a trickling handshake is cut at the overall deadline: " + tookMs + " ms");
            slow.close();

            server.handshakeMillis = 5_000;
            Socket chatty = raw(port);
            chatty.getOutputStream().write(("{\"token\":\"" + "a".repeat(AgyMcpServer.MAX_HELLO_CHARS + 10)).getBytes(StandardCharsets.UTF_8));
            chatty.getOutputStream().flush();
            check(closedByPeer(chatty), "an oversized hello is refused without waiting for its end");
            chatty.close();
            AgyAcpRuntimeTest.waitFor(() -> server.connections() == 0, "refused handshakes are no longer tracked");
        }
    }

    /** Slots are per grant and overall, and held until the reply is written. */
    static void inFlightSlots() throws Exception {
        Backend backend = new Backend();
        try (AgyMcpServer server = new AgyMcpServer(backend, Map.of())) {
            server.maxInFlightPerGrant = 2;
            server.maxInFlightTotal = 3;
            JSONObject g1 = server.grant(A, new Object()), g2 = server.grant(B, new Object());
            try (Client a = new Client(server.port(), token(g1)); Client b = new Client(server.port(), token(g2))) {
                for (int id = 1; id <= 2; id++)
                    a.send(new JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", "tools/call").put("params", new JSONObject().put("name", "ask_user").put("arguments", new JSONObject())));
                AgyAcpRuntimeTest.waitFor(() -> backend.held.size() == 2, "two held calls");
                JSONObject third = a.call("tools/call", new JSONObject().put("name", "tap").put("arguments", new JSONObject()));
                check(third.getJSONObject("result").getBoolean("isError")
                        && third.getJSONObject("result").getJSONArray("content").getJSONObject(0).getString("text").contains("Too many"), "per-grant slots exhausted: " + third);
                b.send(new JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call").put("params", new JSONObject().put("name", "ask_user").put("arguments", new JSONObject())));
                AgyAcpRuntimeTest.waitFor(() -> backend.held.size() == 3, "third held call (other grant)");
                check(server.inFlight() == 3, "three slots in use");
                JSONObject over = b.call("tools/call", new JSONObject().put("name", "tap").put("arguments", new JSONObject()));
                check(over.getJSONObject("result").getJSONArray("content").getJSONObject(0).getString("text").contains("Too many"), "overall slots exhausted across grants");
                backend.held.get(2).complete(new JSONObject().put("success", true).put("contentItems", new JSONArray()));
                check(new JSONObject(b.in.readLine()).getInt("id") == 1, "the held call is answered");
                AgyAcpRuntimeTest.waitFor(() -> server.inFlight() == 2, "its slot is free once its reply was written");
                check(!b.call("tools/call", new JSONObject().put("name", "tap").put("arguments", new JSONObject())).getJSONObject("result").getBoolean("isError"), "a freed slot is usable again");
            }
            AgyAcpRuntimeTest.waitFor(() -> server.inFlight() == 0, "every slot released after the connections ended");
        }
    }

    /** A dropped relay connection stops its calls: answers complete (the backend then withdraws their cards). */
    static void disconnectStopsCalls() throws Exception {
        Backend backend = new Backend();
        try (AgyMcpServer server = new AgyMcpServer(backend, Map.of())) {
            Object owner = new Object();
            JSONObject g = server.grant(A, owner);
            Client a = new Client(server.port(), token(g));
            a.send(new JSONObject().put("jsonrpc", "2.0").put("id", 5).put("method", "tools/call").put("params", new JSONObject().put("name", "ask_user").put("arguments", new JSONObject())));
            AgyAcpRuntimeTest.waitFor(() -> backend.held.size() == 1, "held call");
            check(backend.owners.get(0) == owner, "the backend learns the grant's agent process (to bind the call to its turn)");
            check(backend.granted.get(0).getAsBoolean(), "granted while the connection is up");
            a.close();
            AgyAcpRuntimeTest.waitFor(() -> backend.held.get(0).isDone(), "the dropped connection's call is stopped");
            check(!backend.granted.get(0).getAsBoolean(), "and no longer granted");
            check(server.idle(A, 2000), "nothing left in flight");
            AgyAcpRuntimeTest.waitFor(() -> server.inFlight() == 0, "its slot is released");

            // Revocation also ends the grant for a call that is still running.
            Client again = new Client(server.port(), token(g));
            again.send(new JSONObject().put("jsonrpc", "2.0").put("id", 6).put("method", "tools/call").put("params", new JSONObject().put("name", "ask_user").put("arguments", new JSONObject())));
            AgyAcpRuntimeTest.waitFor(() -> backend.held.size() == 2, "second held call");
            java.util.function.BooleanSupplier second = backend.granted.get(1);
            server.revokeOwner(owner);
            check(!second.getAsBoolean(), "a revoked grant is no longer granted");
            again.close();
        }
    }

    /** No grant for, and no authentication into, a conversation whose removal began. */
    static void removalFence() throws Exception {
        Backend backend = new Backend();
        java.util.Set<String> removing = java.util.concurrent.ConcurrentHashMap.newKeySet();
        try (AgyMcpServer server = new AgyMcpServer(backend, Map.of())) {
            server.removalFence(removing::contains);
            JSONObject before = server.grant(A, new Object());
            removing.add(A);
            try { server.grant(A, new Object()); throw new AssertionError("granted during removal"); }
            catch (java.io.IOException expected) { check(expected.getMessage().equals("AGY_MCP_THREAD_REMOVED"), "a late open gets no grant"); }
            check(server.grants(A) == 1, "the refused grant was never registered");
            try (Client late = new Client(server.port(), token(before))) { check(late.closedByServer(), "an earlier token no longer authenticates once removal began"); }
            check(server.grant(B, new Object()) != null, "other conversations are unaffected");
        }
    }

    /**
     * A call is bound to its turn on the connection's reader thread the moment it is read; a worker that
     * runs only after the same process's next turn began still acts for the arrival turn, so it is
     * refused. With no live turn the call is refused at once, without a worker or a slot.
     */
    static void bindOnArrival() throws Exception {
        Backend backend = new Backend();
        List<Thread> parked = new CopyOnWriteArrayList<>();
        try (AgyMcpServer server = new AgyMcpServer(backend, Map.of())) {
            server.workers = parked::add; // workers start only when the test says so
            JSONObject g = server.grant(A, new Object());
            try (Client a = new Client(server.port(), token(g))) {
                a.send(new JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call").put("params", new JSONObject().put("name", "tap").put("arguments", new JSONObject())));
                AgyAcpRuntimeTest.waitFor(() -> parked.size() == 1, "worker created, not yet running");
                check(backend.boundTurns.equals(List.of(1)) && backend.bindThreads.get(0).equals("agy-mcp-connection"), "bound to turn 1 on the reader thread at arrival: " + backend.bindThreads);
                backend.turn.set(2); // the same process's next turn has written its prompt
                parked.get(0).start();
                JSONObject late = new JSONObject(a.in.readLine());
                check(late.getInt("id") == 1 && late.getJSONObject("result").getBoolean("isError")
                        && late.getJSONObject("result").getJSONArray("content").getJSONObject(0).getString("text").contains("turn has stopped"), "a late worker never acts for the next turn: " + late);
                check(backend.calls.isEmpty() && backend.boundTurns.equals(List.of(1)), "the late worker neither ran the tool nor rebound");
                AgyAcpRuntimeTest.waitFor(() -> server.inFlight() == 0, "its slot is released");

                // Bound while live, then the turn changes during the backend call: [granted] turns false.
                server.workers = Thread::start;
                a.send(new JSONObject().put("jsonrpc", "2.0").put("id", 2).put("method", "tools/call").put("params", new JSONObject().put("name", "ask_user").put("arguments", new JSONObject())));
                AgyAcpRuntimeTest.waitFor(() -> backend.held.size() == 1, "held call");
                check(backend.granted.get(0).getAsBoolean(), "granted while its turn is live");
                backend.turn.set(3);
                check(!backend.granted.get(0).getAsBoolean(), "no longer granted once its turn is over");
                backend.held.get(0).complete(AgyMcpServer.failure("stopped"));
                check(new JSONObject(a.in.readLine()).getInt("id") == 2, "held call answered");
                AgyAcpRuntimeTest.waitFor(() -> server.inFlight() == 0, "its slot is released too");

                // No live turn: refused on the reader thread, no worker, no slot.
                backend.refuse = true;
                parked.clear();
                server.workers = parked::add;
                JSONObject none = a.call("tools/call", new JSONObject().put("name", "tap").put("arguments", new JSONObject()));
                check(none.getJSONObject("result").getBoolean("isError") && parked.isEmpty() && server.inFlight() == 0, "refused at once without a worker: " + none);
            }
        }
    }
}
