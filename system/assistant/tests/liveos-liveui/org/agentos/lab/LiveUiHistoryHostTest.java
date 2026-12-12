// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The personal branch of {@code liveui/*} ({@link LiveUiHistory} through {@link LiveUiActions}), end to end on the
 * real B3 hot patcher and the simulated app of {@link LiveUiHostTest.Rig}: apply → history → undo → checkout (redo,
 * by tag, factory) → tag → export → revert, drafts of unapplied edits, a version that does not go live puts the
 * workspace back, other lanes' overlay modules are left alone, the limits (untagged versions, tagged kept forever,
 * objects collected), a broker restart, and a damaged or linked store.
 */
final class LiveUiHistoryHostTest {
    private LiveUiHistoryHostTest() {}

    private static void check(boolean value, String reason) { LiveUiHostTest.check(value, reason); }
    private static void eq(Object expected, Object actual, String what) { LiveUiHostTest.eq(expected, actual, what); }
    private static void rejects(String code, LiveUiHostTest.Action action) throws Exception { LiveUiHostTest.rejects(code, action); }
    private static List<String> list(JSONArray a) throws Exception { return LiveUiHostTest.toList(a); }

    static final String ORANGE = LiveUiHostTest.THEME.replace("#1B1B1B", "#FF5A1F");
    static final String GOLD = LiveUiHostTest.THEME.replace("#1B1B1B", "#C9A227");
    static final String BADGE = "import {Text} from 'react-native';\nexport const Badge = ({n}: {n: number}) => <Text>{String(n)}</Text>;\n";
    static final String CARD_WITH_BADGE = LiveUiHostTest.CARD.replace("{title}</Text>", "{title}</Text><Badge n={3} />")
            .replace("import {tone} from './theme';", "import {tone} from './theme';\nimport {Badge} from './Badge';");

    static Map<String, String> sources() {
        Map<String, String> s = new TreeMap<>();
        s.put("src/livehome/theme.ts", LiveUiHostTest.THEME);
        s.put("src/livehome/Card.tsx", LiveUiHostTest.CARD);
        s.put("src/liveshell/Panel.tsx", LiveUiHostTest.PANEL);
        s.put("src/minusone/Feed.tsx", LiveUiHostTest.FEED);
        s.put("src/nodeps.ts", LiveUiHostTest.NODEPS);
        return s;
    }

    /** What `haipro live liveui deploy` does: device key, evolve kit, live-UI kit. */
    static void deploy(LiveUiHostTest.Rig rig, File esbuild, String esbuildSha) throws Exception {
        rig.service.enable();
        rig.service.installKit(LiveUiHostTest.evolveKitZip().getPath());
        byte[] compiler = Files.readAllBytes(esbuild.toPath());
        rig.call("liveui/kit/install", new JSONObject().put("path",
                LiveUiHostTest.writeZip(LiveUiHostTest.kitEntries(LiveUiHostTest.BASE, sources(), compiler, esbuildSha)).getPath()));
        check(rig.call("liveui/status", new JSONObject()).getBoolean("ready"), "ready after deploy");
    }

    static String content(LiveUiHostTest.Rig rig, String path) throws Exception {
        return rig.call("liveui/read", new JSONObject().put("path", path)).getString("content");
    }

    static Map<String, byte[]> workspace(LiveUiHostTest.Rig rig) throws Exception {
        return new LiveUiWorkspace(new File(rig.root, "evolve/liveui/workspace")).snapshot();
    }

    static boolean same(Map<String, byte[]> a, Map<String, byte[]> b) {
        if (!a.keySet().equals(b.keySet())) return false;
        for (String k : a.keySet()) if (!java.util.Arrays.equals(a.get(k), b.get(k))) return false;
        return true;
    }

    static JSONObject apply(LiveUiHostTest.Rig rig, String summary) throws Exception {
        return rig.call("liveui/apply", new JSONObject().put("summary", summary).put("waitMs", 5000));
    }

    static JSONObject history(LiveUiHostTest.Rig rig) throws Exception { return rig.call("liveui/history", new JSONObject()); }

    static JSONObject rev(JSONObject history, String revId) throws Exception {
        JSONArray revs = history.getJSONArray("revisions");
        for (int n = 0; n < revs.length(); n++) if (revs.getJSONObject(n).getString("revId").equals(revId)) return revs.getJSONObject(n);
        return null;
    }

    static void run(File esbuild, String esbuildSha) throws Exception {
        recoverVerifiedHead();
        lifecycle(esbuild, esbuildSha);
        effectiveHistory(esbuild, esbuildSha);
        limits(esbuild, esbuildSha);
    }

    static void recoverVerifiedHead() throws Exception {
        File dir = Files.createTempDirectory("liveui-verified-head").toFile();
        LiveUiHistory h = new LiveUiHistory(dir, 5);
        String base = LiveUiHostTest.BASE, theme = "src/livehome/theme.ts", extra = "src/model/Local.ts";
        byte[] gold = LiveUiHostTest.utf8(GOLD), orange = LiveUiHostTest.utf8(ORANGE);
        byte[] raw = LiveUiHostTest.utf8("export const label = '原文';\r\n");
        Map<String, byte[]> files = Map.of(theme, gold, extra, raw, "src/Empty.ts", new byte[0]);
        eq(0, h.recoverVerifiedHead(base, files), "factory has nothing to recover");
        check(!h.indexFile().exists(), "repair does not create an index");
        LiveUiHistory.Rev old = h.record("apply", "old", base, "build1", "committed", Map.of(theme, orange), true, 1);
        LiveUiHistory.Rev current = h.record("apply", "current", base, "build2", "committed", files, true, 2);
        h.tag("keep", current.revId);
        h.setHead(current.revId, "reapplied");
        var index = h.indexFile().toPath();
        var objects = h.objectsDir().toPath();
        var a = objects.resolve(current.tree.get(theme));
        var b = objects.resolve(current.tree.get(extra));
        var previous = objects.resolve(old.tree.get(theme));
        String bytes = Files.readString(index);
        Files.delete(a);
        Files.write(b, new byte[0]);
        Files.delete(previous);
        LiveUiHistory reboot = new LiveUiHistory(dir, 5);
        rejects("LIVE_UI_HISTORY_DAMAGED", () -> reboot.contents(current));
        eq(0, reboot.recoverVerifiedHead(null, files), "unknown base stays untouched");
        eq(0, reboot.recoverVerifiedHead("other-base", files), "wrong base stays untouched");
        eq(0, reboot.recoverVerifiedHead(base, Map.of(theme, orange, "src/other.ts", raw)), "no guessing from drafts or another path");
        eq(0, reboot.recoverVerifiedHead(base, Map.of()), "missing workspace files stay missing");
        check(Files.notExists(a) && Files.size(b) == 0 && Files.notExists(previous), "unverified bytes not restored");
        eq(2, new LiveUiHistory(dir, 5).recoverVerifiedHead(base, files), "cold start repairs missing and truncated objects");
        eq(0, reboot.recoverVerifiedHead(base, files), "idempotent even with an intentionally empty object");
        check(Files.notExists(previous), "never repairs an unrelated revision");
        check(same(files, reboot.contents(current)), "restores original bytes without newline or Unicode normalization");
        eq(current.revId, reboot.head(), "head preserved");
        eq(current.revId, reboot.revisionForBuild("reapplied"), "deployment retained");
        eq(old.revId, reboot.resolve("keep").parentRevId, "tag and parent retained");
        eq(bytes, Files.readString(index), "index is byte-identical");
        Files.write(a, orange);
        eq(0, reboot.recoverVerifiedHead(base, files), "nonempty damaged object is evidence");
        check(java.util.Arrays.equals(orange, Files.readAllBytes(a)), "nonempty damage preserved");
        rejects("LIVE_UI_HISTORY_DAMAGED", () -> reboot.contents(current));
        Files.delete(a);
        var outside = Files.createTempFile("liveui-unrelated", ".txt");
        Files.createSymbolicLink(a, outside);
        rejects("LIVE_UI_SYMLINK", () -> reboot.recoverVerifiedHead(base, files));
        check(Files.isSymbolicLink(a) && Files.size(outside) == 0, "linked object and destination untouched");
        var backup = objects.resolveSibling("backup");
        Files.move(objects, backup);
        Files.createSymbolicLink(objects, backup);
        rejects("LIVE_UI_SYMLINK", () -> reboot.recoverVerifiedHead(base, files));
        Files.delete(objects);
        eq(3, reboot.recoverVerifiedHead(base, files), "can recreate a missing objects directory");
        eq(bytes, Files.readString(index), "object repair still does not rewrite the index");
        Files.writeString(index, "{not json");
        try {
            new LiveUiHistory(dir, 5).recoverVerifiedHead(base, files);
            throw new AssertionError("malformed index must not supply a revision");
        } catch (org.json.JSONException expected) {
            eq("{not json", Files.readString(index), "recovery never quarantines or rewrites the index");
        }
    }

    /** Receipt lookup is independent of personal HEAD, and never overwrites an unapplied edit. */
    static void effectiveHistory(File esbuild, String esbuildSha) throws Exception {
        LiveUiHostTest.Rig rig = new LiveUiHostTest.Rig();
        try {
            deploy(rig, esbuild, esbuildSha);
            eq("factory", history(rig).getString("effectiveRev"), "initial committed base");
            String key = "src/livehome/theme.ts";
            rig.write(key, ORANGE);
            eq("committed", apply(rig, "orange").getString("outcome"), "effective r1");
            String oldSlot = rig.taku.active;
            rig.taku.paused.set(true);
            rig.write(key, GOLD);
            JSONObject next = rig.call("liveui/apply", new JSONObject().put("waitMs", 0));
            eq("pending", next.getString("outcome"), "pending r2");
            JSONObject waiting = history(rig);
            eq("r2", waiting.getString("head"), "intent head");
            eq("r2", waiting.getString("pendingRev"), "pending revision");
            eq("r1", waiting.getString("effectiveRev"), "r1 remains authoritative");
            eq(next.getString("buildId"), waiting.getString("pendingBuildId"), "pending receipt correlated");
            rig.write(key, LiveUiHostTest.THEME);
            rejects("HOTPATCH_PENDING", () -> apply(rig, "blocked"));
            rejects("HOTPATCH_PENDING", () -> rig.call("liveui/revert", new JSONObject()));
            rig.taku.paused.set(false);
            long until = System.currentTimeMillis() + 3000;
            JSONObject confirmed;
            do {
                Thread.sleep(5);
                confirmed = rig.call("liveui/status", new JSONObject()).getJSONObject("history");
            } while (!confirmed.isNull("pendingRev") && System.currentTimeMillis() < until);
            eq("r2", confirmed.getString("effectiveRev"), "late commit promoted the correct revision");
            check(confirmed.isNull("pendingRev"), "no pending after commit");
            eq(LiveUiHostTest.THEME, content(rig, key), "late commit preserved newer draft");
            // A late watchdog fault restores the older slot. Retain the r2 workspace and HEAD.
            Files.writeString(new File(rig.taku.slots(), "quarantine.list").toPath(), next.getString("buildId") + "\n");
            rig.taku.active = oldSlot;
            rig.taku.writeState("COMMITTED");
            LiveUiActions reopened = new LiveUiActions(LiveUiHostTest.rigConfig(rig));
            JSONObject rolled = reopened.control("liveui/history", new JSONObject(), null);
            eq("r1", rolled.getString("effectiveRev"), "late rollback recognized after reopen");
            eq("r2", rolled.getString("head"), "rollback does not rewrite source history");
            eq(LiveUiHostTest.THEME, content(rig, key), "late rollback preserved newer draft");
            JSONObject restore = rig.call("liveui/checkout", new JSONObject().put("revId", "r1"));
            check(List.of("noop", "committed").contains(restore.getString("outcome")), "checkout restored effective r1");
            eq("r1", history(rig).getString("effectiveRev"), "reused version recognized");
            rig.call("liveui/checkout", new JSONObject().put("revId", "factory"));
            eq("factory", history(rig).getString("effectiveRev"), "factory checkout recognized");
            JSONObject back = rig.call("liveui/checkout", new JSONObject().put("revId", "r1"));
            check(!back.getString("buildId").equals(waiting.getString("effectiveBuildId")), "checkout shipped a distinct build");
            JSONObject reopenedAgain = new LiveUiActions(LiveUiHostTest.rigConfig(rig)).control("liveui/history", new JSONObject(), null);
            eq("r1", reopenedAgain.getString("effectiveRev"), "checkout deployment mapping persisted");
        } finally { rig.close(); }
    }

    static void lifecycle(File esbuild, String esbuildSha) throws Exception {
        LiveUiHostTest.Rig rig = new LiveUiHostTest.Rig();
        try {
            deploy(rig, esbuild, esbuildSha);
            // 0. Nothing recorded: the factory UI is current.
            JSONObject h0 = history(rig);
            eq("factory", h0.getString("head"), "head starts at the factory UI");
            eq(0, h0.getJSONArray("revisions").length(), "no versions yet");
            check(h0.getJSONObject("factory").getBoolean("isCurrent"), "factory is current");
            eq("factory", rig.call("liveui/status", new JSONObject()).getJSONObject("history").getString("head"), "status shows the head");
            rejects("LIVE_UI_HISTORY_AT_FACTORY", () -> rig.call("liveui/undo", new JSONObject()));
            rejects("LIVE_UI_HISTORY_EMPTY", () -> rig.call("liveui/tag", new JSONObject().put("name", "x")));

            // 1. apply → r1 with the summary.
            rig.write("src/livehome/theme.ts", ORANGE);
            JSONObject a1 = apply(rig, "暖橙底板");
            eq("committed", a1.getString("outcome"), "apply r1 " + a1);
            eq("r1", a1.getString("revId"), "first version");
            check(a1.getBoolean("recorded") && a1.isNull("parentRevId"), "recorded on the factory UI");
            // 2. A second edit on another folder (a new file + an edited one), summary via the old `note`.
            rig.write("src/livehome/Badge.tsx", BADGE);
            rig.write("src/livehome/Card.tsx", CARD_WITH_BADGE);
            JSONObject a2 = rig.call("liveui/apply", new JSONObject().put("note", "卡片角标"));
            eq("committed", a2.getString("outcome"), "apply r2 " + a2);
            eq("r2", a2.getString("revId"), "second version");
            eq("r1", a2.getString("parentRevId"), "made on r1");
            eq("卡片角标", a2.getString("summary"), "note is the summary when no summary is given");
            JSONObject again = apply(rig, "");
            eq("noop", again.getString("outcome"), "nothing changed");
            check(!again.getBoolean("recorded") && again.getString("revId").equals("r2"), "a no-op records nothing");
            // 3. history lists both, newest first.
            JSONObject h1 = history(rig);
            eq("r2", h1.getString("head"), "head r2");
            eq(2, h1.getInt("total"), "two versions");
            JSONObject r2 = h1.getJSONArray("revisions").getJSONObject(0);
            eq("r2", r2.getString("revId"), "newest first");
            check(r2.getBoolean("isCurrent") && !rev(h1, "r1").getBoolean("isCurrent"), "isCurrent");
            eq(List.of("src/livehome/Badge.tsx", "src/livehome/Card.tsx"), list(r2.getJSONArray("changedFiles")), "changedFiles vs the parent");
            eq(List.of("src/livehome/Badge.tsx", "src/livehome/Card.tsx", "src/livehome/theme.ts"), list(r2.getJSONArray("files")), "the whole state");
            eq("暖橙底板", rev(h1, "r1").getString("summary"), "summary kept");
            eq("factory", rev(h1, "r1").getString("parentRevId"), "r1's parent is the factory UI");
            check(r2.getString("buildId").startsWith("hp-") && r2.getBoolean("sameBase"), "build id and base " + r2);
            check(h1.getJSONObject("workspace").getBoolean("matchesHead"), "workspace is the head");

            // 4. undo → r1: files and the live overlay follow, no new version.
            JSONObject u1 = rig.call("liveui/undo", new JSONObject());
            eq("committed", u1.getString("outcome"), "undo " + u1);
            check(u1.getString("from").equals("r2") && u1.getString("to").equals("r1") && u1.getString("head").equals("r1"), "undo r2 → r1 " + u1);
            eq(List.of("src/livehome/theme.ts"), LiveUiHostTest.sorted(rig.overlayKeys()), "overlay is r1's");
            eq(LiveUiHostTest.CARD, content(rig, "src/livehome/Card.tsx"), "Card back to the baseline");
            check(!workspace(rig).containsKey("src/livehome/Badge.tsx"), "Badge gone");
            eq(ORANGE, content(rig, "src/livehome/theme.ts"), "theme still orange");
            eq(2, history(rig).getInt("total"), "undo records no version");
            // 5. undo → factory, then nothing left to undo.
            JSONObject u2 = rig.call("liveui/undo", new JSONObject());
            eq("factory", u2.getString("head"), "undo to the factory UI " + u2);
            eq(List.of(), rig.overlayKeys(), "overlay empty: the base build");
            check(rig.call("liveui/status", new JSONObject()).getJSONObject("workspace").getBoolean("clean"), "workspace is the baseline");
            rejects("LIVE_UI_HISTORY_AT_FACTORY", () -> rig.call("liveui/undo", new JSONObject()));
            // 6. checkout r2 = redo: forward again.
            JSONObject c2 = rig.call("liveui/checkout", new JSONObject().put("revId", "r2"));
            eq("committed", c2.getString("outcome"), "checkout r2 " + c2);
            eq("r2", c2.getString("head"), "head r2");
            eq(3, rig.overlayKeys().size(), "overlay is r2's");
            eq(BADGE, content(rig, "src/livehome/Badge.tsx"), "new file restored with its content");
            // undo several steps at once.
            eq("factory", rig.call("liveui/undo", new JSONObject().put("steps", 5)).getString("head"), "undo n steps stops at the factory UI");
            rig.call("liveui/checkout", new JSONObject().put("revId", "r2"));

            // 7. tags: on the head by default, on any version by id; names a person would say.
            JSONObject t1 = rig.call("liveui/tag", new JSONObject().put("name", "极简黑金"));
            check(t1.getString("revId").equals("r2") && t1.isNull("movedFrom"), "tag the current version " + t1);
            rig.call("liveui/tag", new JSONObject().put("name", "noir-clock").put("revId", "r1"));
            JSONObject moved = rig.call("liveui/tag", new JSONObject().put("name", "noir-clock").put("revId", "r2"));
            eq("r1", moved.getString("movedFrom"), "a tag moves");
            rig.call("liveui/tag", new JSONObject().put("name", "noir-clock").put("revId", "r1"));
            for (String bad : new String[] {"r5", "factory", "", " x", "x ", "a\nb", "a​b", "x".repeat(65)}) {
                rejects("LIVE_UI_TAG_INVALID", () -> rig.call("liveui/tag", new JSONObject().put("name", bad)));
            }
            rejects("LIVE_UI_HISTORY_UNKNOWN", () -> rig.call("liveui/tag", new JSONObject().put("name", "x").put("revId", "r99")));
            eq(List.of("极简黑金"), list(rev(history(rig), "r2").getJSONArray("tags")), "tags in history");
            // 8. checkout by tag, and back to the factory UI by name.
            eq("r1", rig.call("liveui/checkout", new JSONObject().put("tag", "noir-clock")).getString("head"), "checkout by tag");
            eq("factory", rig.call("liveui/checkout", new JSONObject().put("revId", "factory")).getString("head"), "checkout factory");
            eq("r2", rig.call("liveui/checkout", new JSONObject().put("tag", "极简黑金")).getString("head"), "checkout by a Chinese tag");
            rejects("LIVE_UI_HISTORY_UNKNOWN", () -> rig.call("liveui/checkout", new JSONObject().put("tag", "昨晚那套")));
            rejects("LIVE_UI_ARG_INVALID", () -> rig.call("liveui/checkout", new JSONObject()));

            // 9. Unapplied edits are put aside as a draft before undo replaces them; the draft can be checked out.
            rig.write("src/liveshell/Panel.tsx", LiveUiHostTest.PANEL.replace("控制中心", "控制台"));
            JSONObject u3 = rig.call("liveui/undo", new JSONObject());
            eq("r3", u3.getString("draft"), "draft recorded " + u3);
            eq("r1", u3.getString("head"), "undo went on to r1");
            eq(LiveUiHostTest.PANEL, content(rig, "src/liveshell/Panel.tsx"), "the unapplied edit left the workspace");
            JSONObject h3 = history(rig);
            JSONObject draft = rev(h3, "r3");
            check(draft.getString("kind").equals("draft") && !draft.getBoolean("isCurrent") && draft.getString("parentRevId").equals("r2"), "draft " + draft);
            eq(List.of("src/liveshell/Panel.tsx"), list(draft.getJSONArray("changedFiles")), "draft changedFiles");
            JSONObject c3 = rig.call("liveui/checkout", new JSONObject().put("revId", "r3"));
            eq("committed", c3.getString("outcome"), "a draft goes live on checkout " + c3);
            check(content(rig, "src/liveshell/Panel.tsx").contains("控制台"), "the draft's edit is back");
            eq("r2", rig.call("liveui/undo", new JSONObject()).getString("head"), "undo from the draft goes to its parent");

            // 10. export: base, lineage and files of the current version (or any), with or without content.
            JSONObject ex = rig.call("liveui/export", new JSONObject());
            eq("haipro.liveui-fork/1", ex.getString("schema"), "fork schema");
            eq(LiveUiHostTest.BASE, ex.getString("baseBuildId"), "base build");
            check(ex.getString("revId").equals("r2") && ex.getBoolean("isCurrent"), "the current version");
            eq(List.of("r1", "r2"), lineageIds(ex), "lineage oldest first");
            JSONArray files = ex.getJSONArray("files");
            eq(3, files.length(), "three files differ from the factory UI");
            JSONObject badge = files.getJSONObject(0);
            check(badge.getString("path").equals("src/livehome/Badge.tsx") && badge.getString("state").equals("new") && badge.isNull("baselineSha256")
                    && badge.getString("content").equals(BADGE), "new file " + badge);
            JSONObject theme = files.getJSONObject(2);
            check(theme.getString("state").equals("modified") && theme.getString("content").equals(ORANGE)
                    && theme.getString("baselineSha256").equals(HotPatchSigner.sha256Hex(LiveUiHostTest.utf8(LiveUiHostTest.THEME))), "modified file " + theme);
            check(!rig.call("liveui/export", new JSONObject().put("content", false)).getJSONArray("files").getJSONObject(0).has("content"), "content: false");
            JSONObject exTag = rig.call("liveui/export", new JSONObject().put("tag", "noir-clock"));
            check(exTag.getString("revId").equals("r1") && exTag.getJSONArray("files").length() == 1 && !exTag.getBoolean("isCurrent"), "export by tag " + exTag);
            eq(0, rig.call("liveui/export", new JSONObject().put("revId", "factory")).getJSONArray("files").length(), "factory exports nothing");

            // 11. Another lane's overlay module (hotpatch/apply on a src/ module) survives liveui apply, undo and checkout…
            JSONObject lane = rig.service.apply(HotPatchHostTest.modules("// @module src/nodeps.ts\n// @factory function(g,r,i,a,m,e,_d)\ne.x=42\n"), null,
                    "hotpatch lane", 5000, null);
            eq("committed", lane.getString("outcome"), "hotpatch lane " + lane);
            rig.write("src/livehome/theme.ts", GOLD);
            JSONObject a4 = apply(rig, "金色");
            check(a4.getString("outcome").equals("committed") && !list(a4.getJSONArray("removed")).contains("src/nodeps.ts"), "another lane's module kept " + a4);
            check(rig.overlayKeys().contains("src/nodeps.ts"), "still in the overlay after apply");
            rig.call("liveui/undo", new JSONObject());
            check(rig.overlayKeys().contains("src/nodeps.ts"), "still in the overlay after undo");
            // …and a full revert (back to the factory UI) clears it, recorded as a version undo can step back from.
            JSONObject rv = rig.call("liveui/revert", new JSONObject());
            eq("committed", rv.getString("outcome"), "revert all " + rv);
            eq(List.of(), rig.overlayKeys(), "every source module left the overlay");
            String revertRev = rv.getString("revId");
            JSONObject hr = rev(history(rig), revertRev);
            check(hr.getString("kind").equals("revert") && hr.getString("summary").contains("factory") && hr.getJSONArray("files").length() == 0
                    && hr.getBoolean("isCurrent"), "revert recorded " + hr);
            eq("r2", hr.getString("parentRevId"), "made on r2");
            eq("r2", rig.call("liveui/undo", new JSONObject()).getString("head"), "undo a revert");
            eq(3, rig.overlayKeys().size(), "r2 live again");
            JSONObject rp = rig.call("liveui/revert", new JSONObject().put("paths", new JSONArray(List.of("src/livehome/theme.ts"))));
            JSONObject partial = rev(history(rig), rp.getString("revId"));
            check(partial.getString("kind").equals("revert") && list(partial.getJSONArray("changedFiles")).equals(List.of("src/livehome/theme.ts")),
                    "partial revert recorded " + partial);

            // 12. A version that does not go live leaves the workspace and the head as they were.
            rig.call("liveui/checkout", new JSONObject().put("revId", "r2"));
            Map<String, byte[]> before = workspace(rig);
            rig.rejectApply = true;
            JSONObject refused = rig.call("liveui/checkout", new JSONObject().put("tag", "noir-clock"));
            rig.rejectApply = false;
            check(refused.getString("outcome").equals("rejected") && refused.getBoolean("restored") && refused.getString("head").equals("r2"), "refused " + refused);
            check(same(before, workspace(rig)), "workspace put back");
            eq("r2", history(rig).getString("head"), "head unchanged");
            LiveUiActions.Config busy = LiveUiHostTest.rigConfig(rig);
            busy.hotPatch = new LiveUiActions.HotPatch() {
                public JSONObject status(String caller) { return new JSONObject().put("busy", true); }
                public JSONObject moduleGet(String key, String caller) { throw new AssertionError("not used"); }
                public JSONObject apply(JSONObject spec, String caller) { throw new AssertionError("not used"); }
            };
            rejects("LIVE_UI_BUSY", () -> new LiveUiActions(busy).control("liveui/checkout", new JSONObject().put("revId", "factory"), null));
            check(same(before, workspace(rig)), "workspace put back after a refused call");

            // 13. A broker restart keeps the branch.
            JSONObject reopened = new LiveUiActions(LiveUiHostTest.rigConfig(rig)).control("liveui/history", new JSONObject(), null);
            eq("r2", reopened.getString("head"), "head survives a restart");
            eq("r1", reopened.getJSONObject("tags").getString("noir-clock"), "tags survive a restart");

            // 14. Versions of another base: listed, refused unless rebased; a rebase that cannot ship puts things back.
            byte[] compiler = Files.readAllBytes(esbuild.toPath());
            rig.call("liveui/kit/install", new JSONObject().put("path",
                    LiveUiHostTest.writeZip(LiveUiHostTest.kitEntries("hp-other-base", sources(), compiler, esbuildSha)).getPath()));
            JSONObject ho = history(rig);
            check(ho.getString("head").equals("factory") && !rev(ho, "r2").getBoolean("sameBase"), "a new base starts at its factory UI " + ho);
            rejects("LIVE_UI_HISTORY_OTHER_BASE", () -> rig.call("liveui/checkout", new JSONObject().put("revId", "r2")));
            Map<String, byte[]> otherBefore = workspace(rig);
            rejects("LIVE_UI_KIT_BASE_MISMATCH", () -> rig.call("liveui/checkout", new JSONObject().put("revId", "r2").put("rebase", true)));
            check(same(otherBefore, workspace(rig)), "workspace put back after a rebase that could not ship");
        } finally {
            rig.close();
        }
    }

    static List<String> lineageIds(JSONObject export) throws Exception {
        List<String> out = new ArrayList<>();
        JSONArray l = export.getJSONArray("lineage");
        for (int n = 0; n < l.length(); n++) out.add(l.getJSONObject(n).getString("revId"));
        return out;
    }

    static void limits(File esbuild, String esbuildSha) throws Exception {
        LiveUiHostTest.Rig rig = new LiveUiHostTest.Rig(3);
        try {
            deploy(rig, esbuild, esbuildSha);
            rig.write("src/livehome/theme.ts", ORANGE);
            apply(rig, "keep me");
            rig.call("liveui/tag", new JSONObject().put("name", "收藏"));
            for (int n = 2; n <= 9; n++) {
                rig.write("src/nodeps.ts", "export const x = " + n + ";\n");
                eq("committed", apply(rig, "x=" + n).getString("outcome"), "apply " + n);
            }
            JSONObject h = history(rig);
            eq("r9", h.getString("head"), "head r9");
            List<String> ids = new ArrayList<>();
            for (int n = 0; n < h.getJSONArray("revisions").length(); n++) ids.add(h.getJSONArray("revisions").getJSONObject(n).getString("revId"));
            eq(List.of("r9", "r8", "r7", "r1"), ids, "three untagged (with the head) + the tagged one, forever");
            eq("r1", rev(h, "r7").getString("parentRevId"), "re-parented past the dropped versions");
            // Only objects a version names are kept.
            File objects = new File(rig.root, "evolve/liveui/history/objects");
            Set<String> named = new HashSet<>();
            JSONObject index = new JSONObject(LiveUiHostTest.read(new File(rig.root, "evolve/liveui/history/index.json")));
            for (int n = 0; n < index.getJSONArray("revs").length(); n++) {
                JSONObject tree = index.getJSONArray("revs").getJSONObject(n).getJSONObject("tree");
                for (String k : tree.keySet()) named.add(tree.getString(k));
            }
            eq(named, new HashSet<>(List.of(objects.list())), "objects collected");
            for (File f : objects.listFiles()) eq("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(f.toPath())), "object 0600");
            // undo walks the kept chain down to the factory UI.
            List<String> walked = new ArrayList<>();
            String head = "r9";
            while (!head.equals("factory")) {
                head = rig.call("liveui/undo", new JSONObject()).getString("head");
                walked.add(head);
            }
            eq(List.of("r8", "r7", "r1", "factory"), walked, "undo order after pruning");
            rejects("LIVE_UI_HISTORY_UNKNOWN", () -> rig.call("liveui/checkout", new JSONObject().put("revId", "r3")));
            // Untagged, the old favourite is pruned like any other version.
            rig.call("liveui/checkout", new JSONObject().put("revId", "r9"));
            rig.call("liveui/tag", new JSONObject().put("name", "收藏").put("delete", true));
            rejects("LIVE_UI_HISTORY_UNKNOWN", () -> rig.call("liveui/tag", new JSONObject().put("name", "收藏").put("delete", true)));
            rig.write("src/nodeps.ts", "export const x = 10;\n");
            apply(rig, "x=10");
            check(rev(history(rig), "r1") == null, "untagged r1 pruned");
            rejects("LIVE_UI_HISTORY_UNKNOWN", () -> rig.call("liveui/checkout", new JSONObject().put("tag", "收藏")));

            // A damaged object is never served; a linked store is never followed; a damaged index starts afresh.
            File one = new File(objects, HotPatchSigner.sha256Hex(LiveUiHostTest.utf8(ORANGE)));
            Files.write(one.toPath(), LiveUiHostTest.utf8("tampered"));
            rejects("LIVE_UI_HISTORY_DAMAGED", () -> rig.call("liveui/export", new JSONObject().put("revId", "r10")));
            File outside = Files.createTempDirectory("liveui-history-victim").toFile();
            File moved = new File(rig.root, "evolve/liveui/history/objects-real");
            Files.move(objects.toPath(), moved.toPath());
            Files.createSymbolicLink(objects.toPath(), outside.toPath());
            rejects("LIVE_UI_SYMLINK", () -> rig.call("liveui/export", new JSONObject()));
            rig.write("src/nodeps.ts", "export const x = 11;\n");
            JSONObject unkept = apply(rig, "x=11");
            check(unkept.getString("outcome").equals("committed") && !unkept.getBoolean("recorded")
                    && unkept.getString("historyError").startsWith("LIVE_UI_SYMLINK"), "live, but the version is not kept behind a link " + unkept);
            eq(0, outside.list().length, "nothing written behind the link");
            Files.delete(objects.toPath());
            Files.move(moved.toPath(), objects.toPath());
            Files.write(new File(rig.root, "evolve/liveui/history/index.json").toPath(), "{not json".getBytes(StandardCharsets.UTF_8));
            JSONObject fresh = new LiveUiActions(LiveUiHostTest.rigConfig(rig)).control("liveui/history", new JSONObject(), null);
            check(fresh.getString("head").equals("factory") && fresh.getInt("total") == 0, "a damaged index starts afresh " + fresh);
            String[] aside = new File(rig.root, "evolve/liveui/history").list((d, name) -> name.startsWith("index.json.damaged-"));
            check(aside != null && aside.length == 1, "the damaged index is kept for a human");
        } finally {
            rig.close();
        }
    }
}
