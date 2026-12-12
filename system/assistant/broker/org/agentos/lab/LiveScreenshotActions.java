// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

import static org.agentos.lab.LiveCapabilityActions.only;
import static org.agentos.lab.LiveCapabilityStore.*;

/** Read-only projection of owner Notebook screenshots. No image grants, model guesses, insertion or sending.
 * The shared capability family performs ingress, definition, revision and scope checks before it calls us. */
final class LiveScreenshotActions {
    private static final int USER = 0;
    private static final String PREFIX = "screenshot:" + USER + ":";
    private static final String DIGEST = "[0-9a-f]{64}";
    private static final Set<String> RESOLUTIONS = Set.of("linked", "pending", "not_found", "unavailable");

    private LiveScreenshotActions() {}

    private static JSONObject notebook(String method, JSONObject args) throws Exception {
        try {
            // The real bridge checks that the foreground user is unchanged both before and after the call.
            return NotebookBridge.provider(USER, method, args);
        } catch (IOException failure) {
            String code = failure.getMessage();
            if ("ANDROID_USER_CHANGED".equals(code)) throw new Refusal("USER_UNAVAILABLE");
            if ("ENTRY_NOT_FOUND".equals(code)) throw new Refusal("SOURCE_EXPIRED");
            throw new Refusal("SOURCE_UNAVAILABLE");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new Refusal("SOURCE_UNAVAILABLE");
        } catch (Exception failure) {
            throw new Refusal("SOURCE_UNAVAILABLE");
        }
    }

    private static int number(JSONObject args, String name, int fallback, int min, int max) throws Refusal {
        if (!args.has(name)) return fallback;
        Object n = args.opt(name);
        require(n instanceof Integer || n instanceof Long, "INVALID_PAGE");
        long value = ((Number) n).longValue();
        require(min <= value && value <= max, "INVALID_PAGE");
        return (int) value;
    }

    private static JSONArray page(int start, int count) throws Exception {
        JSONObject result = notebook("queryEntries", new JSONObject().put("sort", "newest").put("offset", start).put("limit", count));
        JSONArray items = result.optJSONArray("items");
        require(items != null && items.length() <= count && result.optInt("offset", -1) == start, "SOURCE_UNAVAILABLE");
        return items;
    }

    static JSONObject list(JSONObject args) throws Exception {
        only(args, "type", "limit", "offset");
        require("screenshot".equals(args.opt("type")), "UNSUPPORTED_TARGET");
        int start = number(args, "offset", 0, 0, Integer.MAX_VALUE - 51);
        int count = number(args, "limit", 20, 1, 50);
        // Notebook does not return hasMore. Ask for a lookahead within its 50-record page cap.
        JSONArray entries = page(start, Math.min(50, count + 1)), out = new JSONArray();
        for (int i = 0; i < Math.min(count, entries.length()); i++) out.put(project(entries.getJSONObject(i), null));
        boolean more = entries.length() > count || (count == 50 && entries.length() == count && page(start + count, 1).length() > 0);
        return new JSONObject().put("source", "notebook").put("items", out).put("offset", start).put("hasMore", more);
    }

    static JSONObject resolve(JSONObject args) throws Exception {
        only(args, "type", "selector", "objectRef");
        require("screenshot".equals(args.opt("type")), "UNSUPPORTED_TARGET");
        require(args.has("selector") != args.has("objectRef"), "INVALID_ARGUMENT");
        if (args.has("objectRef")) return read(args.opt("objectRef"));
        JSONObject selector = args.getJSONObject("selector");
        only(selector, "source", "entryId");
        require("notebook".equals(selector.opt("source")) && selector.opt("entryId") instanceof String, "INVALID_ARGUMENT");
        return read(PREFIX + selector.getString("entryId"));
    }

    private static JSONObject read(Object reference) throws Exception {
        require(reference instanceof String && ((String)reference).startsWith(PREFIX), "INVALID_OBJECT_REF");
        String id = ((String)reference).substring(PREFIX.length());
        require(id.matches(DIGEST), "INVALID_OBJECT_REF");
        return project(notebook("get", new JSONObject().put("id", id)), id);
    }

    /** Mirrors NotebookStore.verifiedWebUrl. A URL is usable only when the owning provider reports linked. */
    private static String source(JSONObject entry, String resolution) {
        if (!"linked".equals(resolution) || !(entry.opt("sourceUrl") instanceof String raw) || raw.length() > 2048) return null;
        try {
            URI uri = new URI(raw);
            if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    || uri.getHost() == null || uri.getRawUserInfo() != null) return null;
            String ascii = uri.toASCIIString();
            return ascii.length() <= 2048 ? ascii : null;
        } catch (URISyntaxException badUrl) { return null; }
    }

    private static JSONObject project(JSONObject entry, String expectedId) throws Exception {
        String id = entry.optString("id", ""), hash = entry.optString("sha256", "");
        require(id.matches(DIGEST) && hash.matches(DIGEST), "SOURCE_UNAVAILABLE");
        require(expectedId == null || expectedId.equals(id), "STALE_TARGET");
        String resolution = entry.optString("sourceResolution", "");
        if (!RESOLUTIONS.contains(resolution)) resolution = "unavailable";
        String url = source(entry, resolution);
        String title = entry.opt("title") instanceof String value ? value : "";
        // sourceRev covers what is cited, including corrected titles and a changed or revoked source.
        String rev = EvolveObjects.sha256(EvolveObjects.canonical(new JSONArray().put(USER).put(id).put(hash)
                .put(entry.optLong("savedAt")).put(title).put(resolution).put(url == null ? JSONObject.NULL : url)));
        title = title.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]+", " ").trim();
        if (title.codePointCount(0, title.length()) > 200) title = title.substring(0, title.offsetByCodePoints(0, 200));
        return new JSONObject().put("type", "screenshot").put("source", "notebook").put("entryId", id)
                .put("objectRef", PREFIX + id).put("sourceRev", rev).put("title", title)
                .put("capturedAt", entry.optLong("capturedAt")).put("sourceResolution", resolution)
                .put("citable", url != null).put("sourceUrl", url == null ? JSONObject.NULL : url);
    }

    static JSONObject cite(JSONObject args) throws Exception {
        only(args, "objectRef", "expectedSourceRev");
        JSONObject item = read(args.opt("objectRef"));
        require(item.getString("sourceRev").equals(args.opt("expectedSourceRev")), "STALE_TARGET");
        switch (item.getString("sourceResolution")) {
            case "pending": throw new Refusal("SOURCE_PENDING");
            case "not_found": throw new Refusal("SOURCE_NOT_FOUND");
            case "linked": break;
            default: throw new Refusal("SOURCE_UNAVAILABLE");
        }
        require(item.getBoolean("citable"), "SOURCE_UNVERIFIED");
        String title = item.getString("title"), url = item.getString("sourceUrl");
        JSONObject draft = new JSONObject().put("title", title).put("sourceUrl", url)
                .put("text", title.isEmpty() ? url : title + "\n" + url);
        return new JSONObject().put("objectRef", item.getString("objectRef")).put("sourceRev", item.getString("sourceRev"))
                .put("draft", draft).put("inserted", false).put("sent", false);
    }
}
