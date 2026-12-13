// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;

import static org.agentos.lab.LiveUiHostTest.*;
import static org.agentos.lab.LiveUiHistoryHostTest.BADGE;
import static org.agentos.lab.LiveUiHistoryHostTest.CARD_WITH_BADGE;
import static org.agentos.lab.LiveUiHistoryHostTest.GOLD;
import static org.agentos.lab.LiveUiHistoryHostTest.ORANGE;
import static org.agentos.lab.LiveUiHistoryHostTest.content;
import static org.agentos.lab.LiveUiHistoryHostTest.same;
import static org.agentos.lab.LiveUiHistoryHostTest.workspace;

/** A model can spend minutes proposing changes. During that interval the normal owner editor,
 * the hot-patch lane and another author must remain free to advance independently. */
final class LiveAuthorTransactionTest {
    private static final String CALLER = "owner-thread";
    private static final String THEME_FILE = "src/livehome/theme.ts";
    private static final String CARD_FILE = "src/livehome/Card.tsx";
    private static final String BADGE_FILE = "src/livehome/Badge.tsx";

    static void run(File esbuild, String esbuildSha) throws Exception {
        Rig rig = new Rig();
        try {
            rejects("LIVE_UI_NO_KIT", () -> rig.liveui.authorStamp(CALLER));
            LiveUiHistoryHostTest.deploy(rig, esbuild, esbuildSha);
            String start = rig.liveui.authorStamp(CALLER);
            check(start.matches("[0-9a-f]{64}"), "author stamp is an opaque state digest");
            Map<String, byte[]> factory = workspace(rig);
            long initial = rig.appMaxIndex();
            rejects("LIVE_UI_ARG_INVALID", () -> publish(rig, start, Map.of()));
            Map<String, String> tooMany = new LinkedHashMap<>();
            for (int i = 0; i < 9; i++) tooMany.put("src/module" + i + ".ts", "export const n = 1;");
            rejects("LIVE_UI_ARG_INVALID", () -> publish(rig, start, tooMany));
            assertUnchanged(rig, factory, initial, "factory", "bad proposal");

            JSONObject first = publish(rig, start, Map.of(THEME_FILE, ORANGE));
            String firstRev = committed(rig, first, "factory");
            eq(ORANGE, content(rig, THEME_FILE), "edited source read-back");
            String next = rig.liveui.authorStamp(CALLER);
            check(!next.equals(start), "first commit invalidates in-flight proposals");
            rejects("LIVE_UI_PLAN_STALE", () -> publish(rig, start, Map.of(THEME_FILE, GOLD)));
            eq(ORANGE, content(rig, THEME_FILE), "another proposal cannot overwrite the winner");

            JSONObject second = publish(rig, next, Map.of(THEME_FILE, GOLD));
            String secondRev = committed(rig, second, firstRev);
            check(!secondRev.equals(firstRev) && !first.getString("buildId").equals(second.getString("buildId")),
                    "second edit produced a new revision and build");
            eq(GOLD, content(rig, THEME_FILE), "same modified file can be edited again");
            eq(List.of(THEME_FILE), rig.overlayKeys(), "same file keeps one overlay entry");
            String active = rig.liveui.authorStamp(CALLER);
            long before = rig.appMaxIndex();
            Map<String, byte[]> gold = workspace(rig);

            // Checked edits are all against the original sources and can add a dependency together with its consumer.
            Map<String,String> two = new LinkedHashMap<>();
            two.put(BADGE_FILE, BADGE);
            two.put(CARD_FILE, CARD_WITH_BADGE);
            for (int cancelAt : List.of(1, 2, 3)) {
                AtomicInteger polls = new AtomicInteger();
                try {
                    rig.liveui.publishAuthor(CALLER, active, two, "cancel", () -> polls.incrementAndGet() >= cancelAt);
                    throw new AssertionError("cancel ignored at " + cancelAt);
                } catch (IOException cancelled) {
                    eq("LIVE_AUTHOR_CANCELLED", cancelled.getMessage(), "cancellation reason");
                }
                assertUnchanged(rig, gold, before, secondRev, "cancel " + cancelAt);
                check(!Files.exists(rig.liveui.workspaceDir().toPath().resolve(BADGE_FILE)), "new file removed on cancel");
            }
            Map<String,String> invalid = new LinkedHashMap<>(two);
            invalid.put(THEME_FILE, "export const bad = ;\n");
            JSONObject broken = publish(rig, active, invalid);
            eq("compile_failed", broken.getString("outcome"), "broken proposal fails preview");
            check(!broken.has("buildId") && broken.getJSONArray("errors").length() > 0, "compiler feedback without delivery");
            assertUnchanged(rig, gold, before, secondRev, "failed preview");
            check(!Files.exists(rig.liveui.workspaceDir().toPath().resolve(BADGE_FILE)), "failed preview removed new file");
            Map<String,String> blocked = new LinkedHashMap<>(two);
            blocked.put("src/../../escape.ts", "x");
            rejects("LIVE_UI_PATH_INVALID", () -> publish(rig, active, blocked));
            assertUnchanged(rig, gold, before, secondRev, "last path rejected");

            // This hook fires after the second compiler pass, as the guarded operation
            // crosses into the patcher. A revocation at this point still forbids shipment.
            AtomicBoolean revoked = new AtomicBoolean();
            rig.beforeShip = () -> revoked.set(true);
            try {
                rig.liveui.publishAuthor(CALLER, active, two, "late cancellation", revoked::get);
                throw new AssertionError("authority revoked after compilation still shipped");
            } catch (IOException cancelled) {
                eq("LIVE_AUTHOR_CANCELLED", cancelled.getMessage(), "revoked on entry to patcher");
            } finally {
                rig.beforeShip = null;
            }
            check(revoked.get(), "reached patcher boundary");
            assertUnchanged(rig, gold, before, secondRev, "late cancellation");

            JSONObject group = publish(rig, active, two);
            String thirdRev = committed(rig, group, secondRev);
            eq(List.of(BADGE_FILE, CARD_FILE), toList(group.getJSONArray("modules")), "only proposed changes shipped");
            eq(before + 1, rig.appMaxIndex(), "two related modules committed in a single build");
            eq(GOLD, content(rig, THEME_FILE), "unrelated effective source kept");
            eq(BADGE, content(rig, BADGE_FILE), "new dependency read-back");
            eq(CARD_WITH_BADGE, content(rig, CARD_FILE), "importer read-back");

            // An added Android-specific file would silently redirect the already deployed Card.tsx.
            // This proposal did not include that importer, so even a successful preview cannot be sent.
            String thirdStamp = rig.liveui.authorStamp(CALLER);
            Map<String, byte[]> pair = workspace(rig);
            long pairIndex = rig.appMaxIndex();
            rejects("LIVE_AUTHOR_SCOPE_CHANGED", () -> publish(rig, thirdStamp,
                    Map.of("src/livehome/theme.android.ts", ORANGE)));
            assertUnchanged(rig, pair, pairIndex, thirdRev, "implicit dependency expansion");

            // The writer is not blocked by model inference; either a same-path change or an unrelated
            // pending change must stop both a new author and a stale one before it can stage writes.
            for (String path : List.of(CARD_FILE, "src/nodeps.ts")) {
                String old = content(rig, path);
                String stamp = rig.liveui.authorStamp(CALLER);
                rig.write(path, old + "// owner draft\n");
                Map<String, byte[]> draft = workspace(rig);
                rejects("LIVE_AUTHOR_DRAFT_EXISTS", () -> rig.liveui.authorStamp(CALLER));
                rejects("LIVE_AUTHOR_DRAFT_EXISTS", () -> publish(rig, stamp, Map.of(CARD_FILE, CARD)));
                assertUnchanged(rig, draft, pairIndex, thirdRev, "existing owner draft " + path);
                rig.write(path, old);
            }
            // The slot can change independently, without changing the workspace.
            String beforeReset = rig.liveui.authorStamp(CALLER);
            eq("committed", rig.service.reset(5000, null).getString("outcome"), "external slot advanced");
            long resetIndex = rig.appMaxIndex();
            rejects("LIVE_UI_PLAN_STALE", () -> publish(rig, beforeReset, Map.of(THEME_FILE, ORANGE)));
            assertUnchanged(rig, pair, resetIndex, thirdRev, "changed slot");
            // A fresh author sees no workspace edits against HEAD, yet the displayed version
            // has gone back to the baseline. The old edits must never ride a new proposal.
            rejects("LIVE_UI_PLAN_STALE", () -> rig.liveui.authorStamp(CALLER));
            assertUnchanged(rig, pair, resetIndex, thirdRev, "fresh author after external reset");
        } finally {
            rig.close();
        }
        deliveryBoundary(esbuild, esbuildSha);
    }

    private static void deliveryBoundary(File esbuild, String esbuildSha) throws Exception {
        Rig rig = new Rig();
        try {
            LiveUiHistoryHostTest.deploy(rig, esbuild, esbuildSha);
            String stamp = rig.liveui.authorStamp(CALLER);
            Map<String, byte[]> original = workspace(rig);
            long index = rig.appMaxIndex();
            var inbox = rig.app.toPath().resolve("files/hot_inbox");
            var manifest = inbox.resolve("manifest.json");
            var marker = inbox.resolve(".atomic");
            Map<String, String> proposal = Map.of(THEME_FILE, ORANGE);
            rejects("LIVE_UI_PLAN_STALE", () -> rig.liveui.publishAuthor("another", stamp, proposal, "other", () -> false));
            try {
                rig.liveui.publishAuthor(CALLER, stamp, proposal, "stop before manifest",
                        () -> Files.exists(marker) && !Files.exists(manifest));
                throw new AssertionError("revocation at manifest publication ignored");
            } catch (IOException cancelled) {
                eq("LIVE_AUTHOR_CANCELLED", cancelled.getMessage(), "last publication guard");
            }
            assertUnchanged(rig, original, index, "factory", "pre-publication cancellation");
            check(!Files.exists(manifest) && !Files.exists(marker) && !Files.exists(inbox.resolve("overlay.hbc")),
                    "cancel removed only this attempt's staging files");
            JSONObject refused = rig.service.status();
            check(refused.isNull("pendingBuildId") && rig.taku.seen == 0, "no pending delivery or app effect");
            eq("LIVE_AUTHOR_CANCELLED", refused.getJSONObject("last").getString("code"), "stopped reason preserved");

            // Once the manifest exists, loss of authority must never cause a second publication
            // or revert a source that the host may be loading. The patcher lock is free while waiting.
            rig.taku.paused.set(true);
            AtomicBoolean stopped = new AtomicBoolean();
            FutureTask<JSONObject> task = new FutureTask<>(() -> rig.liveui.publishAuthor(
                    CALLER, stamp, proposal, "stop after manifest", stopped::get));
            Thread worker = new Thread(task, "test-author-publication");
            worker.setDaemon(true);
            worker.start();
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!Files.exists(manifest) && !task.isDone() && System.nanoTime() < deadline) Thread.sleep(10);
                check(Files.exists(manifest), "host awaiting this exact delivery");
                stopped.set(true);
                JSONObject state = rig.service.status();
                check(!state.optBoolean("busy") && !state.isNull("pendingBuildId"), "writer released for receipt polling");
            } finally {
                rig.taku.paused.set(false);
            }
            JSONObject result = task.get(10, TimeUnit.SECONDS);
            committed(rig, result, "factory");
            eq(1, rig.taku.seen, "a late stop never replays a delivery");
            eq(ORANGE, content(rig, THEME_FILE), "preserve source after delivery");

            // The editor can advance before an app verdict. If the app later refuses the
            // candidate, it remains an owner draft even though it matches the editing HEAD.
            rig.taku.paused.set(true);
            rig.taku.rejectNext = "TEST_REJECTED";
            rig.write(THEME_FILE, GOLD);
            JSONObject pending = rig.call("liveui/apply", new JSONObject().put("waitMs", 0));
            eq("pending", pending.getString("outcome"), "unconfirmed owner edit");
            rejects("HOTPATCH_PENDING", () -> rig.liveui.authorStamp(CALLER));
            rig.taku.paused.set(false);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!rig.service.status().isNull("pendingBuildId") && System.nanoTime() < deadline) Thread.sleep(10);
            eq("rejected", rig.service.status().getJSONObject("last").getString("outcome"), "late rejection recorded");
            rejects("LIVE_UI_PLAN_STALE", () -> rig.liveui.authorStamp(CALLER));
            eq(GOLD, content(rig, THEME_FILE), "preserve rejected source for its owner");
            eq(result.getString("buildId"), rig.service.status().getJSONObject("effective").getString("buildId"),
                    "author never reapplies the rejected candidate");
        } finally {
            rig.close();
        }
    }

    private static JSONObject publish(Rig rig, String stamp, Map<String, String> proposal) throws Exception {
        return rig.liveui.publishAuthor(CALLER, stamp, proposal, "owner source change", () -> false);
    }

    private static String committed(Rig rig, JSONObject result, String parent) throws Exception {
        eq("committed", result.getString("outcome"), "author publication outcome");
        check(result.getString("checkedPlanDigest").matches("[0-9a-f]{64}"), "checked plan recorded");
        check(result.getBoolean("recorded"), "revision recorded");
        String rev = result.getString("revId");
        eq(parent, result.optString("parentRevId", "factory"), "revision lineage");
        JSONObject history = rig.call("liveui/status", new JSONObject()).getJSONObject("history");
        eq(rev, history.getString("head"), "head advanced");
        eq(rev, history.getString("effectiveRev"), "revision active");
        eq(result.getString("buildId"), history.getString("effectiveBuildId"), "same committed build");
        eq(result.getString("buildId"), rig.service.status().getJSONObject("effective").getString("buildId"),
                "hotpatch agrees with source revision");
        return rev;
    }

    private static void assertUnchanged(Rig rig, Map<String,byte[]> expected, long slot, String head, String reason) throws Exception {
        check(same(expected, workspace(rig)), reason + " retained every source byte and path");
        eq(slot, rig.appMaxIndex(), reason + " did not deliver");
        eq(head, rig.call("liveui/status", new JSONObject()).getJSONObject("history").getString("head"), reason + " retained head");
    }
}
