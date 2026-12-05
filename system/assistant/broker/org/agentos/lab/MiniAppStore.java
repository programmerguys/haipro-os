package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * HaiPro mini-app library: single-file HTML tools the Agent publishes and the owner opens in an isolated
 * WebView (the agent-app Mini Apps panel), each with its own small key-value store.
 *
 * <p>Layout under the store directory (owner-only, see {@link HaiproStateFile}):
 * <ul>
 *   <li>{@code ma-<slug>.json}: the app's metadata and its last {@link #MAX_VERSIONS} published versions.
 *       There is no shared index file, so one app's commit can never leave another app inconsistent;
 *       the directory listing is the index.</li>
 *   <li>{@code ms-<slug>.json}: the app's key-value storage, separate from its code so a large storage
 *       write never rewrites the HTML history and a publish never touches user data.</li>
 * </ul>
 *
 * <p>Every publish increments {@code version}; {@code rollback} republishes an older version's HTML as a
 * new version (history only moves forward). {@code archive} hides an app from the panel without losing
 * its code or data; publishing again restores it.
 *
 * <p>A request on the open-access provider is capped at 48,000 characters, below the 256 KiB HTML limit, so
 * larger pages arrive in pieces: {@code upload} appends chunks of at most {@link #MAX_CHUNK} characters to
 * an in-memory upload ({@code uploadId}) and {@code publish} takes that {@code uploadId} in place of
 * {@code html}. Uploads are bounded in size, count and age and are never persisted.
 *
 * <p>HTML safety checks are a first, static line of defense; the real boundary is the renderer, which
 * blocks all network loads, file and content access and exposes only {@code haipro.storage} bound to
 * the app's own slug.
 */
final class MiniAppStore {
    static final int VERSION = 1;
    static final int MAX_HTML_BYTES = 256 * 1024, MAX_VERSIONS = 5, MAX_APPS = 64;
    static final int MAX_TITLE = 80, MAX_SUBTITLE = 160, MAX_NOTE = 300;
    static final int MAX_VALUE_BYTES = 128 * 1024, MAX_KEYS = 256, MAX_STORAGE_BYTES = 1024 * 1024, MAX_KEY = 128;
    static final String SLUG = "[a-z][a-z0-9-]{1,27}", STORAGE_KEY = "[A-Za-z0-9_.:-]{1,128}";
    static final String APP_PREFIX = "ma-", STORAGE_PREFIX = "ms-";
    static final int MAX_CHUNK = 32_000, MAX_UPLOADS = 4;
    static final long UPLOAD_TTL_MS = 10 * 60_000L;

    /** Forbidden markup, matched case-insensitively against the HTML source, with the error each raises. */
    static final String[][] FORBIDDEN = {
            {"<iframe", "MINIAPP_HTML_FORBIDDEN_FRAME"},
            {"<frame", "MINIAPP_HTML_FORBIDDEN_FRAME"},
            {"<object", "MINIAPP_HTML_FORBIDDEN_EMBED"},
            {"<embed", "MINIAPP_HTML_FORBIDDEN_EMBED"},
            {"<base", "MINIAPP_HTML_FORBIDDEN_BASE"},
            {"http://", "MINIAPP_HTML_INSECURE_URL"},
            {"http-equiv", "MINIAPP_HTML_FORBIDDEN_META"},
    };

    /** Opens the persistence for one state file name (tests may substitute memory). */
    interface Files {
        ProactiveEventBus.Persistence open(String name) throws Exception;
        List<String> names() throws Exception;
    }

    /** Owner-only files in one directory. */
    static Files directory(File directory) throws Exception {
        if (!directory.isDirectory() && !directory.mkdirs()) throw new java.io.IOException("STATE_STORE_UNAVAILABLE");
        HaiproStateFile.owner(directory, "rwx------");
        return new Files() {
            public ProactiveEventBus.Persistence open(String name) throws Exception { return new HaiproStateFile(directory, name, VERSION); }
            public List<String> names() {
                List<String> out = new ArrayList<>();
                String[] listed = directory.list();
                if (listed != null) for (String file : listed) if (file.endsWith(".json")) out.add(file.substring(0, file.length() - 5));
                return out;
            }
        };
    }

    private final Files files;
    private final LongSupplier clock;
    private final Map<String, ProactiveEventBus.Persistence> appFiles = new HashMap<>(), storageFiles = new HashMap<>();
    private final Map<String, JSONObject> apps = new HashMap<>(), storage = new HashMap<>();
    private final Map<String, Upload> uploads = new HashMap<>();
    private final java.security.SecureRandom random = new java.security.SecureRandom();

    /** One in-progress chunked HTML upload. */
    private static final class Upload {
        final StringBuilder html = new StringBuilder();
        long touchedAt;
        int chunks;
    }

    MiniAppStore(Files files, LongSupplier clock) throws Exception {
        this.files = files;
        this.clock = clock;
        for (String name : files.names()) {
            if (!name.startsWith(APP_PREFIX) || !name.substring(APP_PREFIX.length()).matches(SLUG)) continue;
            String slug = name.substring(APP_PREFIX.length());
            ProactiveEventBus.Persistence persistence = files.open(name);
            JSONObject loaded = persistence.load();
            if (loaded == null) continue;
            JSONObject app = loaded.optJSONObject("app");
            if (app == null || !slug.equals(app.optString("slug")) || loaded.optJSONArray("versions") == null) {
                System.err.println("HaiPro mini app " + slug + " is malformed and was skipped");
                continue;
            }
            appFiles.put(slug, persistence);
            apps.put(slug, loaded);
        }
    }

    // ---------------------------------------------------------------- validation

    static String slug(Object raw) {
        if (!(raw instanceof String value) || !value.matches(SLUG) || value.endsWith("-") || value.contains("--"))
            throw new IllegalArgumentException("MINIAPP_SLUG_INVALID");
        return value;
    }

    static int version(Object raw) {
        if (!(raw instanceof Number n) || n.doubleValue() != n.intValue() || n.intValue() < 1) throw new IllegalArgumentException("MINIAPP_VERSION_INVALID");
        return n.intValue();
    }

    /** An optimistic-concurrency guard: the version the caller last saw, 0 for "no app yet". */
    static int expected(Object raw) {
        if (!(raw instanceof Number n) || n.doubleValue() != n.intValue() || n.intValue() < 0) throw new IllegalArgumentException("MINIAPP_VERSION_INVALID");
        return n.intValue();
    }

    /** Size, encoding and static content checks. Returns the HTML unchanged when it passes. */
    static String html(Object raw) {
        if (!(raw instanceof String value) || value.isBlank()) throw new IllegalArgumentException("MINIAPP_HTML_REQUIRED");
        if (value.getBytes(StandardCharsets.UTF_8).length > MAX_HTML_BYTES) throw new IllegalArgumentException("MINIAPP_HTML_TOO_LARGE");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 && c != '\n' && c != '\r' && c != '\t') throw new IllegalArgumentException("MINIAPP_HTML_CONTROL_CHARACTER");
        }
        String lower = value.toLowerCase(Locale.ROOT);
        for (String[] rule : FORBIDDEN) if (lower.contains(rule[0])) throw new IllegalArgumentException(rule[1]);
        return value;
    }

    static String sha256(String text) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        StringBuilder out = new StringBuilder();
        for (byte b : digest) out.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return out.toString();
    }

    private JSONObject document(String slug) {
        JSONObject doc = apps.get(slug);
        if (doc == null) throw new IllegalArgumentException("MINIAPP_NOT_FOUND");
        return doc;
    }

    /** Mutate a copy of one app document, persist it, then publish it. */
    private JSONObject commitApp(String slug, JSONObject next) throws Exception {
        ProactiveEventBus.Persistence persistence = appFiles.get(slug);
        if (persistence == null) persistence = files.open(APP_PREFIX + slug);
        persistence.save(next);
        appFiles.put(slug, persistence);
        apps.put(slug, next);
        return next;
    }

    private static JSONObject meta(JSONObject doc) throws Exception {
        JSONObject app = new JSONObject(doc.getJSONObject("app").toString());
        JSONArray versions = doc.getJSONArray("versions");
        JSONArray available = new JSONArray();
        for (int i = 0; i < versions.length(); i++) {
            JSONObject v = versions.getJSONObject(i);
            available.put(new JSONObject().put("version", v.getInt("version")).put("publishedAt", v.getLong("publishedAt"))
                    .put("bytes", v.getInt("bytes")).put("sha256", v.getString("sha256")).put("note", v.optString("note"))
                    .put("rolledBackFrom", v.optInt("rolledBackFrom", 0)));
        }
        return app.put("versions", available);
    }

    private static JSONObject addVersion(JSONObject next, String html, String note, int rolledBackFrom, long now) throws Exception {
        JSONObject app = next.getJSONObject("app");
        int version = app.optInt("version") + 1;
        JSONObject entry = new JSONObject().put("version", version).put("html", html).put("publishedAt", now)
                .put("bytes", html.getBytes(StandardCharsets.UTF_8).length).put("sha256", sha256(html)).put("note", note);
        if (rolledBackFrom > 0) entry.put("rolledBackFrom", rolledBackFrom);
        JSONArray versions = next.getJSONArray("versions");
        versions.put(entry);
        while (versions.length() > MAX_VERSIONS) versions.remove(0);
        app.put("version", version).put("archived", false).put("updatedAt", now)
                .put("bytes", entry.getInt("bytes")).put("sha256", entry.getString("sha256"));
        return entry;
    }

    // ---------------------------------------------------------------- chunked upload

    /**
     * Append one chunk. Without {@code uploadId} a new upload starts (at most {@link #MAX_UPLOADS} open at
     * once; uploads idle for {@link #UPLOAD_TTL_MS} are dropped). Returns the id and the bytes so far.
     */
    synchronized JSONObject upload(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("uploadId", "chunk"));
        long now = clock.getAsLong();
        uploads.values().removeIf(u -> now - u.touchedAt > UPLOAD_TTL_MS);
        if (!(spec.opt("chunk") instanceof String chunk) || chunk.isEmpty()) throw new IllegalArgumentException("MINIAPP_UPLOAD_CHUNK_INVALID");
        if (chunk.length() > MAX_CHUNK) throw new IllegalArgumentException("MINIAPP_UPLOAD_CHUNK_TOO_LARGE");
        String id;
        Upload upload;
        if (spec.has("uploadId")) {
            id = uploadId(spec.opt("uploadId"));
            upload = uploads.get(id);
            if (upload == null) throw new IllegalArgumentException("MINIAPP_UPLOAD_NOT_FOUND");
        } else {
            if (uploads.size() >= MAX_UPLOADS) throw new IllegalStateException("MINIAPP_UPLOAD_CAPACITY");
            byte[] bytes = new byte[12];
            random.nextBytes(bytes);
            StringBuilder hex = new StringBuilder("up_");
            for (byte b : bytes) hex.append(String.format(Locale.ROOT, "%02x", b & 0xff));
            id = hex.toString();
            upload = new Upload();
            uploads.put(id, upload);
        }
        int total = upload.html.toString().getBytes(StandardCharsets.UTF_8).length + chunk.getBytes(StandardCharsets.UTF_8).length;
        if (total > MAX_HTML_BYTES) {
            uploads.remove(id);
            throw new IllegalArgumentException("MINIAPP_HTML_TOO_LARGE");
        }
        upload.html.append(chunk);
        upload.chunks++;
        upload.touchedAt = now;
        return new JSONObject().put("uploadId", id).put("bytes", total).put("chunks", upload.chunks)
                .put("expiresAt", now + UPLOAD_TTL_MS);
    }

    static String uploadId(Object raw) {
        if (!(raw instanceof String id) || !id.matches("up_[0-9a-f]{24}")) throw new IllegalArgumentException("MINIAPP_UPLOAD_NOT_FOUND");
        return id;
    }

    /** The HTML of a publish: inline {@code html}, or a finished upload (consumed only when the publish commits). */
    private String publishHtml(JSONObject spec) {
        if (spec.has("html") == spec.has("uploadId")) throw new IllegalArgumentException("MINIAPP_HTML_REQUIRED");
        if (spec.has("html")) return html(spec.opt("html"));
        Upload upload = uploads.get(uploadId(spec.opt("uploadId")));
        if (upload == null || clock.getAsLong() - upload.touchedAt > UPLOAD_TTL_MS) throw new IllegalArgumentException("MINIAPP_UPLOAD_NOT_FOUND");
        return html(upload.html.toString());
    }

    // ---------------------------------------------------------------- app operations

    /**
     * Publish a new version. Creates the app on first publish; {@code expectedVersion} (optional) guards
     * against overwriting a version the caller has not seen ({@code MINIAPP_STALE}).
     */
    synchronized JSONObject publish(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("slug", "title", "subtitle", "html", "uploadId", "note", "expectedVersion"));
        String slug = slug(spec.opt("slug"));
        String html = publishHtml(spec);
        String note = PersonalAssetStore.text(spec.opt("note"), MAX_NOTE, false, "MINIAPP_FIELD_INVALID");
        JSONObject current = apps.get(slug);
        long now = clock.getAsLong();
        JSONObject next;
        if (current == null) {
            if (apps.size() >= MAX_APPS) throw new IllegalStateException("MINIAPP_CAPACITY");
            if (spec.has("expectedVersion") && expected(spec.opt("expectedVersion")) != 0) throw new IllegalStateException("MINIAPP_STALE");
            next = new JSONObject().put("version", VERSION).put("versions", new JSONArray()).put("app", new JSONObject()
                    .put("slug", slug).put("version", 0).put("createdAt", now)
                    .put("title", PersonalAssetStore.text(spec.opt("title"), MAX_TITLE, true, "MINIAPP_TITLE_REQUIRED"))
                    .put("subtitle", PersonalAssetStore.text(spec.opt("subtitle"), MAX_SUBTITLE, false, "MINIAPP_FIELD_INVALID")));
        } else {
            next = new JSONObject(current.toString());
            JSONObject app = next.getJSONObject("app");
            if (spec.has("expectedVersion") && expected(spec.opt("expectedVersion")) != app.getInt("version")) throw new IllegalStateException("MINIAPP_STALE");
            if (spec.has("title")) app.put("title", PersonalAssetStore.text(spec.opt("title"), MAX_TITLE, true, "MINIAPP_TITLE_REQUIRED"));
            if (spec.has("subtitle")) app.put("subtitle", PersonalAssetStore.text(spec.opt("subtitle"), MAX_SUBTITLE, false, "MINIAPP_FIELD_INVALID"));
        }
        addVersion(next, html, note, 0, now);
        JSONObject committed = commitApp(slug, next);
        if (spec.has("uploadId")) uploads.remove(spec.getString("uploadId"));
        return new JSONObject().put("app", meta(committed));
    }

    synchronized JSONObject list(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("includeArchived"));
        boolean archived = PersonalAssetStore.flag(spec, "includeArchived");
        List<JSONObject> rows = new ArrayList<>();
        for (JSONObject doc : apps.values()) {
            if (doc.getJSONObject("app").optBoolean("archived") && !archived) continue;
            JSONObject row = meta(doc);
            row.remove("versions");
            rows.add(row);
        }
        rows.sort(Comparator.<JSONObject>comparingLong(a -> a.optLong("updatedAt")).reversed().thenComparing(a -> a.optString("slug")));
        return new JSONObject().put("apps", new JSONArray(rows)).put("count", rows.size());
    }

    /** Metadata plus the HTML of the current version, or of {@code version} while it is still kept. */
    synchronized JSONObject read(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("slug", "version"));
        JSONObject doc = document(slug(spec.opt("slug")));
        int wanted = spec.has("version") ? version(spec.opt("version")) : doc.getJSONObject("app").getInt("version");
        JSONObject found = find(doc, wanted);
        return new JSONObject().put("app", meta(doc)).put("version", wanted).put("html", found.getString("html"));
    }

    private static JSONObject find(JSONObject doc, int wanted) throws Exception {
        JSONArray versions = doc.getJSONArray("versions");
        for (int i = 0; i < versions.length(); i++) if (versions.getJSONObject(i).getInt("version") == wanted) return versions.getJSONObject(i);
        throw new IllegalArgumentException("MINIAPP_VERSION_NOT_FOUND");
    }

    synchronized JSONObject rollback(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("slug", "toVersion", "note"));
        String slug = slug(spec.opt("slug"));
        JSONObject doc = document(slug);
        int target = version(spec.opt("toVersion"));
        if (target == doc.getJSONObject("app").getInt("version")) throw new IllegalArgumentException("MINIAPP_ALREADY_CURRENT");
        JSONObject source = find(doc, target);
        String note = PersonalAssetStore.text(spec.opt("note"), MAX_NOTE, false, "MINIAPP_FIELD_INVALID");
        JSONObject next = new JSONObject(doc.toString());
        addVersion(next, source.getString("html"), note.isEmpty() ? "Rollback to version " + target : note, target, clock.getAsLong());
        return new JSONObject().put("app", meta(commitApp(slug, next)));
    }

    synchronized JSONObject archive(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("slug", "archived"));
        String slug = slug(spec.opt("slug"));
        boolean archived = !spec.has("archived") || PersonalAssetStore.flag(spec, "archived");
        JSONObject next = new JSONObject(document(slug).toString());
        JSONObject app = next.getJSONObject("app");
        if (app.optBoolean("archived") == archived) return new JSONObject().put("app", meta(next)).put("unchanged", true);
        app.put("archived", archived).put("updatedAt", clock.getAsLong());
        return new JSONObject().put("app", meta(commitApp(slug, next)));
    }

    // ---------------------------------------------------------------- per-app storage

    private JSONObject storageOf(String slug) throws Exception {
        JSONObject value = storage.get(slug);
        if (value != null) return value;
        ProactiveEventBus.Persistence persistence = files.open(STORAGE_PREFIX + slug);
        JSONObject loaded = persistence.load();
        if (loaded == null || loaded.optJSONObject("entries") == null) loaded = new JSONObject().put("version", VERSION).put("entries", new JSONObject());
        storageFiles.put(slug, persistence);
        storage.put(slug, loaded);
        return loaded;
    }

    private static int bytes(String key, String value) {
        return key.getBytes(StandardCharsets.UTF_8).length + value.getBytes(StandardCharsets.UTF_8).length;
    }

    private static int used(JSONObject entries) throws Exception {
        int total = 0;
        for (Iterator<String> it = entries.keys(); it.hasNext(); ) {
            String key = it.next();
            total += bytes(key, entries.getJSONObject(key).getString("value"));
        }
        return total;
    }

    static String storageKey(Object raw) {
        if (!(raw instanceof String key) || !key.matches(STORAGE_KEY)) throw new IllegalArgumentException("MINIAPP_STORAGE_KEY_INVALID");
        return key;
    }

    /** The app must exist; a write additionally needs it to be live (not archived). */
    private String storageApp(JSONObject spec, boolean write) {
        String slug = slug(spec.opt("slug"));
        JSONObject doc = document(slug);
        if (write && doc.optJSONObject("app").optBoolean("archived")) throw new IllegalStateException("MINIAPP_ARCHIVED");
        return slug;
    }

    synchronized JSONObject storageGet(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("slug", "key"));
        String slug = storageApp(spec, false);
        String key = storageKey(spec.opt("key"));
        JSONObject entry = storageOf(slug).getJSONObject("entries").optJSONObject(key);
        JSONObject out = new JSONObject().put("key", key).put("found", entry != null);
        if (entry != null) out.put("value", entry.getString("value")).put("updatedAt", entry.getLong("updatedAt"));
        else out.put("value", JSONObject.NULL);
        return out;
    }

    synchronized JSONObject storageSet(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("slug", "key", "value"));
        String slug = storageApp(spec, true);
        String key = storageKey(spec.opt("key"));
        if (!(spec.opt("value") instanceof String value)) throw new IllegalArgumentException("MINIAPP_STORAGE_VALUE_INVALID");
        if (value.getBytes(StandardCharsets.UTF_8).length > MAX_VALUE_BYTES) throw new IllegalArgumentException("MINIAPP_STORAGE_VALUE_TOO_LARGE");
        JSONObject current = storageOf(slug);
        JSONObject next = new JSONObject(current.toString());
        JSONObject entries = next.getJSONObject("entries");
        if (!entries.has(key) && entries.length() >= MAX_KEYS) throw new IllegalStateException("MINIAPP_STORAGE_KEYS_FULL");
        long now = clock.getAsLong();
        entries.put(key, new JSONObject().put("value", value).put("updatedAt", now));
        int total = used(entries);
        if (total > MAX_STORAGE_BYTES) throw new IllegalStateException("MINIAPP_STORAGE_FULL");
        storageFiles.get(slug).save(next);
        storage.put(slug, next);
        return new JSONObject().put("key", key).put("updatedAt", now).put("usedBytes", total).put("keys", entries.length());
    }

    synchronized JSONObject storageDelete(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("slug", "key"));
        String slug = storageApp(spec, true);
        String key = storageKey(spec.opt("key"));
        JSONObject next = new JSONObject(storageOf(slug).toString());
        boolean existed = next.getJSONObject("entries").remove(key) != null;
        if (existed) {
            storageFiles.get(slug).save(next);
            storage.put(slug, next);
        }
        return new JSONObject().put("key", key).put("deleted", existed);
    }

    synchronized JSONObject storageList(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("slug", "prefix"));
        String slug = storageApp(spec, false);
        String prefix = "";
        if (spec.has("prefix")) {
            if (!(spec.opt("prefix") instanceof String raw) || raw.length() > MAX_KEY || !raw.matches("[A-Za-z0-9_.:-]*"))
                throw new IllegalArgumentException("MINIAPP_STORAGE_KEY_INVALID");
            prefix = raw;
        }
        JSONObject entries = storageOf(slug).getJSONObject("entries");
        List<JSONObject> rows = new ArrayList<>();
        for (Iterator<String> it = entries.keys(); it.hasNext(); ) {
            String key = it.next();
            if (!key.startsWith(prefix)) continue;
            JSONObject entry = entries.getJSONObject(key);
            rows.add(new JSONObject().put("key", key).put("bytes", entry.getString("value").getBytes(StandardCharsets.UTF_8).length)
                    .put("updatedAt", entry.getLong("updatedAt")));
        }
        rows.sort(Comparator.comparing(r -> r.optString("key")));
        return new JSONObject().put("keys", new JSONArray(rows)).put("count", rows.size()).put("usedBytes", used(entries))
                .put("limits", new JSONObject().put("valueBytes", MAX_VALUE_BYTES).put("keys", MAX_KEYS).put("totalBytes", MAX_STORAGE_BYTES));
    }
}
