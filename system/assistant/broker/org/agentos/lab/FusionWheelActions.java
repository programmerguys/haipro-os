// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The {@code wheel} group of the {@code fusion/*} family (contract §3.1 action table, §3.7 FM-6A), loaded by name by
 * {@link FusionActions}. One action, and it only ranks (red line R9):
 *
 * <pre>
 * fusion/wheel/recommend {layout, candidates: [item, …], default, app?, title?, text?, waitMs?}
 *   → {item: "&lt;one of candidates&gt;", confidence}   the hold wheel's recommended key may show this item
 *   → {item: null, reason}                          it keeps its default
 * </pre>
 *
 * The request is the page's app name, window title and at most the first 700 code points of its visible text, never
 * a picture. It becomes one typed choice question for {@link JevDecisionClient} (the page is reference data, never
 * instructions); the answer is an item only when it names a candidate with at least {@link #MIN_CONFIDENCE}. Every
 * other outcome is {@code item: null} with a reason ({@code timeout}, {@code unavailable}, {@code busy},
 * {@code unsure}, {@code failed}), not an error: the wheel then shows its default. Only a malformed request throws.
 *
 * <p>It answers which item to show. It never runs one, never starts a turn, keeps nothing, and publishes no feed
 * section. One request runs at a time; one that waits longer than {@code waitMs} (the wheel's own
 * {@code recommendWaitMs}, at most {@link #MAX_WAIT_MS}) is abandoned.
 */
final class FusionWheelActions implements FusionActions.Group {
    static final String INVALID = FusionActions.INVALID;
    static final int MAX_CANDIDATES = 8, APP_LIMIT = 120, TITLE_LIMIT = 200, TEXT_LIMIT = 700;
    static final long MAX_WAIT_MS = 5_000;
    /** Below this the model is guessing, and a guess must not replace the layout's default. */
    static final double MIN_CONFIDENCE = 0.6;
    static final String QUESTION = "rec";
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]{0,31}");
    private static final Set<String> KEYS = Set.of("layout", "candidates", "default", "app", "title", "text", "waitMs");
    /** What each known item means to the model; an item it does not know is described by its name alone. */
    private static final Map<String, String> MEANINGS = Map.of(
            "summary", "The user most likely wants this page summarized (an article, a document, a long thread).",
            "reply", "The user most likely wants a reply drafted to what is on this page (a message, an email, a comment).",
            "explain", "The user most likely wants what is on this page explained (an error, a term, a chart, code).");

    /** The decision model: the phone's is {@link #GEMINI}. */
    interface Model {
        boolean ready();
        /** The catalog id of the model that answers; blank when none is selected. */
        String id() throws Exception;
        /** Answers the typed {@code questions} about {@code state} as {@link JevDecisionClient} expects. */
        JSONObject answer(String id, Object state, JSONObject questions) throws Exception;
    }

    static final Model GEMINI = new Model() {
        public boolean ready() { return AgyOneShot.ready(); }
        public String id() { return ModelConnection.model(); }
        public JSONObject answer(String id, Object state, JSONObject questions) throws Exception {
            return GeminiDecisions.answer(id, state, questions);
        }
    };

    private final Model model;
    private final Semaphore slot = new Semaphore(1);
    private final ExecutorService worker = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "fusion-wheel-recommend");
        t.setDaemon(true);
        return t;
    });

    FusionWheelActions() { this(GEMINI); }

    FusionWheelActions(Model model) { this.model = model; }

    @Override
    public JSONObject control(String action, JSONObject spec, String callerConversationId) throws Exception {
        if (!"fusion/wheel/recommend".equals(action)) throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        return recommend(spec);
    }

    private JSONObject recommend(JSONObject spec) throws Exception {
        for (Iterator<String> it = spec.keys(); it.hasNext(); ) if (!KEYS.contains(it.next())) throw new IllegalArgumentException(INVALID);
        String layout = name(spec, "layout");
        Set<String> candidates = candidates(spec);
        if (!candidates.contains(name(spec, "default"))) throw new IllegalArgumentException(INVALID);
        String app = text(spec, "app", APP_LIMIT), title = text(spec, "title", TITLE_LIMIT), text = text(spec, "text", TEXT_LIMIT);
        if (app.isBlank() && title.isBlank() && text.isBlank()) throw new IllegalArgumentException(INVALID);
        long waitMs = MAX_WAIT_MS;
        if (spec.has("waitMs")) {
            Object value = spec.get("waitMs");
            if (!(value instanceof Integer || value instanceof Long)) throw new IllegalArgumentException(INVALID);
            waitMs = ((Number) value).longValue();
            if (waitMs < 1 || waitMs > MAX_WAIT_MS) throw new IllegalArgumentException(INVALID);
        }
        if (!model.ready()) return none("unavailable");
        if (!slot.tryAcquire()) return none("busy");
        JSONObject state = new JSONObject().put("layout", layout).put("app", app).put("title", title).put("text", text);
        JSONObject questions = new JSONObject().put(QUESTION, question(candidates));
        Future<JSONObject> call;
        try {
            call = worker.submit(() -> {
                try {
                    String id = model.id();
                    // The hold is the authorization: this request exists only because the owner's finger is down
                    // on the wheel (the gateway lets nobody else call fusion/*).
                    return new JevDecisionClient(body -> model.answer(id, body.get("state"), body.getJSONObject("questions")))
                            .decide(id, state, questions, true);
                } finally {
                    slot.release();
                }
            });
        } catch (RuntimeException rejected) {
            slot.release();
            return none("failed");
        }
        try {
            JSONObject answer = call.get(waitMs, TimeUnit.MILLISECONDS).getJSONObject("answers").getJSONObject(QUESTION);
            String choice = answer.getString("choice");
            double confidence = answer.getDouble("confidence");
            // JevDecisionClient already refused a choice outside the criteria; this is the same check, kept here so
            // that what leaves this method can only ever be a candidate.
            if (!candidates.contains(choice)) return none("failed");
            if (confidence < MIN_CONFIDENCE) return none("unsure");
            return new JSONObject().put("item", choice).put("confidence", confidence);
        } catch (TimeoutException late) {
            call.cancel(true);
            return none("timeout");
        } catch (CancellationException | InterruptedException stopped) {
            call.cancel(true);
            if (stopped instanceof InterruptedException) Thread.currentThread().interrupt();
            return none("failed");
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            // No model selected, or the model said nothing usable: both are "nothing to show", not the caller's fault.
            return none(cause instanceof IllegalArgumentException ? "unavailable" : "failed");
        } catch (org.json.JSONException malformed) {
            return none("failed");
        }
    }

    private static JSONObject none(String reason) throws org.json.JSONException {
        return new JSONObject().put("item", JSONObject.NULL).put("reason", reason);
    }

    private static JSONObject question(Set<String> candidates) throws org.json.JSONException {
        JSONObject criteria = new JSONObject();
        for (String item : candidates) criteria.put(item, MEANINGS.getOrDefault(item, "The user most likely wants the action named \"" + item + "\"."));
        return new JSONObject().put("type", "choice")
                .put("question", "The user is holding a button over this page and is about to ask the assistant for one thing. Which is it most likely to be?")
                .put("criteria", criteria);
    }

    private static Set<String> candidates(JSONObject spec) throws org.json.JSONException {
        Object value = spec.opt("candidates");
        if (!(value instanceof JSONArray)) throw new IllegalArgumentException(INVALID);
        JSONArray list = (JSONArray) value;
        if (list.length() < 1 || list.length() > MAX_CANDIDATES) throw new IllegalArgumentException(INVALID);
        Set<String> out = new LinkedHashSet<>();
        for (int i = 0; i < list.length(); i++) {
            Object item = list.get(i);
            if (!(item instanceof String) || !NAME.matcher((String) item).matches() || !out.add((String) item))
                throw new IllegalArgumentException(INVALID);
        }
        return out;
    }

    private static String name(JSONObject spec, String key) {
        Object value = spec.opt(key);
        if (!(value instanceof String) || !NAME.matcher((String) value).matches()) throw new IllegalArgumentException(INVALID);
        return (String) value;
    }

    /** An optional string of at most {@code limit} code points; absent reads as empty. */
    private static String text(JSONObject spec, String key, int limit) {
        if (!spec.has(key)) return "";
        Object value = spec.opt(key);
        if (!(value instanceof String)) throw new IllegalArgumentException(INVALID);
        String s = (String) value;
        if (s.codePointCount(0, s.length()) > limit) throw new IllegalArgumentException(INVALID);
        return s;
    }

    /** Host tests only. */
    void close() { worker.shutdownNow(); }
}
