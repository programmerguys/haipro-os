// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Fusion's own saved items (contract §0.2 D4, §3.5 FM-4): text the user selected in another app, links and files
 * shared to Taku, and whole screens. Notebook keeps only screenshots and cannot be written from outside, so this
 * store stands beside it; the -1 page's 收藏 tab reads both ({@link FusionSavedUnion}).
 *
 * <ul>
 *   <li><b>Layout.</b> The index is {@code HaiproStateFile("fusion-saved")} ({@code <haipro>/fusion-saved.json},
 *       temporary file, fsync, rename); each item's body (the full text, or the file's bytes) is
 *       {@code <haipro>/fusion-saved/<id>}, owner read/write only. A body is written before the index names it and
 *       removed after the index forgets it, so a crash leaves at most an orphan body, which the next start sweeps.</li>
 *   <li><b>Limits.</b> 2000 items, 25 MiB per item, 512 MiB in all. Over the count or the total the add answers
 *       {@code SAVED_FULL}; one item over 25 MiB answers {@code SAVED_TOO_LARGE}. Nothing old is ever dropped to
 *       make room.</li>
 *   <li><b>Files come only from the caller's staging directory</b> (TakuAgent's {@code cache/fusion-share/}): the
 *       path must be absolute and normal (no {@code ..}), lie strictly below a staging root, and no component below
 *       that root may be a symbolic link; the file itself must be a regular file. It is copied in (never moved
 *       across owners), then the staged copy is deleted.</li>
 *   <li><b>Index size.</b> The index keeps a short preview (200 code points), the title (120) and the note (≤ 500
 *       chars); the full text is in the body. HaiproStateFile caps the index at 4 MiB, which 2000 items fit unless
 *       nearly every one carries a maximal CJK note; past that cap the add answers {@code SAVED_FULL} too.</li>
 *   <li><b>Duplicates.</b> The same kind with the same SHA-256 (file bytes, link URL or text) is stored once: a
 *       second add refreshes {@code savedAt} and answers {@code duplicate: true}.</li>
 * </ul>
 */
final class FusionSavedStore {
    static final int VERSION = 1;
    static final String NAME = "fusion-saved";
    static final int MAX_ITEMS = 2000;
    static final long MAX_ITEM_BYTES = 25L * 1024 * 1024, MAX_TOTAL_BYTES = 512L * 1024 * 1024;
    /** Longest text body (chars). The text menu sends at most 8000 and marks a longer selection {@code cut}. */
    static final int MAX_TEXT_CHARS = 20_000;
    static final int PREVIEW_CODE_POINTS = 200, TITLE_CODE_POINTS = 120, NOTE_CHARS = 500, LABEL_CHARS = 120;
    static final int MAX_READ_BYTES = 192 * 1024;
    static final Set<String> KINDS = Set.of("text", "link", "file", "image", "screen");
    static final Set<String> FILE_KINDS = Set.of("file", "image", "screen");
    static final Pattern ID = Pattern.compile("s-[0-9a-f]{16}");
    private static final Pattern URL = Pattern.compile("https?://[^\\s]{1,2040}", Pattern.CASE_INSENSITIVE);
    private static final Pattern PACKAGE = Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+){0,15}");
    private static final Pattern MIME = Pattern.compile("[a-z0-9][a-z0-9.+-]{0,63}/[a-z0-9*][a-z0-9.+*-]{0,63}");
    /** TakuAgent's staging root for a path on the phone: {@code /data/user/<n>/…} or {@code /data/data/…}. */
    private static final Pattern PHONE_STAGING = Pattern.compile("^(/data/user/\\d{1,4}|/data/data)/org\\.agentos\\.agent/cache/fusion-share(/|$)");

    static final String FULL = "SAVED_FULL", TOO_LARGE = "SAVED_TOO_LARGE", NOT_FOUND = "SAVED_NOT_FOUND",
            PATH_INVALID = "SAVED_PATH_INVALID", FILE_UNAVAILABLE = "SAVED_FILE_UNAVAILABLE", INVALID = "FUSION_ARGUMENT_INVALID",
            STORE_FAILED = "SAVED_STORE_FAILED";

    /** The phone's staging root for a requested path, or null when it is not below one. */
    static final Function<Path, Path> PHONE_ROOTS = path -> {
        Matcher m = PHONE_STAGING.matcher(path.toString());
        return m.find() ? Path.of(m.group(1), "org.agentos.agent", "cache", "fusion-share") : null;
    };

    private final HaiproStateFile index;
    private final File bodies;
    private final Function<Path, Path> stagingRoot;
    private final LongSupplier clock;
    private final int maxItems;
    private final long maxItemBytes, maxTotalBytes;
    /** id → index entry, newest first after every change. */
    private final Map<String, JSONObject> items = new LinkedHashMap<>();
    private long totalBytes;

    FusionSavedStore(File haiproDirectory) throws IOException { this(haiproDirectory, PHONE_ROOTS, System::currentTimeMillis); }

    FusionSavedStore(File haiproDirectory, Function<Path, Path> stagingRoot, LongSupplier clock) throws IOException {
        this(haiproDirectory, stagingRoot, clock, MAX_ITEMS, MAX_ITEM_BYTES, MAX_TOTAL_BYTES);
    }

    /** Host tests pass smaller limits; the broker always runs with the contract's. */
    FusionSavedStore(File haiproDirectory, Function<Path, Path> stagingRoot, LongSupplier clock, int maxItems,
                     long maxItemBytes, long maxTotalBytes) throws IOException {
        this.maxItems = maxItems;
        this.maxItemBytes = maxItemBytes;
        this.maxTotalBytes = maxTotalBytes;
        this.index = new HaiproStateFile(haiproDirectory, NAME, VERSION);
        this.bodies = new File(haiproDirectory, NAME);
        this.stagingRoot = stagingRoot;
        this.clock = clock;
        if (!bodies.isDirectory() && !bodies.mkdirs()) throw new IOException(STORE_FAILED);
        HaiproStateFile.owner(bodies, "rwx------");
        load();
    }

    private void load() throws IOException {
        JSONObject state;
        try { state = index.load(); } catch (Exception unreadable) { throw new IOException(STORE_FAILED, unreadable); }
        if (state != null) {
            JSONArray list = state.optJSONArray("items");
            if (list != null) for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.optJSONObject(i);
                if (item == null || !ID.matcher(item.optString("id")).matches()) continue;
                File body = new File(bodies, item.optString("id"));
                if (!body.isFile()) continue;          // body lost: the entry cannot be served
                items.put(item.optString("id"), item);
                totalBytes += item.optLong("bytes");
            }
        }
        sort();
        // Orphans: bodies the index never named (a crash between body and index) and half-copied parts.
        File[] files = bodies.listFiles();
        if (files != null) for (File file : files) if (!items.containsKey(file.getName())) delete(file);
    }

    // ---- add ----------------------------------------------------------------------------------------------------

    /** {@code fusion/saved/add}: {@code {item, duplicate}}. */
    JSONObject add(JSONObject spec) throws Exception {
        String kind = string(spec, "kind", 16, true);
        if (!KINDS.contains(kind)) throw new IllegalArgumentException(INVALID);
        for (String key : keys(spec)) if (!Set.of("kind", "text", "url", "path", "title", "note", "sourcePackage",
                "sourceLabel", "mime", "name", "cut").contains(key)) throw new IllegalArgumentException(INVALID);
        JSONObject item = new JSONObject().put("kind", kind);
        String title = clip(string(spec, "title", 4000, false), TITLE_CODE_POINTS);
        String note = string(spec, "note", NOTE_CHARS, false);
        String sourcePackage = string(spec, "sourcePackage", 200, false);
        if (sourcePackage != null && !PACKAGE.matcher(sourcePackage).matches()) throw new IllegalArgumentException(INVALID);
        String sourceLabel = clip(string(spec, "sourceLabel", 4000, false), LABEL_CHARS);
        if (spec.has("cut") && !(spec.get("cut") instanceof Boolean)) throw new IllegalArgumentException(INVALID);
        put(item, "note", note == null ? null : note.trim());
        put(item, "sourcePackage", sourcePackage);
        put(item, "sourceLabel", sourceLabel);
        if (spec.optBoolean("cut")) item.put("cut", true);

        if (FILE_KINDS.contains(kind)) {
            if (spec.has("text") || spec.has("url")) throw new IllegalArgumentException(INVALID);
            Path source = staged(string(spec, "path", 4096, true));
            String mime = string(spec, "mime", 128, false);
            if (mime != null && !MIME.matcher(mime.toLowerCase(Locale.ROOT)).matches()) throw new IllegalArgumentException(INVALID);
            String name = clip(string(spec, "name", 1000, false), TITLE_CODE_POINTS);
            if (name == null) name = source.getFileName().toString();
            put(item, "mime", mime == null ? null : mime.toLowerCase(Locale.ROOT));
            item.put("name", name);
            item.put("title", title == null || title.isBlank() ? name : title);
            return commitFile(item, source);
        }
        if (spec.has("path") || spec.has("mime") || spec.has("name")) throw new IllegalArgumentException(INVALID);
        String text = string(spec, "text", MAX_TEXT_CHARS, kind.equals("text"));
        if (text != null && text.isBlank()) {
            if (kind.equals("text")) throw new IllegalArgumentException(INVALID);
            text = null;
        }
        String identity;
        if (kind.equals("link")) {
            String url = string(spec, "url", 2048, true).trim();
            if (!URL.matcher(url).matches()) throw new IllegalArgumentException(INVALID);
            item.put("url", url);
            item.put("title", title == null || title.isBlank() ? host(url) : title);
            identity = url;
        } else {
            if (spec.has("url")) throw new IllegalArgumentException(INVALID);
            item.put("title", title == null || title.isBlank() ? firstLine(text) : title);
            identity = text;
        }
        String body = text == null ? "" : text;
        if (!body.isEmpty()) item.put("preview", clip(body.replaceAll("\\s+", " ").trim(), PREVIEW_CODE_POINTS));
        return commitBytes(item, body.getBytes(StandardCharsets.UTF_8), sha256(identity.getBytes(StandardCharsets.UTF_8)));
    }

    private JSONObject commitBytes(JSONObject item, byte[] body, String sha) throws Exception {
        if (body.length > maxItemBytes) throw new IllegalStateException(TOO_LARGE);
        String id = newId();
        File part = new File(bodies, "." + id + ".part");
        try {
            try (FileOutputStream out = new FileOutputStream(part)) {
                HaiproStateFile.owner(part, "rw-------");
                out.write(body);
                out.getFD().sync();
            }
            return commit(id, item, part, body.length, sha);
        } finally {
            delete(part);
        }
    }

    private JSONObject commitFile(JSONObject item, Path source) throws Exception {
        long size;
        try { size = Files.readAttributes(source, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).size(); }
        catch (IOException gone) { throw new IllegalStateException(FILE_UNAVAILABLE); }
        if (size > maxItemBytes) throw new IllegalStateException(TOO_LARGE);
        synchronized (this) { checkRoom(size); }
        String id = newId();
        File part = new File(bodies, "." + id + ".part");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long copied = 0;
        // Copied outside the lock (25 MiB must not stall list); the commit re-checks every limit.
        try {
            try (SeekableByteChannel in = Files.newByteChannel(source, Set.<OpenOption>of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
                 InputStream stream = Channels.newInputStream(in);
                 FileOutputStream out = new FileOutputStream(part)) {
                HaiproStateFile.owner(part, "rw-------");
                byte[] buffer = new byte[64 * 1024];
                for (int n; (n = stream.read(buffer)) > 0; ) {
                    copied += n;
                    if (copied > maxItemBytes) throw new IllegalStateException(TOO_LARGE);
                    digest.update(buffer, 0, n);
                    out.write(buffer, 0, n);
                }
                out.getFD().sync();
            } catch (IOException unreadable) {
                throw new IllegalStateException(FILE_UNAVAILABLE);
            }
            JSONObject result = commit(id, item, part, copied, HexFormat.of().formatHex(digest.digest()));
            consume(source);
            return result;
        } finally {
            delete(part);
        }
    }

    /** Under the lock: dedupe, limits, rename the part into place, then the index. */
    private synchronized JSONObject commit(String id, JSONObject item, File part, long bytes, String sha) throws Exception {
        String kind = item.getString("kind");
        long now = clock.getAsLong();
        for (JSONObject existing : items.values()) {
            if (existing.optString("kind").equals(kind) && existing.optString("sha256").equals(sha)) {
                JSONObject before = new JSONObject(existing.toString());
                existing.put("savedAt", now);
                if (item.has("note") && !item.optString("note").isEmpty()) existing.put("note", item.getString("note"));
                sort();
                try { save(); } catch (Exception failed) { existing.put("savedAt", before.optLong("savedAt")); existing.put("note", before.opt("note")); sort(); throw failed; }
                return new JSONObject().put("item", publicItem(existing)).put("duplicate", true);
            }
        }
        checkRoom(bytes);
        item.put("id", id).put("sha256", sha).put("bytes", bytes).put("savedAt", now).put("createdAt", now);
        File body = new File(bodies, id);
        if (!part.renameTo(body)) throw new IOException(STORE_FAILED);
        HaiproStateFile.owner(body, "rw-------");
        items.put(id, item);
        totalBytes += bytes;
        sort();
        try {
            save();
        } catch (Exception failed) {
            items.remove(id);
            totalBytes -= bytes;
            delete(body);
            throw failed;
        }
        return new JSONObject().put("item", publicItem(item)).put("duplicate", false);
    }

    private void checkRoom(long bytes) {
        if (items.size() >= maxItems || totalBytes + bytes > maxTotalBytes) throw new IllegalStateException(FULL);
    }

    private void save() throws Exception {
        JSONArray list = new JSONArray();
        for (JSONObject item : items.values()) list.put(item);
        try {
            index.save(new JSONObject().put("version", VERSION).put("items", list));
        } catch (IOException failed) {
            throw new IllegalStateException("STATE_STORE_FULL".equals(failed.getMessage()) ? FULL : STORE_FAILED);
        }
    }

    // ---- staged paths -------------------------------------------------------------------------------------------

    /**
     * The staged file a caller named, or {@code SAVED_PATH_INVALID}: absolute, normal, strictly below a staging
     * root, no symbolic link below that root, a regular file.
     */
    Path staged(String raw) {
        if (raw == null || !raw.startsWith("/") || raw.indexOf('\0') >= 0) throw new IllegalArgumentException(PATH_INVALID);
        Path path;
        try { path = Path.of(raw); } catch (RuntimeException malformed) { throw new IllegalArgumentException(PATH_INVALID); }
        if (!path.normalize().equals(path)) throw new IllegalArgumentException(PATH_INVALID);
        Path root = stagingRoot.apply(path);
        if (root == null || !path.startsWith(root) || path.getNameCount() <= root.getNameCount())
            throw new IllegalArgumentException(PATH_INVALID);
        Path current = root;
        for (int i = root.getNameCount(); i < path.getNameCount(); i++) {
            current = current.resolve(path.getName(i).toString());
            if (Files.isSymbolicLink(current)) throw new IllegalArgumentException(PATH_INVALID);
        }
        try {
            if (!Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isRegularFile())
                throw new IllegalArgumentException(PATH_INVALID);
        } catch (IOException missing) {
            throw new IllegalStateException(FILE_UNAVAILABLE);
        }
        return path;
    }

    /** Deletes the staged file and its per-share directory once it is empty (never the staging root). */
    private void consume(Path source) {
        try {
            Files.deleteIfExists(source);
            Path parent = source.getParent(), root = stagingRoot.apply(source);
            if (parent != null && root != null && !parent.equals(root) && parent.startsWith(root)) {
                try (var left = Files.list(parent)) { if (left.findAny().isEmpty()) Files.deleteIfExists(parent); }
            }
        } catch (IOException | RuntimeException ignored) {
            // The caller sweeps its own staging directory too.
        }
    }

    // ---- read side ----------------------------------------------------------------------------------------------

    /** Items matching [query] (case-insensitive substring of title, note, source, URL, name or the full text) and [kind], newest first. */
    synchronized List<JSONObject> query(String query, String kind) throws Exception {
        String needle = query == null || query.isBlank() ? null : query.trim().toLowerCase(Locale.ROOT);
        List<JSONObject> out = new ArrayList<>();
        for (JSONObject item : items.values()) {
            if (kind != null && !kind.equals(item.optString("kind"))) continue;
            if (needle != null && !matches(item, needle)) continue;
            out.add(publicItem(item));
        }
        return out;
    }

    private boolean matches(JSONObject item, String needle) {
        for (String key : new String[] {"title", "note", "sourceLabel", "sourcePackage", "url", "name", "preview"})
            if (item.optString(key).toLowerCase(Locale.ROOT).contains(needle)) return true;
        String kind = item.optString("kind");
        if (!kind.equals("text") && !kind.equals("link")) return false;
        try {
            return new String(Files.readAllBytes(new File(bodies, item.optString("id")).toPath()), StandardCharsets.UTF_8)
                    .toLowerCase(Locale.ROOT).contains(needle);
        } catch (IOException unreadable) {
            return false;
        }
    }

    /** {@code fusion/saved/get}: the item, with the full {@code text} for text and links. */
    synchronized JSONObject get(String id) throws Exception {
        JSONObject item = require(id);
        JSONObject out = publicItem(item);
        String kind = item.optString("kind");
        if (kind.equals("text") || kind.equals("link")) out.put("text", bodyText(item));
        return out;
    }

    /** {@code fusion/saved/read}: the text, or a base64 chunk of a file's bytes from [offset]. */
    synchronized JSONObject read(String id, long offset, int maxBytes) throws Exception {
        JSONObject item = require(id);
        String kind = item.optString("kind");
        JSONObject out = new JSONObject().put("id", id).put("kind", kind);
        if (!FILE_KINDS.contains(kind)) return out.put("text", bodyText(item));
        File body = new File(bodies, id);
        long size = body.length();
        if (offset < 0 || offset > size) throw new IllegalArgumentException(INVALID);
        int length = (int) Math.min(Math.min(maxBytes, MAX_READ_BYTES), size - offset);
        // RandomAccessFile, not a ByteBuffer: ByteBuffer.flip() links to a covariant override ART's android.jar lacks.
        byte[] bytes = new byte[length];
        int filled = 0;
        try (java.io.RandomAccessFile in = new java.io.RandomAccessFile(body, "r")) {
            in.seek(offset);
            for (int n; filled < length && (n = in.read(bytes, filled, length - filled)) > 0; ) filled += n;
        }
        if (filled < length) bytes = java.util.Arrays.copyOf(bytes, filled);
        return out.put("offset", offset).put("length", bytes.length).put("size", size)
                .put("eof", offset + bytes.length >= size).put("mime", item.optString("mime", "application/octet-stream"))
                .put("base64", Base64.getEncoder().encodeToString(bytes));
    }

    /** {@code fusion/saved/delete}: index first, then the body. */
    synchronized JSONObject delete(String id) throws Exception {
        JSONObject item = require(id);
        items.remove(id);
        totalBytes -= item.optLong("bytes");
        try {
            save();
        } catch (Exception failed) {
            items.put(id, item);
            totalBytes += item.optLong("bytes");
            sort();
            throw failed;
        }
        delete(new File(bodies, id));
        return new JSONObject().put("id", id).put("deleted", true);
    }

    /** The feed's {@code saved} section: {@code {count, latestAt}}. */
    synchronized JSONObject summary() throws Exception {
        long latest = 0;
        for (JSONObject item : items.values()) latest = Math.max(latest, item.optLong("savedAt"));
        return new JSONObject().put("count", items.size()).put("latestAt", latest);
    }

    synchronized long totalBytes() { return totalBytes; }

    synchronized int size() { return items.size(); }

    private JSONObject require(String id) {
        if (id == null || !ID.matcher(id).matches()) throw new IllegalArgumentException(INVALID);
        JSONObject item = items.get(id);
        if (item == null) throw new IllegalStateException(NOT_FOUND);
        return item;
    }

    private String bodyText(JSONObject item) throws IOException {
        return new String(Files.readAllBytes(new File(bodies, item.optString("id")).toPath()), StandardCharsets.UTF_8);
    }

    /** What callers see: the index entry without internal keys. */
    private static JSONObject publicItem(JSONObject item) throws Exception {
        JSONObject out = new JSONObject(item.toString());
        out.remove("createdAt");
        return out;
    }

    private void sort() {
        List<JSONObject> list = new ArrayList<>(items.values());
        list.sort((a, b) -> {
            int byTime = Long.compare(b.optLong("savedAt"), a.optLong("savedAt"));
            return byTime != 0 ? byTime : b.optString("id").compareTo(a.optString("id"));
        });
        items.clear();
        for (JSONObject item : list) items.put(item.optString("id"), item);
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private String newId() {
        String id;
        do { id = "s-" + String.format(Locale.ROOT, "%016x", ThreadLocalRandom.current().nextLong()); }
        while (items.containsKey(id) || new File(bodies, id).exists());
        return id;
    }

    static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static List<String> keys(JSONObject spec) {
        List<String> out = new ArrayList<>();
        for (java.util.Iterator<String> it = spec.keys(); it.hasNext(); ) out.add(it.next());
        return out;
    }

    /** A string argument ≤ [max] chars; null when absent and optional; anything else is invalid. */
    static String string(JSONObject spec, String key, int max, boolean required) {
        if (!spec.has(key) || spec.isNull(key)) {
            if (required) throw new IllegalArgumentException(INVALID);
            return null;
        }
        Object value = spec.opt(key);
        if (!(value instanceof String text) || text.length() > max) throw new IllegalArgumentException(INVALID);
        return text;
    }

    private static void put(JSONObject item, String key, String value) throws Exception {
        if (value != null && !value.isEmpty()) item.put(key, value);
    }

    static String clip(String value, int codePoints) {
        if (value == null) return null;
        String clean = value.replaceAll("[\\p{Cntrl}\\u2028\\u2029]+", " ").trim();
        if (clean.codePointCount(0, clean.length()) <= codePoints) return clean;
        return clean.substring(0, clean.offsetByCodePoints(0, codePoints - 1)).trim() + "…";
    }

    private static String firstLine(String text) {
        for (String line : text.split("\\R")) if (!line.isBlank()) return clip(line, TITLE_CODE_POINTS);
        return clip(text, TITLE_CODE_POINTS);
    }

    private static String host(String url) {
        String rest = url.replaceFirst("(?i)^https?://", "");
        int end = 0;
        while (end < rest.length() && "/?#".indexOf(rest.charAt(end)) < 0) end++;
        return clip(rest.substring(0, end), TITLE_CODE_POINTS);
    }

    private static void delete(File file) {
        if (file.exists() && !file.delete()) System.err.println("HaiPro Fusion saved: could not delete " + file.getName());
    }
}
