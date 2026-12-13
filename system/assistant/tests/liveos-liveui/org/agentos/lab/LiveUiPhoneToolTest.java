// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;

import static org.agentos.lab.LiveUiHostTest.*;
import static org.agentos.lab.LiveUiHistoryHostTest.BADGE;
import static org.agentos.lab.LiveUiHistoryHostTest.CARD_WITH_BADGE;
import static org.agentos.lab.LiveUiHistoryHostTest.GOLD;
import static org.agentos.lab.LiveUiHistoryHostTest.ORANGE;
import static org.agentos.lab.LiveUiHistoryHostTest.content;
import static org.agentos.lab.LiveUiHistoryHostTest.history;
import static org.agentos.lab.LiveUiHistoryHostTest.same;
import static org.agentos.lab.LiveUiHistoryHostTest.workspace;

/** Exercise the phone tool against a real workspace, compiler and signer with the existing fake host. */
final class LiveUiPhoneToolTest {
    private static final String THREAD = "phone-tool-owner";
    private static final String TURN = "turn-1";
    private static final String OTHER = "turn-2";
    private static final String THEME_PATH = "src/livehome/theme.ts";
    private static final String CARD_PATH = "src/livehome/Card.tsx";
    private static final String BADGE_PATH = "src/livehome/Badge.tsx";
    private static final String EXPIRED = "LIVE_UI_PROPOSAL_EXPIRED";

    private static JSONObject action(String name) throws Exception {
        return new JSONObject().put("action",name);
    }

    private static JSONObject call(Rig rig, JSONObject args) throws Exception {
        return LiveUiPhoneTool.call(rig.liveui,THREAD,TURN,args,() -> false);
    }

    private static JSONObject change(String path, String before, String after) throws Exception {
        return new JSONObject().put("path",path).put("expectSha256",HotPatchSigner.sha256Hex(utf8(before)))
                .put("edits",new JSONArray().put(new JSONObject().put("before",before).put("after",after)));
    }

    private static JSONObject preview(JSONObject... rows) throws Exception {
        var files = new JSONArray();
        for (JSONObject row : rows) files.put(row);
        return action("preview").put("files",files);
    }

    private static JSONObject checked(Rig rig) throws Exception {
        JSONObject result = call(rig,preview(change(THEME_PATH,THEME,ORANGE)));
        eq("checked",result.getString("outcome"),"phone preview approved");
        check(!result.getString("proposalId").isBlank() && result.getString("planDigest").matches("[a-f0-9]{64}"),
                "a private handle and exact plan digest are both required");
        return result;
    }

    private static JSONObject publish(JSONObject result) throws Exception {
        return action("publish").put("proposalId",result.getString("proposalId"))
                .put("expectedPlanDigest",result.getString("planDigest")).put("summary","Update the card");
    }

    private static void factory(Rig rig, Map<String,byte[]> original, long floor) throws Exception {
        check(same(original,workspace(rig)),"every original file is intact and no new file was staged");
        eq(floor,rig.appMaxIndex(),"no attempted delivery");
        eq(0,rig.taku.seen,"no app effect");
        eq("factory",history(rig).getString("head"),"editing head preserved");
    }

    static void run(File esbuild, String esbuildSha) throws Exception {
        Rig rig = new Rig();
        try {
            LiveUiHistoryHostTest.deploy(rig,esbuild,esbuildSha);
            Map<String,byte[]> original = workspace(rig);
            long floor = rig.appMaxIndex();
            check(call(rig,action("status")).getBoolean("ready"),"phone can discover installed source");
            JSONObject hit = call(rig,action("search").put("query","#1B1B1B")).getJSONArray("matches").getJSONObject(0);
            eq(THEME_PATH,hit.getString("path"),"search uses the deployed kit");
            JSONObject slice = call(rig,action("slice").put("path",THEME_PATH).put("start",1).put("count",2));
            eq(THEME,slice.getString("content"),"slice reads the same source as the workspace");
            eq(HotPatchSigner.sha256Hex(utf8(THEME)),slice.getString("sha256"),"slice supplies the edit precondition");
            for (String key : List.of("threadId","turnId","callerConversationId"))
                rejects("LIVE_UI_ARG_INVALID",() -> call(rig,preview(change(THEME_PATH,THEME,ORANGE)).put(key,"spoof")));
            rejects("LIVE_UI_WRITE_CONFLICT",() -> call(rig,preview(change(THEME_PATH,GOLD,ORANGE))));
            JSONObject untested = change(THEME_PATH,THEME,"{ void 0; }").put("test",
                    new JSONObject().put("setup","globalThis.n = 0;").put("check","globalThis.n === 1"));
            rejects("LIVE_UI_TEST_UNAVAILABLE",() -> call(rig,preview(untested)));
            JSONObject broken = call(rig,preview(change(THEME_PATH,THEME,"export const broken = ;\n")));
            eq("compile_failed",broken.getString("outcome"),"bad syntax remains private");
            check(!broken.has("proposalId") && !broken.has("planDigest"),"failed compilation issues no capability");
            JSONObject isolated = checked(rig);
            JSONObject valid = publish(isolated);
            rejects(EXPIRED,() -> LiveUiPhoneTool.call(rig.liveui,"foreign",TURN,valid,() -> false));
            rejects(EXPIRED,() -> LiveUiPhoneTool.call(rig.liveui,THREAD,OTHER,valid,() -> false));
            rejects("LIVE_UI_ARG_INVALID",() -> call(rig,publish(isolated).put("files",new JSONArray())));
            rejects("LIVE_UI_PLAN_STALE",() -> call(rig,publish(isolated).put("expectedPlanDigest","0".repeat(64))));
            factory(rig,original,floor);

            JSONObject disposable = checked(rig);
            JSONObject discard = action("discard").put("proposalId",disposable.getString("proposalId"));
            rejects(EXPIRED,() -> LiveUiPhoneTool.call(rig.liveui,THREAD,OTHER,discard,() -> false));
            eq("discarded",call(rig,discard).getString("outcome"),"explicit discard");
            rejects(EXPIRED,() -> call(rig,publish(disposable)));
            JSONObject stopped = checked(rig);
            LiveUiPhoneTool.discardTurn(THREAD,TURN);
            rejects(EXPIRED,() -> call(rig,publish(stopped)));
            JSONObject removed = checked(rig);
            LiveUiPhoneTool.discardTurn(THREAD,"");
            rejects(EXPIRED,() -> call(rig,publish(removed)));
            factory(rig,original,floor);

            JSONObject waiting = checked(rig);
            rig.write(THEME_PATH,GOLD);
            rejects("LIVE_AUTHOR_DRAFT_EXISTS",() -> call(rig,publish(waiting)));
            rejects("LIVE_AUTHOR_DRAFT_EXISTS",() -> checked(rig));
            eq(GOLD,content(rig,THEME_PATH),"a pending owner edit survives a stale proposal");
            rig.write(THEME_PATH,THEME);
            JSONObject cancel = publish(checked(rig));
            AtomicBoolean revoked = new AtomicBoolean();
            rig.beforeShip = () -> revoked.set(true);
            try {
                rejects("LIVE_UI_CANCELLED",() -> LiveUiPhoneTool.call(rig.liveui,THREAD,TURN,cancel,revoked::get));
                check(revoked.get(),"reached the hot patch fence after rechecking the proposal");
            } finally {
                rig.beforeShip = null;
            }
            factory(rig,original,floor);

            // A real interrupt closes the interrupted thread's FileChannels.
            // Both replacement and creation must be unwound before releasing the lock.
            JSONObject interrupted = publish(call(rig,preview(change(CARD_PATH,CARD,CARD_WITH_BADGE),
                    new JSONObject().put("path",BADGE_PATH).put("expectSha256","absent").put("content",BADGE))));
            AtomicBoolean late = new AtomicBoolean();
            rig.beforeShip = () -> late.set(true);
            try {
                rejects("LIVE_UI_CANCELLED",() -> LiveUiPhoneTool.call(rig.liveui,THREAD,TURN,interrupted,() -> {
                    if (late.get()) Thread.currentThread().interrupt();
                    return late.get();
                }));
                check(late.get() && Thread.currentThread().isInterrupted(),"preserve interruption after recovery");
            } finally {
                Thread.interrupted();
                rig.beforeShip = null;
            }
            factory(rig,original,floor);

            JSONObject addition = new JSONObject().put("path",BADGE_PATH).put("expectSha256","absent").put("content",BADGE);
            JSONObject detached = call(rig,preview(addition));
            eq("compile_failed",detached.getString("outcome"),"an unconnected new component is not a live feature");
            check(!detached.has("proposalId") && !detached.has("planDigest"),"a detached module cannot be published");
            eq("LIVE_AUTHOR_UNREFERENCED_MODULE",detached.getJSONArray("errors").getJSONObject(0).getString("code"),
                    "the caller can repair the missing import");
            JSONObject files = preview(change(CARD_PATH,CARD,CARD_WITH_BADGE),addition);
            JSONObject approved = call(rig,files);
            eq("checked",approved.getString("outcome"),"new source and its importer preview together");
            addition.put("content","export const broken = ;");
            factory(rig,original,floor);
            race(rig,approved);
            eq(CARD_WITH_BADGE,content(rig,CARD_PATH),"the checked importer was activated");
            eq(BADGE,content(rig,BADGE_PATH),"mutating the request cannot change checked source");
            eq(1,history(rig).getInt("total"),"one revision per successful proposal");
            eq(1,rig.taku.seen,"one delivery despite concurrent requests");
            rejects(EXPIRED,() -> call(rig,publish(approved)));
            JSONObject undo = rig.call("liveui/undo",new JSONObject());
            eq("factory",undo.getString("head"),"ordinary undo can reverse the phone tool operation");
            check(same(original,workspace(rig)),"undo restores prior sources and removes only the addition");
            rejects(EXPIRED,() -> call(rig,publish(approved)));
            guardedUndo(rig,original);
        } finally {
            LiveUiPhoneTool.discardTurn(THREAD,"");
            rig.close();
        }
    }

    private static JSONObject undo(JSONObject version) throws Exception {
        return action("undo").put("expectedRev",version.getString("effectiveRev"))
                .put("expectedBuildId",version.getString("effectiveBuildId"));
    }

    private static void guardedUndo(Rig rig, Map<String,byte[]> original) throws Exception {
        JSONObject baseline = call(rig,action("history"));
        eq("factory",baseline.getString("head"),"history exposes current factory");
        check(baseline.isNull("parentRevId"),"factory has no parent");
        rejects("LIVE_UI_ARG_INVALID",() -> call(rig,action("history").put("threadId","other")));
        rejects("LIVE_UI_ARG_INVALID",() -> call(rig,action("undo")));
        rejects("LIVE_UI_ARG_INVALID",() -> call(rig,undo(baseline)));
        call(rig,publish(checked(rig)));
        JSONObject first = call(rig,action("history"));
        eq("factory",first.getString("parentRevId"),"history reports the real parent");
        String parent = first.getString("head");
        eq(parent,first.getString("effectiveRev"),"confirmed revision");
        JSONObject addition = new JSONObject().put("path",BADGE_PATH).put("expectSha256","absent").put("content",BADGE);
        call(rig,publish(call(rig,preview(change(CARD_PATH,CARD,CARD_WITH_BADGE),addition))));
        JSONObject second = call(rig,action("history"));
        eq(parent,second.getString("parentRevId"),"one-step target");
        eq(3,second.getInt("total"),"ordinary undo retained the original history");
        JSONObject row = second.getJSONArray("revisions").getJSONObject(0);
        check(row.getBoolean("isCurrent") && row.has("summary") && row.has("changedFiles")
                && !row.has("files") && !row.has("tree") && !row.has("content"),"history does not export source");
        rejects("LIVE_UI_ARG_INVALID",() -> call(rig,undo(second).put("steps",2)));
        rejects("LIVE_UI_ARG_INVALID",() -> call(rig,undo(second).put("expectedBuildId","")));
        rejects("LIVE_UI_PLAN_STALE",() -> call(rig,undo(first)));
        rejects("LIVE_UI_PLAN_STALE",() -> call(rig,undo(second).put("expectedRev",parent)));
        rejects("LIVE_UI_PLAN_STALE",() -> call(rig,undo(second).put("expectedBuildId",first.getString("effectiveBuildId"))));
        rig.write(THEME_PATH,GOLD);
        check(!call(rig,action("history")).getJSONObject("workspace").getBoolean("matchesHead"),"draft visible");
        rejects("LIVE_AUTHOR_DRAFT_EXISTS",() -> call(rig,undo(second)));
        eq(GOLD,content(rig,THEME_PATH),"undo never captures another writer's draft");
        rig.write(THEME_PATH,ORANGE);
        Map<String,byte[]> before = workspace(rig);
        long floor = rig.appMaxIndex();
        AtomicBoolean revoke = new AtomicBoolean();
        rig.beforeShip = () -> revoke.set(true);
        try {
            rejects("LIVE_UI_CANCELLED",() -> LiveUiPhoneTool.call(rig.liveui,THREAD,TURN,undo(second),() -> {
                if (revoke.get()) Thread.currentThread().interrupt();
                return revoke.get();
            }));
            check(revoke.get() && Thread.currentThread().isInterrupted(),"undo cancellation reaches the delivery fence");
        } finally {
            Thread.interrupted();
            rig.beforeShip = null;
        }
        check(same(before,workspace(rig)),"undo cancellation restores both a modified and a deleted file");
        eq(floor,rig.appMaxIndex(),"cancelled undo cannot ship");
        eq(second.getString("head"),call(rig,action("history")).getString("head"),"cancelled undo preserves HEAD");
        // Simulate a damaged module ownership record. Another module in this
        // same undo is still ours. Never deliver a partial removal as success.
        var config = rigConfig(rig);
        var actual = config.hotPatch;
        config.hotPatch = new LiveUiActions.HotPatch() {
            @Override public JSONObject status(String caller) throws Exception { return actual.status(caller); }
            @Override public JSONObject moduleGet(String key,String caller) throws Exception {
                return key.equals(BADGE_PATH) ? new JSONObject().put("origin","unknown") : actual.moduleGet(key,caller);
            }
            @Override public JSONObject apply(JSONObject spec,String caller) {
                throw new AssertionError("unfenced delivery");
            }
        };
        var conflicted = new LiveUiActions(config);
        rejects("LIVE_UI_OVERLAY_CONFLICT",() -> LiveUiPhoneTool.call(conflicted,THREAD,TURN,undo(second),() -> false));
        check(same(before,workspace(rig)),"a partial undo restores the original workspace");
        eq(floor,rig.appMaxIndex(),"incomplete ownership cannot ship");
        JSONObject reverted = call(rig,undo(second));
        eq("committed",reverted.getString("outcome"),"undo commit");
        eq(second.getString("head"),reverted.getString("from"),"source revision");
        eq(parent,reverted.getString("to"),"target revision");
        eq(parent,reverted.getString("effectiveRev"),"app confirmed parent");
        eq(reverted.getString("buildId"),reverted.getString("effectiveBuildId"),"app confirmed build");
        check(reverted.isNull("pendingBuildId") && reverted.isNull("draft"),"nothing pending");
        eq(ORANGE,content(rig,THEME_PATH),"previous independent edit retained");
        eq(CARD,content(rig,CARD_PATH),"parent source restored");
        check(!workspace(rig).containsKey(BADGE_PATH),"new module gone");
        rejects("LIVE_UI_PLAN_STALE",() -> call(rig,undo(second)));
        // Same revision as the first receipt but an entirely different deployment.
        rejects("LIVE_UI_PLAN_STALE",() -> call(rig,undo(first)));
        JSONObject factory = call(rig,undo(call(rig,action("history"))));
        eq("factory",factory.getString("effectiveRev"),"undo to factory");
        check(same(original,workspace(rig)),"factory restored");
        eq(3,call(rig,action("history")).getInt("total"),"history preserved after both undos");
    }

    private static void race(Rig rig, JSONObject approved) throws Exception {
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var jobs = new java.util.ArrayList<FutureTask<JSONObject>>();
        for (int i = 0; i < 2; i++) {
            JSONObject args = publish(approved);
            FutureTask<JSONObject> job = new FutureTask<>(() -> {
                ready.countDown();
                if (!start.await(5,TimeUnit.SECONDS)) throw new AssertionError("race start timed out");
                try {
                    return call(rig,args);
                } catch (HotPatchRejected rejected) {
                    if (EXPIRED.equals(rejected.code)) return null;
                    throw rejected;
                }
            });
            Thread worker = new Thread(job,"test-phone-publication-" + i);
            worker.setDaemon(true);
            jobs.add(job);
            worker.start();
        }
        check(ready.await(5,TimeUnit.SECONDS),"both publishers ready");
        start.countDown();
        int committed = 0;
        for (var job : jobs) {
            JSONObject result = job.get(15,TimeUnit.SECONDS);
            if (result == null) continue;
            eq("committed",result.getString("outcome"),"one publisher received a confirmed deployment");
            eq(approved.getString("planDigest"),result.getString("checkedPlanDigest"),"published only the checked plan");
            committed++;
        }
        eq(1,committed,"the proposal is single use");
    }
}
