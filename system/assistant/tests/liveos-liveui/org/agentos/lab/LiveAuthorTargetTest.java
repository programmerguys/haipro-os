// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

final class LiveAuthorTargetTest {
    private static final String PATH = "src/feature/Panel.tsx";
    private static final String HIT = "dial-mode " + PATH + ":2";
    private static final String PRESS = "adjust(5)";
    private static final String HOLD = "{ show('🔎'); }";
    private static final String SOURCE = "const marker = '🔬';\r\n"
            + "const view = <Dial testID='dial-mode'\n onPress={() => " + PRESS + "}\n"
            + " onLongPress={() => " + HOLD + "}>\n<Icon name=\"compass\"/></Dial>;";

    private static String hash(String text) throws Exception {
        return HotPatchSigner.sha256Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    private static JSONObject row(String source,String event,String body) throws Exception {
        int at = source.indexOf(body);
        return new JSONObject().put("id","dial-mode").put("event",event)
                .put("start",at).put("end",at+body.length());
    }

    private static JSONObject result(JSONObject... rows) throws Exception {
        return new JSONObject().put("ok",true).put("errors",new JSONArray())
                .put("targets",new JSONArray(List.of(rows)));
    }

    private static void require(boolean ok,String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private static List<LiveAuthorTarget> resolve(String text,JSONObject result) throws Exception {
        return LiveAuthorTarget.resolve(PATH,hash(text),text,List.of(HIT),result);
    }

    static void run() throws Exception {
        JSONObject tap = row(SOURCE,"onPress",PRESS), hold = row(SOURCE,"onLongPress",HOLD);
        var tagged = new JSONObject(tap.toString()).put("cues",new JSONArray().put("compass").put("unseen"));
        var projected = resolve(SOURCE,result(tagged));
        require(projected.size()==1 && projected.get(0).cues().equals(List.of("compass"))
                && LiveAuthorLanguage.choose("change one tap",projected).contains("icon: compass"),
                "use only static visual hints also present in checked context");
        require(resolve(SOURCE,result(new JSONObject(tap.toString()).put("cues",
                new JSONArray().put("not a valid icon")))).isEmpty(),"refuse arbitrary hint strings");
        JSONObject paired = new JSONObject(tap.toString()).put("bindings", new JSONArray()
                .put(new JSONObject().put("prop","value").put("expr","knob.level"))
                .put(new JSONObject().put("prop","onChange").put("expr","knob.update")));
        String controlled = SOURCE + "\nconst editor=<Input value={knob.level} onChange={knob.update}/>;";
        require(resolve(SOURCE,result(paired)).isEmpty(),"binding paths must occur in the validated source");
        var option = resolve(controlled,result(paired)).get(0);
        require(option.bindings().equals(List.of("value = knob.level","onChange = knob.update"))
                && LiveAuthorLanguage.selected("adjust the level",option).contains("knob.update"),"show read and write paths");
        for (String malformed : List.of("invoke()","unsafe.value = 7","one.two.three.four.five","foo.__proto__.read","constructor.read","unsafe[0]")) {
            var row = new JSONObject(paired.toString());
            row.getJSONArray("bindings").getJSONObject(0).put("expr",malformed);
            require(resolve(controlled + "// " + malformed,result(row)).isEmpty(),"reject expressions in a path");
        }
        JSONObject both = result(tap,hold);
        List<LiveAuthorTarget> rows = resolve(SOURCE,both);
        require(rows.size()==2 && rows.get(0).body().equals(PRESS) && rows.get(1).body().equals(HOLD),
                "separate expression and block on one element");
        for (var hit : rows) {
            require(hit.hash().equals(hash(SOURCE)) && hit.id().equals("dial-mode")
                    && hit.body().equals(SOURCE.substring(hit.start(),hit.end())), "hash and UTF-16 offsets");
            require(hit.context().contains("compass") && hit.context().contains(">>>BODY<<<")
                    && !hit.context().contains(hit.body()),"one marked slot and icon");
        }
        require(resolve(SOURCE,result(tap,tap,hold)).equals(List.of(rows.get(1))), "reject both duplicate events");
        require(resolve(SOURCE+" "+PRESS,both).stream().map(LiveAuthorTarget::body).toList().equals(List.of(HOLD)),"literal must occur only once");
        require(resolve(SOURCE+" <Dial testID='dial-mode'/>",both).isEmpty(),"duplicate source id");
        require(LiveAuthorTarget.resolve(PATH,hash(SOURCE+"x"),SOURCE,List.of(HIT),both).isEmpty(),"stale file");
        for (var locations : List.of(List.of(HIT,HIT),List.of(HIT,"dial-mode src/Other.tsx:2"),
                List.of("dial-mode "+PATH+":3"),List.of("dial-mode src/Panel.tsx:2")))
            require(LiveAuthorTarget.resolve(PATH,hash(SOURCE),SOURCE,locations,both).isEmpty(),"ambiguous location");
        for (JSONObject invalid : List.of(result(tap).put("ok",false),result(tap).put("errors",new JSONArray().put(1)),
                result(new JSONObject(tap.toString()).put("start",-1)),
                result(new JSONObject(tap.toString()).put("end",SOURCE.length()+1)),
                result(new JSONObject(tap.toString()).put("start",String.valueOf(tap.getInt("start")))),
                result(new JSONObject(tap.toString()).put("event","onOther")),
                result(new JSONObject(hold.toString()).put("end",hold.getInt("end")-1)),
                result(new JSONObject(tap.toString()).put("body","untrusted"))))
            require(resolve(SOURCE,invalid).isEmpty(),"reject unbound or malformed target");
        String swapped = SOURCE.replace("testID='dial-mode'","")
                .replace(" onLongPress=", " testID='dial-mode' onLongPress=");
        require(LiveAuthorTarget.resolve(PATH,hash(swapped),swapped,List.of("dial-mode "+PATH+":4"),
                result(row(swapped,"onPress",PRESS))).size()==1, "attribute order");
        String sibling = SOURCE.replace(" onPress=", " /><Other onPress=");
        require(resolve(sibling,result(row(sibling,"onPress",PRESS))).isEmpty(),"do not cross into a sibling");
        String big = "😀".repeat(900) + SOURCE + "🌐".repeat(900);
        String view = resolve(big,result(row(big,"onPress",PRESS))).get(0).context();
        require(view.length()<=1300 && view.contains("compass") && StandardCharsets.UTF_8.newEncoder().canEncode(view),
                "bounded context preserves code points");
    }
}
