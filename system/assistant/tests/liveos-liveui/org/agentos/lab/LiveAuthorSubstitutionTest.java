// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;
import static org.agentos.lab.LiveUiHostTest.*;

/** A hint must not expand a replacement to a second line or silently authorize publication. */
final class LiveAuthorSubstitutionTest {
    static final String PATH = "src/feature/Atlas.tsx";
    static final String PREFIX = "// 🌌 unrelated value 25\r\n";
    static final String ROW = "{count > 25 && <Label threshold={25}>Sky view</Label>}";
    static final String FILE = PREFIX + ROW + "\r\n";
    static final String SECRET = "private-source-witness";
    static JSONObject command(String name) { return new JSONObject().put("tool", name); }
    static JSONObject replace(String before, String after) {
        return command("substitute").put("before", before).put("after", after);
    }
    static JSONObject publish() { return command("publish").put("expect", ""); }
    static String sha(String s) throws Exception { return HotPatchSigner.sha256Hex(s.getBytes(StandardCharsets.UTF_8)); }

    static class Local implements LiveAuthorSession.Port {
        String source = FILE;
        int previews, publishes, controls, offset = PREFIX.length();
        ArrayDeque<JSONObject> steps = new ArrayDeque<>();
        boolean checked;
        @Override public LiveAuthorFocus focus(String owner) throws Exception {
            return new LiveAuthorFocus(PATH, sha(FILE), 2, offset, ROW);
        }
        @Override public List<String> controls() { controls++; return List.of(); }
        @Override public JSONObject predict(String prompt, String grammar) {
            if (!checked) {
                check(prompt.contains(ROW) && !prompt.contains(PREFIX), "supply only the complete focus line");
                check(!grammar.contains("publish") && grammar.contains("explore"), "never force a write");
                checked = true;
            }
            return new JSONObject().put("finish_reason", "eog").put("text", steps.removeFirst().toString());
        }
        @Override public JSONObject tool(String name, JSONObject args) throws Exception {
            eq("read", name, "direct path rechecks the current file");
            eq(PATH, args.getString("path"), "model cannot choose another path");
            return new JSONObject().put("content", source).put("sha256", sha(source));
        }
        @Override public JSONObject preview(Map<String,String> files) {
            previews++;
            eq(Map.of(PATH, PREFIX+ROW.replace("25","42")+"\r\n"), files, "replace all matches in this control only");
            return new JSONObject().put("outcome","checked").put("planDigest","c".repeat(64));
        }
        @Override public JSONObject publish(Map<String,String> files, String expected) {
            publishes++;
            eq(1, previews, "only a previewed proposal may ship");
            return new JSONObject().put("outcome","committed").put("recorded",true).put("revId","r8").put("verified",true);
        }
        @Override public void step(JSONObject event) {
            check(!event.toString().contains(ROW) && !event.toString().contains(SECRET), "trace is private by default");
            if ("substitute".equals(event.optString("tool")) && event.has("occurrences"))
                eq(2, event.getInt("occurrences"), "literal match count");
        }
        void run(JSONObject... commands) throws Exception {
            steps.addAll(List.of(commands));
            String response = new LiveAuthorSession(this).execute("Sky view, please change the limit", "");
            check(!response.contains(SECRET), "no private diagnostic in chat");
            check(steps.isEmpty(), "explicit confirmation consumed");
        }
    }
    static void run() throws Exception {
        Local ok = new Local();
        ok.run(replace("25","42"),publish());
        eq(1,ok.publishes,"two steps and one deployment");
        eq(0,ok.controls,"direct edit never needs a window dump");
        Local cancel = new Local();
        cancel.run(replace("25","42"),command("stop").put("reason",SECRET));
        eq(0,cancel.publishes,"abstain after private preview");
        Local skip = new Local();
        skip.run(command("explore"),command("stop").put("reason","unrelated"));
        eq(1,skip.controls,"broader discovery remains possible");
        for (JSONObject invalid : List.of(publish(), replace("25","25"), replace("unrelated","x"), replace("","x"),
                replace("25","42").put("path","src/other.ts"),command("create"))) {
            Local test = new Local();
            try { test.run(invalid); throw new AssertionError("invalid substitution"); }
            catch (IOException rejected) { eq(0,test.previews,"no invalid preview"); }
        }
        for (boolean changed : List.of(true, false)) {
            Local test = new Local();
            if (changed) test.source += "// new version"; else test.offset++;
            try { test.run(replace("25","42")); throw new AssertionError("stale hint"); }
            catch (IOException rejected) { eq("LIVE_UI_WRITE_CONFLICT",rejected.getMessage(),"old coordinates are invalid"); }
            eq(0,test.previews,"no stale preview");
        }
    }
}
