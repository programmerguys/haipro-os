// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The evolve ledger's object store (spec §4.5): {@code objects/<2 hex>/<62 hex>}, content-addressed by SHA-256.
 * Blobs (a policy table, a module source, a rule bundle, a shell APK) and commits (canonical JSON) live side by side.
 *
 * <p>Every read re-hashes what it read, so a truncated, bit-flipped or swapped file is reported as
 * {@code EVOLVE_OBJECT_CORRUPT:<id>} instead of being served. A write goes to a temporary file in the same directory,
 * is synced, and is renamed into place, so a reader never sees half an object; writing an id that already exists
 * and verifies is a no-op, and one that exists but is corrupt is rewritten (self-repair).
 *
 * <p>Canonical JSON ({@link #canonical}) is the byte form commits and JSON blobs are hashed in: object keys sorted by
 * UTF-16 code unit, no whitespace, org.json's string escaping and number formatting.
 */
final class EvolveObjects {
    static final String CORRUPT = "EVOLVE_OBJECT_CORRUPT";
    static final String MISSING = "EVOLVE_OBJECT_MISSING";
    static final Pattern ID = Pattern.compile("[0-9a-f]{64}");
    /** Inline contents larger than this are refused; shell APKs come in by path ({@link #putFile}). */
    static final int MAX_INLINE = 4 * 1024 * 1024;

    /** A store failure with a stable code in its message ({@code CODE:detail}). */
    static final class StoreException extends IOException {
        private static final long serialVersionUID = 1L;
        final String code;
        StoreException(String code, String detail) { super(code + ":" + detail); this.code = code; }
    }

    final File root;

    EvolveObjects(File root) { this.root = root; }

    static boolean isId(String value) { return value != null && ID.matcher(value).matches(); }

    File path(String id) {
        if (!isId(id)) throw new IllegalArgumentException("EVOLVE_OBJECT_ID_INVALID");
        return new File(new File(root, id.substring(0, 2)), id.substring(2));
    }

    boolean has(String id) { return isId(id) && path(id).isFile(); }

    /** Stores bytes; returns their id. */
    String put(byte[] bytes) throws IOException {
        String id = sha256(bytes);
        File target = path(id);
        if (target.isFile() && verifies(target, id)) return id;
        File dir = target.getParentFile();
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) throw new IOException("EVOLVE_STORE_UNWRITABLE:" + dir);
        File tmp = new File(dir, ".tmp-" + UUID.randomUUID());
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(bytes);
            out.getFD().sync();
        }
        move(tmp, target);
        return id;
    }

    /** Stores a file by streaming it (shell APKs); returns its id. The source is left in place. */
    String putFile(File source) throws IOException {
        if (!source.isFile()) throw new StoreException("EVOLVE_PATH_MISSING", source.getPath());
        File staging = new File(root, ".tmp-" + UUID.randomUUID());
        if (!root.isDirectory() && !root.mkdirs() && !root.isDirectory()) throw new IOException("EVOLVE_STORE_UNWRITABLE:" + root);
        MessageDigest digest = digest();
        try (InputStream in = new FileInputStream(source); FileOutputStream out = new FileOutputStream(staging)) {
            byte[] buffer = new byte[1 << 16];
            int n;
            while ((n = in.read(buffer)) != -1) { digest.update(buffer, 0, n); out.write(buffer, 0, n); }
            out.getFD().sync();
        } catch (IOException failed) {
            staging.delete();
            throw failed;
        }
        String id = hex(digest.digest());
        File target = path(id);
        if (target.isFile() && verifies(target, id)) { staging.delete(); return id; }
        File dir = target.getParentFile();
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) { staging.delete(); throw new IOException("EVOLVE_STORE_UNWRITABLE:" + dir); }
        move(staging, target);
        return id;
    }

    String putJson(JSONObject value) throws IOException { return put(canonical(value).getBytes(StandardCharsets.UTF_8)); }

    /** Reads and verifies an object. */
    byte[] get(String id) throws IOException {
        File file = path(id);
        if (!file.isFile()) throw new StoreException(MISSING, id);
        byte[] bytes = Files.readAllBytes(file.toPath());
        if (!sha256(bytes).equals(id)) throw new StoreException(CORRUPT, id);
        return bytes;
    }

    JSONObject getJson(String id) throws IOException {
        byte[] bytes = get(id);
        try { return new JSONObject(new String(bytes, StandardCharsets.UTF_8)); }
        catch (Exception notJson) { throw new StoreException(CORRUPT, id); }
    }

    String getText(String id) throws IOException { return new String(get(id), StandardCharsets.UTF_8); }

    /** The verified file of a large object (shell APK), for a lane that hands a path on. */
    File verifiedFile(String id) throws IOException {
        File file = path(id);
        if (!file.isFile()) throw new StoreException(MISSING, id);
        if (!verifies(file, id)) throw new StoreException(CORRUPT, id);
        return file;
    }

    long size(String id) { File file = path(id); return file.isFile() ? file.length() : -1; }

    private static boolean verifies(File file, String id) {
        try (InputStream in = new FileInputStream(file)) {
            MessageDigest digest = digest();
            byte[] buffer = new byte[1 << 16];
            int n;
            while ((n = in.read(buffer)) != -1) digest.update(buffer, 0, n);
            return hex(digest.digest()).equals(id);
        } catch (IOException unreadable) {
            return false;
        }
    }

    private static void move(File from, File to) throws IOException {
        try { Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (AtomicMoveNotSupportedException sameDirAlways) { Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING); }
        catch (IOException failed) { from.delete(); throw failed; }
    }

    /** Writes a small file atomically (tmp → sync → rename): HEAD, refs, outbox entries. */
    static void writeAtomic(File target, byte[] bytes) throws IOException {
        File dir = target.getAbsoluteFile().getParentFile();
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) throw new IOException("EVOLVE_STORE_UNWRITABLE:" + dir);
        File tmp = new File(dir, "." + target.getName() + ".tmp-" + UUID.randomUUID());
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(bytes);
            out.getFD().sync();
        }
        move(tmp, target);
    }

    // ------------------------------------------------------------------ hashing and canonical JSON

    static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    static String sha256(byte[] bytes) { return hex(digest().digest(bytes)); }

    static String sha256(String text) { return sha256(text.getBytes(StandardCharsets.UTF_8)); }

    static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
        return out.toString();
    }

    /** Canonical JSON text: sorted keys, compact. */
    static String canonical(Object value) {
        StringBuilder out = new StringBuilder();
        write(out, value, 0);
        return out.toString();
    }

    private static void write(StringBuilder out, Object value, int depth) {
        if (depth > 64) throw new IllegalArgumentException("EVOLVE_JSON_TOO_DEEP");
        if (value == null || value == JSONObject.NULL) { out.append("null"); return; }
        if (value instanceof JSONObject object) {
            List<String> keys = new ArrayList<>();
            for (Iterator<String> it = object.keys(); it.hasNext(); ) keys.add(it.next());
            Collections.sort(keys);
            out.append('{');
            for (int i = 0; i < keys.size(); i++) {
                if (i > 0) out.append(',');
                quote(out, keys.get(i)).append(':');
                write(out, object.opt(keys.get(i)), depth + 1);
            }
            out.append('}');
            return;
        }
        if (value instanceof JSONArray array) {
            out.append('[');
            for (int i = 0; i < array.length(); i++) {
                if (i > 0) out.append(',');
                write(out, array.opt(i), depth + 1);
            }
            out.append(']');
            return;
        }
        if (value instanceof String text) { quote(out, text); return; }
        if (value instanceof Boolean) { out.append(value); return; }
        if (value instanceof Number number) { out.append(number(number)); return; }
        throw new IllegalArgumentException("EVOLVE_JSON_TYPE:" + value.getClass().getSimpleName());
    }

    /**
     * Our own escaping, not {@code JSONObject.quote}: Android's and the JDK org.json's differ (Android escapes
     * {@code /}), and an id must not depend on which one ran. Only {@code "}, {@code \} and controls are escaped.
     */
    private static StringBuilder quote(StringBuilder out, String text) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                case '\b': out.append("\\b"); break;
                case '\f': out.append("\\f"); break;
                default:
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
            }
        }
        return out.append('"');
    }

    /** Integral values print as integers (1.0 → 1); others as the shortest plain decimal. */
    private static String number(Number number) {
        if (number instanceof Integer || number instanceof Long || number instanceof Short || number instanceof Byte) return number.toString();
        java.math.BigDecimal decimal;
        if (number instanceof java.math.BigDecimal big) decimal = big;
        else if (number instanceof java.math.BigInteger big) decimal = new java.math.BigDecimal(big);
        else {
            double d = number.doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) throw new IllegalArgumentException("EVOLVE_JSON_NUMBER");
            decimal = java.math.BigDecimal.valueOf(d);
        }
        decimal = decimal.stripTrailingZeros();
        if (decimal.signum() == 0) return "0";
        return decimal.scale() <= 0 ? decimal.toBigIntegerExact().toString() : decimal.toPlainString();
    }
}
