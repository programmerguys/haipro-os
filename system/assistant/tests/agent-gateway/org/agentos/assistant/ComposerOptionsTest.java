package org.agentos.assistant;

import org.json.JSONArray;
import org.json.JSONObject;

/** BUG-0053: a send never carries a model the catalog no longer lists. */
public final class ComposerOptionsTest {
    private static final String THREAD = "01a22265-3e17-7e91-83a6-b5e7662ded3f";
    private static final String ROUTE = "gemini-4-neon";
    private static final String DELETED = "gemini-retired";
    private static final String OTHER = "gemini-3.8-flash";

    public static void main(String[] args) throws Exception {
        ComposerOptions.Catalog catalog = new ComposerOptions.Catalog(new JSONArray()
                .put(new JSONObject().put("model", ROUTE)
                        .put("supportedReasoningEfforts", new JSONArray().put(new JSONObject().put("reasoningEffort", "medium")))
                        .put("defaultReasoningEffort", "medium"))
                .put(new JSONObject().put("model", OTHER).put("isDefault", true)));

        // The reported state: the global model still names a removed model, with its effort.
        MemoryPreferences prefs = new MemoryPreferences();
        prefs.edit().putString("model", DELETED).putString("effort", "high").commit();
        JSONObject request = new JSONObject();
        new ComposerOptions.SubmissionOptions(catalog, ROUTE).apply(prefs, THREAD, request);
        check(ROUTE.equals(request.getString("model")), "a stale global model falls back to the assistant binding: " + request);
        check("medium".equals(request.getString("effort")), "effort comes from the replacement model: " + request);

        // A stale per-conversation override is removed; the conversation follows the binding again.
        prefs.edit().putString("model", ROUTE).putString(ComposerPreferences.INSTANCE.key(THREAD, "model"), DELETED)
                .putString(ComposerPreferences.INSTANCE.key(THREAD, "effort"), "high").commit();
        request = new JSONObject();
        new ComposerOptions.SubmissionOptions(catalog, ROUTE, DELETED::equals).apply(prefs, THREAD, request);
        check(ROUTE.equals(request.getString("model")), "a stale conversation model falls back: " + request);
        check(!prefs.contains(ComposerPreferences.INSTANCE.key(THREAD, "model"))
                && !prefs.contains(ComposerPreferences.INSTANCE.key(THREAD, "effort")), "the stale override is removed");

        // A conversation override the catalog still lists is kept.
        prefs.edit().putString(ComposerPreferences.INSTANCE.key(THREAD, "model"), OTHER).commit();
        request = new JSONObject();
        new ComposerOptions.SubmissionOptions(catalog, ROUTE).apply(prefs, THREAD, request);
        check(OTHER.equals(request.getString("model")), "a valid override is kept: " + request);
        check(OTHER.equals(prefs.getString(ComposerPreferences.INSTANCE.key(THREAD, "model"), null)), "a valid override stays stored");

        // Without a route, a stale model falls back to the catalog default.
        request = new JSONObject().put("model", "gpt-removed").put("effort", "xhigh");
        new ComposerOptions.SubmissionOptions(catalog, null).resolve(request);
        check(OTHER.equals(request.getString("model")) && !request.has("effort"), "falls back to the catalog default: " + request);

        // The binding is authoritative even before a cached catalog lists it.
        check("gemini-new".equals(catalog.sendable("gemini-new", "gemini-new")), "a new route is sent as is");

        // A model chosen moments ago in another entry, missing only from this send's older
        // catalog, is used as the fallback for this send but never cleared (review P1 2).
        String fresh = "gemini-just-listed";
        prefs.edit().putString(ComposerPreferences.INSTANCE.key(THREAD, "model"), fresh)
                .putString(ComposerPreferences.INSTANCE.key(THREAD, "effort"), "low").commit();
        request = new JSONObject();
        new ComposerOptions.SubmissionOptions(catalog, ROUTE, id -> false).apply(prefs, THREAD, request);
        check(ROUTE.equals(request.getString("model")) && "medium".equals(request.getString("effort")),
                "an unlisted model falls back for this send: " + request);
        check(fresh.equals(prefs.getString(ComposerPreferences.INSTANCE.key(THREAD, "model"), null))
                && "low".equals(prefs.getString(ComposerPreferences.INSTANCE.key(THREAD, "effort"), null)),
                "an override the authority still lists is kept");

        // Options prepared before a connection change are refused before anything is read or
        // written, so a send never mixes two connections (review P1 1).
        long stale = ComposerOptions.INSTANCE.getConnectionGeneration() - 1;
        JSONObject untouched = new JSONObject().put("marker", true);
        try {
            new ComposerOptions.SubmissionOptions(catalog, ROUTE, id -> true, stale).apply(prefs, THREAD, untouched);
            throw new AssertionError("stale options accepted");
        } catch (ComposerOptions.ConnectionChanged expected) {
            check("MODEL_CONNECTION_CHANGED".equals(expected.getMessage()), "retryable code");
        }
        check(untouched.length() == 1 && fresh.equals(prefs.getString(ComposerPreferences.INSTANCE.key(THREAD, "model"), null)),
                "stale options change neither the request nor the stored override");
        System.out.println("PASS ComposerOptionsTest");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
