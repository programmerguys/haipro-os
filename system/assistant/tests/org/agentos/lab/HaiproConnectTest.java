package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro Phase 4: the Taku Connect transport (device key, DPoP ES256 proofs, session bootstrap, cache and
 * refresh), Connect node validation, relayed dispatch and the cursor-based {@code remote/events/poll}.
 * The fake relay below verifies every proof the way the desktop gate does (signature, htm, htu, iat, jti, ath).
 */
public final class HaiproConnectTest {
    private static int checks;
    static final String A = "aaaaaaaa-0000-4000-8000-000000000001";
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    static final String SECRET = HaiproRemoteBridgeTest.SECRET;
    static final String CONTROL = "https://connect.example.com";
    static final String TUNNEL = "https://mac--abc123.region.connect.example.com";
    /** Test-only account token stand-in (not a real credential format). */
    static final String ACCOUNT = "test-account." + "0".repeat(24);
    static final AtomicLong clock = new AtomicLong(1_800_000_000_000L);

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    static void rejects(String code, HaiproRemoteBridgeTest.Action action) throws Exception {
        try { action.run(); }
        catch (IllegalArgumentException | IllegalStateException | SecurityException | IOException expected) {
            check(expected.getMessage() != null && expected.getMessage().startsWith(code), "Expected " + code + " but got " + expected.getMessage());
            return;
        }
        throw new AssertionError("Expected rejection " + code);
    }

    // ---------------------------------------------------------------- JWT verification helpers

    static byte[] b64(String text) { return Base64.getUrlDecoder().decode(text); }

    static PublicKey keyFromJwk(JSONObject jwk) throws Exception {
        AlgorithmParameters parameters = AlgorithmParameters.getInstance("EC");
        parameters.init(new ECGenParameterSpec("secp256r1"));
        ECParameterSpec spec = parameters.getParameterSpec(ECParameterSpec.class);
        ECPoint point = new ECPoint(new BigInteger(1, b64(jwk.getString("x"))), new BigInteger(1, b64(jwk.getString("y"))));
        return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(point, spec));
    }

    static byte[] derInteger(byte[] fixed) {
        BigInteger value = new BigInteger(1, fixed);
        byte[] raw = value.toByteArray();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x02);
        out.write(raw.length);
        out.write(raw, 0, raw.length);
        return out.toByteArray();
    }

    static byte[] p1363ToDer(byte[] sig) {
        byte[] r = new byte[32], s = new byte[32];
        System.arraycopy(sig, 0, r, 0, 32);
        System.arraycopy(sig, 32, s, 0, 32);
        byte[] dr = derInteger(r), ds = derInteger(s);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x30);
        out.write(dr.length + ds.length);
        out.write(dr, 0, dr.length);
        out.write(ds, 0, ds.length);
        return out.toByteArray();
    }

    /** Verifies a DPoP proof like the gate; returns its claims. */
    static JSONObject verifyProof(String proof, String method, String url, String token, Set<String> jtis) throws Exception {
        String[] parts = proof.split("\\.");
        check(parts.length == 3, "Compact JWS");
        JSONObject header = new JSONObject(new String(b64(parts[0]), StandardCharsets.UTF_8));
        JSONObject claims = new JSONObject(new String(b64(parts[1]), StandardCharsets.UTF_8));
        byte[] signature = b64(parts[2]);
        check(header.getString("typ").equals("dpop+jwt") && header.getString("alg").equals("ES256"), "DPoP header typ/alg");
        JSONObject jwk = header.getJSONObject("jwk");
        check(!jwk.has("d") && jwk.getString("kty").equals("EC") && jwk.getString("crv").equals("P-256")
                && b64(jwk.getString("x")).length == 32 && b64(jwk.getString("y")).length == 32
                && !jwk.getString("x").contains("=") && !jwk.getString("y").contains("="), "Public JWK only, 32-byte coordinates, no padding");
        check(signature.length == 64, "ES256 signature is 64-byte R||S");
        Signature verifier = Signature.getInstance("SHA256withECDSA");
        verifier.initVerify(keyFromJwk(jwk));
        verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        if (!verifier.verify(p1363ToDer(signature))) throw new SecurityException("ERR_UNAUTHORIZED");
        check(claims.getString("htm").equals(method), "htm");
        check(claims.getString("htu").equals(ConnectRelayTransport.htu(url)), "htu");
        check(Math.abs(claims.getLong("iat") - clock.get() / 1000) <= 60, "iat within skew");
        if (!jtis.add(claims.getString("jti"))) throw new SecurityException("ERR_REPLAY_DETECTED");
        if (token == null) check(!claims.has("ath"), "No ath without a token");
        else check(claims.getString("ath").equals(Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)))), "ath binds the token");
        return claims;
    }

    // ---------------------------------------------------------------- fake Connect relay and node

    /** Control plane + relay + desktop gate + the loopback HaiPro bridge, in one fake. */
    static class FakeConnect implements RemoteNodeBridge.Transport {
        final Set<String> jtis = new HashSet<>();
        final List<String> calls = new ArrayList<>();
        String registeredJkt, clientKeyId = "ck_test_1", tunnel = TUNNEL, offlineCode;
        int bootstraps, exchanges, refreshes, tokenSerial;
        boolean refuseRefresh, expireNext;
        final Map<String, Long> tokens = new HashMap<>();
        // The node behind the gate.
        final List<JSONObject> queue = new ArrayList<>();
        Map<String, String> lastNodeHeaders;
        byte[] lastNodeBody;
        String lastNodePath, tamper;

        RemoteNodeBridge.Response json(int status, JSONObject body) { return new RemoteNodeBridge.Response(status, body.toString()); }

        public RemoteNodeBridge.Response send(String method, URI url, Map<String, String> headers, byte[] body) throws IOException {
            try { return handle(method, url, headers, body); }
            catch (IOException failure) { throw failure; }
            catch (Exception failure) { throw new AssertionError(failure); }
        }

        RemoteNodeBridge.Response handle(String method, URI url, Map<String, String> headers, byte[] body) throws Exception {
            String text = url.toString();
            calls.add(method + " " + url.getRawPath());
            if (text.startsWith(CONTROL)) {
                if (!("Bearer " + ACCOUNT).equals(headers.get("Authorization"))) return json(401, new JSONObject().put("error", "ERR_UNAUTHORIZED"));
                JSONObject request = new JSONObject(new String(body, StandardCharsets.UTF_8));
                if (url.getPath().equals("/connect/v1/client-keys")) {
                    check(request.getString("platform").equals("taku-os"), "Registration platform is taku-os");
                    JSONObject jwk = request.getJSONObject("publicKeyJwk");
                    check(!jwk.has("d"), "Registration sends the public key only");
                    registeredJkt = ConnectRelayTransport.thumbprint(jwk);
                    return json(200, new JSONObject().put("clientKey", new JSONObject().put("id", clientKeyId).put("dpopJkt", registeredJkt)));
                }
                if (url.getPath().equals("/connect/v1/machines/m-mac/session-bootstrap")) {
                    bootstraps++;
                    if (!clientKeyId.equals(request.optString("clientKeyId"))) return json(403, new JSONObject().put("error", "ERR_FORBIDDEN"));
                    if (offlineCode != null) return json(502, new JSONObject().put("error", new JSONObject().put("code", offlineCode)));
                    return json(200, new JSONObject().put("tunnelOrigin", tunnel).put("bootstrapCode", "bc-" + bootstraps)
                            .put("target", request.getString("target")).put("expiresIn", 60));
                }
                return json(404, new JSONObject().put("error", "NOT_FOUND"));
            }
            check(text.startsWith(TUNNEL), "Relayed requests use the control plane's tunnelOrigin: " + text);
            if (url.getPath().equals("/_taku/session/exchange")) {
                exchanges++;
                verifyProof(headers.get("DPoP"), "POST", text, null, jtis);
                check(new JSONObject(new String(body, StandardCharsets.UTF_8)).getString("bootstrapCode").startsWith("bc-"), "Exchange carries the bootstrap code");
                return json(200, issue());
            }
            String auth = headers.getOrDefault("Authorization", "");
            String token = auth.startsWith("DPoP ") ? auth.substring(5) : "";
            Long expires = tokens.get(token);
            if (expires == null || expires <= clock.get() || expireNext) {
                expireNext = false;
                return json(401, new JSONObject().put("error", "ERR_UNAUTHORIZED"));
            }
            verifyProof(headers.get("DPoP"), method, text, token, jtis);
            if (url.getPath().equals("/_taku/session/refresh")) {
                refreshes++;
                if (refuseRefresh) return json(401, new JSONObject().put("error", "ERR_UNAUTHORIZED"));
                tokens.remove(token);
                return json(200, issue());
            }
            // The gate strips both auth headers before the loopback bridge sees the request.
            Map<String, String> forwarded = new HashMap<>(headers);
            forwarded.remove("Authorization");
            forwarded.remove("DPoP");
            return node(method, url.getRawPath() + (url.getRawQuery() == null ? "" : "?" + url.getRawQuery()), forwarded, body);
        }

        JSONObject issue() {
            String token = "mst." + (++tokenSerial);
            tokens.put(token, clock.get() + 900_000);
            return new JSONObject().put("machineSessionToken", token).put("expiresIn", 900).put("target", "default");
        }

        /** The loopback HaiPro bridge: HMAC-checks requests, serves the signed event queue. */
        RemoteNodeBridge.Response node(String method, String path, Map<String, String> headers, byte[] body) throws Exception {
            lastNodeHeaders = headers;
            lastNodeBody = body;
            lastNodePath = path;
            byte[] secret = SECRET.getBytes(StandardCharsets.UTF_8);
            if (!path.equals("/v1/tasks/dispatch") && !path.startsWith("/v1/events?")) return json(404, new JSONObject().put("error", "NOT_FOUND"));
            try {
                RemoteNodeBridge.verify(secret, headers.get("X-HaiPro-Timestamp"), headers.get("X-HaiPro-Signature"), method, path, body, clock.get());
            } catch (SecurityException bad) {
                return json(401, new JSONObject().put("error", "SIGNATURE_INVALID"));
            }
            if (path.equals("/v1/tasks/dispatch")) return json(202, new JSONObject().put("accepted", true));
            if (path.startsWith("/v1/events?")) {
                String[] query = path.substring("/v1/events?".length()).split("&");
                long after = Long.parseLong(query[0].substring("after=".length()));
                int limit = Integer.parseInt(query[1].substring("limit=".length()));
                JSONArray events = new JSONArray();
                long head = queue.isEmpty() ? 0 : queue.get(queue.size() - 1).getLong("seq"), next = after;
                String ts = Long.toString(clock.get() / 1000);
                for (JSONObject row : queue) {
                    if (row.getLong("seq") <= after || events.length() >= limit) continue;
                    String eventBody = row.getJSONObject("event").toString();
                    events.put(new JSONObject().put("seq", row.getLong("seq")).put("timestamp", ts).put("body", eventBody)
                            .put("signature", RemoteNodeBridge.signature(secret, ts, "POST", "/v1/ingest", eventBody.getBytes(StandardCharsets.UTF_8))));
                    next = row.getLong("seq");
                }
                JSONObject page = new JSONObject().put("node", "mac").put("after", after).put("events", events).put("nextCursor", Math.max(next, after)).put("head", head);
                if ("cursor".equals(tamper)) page.put("nextCursor", head + 5);
                if ("ahead".equals(tamper)) page.put("head", 0).put("nextCursor", 0);
                String payload = page.toString();
                String signatureValue = RemoteNodeBridge.signature(secret, ts, "RESPONSE", path, payload.getBytes(StandardCharsets.UTF_8));
                if ("envelope".equals(tamper)) payload = payload + " ";
                return json(200, new JSONObject().put("payload", payload).put("timestamp", ts).put("signature", signatureValue));
            }
            return json(404, new JSONObject().put("error", "NOT_FOUND"));
        }

        void enqueue(JSONObject event) { queue.add(new JSONObject().put("seq", queue.size() + 1).put("event", event)); }
    }

    static JSONObject connectNode() {
        return new JSONObject().put("id", "mac").put("label", "Mac via Connect").put("transport", "connect").put("controlPlaneUrl", CONTROL)
                .put("machineId", "m-mac").put("tasks", new JSONArray().put("echo").put("template.run")).put("secretEnv", "HAIPRO_NODE_MAC_SECRET");
    }

    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("haipro-connect").toFile();
        try {
            primitives(root);
            nodeValidation();
            sessions(root);
            relayedDispatchAndPoll(root);
        } finally {
            HaiproWorkItemsTest.deleteTree(root);
        }
        System.out.println("HaiproConnectTest passed (" + checks + " checks)");
    }

    // ---------------------------------------------------------------- tests

    static void primitives(File root) throws Exception {
        File dir = new File(root, "keys");
        ConnectRelayTransport transport = new ConnectRelayTransport(dir, new FakeConnect(), clock::get);
        JSONObject identity = transport.identity();
        JSONObject jwk = identity.getJSONObject("publicKeyJwk");
        check(jwk.length() == 4 && jwk.getString("x").length() == 43 && jwk.getString("y").length() == 43, "P-256 public JWK with 43-char coordinates");
        File file = new File(dir, "identity.json");
        check(PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())).equals("rw-------"), "Device key file is 0600");
        check(PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.toPath())).equals("rwx------"), "Key directory is 0700");
        String stored = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)).getString("privateKey");
        check(!identity.toString().contains(stored) && !identity.toString().contains("privateKey") && !jwk.has("d"), "Identity never carries the private key");
        String canonical = "{\"crv\":\"P-256\",\"kty\":\"EC\",\"x\":\"" + jwk.getString("x") + "\",\"y\":\"" + jwk.getString("y") + "\"}";
        check(identity.getString("jkt").equals(Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)))), "RFC 7638 thumbprint");
        ConnectRelayTransport reloaded = new ConnectRelayTransport(dir, new FakeConnect(), clock::get);
        check(reloaded.identity().getString("jkt").equals(identity.getString("jkt")), "Key survives a broker restart");

        // htu normalization.
        check(ConnectRelayTransport.htu("HTTPS://Mac.Example.COM/v1/events?after=3#x").equals("https://mac.example.com/v1/events"), "htu strips query and fragment, lowercases");
        check(ConnectRelayTransport.htu("https://mac.example.com").equals("https://mac.example.com/"), "Empty path becomes /");
        check(ConnectRelayTransport.htu("https://mac.example.com:443/a%20b").equals("https://mac.example.com/a%20b"), "Default port dropped, escaped path kept");
        check(ConnectRelayTransport.htu("https://mac.example.com:8443/a").equals("https://mac.example.com:8443/a"), "Non-default port kept");

        // Proofs: many signatures (some r/s have leading zero bytes) all verify as 64-byte R||S.
        Set<String> jtis = new HashSet<>();
        for (int i = 0; i < 64; i++) verifyProof(transport.proof("POST", TUNNEL + "/_taku/session/exchange", null), "POST", TUNNEL + "/_taku/session/exchange", null, jtis);
        JSONObject claims = verifyProof(transport.proof("get", TUNNEL + "/v1/events?after=1&limit=5", "mst.x"), "GET", TUNNEL + "/v1/events", "mst.x", jtis);
        check(claims.getString("htu").equals(TUNNEL + "/v1/events"), "Proof htu has no query");
        check(jtis.size() == 65, "Every proof has a unique jti");
        String proof = transport.proof("POST", TUNNEL + "/x", "mst.x");
        String[] parts = proof.split("\\.");
        String forged = parts[0] + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(
                new JSONObject(new String(b64(parts[1]), StandardCharsets.UTF_8)).put("htm", "DELETE").toString().getBytes(StandardCharsets.UTF_8)) + "." + parts[2];
        rejects("ERR_UNAUTHORIZED", () -> verifyProof(forged, "DELETE", TUNNEL + "/x", "mst.x", new HashSet<>()));

        // DER -> P1363 edge cases: short r and s are left-padded.
        byte[] der = {0x30, 0x08, 0x02, 0x02, 0x00, (byte) 0x80, 0x02, 0x02, 0x01, 0x02};
        byte[] raw = ConnectRelayTransport.derToP1363(der);
        check(raw.length == 64 && raw[31] == (byte) 0x80 && raw[30] == 0 && raw[62] == 1 && raw[63] == 2, "DER integers become fixed 32-byte halves");
        rejects("ECDSA_SIGNATURE_INVALID", () -> ConnectRelayTransport.derToP1363(new byte[]{0x31, 0, 0, 0, 0, 0, 0, 0}));
        check(ConnectRelayTransport.fixed(BigInteger.ONE, 32).length == 32, "Fixed-width coordinate");
        rejects("EC_COORDINATE_TOO_LARGE", () -> ConnectRelayTransport.fixed(BigInteger.ONE.shiftLeft(256), 32));

        // Tunnel origins come from the control plane, https only.
        check(ConnectRelayTransport.tunnelOrigin("https://Mac--X.region.connect.example.com/").equals("https://mac--x.region.connect.example.com"), "Tunnel origin normalized");
        rejects("CONNECT_TUNNEL_ORIGIN_INVALID", () -> ConnectRelayTransport.tunnelOrigin("http://mac.connect.example.com"));
        rejects("CONNECT_TUNNEL_ORIGIN_INVALID", () -> ConnectRelayTransport.tunnelOrigin("https://mac.connect.example.com/other"));
        rejects("CONNECT_TUNNEL_ORIGIN_INVALID", () -> ConnectRelayTransport.tunnelOrigin("https://u@mac.connect.example.com"));
    }

    static void nodeValidation() throws Exception {
        Set<String> trusted = Set.of("connect.example.com");
        JSONObject node = RemoteNodeBridge.node(connectNode().put("accountTokenFile", "/data/x/token"), trusted);
        check(node.getString("transport").equals("connect") && node.getString("target").equals("default") && !node.has("url"), "Connect node normalized with default target");
        rejects("REMOTE_URL_SCHEME", () -> RemoteNodeBridge.node(connectNode().put("accountTokenFile", "/t").put("controlPlaneUrl", "ftp://connect.example.com"), trusted));
        rejects("REMOTE_URL_UNTRUSTED", () -> RemoteNodeBridge.node(connectNode().put("accountTokenFile", "/t").put("controlPlaneUrl", "http://connect.example.com"), trusted));
        rejects("REMOTE_URL_INVALID", () -> RemoteNodeBridge.node(connectNode().put("accountTokenFile", "/t").put("controlPlaneUrl", "https://connect.example.com/?k=v"), trusted));
        rejects("REMOTE_CONNECT_URL_FORBIDDEN", () -> RemoteNodeBridge.node(connectNode().put("accountTokenFile", "/t").put("url", "https://mac.example.net"), trusted));
        rejects("REMOTE_CONNECT_MACHINE_INVALID", () -> RemoteNodeBridge.node(connectNode().put("accountTokenFile", "/t").put("machineId", "../x"), trusted));
        rejects("REMOTE_CONNECT_TARGET_INVALID", () -> RemoteNodeBridge.node(connectNode().put("accountTokenFile", "/t").put("target", "Default"), trusted));
        rejects("REMOTE_CONNECT_TARGET_INVALID", () -> RemoteNodeBridge.node(connectNode().put("accountTokenFile", "/t").put("target", "a-very-long-target-name"), trusted));
        rejects("REMOTE_CONNECT_TOKEN_FILE_INVALID", () -> RemoteNodeBridge.node(connectNode(), trusted));
        rejects("REMOTE_CONNECT_TOKEN_FILE_INVALID", () -> RemoteNodeBridge.node(connectNode().put("accountTokenFile", "relative/token"), trusted));
        rejects("REMOTE_CONNECT_CLIENT_KEY_INVALID", () -> RemoteNodeBridge.node(connectNode().put("accountTokenFile", "/t").put("clientKeyId", "bad id"), trusted));
        for (String inline : new String[]{"accountToken", "machineSessionToken", "bootstrapCode", "privateKey", "token"})
            rejects("REMOTE_SECRET_INLINE_FORBIDDEN", () -> RemoteNodeBridge.node(connectNode().put("accountTokenFile", "/t").put(inline, "x"), trusted));
        rejects("REMOTE_TRANSPORT_INVALID", () -> RemoteNodeBridge.node(connectNode().put("accountTokenFile", "/t").put("transport", "vpn"), trusted));
        rejects("REMOTE_NODE_FIELD_INVALID", () -> RemoteNodeBridge.node(new JSONObject().put("id", "d").put("url", "https://d.example.org")
                .put("tasks", new JSONArray().put("echo")).put("secretEnv", "ABC_SECRET").put("machineId", "m"), trusted));
        check(RemoteNodeBridge.node(connectNode().put("accountTokenFile", "/t").put("pollSeconds", 60), trusted).getInt("pollSeconds") == 60, "pollSeconds accepted");
        rejects("REMOTE_POLL_SECONDS_INVALID", () -> RemoteNodeBridge.node(connectNode().put("accountTokenFile", "/t").put("pollSeconds", 5), trusted));
        rejects("REMOTE_POLL_SECONDS_INVALID", () -> RemoteNodeBridge.node(connectNode().put("accountTokenFile", "/t").put("pollSeconds", "60"), trusted));
    }

    static File tokenFile(File root) throws Exception {
        File file = new File(root, "account.token");
        Files.write(file.toPath(), (ACCOUNT + "\n").getBytes(StandardCharsets.UTF_8));
        Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-------"));
        return file;
    }

    static void sessions(File root) throws Exception {
        File token = tokenFile(root);
        JSONObject node = RemoteNodeBridge.node(connectNode().put("accountTokenFile", token.getPath()), Set.of());
        FakeConnect relay = new FakeConnect();
        ConnectRelayTransport transport = new ConnectRelayTransport(new File(root, "sessions"), relay, clock::get);
        Map<String, String> none = Map.of();

        rejects("CONNECT_CLIENT_KEY_UNREGISTERED", () -> transport.send(node, "GET", "/health", none, new byte[0]));
        Files.setPosixFilePermissions(token.toPath(), PosixFilePermissions.fromString("rw-r--r--"));
        rejects("CONNECT_ACCOUNT_TOKEN_PERMISSIONS", () -> transport.register(node, "phone"));
        Files.setPosixFilePermissions(token.toPath(), PosixFilePermissions.fromString("rw-------"));
        JSONObject registered = transport.register(node, "phone");
        check(registered.getString("clientKeyId").equals("ck_test_1") && relay.registeredJkt.equals(transport.identity().getString("jkt")), "Key registered, jkt matches");
        check(transport.identity().getJSONObject("registrations").getJSONObject(CONTROL).getString("clientKeyId").equals("ck_test_1"), "Registration persisted per control plane");
        relay.clientKeyId = "ck_test_2";
        relay.registeredJkt = null;
        FakeConnect liar = new FakeConnect() {
            @Override RemoteNodeBridge.Response handle(String method, URI url, Map<String, String> headers, byte[] body) throws Exception {
                return json(200, new JSONObject().put("clientKey", new JSONObject().put("id", "ck_x").put("dpopJkt", "not-our-key")));
            }
        };
        rejects("CONNECT_JKT_MISMATCH", () -> new ConnectRelayTransport(new File(root, "sessions"), liar, clock::get).register(node, "phone"));
        relay.clientKeyId = "ck_test_1";

        // First request bootstraps (control plane -> exchange), then the session is reused.
        check(transport.send(node, "GET", "/health", none, new byte[0]).status() == 404, "Relayed request reaches the node");
        check(relay.bootstraps == 1 && relay.exchanges == 1, "One bootstrap and exchange");
        transport.send(node, "GET", "/health", none, new byte[0]);
        check(relay.bootstraps == 1 && relay.exchanges == 1 && relay.refreshes == 0, "Cached session reused");
        JSONObject status = transport.status(node);
        check(status.getJSONObject("session").getBoolean("active") && status.getBoolean("registered") && status.getBoolean("accountTokenReady")
                && !status.toString().contains("mst.") && !status.toString().contains(ACCOUNT), "Status shows the session, never tokens");

        // Within 120 s of expiry: refresh (with ath) instead of a new bootstrap.
        clock.addAndGet(900_000 - 100_000);
        transport.send(node, "GET", "/health", none, new byte[0]);
        check(relay.refreshes == 1 && relay.bootstraps == 1, "Session refreshed inside the margin");
        // A refused refresh falls back to a fresh bootstrap.
        clock.addAndGet(900_000 - 100_000);
        relay.refuseRefresh = true;
        transport.send(node, "GET", "/health", none, new byte[0]);
        check(relay.refreshes == 2 && relay.bootstraps == 2, "Refused refresh falls back to bootstrap");
        relay.refuseRefresh = false;
        // Fully expired: no refresh attempt, straight to bootstrap.
        clock.addAndGet(1_000_000);
        transport.send(node, "GET", "/health", none, new byte[0]);
        check(relay.refreshes == 2 && relay.bootstraps == 3, "Expired session bootstraps again");
        // A 401 from the gate (revoked token) retries once with a fresh session.
        relay.expireNext = true;
        transport.send(node, "GET", "/health", none, new byte[0]);
        check(relay.bootstraps == 4, "401 retried once with a new session");
        // Machine offline at bootstrap is a typed failure.
        transport.forget(node);
        relay.offlineCode = "MACHINE_OFFLINE";
        rejects("CONNECT_BOOTSTRAP_FAILED:502:MACHINE_OFFLINE", () -> transport.send(node, "GET", "/health", none, new byte[0]));
        relay.offlineCode = null;
        // The relay origin must be https.
        relay.tunnel = "http://insecure.example.com";
        rejects("CONNECT_TUNNEL_ORIGIN_INVALID", () -> transport.send(node, "GET", "/health", none, new byte[0]));
        relay.tunnel = TUNNEL;
        rejects("CONNECT_PATH_INVALID", () -> transport.send(node, "POST", "/_taku/session/refresh", none, new byte[0]));
        rejects("CONNECT_PATH_INVALID", () -> transport.send(node, "GET", "//evil.example.com/x", none, new byte[0]));
        Files.delete(token.toPath());
        transport.forget(node);
        rejects("CONNECT_ACCOUNT_TOKEN_MISSING", () -> transport.send(node, "GET", "/health", none, new byte[0]));
    }

    static void relayedDispatchAndPoll(File root) throws Exception {
        File token = tokenFile(root);
        File cfg = new File(root, "remote-nodes.json");
        Files.write(cfg.toPath(), new JSONObject().put("schema", RemoteNodeBridge.CONFIG_SCHEMA)
                .put("nodes", new JSONArray().put(connectNode().put("accountTokenFile", token.getPath()).put("pollSeconds", 60)))
                .toString().getBytes(StandardCharsets.UTF_8));
        Files.setPosixFilePermissions(cfg.toPath(), PosixFilePermissions.fromString("rw-------"));
        Map<String, String> env = Map.of("HAIPRO_NODE_MAC_SECRET", SECRET);
        FakeConnect relay = new FakeConnect();
        ConnectRelayTransport connect = new ConnectRelayTransport(new File(root, "connect"), relay, clock::get);
        HaiproRemoteBridgeTest.Memory remoteState = new HaiproRemoteBridgeTest.Memory();
        WorkItemStore items = new WorkItemStore(new HaiproWorkItemsTest.Memory(), clock::get);
        ProactiveEventBus bus = new ProactiveEventBus(new HaiproWorkItemsTest.Memory(), clock::get, ZONE);
        boolean[] busDown = {false};
        RemoteNodeBridge.Publisher publisher = (source, fields) -> {
            if (busDown[0]) throw new IllegalStateException("EVENT_BUS_UNAVAILABLE");
            return ProactiveEventSources.publish(bus, ProactiveEventSources.BROKER, source, fields, clock.get());
        };
        RemoteNodeBridge bridge = new RemoteNodeBridge(RemoteNodeBridge.file(cfg), env::get, remoteState, new HaiproRemoteBridgeTest.FakeNode(), clock::get, items, connect);
        HaiproControl control = new HaiproControl(items, new HeartbeatEvaluator(items, ZONE), bridge, publisher);
        bus.setBinding(ProactiveEventBus.Caller.user(), new JSONObject().put("threadId", A).put("source", "remote_bridge").put("matchKey", "mac"));

        // Identity RPC: create, then register through the node's control plane.
        JSONObject identity = control.control(new JSONObject().put("action", "remote/connect/identity"));
        check(identity.has("publicKeyJwk") && identity.getJSONArray("nodes").getJSONObject(0).getBoolean("registered") == false, "Identity before registration");
        rejects("REMOTE_NODE_NOT_FOUND", () -> control.control(new JSONObject().put("action", "remote/connect/identity").put("register", "ghost")));
        rejects("UNSUPPORTED_PARAMETER", () -> control.control(new JSONObject().put("action", "remote/connect/identity").put("privateKey", true)));
        JSONObject paired = control.control(new JSONObject().put("action", "remote/connect/identity").put("register", "mac").put("deviceLabel", "Pixel"));
        check(paired.getJSONObject("registered").getString("clientKeyId").equals("ck_test_1") && paired.getJSONArray("nodes").getJSONObject(0).getBoolean("registered"), "Registered through the RPC");
        String stored = new String(Files.readAllBytes(new File(root, "connect/identity.json").toPath()), StandardCharsets.UTF_8);
        check(!paired.toString().contains(new JSONObject(stored).getString("privateKey")) && !paired.toString().contains(ACCOUNT), "Identity RPC leaks no secret");
        JSONObject listed = control.control(new JSONObject().put("action", "remote/nodes"));
        check(listed.getJSONArray("nodes").getJSONObject(0).getJSONObject("connect").getBoolean("registered") && !listed.toString().contains(ACCOUNT), "remote/nodes shows Connect pairing");

        // Dispatch through Connect: HMAC end to end, auth headers stripped by the gate.
        String item = items.add(new JSONObject().put("title", "Run the test suite").put("nextStep", "Ask the Mac")).getString("id");
        JSONObject dispatched = control.control(new JSONObject().put("action", "remote/dispatch").put("nodeId", "mac").put("task", "template.run")
                .put("input", new JSONObject().put("template", "repo-test")).put("workItemId", item));
        String taskId = dispatched.getString("taskId");
        check(relay.lastNodePath.equals("/v1/tasks/dispatch") && !relay.lastNodeHeaders.containsKey("DPoP") && relay.lastNodeHeaders.get("X-HaiPro-Node").equals("mac"), "Dispatch relayed to the loopback bridge");
        check(items.get(item).getString("delegateRef").equals("remote:mac/" + taskId), "Relayed dispatch sets the delegate");

        // Poll: receipt + connector event arrive, delegate closes, cursor persists.
        relay.enqueue(new JSONObject().put("eventId", "rcpt-" + taskId + "-completed").put("kind", "receipt").put("node", "mac").put("taskId", taskId)
                .put("status", "completed").put("summary", "42 tests passed"));
        relay.enqueue(new JSONObject().put("eventId", "evt-github-0001").put("kind", "event").put("node", "mac").put("topic", "github.pr")
                .put("summary", "PR review requested").put("data", new JSONObject().put("number", 5)));
        JSONObject polled = control.control(new JSONObject().put("action", "remote/events/poll").put("nodeId", "mac"));
        check(polled.getInt("accepted") == 2 && polled.getLong("cursor") == 2 && !polled.getBoolean("hasMore"), "Two events pulled, cursor at 2");
        check(polled.getJSONArray("closedWorkItems").getString(0).equals(item) && items.get(item).getString("delegateRef").isEmpty(), "Pulled receipt clears the delegate");
        check(relay.lastNodePath.equals("/v1/events?after=0&limit=50"), "Signed GET carries the cursor");
        check(bus.log(5, true).length() == 2 && bus.log(1, true).getJSONObject(0).getJSONObject("payload").getString("topic").equals("github.pr"), "Events reach the bus");
        check(remoteState.saved.getJSONObject("cursors").getLong("mac") == 2, "Cursor persisted");
        JSONObject again = control.control(new JSONObject().put("action", "remote/events/poll").put("nodeId", "mac").put("limit", 10));
        check(again.getInt("received") == 0 && again.getLong("cursor") == 2 && relay.lastNodePath.equals("/v1/events?after=2&limit=10"), "Next poll starts after the cursor");
        RemoteNodeBridge restarted = new RemoteNodeBridge(RemoteNodeBridge.file(cfg), env::get, remoteState, new HaiproRemoteBridgeTest.FakeNode(), clock::get, items, connect);
        check(restarted.poll(new JSONObject().put("nodeId", "mac"), publisher).getLong("after") == 2, "Cursor survives a restart");

        // Integrity: a relay cannot alter the page or move the cursor.
        relay.enqueue(new JSONObject().put("eventId", "evt-github-0002").put("kind", "event").put("topic", "github.pr").put("summary", "merged"));
        relay.tamper = "envelope";
        rejects("REMOTE_SIGNATURE_INVALID", () -> control.control(new JSONObject().put("action", "remote/events/poll").put("nodeId", "mac")));
        relay.tamper = "cursor";
        rejects("REMOTE_EVENTS_RESPONSE_INVALID", () -> control.control(new JSONObject().put("action", "remote/events/poll").put("nodeId", "mac")));
        relay.tamper = "ahead";
        rejects("REMOTE_EVENTS_CURSOR_AHEAD", () -> control.control(new JSONObject().put("action", "remote/events/poll").put("nodeId", "mac")));
        relay.tamper = null;
        check(remoteState.saved.getJSONObject("cursors").getLong("mac") == 2, "Refused pages move nothing");
        rejects("REMOTE_POLL_LIMIT_INVALID", () -> control.control(new JSONObject().put("action", "remote/events/poll").put("nodeId", "mac").put("limit", 500)));

        // A bus outage stops the pull and keeps the event for next time; a bad event is skipped, not a poison pill.
        busDown[0] = true;
        JSONObject stopped = control.control(new JSONObject().put("action", "remote/events/poll").put("nodeId", "mac"));
        check(stopped.has("stopped") && stopped.getLong("cursor") == 2 && stopped.getInt("accepted") == 0, "Bus outage keeps the cursor");
        busDown[0] = false;
        relay.enqueue(new JSONObject().put("eventId", "evt-bad-00001").put("kind", "event").put("topic", "Bad Topic"));
        relay.enqueue(new JSONObject().put("eventId", "evt-mail-00001").put("kind", "event").put("topic", "mail.vip").put("summary", "invoice"));
        JSONObject mixed = control.control(new JSONObject().put("action", "remote/events/poll").put("nodeId", "mac"));
        check(mixed.getInt("accepted") == 2 && mixed.getJSONArray("rejected").getJSONObject(0).getString("error").equals("REMOTE_TOPIC_INVALID")
                && mixed.getLong("cursor") == 5, "Invalid event skipped, valid ones delivered");
        // Paging: limit 1 leaves hasMore.
        relay.enqueue(new JSONObject().put("eventId", "evt-mail-00002").put("kind", "event").put("topic", "mail.vip"));
        relay.enqueue(new JSONObject().put("eventId", "evt-mail-00003").put("kind", "event").put("topic", "mail.vip"));
        JSONObject page = control.control(new JSONObject().put("action", "remote/events/poll").put("nodeId", "mac").put("limit", 1));
        check(page.getLong("cursor") == 6 && page.getBoolean("hasMore"), "Paged pull reports hasMore");
        // Background poll respects pollSeconds.
        bridge.pollDue(publisher);
        JSONObject row = control.control(new JSONObject().put("action", "remote/nodes")).getJSONArray("nodes").getJSONObject(0);
        check(row.getLong("cursor") == 7 && row.getJSONObject("poll").getBoolean("ok"), "Background poll drains the queue");
        check(row.getJSONObject("poll").has("latencyMs") && row.getJSONObject("poll").getLong("latencyMs") >= 0, "Background poll records its round trip");
        relay.enqueue(new JSONObject().put("eventId", "evt-mail-00004").put("kind", "event").put("topic", "mail.vip"));
        bridge.pollDue(publisher);
        check(remoteState.saved.getJSONObject("cursors").getLong("mac") == 7, "Not due again before pollSeconds");
        clock.addAndGet(61_000);
        bridge.pollDue(publisher);
        check(remoteState.saved.getJSONObject("cursors").getLong("mac") == 8, "Due again after pollSeconds");
        // Node wiped its queue: the phone notices and reset starts over.
        relay.queue.clear();
        rejects("REMOTE_EVENTS_CURSOR_AHEAD", () -> control.control(new JSONObject().put("action", "remote/events/poll").put("nodeId", "mac")));
        check(control.control(new JSONObject().put("action", "remote/events/poll").put("nodeId", "mac").put("reset", true)).getLong("cursor") == 0, "reset restarts the cursor");

        // A Connect node without the transport is refused, not silently sent elsewhere.
        RemoteNodeBridge noConnect = new RemoteNodeBridge(RemoteNodeBridge.file(cfg), env::get, new HaiproRemoteBridgeTest.Memory(), new HaiproRemoteBridgeTest.FakeNode(), clock::get, items);
        rejects("CONNECT_UNAVAILABLE", () -> noConnect.poll(new JSONObject().put("nodeId", "mac"), publisher));
        rejects("CONNECT_UNAVAILABLE", () -> noConnect.connectIdentity(new JSONObject()));

        // Cross-language vector with flavors/haipro/tests/test_node_bridge.py for the signed poll answer.
        check(RemoteNodeBridge.signature(SECRET.getBytes(StandardCharsets.UTF_8), "1700000000", "RESPONSE", "/v1/events?after=0&limit=50",
                "{\"events\":[]}".getBytes(StandardCharsets.UTF_8)).equals("v1=129a6e355350f4f319007688b91ed654e61ff6df6710e5ddee607c65b374925a"), "RESPONSE signature vector");
    }
}
