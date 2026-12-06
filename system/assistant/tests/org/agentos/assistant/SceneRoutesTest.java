package org.agentos.assistant;

import org.json.*;

public final class SceneRoutesTest {
    private static void check(boolean condition, String label) { if (!condition) throw new AssertionError(label); }
    public static void main(String[] args) throws Exception {
        JSONObject c = new JSONObject().put("scenes", new JSONObject().put("jev", "gemini-4-neon").put("memory.text", "group/text"))
                .put("groups", new JSONArray().put(new JSONObject().put("id", "text")));
        check(SceneRoutes.bind(c, "jev", "gemini-3.8-flash", false).equals("gemini-4-neon"), "an existing binding is kept without overwrite");
        check(SceneRoutes.bind(c, "jev", "gemini-3.8-flash", true).equals("gemini-3.8-flash"), "overwrite rebinds");
        check(!c.getJSONObject("scenes").has("memory.text"), "older routing values are dropped");
        check(!c.has("groups") && c.getInt("version") == 2, "the shared value keeps only scenes");
        check(SceneRoutes.scene(c.toString(), "jev").equals("gemini-3.8-flash"), "reads the bound model");
        check(SceneRoutes.scene("{\"scenes\":{\"screen\":\"group/vision\"}}", "screen").isEmpty(), "a routing group reads as unbound");
        check(SceneRoutes.scene(null, "screen").isEmpty(), "no configuration reads as unbound");
        try { SceneRoutes.bind(c, "jev", "group/x", true); throw new AssertionError("group accepted"); }
        catch (IllegalArgumentException expected) { }
        System.out.println("PASS SceneRoutesTest: scenes bind Gemini models and keep other scenes");
    }
}
