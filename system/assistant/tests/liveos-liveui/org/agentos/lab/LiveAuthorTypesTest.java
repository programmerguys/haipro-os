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
        String exe=System.getenv("HAIPRO_TYPECHECK_WORKER");
        if (exe != null && !exe.isBlank()) {
            LiveAuthorTypes.Exchange actual = (path, before, after) ->
                    LiveAuthorTypes.invoke(new File(exe), () -> {}, path, before, after);
            JSONObject result = LiveAuthorTypes.inspect(edit,path->SOURCE,actual);
            eq(2339,result.getJSONArray("errors").getJSONObject(0).getInt("diagnostic"),"actual semantic worker");
            eq("no_new_local_errors",LiveAuthorTypes.inspect(Map.of(KEY,SOURCE+"// updated\n"),path->SOURCE,actual)
                    .getString("outcome"),"valid edit");
            System.out.println("Real in-memory type worker accepted a valid edit and rejected an unknown member");
        }
    }
}
