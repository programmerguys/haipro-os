// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.util.Set;
import org.json.JSONObject;

/**
 * The {@code saved} and {@code entry} groups of the {@code fusion/*} family (contract §3.1 action table, §3.5 FM-4),
 * loaded by name by {@link FusionActions}. Agent parity: the text menu and the share card call exactly these actions
 * through the gateway, and the skill reference {@code haipro-fusion/references/saved.md} documents them.
 *
 * <ul>
 *   <li>{@code fusion/saved/add} {@code {kind, text | url | path, title?, note?, sourcePackage?, sourceLabel?, mime?, name?, cut?}}</li>
 *   <li>{@code fusion/saved/list} {@code {query?, kind?, limit ≤ 50, offset?}}: the store and Notebook merged</li>
 *   <li>{@code fusion/saved/get} / {@code delete} {@code {id}}; {@code fusion/saved/read} {@code {id, offset?, maxBytes?}}</li>
 *   <li>{@code fusion/entry/oneshot} {@code {kind: translate | explain, text, prompt?, requestId?}} and
 *       {@code {kind: cancel, requestId}}</li>
 * </ul>
 *
 * <p>It publishes the feed's {@code saved} section ({@code {count, latestAt}}) and touches it after every change.
 */
final class FusionSavedActions implements FusionActions.Group {
    private final FusionSavedStore store;
    private final FusionSavedUnion union;
    private final FusionEntryOneShot oneShot;
    private volatile FusionFeed feed;

    FusionSavedActions(File haiproDirectory) throws Exception {
        this(new FusionSavedStore(haiproDirectory), FusionSavedUnion.PHONE, FusionEntryOneShot.AGY);
    }

    FusionSavedActions(FusionSavedStore store, FusionSavedUnion.Notebook notebook, FusionEntryOneShot.Model model) {
        this.store = store;
        this.union = new FusionSavedUnion(store, notebook, System::currentTimeMillis);
        this.oneShot = new FusionEntryOneShot(model, FusionEntryOneShot.TIMEOUT_MS);
    }

    @Override
    public void start(FusionFeed feed) {
        this.feed = feed;
        feed.register("saved", store::summary);
    }

    @Override
    public JSONObject control(String action, JSONObject spec, String callerConversationId) throws Exception {
        switch (action) {
            case "fusion/saved/add": {
                JSONObject result = store.add(spec);
                touch();
                return result;
            }
            case "fusion/saved/list":
                return union.list(spec);
            case "fusion/saved/get":
                only(spec, Set.of("id"));
                return store.get(FusionSavedStore.string(spec, "id", 64, true));
            case "fusion/saved/read": {
                only(spec, Set.of("id", "offset", "maxBytes"));
                long offset = spec.has("offset") ? whole(spec.get("offset")) : 0;
                long max = spec.has("maxBytes") ? whole(spec.get("maxBytes")) : FusionSavedStore.MAX_READ_BYTES;
                if (max < 1) throw new IllegalArgumentException(FusionSavedStore.INVALID);
                return store.read(FusionSavedStore.string(spec, "id", 64, true), offset, (int) Math.min(max, FusionSavedStore.MAX_READ_BYTES));
            }
            case "fusion/saved/delete": {
                only(spec, Set.of("id"));
                JSONObject result = store.delete(FusionSavedStore.string(spec, "id", 64, true));
                touch();
                return result;
            }
            case "fusion/entry/oneshot":
                return oneShot.control(spec);
            default:
                throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        }
    }

    private void touch() {
        FusionFeed current = feed;
        if (current != null) current.touch("saved");
    }

    private static void only(JSONObject spec, Set<String> allowed) {
        for (java.util.Iterator<String> it = spec.keys(); it.hasNext(); )
            if (!allowed.contains(it.next())) throw new IllegalArgumentException(FusionSavedStore.INVALID);
    }

    private static long whole(Object value) {
        if (!(value instanceof Integer || value instanceof Long)) throw new IllegalArgumentException(FusionSavedStore.INVALID);
        long n = ((Number) value).longValue();
        if (n < 0) throw new IllegalArgumentException(FusionSavedStore.INVALID);
        return n;
    }

    FusionSavedStore store() { return store; }

    FusionEntryOneShot oneShot() { return oneShot; }

    void close() { union.close(); oneShot.close(); }
}
