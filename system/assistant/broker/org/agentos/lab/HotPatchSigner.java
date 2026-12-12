// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * The phone's own signer (Live-OS spec §4.4): an Ed25519 device key under {@code /data/haipro/evolve/keys}
 * (root, 0600) signs {@code haipro.hot-bundle/3} overlay manifests and {@code haipro.hot-bundle/2} back-to-base
 * manifests. The payload bytes are exactly what {@code flavors/haipro/ota/hot-bundle-publish.py} builds
 * ({@code build_overlay_payload} / {@code build_split_payload}: sorted keys, compact separators) and the
 * envelope is byte for byte {@code json.dumps(envelope, indent=2) + "\n"}, so a manifest signed here equals one
 * the Mac would sign with the same key (pinned by the golden vectors in
 * {@code flavors/haipro/tests/fixtures/liveos-hotpatch/}). The signature is an integrity and origin mark only:
 * there is no permission ring (owner's 2026-12-10 decision).
 */
final class HotPatchSigner {
    static final String ENVELOPE_SCHEMA = "haipro.hot-bundle-signed/1";
    static final String PAYLOAD_SCHEMA_V2 = "haipro.hot-bundle/2";
    static final String PAYLOAD_SCHEMA_V3 = "haipro.hot-bundle/3";
    static final String LAYOUT_SPLIT = "split-hbc";
    static final String LAYOUT_OVERLAY = "split-hbc-overlay";
    static final String TRUST_SCHEMA = "haipro.hot-bundle-trust/1";
    static final long MAX_LAYER_BYTES = 64L * 1024 * 1024;
    static final Pattern BUILD_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    static final String KEY_FILE = "device-ed25519.pk8";
    static final String PUBLIC_FILE = "device-ed25519.spki";
    private static final byte[] PKCS8_SEED_PREFIX = hexBytes("302e020100300506032b657004220420");
    private static final byte[] SPKI_PREFIX = hexBytes("302a300506032b6570032100");

    /** A base layer as the manifest names it. */
    static final class LayerRef {
        final String sha256;
        final long size;

        LayerRef(String sha256, long size) {
            if (sha256 == null || !SHA256.matcher(sha256).matches()) throw new IllegalArgumentException("layer sha256");
            if (size <= 0 || size > MAX_LAYER_BYTES) throw new IllegalArgumentException("layer size");
            this.sha256 = sha256; this.size = size;
        }
    }

    private final PrivateKey privateKey;
    private final byte[] spki;
    private final String keyId;

    HotPatchSigner(PrivateKey privateKey, byte[] spki) throws Exception {
        this.privateKey = privateKey;
        this.spki = spki.clone();
        this.keyId = keyIdOf(spki);
        // A key file that does not match its public half would sign builds no trust file accepts: refuse at load.
        byte[] probe = "haipro.hotpatch.self-check".getBytes(StandardCharsets.UTF_8);
        if (!verify(spki, probe, sign(probe))) throw new HotPatchRejected("HOTPATCH_KEY_INVALID", "device key and its public half disagree");
    }

    String keyId() { return keyId; }

    byte[] spki() { return spki.clone(); }

    static String keyIdOf(byte[] spki) throws Exception { return "ed25519:" + sha256Hex(spki).substring(0, 16); }

    // ------------------------------------------------------------------------------------------- device key

    /**
     * Loads {@code dir/device-ed25519.pk8}, creating it (and {@code dir}, 0700) on first use. Returns null when
     * {@code create} is false and there is no key yet.
     */
    static HotPatchSigner loadOrCreate(File dir, boolean create) throws Exception {
        File keyFile = new File(dir, KEY_FILE), publicFile = new File(dir, PUBLIC_FILE);
        if (Files.isSymbolicLink(dir.toPath()) || Files.isSymbolicLink(keyFile.toPath())) throw new HotPatchRejected("HOTPATCH_KEY_INVALID", "key path is a symbolic link");
        if (!keyFile.isFile()) {
            if (!create) return null;
            ensureDirectory(dir.toPath());
            ownerOnly(dir, true);
            byte[][] pair = generate();
            writeSecret(keyFile, pair[0]);
            writeAtomic(publicFile, pair[1]);
            Arrays.fill(pair[0], (byte) 0);
        }
        byte[] pkcs8 = Files.readAllBytes(keyFile.toPath());
        try {
            PrivateKey key = KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
            byte[] spki = publicFile.isFile() ? Files.readAllBytes(publicFile.toPath()) : null;
            if (spki == null || spki.length != 44) {
                spki = publicFromPkcs8(pkcs8);
                writeAtomic(publicFile, spki);
            }
            return new HotPatchSigner(key, spki);
        } finally {
            Arrays.fill(pkcs8, (byte) 0);
        }
    }

    /** {PKCS#8, SPKI}. JCA when the provider generates Ed25519 pairs (Conscrypt, SunEC); else seed + RFC 8032. */
    static byte[][] generate() throws Exception {
        try {
            KeyPair pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            byte[] spki = pair.getPublic().getEncoded();
            if (spki != null && spki.length == 44) return new byte[][] {pair.getPrivate().getEncoded(), spki};
        } catch (Exception noGenerator) {
            // fall through: derive the public key ourselves
        }
        byte[] seed = new byte[32];
        new SecureRandom().nextBytes(seed);
        byte[] pkcs8 = concat(PKCS8_SEED_PREFIX, seed);
        byte[] spki = concat(SPKI_PREFIX, Ed25519Math.publicKey(seed));
        Arrays.fill(seed, (byte) 0);
        return new byte[][] {pkcs8, spki};
    }

    /** The SPKI of a seed-form ({@code 302e…0420 + 32}) Ed25519 PKCS#8 key. */
    static byte[] publicFromPkcs8(byte[] pkcs8) throws HotPatchRejected {
        if (pkcs8.length < 48 || !Arrays.equals(Arrays.copyOf(pkcs8, 16), PKCS8_SEED_PREFIX)) {
            throw new HotPatchRejected("HOTPATCH_KEY_INVALID", "device key is not a seed-form Ed25519 PKCS#8 key and has no public file");
        }
        byte[] seed = Arrays.copyOfRange(pkcs8, 16, 48);
        try { return concat(SPKI_PREFIX, Ed25519Math.publicKey(seed)); } finally { Arrays.fill(seed, (byte) 0); }
    }

    /** {@code {"schema":"haipro.hot-bundle-trust/1","keys":[{"keyId","spki"}]}} entry for this key. */
    Map<String, Object> trustEntry() {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("keyId", keyId);
        entry.put("spki", Base64.getEncoder().encodeToString(spki));
        return entry;
    }

    // ------------------------------------------------------------------------------------------- manifests

    byte[] signOverlayManifest(String baseBuildId, LayerRef vendor, LayerRef app, byte[] overlay, String buildId, long rollbackIndex) throws Exception {
        return signOverlayManifest(baseBuildId, vendor, app, overlay, buildId, rollbackIndex, System.currentTimeMillis() / 1000);
    }

    byte[] signOverlayManifest(String baseBuildId, LayerRef vendor, LayerRef app, byte[] overlay, String buildId, long rollbackIndex,
                               long createdAt) throws Exception {
        return envelope(overlayPayload(baseBuildId, vendor, app, overlay, buildId, rollbackIndex, createdAt));
    }

    /** Back to the base (v2, both layers {@code reuse}): {@code hotpatch/reset} and an emptied overlay set. */
    byte[] signBaseManifest(String baseBuildId, LayerRef vendor, LayerRef app, String buildId, long rollbackIndex) throws Exception {
        return signBaseManifest(baseBuildId, vendor, app, buildId, rollbackIndex, System.currentTimeMillis() / 1000);
    }

    byte[] signBaseManifest(String baseBuildId, LayerRef vendor, LayerRef app, String buildId, long rollbackIndex, long createdAt) throws Exception {
        return envelope(basePayload(baseBuildId, vendor, app, buildId, rollbackIndex, createdAt));
    }

    /** {@code build_overlay_payload(build_id, ri, 1, layers, base_build_id, patches, created_at=…)}. */
    static String overlayPayload(String baseBuildId, LayerRef vendor, LayerRef app, byte[] overlay, String buildId, long rollbackIndex,
                                 long createdAt) throws Exception {
        checkIds(buildId, rollbackIndex);
        if (baseBuildId == null || !BUILD_ID.matcher(baseBuildId).matches() || baseBuildId.equals(buildId)) {
            throw new HotPatchRejected("HOTPATCH_BUILD_ID_INVALID", "baseBuildId");
        }
        if (overlay.length == 0 || overlay.length > MAX_LAYER_BYTES) throw new HotPatchRejected("HOTPATCH_OVERLAY_TOO_LARGE", overlay.length + " bytes");
        if (vendor.size + app.size + overlay.length > MAX_LAYER_BYTES) throw new HotPatchRejected("HOTPATCH_OVERLAY_TOO_LARGE", "total size");
        Map<String, Object> p = new TreeMap<>();
        p.put("schema", PAYLOAD_SCHEMA_V3);
        p.put("buildId", buildId);
        p.put("rollbackIndex", rollbackIndex);
        p.put("minAbi", 1L);
        p.put("createdAt", createdAt);
        p.put("layout", LAYOUT_OVERLAY);
        p.put("baseBuildId", baseBuildId);
        p.put("layers", List.of(layer("vendor.hbc", vendor.sha256, vendor.size), layer("overlay.hbc", sha256Hex(overlay), overlay.length),
                layer("app.hbc", app.sha256, app.size)));
        p.put("patches", List.of(reuse("vendor.hbc", baseBuildId, vendor.sha256), reuse("app.hbc", baseBuildId, app.sha256)));
        return PyJson.compact(p);
    }

    /** {@code build_split_payload(build_id, ri, 1, layers, patches=[reuse, reuse], created_at=…)}. */
    static String basePayload(String baseBuildId, LayerRef vendor, LayerRef app, String buildId, long rollbackIndex, long createdAt) throws Exception {
        checkIds(buildId, rollbackIndex);
        if (baseBuildId == null || !BUILD_ID.matcher(baseBuildId).matches()) throw new HotPatchRejected("HOTPATCH_BUILD_ID_INVALID", "baseBuildId");
        if (vendor.size + app.size > MAX_LAYER_BYTES) throw new HotPatchRejected("HOTPATCH_OVERLAY_TOO_LARGE", "total size");
        Map<String, Object> p = new TreeMap<>();
        p.put("schema", PAYLOAD_SCHEMA_V2);
        p.put("buildId", buildId);
        p.put("rollbackIndex", rollbackIndex);
        p.put("minAbi", 1L);
        p.put("createdAt", createdAt);
        p.put("layout", LAYOUT_SPLIT);
        p.put("layers", List.of(layer("vendor.hbc", vendor.sha256, vendor.size), layer("app.hbc", app.sha256, app.size)));
        p.put("patches", List.of(reuse("vendor.hbc", baseBuildId, vendor.sha256), reuse("app.hbc", baseBuildId, app.sha256)));
        return PyJson.compact(p);
    }

    /** A factory split is a complete signed v2 payload. No reuse of an existing slot is implied. */
    byte[] signFactoryManifest(String buildId, LayerRef vendor, LayerRef app, long rollbackIndex, long createdAt) throws Exception {
        checkIds(buildId, rollbackIndex);
        if (vendor.size + app.size > MAX_LAYER_BYTES) throw new HotPatchRejected("HOTPATCH_OVERLAY_TOO_LARGE", "total size");
        Map<String, Object> p = new TreeMap<>();
        p.put("schema", PAYLOAD_SCHEMA_V2);
        p.put("buildId", buildId);
        p.put("rollbackIndex", rollbackIndex);
        p.put("minAbi", 1L);
        p.put("createdAt", createdAt);
        p.put("layout", LAYOUT_SPLIT);
        p.put("layers", List.of(layer("vendor.hbc", vendor.sha256, vendor.size), layer("app.hbc", app.sha256, app.size)));
        return envelope(PyJson.compact(p));
    }

    private static void checkIds(String buildId, long rollbackIndex) throws HotPatchRejected {
        if (buildId == null || !BUILD_ID.matcher(buildId).matches()) throw new HotPatchRejected("HOTPATCH_BUILD_ID_INVALID", String.valueOf(buildId));
        if (rollbackIndex < 0) throw new HotPatchRejected("HOTPATCH_INDEX_INVALID", String.valueOf(rollbackIndex));
    }

    private static Map<String, Object> layer(String file, String sha256, long size) {
        Map<String, Object> m = new TreeMap<>();
        m.put("file", file);
        m.put("sha256", sha256);
        m.put("size", size);
        return m;
    }

    private static Map<String, Object> reuse(String file, String baseBuildId, String sha256) {
        Map<String, Object> m = new TreeMap<>();
        m.put("file", file);
        m.put("codec", "reuse");
        m.put("baseBuildId", baseBuildId);
        m.put("baseSha256", sha256);
        return m;
    }

    /** {@code json.dumps({"schema", "payload", "signature": {"alg", "keyId", "value"}}, indent=2) + "\n"}. */
    byte[] envelope(String payload) throws Exception {
        String value = Base64.getEncoder().encodeToString(sign(payload.getBytes(StandardCharsets.UTF_8)));
        String text = "{\n  \"schema\": " + PyJson.quote(ENVELOPE_SCHEMA) + ",\n  \"payload\": " + PyJson.quote(payload)
                + ",\n  \"signature\": {\n    \"alg\": \"ed25519\",\n    \"keyId\": " + PyJson.quote(keyId)
                + ",\n    \"value\": " + PyJson.quote(value) + "\n  }\n}\n";
        return text.getBytes(StandardCharsets.UTF_8);
    }

    byte[] sign(byte[] data) throws Exception {
        Signature s = Signature.getInstance("Ed25519");
        s.initSign(privateKey);
        s.update(data);
        return s.sign();
    }

    static boolean verify(byte[] spki, byte[] data, byte[] signature) {
        try {
            PublicKey key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(spki));
            Signature v = Signature.getInstance("Ed25519");
            v.initVerify(key);
            v.update(data);
            return v.verify(signature);
        } catch (Exception e) {
            return false;
        }
    }

    // ------------------------------------------------------------------------------------------- helpers

    static String sha256Hex(byte[] data) throws Exception {
        return hex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) sb.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
        return sb.toString();
    }

    static byte[] hexBytes(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int k = 0; k < out.length; k++) out[k] = (byte) Integer.parseInt(hex.substring(2 * k, 2 * k + 2), 16);
        return out;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static void ownerOnly(File file, boolean directory) {
        try {
            Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------"));
        } catch (Exception unsupported) {
            file.setReadable(false, false); file.setWritable(false, false); file.setExecutable(false, false);
            file.setReadable(true, true); file.setWritable(true, true);
            if (directory) file.setExecutable(true, true);
        }
    }

    /** A rename is not durable until the directory holding the new name is durable. */
    static void syncDirectory(Path directory) throws IOException {
        try (FileChannel ch = FileChannel.open(directory, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            ch.force(true);
        }
    }

    /** Make newly created ancestors reachable before relying on their children. */
    static void ensureDirectory(Path directory) throws IOException {
        if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return;
        Path parent = directory.toAbsolutePath().getParent();
        if (parent == null || Files.exists(directory, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("not a directory: " + directory);
        ensureDirectory(parent);
        try { Files.createDirectory(directory); }
        catch (java.nio.file.FileAlreadyExistsException race) {
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw race;
        }
        syncDirectory(parent);
    }

    /** Created 0600 before a single byte is written; then renamed into place. */
    private static void writeSecret(File target, byte[] data) throws IOException {
        File temp = new File(target.getParentFile(), target.getName() + ".tmp-" + System.nanoTime());
        try {
            try (FileChannel ch = FileChannel.open(temp.toPath(), java.util.Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
                ByteBuffer bytes = ByteBuffer.wrap(data);
                while (bytes.hasRemaining()) ch.write(bytes);
                ch.force(true);
            } catch (UnsupportedOperationException noPosix) {
                Files.write(temp.toPath(), new byte[0], StandardOpenOption.CREATE_NEW);
                ownerOnly(temp, false);
                try (FileChannel ch = FileChannel.open(temp.toPath(), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    ByteBuffer bytes = ByteBuffer.wrap(data);
                    while (bytes.hasRemaining()) ch.write(bytes);
                    ch.force(true);
                }
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
            syncDirectory(target.getAbsoluteFile().getParentFile().toPath());
        } finally {
            Files.deleteIfExists(temp.toPath());
        }
    }

    static void writeAtomic(File target, byte[] data) throws IOException {
        File temp = new File(target.getParentFile(), target.getName() + ".tmp-" + System.nanoTime());
        try {
            try (FileChannel ch = FileChannel.open(temp.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer bytes = ByteBuffer.wrap(data);
                while (bytes.hasRemaining()) ch.write(bytes);
                ch.force(true);
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            syncDirectory(target.getAbsoluteFile().getParentFile().toPath());
        } finally {
            Files.deleteIfExists(temp.toPath());
        }
    }

    /** Python {@code json.dumps} output for the subset manifests use (str, int, list, dict; ensure_ascii). */
    static final class PyJson {
        private PyJson() {}

        static String compact(Object value) {
            StringBuilder out = new StringBuilder();
            write(out, value);
            return out.toString();
        }

        @SuppressWarnings("unchecked")
        private static void write(StringBuilder out, Object value) {
            if (value instanceof String) out.append(quote((String) value));
            else if (value instanceof Long || value instanceof Integer) out.append(value);
            else if (value instanceof Boolean) out.append(((Boolean) value) ? "true" : "false");
            else if (value instanceof Map) {
                Map<String, Object> sorted = new TreeMap<>((Map<String, Object>) value);
                out.append('{');
                boolean first = true;
                for (Map.Entry<String, Object> e : sorted.entrySet()) {
                    if (!first) out.append(',');
                    first = false;
                    out.append(quote(e.getKey())).append(':');
                    write(out, e.getValue());
                }
                out.append('}');
            } else if (value instanceof List) {
                out.append('[');
                List<Object> list = (List<Object>) value;
                for (int k = 0; k < list.size(); k++) {
                    if (k > 0) out.append(',');
                    write(out, list.get(k));
                }
                out.append(']');
            } else {
                throw new IllegalArgumentException("unsupported JSON value " + value);
            }
        }

        static String quote(String s) {
            StringBuilder out = new StringBuilder(s.length() + 2).append('"');
            for (int k = 0; k < s.length(); k++) {
                char c = s.charAt(k);
                switch (c) {
                    case '"': out.append("\\\""); break;
                    case '\\': out.append("\\\\"); break;
                    case '\n': out.append("\\n"); break;
                    case '\r': out.append("\\r"); break;
                    case '\t': out.append("\\t"); break;
                    case '\b': out.append("\\b"); break;
                    case '\f': out.append("\\f"); break;
                    default:
                        if (c < 0x20 || c > 0x7e) out.append(String.format("\\u%04x", (int) c));
                        else out.append(c);
                }
            }
            return out.append('"').toString();
        }
    }

    /** RFC 8032 public-key derivation (only for providers that sign Ed25519 but cannot generate a pair). */
    static final class Ed25519Math {
        private static final BigInteger P = BigInteger.valueOf(2).pow(255).subtract(BigInteger.valueOf(19));
        private static final BigInteger D = BigInteger.valueOf(-121665).multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P);
        private static final BigInteger D2 = D.shiftLeft(1).mod(P);
        private static final BigInteger BX = new BigInteger("15112221349535400772501151409588531511454012693041857206046113283949847762202");
        private static final BigInteger BY = new BigInteger("46316835694926478169428394003475163141307993866256225615783033603165251855960");

        private Ed25519Math() {}

        static byte[] publicKey(byte[] seed) throws HotPatchRejected {
            try {
                byte[] h = MessageDigest.getInstance("SHA-512").digest(seed);
                byte[] a = Arrays.copyOf(h, 32);
                a[0] &= (byte) 248;
                a[31] &= 127;
                a[31] |= 64;
                BigInteger scalar = new BigInteger(1, reverse(a));
                BigInteger[] point = multiply(new BigInteger[] {BX, BY, BigInteger.ONE, BX.multiply(BY).mod(P)}, scalar);
                BigInteger zInv = point[2].modInverse(P);
                BigInteger x = point[0].multiply(zInv).mod(P), y = point[1].multiply(zInv).mod(P);
                byte[] out = new byte[32];
                byte[] yb = reverse(toFixed(y));
                System.arraycopy(yb, 0, out, 0, 32);
                if (x.testBit(0)) out[31] |= (byte) 0x80;
                return out;
            } catch (Exception e) {
                throw new HotPatchRejected("HOTPATCH_KEY_INVALID", "cannot derive the Ed25519 public key");
            }
        }

        private static BigInteger[] multiply(BigInteger[] base, BigInteger scalar) {
            BigInteger[] result = {BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO};
            BigInteger[] addend = base;
            for (int bit = 0; bit < scalar.bitLength(); bit++) {
                if (scalar.testBit(bit)) result = add(result, addend);
                addend = add(addend, addend);
            }
            return result;
        }

        private static BigInteger[] add(BigInteger[] p, BigInteger[] q) {
            BigInteger a = p[1].subtract(p[0]).multiply(q[1].subtract(q[0])).mod(P);
            BigInteger b = p[1].add(p[0]).multiply(q[1].add(q[0])).mod(P);
            BigInteger c = p[3].multiply(D2).multiply(q[3]).mod(P);
            BigInteger d = p[2].shiftLeft(1).multiply(q[2]).mod(P);
            BigInteger e = b.subtract(a), f = d.subtract(c), g = d.add(c), h = b.add(a);
            return new BigInteger[] {e.multiply(f).mod(P), g.multiply(h).mod(P), f.multiply(g).mod(P), e.multiply(h).mod(P)};
        }

        private static byte[] toFixed(BigInteger v) {
            byte[] raw = v.toByteArray();
            byte[] out = new byte[32];
            int copy = Math.min(raw.length, 32);
            System.arraycopy(raw, raw.length - copy, out, 32 - copy, copy);
            return out;
        }

        private static byte[] reverse(byte[] in) {
            byte[] out = new byte[in.length];
            for (int k = 0; k < in.length; k++) out[k] = in[in.length - 1 - k];
            return out;
        }
    }

    /** Match the host's TrustAnchors.parse validation of the whole document. An ID alone
     * does not prove that the matching public key can be used, even for our own signer. */
    boolean trustedBy(org.json.JSONObject trust) throws HotPatchRejected {
        try {
            if (!TRUST_SCHEMA.equals(trust.optString("schema"))) throw new IllegalArgumentException();
            org.json.JSONArray keys = trust.getJSONArray("keys");
            boolean found = false;
            for (int i = 0; i < keys.length(); i++) {
                org.json.JSONObject entry = keys.getJSONObject(i);
                byte[] der = Base64.getDecoder().decode(entry.getString("spki"));
                String id = keyIdOf(der);
                if (!id.equals(entry.optString("keyId", id))) throw new IllegalArgumentException();
                KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(der));
                if (id.equals(keyId)) {
                    if (!Arrays.equals(der, spki)) throw new IllegalArgumentException();
                    found = true;
                }
            }
            return found;
        } catch (Exception malformed) {
            throw new HotPatchRejected("HOTPATCH_TRUST_MALFORMED", "invalid trust document or public key");
        }
    }
}
