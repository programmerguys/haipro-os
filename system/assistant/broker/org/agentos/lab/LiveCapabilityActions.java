// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.Set;
import java.util.function.IntSupplier;
import org.json.JSONArray;
import org.json.JSONObject;
import static org.agentos.lab.LiveCapabilityStore.*;

/** Owner runtime. The transport, not caller JSON, has already checked the caller. */
final class LiveCapabilityActions implements LiveOsFamilies.Family {
    private final LiveCapabilityStore store;
    private final IntSupplier foreground;
    private static final Set<String> INSTALLED = Set.of("describe", "status", "receipt");

    LiveCapabilityActions(File haipro) {
        this(new LiveCapabilityStore(new File(haipro, "livecap/0")), () -> {
            try { return PhoneSurf.currentUser(); } catch (Exception unavailable) { return -1; }
        });
    }

    LiveCapabilityActions(LiveCapabilityStore store, IntSupplier foreground) {
        this.store = store;
        this.foreground = foreground;
    }

    private void owner() throws Refusal { require(foreground.getAsInt() == 0, "USER_UNAVAILABLE"); }

    static void only(JSONObject obj, String... names) throws Refusal {
        Set<String> allowed = Set.of(names);
        for (java.util.Iterator<String> it = obj.keys(); it.hasNext(); )
            require(allowed.contains(it.next()), "UNSUPPORTED_PARAMETER");
    }

    @Override public JSONObject control(String action, JSONObject input, String caller) throws Exception {
        try {
            require(caller == null || caller.isEmpty(), "CALLER_SCOPE_UNSUPPORTED");
            require(action.startsWith("livecap/") && LiveOsFamilies.owns(action), "HAIPRO_ACTION_INVALID");
            owner();
            JSONObject args = input == null ? new JSONObject() : input;
            String method = action.substring("livecap/".length());
            JSONObject out = handle(method, args);
            owner();
            return out.put("ok", true);
        } catch (Refusal e) {
            return failure(e.getMessage());
        } catch (IOException e) {
            return failure("STORE_UNAVAILABLE");
        } catch (org.json.JSONException malformed) {
            return failure("INVALID_ARGUMENT");
        }
    }

    static JSONObject failure(String code) throws Exception { return new JSONObject().put("ok", false).put("code", code); }

    private JSONObject handle(String method, JSONObject args) throws Exception {
        if (method.equals("describe")) {
            only(args, "type");
            JSONArray ops = new JSONArray();
            for (String name : new java.util.TreeSet<>(LiveOsFamilies.ACTIONS)) {
                if (!name.startsWith("livecap/")) continue;
                String op = name.substring("livecap/".length());
                ops.put(new JSONObject().put("method", name).put("available", INSTALLED.contains(op)));
            }
            return new JSONObject().put("schema", "haipro.live-capability/1").put("abi", 1)
                    .put("operations", ops).put("receiptRetention", MAX_RECEIPTS);
        }
        if (method.equals("status")) {
            only(args);
            JSONObject current = store.snapshot();
            return new JSONObject().put("schema", current.getString("schema")).put("rootRev", current.getString("rootRev"))
                    .put("seq", current.getLong("seq")).put("count", current.getJSONObject("active").length());
        }
        if (method.equals("receipt")) {
            only(args, "operationId", "requestId");
            require(args.length() == 1, "INVALID_ARGUMENT");
            String field = args.has("operationId") ? "operationId" : "requestId";
            JSONObject receipt = store.find(field, key(args, field));
            require(receipt != null, "RECEIPT_NOT_FOUND");
            return receipt;
        }
        throw new Refusal("LIVE_CAP_NOT_READY");
    }
}
