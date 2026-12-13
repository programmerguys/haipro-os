// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * QA-only entry point in a separate dex, never registered as a phone command.
 * Invoke the actual proposal implementation on an already provisioned, offline
 * emulator. No external model, no conversation impersonation, no successful publish.
 * The normal Assistant gateway must attest the installed base in this process.
 */
public final class PhoneProposalTest {
    private static final String THREAD = "synthetic-test";
    private static final String TURN = "independent-proposal-check";

    private static JSONObject call(JSONObject req) throws Exception {
        return LiveUiPhoneTool.call(THREAD,TURN,req,() -> false);
    }
    private static JSONObject action(String name) throws Exception {
        return new JSONObject().put("action",name);
    }
    private static void require(boolean value,String code) {
        if (!value) throw new AssertionError(code);
    }
    private static void run(JSONObject input) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 180000;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (LiveUiPhoneTool.checks != null && call(action("status")).optBoolean("ready")) break;
            Thread.sleep(500);
        }
        JSONObject status = call(action("status"));
        require(status.getBoolean("ready") && status.getBoolean("isolatedTestConfigured"),"not ready");
        String path = input.getString("path");
        JSONObject query = action("slice").put("path",path).put("start",input.getInt("line")).put("count",3);
        JSONObject before = call(query);
        require(before.getString("sha256").equals(input.getString("sha256")) &&
                before.getString("content").contains(input.getString("before")),"source");
        LiveUiActions active = (LiveUiActions)LiveOsFamilies.installedFamily("liveui/");
        String stamp = active.authorStamp(THREAD);
        var rows = new JSONArray();
        for (ObjectCase c : ObjectCase.values()) {
            String expected = c == ObjectCase.INITIAL ? "test_failed" :
                    c == ObjectCase.INDEPENDENT ? "checked" : "compile_failed";
            JSONObject test = new JSONObject().put("setup",input.getString("setup"))
                    .put("check",input.getString(c==ObjectCase.INDEPENDENT?"independent":"check"));
            String body = c==ObjectCase.TYPE_ERROR ? "{ unknownProbeVariable(); }" : input.getString("body");
            JSONObject item = new JSONObject().put("path",path).put("expectSha256",before.getString("sha256"))
                    .put("edits",new JSONArray().put(new JSONObject().put("before",input.getString("before")).put("after",body)))
                    .put("test",test);
            JSONObject request = action("preview").put("files",new JSONArray().put(item));
            if (c == ObjectCase.INDEPENDENT) {
                for (boolean omit : new boolean[]{false,true}) {
                    JSONObject changed = new JSONObject(request.toString());
                    if (omit) changed.getJSONArray("files").getJSONObject(0).remove("test");
                    try {
                        call(changed);
                        throw new AssertionError("replaced failed assertion");
                    } catch (HotPatchRejected denied) {
                        require("LIVE_UI_TEST_CHANGED".equals(denied.code),"test fence");
                    }
                }
            }
            // The second question is an independent diagnostic, only ever discarded.
            String turn = c==ObjectCase.INDEPENDENT ? "diagnostic-only" : TURN;
            JSONObject result = LiveUiPhoneTool.call(THREAD,turn,request,() -> false);
            require(expected.equals(result.optString("outcome")), c.name()+"_outcome_"+result.optString("outcome"));
            require(stamp.equals(active.authorStamp(THREAD)), "changed stamp");
            JSONObject report = new JSONObject().put("case",c.name()).put("outcome",expected);
            if (c==ObjectCase.INDEPENDENT) {
                String id = result.getString("proposalId");
                JSONObject checks = result.getJSONObject("checks");
                require(checks.getInt("typeCheckedFiles")==1 &&
                        "passed".equals(checks.getJSONArray("tests").getJSONObject(0).getString("status")),"proof");
                report.put("checks",checks).put("digest",result.getString("planDigest"));
                JSONObject drop = action("discard").put("proposalId",id);
                try {
                    LiveUiPhoneTool.call(THREAD,"other-turn",drop,() -> false);
                    throw new AssertionError("cross-turn discard");
                } catch (HotPatchRejected denied) {
                    require("LIVE_UI_PROPOSAL_EXPIRED".equals(denied.code),"wrong denial");
                }
                require("discarded".equals(LiveUiPhoneTool.call(THREAD,turn,drop,() -> false).getString("outcome")),"discard");
                report.put("independentTurn",true).put("weakerTestRejected",true).put("removedTestRejected",true)
                        .put("crossTurnRejected",true).put("discarded",true);
            } else {
                require(!result.has("proposalId") && !result.has("planDigest"),"issued handle on failure");
                if (c==ObjectCase.INITIAL) {
                    require("failed".equals(result.getJSONArray("tests").getJSONObject(0).getString("status")),"expected failed assertion");
                    report.put("tests",result.getJSONArray("tests"));
                } else {
                    int diagnostic = result.getJSONArray("errors").getJSONObject(0).getInt("diagnostic");
                    require(diagnostic==2304 || diagnostic==2552,"test expected a binding diagnostic");
                    report.put("diagnostic",diagnostic);
                }
            }
            rows.put(report);
        }
        require(stamp.equals(active.authorStamp(THREAD)) &&
                before.getString("sha256").equals(call(query).getString("sha256")),"source or deployment changed");
        System.out.println("PROPOSAL_QA "+new JSONObject().put("scope","offline Android proposal engine only")
                .put("sameWorkspaceAndBuild",true).put("modelCalled",false).put("published",false)
                .put("originalSha256",before.getString("sha256")).put("cases",rows));
    }
    private enum ObjectCase { TYPE_ERROR, INITIAL, INDEPENDENT }
    public static void main(String[] args) throws Exception {
        if (Process.myUid()!=0 || !"ranchu".equals(Build.HARDWARE) || !LiveAuthorModel.CHECK_TYPES
                || !LiveAuthorProbe.configured() || "1".equals(System.getProperty("haipro.liveui.localAuthor")))
            throw new AssertionError("requires a dedicated emulator without the local chat route");
        byte[] bytes = System.in.readNBytes(32769);
        if (bytes.length>32768) throw new AssertionError("oversize input");
        JSONObject input = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        Thread test = new Thread(() -> {
            try { run(input); }
            catch (Throwable failed) {
                System.out.println("PROPOSAL_QA_ERROR "+failed.getClass().getSimpleName()+" "+
                        (failed instanceof AssertionError ? failed.getMessage() :
                                failed instanceof HotPatchRejected r ? r.code :
                                String.valueOf(failed.getMessage()).matches("[A-Z_0-9]+") ? failed.getMessage() : "test failed"));
                for (StackTraceElement line : failed.getStackTrace()) {
                    if (line.getClassName().startsWith("org.agentos.lab."))
                        System.out.println("PROPOSAL_QA_AT " + line.getFileName() + ":" + line.getLineNumber());
                }
            } finally { LiveUiPhoneTool.discardTurn(THREAD,TURN); }
        }, "proposal-test");
        test.start();
        TaskBroker.main(new String[0]);
    }
}
