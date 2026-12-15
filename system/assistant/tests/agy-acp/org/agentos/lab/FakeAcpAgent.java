package org.agentos.lab;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * An in-process ACP agent speaking newline-delimited JSON-RPC over pipes, scripted by the prompt text:
 * {@code stream}, {@code wait} (until session/cancel), {@code ignore-cancel}, {@code permission},
 * {@code permission-command},
 * {@code exit} (crash mid-turn). Records what the client sent.
 */
final class FakeAcpAgent implements AgyAcpRuntime.Agent {
    boolean authRequired, loadSession = true, loadFails, offerConfig = true;
    /** Advertise sessionCapabilities.close (agy 1.5.20 does). */
    boolean offerClose;
    /** Every request the client sent (method + params), in order. */
    final List<JSONObject> received = new CopyOnWriteArrayList<>();
    /** Times destroy() (graceful end) was called; kill() also lands here in this fake. */
    final AtomicInteger destroyed = new AtomicInteger();
    /** set_config_option: answer with the session's configOptions (ACP), or ignore the value, or never answer. */
    volatile boolean configAnswersOptions = true, configIgnored, configSilent;
    /** set_config_option: apply the value but never answer (the client cannot know it took effect). */
    volatile boolean configAppliesSilently;
    /** Each session's current model / thought level, as a real agent keeps them. */
    final Map<String, String> sessionModels = new ConcurrentHashMap<>(), sessionEfforts = new ConcurrentHashMap<>();
    /** The model each prompt ran with, in order: "session=model". */
    final List<String> promptModels = new CopyOnWriteArrayList<>();
    /** Every session/prompt's whole content block list, in order. */
    final List<JSONArray> prompts = new CopyOnWriteArrayList<>();
    /** When true, every write to stdin blocks until the process is killed (a full pipe). */
    volatile boolean stallStdin;
    final CountDownLatch killed = new CountDownLatch(1);
    final List<String> methods = new CopyOnWriteArrayList<>();
    final List<JSONObject> permissionOutcomes = new CopyOnWriteArrayList<>();
    final List<JSONObject> configSets = new CopyOnWriteArrayList<>();
    final Map<String, String> sessions = new ConcurrentHashMap<>();
    final AtomicInteger cancels = new AtomicInteger(), sessionCounter;
    final CountDownLatch promptStarted = new CountDownLatch(1);
    /** {@code write-then-wait}: the edit tool runs until this is released; a cancel meanwhile is counted. */
    final CountDownLatch writeRelease = new CountDownLatch(1), writeStarted = new CountDownLatch(1);
    volatile boolean writeInFlight;
    final AtomicInteger cancelsDuringWrite = new AtomicInteger();
    volatile boolean alive = true;
    private final Pipe toAgentPipe = new Pipe(), fromAgentPipe = new Pipe();
    private final OutputStream toAgent = new OutputStream() {
        @Override public void write(int b) throws IOException { write(new byte[]{(byte) b}, 0, 1); }
        @Override public void write(byte[] b, int off, int len) throws IOException {
            if (stallStdin) {
                stalledWrites.incrementAndGet();
                try { killed.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                throw new IOException("Broken pipe");
            }
            toAgentPipe.out.write(b, off, len);
        }
        @Override public void close() throws IOException { toAgentPipe.out.close(); }
    };
    final AtomicInteger stalledWrites = new AtomicInteger();
    private final InputStream agentIn = toAgentPipe.in;
    private final OutputStream fromAgent = fromAgentPipe.out;
    private final InputStream clientIn = fromAgentPipe.in;
    private final Map<Long, JSONObject> answers = new ConcurrentHashMap<>();
    private volatile Long pendingPrompt;
    private volatile String promptSession = "";
    private final AtomicInteger ids = new AtomicInteger(1000);

    FakeAcpAgent(AtomicInteger sessionCounter) throws IOException {
        this.sessionCounter = sessionCounter;
        Thread loop = new Thread(this::serve, "fake-acp-agent");
        loop.setDaemon(true);
        loop.start();
    }

    public OutputStream stdin() { return toAgent; }
    public InputStream stdout() { return clientIn; }
    public InputStream stderr() { return null; }
    public boolean alive() { return alive || lingers; }
    /** A process that does not exit even after a forced stop (its pipes close, the process stays). */
    volatile boolean lingers;
    /** A graceful end that takes this long (a real agent saving its sessions on SIGTERM). */
    volatile long destroyDelayMillis;
    /** System.nanoTime() when the process had fully ended (0 while it runs); and when it was started. */
    volatile long endedAtNanos;
    final long startedAtNanos = System.nanoTime();
    /** A forced stop never waits. */
    public void kill() { destroyDelayMillis = 0; destroy(); }
    public void destroy() {
        destroyed.incrementAndGet();
        if (destroyDelayMillis > 0) try { Thread.sleep(destroyDelayMillis); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        alive = false; killed.countDown(); try { fromAgent.close(); } catch (IOException ignored) { } try { agentIn.close(); } catch (IOException ignored) { }
        endedAtNanos = System.nanoTime();
    }

    private synchronized void send(JSONObject message) {
        if (!alive) return;
        try { fromAgent.write((message.put("jsonrpc", "2.0").toString() + "\n").getBytes(StandardCharsets.UTF_8)); fromAgent.flush(); }
        catch (Exception closed) { alive = false; }
    }

    private void result(Object id, JSONObject result) { send(new JSONObject().put("id", id).put("result", result)); }
    private void error(Object id, int code, String message) { send(new JSONObject().put("id", id).put("error", new JSONObject().put("code", code).put("message", message))); }
    private void update(String session, JSONObject update) { send(new JSONObject().put("method", "session/update").put("params", new JSONObject().put("sessionId", session).put("update", update))); }
    private JSONObject text(String kind, String text) { return new JSONObject().put("sessionUpdate", kind).put("content", new JSONObject().put("type", "text").put("text", text)); }

    private JSONObject sessionAnswer(String id) {
        JSONObject answer = new JSONObject().put("sessionId", id);
        if (offerConfig) answer.put("configOptions", configOptions(id));
        return answer;
    }

    private JSONArray configOptions(String id) {
        return new JSONArray()
                .put(new JSONObject().put("id", "model").put("category", "model").put("type", "select").put("currentValue", sessionModels.computeIfAbsent(id, k -> "gemini-3.8-flash"))
                        .put("options", new JSONArray().put(new JSONObject().put("value", "gemini-3.8-flash").put("name", "Gemini 3.8 Flash"))
                                .put(new JSONObject().put("value", "gemini-4-pro").put("name", "Gemini 4 Pro"))))
                .put(new JSONObject().put("id", "thinking").put("category", "thought_level").put("type", "select").put("currentValue", sessionEfforts.computeIfAbsent(id, k -> "medium"))
                        .put("options", new JSONArray().put(new JSONObject().put("value", "low").put("name", "Low"))
                                .put(new JSONObject().put("value", "medium").put("name", "Medium")).put(new JSONObject().put("value", "high").put("name", "High"))));
    }

    private void serve() {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(agentIn, StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                JSONObject message = new JSONObject(line);
                String method = message.optString("method");
                if (method.isEmpty()) { answers.put(message.getLong("id"), message); continue; }
                methods.add(method);
                received.add(new JSONObject(message.toString()));
                Object id = message.opt("id");
                JSONObject params = message.optJSONObject("params");
                switch (method) {
                    case "initialize":
                        result(id, new JSONObject().put("protocolVersion", 1)
                                .put("agentInfo", new JSONObject().put("name", "agy").put("version", "1.5.14"))
                                .put("agentCapabilities", new JSONObject().put("loadSession", loadSession).put("promptCapabilities", new JSONObject().put("image", true))
                                        .put("sessionCapabilities", offerClose ? new JSONObject().put("close", new JSONObject()) : new JSONObject()))
                                .put("authMethods", new JSONArray().put(new JSONObject().put("id", "oauth-personal").put("name", "Google"))));
                        break;
                    case "session/new":
                        if (authRequired) { error(id, -32000, "Authentication required"); break; }
                        String created = "acp-session-" + sessionCounter.incrementAndGet();
                        sessions.put(created, "new");
                        result(id, sessionAnswer(created));
                        break;
                    case "session/load":
                        if (loadFails) { error(id, -32602, "unknown session"); break; }
                        String loaded = params.getString("sessionId");
                        sessions.put(loaded, "loaded");
                        // History replay must not reach the new turn.
                        update(loaded, text("agent_message_chunk", "REPLAYED HISTORY"));
                        result(id, sessionAnswer(loaded));
                        break;
                    case "session/set_config_option": {
                        configSets.add(params);
                        if (configSilent) break;
                        String target = params.getString("sessionId");
                        if (!configIgnored) {
                            if ("model".equals(params.getString("configId"))) sessionModels.put(target, params.getString("value"));
                            else sessionEfforts.put(target, params.getString("value"));
                        }
                        if (configAppliesSilently) break;
                        result(id, configAnswersOptions ? new JSONObject().put("configOptions", configOptions(target)) : new JSONObject());
                        break;
                    }
                    case "session/close":
                        sessions.put(params.getString("sessionId"), "closed");
                        result(id, new JSONObject());
                        break;
                    case "session/cancel":
                        cancels.incrementAndGet();
                        if (writeInFlight) cancelsDuringWrite.incrementAndGet();
                        if ("chatty".equals(promptMode) && pendingPrompt != null) {
                            // Output and a permission request after the client asked to stop, then the confirmation.
                            long confirm = pendingPrompt;
                            pendingPrompt = null;
                            String stopped = promptSession;
                            Thread late = new Thread(() -> {
                                try {
                                    update(stopped, text("agent_message_chunk", "AFTER-CANCEL"));
                                    long ask = ids.incrementAndGet();
                                    send(new JSONObject().put("id", ask).put("method", "session/request_permission").put("params", new JSONObject().put("sessionId", stopped)
                                            .put("toolCall", new JSONObject().put("toolCallId", "late").put("title", "Late action"))
                                            .put("options", new JSONArray().put(new JSONObject().put("optionId", "allow-1").put("kind", "allow_once")))));
                                    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                                    while (!answers.containsKey(ask) && System.nanoTime() < until && alive) Thread.sleep(10);
                                    JSONObject answer = answers.get(ask);
                                    if (answer != null) permissionOutcomes.add(answer.getJSONObject("result").getJSONObject("outcome"));
                                    result(confirm, new JSONObject().put("stopReason", "cancelled"));
                                } catch (Exception lost) { alive = false; }
                            }, "fake-acp-late");
                            late.setDaemon(true);
                            late.start();
                            break;
                        }
                        if (pendingPrompt != null && !"ignore".equals(promptMode)) {
                            result(pendingPrompt, new JSONObject().put("stopReason", "cancelled"));
                            pendingPrompt = null;
                        }
                        break;
                    case "session/prompt":
                        promptSession = params.getString("sessionId");
                        prompts.add(params.getJSONArray("prompt"));
                        JSONArray blocks = params.getJSONArray("prompt");
                        // Scripted by the user's text: the first block that is not a composed context update.
                        String scripted = blocks.getJSONObject(0).optString("text");
                        for (int b = 0; b < blocks.length(); b++) {
                            String candidate = blocks.getJSONObject(b).optString("text");
                            if (!candidate.startsWith("<taku_context_update")) { scripted = candidate; break; }
                        }
                        String prompt = scripted;
                        long promptId = message.getLong("id");
                        promptModels.add(promptSession + "=" + sessionModels.getOrDefault(promptSession, "gemini-3.8-flash"));
                        if (prompt.equals("wait") || prompt.equals("ignore-cancel") || prompt.equals("chatty") || prompt.equals("write-then-wait")) {
                            promptMode = prompt.equals("wait") || prompt.equals("write-then-wait") ? "wait" : prompt.equals("chatty") ? "chatty" : "ignore";
                            pendingPrompt = promptId;
                        }
                        promptStarted.countDown();
                        Thread script = new Thread(() -> runPrompt(promptId, promptSession, prompt), "fake-acp-prompt");
                        script.setDaemon(true);
                        script.start();
                        break;
                    default:
                        if (id != null) error(id, -32601, "Method not found");
                }
            }
        } catch (Exception closed) {
            // The client went away.
        } finally {
            alive = false;
        }
    }

    private volatile String promptMode = "";

    private void runPrompt(long id, String session, String prompt) {
        try {
            switch (prompt) {
                case "stream":
                    update(session, text("agent_thought_chunk", "Planning"));
                    update(session, text("agent_message_chunk", "Hello "));
                    update(session, text("agent_message_chunk", "world"));
                    update(session, new JSONObject().put("sessionUpdate", "tool_call").put("toolCallId", "t1").put("title", "Read file").put("kind", "read").put("status", "pending"));
                    update(session, new JSONObject().put("sessionUpdate", "tool_call_update").put("toolCallId", "t1").put("status", "completed"));
                    update(session, text("agent_message_chunk", "Done."));
                    update("another-session", text("agent_message_chunk", "FOREIGN"));
                    result(id, new JSONObject().put("stopReason", "end_turn"));
                    break;
                case "liveui-edits": {
                    // Live UI auto hot reload: agy's own file tools, the way ACP reports them (paths in the tool_call,
                    // the status in its update), plus calls that must not count.
                    String ws = "/data/haipro/evolve/liveui/workspace/";
                    update(session, new JSONObject().put("sessionUpdate", "tool_call").put("toolCallId", "e1").put("title", "Edit LiveHomeRoot.tsx").put("kind", "edit")
                            .put("status", "pending").put("locations", new JSONArray().put(new JSONObject().put("path", ws + "src/livehome/LiveHomeRoot.tsx").put("line", 3))));
                    update(session, new JSONObject().put("sessionUpdate", "tool_call_update").put("toolCallId", "e1").put("status", "in_progress"));
                    update(session, new JSONObject().put("sessionUpdate", "tool_call_update").put("toolCallId", "e1").put("status", "completed"));
                    // A repeated completed reports nothing again.
                    update(session, new JSONObject().put("sessionUpdate", "tool_call_update").put("toolCallId", "e1").put("status", "completed"));
                    // Antigravity's write tool: no kind, the target in rawInput (TargetFile), all in one completed tool_call.
                    update(session, new JSONObject().put("sessionUpdate", "tool_call").put("toolCallId", "e2").put("title", "write_to_file")
                            .put("status", "completed").put("rawInput", new JSONObject().put("TargetFile", ws + "src/livehome/Weather.tsx").put("CodeContent", "x")));
                    // rawInput.file_path, and a diff content part naming a second file.
                    update(session, new JSONObject().put("sessionUpdate", "tool_call").put("toolCallId", "e3").put("title", "Replace in file").put("kind", "edit")
                            .put("status", "in_progress").put("rawInput", new JSONObject().put("file_path", ws + "src/liveshell/Panel.tsx")));
                    update(session, new JSONObject().put("sessionUpdate", "tool_call_update").put("toolCallId", "e3").put("status", "completed")
                            .put("content", new JSONArray().put(new JSONObject().put("type", "diff").put("path", ws + "src/liveshell/designTokens.ts").put("oldText", "a").put("newText", "b"))));
                    // A read of a workspace file, a failed edit and an edit still in flight never count.
                    update(session, new JSONObject().put("sessionUpdate", "tool_call").put("toolCallId", "r1").put("title", "Read file").put("kind", "read")
                            .put("status", "completed").put("rawInput", new JSONObject().put("path", ws + "src/livehome/LiveHomeRoot.tsx")));
                    update(session, new JSONObject().put("sessionUpdate", "tool_call").put("toolCallId", "f1").put("title", "Edit x").put("kind", "edit")
                            .put("status", "failed").put("rawInput", new JSONObject().put("path", ws + "src/livehome/Broken.tsx")));
                    update(session, new JSONObject().put("sessionUpdate", "tool_call").put("toolCallId", "p1").put("title", "Edit y").put("kind", "edit")
                            .put("status", "in_progress").put("rawInput", new JSONObject().put("Path", ws + "src/livehome/Later.tsx")));
                    // rawInput as a JSON string (some agents send it so).
                    update(session, new JSONObject().put("sessionUpdate", "tool_call").put("toolCallId", "e4").put("title", "Delete file").put("kind", "delete")
                            .put("status", "completed").put("rawInput", new JSONObject().put("path", "/tmp/notes.md").toString()));
                    update(session, text("agent_message_chunk", "Done."));
                    result(id, new JSONObject().put("stopReason", "end_turn"));
                    break;
                }
                case "wait":
                    update(session, text("agent_message_chunk", "Working"));
                    break;
                case "write-then-wait":
                    // A side-effecting tool (ACP kind "edit") in flight until the test releases it, then the
                    // model keeps generating (waits for cancel like "wait").
                    update(session, text("agent_message_chunk", "Editing"));
                    update(session, new JSONObject().put("sessionUpdate", "tool_call").put("toolCallId", "w1").put("title", "Edit notes.md").put("kind", "edit").put("status", "in_progress"));
                    writeInFlight = true;
                    writeStarted.countDown();
                    writeRelease.await();
                    writeInFlight = false;
                    update(session, new JSONObject().put("sessionUpdate", "tool_call_update").put("toolCallId", "w1").put("status", "completed"));
                    update(session, text("agent_message_chunk", " wrote it"));
                    break;
                case "ignore-cancel": case "chatty":
                    break;
                case "permission": {
                    long ask = ids.incrementAndGet();
                    send(new JSONObject().put("id", ask).put("method", "session/request_permission").put("params", new JSONObject().put("sessionId", session)
                            .put("toolCall", new JSONObject().put("toolCallId", "t9").put("title", "Edit notes.md"))
                            .put("options", new JSONArray().put(new JSONObject().put("optionId", "allow-1").put("name", "Allow").put("kind", "allow_once"))
                                    .put(new JSONObject().put("optionId", "reject-1").put("name", "Reject").put("kind", "reject_once")))));
                    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (!answers.containsKey(ask) && System.nanoTime() < until && alive) Thread.sleep(10);
                    JSONObject answer = answers.get(ask);
                    if (answer != null) permissionOutcomes.add(answer.getJSONObject("result").getJSONObject("outcome"));
                    update(session, text("agent_message_chunk", "after permission"));
                    result(id, new JSONObject().put("stopReason", "end_turn"));
                    break;
                }
                case "permission-command": {
                    // A shell command agy wants to run, offering every ACP option kind (allow once first, as agy does).
                    long ask = ids.incrementAndGet();
                    send(new JSONObject().put("id", ask).put("method", "session/request_permission").put("params", new JSONObject().put("sessionId", session)
                            .put("toolCall", new JSONObject().put("toolCallId", "t10").put("title", "rm -f .git/index.lock").put("kind", "execute"))
                            .put("options", new JSONArray().put(new JSONObject().put("optionId", "proceed_once").put("name", "Allow once").put("kind", "allow_once"))
                                    .put(new JSONObject().put("optionId", "proceed_always").put("name", "Always allow").put("kind", "allow_always"))
                                    .put(new JSONObject().put("optionId", "cancel").put("name", "Reject").put("kind", "reject_once")))));
                    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (!answers.containsKey(ask) && System.nanoTime() < until && alive) Thread.sleep(10);
                    JSONObject answer = answers.get(ask);
                    if (answer != null) permissionOutcomes.add(answer.getJSONObject("result").getJSONObject("outcome"));
                    boolean allowed = answer != null && answer.getJSONObject("result").getJSONObject("outcome").optString("optionId").startsWith("proceed");
                    update(session, text("agent_message_chunk", allowed ? "lock removed" : "not run"));
                    result(id, new JSONObject().put("stopReason", "end_turn"));
                    break;
                }
                case "silent-exit":
                    // Dies before reading anything: the prompt never reached the model.
                    destroy();
                    break;
                case "exit":
                    update(session, text("agent_message_chunk", "partial"));
                    Thread.sleep(50);
                    destroy();
                    break;
                default:
                    update(session, text("agent_message_chunk", "echo:" + prompt));
                    result(id, new JSONObject().put("stopReason", "end_turn"));
            }
        } catch (Exception lost) {
            alive = false;
        }
    }
}
