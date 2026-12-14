package org.agentos.lab;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Phase 2 of the direct agy lane in AgyAcpRuntime, against the in-process fake agent: per-session MCP
 * servers on session/new|load (and their end with the process), the prompt composer (fresh-session
 * context resend, undelivered rollback), live-turn gating for tool calls, idle retirement with
 * session/load on the next turn, and releasing a removed conversation's session. The compliance lock
 * (argv exactly [agy, acp], fixed environment) is re-checked with all of it in use.
 */
public final class AgyAcpPhase2Test {
    private static int checks;
    private static void check(boolean ok, String what) { checks++; if (!ok) throw new AssertionError(what); }

    /** A host that hands out one marked MCP server per session open and records process ends. */
    static class ToolHost extends AgyAcpRuntimeTest.Events {
        final List<String> granted = new CopyOnWriteArrayList<>();
        final List<Object> owners = new CopyOnWriteArrayList<>(), ended = new CopyOnWriteArrayList<>();
        @Override public JSONArray mcpServers(String thread, Object connection) throws Exception {
            granted.add(thread);
            owners.add(connection);
            return new JSONArray().put(new JSONObject().put("name", "taku_phone").put("command", "/system/bin/app_process")
                    .put("args", new JSONArray().put("/system/bin").put("org.agentos.lab.AgyMcpRelay"))
                    .put("env", new JSONArray().put(new JSONObject().put("name", "TAKU_MCP_TOKEN").put("value", "grant-" + granted.size()))));
        }
        @Override public void connectionEnded(Object connection) { ended.add(connection); }
    }

    /** Records each composition: whether the session was fresh, what the agent offered, and undelivered calls. */
    static class Composer implements AgyAcpRuntime.Composer {
        final String script;
        final List<Boolean> fresh = new CopyOnWriteArrayList<>();
        final List<JSONObject> capabilities = new CopyOnWriteArrayList<>();
        int undelivered;
        Composer(String script) { this.script = script; }
        public JSONArray prompt(boolean freshSession, JSONObject offered) throws Exception {
            fresh.add(freshSession);
            capabilities.add(offered);
            // The fake agent scripts on the first block; the context follows as a second block here.
            return new JSONArray().put(new JSONObject().put("type", "text").put("text", script))
                    .put(new JSONObject().put("type", "text").put("text", "<taku_context_update revision=\"1\">ctx</taku_context_update>"));
        }
        public void undelivered() { undelivered++; }
    }

    static AgyAcpRuntime.TurnRequest turn(String thread, Composer composer) {
        return new AgyAcpRuntime.TurnRequest(thread, "turn-" + System.nanoTime(), new JSONArray(), new JSONArray(), "", "", "full", composer);
    }

    static List<JSONObject> sent(FakeAcpAgent agent, String method) {
        List<JSONObject> out = new ArrayList<>();
        for (JSONObject m : agent.received) if (method.equals(m.optString("method"))) out.add(m.getJSONObject("params"));
        return out;
    }

    public static void main(String[] args) throws Exception {
        mcpServersPerSession();
        composer();
        liveTurn();
        idleRetirement();
        release();
        complianceUnchanged();
        phoneToolTitles();
        turnBoundCalls();
        admissionReceipt();
        removalFence();
        writtenReceipt();
        retirementRaces();
        lingeringProcessBlocksStart();
        System.out.println("AgyAcpPhase2Test: " + checks + " checks passed (MCP grants, composer, live turn, idle retirement, release; fake agent)");
    }

    static void mcpServersPerSession() throws Exception {
        AgyAcpRuntimeTest.Recorder recorder = new AgyAcpRuntimeTest.Recorder();
        AgyAcpRuntimeTest.MemoryBindings bindings = new AgyAcpRuntimeTest.MemoryBindings();
        ToolHost host = new ToolHost();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AgyAcpRuntimeTest.AGY, bindings, host, Map.of());
        String a = "a1b2c3d4-0000-4000-8000-0000000000a1", b = "a1b2c3d4-0000-4000-8000-0000000000b1";
        runtime.prompt(turn(a, new Composer("one")));
        runtime.prompt(turn(b, new Composer("two")));
        List<JSONObject> created = sent(recorder.last(), "session/new");
        check(created.size() == 2, "one session per conversation");
        check(host.granted.equals(List.of(a, b)), "each session/new asked for its own conversation's tools: " + host.granted);
        for (int i = 0; i < 2; i++) {
            JSONArray servers = created.get(i).getJSONArray("mcpServers");
            check(servers.length() == 1 && servers.getJSONObject(0).getString("name").equals("taku_phone")
                    && servers.getJSONObject(0).getJSONArray("env").getJSONObject(0).getString("value").equals("grant-" + (i + 1)),
                    "session/new carries that conversation's own grant: " + servers);
        }
        runtime.prompt(turn(a, new Composer("three")));
        check(host.granted.size() == 2, "a reused session asks for nothing new");
        Object firstConnection = host.owners.get(0);
        check(host.owners.get(1) == firstConnection, "grants are tied to the agent process they were made for");

        // The process ends: the host is told which one, and the resumed session gets fresh grants.
        runtime.close();
        check(host.ended.contains(firstConnection), "connectionEnded names the ended process");
        runtime.prompt(turn(a, new Composer("four")));
        List<JSONObject> loaded = sent(recorder.last(), "session/load");
        check(loaded.size() == 1 && loaded.get(0).getJSONArray("mcpServers").getJSONObject(0).getJSONArray("env").getJSONObject(0).getString("value").equals("grant-3"),
                "session/load carries a new grant for the new process: " + loaded);
        check(host.owners.get(2) != firstConnection, "the new grant belongs to the new process");
        // The probe's scratch session gets no tools.
        runtime.probe();
        List<JSONObject> all = sent(recorder.last(), "session/new");
        check(all.get(all.size() - 1).getJSONArray("mcpServers").length() == 0, "a probe session has no phone tools");
        runtime.close();
    }

    static void composer() throws Exception {
        AgyAcpRuntimeTest.Recorder recorder = new AgyAcpRuntimeTest.Recorder();
        AgyAcpRuntimeTest.MemoryBindings bindings = new AgyAcpRuntimeTest.MemoryBindings();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AgyAcpRuntimeTest.AGY, bindings, new ToolHost(), Map.of());
        String a = "a1b2c3d4-0000-4000-8000-0000000000c1";
        Composer first = new Composer("hello");
        AgyAcpRuntime.Outcome done = runtime.prompt(turn(a, first));
        check(done.status.equals("completed") && done.reply.equals("echo:hello"), "composed turn runs: " + done.reply);
        check(first.fresh.equals(List.of(true)), "a conversation's first session is fresh (whole context goes with it)");
        check(first.capabilities.get(0).getBoolean("image") && first.capabilities.get(0).getBoolean("loadSession"), "the composer sees the agent's prompt capabilities");
        JSONArray prompt = sent(recorder.last(), "session/prompt").get(0).getJSONArray("prompt");
        check(prompt.length() == 2 && prompt.getJSONObject(1).getString("text").contains("taku_context_update"), "session/prompt carries exactly the composed content: " + prompt);
        check(first.undelivered == 0, "a delivered prompt is not rolled back");

        Composer reuse = new Composer("again");
        runtime.prompt(turn(a, reuse));
        check(reuse.fresh.equals(List.of(false)), "a reused session is not fresh (only the delta is sent)");

        runtime.close();
        Composer resumed = new Composer("resumed");
        runtime.prompt(turn(a, resumed));
        check(resumed.fresh.equals(List.of(false)) && recorder.last().methods.contains("session/load"), "a session restored with session/load keeps what it was told");
        runtime.close();

        recorder.setup = agent -> agent.loadFails = true;
        Composer lost = new Composer("lost");
        runtime.prompt(turn(a, lost));
        check(lost.fresh.equals(List.of(true)), "a session the agent forgot is replaced by a fresh one (background and context again)");
        runtime.close();
        recorder.setup = agent -> {};

        // The agent dies before reading the prompt: what was composed for it is rolled back.
        Composer silent = new Composer("silent-exit");
        AgyAcpRuntime.Outcome crashed = runtime.prompt(turn(a, silent));
        check(crashed.status.equals("failed") && silent.undelivered == 1, "an undelivered prompt rolls its context back: " + crashed.error);
        Composer partial = new Composer("exit");
        runtime.prompt(turn(a, partial));
        check(partial.undelivered == 0, "a prompt the agent started answering is not rolled back");
        // Cancelled before the prompt is composed: nothing was prepared, nothing to roll back.
        runtime.close();
    }

    static void liveTurn() throws Exception {
        AgyAcpRuntimeTest.Recorder recorder = new AgyAcpRuntimeTest.Recorder();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AgyAcpRuntimeTest.AGY, new AgyAcpRuntimeTest.MemoryBindings(), new ToolHost(), Map.of());
        String a = "a1b2c3d4-0000-4000-8000-0000000000d1", other = "a1b2c3d4-0000-4000-8000-0000000000d2";
        check(runtime.liveTurn(a).isEmpty(), "no turn, no live turn");
        AgyAcpRuntime.TurnRequest waiting = turn(a, new Composer("wait"));
        CompletableFuture<AgyAcpRuntime.Outcome> running = CompletableFuture.supplyAsync(() -> { try { return runtime.prompt(waiting); } catch (Exception e) { throw new RuntimeException(e); } });
        AgyAcpRuntimeTest.waitFor(() -> runtime.liveTurn(a).equals(waiting.turnId) && !recorder.agents.isEmpty() && recorder.last().promptStarted.getCount() == 0, "turn live");
        check(runtime.liveTurn(other).isEmpty(), "another conversation has no live turn (no cross-conversation calls)");
        runtime.cancel(a, waiting.turnId);
        check(runtime.liveTurn(a).isEmpty(), "a cancelled turn is no longer live at once, before the agent confirms");
        running.get(5, TimeUnit.SECONDS);
        check(runtime.liveTurn(a).isEmpty() && !runtime.running(a), "a finished turn is not live");
        runtime.close();
    }

    static void idleRetirement() throws Exception {
        AgyAcpRuntimeTest.Recorder recorder = new AgyAcpRuntimeTest.Recorder();
        AgyAcpRuntimeTest.MemoryBindings bindings = new AgyAcpRuntimeTest.MemoryBindings();
        ToolHost host = new ToolHost();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AgyAcpRuntimeTest.AGY, bindings, host, Map.of());
        String a = "a1b2c3d4-0000-4000-8000-0000000000e1";
        check(!runtime.retireIdle(), "nothing to retire before any start");
        runtime.prompt(turn(a, new Composer("one")));
        runtime.idleLimitMillis = TimeUnit.HOURS.toMillis(1);
        check(!runtime.retireIdle() && runtime.agentRunning(), "not retired before the idle limit");

        // Never while a turn runs, even past the limit.
        runtime.idleLimitMillis = 0;
        AgyAcpRuntime.TurnRequest waiting = turn(a, new Composer("wait"));
        CompletableFuture<AgyAcpRuntime.Outcome> running = CompletableFuture.supplyAsync(() -> { try { return runtime.prompt(waiting); } catch (Exception e) { throw new RuntimeException(e); } });
        AgyAcpRuntimeTest.waitFor(() -> runtime.running(a) && recorder.last().promptStarted.getCount() == 0, "turn running");
        check(!runtime.retireIdle() && runtime.agentRunning(), "a running turn keeps the agent");
        runtime.cancel(a, waiting.turnId);
        running.get(5, TimeUnit.SECONDS);

        FakeAcpAgent idle = recorder.last();
        Thread.sleep(5);
        check(runtime.retireIdle(), "idle past the limit with nothing running: retired");
        check(!runtime.agentRunning(), "no agent process after retirement");
        AgyAcpRuntimeTest.waitFor(() -> idle.destroyed.get() > 0 && !idle.alive, "the retired agent was ended gracefully");
        AgyAcpRuntimeTest.waitFor(() -> !host.ended.isEmpty(), "its grants end with it");
        check(!runtime.retireIdle(), "retiring twice does nothing");

        // The next turn starts a new agent and resumes the conversation.
        int launches = recorder.commands.size();
        runtime.idleLimitMillis = TimeUnit.HOURS.toMillis(1);
        AgyAcpRuntime.Outcome resumed = runtime.prompt(turn(a, new Composer("back")));
        check(resumed.status.equals("completed") && recorder.commands.size() == launches + 1, "rebuilt on demand");
        check(recorder.last().methods.contains("session/load") && !recorder.last().methods.contains("session/new"), "the conversation is resumed with session/load");
        // A probe in progress also keeps the agent (users counted).
        runtime.idleLimitMillis = 0;
        runtime.probe();
        check(runtime.agentRunning(), "probe leaves the agent up until the next idle check");
        runtime.close();
    }

    static void release() throws Exception {
        AgyAcpRuntimeTest.Recorder recorder = new AgyAcpRuntimeTest.Recorder();
        recorder.setup = agent -> agent.offerClose = true;
        AgyAcpRuntimeTest.MemoryBindings bindings = new AgyAcpRuntimeTest.MemoryBindings();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AgyAcpRuntimeTest.AGY, bindings, new ToolHost(), Map.of());
        String a = "a1b2c3d4-0000-4000-8000-0000000000f1";
        runtime.prompt(turn(a, new Composer("one")));
        String session = bindings.acpSession(a);
        runtime.release(a);
        check("closed".equals(recorder.last().sessions.get(session)), "a removed conversation's session is closed on the agent");
        runtime.release(a);
        check(sent(recorder.last(), "session/close").size() == 1, "released once");
        runtime.close();
        // An agent without session/close: nothing is sent.
        recorder.setup = agent -> {};
        runtime.prompt(turn(a, new Composer("two")));
        runtime.release(a);
        check(sent(recorder.last(), "session/close").isEmpty(), "no session/close unless offered");
        runtime.close();
    }

    static void complianceUnchanged() throws Exception {
        AgyAcpRuntimeTest.Recorder recorder = new AgyAcpRuntimeTest.Recorder();
        Map<String, String> broker = Map.of("ANDROID_ROOT", "/system", "TAKU_MCP_TOKEN", "leak", "HTTPS_PROXY", "http://proxy", "BOOTCLASSPATH", "/apex/x.jar");
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AgyAcpRuntimeTest.AGY, new AgyAcpRuntimeTest.MemoryBindings(), new ToolHost(), broker);
        String a = "a1b2c3d4-0000-4000-8000-000000000101";
        runtime.prompt(turn(a, new Composer("one")));
        runtime.idleLimitMillis = 0;
        Thread.sleep(2);
        runtime.retireIdle();
        runtime.prompt(turn(a, new Composer("two")));
        for (List<String> command : recorder.commands)
            check(command.equals(List.of(AgyAcpRuntimeTest.AGY, "acp")), "every agent launch is exactly [agy, acp] with tools on: " + command);
        for (Map<String, String> env : recorder.envs) {
            check(!env.containsKey("TAKU_MCP_TOKEN") && !env.containsKey("HTTPS_PROXY") && !env.containsKey("BOOTCLASSPATH"), "the agent's environment stays the fixed list: " + env.keySet());
            for (String key : env.keySet())
                check(List.of("ANDROID_ROOT", "ANDROID_DATA", "ANDROID_ART_ROOT", "ANDROID_I18N_ROOT", "ANDROID_TZDATA_ROOT", "ANDROID_RUNTIME_ROOT",
                        "HOME", "TMPDIR", "PATH", "AGY_CLI_DISABLE_AUTO_UPDATE").contains(key), "unexpected agent variable " + key);
        }
        for (FakeAcpAgent agent : recorder.agents)
            for (JSONObject m : agent.received) {
                String text = m.toString();
                check(!text.contains("--agent") && !text.contains("codeassist"), "no --agent or codeassist in any request: " + m.optString("method"));
            }
        runtime.close();
    }

    static void phoneToolTitles() {
        check("tap".equals(AgyAcpRuntime.phoneTool("taku_phone/tap")) && "request_apps".equals(AgyAcpRuntime.phoneTool("taku_phone__request_apps"))
                && "observe_background".equals(AgyAcpRuntime.phoneTool("mcp_taku_phone_3013b55d_observe_background"))
                && "ask_user".equals(AgyAcpRuntime.phoneTool("Calling taku_phone.ask_user")), "taku_phone tool titles are recognized");
        check(AgyAcpRuntime.phoneTool("Read file") == null && AgyAcpRuntime.phoneTool("my_taku_phone_tap") == null && AgyAcpRuntime.phoneTool(null) == null,
                "other tools keep their own title");
    }

    // ---- review fixes ----------------------------------------------------------------------------

    static CompletableFuture<AgyAcpRuntime.Outcome> async(AgyAcpRuntime runtime, AgyAcpRuntime.TurnRequest request) {
        return CompletableFuture.supplyAsync(() -> { try { return runtime.prompt(request); } catch (Exception e) { throw new RuntimeException(e); } });
    }

    /** A phone-tool call binds to one explicit turn of its own agent process, never to a later one. */
    static void turnBoundCalls() throws Exception {
        AgyAcpRuntimeTest.Recorder recorder = new AgyAcpRuntimeTest.Recorder();
        ToolHost host = new ToolHost();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AgyAcpRuntimeTest.AGY, new AgyAcpRuntimeTest.MemoryBindings(), host, Map.of());
        String a = "a1b2c3d4-0000-4000-8000-0000000001a1";
        List<Object> boundBeforePrompt = new CopyOnWriteArrayList<>();
        Composer early = new Composer("wait") {
            @Override public JSONArray prompt(boolean freshSession, JSONObject offered) throws Exception {
                // The session is open (its grant issued) but the prompt is not sent: a call arriving now is left over.
                AgyAcpRuntime.Ticket t = runtime.bind(a, host.owners.get(host.owners.size() - 1));
                boundBeforePrompt.add(t == null ? "none" : t);
                return super.prompt(freshSession, offered);
            }
        };
        AgyAcpRuntime.TurnRequest first = turn(a, early);
        CompletableFuture<AgyAcpRuntime.Outcome> one = async(runtime, first);
        AgyAcpRuntimeTest.waitFor(() -> recorder.agents.size() == 1 && recorder.last().promptStarted.getCount() == 0, "first turn prompted");
        check(boundBeforePrompt.size() == 1 && "none".equals(boundBeforePrompt.get(0)), "no binding before the turn's prompt was sent");
        Object owner = host.owners.get(0);
        AgyAcpRuntime.Ticket ticket = runtime.bind(a, owner);
        check(ticket != null && ticket.turnId.equals(first.turnId) && ticket.live(), "a call binds to the live turn of its own process");
        check(runtime.bind(a, new Object()) == null, "a grant of another (ended) process never binds");
        runtime.cancel(a, first.turnId);
        check(!ticket.live(), "cancel ends the bound call's right to act at once");
        one.get(5, TimeUnit.SECONDS);

        AgyAcpRuntime.TurnRequest second = turn(a, new Composer("wait"));
        CompletableFuture<AgyAcpRuntime.Outcome> two = async(runtime, second);
        AgyAcpRuntimeTest.waitFor(() -> second.turnId.equals(runtime.liveTurn(a)) && runtime.bind(a, owner) != null, "second turn prompted on the same process");
        check(!ticket.live(), "a call bound to the first turn stays dead while the second runs (no borrowing)");
        check(runtime.bind(a, owner).turnId.equals(second.turnId), "a new call binds to the second turn");
        runtime.cancel(a, second.turnId);
        two.get(5, TimeUnit.SECONDS);

        // The turn deadline is part of liveness, independent of the stop loop noticing it.
        runtime.turnLimitMillis = 300;
        runtime.cancelGraceMillis = 5_000;
        AgyAcpRuntime.TurnRequest timed = turn(a, new Composer("wait"));
        CompletableFuture<AgyAcpRuntime.Outcome> three = async(runtime, timed);
        AgyAcpRuntimeTest.waitFor(() -> runtime.bind(a, owner) != null, "timed turn live");
        AgyAcpRuntime.Ticket timedTicket = runtime.bind(a, owner);
        Thread.sleep(400);
        check(!timedTicket.live() && runtime.liveTurn(a).isEmpty() && runtime.bind(a, owner) == null, "past its deadline a turn is not live");
        three.get(10, TimeUnit.SECONDS);
        runtime.close();
    }

    /** startTurn's answer follows the turn's entry receipt: admitted, refused at turn/started, or never started. */
    static void admissionReceipt() throws Exception {
        AgyAcpRuntimeTest.Recorder recorder = new AgyAcpRuntimeTest.Recorder();
        AgyAcpRuntime[] holder = new AgyAcpRuntime[1];
        java.util.Set<String> refuse = java.util.concurrent.ConcurrentHashMap.newKeySet();
        ToolHost host = new ToolHost() {
            @Override public void event(JSONObject event) {
                super.event(event);
                // NativeBridge's ledger refusing the start cancels the turn synchronously (AgyAcpChat.refused).
                if ("turn/started".equals(event.getString("method"))) {
                    String turn = event.getJSONObject("params").getJSONObject("turn").getString("id");
                    if (refuse.contains(turn)) holder[0].cancel(event.getJSONObject("params").getString("threadId"), turn);
                }
            }
        };
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AgyAcpRuntimeTest.AGY, new AgyAcpRuntimeTest.MemoryBindings(), host, Map.of());
        holder[0] = runtime;
        String a = "a1b2c3d4-0000-4000-8000-0000000001b1";

        AgyAcpRuntime.TurnRequest admitted = turn(a, new Composer("wait"));
        CompletableFuture<JSONObject> started = AgyAcpRuntime.started(admitted);
        CompletableFuture<AgyAcpRuntime.Outcome> running = async(runtime, admitted);
        JSONObject answer = started.get(5, TimeUnit.SECONDS);
        check(answer.getJSONObject("turn").getString("id").equals(admitted.turnId) && answer.getJSONObject("turn").getString("status").equals("inProgress"), "admitted: in progress");

        AgyAcpRuntime.TurnRequest busy = turn(a, new Composer("one"));
        CompletableFuture<JSONObject> busyStart = AgyAcpRuntime.started(busy);
        try { runtime.prompt(busy); throw new AssertionError("second turn ran"); } catch (java.io.IOException expected) { check("AGY_TURN_RUNNING".equals(expected.getMessage()), "refused while one runs"); }
        check(failure(busyStart).equals("AGY_TURN_RUNNING"), "a turn that never entered is not reported in progress");
        runtime.cancel(a, admitted.turnId);
        running.get(5, TimeUnit.SECONDS);

        AgyAcpRuntime.TurnRequest refused = turn(a, new Composer("one"));
        refuse.add(refused.turnId);
        CompletableFuture<JSONObject> refusedStart = AgyAcpRuntime.started(refused);
        AgyAcpRuntime.Outcome outcome = runtime.prompt(refused);
        check(failure(refusedStart).equals("AGY_TURN_REJECTED"), "a turn refused at turn/started is not reported in progress");
        check(outcome.status.equals("interrupted"), "and it stops: " + outcome.status);
        runtime.close();
    }

    static String failure(CompletableFuture<?> future) throws Exception {
        try { future.get(5, TimeUnit.SECONDS); return ""; }
        catch (java.util.concurrent.ExecutionException failed) { return failed.getCause().getMessage(); }
    }

    /** Bindings with a removal fence, refusing to rebind a removed conversation as AgyAcpSessions does. */
    static final class FencedBindings extends AgyAcpRuntimeTest.MemoryBindings {
        final java.util.Set<String> removing = java.util.concurrent.ConcurrentHashMap.newKeySet();
        @Override public void bindAcpSession(String thread, String session) {
            if (removing.contains(thread)) throw new IllegalStateException("THREAD_REMOVED");
            super.bindAcpSession(thread, session);
        }
        @Override public boolean removed(String thread) { return removing.contains(thread); }
    }

    /** A turn registering after removal began never starts; an open overtaken by removal never binds or prompts. */
    static void removalFence() throws Exception {
        AgyAcpRuntimeTest.Recorder recorder = new AgyAcpRuntimeTest.Recorder();
        FencedBindings bindings = new FencedBindings();
        String a = "a1b2c3d4-0000-4000-8000-0000000001c1";
        ToolHost host = new ToolHost() {
            @Override public JSONArray mcpServers(String thread, Object connection) throws Exception {
                // The removal begins while session/new is being prepared.
                bindings.removing.add(thread);
                return super.mcpServers(thread, connection);
            }
        };
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AgyAcpRuntimeTest.AGY, bindings, host, Map.of());
        AgyAcpRuntime.Outcome overtaken = runtime.prompt(turn(a, new Composer("one")));
        check(overtaken.status.equals("failed") && overtaken.error.equals("AGY_THREAD_REMOVED"), "removal during open stops the turn: " + overtaken.error);
        check(bindings.acpSession(a).isEmpty(), "the overtaken open never bound the conversation");
        check(sent(recorder.last(), "session/prompt").isEmpty(), "nothing was prompted");

        int launches = recorder.commands.size(), events = host.events.size();
        AgyAcpRuntime.TurnRequest late = turn(a, new Composer("one"));
        try { runtime.prompt(late); throw new AssertionError("a removed conversation ran a turn"); }
        catch (java.io.IOException expected) { check("AGY_THREAD_REMOVED".equals(expected.getMessage()), "a late turn is refused at entry"); }
        check(failure(late.admission).equals("AGY_THREAD_REMOVED") && !runtime.running(a), "its receipt fails and nothing stays registered");
        check(recorder.commands.size() == launches && host.events.size() == events, "no process, no turn/started for it");
        runtime.close();
    }

    /** Harness receipts are confirmed only once session/prompt was written to the agent. */
    static void writtenReceipt() throws Exception {
        AgyAcpRuntimeTest.Recorder recorder = new AgyAcpRuntimeTest.Recorder();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AgyAcpRuntimeTest.AGY, new AgyAcpRuntimeTest.MemoryBindings(), new ToolHost(), Map.of());
        String a = "a1b2c3d4-0000-4000-8000-0000000001d1";
        java.util.concurrent.atomic.AtomicInteger written = new java.util.concurrent.atomic.AtomicInteger();
        Composer normal = new Composer("one") { @Override public void written() { written.incrementAndGet(); } };
        AgyAcpRuntime.TurnRequest delivered = turn(a, normal);
        check(runtime.prompt(delivered).status.equals("completed"), "turn completed");
        check(delivered.promptWritten, "turn has a receipt after transport write");
        check(written.get() == 1 && normal.undelivered == 0, "written confirmed once for a delivered prompt");

        // The prompt line never reaches the agent (stuck pipe): no confirmation, the context is rolled back.
        java.util.concurrent.atomic.AtomicInteger stuckWritten = new java.util.concurrent.atomic.AtomicInteger();
        runtime.cancelGraceMillis = 200;
        Composer stuck = new Composer("one") {
            @Override public JSONArray prompt(boolean freshSession, JSONObject offered) throws Exception {
                recorder.last().stallStdin = true;
                return super.prompt(freshSession, offered);
            }
            @Override public void written() { stuckWritten.incrementAndGet(); }
        };
        AgyAcpRuntime.TurnRequest blocked = turn(a, stuck);
        CompletableFuture<AgyAcpRuntime.Outcome> pending = async(runtime, blocked);
        AgyAcpRuntimeTest.waitFor(() -> recorder.last().stalledWrites.get() > 0, "prompt write stuck");
        runtime.cancel(a, blocked.turnId);
        pending.get(5, TimeUnit.SECONDS);
        check(stuckWritten.get() == 0 && stuck.undelivered == 1, "an unwritten prompt is never confirmed and is rolled back");
        check(!blocked.promptWritten, "an unwritten turn has no transport receipt");
        runtime.close();
    }

    /** Idle retirement re-reads the last use under its lock, counts release(), and never overlaps processes. */
    static void retirementRaces() throws Exception {
        AgyAcpRuntimeTest.Recorder recorder = new AgyAcpRuntimeTest.Recorder();
        recorder.setup = agent -> agent.offerClose = true;
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AgyAcpRuntimeTest.AGY, new AgyAcpRuntimeTest.MemoryBindings(), new ToolHost(), Map.of());
        String a = "a1b2c3d4-0000-4000-8000-0000000001e1", b = "a1b2c3d4-0000-4000-8000-0000000001e2";
        runtime.prompt(turn(a, new Composer("one")));
        runtime.prompt(turn(b, new Composer("one")));
        runtime.idleLimitMillis = 300;
        Thread.sleep(350);
        runtime.release(a);
        check(!runtime.retireIdle() && runtime.agentRunning(), "a release (session/close) is a use: the agent is not retired right after it");

        // Old and new processes never overlap: the next start waits for the retiring one to exit.
        Thread.sleep(350);
        FakeAcpAgent old = recorder.last();
        old.destroyDelayMillis = 400;
        check(runtime.retireIdle(), "retired once idle");
        AgyAcpRuntime.Outcome next = runtime.prompt(turn(b, new Composer("one")));
        FakeAcpAgent fresh = recorder.last();
        check(next.status.equals("completed") && fresh != old, "the next turn ran on a new process");
        check(old.endedAtNanos != 0 && fresh.startedAtNanos >= old.endedAtNanos, "the new process started only after the retired one had exited");
        runtime.close();
    }

    /** A retired or closed agent that outlives its forced stop blocks the next start; no second agent beside it. */
    static void lingeringProcessBlocksStart() throws Exception {
        AgyAcpRuntimeTest.Recorder recorder = new AgyAcpRuntimeTest.Recorder();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AgyAcpRuntimeTest.AGY, new AgyAcpRuntimeTest.MemoryBindings(), new ToolHost(), Map.of());
        runtime.retireWaitMillis = 200;
        runtime.killWaitMillis = 200;
        String a = "a1b2c3d4-0000-4000-8000-0000000001f1";
        runtime.prompt(turn(a, new Composer("one")));
        runtime.idleLimitMillis = 100;
        Thread.sleep(150);
        FakeAcpAgent old = recorder.last();
        old.lingers = true;
        check(runtime.retireIdle(), "retired once idle");
        AgyAcpRuntimeTest.waitFor(() -> old.killed.getCount() == 0, "the retiring process was told to stop");
        check(!startsAnother(runtime, a), "the start is refused while the retired process is still alive");
        check(recorder.agents.size() == 1, "no second agent was launched beside it");
        check(old.destroyed.get() >= 2, "the start force-stopped it before refusing");
        check(!startsAnother(runtime, a) && recorder.agents.size() == 1, "still refused on the next attempt (the old process stays tracked)");
        old.lingers = false;
        check(startsAnother(runtime, a) && recorder.agents.size() == 2, "once it is confirmed gone, the next start launches a new agent");

        // close() is a forced stop without waiting: a process that survives it blocks the next start too.
        FakeAcpAgent second = recorder.last();
        second.lingers = true;
        runtime.close();
        check(!startsAnother(runtime, a) && recorder.agents.size() == 2, "a closed agent still alive blocks the next start");
        second.lingers = false;
        check(startsAnother(runtime, a) && recorder.agents.size() == 3, "and the start proceeds once it has exited");
        runtime.close();
    }

    private static boolean startsAnother(AgyAcpRuntime runtime, String thread) {
        try { return runtime.prompt(turn(thread, new Composer("one"))).status.equals("completed"); }
        catch (Exception refused) { return false; }
    }
}
