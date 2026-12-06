package org.agentos.lab;

import org.json.JSONArray;
import org.json.JSONObject;

/** The composer's view of the agy session catalog, compiled against the whole production broker. */
public final class AgyAcpChatCatalogTest {
    private static int checks;
    private static void check(boolean ok, String what) { checks++; if (!ok) throw new AssertionError(what); }

    /** P1: a chat task whose conversation ownership cannot be read is failed explicitly, never run on Codex. */
    static void ownershipFailsClosed() throws Exception {
        java.io.File root = java.nio.file.Files.createTempDirectory("agy-ownership").toFile();
        java.io.File damaged = new java.io.File(root, "sessions.json");
        java.nio.file.Files.write(damaged.toPath(), "{broken".getBytes("UTF-8"));
        AgyAcpSessions before = NativeBridge.agySessions;
        NativeBridge.agySessions = new AgyAcpSessions(damaged);
        java.io.File task = new java.io.File(root, "task");
        task.mkdirs();
        TaskBroker.write(new java.io.File(task, "request.json"), new JSONObject().put("id", "task-1").put("prompt", "hello")
                .put("conversationId", "5b8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4a5b").toString());
        TaskBroker.run(task);
        JSONObject state = new JSONObject(TaskBroker.read(new java.io.File(task, "state.json")));
        check(state.getString("state").equals("failed") && state.getString("message").equals(TaskBroker.ownershipUnreadable()), "unreadable ownership fails the task: " + state);
        check(TaskBroker.read(new java.io.File(task, "done")).equals("failed"), "task finished as failed");
        check(CodexAppServer.shared == null, "Codex was never started for it");
        check(TaskBroker.read(damaged).equals("{broken"), "the record is kept for recovery");
        NativeBridge.agySessions = before;
    }

    /** P1: in agy_acp the account view is published from the agy lane, without starting Codex. */
    static void accountWithoutCodex() throws Exception {
        java.io.File root = java.nio.file.Files.createTempDirectory("agy-account").toFile();
        java.io.File previous = ModelConnection.SETTINGS;
        ModelConnection.SETTINGS = new java.io.File(root, "connection.json");
        ModelConnectionFile.write(ModelConnection.SETTINGS, new JSONObject().put("mode", "agy_acp").put("model", "gemini-4-pro").put("codex", "openai"));
        JSONObject answer = AgyAcpChat.control("account/read", new JSONObject());
        JSONObject view = new JSONObject(AgentAccount.snapshot());
        check(answer != null && answer.length() == 0, "account/read answered by the agy lane");
        check(view.getString("kind").equals("agy_acp") && !view.getBoolean("connected"), "agy account view published (checking until the handshake): " + view);
        check(CodexAppServer.shared == null, "no Codex was started to read the agy account");
        ModelConnectionFile.write(ModelConnection.SETTINGS, new JSONObject().put("mode", "openai"));
        check(AgyAcpChat.control("account/read", new JSONObject()) == null, "in openai mode account/read stays with Codex");
        ModelConnection.SETTINGS = previous;
    }

    /** P2: the Taku AI overview reads the connection once, as mode + model only (no Magpie catalog). */
    static void overviewReadsOneSnapshot() throws Exception {
        String bridge = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("system/assistant/src/org/agentos/assistant/SystemAiUiBridge.java")), "UTF-8");
        int start = bridge.indexOf("case \"readSystemAi\""), end = bridge.indexOf("case ", start + 10);
        String overview = bridge.substring(start, end);
        check(overview.split("readConnectionSettings\\(", -1).length == 2, "exactly one connection snapshot in readSystemAi");
        check(!overview.contains("readConnection(") && !bridge.contains("agyModel("), "no second connection read and no full (Magpie catalog) read");
        String guard = bridge.substring(bridge.indexOf("private static void ensureAssistantMode"));
        check(guard.contains("\"settings\"") && !guard.contains("\"read\""), "the assistant-mode guard reads settings only");
        String composer = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("system/assistant/src/org/agentos/assistant/ComposerOptions.kt")), "UTF-8");
        check(composer.contains("put(\"action\", \"settings\")"), "the snapshot uses the broker's settings action");
    }

    /** Phase 2 glue: the MCP tool list is Codex's tool list; a call without a live turn is refused; grants follow the agent process. */
    static void sharedPhoneTools() throws Exception {
        JSONArray codex = PhoneNativeTools.definitions().getJSONObject(0).getJSONArray("tools");
        JSONArray agy = AgyAcpChat.PHONE_TOOLS.tools();
        check(agy.length() == codex.length() && agy.length() > 20, "agy gets every Codex phone tool: " + agy.length() + " vs " + codex.length());
        for (int i = 0; i < codex.length(); i++) {
            JSONObject c = codex.getJSONObject(i), a = agy.getJSONObject(i);
            check(c.getString("name").equals(a.getString("name")) && c.getString("description").equals(a.getString("description"))
                    && c.getJSONObject("inputSchema").similar(a.getJSONObject("inputSchema")), "same name, description and schema: " + c.getString("name"));
        }
        String thread = "6b8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4a5b";
        check(AgyAcpChat.PHONE_TOOLS.bind(thread, new Object()) == null, "no live agy turn: a call binds to nothing (the server refuses it on arrival)");
        java.util.concurrent.CompletableFuture<JSONObject> answer = new java.util.concurrent.CompletableFuture<>();
        AgyAcpChat.PHONE_TOOLS.call(thread, () -> true, "tap", new JSONObject().put("x", 1).put("y", 1), () -> true, answer);
        JSONObject refused = answer.get(5, java.util.concurrent.TimeUnit.SECONDS);
        check(!refused.getBoolean("success") && refused.toString().contains("turn has stopped"), "a binding that is not a runtime turn is refused before any phone action");
        Object process = new Object();
        // Grants go only to registered, live agy conversations (the removal fence fails closed otherwise).
        AgyAcpSessions saved = NativeBridge.agySessions;
        NativeBridge.agySessions = new AgyAcpSessions(new java.io.File(java.nio.file.Files.createTempDirectory("agy-grant").toFile(), "sessions.json"));
        try { AgyAcpChat.HOST.mcpServers(thread, process); throw new AssertionError("granted for an unknown conversation"); }
        catch (java.io.IOException expected) { check(expected.getMessage().equals("AGY_MCP_THREAD_REMOVED"), "no grant for a conversation agy does not own"); }
        NativeBridge.agySessions.registerAgy(thread);
        JSONArray servers = AgyAcpChat.HOST.mcpServers(thread, process);
        NativeBridge.agySessions = saved;
        check(servers.length() == 1 && servers.getJSONObject(0).getString("command").equals(AgyMcpServer.APP_PROCESS)
                && AgyAcpChat.mcp().grants(thread) == 1, "each session open gets one phone-tool grant for its conversation");
        AgyAcpChat.HOST.connectionEnded(process);
        check(AgyAcpChat.mcp().grants(thread) == 0, "the grant ends with its agent process");
        // Background-screen control for an idle agy conversation: proven quiescent without Codex; no steer over ACP.
        JSONObject proof = AgyWorkspace.proof(thread);
        check(proof.getBoolean("verified") && proof.getBoolean("complete") && CodexAppServer.shared == null, "idle agy conversation: stop proof from the agy lane, Codex untouched");
        try {
            AgyWorkspace.dispatch("r", new JSONObject().put("threadId", thread).put("expectedTurnId", "t").put("input", new JSONArray()), false, () -> { throw new AssertionError("guard before refusal"); });
            throw new AssertionError("steer accepted");
        } catch (java.io.IOException expected) { check("WORKSPACE_RUNTIME_BUSY".equals(expected.getMessage()), "a message into a running agy turn is refused (ACP has no steer)"); }
        // The inference child is still exactly [agy, acp]: tools never change the command line.
        check(AgyAcpRuntime.argv(AgyAcpRuntime.Purpose.INFERENCE, AgyAcpPolicy.SYSTEM_BINARY).equals(java.util.List.of(AgyAcpPolicy.SYSTEM_BINARY, "acp")), "argv lock unchanged");
    }

    /** Replaces a static final field (an Android-only path) for this JVM; no production test hook. */
    static void replaceStatic(Class<?> owner, String name, Object value) throws Exception {
        java.lang.reflect.Field singleton = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        sun.misc.Unsafe unsafe = (sun.misc.Unsafe) singleton.get(null);
        java.lang.reflect.Field target = owner.getDeclaredField(name);
        target.get(null);
        unsafe.putObject(unsafe.staticFieldBase(target), unsafe.staticFieldOffset(target), value);
    }

    /** Removal: the fence stops late grants and rebinds; projections go before the binding, which goes last. */
    static void removalOrderAndFence() throws Exception {
        java.io.File root = java.nio.file.Files.createTempDirectory("agy-removal").toFile();
        replaceStatic(AgentViews.class, "ROOT", new java.io.File(root, "agent-view"));
        AgyAcpSessions before = NativeBridge.agySessions;
        AgyAcpSessions sessions = new AgyAcpSessions(new java.io.File(root, "sessions.json"));
        NativeBridge.agySessions = sessions;
        try {
            String archived = "7b8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4a5b", deleted = "8b8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4a5b";
            sessions.registerAgy(archived);
            sessions.registerAgy(deleted);
            Object process = new Object();
            check(AgyAcpChat.HOST.mcpServers(archived, process).length() == 1, "a live conversation gets its grant");
            sessions.markRemoved(archived, "archive");
            try { AgyAcpChat.HOST.mcpServers(archived, process); throw new AssertionError("granted after archive"); }
            catch (java.io.IOException expected) { check(expected.getMessage().equals("AGY_MCP_THREAD_REMOVED"), "a late open gets no grant once removal began"); }
            try { sessions.bindAcpSession(archived, "late-session"); throw new AssertionError("rebound after archive"); }
            catch (java.io.IOException expected) { check(expected.getMessage().equals("THREAD_REMOVED"), "a late open never rebinds an archived conversation"); }
            check(sessions.acpSession(archived).isEmpty() && sessions.removal(archived).equals("archive"), "the archive mark is intact");
            AgyAcpChat.HOST.connectionEnded(process);

            java.io.File projection = new java.io.File(AgentViews.ROOT, deleted + ".json");
            AgentViews.ROOT.mkdirs();
            TaskBroker.write(projection, new JSONObject().put("id", deleted).toString());
            sessions.markRemoved(deleted, "delete");
            AgyAcpChat.forgetRemoved(deleted);
            check(!projection.exists(), "the deleted conversation's projection is removed in the cleanup step");
            check(sessions.agy(deleted) && sessions.removal(deleted).equals("delete"), "its binding stays until the removal is recorded complete (a retry still routes it to agy)");
            AgyAcpChat.forgetBinding(deleted);
            check(!sessions.agy(deleted), "the binding is forgotten only at the very end");

            // A projection that cannot be deleted fails the step (retried) and keeps the binding.
            String stuck = "9b8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4a5b";
            sessions.registerAgy(stuck);
            java.io.File blocked = new java.io.File(AgentViews.ROOT, stuck + ".json");
            blocked.mkdirs();
            java.nio.file.Files.write(new java.io.File(blocked, "child").toPath(), new byte[]{1});
            sessions.markRemoved(stuck, "delete");
            try { AgyAcpChat.forgetRemoved(stuck); throw new AssertionError("undeletable projection ignored"); }
            catch (java.io.IOException expected) { check(expected.getMessage().equals("AGY_PROJECTION_NOT_DELETED"), "a failed projection delete fails the step"); }
            check(sessions.agy(stuck), "and the binding is kept for the retry");
        } finally {
            NativeBridge.agySessions = before;
        }
    }

    /** NativeBridge re-checks an agy call's validity before a card, before an approved action and withdraws its card when it ends. */
    static void phoneCallValidity() throws Exception {
        String thread = "ab8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4a5b", turn = "turn-validity";
        NativeBridge.state.put(thread, new JSONObject().put("activeTurnId", turn));
        NativeBridge.phonePermissions.put(thread, "ask");
        java.util.List<JSONObject> replies = new java.util.concurrent.CopyOnWriteArrayList<>();
        boolean[] valid = {false};
        NativeBridge.Replies sink = new NativeBridge.Replies() {
            public void nativeReply(Object id, JSONObject result) { replies.add(result); }
            public void nativeReject(Object id) { replies.add(new JSONObject().put("rejected", true)); }
            @Override public boolean stillValid() { return valid[0]; }
        };
        JSONObject params = new JSONObject().put("threadId", thread).put("turnId", turn).put("namespace", "taku_phone").put("tool", "tap")
                .put("arguments", new JSONObject().put("x", 1).put("y", 1));
        NativeBridge.phoneCall(sink, "c1", params);
        check(replies.size() == 1 && replies.get(0).toString().contains("turn has stopped") && cards(thread) == 0, "an invalid call is refused before any card");
        valid[0] = true;
        NativeBridge.phoneCall(sink, "c2", params);
        check(cards(thread) == 1, "a valid call in ask mode shows its approval card");
        NativeBridge.withdraw(sink);
        check(cards(thread) == 0, "when the call ends its card is withdrawn");
        NativeBridge.phoneCall(sink, "c3", params);
        String key = null;
        for (java.util.Map.Entry<String, JSONObject> e : NativeBridge.requests.entrySet()) if (thread.equals(e.getValue().getJSONObject("params").optString("threadId"))) key = e.getKey();
        valid[0] = false;
        replies.clear();
        NativeBridge.respond(key, new JSONObject().put("decision", "accept"));
        check(replies.size() == 1 && replies.get(0).toString().contains("turn has stopped"), "an approval arriving after the call's turn ended does not act");
        NativeBridge.state.remove(thread);
        NativeBridge.phonePermissions.remove(thread);
    }

    static int cards(String thread) {
        int n = 0;
        for (JSONObject q : NativeBridge.requests.values()) if (q.optJSONObject("params") != null && thread.equals(q.getJSONObject("params").optString("threadId"))) n++;
        return n;
    }

    public static void main(String[] args) throws Exception {
        removalOrderAndFence();
        phoneCallValidity();
        check(AgyAcpChat.failureMessage("AGY_IMAGES_TOO_LARGE").contains("too large"), "a clear message for an over-budget turn");
        sharedPhoneTools();
        JSONArray models = new JSONArray().put(new JSONObject().put("id", "gemini-3.8-flash").put("name", "Gemini 3.8 Flash"))
                .put(new JSONObject().put("id", "gemini-4-pro").put("name", "Gemini 4 Pro"));
        JSONArray efforts = new JSONArray().put(new JSONObject().put("id", "low").put("name", "Low")).put(new JSONObject().put("id", "high").put("name", "High"));
        JSONArray rows = AgyAcpChat.composerCatalog(models, efforts, "gemini-4-pro", "high");
        check(rows.length() == 2, "one composer row per offered model");
        JSONObject pro = rows.getJSONObject(1);
        check(pro.getString("model").equals("gemini-4-pro") && pro.getString("displayName").equals("Gemini 4 Pro") && pro.getBoolean("isDefault"), "configured model is the default");
        check(!rows.getJSONObject(0).getBoolean("isDefault"), "only one default");
        check(pro.getJSONArray("supportedReasoningEfforts").getJSONObject(1).getString("reasoningEffort").equals("high") && pro.getString("defaultReasoningEffort").equals("high"), "thinking levels in the composer's shape");
        JSONArray fallback = AgyAcpChat.composerCatalog(new JSONArray(), new JSONArray(), "gemini-3.8-flash", "");
        check(fallback.length() == 1 && fallback.getJSONObject(0).getBoolean("isDefault") && !fallback.getJSONObject(0).has("defaultReasoningEffort"), "before the first handshake the configured model is listed");
        check(AgyAcpChat.composerCatalog(new JSONArray(), null, "", "").length() == 0, "nothing known, nothing listed");
        check(AgyAcpChat.composerCatalog(models, null, "gone", "").getJSONObject(0).getBoolean("isDefault"), "an unoffered configured model falls back to the first");

        check(AgyAcpChat.pick(models, "gemini-4-pro").equals("gemini-4-pro"), "offered model kept");
        check(AgyAcpChat.pick(models, "gpt-5").isEmpty(), "a Codex model from the composer never reaches agy");
        check(AgyAcpChat.pick(null, "gemini-4-pro").isEmpty() && AgyAcpChat.pick(models, "").isEmpty(), "no catalog or no pick: the session's own model");
        for (String code : new String[]{"AGY_SIGN_IN_REQUIRED", "AGY_TURN_TIMEOUT", "AGY_STOP_UNCONFIRMED", "AGY_MODEL_UNAVAILABLE", "AGY_BINARY_UNTRUSTED", "", null}) {
            String message = AgyAcpChat.failureMessage(code);
            check(!message.isEmpty() && !message.toLowerCase().contains("magpie") && !message.toLowerCase().contains("codex"), "failure message for " + code + " names neither Magpie nor Codex");
        }
        check(AgyAcpChat.failureMessage("AGY_SIGN_IN_REQUIRED").contains("Sign in"), "sign-in guidance");
        ownershipFailsClosed();
        accountWithoutCodex();
        overviewReadsOneSnapshot();
        System.out.println("AgyAcpChatCatalogTest: " + checks + " checks passed (whole broker compiled)");
    }
}
