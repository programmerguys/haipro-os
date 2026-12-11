// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;

/** Host test for {@code livedata/*} (LiveDataActions): validation, delivery, retry, ttl and restart. */
public final class LiveDataActionsHostTest {
    private static int checks;

    static void check(boolean ok, String what) {
        checks++;
        if (!ok) throw new AssertionError(what);
    }

    static final class Recorder implements LiveDataActions.Sink {
        final List<JSONObject> delivered = new ArrayList<>();
        boolean ready = true;
        @Override public boolean deliver(byte[] utf8) {
            if (!ready) return false;
            delivered.add(new JSONObject(new String(utf8, StandardCharsets.UTF_8)));
            return true;
        }
        JSONObject last() { return delivered.get(delivered.size() - 1); }
    }

    static JSONObject call(LiveDataActions family, String action, JSONObject args) throws Exception {
        return family.control(action, new JSONObject().put("args", args), "conv");
    }

    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("livedata").toFile();
        long[] now = {1_000};
        Recorder sink = new Recorder();
        LiveDataActions family = new LiveDataActions(dir, sink, () -> now[0]);

        JSONObject set = call(family, "livedata/set", new JSONObject().put("topic", "trip.flight")
                .put("value", new JSONObject().put("code", "NH968").put("gate", "112")).put("ttlMs", 60_000));
        check(set.getBoolean("ok") && set.getBoolean("delivered"), "set delivers at once: " + set);
        JSONObject doc = sink.last();
        check(LiveDataActions.SCHEMA.equals(doc.getString("schema")), "schema");
        check(doc.getJSONObject("topics").getJSONObject("trip.flight").getJSONObject("value").getString("gate").equals("112"), "value delivered");
        check(doc.getLong("seq") == 1 && !doc.getString("boot").isEmpty(), "seq and boot");

        check("BAD_TOPIC".equals(call(family, "livedata/set", new JSONObject().put("topic", "Bad Topic").put("value", 1)).getString("code")), "bad topic");
        check("VALUE_TOO_LARGE".equals(call(family, "livedata/set", new JSONObject().put("topic", "big")
                .put("value", "x".repeat(LiveDataActions.MAX_VALUE_CHARS))).getString("code")), "value cap");
        check("BAD_VALUE".equals(call(family, "livedata/set", new JSONObject().put("topic", "j").put("value", "{oops").put("json", true)).getString("code")), "json flag parses");
        check(call(family, "livedata/set", new JSONObject().put("topic", "j").put("value", "{\"a\":1}").put("json", true))
                .getJSONObject("entry").getJSONObject("value").getInt("a") == 1, "json flag value");

        // The app has not run yet: the delivery waits and is retried on the next call.
        sink.ready = false;
        JSONObject waiting = call(family, "livedata/set", new JSONObject().put("topic", "focus").put("value", true));
        check(waiting.getBoolean("ok") && !waiting.getBoolean("delivered"), "pending delivery reported");
        sink.ready = true;
        JSONObject status = call(family, "livedata/status", new JSONObject());
        check(status.getBoolean("delivered") && sink.last().getJSONObject("topics").has("focus"), "status retries the delivery");

        // Clearing: one topic by null, all with no topic.
        call(family, "livedata/set", new JSONObject().put("topic", "focus").put("value", JSONObject.NULL));
        check(!sink.last().getJSONObject("topics").has("focus"), "null clears");
        check(call(family, "livedata/get", new JSONObject().put("topic", "trip.flight")).getJSONObject("entry").has("value"), "get");

        // A restart keeps the topics and their seq; the boot changes.
        String bootBefore = sink.last().getString("boot");
        long seqBefore = sink.last().getLong("seq");
        Recorder after = new Recorder();
        LiveDataActions restarted = new LiveDataActions(dir, after, () -> now[0]);
        JSONObject listed = call(restarted, "livedata/list", new JSONObject());
        check(listed.getJSONObject("topics").has("trip.flight"), "topics survive a restart");
        call(restarted, "livedata/status", new JSONObject());
        check(after.last().getLong("seq") >= seqBefore && !after.last().getString("boot").equals(bootBefore), "seq continues, boot changes");

        // ttl: an expired topic is dropped and the drop is delivered.
        now[0] += 60_001;
        call(restarted, "livedata/status", new JSONObject());
        check(!after.last().getJSONObject("topics").has("trip.flight"), "expired topic dropped");

        // Bounded: 64 topics.
        call(restarted, "livedata/clear", new JSONObject());
        for (int i = 0; i < LiveDataActions.MAX_TOPICS; i++)
            check(call(restarted, "livedata/set", new JSONObject().put("topic", "t" + i).put("value", i)).getBoolean("ok"), "topic " + i);
        check("TOO_MANY_TOPICS".equals(call(restarted, "livedata/set", new JSONObject().put("topic", "more").put("value", 1)).getString("code")), "topic cap");
        check(call(restarted, "livedata/set", new JSONObject().put("topic", "t0").put("value", 9)).getBoolean("ok"), "rewrite at the cap");

        check(LiveOsFamilies.owns("livedata/set") && "livedata/".equals(LiveOsFamilies.prefixOf("livedata/status")), "registered family");
        System.out.println("LiveDataActionsHostTest: " + checks + " checks passed");
    }
}
