// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * FM-6A host test (contract §3.7, red line R9): {@code fusion/wheel/recommend} answers one of the candidates or
 * nothing. Every way the model can be late, absent, unsure or wrong is {@code item: null}; only a malformed request
 * is an error.
 */
public final class FusionWheelTest {
    private static int checks;

    static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        checks++;
        System.out.println("  ok   " + message);
    }

    interface Body { void run() throws Exception; }

    static void rejects(String code, String what, Body body) {
        try {
            body.run();
        } catch (Throwable t) {
            check(code.equals(t.getMessage()), what + " is refused with " + code + " (got " + t + ")");
            return;
        }
        throw new AssertionError("expected " + code + ": " + what);
    }

    /** A decision model the test drives: what it answers, how long it takes, whether it is there at all. */
    static final class FakeModel implements FusionWheelActions.Model {
        volatile boolean ready = true;
        volatile String id = "gemini-test";
        volatile String choice = "reply";
        volatile double confidence = 0.9;
        volatile long delayMs;
        volatile RuntimeException failure;
        volatile JSONObject raw;
        final AtomicInteger calls = new AtomicInteger();
        final List<Object> states = new ArrayList<>();
        final List<JSONObject> questions = new ArrayList<>();
        volatile CountDownLatch entered = new CountDownLatch(1);
        volatile CountDownLatch release;

        public boolean ready() { return ready; }
        public String id() { return id; }
        public JSONObject answer(String model, Object state, JSONObject asked) throws Exception {
            calls.incrementAndGet();
            synchronized (this) { states.add(state); questions.add(asked); }
            entered.countDown();
            if (release != null) release.await();
            if (delayMs > 0) Thread.sleep(delayMs);
            if (failure != null) throw failure;
            if (raw != null) return raw;
            JSONObject criteria = asked.getJSONObject(FusionWheelActions.QUESTION).getJSONObject("criteria");
            JSONObject probabilities = new JSONObject();
            for (java.util.Iterator<String> it = criteria.keys(); it.hasNext(); ) {
                String key = it.next();
                probabilities.put(key, key.equals(choice) ? confidence : (1 - confidence) / Math.max(1, criteria.length() - 1));
            }
            return new JSONObject().put("answers", new JSONObject().put(FusionWheelActions.QUESTION,
                    new JSONObject().put("type", "choice").put("choice", choice).put("confidence", confidence).put("probabilities", probabilities)));
        }
    }

    static JSONObject request() throws Exception {
        return new JSONObject().put("layout", "web").put("candidates", new JSONArray().put("summary").put("reply").put("explain"))
                .put("default", "summary").put("app", "Chrome").put("title", "Quiet software").put("text", "Most assistants compete for attention.");
    }

    static JSONObject recommend(FusionWheelActions group, JSONObject spec) throws Exception {
        return group.control("fusion/wheel/recommend", spec, null);
    }

    static void isNone(JSONObject answer, String reason, String what) {
        check(answer.isNull("item") && reason.equals(answer.optString("reason")) && answer.length() == 2, what + " → item null, reason " + reason + " (got " + answer + ")");
    }

    public static void main(String[] args) throws Exception {
        answers();
        nothing();
        arguments();
        family();
        System.out.println("PASS FusionWheelTest: " + checks + " checks");
    }

    static void answers() throws Exception {
        System.out.println("== a recommendation is one of the candidates");
        FakeModel model = new FakeModel();
        FusionWheelActions group = new FusionWheelActions(model);
        JSONObject answer = recommend(group, request());
        check("reply".equals(answer.getString("item")) && answer.getDouble("confidence") == 0.9 && answer.length() == 2, "a confident candidate is the item (got " + answer + ")");
        check(model.calls.get() == 1, "one model call per request");
        JSONObject state = (JSONObject) model.states.get(0);
        check(state.length() == 4 && state.getString("app").equals("Chrome") && state.getString("title").equals("Quiet software")
                && state.getString("text").equals("Most assistants compete for attention.") && state.getString("layout").equals("web"),
                "the model sees the layout name and the three page facts, nothing else");
        JSONObject question = model.questions.get(0).getJSONObject(FusionWheelActions.QUESTION);
        check(model.questions.get(0).length() == 1 && question.getString("type").equals("choice"), "one typed choice question");
        JSONObject criteria = question.getJSONObject("criteria");
        check(criteria.length() == 3 && criteria.has("summary") && criteria.has("reply") && criteria.has("explain"), "its criteria are exactly the candidates");
        model.choice = "explain";
        model.confidence = FusionWheelActions.MIN_CONFIDENCE;
        check("explain".equals(recommend(group, request()).getString("item")), "the confidence floor itself still counts");
        // A candidate this build has no description for is still a legal choice.
        model.choice = "todo";
        model.confidence = 0.95;
        JSONObject custom = request().put("candidates", new JSONArray().put("summary").put("todo"));
        check("todo".equals(recommend(group, custom).getString("item")), "a candidate without a built-in description can be chosen");
        check(model.questions.get(2).getJSONObject(FusionWheelActions.QUESTION).getJSONObject("criteria").getString("todo").contains("todo"), "and is described by its name");
        // Only the title is enough to rank on.
        model.choice = "summary";
        JSONObject titleOnly = request();
        titleOnly.remove("app");
        titleOnly.remove("text");
        check("summary".equals(recommend(group, titleOnly).getString("item")), "one page fact is enough");
        group.close();
    }

    static void nothing() throws Exception {
        System.out.println("== every way it can go wrong is \"no recommendation\", never an error");
        FakeModel model = new FakeModel();
        FusionWheelActions group = new FusionWheelActions(model);

        model.ready = false;
        isNone(recommend(group, request()), "unavailable", "a model that is not ready");
        check(model.calls.get() == 0, "and it is not called");
        model.ready = true;

        model.id = "";
        isNone(recommend(group, request()), "unavailable", "no model selected");
        model.id = "gemini-test";

        model.confidence = 0.59;
        isNone(recommend(group, request()), "unsure", "a guess below the confidence floor");
        model.confidence = 0.9;

        // A choice outside the candidates: JevDecisionClient refuses the answer.
        model.choice = "save";
        isNone(recommend(group, request()), "failed", "a choice that is not a candidate");
        model.choice = "reply";

        model.raw = new JSONObject().put("answers", new JSONObject());
        isNone(recommend(group, request()), "failed", "an answer without the question");
        model.raw = new JSONObject().put("text", "I would summarize it");
        isNone(recommend(group, request()), "failed", "an answer that is not a typed decision");
        model.raw = new JSONObject().put("answers", new JSONObject().put(FusionWheelActions.QUESTION,
                new JSONObject().put("type", "choice").put("choice", "reply").put("confidence", 4).put("probabilities", new JSONObject())));
        isNone(recommend(group, request()), "failed", "a confidence outside 0..1");
        model.raw = null;

        model.failure = new IllegalStateException("AGY_AGENT_ERROR");
        isNone(recommend(group, request()), "failed", "a model that throws");
        model.failure = null;

        // Late: the caller's wait is over; the call is abandoned and whatever it says later is dropped.
        model.delayMs = 2_000;
        long started = System.nanoTime();
        isNone(recommend(group, request().put("waitMs", 120)), "timeout", "an answer that takes longer than waitMs");
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        check(tookMs >= 100 && tookMs < 1_500, "it gives up at waitMs, not when the model finishes (" + tookMs + " ms)");
        model.delayMs = 0;
        // The abandoned call was interrupted and freed the one slot.
        long deadline = System.currentTimeMillis() + 3_000;
        JSONObject next = recommend(group, request());
        while (next.isNull("item") && "busy".equals(next.optString("reason")) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
            next = recommend(group, request());
        }
        check("reply".equals(next.optString("item")), "after a timeout the next request is served (got " + next + ")");

        // Busy: one request at a time; a second one does not queue behind it.
        model.entered = new CountDownLatch(1);
        model.release = new CountDownLatch(1);
        final JSONObject[] first = new JSONObject[1];
        Thread running = new Thread(() -> { try { first[0] = recommend(group, request()); } catch (Exception e) { throw new RuntimeException(e); } });
        running.start();
        check(model.entered.await(3, TimeUnit.SECONDS), "the first request reached the model");
        int before = model.calls.get();
        isNone(recommend(group, request()), "busy", "a second request while one runs");
        check(model.calls.get() == before, "and it never reaches the model");
        model.release.countDown();
        running.join(3_000);
        model.release = null;
        check(first[0] != null && "reply".equals(first[0].optString("item")), "the first request still gets its answer");
        group.close();
    }

    static void arguments() throws Exception {
        System.out.println("== only a malformed request is an error");
        FakeModel model = new FakeModel();
        FusionWheelActions group = new FusionWheelActions(model);
        String invalid = FusionActions.INVALID;
        rejects(invalid, "an unknown key", () -> recommend(group, request().put("screenshot", "data:image/png;base64,AAAA")));
        rejects(invalid, "a picture under any other name", () -> recommend(group, request().put("image", "x")));
        rejects(invalid, "no layout", () -> { JSONObject r = request(); r.remove("layout"); recommend(group, r); });
        rejects(invalid, "a layout that is not a name", () -> recommend(group, request().put("layout", "Web Layout")));
        rejects(invalid, "no candidates", () -> { JSONObject r = request(); r.remove("candidates"); recommend(group, r); });
        rejects(invalid, "empty candidates", () -> recommend(group, request().put("candidates", new JSONArray())));
        rejects(invalid, "candidates that are not names", () -> recommend(group, request().put("candidates", new JSONArray().put("summary").put("Reply!"))));
        rejects(invalid, "a candidate that is not a string", () -> recommend(group, request().put("candidates", new JSONArray().put("summary").put(3))));
        rejects(invalid, "a candidate twice", () -> recommend(group, request().put("candidates", new JSONArray().put("summary").put("summary"))));
        JSONArray nine = new JSONArray();
        for (int i = 0; i < 9; i++) nine.put("item" + i);
        rejects(invalid, "more than " + FusionWheelActions.MAX_CANDIDATES + " candidates", () -> recommend(group, request().put("candidates", nine).put("default", "item0")));
        rejects(invalid, "a default outside the candidates", () -> recommend(group, request().put("default", "save")));
        rejects(invalid, "no default", () -> { JSONObject r = request(); r.remove("default"); recommend(group, r); });
        rejects(invalid, "nothing to rank on", () -> { JSONObject r = request(); r.remove("app"); r.remove("title"); r.remove("text"); recommend(group, r); });
        rejects(invalid, "only blanks to rank on", () -> recommend(group, request().put("app", " ").put("title", "").put("text", "\n")));
        rejects(invalid, "text that is not a string", () -> recommend(group, request().put("text", 7)));
        rejects(invalid, "701 code points of text", () -> recommend(group, request().put("text", "字".repeat(701))));
        rejects(invalid, "an app name over 120", () -> recommend(group, request().put("app", "a".repeat(121))));
        rejects(invalid, "a title over 200", () -> recommend(group, request().put("title", "t".repeat(201))));
        rejects(invalid, "waitMs 0", () -> recommend(group, request().put("waitMs", 0)));
        rejects(invalid, "waitMs over 5000", () -> recommend(group, request().put("waitMs", 5_001)));
        rejects(invalid, "waitMs that is not a whole number", () -> recommend(group, request().put("waitMs", "400")));
        rejects("HAIPRO_ACTION_INVALID", "another action", () -> group.control("fusion/wheel/run", request(), null));
        check(model.calls.get() == 0, "a refused request never reaches the model");
        // The limits themselves pass: 700 code points (astral ones count once), 120, 200, 5000 ms, 8 candidates.
        JSONArray eight = new JSONArray();
        for (int i = 0; i < 8; i++) eight.put("item" + i);
        model.choice = "item3";
        JSONObject atLimits = request().put("text", "字".repeat(699) + "😀").put("app", "a".repeat(120)).put("title", "t".repeat(200))
                .put("waitMs", 5_000).put("candidates", eight).put("default", "item0");
        check("item3".equals(recommend(group, atLimits).getString("item")), "a request at every limit is served");
        group.close();
    }

    static void family() throws Exception {
        System.out.println("== through FusionActions: loaded by name, one action, nothing published");
        File haipro = Files.createTempDirectory("fusion-wheel").toFile().getCanonicalFile();
        haipro.deleteOnExit();
        List<String> delivered = new ArrayList<>();
        FusionFeed feed = new FusionFeed(bytes -> { synchronized (delivered) { delivered.add(new String(bytes, java.nio.charset.StandardCharsets.UTF_8)); } return true; });
        FusionActions.resolver = name -> {
            if (name.equals("FusionWheelActions")) return FusionWheelActions.class;
            throw new ClassNotFoundException(name);
        };
        FusionActions family = new FusionActions(haipro, feed);
        check(family.loadedGroups().equals(java.util.Set.of("wheel")), "the wheel group loads by name with its no-argument constructor");
        check(LiveOsFamilies.ACTIONS.contains("fusion/wheel/recommend"), "fusion/wheel/recommend is a registered action");
        long wheelActions = LiveOsFamilies.ACTIONS.stream().filter(a -> a.startsWith("fusion/wheel/")).count();
        check(wheelActions == 1, "and the only wheel action: there is no action that runs a key");
        // The stand-in AgyOneShot is not ready, as a phone without a signed-in model is not.
        isNone(family.control("fusion/wheel/recommend", request(), null), "unavailable", "the real constructor with no model ready");
        rejects(FusionActions.GROUP_UNAVAILABLE, "another group's action", () -> family.control("fusion/saved/list", new JSONObject(), null));
        JSONObject snapshot = family.control("fusion/status", new JSONObject(), null);
        for (String section : new String[] {"tasks", "counts", "budget", "field", "fleet", "saved", "sidekey", "wheel"})
            check(!snapshot.has(section), "the wheel publishes no \"" + section + "\" section");
        FusionActions.resetForTest();
    }
}
