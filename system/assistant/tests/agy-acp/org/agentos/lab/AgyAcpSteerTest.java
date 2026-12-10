package org.agentos.lab;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Live steer on the agy lane, against the in-process fake ACP agent. ACP v1 has no mid-turn input, so a steer
 * yields the running turn at its next safe boundary ({@link AgyAcpRuntime#yieldAtBoundary}): never while a
 * side-effecting tool (an agy edit, a mutating Taku phone call) is in flight, never by killing the process, and
 * the session stays for the steer that runs next.
 */
public final class AgyAcpSteerTest {
    private static int checks;
    private static void check(boolean ok, String what) { checks++; if (!ok) throw new AssertionError(what); }

    public static void main(String[] args) throws Exception {
        unsafeKinds();
        yieldWaitsForWrite();
        yieldWaitsForMutatingPhoneCall();
        staleOrEndedTurnNeverYields();
        userStopDuringYieldIsAStop();
        foldedSteersAreSeparateUserItems();
        System.out.println("AgyAcpSteerTest: " + checks + " checks passed (fake ACP agent; no device, no network)");
    }

    static CompletableFuture<AgyAcpRuntime.Outcome> async(AgyAcpRuntime runtime, AgyAcpRuntime.TurnRequest request) {
        return CompletableFuture.supplyAsync(() -> { try { return runtime.prompt(request); } catch (Exception e) { throw new RuntimeException(e); } });
    }

    static void unsafeKinds() {
        for (String kind : new String[]{"read", "search", "think", "fetch"}) check(!AgyAcpRuntime.unsafeKind(kind, "Read notes.md"), kind + " changes nothing");
        for (String kind : new String[]{"edit", "delete", "move", "execute", "other", "switch_mode", ""}) check(AgyAcpRuntime.unsafeKind(kind, "Edit notes.md"), "'" + kind + "' may change something");
        // Phone tools are judged by their logged intent (Ticket.intent), not by agy's tool-call status.
        check(!AgyAcpRuntime.unsafeKind("other", "taku_phone.tap"), "a phone tool is governed by its intent");
    }

    /** The core safety property: a steer never cancels the turn while an edit runs; it yields right after it. */
    static void yieldWaitsForWrite() throws Exception {
        AgyAcpRuntimeTest.Recorder recorder = new AgyAcpRuntimeTest.Recorder();
        AgyAcpRuntimeTest.Events host = new AgyAcpRuntimeTest.Events();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AgyAcpRuntimeTest.AGY, new AgyAcpRuntimeTest.MemoryBindings(), host, Map.of());
        runtime.cancelGraceMillis = 200; // an unconfirmed ordinary stop would kill fast; a yield must not.
        String thread = "a1b2c3d4-0000-4000-8000-0000000005a1";
        AgyAcpRuntime.TurnRequest request = AgyAcpRuntimeTest.turn(thread, "write-then-wait", "full");
        CompletableFuture<AgyAcpRuntime.Outcome> running = async(runtime, request);
        AgyAcpRuntimeTest.waitFor(() -> !recorder.agents.isEmpty() && recorder.last().writeStarted.getCount() == 0, "the edit tool started");
        FakeAcpAgent agent = recorder.last();
        AgyAcpRuntimeTest.waitFor(() -> { try { JSONObject b = runtime.boundary(thread); return b != null && b.getJSONArray("waitingFor").length() == 1; } catch (Exception e) { return false; } }, "the edit is seen in flight");
        check(!runtime.yieldAtBoundary(thread, "turn-stale"), "a stale turn id never yields");
        check(runtime.yieldAtBoundary(thread, request.turnId), "the live turn accepts the yield");
        JSONObject boundary = runtime.boundary(thread);
        check(!boundary.getBoolean("safe") && "Edit notes.md".equals(boundary.getJSONArray("waitingFor").getString(0)) && boundary.getBoolean("yieldRequested"),
                "the yield waits for the edit: " + boundary);
        Thread.sleep(800);
        check(agent.cancels.get() == 0 && runtime.running(thread), "no session/cancel while the write is in flight");
        agent.writeRelease.countDown();
        AgyAcpRuntime.Outcome outcome = running.get(5, TimeUnit.SECONDS);
        check("completed".equals(outcome.status) && AgyAcpRuntime.STEERED.equals(outcome.stopReason) && outcome.error.isEmpty(),
                "the turn ends steered, not failed or interrupted: " + outcome.status + "/" + outcome.stopReason + "/" + outcome.error);
        check(agent.cancels.get() == 1 && agent.cancelsDuringWrite.get() == 0, "exactly one cooperative session/cancel, after the write returned");
        check(agent.alive && agent.destroyed.get() == 0, "the agent process is never killed for a yield");
        check(outcome.reply.contains("Editing") && outcome.reply.contains("wrote it"), "the partial reply up to the boundary stands: " + outcome.reply);
        JSONObject completed = host.completed();
        check("completed".equals(completed.getString("status")) && !completed.has("error"), "projected as a completed turn: " + completed);
        // Session continuity: the steer runs next on the same process and the same ACP session.
        int launches = recorder.commands.size();
        AgyAcpRuntime.Outcome next = runtime.prompt(AgyAcpRuntimeTest.turn(thread, "the steer", "full"));
        check("completed".equals(next.status) && recorder.commands.size() == launches, "the continuation runs on the same agent process");
        List<String> sessions = agent.promptModels;
        check(sessions.size() == 2 && sessions.get(0).split("=")[0].equals(sessions.get(1).split("=")[0]), "and in the same ACP session: " + sessions);
        runtime.close();
    }

    /** A mutating Taku phone call holds the yield until its result is logged, whatever agy reports. */
    static void yieldWaitsForMutatingPhoneCall() throws Exception {
        AgyAcpRuntimeTest.Recorder recorder = new AgyAcpRuntimeTest.Recorder();
        AgyAcpPhase2Test.ToolHost host = new AgyAcpPhase2Test.ToolHost();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AgyAcpRuntimeTest.AGY, new AgyAcpRuntimeTest.MemoryBindings(), host, Map.of());
        String thread = "a1b2c3d4-0000-4000-8000-0000000005a2";
        AgyAcpRuntime.TurnRequest request = AgyAcpRuntimeTest.turn(thread, "wait", "full");
        CompletableFuture<AgyAcpRuntime.Outcome> running = async(runtime, request);
        AgyAcpRuntimeTest.waitFor(() -> !recorder.agents.isEmpty() && recorder.last().promptStarted.getCount() == 0 && !host.owners.isEmpty()
                && runtime.bind(thread, host.owners.get(0)) != null, "prompted with a phone-tool grant");
        FakeAcpAgent agent = recorder.last();
        AgyAcpRuntime.Ticket ticket = runtime.bind(thread, host.owners.get(0));
        ticket.intent("phone:call-1", "taku_phone.tap", true);
        ticket.intent("phone:call-2", "taku_phone.screen_status", false);
        check(runtime.yieldAtBoundary(thread, request.turnId), "yield requested while a tap acts");
        Thread.sleep(700);
        check(agent.cancels.get() == 0 && ticket.live(), "no cancel while a mutating phone call acts; its turn stays live for it");
        ticket.result("phone:call-1");
        AgyAcpRuntime.Outcome outcome = running.get(5, TimeUnit.SECONDS);
        check("completed".equals(outcome.status) && AgyAcpRuntime.STEERED.equals(outcome.stopReason), "yields once the tap returned: " + outcome.status);
        check(!ticket.live(), "a phone call arriving after the yield is refused before it acts (its turn is no longer live)");
        check(agent.alive && agent.destroyed.get() == 0, "not killed");
        runtime.close();
    }

    /** A steer for a turn that already ended (or another turn) never touches the turn that runs now. */
    static void staleOrEndedTurnNeverYields() throws Exception {
        AgyAcpRuntimeTest.Recorder recorder = new AgyAcpRuntimeTest.Recorder();
        AgyAcpRuntimeTest.Events host = new AgyAcpRuntimeTest.Events();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AgyAcpRuntimeTest.AGY, new AgyAcpRuntimeTest.MemoryBindings(), host, Map.of());
        String thread = "a1b2c3d4-0000-4000-8000-0000000005a3";
        check(!runtime.yieldAtBoundary(thread, "turn-gone"), "nothing runs: no yield (the continuation simply runs next as a new turn)");
        AgyAcpRuntime.Outcome done = runtime.prompt(AgyAcpRuntimeTest.turn(thread, "hello", "full"));
        check("completed".equals(done.status) && !runtime.yieldAtBoundary(thread, "turn-hello"), "an ended turn cannot be yielded");
        AgyAcpRuntime.TurnRequest current = AgyAcpRuntimeTest.turn(thread, "wait", "full");
        CompletableFuture<AgyAcpRuntime.Outcome> running = async(runtime, current);
        AgyAcpRuntimeTest.waitFor(() -> runtime.running(thread) && recorder.last().promptStarted.getCount() == 0, "next turn prompted");
        check(!runtime.yieldAtBoundary(thread, "turn-hello"), "a steer written for the previous turn never yields the current one");
        Thread.sleep(400);
        check(recorder.last().cancels.get() == 0 && runtime.running(thread), "the current turn keeps running");
        runtime.cancel(thread, current.turnId);
        check("interrupted".equals(running.get(5, TimeUnit.SECONDS).status), "ordinary stop still works");
        runtime.close();
    }

    /** Pressing stop while a yield is pending is an ordinary stop (interrupted), not "steered". */
    static void userStopDuringYieldIsAStop() throws Exception {
        AgyAcpRuntimeTest.Recorder recorder = new AgyAcpRuntimeTest.Recorder();
        AgyAcpRuntimeTest.Events host = new AgyAcpRuntimeTest.Events();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AgyAcpRuntimeTest.AGY, new AgyAcpRuntimeTest.MemoryBindings(), host, Map.of());
        String thread = "a1b2c3d4-0000-4000-8000-0000000005a4";
        AgyAcpRuntime.TurnRequest request = AgyAcpRuntimeTest.turn(thread, "write-then-wait", "full");
        CompletableFuture<AgyAcpRuntime.Outcome> running = async(runtime, request);
        AgyAcpRuntimeTest.waitFor(() -> !recorder.agents.isEmpty() && recorder.last().writeStarted.getCount() == 0, "edit started");
        check(runtime.yieldAtBoundary(thread, request.turnId), "yield pending");
        check(runtime.cancel(thread, request.turnId), "the user stops the turn");
        recorder.last().writeRelease.countDown();
        AgyAcpRuntime.Outcome outcome = running.get(5, TimeUnit.SECONDS);
        check("interrupted".equals(outcome.status) && !AgyAcpRuntime.STEERED.equals(outcome.stopReason), "a stop stays a stop: " + outcome.status);
        runtime.close();
    }

    /** Steers folded into one continuation turn project as separate user messages, in order. */
    static void foldedSteersAreSeparateUserItems() throws Exception {
        AgyAcpRuntimeTest.Recorder recorder = new AgyAcpRuntimeTest.Recorder();
        AgyAcpRuntimeTest.Events host = new AgyAcpRuntimeTest.Events();
        AgyAcpRuntime runtime = new AgyAcpRuntime(recorder, AgyAcpRuntimeTest.AGY, new AgyAcpRuntimeTest.MemoryBindings(), host, Map.of());
        String thread = "a1b2c3d4-0000-4000-8000-0000000005a5";
        AgyAcpRuntime.TurnRequest request = AgyAcpRuntimeTest.turn(thread, "first steer", "full");
        request.extraUserContents.add(new JSONArray().put(new JSONObject().put("type", "text").put("text", "second steer")));
        request.extraUserContents.add(new JSONArray().put(new JSONObject().put("type", "text").put("text", "third steer"))
                .put(new JSONObject().put("type", "localImage").put("path", "/data/local/agentos/runtime/composer-attachments/x.jpg")));
        runtime.prompt(request);
        JSONArray items = null;
        for (JSONObject event : host.events) if ("turn/started".equals(event.getString("method"))) items = event.getJSONObject("params").getJSONObject("turn").getJSONArray("items");
        check(items != null && items.length() == 3, "three user messages in the continuation turn");
        check(items.getJSONObject(0).getJSONArray("content").getJSONObject(0).getString("text").equals("first steer")
                && items.getJSONObject(1).getJSONArray("content").getJSONObject(0).getString("text").equals("second steer")
                && items.getJSONObject(2).getJSONArray("content").getJSONObject(0).getString("text").equals("third steer"), "in FIFO order");
        check(items.getJSONObject(2).getJSONArray("content").getJSONObject(1).getString("type").equals("localImage"), "a steer's image stays with its own message");
        check(!items.getJSONObject(0).getString("id").equals(items.getJSONObject(1).getString("id")), "distinct item ids");
        runtime.close();
    }
}
