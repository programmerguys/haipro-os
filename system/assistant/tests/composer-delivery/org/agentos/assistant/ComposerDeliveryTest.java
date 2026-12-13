package org.agentos.assistant;

import android.content.Context;
import android.content.SharedPreferences;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

public final class ComposerDeliveryTest {
    public static void main(String[] args) throws Exception {
        Path files = Files.createTempDirectory("composer-steer");
        try {
            testAuthorOrigin(files);
            for (boolean active : new boolean[]{true, false}) testSteer(files, active, false);
            testSteer(files, true, true);
            for (String route : new String[]{"codex", "agy", "agy-ended", "agy-behind", "t3", "ended", "codex-race"}) testSteerMode(files, route);
            for (boolean agy : new boolean[]{true, false}) testConsecutiveSteers(files, agy);
            for (String route : new String[]{"codex", "agy", "t3", "ended"}) testWakeScreenshotSteer(files, route);
        } finally {
            try (var paths = Files.walk(files)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
        System.out.println("PASS ComposerDeliveryTest");
    }

    private static void permission(Context context, String thread, String mode) throws Exception {
        ComposerOptions.call(context, AgentGatewayProtocol.COMPOSER_OPTIONS_WRITE, new JSONObject()
                .put("threadId", thread).put("options", new JSONObject().put("permissionMode", mode)));
    }

    private static void testAuthorOrigin(Path files) throws Exception {
        Path root = TaskRuntime.ROOT.toPath(), task = Files.createDirectories(root.resolve("tasks/123"));
        Path epoch = root.resolve("local-author.epoch"), origin = task.resolve("local-author.origin");
        String key = UUID.randomUUID().toString();
        AtomicReference<JSONObject> engineState = new AtomicReference<>();
        // The test TaskRequests calls beforePublish("123") instead of writing a task.
        try {
            NativeClient.transport = request -> {
                if ("state".equals(request.getString("op"))) return engineState.get();
                return switch (request.getString("method")) {
                    case "model/list" -> new JSONObject().put("data", new JSONArray().put(new JSONObject().put("model", "group/current")));
                    case "thread/read" -> new JSONObject().put("thread", new JSONObject().put("id", request.getJSONObject("params").getString("threadId")));
                    default -> throw new AssertionError("unexpected transport method");
                };
            };
            for (String route : new String[]{"disabled", "thirdParty", "t3", "codex", "boundAgy", "attachment", "plugin", "noKey", "proofFailure", "owner"}) {
                boolean otherEngine = java.util.Set.of("t3", "codex", "boundAgy").contains(route);
                engineState.set(new JSONObject().put("ready", true).put("runtime", otherEngine ? route : "agy")
                        .put("localAuthorTarget", !otherEngine && !route.equals("disabled")));
                if (route.equals("noKey")) Files.deleteIfExists(epoch);
                else if (!route.equals("disabled")) Files.writeString(epoch, key);
                Context ctx = new Context(files.toFile());
                SharedPreferences prefs = ctx.getSharedPreferences("agent-settings", Context.MODE_PRIVATE);
                check(prefs.edit().putString("modelConnectionMode", "agy_acp").commit(), "owner connection");
                String thread = UUID.randomUUID().toString();
                String revision = ComposerState.write(prefs, thread, "", "example").getString("revision");
                JSONObject input = new JSONObject().put("action","sendMessage").put("threadId", thread)
                        .put("requestId", UUID.randomUUID().toString()).put("revision", revision)
                        .put("attachmentIds", new JSONArray());
                if (route.equals("plugin")) {
                    String changed = ComposerState.addPlugin(prefs, thread, revision, new JSONObject()
                            .put("id", "p.one").put("name", "One").put("tools", new JSONArray())).getString("revision");
                    input.put("revision", changed).put("pluginIds", new JSONArray().put("p.one"));
                }
                if (route.equals("attachment")) {
                    String file = UUID.randomUUID().toString();
                    String changed = ComposerState.addAttachment(prefs, thread, revision, new JSONObject()
                            .put("path", "/fixture/" + file).put("name", "notes.txt")
                            .put("mime", "text/plain").put("size", 9)).getString("revision");
                    input.put("revision", changed).put("attachmentIds", new JSONArray().put(file));
                }
                Files.deleteIfExists(task.resolve("ready"));
                Files.writeString(task.resolve("request.json"), new JSONObject().put("id", "123")
                        .put("conversationId", thread).put("composerRequestId", input.getString("requestId"))
                        .put("prompt", "example").toString());
                if ("proofFailure".equals(route)) TaskRequests.beforeWrite = (file, ignored) -> {
                    if (origin.equals(file.toPath())) throw new IllegalStateException("proof storage unavailable");
                };
                JSONObject receipt;
                try {
                    receipt = ComposerDelivery.call(ctx, AgentGatewayProtocol.COMPOSER_SUBMIT, input, !route.equals("thirdParty"));
                } finally { TaskRequests.beforeWrite = null; }
                if ("noKey".equals(route) || "proofFailure".equals(route)) {
                    String expected = "noKey".equals(route) ? "notSent" : "deliveryUnknown";
                    check(expected.equals(receipt.getString("state")) && !Files.exists(origin)
                            && !Files.exists(task.resolve("ready")), "never publish unsigned local text " + route);
                    continue;
                }
                Files.writeString(task.resolve("ready"), "1");
                check("queued".equals(receipt.getString("state")), "published " + route);
                check(!receipt.toString().contains(key) && !TaskRequests.publishedOptions.toString().contains(key), "no key disclosure");
                check(Files.exists(origin) == route.equals("owner"), "origin for " + route);
                Path policy = root.resolve("local-author-policy").resolve(thread);
                if (!route.equals("owner")) {
                    if (!otherEngine) check(!Files.exists(policy), "no grant on " + route);
                    Files.writeString(epoch, key);
                    engineState.set(new JSONObject().put("ready", true).put("localAuthorTarget", true));
                    JSONObject retry = ComposerDelivery.call(ctx, AgentGatewayProtocol.COMPOSER_SUBMIT, input, true);
                    check("queued".equals(retry.getString("state")) && !Files.exists(origin),
                            "even an owner retry cannot grant an old " + route + " request");
                    continue;
                }
                String version = Files.readString(policy);
                var mac = javax.crypto.Mac.getInstance("HmacSHA256");
                mac.init(new javax.crypto.spec.SecretKeySpec(key.getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
                mac.update(Files.readAllBytes(policy));
                String expected = java.util.Base64.getEncoder().encodeToString(mac.doFinal(Files.readAllBytes(task.resolve("request.json"))));
                check(expected.equals(Files.readString(origin)), "MAC over permission version and exact task payload");
                permission(ctx, thread, "full");
                check(version.equals(Files.readString(policy)), "no-op effective permission preserves live turn");
                String other = UUID.randomUUID().toString();
                check(LocalAuthorOrigin.INSTANCE.capture(other) != null, "second independent grant");
                Path otherFile = policy.resolveSibling(other);
                String otherVersion = Files.readString(otherFile);
                permission(ctx, thread, "readOnly");
                check(!Files.exists(policy) && otherVersion.equals(Files.readString(otherFile)), "revoke just the changed thread");
                permission(ctx, thread, "full");
                check(!Files.exists(policy), "restoring full cannot renew a queued authorization");
                check(LocalAuthorOrigin.INSTANCE.capture(thread) != null && !version.equals(Files.readString(policy)),
                        "a new send receives a fresh permission version");
                LocalAuthorOrigin.INSTANCE.revoke(null, target -> !thread.equals(target));
                check(Files.exists(policy) && !Files.exists(otherFile), "global change affects inherited permissions only");
                Files.deleteIfExists(policy);
            }
        } finally {
            Files.deleteIfExists(origin);
            Files.deleteIfExists(epoch);
            Files.deleteIfExists(task.resolve("request.json"));
            Files.deleteIfExists(task.resolve("ready"));
            Files.deleteIfExists(task);
        }
    }

    /**
     * [queues]: the conversation runs on a broker lane (agy, the T3 Engine) that takes no input mid-turn, and
     * an earlier task of it is still running. The steer becomes its next task at once: no turn/steer, no
     * waiting for the turn (which used to spin ~5 s and then refuse as THREAD_QUEUED / time out as unknown).
     */
    private static void testSteer(Path files, boolean active, boolean queues) throws Exception {
        Context context = new Context(files.toFile());
        SharedPreferences prefs = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE);
        check(prefs.edit().putString("modelConnectionMode", "agy_acp").commit(), "select the Gemini connection");
        String thread = UUID.randomUUID().toString();
        String text = "What is on the menu?";
        Path image = Files.createDirectories(files.resolve("composer-attachments")).resolve("menu.jpg");
        JSONObject scan = new JSONObject().put("menuText", "Curry 12").put("dishes", new JSONArray());
        JSONObject photo = new JSONObject().put("name", "Scanned menu.jpg").put("path", image.toString())
                .put("mime", "image/jpeg").put("menuContext", scan);
        String revision = ComposerState.write(prefs, thread, "", text).getString("revision");
        revision = ComposerState.addAttachment(prefs, thread, revision, photo).getString("revision");
        JSONObject input = new JSONObject().put("action", "steer").put("threadId", thread).put("expectedTurnId", "turn-a")
                .put("requestId", UUID.randomUUID().toString()).put("revision", revision).put("attachmentIds", new JSONArray().put("menu.jpg"));
        var steerParams = new AtomicReference<JSONObject>();
        NativeClient.transport = request -> {
            if ("state".equals(request.getString("op"))) {
                JSONObject state = new JSONObject().put("ready", true).put("activeTurnId", active ? "turn-a" : "");
                return queues ? state.put("followUps", "queue").put("steer", "queue") : state;
            }
            JSONObject params = request.getJSONObject("params");
            return switch (request.getString("method")) {
                case "model/list" -> new JSONObject().put("data", new JSONArray().put(new JSONObject().put("model", "group/current")));
                case "thread/read" -> new JSONObject().put("thread", new JSONObject().put("id", params.getString("threadId")));
                case "turn/steer" -> {
                    steerParams.set(params);
                    yield new JSONObject().put("turnId", "turn-a");
                }
                default -> throw new AssertionError(request);
            };
        };
        TaskRequests.publishedOptions = null;
        Files.deleteIfExists(image);
        JSONObject denied = ComposerDelivery.call(context, AgentGatewayProtocol.COMPOSER_SUBMIT, input);
        check("notSent".equals(denied.getString("state")) && "ATTACHMENT_UNAVAILABLE".equals(denied.getString("code")), "missing attachment receipt");
        check(ComposerState.INSTANCE.pendingRequestIds(prefs).isEmpty(), "missing file releases pending submission");
        check(steerParams.get() == null && TaskRequests.publishedOptions == null, "missing files cannot steer or publish");

        Files.write(image, new byte[]{1});
        input.put("requestId", UUID.randomUUID().toString());
        if (queues) {
            // The turn's own task is still running (ready, not done): a plain send would be THREAD_QUEUED.
            Path running = Files.createDirectories(TaskRuntime.TASKS.toPath().resolve("41"));
            Files.write(running.resolve("ready"), new byte[0]);
            check(context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE).edit().putString("task-" + thread, "41").commit(), "record the running task");
        }
        long started = System.nanoTime();
        JSONObject receipt = ComposerDelivery.call(context, AgentGatewayProtocol.COMPOSER_SUBMIT, input);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;
        check("accepted".equals(receipt.getString("state")), "next submission succeeds after replacing the attachment");
        if (queues) {
            check(steerParams.get() == null, "a lane runtime is never asked to steer");
            check(receipt.getJSONObject("result").getBoolean("queuedAfterTurn") && receipt.getString("taskId").matches("[0-9]+"), "queued as the next task: " + receipt);
            check(elapsedMs < 2_000, "acknowledged at once, not after waiting for the turn: " + elapsedMs + " ms");
            check(TaskRequests.publishedOptions.getJSONArray("attachments").getJSONObject(0).similar(photo), "the queued task carries the photo");
        } else if (active) {
            JSONObject params = steerParams.get();
            check(params.getString("expectedTurnId").equals("turn-a") && TaskRequests.publishedOptions == null, "steer the active turn");
            JSONArray content = params.getJSONArray("input");
            check(content.getJSONObject(0).getString("text").equals(text)
                    && content.getJSONObject(1).getString("path").equals(image.toFile().getCanonicalPath()), "steer carries speech and photo");
            JSONObject menu = params.getJSONObject("additionalContext").getJSONObject("taku-menu-photo-1");
            check(menu.getString("kind").equals("untrusted") && new JSONObject(menu.getString("value")).similar(scan), "steer carries menu data");
        } else {
            check(steerParams.get() == null && receipt.getJSONObject("result").getBoolean("queuedAfterTurn"), "changed turn publishes instead");
            check("group/current".equals(TaskRequests.publishedOptions.getString("model")), "published task uses the current assistant route");
            check(TaskRequests.publishedOptions.getJSONArray("attachments").getJSONObject(0).similar(photo), "published task retains the original menu photo and scan");
        }
    }

    /**
     * The steer route each runtime really supports, end to end through ComposerDelivery, with a photo attached:
     * codex → native turn/steer (live); agy → durable continuation task (steerOf) + turn/yield (boundary);
     * agy whose turn ends as the yield arrives → that task is simply the next turn (newTurn), no loss;
     * T3 → queued with its reason and never a yield; a turn already over → newTurn; Codex answering
     * "no active turn to steer" → newTurn. A replay of the same requestId never publishes or yields again.
     */
    private static void testSteerMode(Path files, String route) throws Exception {
        Context context = new Context(files.toFile());
        SharedPreferences prefs = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE);
        String thread = UUID.randomUUID().toString();
        String text = "Use the blue one instead";
        Path image = Files.createDirectories(files.resolve("composer-attachments")).resolve("blue.jpg");
        Files.write(image, new byte[]{7});
        JSONObject photo = new JSONObject().put("name", "blue.jpg").put("path", image.toString()).put("mime", "image/jpeg");
        String revision = ComposerState.write(prefs, thread, "", text).getString("revision");
        revision = ComposerState.addAttachment(prefs, thread, revision, photo).getString("revision");
        JSONObject input = new JSONObject().put("action", "steer").put("threadId", thread).put("expectedTurnId", "turn-a")
                .put("requestId", UUID.randomUUID().toString()).put("revision", revision).put("attachmentIds", new JSONArray().put("blue.jpg"));
        var steers = new java.util.concurrent.atomic.AtomicInteger();
        var yields = new java.util.ArrayList<JSONObject>();
        boolean lane = route.startsWith("agy") || route.equals("t3");
        NativeClient.transport = request -> {
            if ("state".equals(request.getString("op"))) {
                JSONObject state = new JSONObject().put("ready", true).put("activeTurnId", route.equals("ended") || route.equals("codex-race") && steers.get() > 0 ? "" : "turn-a");
                if (lane) state.put("followUps", "queue").put("steer", route.equals("t3") ? "queue" : "boundary");
                return state;
            }
            JSONObject params = request.getJSONObject("params");
            return switch (request.getString("method")) {
                case "model/list" -> new JSONObject().put("data", new JSONArray().put(new JSONObject().put("model", "group/current")));
                case "thread/read" -> new JSONObject().put("thread", new JSONObject().put("id", params.getString("threadId")));
                case "turn/steer" -> {
                    steers.incrementAndGet();
                    check(params.getJSONArray("input").getJSONObject(1).getString("path").equals(image.toFile().getCanonicalPath()), "live steer carries the photo");
                    if (route.equals("codex-race")) throw new AgentGatewaySubmissions.SteerNotSubmitted();
                    yield new JSONObject().put("turnId", "turn-a");
                }
                case "turn/yield" -> {
                    yields.add(params);
                    if (route.equals("agy-ended")) throw new java.io.IOException("TURN_CHANGED");
                    if (route.equals("agy-behind")) throw new java.io.IOException("STEER_BEHIND_QUEUE");
                    yield new JSONObject().put("steerMode", "boundary").put("waitingFor", new JSONArray().put("Edit notes.md"));
                }
                default -> throw new AssertionError(request);
            };
        };
        TaskRequests.publishedOptions = null;
        JSONObject receipt = ComposerDelivery.call(context, AgentGatewayProtocol.COMPOSER_SUBMIT, input);
        check("accepted".equals(receipt.getString("state")), route + ": accepted, never QUEUED or busy: " + receipt);
        JSONObject result = receipt.getJSONObject("result");
        String mode = result.optString("steerMode");
        switch (route) {
            case "codex" -> check(mode.equals("live") && steers.get() == 1 && TaskRequests.publishedOptions == null && yields.isEmpty(), "codex steers natively: " + receipt);
            case "agy" -> {
                check(mode.equals("boundary") && steers.get() == 0 && result.getBoolean("queuedAfterTurn"), "agy: continuation + boundary yield: " + receipt);
                check("turn-a".equals(TaskRequests.publishedOptions.getString("steerOf")), "the continuation names the turn it redirects");
                check(yields.size() == 1 && yields.get(0).getString("taskId").equals(receipt.getString("taskId")) && yields.get(0).getString("expectedTurnId").equals("turn-a"),
                        "yield asked only after the continuation was published, for that task and turn: " + yields);
                check(result.getJSONArray("waitingFor").getString(0).equals("Edit notes.md"), "the receipt says what the yield waits for");
            }
            case "agy-ended" -> check(mode.equals("newTurn") && "TURN_ENDED".equals(result.getString("steerFallbackReason")) && yields.size() == 1
                    && TaskRequests.publishedOptions != null, "the turn ended as the yield came: the published continuation is the next turn: " + receipt);
            case "agy-behind" -> check(mode.equals("queued") && "BEHIND_QUEUED_TASK".equals(result.getString("steerFallbackReason")) && yields.size() == 1,
                    "a background task queued first keeps its place; the steer is honestly queued: " + receipt);
            case "t3" -> check(mode.equals("queued") && "RUNTIME_NO_MIDTURN_INPUT".equals(result.getString("steerFallbackReason")) && yields.isEmpty()
                    && steers.get() == 0 && !TaskRequests.publishedOptions.has("steerOf"), "T3: honestly queued, nothing stopped: " + receipt);
            case "ended", "codex-race" -> check(mode.equals("newTurn") && "TURN_ENDED".equals(result.getString("steerFallbackReason"))
                    && TaskRequests.publishedOptions != null && !TaskRequests.publishedOptions.has("steerOf") && yields.isEmpty(), route + ": a normal new turn: " + receipt);
            default -> throw new AssertionError(route);
        }
        if (TaskRequests.publishedOptions != null)
            check(TaskRequests.publishedOptions.getJSONArray("attachments").getJSONObject(0).similar(photo), route + ": the published task keeps the photo");
        check(Files.isRegularFile(image), route + ": the attachment is not deleted by the steer");
        // Idempotent: the same requestId replays the recorded receipt (same mode) through the receipt fence;
        // none of its callbacks (preflight, steer, publish) may run again.
        int steered = steers.get(), yielded = yields.size();
        JSONObject replay = AgentGatewaySubmissions.get(files.toFile()).steer(input.getString("requestId"), thread, "turn-a", text,
                () -> { throw new AssertionError(route + ": replay ran the preflight"); },
                () -> { throw new AssertionError(route + ": replay steered again"); },
                new AgentGatewaySubmissions.Fallback() {
                    public void check() { throw new AssertionError(route + ": replay checked a fallback"); }
                    public String publish(TaskRequests.BeforePublish before) { throw new AssertionError(route + ": replay published again"); }
                    public boolean published(String taskId) { return true; }
                });
        check(replay.getBoolean("replayed") && steers.get() == steered && yields.size() == yielded, route + ": a replay sends nothing again: " + replay);
        check(mode.equals(replay.getJSONObject("result").optString("steerMode")), route + ": a replay reports the same steer mode: " + replay);
        java.io.File saved = new java.io.File(new java.io.File(files.toFile(), "agent-ui-receipts"), "steer-" + input.getString("requestId") + ".json");
        JSONObject stored = new JSONObject(new String(Files.readAllBytes(saved.toPath()), java.nio.charset.StandardCharsets.UTF_8));
        check(mode.equals(stored.getJSONObject("result").optString("steerMode")), route + ": the steer mode is saved with the receipt: " + stored);
    }

    /**
     * Steer #1, #2, #3 while one turn runs: each is accepted in order (never QUEUED / "awaiting its native
     * record"), none overwrites another. Codex takes each natively; agy publishes three continuations of the
     * same turn (which the broker folds into one turn, FIFO) and asks the turn to yield each time (idempotent).
     */
    private static void testConsecutiveSteers(Path files, boolean agy) throws Exception {
        Context context = new Context(files.toFile());
        SharedPreferences prefs = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE);
        String thread = UUID.randomUUID().toString();
        var delivered = new java.util.ArrayList<String>();
        var yields = new java.util.ArrayList<String>();
        NativeClient.transport = request -> {
            if ("state".equals(request.getString("op"))) {
                JSONObject state = new JSONObject().put("ready", true).put("activeTurnId", "turn-a");
                return agy ? state.put("followUps", "queue").put("steer", "boundary") : state;
            }
            JSONObject params = request.getJSONObject("params");
            return switch (request.getString("method")) {
                case "model/list" -> new JSONObject().put("data", new JSONArray().put(new JSONObject().put("model", "group/current")));
                case "thread/read" -> new JSONObject().put("thread", new JSONObject().put("id", params.getString("threadId")));
                case "turn/steer" -> { delivered.add(params.getJSONArray("input").getJSONObject(0).getString("text")); yield new JSONObject(); }
                case "turn/yield" -> { yields.add(params.getString("expectedTurnId")); yield new JSONObject().put("waitingFor", new JSONArray()); }
                default -> throw new AssertionError(request);
            };
        };
        for (int i = 1; i <= 3; i++) {
            String text = "steer " + i;
            String revision = ComposerState.write(prefs, thread, ComposerState.read(prefs, thread).optString("revision"), text).getString("revision");
            JSONObject input = new JSONObject().put("action", "steer").put("threadId", thread).put("expectedTurnId", "turn-a")
                    .put("requestId", UUID.randomUUID().toString()).put("revision", revision).put("attachmentIds", new JSONArray());
            TaskRequests.publishedOptions = null;
            JSONObject receipt = ComposerDelivery.call(context, AgentGatewayProtocol.COMPOSER_SUBMIT, input);
            check("accepted".equals(receipt.getString("state")), "steer " + i + " accepted while the turn runs: " + receipt);
            check((agy ? "boundary" : "live").equals(receipt.getJSONObject("result").getString("steerMode")), "steer " + i + " mode: " + receipt);
            if (agy) {
                check("turn-a".equals(TaskRequests.publishedOptions.getString("steerOf")), "steer " + i + " is a continuation of the running turn");
                delivered.add(text);
            }
        }
        check(delivered.equals(java.util.List.of("steer 1", "steer 2", "steer 3")), "delivered in FIFO order, none lost or overwritten: " + delivered);
        check(yields.size() == (agy ? 3 : 0), "agy asks the same turn to yield for each (idempotent); Codex never: " + yields);
    }

    /**
     * A message sent from the side-key overlay while a turn runs (voice wake × live steer): whatever route the
     * steer takes, it keeps the wake screenshot as one of its `attachments[]` (a `composer-attachments/<UUID>`
     * image) and the app the user was in, next to the steer's own fields (`steerOf` for agy's continuation).
     * The receipt it settles with is never `notSent`, the only state that deletes a promoted screenshot.
     */
    private static void testWakeScreenshotSteer(Path files, String route) throws Exception {
        Context context = new Context(files.toFile());
        SharedPreferences prefs = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE);
        String thread = UUID.randomUUID().toString();
        String text = "What is this setting?";
        String app = "com.android.settings/.Settings";
        Path shot = Files.createDirectories(files.resolve("composer-attachments")).resolve(UUID.randomUUID().toString());
        Files.write(shot, new byte[]{(byte) 0x89, 'P', 'N', 'G'});
        AssistantInvocationCapture.wakeScreenshot = shot.toFile();
        AssistantInvocationCapture.wakeForeground = app;
        AssistantInvocationCapture.settled.clear();
        try {
            String revision = ComposerState.write(prefs, thread, "", text).getString("revision");
            JSONObject input = new JSONObject().put("action", "steer").put("threadId", thread).put("expectedTurnId", "turn-a")
                    .put("requestId", UUID.randomUUID().toString()).put("revision", revision).put("attachmentIds", new JSONArray())
                    .put("invocationId", UUID.randomUUID().toString());
            var steered = new AtomicReference<JSONObject>();
            boolean lane = route.equals("agy") || route.equals("t3");
            NativeClient.transport = request -> {
                if ("state".equals(request.getString("op"))) {
                    JSONObject state = new JSONObject().put("ready", true).put("activeTurnId", route.equals("ended") ? "" : "turn-a");
                    if (lane) state.put("followUps", "queue").put("steer", route.equals("t3") ? "queue" : "boundary");
                    return state;
                }
                JSONObject params = request.getJSONObject("params");
                return switch (request.getString("method")) {
                    case "model/list" -> new JSONObject().put("data", new JSONArray().put(new JSONObject().put("model", "group/current")));
                    case "thread/read" -> new JSONObject().put("thread", new JSONObject().put("id", params.getString("threadId")));
                    case "turn/steer" -> { steered.set(params); yield new JSONObject().put("turnId", "turn-a"); }
                    case "turn/yield" -> new JSONObject().put("waitingFor", new JSONArray());
                    default -> throw new AssertionError(request);
                };
            };
            TaskRequests.publishedOptions = null;
            TaskRequests.publishedForeground = null;
            JSONObject receipt = ComposerDelivery.call(context, AgentGatewayProtocol.COMPOSER_SUBMIT, input);
            check("accepted".equals(receipt.getString("state")), route + ": wake steer accepted: " + receipt);
            String mode = receipt.getJSONObject("result").optString("steerMode");
            if (route.equals("codex")) {
                check(mode.equals("live") && TaskRequests.publishedOptions == null, "codex: steered live: " + receipt);
                JSONArray content = steered.get().getJSONArray("input");
                boolean carried = false;
                for (int i = 0; i < content.length(); i++)
                    carried |= shot.toFile().getCanonicalPath().equals(content.getJSONObject(i).optString("path"));
                check(carried, "codex: the live steer carries the wake screenshot into the running turn: " + content);
            } else {
                JSONObject published = TaskRequests.publishedOptions;
                check(published != null && steered.get() == null, route + ": published as a task: " + receipt);
                JSONArray attachments = published.getJSONArray("attachments");
                check(attachments.length() == 1 && shot.toString().equals(attachments.getJSONObject(0).getString("path"))
                        && InvocationCapturePolicy.ATTACHMENT_SOURCE.equals(attachments.getJSONObject(0).getString("source")),
                        route + ": the task keeps the wake screenshot as its attachment: " + published);
                check(app.equals(published.getString("invocationForeground")) && app.equals(TaskRequests.publishedForeground),
                        route + ": the task keeps the app the user was in: " + published);
                check(!published.optBoolean("includeScreenshot"), route + ": never also the legacy context.png");
                check(route.equals("agy") == "turn-a".equals(published.optString("steerOf")), route + ": steerOf only on agy's continuation: " + published);
                check(mode.equals(switch (route) { case "agy" -> "boundary"; case "t3" -> "queued"; default -> "newTurn"; }), route + ": mode " + receipt);
            }
            check(AssistantInvocationCapture.settled.size() == 1 && "accepted".equals(AssistantInvocationCapture.settled.get(0).getString("state")),
                    route + ": settled as accepted, which keeps the stored screenshot: " + AssistantInvocationCapture.settled);
            check(Files.isRegularFile(shot), route + ": the wake screenshot file is kept");
        } finally {
            AssistantInvocationCapture.wakeScreenshot = null;
            AssistantInvocationCapture.wakeForeground = null;
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
