// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Host-only recording double. Fail hard on grants, writes, clipboard operations or a different Android user. */
final class NotebookBridge {
    static final List<JSONObject> entries = new ArrayList<>();
    static String failure;
    static int reads;

    static JSONObject provider(int user, String method, JSONObject args) throws Exception {
        if (user != 0) throw new AssertionError("cross-user access");
        reads++;
        if (failure != null) throw new IOException(failure);
        if (method.equals("get")) {
            for (JSONObject item : entries) if (item.getString("id").equals(args.getString("id"))) return item;
            throw new IOException("ENTRY_NOT_FOUND");
        }
        if (!method.equals("queryEntries")) throw new AssertionError("unexpected Notebook operation " + method);
        int offset = args.getInt("offset"), limit = args.getInt("limit");
        if (limit < 1 || limit > 50 || !"newest".equals(args.getString("sort"))) throw new AssertionError("bad page");
        JSONArray page = new JSONArray();
        for (int i = offset; i < entries.size() && page.length() < limit; i++) page.put(entries.get(i));
        return new JSONObject().put("items", page).put("limit", limit).put("offset", offset);
    }
}
