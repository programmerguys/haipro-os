// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Host test for {@code livemorph/*} (LiveMorphActions) on the real {@code livedata/*} family (LiveDataActions with a
 * recording sink): trigger writes morph.* atomically and signals the island and the Agent; the same scene and context
 * inside the cooldown is throttled; status, schedule (off by default, once a day inside its window, the events gate)
 * and clear; failing signals never fail a call; state survives a restart; the family is registered in the seam.
 */
public final class LiveMorphActionsHostTest {
    private static int checks;

    static void check(boolean ok, String what) {
        checks++;
        if (!ok) throw new AssertionError(what);
    }

    static final class Sink implements LiveDataActions.Sink {
        final List<JSONObject> delivered = new ArrayList<>();
        @Override public boolean deliver(byte[] utf8) {
            delivered.add(new JSONObject(new String(utf8, StandardCharsets.UTF_8)));
            return true;
        }
        JSONObject topics() { return delivered.get(delivered.size() - 1).getJSONObject("topics"); }
    }

    static final class Signals implements LiveMorphActions.Signals {
        final List<String> island = new ArrayList<>();
        final List<JSONObject> morphs = new ArrayList<>();
        final List<JSONObject> wakes = new ArrayList<>();
        boolean failIsland;
        boolean throwWake;
        @Override public boolean island(String op, JSONObject morph) {
            island.add(op);
            morphs.add(morph);
            return !failIsland;
        }
        @Override public JSONObject wake(JSONObject event) {
            if (throwWake) throw new IllegalStateException("HAIPRO_UNAVAILABLE");
            wakes.add(event);
            return new JSONObject().put("results", new JSONArray().put(new JSONObject().put("action", "wake")));
        }
    }

    static JSONObject call(LiveMorphActions family, String action, JSONObject args) throws Exception {
        return family.control(action, new JSONObject().put("args", args), "conv");
    }

    static JSONObject flight() {
        return new JSONObject().put("code", "NH968").put("from", "HND").put("to", "PVG").put("gate", "112").put("boardsAt", 1_796_850_000_000L);
    }

    public static void main(String[] args) throws Exception {
        registration();
        File root = Files.createTempDirectory("livemorph").toFile();
        ZoneId zone = ZoneId.of("Asia/Tokyo");
        long[] now = {ZonedDateTime.of(2026, 12, 12, 6, 0, 0, 0, zone).toInstant().toEpochMilli()};
        Sink sink = new Sink();
        LiveDataActions data = new LiveDataActions(new File(root, "livedata"), sink, () -> now[0]);
        LiveMorphActions.Bus bus = (action, a) -> data.control(action, a, null);
        Signals signals = new Signals();
        LiveMorphActions family = new LiveMorphActions(new File(root, "livemorph"), bus, signals, () -> now[0], zone, 60_000);

        // ---- defaults
        JSONObject s0 = call(family, "livemorph/status", new JSONObject());
        check(s0.getBoolean("ok") && s0.isNull("active"), "no scene at first: " + s0);
        check(!s0.getJSONObject("schedule").getJSONObject("morning").getBoolean("enabled")
                && !s0.getJSONObject("schedule").getJSONObject("evening").getBoolean("enabled")
                && !s0.getJSONObject("schedule").getJSONObject("events").getBoolean("enabled"), "every automatic rule is off by default");
        check(s0.getJSONArray("recent").length() == 0, "no history");

        // ---- validation
        check("LIVE_MORPH_BAD_SCENE".equals(call(family, "livemorph/trigger", new JSONObject().put("scene", "party")).getString("code")), "unknown scene");
        check("LIVE_MORPH_BAD_CONTEXT".equals(call(family, "livemorph/trigger", new JSONObject().put("scene", "focus").put("context", "[1]")).getString("code")), "context array");
        check("LIVE_MORPH_BAD_CONTEXT".equals(call(family, "livemorph/trigger", new JSONObject().put("scene", "focus").put("context", "{nope")).getString("code")), "context not JSON");
        check("LIVE_MORPH_CONTEXT_TOO_LARGE".equals(call(family, "livemorph/trigger", new JSONObject().put("scene", "focus")
                .put("context", new JSONObject().put("x", "y".repeat(5000)))).getString("code")), "context too large");
        check("LIVE_MORPH_BAD_ORIGIN".equals(call(family, "livemorph/trigger", new JSONObject().put("scene", "focus").put("origin", "root")).getString("code")), "origin");
        check("LIVE_MORPH_EVENTS_OFF".equals(call(family, "livemorph/trigger", new JSONObject().put("scene", "focus").put("origin", "event")).getString("code")),
                "event triggers refused while the events switch is off");
        check(sink.delivered.isEmpty() && signals.island.isEmpty(), "a refused trigger writes and signals nothing");

        // ---- trigger: morph.* in one bus document each, island shown, no wake unless asked
        JSONObject t1 = call(family, "livemorph/trigger", new JSONObject().put("scene", "flight").put("title", "东京 NH968 出发")
                .put("context", flight().toString()).put("island", true));
        check(t1.getBoolean("ok") && t1.getBoolean("triggered") && !t1.getBoolean("throttled"), "trigger: " + t1);
        check(t1.getBoolean("delivered"), "delivered to the app's bus");
        JSONObject topics = sink.topics();
        JSONObject scene = topics.getJSONObject("morph.scene");
        check(scene.getJSONObject("value").getString("scene").equals("flight") && scene.getJSONObject("value").getString("title").equals("东京 NH968 出发"), "morph.scene");
        check(scene.getString("source").equals("livemorph") && scene.getLong("ttlMs") == LiveMorphActions.DEFAULT_TTL_MS, "source and default ttl");
        check(topics.getJSONObject("morph.context").getJSONObject("value").getString("gate").equals("112"), "morph.context holds the context object");
        check(signals.island.equals(List.of("show")), "island asked once");
        check(signals.morphs.get(0).getString("scene").equals("flight") && signals.morphs.get(0).getJSONObject("context").getString("code").equals("NH968"), "island gets the morph");
        check(t1.getJSONObject("island").getBoolean("sent") && !t1.getJSONObject("wake").getBoolean("requested") && signals.wakes.isEmpty(), "no wake unless asked");
        String hash = t1.getString("hash");
        check(hash.matches("[0-9a-f]{16}"), "hash");
        JSONObject active = call(family, "livemorph/status", new JSONObject()).getJSONObject("active");
        check(active.getString("scene").equals("flight") && active.getBoolean("island") && active.getString("hash").equals(hash), "status shows the active scene");

        // ---- throttle: same scene + same context (keys in another order) inside the cooldown
        int deliveries = sink.delivered.size();
        now[0] += 10_000;
        JSONObject reordered = new JSONObject().put("boardsAt", 1_796_850_000_000L).put("gate", "112").put("to", "PVG").put("from", "HND").put("code", "NH968");
        JSONObject t2 = call(family, "livemorph/trigger", new JSONObject().put("scene", "flight").put("title", "东京 NH968 出发").put("context", reordered));
        check(t2.getBoolean("ok") && t2.getBoolean("throttled") && !t2.getBoolean("triggered"), "throttled: " + t2);
        check(t2.getString("hash").equals(hash) && t2.getLong("retryInMs") == 50_000, "same hash whatever the key order; retry in the rest of the cooldown");
        check(sink.delivered.size() == deliveries && signals.island.size() == 1, "a throttled trigger writes and signals nothing");
        // a changed payload is a new trigger at once
        JSONObject t3 = call(family, "livemorph/trigger", new JSONObject().put("scene", "flight").put("title", "东京 NH968 出发")
                .put("context", flight().put("gate", "114")).put("wakeAgent", true));
        check(t3.getBoolean("triggered") && !t3.getString("hash").equals(hash), "changed context fires: " + t3);
        check(sink.topics().getJSONObject("morph.context").getJSONObject("value").getString("gate").equals("114"), "new context on the bus");
        // wake: one standard ambient event
        check(signals.wakes.size() == 1 && t3.getJSONObject("wake").getBoolean("sent"), "wake sent");
        JSONObject event = signals.wakes.get(0);
        check(event.getString("source").equals("livemorph") && event.getString("priority").equals("high") && event.getString("category").equals("proactive_morph"), "event shape " + event);
        check(event.getJSONObject("metadata").getString("schema").equals(LiveMorphActions.TASK_SCHEMA) && event.getString("dedupeKey").equals("livemorph:" + t3.getString("hash")), "task schema and dedupe key");
        check(event.getString("summary").contains("src/livehome/subpages/") && event.getString("summary").length() <= 1000, "summary names the standard loop");
        // force skips the cooldown
        now[0] += 1_000;
        check(call(family, "livemorph/trigger", new JSONObject().put("scene", "flight").put("title", "东京 NH968 出发")
                .put("context", flight().put("gate", "114")).put("force", true)).getBoolean("triggered"), "force");
        // after the cooldown the same payload fires again
        now[0] += 61_000;
        check(call(family, "livemorph/trigger", new JSONObject().put("scene", "flight").put("title", "东京 NH968 出发").put("context", flight())).getBoolean("triggered"),
                "fires again after the cooldown");

        // ---- failing signals never fail the call
        signals.failIsland = true;
        signals.throwWake = true;
        JSONObject t4 = call(family, "livemorph/trigger", new JSONObject().put("scene", "focus").put("title", "25 分钟深度专注")
                .put("context", new JSONObject().put("minutes", 25)).put("wakeAgent", true));
        check(t4.getBoolean("ok") && t4.getBoolean("triggered"), "trigger ok with failing signals: " + t4);
        check(!t4.getJSONObject("island").getBoolean("sent") && t4.getJSONObject("island").getString("error").equals("SIGNAL_NOT_DELIVERED"), "island failure reported");
        check(!t4.getJSONObject("wake").getBoolean("sent") && t4.getJSONObject("wake").getString("error").contains("HAIPRO_UNAVAILABLE"), "wake failure reported");
        check(sink.topics().getJSONObject("morph.scene").getJSONObject("value").getString("scene").equals("focus"), "data written anyway");
        signals.failIsland = false;
        signals.throwWake = false;

        // ---- status: newest first, outcomes recorded
        JSONObject s1 = call(family, "livemorph/status", new JSONObject().put("limit", 3));
        JSONArray recent = s1.getJSONArray("recent");
        check(recent.length() == 3 && recent.getJSONObject(0).getString("scene").equals("focus"), "newest first, limited: " + recent);
        JSONObject all = call(family, "livemorph/status", new JSONObject().put("limit", 30));
        boolean sawThrottle = false;
        for (int n = 0; n < all.getJSONArray("recent").length(); n++) sawThrottle |= all.getJSONArray("recent").getJSONObject(n).getString("outcome").equals("throttled");
        check(sawThrottle, "throttled triggers are in the history");

        // ---- clear: morph.* and the scene's own topics, island down, cooldowns forgotten
        call(data, "livedata/set", new JSONObject().put("topic", "focus.session").put("value", new JSONObject().put("minutes", 25)));
        JSONObject c1 = call(family, "livemorph/clear", new JSONObject().put("topics", new JSONArray().put("focus.session")));
        check(c1.getBoolean("ok") && c1.getBoolean("cleared"), "clear: " + c1);
        check(!sink.topics().has("morph.scene") && !sink.topics().has("morph.context") && !sink.topics().has("focus.session"), "topics gone from the bus");
        check(signals.island.get(signals.island.size() - 1).equals("clear") && c1.getJSONObject("island").getBoolean("sent"), "island taken down");
        check(call(family, "livemorph/status", new JSONObject()).isNull("active"), "no active scene");
        check(call(family, "livemorph/trigger", new JSONObject().put("scene", "focus").put("title", "25 分钟深度专注")
                .put("context", new JSONObject().put("minutes", 25))).getBoolean("triggered"), "cleared cooldowns: the same scene can start again at once");
        check("LIVE_MORPH_BAD_TOPICS".equals(call(family, "livemorph/clear", new JSONObject().put("topics", new JSONArray().put("Bad Topic"))).getString("code")), "bad extra topic");
        check(call(family, "livemorph/clear", new JSONObject()).getBoolean("cleared"), "a rejected clear left the re-triggered scene active; a valid clear ends it");
        check(call(family, "livemorph/status", new JSONObject()).isNull("active"), "no active scene after the valid clear");
        check(!call(family, "livemorph/clear", new JSONObject()).getBoolean("cleared"), "clearing twice: nothing was active");

        // ---- an active scene ends with its ttl
        call(family, "livemorph/trigger", new JSONObject().put("scene", "custom").put("ttlMs", 120_000));
        check(!call(family, "livemorph/status", new JSONObject()).isNull("active"), "custom active");
        now[0] += 121_000;
        check(call(family, "livemorph/status", new JSONObject()).isNull("active"), "expired with its ttl");

        // ---- schedule
        check("LIVE_MORPH_BAD_SCHEDULE".equals(call(family, "livemorph/schedule", new JSONObject().put("morning", new JSONObject().put("at", "7:30"))).getString("code")), "HH:MM");
        check("LIVE_MORPH_BAD_SCHEDULE".equals(call(family, "livemorph/schedule", new JSONObject().put("enabled", true)).getString("code")), "enabled:true is not a shortcut");
        JSONObject sc = call(family, "livemorph/schedule", new JSONObject().put("morning", new JSONObject().put("enabled", true).put("at", "07:30").put("title", "早安简报"))
                .put("events", new JSONObject().put("enabled", true)));
        check(sc.getBoolean("ok") && sc.getJSONObject("schedule").getJSONObject("morning").getBoolean("enabled"), "morning on: " + sc);
        check(!sc.getJSONObject("schedule").getJSONObject("evening").getBoolean("enabled"), "evening still off");
        check(call(family, "livemorph/trigger", new JSONObject().put("scene", "custom").put("origin", "event").put("title", "日历事件")).getBoolean("triggered"), "events on: accepted");
        // tick before 07:30 → nothing; at 07:31 → fires once with wake; again → nothing; next day after the window → nothing
        long day = ZonedDateTime.of(2026, 12, 13, 7, 0, 0, 0, zone).toInstant().toEpochMilli();
        now[0] = day;
        check(family.tick().isEmpty(), "not yet 07:30");
        int wakesBefore = signals.wakes.size();
        now[0] = day + 31 * 60_000L;
        List<JSONObject> fired = family.tick();
        check(fired.size() == 1 && fired.get(0).getBoolean("triggered") && fired.get(0).getString("scene").equals("morning"), "morning fires: " + fired);
        check(fired.get(0).getJSONObject("active").getString("title").equals("早安简报") && fired.get(0).getJSONObject("active").getString("origin").equals("schedule"), "rule title and origin");
        check(signals.wakes.size() == wakesBefore + 1 && fired.get(0).getJSONObject("island").getBoolean("sent"), "scheduled trigger shows the island and signals the Agent");
        now[0] += 5 * 60_000L;
        check(family.tick().isEmpty(), "once a day");
        now[0] = ZonedDateTime.of(2026, 12, 14, 11, 0, 0, 0, zone).toInstant().toEpochMilli();
        check(family.tick().isEmpty(), "a phone that was off at 07:30 does not brief the morning at 11:00");
        JSONObject off = call(family, "livemorph/schedule", new JSONObject().put("enabled", false));
        check(!off.getJSONObject("schedule").getJSONObject("morning").getBoolean("enabled") && !off.getJSONObject("schedule").getJSONObject("events").getBoolean("enabled"), "all off at once");

        // ---- restart keeps the state; a damaged file starts clean
        call(family, "livemorph/trigger", new JSONObject().put("scene", "evening").put("title", "晚间复盘"));
        LiveMorphActions reopened = new LiveMorphActions(new File(root, "livemorph"), bus, signals, () -> now[0], zone, 60_000);
        JSONObject s2 = call(reopened, "livemorph/status", new JSONObject());
        check(s2.getJSONObject("active").getString("title").equals("晚间复盘") && s2.getJSONArray("recent").length() > 0, "survives a restart: " + s2);
        check(call(reopened, "livemorph/trigger", new JSONObject().put("scene", "evening").put("title", "晚间复盘")).getBoolean("throttled"), "cooldowns survive a restart");
        Files.write(new File(root, "livemorph/state.json").toPath(), "{damaged".getBytes(StandardCharsets.UTF_8));
        check(call(new LiveMorphActions(new File(root, "livemorph"), bus, signals, () -> now[0], zone, 60_000), "livemorph/status", new JSONObject()).isNull("active"),
                "damaged state starts clean");
        check("UNKNOWN_ACTION".equals(family.control("livemorph/nope", new JSONObject(), null).getString("code")), "unknown action");

        // ---- canonical JSON
        check(LiveMorphActions.canonical(new JSONObject().put("b", 1).put("a", new JSONArray().put(new JSONObject().put("z", true).put("y", "x"))))
                .equals("{\"a\":[{\"y\":\"x\",\"z\":true}],\"b\":1}"), "canonical sorts keys at every depth");

        System.out.println("liveos-livemorph host test: " + checks + " checks passed");
    }

    static JSONObject call(LiveDataActions family, String action, JSONObject args) throws Exception {
        return family.control(action, new JSONObject().put("args", args), "conv");
    }

    /** The seam: livemorph/* is a registered family with four actions, served by LiveMorphActions. */
    static void registration() {
        check("LiveMorphActions".equals(LiveOsFamilies.FAMILIES.get("livemorph/")), "family registered");
        for (String action : List.of("livemorph/trigger", "livemorph/status", "livemorph/schedule", "livemorph/clear")) {
            check(LiveOsFamilies.owns(action), "owned: " + action);
        }
        check(!LiveOsFamilies.owns("livemorph/nope"), "unregistered action not owned");
        check(LiveOsFamilies.Family.class.isAssignableFrom(LiveMorphActions.class), "is a family");
    }
}
