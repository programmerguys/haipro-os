package org.agentos.lab;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Four-way acceptance driver: the phone's real broker code (HaiproControl -> RemoteNodeBridge ->
 * ConnectRelayTransport over RemoteNodeBridge.HTTP) talks to a real haipro-connect-server, which relays
 * through a real haipro-connect daemon to a real haipro-node-bridge.py on 127.0.0.1.
 *
 * <p>Nothing here fakes the protocol: the only test-specific piece is trusting the server's development
 * certificate, the same thing a self-hosted owner does with their own CA.
 *
 * <p>Args: workDir controlPlaneUrl machineId caPem accountTokenFile nodeSecretFile
 */
public final class ConnectFourWayE2E {
    static final ZoneId ZONE = ZoneId.of("UTC");

    static final class Memory implements ProactiveEventBus.Persistence {
        JSONObject saved;
        public JSONObject load() { return saved == null ? null : new JSONObject(saved.toString()); }
        public void save(JSONObject state) { saved = new JSONObject(state.toString()); }
    }

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        System.err.println("  ok  " + what);
    }

    static void trust(File pem) throws Exception {
        X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(Files.readAllBytes(pem.toPath())));
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        store.setCertificateEntry("haipro-connect-dev", cert);
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(store);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, factory.getTrustManagers(), null);
        HttpsURLConnection.setDefaultSSLSocketFactory(context.getSocketFactory());
    }

    public static void main(String[] args) throws Exception {
        File work = new File(args[0]);
        String controlPlane = args[1], machineId = args[2];
        File ca = new File(args[3]), accountToken = new File(args[4]), secret = new File(args[5]);
        trust(ca);

        JSONObject rawNode = new JSONObject().put("id", "mac").put("label", "Mac mini (self-hosted Connect)")
                .put("transport", "connect").put("controlPlaneUrl", controlPlane).put("machineId", machineId).put("target", "haipro")
                .put("accountTokenFile", accountToken.getAbsolutePath()).put("secretFile", secret.getAbsolutePath())
                .put("tasks", new JSONArray().put("echo").put("system.status"));
        File cfg = new File(work, "remote-nodes.json");
        Files.write(cfg.toPath(), new JSONObject().put("schema", RemoteNodeBridge.CONFIG_SCHEMA).put("nodes", new JSONArray().put(rawNode))
                .toString().getBytes(StandardCharsets.UTF_8));
        Files.setPosixFilePermissions(cfg.toPath(), PosixFilePermissions.fromString("rw-------"));

        ConnectRelayTransport connect = new ConnectRelayTransport(new File(work, "connect"), RemoteNodeBridge.HTTP, System::currentTimeMillis);
        WorkItemStore items = new WorkItemStore(new Memory(), System::currentTimeMillis);
        ProactiveEventBus bus = new ProactiveEventBus(new Memory(), System::currentTimeMillis, ZONE);
        List<JSONObject> published = new ArrayList<>();
        RemoteNodeBridge.Publisher publisher = (source, fields) -> {
            published.add(new JSONObject(fields.toString()).put("_source", source));
            return ProactiveEventSources.publish(bus, ProactiveEventSources.BROKER, source, fields, System.currentTimeMillis());
        };
        RemoteNodeBridge bridge = new RemoteNodeBridge(RemoteNodeBridge.file(cfg), System::getenv, new Memory(), RemoteNodeBridge.HTTP,
                System::currentTimeMillis, items, connect);
        HaiproControl control = new HaiproControl(items, new HeartbeatEvaluator(items, ZONE), bridge, publisher);
        JSONObject summary = new JSONObject();

        System.err.println("[java] 1. remote/connect/identity register (POST /connect/v1/client-keys)");
        JSONObject paired = control.control(new JSONObject().put("action", "remote/connect/identity").put("register", "mac").put("deviceLabel", "HaiPro four-way e2e"));
        String clientKeyId = paired.getJSONObject("registered").getString("clientKeyId");
        check(clientKeyId.startsWith("ck_") && paired.getJSONObject("registered").getString("jkt").equals(paired.getString("jkt")), "client key registered, jkt matches");
        check(paired.getJSONArray("nodes").getJSONObject(0).getBoolean("registered"), "node shows registered");
        summary.put("clientKeyId", clientKeyId).put("jkt", paired.getString("jkt"));

        System.err.println("[java] 2. relayed GET /health (session-bootstrap -> exchange -> DPoP relayed call)");
        JSONObject node = RemoteNodeBridge.node(rawNode, java.util.Set.of());
        RemoteNodeBridge.Response health = connect.send(node, "GET", "/health", Map.of(), new byte[0]);
        JSONObject healthBody = new JSONObject(health.body());
        check(health.status() == 200 && healthBody.toString().contains("echo"), "bridge /health answered through the tunnel: " + health.body());
        JSONObject session = connect.status(node).getJSONObject("session");
        check(session.getBoolean("active") && session.getString("tunnelOrigin").equals(controlPlane), "machine session active on " + session.optString("tunnelOrigin"));
        summary.put("health", healthBody);

        System.err.println("[java] 3. remote/dispatch echo (HMAC-signed POST /v1/tasks/dispatch through the relay)");
        String text = "hello from the phone broker via self-hosted haipro-connect";
        String item = items.add(new JSONObject().put("title", "Four-way Connect check").put("nextStep", "Ask the Mac to echo")).getString("id");
        JSONObject dispatched = control.control(new JSONObject().put("action", "remote/dispatch").put("nodeId", "mac").put("task", "echo")
                .put("input", new JSONObject().put("text", text)).put("workItemId", item));
        String taskId = dispatched.getString("taskId");
        check(dispatched.getString("state").equals("dispatched") && items.get(item).getString("delegateRef").equals("remote:mac/" + taskId), "echo dispatched as " + taskId);

        System.err.println("[java] 4. remote/events/poll (signed GET /v1/events, signed RESPONSE envelope)");
        int accepted = 0;
        JSONArray closed = new JSONArray();
        long deadline = System.currentTimeMillis() + 20_000;
        JSONObject polled = null;
        while (System.currentTimeMillis() < deadline) {
            polled = control.control(new JSONObject().put("action", "remote/events/poll").put("nodeId", "mac"));
            accepted += polled.getInt("accepted");
            for (int i = 0; i < polled.getJSONArray("closedWorkItems").length(); i++) closed.put(polled.getJSONArray("closedWorkItems").get(i));
            if (closed.length() > 0) break;
            Thread.sleep(300);
        }
        check(polled != null && polled.optJSONArray("rejected").length() == 0, "no event rejected (signatures verified end to end)");
        check(closed.length() == 1 && closed.getString(0).equals(item), "echo receipt closed the work item");
        check(items.get(item).getString("delegateRef").isEmpty(), "delegate cleared");
        boolean sawEcho = false, sawConnector = false;
        for (JSONObject event : published) {
            String flat = event.toString();
            sawEcho |= flat.contains(taskId) && flat.contains(text);
            sawConnector |= flat.contains("github.pr") && flat.contains("four-way connector event");
        }
        check(sawEcho, "echo receipt carries the dispatched text");
        check(sawConnector, "connector event emitted on the Mac arrived through /v1/events");
        long cursor = polled.getLong("cursor");
        JSONObject again = control.control(new JSONObject().put("action", "remote/events/poll").put("nodeId", "mac"));
        check(again.getInt("received") == 0 && again.getLong("cursor") == cursor, "cursor persisted, nothing pulled twice");
        summary.put("taskId", taskId).put("accepted", accepted).put("cursor", cursor).put("published", published.size());

        System.err.println("[java] 5. relayed-path guard");
        try {
            connect.send(node, "GET", "/_taku/session/refresh", Map.of(), new byte[0]);
            throw new AssertionError("reserved path accepted");
        } catch (IllegalArgumentException expected) {
            check("CONNECT_PATH_INVALID".equals(expected.getMessage()), "/_taku/* refused on the phone side");
        }
        summary.put("ok", true);
        System.out.println(summary.toString());
    }
}
