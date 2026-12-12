// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import com.haipro.live.policy.Builtins;
import com.haipro.live.policy.DecisionTable;
import com.haipro.live.policy.PolicyReplay;
import com.haipro.live.policy.PolicySlot;
import com.haipro.live.policy.PortSpec;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Run with app_process in a dedicated staging directory, in the same class loader as task-broker.jar.
 * No Android framework calls, owner APIs, tasks, UI, IPC, media, network, or real broker startup.
 * Only the synthetic declarations below are exercised. Run verify separately to test a process restart.
 */
public final class LiveOsArtBench {
    private static final String A = "bench.a", B = "bench.b";
    private static final String SCHEMA = "haipro.live-art-bench/1";
    private static final int CLIENTS = 8;

    private final LiveCapabilityStore store;
    private final LiveCapabilityDefinitions definitions;

    private LiveOsArtBench(File folder) {
        store = new LiveCapabilityStore(folder);
        definitions = new LiveCapabilityDefinitions(store, System::currentTimeMillis);
    }

    private static void check(boolean valid, String what) {
        if (!valid) throw new IllegalStateException("BENCH_FAILED:" + what);
    }

    private JSONObject change(String requestId) throws Exception {
        return new JSONObject().put("requestId", requestId).put("expectedRootRev", store.snapshot().getString("rootRev"));
    }

    private static JSONObject definition(String id, String show) throws Exception {
        return new JSONObject().put("schema", LiveCapabilityDefinitions.ABI).put("abi", 1).put("capId", id)
                .put("targets", new JSONObject().put("type", "task").put("arity", 1))
                .put("writeSet", new JSONArray().put("slot." + id))
                .put("steps", new JSONArray().put(new JSONObject().put("id", "view").put("kind", "project").put("show", show)));
    }

    private JSONObject plan(String requestId, String id, String show, long[] times, int i) throws Exception {
        JSONObject spec = change("plan-" + requestId).put("scope", "type").put("definition", definition(id, show));
        long start = System.nanoTime();
        JSONObject plan = definitions.plan(spec);
        long ns = System.nanoTime() - start;
        if (times != null) times[i] = ns;
        check(!plan.getBoolean("requiresReload") && "genui".equals(plan.getString("route")), "local plan");
        return new JSONObject().put("requestId", requestId).put("expectedRootRev", spec.getString("expectedRootRev"))
                .put("planId", plan.getString("planId")).put("planDigest", plan.getString("planDigest"));
    }

    private JSONObject apply(JSONObject request, long[] times, int i) throws Exception {
        long start = System.nanoTime();
        JSONObject receipt = definitions.mutate("apply", request);
        long ns = System.nanoTime() - start;
        if (times != null) times[i] = ns;
        check("committed".equals(receipt.getString("activation"))
                && receipt.getString("rootRev").equals(store.snapshot().getString("rootRev")), "apply");
        return receipt;
    }

    private static String rev(JSONObject root, String id) throws Exception {
        return root.getJSONObject("active").getJSONObject(id).getString("revId");
    }

    /** Same idempotency key in all threads. The counter must advance exactly once. */
    private JSONObject concurrent() throws Exception {
        long seq = store.snapshot().getLong("seq");
        String request = change("parallel").toString();
        AtomicInteger effects = new AtomicInteger();
        CountDownLatch ready = new CountDownLatch(CLIENTS), start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(CLIENTS);
        List<Future<String>> replies = new ArrayList<>();
        try {
            for (int i = 0; i < CLIENTS; i++) {
                replies.add(pool.submit(() -> {
                    JSONObject args = new JSONObject(request);
                    ready.countDown();
                    check(start.await(20, TimeUnit.SECONDS), "start timeout");
                    JSONObject result = store.commit("bench", args,
                            draft -> new JSONObject().put("effect", effects.incrementAndGet()));
                    return result.getString("operationId");
                }));
            }
            check(ready.await(20, TimeUnit.SECONDS), "workers ready");
            start.countDown();
            String first = replies.get(0).get(20, TimeUnit.SECONDS);
            for (Future<String> reply : replies) check(first.equals(reply.get(20, TimeUnit.SECONDS)), "duplicate receipt");
            check(effects.get() == 1 && store.snapshot().getLong("seq") == seq + 1, "duplicate mutation");
            return new JSONObject().put("clients", CLIENTS).put("effects", effects.get()).put("uniqueReceipts", 1);
        } finally {
            start.countDown();
            pool.shutdownNow();
        }
    }

    private static JSONObject distribution(long[] values) throws Exception {
        long[] sorted = values.clone();
        Arrays.sort(sorted);
        JSONArray raw = new JSONArray();
        for (long ns : values) raw.put(ns);
        return new JSONObject().put("unit", "ns").put("n", values.length).put("p50", sorted[(values.length - 1) / 2])
                .put("p95", sorted[(values.length * 95 + 99) / 100 - 1]).put("raw", raw);
    }

    private static JSONObject decisions(int count) throws Exception {
        String id = "fusion.notch.admission";
        DecisionTable table = new DecisionTable(PolicySlot.fixed(PortSpec.parse(Builtins.port(id)), Builtins.table(id)));
        Map<String, Object> input = new HashMap<>();
        for (String flag : List.of("inChat", "outsideChat", "ack", "tracked", "short", "locked", "immersive", "cardOpen", "hidden"))
            input.put(flag, false);
        input.put("budgetLeft", 2L);
        input.put("ageMs", 45_000L);
        long[] times = new long[count];
        int warmup = 1000;
        for (int i = -warmup; i < count; i++) {
            boolean running = (i & 1) == 0;
            input.put("kind", running ? "running" : "needs");
            long start = System.nanoTime();
            String value = table.decide(input);
            long ns = System.nanoTime() - start;
            check((running ? "line" : "needs").equals(value), "decision");
            if (i >= 0) times[i] = ns;
        }
        return distribution(times).put("port", id).put("warmup", warmup).put("callsPerSample", 1);
    }

    private JSONObject run(File proof, int count) throws Exception {
        check(store.snapshot().getLong("seq") == 0, "initial state");
        JSONObject decision = decisions(count);
        apply(plan("a1", A, "elapsed", null, 0), null, 0);
        String a1 = rev(store.snapshot(), A);
        apply(plan("b1", B, "progress", null, 0), null, 0);
        String b1 = rev(store.snapshot(), B);
        apply(plan("a2", A, "compact", null, 0), null, 0);
        check(!a1.equals(rev(store.snapshot(), A)), "changed A");
        JSONObject undone = definitions.mutate("undo", change("undo-a").put("capId", A).put("targetRev", a1));
        check("committed".equals(undone.getString("activation")) && a1.equals(rev(store.snapshot(), A))
                && b1.equals(rev(store.snapshot(), B)), "selective undo");
        JSONObject race = concurrent();

        long[] plans = new long[count], commits = new long[count];
        JSONObject last = null, receipt = null;
        long before = store.snapshot().getLong("seq");
        for (int i = 0; i < count; i++) {
            String view = (i & 1) == 0 ? "compact" : "elapsed";
            last = plan("sample-" + i, A, view, plans, i);
            receipt = apply(last, commits, i);
            JSONObject active = store.snapshot().getJSONObject("active").getJSONObject(A);
            check(view.equals(LiveCapabilityDefinitions.show(active.getJSONObject("definition"))), "readback");
        }
        JSONObject root = store.snapshot();
        check(root.getLong("seq") == before + count && b1.equals(rev(root, B)), "sample count");
        JSONObject expected = new JSONObject().put("schema", SCHEMA).put("seq", root.getLong("seq"))
                .put("rootRev", root.getString("rootRev")).put("a", rev(root, A)).put("b", b1)
                .put("request", last).put("operationId", receipt.getString("operationId"));
        Files.write(proof.toPath(), expected.toString().getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW);
        return new JSONObject().put("decision", decision).put("plan", distribution(plans))
                .put("apply", distribution(commits)).put("seqBeforeSamples", before).put("seq", root.getLong("seq"))
                .put("selectiveUndo", true).put("concurrentStore", race).put("restartVerified", false);
    }

    private JSONObject verify(File proof) throws Exception {
        check(Files.isRegularFile(proof.toPath(), LinkOption.NOFOLLOW_LINKS) && proof.length() <= 8192, "proof");
        JSONObject expected = new JSONObject(new String(Files.readAllBytes(proof.toPath()), StandardCharsets.UTF_8));
        check(SCHEMA.equals(expected.getString("schema")), "proof version");
        JSONObject root = store.snapshot();
        check(!root.optBoolean("readOnly") && root.getString("rootRev").equals(expected.getString("rootRev"))
                && root.getLong("seq") == expected.getLong("seq") && rev(root, A).equals(expected.getString("a"))
                && rev(root, B).equals(expected.getString("b")), "restart state");
        // There are no in-memory plans in this VM. Only the persisted receipt can satisfy this retry.
        JSONObject replay = definitions.mutate("apply", expected.getJSONObject("request"));
        check(expected.getString("operationId").equals(replay.getString("operationId"))
                && root.getLong("seq") == store.snapshot().getLong("seq"), "restart idempotency");
        return new JSONObject().put("seq", root.getLong("seq")).put("restartVerified", true).put("replayNoWrite", true);
    }

    public static void main(String[] args) throws Exception {
        check(args.length == 2 || args.length == 3, "run DIR [20..50] | verify DIR");
        boolean run = "run".equals(args[0]);
        check(run || ("verify".equals(args[0]) && args.length == 2), "mode");
        int count = args.length == 3 ? Integer.parseInt(args[2]) : 30;
        check(count >= 20 && count <= 50, "sample count");
        File stage = new File(args[1]);
        String vm = System.getProperty("java.vm.name", "unknown");
        boolean android = vm.contains("Dalvik") || vm.contains("ART");
        if (android) check(stage.getPath().matches("/data/local/tmp/[A-Za-z0-9][A-Za-z0-9._-]{0,127}"), "stage");
        check(stage.isAbsolute() && Files.isDirectory(stage.toPath(), LinkOption.NOFOLLOW_LINKS), "isolated directory");
        File root = new File(stage, "art-bench-state");
        if (run) Files.createDirectory(root.toPath());
        check(Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS), "fresh state");
        File proof = new File(root, "restart.json");
        LiveOsArtBench bench = new LiveOsArtBench(new File(root, "store"));
        JSONObject report = run ? bench.run(proof, count) : bench.verify(proof);
        report.put("schema", SCHEMA).put("mode", args[0]).put("vm", vm).put("clock", "System.nanoTime")
                .put("scope", "isolated-local-no-render").put("photon", JSONObject.NULL).put("g4", false).put("ok", true);
        System.out.println(report);
    }
}
