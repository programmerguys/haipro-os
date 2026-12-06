package org.agentos.lab;

import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import org.json.JSONObject;

/**
 * The Taku Memory board and user card a turn's context carries, read without holding the turn up.
 *
 * <p>Each read is a {@code content call} (a new process, often a second or more), and both used to run
 * one after the other inside the global context-delivery lock on every turn. Here both start together
 * (as early as the task's dispatch, see {@link #prefetch}) and the turn waits for them under one
 * shared budget: {@link #WARM_BUDGET_MS} once a value is known, {@link #COLD_BUDGET_MS} before.
 * A read that misses the budget falls back to the last answer and keeps running, so the next turn
 * sees it. The card depends on the message (the service picks knowledge relevant to it), so it is
 * read for every new message; the board is reused for {@link #BOARD_TTL_MS}.
 *
 * <p>A memory write that goes through the broker ({@link #invalidates}) makes both stale, so the next
 * turn waits for the new answer within its budget instead of reusing the old one.
 */
final class MemoryContext {
    interface Provider { JSONObject call(String method, JSONObject params) throws Exception; }

    static final long BOARD_TTL_MS = 15_000L, PROFILE_TTL_MS = 10_000L, WARM_BUDGET_MS = 800L, COLD_BUDGET_MS = 2_500L;
    static final int PROMPT_CHARS = 500;
    /** Memory service methods after which the board or card may read differently. */
    static final Set<String> INVALIDATING = Set.of("genResult", "maintain", "clearDerived", "deleteBoardItem", "deleteProfileItem");

    /** Board and card as the memory service answered (null when unavailable), and how each was obtained. */
    static final class Snapshot {
        final JSONObject board, profile;
        final String boardSource, profileSource;
        Snapshot(JSONObject board, String boardSource, JSONObject profile, String profileSource) {
            this.board = board; this.boardSource = boardSource; this.profile = profile; this.profileSource = profileSource;
        }
    }

    private static volatile MemoryContext shared;

    static MemoryContext shared() {
        MemoryContext value = shared;
        if (value == null) synchronized (MemoryContext.class) {
            if (shared == null) shared = new MemoryContext(MemoryBridge::provider, PrepareCache.LOADERS, System::nanoTime);
            value = shared;
        }
        return value;
    }

    static boolean invalidates(String method) { return INVALIDATING.contains(method); }

    /** Called by {@link MemoryBridge#provider} after a write; cheap when nothing was read yet. */
    static void written(String method) {
        MemoryContext value = shared;
        if (value != null && invalidates(method)) value.invalidate();
    }

    final PrepareCache<JSONObject> board, profile;
    private final Provider provider;
    private final LongSupplier nanos;

    MemoryContext(Provider provider, Executor executor, LongSupplier nanos) {
        this.provider = provider;
        this.nanos = nanos;
        board = new PrepareCache<>("MEMORY_BOARD", BOARD_TTL_MS, executor, nanos);
        // The card is chosen for each message: fresh only for the same message (the dispatch prefetch,
        // then the turn's preparation), a fallback for any other.
        profile = new PrepareCache<>("MEMORY_PROFILE", PROFILE_TTL_MS, executor, nanos);
    }

    void invalidate() { board.invalidate(); profile.invalidate(); }

    static String key(String prompt) {
        String text = prompt == null ? "" : prompt;
        return text.substring(0, Math.min(PROMPT_CHARS, text.length()));
    }

    /**
     * A refusal (Agent memory queries off) or an unreachable service is remembered as an empty answer,
     * which carries no board or card, exactly as before: the next turn then waits only the warm budget.
     */
    private PrepareCache.Loader<JSONObject> loader(String method, String text) {
        return () -> {
            JSONObject params = new JSONObject().put("forAgent", true);
            if (text != null) params.put("text", text);
            try { return provider.call(method, params); }
            catch (Exception unavailable) { return new JSONObject(); }
        };
    }

    private PrepareCache.Loader<JSONObject> boardLoader() { return loader("board", null); }

    private PrepareCache.Loader<JSONObject> profileLoader(String key) { return loader("profile", key); }

    /** Starts both reads for [prompt] now (task dispatch), so the turn's preparation finds them done. */
    void prefetch(String prompt) {
        String key = key(prompt);
        board.refresh("", boardLoader());
        profile.refresh(key, profileLoader(key));
    }

    /** Board and card for [prompt], both read in parallel under one budget. */
    Snapshot read(String prompt) throws InterruptedException {
        String key = key(prompt);
        // Both loads run before either is awaited.
        board.refresh("", boardLoader());
        profile.refresh(key, profileLoader(key));
        boolean warm = board.hasValue() && profile.hasValue();
        long deadline = nanos.getAsLong() + (warm ? WARM_BUDGET_MS : COLD_BUDGET_MS) * 1_000_000L;
        Object[] b = await(board, "", boardLoader(), deadline);
        Object[] p = await(profile, key, profileLoader(key), deadline);
        return new Snapshot((JSONObject) b[0], (String) b[1], (JSONObject) p[0], (String) p[1]);
    }

    private Object[] await(PrepareCache<JSONObject> cache, String key, PrepareCache.Loader<JSONObject> loader, long deadline) throws InterruptedException {
        long left = Math.max(0, (deadline - nanos.getAsLong()) / 1_000_000L);
        try {
            PrepareCache.Result<JSONObject> result = cache.get(key, loader, left, true);
            return new Object[]{result.value, result.source.name().toLowerCase(java.util.Locale.ROOT)};
        } catch (InterruptedException cancelled) {
            throw cancelled;
        } catch (TimeoutException late) {
            return new Object[]{null, "timeout"};
        } catch (Exception unavailable) {
            return new Object[]{null, "unavailable"};
        }
    }
}
