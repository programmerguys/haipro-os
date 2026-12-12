// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.nio.file.Files;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.agentos.lab.LiveCapabilityStore.Refusal;

/** Tests the adapter against the Notebook wire shape and a recording provider. */
public final class LiveScreenshotActionsTest {
    private static int checks;
    private static final String ID = "a".repeat(64);
    private static final String REF = "screenshot:0:" + ID;
    private static final String URL = "https://example.com/post/42";

    private static void check(boolean value, String label) {
        checks++;
        if (!value) throw new AssertionError(label);
    }

    private interface Action { void run() throws Exception; }
    private static void reject(String code, Action action) throws Exception {
        try { action.run(); }
        catch (Refusal failure) {
            check(code.equals(failure.getMessage()), code + " != " + failure.getMessage());
            return;
        }
        throw new AssertionError("expected " + code);
    }

    private static JSONObject item(String id) throws Exception {
        return new JSONObject().put("id", id).put("title", "报价\n原文").put("sourceUrl", URL).put("savedAt", 10)
                .put("sha256", "1".repeat(64)).put("sourceResolution", "linked").put("capturedAt", 7)
                .put("description", "private-detail").put("imageUri", "content://org.agentos.notebook/images/" + id);
    }

    private static JSONObject list(int offset, int limit) throws Exception {
        return LiveScreenshotActions.list(new JSONObject().put("type", "screenshot").put("offset", offset).put("limit", limit));
    }

    private static JSONObject resolve() throws Exception {
        return LiveScreenshotActions.resolve(new JSONObject().put("type", "screenshot").put("objectRef", REF));
    }

    private static JSONObject request(JSONObject object) throws Exception {
        return new JSONObject().put("objectRef", object.getString("objectRef")).put("expectedSourceRev", object.getString("sourceRev"));
    }

    private static void family(JSONObject selected) throws Exception {
        LiveCapabilityStore store = new LiveCapabilityStore(Files.createTempDirectory("screenshot-capability").toFile());
        LiveCapabilityActions family = new LiveCapabilityActions(store, () -> 0);
        JSONObject spec = new JSONObject().put("type", "screenshot");
        JSONObject fromFamily = family.control("livecap/list", spec.put("limit", 1), null);
        check(selected.getString("objectRef").equals(fromFamily.getJSONArray("items").getJSONObject(0).get("objectRef")),
                "the public family uses the Notebook adapter");
        JSONObject definition = new JSONObject().put("schema", "haipro.live-capability/1").put("abi", 1).put("capId", "screenshot.cite")
                .put("targets", new JSONObject().put("type", "screenshot").put("arity", 1))
                .put("steps", new JSONArray().put(new JSONObject().put("id", "view").put("kind", "project").put("show", "citation")));
        JSONObject plan = family.control("livecap/plan", new JSONObject().put("requestId", "screenshot-plan").put("scope", "type")
                .put("expectedRootRev", "r0").put("definition", definition), null);
        JSONObject activation = family.control("livecap/apply", new JSONObject().put("requestId", "screenshot-install")
                .put("planId", plan.getString("planId")).put("planDigest", plan.getString("planDigest")).put("expectedRootRev", "r0"), null);
        check(activation.getBoolean("ok"), "activation");
        JSONObject target = new JSONObject().put("objectRef", REF).put("sourceRev", selected.getString("sourceRev"));
        JSONObject request = new JSONObject().put("capId", "screenshot.cite").put("revId", "outdated").put("targets", new JSONArray().put(target));
        check("STALE_TARGET".equals(family.control("livecap/invoke", request, null).optString("code")), "wrong ability rev");
        String rev = store.snapshot().getJSONObject("active").getJSONObject("screenshot.cite").getString("revId");
        JSONObject draft = family.control("livecap/invoke", request.put("revId", rev), null);
        check(draft.getBoolean("ok") && URL.equals(draft.getJSONObject("draft").getString("sourceUrl")), "real dispatch and registered projection");
        check(!draft.getBoolean("sent") && !draft.getBoolean("inserted"), "no external effect");
        check(!store.snapshot().toString().contains(URL), "no source in the store");
        JSONObject disabled = family.control("livecap/disable", new JSONObject().put("capId", "screenshot.cite")
                .put("requestId", "screenshot-disable").put("expectedRootRev", store.snapshot().getString("rootRev")), null);
        check(disabled.getBoolean("ok") && !family.control("livecap/invoke", request, null).getBoolean("ok"), "disabled action cannot cite");
        check(!new LiveCapabilityActions(store, () -> 10).control("livecap/list", spec, null).getBoolean("ok"), "wrong current user");
    }

    public static void main(String[] args) throws Exception {
        check(list(0, 5).getJSONArray("items").length() == 0, "empty page");
        reject("INVALID_PAGE", () -> list(0, 51));
        reject("INVALID_PAGE", () -> list(-1, 5));
        reject("INVALID_PAGE", () -> list(Integer.MAX_VALUE, 20));
        reject("INVALID_PAGE", () -> LiveScreenshotActions.list(new JSONObject().put("type", "screenshot").put("limit", 1.5)));
        JSONObject source = item(ID);
        NotebookBridge.entries.add(source);
        for (int i = 1; i <= 50; i++) NotebookBridge.entries.add(item(String.format(java.util.Locale.ROOT, "%064x", i)));
        JSONObject first = list(0, 50);
        check(first.getJSONArray("items").length() == 50 && first.getBoolean("hasMore"), "lookahead page");
        check(!list(1, 50).getBoolean("hasMore"), "exact last 50");
        check(!list(50, 5).getBoolean("hasMore"), "partial last page");
        check(!first.toString().contains("imageUri") && !first.toString().contains("private-detail"), "no image grants or raw notes");
        JSONObject selected = first.getJSONArray("items").getJSONObject(0);
        JSONObject byId = LiveScreenshotActions.resolve(new JSONObject().put("type", "screenshot").put("selector",
                new JSONObject().put("source", "notebook").put("entryId", ID)));
        check(REF.equals(byId.getString("objectRef")) && byId.getString("sourceRev").equals(selected.getString("sourceRev")),
                "same object and revision from list and get");
        family(selected);
        JSONObject target = request(selected);
        JSONObject result = LiveScreenshotActions.cite(target);
        check(!result.getBoolean("sent") && !result.getBoolean("inserted"), "read-only");
        check(("报价 原文\n" + URL).equals(result.getJSONObject("draft").getString("text")), "linked citation");
        int reads = NotebookBridge.reads;
        reject("INVALID_OBJECT_REF", () -> LiveScreenshotActions.cite(new JSONObject().put("objectRef", "screenshot:1:" + ID)));
        reject("INVALID_OBJECT_REF", () -> LiveScreenshotActions.cite(new JSONObject().put("objectRef", "screenshot:0:../other")));
        reject("UNSUPPORTED_PARAMETER", () -> LiveScreenshotActions.cite(request(selected).put("sourceUrl", URL)));
        reject("UNSUPPORTED_PARAMETER", () -> LiveScreenshotActions.cite(request(selected).put("send", true)));
        check(reads == NotebookBridge.reads, "invalid calls never reached provider");
        for (String field : List.of("title", "sourceUrl", "sha256", "savedAt")) {
            Object old = source.get(field);
            source.put(field, field.equals("sha256") ? "3".repeat(64) : field.equals("savedAt") ? 15 : "modified");
            reject("STALE_TARGET", () -> LiveScreenshotActions.cite(target));
            source.put(field, old);
        }
        for (String state : List.of("pending", "unavailable", "not_found")) {
            source.put("sourceResolution", state);
            JSONObject stale = resolve();
            check(!stale.getBoolean("citable") && stale.isNull("sourceUrl"), "never expose a stale link");
            reject("SOURCE_" + state.toUpperCase(java.util.Locale.ROOT), () -> LiveScreenshotActions.cite(request(stale)));
        }
        source.put("sourceResolution", "linked");
        for (String bad : List.of("", "file:///example", "javascript:void(0)", "https://name:secret@example.com/post", "https://test.invalid/\nmore",
                "https://test.invalid/" + "x".repeat(2048))) {
            source.put("sourceUrl", bad);
            reject("SOURCE_UNVERIFIED", () -> LiveScreenshotActions.cite(request(resolve())));
        }
        source.put("sourceUrl", JSONObject.NULL);
        reject("SOURCE_UNVERIFIED", () -> LiveScreenshotActions.cite(request(resolve())));
        NotebookBridge.failure = "ANDROID_USER_CHANGED";
        reject("USER_UNAVAILABLE", LiveScreenshotActionsTest::resolve);
        NotebookBridge.failure = "NOTEBOOK_UNAVAILABLE";
        reject("SOURCE_UNAVAILABLE", () -> list(0, 1));
        NotebookBridge.failure = null;
        NotebookBridge.entries.clear();
        reject("SOURCE_EXPIRED", () -> LiveScreenshotActions.cite(target));
        System.out.println("LiveScreenshotActionsTest: " + checks + " checks passed");
    }
}
