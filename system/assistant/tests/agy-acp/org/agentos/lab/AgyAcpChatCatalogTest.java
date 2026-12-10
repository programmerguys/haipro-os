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

    /** P1: the account view is published from the agy lane, without starting Codex (also for older records). */
    static void accountWithoutCodex() throws Exception {
        java.io.File root = java.nio.file.Files.createTempDirectory("agy-account").toFile();
        java.io.File previous = ModelConnection.SETTINGS;
        ModelConnection.SETTINGS = new java.io.File(root, "connection.json");
        ModelConnectionFile.write(ModelConnection.SETTINGS, new JSONObject().put("mode", "agy_acp").put("model", "gemini-4-pro"));
        JSONObject answer = AgyAcpChat.control("account/read", new JSONObject());
        JSONObject view = new JSONObject(AgentAccount.snapshot());
        check(answer != null && answer.length() == 0, "account/read answered by the agy lane");
        check(view.getString("kind").equals("agy_acp") && !view.getBoolean("connected"), "agy account view published (checking until the handshake): " + view);
        check(CodexAppServer.shared == null, "no Codex was started to read the agy account");
        ModelConnectionFile.write(ModelConnection.SETTINGS, new JSONObject().put("mode", "openai"));
        check(AgyAcpChat.control("account/read", new JSONObject()) != null, "an older openai record still answers account/read from the agy lane");
        ModelConnection.SETTINGS = previous;
    }

    /** The Taku AI overview reads the broker's System AI state once and never a connection catalog. */
    static void overviewReadsOneSnapshot() throws Exception {
        String bridge = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("system/assistant/src/org/agentos/assistant/SystemAiUiBridge.java")), "UTF-8");
        int start = bridge.indexOf("case \"readSystemAi\""), end = bridge.indexOf("case ", start + 10);
        String overview = bridge.substring(start, end);
        check(overview.split("systemAi\\(\"read\"\\)", -1).length == 2, "exactly one System AI read in readSystemAi");
        check(!overview.contains("readConnection") && !bridge.contains("agyModel("), "no connection read in the overview");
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


    static java.io.File queued(java.io.File tasks, long id, JSONObject request, boolean ready) throws Exception {
        java.io.File dir = new java.io.File(tasks, Long.toString(id));
        dir.mkdirs();
        TaskBroker.write(new java.io.File(dir, "request.json"), request.put("id", Long.toString(id)).toString());
        if (ready) TaskBroker.write(new java.io.File(dir, "ready"), "");
        return dir;
    }

    /**
     * Live steer on the broker side: a turn yields only for a continuation that is really queued for it, and the
     * continuations queued right behind each other fold into one turn in strict FIFO order. Background work
     * (proactive events, Bot triggers, sessions/send: none carries steerOf) is never folded and never jumped.
     */
    static void steerContinuations() throws Exception {
        java.io.File tasks = java.nio.file.Files.createTempDirectory("agy-steer-tasks").toFile();
        String thread = "5b8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4a60", other = "5b8e6f9a-1c2d-4e5f-8a9b-0c1d2e3f4a61";
        queued(tasks, 100, new JSONObject().put("prompt", "first steer").put("conversationId", thread).put("steerOf", "turn-0"), true);
        queued(tasks, 101, new JSONObject().put("prompt", "other chat").put("conversationId", other).put("steerOf", "turn-0"), true);
        java.io.File attachments = new java.io.File(tasks.getParentFile(), "steer-attachments-" + System.nanoTime() + "/composer-attachments");
        attachments.mkdirs();
        java.io.File photo = new java.io.File(attachments, "1b9d6bcd-bbfd-4b2d-9b5d-ab8dfbbd4bed");
        java.nio.file.Files.write(photo.toPath(), new byte[]{1, 2, 3});
        queued(tasks, 102, new JSONObject().put("prompt", "second steer").put("conversationId", thread).put("steerOf", "turn-0")
                .put("attachments", new JSONArray().put(new JSONObject().put("name", "menu.jpg").put("path", photo.getPath()).put("mime", "image/jpeg"))), true);
        queued(tasks, 103, new JSONObject().put("prompt", "third steer").put("conversationId", thread).put("steerOf", "turn-0"), true);
        queued(tasks, 104, new JSONObject().put("prompt", "a proactive event").put("conversationId", thread).put("eventWake", true), true);
        queued(tasks, 105, new JSONObject().put("prompt", "late steer behind the event").put("conversationId", thread).put("steerOf", "turn-0"), true);
        queued(tasks, 99, new JSONObject().put("prompt", "older").put("conversationId", thread).put("steerOf", "turn-0"), true);
        java.util.List<java.io.File> folded = AgyAcpChat.steerFollowers(tasks, "100", thread, "turn-0");
        check(folded.size() == 2 && folded.get(0).getName().equals("102") && folded.get(1).getName().equals("103"),
                "FIFO: the next steers of this turn fold in, other chats are skipped, an older task is never taken: " + folded);
        check(!folded.contains(new java.io.File(tasks, "105")), "nothing jumps the queued proactive event (strict FIFO, background never folded)");
        check(AgyAcpChat.steerFollowers(tasks, "104", thread, "").isEmpty(), "a background task (no steerOf) folds nothing");
        check(AgyAcpChat.steerFollowers(tasks, "100", thread, "turn-9").isEmpty(), "steers of another turn are not folded");
        new java.io.File(new java.io.File(tasks, "103"), "cancel").createNewFile();
        check(AgyAcpChat.steerFollowers(tasks, "100", thread, "turn-0").size() == 1, "a cancelled steer ends the run and is never sent");
        JSONArray content = AgyAcpChat.followerInput(new java.io.File(tasks, "102"), new JSONObject(TaskBroker.read(new java.io.File(new java.io.File(tasks, "102"), "request.json"))), attachments);
        check(content.getJSONObject(0).getString("text").equals("second steer") && content.getJSONObject(1).getString("type").equals("localImage")
                && content.getJSONObject(1).getString("path").endsWith("1b9d6bcd-bbfd-4b2d-9b5d-ab8dfbbd4bed"),
                "a folded steer keeps its own attachments: " + content);

        // A broker restart re-attaching the carrier's turn: the steers folded into it are found by their carrier
        // (runtime-info.carrierTaskId) so they are kept running and settled with it, never failed or re-run.
        java.io.File carried = java.nio.file.Files.createTempDirectory("agy-steer-carried").toFile();
        queued(carried, 400, new JSONObject().put("prompt", "carrier").put("conversationId", thread), true);
        for (long id : new long[]{403, 401, 402}) {
            java.io.File dir = queued(carried, id, new JSONObject().put("prompt", "steer " + id).put("conversationId", thread).put("steerOf", "turn-0"), true);
            TaskBroker.write(new java.io.File(dir, "runtime-info.json"), new JSONObject().put("carrierTaskId", id == 402 ? "399" : "400").toString());
        }
        TaskBroker.write(new java.io.File(new java.io.File(carried, "403"), "done"), "completed");
        check(AgyAcpChat.carrierOf(new java.io.File(carried, "401")).equals("400") && AgyAcpChat.carrierOf(new java.io.File(carried, "400")).isEmpty(),
                "a folded steer names its carrier; the carrier itself has none");
        java.util.List<java.io.File> folds = AgyAcpChat.carriedBy(carried, "400");
        check(folds.size() == 1 && folds.get(0).getName().equals("401"), "only this carrier's unfinished folded steers: " + folds);
        TaskBroker.write(new java.io.File(new java.io.File(carried, "401"), "runtime-info.json"), new JSONObject().put("carrierTaskId", "../400").toString());
        check(AgyAcpChat.carrierOf(new java.io.File(carried, "401")).isEmpty(), "a malformed carrier id is ignored");

        // turn/yield is refused unless its continuation is queued for exactly that turn.
        check(AgyAcpChat.continuationQueued(tasks, "100", thread, "turn-0"), "a queued continuation of the turn");
        check(!AgyAcpChat.continuationQueued(tasks, "100", thread, "turn-1"), "not for another turn");
        check(!AgyAcpChat.continuationQueued(tasks, "100", other, "turn-0"), "not for another conversation");
        check(!AgyAcpChat.continuationQueued(tasks, "104", thread, "turn-0"), "a background event is no continuation");
        check(!AgyAcpChat.continuationQueued(tasks, "103", thread, "turn-0"), "a cancelled one is not");
        check(!AgyAcpChat.continuationQueued(tasks, "777", thread, "turn-0"), "a missing task is not");
        queued(tasks, 106, new JSONObject().put("prompt", "unpublished").put("conversationId", thread).put("steerOf", "turn-0"), false);
        check(!AgyAcpChat.continuationQueued(tasks, "106", thread, "turn-0"), "an unpublished (not ready) task is not");
        TaskBroker.write(new java.io.File(new java.io.File(tasks, "100"), "done"), "completed");
        check(!AgyAcpChat.continuationQueued(tasks, "100", thread, "turn-0"), "nor a finished one");
        // A background task queued before the steer would take the lane if the turn yielded: no yield then.
        java.io.File lane = java.nio.file.Files.createTempDirectory("agy-steer-ahead").toFile();
        java.io.File runningDir = queued(lane, 300, new JSONObject().put("prompt", "the running turn").put("conversationId", thread), true);
        TaskBroker.write(new java.io.File(runningDir, "state.json"), new JSONObject().put("state", "running").toString());
        queued(lane, 302, new JSONObject().put("prompt", "steer").put("conversationId", thread).put("steerOf", "turn-0"), true);
        check(!AgyAcpChat.queuedAhead(lane, "302", thread, "turn-0"), "only the running turn's own task is ahead: the steer may yield it");
        queued(lane, 301, new JSONObject().put("prompt", "a Bot trigger").put("conversationId", thread).put("eventWake", true), true);
        check(AgyAcpChat.queuedAhead(lane, "302", thread, "turn-0"), "a queued Bot/proactive task ahead: never yield the user's turn to it");
        queued(lane, 299, new JSONObject().put("prompt", "earlier steer").put("conversationId", thread).put("steerOf", "turn-0"), true);
        new java.io.File(new java.io.File(lane, "301"), "cancel").createNewFile();
        check(!AgyAcpChat.queuedAhead(lane, "302", thread, "turn-0"), "an earlier steer of the same turn (or a cancelled task) is not in the way");
        // The live handler refuses before touching any runtime when the continuation is not there.
        try {
            AgyAcpChat.yieldTo(new JSONObject().put("threadId", thread).put("expectedTurnId", "turn-0").put("taskId", "999999"));
            check(false, "yield without a continuation must be refused");
        } catch (java.io.IOException refused) {
            check("STEER_CONTINUATION_MISSING".equals(refused.getMessage()), "refused as STEER_CONTINUATION_MISSING: " + refused.getMessage());
        }
        check(AgyAcpChat.failureMessage("") != null && AgyAcpRuntime.STEERED.equals("steered"), "steered stop reason");

        // Boundary: only the user's own composer steer (ComposerDelivery) marks a continuation. Background
        // producers (proactive events, Bot triggers, sessions/send, the supervisor pulse, the -1 page gateway
        // steer) never write steerOf, so they stay queued after the active turn and never yield or fold into it.
        for (String producer : new String[]{"ProactiveEventJobs", "ProactiveEvents", "ProactiveEventBus", "BotEventTriggerRouter",
                "SessionDirectory", "SupervisorPulseScheduler", "HaiproControl", "TaskBroker", "NativeBridge"}) {
            String source = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("system/assistant/broker/org/agentos/lab/" + producer + ".java")), "UTF-8");
            check(!source.contains("steerOf"), producer + " never marks a task as a live-steer continuation");
        }
        String gateway = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("system/assistant/src/org/agentos/assistant/AgentGatewayProvider.kt")), "UTF-8");
        check(!gateway.contains("steerOf") && !gateway.contains("turn/yield"), "the gateway's own steer action (Home, live memory) never yields a turn");
        String composer = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("system/assistant/src/org/agentos/assistant/ComposerDelivery.kt")), "UTF-8");
        check(composer.indexOf("rpcSync(\"turn/yield\"") > composer.indexOf("services.submissions.steer("), "the yield is asked only after the continuation was durably published");
    }

    public static void main(String[] args) throws Exception {
        steerContinuations();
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
            check(!message.isEmpty() && !message.toLowerCase().contains("codex"), "failure message for " + code + " does not name Codex");
        }
        check(AgyAcpChat.failureMessage("AGY_SIGN_IN_REQUIRED").contains("Sign in"), "sign-in guidance");
        ownershipFailsClosed();
        accountWithoutCodex();
        overviewReadsOneSnapshot();
        System.out.println("AgyAcpChatCatalogTest: " + checks + " checks passed (whole broker compiled)");
    }
}
