// SPDX-License-Identifier: Apache-2.0
import fixture.Measure;
import org.agentos.live.MethodRuntime;
import org.agentos.live.MethodRuntime.Body;
import org.agentos.live.MethodRuntime.Fault;
import org.agentos.live.MethodRuntime.Result;
import org.agentos.live.MethodRuntime.Snapshot;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Java 17 only. The transformed fixture is compiled as ordinary Java 11. */
public final class WeaveTest {
    private static final String TYPE = "fixture.Measure#";
    private static final String INT = TYPE + "scaled(I)I";
    private static final String DOUBLE = TYPE + "scaled(D)D";
    private static final String FLOAT = TYPE + "combine(FID)F";
    private static final String LEAF = TYPE + "leaf(D)D";
    private static final String PAIR = TYPE + "pair(DD)D";
    private static final String INNER = "fixture.Measure$Inner#scaled(D)D";
    private static final String CONSTANT = TYPE + "constant()I";
    private static final String DYNAMIC = TYPE + "dynamic()I";
    private static final Map<String, String[]> symbols = new HashMap<>();
    private static int checks;

    private static void equal(Object expected, Object actual) {
        if (!expected.equals(actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
        checks++;
    }

    private static void checkManifest(Path directory) throws IOException {
        List<String> rows = Files.readAllLines(directory.resolve("methods.tsv"));
        equal("id\tresult\tsymbols\tpublic", rows.get(0));
        for (String row : rows.subList(1, rows.size())) {
            String[] columns = row.split("\t", -1);
            equal(4, columns.length);
            equal(columns[0].substring(columns[0].lastIndexOf(')') + 1), columns[1]);
            equal(Boolean.toString(!columns[0].equals(LEAF)), columns[3]);
            String[] names = columns[2].isEmpty() ? new String[0] : columns[2].split(",");
            if (symbols.put(columns[0], names) != null) throw new AssertionError("Duplicate method");
        }
        equal(Set.of(INT, DOUBLE, FLOAT, LEAF, PAIR, INNER, CONSTANT, DYNAMIC), symbols.keySet());
        equal(List.of("x", "gain"), Arrays.asList(symbols.get(DOUBLE)));
        equal(List.of("x", "BASE"), Arrays.asList(symbols.get(INT)));
        equal(List.of("a", "b", "c"), Arrays.asList(symbols.get(FLOAT)));
        equal(List.of("BASE"), Arrays.asList(symbols.get(CONSTANT)));
        equal(0, symbols.get(DYNAMIC).length);
        String excluded = Files.readString(directory.resolve("excluded.tsv"));
        for (String method : List.of("varargs", "tick", "write", "current", "block", "locked",
                "indirectDynamic", "dirty", "indirectDirty", "reserved", "wrongScope", "staticShadow")) {
            equal(true, excluded.contains(TYPE + method + "("));
        }
    }

    private static Body body(String target, String version, String source) {
        return new Body(target, version, source, symbols.get(target));
    }

    private static Snapshot policy(String version, String expression) {
        return new Snapshot(Map.of(DOUBLE, body(DOUBLE, version, expression)));
    }

    private static void originals(Measure m) throws Exception {
        equal(10d, m.scaled(5d));
        equal(9, m.scaled(5));
        equal(6f, Measure.combine(1f, 2, 3d));
        equal(4, Measure.constant());
        equal(4, m.dynamic());
        equal(5d, m.pair(-3, 2));
        equal(8d, new Measure.Inner().scaled(1d));
        equal(11, m.staticShadow(7));
        equal(8d, m.wrongScope(6));
        equal(4d, m.varargs(4d, 5d));
        equal(0, m.current());
        Snapshot empty = new Snapshot(Map.of());
        Result<Double> none = empty.read(() -> m.scaled(5d));
        equal(10d, none.value);
        equal(Map.of(), none.used);
    }

    private static void policies(Measure m) throws Exception {
        Map<String, Body> entries = new LinkedHashMap<>();
        entries.put(DOUBLE, body(DOUBLE, "a", "x + gain"));
        entries.put(FLOAT, body(FLOAT, "b", "a + b * c"));
        entries.put(INT, body(INT, "c", "BASE - x"));
        entries.put(LEAF, body(LEAF, "d", "x * 3"));
        entries.put(INNER, body(INNER, "e", "x - 1"));
        entries.put(CONSTANT, body(CONSTANT, "f", "BASE + 10"));
        // Attempt to publish preconstructed entries for explicitly excluded functions.
        entries.put(TYPE + "tick()I", new Body(TYPE + "tick()I", "bad", "99", new String[0]));
        entries.put(TYPE + "varargs([D)D", new Body(TYPE + "varargs([D)D", "bad", "99", new String[0]));
        Snapshot active = new Snapshot(entries);
        entries.clear();
        Result<Double> r = active.read(() -> {
            equal(7d, m.scaled(5d));
            equal(8d, new Measure(3).scaled(5d));
            equal(-1, m.scaled(5));
            equal(7f, Measure.combine(1, 2, 3));
            equal(-3d, m.pair(-3, 2));
            equal(0d, new Measure.Inner().scaled(1));
            equal(14, m.dynamic());
            equal(1, m.tick());
            equal(1, m.current());
            equal(4d, m.varargs(4, 5));
            return 10d;
        });
        equal(10d, r.value);
        equal(Map.of(DOUBLE,"a",FLOAT,"b",INT,"c",LEAF,"d",INNER,"e",CONSTANT,"f"), r.used);
        equal(10d, m.scaled(5d));
        equal(1, m.current());
        try {
            r.used.clear();
            throw new AssertionError("Receipt is mutable");
        } catch (UnsupportedOperationException expected) { checks++; }
        try {
            new Snapshot(Map.of(INT, body(DOUBLE, "wrong", "2")));
            throw new AssertionError("Owner mismatch accepted");
        } catch (IllegalArgumentException e) { equal("OWNER_MISMATCH", e.getMessage()); }
    }

    private static void invalidResult(Measure m, String key, String expression,
                                      MethodRuntime.Reader<?> read) throws Exception {
        Snapshot invalid = new Snapshot(Map.of(key, body(key, "bad", expression)));
        try {
            invalid.read(read);
            throw new AssertionError("Invalid result accepted");
        } catch (Fault f) {
            equal(key, f.target);
            equal("bad", f.revision);
            equal("INVALID_NUMERIC_RESULT", f.getMessage());
            equal(true, f.getCause() instanceof ArithmeticException);
        }
        equal(true, MethodRuntime.lookup(key) == null);
        equal(6d, m.scaled(3d));
        equal(7, m.scaled(3));
        equal(6f, Measure.combine(1, 2, 3));
        equal(5d, policy("recovered", "x + gain").read(() -> m.scaled(3d)).value);
    }

    private static void failureIsolation(Measure m) throws Exception {
        invalidResult(m, INT, "1.5", () -> m.scaled(3));
        invalidResult(m, INT, "2147483648", () -> m.scaled(3));
        invalidResult(m, INT, "-2147483649", () -> m.scaled(3));
        invalidResult(m, FLOAT, "1e200", () -> Measure.combine(1, 2, 3));
        invalidResult(m, DOUBLE, "1 / (x - x)", () -> m.scaled(3d));
        invalidResult(m, DOUBLE, "min(2,1e200*1e200)", () -> m.scaled(3d));
        try {
            policy("first","3").read(() -> { throw new IOException("fixture"); });
            throw new AssertionError("Reader exception swallowed");
        } catch (IOException e) { equal("fixture", e.getMessage()); }
        equal(6d, m.scaled(3d));
    }

    private static void concurrent(Measure m) throws Exception {
        Snapshot old = policy("old", "x + gain");
        Snapshot next = policy("next", "x * gain + 1");
        AtomicReference<Snapshot> published = new AtomicReference<>(old);
        CountDownLatch paused = new CountDownLatch(1), resume = new CountDownLatch(1);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<Result<List<Double>>> prior = worker.submit(() -> published.get().read(() -> {
                double first = m.scaled(4d);
                paused.countDown();
                if (!resume.await(10, TimeUnit.SECONDS)) throw new AssertionError("Test stalled");
                return List.of(first, m.scaled(4d));
            }));
            equal(true, paused.await(10, TimeUnit.SECONDS));
            published.set(next);
            Result<Double> later = published.get().read(() -> {
                try {
                    old.read(() -> m.scaled(4d));
                    throw new AssertionError("Mixed generation accepted");
                } catch (IllegalStateException e) { equal("MIXED_GENERATIONS", e.getMessage()); }
                return next.read(() -> m.scaled(4d)).value;
            });
            equal(9d, later.value);
            equal(Map.of(DOUBLE, "next"), later.used);
            equal(8d, m.scaled(4d));
            resume.countDown();
            Result<List<Double>> completed = prior.get(10, TimeUnit.SECONDS);
            equal(List.of(6d, 6d), completed.value);
            equal(Map.of(DOUBLE, "old"), completed.used);
            equal(8d, worker.submit(() -> m.scaled(4d)).get(10, TimeUnit.SECONDS));
        } finally {
            resume.countDown();
            worker.shutdownNow();
        }
    }

    public static void main(String[] args) throws Exception {
        checkManifest(Path.of(args[0]));
        Measure m = new Measure(2);
        originals(m);
        policies(m);
        failureIsolation(m);
        concurrent(m);
        System.out.println("PASS generated methods and invocation scopes, " + checks + " checks");
    }
}
