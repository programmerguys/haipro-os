// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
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
            var targets = rig.liveui.targetSources(CALLER,java.util.Set.of(CARD_FILE));
            eq(start,targets.stamp(),"target snapshot can start on factory");
            eq(content(rig,CARD_FILE),targets.files().get(CARD_FILE),"confirmed source only");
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
            String approved = privatePreview(rig, active, two, gold, before, secondRev);
            LiveUiActions.AuthorPreview bound = rig.liveui.previewAuthorSources(CALLER, active, two, () -> false);
            eq(approved, bound.receipt().getString("planDigest"), "type reference and compile refer to one proposal");
            String sourceBefore = content(rig, CARD_FILE);
            rig.write(CARD_FILE, sourceBefore + "// another editor\n");
            eq(Map.of(BADGE_FILE, "", CARD_FILE, sourceBefore), bound.originals(), "no recapture of a transient edit");
            rig.write(CARD_FILE, sourceBefore);
            eq(active, rig.liveui.authorStamp(CALLER), "even a write-and-restore cannot race the semantic baseline");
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

            JSONObject group = rig.liveui.publishAuthor(CALLER, active, two, "approved two-file edit", () -> false, approved);
            eq(approved, group.getString("checkedPlanDigest"), "publication reproduces the independent preview");
            rejects("LIVE_UI_PLAN_STALE", () -> rig.liveui.previewAuthor(CALLER, active, two, () -> false));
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
            rejects("LIVE_AUTHOR_SCOPE_CHANGED", () -> rig.liveui.previewAuthor(CALLER, thirdStamp,
                    Map.of("src/livehome/theme.android.ts", ORANGE), () -> false));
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
                rejects("LIVE_AUTHOR_DRAFT_EXISTS", () -> rig.liveui.targetSources(CALLER,java.util.Set.of(CARD_FILE)));
                rejects("LIVE_AUTHOR_DRAFT_EXISTS", () -> rig.liveui.previewAuthor(CALLER, stamp, two, () -> false));
                rejects("LIVE_AUTHOR_DRAFT_EXISTS", () -> publish(rig, stamp, Map.of(CARD_FILE, CARD)));
                assertUnchanged(rig, draft, pairIndex, thirdRev, "existing owner draft " + path);
                rig.write(path, old);
            }
            // The slot can change independently, without changing the workspace.
            String beforeReset = rig.liveui.authorStamp(CALLER);
            eq("committed", rig.service.reset(5000, null).getString("outcome"), "external slot advanced");
            long resetIndex = rig.appMaxIndex();
            rejects("LIVE_UI_PLAN_STALE", () -> rig.liveui.previewAuthor(CALLER, beforeReset, two, () -> false));
            rejects("LIVE_UI_PLAN_STALE", () -> publish(rig, beforeReset, Map.of(THEME_FILE, ORANGE)));
            assertUnchanged(rig, pair, resetIndex, thirdRev, "changed slot");
            // A fresh author sees no workspace edits against HEAD, yet the displayed version
            // has gone back to the baseline. The old edits must never ride a new proposal.
            rejects("LIVE_UI_PLAN_STALE", () -> rig.liveui.authorStamp(CALLER));
            assertUnchanged(rig, pair, resetIndex, thirdRev, "fresh author after external reset");
        } finally {
            rig.close();
        }
        dependencyBoundary(esbuild, esbuildSha);
        deliveryBoundary(esbuild, esbuildSha);
    }

    private static void detached(JSONObject result, String... paths) throws Exception {
        eq("compile_failed", result.getString("outcome"), "detached code cannot pass private preview");
        check(!result.has("planDigest") && !result.has("buildId") && !result.has("revId")
                && !result.has("checkedPlanDigest"), "no approval or receipt for unattached modules");
        var errors = result.getJSONArray("errors");
        eq(paths.length, errors.length(), "each detached proposal file is reported");
        for (int i = 0; i < paths.length; i++) {
            JSONObject error = errors.getJSONObject(i);
            eq("LIVE_AUTHOR_UNREFERENCED_MODULE", error.getString("code"), "structured reachability diagnostic");
            eq(paths[i], error.getString("file"), "detached path");
        }
    }

    private static void dependencyBoundary(File esbuild, String esbuildSha) throws Exception {
        Rig rig = new Rig();
        try {
            LiveUiHistoryHostTest.deploy(rig, esbuild, esbuildSha);
            String stamp = rig.liveui.authorStamp(CALLER);
            long index = rig.appMaxIndex();
            Map<String, String> unchanged = durableState(rig);
            String left = "src/livehome/left.ts", right = "src/livehome/right.ts";
            String fromLeft = "export {other} from './right'; export const n = 4;";
            String fromRight = "import {n} from './left'; export const other = () => n;";
            String entry = CARD + "export const later = () => import('./left');";
            String platform = "src/livehome/theme.android.ts";
            rig.beforeShip = () -> { throw new AssertionError("unattached source reached signing"); };
            try {
                detached(rig.liveui.previewAuthor(CALLER, stamp, Map.of(BADGE_FILE, BADGE), () -> false), BADGE_FILE);
                detached(publish(rig, stamp, Map.of(BADGE_FILE, BADGE)), BADGE_FILE);
                detached(publish(rig, stamp, Map.of(THEME_FILE, ORANGE, BADGE_FILE, BADGE)), BADGE_FILE);
                detached(publish(rig, stamp, Map.of(CARD_FILE, CARD + "export const note = './Badge'; // import './Badge'\n",
                        BADGE_FILE, BADGE)), BADGE_FILE);
                detached(publish(rig, stamp, Map.of(CARD_FILE, "import type {Badge} from './Badge';\n" + CARD,
                        BADGE_FILE, BADGE)), BADGE_FILE);
                detached(publish(rig, stamp, Map.of(left, fromLeft, right, fromRight)), left, right);
                detached(publish(rig, stamp, Map.of(CARD_FILE, entry, left, fromLeft, right, fromRight,
                        BADGE_FILE, BADGE)), BADGE_FILE);
                // Metro keeps the old factory dependency id until its consumer is explicitly recompiled.
                detached(publish(rig, stamp, Map.of(platform, ORANGE)), platform);
                eq(unchanged, durableState(rig), "all unattached proposals remain private");
                eq(index, rig.appMaxIndex(), "no unreferenced delivery");
                eq(0, rig.taku.seen, "no host receipt");
            } finally {
                rig.beforeShip = null;
            }

            // A literal dynamic import, a re-export and a cycle remain valid together.
            JSONObject chain = publish(rig, stamp, Map.of(CARD_FILE, entry, left, fromLeft, right, fromRight));
            String parent = committed(rig, chain, "factory");
            eq(3, chain.getJSONArray("modules").length(), "transitive dependency graph delivered");
            // The entry and re-export are already in the active overlay. They must still
            // anchor this edit even though their hashes do not require another delivery.
            String nested = "src/livehome/nested.ts";
            JSONObject child = publish(rig, rig.liveui.authorStamp(CALLER), Map.of(
                    right, fromRight + "export {value} from './nested';", nested, "export const value = 12;"));
            parent = committed(rig, child, parent);
            eq(List.of(nested, right), toList(child.getJSONArray("modules")), "unchanged importers anchor a new leaf");
            JSONObject variant = publish(rig, rig.liveui.authorStamp(CALLER), Map.of(CARD_FILE, entry, platform, GOLD));
            committed(rig, variant, parent);
            eq(List.of(CARD_FILE, platform), toList(variant.getJSONArray("modules")), "explicit platform resolution");
            check(rig.service.moduleGet(new JSONObject().put("key", CARD_FILE)).getString("source").contains(platform),
                    "Android-specific module is an actual dependency");

            // Explicit authoring tools remain usable to install modules ahead of their consumers.
            rig.write(BADGE_FILE, BADGE);
            eq("committed", rig.apply().getString("outcome"), "ordinary apply still permits a staged library");
            detached(publish(rig, rig.liveui.authorStamp(CALLER), Map.of(
                    BADGE_FILE, BADGE + "export {x} from './orphan';", "src/livehome/orphan.ts", "export const x = 1;")),
                    BADGE_FILE, "src/livehome/orphan.ts");
        } finally {
            rig.close();
        }
    }

    // Comparing bytes alone misses a preview that writes the real file then restores it.
    // Include inode, modification time and directory membership as well as all source/history bytes.
    private static Map<String, String> durableState(Rig rig) throws Exception {
        Path base = rig.liveui.workspaceDir().getParentFile().toPath();
        Map<String, String> snapshot = new java.util.TreeMap<>();
        for (String name : List.of("workspace", "history", "state.json")) {
            try (var paths = Files.walk(base.resolve(name))) {
                for (Path file : paths.toList()) {
                    BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
                    String bytes = attrs.isDirectory() ? "dir" : HotPatchSigner.sha256Hex(Files.readAllBytes(file));
                    snapshot.put(base.relativize(file).toString(), attrs.fileKey() + ":" + attrs.lastModifiedTime() + ":" + bytes);
                }
            }
        }
        return snapshot;
    }

    private static String privatePreview(Rig rig, String stamp, Map<String, String> proposal, Map<String, byte[]> original,
                                         long index, String head) throws Exception {
        Map<String, String> before = durableState(rig);
        int seen = rig.taku.seen;
        rig.beforeShip = () -> { throw new AssertionError("private preview reached signing or delivery"); };
        try {
            JSONObject plan = rig.liveui.previewAuthor(CALLER, stamp, proposal, () -> false);
            eq("checked", plan.getString("outcome"), "private preview compiled both dependent files");
            eq(List.of(BADGE_FILE, CARD_FILE), toList(plan.getJSONArray("plannedModules")), "private preview scope");
            String digest = plan.getString("planDigest");
            check(digest.matches("[0-9a-f]{64}") && !plan.has("buildId") && !plan.has("revId"),
                    "plan digest without delivery or history");
            eq(stamp, rig.liveui.authorStamp(CALLER), "preview did not change current source identity");
            eq(digest, rig.liveui.previewAuthor(CALLER, stamp, proposal, () -> false).getString("planDigest"),
                    "same author inputs reproduce the same plan");
            eq(before, durableState(rig), "no real file was replaced during a successful preview");
            Map<String, String> broken = Map.of(CARD_FILE, "export const card = ;", BADGE_FILE, BADGE);
            JSONObject failed = rig.liveui.previewAuthor(CALLER, stamp, broken, () -> false);
            eq("compile_failed", failed.getString("outcome"), "private preview returns compiler diagnostics");
            check(failed.getJSONArray("errors").length() > 0 && !failed.has("planDigest") && !failed.has("buildId"),
                    "failure offers no publishable plan");
            eq("compile_failed", publish(rig, stamp, broken).getString("outcome"), "invalid publish also dry runs first");
            eq(before, durableState(rig), "failed preview and failed publication never wrote a real source");
            rejects("LIVE_UI_PLAN_STALE", () -> rig.liveui.previewAuthor("other", stamp, proposal, () -> false));
            String otherStamp = rig.liveui.authorStamp("other");
            String otherPlan = rig.liveui.previewAuthor("other", otherStamp, proposal, () -> false).getString("planDigest");
            check(!digest.equals(otherPlan), "preview is caller-scoped");
            rejects("LIVE_UI_PLAN_STALE", () -> rig.liveui.publishAuthor("other", otherStamp, proposal,
                    "foreign plan", () -> false, digest));
            rejects("LIVE_UI_PLAN_STALE", () -> rig.liveui.publishAuthor(CALLER, stamp, Map.of(THEME_FILE, ORANGE),
                    "different valid proposal", () -> false, digest));
            rejects("LIVE_UI_PLAN_STALE", () -> rig.liveui.publishAuthor(CALLER, stamp, proposal,
                    "wrong digest", () -> false, "0".repeat(64)));
            AtomicInteger polls = new AtomicInteger();
            try {
                rig.liveui.previewAuthor(CALLER, stamp, proposal, () -> polls.incrementAndGet() > 2);
                throw new AssertionError("cancelled preview accepted");
            } catch (IOException cancelled) {
                eq("LIVE_AUTHOR_CANCELLED", cancelled.getMessage(), "cancelled while applying private overlay");
            }
            eq(before, durableState(rig), "stale plans or cancelled previews cannot touch the owner tree or history");
            eq(seen, rig.taku.seen, "test host received no private draft");
            assertUnchanged(rig, original, index, head, "private author preview");
            return digest;
        } finally {
            rig.beforeShip = null;
        }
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
