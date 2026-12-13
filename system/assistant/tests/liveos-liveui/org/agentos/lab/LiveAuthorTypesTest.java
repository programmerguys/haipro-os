// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import static org.agentos.lab.LiveUiHostTest.*;

final class LiveAuthorTypesTest {
    private static final String KEY = "src/feature/Caption.tsx";
    private static final String SOURCE = "type Datum={ title:string };\nexport const label=(item:Datum)=>item.title;\n";
    private static final String WRONG = SOURCE.replace("item.title","item.unknownField");

    /** Protocol only. The isolated runtime is exercised separately on Android. */
    private enum Trial { PASS, ABSTAIN, SKIP, INJECT, FAILED, EXCEPTION, TIMEOUT, BAD_DIGEST, BAD_UID, BAD_PID }

    private static final class CallbackRun implements LiveAuthorSession.Port {
        static final String PREFIX = "const view = <Button onPress={() => ";
        static final String ORIGINAL = "{ sink.write(0); }";
        static final String INVALID = "{ sink.missing(1); }";
        static final String FIXED = "{ sink.write('更新🚲'); }";
        static final String SUFFIX = "} />;";
        static final String SETUP = "globalThis.sink = {write: x => globalThis.observed = x};";
        static final String CHECK = "globalThis.observed === '更新🚲'";
        static final String SOURCE_TEXT = PREFIX + ORIGINAL + SUFFIX;
        static final String DIGEST = "a".repeat(64);
        final Trial trial;
        int predictions, submissions, previews, exercises;
        JSONObject probe;
        String wireDigest;

        CallbackRun(Trial trial) { this.trial = trial; }

        @Override public boolean testsCallbacks() { return true; }

        @Override public JSONObject predict(String input, String grammar) {
            JSONObject cmd = new JSONObject();
            switch (++predictions) {
                case 1 -> cmd.put("tool","read").put("path",KEY).put("line",1);
                case 2 -> cmd.put("tool","edit").put("path",KEY).put("before",ORIGINAL).put("after",INVALID);
                case 3 -> cmd.put("tool","publish").put("expect","updated");
                case 4 -> cmd.put("tool","rewrite").put("checks","value changes").put("content",FIXED);
                case 5 -> {
                    eq(1,previews,"exercise follows a checked preview");
                    check(grammar.contains("exercise") && !grammar.contains("publish"),"no premature publish option");
                    // Feed a deliberately out-of-grammar publish to verify the session gate too.
                    if (trial == Trial.SKIP) cmd.put("tool","publish").put("expect","unchecked");
                    else cmd.put("tool","exercise").put("setup",SETUP).put("check",CHECK);
                    if (trial == Trial.INJECT) cmd.put("body","{ sink.write(2); }");
                }
                case 6 -> {
                    eq(1,exercises,"review follows the exercise");
                    if (trial == Trial.ABSTAIN) cmd.put("tool","stop").put("reason","uncertain");
                    else cmd.put("tool","publish").put("expect","updated");
                }
                default -> throw new AssertionError("unexpected model call after " + trial);
            }
            return new JSONObject().put("text",cmd.toString()).put("finish_reason","eog");
        }

        @Override public JSONObject tool(String op, JSONObject args) throws Exception {
            eq(KEY,args.getString("path"),"source module");
            String hash = HotPatchSigner.sha256Hex(utf8(SOURCE_TEXT));
            if ("slice".equals(op)) return LiveUiSource.slice(KEY,SOURCE_TEXT,hash,args);
            eq("read",op,"read-only source access");
            return new JSONObject().put("content",SOURCE_TEXT).put("sha256",hash);
        }

        @Override public JSONObject preview(Map<String,String> files) {
            throw new AssertionError("callback preview omitted the verified range");
        }

        @Override public JSONObject preview(Map<String,String> files, LiveAuthorTypes.Span span) {
            eq(Map.of(KEY,PREFIX + FIXED + SUFFIX),files,"preview the patched file");
            eq(new LiveAuthorTypes.Span(KEY,PREFIX.length(),PREFIX.length()+FIXED.length()),span,
                    "exact UTF-16 repair span");
            previews++;
            return new JSONObject().put("outcome","checked").put("planDigest",DIGEST);
        }

        @Override public JSONObject exercise(byte[] input) throws Exception {
            eq(1,previews,"no test of an unverified candidate");
            eq(5,predictions,"explicit test command required");
            String wire = new String(input,java.nio.charset.StandardCharsets.UTF_8);
            String header = "LIVEOS-CALLBACK/1\n";
            check(wire.startsWith(header),"versioned callback test");
            JSONObject request = new JSONObject(wire.substring(header.length()));
            eq(3,request.length(),"send only the fixture, tested code and assertion");
            eq(SETUP,request.getString("setup"),"fixture forwarded");
            eq(FIXED,request.getString("body"),"exercise the exact previewed block");
            eq(CHECK,request.getString("check"),"assertion forwarded");
            exercises++;
            wireDigest = HotPatchSigner.sha256Hex(input);
            String status = switch (trial) {
                case FAILED -> "failed";
                case EXCEPTION -> "exception";
                case TIMEOUT -> "timeout";
                default -> "passed";
            };
            return new JSONObject().put("status",status)
                    .put("isolatedUid",trial == Trial.BAD_UID ? 1000 : 99000)
                    .put("pid",trial == Trial.BAD_PID ? 0 : 123)
                    .put("sha256",trial == Trial.BAD_DIGEST ? HotPatchSigner.sha256Hex(utf8(FIXED))
                            : wireDigest);
        }

        @Override public JSONObject publish(Map<String,String> files, String expect) throws Exception {
            if (++submissions == 1) {
                eq(Map.of(KEY,PREFIX + INVALID + SUFFIX),files,"first draft rejected before activation");
                var issue = new JSONObject().put("code",2339).put("member","missing").put("line",1)
                        .put("column",PREFIX.length()+INVALID.indexOf("missing")+1)
                        .put("callback",new JSONArray().put(PREFIX.length()).put(PREFIX.length()+INVALID.length()));
                return LiveAuthorTypes.inspect(files,p -> SOURCE_TEXT,(path,before,after) ->
                        new JSONObject().put("ok",true).put("errors",new JSONArray().put(issue)));
            }
            eq(Trial.PASS,trial,"only the passing test with explicit confirmation may publish");
            eq(6,predictions,"a passing result is not an implicit publish");
            eq(1,exercises,"only one execution of the fixture");
            eq(Map.of(KEY,PREFIX + FIXED + SUFFIX),files,"publish the tested draft without changes");
            return new JSONObject().put("outcome","committed").put("verified",true).put("recorded",true)
                    .put("revId","r1").put("checkedPlanDigest",DIGEST);
        }

        @Override public void step(JSONObject event) {
            if ("exercise".equals(event.opt("tool"))) probe = event;
            String receipt = event.toString();
            check(!receipt.contains("sink.write") && !receipt.contains("globalThis.observed"),
                    "test code stays private");
        }
    }

    private static void callbackGate() throws Exception {
        for (Trial trial : Trial.values()) {
            var run = new CallbackRun(trial);
            boolean invalidCommand = trial == Trial.SKIP || trial == Trial.INJECT;
            boolean invalidReceipt = trial == Trial.BAD_DIGEST || trial == Trial.BAD_UID || trial == Trial.BAD_PID;
            boolean passed = trial == Trial.PASS || trial == Trial.ABSTAIN;
            try {
                new LiveAuthorSession(run).execute("Update the tap handler", "");
                check(!invalidCommand && !invalidReceipt,"malformed proof must be refused " + trial);
            } catch (IOException refusal) {
                if (!invalidCommand && !invalidReceipt) throw refusal;
                eq(invalidCommand ? "LIVE_AUTHOR_INVALID_TEST" : "LIVE_AUTHOR_PROBE_UNCONFIRMED",
                        refusal.getMessage(),"specific rejection " + trial);
            }
            eq(1,run.previews,"one full preview " + trial);
            eq(passed ? 6 : 5,run.predictions,"only a valid pass enables final review " + trial);
            eq(invalidCommand ? 0 : 1,run.exercises,"runner invocation count " + trial);
            eq(trial == Trial.PASS ? 2 : 1,run.submissions,"no activation on failed or missing proof " + trial);
            if (!invalidCommand && !invalidReceipt) {
                check(run.probe != null,"exercise recorded");
                eq(passed ? "passed" : trial.name().toLowerCase(java.util.Locale.ROOT),
                        run.probe.getString("state"),"exercise result");
                eq(run.wireDigest,run.probe.getString("probeSha256"),"bind receipt to the test request");
                eq(HotPatchSigner.sha256Hex(utf8(CallbackRun.FIXED)),run.probe.getString("bodySha256"),
                        "bind receipt to the checked body");
                eq(CallbackRun.DIGEST,run.probe.getString("previewDigest"),"bind receipt to the preview");
            }
        }
    }

    static void run() throws Exception {
        callbackGate();
        Map<String,String> edit = Map.of(KEY, WRONG);
        JSONObject issue = new JSONObject().put("code",2339).put("line",2).put("column",38).put("member","unknownField");
        issue.put("available", new JSONArray().put("title").put("title").put("bad hint").put("__reserved").put("unknownField"));
        JSONObject withError = new JSONObject().put("ok",true).put("errors",new JSONArray().put(issue));
        JSONObject failure = LiveAuthorTypes.inspect(edit, path -> SOURCE, (path, before, after) -> {
            eq(KEY,path,"pinned source path");
            eq(SOURCE,before,"compare the committed version");
            eq(WRONG,after,"compare the proposed version");
            return withError;
        });
        eq("compile_failed",failure.getString("outcome"),"type refusal");
        JSONObject problem = failure.getJSONArray("errors").getJSONObject(0);
        eq("LIVE_UI_TYPE_ERROR",problem.getString("code"),"typed feedback");
        check(problem.getString("message").endsWith("include title"), "unique validated feedback");
        eq(KEY,problem.getString("file"),"worker never supplies the file");
        check(!failure.toString().contains("type Datum"),"source not exposed");
        var where = new LiveAuthorRepair.Change(SOURCE.indexOf("title;"),"title","unknownField","",false);
        check(LiveAuthorRepair.bind("change label",problem,WRONG,where)!=null,"re-enter bounded repair");
        for (JSONObject invalid : List.of(new JSONObject(), new JSONObject().put("ok",false).put("errors",new JSONArray()),
                new JSONObject().put("ok",true).put("errors",new JSONArray().put(new JSONObject())),
                new JSONObject().put("ok",true).put("errors",new JSONArray().put(new JSONObject(issue.toString()).put("line",0))))) {
            try {
                LiveAuthorTypes.inspect(edit,path->SOURCE,(path,before,after)->invalid);
                throw new AssertionError("invalid typed evidence was trusted");
            } catch (IOException expected) {
                eq("LIVE_AUTHOR_TYPE_UNAVAILABLE",expected.getMessage(),"reject invalid check response");
            }
        }
        String preamble = "const doNotShow = 0;\r\n" + "// gap\r\n".repeat(21);
        String widget = "const render = () => camera.snap()";
        String faulty = "const render = () => { camera.missing(); }";
        String source = "camera.snap();\r\n" + preamble + widget;
        String proposed = source.replace(widget, faulty);
        int start = proposed.indexOf('{');
        JSONObject callback = new JSONObject().put("code", 2339).put("line", 24).put("column", 30)
                .put("callback", new JSONArray().put(start).put(proposed.length()))
                .put("usageLines", new JSONArray().put(1).put(1).put("2").put(24).put(1000));
        var problemWithCalls = LiveAuthorTypes.inspect(Map.of(KEY, proposed), k -> source,
                (k, old, next) -> new JSONObject().put("ok",true).put("errors",new JSONArray().put(callback)))
                .getJSONArray("errors").getJSONObject(0);
        eq("[1]",problemWithCalls.getJSONArray("contextLines").toString(),"deduplicate and reject changed/invalid sites");
        var fix = LiveAuthorRepair.bind("update camera",problemWithCalls,proposed,
                new LiveAuthorRepair.Change(source.indexOf(widget),widget,faulty,"",false));
        check(fix != null && fix.callback && fix.prompt.contains("camera.snap();")
                && !fix.prompt.contains("doNotShow"),"one trusted reference without extra neighbors");
        check(fix.prompt.contains("camera.snap()") && fix.review("new-body").contains("camera.snap()"),
                "existing effects remain available on both repair and review");
        check(fix.review("new-body").contains("new-body") && !fix.review("new-body").contains("doNotShow"),
                "only the original callback selection is replayed");
        String fixed="{ camera.snap(); }";
        eq(proposed.substring(0,start)+fixed,fix.splice(fixed),"outer expression untouched");
        eq(new LiveAuthorTypes.Span(KEY,start,start+fixed.length()),fix.requiredSpan(fixed),"exact callback range");
        String broken = "{ camera.(; }";
        var syntax = new JSONObject().put("code","LIVE_UI_SYNTAX_ERROR").put("file",KEY)
                .put("line",24).put("column",30).put("message","expected property");
        var againFix = LiveAuthorRepair.bind("update camera",syntax,fix.splice(broken),fix.revised(broken),fix);
        check(againFix != null && againFix.callback && againFix.preservesScope(fix)
                && againFix.prompt.contains("camera.snap();") && againFix.prompt.contains("expected property") && againFix.prompt.contains(broken),
                "retry stays at the same block and retains checked examples across a syntax error");
        eq(fix.requiredSpan(fixed),againFix.requiredSpan(fixed),"must prove the entire new block again");
        var moved = fix.splice(broken).replace("doNotShow","changedIt");
        check(LiveAuthorRepair.bind("update camera",syntax,moved,fix.revised(broken),fix)==null,
                "cannot carry a previous scope across an unrelated source change");
        syntax.put("file","src/feature/Other.tsx");
        check(LiveAuthorRepair.bind("update camera",syntax,fix.splice(broken),fix.revised(broken),fix)==null,
                "cannot reuse examples in a different module");
        JSONObject noHints = new JSONObject(problemWithCalls.toString());
        noHints.remove("contextLines");
        noHints.put("diagnostic",90001).put("message","LIVE_UI_HOOK_IN_HANDLER");
        var follow = LiveAuthorRepair.bind("update camera",noHints,fix.splice(fixed),fix.revised(fixed),fix);
        check(follow != null && follow.callback && follow.prompt.contains("camera.snap();")
                && follow.prompt.contains("LIVE_UI_HOOK_IN_HANDLER"),"type retry retains validated examples");
        String exe=System.getenv("HAIPRO_TYPECHECK_WORKER");
        if (exe != null && !exe.isBlank()) {
            LiveAuthorTypes.Exchange actual = (path, before, after) ->
                    LiveAuthorTypes.invoke(new File(exe), () -> {}, path, before, after);
            JSONObject result = LiveAuthorTypes.inspect(edit,path->SOURCE,actual);
            eq(2339,result.getJSONArray("errors").getJSONObject(0).getInt("diagnostic"),"actual semantic worker");
            eq("no_new_local_errors",LiveAuthorTypes.inspect(Map.of(KEY,SOURCE+"// updated\n"),path->SOURCE,actual)
                    .getString("outcome"),"valid edit");
            File worker = new File(exe);
            String prefix = "declare const Frame: any; const view = <Frame onPress={() => ";
            String end = "} />";
            String body = "{ void 0; }";
            JSONObject verified = LiveAuthorTypes.invoke(worker, () -> {}, KEY,"",prefix+body+end,
                    new LiveAuthorTypes.Span(KEY,prefix.length(),prefix.length()+body.length()));
            check(verified.getBoolean("callbackVerified") && verified.getJSONArray("errors").length() == 0,
                    "the worker proved the repaired block and no new type errors");
            String imported = "import { useRef as ref } from 'react';\n" + prefix;
            String badBody = "{ ref(1); }";
            String badView = imported + badBody + end;
            JSONObject hook = LiveAuthorTypes.inspect(Map.of(KEY,badView), k -> imported + body + end, actual)
                    .getJSONArray("errors").getJSONObject(0);
            eq(90001,hook.getInt("diagnostic"),"hook in event handler");
            check(hook.getString("message").startsWith("LIVE_UI_HOOK_IN_HANDLER")
                    && hook.getString("message").endsWith("useRef"),"separate LiveOS diagnostic");
            var retry = LiveAuthorRepair.bind("update the handler",hook,badView,
                    new LiveAuthorRepair.Change(imported.length(),body,badBody,"",false));
            check(retry != null && retry.callback && retry.splice(body).equals(imported + body + end),
                    "a hook violation can only repair the callback body");
            String total = "function calculateTotal(){return 1;}\ncalculateTotal();";
            var typo = LiveAuthorTypes.inspect(Map.of(KEY,total.replace("\ncalculateTotal","\ncalculateTotl")),
                    k -> total,actual).getJSONArray("errors").getJSONObject(0);
            eq("TS2552 cannot resolve name calculateTotl",typo.getString("message"),"unresolved name with suggestion");
            String again = "{ const x = x; }";
            var selfRef = LiveAuthorTypes.invoke(worker, () -> {}, KEY, "", prefix + again + end,
                    new LiveAuthorTypes.Span(KEY, prefix.length(), prefix.length() + again.length()));
            var issue2 = selfRef.getJSONArray("errors").getJSONObject(0);
            check(issue2.has("callback") && issue2.optInt("code") != 2339, "retain span on a different new error");
            String extra = "{} } onChange={() => {}";
            try {
                LiveAuthorTypes.invoke(worker, () -> {}, KEY,"",prefix+extra+end,
                        new LiveAuthorTypes.Span(KEY,prefix.length(),prefix.length()+extra.length()));
                throw new AssertionError("accepted an extra sibling handler");
            } catch (IOException refused) {
                eq("LIVE_AUTHOR_INVALID_REPAIR",refused.getMessage(),"reject valid markup beyond the block");
            }
            System.out.println("Real in-memory type worker accepted a valid edit and rejected a missing member and extra handler");
        }
    }
}
