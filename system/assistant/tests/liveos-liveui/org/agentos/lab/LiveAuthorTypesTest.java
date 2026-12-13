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

    static void run() throws Exception {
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
