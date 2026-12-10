// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * {@code fusion/saved/list}: Fusion's own saved items and Notebook's screenshots in one list, newest first (contract
 * §3.5 「收藏的读法」). Notebook is only read, through the existing provider call
 * ({@code NotebookBridge.provider(user, "queryEntries", …)}); its entries carry {@code kind: "notebook"} and their
 * own Notebook {@code id}, and opening one is Notebook's business.
 *
 * <p>Notebook can be slow or absent ({@code content call} has a 10 s limit). The list never waits for it longer than
 * {@link #NOTEBOOK_WAIT_MS}: past that, or on any Notebook error, the answer holds only the store's items and says
 * {@code notebook: "timeout"} or {@code "unavailable"}; after a failure Notebook is skipped for
 * {@link #NOTEBOOK_BACKOFF_MS} so a list of pages does not pay the wait on every page.
 */
final class FusionSavedUnion {
    static final int MAX_LIMIT = 50;
    static final long NOTEBOOK_WAIT_MS = 3_000, NOTEBOOK_BACKOFF_MS = 30_000;
    /** Notebook entries fetched at most (offset + limit), in pages of {@link #MAX_LIMIT}. */
    static final int NOTEBOOK_MAX_SCAN = 500;

    /** Notebook's {@code queryEntries}; the phone's is {@link #PHONE}. */
    interface Notebook { JSONObject queryEntries(JSONObject args) throws Exception; }

    static final Notebook PHONE = args -> NotebookBridge.provider(PhoneAppCatalog.currentUser(), "queryEntries", args);

    private final FusionSavedStore store;
    private final Notebook notebook;
    private final java.util.function.LongSupplier clock;
    private final ExecutorService worker = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "fusion-saved-notebook");
        t.setDaemon(true);
        return t;
    });
    private volatile long skipNotebookUntil;

    FusionSavedUnion(FusionSavedStore store, Notebook notebook, java.util.function.LongSupplier clock) {
        this.store = store;
        this.notebook = notebook;
        this.clock = clock;
    }

    JSONObject list(JSONObject spec) throws Exception {
        for (java.util.Iterator<String> it = spec.keys(); it.hasNext(); )
            if (!java.util.Set.of("query", "kind", "limit", "offset").contains(it.next())) throw new IllegalArgumentException(FusionSavedStore.INVALID);
        String query = FusionSavedStore.string(spec, "query", 200, false);
        String kind = FusionSavedStore.string(spec, "kind", 16, false);
        if (kind != null && !kind.equals("notebook") && !FusionSavedStore.KINDS.contains(kind)) throw new IllegalArgumentException(FusionSavedStore.INVALID);
        int limit = whole(spec, "limit", 20, 1, MAX_LIMIT);
        int offset = whole(spec, "offset", 0, 0, 100_000);
        int want = offset + limit;

        List<JSONObject> merged = new ArrayList<>();
        boolean storeMore = false;
        if (!"notebook".equals(kind)) {
            List<JSONObject> own = store.query(query, kind);
            storeMore = own.size() > want;
            merged.addAll(own.subList(0, Math.min(own.size(), want)));
        }
        String notebookState = "skipped";
        boolean notebookMore = false;
        if (kind == null || kind.equals("notebook")) {
            if (clock.getAsLong() < skipNotebookUntil) notebookState = "unavailable";
            else {
                Future<List<JSONObject>> pending = worker.submit(() -> notebookEntries(query, Math.min(want + 1, NOTEBOOK_MAX_SCAN)));
                try {
                    List<JSONObject> found = pending.get(NOTEBOOK_WAIT_MS, TimeUnit.MILLISECONDS);
                    notebookMore = found.size() > want;
                    merged.addAll(found.subList(0, Math.min(found.size(), want)));
                    notebookState = "ok";
                } catch (TimeoutException slow) {
                    pending.cancel(true);
                    notebookState = "timeout";
                    skipNotebookUntil = clock.getAsLong() + NOTEBOOK_BACKOFF_MS;
                } catch (java.util.concurrent.ExecutionException failed) {
                    notebookState = "unavailable";
                    skipNotebookUntil = clock.getAsLong() + NOTEBOOK_BACKOFF_MS;
                }
            }
        }
        merged.sort((a, b) -> Long.compare(b.optLong("savedAt"), a.optLong("savedAt")));
        JSONArray items = new JSONArray();
        for (int i = offset; i < Math.min(merged.size(), want); i++) items.put(merged.get(i));
        return new JSONObject().put("items", items).put("offset", offset).put("limit", limit)
                .put("hasMore", merged.size() > want || storeMore || notebookMore).put("notebook", notebookState);
    }

    /** Notebook entries newest first, as list items ({@code kind: "notebook"}), up to [count]. */
    private List<JSONObject> notebookEntries(String query, int count) throws Exception {
        List<JSONObject> out = new ArrayList<>();
        while (out.size() < count) {
            int page = Math.min(MAX_LIMIT, count - out.size());
            JSONObject args = new JSONObject().put("sort", "newest").put("limit", page).put("offset", out.size());
            if (query != null && !query.isBlank()) args.put("query", query.trim());
            JSONArray found = notebook.queryEntries(args).optJSONArray("items");
            if (found == null || found.length() == 0) break;
            for (int i = 0; i < found.length() && out.size() < count; i++) {
                JSONObject entry = found.optJSONObject(i);
                if (entry != null && entry.optString("id").length() > 0) out.add(item(entry));
            }
            if (found.length() < page) break;
        }
        return out;
    }

    /** One Notebook entry as a list item: its own id, title, source and image; never its private fields. */
    static JSONObject item(JSONObject entry) throws Exception {
        JSONObject item = new JSONObject().put("kind", "notebook").put("id", entry.optString("id"))
                .put("title", entry.optString("title")).put("savedAt", entry.optLong("savedAt", entry.optLong("capturedAt")));
        for (String key : new String[] {"summary", "sourcePackage", "sourceLabel", "imageUri", "mimeType"}) {
            Object value = entry.opt(key);
            if (value instanceof String text && !text.isEmpty()) item.put(key, text);
        }
        if (entry.opt("sourceUrl") instanceof String url && !url.isEmpty()) item.put("url", url);
        return item;
    }

    private static int whole(JSONObject spec, String key, int fallback, int min, int max) {
        if (!spec.has(key)) return fallback;
        Object value = spec.opt(key);
        if (!(value instanceof Integer || value instanceof Long)) throw new IllegalArgumentException(FusionSavedStore.INVALID);
        long n = ((Number) value).longValue();
        if (n < min || n > max) throw new IllegalArgumentException(FusionSavedStore.INVALID);
        return (int) n;
    }

    void close() { worker.shutdownNow(); }
}
