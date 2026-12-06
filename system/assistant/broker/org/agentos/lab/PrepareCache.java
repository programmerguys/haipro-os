package org.agentos.lab;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * One value a turn's preparation reads from a slow device source (a subprocess or a {@code content
 * call}), kept so the turn never waits for that source longer than its budget.
 *
 * <ul>
 *   <li><b>Fresh</b> (same key, loaded within the TTL, not invalidated since): returned at once.</li>
 *   <li>Otherwise one load starts (single flight: callers asking for the same key share it) and the
 *       caller waits at most its budget. When the load misses the budget, the last value is returned
 *       instead (whatever its key) and the load keeps running to refresh the cache for the next turn.
 *       With no last value at all the caller gets {@link TimeoutException}.</li>
 *   <li>{@link #invalidate} (after a local write) makes every held value stale: the next read waits
 *       for a new load within its budget before it falls back.</li>
 * </ul>
 *
 * A stale value can also be served without waiting at all ({@code waitWhenStale=false}): for sources
 * that change rarely (installed apps, build properties) the refresh then only benefits the next turn.
 *
 * <p>Waiting is also skipped when it cannot pay off: if the running load, judged by how long the last
 * loads took, will not land within the budget, the last value is returned at once instead of after the
 * whole budget. On the phone a {@code content call} takes ~1.2 s, so a warm turn waited its entire
 * 800 ms memory budget on every message only to fall back anyway. An invalidated value still waits.
 */
final class PrepareCache<T> {
    interface Loader<T> { T load() throws Exception; }

    /** How a value was obtained; for the turn's timing line and the tests. */
    enum Source { FRESH, LOADED, STALE }

    static final class Result<T> {
        final T value;
        final Source source;
        Result(T value, Source source) { this.value = value; this.source = source; }
    }

    /** Daemon loader threads shared by every cache: a load never keeps the broker alive. */
    static final ExecutorService LOADERS = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "prepare-cache-load");
        t.setDaemon(true);
        return t;
    });

    private final String name;
    private final long ttlNanos;
    private final Executor executor;
    private final LongSupplier nanos;
    private final AtomicInteger loads = new AtomicInteger();

    // Guarded by this.
    private boolean hasValue;
    private T value;
    private String valueKey;
    private long loadedAt, valueGeneration, generation;
    private CompletableFuture<T> inflight;
    private String inflightKey;
    private long inflightGeneration, inflightStartedAt;
    /** Durations of the two most recent finished loads; -1 until known. */
    private long lastLoadNanos = -1, priorLoadNanos = -1;

    PrepareCache(String name, long ttlMillis, Executor executor, LongSupplier nanos) {
        this.name = name;
        this.ttlNanos = TimeUnit.MILLISECONDS.toNanos(ttlMillis);
        this.executor = executor;
        this.nanos = nanos;
    }

    PrepareCache(String name, long ttlMillis) { this(name, ttlMillis, LOADERS, System::nanoTime); }

    /** Number of loads started (subprocesses spawned) so far. */
    int loads() { return loads.get(); }

    synchronized boolean hasValue() { return hasValue; }

    /** Every value held now is stale; a load already running counts as stale too once it lands. */
    synchronized void invalidate() { generation++; }

    /** A value read live elsewhere (for example by an explicit tool query): fresh from now. */
    synchronized void put(String key, T fresh) { store(key, generation, fresh); }

    private void store(String key, long loadGeneration, T loaded) {
        if (hasValue && loadGeneration < valueGeneration) return; // an older load never replaces a newer value
        hasValue = true;
        value = loaded;
        valueKey = key;
        valueGeneration = loadGeneration;
        loadedAt = nanos.getAsLong();
    }

    private boolean freshLocked(String key) {
        return hasValue && valueGeneration == generation && Objects.equals(valueKey, key)
                && nanos.getAsLong() - loadedAt < ttlNanos;
    }

    /** Starts (or joins) the load of [key] without waiting; a fresh value needs none. */
    CompletableFuture<T> refresh(String key, Loader<T> loader) {
        CompletableFuture<T> started;
        long loadGeneration;
        synchronized (this) {
            if (freshLocked(key)) return CompletableFuture.completedFuture(value);
            if (inflight != null && !inflight.isDone() && Objects.equals(inflightKey, key) && inflightGeneration == generation)
                return inflight;
            started = new CompletableFuture<>();
            loadGeneration = generation;
            inflight = started;
            inflightKey = key;
            inflightGeneration = loadGeneration;
            inflightStartedAt = nanos.getAsLong();
        }
        loads.incrementAndGet();
        try {
            executor.execute(() -> {
                long began = nanos.getAsLong();
                try {
                    T loaded = loader.load();
                    synchronized (PrepareCache.this) { timed(began); store(key, loadGeneration, loaded); }
                    started.complete(loaded);
                } catch (Throwable failure) {
                    synchronized (PrepareCache.this) { timed(began); }
                    started.completeExceptionally(failure);
                }
            });
        } catch (RuntimeException rejected) {
            started.completeExceptionally(rejected);
        }
        return started;
    }

    private void timed(long began) {
        priorLoadNanos = lastLoadNanos;
        lastLoadNanos = Math.max(0, nanos.getAsLong() - began);
    }

    /**
     * Whether [load], if it is the running load, is expected to land later than [budgetMillis] from
     * now. The estimate is the shorter of the last two load times, so one slow outlier does not make
     * a turn give up on a load that usually arrives in time.
     */
    private synchronized boolean hopeless(CompletableFuture<T> load, long budgetMillis) {
        if (load != inflight || load.isDone() || lastLoadNanos < 0) return false;
        long estimate = priorLoadNanos < 0 ? lastLoadNanos : Math.min(lastLoadNanos, priorLoadNanos);
        long remaining = inflightStartedAt + estimate - nanos.getAsLong();
        return remaining > TimeUnit.MILLISECONDS.toNanos(Math.max(0, budgetMillis));
    }

    /**
     * The value for [key] within [budgetMillis] (see the class comment). A stale value is returned
     * without waiting when [waitWhenStale] is false and nothing invalidated it.
     */
    Result<T> get(String key, Loader<T> loader, long budgetMillis, boolean waitWhenStale) throws Exception {
        T fallback;
        boolean hadValue, invalidated;
        synchronized (this) {
            if (freshLocked(key)) return new Result<>(value, Source.FRESH);
            hadValue = hasValue;
            fallback = value;
            invalidated = hasValue && valueGeneration != generation;
        }
        CompletableFuture<T> load = refresh(key, loader);
        if (hadValue && !invalidated && (!waitWhenStale || hopeless(load, budgetMillis))) return new Result<>(fallback, Source.STALE);
        try {
            return new Result<>(load.get(Math.max(0, budgetMillis), TimeUnit.MILLISECONDS), Source.LOADED);
        } catch (TimeoutException late) {
            if (hadValue) return new Result<>(fallback, Source.STALE);
            throw new TimeoutException(name + "_BUDGET_EXCEEDED");
        } catch (ExecutionException failed) {
            if (hadValue) return new Result<>(fallback, Source.STALE);
            Throwable cause = failed.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw failed;
        }
    }
}
