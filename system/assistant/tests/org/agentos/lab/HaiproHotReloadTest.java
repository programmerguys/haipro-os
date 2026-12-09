package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.Random;
import java.util.regex.Pattern;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * M2.2 broker side: RCU rule-bundle hot reload (schema refusals keep the old snapshot, all-or-nothing reloads,
 * concurrent readers never see a torn rule set, watcher latency), the versioned {@code invoke} bus (compatibility
 * routing, bundle routes and deny policy, one snapshot per call, caller context) and the broker-held
 * {@code rollback_index} floor (monotonic, two copies, damage handling). Prints the reload latency it measured.
 */
public final class HaiproHotReloadTest {
    private static int checks;
    static final AtomicLong clock = new AtomicLong(1_800_000_000_000L);

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }
    interface Action { void run() throws Exception; }
    static void rejects(String code, Action action) throws Exception {
        try { action.run(); }
        catch (IllegalArgumentException | IllegalStateException | SecurityException expected) {
            check(String.valueOf(expected.getMessage()).startsWith(code), "Expected " + code + " but got " + expected.getMessage());
            return;
        }
        throw new AssertionError("Expected rejection " + code);
    }

    static File tempDir(String name) throws IOException {
        File dir = Files.createTempDirectory("haipro-" + name).toFile();
        dir.deleteOnExit();
        return dir;
    }

    /** Atomic write the way a well-behaved publisher does it: temp file, then rename. */
    static void put(File dir, String id, String json) throws IOException {
        File tmp = new File(dir, "." + id + ".json.tmp");
        Files.write(tmp.toPath(), json.getBytes(StandardCharsets.UTF_8));
        Files.move(tmp.toPath(), new File(dir, id + ".json").toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    static String bundle(String id, String kind, int version, JSONObject body) {
        return new JSONObject().put("schema", "haipro.bundle/1").put("id", id).put("kind", kind).put("version", version).put("body", body).toString();
    }

    static JSONObject routes(int version, int n) {
        JSONArray list = new JSONArray();
        for (int i = 0; i < n; i++) list.put(new JSONObject().put("capability", "alias.r" + i).put("to", "target.v" + version + "x" + i));
        return new JSONObject().put("routes", list);
    }

    public static void main(String[] args) throws Exception {
        schemaAndAllOrNothing();
        concurrentReadersNeverSeeTornRules();
        watcherLatency();
        invokeBus();
        hostileFilesKeepTheSnapshot();
        replacedDirectoryIsWatchedAgain();
        perFileParseCache();
        watchBatchClassification();
        globsMatchInLinearTime();
        invokePayloadsAreCopies();
        rollbackIndex();
        controlWiring();
        System.out.println("HaiproHotReloadTest passed " + checks + " checks");
    }

    static void schemaAndAllOrNothing() throws Exception {
        File dir = tempDir("bundles");
        RuleBundleRegistry reg = new RuleBundleRegistry(dir, clock::get);
        check(reg.current().revision == 0 && reg.current().bundles.isEmpty(), "Empty start");
        put(dir, "im-routes", bundle("im-routes", "route", 1, new JSONObject().put("routes", new JSONArray()
                .put(new JSONObject().put("capability", "chat.recent").put("to", "ambient.recent")))));
        put(dir, "greeting", bundle("greeting", "prompt", 1, new JSONObject().put("text", "你好").put("locale", "zh")));
        put(dir, "guard", bundle("guard", "policy", 1, new JSONObject().put("deny", new JSONArray().put("ota.*")).put("maxPayloadBytes", 4096)));
        put(dir, "wechat", bundle("wechat", "trigger", 1, new JSONObject().put("triggers", new JSONArray()
                .put(new JSONObject().put("id", "team").put("source", "wechat").put("match", new JSONObject().put("channel", "Team"))
                        .put("invoke", new JSONObject().put("capability", "ambient.ingest").put("payload", new JSONObject()))))));
        JSONObject r = reg.reload();
        check(r.getBoolean("changed") && r.getLong("revision") == 1, "First load: " + r);
        RuleBundleRegistry.Snapshot v1 = reg.current();
        check(v1.bundles.size() == 4 && v1.resolve("chat.recent").equals("ambient.recent") && v1.prompts.get("greeting").equals("你好")
                && v1.denied("ota.apply") && !v1.denied("ambient.recent") && v1.maxPayloadBytes == 4096 && v1.triggers.size() == 1, "Parsed snapshot");
        check(!reg.reload(false).getBoolean("changed") && !reg.reload().getBoolean("changed") && reg.current() == v1, "Unchanged content publishes nothing");
        boolean immutable = false;
        try { v1.routes.put("x.y", "z.w"); } catch (UnsupportedOperationException expected) { immutable = true; }
        check(immutable, "Snapshots are immutable");

        String[][] bad = {
                {"bad-schema", new JSONObject(bundle("bad-schema", "prompt", 1, new JSONObject().put("text", "x"))).put("schema", "haipro.bundle/2").toString(), "BUNDLE_SCHEMA_INVALID"},
                {"wrong-name", bundle("other-id", "prompt", 1, new JSONObject().put("text", "x")), "BUNDLE_ID_INVALID"},
                {"bad-kind", bundle("bad-kind", "macro", 1, new JSONObject()), "BUNDLE_KIND_INVALID"},
                {"bad-version", bundle("bad-version", "prompt", 0, new JSONObject().put("text", "x")), "BUNDLE_VERSION_INVALID"},
                {"extra-field", new JSONObject(bundle("extra-field", "prompt", 1, new JSONObject().put("text", "x"))).put("exec", "rm").toString(), "BUNDLE_FIELD_UNKNOWN"},
                {"long-prompt", bundle("long-prompt", "prompt", 1, new JSONObject().put("text", "x".repeat(RuleBundleRegistry.MAX_PROMPT_CHARS + 1))), "BUNDLE_PROMPT_INVALID"},
                {"bad-cap", bundle("bad-cap", "route", 1, new JSONObject().put("routes", new JSONArray().put(new JSONObject().put("capability", "Bad Cap").put("to", "a.b")))), "BUNDLE_CAPABILITY_INVALID"},
                {"self-route", bundle("self-route", "route", 1, new JSONObject().put("routes", new JSONArray().put(new JSONObject().put("capability", "a.b").put("to", "a.b")))), "BUNDLE_ROUTE_CHAIN"},
                {"chain", bundle("chain", "route", 1, new JSONObject().put("routes", new JSONArray().put(new JSONObject().put("capability", "ambient.recent").put("to", "x.y")))), "BUNDLE_ROUTE_CHAIN"},
                {"dup-route", bundle("dup-route", "route", 1, new JSONObject().put("routes", new JSONArray().put(new JSONObject().put("capability", "chat.recent").put("to", "x.y")))), "BUNDLE_ROUTE_DUPLICATE"},
                {"bad-policy", bundle("bad-policy", "policy", 1, new JSONObject().put("deny", new JSONArray().put("(.*)"))), "BUNDLE_POLICY_INVALID"},
                {"tiny-limit", bundle("tiny-limit", "policy", 1, new JSONObject().put("maxPayloadBytes", 10)), "BUNDLE_POLICY_INVALID"},
                {"bad-trigger", bundle("bad-trigger", "trigger", 1, new JSONObject().put("triggers", new JSONArray().put(new JSONObject().put("id", "t").put("source", "wechat")))), "BUNDLE_TRIGGERS_INVALID"},
                {"not-json", "{\"schema\":\"haipro.bundle/1\",\"id\":", "BUNDLE_JSON_INVALID"},
        };
        for (String[] c : bad) {
            put(dir, c[0], c[1]);
            JSONObject refused = reg.reload();
            check(!refused.getBoolean("changed") && refused.getJSONObject("error").getString("code").equals(c[2])
                    && java.util.Arrays.asList(refused.getJSONObject("error").getString("file").split(",")).contains(c[0] + ".json"), c[0] + " -> " + refused);
            check(reg.current() == v1, c[0] + ": the old snapshot must stay published");
            check(new File(dir, c[0] + ".json").delete(), "cleanup");
        }
        // All or nothing: a valid change next to an invalid file is not applied either.
        put(dir, "greeting", bundle("greeting", "prompt", 2, new JSONObject().put("text", "早上好")));
        put(dir, "broken", "{");
        check(reg.reload().has("error") && reg.current() == v1 && reg.current().prompts.get("greeting").equals("你好"), "All-or-nothing reload");
        check(reg.status().getJSONObject("lastError").getString("code").equals("BUNDLE_JSON_INVALID") && reg.status().getLong("rejected") >= bad.length, "Status reports the refusal");
        check(new File(dir, "broken.json").delete(), "cleanup");
        JSONObject fixed = reg.reload();
        check(fixed.getBoolean("changed") && reg.current().revision == 2 && reg.current().prompts.get("greeting").equals("早上好") && !reg.status().has("lastError"), "Recovered: " + fixed);
        // Temp files and dot files are never read.
        Files.write(new File(dir, ".half.json").toPath(), "{".getBytes(StandardCharsets.UTF_8));
        check(!reg.reload().has("error"), "Dot files are ignored");
        // Deleting a bundle is a change too.
        check(new File(dir, "guard.json").delete(), "delete");
        check(reg.reload().getBoolean("changed") && !reg.current().denied("ota.apply") && reg.current().maxPayloadBytes == RuleBundleRegistry.DEFAULT_MAX_PAYLOAD, "Deletion reloads");
    }

    /**
     * 8 readers spin on current() while one writer replaces a 64-route bundle 300 times. Every snapshot a reader
     * sees must be internally consistent (all routes from one version), revisions never go backwards for a reader,
     * and a snapshot a reader holds never changes under it.
     */
    static void concurrentReadersNeverSeeTornRules() throws Exception {
        File dir = tempDir("rcu");
        RuleBundleRegistry reg = new RuleBundleRegistry(dir, clock::get);
        put(dir, "table", bundle("table", "route", 1, routes(1, 64)));
        reg.reload();
        AtomicBoolean stop = new AtomicBoolean();
        AtomicReference<String> failure = new AtomicReference<>();
        AtomicLong reads = new AtomicLong();
        List<Thread> readers = new ArrayList<>();
        CountDownLatch started = new CountDownLatch(8);
        for (int t = 0; t < 8; t++) {
            Thread reader = new Thread(() -> {
                long lastRevision = 0;
                started.countDown();
                while (!stop.get() && failure.get() == null) {
                    RuleBundleRegistry.Snapshot s = reg.current();
                    if (s.revision < lastRevision) failure.set("revision went backwards");
                    lastRevision = s.revision;
                    String first = s.resolve("alias.r0");
                    String version = first.substring("target.v".length(), first.indexOf('x'));
                    for (int i = 0; i < 64; i++) {
                        if (!s.resolve("alias.r" + i).equals("target.v" + version + "x" + i)) { failure.set("torn snapshot at revision " + s.revision); break; }
                    }
                    if (!s.resolve("alias.r63").equals("target.v" + version + "x63")) failure.set("held snapshot changed");
                    reads.incrementAndGet();
                }
            });
            reader.start();
            readers.add(reader);
        }
        started.await();
        List<Long> swapMicros = new ArrayList<>();
        for (int v = 2; v <= 301; v++) {
            put(dir, "table", bundle("table", "route", v, routes(v, 64)));
            JSONObject r = reg.reload();
            check(r.getBoolean("changed"), "Writer reload " + v + ": " + r);
            swapMicros.add(r.getLong("micros"));
        }
        stop.set(true);
        for (Thread reader : readers) reader.join();
        check(failure.get() == null, "RCU readers: " + failure.get());
        check(reg.current().resolve("alias.r5").equals("target.v301x5") && reg.current().revision == 301, "Last version published");
        Collections.sort(swapMicros);
        System.out.println("RCU parse+publish of a 64-route bundle (n=300): p50=" + swapMicros.get(150) / 1000.0 + "ms p95=" + swapMicros.get(285) / 1000.0
                + "ms max=" + swapMicros.get(299) / 1000.0 + "ms; " + reads.get() + " concurrent snapshot reads, 0 torn");
    }

    /** File saved -> new snapshot visible to readers, through the watcher thread (n=30). */
    static void watcherLatency() throws Exception {
        File dir = tempDir("watch");
        RuleBundleRegistry reg = new RuleBundleRegistry(dir, clock::get);
        put(dir, "p", bundle("p", "prompt", 1, new JSONObject().put("text", "v1")));
        reg.reload();
        reg.startWatching();
        Thread.sleep(100);
        List<Double> latencies = new ArrayList<>();
        for (int v = 2; v <= 31; v++) {
            long before = reg.current().revision;
            long t0 = System.nanoTime();
            put(dir, "p", bundle("p", "prompt", v, new JSONObject().put("text", "v" + v)));
            while (reg.current().revision == before) {
                if (System.nanoTime() - t0 > 3_000_000_000L) throw new AssertionError("Watcher never picked up version " + v);
                Thread.onSpinWait();
            }
            latencies.add((System.nanoTime() - t0) / 1e6);
            check(reg.current().prompts.get("p").equals("v" + v), "Watcher loaded v" + v);
            Thread.sleep(15);
        }
        // An invalid save through the watcher keeps the old rules.
        RuleBundleRegistry.Snapshot good = reg.current();
        put(dir, "p", "{\"schema\":\"haipro.bundle/1\"}");
        Thread.sleep(300);
        check(reg.current() == good && reg.status().has("lastError"), "Watcher refuses an invalid save");
        String mode = reg.status().getBoolean("watching") ? "WatchService" : "50 ms fingerprint poll";
        reg.stopWatching();
        Collections.sort(latencies);
        double p50 = latencies.get(15), p95 = latencies.get(28);
        System.out.printf("RCU hot reload, file saved -> visible to new requests (n=30, %s): p50=%.2fms p95=%.2fms max=%.2fms%n",
                mode, p50, p95, latencies.get(29));
        check(p50 < 100, "Reload p50 must be under 100 ms, was " + p50);
        check(p95 < 250, "Reload p95 sanity bound, was " + p95);
    }

    static void invokeBus() throws Exception {
        File dir = tempDir("invoke");
        RuleBundleRegistry reg = new RuleBundleRegistry(dir, clock::get);
        List<String> calls = new ArrayList<>();
        InvokeBus.Legacy legacy = (action, payload) -> {
            calls.add(action + " " + payload);
            return new JSONObject().put("action", action).put("payload", payload);
        };
        java.util.Set<String> actions = java.util.Set.of("ambient/recent", "ambient/main-thread", "ota/apply", "workitems/list", "invoke");
        InvokeBus bus = new InvokeBus(() -> reg, actions);
        JSONObject r = bus.invoke(new JSONObject().put("v", 1).put("capability", "ambient.recent").put("payload", new JSONObject().put("limit", 3)), legacy);
        check(r.getString("schema").equals("haipro.invoke/1") && r.getBoolean("ok") && r.getString("resolved").equals("ambient.recent")
                && r.getJSONObject("result").getString("action").equals("ambient/recent") && r.getLong("bundleRevision") == 0, "Compat route: " + r);
        check(bus.invoke(new JSONObject().put("capability", "ambient.main-thread"), legacy).getJSONObject("result").getString("action").equals("ambient/main-thread"), "Dashes and default version");
        check(bus.capabilities().contains("ambient.recent") && bus.capabilities().contains("bundles.status") && !bus.capabilities().contains("invoke"), "Capability list");
        rejects("INVOKE_VERSION_UNSUPPORTED", () -> bus.invoke(new JSONObject().put("v", 2).put("capability", "ambient.recent"), legacy));
        rejects("INVOKE_CAPABILITY_INVALID", () -> bus.invoke(new JSONObject().put("capability", "ambient/recent"), legacy));
        rejects("INVOKE_CAPABILITY_UNKNOWN", () -> bus.invoke(new JSONObject().put("capability", "nothing.here"), legacy));
        rejects("INVOKE_PAYLOAD_INVALID", () -> bus.invoke(new JSONObject().put("capability", "ambient.recent").put("payload", "x"), legacy));
        rejects("UNSUPPORTED_PARAMETER", () -> bus.invoke(new JSONObject().put("capability", "ambient.recent").put("action", "ota/apply"), legacy));
        // Bundles: an alias and a deny policy, applied atomically with the reload.
        put(dir, "aliases", bundle("aliases", "route", 1, new JSONObject().put("routes", new JSONArray()
                .put(new JSONObject().put("capability", "chat.recent").put("to", "ambient.recent"))
                .put(new JSONObject().put("capability", "update.now").put("to", "ota.apply")))));
        put(dir, "guard", bundle("guard", "policy", 1, new JSONObject().put("deny", new JSONArray().put("ota.*")).put("maxPayloadBytes", 1024)));
        put(dir, "hello", bundle("hello", "prompt", 1, new JSONObject().put("text", "hi")));
        reg.reload();
        r = bus.invoke(new JSONObject().put("capability", "chat.recent"), legacy);
        check(r.getString("resolved").equals("ambient.recent") && r.getLong("bundleRevision") == 1, "Alias: " + r);
        int before = calls.size();
        rejects("INVOKE_DENIED:ota.apply", () -> bus.invoke(new JSONObject().put("capability", "ota.apply"), legacy));
        rejects("INVOKE_DENIED:update.now", () -> bus.invoke(new JSONObject().put("capability", "update.now"), legacy));
        check(calls.size() == before, "Denied calls never reach the action");
        rejects("INVOKE_PAYLOAD_TOO_LARGE", () -> bus.invoke(new JSONObject().put("capability", "ambient.recent")
                .put("payload", new JSONObject().put("pad", "x".repeat(2000))), legacy));
        check(bus.invoke(new JSONObject().put("capability", "bundles.prompt").put("payload", new JSONObject().put("id", "hello")), legacy)
                .getJSONObject("result").getString("text").equals("hi"), "Native capability reads the snapshot");
        check(bus.invoke(new JSONObject().put("capability", "bundles.status"), legacy).getJSONObject("result").getLong("revision") == 1, "bundles.status");
        // One snapshot per call: a reload during the routed action does not change what this call resolved.
        InvokeBus.Legacy reloading = (action, payload) -> {
            put(dir, "aliases", bundle("aliases", "route", 2, new JSONObject().put("routes", new JSONArray()
                    .put(new JSONObject().put("capability", "chat.recent").put("to", "workitems.list")))));
            reg.reload();
            return new JSONObject().put("action", action);
        };
        r = bus.invoke(new JSONObject().put("capability", "chat.recent"), reloading);
        check(r.getLong("bundleRevision") == 1 && r.getJSONObject("result").getString("action").equals("ambient/recent"), "Old call stays on its snapshot: " + r);
        r = bus.invoke(new JSONObject().put("capability", "chat.recent"), legacy);
        check(r.getLong("bundleRevision") == 2 && r.getString("resolved").equals("workitems.list"), "Next call sees the new snapshot: " + r);
    }

    /**
     * Red team P0-4: a symlink (to another file, or to /dev/zero), a FIFO or an oversized file in the bundle directory
     * is refused without following it, blocking on it or reading it whole, and the published snapshot stays.
     */
    static void hostileFilesKeepTheSnapshot() throws Exception {
        File dir = tempDir("hostile");
        RuleBundleRegistry reg = new RuleBundleRegistry(dir, clock::get);
        put(dir, "greeting", bundle("greeting", "prompt", 1, new JSONObject().put("text", "hello")));
        check(reg.reload().getBoolean("changed"), "Baseline load");
        RuleBundleRegistry.Snapshot good = reg.current();
        File outside = new File(tempDir("outside"), "evil.json");
        Files.write(outside.toPath(), bundle("evil", "prompt", 1, new JSONObject().put("text", "pwned")).getBytes(StandardCharsets.UTF_8));
        String[][] hostile = {
                {"evil", "symlink to a valid bundle outside the directory", "BUNDLE_NOT_REGULAR"},
                {"zero", "symlink to /dev/zero", "BUNDLE_NOT_REGULAR"},
                {"pipe", "FIFO", "BUNDLE_NOT_REGULAR"},
                {"huge", "file one byte over the limit", "BUNDLE_TOO_LARGE"},
        };
        for (String[] h : hostile) {
            File f = new File(dir, h[0] + ".json");
            switch (h[0]) {
                case "evil": Files.createSymbolicLink(f.toPath(), outside.toPath()); break;
                case "zero": Files.createSymbolicLink(f.toPath(), new File("/dev/zero").toPath()); break;
                case "pipe": {
                    Process mk = new ProcessBuilder("mkfifo", f.getPath()).inheritIO().start();
                    check(mk.waitFor() == 0, "mkfifo");
                    break;
                }
                default: {
                    byte[] big = new byte[(int) RuleBundleRegistry.MAX_FILE_BYTES + 1];
                    Arrays.fill(big, (byte) ' ');
                    Files.write(f.toPath(), big);
                }
            }
            long t0 = System.nanoTime();
            JSONObject r = reg.reload();
            long ms = (System.nanoTime() - t0) / 1_000_000;
            check(r.has("error") && r.getJSONObject("error").getString("code").equals(h[2]) && r.getJSONObject("error").getString("file").equals(h[0] + ".json"),
                    h[1] + " must be refused with " + h[2] + ": " + r);
            check(reg.current() == good && reg.current().prompts.get("greeting").equals("hello") && !reg.current().prompts.containsKey("evil"),
                    h[1] + ": the old snapshot must stay published");
            check(ms < 2000, h[1] + ": refused without blocking (" + ms + " ms)");
            check(f.delete(), "cleanup " + h[0]);
        }
        // The bounded reader itself never returns more than the limit, even for a file that claims to be small.
        rejectsBundle("BUNDLE_NOT_REGULAR", () -> RuleBundleRegistry.readBounded(new File("/dev/zero").toPath(), "zero"));
        check(reg.reload().getBoolean("changed") == false && !reg.reload().has("error"), "Clean again after the hostile files are gone");
    }

    interface BundleAction { void run() throws Exception; }
    static void rejectsBundle(String code, BundleAction action) throws Exception {
        try { action.run(); }
        catch (RuleBundleRegistry.BundleException expected) { check(expected.code.equals(code), "Expected " + code + " got " + expected.code); return; }
        throw new AssertionError("Expected " + code);
    }

    /**
     * Red team P1-4: the bundle directory is replaced by renaming a new one over it. The old watch is dead (its key
     * resets to invalid); the registry re-registers on the new directory, and the file-key fingerprint notices the
     * replacement even when names, sizes and modification times are identical.
     */
    static void replacedDirectoryIsWatchedAgain() throws Exception {
        File parent = tempDir("swap");
        File dir = new File(parent, "bundles");
        check(dir.mkdir(), "mkdir");
        RuleBundleRegistry reg = new RuleBundleRegistry(dir, clock::get);
        FileTime stamp = FileTime.fromMillis(1_700_000_000_000L);
        put(dir, "p", bundle("p", "prompt", 1, new JSONObject().put("text", "AAAA")));
        Files.setLastModifiedTime(new File(dir, "p.json").toPath(), stamp);
        reg.reload();
        reg.startWatching();
        Thread.sleep(150);
        for (String text : new String[] {"BBBB", "CCCC"}) {
            File next = new File(parent, "bundles.next");
            check(next.mkdir(), "mkdir next");
            put(next, "p", bundle("p", "prompt", 1, new JSONObject().put("text", text))); // same name, size, version
            Files.setLastModifiedTime(new File(next, "p.json").toPath(), stamp);         // and the same mtime
            File old = new File(parent, "bundles.old-" + text);
            Files.move(dir.toPath(), old.toPath(), StandardCopyOption.ATOMIC_MOVE);
            Files.move(next.toPath(), dir.toPath(), StandardCopyOption.ATOMIC_MOVE);
            long t0 = System.nanoTime();
            while (!text.equals(reg.current().prompts.get("p"))) {
                if (System.nanoTime() - t0 > 5_000_000_000L) throw new AssertionError("Replaced directory never reloaded (" + text + ")");
                Thread.sleep(5);
            }
            check(true, "Replaced directory reloaded: " + text);
            // Still watched afterwards: a plain save in the new directory is picked up too.
            put(dir, "q", bundle("q", "prompt", 1, new JSONObject().put("text", "after-" + text)));
            t0 = System.nanoTime();
            while (!("after-" + text).equals(reg.current().prompts.get("q"))) {
                if (System.nanoTime() - t0 > 5_000_000_000L) throw new AssertionError("Save after the swap never reloaded (" + text + ")");
                Thread.sleep(5);
            }
            check(new File(dir, "q.json").delete(), "cleanup q");
            Thread.sleep(150);
        }
        reg.stopWatching();
    }

    /** Red team P1-4: deny globs are matched without regex backtracking, with the old semantics. */
    static void globsMatchInLinearTime() throws Exception {
        String[][] table = {
                {"ota.*", "ota.apply", "true"}, {"ota.*", "otb.apply", "false"}, {"*", "ambient.recent", "true"},
                {"*.recent", "ambient.recent", "true"}, {"a*c", "abc", "true"}, {"a*c", "abd", "false"},
                {"a**b", "ab", "true"}, {"ambient.recent", "ambient.recent", "true"}, {"ambient.recent", "ambient.recents", "false"},
                {"*a", "", "false"}, {"*", "", "true"}, {"a*b*c", "aXbc", "false"}, {"a*b*c", "axxbyyc", "true"},
        };
        for (String[] row : table) {
            check(RuleBundleRegistry.globMatches(row[0], row[1]) == Boolean.parseBoolean(row[2]), "glob " + row[0] + " vs " + row[1]);
        }
        // Same answers as the old regex translation on random globs and capabilities.
        Random rnd = new Random(42);
        String alphabet = "ab.-_*";
        for (int i = 0; i < 20000; i++) {
            StringBuilder g = new StringBuilder(), t = new StringBuilder();
            for (int k = 1 + rnd.nextInt(8); k > 0; k--) g.append(alphabet.charAt(rnd.nextInt(alphabet.length())));
            for (int k = rnd.nextInt(12); k > 0; k--) t.append(alphabet.charAt(rnd.nextInt(alphabet.length() - 1)));
            check(RuleBundleRegistry.globMatches(g.toString(), t.toString()) == oldRegex(g.toString()).matcher(t).matches(),
                    "glob equivalence " + g + " vs " + t);
        }
        // The ReDoS shape: many stars and a tail that never matches, against the longest possible capability.
        String evil = "a*".repeat(79) + "z";
        String text = "a".repeat(32) + ".a" + "a".repeat(47) + ".a" + "a".repeat(47) + ".a" + "a".repeat(47) + ".a" + "a".repeat(47);
        check(RuleBundleRegistry.GLOB.matcher(evil).matches(), "the evil glob passes validation");
        long t0 = System.nanoTime();
        for (int i = 0; i < 100; i++) check(!RuleBundleRegistry.globMatches(evil, text), "no match");
        double ms = (System.nanoTime() - t0) / 1e6 / 100;
        System.out.printf("Deny glob worst case (79 stars, %d-char capability): %.3f ms per match%n", text.length(), ms);
        check(ms < 5, "Glob matching must stay in the millisecond range, was " + ms + " ms");
        // The policy uses it: a deny with that glob loads and evaluates promptly.
        File dir = tempDir("redos");
        RuleBundleRegistry reg = new RuleBundleRegistry(dir, clock::get);
        put(dir, "guard", bundle("guard", "policy", 1, new JSONObject().put("deny", new JSONArray().put(evil).put("ota.*"))));
        check(reg.reload().getBoolean("changed"), "Evil glob policy loads");
        t0 = System.nanoTime();
        check(!reg.current().denied(text) && reg.current().denied("ota.apply"), "Policy evaluation");
        check((System.nanoTime() - t0) / 1e6 < 50, "Policy evaluation stays fast");
    }

    /** The regex translation the registry used before (the semantics reference). */
    static Pattern oldRegex(String glob) {
        StringBuilder re = new StringBuilder();
        for (char c : glob.toCharArray()) {
            if (c == '*') re.append("[a-z0-9_.-]*");
            else if (c == '.') re.append("\\.");
            else re.append(Pattern.quote(String.valueOf(c)));
        }
        return Pattern.compile(re.toString());
    }

    /** Red team P2: handlers get a private copy of the payload; trigger lists never expose snapshot objects. */
    static void invokePayloadsAreCopies() throws Exception {
        File dir = tempDir("copies");
        RuleBundleRegistry reg = new RuleBundleRegistry(dir, clock::get);
        put(dir, "hooks", bundle("hooks", "trigger", 1, new JSONObject().put("triggers", new JSONArray()
                .put(new JSONObject().put("id", "t1").put("source", "ambient").put("invoke", new JSONObject().put("capability", "ambient.recent"))))));
        reg.reload();
        InvokeBus bus = new InvokeBus(() -> reg, java.util.Set.of("ambient/recent"));
        bus.register("test.mutate", payload -> { payload.put("injected", true); return new JSONObject(); });
        JSONObject callerPayload = new JSONObject().put("limit", 1);
        bus.invoke(new JSONObject().put("capability", "test.mutate").put("payload", callerPayload), (a, p) -> new JSONObject());
        check(!callerPayload.has("injected"), "A handler must not mutate the caller's payload");
        bus.invoke(new JSONObject().put("capability", "ambient.recent").put("payload", callerPayload), (a, p) -> { p.put("legacy", 1); return new JSONObject(); });
        check(!callerPayload.has("legacy"), "A legacy action must not mutate the caller's payload");
        JSONObject listed = bus.invoke(new JSONObject().put("capability", "bundles.triggers"), (a, p) -> new JSONObject())
                .getJSONObject("result").getJSONArray("triggers").getJSONObject(0);
        listed.put("source", "tampered");
        check(reg.current().triggers.get(0).getString("source").equals("ambient"), "Listed triggers are copies, the snapshot is untouched");
    }

    static void rollbackIndex() throws Exception {
        File dir = tempDir("rollback");
        RollbackIndexStore store = new RollbackIndexStore(dir, clock::get);
        check(store.control("rollback/get", new JSONObject().put("component", "jsBundle")).getLong("floor") == 0, "Empty floor");
        JSONObject raised = store.control("rollback/raise", new JSONObject().put("component", "jsBundle").put("index", 7).put("buildId", "b-7"));
        check(raised.getBoolean("raised") && raised.getLong("floor") == 7, "Raise: " + raised);
        check(!store.control("rollback/raise", new JSONObject().put("component", "jsBundle").put("index", 7)).getBoolean("raised"), "Equal is a no-op");
        rejects("ROLLBACK_INDEX_DOWNGRADE:jsBundle", () -> store.control("rollback/raise", new JSONObject().put("component", "jsBundle").put("index", 6)));
        check(!store.control("rollback/check", new JSONObject().put("component", "jsBundle").put("index", 6)).getBoolean("accepted"), "Old build refused");
        check(store.control("rollback/check", new JSONObject().put("component", "jsBundle").put("index", 8)).getBoolean("accepted"), "Newer build accepted");
        rejects("ROLLBACK_COMPONENT_INVALID", () -> store.control("rollback/get", new JSONObject().put("component", "../x")));
        rejects("ROLLBACK_INDEX_INVALID", () -> store.control("rollback/check", new JSONObject().put("component", "jsBundle").put("index", -1)));
        rejects("ROLLBACK_INDEX_INVALID", () -> store.control("rollback/check", new JSONObject().put("component", "jsBundle").put("index", "9")));
        rejects("ROLLBACK_BUILD_INVALID", () -> store.control("rollback/raise", new JSONObject().put("component", "jsBundle").put("index", 9).put("buildId", "a b")));
        rejects("UNSUPPORTED_PARAMETER", () -> store.control("rollback/raise", new JSONObject().put("component", "jsBundle").put("index", 9).put("force", true)));
        store.control("rollback/raise", new JSONObject().put("component", "broker").put("index", 3));
        // Restart: both copies agree.
        RollbackIndexStore again = new RollbackIndexStore(dir, clock::get);
        check(again.floor("jsBundle") == 7 && again.floor("broker") == 3, "Floors survive a restart");
        // One copy damaged (or rolled back by hand): the maximum of the readable copies wins.
        Files.write(new File(dir, "rollback-index.json").toPath(), "{garbage".getBytes(StandardCharsets.UTF_8));
        check(new RollbackIndexStore(dir, clock::get).floor("jsBundle") == 7, "Floor survives one damaged copy");
        Files.write(new File(dir, "rollback-index-b.json").toPath(),
                new JSONObject().put("version", 1).put("floors", new JSONObject().put("jsBundle", new JSONObject().put("index", 1))).toString().getBytes(StandardCharsets.UTF_8));
        RollbackIndexStore mixed = new RollbackIndexStore(dir, clock::get);
        check(mixed.floor("jsBundle") >= 1, "A lowered copy alone cannot go below what it says");
        mixed.control("rollback/raise", new JSONObject().put("component", "jsBundle").put("index", 9));
        RollbackIndexStore healed = new RollbackIndexStore(dir, clock::get);
        check(healed.floor("jsBundle") == 9, "A raise rewrites both copies");
        // Both copies destroyed: reported, never silent.
        Files.write(new File(dir, "rollback-index.json").toPath(), "x".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(dir, "rollback-index-b.json").toPath(), "x".getBytes(StandardCharsets.UTF_8));
        check(new RollbackIndexStore(dir, clock::get).control("rollback/get", new JSONObject()).getBoolean("damaged"), "Both copies damaged is reported");
    }

    static void controlWiring() throws Exception {
        WorkItemStore items = new WorkItemStore(new HaiproWorkItemsTest.Memory(), clock::get);
        RemoteNodeBridge remote = new RemoteNodeBridge(() -> null, name -> null, new HaiproWorkItemsTest.Memory(),
                (m, u, h, b) -> { throw new IOException("offline"); }, clock::get, items);
        HaiproControl control = new HaiproControl(items, new HeartbeatEvaluator(items, ZoneId.of("UTC")), remote, (s, f) -> new JSONObject());
        rejects("BUNDLES_UNAVAILABLE", () -> control.control(new JSONObject().put("action", "bundles/status")));
        rejects("ROLLBACK_UNAVAILABLE", () -> control.control(new JSONObject().put("action", "rollback/get")));
        // invoke works without bundles and runs the existing action with its own validation.
        items.add(new JSONObject().put("title", "Ship M2.2"));
        JSONObject r = control.control(new JSONObject().put("action", "invoke").put("capability", "workitems.list").put("payload", new JSONObject()));
        check(r.getJSONObject("result").getJSONArray("items").length() == 1, "invoke -> workitems/list: " + r);
        rejects("UNSUPPORTED_PARAMETER", () -> control.control(new JSONObject().put("action", "invoke").put("capability", "workitems.list")
                .put("payload", new JSONObject().put("bogus", 1))));
        rejects("INVOKE_CAPABILITY_UNKNOWN", () -> control.control(new JSONObject().put("action", "invoke").put("capability", "invoke.invoke")));
        File bundles = tempDir("control-bundles");
        put(bundles, "guard", bundle("guard", "policy", 1, new JSONObject().put("deny", new JSONArray().put("workitems.*"))));
        RuleBundleRegistry reg = new RuleBundleRegistry(bundles, clock::get);
        control.attachBundles(reg);
        try {
            rejects("INVOKE_DENIED:workitems.list", () -> control.control(new JSONObject().put("action", "invoke").put("capability", "workitems.list")));
            check(control.control(new JSONObject().put("action", "bundles/status")).getLong("revision") == 1, "bundles/status");
            check(control.control(new JSONObject().put("action", "bundles/reload")).has("revision"), "bundles/reload");
            // The old action path is unaffected by invoke policy (compatibility).
            check(control.control(new JSONObject().put("action", "workitems/list")).getJSONArray("items").length() == 1, "Legacy RPC unchanged");
        } finally {
            reg.stopWatching();
        }
        control.rollback = new RollbackIndexStore(tempDir("control-rollback"), clock::get);
        check(control.control(new JSONObject().put("action", "rollback/raise").put("component", "jsBundle").put("index", 4)).getBoolean("raised"), "rollback/raise via haipro");
        r = control.control(new JSONObject().put("action", "invoke").put("capability", "rollback.check").put("payload", new JSONObject().put("component", "jsBundle").put("index", 3)));
        check(!r.getJSONObject("result").getBoolean("accepted"), "invoke -> rollback/check");
        check(HaiproControl.ACTIONS.contains("invoke") && HaiproControl.ACTIONS.contains("rollback/raise"), "Actions registered");
    }

    /**
     * Single-file changes re-read one file, not the directory: the poll and watch paths reuse every cached parse whose
     * (name, fileKey, size, mtime) is unchanged; a watch event naming a file drops its cache even when its attributes
     * were forged back; an explicit reload re-reads everything.
     */
    static void perFileParseCache() throws Exception {
        File dir = tempDir("cache");
        RuleBundleRegistry reg = new RuleBundleRegistry(dir, clock::get);
        int n = 200;
        for (int i = 0; i < n; i++) put(dir, "r" + i, bundle("r" + i, "route", 1, new JSONObject().put("routes", new JSONArray().put(new JSONObject().put("capability", "alias.f" + i).put("to", "target.f" + i)))));
        long t0 = System.nanoTime();
        check(reg.reload().getBoolean("changed"), "first load");
        double fullMs = (System.nanoTime() - t0) / 1e6;
        JSONObject s0 = reg.status();
        check(s0.getLong("filesParsed") == n && s0.getLong("filesReused") == 0, "first load parses all: " + s0);

        // One file changes (atomic rename): the poll path re-reads exactly that file.
        put(dir, "r7", bundle("r7", "route", 2, new JSONObject().put("routes", new JSONArray().put(new JSONObject().put("capability", "alias.f7").put("to", "target.changed")))));
        long t1 = System.nanoTime();
        JSONObject r = reg.reload(false);
        double oneMs = (System.nanoTime() - t1) / 1e6;
        JSONObject s1 = reg.status();
        check(r.getBoolean("changed") && reg.current().resolve("alias.f7").equals("target.changed"), "poll picked up r7: " + r);
        check(s1.getLong("filesParsed") == n + 1 && s1.getLong("filesReused") == n - 1, "only r7 re-parsed: " + s1);
        System.out.printf("Bundle reload, 1 of %d files changed: full parse %.2fms -> cached %.2fms%n", n, fullMs, oneMs);

        // In-place rewrite with the same size and a forged-back mtime: invisible to attributes, so only a watch event
        // naming the file (dirty set) may re-read it, and it does.
        File f = new File(dir, "r9.json");
        java.nio.file.attribute.FileTime mtime = Files.getLastModifiedTime(f.toPath());
        String before = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        String after = before.replace("target.f9", "target.g9");
        check(after.length() == before.length(), "same size rewrite");
        Files.write(f.toPath(), after.getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(f.toPath(), mtime);
        check(reg.reload(true, java.util.Set.of("r9.json")).getBoolean("changed") && reg.current().resolve("alias.f9").equals("target.g9"), "dirty name re-read");
        JSONObject s2 = reg.status();
        check(s2.getLong("filesParsed") == n + 2, "one more parse: " + s2);

        // A file that becomes invalid refuses the set; fixing it re-reads only that file again.
        put(dir, "r3", "{");
        check(reg.reload(false).has("error") && reg.current().resolve("alias.f3").equals("target.f3"), "invalid file refused, old rules stay");
        put(dir, "r3", bundle("r3", "route", 3, new JSONObject().put("routes", new JSONArray().put(new JSONObject().put("capability", "alias.f3").put("to", "target.h3")))));
        long parsedBefore = reg.status().getLong("filesParsed");
        check(reg.reload(false).getBoolean("changed") && reg.current().resolve("alias.f3").equals("target.h3"), "fixed");
        check(reg.status().getLong("filesParsed") == parsedBefore + 1, "fix re-reads one file");

        // Cross-file rules still run over cached bundles: a new file duplicating a cached route is refused.
        put(dir, "dup", bundle("dup", "route", 1, new JSONObject().put("routes", new JSONArray().put(new JSONObject().put("capability", "alias.f5").put("to", "x.y")))));
        JSONObject dup = reg.reload(false);
        check(dup.has("error") && dup.getJSONObject("error").getString("code").equals("BUNDLE_ROUTE_DUPLICATE"), "duplicate vs cached file: " + dup);
        check(new File(dir, "dup.json").delete(), "cleanup");
        check(!reg.reload(false).has("error"), "back to valid");

        // Deleted files leave the published set and the cache; the same content digest publishes nothing.
        check(new File(dir, "r0.json").delete(), "delete r0");
        check(reg.reload(false).getBoolean("changed") && !reg.current().bundles.containsKey("r0"), "deletion");
        String digest = reg.current().digest;
        long explicitBefore = reg.status().getLong("filesParsed");
        check(!reg.reload().getBoolean("changed") && reg.current().digest.equals(digest), "explicit reload, same digest");
        check(reg.status().getLong("filesParsed") == explicitBefore + n - 1, "explicit reload re-reads everything");
    }

    static WatchEvent<Path> event(WatchEvent.Kind<Path> kind, String name) {
        return new WatchEvent<>() {
            public WatchEvent.Kind<Path> kind() { return kind; }
            public int count() { return 1; }
            public Path context() { return java.nio.file.Paths.get(name); }
        };
    }

    /** CREATE (rename into place) and DELETE reload at once, MODIFY debounces, temp/dot-only drains reload nothing. */
    static void watchBatchClassification() throws Exception {
        RuleBundleRegistry.WatchBatch rename = new RuleBundleRegistry.WatchBatch();
        rename.add(List.of(event(StandardWatchEventKinds.ENTRY_CREATE, ".p.json.tmp"), event(StandardWatchEventKinds.ENTRY_MODIFY, ".p.json.tmp"),
                event(StandardWatchEventKinds.ENTRY_DELETE, ".p.json.tmp"), event(StandardWatchEventKinds.ENTRY_CREATE, "p.json")));
        check(rename.relevant() && !rename.modified && !rename.all && rename.names.equals(java.util.Set.of("p.json")), "atomic rename: immediate, one dirty name");
        RuleBundleRegistry.WatchBatch temp = new RuleBundleRegistry.WatchBatch();
        temp.add(List.of(event(StandardWatchEventKinds.ENTRY_CREATE, ".p.json.tmp"), event(StandardWatchEventKinds.ENTRY_MODIFY, ".p.json.tmp"), event(StandardWatchEventKinds.ENTRY_CREATE, "notes.txt")));
        check(!temp.relevant(), "temp-file-only drain reloads nothing");
        RuleBundleRegistry.WatchBatch inPlace = new RuleBundleRegistry.WatchBatch();
        inPlace.add(List.of(event(StandardWatchEventKinds.ENTRY_MODIFY, "p.json")));
        check(inPlace.relevant() && inPlace.modified, "in-place write debounces");
        RuleBundleRegistry.WatchBatch deleted = new RuleBundleRegistry.WatchBatch();
        deleted.add(List.of(event(StandardWatchEventKinds.ENTRY_DELETE, "p.json")));
        check(deleted.relevant() && !deleted.modified, "delete: immediate");
        RuleBundleRegistry.WatchBatch overflow = new RuleBundleRegistry.WatchBatch();
        overflow.add(List.of(new WatchEvent<Object>() {
            public WatchEvent.Kind<Object> kind() { return StandardWatchEventKinds.OVERFLOW; }
            public int count() { return 1; }
            public Object context() { return null; }
        }));
        check(overflow.relevant() && overflow.all, "overflow: full re-read");
    }
}
