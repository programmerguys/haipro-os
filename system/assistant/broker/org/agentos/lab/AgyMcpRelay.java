package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;

/**
 * The stdio end of {@link AgyMcpServer}: agy starts it as an ACP {@code McpServerStdio}
 * ({@code app_process /system/bin org.agentos.lab.AgyMcpRelay}, CLASSPATH = the broker jar). It connects
 * to the broker's loopback listener, presents {@code $TAKU_MCP_TOKEN} as its first line and then relays
 * MCP's newline-delimited JSON-RPC both ways. Every decision is the broker's. It never prints the token.
 *
 * <p>Finding the broker. The listener's port changes with every broker start, and an agy process can
 * outlive the broker that granted its session (or replay a session's saved server entry). The port
 * is therefore read, on every attempt, from the endpoint file the running broker publishes
 * ({@code $TAKU_MCP_ENDPOINT}); {@code $TAKU_MCP_PORT} from the grant is only the fallback. A refused
 * connection (the broker is restarting, its listener is not up yet) is retried with a short backoff.
 *
 * <p>Never crashing. The relay ends only when agy closes its stdin. If the broker cannot be reached,
 * or it goes away (restart, the grant was revoked), every request still waiting and every later one
 * is answered with a JSON-RPC error saying so, instead of the process dying with an uncaught
 * exception (which agy reports as a crashed server and may restart in a loop). A dead broker's grant
 * cannot be revived: tokens live only in the broker that issued them, so the next turn's fresh grant
 * (a new agy process after a broker restart) is how phone tools come back.
 */
public final class AgyMcpRelay {
    private AgyMcpRelay() {}

    /** Waits between connection attempts (about 3 s in all), then the relay answers with errors. */
    static long[] backoffMillis = {100, 200, 400, 800, 1_500};
    static int connectTimeoutMillis = 2_000;
    static final int MAX_LINE_BYTES = 8 * 1024 * 1024;
    /** JSON-RPC server error the relay answers with while the broker is unreachable. */
    static final int UNAVAILABLE = -32000;
    static final String UNREACHABLE = "taku_phone is unavailable: the phone tool service could not be reached. Try again in a new turn.";
    static final String LOST = "taku_phone is unavailable: the phone tool service restarted or ended this session. Try again in a new turn.";

    public static void main(String[] args) {
        int code;
        try {
            code = run(System.in, System.out, System.err, System.getenv());
        } catch (Throwable unexpected) {
            // Never an uncaught exception: agy would see a crashed server.
            System.err.println("taku_phone relay: stopped (" + unexpected.getClass().getSimpleName() + ")");
            code = 1;
        }
        System.exit(code);
    }

    /** The relay's whole life; returns the exit status (2 = no usable configuration, else 0). */
    static int run(InputStream stdin, OutputStream stdout, PrintStream log, Map<String, String> env) {
        String token = env.get(AgyMcpServer.TOKEN_VARIABLE);
        String fallbackPort = env.get(AgyMcpServer.PORT_VARIABLE), endpoint = env.get(AgyMcpServer.ENDPOINT_VARIABLE);
        boolean hasPort = fallbackPort != null && port(fallbackPort) > 0, hasEndpoint = endpoint != null && endpoint.startsWith("/");
        if (token == null || !token.matches("[0-9a-f]{64}") || (!hasPort && !hasEndpoint)) {
            log.println("taku_phone relay: missing configuration");
            return 2;
        }
        Relay relay = new Relay(stdout);
        Socket socket = connect(token, hasPort ? fallbackPort : null, hasEndpoint ? endpoint : null, log);
        if (socket == null) relay.lose(UNREACHABLE);
        else relay.attach(socket);
        Thread down = null;
        if (socket != null) {
            down = new Thread(() -> relay.downstream(socket), "relay-down");
            down.setDaemon(true);
            down.start();
        }
        // agy → broker until agy closes stdin; once the broker is gone, agy's requests get errors.
        try {
            byte[] line;
            LineReader in = new LineReader(stdin);
            while ((line = in.next()) != null) relay.upstream(line);
        } catch (IOException ended) {
            // stdin failed: agy went away.
        }
        relay.close();
        return 0;
    }

    /**
     * The broker connection with the token sent, or null when no attempt succeeded. Each attempt reads
     * the endpoint file again, so a broker that restarted meanwhile is found on its new port.
     */
    static Socket connect(String token, String fallbackPort, String endpoint, PrintStream log) {
        for (int attempt = 0; ; attempt++) {
            int port = discover(endpoint, fallbackPort);
            if (port > 0) {
                Socket socket = new Socket();
                try {
                    socket.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), connectTimeoutMillis);
                    OutputStream toBroker = socket.getOutputStream();
                    toBroker.write(("{\"token\":\"" + token + "\"}\n").getBytes(StandardCharsets.UTF_8));
                    toBroker.flush();
                    return socket;
                } catch (IOException refused) {
                    try { socket.close(); } catch (IOException ignored) { }
                }
            }
            if (attempt >= backoffMillis.length) {
                log.println("taku_phone relay: phone tool service unreachable");
                return null;
            }
            try { Thread.sleep(backoffMillis[attempt]); }
            catch (InterruptedException stop) { Thread.currentThread().interrupt(); return null; }
        }
    }

    /** The running broker's port from its endpoint file, else the grant's own port; 0 when neither. */
    static int discover(String endpoint, String fallbackPort) {
        if (endpoint != null) {
            try {
                File file = new File(endpoint);
                if (file.isFile() && file.length() < 4096) {
                    int port = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)).optInt("port", 0);
                    if (port > 0 && port <= 65535) return port;
                }
            } catch (Exception unreadable) {
                // A file being replaced or damaged: the grant's port is the fallback.
            }
        }
        return fallbackPort == null ? 0 : port(fallbackPort);
    }

    static int port(String text) {
        if (text == null || !text.matches("\\d{1,5}")) return 0;
        int port = Integer.parseInt(text);
        return port > 0 && port <= 65535 ? port : 0;
    }

    /** Both directions' shared state: the broker socket while it lasts, and requests still unanswered. */
    /**
     * Both directions' shared state. [lock] guards only the state (the socket, unanswered ids, lost);
     * stdout writes take [stdoutLock]; the broker is written by agy's reader thread alone. No lock is
     * held across a blocking socket write, so a broker busy writing to us can never deadlock with us
     * writing to it.
     */
    static final class Relay {
        private final OutputStream stdout;
        private final Object lock = new Object(), stdoutLock = new Object();
        private Socket socket;
        private OutputStream toBroker;
        /** Request ids sent to the broker and not yet answered, by {@link #key}. */
        private final Map<String, Object> waiting = new LinkedHashMap<>();
        /** Set once the broker is gone (or was never reached): later requests are answered locally. */
        private String lost;

        Relay(OutputStream stdout) { this.stdout = stdout; }

        void attach(Socket socket) {
            synchronized (lock) {
                this.socket = socket;
                try { toBroker = socket.getOutputStream(); } catch (IOException e) { lost = LOST; }
            }
        }

        /** One line from agy (called on agy's reader thread only). */
        void upstream(byte[] line) {
            Object id = requestId(line);
            OutputStream out;
            String reason;
            synchronized (lock) {
                out = lost == null ? toBroker : null;
                reason = lost == null ? LOST : lost;
                if (out != null && id != null) waiting.put(key(id), id);
            }
            if (out != null) {
                try {
                    out.write(line);
                    out.write('\n');
                    out.flush();
                } catch (IOException brokerGone) {
                    lose(LOST); // answers this request too: it is waiting
                }
                return;
            }
            if (id != null) answer(id, reason);
        }

        /** Broker → agy until the broker ends the connection; then the requests left get errors. */
        void downstream(Socket socket) {
            try {
                LineReader in = new LineReader(socket.getInputStream());
                byte[] line;
                while ((line = in.next()) != null) {
                    String answered = responseId(line);
                    synchronized (lock) {
                        // Once lost, a request was already answered locally: never answer it twice.
                        if (answered != null && waiting.remove(answered) == null && lost != null) continue;
                    }
                    write(line);
                }
            } catch (IOException ended) {
                // The broker went away.
            }
            lose(LOST);
        }

        void lose(String reason) {
            List<Object> unanswered;
            synchronized (lock) {
                if (lost != null) return;
                lost = reason;
                toBroker = null;
                if (socket != null) try { socket.close(); } catch (IOException ignored) { }
                unanswered = new ArrayList<>(waiting.values());
                waiting.clear();
            }
            for (Object id : unanswered) answer(id, reason);
        }

        void close() {
            synchronized (lock) {
                if (socket != null) try { socket.close(); } catch (IOException ignored) { }
                if (lost == null) lost = LOST;
                waiting.clear();
            }
        }

        private void answer(Object id, String message) {
            try {
                JSONObject error = new JSONObject().put("jsonrpc", "2.0").put("id", id)
                        .put("error", new JSONObject().put("code", UNAVAILABLE).put("message", message));
                write(error.toString().getBytes(StandardCharsets.UTF_8));
            } catch (Exception unencodable) {
                // Nothing sensible to send.
            }
        }

        private void write(byte[] line) {
            synchronized (stdoutLock) {
                try { stdout.write(line); stdout.write('\n'); stdout.flush(); }
                catch (IOException agyGone) { /* stdin ends next */ }
            }
        }
    }

    /** The id of a JSON-RPC request (method + non-null id); null for notifications and non-JSON. */
    static Object requestId(byte[] line) {
        try {
            JSONObject message = new JSONObject(new String(line, StandardCharsets.UTF_8));
            Object id = message.opt("id");
            return message.has("method") && id != null && !JSONObject.NULL.equals(id) ? id : null;
        } catch (Exception notJson) {
            return null;
        }
    }

    /** A request id as JSON text, so 7 and "7" stay different ids. */
    static String key(Object id) { return id instanceof String ? JSONObject.quote((String) id) : String.valueOf(id); }

    /** The id a JSON-RPC response answers (by {@link #key}), or null. */
    static String responseId(byte[] line) {
        try {
            JSONObject message = new JSONObject(new String(line, StandardCharsets.UTF_8));
            Object id = message.opt("id");
            if (message.has("method") || id == null || JSONObject.NULL.equals(id)) return null;
            return message.has("result") || message.has("error") ? key(id) : null;
        } catch (Exception notJson) {
            return null;
        }
    }

    /** Newline-delimited lines (without the newline), each at most {@link #MAX_LINE_BYTES}. */
    static final class LineReader {
        private final InputStream in;
        private final byte[] buffer = new byte[16384];
        private int start, end;
        LineReader(InputStream in) { this.in = in; }

        byte[] next() throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            while (true) {
                if (start == end) {
                    int n = in.read(buffer);
                    if (n == -1) return line.size() == 0 ? null : line.toByteArray();
                    start = 0;
                    end = n;
                }
                int i = start;
                while (i < end && buffer[i] != '\n') i++;
                line.write(buffer, start, i - start);
                if (line.size() > MAX_LINE_BYTES) throw new IOException("line too long");
                if (i < end) { start = i + 1; return line.toByteArray(); }
                start = end;
            }
        }
    }
}
