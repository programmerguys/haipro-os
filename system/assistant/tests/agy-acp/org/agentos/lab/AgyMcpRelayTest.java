package org.agentos.lab;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;

/**
 * AgyMcpRelay against brokers that restart, are not listening yet, or vanish mid-call (the Pixel 9
 * field failure: FATAL EXCEPTION at AgyMcpRelay's {@code new Socket}, ECONNREFUSED on a previous
 * broker's port). The relay follows the broker's endpoint file, retries a refused connection briefly,
 * answers MCP errors instead of crashing, and ends only when agy closes its stdin. Also: the broker's
 * start-up reaper ends only orphaned agy ACP processes.
 */
public final class AgyMcpRelayTest {
    private static int checks;
    private static void check(boolean ok, String what) { checks++; if (!ok) throw new AssertionError(what); }

    public static void main(String[] args) throws Exception {
        AgyMcpRelay.backoffMillis = new long[] {50, 100, 200, 400};
        endpointFileBeatsStalePort();
        retriesUntilListenerIsUp();
        refusedAnswersErrorsWithoutCrashing();
        brokerLossAnswersWaitingAndLaterRequests();
        relayProcessSurvivesRefusal();
        reaper();
        System.out.println("AgyMcpRelayTest: " + checks + " checks passed (endpoint discovery, retry, graceful MCP errors, orphan reaper)");
    }

    /** A port nothing listens on (bound, then closed). */
    static int deadPort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) { return socket.getLocalPort(); }
    }

    static File endpoint(int port) throws Exception {
        File dir = Files.createTempDirectory("agy-mcp-endpoint").toFile();
        File file = new File(dir, "endpoint.json");
        if (port > 0) Files.write(file.toPath(), ("{\"port\":" + port + "}").getBytes(StandardCharsets.UTF_8));
        return file;
    }

    /** One in-process relay: agy's stdin as a pipe, its stdout as a queue of lines. */
    static final class Harness implements AutoCloseable {
        final PipedOutputStream agy = new PipedOutputStream();
        final LinkedBlockingQueue<String> lines = new LinkedBlockingQueue<>();
        final AtomicInteger exit = new AtomicInteger(-1);
        final ByteArrayOutputStream log = new ByteArrayOutputStream();
        final Thread thread;
        Harness(Map<String, String> env) throws Exception {
            PipedInputStream stdin = new PipedInputStream(agy, 1 << 16);
            OutputStream stdout = new OutputStream() {
                final ByteArrayOutputStream line = new ByteArrayOutputStream();
                @Override public synchronized void write(int b) {
                    if (b == '\n') { lines.add(line.toString(StandardCharsets.UTF_8)); line.reset(); } else line.write(b);
                }
            };
            thread = new Thread(() -> {
                try { exit.set(AgyMcpRelay.run(stdin, stdout, new PrintStream(log, true, StandardCharsets.UTF_8), env)); }
                catch (Throwable crashed) { exit.set(99); crashed.printStackTrace(); }
            }, "relay-under-test");
            thread.start();
        }
        void send(JSONObject message) throws Exception { agy.write((message + "\n").getBytes(StandardCharsets.UTF_8)); agy.flush(); }
        JSONObject next() throws Exception {
            String line = lines.poll(10, TimeUnit.SECONDS);
            check(line != null, "the relay answered in time");
            return new JSONObject(line);
        }
        int finish() throws Exception {
            agy.close();
            thread.join(10_000);
            return exit.get();
        }
        @Override public void close() {
            try { agy.close(); } catch (Exception ignored) { }
            try { thread.join(10_000); } catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
        }
    }

    static Map<String, String> env(String token, int port, File endpoint) {
        Map<String, String> env = new HashMap<>();
        env.put(AgyMcpServer.TOKEN_VARIABLE, token);
        if (port > 0) env.put(AgyMcpServer.PORT_VARIABLE, Integer.toString(port));
        if (endpoint != null) env.put(AgyMcpServer.ENDPOINT_VARIABLE, endpoint.getAbsolutePath());
        return env;
    }

    static JSONObject request(int id, String method) {
        return new JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method).put("params", new JSONObject());
    }

    static JSONObject observe(int id) {
        return new JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", "tools/call")
                .put("params", new JSONObject().put("name", "observe_background").put("arguments", new JSONObject()));
    }

    /** The grant carries a previous broker's port; the endpoint file names the live listener. */
    static void endpointFileBeatsStalePort() throws Exception {
        File file = endpoint(0);
        AgyMcpServerTest.Backend backend = new AgyMcpServerTest.Backend();
        try (AgyMcpServer server = new AgyMcpServer(backend, Map.of(), file)) {
            JSONObject entry = server.grant(AgyMcpServerTest.A, new Object());
            Map<String, String> granted = AgyMcpServerTest.env(entry);
            check(granted.get(AgyMcpServer.ENDPOINT_VARIABLE).equals(file.getAbsolutePath()), "the grant names the endpoint file");
            check(new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)).getInt("port") == server.port(),
                    "the listener publishes its port");
            try (Harness relay = new Harness(env(AgyMcpServerTest.token(entry), deadPort(), file))) {
                relay.send(observe(1));
                JSONObject answer = relay.next();
                check(answer.getInt("id") == 1 && !answer.getJSONObject("result").getBoolean("isError"), "the call reached the live broker: " + answer);
                check(backend.calls.get(0).startsWith(AgyMcpServerTest.A + " observe_background"), "relayed for the grant's conversation");
                check(relay.finish() == 0, "ends cleanly when agy closes stdin");
            }
        }
        check(!file.exists(), "closing the server withdraws its endpoint");
        // A newer broker's file is never removed by an older one closing.
        File shared = endpoint(0);
        AgyMcpServer older = new AgyMcpServer(new AgyMcpServerTest.Backend(), Map.of(), shared);
        older.port();
        try (AgyMcpServer newer = new AgyMcpServer(new AgyMcpServerTest.Backend(), Map.of(), shared)) {
            int live = newer.port();
            older.close();
            check(new JSONObject(new String(Files.readAllBytes(shared.toPath()), StandardCharsets.UTF_8)).getInt("port") == live, "the live broker's endpoint stays");
        }
        AgyMcpServer.clearStaleEndpoint(shared);
        check(!shared.exists(), "broker start clears a stale endpoint");
    }

    /** Started while the broker restarts: no listener yet, then one appears and publishes itself. */
    static void retriesUntilListenerIsUp() throws Exception {
        File file = endpoint(deadPort());
        AgyMcpServerTest.Backend backend = new AgyMcpServerTest.Backend();
        AgyMcpServer server = new AgyMcpServer(backend, Map.of(), file);
        String token = AgyMcpServerTest.token(server.grant(AgyMcpServerTest.A, new Object()));
        // The grant started the listener; hide it until the "restart" completes.
        int live = server.port();
        Files.write(file.toPath(), ("{\"port\":" + deadPort() + "}").getBytes(StandardCharsets.UTF_8));
        try (Harness relay = new Harness(env(token, 0, file))) {
            Thread.sleep(120);
            Files.write(file.toPath(), ("{\"port\":" + live + "}").getBytes(StandardCharsets.UTF_8));
            relay.send(observe(2));
            JSONObject answer = relay.next();
            check(answer.getInt("id") == 2 && answer.has("result"), "a later attempt reached the broker: " + answer);
            check(relay.finish() == 0, "clean end");
        } finally {
            server.close();
        }
    }

    /** Nobody listens at all: every request is answered with an MCP error, nothing crashes. */
    static void refusedAnswersErrorsWithoutCrashing() throws Exception {
        String token = "a".repeat(64);
        try (Harness relay = new Harness(env(token, deadPort(), endpoint(deadPort())))) {
            relay.send(request(1, "initialize"));
            relay.send(new JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized"));
            relay.send(new JSONObject().put("jsonrpc", "2.0").put("id", "call-7").put("method", "tools/call").put("params", new JSONObject()));
            JSONObject first = relay.next(), second = relay.next();
            check(first.getInt("id") == 1 && first.getJSONObject("error").getInt("code") == AgyMcpRelay.UNAVAILABLE
                    && first.getJSONObject("error").getString("message").contains("could not be reached"), "initialize gets an MCP error: " + first);
            check(second.getString("id").equals("call-7") && second.has("error"), "string ids are echoed, notifications get nothing: " + second);
            check(relay.finish() == 0, "the relay still ends normally when agy closes stdin");
            check(relay.lines.isEmpty(), "no extra output");
            check(!relay.log.toString(StandardCharsets.UTF_8).contains(token), "the token is never printed");
        }
    }

    /** The broker vanishes with a call in flight (restart): the waiting call and later ones get errors. */
    static void brokerLossAnswersWaitingAndLaterRequests() throws Exception {
        try (ServerSocket broker = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            List<String> seen = new ArrayList<>();
            Thread fake = new Thread(() -> {
                try (Socket client = broker.accept()) {
                    BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
                    seen.add(in.readLine()); // hello
                    OutputStream out = client.getOutputStream();
                    // Answers ping, then dies while tools/call is in flight.
                    seen.add(in.readLine());
                    out.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    seen.add(in.readLine());
                } catch (Exception ignored) { }
            });
            fake.start();
            try (Harness relay = new Harness(env("b".repeat(64), broker.getLocalPort(), null))) {
                relay.send(request(1, "ping"));
                check(relay.next().getInt("id") == 1, "a live broker's answer passes through");
                relay.send(observe(2));
                JSONObject lost = relay.next();
                check(lost.getInt("id") == 2 && lost.getJSONObject("error").getString("message").contains("restarted"), "the call in flight is answered: " + lost);
                relay.send(observe(3));
                JSONObject later = relay.next();
                check(later.getInt("id") == 3 && later.has("error"), "later requests are answered locally: " + later);
                check(relay.finish() == 0, "clean end");
            }
            fake.join(5000);
            check(seen.get(0).contains("\"token\""), "the hello carries the token first");
        }
    }

    /** As agy starts it: a real process whose broker port is refused exits 0 on stdin EOF, never crashes. */
    static void relayProcessSurvivesRefusal() throws Exception {
        ProcessBuilder builder = new ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-cp", System.getProperty("java.class.path"), AgyMcpServer.RELAY_CLASS);
        builder.environment().clear();
        builder.environment().put(AgyMcpServer.PORT_VARIABLE, Integer.toString(deadPort()));
        builder.environment().put(AgyMcpServer.TOKEN_VARIABLE, "c".repeat(64));
        Process relay = builder.start();
        OutputStream stdin = relay.getOutputStream();
        BufferedReader stdout = new BufferedReader(new InputStreamReader(relay.getInputStream(), StandardCharsets.UTF_8));
        stdin.write((request(5, "initialize") + "\n").getBytes(StandardCharsets.UTF_8));
        stdin.flush();
        JSONObject answer = new JSONObject(stdout.readLine());
        check(answer.getInt("id") == 5 && answer.has("error"), "an MCP error, not a stack trace: " + answer);
        stdin.close();
        check(relay.waitFor(10, TimeUnit.SECONDS) && relay.exitValue() == 0, "exit 0 (no FATAL EXCEPTION)");
        String err = new String(relay.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        check(!err.contains("Exception"), "no exception printed: " + err);
    }

    static void proc(File root, int pid, String cmdline, int ppid) throws Exception {
        File dir = new File(root, Integer.toString(pid));
        check(dir.mkdirs(), "fake proc entry");
        Files.write(new File(dir, "cmdline").toPath(), cmdline.getBytes(StandardCharsets.UTF_8));
        Files.write(new File(dir, "stat").toPath(), (pid + " (a b) c) S " + ppid + " 1 1 0").getBytes(StandardCharsets.UTF_8));
    }

    /** Only whitelisted agy ACP commands whose parent is gone are ended. */
    static void reaper() throws Exception {
        File root = Files.createTempDirectory("fake-proc").toFile();
        String agy = AgyAcpPolicy.SYSTEM_BINARY;
        proc(root, 101, agy + "\0acp\0", 1);                       // orphan: ended
        proc(root, 102, AgyAcpPolicy.DATA_BINARY + "\0acp\0--login\0", 1); // orphan sign-in: ended
        proc(root, 103, "/system/bin/sh\0" + agy + "\0acp\0", 1);   // interpreter form: ended
        proc(root, 104, agy + "\0acp\0", 4321);                     // the live broker's child: kept
        proc(root, 105, agy + "\0acp\0--agent\0", 1);               // not a whitelisted argv: kept
        proc(root, 106, "/data/local/tmp/agy\0acp\0", 1);           // untrusted binary: kept
        proc(root, 107, agy + "\0--version\0", 1);                  // not ACP: kept
        new File(root, "self").mkdirs();
        new File(root, "1").mkdirs();
        List<Integer> killed = new ArrayList<>();
        List<Integer> ended = AgyAcpRuntime.reapOrphans(root, killed::add);
        java.util.Collections.sort(killed);
        check(killed.equals(List.of(101, 102, 103)) && ended.size() == 3, "only orphaned agy ACP processes: " + killed);
        check(AgyAcpRuntime.reapOrphans(new File(root, "missing"), pid -> { throw new AssertionError(); }).isEmpty(), "no /proc, nothing done");
    }
}
