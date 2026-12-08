package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/** HaiPro remote-node bridge: URL trust, secret sources, HMAC signatures, replay guard, dispatch and ingest. */
public final class HaiproRemoteBridgeTest {
    private static int checks;
    static final String A = "aaaaaaaa-0000-4000-8000-000000000001";
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    /** Test-only shared secret (32 characters); production secrets come from env or owner-only files. */
    static final String HEX_DIGITS = "0123456789abcdef";
    static final String SECRET = HEX_DIGITS + HEX_DIGITS;
    static final AtomicLong clock = new AtomicLong(1_800_000_000_000L);

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    interface Action { void run() throws Exception; }

    static void rejects(String code, Action action) throws Exception {
        try { action.run(); }
        catch (IllegalArgumentException | IllegalStateException | SecurityException | IOException expected) {
            check(expected.getMessage() != null && expected.getMessage().startsWith(code), "Expected " + code + " but got " + expected.getMessage());
            return;
        }
        throw new AssertionError("Expected rejection " + code);
    }

    static final class Memory implements ProactiveEventBus.Persistence {
        JSONObject saved;
        public JSONObject load() { return saved == null ? null : new JSONObject(saved.toString()); }
        public void save(JSONObject state) { saved = new JSONObject(state.toString()); }
    }

    /** Records each request and answers with a fixed status. */
    static final class FakeNode implements RemoteNodeBridge.Transport {
        URI url; Map<String, String> headers; byte[] body; int status = 202; boolean offline;
        public RemoteNodeBridge.Response send(String method, URI url, Map<String, String> headers, byte[] body) throws IOException {
            if (offline) throw new IOException("connection refused");
            this.url = url; this.headers = new HashMap<>(headers); this.body = body;
            return new RemoteNodeBridge.Response(status, "{\"accepted\":true}");
        }
    }

    static JSONObject config() throws Exception {
        return new JSONObject().put("schema", RemoteNodeBridge.CONFIG_SCHEMA).put("trustedHosts", new JSONArray().put("mac-mini.example.net"))
                .put("nodes", new JSONArray()
                        .put(new JSONObject().put("id", "mac-mini").put("label", "Mac mini").put("url", "http://mac-mini.example.net:8787/")
                                .put("tasks", new JSONArray().put("notes.search").put("shell.readonly")).put("secretEnv", "HAIPRO_NODE_MAC_MINI_SECRET"))
                        .put(new JSONObject().put("id", "linux-box").put("url", "https://node.example.org/haipro")
                                .put("tasks", new JSONArray().put("echo")).put("secretEnv", "HAIPRO_NODE_LINUX_BOX_SECRET"))
                        .put(new JSONObject().put("id", "broken").put("url", "http://untrusted.example.com").put("tasks", new JSONArray().put("echo"))
                                .put("secretEnv", "HAIPRO_NODE_BROKEN_SECRET")));
    }

    static final Map<String, String> ENV = Map.of("HAIPRO_NODE_MAC_MINI_SECRET", SECRET, "HAIPRO_NODE_LINUX_BOX_SECRET", "too-short");

    /**
     * The production HTTP client reads a whole long answer (a sessions.read page of several hundred KB, which used to be
     * cut at 64 KiB into unparsable JSON) and refuses one past MAX_RESPONSE_BYTES by name instead of cutting it.
     */
    static void httpResponseSize() throws Exception {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        byte[] report = new JSONObject().put("text", "调研结论".repeat(50_000)).toString().getBytes(StandardCharsets.UTF_8);
        server.createContext("/long", exchange -> {
            exchange.sendResponseHeaders(200, report.length);
            try (var out = exchange.getResponseBody()) { out.write(report); }
        });
        server.createContext("/huge", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) {
                byte[] chunk = new byte[64 * 1024];
                java.util.Arrays.fill(chunk, (byte) 'x');
                for (int sent = 0; sent <= RemoteNodeBridge.MAX_RESPONSE_BYTES; sent += chunk.length) out.write(chunk);
            } catch (IOException closedByClient) { /* the client stops reading */ }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            RemoteNodeBridge.Response whole = RemoteNodeBridge.HTTP.send("GET", URI.create(base + "/long"), Map.of(), new byte[0]);
            check(report.length > 500_000 && whole.status() == 200 && whole.body().equals(new String(report, StandardCharsets.UTF_8)),
                    "A 600 KB answer is read whole");
            try {
                RemoteNodeBridge.HTTP.send("GET", URI.create(base + "/huge"), Map.of(), new byte[0]);
                check(false, "An answer past the cap must fail");
            } catch (IllegalStateException expected) {
                check("REMOTE_RESPONSE_TOO_LARGE".equals(expected.getMessage()), "Named failure, never a cut body: " + expected.getMessage());
            }
            check(RemoteNodeBridge.MAX_RESPONSE_BYTES > SessionDirectory.REMOTE_READ_BYTES + 64 * 1024, "The cap holds a full sessions.read answer");
        } finally {
            server.stop(0);
        }
    }

    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("haipro-remote").toFile();
        try {
            urlTrust();
            nodeConfig(root);
            signatures();
            dispatchAndIngest();
            chatSendChannel(root);
            httpResponseSize();
        } finally {
            HaiproWorkItemsTest.deleteTree(root);
        }
        System.out.println("HaiproRemoteBridgeTest passed (" + checks + " checks)");
    }

    static void urlTrust() throws Exception {
        Set<String> trusted = Set.of("mac-mini.example.net");
        check(RemoteNodeBridge.baseUrl("https://node.example.org/haipro/", trusted).equals("https://node.example.org/haipro"), "https accepted, trailing slash removed");
        check(RemoteNodeBridge.baseUrl("http://MAC-MINI.example.net:8787", trusted).equals("http://mac-mini.example.net:8787"), "http accepted for an explicitly trusted host");
        rejects("REMOTE_URL_UNTRUSTED", () -> RemoteNodeBridge.baseUrl("http://node.example.org", trusted));
        rejects("REMOTE_URL_SCHEME", () -> RemoteNodeBridge.baseUrl("ftp://node.example.org", trusted));
        rejects("REMOTE_URL_SCHEME", () -> RemoteNodeBridge.baseUrl("file://node.example.org/x", trusted));
        rejects("REMOTE_URL_INVALID", () -> RemoteNodeBridge.baseUrl("https://user:pass" + "@node.example.org", trusted));
        rejects("REMOTE_URL_INVALID", () -> RemoteNodeBridge.baseUrl("https://node.example.org/?token=x", trusted));
        rejects("REMOTE_URL_INVALID", () -> RemoteNodeBridge.baseUrl("https://node.example.org/#frag", trusted));
        rejects("REMOTE_URL_INVALID", () -> RemoteNodeBridge.baseUrl("https:///nohost", trusted));
        rejects("REMOTE_URL_INVALID", () -> RemoteNodeBridge.baseUrl("https://node.example.org/a/../b", trusted));
        rejects("REMOTE_URL_INVALID", () -> RemoteNodeBridge.baseUrl("javascript:alert(1)", trusted));
        rejects("REMOTE_TRUSTED_HOST_INVALID", () -> RemoteNodeBridge.trustedHosts(new JSONObject().put("trustedHosts", new JSONArray().put("*"))));
    }

    static void nodeConfig(File root) throws Exception {
        Set<String> none = Set.of();
        JSONObject base = new JSONObject().put("id", "n1").put("url", "https://n.example.org").put("tasks", new JSONArray().put("echo"));
        rejects("REMOTE_SECRET_INLINE_FORBIDDEN", () -> RemoteNodeBridge.node(new JSONObject(base.toString()).put("secret", SECRET), none));
        rejects("REMOTE_SECRET_SOURCE_REQUIRED", () -> RemoteNodeBridge.node(base, none));
        rejects("REMOTE_SECRET_SOURCE_REQUIRED", () -> RemoteNodeBridge.node(new JSONObject(base.toString()).put("secretEnv", "ABC_SECRET").put("secretFile", "/x"), none));
        rejects("REMOTE_SECRET_ENV_INVALID", () -> RemoteNodeBridge.node(new JSONObject(base.toString()).put("secretEnv", "lower"), none));
        rejects("REMOTE_SECRET_FILE_INVALID", () -> RemoteNodeBridge.node(new JSONObject(base.toString()).put("secretFile", "relative/key"), none));
        rejects("REMOTE_NODE_ID_INVALID", () -> RemoteNodeBridge.node(new JSONObject(base.toString()).put("id", "Bad Id").put("secretEnv", "ABC_SECRET"), none));
        rejects("REMOTE_NODE_TASKS_INVALID", () -> RemoteNodeBridge.node(new JSONObject(base.toString()).put("tasks", new JSONArray()).put("secretEnv", "ABC_SECRET"), none));
        rejects("REMOTE_NODE_FIELD_INVALID", () -> RemoteNodeBridge.node(new JSONObject(base.toString()).put("secretEnv", "ABC_SECRET").put("headers", "x"), none));

        // Config file: owner-only or refused.
        File cfg = new File(root, "remote-nodes.json");
        Files.write(cfg.toPath(), config().toString().getBytes(StandardCharsets.UTF_8));
        Files.setPosixFilePermissions(cfg.toPath(), PosixFilePermissions.fromString("rw-r--r--"));
        rejects("REMOTE_CONFIG_PERMISSIONS", () -> RemoteNodeBridge.file(cfg).load());
        Files.setPosixFilePermissions(cfg.toPath(), PosixFilePermissions.fromString("rw-------"));
        check(RemoteNodeBridge.file(cfg).load().getJSONArray("nodes").length() == 3, "Owner-only config is read");
        check(RemoteNodeBridge.file(new File(root, "missing.json")).load() == null, "Missing config means no nodes");

        // Secret files: owner-only, long enough.
        File secretFile = new File(root, "file-node.key");
        Files.write(secretFile.toPath(), (SECRET + "\n").getBytes(StandardCharsets.UTF_8));
        Files.setPosixFilePermissions(secretFile.toPath(), PosixFilePermissions.fromString("rw-r-----"));
        RemoteNodeBridge bridge = new RemoteNodeBridge(RemoteNodeBridge.file(cfg), ENV::get, new Memory(), new FakeNode(), clock::get, null);
        JSONObject fileNode = RemoteNodeBridge.node(new JSONObject(base.toString()).put("secretFile", secretFile.getPath()), none);
        rejects("REMOTE_SECRET_PERMISSIONS", () -> bridge.secret(fileNode));
        Files.setPosixFilePermissions(secretFile.toPath(), PosixFilePermissions.fromString("rw-------"));
        check(new String(bridge.secret(fileNode), StandardCharsets.UTF_8).equals(SECRET), "Owner-only secret file read and trimmed");

        // Listing reports readiness and errors, never secret values.
        JSONObject listed = bridge.nodes(new JSONObject());
        String text = listed.toString();
        check(!text.contains(SECRET) && !text.contains("too-short"), "Node listing never contains secrets");
        JSONArray nodes = listed.getJSONArray("nodes");
        check(nodes.length() == 2 && nodes.getJSONObject(0).getBoolean("secretReady"), "Configured node with a ready secret");
        check(!nodes.getJSONObject(1).getBoolean("secretReady") && nodes.getJSONObject(1).getString("secretError").equals("REMOTE_SECRET_WEAK"), "Weak secret reported");
        check(listed.getJSONArray("errors").getJSONObject(0).getString("error").equals("REMOTE_URL_UNTRUSTED"), "Untrusted node reported, not used");
        JSONObject validated = bridge.nodes(new JSONObject().put("validate", new JSONObject(base.toString()).put("secretEnv", "ABC_SECRET")));
        check(validated.getBoolean("valid") && validated.getJSONObject("node").getString("url").equals("https://n.example.org"), "Candidate validation");
        check(!bridge.nodes(new JSONObject().put("validate", new JSONObject().put("id", "x").put("url", "http://n.example.org")
                .put("tasks", new JSONArray().put("echo")).put("secretEnv", "ABC_SECRET"))).getBoolean("valid"), "Untrusted http candidate rejected");
    }

    static void signatures() throws Exception {
        byte[] secret = SECRET.getBytes(StandardCharsets.UTF_8);
        byte[] body = "{\"eventId\":\"evt-00000001\",\"kind\":\"event\",\"topic\":\"demo\"}".getBytes(StandardCharsets.UTF_8);
        // Shared vector with flavors/haipro/tests/test_node_bridge.py: both sides must agree byte for byte.
        String expected = "v1=7126f242a211ac29f1201d8a5d0ec434a8476a15af8ff885ba2a5adc277c8774";
        check(RemoteNodeBridge.signature(secret, "1700000000", "POST", "/v1/ingest", body).equals(expected), "Cross-language HMAC vector");
        long at = 1_700_000_000_000L;
        RemoteNodeBridge.verify(secret, "1700000000", expected, "POST", "/v1/ingest", body, at);
        RemoteNodeBridge.verify(secret, "1700000000", expected, "POST", "/v1/ingest", body, at + 300_000);
        check(true, "Signature inside the five-minute window verifies");
        rejects("REMOTE_TIMESTAMP_SKEW", () -> RemoteNodeBridge.verify(secret, "1700000000", expected, "POST", "/v1/ingest", body, at + 301_000));
        rejects("REMOTE_TIMESTAMP_SKEW", () -> RemoteNodeBridge.verify(secret, "1700000000", expected, "POST", "/v1/ingest", body, at - 301_000));
        rejects("REMOTE_TIMESTAMP_INVALID", () -> RemoteNodeBridge.verify(secret, "17e8", expected, "POST", "/v1/ingest", body, at));
        rejects("REMOTE_SIGNATURE_INVALID", () -> RemoteNodeBridge.verify(secret, "1700000000", expected, "POST", "/v1/tasks/dispatch", body, at));
        byte[] tampered = "{\"eventId\":\"evt-00000001\",\"kind\":\"event\",\"topic\":\"evil\"}".getBytes(StandardCharsets.UTF_8);
        rejects("REMOTE_SIGNATURE_INVALID", () -> RemoteNodeBridge.verify(secret, "1700000000", expected, "POST", "/v1/ingest", tampered, at));
        rejects("REMOTE_SIGNATURE_INVALID", () -> RemoteNodeBridge.verify("another-secret-another-secret-xx".getBytes(StandardCharsets.UTF_8),
                "1700000000", expected, "POST", "/v1/ingest", body, at));
        rejects("REMOTE_SIGNATURE_INVALID", () -> RemoteNodeBridge.verify(secret, "1700000000", "", "POST", "/v1/ingest", body, at));
    }

    static JSONObject signed(String nodeId, JSONObject event, long atMillis) throws Exception {
        String body = event.toString(), timestamp = Long.toString(atMillis / 1000);
        return new JSONObject().put("nodeId", nodeId).put("timestamp", timestamp).put("body", body)
                .put("signature", RemoteNodeBridge.signature(SECRET.getBytes(StandardCharsets.UTF_8), timestamp, "POST", "/v1/ingest", body.getBytes(StandardCharsets.UTF_8)));
    }

    static void dispatchAndIngest() throws Exception {
        Memory remoteState = new Memory();
        WorkItemStore items = new WorkItemStore(new HaiproWorkItemsTest.Memory(), clock::get);
        FakeNode node = new FakeNode();
        ProactiveEventBus bus = new ProactiveEventBus(new HaiproWorkItemsTest.Memory(), clock::get, ZONE);
        RemoteNodeBridge.Publisher publisher = (source, fields) -> ProactiveEventSources.publish(bus, ProactiveEventSources.BROKER, source, fields, clock.get());
        RemoteNodeBridge bridge = new RemoteNodeBridge(() -> config(), ENV::get, remoteState, node, clock::get, items);
        HaiproControl control = new HaiproControl(items, new HeartbeatEvaluator(items, ZONE), bridge, publisher);
        bus.setBinding(ProactiveEventBus.Caller.user(), new JSONObject().put("threadId", A).put("source", "remote_bridge").put("matchKey", "mac-mini"));
        // External content is a user grant: an agent cannot subscribe itself to remote nodes.
        rejects("EVENT_SOURCE_USER_GRANT_REQUIRED", () -> bus.setBinding(ProactiveEventBus.Caller.agent("bbbbbbbb-0000-4000-8000-000000000002"),
                new JSONObject().put("source", "remote_bridge").put("matchKey", "*").put("cadence", "silent_buffer")));
        rejects("EVENT_SOURCE_RESERVED", () -> bus.publish(ProactiveEventBus.Producer.system(), "remote_bridge", "mac-mini", "x", new JSONObject()));

        String item = items.add(new JSONObject().put("title", "Find the contract draft").put("nextStep", "Search notes on the Mac")).getString("id");
        // Dispatch refusals.
        rejects("REMOTE_NODE_NOT_FOUND", () -> control.control(new JSONObject().put("action", "remote/dispatch").put("nodeId", "broken").put("task", "echo")));
        rejects("REMOTE_TASK_NOT_ALLOWED", () -> control.control(new JSONObject().put("action", "remote/dispatch").put("nodeId", "mac-mini").put("task", "shell.write")));
        rejects("REMOTE_SECRET_WEAK", () -> control.control(new JSONObject().put("action", "remote/dispatch").put("nodeId", "linux-box").put("task", "echo")));
        rejects("WORKITEM_NOT_FOUND", () -> control.control(new JSONObject().put("action", "remote/dispatch").put("nodeId", "mac-mini").put("task", "notes.search").put("workItemId", "wi_99")));
        rejects("REMOTE_INPUT_INVALID", () -> control.control(new JSONObject().put("action", "remote/dispatch").put("nodeId", "mac-mini").put("task", "notes.search").put("input", "text")));
        node.status = 401;
        rejects("REMOTE_DISPATCH_REJECTED:401", () -> control.control(new JSONObject().put("action", "remote/dispatch").put("nodeId", "mac-mini").put("task", "notes.search").put("workItemId", item)));
        node.status = 202;
        node.offline = true;
        rejects("REMOTE_NODE_UNREACHABLE", () -> control.control(new JSONObject().put("action", "remote/dispatch").put("nodeId", "mac-mini").put("task", "notes.search").put("workItemId", item)));
        node.offline = false;
        check(items.get(item).getString("delegateRef").isEmpty(), "Failed dispatch attaches no delegate");

        // A signed dispatch, attached to the work item.
        JSONObject dispatched = control.control(new JSONObject().put("action", "remote/dispatch").put("nodeId", "mac-mini").put("task", "notes.search")
                .put("input", new JSONObject().put("query", "contract draft")).put("workItemId", item));
        String taskId = dispatched.getString("taskId");
        check(taskId.matches("rt_[0-9a-f]{24}") && dispatched.getString("state").equals("dispatched"), "Dispatch returns a task ID");
        check(node.url.toString().equals("http://mac-mini.example.net:8787/v1/tasks/dispatch"), "Dispatch goes to the node's dispatch path");
        RemoteNodeBridge.verify(SECRET.getBytes(StandardCharsets.UTF_8), node.headers.get("X-HaiPro-Timestamp"), node.headers.get("X-HaiPro-Signature"),
                "POST", "/v1/tasks/dispatch", node.body, clock.get());
        JSONObject sent = new JSONObject(new String(node.body, StandardCharsets.UTF_8));
        check(sent.getString("taskId").equals(taskId) && sent.getString("eventId").equals(taskId) && sent.getString("task").equals("notes.search")
                && node.headers.get("X-HaiPro-Node").equals("mac-mini") && node.headers.get("X-HaiPro-Event-Id").equals(taskId), "Signed dispatch body and headers");
        check(!new String(node.body, StandardCharsets.UTF_8).contains(SECRET) && !node.headers.toString().contains(SECRET), "The secret never travels");
        String delegate = "remote:mac-mini/" + taskId;
        check(items.get(item).getString("delegateRef").equals(delegate), "Dispatch becomes the item's delegateRef");
        check(control.control(new JSONObject().put("action", "heartbeat/evaluate")).getString("reason").equals("delegate_open"), "Heartbeat stays quiet while the node works");
        check(control.control(new JSONObject().put("action", "remote/tasks")).getJSONArray("tasks").getJSONObject(0).getString("taskId").equals(taskId), "remote/tasks lists the dispatch");

        // Ingest refusals: forged, skewed, unknown task, node mismatch, unknown node.
        clock.addAndGet(30_000);
        JSONObject receipt = new JSONObject().put("eventId", "evt-receipt-0001").put("kind", "receipt").put("taskId", taskId)
                .put("status", "completed").put("summary", "Found contract-v3.pdf").put("data", new JSONObject().put("matches", 1));
        JSONObject forged = signed("mac-mini", receipt, clock.get()).put("signature", "v1=" + "0".repeat(64));
        rejects("REMOTE_SIGNATURE_INVALID", () -> control.control(new JSONObject(forged.toString()).put("action", "remote/ingest")));
        JSONObject altered = signed("mac-mini", receipt, clock.get());
        altered.put("body", altered.getString("body").replace("completed", "cancelled"));
        rejects("REMOTE_SIGNATURE_INVALID", () -> control.control(new JSONObject(altered.toString()).put("action", "remote/ingest")));
        rejects("REMOTE_TIMESTAMP_SKEW", () -> control.control(signed("mac-mini", receipt, clock.get() - 600_000).put("action", "remote/ingest")));
        rejects("REMOTE_TASK_UNKNOWN", () -> control.control(signed("mac-mini", new JSONObject(receipt.toString()).put("taskId", "rt_000000000000000000000000"), clock.get()).put("action", "remote/ingest")));
        rejects("REMOTE_NODE_MISMATCH", () -> control.control(signed("mac-mini", new JSONObject(receipt.toString()).put("node", "linux-box"), clock.get()).put("action", "remote/ingest")));
        rejects("REMOTE_NODE_NOT_FOUND", () -> control.control(signed("ghost", receipt, clock.get()).put("action", "remote/ingest")));
        rejects("REMOTE_EVENT_ID_INVALID", () -> control.control(signed("mac-mini", new JSONObject(receipt.toString()).put("eventId", "x"), clock.get()).put("action", "remote/ingest")));
        rejects("UNSUPPORTED_PARAMETER", () -> control.control(signed("mac-mini", receipt, clock.get()).put("action", "remote/ingest").put("trusted", true)));
        check(items.get(item).getString("delegateRef").equals(delegate), "Rejected receipts change nothing");

        // A valid receipt: delegate closed, event delivered through the bus.
        JSONObject request = signed("mac-mini", receipt, clock.get());
        JSONObject accepted = control.control(new JSONObject(request.toString()).put("action", "remote/ingest"));
        check(accepted.getBoolean("accepted") && accepted.getJSONObject("event").getInt("deliveries") == 1, "Receipt delivered to the bound conversation");
        check(accepted.getJSONArray("closedWorkItems").getString(0).equals(item) && accepted.getJSONObject("task").getString("state").equals("completed"), "Receipt closes the dispatch");
        JSONObject closedItem = items.get(item);
        check(closedItem.getString("delegateRef").isEmpty() && closedItem.getInt("stallCount") == 0, "Work item delegate cleared");
        JSONObject event = bus.log(5, true).getJSONObject(0);
        JSONObject payload = event.getJSONObject("payload");
        check(event.getString("source").equals("remote_bridge") && event.getString("matchKey").equals("mac-mini")
                && payload.getString("origin").equals("remote") && payload.getString("summary").equals("Found contract-v3.pdf")
                && payload.getJSONObject("data").getInt("matches") == 1, "Bus payload carries the bounded receipt");

        // Replay: the same signed request (inside the window) is a duplicate, also after a broker restart.
        JSONObject replay = control.control(new JSONObject(request.toString()).put("action", "remote/ingest"));
        check(replay.getBoolean("duplicate") && replay.getInt("deliveries") == 0, "Replayed eventId dropped");
        RemoteNodeBridge restarted = new RemoteNodeBridge(() -> config(), ENV::get, remoteState, node, clock::get, items);
        check(restarted.ingest(new JSONObject(request.toString()), publisher).getBoolean("duplicate"), "Replay guard survives a restart");
        // After the window the timestamp itself is refused, so pruning the guard reopens nothing.
        clock.addAndGet(RemoteNodeBridge.SEEN_RETAIN_MS + 1);
        rejects("REMOTE_TIMESTAMP_SKEW", () -> restarted.ingest(new JSONObject(request.toString()), publisher));

        // An external connector event (no task) flows through the same pipeline.
        JSONObject connector = new JSONObject().put("eventId", "evt-mail-0001").put("kind", "event").put("topic", "mail.vip")
                .put("summary", "New mail from the accountant").put("data", new JSONObject().put("count", 2));
        JSONObject delivered = control.control(signed("mac-mini", connector, clock.get()).put("action", "remote/ingest"));
        check(delivered.getJSONObject("event").getInt("deliveries") == 1 && !delivered.has("task"), "Connector event delivered");
        rejects("REMOTE_TOPIC_INVALID", () -> control.control(signed("mac-mini", new JSONObject(connector.toString()).put("eventId", "evt-mail-0002").put("topic", "Bad Topic"), clock.get()).put("action", "remote/ingest")));
        rejects("REMOTE_KIND_INVALID", () -> control.control(signed("mac-mini", new JSONObject(connector.toString()).put("eventId", "evt-mail-0003").put("kind", "command"), clock.get()).put("action", "remote/ingest")));
        // Oversized data is dropped from the payload rather than losing the event.
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 5000; i++) big.append('x');
        JSONObject large = control.control(signed("mac-mini", new JSONObject(connector.toString()).put("eventId", "evt-mail-0004")
                .put("data", new JSONObject().put("blob", big.toString())), clock.get()).put("action", "remote/ingest"));
        check(large.getJSONObject("event").getInt("deliveries") == 1 && bus.log(1, true).getJSONObject(0).getJSONObject("payload").getBoolean("dataDropped"), "Oversized data dropped, event kept");
    }

    /**
     * Direct trusted {@code chat.send} channel: routes to Single Chat ({@code main}), Bot by ID or name
     * ({@code project:<id-or-name>}), or local conversation ({@code conversation:<id>}), completely
     * bypassing {@code ambient.json} while preserving HMAC verification and {@code seen} dedupe.
     */
    static void chatSendChannel(File root) throws Exception {
        File views = new File(root, "chat-send-views");
        views.mkdirs();
        String mainId = "11111111-0000-4000-8000-000000000001";
        String botConvId = "22222222-0000-4000-8000-000000000002";
        String otherConvId = "33333333-0000-4000-8000-000000000003";
        Files.writeString(new File(views, "threads.json").toPath(), new JSONObject().put("data", new JSONArray()
                .put(new JSONObject().put("id", mainId).put("title", "TAKU"))
                .put(new JSONObject().put("id", botConvId).put("title", "Renma Bot"))
                .put(new JSONObject().put("id", otherConvId).put("title", "Other"))).toString());

        java.util.List<String[]> queued = new java.util.ArrayList<>();
        java.util.concurrent.atomic.AtomicBoolean mainBusy = new java.util.concurrent.atomic.AtomicBoolean(true);
        SessionDirectory.Actuator actuator = new SessionDirectory.Actuator() {
            int seq;
            @Override public String create() { return botConvId; }
            @Override public void rename(String sessionId, String title) { }
            @Override public JSONObject remove(String sessionId, String target) { return new JSONObject(); }
            @Override public void unarchive(String sessionId) { }
            @Override public String activeTurn(String sessionId) { return mainId.equals(sessionId) && mainBusy.get() ? "turn-active" : ""; }
            @Override public void interrupt(String sessionId, String turnId) { }
            @Override public String queue(String sessionId, String text, String model) {
                String taskId = "task-" + (++seq);
                queued.add(new String[]{sessionId, text, taskId});
                return taskId;
            }
            @Override public int cancelQueued(String sessionId) { return 0; }
        };

        ProactiveEventBus bus = new ProactiveEventBus(new Memory(), clock::get, ZONE);
        RemoteNodeBridge.Publisher publisher = (source, fields) -> ProactiveEventSources.publish(bus, ProactiveEventSources.BROKER, source, fields, clock.get());
        WorkItemStore items = new WorkItemStore(new Memory(), clock::get);
        RemoteNodeBridge remote = new RemoteNodeBridge(() -> config(), ENV::get, new Memory(), new FakeNode(), clock::get, items);
        HaiproControl control = new HaiproControl(items, new HeartbeatEvaluator(items, ZONE), remote, publisher, null, ZONE);

        SessionDirectory sessions = new SessionDirectory(views, remote);
        sessions.actuator = actuator;
        control.attachSessions(sessions);

        // Ambient hub with restrictive noise config (enabled=false, defaultMode=drop) — chat.send must bypass it completely.
        AmbientEventStore ambientStore = new AmbientEventStore(new Memory(), clock::get);
        AmbientEventHub ambient = new AmbientEventHub(ambientStore, bus, ZONE);
        control.attachAmbient(ambient);
        control.control(new JSONObject().put("action", "ambient/main-thread").put("threadId", mainId));
        control.control(new JSONObject().put("action", "ambient/config").put("enabled", false).put("defaultMode", "record"));

        ProjectSupervisorStore projects = new ProjectSupervisorStore(new Memory(), clock::get);
        control.attachProjects(projects);
        JSONObject created = control.control(new JSONObject().put("action", "projects/create").put("name", "Renma Bot"));
        String projectId = created.getJSONObject("project").getString("id");
        check(botConvId.equals(created.getJSONObject("project").getString("conversationId")), "Bot uses its own conversation");

        // 1. Direct message to main (even while main has an active turn and ambient is disabled/drop).
        JSONObject toMain = new JSONObject().put("eventId", "evt-chat-main-0001").put("kind", "event").put("topic", "chat.send")
                .put("summary", "hello main")
                .put("data", new JSONObject().put("text", "你好 TAKU").put("target", "main").put("sender", "Kairos\n\t"));
        JSONObject mainReq = signed("mac-mini", toMain, clock.get());
        JSONObject mainRes = control.control(new JSONObject(mainReq.toString()).put("action", "remote/ingest"));
        check(mainRes.getBoolean("accepted"), "chat.send to main accepted");
        check(queued.size() == 1 && mainId.equals(queued.get(0)[0])
                && "[来自 mac-mini · Kairos] 你好 TAKU".equals(queued.get(0)[1]),
                "chat.send reaches main thread with cleaned sender prefix: " + java.util.Arrays.toString(queued.get(0)));
        check(control.control(new JSONObject().put("action", "ambient/recent")).getJSONArray("events").length() == 0,
                "chat.send completely bypasses ambient.json");

        // 2. Replay with the same eventId is dropped by RemoteNodeBridge seen guard (no duplicate chat turn).
        JSONObject dupRes = control.control(new JSONObject(mainReq.toString()).put("action", "remote/ingest"));
        check(dupRes.getBoolean("duplicate") && queued.size() == 1, "Replayed chat.send is deduped by seen");

        // 3. Direct message to Bot by project ID.
        JSONObject toBotId = new JSONObject().put("eventId", "evt-chat-bot-0002").put("kind", "event").put("topic", "chat.send")
                .put("data", new JSONObject().put("text", "跑一下单测").put("target", "project:" + projectId).put("sender", "Kairos"));
        control.control(signed("mac-mini", toBotId, clock.get()).put("action", "remote/ingest"));
        check(queued.size() == 2 && botConvId.equals(queued.get(1)[0])
                && "[来自 mac-mini · Kairos] 跑一下单测".equals(queued.get(1)[1]), "chat.send routes by projectId");

        // 4. Direct message to Bot by project name (case-insensitive).
        JSONObject toBotName = new JSONObject().put("eventId", "evt-chat-bot-0003").put("kind", "event").put("topic", "chat.send")
                .put("data", new JSONObject().put("text", "汇报进度").put("target", "project:renma bot"));
        control.control(signed("mac-mini", toBotName, clock.get()).put("action", "remote/ingest"));
        check(queued.size() == 3 && botConvId.equals(queued.get(2)[0])
                && "[来自 mac-mini] 汇报进度".equals(queued.get(2)[1]), "chat.send routes by project name");

        // 5. Direct message to explicit conversation:<id>.
        JSONObject toConv = new JSONObject().put("eventId", "evt-chat-conv-0004").put("kind", "event").put("topic", "chat.send")
                .put("data", new JSONObject().put("text", "直达会话").put("target", "conversation:" + otherConvId));
        control.control(signed("mac-mini", toConv, clock.get()).put("action", "remote/ingest"));
        check(queued.size() == 4 && otherConvId.equals(queued.get(3)[0])
                && "[来自 mac-mini] 直达会话".equals(queued.get(3)[1]), "chat.send routes by conversation:<id>");

        // 6. Unknown project or blank text never throws or breaks remote/ingest.
        JSONObject badTarget = new JSONObject().put("eventId", "evt-chat-bad-0005").put("kind", "event").put("topic", "chat.send")
                .put("data", new JSONObject().put("text", "hello").put("target", "project:does-not-exist"));
        JSONObject badRes = control.control(signed("mac-mini", badTarget, clock.get()).put("action", "remote/ingest"));
        check(badRes.getBoolean("accepted") && queued.size() == 4, "Unknown target is safely ignored without throwing");
    }
}
