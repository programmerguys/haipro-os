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
            for (boolean active : new boolean[]{true, false}) testSteer(files, active, false);
            testSteer(files, true, true);
        } finally {
            try (var paths = Files.walk(files)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
        System.out.println("PASS ComposerDeliveryTest");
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
                return queues ? state.put("followUps", "queue") : state;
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

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
