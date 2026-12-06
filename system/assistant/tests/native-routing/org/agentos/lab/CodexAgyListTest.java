package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The production CodexAppServer in agy_acp: the conversation list and the account view never depend
 * on Codex. Listing never cold-starts Codex (its command would hang) and gives a running but silent
 * Codex only a short budget; the persisted agy conversations are still listed and the agy account is
 * still published, while the Codex-only modes keep reporting the Codex failure.
 */
public final class CodexAgyListTest {
    private static int checks;
    private static void check(boolean ok, String what) { checks++; if (!ok) throw new AssertionError(what); }

    public static void main(String[] args) throws Exception {
        String agy = "4b8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4a5b";
        AgentViews.ROOT.mkdirs();
        File list = new File(AgentViews.ROOT, "threads.json");
        Files.write(list.toPath(), new JSONObject().put("data", new JSONArray().put(new JSONObject().put("id", agy).put("modelProvider", "agy")))
                .put("nextCursor", JSONObject.NULL).toString().getBytes("UTF-8"));
        ModelConnection.commandOverride = List.of("/nonexistent/taku-test/codex", "app-server");
        CodexAppServer.shared = null;

        // agy_acp: Codex is not running, the list answers at once with the persisted agy conversation.
        // The Codex command would hang (it never answers initialize): listing must not cold-start it.
        ModelConnection.commandOverride = List.of("/bin/sleep", "60");
        ModelConnection.agyDefault = true;
        AgyAcpChat.calls.clear();
        long began = System.nanoTime();
        JSONObject listed = CodexAppServer.listThreads();
        long tookMillis = (System.nanoTime() - began) / 1_000_000;
        check(tookMillis < 1_500, "agy list never waits on a Codex cold start: " + tookMillis + " ms");
        check(listed.getJSONArray("data").length() == 1 && listed.getJSONArray("data").getJSONObject(0).getString("id").equals(agy), "agy conversations listed without Codex: " + listed);
        check(AgyAcpChat.calls.contains("restoreViews"), "agy projections restored for the list");
        check(CodexAppServer.shared == null, "listing in agy mode starts no Codex");

        // agy_acp with a running Codex that does not answer: it gets the short list budget, not 30 s.
        CodexAppServer silent = new CodexAppServer(Files.createTempDirectory("agy-list-silent").toFile(), event -> { });
        CodexAppServer.shared = silent;
        long budget = CodexAppServer.AGY_LIST_CODEX_MILLIS;
        CodexAppServer.AGY_LIST_CODEX_MILLIS = 300;
        try {
            began = System.nanoTime();
            listed = CodexAppServer.listThreads();
            tookMillis = (System.nanoTime() - began) / 1_000_000;
            check(tookMillis < 2_000, "a silent running Codex delays the agy list only by the short budget: " + tookMillis + " ms");
            check(listed.getJSONArray("data").length() == 1, "persisted list returned when the running Codex is silent: " + listed);
            check(CodexAppServer.shared == silent, "the running Codex is left as it was");
        } finally {
            CodexAppServer.AGY_LIST_CODEX_MILLIS = budget;
            silent.close();
            CodexAppServer.shared = null;
        }
        ModelConnection.commandOverride = List.of("/nonexistent/taku-test/codex", "app-server");

        // The same through the control path the app uses: ok, no Codex error.
        File control = Files.createTempDirectory("agy-list-control").toFile();
        CodexAppServer.control(control, new JSONObject().put("method", "thread/list").put("params", new JSONObject()));
        JSONObject answer = new JSONObject(new String(Files.readAllBytes(new File(control, "response.json").toPath()), "UTF-8"));
        check(answer.getBoolean("ok") && answer.getJSONObject("result").getJSONArray("data").length() == 1, "thread/list control is ok in agy mode: " + answer);

        // The account view in agy mode is published without Codex running.
        AgyAcpChat.calls.clear();
        AgentAccount.refreshRequested = true;
        CodexAppServer.tick();
        check(AgyAcpChat.calls.contains("publishAccount") && !AgentAccount.refreshRequested, "agy account published by the broker loop without Codex");

        // Codex modes still surface a Codex failure (no silent stale list).
        ModelConnection.agyDefault = false;
        try { CodexAppServer.listThreads(); throw new AssertionError("Codex failure hidden in openai mode"); }
        catch (java.io.IOException expected) { check(true, "openai mode reports Codex failure"); }
        AgyAcpChat.calls.clear();
        AgentAccount.refreshRequested = true;
        CodexAppServer.tick();
        check(!AgyAcpChat.calls.contains("publishAccount"), "openai mode does not publish the agy account");
        AgentAccount.refreshRequested = false;
        ModelConnection.commandOverride = null;
        list.delete();
        System.out.println("CodexAgyListTest: " + checks + " checks passed (production CodexAppServer; Codex unavailable)");
    }
}
