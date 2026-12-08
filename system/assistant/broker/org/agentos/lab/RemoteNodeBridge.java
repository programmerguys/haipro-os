package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.LongSupplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro remote-node bridge: hands asynchronous tasks to the owner's other machines (a Mac mini, a Linux
 * box) and accepts their signed receipts and connector events back into the phone.
 *
 * <p>Trust model, all enforced here rather than by callers:
 * <ul>
 *   <li>Nodes come only from the owner-only config file (root-written, never world/group readable). A node
 *       URL must be {@code https://}; plain {@code http://} is accepted only for a host the same file names
 *       in {@code trustedHosts}. URLs never carry credentials, queries or fragments.</li>
 *   <li>Each node has its own shared secret, read at use time from an environment variable
 *       ({@code secretEnv}) or an owner-only file ({@code secretFile}); a secret written inline in the
 *       config is refused, and no API returns a secret.</li>
 *   <li>Both directions are signed with HMAC-SHA256 over
 *       {@code "v1\n" + timestamp + "\n" + METHOD + "\n" + path + "\n" + sha256hex(body)}, sent as
 *       {@code X-HaiPro-Timestamp} (Unix seconds) and {@code X-HaiPro-Signature: v1=<hex>}. A timestamp
 *       more than five minutes from the phone's clock is refused, and every accepted {@code eventId} is
 *       remembered past that window, so a captured request cannot be replayed.</li>
 *   <li>A node may run only the task kinds its config lists; the node enforces its own allowlist too.</li>
 * </ul>
 *
 * <p>Accepted receipts and events are published on the first-party {@code remote_bridge} source, so the
 * event bus's deduplication, cadences, do-not-disturb and proposal flow apply unchanged. A terminal
 * receipt also closes the {@code delegateRef} of the work item the dispatch was attached to.
 *
 * <p>Transports: a node is reached either directly ({@code url}) or, with {@code "transport": "connect"},
 * through the owner's Taku Connect relay ({@link ConnectRelayTransport}); the HMAC signature is the same
 * end-to-end check either way. Besides pushed receipts ({@code remote/ingest}), the phone can pull a node's
 * durable event queue with {@code remote/events/poll}: a per-node cursor is persisted here and each pulled
 * event goes through {@link #ingest} unchanged.
 */
final class RemoteNodeBridge {
    static final int VERSION = 1;
    static final String CONFIG_SCHEMA = "haipro.remote-nodes/1";
    static final String HEADER_NODE = "X-HaiPro-Node", HEADER_TIMESTAMP = "X-HaiPro-Timestamp",
            HEADER_SIGNATURE = "X-HaiPro-Signature", HEADER_EVENT = "X-HaiPro-Event-Id";
    static final String DISPATCH_PATH = "/v1/tasks/dispatch", INGEST_PATH = "/v1/ingest";
    static final long SKEW_SECONDS = 300;
    static final long SEEN_RETAIN_MS = (2 * SKEW_SECONDS + 60) * 1000L;
    static final int MIN_SECRET_CHARS = 32, MAX_SECRET_CHARS = 4096, MAX_BODY_CHARS = 16_384;
    /**
     * One HTTP answer from a node or the Connect relay, read whole. Sized for a full {@code sessions.read} page
     * ({@link SessionDirectory#REMOTE_READ_BYTES}); a longer answer fails with {@code REMOTE_RESPONSE_TOO_LARGE},
     * never a silently cut (and so unparsable or misleading) body.
     */
    static final int MAX_RESPONSE_BYTES = 16 * 1024 * 1024;
    static final int MAX_NODES = 16, MAX_TASKS = 32, MAX_SEEN = 4096, MAX_DISPATCHES = 500, MAX_DATA_BYTES = 4096;
    static final int TIMEOUT_MS = 10_000, MAX_CALL_BODY_BYTES = 60_000;
    static final Set<String> NODE_FIELDS = Set.of("id", "label", "url", "tasks", "secretEnv", "secretFile", "transport",
            "controlPlaneUrl", "machineId", "target", "accountTokenFile", "clientKeyId", "pollSeconds", "labels");
    static final Set<String> CONNECT_FIELDS = Set.of("controlPlaneUrl", "machineId", "target", "accountTokenFile", "clientKeyId");
    static final Set<String> INLINE_SECRETS = Set.of("secret", "key", "token", "accountToken", "machineSessionToken", "bootstrapCode", "privateKey");
    static final String EVENTS_PATH = "/v1/events", RESPONSE_METHOD = "RESPONSE";
    static final int MAX_POLL = 100, MIN_POLL_SECONDS = 30, MAX_POLL_SECONDS = 3600;
    static final Set<String> RECEIPT_STATUSES = Set.of("accepted", "running", "completed", "failed", "rejected", "cancelled");
    static final Set<String> TERMINAL = Set.of("completed", "failed", "rejected", "cancelled");

    /** A minimal HTTP client; tests replace it. {@code body} is empty for a GET. */
    interface Transport {
        Response send(String method, URI url, Map<String, String> headers, byte[] body) throws IOException;
        default Response post(URI url, Map<String, String> headers, byte[] body) throws IOException { return send("POST", url, headers, body); }
    }
    record Response(int status, String body) {}

    /** The current node configuration, or null when the owner has not configured any node. */
    interface ConfigSource { JSONObject load() throws Exception; }

    /** Where accepted receipts and events go: the event bus in production. */
    interface Publisher { JSONObject publish(String source, JSONObject fields) throws Exception; }

    /**
     * Sees each connector event ({@code kind: "event"}) once, after its signature, replay guard and commit:
     * HaiPro hot update listens for {@code ota.apply}. Runs on the ingesting thread; must not throw or block.
     */
    interface EventHook { void accepted(String nodeId, JSONObject event); }

    private final ConfigSource config;
    private final Function<String, String> env;
    private final ProactiveEventBus.Persistence persistence;
    private final Transport transport;
    private final LongSupplier clock;
    private final WorkItemStore items;
    private final ConnectRelayTransport connect;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, JSONObject> pollStatus = new HashMap<>();
    private final List<EventHook> hooks = new CopyOnWriteArrayList<>();
    private JSONObject state;

    RemoteNodeBridge(ConfigSource config, Function<String, String> env, ProactiveEventBus.Persistence persistence,
            Transport transport, LongSupplier clock, WorkItemStore items) throws Exception {
        this(config, env, persistence, transport, clock, items, null);
    }

    RemoteNodeBridge(ConfigSource config, Function<String, String> env, ProactiveEventBus.Persistence persistence,
            Transport transport, LongSupplier clock, WorkItemStore items, ConnectRelayTransport connect) throws Exception {
        this.connect = connect;
        this.config = config;
        this.env = env;
        this.persistence = persistence;
        this.transport = transport;
        this.clock = clock;
        this.items = items;
        JSONObject loaded = persistence.load();
        if (loaded != null && loaded.optInt("version") != VERSION) throw new IllegalStateException("REMOTE_STORE_UNSUPPORTED_VERSION");
        state = loaded == null ? new JSONObject().put("version", VERSION).put("seen", new JSONObject()).put("dispatches", new JSONObject()) : loaded;
    }

    /** Adds one listener for accepted connector events (hot update, delegated Mac work); each runs isolated. */
    void addEventHook(EventHook value) { if (value != null) hooks.add(value); }

    // ---------------------------------------------------------------- configuration

    /** Reads the owner-only config file; a file other users could read is refused, not trusted. */
    static ConfigSource file(File path) {
        return () -> {
            if (!path.exists()) return null;
            try {
                Set<PosixFilePermission> mode = Files.getPosixFilePermissions(path.toPath());
                for (PosixFilePermission bit : mode)
                    if (bit.name().startsWith("GROUP_") || bit.name().startsWith("OTHERS_")) throw new SecurityException("REMOTE_CONFIG_PERMISSIONS");
            } catch (UnsupportedOperationException nonPosix) { /* Test filesystems without POSIX modes. */ }
            if (path.length() > 65_536) throw new IllegalArgumentException("REMOTE_CONFIG_TOO_LARGE");
            return new JSONObject(new String(Files.readAllBytes(path.toPath()), StandardCharsets.UTF_8));
        };
    }

    static Set<String> trustedHosts(JSONObject cfg) throws Exception {
        Set<String> hosts = new HashSet<>();
        JSONArray raw = cfg == null ? null : cfg.optJSONArray("trustedHosts");
        if (raw == null) return hosts;
        for (int i = 0; i < raw.length(); i++) {
            String host = raw.optString(i).toLowerCase(Locale.ROOT);
            if (!host.matches("[a-z0-9]([a-z0-9-]{0,62})(\\.[a-z0-9]([a-z0-9-]{0,62}))*")) throw new IllegalArgumentException("REMOTE_TRUSTED_HOST_INVALID");
            hosts.add(host);
        }
        return hosts;
    }

    /** A node base URL: https anywhere, http only for an explicitly trusted host; no credentials, query or fragment. */
    static String baseUrl(String raw, Set<String> trusted) {
        URI uri;
        try { uri = new URI(raw == null ? "" : raw); }
        catch (Exception invalid) { throw new IllegalArgumentException("REMOTE_URL_INVALID"); }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (host.isEmpty() || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null || uri.isOpaque())
            throw new IllegalArgumentException("REMOTE_URL_INVALID");
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        if (!path.matches("(/[A-Za-z0-9_.-]+)*/?") || path.contains("/../") || path.endsWith("/..")) throw new IllegalArgumentException("REMOTE_URL_INVALID");
        if (scheme.equals("http")) {
            if (!trusted.contains(host)) throw new SecurityException("REMOTE_URL_UNTRUSTED");
        } else if (!scheme.equals("https")) throw new SecurityException("REMOTE_URL_SCHEME");
        String base = scheme + "://" + host + (uri.getPort() > 0 ? ":" + uri.getPort() : "") + path;
        return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    /** One node entry, validated and normalized (never containing a secret). */
    static JSONObject node(JSONObject raw, Set<String> trusted) throws Exception {
        if (raw == null) throw new IllegalArgumentException("REMOTE_NODE_INVALID");
        for (String field : INLINE_SECRETS) if (raw.has(field)) throw new SecurityException("REMOTE_SECRET_INLINE_FORBIDDEN");
        for (Iterator<String> it = raw.keys(); it.hasNext(); ) if (!NODE_FIELDS.contains(it.next())) throw new IllegalArgumentException("REMOTE_NODE_FIELD_INVALID");
        String id = raw.optString("id");
        if (!id.matches("[a-z0-9][a-z0-9_-]{0,31}")) throw new IllegalArgumentException("REMOTE_NODE_ID_INVALID");
        JSONArray tasks = raw.optJSONArray("tasks"), cleanTasks = new JSONArray();
        if (tasks == null || tasks.length() == 0 || tasks.length() > MAX_TASKS) throw new IllegalArgumentException("REMOTE_NODE_TASKS_INVALID");
        for (int i = 0; i < tasks.length(); i++) {
            String task = tasks.optString(i);
            if (!task.matches("[a-z][a-z0-9_.-]{0,63}")) throw new IllegalArgumentException("REMOTE_NODE_TASKS_INVALID");
            cleanTasks.put(task);
        }
        boolean envSecret = raw.has("secretEnv"), fileSecret = raw.has("secretFile");
        if (envSecret == fileSecret) throw new IllegalArgumentException("REMOTE_SECRET_SOURCE_REQUIRED");
        JSONObject out = new JSONObject().put("id", id).put("label", ProactiveEventBus.line(raw.optString("label", id), 80)).put("tasks", cleanTasks);
        String transport = raw.optString("transport", "direct");
        if (transport.equals("direct")) {
            for (String field : CONNECT_FIELDS) if (raw.has(field)) throw new IllegalArgumentException("REMOTE_NODE_FIELD_INVALID");
            out.put("url", baseUrl(raw.optString("url"), trusted));
        } else if (transport.equals("connect")) {
            if (raw.has("url")) throw new IllegalArgumentException("REMOTE_CONNECT_URL_FORBIDDEN");
            // The control plane is always https, even for a host trustedHosts would allow over http.
            out.put("transport", "connect").put("controlPlaneUrl", baseUrl(raw.optString("controlPlaneUrl"), Set.of()));
            String machine = raw.optString("machineId");
            if (!machine.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")) throw new IllegalArgumentException("REMOTE_CONNECT_MACHINE_INVALID");
            String target = raw.optString("target", ConnectRelayTransport.DEFAULT_TARGET);
            if (!target.matches("[a-z0-9]{1,16}")) throw new IllegalArgumentException("REMOTE_CONNECT_TARGET_INVALID");
            String tokenFile = raw.optString("accountTokenFile");
            if (!tokenFile.startsWith("/") || tokenFile.contains("/../") || tokenFile.length() > 256) throw new IllegalArgumentException("REMOTE_CONNECT_TOKEN_FILE_INVALID");
            out.put("machineId", machine).put("target", target).put("accountTokenFile", tokenFile);
            if (raw.has("clientKeyId")) {
                String keyId = raw.optString("clientKeyId");
                if (!keyId.matches("[A-Za-z0-9_.:-]{1,128}")) throw new IllegalArgumentException("REMOTE_CONNECT_CLIENT_KEY_INVALID");
                out.put("clientKeyId", keyId);
            }
        } else throw new IllegalArgumentException("REMOTE_TRANSPORT_INVALID");
        if (raw.has("labels")) {
            // Owner-chosen tags shown when picking a machine (for example "always-on", "portable", "gpu").
            JSONArray labels = raw.optJSONArray("labels"), clean = new JSONArray();
            if (labels == null || labels.length() > 16) throw new IllegalArgumentException("REMOTE_NODE_LABELS_INVALID");
            for (int i = 0; i < labels.length(); i++) {
                String label = labels.optString(i);
                if (!label.matches("[a-z0-9][a-z0-9_.-]{0,31}")) throw new IllegalArgumentException("REMOTE_NODE_LABELS_INVALID");
                clean.put(label);
            }
            out.put("labels", clean);
        }
        if (raw.has("pollSeconds")) {
            Object value = raw.opt("pollSeconds");
            if (!(value instanceof Number n) || n.doubleValue() != n.intValue()
                    || (n.intValue() != 0 && (n.intValue() < MIN_POLL_SECONDS || n.intValue() > MAX_POLL_SECONDS)))
                throw new IllegalArgumentException("REMOTE_POLL_SECONDS_INVALID");
            out.put("pollSeconds", n.intValue());
        }
        if (envSecret) {
            String name = raw.optString("secretEnv");
            if (!name.matches("[A-Z][A-Z0-9_]{2,63}")) throw new IllegalArgumentException("REMOTE_SECRET_ENV_INVALID");
            out.put("secretEnv", name);
        } else {
            String path = raw.optString("secretFile");
            if (!path.startsWith("/") || path.contains("/../") || path.length() > 256) throw new IllegalArgumentException("REMOTE_SECRET_FILE_INVALID");
            out.put("secretFile", path);
        }
        return out;
    }

    /** All configured nodes by ID; a broken entry is reported, not silently used. */
    private Map<String, JSONObject> nodes(JSONObject cfg, JSONArray errors) throws Exception {
        Map<String, JSONObject> nodes = new LinkedHashMap<>();
        if (cfg == null) return nodes;
        if (!CONFIG_SCHEMA.equals(cfg.optString("schema"))) throw new IllegalArgumentException("REMOTE_CONFIG_SCHEMA");
        Set<String> trusted = trustedHosts(cfg);
        JSONArray raw = cfg.optJSONArray("nodes");
        if (raw == null) return nodes;
        if (raw.length() > MAX_NODES) throw new IllegalArgumentException("REMOTE_CONFIG_TOO_MANY_NODES");
        for (int i = 0; i < raw.length(); i++) {
            try {
                JSONObject node = node(raw.optJSONObject(i), trusted);
                if (nodes.containsKey(node.getString("id"))) throw new IllegalArgumentException("REMOTE_NODE_DUPLICATE");
                nodes.put(node.getString("id"), node);
            } catch (IllegalArgumentException | SecurityException invalid) {
                JSONObject source = raw.optJSONObject(i);
                errors.put(new JSONObject().put("index", i).put("id", source == null ? "" : source.optString("id")).put("error", invalid.getMessage()));
            }
        }
        return nodes;
    }

    private JSONObject requireNode(String id) throws Exception {
        JSONObject node = nodes(config.load(), new JSONArray()).get(id == null ? "" : id);
        if (node == null) throw new IllegalArgumentException("REMOTE_NODE_NOT_FOUND");
        return node;
    }

    /** The node's secret, read now; never stored in state, logs or results. */
    byte[] secret(JSONObject node) throws Exception {
        String value;
        if (node.has("secretEnv")) value = env.apply(node.getString("secretEnv"));
        else {
            File file = new File(node.getString("secretFile"));
            if (!file.isFile()) throw new IllegalStateException("REMOTE_SECRET_MISSING");
            try {
                for (PosixFilePermission bit : Files.getPosixFilePermissions(file.toPath()))
                    if (bit.name().startsWith("GROUP_") || bit.name().startsWith("OTHERS_")) throw new SecurityException("REMOTE_SECRET_PERMISSIONS");
            } catch (UnsupportedOperationException nonPosix) { /* Test filesystems without POSIX modes. */ }
            if (file.length() > MAX_SECRET_CHARS) throw new IllegalStateException("REMOTE_SECRET_INVALID");
            value = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        }
        if (value == null || value.trim().isEmpty()) throw new IllegalStateException("REMOTE_SECRET_MISSING");
        value = value.trim();
        if (value.length() < MIN_SECRET_CHARS || value.length() > MAX_SECRET_CHARS) throw new IllegalStateException("REMOTE_SECRET_WEAK");
        return value.getBytes(StandardCharsets.UTF_8);
    }

    // ---------------------------------------------------------------- signatures

    static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder();
        for (byte b : bytes) out.append(String.format(Locale.ROOT, "%02x", b & 255));
        return out.toString();
    }

    static String signature(byte[] secret, String timestamp, String method, String path, byte[] body) throws Exception {
        String bodyHash = hex(MessageDigest.getInstance("SHA-256").digest(body));
        String canonical = "v1\n" + timestamp + "\n" + method.toUpperCase(Locale.ROOT) + "\n" + path + "\n" + bodyHash;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        return "v1=" + hex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
    }

    /** Constant-time check of signature and timestamp window. */
    static void verify(byte[] secret, String timestamp, String given, String method, String path, byte[] body, long nowMillis) throws Exception {
        if (timestamp == null || !timestamp.matches("[0-9]{1,12}")) throw new SecurityException("REMOTE_TIMESTAMP_INVALID");
        if (Math.abs(nowMillis / 1000 - Long.parseLong(timestamp)) > SKEW_SECONDS) throw new SecurityException("REMOTE_TIMESTAMP_SKEW");
        String expected = signature(secret, timestamp, method, path, body);
        byte[] a = expected.getBytes(StandardCharsets.UTF_8), b = (given == null ? "" : given).getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(a, b)) throw new SecurityException("REMOTE_SIGNATURE_INVALID");
    }

    // ---------------------------------------------------------------- state

    private interface Change<T> { T apply(JSONObject next) throws Exception; }

    private synchronized <T> T change(Change<T> operation) throws Exception {
        JSONObject next = new JSONObject(state.toString());
        T result = operation.apply(next);
        prune(next, clock.getAsLong());
        persistence.save(next);
        state = next;
        return result;
    }

    private static void prune(JSONObject next, long now) throws Exception {
        JSONObject seen = next.getJSONObject("seen");
        List<String> keys = new ArrayList<>();
        for (Iterator<String> it = seen.keys(); it.hasNext(); ) keys.add(it.next());
        for (String key : keys) if (now - seen.getLong(key) > SEEN_RETAIN_MS) seen.remove(key);
        if (seen.length() > MAX_SEEN) {
            keys.clear();
            for (Iterator<String> it = seen.keys(); it.hasNext(); ) keys.add(it.next());
            keys.sort(Comparator.comparingLong(key -> seen.optLong(key)));
            for (int i = 0; i < keys.size() - MAX_SEEN; i++) seen.remove(keys.get(i));
        }
        JSONObject dispatches = next.getJSONObject("dispatches");
        if (dispatches.length() <= MAX_DISPATCHES) return;
        List<JSONObject> closed = new ArrayList<>();
        for (Iterator<String> it = dispatches.keys(); it.hasNext(); ) {
            JSONObject d = dispatches.getJSONObject(it.next());
            if (TERMINAL.contains(d.optString("state"))) closed.add(d);
        }
        closed.sort(Comparator.comparingLong(d -> d.optLong("updatedAt")));
        for (int i = 0; i < closed.size() && dispatches.length() > MAX_DISPATCHES; i++) dispatches.remove(closed.get(i).getString("taskId"));
    }

    synchronized JSONObject snapshot() throws Exception { return new JSONObject(state.toString()); }

    // ---------------------------------------------------------------- operations

    /** `remote/nodes`: list configured nodes (secret readiness only), or validate a candidate entry. */
    JSONObject nodes(JSONObject input) throws Exception {
        WorkItemStore.only(input, Set.of("validate"), "op", "action");
        JSONObject cfg = config.load();
        if (input.has("validate")) {
            JSONObject candidate = input.optJSONObject("validate");
            try {
                JSONObject node = node(candidate, trustedHosts(cfg));
                return new JSONObject().put("valid", true).put("node", node);
            } catch (IllegalArgumentException | SecurityException invalid) {
                return new JSONObject().put("valid", false).put("error", invalid.getMessage());
            }
        }
        JSONArray errors = new JSONArray(), rows = new JSONArray();
        for (JSONObject node : nodes(cfg, errors).values()) {
            JSONObject row = new JSONObject(node.toString());
            try { secret(node); row.put("secretReady", true); }
            catch (IllegalStateException | SecurityException missing) { row.put("secretReady", false).put("secretError", missing.getMessage()); }
            if (isConnect(node) && connect != null) {
                JSONObject status = connect.status(node);
                status.remove("id");
                row.put("connect", status);
            }
            synchronized (this) {
                row.put("cursor", cursor(state, node.getString("id")));
                JSONObject poll = pollStatus.get(node.getString("id"));
                if (poll != null) row.put("poll", new JSONObject(poll.toString()));
            }
            rows.put(row);
        }
        return new JSONObject().put("configured", cfg != null).put("nodes", rows).put("errors", errors)
                .put("trustedHosts", new JSONArray(trustedHosts(cfg).stream().sorted().toList()));
    }

    /** `remote/tasks`: dispatched tasks and their last known state, newest first. */
    synchronized JSONObject tasks(JSONObject input) throws Exception {
        WorkItemStore.only(input, Set.of("nodeId", "limit"), "op", "action");
        String filter = input.optString("nodeId");
        int limit = Math.max(1, Math.min(200, input.optInt("limit", 50)));
        List<JSONObject> rows = new ArrayList<>();
        JSONObject dispatches = state.getJSONObject("dispatches");
        for (Iterator<String> it = dispatches.keys(); it.hasNext(); ) {
            JSONObject d = dispatches.getJSONObject(it.next());
            if (filter.isEmpty() || filter.equals(d.optString("nodeId"))) rows.add(new JSONObject(d.toString()));
        }
        rows.sort(Comparator.<JSONObject>comparingLong(d -> d.optLong("createdAt")).reversed());
        return new JSONObject().put("tasks", new JSONArray(rows.subList(0, Math.min(limit, rows.size()))));
    }

    /**
     * `remote/dispatch`: sign and send one task to a node. The node answers immediately (2xx = accepted)
     * and reports progress later through {@link #ingest}. With {@code workItemId} the task becomes that
     * item's {@code delegateRef}, which keeps the heartbeat quiet until the receipt arrives.
     */
    JSONObject dispatch(JSONObject input) throws Exception {
        WorkItemStore.only(input, Set.of("nodeId", "task", "input", "workItemId"), "op", "action");
        JSONObject node = requireNode(input.optString("nodeId"));
        String task = input.optString("task");
        boolean allowed = false;
        for (int i = 0; i < node.getJSONArray("tasks").length(); i++) allowed |= node.getJSONArray("tasks").getString(i).equals(task);
        if (!allowed) throw new SecurityException("REMOTE_TASK_NOT_ALLOWED");
        Object taskInput = input.has("input") ? input.get("input") : new JSONObject();
        if (!(taskInput instanceof JSONObject)) throw new IllegalArgumentException("REMOTE_INPUT_INVALID");
        taskInput = ProactiveEventBus.payload(taskInput);
        String workItem = input.optString("workItemId");
        if (!workItem.isEmpty() && (items == null || !items.open(workItem))) throw new IllegalArgumentException("WORKITEM_NOT_FOUND");
        byte[] secret = secret(node);
        byte[] nonce = new byte[12];
        random.nextBytes(nonce);
        long now = clock.getAsLong();
        String taskId = "rt_" + hex(nonce);
        String nodeId = node.getString("id");
        byte[] body = new JSONObject().put("eventId", taskId).put("taskId", taskId).put("node", nodeId).put("task", task)
                .put("input", taskInput).put("issuedAt", now).toString().getBytes(StandardCharsets.UTF_8);
        String timestamp = Long.toString(now / 1000);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put(HEADER_NODE, nodeId);
        headers.put(HEADER_TIMESTAMP, timestamp);
        headers.put(HEADER_EVENT, taskId);
        headers.put(HEADER_SIGNATURE, signature(secret, timestamp, "POST", DISPATCH_PATH, body));
        Response response = send(node, "POST", DISPATCH_PATH, headers, body);
        if (response.status() < 200 || response.status() > 299) throw new IllegalStateException("REMOTE_DISPATCH_REJECTED:" + response.status());
        String delegate = workItem.isEmpty() ? "" : "remote:" + nodeId + "/" + taskId;
        JSONObject record = change(next -> {
            JSONObject row = new JSONObject().put("taskId", taskId).put("nodeId", nodeId).put("task", task).put("state", "dispatched")
                    .put("workItemId", workItem).put("delegateRef", delegate).put("createdAt", now).put("updatedAt", now);
            next.getJSONObject("dispatches").put(taskId, row);
            return new JSONObject(row.toString());
        });
        if (!delegate.isEmpty()) items.update(new JSONObject().put("id", workItem).put("delegateRef", delegate)
                .put("note", "Dispatched " + task + " to " + nodeId + " as " + taskId + "."));
        return record;
    }

    /** The configured node with this ID (validated, never containing a secret); REMOTE_NODE_NOT_FOUND otherwise. */
    JSONObject configuredNode(String id) throws Exception { return requireNode(id); }

    /** Every valid configured node, in config order. */
    List<JSONObject> configuredNodes() throws Exception { return new ArrayList<>(nodes(config.load(), new JSONArray()).values()); }

    /** An optional top-level {@code delegateDefaultNode} in the node config: the machine delegated work goes to by default. */
    String delegateDefaultNode() throws Exception {
        JSONObject cfg = config.load();
        return cfg == null ? "" : cfg.optString("delegateDefaultNode");
    }

    /**
     * One synchronous task on a node: the same signed dispatch as {@link #dispatch}, but the node answers in
     * the response itself ({@code delegate.*}). The answer is signed by the node (method {@code RESPONSE}
     * over the dispatch path) and must name this request's ID and node, so a relay can neither forge nor
     * replay it. Nothing is recorded in {@code dispatches}: there is no receipt to wait for.
     */
    JSONObject call(String nodeId, String task, JSONObject taskInput) throws Exception {
        JSONObject node = requireNode(nodeId);
        boolean allowed = false;
        for (int i = 0; i < node.getJSONArray("tasks").length(); i++) allowed |= node.getJSONArray("tasks").getString(i).equals(task);
        if (!allowed) throw new SecurityException("REMOTE_TASK_NOT_ALLOWED");
        // Not the 8 KiB event-payload cap: a delegated prompt may be long. The node accepts 64 KiB bodies.
        JSONObject input = new JSONObject(taskInput == null ? "{}" : taskInput.toString());
        byte[] secret = secret(node);
        byte[] nonce = new byte[12];
        random.nextBytes(nonce);
        long now = clock.getAsLong();
        String requestId = "rt_" + hex(nonce), id = node.getString("id");
        byte[] body = new JSONObject().put("eventId", requestId).put("taskId", requestId).put("node", id).put("task", task)
                .put("input", input).put("issuedAt", now).toString().getBytes(StandardCharsets.UTF_8);
        if (body.length > MAX_CALL_BODY_BYTES) throw new IllegalArgumentException("REMOTE_INPUT_TOO_LARGE");
        String timestamp = Long.toString(now / 1000);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put(HEADER_NODE, id);
        headers.put(HEADER_TIMESTAMP, timestamp);
        headers.put(HEADER_EVENT, requestId);
        headers.put(HEADER_SIGNATURE, signature(secret, timestamp, "POST", DISPATCH_PATH, body));
        Response response = send(node, "POST", DISPATCH_PATH, headers, body);
        JSONObject answer;
        try { answer = new JSONObject(response.body()); }
        catch (Exception invalid) { throw new IllegalStateException("REMOTE_CALL_RESPONSE_INVALID:" + response.status()); }
        if (response.status() != 200) {
            String code = answer.optString("error", "HTTP_" + response.status());
            throw new IllegalStateException("REMOTE_CALL_REJECTED:" + (code.matches("[A-Z0-9_:]{1,64}") ? code : "HTTP_" + response.status()));
        }
        JSONObject envelope = answer.optJSONObject("result");
        if (envelope == null) throw new IllegalStateException("REMOTE_CALL_RESPONSE_INVALID:unsigned");
        String payload = envelope.optString("payload");
        verify(secret, envelope.optString("timestamp"), envelope.optString("signature"), RESPONSE_METHOD, DISPATCH_PATH,
                payload.getBytes(StandardCharsets.UTF_8), clock.getAsLong());
        JSONObject page;
        try { page = new JSONObject(payload); }
        catch (Exception invalid) { throw new IllegalStateException("REMOTE_CALL_RESPONSE_INVALID"); }
        if (!requestId.equals(page.optString("requestId")) || !id.equals(page.optString("node")) || !task.equals(page.optString("task")))
            throw new SecurityException("REMOTE_CALL_MISMATCH");
        JSONObject result = page.optJSONObject("result");
        if (result == null) throw new IllegalStateException("REMOTE_CALL_RESPONSE_INVALID");
        return result;
    }

    /**
     * `remote/ingest`: one signed request from a node, relayed verbatim ({@code body} is the exact signed
     * text). Verifies the node's signature and time window, drops a replayed {@code eventId}, applies a
     * receipt to its dispatch (closing the work item's delegate on a terminal state) and publishes the
     * event on `remote_bridge`. Nothing is committed when publishing fails, so the node may retry.
     */
    JSONObject ingest(JSONObject input, Publisher publisher) throws Exception {
        WorkItemStore.only(input, Set.of("nodeId", "timestamp", "signature", "body"), "op", "action");
        String nodeId = input.optString("nodeId");
        JSONObject node = requireNode(nodeId);
        String text = input.optString("body");
        if (text.isEmpty() || text.length() > MAX_BODY_CHARS) throw new IllegalArgumentException("REMOTE_BODY_INVALID");
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        long now = clock.getAsLong();
        verify(secret(node), input.optString("timestamp"), input.optString("signature"), "POST", INGEST_PATH, body, now);
        JSONObject event;
        try { event = new JSONObject(text); }
        catch (Exception invalid) { throw new IllegalArgumentException("REMOTE_BODY_INVALID"); }
        String eventId = event.optString("eventId");
        if (!eventId.matches("[A-Za-z0-9_.:-]{8,128}")) throw new IllegalArgumentException("REMOTE_EVENT_ID_INVALID");
        if (event.has("node") && !nodeId.equals(event.optString("node"))) throw new SecurityException("REMOTE_NODE_MISMATCH");
        String seenKey = nodeId + "\n" + eventId;
        synchronized (this) {
            JSONObject seen = state.getJSONObject("seen");
            if (seen.has(seenKey) && now - seen.getLong(seenKey) <= SEEN_RETAIN_MS)
                return new JSONObject().put("duplicate", true).put("eventId", eventId).put("deliveries", 0);
        }
        String kind = event.optString("kind", "event");
        JSONObject fields = new JSONObject().put("nodeId", nodeId).put("eventId", eventId).put("kind", kind).put("receivedAt", now)
                .put("summary", event.optString("summary"));
        String taskId = "", status = "";
        if (kind.equals("receipt")) {
            taskId = event.optString("taskId");
            status = event.optString("status");
            if (!RECEIPT_STATUSES.contains(status)) throw new IllegalArgumentException("REMOTE_RECEIPT_STATUS_INVALID");
            JSONObject dispatch;
            synchronized (this) { dispatch = state.getJSONObject("dispatches").optJSONObject(taskId); }
            if (dispatch == null || !nodeId.equals(dispatch.optString("nodeId"))) throw new IllegalArgumentException("REMOTE_TASK_UNKNOWN");
            fields.put("taskId", taskId).put("status", status).put("task", dispatch.optString("task"));
        } else if (kind.equals("event")) {
            String topic = event.optString("topic");
            if (!topic.matches("[a-z][a-z0-9_.-]{0,63}")) throw new IllegalArgumentException("REMOTE_TOPIC_INVALID");
            fields.put("topic", topic);
        } else throw new IllegalArgumentException("REMOTE_KIND_INVALID");
        if (event.has("data")) fields.put("data", event.get("data"));
        JSONObject published = publisher == null ? new JSONObject().put("deliveries", 0).put("skipped", true).put("reason", "no_publisher")
                : publisher.publish(ProactiveEventSources.REMOTE_BRIDGE, fields);
        JSONArray closed = new JSONArray();
        String receiptTask = taskId, receiptStatus = status;
        JSONObject dispatchAfter = change(next -> {
            next.getJSONObject("seen").put(seenKey, now);
            if (receiptTask.isEmpty()) return null;
            JSONObject d = next.getJSONObject("dispatches").getJSONObject(receiptTask);
            if (!TERMINAL.contains(d.optString("state"))) d.put("state", receiptStatus);
            d.put("updatedAt", now).put("lastEventId", eventId);
            String summary = ProactiveEventSources.clip(fields.optString("summary"), 200, false);
            if (!summary.isEmpty()) d.put("summary", summary);
            return new JSONObject(d.toString());
        });
        if (dispatchAfter != null && TERMINAL.contains(receiptStatus) && !dispatchAfter.optString("delegateRef").isEmpty() && items != null)
            closed = items.closeDelegate(dispatchAfter.getString("delegateRef"), receiptStatus, dispatchAfter.optString("summary"));
        JSONObject out = new JSONObject().put("accepted", true).put("eventId", eventId).put("kind", kind).put("event", published);
        if (dispatchAfter != null) out.put("task", dispatchAfter).put("closedWorkItems", closed);
        if (kind.equals("event")) for (EventHook listener : hooks) {
            try { listener.accepted(nodeId, new JSONObject(text)); }
            catch (RuntimeException ignored) { System.err.println("HaiPro remote event hook: " + ignored.getMessage()); }
        }
        return out;
    }

    /** `remote_bridge` producer fields -> bounded bus event. Match key is the node ID. */
    static ProactiveEventSources.Normalized normalize(JSONObject in) throws Exception {
        String nodeId = in.optString("nodeId"), eventId = in.optString("eventId"), kind = in.optString("kind");
        if (!nodeId.matches("[a-z0-9][a-z0-9_-]{0,31}") || !eventId.matches("[A-Za-z0-9_.:-]{8,128}") || !Set.of("receipt", "event").contains(kind))
            throw new IllegalArgumentException("EVENT_FIELD_INVALID");
        JSONObject payload = new JSONObject().put("origin", "remote").put("nodeId", nodeId).put("eventId", eventId).put("kind", kind)
                .put("receivedAt", in.optLong("receivedAt"));
        for (String field : new String[]{"taskId", "status", "task", "topic"}) {
            String value = ProactiveEventSources.clip(in.optString(field), 64, false);
            if (!value.isEmpty()) payload.put(field, value);
        }
        String summary = in.optString("summary");
        payload.put("summary", ProactiveEventSources.clip(summary, ProactiveEventSources.MAX_SUMMARY, true));
        if (summary.length() > ProactiveEventSources.MAX_SUMMARY) payload.put("summaryTruncated", true);
        if (in.has("data")) {
            Object data = in.get("data");
            String canonical = ProactiveEventContext.canonical(data);
            if (canonical.getBytes(StandardCharsets.UTF_8).length <= MAX_DATA_BYTES && (data instanceof JSONObject || data instanceof JSONArray)) {
                try { payload.put("data", ProactiveEventBus.payload(data)); }
                catch (IllegalArgumentException tooDeep) { payload.put("dataDropped", true); }
            } else payload.put("dataDropped", true);
        }
        return new ProactiveEventSources.Normalized(nodeId, "rb:" + nodeId + ":" + eventId, payload, null, null);
    }

    // ---------------------------------------------------------------- transports, Connect and event pull

    static boolean isConnect(JSONObject node) { return "connect".equals(node.optString("transport")); }

    /** One request to a node, direct or through the Connect relay; the caller has already signed it. */
    private Response send(JSONObject node, String method, String pathAndQuery, Map<String, String> headers, byte[] body) throws Exception {
        if (isConnect(node)) {
            if (connect == null) throw new IllegalStateException("CONNECT_UNAVAILABLE");
            return connect.send(node, method, pathAndQuery, headers, body);
        }
        try { return transport.send(method, URI.create(node.getString("url") + pathAndQuery), headers, body); }
        catch (IOException unreachable) { throw new IOException("REMOTE_NODE_UNREACHABLE"); }
    }

    private static long cursor(JSONObject from, String nodeId) {
        JSONObject cursors = from.optJSONObject("cursors");
        return cursors == null ? 0 : cursors.optLong(nodeId, 0);
    }

    private void saveCursor(String nodeId, long value) throws Exception {
        change(next -> {
            if (next.optJSONObject("cursors") == null) next.put("cursors", new JSONObject());
            next.getJSONObject("cursors").put(nodeId, value);
            return null;
        });
    }

    /**
     * `remote/connect/identity`: the device's Connect public key (created on first call), its registrations
     * and each Connect node's pairing state. With {@code register: <nodeId>} the key is registered with that
     * node's control plane first. Never returns the private key, the account token or a session token.
     */
    JSONObject connectIdentity(JSONObject input) throws Exception {
        WorkItemStore.only(input, Set.of("register", "deviceLabel"), "op", "action");
        if (connect == null) throw new IllegalStateException("CONNECT_UNAVAILABLE");
        JSONObject registered = null;
        Map<String, JSONObject> all = nodes(config.load(), new JSONArray());
        if (input.has("register")) {
            JSONObject node = all.get(input.optString("register"));
            if (node == null) throw new IllegalArgumentException("REMOTE_NODE_NOT_FOUND");
            if (!isConnect(node)) throw new IllegalArgumentException("REMOTE_NODE_NOT_CONNECT");
            registered = connect.register(node, input.optString("deviceLabel", "HaiPro OS phone"));
        }
        JSONObject out = connect.identity();
        JSONArray rows = new JSONArray();
        for (JSONObject node : all.values()) if (isConnect(node)) rows.put(connect.status(node));
        out.put("nodes", rows);
        if (registered != null) out.put("registered", registered);
        return out;
    }

    /**
     * `remote/events/poll`: pull the node's durable event queue after this phone's cursor. The request is
     * signed ({@code GET /v1/events?after=&limit=}); the node signs the whole answer (method {@code RESPONSE},
     * same path) so a relay cannot drop or reorder events or move the cursor, and signs each event as an
     * ingest request at serve time. Every event then goes through {@link #ingest} unchanged (signature, replay
     * guard, receipt -> delegate close, bus publish). A rejected event is reported and skipped so it cannot
     * block the queue; an unavailable bus stops the pull with the cursor on the last handled event.
     */
    JSONObject poll(JSONObject input, Publisher publisher) throws Exception {
        WorkItemStore.only(input, Set.of("nodeId", "limit", "reset"), "op", "action");
        JSONObject node = requireNode(input.optString("nodeId"));
        String nodeId = node.getString("id");
        Object rawLimit = input.has("limit") ? input.opt("limit") : MAX_POLL / 2;
        if (!(rawLimit instanceof Number n) || n.doubleValue() != n.intValue() || n.intValue() < 1 || n.intValue() > MAX_POLL)
            throw new IllegalArgumentException("REMOTE_POLL_LIMIT_INVALID");
        int limit = n.intValue();
        long after;
        synchronized (this) { after = input.optBoolean("reset") ? 0 : cursor(state, nodeId); }
        String path = EVENTS_PATH + "?after=" + after + "&limit=" + limit;
        byte[] secret = secret(node);
        long now = clock.getAsLong();
        String timestamp = Long.toString(now / 1000);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(HEADER_NODE, nodeId);
        headers.put(HEADER_TIMESTAMP, timestamp);
        headers.put(HEADER_SIGNATURE, signature(secret, timestamp, "GET", path, new byte[0]));
        Response response = send(node, "GET", path, headers, new byte[0]);
        if (response.status() != 200) throw new IllegalStateException("REMOTE_EVENTS_REJECTED:" + response.status());
        JSONObject envelope, page;
        try { envelope = new JSONObject(response.body()); }
        catch (Exception invalid) { throw new IllegalStateException("REMOTE_EVENTS_RESPONSE_INVALID"); }
        String payload = envelope.optString("payload");
        verify(secret, envelope.optString("timestamp"), envelope.optString("signature"), RESPONSE_METHOD, path,
                payload.getBytes(StandardCharsets.UTF_8), clock.getAsLong());
        try { page = new JSONObject(payload); }
        catch (Exception invalid) { throw new IllegalStateException("REMOTE_EVENTS_RESPONSE_INVALID"); }
        if (!nodeId.equals(page.optString("node", nodeId)) || page.optLong("after", -1) != after) throw new SecurityException("REMOTE_EVENTS_MISMATCH");
        JSONArray events = page.optJSONArray("events");
        if (events == null || events.length() > limit) throw new IllegalStateException("REMOTE_EVENTS_RESPONSE_INVALID");
        long head = page.optLong("head", -1), nextCursor = page.optLong("nextCursor", -1), last = after;
        for (int i = 0; i < events.length(); i++) {
            JSONObject event = events.optJSONObject(i);
            long seq = event == null ? -1 : event.optLong("seq", -1);
            if (seq <= last) throw new IllegalStateException("REMOTE_EVENTS_ORDER_INVALID");
            last = seq;
        }
        if (head >= 0 && head < after) throw new IllegalStateException("REMOTE_EVENTS_CURSOR_AHEAD");
        if (head < 0 || nextCursor < last || nextCursor > Math.max(head, after)) throw new IllegalStateException("REMOTE_EVENTS_RESPONSE_INVALID");
        int accepted = 0, duplicates = 0;
        JSONArray rejected = new JSONArray(), closed = new JSONArray();
        JSONObject stopped = null;
        long cursor = after;
        for (int i = 0; i < events.length(); i++) {
            JSONObject event = events.getJSONObject(i);
            long seq = event.getLong("seq");
            JSONObject request = new JSONObject().put("nodeId", nodeId).put("timestamp", event.optString("timestamp"))
                    .put("signature", event.optString("signature")).put("body", event.optString("body"));
            try {
                JSONObject result = ingest(request, publisher);
                if (result.optBoolean("duplicate")) duplicates++;
                else accepted++;
                JSONArray itemsClosed = result.optJSONArray("closedWorkItems");
                if (itemsClosed != null) for (int j = 0; j < itemsClosed.length(); j++) closed.put(itemsClosed.get(j));
            } catch (IllegalArgumentException | SecurityException invalid) {
                rejected.put(new JSONObject().put("seq", seq).put("error", String.valueOf(invalid.getMessage())));
            } catch (Exception unavailable) {
                stopped = new JSONObject().put("seq", seq).put("error", String.valueOf(unavailable.getMessage()));
                break;
            }
            cursor = seq;
            saveCursor(nodeId, cursor);
        }
        if (stopped == null && nextCursor > cursor) {
            cursor = nextCursor;
            saveCursor(nodeId, cursor);
        } else if (stopped == null && input.optBoolean("reset") && events.length() == 0) saveCursor(nodeId, cursor);
        JSONObject out = new JSONObject().put("nodeId", nodeId).put("after", after).put("cursor", cursor).put("head", head)
                .put("received", events.length()).put("accepted", accepted).put("duplicates", duplicates).put("rejected", rejected)
                .put("closedWorkItems", closed).put("hasMore", stopped == null && cursor < head);
        if (stopped != null) out.put("stopped", stopped);
        return out;
    }

    /**
     * Background pull for nodes with {@code pollSeconds}; called by the HaiPro poll timer. One failing node
     * is recorded in its status ({@code remote/nodes}) and does not stop the others.
     */
    void pollDue(Publisher publisher) throws Exception {
        long now = clock.getAsLong();
        for (JSONObject node : nodes(config.load(), new JSONArray()).values()) {
            int every = node.optInt("pollSeconds", 0);
            if (every <= 0) continue;
            String id = node.getString("id");
            synchronized (this) {
                JSONObject last = pollStatus.get(id);
                if (last != null && now - last.optLong("at") < every * 1000L) continue;
            }
            JSONObject status = new JSONObject().put("at", now);
            long started = clock.getAsLong();
            try {
                JSONObject result = poll(new JSONObject().put("nodeId", id), publisher);
                status.put("ok", true).put("accepted", result.getInt("accepted")).put("cursor", result.getLong("cursor"));
                if (result.has("stopped")) status.put("ok", false).put("error", result.getJSONObject("stopped").getString("error"));
            } catch (Exception failed) {
                status.put("ok", false).put("error", String.valueOf(failed.getMessage()));
            }
            // Round trip of this poll on the bridge's clock (what the Nodes screen shows as latency).
            status.put("latencyMs", Math.max(0, clock.getAsLong() - started));
            synchronized (this) { pollStatus.put(id, status); }
        }
    }

    // ---------------------------------------------------------------- production transport

    /** HttpURLConnection client: no redirects (a redirect could leave the trusted host), bounded response. */
    static final Transport HTTP = (method, url, headers, body) -> {
        HttpURLConnection connection = (HttpURLConnection) url.toURL().openConnection();
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            connection.setRequestMethod(method);
            for (Map.Entry<String, String> header : headers.entrySet()) connection.setRequestProperty(header.getKey(), header.getValue());
            if (!"GET".equals(method)) {
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(body.length);
                try (OutputStream out = connection.getOutputStream()) { out.write(body); }
            }
            int status = connection.getResponseCode();
            InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
            ByteArrayOutputStream collected = new ByteArrayOutputStream();
            if (stream != null) try (InputStream in = stream) {
                byte[] buffer = new byte[4096];
                for (int n; (n = in.read(buffer)) > 0; ) {
                    if (collected.size() + n > MAX_RESPONSE_BYTES) throw new IllegalStateException("REMOTE_RESPONSE_TOO_LARGE");
                    collected.write(buffer, 0, n);
                }
            }
            return new Response(status, new String(collected.toByteArray(), StandardCharsets.UTF_8));
        } finally {
            connection.disconnect();
        }
    };
}
