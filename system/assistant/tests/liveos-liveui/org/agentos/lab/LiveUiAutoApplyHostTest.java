// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;

/**
 * Live UI auto hot reload ({@link LiveUiAutoApplyQueue}): the files an agent's ordinary edits land in the workspace are
 * hot-cut one after another on the real B3 hot patcher and simulated app of {@link LiveUiHostTest.Rig}, and the turn
 * becomes one version. Covers path confinement (traversal, prefix tricks, tests, native folders), an edit pair whose
 * first half does not compile (skipped quietly, nothing on screen changes, the second half goes live), one version and
 * one undo per round, {@code liveui/write} routed to the caller's turn, merging edits that land during a cut, a busy
 * hot patcher, a failing dispatch, the progress topic and that no thread outlives a turn.
 */
final class LiveUiAutoApplyHostTest {
    private LiveUiAutoApplyHostTest() {}

    private static void check(boolean value, String reason) { LiveUiHostTest.check(value, reason); }
    private static void eq(Object expected, Object actual, String what) { LiveUiHostTest.eq(expected, actual, what); }

    static void run(File esbuild, String esbuildSha) throws Exception {
        confinement();
        endToEnd(esbuild, esbuildSha);
        writeRoutes(esbuild, esbuildSha);
        merging();
        busyAndFailures();
        quietTurn();
        eq(0, LiveUiAutoApplyQueue.openTurns(), "no turn is left open");
        System.out.println("LiveUiAutoApplyHostTest: passed");
    }

    /** A dispatch that records calls and answers from a script (no phone). */
    static final class Fake implements LiveUiAutoApplyQueue.Dispatch {
        final List<String> calls = new CopyOnWriteArrayList<>();
        final List<JSONObject> specs = new CopyOnWriteArrayList<>();
        final List<JSONObject> progress = new CopyOnWriteArrayList<>();
        volatile CountDownLatch gate;
        volatile CountDownLatch entered;
        volatile int busyFirst;
        volatile boolean throwOnCut;

        @Override public JSONObject call(String action, JSONObject spec, String caller) throws Exception {
            if (action.equals("livedata/set")) { progress.add(spec.getJSONObject("value").put("_ttl", spec.getLong("ttlMs")).put("_topic", spec.getString("topic"))); return new JSONObject(); }
            calls.add(action + (spec.optBoolean("record", true) ? " record" : " cut"));
            specs.add(new JSONObject(spec.toString()));
            CountDownLatch in = entered;
            if (in != null) in.countDown();
            CountDownLatch g = gate;
            if (g != null && !g.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("gate never opened");
            if (busyFirst > 0) { busyFirst--; throw new HotPatchRejected("LIVE_UI_BUSY", "another lane is shipping"); }
            if (throwOnCut && !spec.optBoolean("record", true)) throw new IllegalStateException("app gone");
            return spec.optBoolean("record", true) ? new JSONObject().put("outcome", "noop").put("recorded", true).put("revId", "r1")
                    : new JSONObject().put("outcome", "committed").put("totalMs", 400.0);
        }
    }

    static void waitFor(BooleanSupplier condition, String what) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > until) throw new AssertionError("timed out waiting: " + what);
            Thread.sleep(10);
        }
    }

    // --------------------------------------------------------------------------------------------- confinement

    static void confinement() throws Exception {
        LiveUiAutoApplyQueue q = new LiveUiAutoApplyQueue(new Fake(), new File("/data/haipro/evolve/liveui/workspace"), "t-confine", "turn-confine", 100, 1);
        String ws = "/data/haipro/evolve/liveui/workspace/";
        eq("src/livehome/LiveHomeRoot.tsx", q.keyOf(ws + "src/livehome/LiveHomeRoot.tsx"), "an absolute workspace source is its key");
        eq("src/liveshell/Panel.jsx", q.keyOf("file://" + ws + "src/liveshell/Panel.jsx"), "file:// is dropped");
        eq("src/a.js", q.keyOf(ws + "src/a.js"), ".js");
        eq("src/a.ts", q.keyOf(ws + "src/a.ts"), ".ts");
        for (String bad : new String[] {
                ws + "src/livehome/../../state.json",          // traversal out of the workspace
                ws + "src/../src/livehome/LiveHomeRoot.tsx",    // traversal that lands back inside: refused anyway
                ws + "src/./livehome/LiveHomeRoot.tsx",
                "/data/haipro/evolve/liveui/workspace2/src/a.tsx", // prefix trick
                "/data/haipro/evolve/liveui/workspace",          // the folder itself
                "src/livehome/LiveHomeRoot.tsx",                 // relative: agy's cwd, not the workspace
                "/data/local/agentos/work/src/livehome/LiveHomeRoot.tsx",
                ws + "state.json", ws + "README.md",             // not under src/
                ws + "src/livehome/LiveHomeRoot.test.tsx",       // a test
                ws + "src/node_modules/react/index.js", ws + "src/android/x.ts",
                ws + "src/livehome/notes.md", ws + "src/livehome/.hidden.ts",
                ws + "src//livehome/x.ts", ws + "src\\livehome\\x.ts", ws + "src/livehome/x\n.ts", null, ""}) {
            eq(null, q.keyOf(bad), "not a live-UI source: " + bad);
            check(!q.edited(bad), "ignored: " + bad);
        }
        q.finished("completed");
        check(q.awaitDone(5000) && !q.startedThreads(), "nothing inside: no thread ever started");
    }

    // --------------------------------------------------------------------------------------------- end to end

    /** agy's edit tool writes the file itself; the queue hears the absolute path. */
    static void diskEdit(LiveUiHostTest.Rig rig, LiveUiAutoApplyQueue q, String key, String content) throws Exception {
        File file = new File(rig.root, "evolve/liveui/workspace/" + key);
        file.getParentFile().mkdirs();
        Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
        check(q.edited(file.getPath()), "a workspace source is queued: " + key);
    }

    static void endToEnd(File esbuild, String esbuildSha) throws Exception {
        LiveUiHostTest.Rig rig = new LiveUiHostTest.Rig();
        try {
            LiveUiHistoryHostTest.deploy(rig, esbuild, esbuildSha);
            List<JSONObject> progress = new CopyOnWriteArrayList<>();
            List<String> applies = new CopyOnWriteArrayList<>();
            LiveUiAutoApplyQueue.Dispatch dispatch = (action, spec, caller) -> {
                if (action.equals("livedata/set")) { progress.add(spec.getJSONObject("value").put("_ttl", spec.getLong("ttlMs"))); return new JSONObject(); }
                applies.add(action + (spec.optBoolean("record", true) ? " record" : " cut"));
                return rig.liveui.control(action, spec, caller);
            };
            LiveUiAutoApplyQueue q = new LiveUiAutoApplyQueue(dispatch, new File(rig.root, "evolve/liveui/workspace"), "conv-agy", "turn-e2e", 5000, 10);

            // 1. One edit: live at once, and no version yet.
            diskEdit(rig, q, "src/livehome/theme.ts", LiveUiHistoryHostTest.ORANGE);
            waitFor(() -> q.cuts() == 1, "the first cut");
            check(rig.overlayKeys().contains("src/livehome/theme.ts"), "the edited file is in the overlay: " + rig.overlayKeys());
            eq(0, LiveUiHistoryHostTest.history(rig).getJSONArray("revisions").length(), "an intermediate cut records no version");

            // 2. A pair: Card imports Badge, which is not written yet → that cut does not compile and is skipped quietly.
            List<String> overlayBefore = rig.overlayKeys();
            diskEdit(rig, q, "src/livehome/Card.tsx", LiveUiHistoryHostTest.CARD_WITH_BADGE);
            waitFor(() -> q.skipped() == 1, "the half-written pair is skipped");
            eq(overlayBefore, rig.overlayKeys(), "a cut that does not compile leaves the screen as it was");
            JSONObject failed = q.log().get(q.log().size() - 1);
            eq("compile_failed", failed.getString("outcome"), "the skip is logged with its outcome");
            //    …and the second half makes both go live together.
            diskEdit(rig, q, "src/livehome/Badge.tsx", LiveUiHistoryHostTest.BADGE);
            waitFor(() -> q.cuts() == 2, "the completed pair goes live");
            check(rig.overlayKeys().containsAll(List.of("src/livehome/Card.tsx", "src/livehome/Badge.tsx", "src/livehome/theme.ts")), "pair live: " + rig.overlayKeys());

            // 3. The turn ends: one version for the round.
            q.finished("completed");
            check(q.awaitDone(20_000), "the lane finishes");
            check(q.threadsEnded(), "no worker thread outlives the turn");
            check(!q.edited(new File(rig.root, "evolve/liveui/workspace/src/livehome/theme.ts").getPath()), "an edit after the turn is not queued");
            JSONObject h = LiveUiHistoryHostTest.history(rig);
            eq(1, h.getJSONArray("revisions").length(), "exactly one version for the round");
            String summary = h.getJSONArray("revisions").getJSONObject(0).getString("summary");
            eq("agent edit: livehome/theme.ts, livehome/Card.tsx, livehome/Badge.tsx", summary, "the version names the edited files");
            eq(List.of("liveui/apply cut", "liveui/apply cut", "liveui/apply cut", "liveui/apply record"), applies, "three cuts, one record");
            check(q.committed().optBoolean("recorded"), "the commit says it recorded: " + q.committed());

            // 4. Progress: applying → … → done, short ttls, on liveui.applying.
            JSONObject last = progress.get(progress.size() - 1);
            eq("done", last.getString("state"), "the last progress is done");
            eq(LiveUiAutoApplyQueue.SETTLED_TTL_MS, last.getLong("_ttl"), "done expires soon");
            check(progress.stream().anyMatch(p -> p.optString("state").equals("applying") && p.optString("path").equals("src/livehome/Card.tsx")), "applying names the file");
            check(progress.stream().filter(p -> p.optString("state").equals("applying")).allMatch(p -> p.optLong("_ttl") == LiveUiAutoApplyQueue.APPLYING_TTL_MS), "applying ttl");
            eq(2, last.getInt("cuts"), "two cuts went live");
            eq(1, last.getInt("skipped"), "one was skipped");

            // 5. One undo takes the whole round back.
            JSONObject undone = rig.call("liveui/undo", new JSONObject().put("waitMs", 5000));
            check(undone.optString("outcome").equals("committed") || undone.optString("outcome").equals("pending"), "undo goes live: " + undone);
            eq("factory", LiveUiHistoryHostTest.history(rig).getString("head"), "back at the factory UI");
            check(LiveUiHistoryHostTest.workspace(rig).get("src/livehome/Badge.tsx") == null, "the round's new file is gone");
            eq(LiveUiHostTest.THEME, LiveUiHistoryHostTest.content(rig, "src/livehome/theme.ts"), "theme back");
            check(rig.overlayKeys().isEmpty(), "nothing of the round is live: " + rig.overlayKeys());

            // 6. A round whose only edit never compiles: nothing live, nothing recorded.
            LiveUiAutoApplyQueue broken = new LiveUiAutoApplyQueue(dispatch, new File(rig.root, "evolve/liveui/workspace"), "conv-agy", "turn-broken", 5000, 10);
            diskEdit(rig, broken, "src/livehome/Card.tsx", LiveUiHistoryHostTest.CARD_WITH_BADGE);
            broken.finished("interrupted");
            check(broken.awaitDone(20_000) && broken.threadsEnded(), "broken round ends");
            eq(0, broken.cuts(), "nothing went live");
            check(!broken.committed().optBoolean("recorded"), "nothing recorded: " + broken.committed());
            eq("compile_failed", broken.committed().optString("outcome"), "the commit says why");
            eq("factory", LiveUiHistoryHostTest.history(rig).getString("head"), "head unchanged");
        } finally {
            rig.close();
        }
    }

    /** liveui/write in an agent turn hot-cuts by itself; outside a turn it keeps its old meaning. */
    static void writeRoutes(File esbuild, String esbuildSha) throws Exception {
        LiveUiHostTest.Rig rig = new LiveUiHostTest.Rig();
        try {
            LiveUiHistoryHostTest.deploy(rig, esbuild, esbuildSha);
            JSONObject outside = rig.write("src/livehome/theme.ts", LiveUiHistoryHostTest.GOLD);
            check(!outside.getBoolean("autoApply"), "no open turn: the write waits for liveui/apply");
            check(rig.overlayKeys().isEmpty(), "nothing went live");

            LiveUiAutoApplyQueue.Dispatch dispatch = (action, spec, caller) -> action.equals("livedata/set") ? new JSONObject() : rig.liveui.control(action, spec, caller);
            // The rig's caller is conv-e2e: its own turn takes the write.
            LiveUiAutoApplyQueue mine = new LiveUiAutoApplyQueue(dispatch, new File(rig.root, "evolve/liveui/workspace"), "conv-e2e", "turn-write", 5000, 10);
            LiveUiAutoApplyQueue other = new LiveUiAutoApplyQueue(dispatch, new File(rig.root, "evolve/liveui/workspace"), "conv-other", "turn-other", 5000, 10);
            JSONObject inside = rig.write("src/livehome/theme.ts", LiveUiHistoryHostTest.ORANGE);
            check(inside.getBoolean("autoApply") && !inside.getBoolean("applied"), "an open turn: the write is queued for a cut");
            waitFor(() -> mine.cuts() == 1, "liveui/write is hot-cut");
            eq(0, other.cuts(), "another conversation's turn is not involved");
            check(rig.overlayKeys().contains("src/livehome/theme.ts"), "live");
            // The explicit apply that follows (backward compatible) finds it live and records the version.
            JSONObject explicit = rig.apply();
            eq("noop", explicit.getString("outcome"), "already live");
            check(explicit.getBoolean("recorded"), "the explicit apply records it: " + explicit);
            other.finished("completed");
            mine.finished("completed");
            check(mine.awaitDone(20_000) && other.awaitDone(20_000), "lanes end");
            check(!other.startedThreads(), "the untouched turn never started a thread");
            check(!mine.committed().optBoolean("recorded"), "the round's commit records nothing twice: " + mine.committed());
            eq(1, LiveUiHistoryHostTest.history(rig).getJSONArray("revisions").length(), "one version, from the explicit apply");

            // With one turn open, a write from another caller (e.g. the -1 page's own conversation id) still reaches it.
            LiveUiAutoApplyQueue only = new LiveUiAutoApplyQueue(dispatch, new File(rig.root, "evolve/liveui/workspace"), "conv-elsewhere", "turn-only", 5000, 10);
            check(rig.write("src/livehome/theme.ts", LiveUiHistoryHostTest.GOLD).getBoolean("autoApply"), "the only open turn takes it");
            waitFor(() -> only.cuts() == 1, "cut");
            only.finished("completed");
            check(only.awaitDone(20_000) && only.threadsEnded(), "ends");
            eq(2, LiveUiHistoryHostTest.history(rig).getJSONArray("revisions").length(), "its round is one more version");
        } finally {
            rig.close();
        }
    }

    // --------------------------------------------------------------------------------------------- scheduling

    /** Edits that land while a cut is in flight are merged into one next cut. */
    static void merging() throws Exception {
        Fake fake = new Fake();
        fake.gate = new CountDownLatch(1);
        fake.entered = new CountDownLatch(1);
        String ws = "/w/";
        LiveUiAutoApplyQueue q = new LiveUiAutoApplyQueue(fake, new File("/w"), "t-merge", "turn-merge", 100, 1);
        check(q.edited(ws + "src/a.tsx"), "first edit");
        check(fake.entered.await(5, TimeUnit.SECONDS), "the first cut is running");
        for (String f : new String[] {"src/b.tsx", "src/c.ts", "src/a.tsx", "src/d.jsx", "src/e.js"}) check(q.edited(ws + f), "edit during the cut: " + f);
        fake.gate.countDown();
        waitFor(() -> q.cuts() == 2, "exactly one merged cut follows");
        Thread.sleep(50);
        eq(List.of("liveui/apply cut", "liveui/apply cut"), new ArrayList<>(fake.calls), "five edits during a cut → one more cut, not five");
        fake.gate = null;
        q.finished("completed");
        check(q.awaitDone(5000) && q.threadsEnded(), "ends without a leak");
        eq(List.of("liveui/apply cut", "liveui/apply cut", "liveui/apply record"), new ArrayList<>(fake.calls), "then one record");
        JSONObject record = fake.specs.get(2);
        eq("agent edit: a.tsx, b.tsx, c.ts (+2)", record.getString("summary"), "the round's summary");
        check(!record.has("record"), "the record is a plain liveui/apply");
        check(fake.specs.get(0).getBoolean("record") == false, "cuts pass record: false");
        for (JSONObject p : fake.progress) eq(LiveUiAutoApplyQueue.TOPIC, p.getString("_topic"), "progress topic");
        eq("done", fake.progress.get(fake.progress.size() - 1).getString("state"), "done last");
    }

    static void busyAndFailures() throws Exception {
        Fake busy = new Fake();
        busy.busyFirst = 2;
        LiveUiAutoApplyQueue q = new LiveUiAutoApplyQueue(busy, new File("/w"), "t-busy", "turn-busy", 100, 1);
        q.edited("/w/src/a.tsx");
        waitFor(() -> q.cuts() == 1, "a busy hot patcher is waited out");
        eq(3, busy.calls.size(), "two busy answers, then the cut");
        q.finished("completed");
        check(q.awaitDone(5000) && q.threadsEnded(), "ends");

        Fake gone = new Fake();
        gone.throwOnCut = true;
        LiveUiAutoApplyQueue g = new LiveUiAutoApplyQueue(gone, new File("/w"), "t-gone", "turn-gone", 100, 1);
        g.edited("/w/src/a.tsx");
        waitFor(() -> g.skipped() == 1, "a throwing cut is skipped");
        gone.throwOnCut = false;
        g.edited("/w/src/b.tsx");
        waitFor(() -> g.cuts() == 1, "the next edit goes on");
        eq("error", g.log().get(0).getString("outcome"), "the failure is logged");
        eq("IllegalStateException", g.log().get(0).getString("code"), "with its code");
        g.finished("failed");
        check(g.awaitDone(5000) && g.threadsEnded(), "ends");
        check(g.committed().optBoolean("recorded"), "the round is still recorded on a failed turn");
    }

    static void quietTurn() throws Exception {
        Fake fake = new Fake();
        LiveUiAutoApplyQueue q = new LiveUiAutoApplyQueue(fake, new File("/w"), "t-quiet", "turn-quiet", 100, 1);
        check(!q.edited("/elsewhere/src/a.tsx"), "outside");
        q.finished("completed");
        q.finished("completed"); // twice is harmless
        check(q.awaitDone(1000) && !q.startedThreads(), "a turn without live-UI edits starts no thread");
        check(fake.calls.isEmpty() && fake.progress.isEmpty(), "and calls nothing");
    }
}
