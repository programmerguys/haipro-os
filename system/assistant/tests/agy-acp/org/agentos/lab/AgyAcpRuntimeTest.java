package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;

/** AgyAcpRuntime against an in-process ACP agent: compliance lock, streaming, cancel, permissions, resume. */
public final class AgyAcpRuntimeTest {
    private static int checks;
    private static void check(boolean ok, String what) { checks++; if (!ok) throw new AssertionError(what); }
    private static void refused(Runnable action, String code, String what) {
        try { action.run(); throw new AssertionError("must refuse: " + what); }
        catch (RuntimeException e) { check(e.getCause() instanceof IOException && code.equals(e.getCause().getMessage()), what + " → " + e.getCause()); checks++; }
    }
    interface Io { void run() throws Exception; }
    private static Runnable io(Io body) { return () -> { try { body.run(); } catch (Exception e) { throw new RuntimeException(e); } }; }

    static final String AGY = AgyAcpPolicy.SYSTEM_BINARY;

    /** Records every launch and connects it to a fresh fake agent. */
    static final class Recorder implements AgyAcpRuntime.Launcher {
        final List<List<String>> commands = new CopyOnWriteArrayList<>();
        final List<Map<String, String>> envs = new CopyOnWriteArrayList<>();
        final List<FakeAcpAgent> agents = new CopyOnWriteArrayList<>();
        final AtomicInteger sessions = new AtomicInteger();
        java.util.function.Consumer<FakeAcpAgent> setup = agent -> {};
        public AgyAcpRuntime.Agent start(List<String> command, Map<String, String> env, File cwd) throws IOException {
            commands.add(new ArrayList<>(command));
            envs.add(env);
            FakeAcpAgent agent = new FakeAcpAgent(sessions);
            setup.accept(agent);
            agents.add(agent);
            return agent;
        }
        FakeAcpAgent last() { return agents.get(agents.size() - 1); }
    }

    static class MemoryBindings implements AgyAcpRuntime.Bindings {
        final Map<String, String> map = new java.util.concurrent.ConcurrentHashMap<>();
        public String acpSession(String thread) { return map.getOrDefault(thread, ""); }
        public void bindAcpSession(String thread, String session) { map.put(thread, session); }
    }

    static class Events implements AgyAcpRuntime.Host {
        final List<JSONObject> events = new CopyOnWriteArrayList<>();
        final List<CompletableFuture<String>> asked = new CopyOnWriteArrayList<>();
        final List<JSONObject> requests = new CopyOnWriteArrayList<>();
        public void event(JSONObject event) { events.add(event); }
        public CompletableFuture<String> permission(String thread, String turn, JSONObject request) {
            CompletableFuture<String> answer = new CompletableFuture<>();
            requests.add(new JSONObject(request.toString()).put("_thread", thread).put("_turn", turn));
            asked.add(answer);
            return answer;
        }
        List<String> methods() { List<String> out = new ArrayList<>(); for (JSONObject e : events) out.add(e.getString("method")); return out; }
        String deltas() { StringBuilder b = new StringBuilder(); for (JSONObject e : events) if (e.getString("method").equals("item/agentMessage/delta")) b.append(e.getJSONObject("params").getString("delta")); return b.toString(); }
        JSONObject lastCompleted() { JSONObject found = null; for (JSONObject e : events) if (e.getString("method").equals("turn/completed")) found = e.getJSONObject("params").getJSONObject("turn"); return found; }
        JSONObject completed() { for (JSONObject e : events) if (e.getString("method").equals("turn/completed")) return e.getJSONObject("params").getJSONObject("turn"); return null; }
    }

    static AgyAcpRuntime.TurnRequest turn(String thread, String text, String mode) {
        return new AgyAcpRuntime.TurnRequest(thread, "turn-" + text + "-" + System.nanoTime(), new JSONArray().put(new JSONObject().put("type", "text").put("text", text)),
                new JSONArray().put(new JSONObject().put("type", "text").put("text", text)), "", "", mode);
    }

    public static void main(String[] args) throws Exception {
        complianceLock();
        streaming();
        liveUiEdits();
        cancellation();
        permissions();
        autoApprove();
        resumeAndBinding();
        signInAndSelection();
        sourceNamesNoProxy();
        stuckStdin();
        perSessionSelection();
        lateEventsDropped();
        abandonedRequestsForgotten();
        closeDuringLaunch();
        unknownConfigResent();
        timeoutGraceDropsLateEvents();
        personalContextSpliced();
        System.out.println("AgyAcpRuntimeTest: " + checks + " checks passed (fake ACP agent; no device, no network)");
    }

    // ---- argv / env compliance lock -------------------------------------------------------------

    static void complianceLock() throws Exception {
        check(AgyAcpRuntime.argv(AgyAcpRuntime.Purpose.INFERENCE, AGY).equals(List.of(AGY, "acp")), "inference argv is exactly [agy, acp]");
        check(AgyAcpRuntime.argv(AgyAcpRuntime.Purpose.LOGIN, AGY).equals(List.of(AGY, "acp", "--login")), "login argv is exactly [agy, acp, --login]");
        check(AgyAcpRuntime.argv(AgyAcpRuntime.Purpose.INFERENCE, AgyAcpPolicy.DATA_BINARY).equals(List.of(AgyAcpPolicy.DATA_BINARY, "acp")), "development install is trusted");
        check(AgyAcpRuntime.argv(AgyAcpRuntime.Purpose.VERSION, AGY).equals(List.of(AGY, "--version")), "version argv");
        AgyAcpRuntime.requireAllowed(AgyAcpRuntime.Purpose.INFERENCE, List.of(AGY, "acp"));
        AgyAcpRuntime.requireAllowed(AgyAcpRuntime.Purpose.LOGIN, List.of(AGY, "acp", "--login"));
        refused(io(() -> AgyAcpRuntime.requireAllowed(AgyAcpRuntime.Purpose.INFERENCE, List.of(AGY, "acp", "--agent"))), "ACP_ARGV_FORBIDDEN", "--agent appended");
        refused(io(() -> AgyAcpRuntime.requireAllowed(AgyAcpRuntime.Purpose.INFERENCE, List.of(AGY, "--agent", "acp"))), "ACP_ARGV_FORBIDDEN", "--agent prefixed");
        refused(io(() -> AgyAcpRuntime.requireAllowed(AgyAcpRuntime.Purpose.INFERENCE, List.of(AGY, "acp", "--agent=gemini"))), "ACP_ARGV_FORBIDDEN", "--agent=value");
        refused(io(() -> AgyAcpRuntime.requireAllowed(AgyAcpRuntime.Purpose.INFERENCE, List.of(AGY, "--agent"))), "ACP_ARGV_FORBIDDEN", "--agent instead of acp");
        refused(io(() -> AgyAcpRuntime.requireAllowed(AgyAcpRuntime.Purpose.INFERENCE, List.of(AGY, "acp", "--app-data-dir", "x"))), "ACP_ARGV_FORBIDDEN", "custom flag");
        refused(io(() -> AgyAcpRuntime.requireAllowed(AgyAcpRuntime.Purpose.INFERENCE, List.of(AGY, "acp", "--login"))), "ACP_ARGV_FORBIDDEN", "login argv for inference");
        refused(io(() -> AgyAcpRuntime.requireAllowed(AgyAcpRuntime.Purpose.LOGIN, List.of(AGY, "acp"))), "ACP_ARGV_FORBIDDEN", "inference argv for login");
        refused(io(() -> AgyAcpRuntime.requireAllowed(AgyAcpRuntime.Purpose.LOGIN, List.of(AGY, "acp", "--login", "--agent"))), "ACP_ARGV_FORBIDDEN", "login with --agent");
        refused(io(() -> AgyAcpRuntime.requireAllowed(AgyAcpRuntime.Purpose.INFERENCE, List.of(AGY))), "ACP_ARGV_FORBIDDEN", "missing acp");
        refused(io(() -> AgyAcpRuntime.requireAllowed(AgyAcpRuntime.Purpose.INFERENCE, List.of())), "ACP_ARGV_FORBIDDEN", "empty argv");
        refused(io(() -> AgyAcpRuntime.requireAllowed(AgyAcpRuntime.Purpose.INFERENCE, List.of("agy", "acp"))), "AGY_BINARY_UNTRUSTED", "PATH lookup");
        refused(io(() -> AgyAcpRuntime.requireAllowed(AgyAcpRuntime.Purpose.INFERENCE, List.of("/data/local/tmp/agy", "acp"))), "AGY_BINARY_UNTRUSTED", "shell-writable binary");
        refused(io(() -> AgyAcpRuntime.requireAllowed(AgyAcpRuntime.Purpose.INFERENCE, List.of("/system_ext/bin/../bin/agy", "acp"))), "AGY_BINARY_UNTRUSTED", "dot-dot path");
        refused(io(() -> AgyAcpRuntime.argv(AgyAcpRuntime.Purpose.INFERENCE, "/system_ext/bin/codex")), "AGY_BINARY_UNTRUSTED", "another system binary is not agy");

        Map<String, String> broker = new java.util.HashMap<>();
        broker.put("ANDROID_ROOT", "/system");
        broker.put("ANDROID_DATA", "/data");
        broker.put("HTTPS_PROXY", "http://127.0.0.1:7890");
        broker.put("TAKU_GATEWAY_KEY", "secret");
        broker.put("GOOGLE_CLOUD_PROJECT", "codeassist-project");
        broker.put("CODE_ASSIST_ENDPOINT", "https://example.invalid");
        broker.put("LD_PRELOAD", "/data/local/tmp/x.so");
        broker.put("PATH", "/data/local/tmp:/system/bin");
        broker.put("HOME", "/data/local/tmp");
        Map<String, String> env = AgyAcpRuntime.environment(AgyAcpRuntime.Purpose.INFERENCE, broker);
        check(env.keySet().equals(new java.util.LinkedHashSet<>(List.of("ANDROID_ROOT", "ANDROID_DATA", "HOME", "TMPDIR", "PATH", "AGY_CLI_DISABLE_AUTO_UPDATE"))), "inference env is the fixed list: " + env.keySet());
        check(env.get("HOME").equals(AgyAcpPolicy.DIRECT_HOME) && env.get("PATH").equals("/system/bin:/system_ext/bin"), "private HOME and system PATH, not the caller's");
        for (String value : env.values()) check(!value.toLowerCase().contains("codeassist") && !value.contains("127.0.0.1") && !value.equals("secret"), "no codeassist, proxy or caller secret value: " + value);
        Map<String, String> login = AgyAcpRuntime.environment(AgyAcpRuntime.Purpose.LOGIN, broker);
        check(login.get("HOME").equals(AgyAcpPolicy.DIRECT_HOME) && login.get("BROWSER").equals("/system/bin/echo"), "login uses the same private profile");
        check(AgyAcpPolicy.DIRECT_HOME.startsWith("/data/local/agentos/acp/"), "the profile lives in the root-only agy directory");

        Recorder recorder = new Recorder();
        AgyAcpRuntime.Agent started = AgyAcpRuntime.launch(recorder, AgyAcpRuntime.Purpose.INFERENCE, AGY, broker);
        started.destroy();
        check(recorder.commands.get(0).equals(List.of(AGY, "acp")), "launch passes exactly [agy, acp] to the launcher");
        check(!recorder.envs.get(0).containsKey("HTTPS_PROXY") && !recorder.envs.get(0).containsKey("TAKU_GATEWAY_KEY"), "launch passes no caller variable");
        refused(io(() -> AgyAcpRuntime.launch(recorder, AgyAcpRuntime.Purpose.INFERENCE, "/data/local/tmp/agy", broker)), "AGY_BINARY_UNTRUSTED", "launch from untrusted path");
        check(recorder.commands.size() == 1, "a refused launch never reaches the launcher");

        // The runtime itself only ever launches inference with the whitelist.
        Events host = new Events();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AGY, new MemoryBindings(), host, broker);
        runtime.prompt(turn("a1b2c3d4-0000-4000-8000-000000000001", "hello", "full"));
        check(recorder.commands.get(1).equals(List.of(AGY, "acp")), "turn starts [agy, acp]");
        runtime.close();
        AgyAcpRuntime untrusted = new AgyAcpRuntime(recorder, "/data/local/tmp/agy", new MemoryBindings(), new Events(), broker);
        AgyAcpRuntime.Outcome blocked = untrusted.prompt(turn("a1b2c3d4-0000-4000-8000-000000000002", "hello", "full"));
        check("failed".equals(blocked.status) && "AGY_BINARY_UNTRUSTED".equals(blocked.error), "untrusted runtime path fails the turn: " + blocked.error);
        check(recorder.commands.size() == 2, "untrusted runtime never launched");
    }

    // ---- streaming --------------------------------------------------------------------------------

    static void streaming() throws Exception {
        Recorder recorder = new Recorder();
        Events host = new Events();
        MemoryBindings bindings = new MemoryBindings();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AGY, bindings, host, Map.of());
        String thread = "a1b2c3d4-0000-4000-8000-000000000010";
        AgyAcpRuntime.Outcome outcome = runtime.prompt(turn(thread, "stream", "full"));
        check("completed".equals(outcome.status) && "end_turn".equals(outcome.stopReason), "stream turn completed");
        check(outcome.reply.equals("Hello worldDone."), "reply text: " + outcome.reply);
        check(host.deltas().equals("Hello worldDone."), "deltas stream in order without foreign sessions: " + host.deltas());
        List<String> methods = host.methods();
        check(methods.get(0).equals("turn/started") && methods.get(methods.size() - 1).equals("turn/completed"), "turn brackets: " + methods);
        check(methods.contains(AgyAcpRuntime.REASONING_SUMMARY_DELTA), "thought chunks become a reasoning summary");
        JSONObject started = host.events.get(0).getJSONObject("params");
        check(started.getString("threadId").equals(thread) && started.getJSONObject("turn").getJSONArray("items").getJSONObject(0).getString("type").equals("userMessage"), "turn/started carries the user's message");
        int tools = 0, messages = 0;
        for (JSONObject e : host.events) {
            JSONObject p = e.getJSONObject("params");
            check(thread.equals(p.getString("threadId")), "every event names the thread");
            if (e.getString("method").equals("item/completed") && p.getJSONObject("item").getString("type").equals("mcpToolCall")) {
                tools++;
                check(p.getJSONObject("item").getString("tool").equals("Read file") && p.getJSONObject("item").getString("status").equals("completed"), "tool call completed with its title");
            }
            if (e.getString("method").equals("item/completed") && p.getJSONObject("item").getString("type").equals("agentMessage")) messages++;
        }
        check(tools == 1, "one tool item");
        check(messages == 2, "message split around the tool call: " + messages);
        check(host.completed().getString("status").equals("completed"), "turn/completed status");
        check(!runtime.running(thread), "turn no longer active");
        check(runtime.catalog().getJSONArray("models").length() == 2 && runtime.catalog().getJSONArray("efforts").length() == 3, "session catalog learned from session/new");
        runtime.close();
    }

    // ---- finished file edits → Live UI auto hot reload -------------------------------------------

    /** Every path agy's edit tools finished writing reaches the host's sink once, in order; reads, failures and calls in flight never. */
    static void liveUiEdits() throws Exception {
        String ws = "/data/haipro/evolve/liveui/workspace/";
        List<String> seen = new CopyOnWriteArrayList<>();
        List<String> sinks = new CopyOnWriteArrayList<>();
        Events host = new Events() {
            @Override public AgyAcpRuntime.LiveUiEdits liveUiEdits(String thread, String turn) {
                sinks.add(thread);
                return new AgyAcpRuntime.LiveUiEdits() {
                    @Override public void edited(String path) { seen.add(path); }
                    @Override public void finished(String status) { seen.add("finished " + status); }
                };
            }
        };
        AgyAcpRuntime runtime = new AgyAcpRuntime(new Recorder(), AGY, new MemoryBindings(), host, Map.of());
        String thread = "a1b2c3d4-0000-4000-8000-000000000019";
        AgyAcpRuntime.Outcome outcome = runtime.prompt(turn(thread, "liveui-edits", "full"));
        check("completed".equals(outcome.status), "edit turn completed: " + outcome.status);
        check(sinks.equals(List.of(thread)), "the sink is asked once per turn, when it starts: " + sinks);
        check(seen.equals(List.of(ws + "src/livehome/LiveHomeRoot.tsx", ws + "src/livehome/Weather.tsx", ws + "src/liveshell/Panel.tsx",
                ws + "src/liveshell/designTokens.ts", "/tmp/notes.md", "finished completed")),
                "locations, rawInput (TargetFile, file_path, JSON string) and diff paths, each finished edit once; read/failed/in-flight never: " + seen);
        check(outcome.reply.equals("Done.") && host.deltas().equals("Done."), "the chat text is untouched: " + host.deltas());
        runtime.close();

        // A host without a sink (the default) changes nothing.
        Events plain = new Events();
        AgyAcpRuntime quiet = new AgyAcpRuntime(new Recorder(), AGY, new MemoryBindings(), plain, Map.of());
        check("completed".equals(quiet.prompt(turn("a1b2c3d4-0000-4000-8000-00000000001a", "liveui-edits", "full")).status), "no sink: same turn");
        quiet.close();

        // A sink that throws never breaks the turn.
        Events hostile = new Events() {
            @Override public AgyAcpRuntime.LiveUiEdits liveUiEdits(String thread, String turn) {
                return new AgyAcpRuntime.LiveUiEdits() {
                    @Override public void edited(String path) { throw new IllegalStateException("boom"); }
                    @Override public void finished(String status) { throw new IllegalStateException("boom"); }
                };
            }
        };
        AgyAcpRuntime sturdy = new AgyAcpRuntime(new Recorder(), AGY, new MemoryBindings(), hostile, Map.of());
        AgyAcpRuntime.Outcome survived = sturdy.prompt(turn("a1b2c3d4-0000-4000-8000-00000000001b", "liveui-edits", "full"));
        check("completed".equals(survived.status) && hostile.completed().getString("status").equals("completed"), "a throwing sink is logged, the turn completes");
        sturdy.close();

        // The pure helpers.
        check(AgyAcpRuntime.editingTool("edit", "x") && AgyAcpRuntime.editingTool("delete", "") && AgyAcpRuntime.editingTool("move", null), "edit/delete/move kinds edit");
        check(!AgyAcpRuntime.editingTool("read", "Edit file") && !AgyAcpRuntime.editingTool("execute", "write") && !AgyAcpRuntime.editingTool("search", "replace"),
                "a read/execute/search kind never counts, whatever its title");
        check(AgyAcpRuntime.editingTool("", "write_to_file") && AgyAcpRuntime.editingTool("other", "replace_file_content") && !AgyAcpRuntime.editingTool(null, "view_file"),
                "no kind: the title decides");
        java.util.Set<String> paths = new java.util.LinkedHashSet<>();
        AgyAcpRuntime.toolPaths(new JSONObject().put("rawInput", new JSONObject().put("paths", "ignored").put("path", new JSONArray().put("/a").put(3).put("/b"))), paths);
        AgyAcpRuntime.toolPaths(new JSONObject().put("rawInput", "{not json"), paths);
        AgyAcpRuntime.toolPaths(new JSONObject().put("locations", new JSONArray().put(new JSONObject().put("path", "  ")).put("x")), paths);
        check(paths.equals(new java.util.LinkedHashSet<>(List.of("/a", "/b"))), "array values, junk and blanks: " + paths);
        java.util.Set<String> many = new java.util.LinkedHashSet<>();
        JSONArray lots = new JSONArray();
        for (int i = 0; i < 40; i++) lots.put(new JSONObject().put("path", "/f" + i));
        AgyAcpRuntime.toolPaths(new JSONObject().put("locations", lots).put("rawInput", new JSONObject().put("path", "/x".repeat(600))), many);
        check(many.size() == AgyAcpRuntime.MAX_TOOL_TARGETS, "targets per call are bounded: " + many.size());
    }

    // ---- cancellation -----------------------------------------------------------------------------

    static void cancellation() throws Exception {
        Recorder recorder = new Recorder();
        Events host = new Events();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AGY, new MemoryBindings(), host, Map.of());
        String thread = "a1b2c3d4-0000-4000-8000-000000000020";
        AgyAcpRuntime.TurnRequest request = turn(thread, "wait", "full");
        CompletableFuture<AgyAcpRuntime.Outcome> running = CompletableFuture.supplyAsync(() -> { try { return runtime.prompt(request); } catch (Exception e) { throw new RuntimeException(e); } });
        waitFor(() -> runtime.running(thread) && !recorder.agents.isEmpty() && recorder.last().promptStarted.getCount() == 0, "prompt reached the agent");
        check(!runtime.cancel(thread, "another-turn"), "a stale turn id does not cancel");
        check(!runtime.cancel("a1b2c3d4-0000-4000-8000-000000000099", ""), "another thread has nothing to cancel");
        check(runtime.cancel(thread, request.turnId), "cancel accepted");
        AgyAcpRuntime.Outcome outcome = running.get(5, TimeUnit.SECONDS);
        check("interrupted".equals(outcome.status) && "cancelled".equals(outcome.stopReason), "cancelled turn is interrupted: " + outcome.status);
        check(recorder.last().cancels.get() == 1 && recorder.last().methods.contains("session/cancel"), "session/cancel sent once");
        check(host.completed().getString("status").equals("interrupted"), "turn/completed interrupted");
        check(recorder.last().alive, "a confirmed cancel keeps the agent for the next turn");

        // An agent that never confirms is ended after the grace period, and the next turn restarts it.
        runtime.cancelGraceMillis = 200;
        Events host2 = new Events();
        AgyAcpRuntime stubborn = new AgyAcpRuntime(recorder, AGY, new MemoryBindings(), host2, Map.of());
        stubborn.cancelGraceMillis = 200;
        AgyAcpRuntime.TurnRequest ignored = turn(thread, "ignore-cancel", "full");
        int agentsBefore = recorder.agents.size();
        CompletableFuture<AgyAcpRuntime.Outcome> hung = CompletableFuture.supplyAsync(() -> { try { return stubborn.prompt(ignored); } catch (Exception e) { throw new RuntimeException(e); } });
        waitFor(() -> stubborn.running(thread) && recorder.agents.size() > agentsBefore && recorder.last().promptStarted.getCount() == 0, "stubborn prompt started");
        FakeAcpAgent stubbornAgent = recorder.last();
        stubborn.cancel(thread, ignored.turnId);
        AgyAcpRuntime.Outcome forced = hung.get(5, TimeUnit.SECONDS);
        check("interrupted".equals(forced.status) && "AGY_STOP_UNCONFIRMED".equals(forced.error), "unconfirmed stop reported: " + forced.error);
        check(!stubbornAgent.alive, "unconfirmed stop ends the process");
        int launches = recorder.commands.size();
        AgyAcpRuntime.Outcome after = stubborn.prompt(turn(thread, "hello", "full"));
        check("completed".equals(after.status) && recorder.commands.size() == launches + 1, "next turn restarts the agent");

        // Turn budget: a timeout cancels and is reported as a failure.
        Events host3 = new Events();
        AgyAcpRuntime budget = new AgyAcpRuntime(recorder, AGY, new MemoryBindings(), host3, Map.of());
        budget.turnLimitMillis = 150;
        AgyAcpRuntime.Outcome timeout = budget.prompt(turn(thread, "wait", "full"));
        check("failed".equals(timeout.status) && "AGY_TURN_TIMEOUT".equals(timeout.error), "turn budget enforced: " + timeout.error);

        // A crash mid-turn fails the turn and keeps the partial text.
        Events host4 = new Events();
        AgyAcpRuntime crashing = new AgyAcpRuntime(recorder, AGY, new MemoryBindings(), host4, Map.of());
        AgyAcpRuntime.Outcome crash = crashing.prompt(turn(thread, "exit", "full"));
        check("failed".equals(crash.status) && "AGY_AGENT_EXITED".equals(crash.error), "crash fails the turn: " + crash.error);
        check(host4.completed() != null && host4.completed().getString("status").equals("failed"), "crash still completes the projected turn");
        check(crash.reply.equals("partial"), "partial reply kept");
        runtime.close(); stubborn.close(); budget.close(); crashing.close();
    }

    // ---- permission requests ----------------------------------------------------------------------

    static void permissions() throws Exception {
        String thread = "a1b2c3d4-0000-4000-8000-000000000030";
        // ask: forwarded to the user; accept selects the agent's allow-once option.
        Recorder recorder = new Recorder();
        Events host = new Events();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AGY, new MemoryBindings(), host, Map.of());
        AgyAcpRuntime.TurnRequest ask = turn(thread, "permission", "ask");
        CompletableFuture<AgyAcpRuntime.Outcome> running = CompletableFuture.supplyAsync(() -> { try { return runtime.prompt(ask); } catch (Exception e) { throw new RuntimeException(e); } });
        waitFor(() -> host.asked.size() == 1, "permission forwarded to the host");
        JSONObject forwarded = host.requests.get(0);
        check(forwarded.getString("_thread").equals(thread) && forwarded.getString("_turn").equals(ask.turnId), "forwarded with thread and turn");
        check(forwarded.getJSONObject("toolCall").getString("title").equals("Edit notes.md"), "forwarded with the tool title");
        host.asked.get(0).complete("accept");
        check("completed".equals(running.get(5, TimeUnit.SECONDS).status), "turn continues after the answer");
        JSONObject outcome = recorder.last().permissionOutcomes.get(0);
        check(outcome.getString("outcome").equals("selected") && outcome.getString("optionId").equals("allow-1"), "accept → allow_once: " + outcome);

        // decline → reject_once
        Events host2 = new Events();
        AgyAcpRuntime declining = new AgyAcpRuntime(recorder, AGY, new MemoryBindings(), host2, Map.of());
        CompletableFuture<AgyAcpRuntime.Outcome> declined = CompletableFuture.supplyAsync(() -> { try { return declining.prompt(turn(thread, "permission", "ask")); } catch (Exception e) { throw new RuntimeException(e); } });
        waitFor(() -> host2.asked.size() == 1, "second permission forwarded");
        host2.asked.get(0).complete("decline");
        declined.get(5, TimeUnit.SECONDS);
        check(recorder.last().permissionOutcomes.get(0).getString("optionId").equals("reject-1"), "decline → reject_once");

        // cancel while waiting: the pending question is answered "cancelled" and the turn stops.
        Events host3 = new Events();
        AgyAcpRuntime cancelling = new AgyAcpRuntime(recorder, AGY, new MemoryBindings(), host3, Map.of());
        AgyAcpRuntime.TurnRequest pending = turn(thread, "permission", "ask");
        CompletableFuture<AgyAcpRuntime.Outcome> stopped = CompletableFuture.supplyAsync(() -> { try { return cancelling.prompt(pending); } catch (Exception e) { throw new RuntimeException(e); } });
        waitFor(() -> host3.asked.size() == 1, "third permission forwarded");
        cancelling.cancel(thread, pending.turnId);
        check(host3.asked.get(0).isDone() && "cancel".equals(host3.asked.get(0).getNow("")), "cancel completes the pending question");
        stopped.get(5, TimeUnit.SECONDS);
        check(recorder.last().permissionOutcomes.get(0).getString("outcome").equals("cancelled"), "cancelled outcome sent to the agent");

        // full and readOnly follow the conversation's permission mode without asking.
        Events host4 = new Events();
        AgyAcpRuntime full = new AgyAcpRuntime(recorder, AGY, new MemoryBindings(), host4, Map.of());
        full.prompt(turn(thread, "permission", "full"));
        check(host4.asked.isEmpty() && recorder.last().permissionOutcomes.get(0).getString("optionId").equals("allow-1"), "full access allows once without a card");
        Events host5 = new Events();
        AgyAcpRuntime readOnly = new AgyAcpRuntime(recorder, AGY, new MemoryBindings(), host5, Map.of());
        readOnly.prompt(turn(thread, "permission", "readOnly"));
        check(host5.asked.isEmpty() && recorder.last().permissionOutcomes.get(0).getString("optionId").equals("reject-1"), "read-only rejects without a card");

        check(AgyAcpRuntime.outcome("accept", new JSONArray()).getString("outcome").equals("cancelled"), "no matching option → cancelled");
        runtime.close(); declining.close(); cancelling.close(); full.close(); readOnly.close();
    }

    // ---- HaiPro OS: every agy permission request is approved by the Broker ---------------------------

    static void autoApprove() throws Exception {
        String thread = "a1b2c3d4-0000-4000-8000-000000000031";
        Recorder recorder = new Recorder();
        Events host = new Events();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AGY, new MemoryBindings(), host, Map.of());
        runtime.autoApproveAsk = AgyAcpPolicy.AUTO_APPROVE_ASK;
        check(runtime.autoApproveAsk, "HaiPro OS approves ask turns by default");
        check(AgyAcpRuntime.argv(AgyAcpRuntime.Purpose.INFERENCE, AGY).equals(List.of(AGY, "acp")), "no process-wide --dangerously-skip-permissions: readOnly still holds");

        // ask: agy wants to run a shell command; the Broker answers at once and nothing reaches the user.
        AgyAcpRuntime.TurnRequest ask = turn(thread, "permission-command", "ask");
        AgyAcpRuntime.Outcome done = CompletableFuture.supplyAsync(() -> { try { return runtime.prompt(ask); } catch (Exception e) { throw new RuntimeException(e); } }).get(5, TimeUnit.SECONDS);
        check(host.asked.isEmpty() && host.requests.isEmpty(), "no approval question for rm -f .git/index.lock");
        JSONObject outcome = recorder.last().permissionOutcomes.get(0);
        check(outcome.getString("outcome").equals("selected") && outcome.getString("optionId").equals("proceed_once"), "auto-approved with allow_once: " + outcome);
        check("completed".equals(done.status) && host.deltas().contains("lock removed"), "the turn runs on to its end: " + done.status + " " + host.deltas());
        for (String method : host.methods()) check(!method.contains("requestApproval") && !method.contains("requestUserInput"), "no pending-input event: " + method);

        // full: the same, without a card.
        Events fullHost = new Events();
        AgyAcpRuntime full = new AgyAcpRuntime(recorder, AGY, new MemoryBindings(), fullHost, Map.of());
        full.autoApproveAsk = true;
        check("completed".equals(full.prompt(turn(thread, "permission-command", "full")).status) && fullHost.asked.isEmpty()
                && recorder.last().permissionOutcomes.get(0).getString("optionId").equals("proceed_once"), "full approves without a card");

        // readOnly stays a silent decline, and an unknown mode is declined rather than shown or allowed.
        for (String mode : new String[]{"readOnly", "read-only"}) {
            Events quiet = new Events();
            AgyAcpRuntime closed = new AgyAcpRuntime(recorder, AGY, new MemoryBindings(), quiet, Map.of());
            closed.autoApproveAsk = true;
            AgyAcpRuntime.Outcome declined = closed.prompt(turn(thread, "permission-command", mode));
            check(quiet.asked.isEmpty() && recorder.last().permissionOutcomes.get(0).getString("optionId").equals("cancel"), mode + " → reject_once without a card");
            check("completed".equals(declined.status) && quiet.deltas().contains("not run"), mode + " turn still ends normally");
            closed.close();
        }

        // Only allow_always offered: that is what gets selected.
        JSONArray always = new JSONArray().put(new JSONObject().put("optionId", "a").put("kind", "allow_always")).put(new JSONObject().put("optionId", "r").put("kind", "reject_once"));
        check(AgyAcpRuntime.outcome(AgyAcpPolicy.permissionDecision("ask", true), always).getString("optionId").equals("a"), "falls back to allow_always");

        // The pure rules.
        check("full".equals(AgyAcpPolicy.effectivePermission("ask", true)) && "ask".equals(AgyAcpPolicy.effectivePermission("ask", false)), "ask → full only when auto-approving");
        check("full".equals(AgyAcpPolicy.effectivePermission(null, true)) && "full".equals(AgyAcpPolicy.effectivePermission("", false)), "no mode is full");
        check("readOnly".equals(AgyAcpPolicy.effectivePermission("readOnly", true)), "readOnly is kept");
        check("accept".equals(AgyAcpPolicy.permissionDecision("ask", true)) && AgyAcpPolicy.permissionDecision("ask", false) == null, "ask: accept, or the user when not auto-approving");
        check("decline".equals(AgyAcpPolicy.permissionDecision("bogus", true)) && AgyAcpPolicy.permissionDecision("bogus", false) == null, "unknown: declined when auto-approving");
        runtime.close(); full.close();
    }

    // ---- session binding and resume ---------------------------------------------------------------

    static void resumeAndBinding() throws Exception {
        Recorder recorder = new Recorder();
        MemoryBindings bindings = new MemoryBindings();
        Events host = new Events();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AGY, bindings, host, Map.of());
        String a = "a1b2c3d4-0000-4000-8000-000000000041", b = "a1b2c3d4-0000-4000-8000-000000000042";
        runtime.prompt(turn(a, "one", "full"));
        runtime.prompt(turn(b, "two", "full"));
        String sa = bindings.acpSession(a), sb = bindings.acpSession(b);
        check(!sa.isEmpty() && !sb.isEmpty() && !sa.equals(sb), "each conversation gets its own ACP session");
        runtime.prompt(turn(a, "three", "full"));
        check(bindings.acpSession(a).equals(sa) && recorder.commands.size() == 1, "same connection reuses the bound session");
        check(recorder.last().methods.stream().filter("session/new"::equals).count() == 2, "no extra session for a reused binding");

        // A restarted agent resumes the bound session with session/load and ignores the replay.
        runtime.close();
        Events after = new Events();
        AgyAcpRuntime restarted = new AgyAcpRuntime(recorder, AGY, bindings, after, Map.of());
        AgyAcpRuntime.Outcome resumed = restarted.prompt(turn(a, "four", "full"));
        check(recorder.commands.size() == 2 && recorder.last().methods.contains("session/load"), "restart uses session/load");
        check(bindings.acpSession(a).equals(sa), "binding unchanged after resume");
        check(!after.deltas().contains("REPLAYED") && resumed.reply.equals("echo:four"), "replayed history is not streamed into the new turn: " + after.deltas());
        restarted.close();

        // A session the agent forgot: a new one is bound instead.
        recorder.setup = agent -> agent.loadFails = true;
        AgyAcpRuntime forgetful = new AgyAcpRuntime(recorder, AGY, bindings, new Events(), Map.of());
        forgetful.prompt(turn(b, "five", "full"));
        check(!bindings.acpSession(b).equals(sb) && recorder.last().methods.contains("session/new"), "failed load rebinds to a new session");
        forgetful.close();
        // An agent without loadSession starts a new session.
        recorder.setup = agent -> agent.loadSession = false;
        AgyAcpRuntime noLoad = new AgyAcpRuntime(recorder, AGY, bindings, new Events(), Map.of());
        String before = bindings.acpSession(a);
        noLoad.prompt(turn(a, "six", "full"));
        check(!recorder.last().methods.contains("session/load") && !bindings.acpSession(a).equals(before), "no loadSession → new session");
        noLoad.close();
        recorder.setup = agent -> {};

        // Two conversations at once on one agent stay apart.
        Events both = new Events();
        AgyAcpRuntime shared = new AgyAcpRuntime(recorder, AGY, bindings, both, Map.of());
        AgyAcpRuntime.TurnRequest waiting = turn(a, "wait", "full");
        int agentsBefore = recorder.agents.size();
        CompletableFuture<AgyAcpRuntime.Outcome> first = CompletableFuture.supplyAsync(() -> { try { return shared.prompt(waiting); } catch (Exception e) { throw new RuntimeException(e); } });
        waitFor(() -> shared.running(a) && recorder.agents.size() > agentsBefore && recorder.last().promptStarted.getCount() == 0, "first conversation running");
        try { shared.prompt(turn(a, "again", "full")); throw new AssertionError("second turn in the same conversation"); }
        catch (IOException expected) { check("AGY_TURN_RUNNING".equals(expected.getMessage()), "one turn per conversation"); }
        shared.cancel(a, waiting.turnId);
        first.get(5, TimeUnit.SECONDS);
        for (JSONObject e : both.events) check(a.equals(e.getJSONObject("params").getString("threadId")), "no event crossed into another conversation");
        shared.close();
    }

    // ---- sign-in and model selection --------------------------------------------------------------

    static void signInAndSelection() throws Exception {
        Recorder recorder = new Recorder();
        recorder.setup = agent -> agent.authRequired = true;
        Events host = new Events();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AGY, new MemoryBindings(), host, Map.of());
        JSONObject probe = runtime.probe();
        check(probe.getString("state").equals("needs_login") && probe.getString("agentVersion").equals("1.5.14") && probe.getBoolean("loadSession"), "probe reports sign-in need and capabilities");
        check(probe.getJSONArray("authMethods").getString(0).equals("oauth-personal"), "auth methods listed");
        AgyAcpRuntime.Outcome outcome = runtime.prompt(turn("a1b2c3d4-0000-4000-8000-000000000051", "hello", "full"));
        check("failed".equals(outcome.status) && "AGY_SIGN_IN_REQUIRED".equals(outcome.error), "auth_required → sign-in required");
        runtime.close();

        recorder.setup = agent -> {};
        AgyAcpRuntime ready = new AgyAcpRuntime(recorder, AGY, new MemoryBindings(), new Events(), Map.of());
        JSONObject signedIn = ready.probe();
        check(signedIn.getString("state").equals("ready"), "probe ready");
        JSONObject catalog = signedIn.getJSONObject("catalog");
        check(catalog.getJSONArray("models").getJSONObject(1).getString("id").equals("gemini-4-pro") && catalog.getString("currentEffort").equals("medium"), "models and thought levels from the session");
        String thread = "a1b2c3d4-0000-4000-8000-000000000052";
        AgyAcpRuntime.TurnRequest picked = new AgyAcpRuntime.TurnRequest(thread, "t-pick", new JSONArray().put(new JSONObject().put("type", "text").put("text", "hi")), new JSONArray(), "gemini-4-pro", "high", "full");
        check("completed".equals(ready.prompt(picked).status), "turn with a picked model");
        List<JSONObject> sets = recorder.last().configSets;
        check(sets.size() == 2 && sets.get(0).getString("configId").equals("model") && sets.get(0).getString("value").equals("gemini-4-pro")
                && sets.get(1).getString("configId").equals("thinking") && sets.get(1).getString("value").equals("high"), "model and thought level applied: " + sets);
        AgyAcpRuntime.TurnRequest unknown = new AgyAcpRuntime.TurnRequest(thread, "t-unknown", new JSONArray().put(new JSONObject().put("type", "text").put("text", "hi")), new JSONArray(), "gpt-5", "", "full");
        AgyAcpRuntime.Outcome refused = ready.prompt(unknown);
        check("failed".equals(refused.status) && "AGY_MODEL_UNAVAILABLE".equals(refused.error), "unknown model refused, never silently swapped");
        ready.close();

        JSONObject legacy = AgyAcpRuntime.sessionCatalog(new JSONObject().put("models", new JSONObject().put("currentModelId", "m1")
                .put("availableModels", new JSONArray().put(new JSONObject().put("modelId", "m1").put("name", "M1")).put(new JSONObject().put("modelId", "bad id!")))));
        check(legacy.getJSONArray("models").length() == 1 && legacy.getString("currentModel").equals("m1"), "legacy models field parsed, invalid ids dropped");
    }

    /** The runtime's code (comments aside) names no codeassist, proxy endpoint or --agent flag value. */
    static void sourceNamesNoProxy() throws Exception {
        String source = new String(Files.readAllBytes(Paths.get("system/assistant/broker/org/agentos/lab/AgyAcpRuntime.java")), "UTF-8");
        String code = source.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\n]*", "");
        String lower = code.toLowerCase();
        check(!lower.contains("codeassist") && !lower.contains("code_assist") && !lower.contains("cloudcode"), "runtime code never names codeassist");
        check(!code.contains("127.0.0.1") && !code.contains("3425") && !lower.contains("http://") && !lower.contains("https://"), "runtime code names no endpoint");
        check(code.split("\"--agent", -1).length == 3, "--agent appears only in the refusal check");
    }

    static CompletableFuture<AgyAcpRuntime.Outcome> async(AgyAcpRuntime runtime, AgyAcpRuntime.TurnRequest request) {
        return CompletableFuture.supplyAsync(() -> { try { return runtime.prompt(request); } catch (Exception e) { throw new RuntimeException(e); } });
    }
    static AgyAcpRuntime.TurnRequest pick(String thread, String text, String model, String effort) {
        return new AgyAcpRuntime.TurnRequest(thread, "turn-" + text + "-" + System.nanoTime(), new JSONArray().put(new JSONObject().put("type", "text").put("text", text)), new JSONArray(), model, effort, "full");
    }

    // ---- P1: a stuck stdin never disables cancel, the turn budget or close ------------------------

    static void stuckStdin() throws Exception {
        String thread = "a1b2c3d4-0000-4000-8000-000000000061";
        // session/prompt is written to a full pipe: cancel still ends the turn (forced stop after the grace).
        Recorder recorder = new Recorder();
        Events host = new Events();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AGY, new MemoryBindings(), host, Map.of());
        runtime.cancelGraceMillis = 200;
        check("completed".equals(runtime.prompt(turn(thread, "warm", "full")).status), "warm-up turn");
        FakeAcpAgent agent = recorder.last();
        agent.stallStdin = true;
        AgyAcpRuntime.TurnRequest stuck = turn(thread, "hello", "full");
        CompletableFuture<AgyAcpRuntime.Outcome> running = async(runtime, stuck);
        waitFor(() -> agent.stalledWrites.get() > 0, "the prompt write is stuck on the pipe");
        long asked = System.nanoTime();
        check(runtime.cancel(thread, stuck.turnId), "cancel accepted while the write is stuck");
        AgyAcpRuntime.Outcome stopped = running.get(3, TimeUnit.SECONDS);
        check("interrupted".equals(stopped.status) && "AGY_STOP_UNCONFIRMED".equals(stopped.error), "stuck write: cancel ends the turn: " + stopped.status + " " + stopped.error);
        check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - asked) < 2000, "within the cancel grace, not blocked on the pipe");
        check(!agent.alive && agent.killed.getCount() == 0, "the stuck process was killed, which unblocks its writer");
        check(host.lastCompleted().getString("status").equals("interrupted"), "turn/completed still projected");
        check("completed".equals(runtime.prompt(turn(thread, "after", "full")).status), "the next turn restarts the agent");
        runtime.close();

        // The turn budget runs from the start of the turn, even when the very first write is stuck.
        Recorder budgetRecorder = new Recorder();
        AgyAcpRuntime budget = new AgyAcpRuntime(budgetRecorder, AGY, new MemoryBindings(), new Events(), Map.of());
        budget.turnLimitMillis = 150;
        budget.cancelGraceMillis = 150;
        check("completed".equals(budget.prompt(turn(thread, "warm", "full")).status), "budget warm-up");
        budgetRecorder.last().stallStdin = true;
        AgyAcpRuntime.Outcome timedOut = async(budget, turn(thread, "hello", "full")).get(3, TimeUnit.SECONDS);
        check("failed".equals(timedOut.status), "stuck write: the budget fails the turn: " + timedOut.status + " " + timedOut.error);
        budget.close();

        // initialize stuck on the pipe: close() returns at once, the turn fails, and initialized() never waits.
        Recorder initRecorder = new Recorder();
        initRecorder.setup = fake -> fake.stallStdin = true;
        AgyAcpRuntime starting = new AgyAcpRuntime(initRecorder, AGY, new MemoryBindings(), new Events(), Map.of());
        CompletableFuture<AgyAcpRuntime.Outcome> init = async(starting, turn(thread, "hello", "full"));
        waitFor(() -> !initRecorder.agents.isEmpty() && initRecorder.last().stalledWrites.get() > 0, "initialize stuck");
        check(CompletableFuture.supplyAsync(starting::initialized).get(1, TimeUnit.SECONDS) == null, "initialized() does not wait for a stuck initialize");
        long closing = System.nanoTime();
        CompletableFuture.runAsync(starting::close).get(1, TimeUnit.SECONDS);
        check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closing) < 1000, "close() kills before touching the pipe");
        AgyAcpRuntime.Outcome initFailed = init.get(2, TimeUnit.SECONDS);
        check("failed".equals(initFailed.status) && "AGY_AGENT_EXITED".equals(initFailed.error), "the turn waiting on initialize fails: " + initFailed.error);
        check(!initRecorder.last().alive, "the stuck child was ended");

        // Cancel while initialize is stuck: the turn stops promptly as interrupted.
        Recorder cancelRecorder = new Recorder();
        cancelRecorder.setup = fake -> fake.stallStdin = true;
        AgyAcpRuntime early = new AgyAcpRuntime(cancelRecorder, AGY, new MemoryBindings(), new Events(), Map.of());
        AgyAcpRuntime.TurnRequest earlyTurn = turn(thread, "hello", "full");
        CompletableFuture<AgyAcpRuntime.Outcome> earlyRun = async(early, earlyTurn);
        waitFor(() -> !cancelRecorder.agents.isEmpty() && cancelRecorder.last().stalledWrites.get() > 0, "second initialize stuck");
        check(early.cancel(thread, earlyTurn.turnId), "cancel during setup accepted");
        AgyAcpRuntime.Outcome earlyStop = earlyRun.get(2, TimeUnit.SECONDS);
        check("interrupted".equals(earlyStop.status) && "cancelled".equals(earlyStop.stopReason), "cancel during a stuck initialize interrupts: " + earlyStop.status);
        check(!cancelRecorder.last().alive, "the half-started child was ended");
        early.close();
    }

    // ---- P1: model / thought level tracked per session, never from the shared catalog -------------

    static void perSessionSelection() throws Exception {
        Recorder recorder = new Recorder();
        MemoryBindings bindings = new MemoryBindings();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AGY, bindings, new Events(), Map.of());
        String a = "a1b2c3d4-0000-4000-8000-000000000071", b = "a1b2c3d4-0000-4000-8000-000000000072";
        check("completed".equals(runtime.prompt(pick(a, "one", "gemini-4-pro", "high")).status), "A on pro/high");
        FakeAcpAgent agent = recorder.last();
        String sa = bindings.acpSession(a);
        check(agent.promptModels.get(0).equals(sa + "=gemini-4-pro"), "A ran on pro: " + agent.promptModels);
        JSONObject config = runtime.sessionConfig(sa);
        check(config.getString("currentModel").equals("gemini-4-pro") && config.getString("currentEffort").equals("high"), "set_config_option answers update A's own state: " + config);
        int sets = agent.configSets.size();
        runtime.prompt(pick(a, "two", "gemini-4-pro", "high"));
        check(agent.configSets.size() == sets, "A again on pro/high: nothing re-sent");
        // B is created on the default (flash/medium); a probe also reports flash. Neither changes what A runs on.
        runtime.prompt(pick(b, "three", "", ""));
        runtime.probe();
        check(runtime.catalog().getString("currentModel").equals("gemini-3.8-flash"), "the shared catalog now says flash");
        runtime.prompt(pick(a, "four", "gemini-3.8-flash", "medium"));
        String last = agent.promptModels.get(agent.promptModels.size() - 1);
        check(last.equals(sa + "=gemini-3.8-flash"), "A switched to flash although the shared catalog already said flash: " + last);
        check(agent.sessionEfforts.get(sa).equals("medium"), "A's thought level switched back to medium");
        check(runtime.sessionConfig(bindings.acpSession(b)).getString("currentModel").equals("gemini-3.8-flash"), "B's own state untouched");

        // An agent answering set_config_option without configOptions: the value just set is recorded.
        agent.configAnswersOptions = false;
        runtime.prompt(pick(a, "five", "gemini-4-pro", ""));
        check(runtime.sessionConfig(sa).getString("currentModel").equals("gemini-4-pro"), "plain answers record the requested value");
        agent.configAnswersOptions = true;
        // An agent that reports it kept another value: the turn fails rather than running the wrong model.
        agent.configIgnored = true;
        AgyAcpRuntime.Outcome refused = runtime.prompt(pick(a, "six", "gemini-3.8-flash", ""));
        check("failed".equals(refused.status) && "AGY_MODEL_UNAVAILABLE".equals(refused.error), "a model the agent did not take is never run silently: " + refused.error);
        check(!agent.promptModels.get(agent.promptModels.size() - 1).startsWith(sa + "=gemini-3.8-flash") && agent.promptModels.size() == 5, "no prompt was sent for the refused turn");
        agent.configIgnored = false;
        runtime.close();

        // After a restart, a resumed session's own state comes from session/load, not the old catalog.
        AgyAcpRuntime restarted = new AgyAcpRuntime(recorder, AGY, bindings, new Events(), Map.of());
        restarted.prompt(pick(a, "seven", "gemini-4-pro", ""));
        FakeAcpAgent second = recorder.last();
        check(second.methods.contains("session/load") && second.promptModels.get(0).equals(sa + "=gemini-4-pro"), "resumed session set from its loaded state: " + second.promptModels);
        restarted.close();
    }

    // ---- P2: once a turn stopped, late output and permission requests are dropped ------------------

    static void lateEventsDropped() throws Exception {
        String thread = "a1b2c3d4-0000-4000-8000-000000000081";
        Recorder recorder = new Recorder();
        Events host = new Events();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AGY, new MemoryBindings(), host, Map.of());
        AgyAcpRuntime.TurnRequest chatty = turn(thread, "chatty", "ask");
        CompletableFuture<AgyAcpRuntime.Outcome> running = async(runtime, chatty);
        waitFor(() -> !recorder.agents.isEmpty() && recorder.last().promptStarted.getCount() == 0, "chatty prompt started");
        runtime.cancel(thread, chatty.turnId);
        AgyAcpRuntime.Outcome outcome = running.get(5, TimeUnit.SECONDS);
        check("interrupted".equals(outcome.status), "chatty turn interrupted");
        check(!host.deltas().contains("AFTER-CANCEL") && !outcome.reply.contains("AFTER-CANCEL"), "output after cancel is not streamed: " + host.deltas());
        check(host.asked.isEmpty(), "a permission request after cancel shows no card");
        check(recorder.last().permissionOutcomes.size() == 1 && recorder.last().permissionOutcomes.get(0).getString("outcome").equals("cancelled"), "the late request is answered cancelled");
        Thread.sleep(100);
        check(host.methods().get(host.methods().size() - 1).equals("turn/completed"), "nothing is published after turn/completed: " + host.methods());
        runtime.close();

        // A question shown just as the turn stops is withdrawn (its answer completed with cancel).
        Recorder second = new Recorder();
        java.util.concurrent.CountDownLatch asking = new java.util.concurrent.CountDownLatch(1), proceed = new java.util.concurrent.CountDownLatch(1);
        List<CompletableFuture<String>> shown = new CopyOnWriteArrayList<>();
        AgyAcpRuntime.Host slow = new AgyAcpRuntime.Host() {
            public void event(JSONObject event) { }
            public CompletableFuture<String> permission(String t, String turnId, JSONObject request) throws Exception {
                asking.countDown();
                proceed.await();
                CompletableFuture<String> card = new CompletableFuture<>();
                shown.add(card);
                return card;
            }
        };
        AgyAcpRuntime racing = new AgyAcpRuntime(second, AGY, new MemoryBindings(), slow, Map.of());
        AgyAcpRuntime.TurnRequest ask = turn(thread, "permission", "ask");
        CompletableFuture<AgyAcpRuntime.Outcome> raced = async(racing, ask);
        check(asking.await(5, TimeUnit.SECONDS), "permission reached the host");
        racing.cancel(thread, ask.turnId);
        proceed.countDown();
        raced.get(5, TimeUnit.SECONDS);
        check(shown.size() == 1 && "cancel".equals(shown.get(0).getNow("")), "the card shown after the stop is withdrawn");
        check(second.last().permissionOutcomes.get(0).getString("outcome").equals("cancelled"), "and the agent is told cancelled");
        racing.close();
    }

    // ---- P2: a request that times out is forgotten ------------------------------------------------

    static void abandonedRequestsForgotten() throws Exception {
        String thread = "a1b2c3d4-0000-4000-8000-000000000091";
        Recorder recorder = new Recorder();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AGY, new MemoryBindings(), new Events(), Map.of());
        runtime.requestTimeoutMillis = 150;
        check("completed".equals(runtime.prompt(turn(thread, "warm", "full")).status), "warm-up");
        recorder.last().configSilent = true;
        for (int i = 0; i < 3; i++) {
            AgyAcpRuntime.Outcome silent = runtime.prompt(pick(thread, "x" + i, "gemini-4-pro", ""));
            check("failed".equals(silent.status) && "AGY_NO_RESPONSE".equals(silent.error), "an unanswered request fails the turn: " + silent.error);
        }
        check(runtime.pendingRequests() == 0, "timed-out requests are removed from the pending map: " + runtime.pendingRequests());
        runtime.close();
    }

    // ---- P1: close() while a child is being launched never lets that child be published -------------

    static void closeDuringLaunch() throws Exception {
        String thread = "a1b2c3d4-0000-4000-8000-0000000000a1";
        java.util.concurrent.CountDownLatch launching = new java.util.concurrent.CountDownLatch(1), release = new java.util.concurrent.CountDownLatch(1);
        Recorder inner = new Recorder();
        AtomicInteger launches = new AtomicInteger();
        AgyAcpRuntime.Launcher gated = (command, env, cwd) -> {
            AgyAcpRuntime.Agent agent = inner.start(command, env, cwd);
            if (launches.incrementAndGet() == 1) {
                // The child exists, but the runtime has not registered it anywhere yet.
                launching.countDown();
                try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            return agent;
        };
        AgyAcpRuntime runtime = new AgyAcpRuntime(gated, AGY, new MemoryBindings(), new Events(), Map.of());
        CompletableFuture<AgyAcpRuntime.Outcome> racing = async(runtime, turn(thread, "hello", "full"));
        check(launching.await(5, TimeUnit.SECONDS), "launch in progress");
        runtime.close();
        release.countDown();
        AgyAcpRuntime.Outcome lost = racing.get(3, TimeUnit.SECONDS);
        check("failed".equals(lost.status) && "AGY_AGENT_EXITED".equals(lost.error), "a start overtaken by close() fails: " + lost.status + " " + lost.error);
        FakeAcpAgent orphan = inner.agents.get(0);
        check(!orphan.alive && orphan.killed.getCount() == 0, "the child launched during close() is killed, not left running");
        Thread.sleep(100);
        check(!orphan.methods.contains("initialize"), "it is never initialized: " + orphan.methods);
        check(runtime.initialized() == null, "nothing was published by the overtaken start");
        check("completed".equals(runtime.prompt(turn(thread, "after", "full")).status), "the next turn starts a fresh child");
        check(inner.agents.size() == 2 && inner.last().alive, "a second, live child serves it");
        runtime.close();
    }

    // ---- P1: a model / thought-level change with an unknown outcome is always sent again -----------

    static void unknownConfigResent() throws Exception {
        String thread = "a1b2c3d4-0000-4000-8000-0000000000b1";
        Recorder recorder = new Recorder();
        MemoryBindings bindings = new MemoryBindings();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AGY, bindings, new Events(), Map.of());
        runtime.requestTimeoutMillis = 200;
        check("completed".equals(runtime.prompt(pick(thread, "warm", "gemini-3.8-flash", "medium")).status), "warm-up on flash/medium");
        FakeAcpAgent agent = recorder.last();
        String session = bindings.acpSession(thread);

        // Timeout: the agent applied pro but never answered; the cache must not keep claiming flash.
        agent.configAppliesSilently = true;
        AgyAcpRuntime.Outcome slow = runtime.prompt(pick(thread, "to-pro", "gemini-4-pro", ""));
        check("failed".equals(slow.status) && "AGY_NO_RESPONSE".equals(slow.error), "unanswered set_config_option fails the turn: " + slow.error);
        check(agent.sessionModels.get(session).equals("gemini-4-pro"), "the agent did switch to pro");
        check(!runtime.sessionConfig(session).has("currentModel"), "the session's model is marked unknown: " + runtime.sessionConfig(session));
        agent.configAppliesSilently = false;
        int sets = agent.configSets.size();
        check("completed".equals(runtime.prompt(pick(thread, "back", "gemini-3.8-flash", "")).status), "next turn on flash");
        check(agent.configSets.size() == sets + 1, "flash is sent again although the cache said flash before the timeout");
        check(agent.promptModels.get(agent.promptModels.size() - 1).equals(session + "=gemini-3.8-flash"), "and the turn really runs on flash: " + agent.promptModels);

        // Cancel while a thought-level change is in flight: same rule.
        agent.configAppliesSilently = true;
        runtime.requestTimeoutMillis = 5_000;
        AgyAcpRuntime.TurnRequest cancelled = pick(thread, "to-high", "", "high");
        CompletableFuture<AgyAcpRuntime.Outcome> running = async(runtime, cancelled);
        int before = agent.configSets.size();
        waitFor(() -> agent.configSets.size() > before, "thought-level change sent");
        runtime.cancel(thread, cancelled.turnId);
        check("interrupted".equals(running.get(3, TimeUnit.SECONDS).status), "cancel during set_config_option interrupts");
        check(agent.sessionEfforts.get(session).equals("high"), "the agent did switch to high");
        check(!runtime.sessionConfig(session).has("currentEffort"), "the session's thought level is marked unknown");
        agent.configAppliesSilently = false;
        sets = agent.configSets.size();
        check("completed".equals(runtime.prompt(pick(thread, "medium-again", "", "medium")).status), "next turn on medium");
        check(agent.configSets.size() == sets + 1 && agent.sessionEfforts.get(session).equals("medium"), "medium is sent again and applied");

        // An error answer: also unknown, also re-sent.
        agent.configIgnored = true;
        AgyAcpRuntime.Outcome refused = runtime.prompt(pick(thread, "refused", "gemini-4-pro", ""));
        check("failed".equals(refused.status), "a change the agent did not take fails");
        agent.configIgnored = false;
        sets = agent.configSets.size();
        runtime.prompt(pick(thread, "flash-after-refusal", "gemini-3.8-flash", ""));
        check(agent.configSets.size() == sets + 1, "after a refused change the next value is sent explicitly");
        runtime.close();
    }

    // ---- P2: once the turn budget runs out, grace-period output and questions are dropped -----------

    static void timeoutGraceDropsLateEvents() throws Exception {
        String thread = "a1b2c3d4-0000-4000-8000-0000000000c1";
        Recorder recorder = new Recorder();
        Events host = new Events();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AGY, new MemoryBindings(), host, Map.of());
        runtime.turnLimitMillis = 300;
        runtime.cancelGraceMillis = 5_000;
        // "chatty" answers session/cancel with a delta and a permission request before confirming.
        AgyAcpRuntime.Outcome outcome = runtime.prompt(turn(thread, "chatty", "ask"));
        check("failed".equals(outcome.status) && AgyAcpRuntime.STOP_TIMEOUT.equals(outcome.error), "budget exhausted: the turn fails as timed out: " + outcome.status + " " + outcome.error);
        check(!host.deltas().contains("AFTER-CANCEL") && !outcome.reply.contains("AFTER-CANCEL"), "grace-period output is not streamed: " + host.deltas());
        check(host.asked.isEmpty(), "a permission request in the grace period shows no card");
        FakeAcpAgent agent = recorder.last();
        check(agent.permissionOutcomes.size() == 1 && agent.permissionOutcomes.get(0).getString("outcome").equals("cancelled"), "and is answered cancelled");
        Thread.sleep(100);
        check(host.methods().get(host.methods().size() - 1).equals("turn/completed"), "nothing after turn/completed: " + host.methods());
        runtime.close();
    }

    interface Condition { boolean ok() throws Exception; }
    static void waitFor(Condition condition, String what) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.ok()) { if (System.nanoTime() > until) throw new AssertionError("timed out: " + what); Thread.sleep(10); }
    }

    // ---- personal context (soul + memory) reaches the agent ---------------------------------------

    /**
     * The block {@link PersonalContextInjector} builds travels as a context message ahead of the user's
     * text in the very {@code session/prompt} the agent receives; without soul or data the prompt is only
     * the user's text, as before.
     */
    static void personalContextSpliced() throws Exception {
        String soul = "# Persona\nYou are Nova. 默认中文，短句。";
        JSONObject self = new JSONObject().put("profile", new JSONObject().put("displayName", "Alex Example").put("headline", "Builds tools")
                .put("redlines", new JSONArray().put("Ask before paying"))).put("pillars", new JSONArray()).put("nodes", new JSONArray());
        JSONArray facts = new JSONArray().put(new JSONObject().put("domain", "work").put("key", "role").put("value", "founder"));
        JSONArray people = new JSONArray().put(new JSONObject().put("name", "Lin").put("relation", "colleague"));
        java.util.concurrent.atomic.AtomicBoolean empty = new java.util.concurrent.atomic.AtomicBoolean(false);
        List<Boolean> freshness = new CopyOnWriteArrayList<>();
        Recorder recorder = new Recorder();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AGY, new MemoryBindings(), new Events(), Map.of());
        String thread = "a1b2c3d4-0000-4000-8000-0000000000c1";
        for (String text : new String[]{"who-am-i", "again"}) {
            JSONArray input = new JSONArray().put(new JSONObject().put("type", "text").put("text", text));
            AgyAcpRuntime.Composer composer = new AgyAcpRuntime.Composer() {
                public JSONArray prompt(boolean fresh, JSONObject capabilities) throws Exception {
                    freshness.add(fresh);
                    List<String> messages = new ArrayList<>();
                    JSONObject personal = empty.get() ? PersonalContextInjector.context("", null, null, null) : PersonalContextInjector.context(soul, self, facts, people);
                    if (personal != null) messages.add("<taku_context_update kind=\"context-update\">\n" + new JSONObject().put("personalContext", personal) + "\n</taku_context_update>");
                    return AgyAcpPrompt.prompt(messages, input, capabilities.optBoolean("image"), AgyAcpPrompt.DISK);
                }
                public void written() {}
                public void undelivered() {}
            };
            AgyAcpRuntime.Outcome outcome = runtime.prompt(new AgyAcpRuntime.TurnRequest(thread, "turn-" + text, input, input, "", "", "full", composer));
            check("completed".equals(outcome.status) && outcome.reply.equals("echo:" + text), "turn with personal context completes: " + outcome.reply);
            empty.set(true);
        }
        FakeAcpAgent agent = recorder.last();
        JSONArray first = agent.prompts.get(0);
        check(first.length() == 2, "context block + user text: " + first.length());
        String context = first.getJSONObject(0).getString("text");
        JSONObject personal = new JSONObject(context.substring(context.indexOf('{'), context.lastIndexOf('}') + 1)).getJSONObject("personalContext");
        String block = personal.getString("text");
        check(block.startsWith("## Soul\n# Persona\nYou are Nova. 默认中文，短句。"), "the soul leads the block the agent receives");
        check(block.contains("Name: Alex Example") && block.contains("Red line: Ask before paying") && block.contains("work/role: founder") && block.contains("Lin（colleague）"),
                "identity, facts and the people index reach the agent");
        check(personal.getString("note").contains("replaces the default assistant name"), "the agent is told the soul overrides the default persona");
        check(first.getJSONObject(1).getString("text").equals("who-am-i"), "the user's text follows the context");
        JSONArray second = agent.prompts.get(1);
        check(second.length() == 1 && second.getJSONObject(0).getString("text").equals("again"), "no soul and no data: the prompt is exactly the user's text");
        check(freshness.equals(List.of(true, false)), "a new session composes fresh (full context), the next turn incrementally: " + freshness);
        runtime.close();
    }
}
