package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;

/** System AI's one-shot Gemini answers against the fake ACP agent: text, declined tools, deadline, nothing persisted. */
public final class AgyOneShotTest {
    private static int checks;
    private static void check(boolean ok, String what) { checks++; if (!ok) throw new AssertionError(what); }
    private static JSONArray text(String value) throws Exception { return new JSONArray().put(new JSONObject().put("type", "text").put("text", value)); }

    public static void main(String[] args) throws Exception {
        List<FakeAcpAgent> agents = new CopyOnWriteArrayList<>();
        AtomicInteger sessions = new AtomicInteger();
        AgyAcpRuntime.Launcher launcher = (List<String> command, Map<String, String> env, File cwd) -> {
            FakeAcpAgent agent = new FakeAcpAgent(sessions); agents.add(agent); return agent;
        };
        AgyOneShot.MemoryBindings bindings = new AgyOneShot.MemoryBindings();
        AgyAcpRuntime runtime = new AgyAcpRuntime(launcher, AgyAcpPolicy.SYSTEM_BINARY, bindings, AgyOneShot.HOST, Map.of());
        AgyOneShot.use(runtime, bindings);

        String reply = AgyOneShot.complete("", "", text("stream"), 10_000);
        check(reply.contains("Hello") && reply.contains("Done.") && !reply.contains("FOREIGN"), "one complete answer of this session only: " + reply);
        check(AgyOneShot.complete("gemini-3.8-flash", "", text("plain"), 10_000).equals("echo:plain"), "a second call reuses the agent");
        check(agents.size() == 1, "one agent process serves both calls");

        // Tools are never granted: a permission request is declined and the turn still answers.
        String afterPermission = AgyOneShot.complete("", "", text("permission"), 10_000);
        check(afterPermission.contains("after permission"), "the turn ends after the refusal");
        JSONObject outcome = agents.get(0).permissionOutcomes.get(0);
        check(!"allow-1".equals(outcome.optString("optionId")), "the tool was not allowed: " + outcome);

        // The caller's deadline bounds the call; the turn is cancelled.
        long started = System.nanoTime();
        try { AgyOneShot.complete("", "", text("wait"), 300); throw new AssertionError("no deadline"); }
        catch (SocketTimeoutException expected) { check(System.nanoTime() - started < 5_000_000_000L, "the deadline is the caller's"); }

        // An empty answer is a failure, never an empty result.
        try { AgyOneShot.complete("", "", text("silent-exit"), 5_000); throw new AssertionError("empty answer"); }
        catch (IOException expected) { check(true, "an agent that exits answers with an error"); }

        check(bindings.acpSession("system-ai-anything") == null, "no binding is kept");
        runtime.close();
        System.out.println("AgyOneShotTest: " + checks + " checks passed");
    }
}
