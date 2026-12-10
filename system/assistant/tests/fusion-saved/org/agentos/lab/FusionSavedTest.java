// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * FM-4 host test (contract §3.5 DoD): the saved store (five kinds, limits, staged-path rules, dedupe, crash
 * leftovers), the Notebook union (merge, paging, Notebook down or slow), the one-shot model call (concurrency,
 * cancel, timeout) and the group through {@link FusionActions} with its feed section.
 */
public final class FusionSavedTest {
    private static int checks;

    static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        checks++;
        System.out.println("  ok   " + message);
    }

    interface Body { void run() throws Exception; }

    static void rejects(String code, Body body) {
        try {
            body.run();
        } catch (Throwable t) {
            check(code.equals(t.getMessage()), "refused with " + code + " (got " + t + ")");
            return;
        }
        throw new AssertionError("expected " + code);
    }

    static File tempDir(String name) throws Exception {
        File dir = Files.createTempDirectory(name).toFile().getCanonicalFile();
        dir.deleteOnExit();
        return dir;
    }

    /** A store whose staging root is [stage] and whose clock is [now]. */
    static FusionSavedStore store(File haipro, File stage, AtomicLong now) throws Exception {
        Path root = stage.toPath();
        return new FusionSavedStore(haipro, p -> p.startsWith(root) ? root : null, now::get);
    }

    static File staged(File stage, String share, String name, byte[] bytes) throws Exception {
        File dir = new File(stage, share);
        dir.mkdirs();
        File file = new File(dir, name);
        Files.write(file.toPath(), bytes);
        return file;
    }

    public static void main(String[] args) throws Exception {
        kinds();
        limits();
        paths();
        dedupe();
        crashLeftovers();
        union();
        oneShot();
        oneShotPermits();
        group();
        System.out.println("FusionSavedTest: " + checks + " checks passed");
    }

    // ---- the five kinds ---------------------------------------------------------------------------------------------

    static void kinds() throws Exception {
        System.out.println("== five kinds: add, list, get, read, delete");
        File haipro = tempDir("fusion-saved"), stage = tempDir("fusion-share");
        AtomicLong now = new AtomicLong(1_000);
        FusionSavedStore s = store(haipro, stage, now);

        JSONObject text = s.add(new JSONObject().put("kind", "text").put("text", "It waits until you reach for it.\nSecond line")
                .put("sourcePackage", "com.android.chrome").put("sourceLabel", "Chrome").put("cut", true)).getJSONObject("item");
        check(text.getString("kind").equals("text") && text.getString("title").equals("It waits until you reach for it."), "text: title is the first line");
        check(text.getBoolean("cut") && text.getString("sourceLabel").equals("Chrome"), "text: cut flag and source kept");
        check(FusionSavedStore.ID.matcher(text.getString("id")).matches(), "text: id shape s-<16 hex>");
        check(!text.has("createdAt") && text.getLong("savedAt") == 1_000, "text: savedAt from the clock, no internal keys");
        check(s.get(text.getString("id")).getString("text").equals("It waits until you reach for it.\nSecond line"), "text: get returns the full text, verbatim");

        now.set(2_000);
        JSONObject link = s.add(new JSONObject().put("kind", "link").put("url", "https://example.com/essays/quiet-software")
                .put("text", "Quiet software https://example.com/essays/quiet-software")).getJSONObject("item");
        check(link.getString("title").equals("example.com") && link.getString("url").startsWith("https://"), "link: title falls back to the host");

        now.set(3_000);
        File pdf = staged(stage, "a1", "paper.pdf", "%PDF-1.7 fake".getBytes(StandardCharsets.UTF_8));
        JSONObject file = s.add(new JSONObject().put("kind", "file").put("path", pdf.getPath()).put("mime", "application/pdf")
                .put("note", "read later")).getJSONObject("item");
        check(file.getString("title").equals("paper.pdf") && file.getLong("bytes") == 13, "file: name and size");
        check(!pdf.exists() && !pdf.getParentFile().exists(), "file: the staged copy and its share directory are gone");
        File body = new File(new File(haipro, "fusion-saved"), file.getString("id"));
        check(body.isFile() && body.length() == 13, "file: body stored under fusion-saved/<id>");
        try {
            String mode = java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(body.toPath()));
            check(mode.equals("rw-------"), "file: body is owner read/write only (" + mode + ")");
        } catch (UnsupportedOperationException noPosix) { /* not a POSIX file system */ }

        now.set(4_000);
        File png = staged(stage, "a2", "IMG_1.png", new byte[] {(byte) 0x89, 'P', 'N', 'G', 1, 2, 3});
        JSONObject image = s.add(new JSONObject().put("kind", "image").put("path", png.getPath()).put("mime", "image/png")).getJSONObject("item");
        now.set(5_000);
        File shot = staged(stage, "a3", "screen.png", new byte[] {(byte) 0x89, 'P', 'N', 'G', 9, 9});
        JSONObject screen = s.add(new JSONObject().put("kind", "screen").put("path", shot.getPath()).put("title", "Chrome · quiet software")).getJSONObject("item");
        check(image.getString("mime").equals("image/png") && screen.getString("title").equals("Chrome · quiet software"), "image and screen saved");

        List<JSONObject> all = s.query(null, null);
        check(all.size() == 5, "list: five items");
        check(all.get(0).getString("id").equals(screen.getString("id")) && all.get(4).getString("id").equals(text.getString("id")), "list: newest first");
        check(s.query(null, "image").size() == 1 && s.query(null, "text").size() == 1, "list: kind filter");
        check(s.query("SECOND LINE", null).size() == 1, "search: case-insensitive match in the full text body");
        check(s.query("read later", null).size() == 1 && s.query("chrome", null).size() == 2, "search: note and source");
        check(s.query("nothing like this", null).isEmpty(), "search: no match is empty");

        JSONObject chunk = s.read(file.getString("id"), 5, 4);
        check(chunk.getInt("length") == 4 && !chunk.getBoolean("eof") && chunk.getLong("size") == 13, "read: a chunk of a file");
        check(new String(Base64.getDecoder().decode(chunk.getString("base64")), StandardCharsets.UTF_8).equals("1.7 "), "read: chunk bytes are exact");
        check(s.read(file.getString("id"), 0, 1 << 20).getBoolean("eof"), "read: whole file in one chunk is eof");
        check(s.read(link.getString("id"), 0, 10).getString("text").startsWith("Quiet software"), "read: text kinds return text");
        rejects("FUSION_ARGUMENT_INVALID", () -> s.read(file.getString("id"), 99, 4));

        check(s.summary().getInt("count") == 5 && s.summary().getLong("latestAt") == 5_000, "summary: count and latestAt");
        check(s.delete(image.getString("id")).getBoolean("deleted"), "delete: answers deleted");
        check(!new File(new File(haipro, "fusion-saved"), image.getString("id")).exists(), "delete: body removed");
        rejects("SAVED_NOT_FOUND", () -> s.get(image.getString("id")));
        rejects("FUSION_ARGUMENT_INVALID", () -> s.get("../fusion-saved.json"));

        FusionSavedStore reopened = store(haipro, stage, now);
        check(reopened.size() == 4 && reopened.get(text.getString("id")).getString("text").endsWith("Second line"), "reopen: the index survives a restart");

        rejects("FUSION_ARGUMENT_INVALID", () -> s.add(new JSONObject().put("kind", "note").put("text", "x")));
        rejects("FUSION_ARGUMENT_INVALID", () -> s.add(new JSONObject().put("kind", "text").put("text", "   ")));
        rejects("FUSION_ARGUMENT_INVALID", () -> s.add(new JSONObject().put("kind", "text")));
        rejects("FUSION_ARGUMENT_INVALID", () -> s.add(new JSONObject().put("kind", "link").put("url", "javascript:alert(1)")));
        rejects("FUSION_ARGUMENT_INVALID", () -> s.add(new JSONObject().put("kind", "text").put("text", "x").put("path", "/tmp/x")));
        rejects("FUSION_ARGUMENT_INVALID", () -> s.add(new JSONObject().put("kind", "text").put("text", "x").put("extra", 1)));
        rejects("FUSION_ARGUMENT_INVALID", () -> s.add(new JSONObject().put("kind", "text").put("text", "x").put("sourcePackage", "not a package")));
        rejects("FUSION_ARGUMENT_INVALID", () -> s.add(new JSONObject().put("kind", "text").put("text", "x".repeat(FusionSavedStore.MAX_TEXT_CHARS + 1))));
    }

    // ---- the three limits -------------------------------------------------------------------------------------------

    static void limits() throws Exception {
        System.out.println("== limits: 2000 items, 25 MiB each, 512 MiB in all");
        File haipro = tempDir("fusion-saved"), stage = tempDir("fusion-share");
        AtomicLong now = new AtomicLong(1);
        FusionSavedStore s = store(haipro, stage, now);
        for (int i = 0; i < FusionSavedStore.MAX_ITEMS; i++) {
            now.incrementAndGet();
            s.add(new JSONObject().put("kind", "text").put("text", "item " + i));
        }
        check(s.size() == 2000, "2000 items stored");
        rejects("SAVED_FULL", () -> s.add(new JSONObject().put("kind", "text").put("text", "one too many")));
        check(s.size() == 2000 && s.query("item 0", "text").size() >= 1, "nothing old was dropped to make room");
        check(s.add(new JSONObject().put("kind", "text").put("text", "item 7")).getBoolean("duplicate"), "a duplicate still answers when full (no new item)");

        File haipro2 = tempDir("fusion-saved"), stage2 = tempDir("fusion-share");
        FusionSavedStore big = store(haipro2, stage2, now);
        File huge = new File(new File(stage2, "b1"), "video.mp4");
        huge.getParentFile().mkdirs();
        try (RandomAccessFile raf = new RandomAccessFile(huge, "rw")) { raf.setLength(FusionSavedStore.MAX_ITEM_BYTES + 1); }
        rejects("SAVED_TOO_LARGE", () -> big.add(new JSONObject().put("kind", "file").put("path", huge.getPath())));
        check(huge.exists() && big.size() == 0, "an oversize file is refused and left for the caller");

        check(FusionSavedStore.MAX_ITEMS == 2000 && FusionSavedStore.MAX_ITEM_BYTES == 25L << 20
                && FusionSavedStore.MAX_TOTAL_BYTES == 512L << 20, "the broker's limits are the contract's: 2000 / 25 MiB / 512 MiB");
        // The total, with a store scaled down 1:65536 (512 MiB -> 8 KiB, 25 MiB -> 400 B) so the test writes no real half-gigabyte.
        Path root = stage2.toPath();
        FusionSavedStore small = new FusionSavedStore(tempDir("fusion-saved"), p -> p.startsWith(root) ? root : null, now::get, 2000, 400, 8192);
        int stored = 0;
        String refused = null;
        for (int i = 0; i < 30; i++) {
            byte[] bytes = new byte[392];
            bytes[0] = (byte) i;
            File f = staged(stage2, "t" + i, "part" + i + ".bin", bytes);
            try {
                small.add(new JSONObject().put("kind", "file").put("path", f.getPath()));
                stored++;
            } catch (IllegalStateException full) {
                refused = full.getMessage();
                check(f.exists(), "a refused file stays staged for the caller to clean");
                break;
            }
        }
        check(stored == 20 && "SAVED_FULL".equals(refused), "the item that would pass the total answers SAVED_FULL (" + stored + " stored)");
        check(small.totalBytes() <= 8192, "total stays within the limit");
        rejects("SAVED_FULL", () -> small.add(new JSONObject().put("kind", "text").put("text", "x".repeat(400))));
        rejects("SAVED_TOO_LARGE", () -> small.add(new JSONObject().put("kind", "text").put("text", "y".repeat(401))));
        for (JSONObject item : small.query(null, null)) small.delete(item.getString("id"));
        check(small.totalBytes() == 0 && small.size() == 0, "deleting everything frees every byte");
        check(small.add(new JSONObject().put("kind", "text").put("text", "room again")).getJSONObject("item").has("id"), "after deletes there is room again");
    }

    // ---- staged paths -----------------------------------------------------------------------------------------------

    static void paths() throws Exception {
        System.out.println("== staged paths: traversal, symbolic links, outside the staging root");
        File haipro = tempDir("fusion-saved"), stage = tempDir("fusion-share"), outside = tempDir("outside");
        FusionSavedStore s = store(haipro, stage, new AtomicLong(1));
        File secret = new File(outside, "secret.txt");
        Files.write(secret.toPath(), "secret".getBytes(StandardCharsets.UTF_8));
        File inside = staged(stage, "c1", "ok.txt", "ok".getBytes(StandardCharsets.UTF_8));

        rejects("SAVED_PATH_INVALID", () -> s.staged(secret.getPath()));
        rejects("SAVED_PATH_INVALID", () -> s.staged(stage.getPath() + "/c1/../../" + outside.getName() + "/secret.txt"));
        rejects("SAVED_PATH_INVALID", () -> s.staged("relative/ok.txt"));
        rejects("SAVED_PATH_INVALID", () -> s.staged(stage.getPath()));
        rejects("SAVED_PATH_INVALID", () -> s.staged(stage.getPath() + "/c1"));
        rejects("SAVED_PATH_INVALID", () -> s.staged(stage.getPath() + "/./c1/ok.txt"));
        rejects("SAVED_FILE_UNAVAILABLE", () -> s.staged(stage.getPath() + "/c1/missing.txt"));
        check(s.staged(inside.getPath()).equals(inside.toPath()), "a regular file below the root is accepted");

        Path linkFile = new File(stage, "c1/link.txt").toPath();
        Files.createSymbolicLink(linkFile, secret.toPath());
        rejects("SAVED_PATH_INVALID", () -> s.staged(linkFile.toString()));
        Path linkDir = new File(stage, "c2").toPath();
        Files.createSymbolicLink(linkDir, outside.toPath());
        rejects("SAVED_PATH_INVALID", () -> s.staged(linkDir + "/secret.txt"));
        rejects("SAVED_PATH_INVALID", () -> s.add(new JSONObject().put("kind", "file").put("path", linkDir + "/secret.txt")));
        check(secret.exists(), "the file a link pointed at is untouched");

        Function phone = FusionSavedStore.PHONE_ROOTS::apply;
        check(phone.root("/data/user/0/org.agentos.agent/cache/fusion-share/x/a.pdf").equals("/data/user/0/org.agentos.agent/cache/fusion-share"), "phone root: user 0");
        check(phone.root("/data/user/10/org.agentos.agent/cache/fusion-share/x/a.pdf").equals("/data/user/10/org.agentos.agent/cache/fusion-share"), "phone root: secondary user");
        check(phone.root("/data/data/org.agentos.agent/cache/fusion-share/x/a.pdf").equals("/data/data/org.agentos.agent/cache/fusion-share"), "phone root: /data/data alias");
        check(phone.root("/data/user/0/org.agentos.agent/files/x") == null, "phone root: other app directories are not staging");
        check(phone.root("/data/user/0/org.agentos.agent/cache/fusion-shareX/a") == null, "phone root: a sibling with the same prefix is not staging");
        check(phone.root("/data/user/0/com.evil/cache/fusion-share/a") == null, "phone root: another package is not staging");
    }

    interface Function { Path apply(Path p); default String root(String raw) { Path r = apply(Path.of(raw)); return r == null ? null : r.toString(); } }

    // ---- dedupe -----------------------------------------------------------------------------------------------------

    static void dedupe() throws Exception {
        System.out.println("== dedupe: one copy per SHA-256");
        File haipro = tempDir("fusion-saved"), stage = tempDir("fusion-share");
        AtomicLong now = new AtomicLong(10);
        FusionSavedStore s = store(haipro, stage, now);
        byte[] bytes = "same bytes".getBytes(StandardCharsets.UTF_8);
        JSONObject first = s.add(new JSONObject().put("kind", "file").put("path", staged(stage, "d1", "a.bin", bytes).getPath()));
        now.set(20);
        File again = staged(stage, "d2", "b.bin", bytes);
        JSONObject second = s.add(new JSONObject().put("kind", "file").put("path", again.getPath()).put("note", "second time"));
        check(!first.getBoolean("duplicate") && second.getBoolean("duplicate"), "the second add of the same bytes is a duplicate");
        check(first.getJSONObject("item").getString("id").equals(second.getJSONObject("item").getString("id")), "same id");
        check(second.getJSONObject("item").getLong("savedAt") == 20 && second.getJSONObject("item").getString("note").equals("second time"), "savedAt refreshed, new note kept");
        check(!again.exists() && new File(haipro, "fusion-saved").list().length == 1, "one body on disk; the staged duplicate is consumed");
        check(!s.add(new JSONObject().put("kind", "image").put("path", staged(stage, "d3", "c.bin", bytes).getPath())).getBoolean("duplicate"), "the same bytes as another kind are their own item");
        s.add(new JSONObject().put("kind", "text").put("text", "hello"));
        check(s.add(new JSONObject().put("kind", "text").put("text", "hello")).getBoolean("duplicate"), "same text: duplicate");
        s.add(new JSONObject().put("kind", "link").put("url", "https://a.example/x"));
        check(s.add(new JSONObject().put("kind", "link").put("url", "https://a.example/x").put("text", "other words")).getBoolean("duplicate"), "same URL: duplicate");

        // Two adds of different files racing: both stored, nothing lost.
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger ok = new AtomicInteger();
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread[] threads = new Thread[8];
        for (int i = 0; i < threads.length; i++) {
            final int n = i;
            threads[i] = new Thread(() -> {
                try {
                    go.await();
                    File f = staged(stage, "r" + n, "f.bin", ("race " + n).getBytes(StandardCharsets.UTF_8));
                    s.add(new JSONObject().put("kind", "file").put("path", f.getPath()));
                    ok.incrementAndGet();
                } catch (Throwable t) { error.set(t); }
            });
            threads[i].start();
        }
        go.countDown();
        for (Thread t : threads) t.join();
        check(error.get() == null && ok.get() == 8 && s.query("f.bin", "file").size() == 8, "8 concurrent adds: 8 items");
    }

    // ---- crash leftovers --------------------------------------------------------------------------------------------

    static void crashLeftovers() throws Exception {
        System.out.println("== crash leftovers: orphan bodies, parts, a damaged index");
        File haipro = tempDir("fusion-saved"), stage = tempDir("fusion-share");
        FusionSavedStore s = store(haipro, stage, new AtomicLong(1));
        String kept = s.add(new JSONObject().put("kind", "text").put("text", "keep me")).getJSONObject("item").getString("id");
        File bodies = new File(haipro, "fusion-saved");
        Files.write(new File(bodies, "s-00000000000000aa").toPath(), "orphan".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(bodies, ".s-00000000000000bb.part").toPath(), "half".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(haipro, "fusion-saved.json.tmp").toPath(), "{\"trunc".getBytes(StandardCharsets.UTF_8));
        FusionSavedStore again = store(haipro, stage, new AtomicLong(2));
        check(again.size() == 1 && again.get(kept).getString("text").equals("keep me"), "the committed item survives");
        check(!new File(bodies, "s-00000000000000aa").exists() && !new File(bodies, ".s-00000000000000bb.part").exists(), "orphan body and part swept at start");

        // A body lost on disk: the index entry is dropped rather than served broken.
        new File(bodies, kept).delete();
        check(store(haipro, stage, new AtomicLong(3)).size() == 0, "an entry whose body is gone is not served");

        // A damaged index is preserved aside (HaiproStateFile) and the store starts empty, never crashing the broker.
        Files.write(new File(haipro, "fusion-saved.json").toPath(), "{not json".getBytes(StandardCharsets.UTF_8));
        FusionSavedStore fresh = store(haipro, stage, new AtomicLong(4));
        String[] preserved = haipro.list((dir, name) -> name.startsWith("fusion-saved.invalid-"));
        check(fresh.size() == 0 && preserved != null && preserved.length == 1, "damaged index preserved as fusion-saved.invalid-*.json");
    }

    // ---- the Notebook union -----------------------------------------------------------------------------------------

    static final class FakeNotebook implements FusionSavedUnion.Notebook {
        final List<JSONObject> entries = new java.util.ArrayList<>();
        volatile String fail;
        volatile long delayMs;
        final AtomicInteger calls = new AtomicInteger();
        final AtomicReference<JSONObject> lastArgs = new AtomicReference<>();
        @Override public JSONObject queryEntries(JSONObject args) throws Exception {
            calls.incrementAndGet();
            lastArgs.set(args);
            if (delayMs > 0) Thread.sleep(delayMs);
            if (fail != null) throw new java.io.IOException(fail);
            int offset = args.getInt("offset"), limit = args.getInt("limit");
            String q = args.optString("query", null);
            JSONArray items = new JSONArray();
            int skipped = 0;
            for (JSONObject e : entries) {
                if (q != null && !e.getString("title").contains(q)) continue;
                if (skipped++ < offset) continue;
                if (items.length() >= limit) break;
                items.put(e);
            }
            return new JSONObject().put("items", items).put("offset", offset);
        }
    }

    static void union() throws Exception {
        System.out.println("== union with Notebook: merge, paging, down, slow");
        File haipro = tempDir("fusion-saved"), stage = tempDir("fusion-share");
        AtomicLong now = new AtomicLong();
        FusionSavedStore s = store(haipro, stage, now);
        for (int i = 0; i < 6; i++) { now.set(100 + i * 10L); s.add(new JSONObject().put("kind", "text").put("text", "own " + i)); }
        FakeNotebook nb = new FakeNotebook();
        for (int i = 0; i < 6; i++) nb.entries.add(new JSONObject().put("id", "nb" + i).put("title", "shot " + i)
                .put("savedAt", 155 - i * 10L).put("imageUri", "content://org.agentos.notebook/image/nb" + i).put("category", "secret-ish"));
        AtomicLong clock = new AtomicLong(1_000_000);
        FusionSavedUnion u = new FusionSavedUnion(s, nb, clock::get);

        JSONObject page = u.list(new JSONObject().put("limit", 5));
        JSONArray items = page.getJSONArray("items");
        check(page.getString("notebook").equals("ok") && items.length() == 5 && page.getBoolean("hasMore"), "first page: 5 merged items, more to come");
        check(items.getJSONObject(0).getString("id").equals("nb0") && items.getJSONObject(1).getString("title").equals("own 5"), "merged newest first across both");
        JSONObject nbItem = items.getJSONObject(0);
        check(nbItem.getString("kind").equals("notebook") && nbItem.has("imageUri") && !nbItem.has("category"), "a Notebook item: kind notebook, its own id, no private fields");
        JSONArray all = new JSONArray();
        for (int offset = 0; ; offset += 5) {
            JSONObject p = u.list(new JSONObject().put("limit", 5).put("offset", offset));
            for (int i = 0; i < p.getJSONArray("items").length(); i++) all.put(p.getJSONArray("items").get(i));
            if (!p.getBoolean("hasMore")) break;
        }
        check(all.length() == 12, "paging through yields all 12 exactly once");
        long last = Long.MAX_VALUE;
        boolean ordered = true;
        java.util.Set<String> ids = new java.util.HashSet<>();
        for (int i = 0; i < all.length(); i++) { long t = all.getJSONObject(i).getLong("savedAt"); ordered &= t <= last; last = t; ids.add(all.getJSONObject(i).getString("id")); }
        check(ordered && ids.size() == 12, "pages are in order with no repeats");

        check(u.list(new JSONObject().put("kind", "text")).getString("notebook").equals("skipped"), "a store kind skips Notebook");
        JSONObject onlyNb = u.list(new JSONObject().put("kind", "notebook"));
        check(onlyNb.getJSONArray("items").length() == 6 && onlyNb.getJSONArray("items").getJSONObject(5).getString("kind").equals("notebook"), "kind notebook: only Notebook");
        u.list(new JSONObject().put("query", "shot 3"));
        check("shot 3".equals(nb.lastArgs.get().optString("query")), "the query goes to Notebook's own search as is");
        check(u.list(new JSONObject().put("query", "own 2")).getJSONArray("items").length() == 1, "query filters the store too");
        rejects("FUSION_ARGUMENT_INVALID", () -> u.list(new JSONObject().put("limit", 51)));
        rejects("FUSION_ARGUMENT_INVALID", () -> u.list(new JSONObject().put("kind", "video")));
        rejects("FUSION_ARGUMENT_INVALID", () -> u.list(new JSONObject().put("page", 1)));

        nb.fail = "NOTEBOOK_UNAVAILABLE";
        JSONObject down = u.list(new JSONObject().put("limit", 50));
        check(down.getString("notebook").equals("unavailable") && down.getJSONArray("items").length() == 6, "Notebook down: only its part is missing");
        int callsBefore = nb.calls.get();
        nb.fail = null;
        check(u.list(new JSONObject()).getString("notebook").equals("unavailable") && nb.calls.get() == callsBefore, "after a failure Notebook is skipped for the back-off");
        clock.addAndGet(FusionSavedUnion.NOTEBOOK_BACKOFF_MS + 1);
        check(u.list(new JSONObject()).getString("notebook").equals("ok"), "after the back-off Notebook is asked again");

        nb.delayMs = FusionSavedUnion.NOTEBOOK_WAIT_MS + 2_000;
        long started = System.nanoTime();
        JSONObject slow = u.list(new JSONObject().put("limit", 50));
        long tookMs = (System.nanoTime() - started) / 1_000_000;
        check(slow.getString("notebook").equals("timeout") && slow.getJSONArray("items").length() == 6, "Notebook slow: the store's items, notebook timeout");
        check(tookMs < FusionSavedUnion.NOTEBOOK_WAIT_MS + 1_000, "a slow Notebook costs at most the wait (" + tookMs + " ms)");
        u.close();
    }

    // ---- one-shot ---------------------------------------------------------------------------------------------------

    static final class FakeModel implements FusionEntryOneShot.Model {
        volatile boolean ready = true;
        volatile CountDownLatch gate;
        volatile String fail;
        final AtomicReference<String> lastInstructions = new AtomicReference<>();
        final AtomicInteger active = new AtomicInteger(), peak = new AtomicInteger();
        @Override public boolean ready() { return ready; }
        @Override public String complete(String instructions, String text, long timeoutMs) throws Exception {
            lastInstructions.set(instructions);
            int a = active.incrementAndGet();
            peak.accumulateAndGet(a, Math::max);
            try {
                CountDownLatch g = gate;
                if (g != null && !g.await(timeoutMs, TimeUnit.MILLISECONDS)) throw new java.net.SocketTimeoutException("late");
                if (fail != null) throw new java.io.IOException(fail);
                return "译文：" + text;
            } finally {
                active.decrementAndGet();
            }
        }
    }

    static void oneShot() throws Exception {
        System.out.println("== one-shot: translate, explain, concurrency, cancel, timeout");
        FakeModel model = new FakeModel();
        FusionEntryOneShot o = new FusionEntryOneShot(model, 2_000);
        JSONObject tr = o.control(new JSONObject().put("kind", "translate").put("text", "It waits until you reach for it."));
        check(tr.getString("result").equals("译文：It waits until you reach for it.") && tr.getString("kind").equals("translate"), "translate answers once");
        check(model.lastInstructions.get().equals(FusionEntryOneShot.DEFAULT_PROMPTS.get("translate")), "built-in translate prompt by default");
        o.control(new JSONObject().put("kind", "explain").put("text", "x").put("prompt", "Explain like a poet."));
        check(model.lastInstructions.get().equals("Explain like a poet."), "the caller's prompt (policy translatePrompt/explainPrompt) is used");
        rejects("FUSION_ARGUMENT_INVALID", () -> o.control(new JSONObject().put("kind", "summarize").put("text", "x")));
        rejects("FUSION_ARGUMENT_INVALID", () -> o.control(new JSONObject().put("kind", "translate").put("text", "")));
        rejects("FUSION_ARGUMENT_INVALID", () -> o.control(new JSONObject().put("kind", "translate").put("text", "x".repeat(8001))));
        rejects("FUSION_ARGUMENT_INVALID", () -> o.control(new JSONObject().put("kind", "translate").put("text", "x").put("prompt", "p".repeat(513))));
        model.ready = false;
        rejects("ENTRY_MODEL_UNAVAILABLE", () -> o.control(new JSONObject().put("kind", "translate").put("text", "x")));
        model.ready = true;
        model.fail = "boom";
        rejects("ENTRY_ONESHOT_FAILED", () -> o.control(new JSONObject().put("kind", "translate").put("text", "x")));
        model.fail = null;

        model.gate = new CountDownLatch(1);
        AtomicReference<Throwable> first = new AtomicReference<>(), second = new AtomicReference<>();
        Thread a = new Thread(() -> { try { o.control(new JSONObject().put("kind", "translate").put("text", "a").put("requestId", "req-a")); } catch (Throwable t) { first.set(t); } });
        Thread b = new Thread(() -> { try { o.control(new JSONObject().put("kind", "translate").put("text", "b").put("requestId", "req-b")); } catch (Throwable t) { second.set(t); } });
        a.start(); b.start();
        long deadline = System.currentTimeMillis() + 2_000;
        while (model.active.get() < 2 && System.currentTimeMillis() < deadline) Thread.sleep(5);
        rejects("ENTRY_BUSY", () -> o.control(new JSONObject().put("kind", "translate").put("text", "c")));
        check(o.control(new JSONObject().put("kind", "cancel").put("requestId", "req-a")).getBoolean("cancelled"), "cancel of a running call answers cancelled");
        a.join(2_000);
        check(first.get() != null && "ENTRY_CANCELLED".equals(first.get().getMessage()), "the cancelled caller gets ENTRY_CANCELLED (" + first.get() + ")");
        model.gate.countDown();
        b.join(2_000);
        check(second.get() == null, "the other call still completes");
        deadline = System.currentTimeMillis() + 2_000;
        while (o.inFlight() > 0 && System.currentTimeMillis() < deadline) Thread.sleep(5);
        check(o.inFlight() == 0 && model.peak.get() <= FusionEntryOneShot.MAX_CONCURRENT, "never more than 2 at once; all slots back");
        check(!o.control(new JSONObject().put("kind", "cancel").put("requestId", "req-zz")).getBoolean("cancelled"), "cancel of an unknown request is a no-op");

        model.gate = new CountDownLatch(1);
        FusionEntryOneShot quick = new FusionEntryOneShot(model, 150);
        rejects("ENTRY_ONESHOT_TIMEOUT", () -> quick.control(new JSONObject().put("kind", "translate").put("text", "slow")));
        model.gate.countDown();
        o.close(); quick.close();
    }

    /** Waits up to 2 s for [cond]. */
    static boolean within(java.util.function.BooleanSupplier cond) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2_000;
        while (!cond.getAsBoolean() && System.currentTimeMillis() < deadline) Thread.sleep(5);
        return cond.getAsBoolean();
    }

    /** Codex QA: a call cancelled before its body starts (cancel, repeated requestId) must give its slot back. */
    static void oneShotPermits() throws Exception {
        System.out.println("== one-shot permits: cancelled before start, repeated requestId");
        FakeModel model = new FakeModel();
        java.util.concurrent.ExecutorService queued = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "fusion-entry-oneshot-test");
            t.setDaemon(true);
            return t;
        });
        CountDownLatch blocker = new CountDownLatch(1);
        queued.submit(() -> { blocker.await(); return null; }); // the only worker thread is busy: new calls wait in the queue
        FusionEntryOneShot o = new FusionEntryOneShot(model, 2_000, queued);

        for (int round = 0; round < FusionEntryOneShot.MAX_CONCURRENT + 1; round++) {
            String id = "early-" + round;
            AtomicReference<Throwable> out = new AtomicReference<>();
            Thread t = new Thread(() -> { try { o.control(new JSONObject().put("kind", "translate").put("text", "x").put("requestId", id)); } catch (Throwable e) { out.set(e); } });
            t.start();
            check(within(() -> o.pending(id)), "round " + round + ": the call waits in the queue, never started");
            check(o.control(new JSONObject().put("kind", "cancel").put("requestId", id)).getBoolean("cancelled"), "round " + round + ": cancel before start answers cancelled");
            t.join(2_000);
            check(out.get() != null && "ENTRY_CANCELLED".equals(out.get().getMessage()), "round " + round + ": the caller gets ENTRY_CANCELLED (" + out.get() + ")");
            check(o.inFlight() == 0, "round " + round + ": the slot is back after a cancel before start (inFlight " + o.inFlight() + ")");
        }

        AtomicReference<Throwable> firstOut = new AtomicReference<>();
        Thread first = new Thread(() -> { try { o.control(new JSONObject().put("kind", "translate").put("text", "x").put("requestId", "dup")); } catch (Throwable e) { firstOut.set(e); } });
        first.start();
        check(within(() -> o.pending("dup")), "the first call named dup waits in the queue");
        for (int i = 0; i < FusionEntryOneShot.MAX_CONCURRENT + 1; i++) {
            rejects("FUSION_ARGUMENT_INVALID", () -> o.control(new JSONObject().put("kind", "translate").put("text", "y").put("requestId", "dup")));
            check(o.inFlight() == 1, "a repeated requestId gives its slot back at once (inFlight " + o.inFlight() + ")");
        }
        check(o.pending("dup"), "the first call named dup is untouched by the repeats");
        check(o.control(new JSONObject().put("kind", "cancel").put("requestId", "dup")).getBoolean("cancelled"), "the first dup is cancelled before start");
        first.join(2_000);
        check("ENTRY_CANCELLED".equals(firstOut.get() == null ? null : firstOut.get().getMessage()) && o.inFlight() == 0, "every slot is back after cancels and repeats");
        check(model.peak.get() == 0, "no cancelled-before-start body ever reached the model");

        blocker.countDown();
        AtomicReference<Throwable> a = new AtomicReference<>(), b = new AtomicReference<>();
        model.gate = new CountDownLatch(1);
        Thread ta = new Thread(() -> { try { o.control(new JSONObject().put("kind", "translate").put("text", "a").put("requestId", "full-a")); } catch (Throwable e) { a.set(e); } });
        ta.start();
        check(within(() -> model.active.get() == 1), "a call runs once the worker is free");
        check(o.inFlight() == 1, "one slot taken by the running call");
        model.gate.countDown();
        ta.join(2_000);
        check(a.get() == null && within(() -> o.inFlight() == 0), "the running call finishes and gives its slot back");
        String done = o.control(new JSONObject().put("kind", "translate").put("text", "b")).getString("result");
        check(done.equals("译文：b") && b.get() == null && o.inFlight() == 0, "after all of it the full capacity is still there");
        o.close();
    }

    // ---- the group --------------------------------------------------------------------------------------------------

    static void group() throws Exception {
        System.out.println("== the group through FusionActions, and the feed's saved section");
        File haipro = tempDir("fusion-saved"), stage = tempDir("fusion-share");
        FusionSavedStore store = store(haipro, stage, new AtomicLong(42));
        FakeNotebook nb = new FakeNotebook();
        FusionSavedActions group = new FusionSavedActions(store, nb, new FakeModel());
        java.util.concurrent.LinkedBlockingQueue<String> delivered = new java.util.concurrent.LinkedBlockingQueue<>();
        FusionFeed feed = new FusionFeed(bytes -> { delivered.add(new String(bytes, StandardCharsets.UTF_8)); return true; });
        FusionActions.resolver = name -> {
            if (name.equals("FusionSavedActions")) return StandIn.class;
            throw new ClassNotFoundException(name);
        };
        StandIn.delegate = group;
        FusionActions family = new FusionActions(haipro, feed);
        check(family.loadedGroups().equals(java.util.Set.of("saved", "entry")), "one class serves saved and entry");
        JSONObject added = family.control("fusion/saved/add", new JSONObject().put("kind", "text").put("text", "from the menu"), null);
        String id = added.getJSONObject("item").getString("id");
        JSONObject snap = feed.await(0, 3_000);
        long seen = System.currentTimeMillis() + 3_000;
        while (snap.optJSONObject("saved") == null || snap.getJSONObject("saved").getInt("count") != 1) {
            if (System.currentTimeMillis() > seen) break;
            snap = feed.await(snap.getLong("seq"), 500);
        }
        check(snap.getJSONObject("saved").getInt("count") == 1 && snap.getJSONObject("saved").getLong("latestAt") == 42, "feed saved section: {count 1, latestAt}");
        check(family.control("fusion/saved/get", new JSONObject().put("id", id), null).getString("text").equals("from the menu"), "fusion/saved/get");
        check(family.control("fusion/saved/list", new JSONObject(), null).getJSONArray("items").length() == 1, "fusion/saved/list");
        check(family.control("fusion/saved/read", new JSONObject().put("id", id), null).getString("text").equals("from the menu"), "fusion/saved/read");
        check(family.control("fusion/entry/oneshot", new JSONObject().put("kind", "translate").put("text", "hi"), null).getString("result").equals("译文：hi"), "fusion/entry/oneshot");
        rejects("FUSION_ARGUMENT_INVALID", () -> family.control("fusion/saved/get", new JSONObject().put("id", id).put("x", 1), null));
        rejects("FUSION_ARGUMENT_INVALID", () -> family.control("fusion/saved/read", new JSONObject().put("id", id).put("maxBytes", 0), null));
        check(family.control("fusion/saved/delete", new JSONObject().put("id", id), null).getBoolean("deleted"), "fusion/saved/delete");
        long seq = snap.getLong("seq");
        JSONObject after = feed.await(seq, 3_000);
        check(after.getJSONObject("saved").getInt("count") == 0, "feed saved section follows the delete");
        check(!delivered.isEmpty() && delivered.peek().contains("\"schema\":\"haipro.fusion-feed/1\""), "snapshots are delivered");
        FusionActions.resetForTest();
        group.close();
    }

    /** Stands in for the group class "in the jar" and hands the calls to the instance under test. */
    static final class StandIn implements FusionActions.Group {
        static volatile FusionSavedActions delegate;
        StandIn() {}
        @Override public void start(FusionFeed feed) throws Exception { delegate.start(feed); }
        @Override public JSONObject control(String action, JSONObject spec, String caller) throws Exception { return delegate.control(action, spec, caller); }
    }
}
