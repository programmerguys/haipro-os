package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import org.json.JSONObject;

/**
 * Taku Connect client for HaiPro remote nodes: reaches a node's loopback bridge through the owner's
 * Connect relay instead of a reachable URL, so a Mac behind NAT needs no port forwarding or VPN.
 *
 * <p>Flow (the public Connect client contract):
 * <ol>
 *   <li>The phone owns one EC P-256 device key. Its public JWK is registered once per control plane with
 *       {@code POST /connect/v1/client-keys}; the control plane answers a {@code clientKeyId}.</li>
 *   <li>{@code POST /connect/v1/machines/<machineId>/session-bootstrap} ({@code clientKeyId}, {@code target})
 *       with the owner's account bearer token returns the relay's {@code tunnelOrigin} and a one-time
 *       {@code bootstrapCode}.</li>
 *   <li>{@code POST <tunnelOrigin>/_taku/session/exchange} with a DPoP proof turns the code into a
 *       machine session token (normally 900 s), refreshed through {@code /_taku/session/refresh} once 120 s
 *       or less remain.</li>
 *   <li>Every relayed request carries {@code Authorization: DPoP <token>} and a fresh proof bound to the
 *       method, URL and token ({@code ath}). The desktop gate strips both before forwarding to the bridge on
 *       {@code 127.0.0.1}, so the HaiPro HMAC headers stay an end-to-end check the relay cannot forge.</li>
 * </ol>
 *
 * <p>Secrets: the private key lives only in {@code <dir>/identity.json} (mode 0600 in a 0700 directory) and
 * no method returns it. The broker runs as root outside any app process, so AndroidKeyStore is not
 * available to it; file permissions are the boundary, as for every other HaiPro secret. The account token is
 * read from the node's owner-only {@code accountTokenFile} at use time; machine session tokens are kept in
 * memory only, never on disk or in results. Control-plane URLs come from configuration and must be
 * {@code https://}; the relay origin is always the one the control plane returned.
 */
final class ConnectRelayTransport {
    static final int VERSION = 1;
    static final String DEFAULT_TARGET = "default";
    static final long REFRESH_MARGIN_MS = 120_000L;
    static final int DEFAULT_SESSION_SECONDS = 900, MIN_SESSION_SECONDS = 30, MAX_SESSION_SECONDS = 3600;
    static final int MAX_TOKEN_CHARS = 8192;
    static final String PLATFORM = "taku-os";
    /** Connect error codes that describe the relay, not the bridge behind it. */
    static final Set<String> RELAY_ERRORS = Set.of("MACHINE_OFFLINE", "MACHINE_REVOKED", "MACHINE_SUSPENDED", "TARGET_NOT_FOUND",
            "RATE_LIMITED", "SLOW_DOWN", "ERR_CLOCK_SKEW", "ERR_REPLAY_DETECTED", "ERR_UNAUTHORIZED", "ERR_FORBIDDEN_TARGET");
    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();

    /** One machine session, memory only. */
    record Session(String tunnelOrigin, String token, long expiresAt) {}

    private final HaiproStateFile store;
    private final RemoteNodeBridge.Transport http;
    private final LongSupplier clock;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Session> sessions = new HashMap<>();
    private JSONObject identity;
    private KeyPair keys;

    ConnectRelayTransport(File directory, RemoteNodeBridge.Transport http, LongSupplier clock) throws IOException {
        this.store = new HaiproStateFile(directory, "identity", VERSION);
        this.http = http;
        this.clock = clock;
    }

    // ---------------------------------------------------------------- device key

    /** The device key pair, created and persisted (0600) on first use. */
    private synchronized KeyPair keys() throws Exception {
        if (keys != null) return keys;
        JSONObject loaded = store.load();
        KeyFactory factory = KeyFactory.getInstance("EC");
        if (loaded != null && loaded.has("privateKey") && loaded.has("publicKey")) {
            PrivateKey priv = factory.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(loaded.getString("privateKey"))));
            PublicKey pub = factory.generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(loaded.getString("publicKey"))));
            keys = new KeyPair(pub, priv);
            identity = loaded;
            return keys;
        }
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"), random);
        KeyPair created = generator.generateKeyPair();
        JSONObject next = new JSONObject().put("version", VERSION)
                .put("privateKey", Base64.getEncoder().encodeToString(created.getPrivate().getEncoded()))
                .put("publicKey", Base64.getEncoder().encodeToString(created.getPublic().getEncoded()))
                .put("createdAt", clock.getAsLong()).put("registrations", new JSONObject());
        store.save(next);
        identity = next;
        keys = created;
        return keys;
    }

    /** Owner-facing identity: public JWK, RFC 7638 thumbprint and registrations. Never the private key. */
    synchronized JSONObject identity() throws Exception {
        JSONObject jwk = publicJwk((ECPublicKey) keys().getPublic());
        return new JSONObject().put("publicKeyJwk", jwk).put("jkt", thumbprint(jwk)).put("algorithm", "ES256")
                .put("createdAt", identity.optLong("createdAt")).put("platform", PLATFORM)
                .put("registrations", new JSONObject(identity.optJSONObject("registrations") == null ? "{}" : identity.getJSONObject("registrations").toString()));
    }

    /** {@code {"kty":"EC","crv":"P-256","x","y"}}, coordinates padded to 32 bytes, base64url without padding. */
    static JSONObject publicJwk(ECPublicKey key) throws Exception {
        return new JSONObject().put("kty", "EC").put("crv", "P-256")
                .put("x", B64URL.encodeToString(fixed(key.getW().getAffineX(), 32)))
                .put("y", B64URL.encodeToString(fixed(key.getW().getAffineY(), 32)));
    }

    /** RFC 7638 JWK thumbprint over the required members in lexicographic order. */
    static String thumbprint(JSONObject jwk) throws Exception {
        String canonical = "{\"crv\":\"" + jwk.getString("crv") + "\",\"kty\":\"" + jwk.getString("kty") + "\",\"x\":\""
                + jwk.getString("x") + "\",\"y\":\"" + jwk.getString("y") + "\"}";
        return B64URL.encodeToString(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
    }

    /** Big-endian unsigned value in exactly {@code size} bytes. */
    static byte[] fixed(BigInteger value, int size) {
        if (value.signum() < 0) throw new IllegalArgumentException("EC_COORDINATE_INVALID");
        byte[] raw = value.toByteArray(), out = new byte[size];
        int start = 0;
        while (start < raw.length - 1 && raw[start] == 0) start++;  // Drop the sign byte and leading zeros.
        int length = raw.length - start;
        if (length > size) throw new IllegalArgumentException("EC_COORDINATE_TOO_LARGE");
        System.arraycopy(raw, start, out, size - length, length);
        return out;
    }

    /** ASN.1 DER ECDSA signature (Java's format) to the 64-byte IEEE P1363 {@code R || S} JWS requires. */
    static byte[] derToP1363(byte[] der) {
        if (der.length < 8 || der[0] != 0x30) throw new IllegalArgumentException("ECDSA_SIGNATURE_INVALID");
        int offset = 2;
        if ((der[1] & 0xff) == 0x81) offset = 3;
        byte[] out = new byte[64];
        for (int part = 0; part < 2; part++) {
            if (der[offset] != 0x02) throw new IllegalArgumentException("ECDSA_SIGNATURE_INVALID");
            int length = der[offset + 1] & 0xff;
            byte[] integer = new byte[length];
            System.arraycopy(der, offset + 2, integer, 0, length);
            System.arraycopy(fixed(new BigInteger(1, integer), 32), 0, out, part * 32, 32);
            offset += 2 + length;
        }
        return out;
    }

    // ---------------------------------------------------------------- DPoP

    /** RFC 9449 {@code htu}: lowercase scheme and host, non-default port, escaped path; no query or fragment. */
    static String htu(String url) {
        URI uri = URI.create(url);
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT), host = uri.getHost().toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        boolean defaultPort = port < 0 || (scheme.equals("https") && port == 443) || (scheme.equals("http") && port == 80);
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        return scheme + "://" + host + (defaultPort ? "" : ":" + port) + path;
    }

    /** {@code base64url(SHA-256(ASCII(token)))}. */
    static String ath(String token) throws Exception {
        return B64URL.encodeToString(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)));
    }

    /** A DPoP proof JWT for one request; {@code accessToken} adds {@code ath} (null for the exchange). */
    String proof(String method, String url, String accessToken) throws Exception {
        KeyPair pair = keys();
        JSONObject header = new JSONObject().put("typ", "dpop+jwt").put("alg", "ES256").put("jwk", publicJwk((ECPublicKey) pair.getPublic()));
        byte[] nonce = new byte[16];
        random.nextBytes(nonce);
        JSONObject claims = new JSONObject().put("htm", method.toUpperCase(Locale.ROOT)).put("htu", htu(url))
                .put("iat", clock.getAsLong() / 1000).put("jti", B64URL.encodeToString(nonce));
        if (accessToken != null) claims.put("ath", ath(accessToken));
        String input = B64URL.encodeToString(header.toString().getBytes(StandardCharsets.UTF_8)) + "."
                + B64URL.encodeToString(claims.toString().getBytes(StandardCharsets.UTF_8));
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(pair.getPrivate());
        signer.update(input.getBytes(StandardCharsets.US_ASCII));
        return input + "." + B64URL.encodeToString(derToP1363(signer.sign()));
    }

    // ---------------------------------------------------------------- account token and registration

    /** The owner's control-plane bearer token, read now from an owner-only file; never stored or returned. */
    static String accountToken(JSONObject node) throws Exception {
        File file = new File(node.getString("accountTokenFile"));
        if (!file.isFile()) throw new IllegalStateException("CONNECT_ACCOUNT_TOKEN_MISSING");
        try {
            for (PosixFilePermission bit : Files.getPosixFilePermissions(file.toPath()))
                if (bit.name().startsWith("GROUP_") || bit.name().startsWith("OTHERS_")) throw new SecurityException("CONNECT_ACCOUNT_TOKEN_PERMISSIONS");
        } catch (UnsupportedOperationException nonPosix) { /* Test filesystems without POSIX modes. */ }
        if (file.length() > MAX_TOKEN_CHARS) throw new IllegalStateException("CONNECT_ACCOUNT_TOKEN_INVALID");
        String value = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).trim();
        if (value.isEmpty()) throw new IllegalStateException("CONNECT_ACCOUNT_TOKEN_MISSING");
        if (!value.matches("[A-Za-z0-9._~+/=-]+")) throw new IllegalStateException("CONNECT_ACCOUNT_TOKEN_INVALID");
        return value;
    }

    /** The client key ID for a node: its configured one, else the registration for its control plane. */
    synchronized String clientKeyId(JSONObject node) throws Exception {
        if (!node.optString("clientKeyId").isEmpty()) return node.getString("clientKeyId");
        keys();
        JSONObject registration = identity.optJSONObject("registrations") == null ? null
                : identity.getJSONObject("registrations").optJSONObject(node.getString("controlPlaneUrl"));
        if (registration == null || registration.optString("clientKeyId").isEmpty()) throw new IllegalStateException("CONNECT_CLIENT_KEY_UNREGISTERED");
        return registration.getString("clientKeyId");
    }

    /** {@code POST /connect/v1/client-keys} for this device (idempotent on the control plane). */
    JSONObject register(JSONObject node, String deviceLabel) throws Exception {
        JSONObject jwk = publicJwk((ECPublicKey) keys().getPublic());
        String jkt = thumbprint(jwk);
        byte[] body = new JSONObject().put("platform", PLATFORM).put("deviceLabel", ProactiveEventBus.line(deviceLabel, 64))
                .put("publicKeyJwk", jwk).toString().getBytes(StandardCharsets.UTF_8);
        RemoteNodeBridge.Response response = control(node, "/connect/v1/client-keys", body);
        if (response.status() < 200 || response.status() > 299) throw new IllegalStateException(failure("CONNECT_REGISTER_FAILED", response));
        JSONObject key = json(response).optJSONObject("clientKey");
        String id = key == null ? "" : key.optString("id");
        if (!id.matches("[A-Za-z0-9_.:-]{1,128}")) throw new IllegalStateException("CONNECT_REGISTER_RESPONSE_INVALID");
        if (!key.optString("dpopJkt").isEmpty() && !key.optString("dpopJkt").equals(jkt)) throw new SecurityException("CONNECT_JKT_MISMATCH");
        JSONObject row = new JSONObject().put("clientKeyId", id).put("registeredAt", clock.getAsLong());
        synchronized (this) {
            JSONObject next = new JSONObject(identity.toString());
            if (next.optJSONObject("registrations") == null) next.put("registrations", new JSONObject());
            next.getJSONObject("registrations").put(node.getString("controlPlaneUrl"), row);
            store.save(next);
            identity = next;
        }
        return new JSONObject(row.toString()).put("controlPlaneUrl", node.getString("controlPlaneUrl")).put("jkt", jkt);
    }

    private RemoteNodeBridge.Response control(JSONObject node, String path, byte[] body) throws Exception {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put("Authorization", "Bearer " + accountToken(node));
        try { return http.send("POST", URI.create(node.getString("controlPlaneUrl") + path), headers, body); }
        catch (IOException unreachable) { throw new IOException("CONNECT_CONTROL_PLANE_UNREACHABLE"); }
    }

    // ---------------------------------------------------------------- sessions

    static String sessionKey(JSONObject node) throws Exception {
        return node.getString("controlPlaneUrl") + "\n" + node.getString("machineId") + "\n" + node.optString("target", DEFAULT_TARGET);
    }

    /** The relay origin from a control-plane answer: https, host and port only. */
    static String tunnelOrigin(String raw) {
        URI uri;
        try { uri = new URI(raw == null ? "" : raw); }
        catch (Exception invalid) { throw new IllegalStateException("CONNECT_TUNNEL_ORIGIN_INVALID"); }
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || !(path.isEmpty() || path.equals("/")))
            throw new IllegalStateException("CONNECT_TUNNEL_ORIGIN_INVALID");
        return "https://" + uri.getHost().toLowerCase(Locale.ROOT) + (uri.getPort() > 0 && uri.getPort() != 443 ? ":" + uri.getPort() : "");
    }

    private long expiry(JSONObject answer) {
        int seconds = answer.optInt("expiresIn", DEFAULT_SESSION_SECONDS);
        seconds = Math.max(MIN_SESSION_SECONDS, Math.min(MAX_SESSION_SECONDS, seconds));
        return clock.getAsLong() + seconds * 1000L;
    }

    private static String token(JSONObject answer) {
        String token = answer.optString("machineSessionToken");
        if (token.isEmpty() || token.length() > MAX_TOKEN_CHARS || !token.matches("[A-Za-z0-9._~+/=-]+")) throw new IllegalStateException("CONNECT_SESSION_RESPONSE_INVALID");
        return token;
    }

    /** A usable session: the cached one, a refreshed one inside the margin, or a new bootstrap. */
    Session session(JSONObject node) throws Exception {
        String key = sessionKey(node);
        Session cached;
        synchronized (this) { cached = sessions.get(key); }
        long now = clock.getAsLong();
        if (cached != null && cached.expiresAt() - now > REFRESH_MARGIN_MS) return cached;
        if (cached != null && cached.expiresAt() > now) {
            Session refreshed = refresh(cached);
            if (refreshed != null) {
                synchronized (this) { sessions.put(key, refreshed); }
                return refreshed;
            }
        }
        Session created = bootstrap(node);
        synchronized (this) { sessions.put(key, created); }
        return created;
    }

    private Session bootstrap(JSONObject node) throws Exception {
        String target = node.optString("target", DEFAULT_TARGET);
        byte[] body = new JSONObject().put("clientKeyId", clientKeyId(node)).put("target", target).toString().getBytes(StandardCharsets.UTF_8);
        RemoteNodeBridge.Response response = control(node, "/connect/v1/machines/" + node.getString("machineId") + "/session-bootstrap", body);
        if (response.status() < 200 || response.status() > 299) throw new IllegalStateException(failure("CONNECT_BOOTSTRAP_FAILED", response));
        JSONObject answer = json(response);
        String origin = tunnelOrigin(answer.optString("tunnelOrigin"));
        String code = answer.optString("bootstrapCode");
        if (code.isEmpty() || code.length() > 4096) throw new IllegalStateException("CONNECT_BOOTSTRAP_RESPONSE_INVALID");
        if (!answer.optString("target", target).equals(target)) throw new SecurityException("CONNECT_TARGET_MISMATCH");
        String url = origin + "/_taku/session/exchange";
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put("DPoP", proof("POST", url, null));
        RemoteNodeBridge.Response exchanged;
        try { exchanged = http.send("POST", URI.create(url), headers, new JSONObject().put("bootstrapCode", code).toString().getBytes(StandardCharsets.UTF_8)); }
        catch (IOException unreachable) { throw new IOException("CONNECT_RELAY_UNREACHABLE"); }
        if (exchanged.status() < 200 || exchanged.status() > 299) throw new IllegalStateException(failure("CONNECT_EXCHANGE_FAILED", exchanged));
        JSONObject session = json(exchanged);
        return new Session(origin, token(session), expiry(session));
    }

    /** {@code /_taku/session/refresh}; null when the relay refuses, so the caller bootstraps again. */
    private Session refresh(Session current) throws Exception {
        String url = current.tunnelOrigin() + "/_taku/session/refresh";
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "DPoP " + current.token());
        headers.put("DPoP", proof("POST", url, current.token()));
        try {
            RemoteNodeBridge.Response response = http.send("POST", URI.create(url), headers, new byte[0]);
            if (response.status() < 200 || response.status() > 299) return null;
            JSONObject answer = json(response);
            return new Session(current.tunnelOrigin(), token(answer), expiry(answer));
        } catch (IOException | IllegalStateException failed) {
            return null;
        }
    }

    synchronized void forget(JSONObject node) throws Exception { sessions.remove(sessionKey(node)); }

    /** Pairing status for one Connect node; no token or key material. */
    JSONObject status(JSONObject node) throws Exception {
        JSONObject out = new JSONObject().put("id", node.getString("id")).put("controlPlaneUrl", node.getString("controlPlaneUrl"))
                .put("machineId", node.getString("machineId")).put("target", node.optString("target", DEFAULT_TARGET));
        try { accountToken(node); out.put("accountTokenReady", true); }
        catch (IllegalStateException | SecurityException missing) { out.put("accountTokenReady", false).put("accountTokenError", missing.getMessage()); }
        try { out.put("clientKeyId", clientKeyId(node)).put("registered", true); }
        catch (IllegalStateException missing) { out.put("registered", false); }
        Session session;
        synchronized (this) { session = sessions.get(sessionKey(node)); }
        long now = clock.getAsLong();
        out.put("session", session == null || session.expiresAt() <= now ? new JSONObject().put("active", false)
                : new JSONObject().put("active", true).put("expiresAt", session.expiresAt()).put("tunnelOrigin", session.tunnelOrigin()));
        return out;
    }

    // ---------------------------------------------------------------- relayed requests

    /**
     * One request to the node's loopback bridge through the relay. A 401 drops the session and retries
     * once with a fresh bootstrap; a relay-level Connect error becomes {@code CONNECT_<code>}.
     */
    RemoteNodeBridge.Response send(JSONObject node, String method, String pathAndQuery, Map<String, String> headers, byte[] body) throws Exception {
        if (!pathAndQuery.startsWith("/") || pathAndQuery.startsWith("//") || pathAndQuery.startsWith("/_taku/")) throw new IllegalArgumentException("CONNECT_PATH_INVALID");
        for (int attempt = 0; ; attempt++) {
            Session session = session(node);
            String url = session.tunnelOrigin() + pathAndQuery;
            Map<String, String> relayed = new LinkedHashMap<>(headers);
            relayed.put("Authorization", "DPoP " + session.token());
            relayed.put("DPoP", proof(method, url, session.token()));
            RemoteNodeBridge.Response response;
            try { response = http.send(method, URI.create(url), relayed, body); }
            catch (IOException unreachable) { throw new IOException("CONNECT_RELAY_UNREACHABLE"); }
            String code = errorCode(response);
            if (response.status() == 401 && attempt == 0 && (code.isEmpty() || RELAY_ERRORS.contains(code))) {
                forget(node);
                continue;
            }
            if (response.status() >= 400 && RELAY_ERRORS.contains(code)) {
                if (code.equals("MACHINE_OFFLINE")) throw new IOException("CONNECT_MACHINE_OFFLINE");
                throw new IllegalStateException("CONNECT_" + code);
            }
            return response;
        }
    }

    // ---------------------------------------------------------------- helpers

    private static JSONObject json(RemoteNodeBridge.Response response) {
        try { return new JSONObject(response.body()); }
        catch (Exception invalid) { throw new IllegalStateException("CONNECT_RESPONSE_INVALID"); }
    }

    /** The Connect error code in a response body ({@code code}, {@code error} or {@code error.code}), sanitized. */
    static String errorCode(RemoteNodeBridge.Response response) {
        try {
            JSONObject body = new JSONObject(response.body());
            Object error = body.opt("error");
            String code = body.optString("code");
            if (code.isEmpty() && error instanceof JSONObject nested) code = nested.optString("code");
            if (code.isEmpty() && error instanceof String text) code = text;
            return code.matches("[A-Z][A-Z0-9_]{0,47}") ? code : "";
        } catch (Exception notJson) {
            return "";
        }
    }

    private static String failure(String prefix, RemoteNodeBridge.Response response) {
        String code = errorCode(response);
        return prefix + ":" + response.status() + (code.isEmpty() ? "" : ":" + code);
    }
}
