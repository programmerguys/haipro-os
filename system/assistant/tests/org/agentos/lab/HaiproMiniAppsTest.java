package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/** HaiPro mini-app library: publish/version/rollback/archive, HTML checks, per-app storage limits and isolation. */
public final class HaiproMiniAppsTest {
    private static int checks;
    static final AtomicLong clock = new AtomicLong(1_800_000_000_000L);
    static final String HTML = "<!doctype html><html><body><h1>Focus</h1><script>haipro.storage.get('k')</script></body></html>";

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    interface Action { void run() throws Exception; }

    static void rejects(String code, Action action) throws Exception {
        try { action.run(); }
        catch (IllegalArgumentException | IllegalStateException | SecurityException expected) {
            check(code.equals(expected.getMessage()), "Expected " + code + " but got " + expected.getMessage());
            return;
        }
        throw new AssertionError("Expected rejection " + code);
    }

    static MiniAppStore store(File dir) throws Exception { return new MiniAppStore(MiniAppStore.directory(dir), clock::get); }
    static JSONObject publish(MiniAppStore store, String slug, String html) throws Exception {
        clock.addAndGet(1000);
        return store.publish(new JSONObject().put("slug", slug).put("title", "Focus timer").put("html", html)).getJSONObject("app");
    }

    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("haipro-miniapps").toFile();
        try {
            publishing(new File(root, "publish"));
            htmlChecks(new File(root, "html"));
            chunkedUpload(new File(root, "upload"));
            storage(new File(root, "storage"));
            recovery(new File(root, "recovery"));
            controlSurface(new File(root, "control"));
            bundledExample();
        } finally {
            HaiproWorkItemsTest.deleteTree(root);
        }
        System.out.println("HaiproMiniAppsTest passed (" + checks + " checks)");
    }

    static void publishing(File dir) throws Exception {
        MiniAppStore store = store(dir);
        JSONObject v1 = publish(store, "focus-timer", HTML);
        check(v1.getInt("version") == 1 && !v1.getBoolean("archived") && v1.getString("sha256").length() == 64 && v1.getJSONArray("versions").length() == 1, "First publish is version 1");
        File app = new File(dir, "ma-focus-timer.json");
        check(app.isFile() && PosixFilePermissions.toString(Files.getPosixFilePermissions(app.toPath())).equals("rw-------"), "App file is owner-only");
        check(PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.toPath())).equals("rwx------"), "Mini-app directory is owner-only");
        JSONObject v2 = store.publish(new JSONObject().put("slug", "focus-timer").put("html", HTML.replace("Focus", "Deep work")).put("subtitle", "25 minute blocks")
                .put("note", "Rename").put("expectedVersion", 1)).getJSONObject("app");
        check(v2.getInt("version") == 2 && v2.getString("title").equals("Focus timer") && v2.getString("subtitle").equals("25 minute blocks"), "Publish increments version and keeps the title");
        rejects("MINIAPP_STALE", () -> store.publish(new JSONObject().put("slug", "focus-timer").put("html", HTML).put("expectedVersion", 1)));
        rejects("MINIAPP_STALE", () -> store.publish(new JSONObject().put("slug", "new-app").put("title", "x").put("html", HTML).put("expectedVersion", 3)));
        check(store.publish(new JSONObject().put("slug", "guarded").put("title", "G").put("html", HTML).put("expectedVersion", 0)).getJSONObject("app").getInt("version") == 1, "expectedVersion 0 creates");
        JSONObject read = store.read(new JSONObject().put("slug", "focus-timer"));
        check(read.getInt("version") == 2 && read.getString("html").contains("Deep work"), "Read returns the current HTML");
        check(store.read(new JSONObject().put("slug", "focus-timer").put("version", 1)).getString("html").contains("Focus</h1>"), "Read an older version");
        // Rollback republishes old HTML as a new version.
        JSONObject rolled = store.rollback(new JSONObject().put("slug", "focus-timer").put("toVersion", 1)).getJSONObject("app");
        JSONArray versions = rolled.getJSONArray("versions");
        check(rolled.getInt("version") == 3 && versions.getJSONObject(2).getInt("rolledBackFrom") == 1
                && versions.getJSONObject(2).getString("sha256").equals(versions.getJSONObject(0).getString("sha256")), "Rollback creates version 3 from version 1");
        check(store.read(new JSONObject().put("slug", "focus-timer")).getString("html").equals(HTML), "Rolled-back HTML is current");
        rejects("MINIAPP_ALREADY_CURRENT", () -> store.rollback(new JSONObject().put("slug", "focus-timer").put("toVersion", 3)));
        rejects("MINIAPP_VERSION_NOT_FOUND", () -> store.rollback(new JSONObject().put("slug", "focus-timer").put("toVersion", 9)));
        rejects("MINIAPP_VERSION_INVALID", () -> store.rollback(new JSONObject().put("slug", "focus-timer").put("toVersion", 0)));
        for (int i = 0; i < 6; i++) publish(store, "focus-timer", HTML + "<!-- " + i + " -->");
        JSONObject kept = store.read(new JSONObject().put("slug", "focus-timer"));
        check(kept.getInt("version") == 9 && kept.getJSONObject("app").getJSONArray("versions").length() == MiniAppStore.MAX_VERSIONS
                && kept.getJSONObject("app").getJSONArray("versions").getJSONObject(0).getInt("version") == 5, "Only the last versions are kept");
        rejects("MINIAPP_VERSION_NOT_FOUND", () -> store.read(new JSONObject().put("slug", "focus-timer").put("version", 1)));
        // Archive hides from the default list; a new publish restores the app.
        publish(store, "habit-log", HTML);
        check(store.list(new JSONObject()).getInt("count") == 3, "Three live apps");
        JSONObject archived = store.archive(new JSONObject().put("slug", "habit-log")).getJSONObject("app");
        check(archived.getBoolean("archived"), "Archive");
        check(store.archive(new JSONObject().put("slug", "habit-log")).getBoolean("unchanged"), "Archive is idempotent");
        check(store.list(new JSONObject()).getInt("count") == 2 && store.list(new JSONObject().put("includeArchived", true)).getInt("count") == 3, "Archived apps hidden by default");
        JSONObject listed = store.list(new JSONObject()).getJSONArray("apps").getJSONObject(0);
        check(!listed.has("html") && !listed.has("versions") && listed.has("title"), "List carries metadata only");
        check(!store.archive(new JSONObject().put("slug", "habit-log").put("archived", false)).getJSONObject("app").getBoolean("archived"), "Unarchive");
        store.archive(new JSONObject().put("slug", "habit-log"));
        check(!publish(store, "habit-log", HTML).getBoolean("archived"), "Publishing restores an archived app");
        rejects("MINIAPP_NOT_FOUND", () -> store.read(new JSONObject().put("slug", "missing")));
        rejects("MINIAPP_TITLE_REQUIRED", () -> store.publish(new JSONObject().put("slug", "untitled").put("html", HTML)));
        rejects("UNSUPPORTED_PARAMETER", () -> store.publish(new JSONObject().put("slug", "x-app").put("title", "x").put("html", HTML).put("version", 7)));
        for (String bad : new String[]{"A-app", "a", "1app", "app_", "app-", "a--b", "../x", "x".repeat(29)})
            rejects("MINIAPP_SLUG_INVALID", () -> store.publish(new JSONObject().put("slug", bad).put("title", "x").put("html", HTML)));
        // Restart: the directory is the index.
        MiniAppStore restarted = store(dir);
        check(restarted.list(new JSONObject().put("includeArchived", true)).getInt("count") == 3
                && restarted.read(new JSONObject().put("slug", "focus-timer")).getInt("version") == 9, "Restart restores every app and version");
        while (restarted.list(new JSONObject().put("includeArchived", true)).getInt("count") < MiniAppStore.MAX_APPS)
            publish(restarted, "app-" + restarted.list(new JSONObject().put("includeArchived", true)).getInt("count"), HTML);
        rejects("MINIAPP_CAPACITY", () -> restarted.publish(new JSONObject().put("slug", "one-more").put("title", "x").put("html", HTML)));
    }

    static void htmlChecks(File dir) throws Exception {
        MiniAppStore store = store(dir);
        String[][] cases = {
                {"<IFRAME src=x>", "MINIAPP_HTML_FORBIDDEN_FRAME"},
                {"<frameset><frame src=a>", "MINIAPP_HTML_FORBIDDEN_FRAME"},
                {"<object data=x>", "MINIAPP_HTML_FORBIDDEN_EMBED"},
                {"<embed src=x>", "MINIAPP_HTML_FORBIDDEN_EMBED"},
                {"<base href=x>", "MINIAPP_HTML_FORBIDDEN_BASE"},
                {"<img src=\"HTTP://example.com/a.png\">", "MINIAPP_HTML_INSECURE_URL"},
                {"fetch('http://example.com')", "MINIAPP_HTML_INSECURE_URL"},
                {"<meta http-equiv=\"refresh\" content=\"0\">", "MINIAPP_HTML_FORBIDDEN_META"},
                {"bad\u0000byte", "MINIAPP_HTML_CONTROL_CHARACTER"},
        };
        for (String[] c : cases) rejects(c[1], () -> store.publish(new JSONObject().put("slug", "bad-app").put("title", "x").put("html", "<p>ok</p>" + c[0])));
        rejects("MINIAPP_HTML_REQUIRED", () -> store.publish(new JSONObject().put("slug", "bad-app").put("title", "x").put("html", 42)));
        rejects("MINIAPP_HTML_REQUIRED", () -> store.publish(new JSONObject().put("slug", "bad-app").put("title", "x").put("html", " \n ")));
        String limit = "<p>" + "a".repeat(MiniAppStore.MAX_HTML_BYTES - 3);
        check(store.publish(new JSONObject().put("slug", "big-app").put("title", "x").put("html", limit)).getJSONObject("app").getInt("bytes") == MiniAppStore.MAX_HTML_BYTES, "Exactly 256 KiB is accepted");
        rejects("MINIAPP_HTML_TOO_LARGE", () -> store.publish(new JSONObject().put("slug", "big-app").put("title", "x").put("html", limit + "a")));
        // The size limit counts UTF-8 bytes, not characters.
        String wide = "中".repeat(MiniAppStore.MAX_HTML_BYTES / 3 + 1);
        rejects("MINIAPP_HTML_TOO_LARGE", () -> store.publish(new JSONObject().put("slug", "wide-app").put("title", "x").put("html", wide)));
        check(store.publish(new JSONObject().put("slug", "safe-app").put("title", "x").put("html", "<a href=\"https://example.com\">ok</a>\n\t")).getJSONObject("app").getInt("version") == 1, "https links, newlines and tabs pass");
        check(store.list(new JSONObject()).getInt("count") == 2, "Rejected publishes leave nothing behind");
    }

    /** Pages above the 48,000-character request fence arrive in chunks and publish by uploadId. */
    static void chunkedUpload(File dir) throws Exception {
        MiniAppStore store = store(dir);
        String page = "<!doctype html><p>" + "x".repeat(200 * 1024) + "</p>";
        String id = null;
        int chunks = 0;
        for (int at = 0; at < page.length(); at += MiniAppStore.MAX_CHUNK) {
            JSONObject spec = new JSONObject().put("chunk", page.substring(at, Math.min(page.length(), at + MiniAppStore.MAX_CHUNK)));
            if (id != null) spec.put("uploadId", id);
            JSONObject progress = store.upload(spec);
            id = progress.getString("uploadId");
            chunks++;
            check(progress.getInt("chunks") == chunks && id.matches("up_[0-9a-f]{24}"), "Upload progress");
        }
        final String uploadId = id;
        rejects("MINIAPP_HTML_REQUIRED", () -> store.publish(new JSONObject().put("slug", "big-page").put("title", "Big").put("uploadId", uploadId).put("html", HTML)));
        JSONObject app = store.publish(new JSONObject().put("slug", "big-page").put("title", "Big").put("uploadId", uploadId)).getJSONObject("app");
        check(app.getInt("bytes") == page.length() && store.read(new JSONObject().put("slug", "big-page")).getString("html").equals(page), "Chunked publish stores the whole page");
        rejects("MINIAPP_UPLOAD_NOT_FOUND", () -> store.publish(new JSONObject().put("slug", "big-page").put("uploadId", uploadId)));
        rejects("MINIAPP_UPLOAD_CHUNK_TOO_LARGE", () -> store.upload(new JSONObject().put("chunk", "x".repeat(MiniAppStore.MAX_CHUNK + 1))));
        rejects("MINIAPP_UPLOAD_CHUNK_INVALID", () -> store.upload(new JSONObject().put("chunk", "")));
        rejects("MINIAPP_UPLOAD_NOT_FOUND", () -> store.upload(new JSONObject().put("uploadId", "up_000000000000000000000000").put("chunk", "x")));
        rejects("MINIAPP_UPLOAD_NOT_FOUND", () -> store.upload(new JSONObject().put("uploadId", "../x").put("chunk", "x")));
        rejects("UNSUPPORTED_PARAMETER", () -> store.upload(new JSONObject().put("chunk", "x").put("slug", "big-page")));
        // An upload past 256 KiB is dropped.
        String over = store.upload(new JSONObject().put("chunk", "y".repeat(MiniAppStore.MAX_CHUNK))).getString("uploadId");
        for (int i = 0; i < 7; i++) store.upload(new JSONObject().put("uploadId", over).put("chunk", "y".repeat(MiniAppStore.MAX_CHUNK)));
        rejects("MINIAPP_HTML_TOO_LARGE", () -> store.upload(new JSONObject().put("uploadId", over).put("chunk", "y".repeat(MiniAppStore.MAX_CHUNK))));
        rejects("MINIAPP_UPLOAD_NOT_FOUND", () -> store.upload(new JSONObject().put("uploadId", over).put("chunk", "y")));
        // A failed HTML check keeps the upload, so the Agent can see why without re-sending.
        String bad = store.upload(new JSONObject().put("chunk", "<iframe>")).getString("uploadId");
        rejects("MINIAPP_HTML_FORBIDDEN_FRAME", () -> store.publish(new JSONObject().put("slug", "bad-page").put("title", "x").put("uploadId", bad)));
        check(store.upload(new JSONObject().put("uploadId", bad).put("chunk", " ")).getInt("chunks") == 2, "Rejected publish keeps the upload");
        // At most four open uploads; idle ones expire.
        for (int i = 0; i < 3; i++) store.upload(new JSONObject().put("chunk", "z"));
        rejects("MINIAPP_UPLOAD_CAPACITY", () -> store.upload(new JSONObject().put("chunk", "z")));
        clock.addAndGet(MiniAppStore.UPLOAD_TTL_MS + 1);
        rejects("MINIAPP_UPLOAD_NOT_FOUND", () -> store.publish(new JSONObject().put("slug", "bad-page").put("title", "x").put("uploadId", bad)));
        check(store.upload(new JSONObject().put("chunk", "z")).getInt("chunks") == 1, "Expired uploads free their slots");
    }

    static void storage(File dir) throws Exception {
        MiniAppStore store = store(dir);
        publish(store, "alpha", HTML);
        publish(store, "beta", HTML);
        JSONObject set = store.storageSet(new JSONObject().put("slug", "alpha").put("key", "sessions").put("value", "[1,2,3]"));
        check(set.getInt("keys") == 1 && set.getInt("usedBytes") == "sessions".length() + "[1,2,3]".length(), "Set reports usage");
        File storageFile = new File(dir, "ms-alpha.json");
        check(storageFile.isFile() && PosixFilePermissions.toString(Files.getPosixFilePermissions(storageFile.toPath())).equals("rw-------"), "Storage file is owner-only and separate");
        JSONObject got = store.storageGet(new JSONObject().put("slug", "alpha").put("key", "sessions"));
        check(got.getBoolean("found") && got.getString("value").equals("[1,2,3]"), "Get returns the stored value");
        // Isolation: the same key in another app is a different entry.
        JSONObject other = store.storageGet(new JSONObject().put("slug", "beta").put("key", "sessions"));
        check(!other.getBoolean("found") && other.isNull("value"), "Apps never see each other's keys");
        store.storageSet(new JSONObject().put("slug", "beta").put("key", "sessions").put("value", "beta-only"));
        check(store.storageGet(new JSONObject().put("slug", "alpha").put("key", "sessions")).getString("value").equals("[1,2,3]"), "A write in one app leaves the other untouched");
        store.storageSet(new JSONObject().put("slug", "alpha").put("key", "pref:theme").put("value", "mono"));
        JSONObject listed = store.storageList(new JSONObject().put("slug", "alpha").put("prefix", "pref:"));
        check(listed.getInt("count") == 1 && listed.getJSONArray("keys").getJSONObject(0).getString("key").equals("pref:theme")
                && !listed.getJSONArray("keys").getJSONObject(0).has("value") && listed.getJSONObject("limits").getInt("valueBytes") == MiniAppStore.MAX_VALUE_BYTES, "List keys by prefix without values");
        check(store.storageDelete(new JSONObject().put("slug", "alpha").put("key", "pref:theme")).getBoolean("deleted"), "Delete");
        check(!store.storageDelete(new JSONObject().put("slug", "alpha").put("key", "pref:theme")).getBoolean("deleted"), "Delete is idempotent");
        // Limits: value size, key count, total bytes.
        check(store.storageSet(new JSONObject().put("slug", "alpha").put("key", "max").put("value", "v".repeat(MiniAppStore.MAX_VALUE_BYTES))).getInt("keys") == 2, "128 KiB value accepted");
        rejects("MINIAPP_STORAGE_VALUE_TOO_LARGE", () -> store.storageSet(new JSONObject().put("slug", "alpha").put("key", "big").put("value", "v".repeat(MiniAppStore.MAX_VALUE_BYTES + 1))));
        rejects("MINIAPP_STORAGE_VALUE_INVALID", () -> store.storageSet(new JSONObject().put("slug", "alpha").put("key", "n").put("value", 5)));
        for (int i = 0; i < 6; i++) store.storageSet(new JSONObject().put("slug", "alpha").put("key", "blob" + i).put("value", "v".repeat(MiniAppStore.MAX_VALUE_BYTES)));
        rejects("MINIAPP_STORAGE_FULL", () -> store.storageSet(new JSONObject().put("slug", "alpha").put("key", "blob6").put("value", "v".repeat(MiniAppStore.MAX_VALUE_BYTES))));
        check(!store.storageGet(new JSONObject().put("slug", "alpha").put("key", "blob6")).getBoolean("found"), "A rejected write is not stored");
        // beta already holds "sessions"; fill it to exactly MAX_KEYS.
        for (int i = 0; i < MiniAppStore.MAX_KEYS - 1; i++) store.storageSet(new JSONObject().put("slug", "beta").put("key", "k" + i).put("value", "x"));
        rejects("MINIAPP_STORAGE_KEYS_FULL", () -> store.storageSet(new JSONObject().put("slug", "beta").put("key", "one-too-many").put("value", "x")));
        check(store.storageSet(new JSONObject().put("slug", "beta").put("key", "k0").put("value", "overwrite")).getInt("keys") == MiniAppStore.MAX_KEYS, "Overwriting an existing key is allowed at the key limit");
        for (String bad : new String[]{"", "has space", "a/b", "k".repeat(129), "中"})
            rejects("MINIAPP_STORAGE_KEY_INVALID", () -> store.storageGet(new JSONObject().put("slug", "alpha").put("key", bad)));
        rejects("MINIAPP_NOT_FOUND", () -> store.storageGet(new JSONObject().put("slug", "gamma").put("key", "k")));
        rejects("UNSUPPORTED_PARAMETER", () -> store.storageGet(new JSONObject().put("slug", "alpha").put("key", "k").put("path", "/etc")));
        // Archived apps keep data readable but refuse writes.
        store.archive(new JSONObject().put("slug", "alpha"));
        rejects("MINIAPP_ARCHIVED", () -> store.storageSet(new JSONObject().put("slug", "alpha").put("key", "x").put("value", "y")));
        rejects("MINIAPP_ARCHIVED", () -> store.storageDelete(new JSONObject().put("slug", "alpha").put("key", "sessions")));
        check(store.storageGet(new JSONObject().put("slug", "alpha").put("key", "sessions")).getBoolean("found"), "Archived data stays readable");
        // Publishing a new version never touches storage; a restart restores it.
        publish(store, "beta", HTML + "<!-- v2 -->");
        MiniAppStore restarted = store(dir);
        check(restarted.storageGet(new JSONObject().put("slug", "beta").put("key", "k0")).getString("value").equals("overwrite"), "Storage survives publish and restart");
    }

    static void recovery(File dir) throws Exception {
        MiniAppStore store = store(dir);
        publish(store, "good-app", HTML);
        publish(store, "bad-app", HTML);
        store.storageSet(new JSONObject().put("slug", "good-app").put("key", "k").put("value", "v"));
        Files.write(new File(dir, "ma-bad-app.json").toPath(), "{oops".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(dir, "ms-good-app.json").toPath(), "{oops".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(dir, "notes.json").toPath(), "{}".getBytes(StandardCharsets.UTF_8));
        MiniAppStore recovered = store(dir);
        check(recovered.list(new JSONObject()).getInt("count") == 1, "A damaged app file is preserved and skipped");
        String[] preserved = dir.list((d, name) -> name.startsWith("ma-bad-app.invalid-"));
        check(preserved != null && preserved.length == 1, "Damaged app preserved beside the store");
        check(!recovered.storageGet(new JSONObject().put("slug", "good-app").put("key", "k")).getBoolean("found"), "Damaged storage starts empty");
        check(recovered.storageSet(new JSONObject().put("slug", "good-app").put("key", "k").put("value", "fresh")).getInt("keys") == 1, "Storage writable after recovery");
        Path mismatched = new File(dir, "ma-other-app.json").toPath();
        Files.write(mismatched, new JSONObject().put("version", 1).put("app", new JSONObject().put("slug", "good-app")).put("versions", new JSONArray()).toString().getBytes(StandardCharsets.UTF_8));
        check(store(dir).list(new JSONObject()).getInt("count") == 1, "A file whose slug does not match its name is ignored");
    }

    static void controlSurface(File dir) throws Exception {
        HaiproAssetsTest.Memory memory = new HaiproAssetsTest.Memory();
        WorkItemStore items = new WorkItemStore(memory, clock::get);
        RemoteNodeBridge remote = new RemoteNodeBridge(() -> null, name -> null, new HaiproAssetsTest.Memory(), (m, u, h, b) -> { throw new java.io.IOException("offline"); }, clock::get, items);
        HaiproControl control = new HaiproControl(items, new HeartbeatEvaluator(items, ZoneId.of("UTC")), remote, (s, f) -> new JSONObject(),
                null, store(dir), ZoneId.of("UTC"));
        JSONObject published = control.control(new JSONObject().put("op", "haipro").put("action", "miniapps/publish").put("slug", "notes").put("title", "Notes").put("html", HTML));
        check(published.getJSONObject("app").getInt("version") == 1, "miniapps/publish");
        control.control(new JSONObject().put("action", "miniapps/publish").put("slug", "notes").put("html", HTML + " "));
        check(control.control(new JSONObject().put("action", "miniapps/list")).getInt("count") == 1, "miniapps/list");
        String upload = control.control(new JSONObject().put("action", "miniapps/upload").put("chunk", HTML)).getString("uploadId");
        check(control.control(new JSONObject().put("action", "miniapps/publish").put("slug", "chunked").put("title", "C").put("uploadId", upload))
                .getJSONObject("app").getInt("version") == 1, "miniapps/upload then publish");
        check(control.control(new JSONObject().put("action", "miniapps/read").put("slug", "notes")).getInt("version") == 2, "miniapps/read");
        check(control.control(new JSONObject().put("action", "miniapps/rollback").put("slug", "notes").put("toVersion", 1)).getJSONObject("app").getInt("version") == 3, "miniapps/rollback");
        control.control(new JSONObject().put("action", "miniapps/storage/set").put("slug", "notes").put("key", "draft").put("value", "hello"));
        check(control.control(new JSONObject().put("action", "miniapps/storage/get").put("slug", "notes").put("key", "draft")).getString("value").equals("hello"), "miniapps/storage/get");
        check(control.control(new JSONObject().put("action", "miniapps/storage/list").put("slug", "notes")).getInt("count") == 1, "miniapps/storage/list");
        check(control.control(new JSONObject().put("action", "miniapps/storage/delete").put("slug", "notes").put("key", "draft")).getBoolean("deleted"), "miniapps/storage/delete");
        check(control.control(new JSONObject().put("action", "miniapps/archive").put("slug", "notes")).getJSONObject("app").getBoolean("archived"), "miniapps/archive");
        rejects("ASSETS_UNAVAILABLE", () -> control.control(new JSONObject().put("action", "assets/places/list")));
        rejects("HAIPRO_ACTION_INVALID", () -> control.control(new JSONObject().put("action", "miniapps/delete")));
        // The GUI may read and use storage; publishing, rollback and archive stay with the Agent.
        check(HaiproControl.GUI_MINIAPP_OPERATIONS.contains("storage/set") && HaiproControl.GUI_MINIAPP_OPERATIONS.contains("read")
                && !HaiproControl.GUI_MINIAPP_OPERATIONS.contains("publish") && !HaiproControl.GUI_MINIAPP_OPERATIONS.contains("rollback")
                && !HaiproControl.GUI_MINIAPP_OPERATIONS.contains("archive") && !HaiproControl.GUI_MINIAPP_OPERATIONS.contains("upload"), "GUI operation allowlist");
        for (String operation : HaiproControl.GUI_MINIAPP_OPERATIONS) check(HaiproControl.ACTIONS.contains("miniapps/" + operation), "GUI operation " + operation + " is a broker action");
    }

    /** The bundled example passes the same checks an Agent publish does. */
    static void bundledExample() throws Exception {
        File example = new File("flavors/haipro/miniapps/focus-timer.html");
        check(example.isFile(), "Bundled focus-timer example exists");
        String html = new String(Files.readAllBytes(example.toPath()), StandardCharsets.UTF_8);
        check(MiniAppStore.html(html).equals(html) && html.contains("haipro.storage"), "Bundled example passes the HTML checks and uses haipro.storage");
    }
}
