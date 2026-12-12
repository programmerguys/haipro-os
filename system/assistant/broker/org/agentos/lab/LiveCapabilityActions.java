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
final class LiveCapabilityActions implements LiveOsFamilies.Family, LiveOsFamilies.Rescue {
    private final LiveCapabilityStore store;
    private final IntSupplier foreground;
    private final LiveCapabilityDefinitions definitions;
    private final LiveCapabilitySources sources;
    private static final Set<String> INSTALLED = Set.of("describe", "status", "receipt",
            "list", "get", "resolve", "state", "snapshot", "changes", "plan", "preview", "apply", "disable", "enable", "inspect", "undo", "history", "diff", "export", "import-preview");

    LiveCapabilityActions(File haipro) {
        this(new LiveCapabilityStore(new File(haipro, "livecap/0")), () -> {
            try { return PhoneSurf.currentUser(); } catch (Exception unavailable) { return -1; }
        }, LiveCapabilitySources.device(haipro));
    }

    LiveCapabilityActions(LiveCapabilityStore store, IntSupplier foreground) {
        this(store, foreground, new LiveCapabilitySources(store.directory, JSONArray::new));
    }

    LiveCapabilityActions(LiveCapabilityStore store, IntSupplier foreground, LiveCapabilitySources sources) {
        this.store = store;
        this.sources = sources;
        definitions = new LiveCapabilityDefinitions(store, System::currentTimeMillis);
        this.foreground = foreground;
    }

    @Override public void cleanCapabilities() throws Exception {
        store.rescue();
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
        if (method.equals("status") || method.equals("snapshot") || method.equals("changes")) {
            only(args, "seq", "boot");
            JSONObject current = store.snapshot();
            JSONObject status = new JSONObject().put("schema", current.getString("schema")).put("rootRev", current.getString("rootRev"))
                    .put("seq", current.getLong("seq")).put("count", current.getJSONObject("active").length());
            if (method.equals("changes") && current.getLong("seq") == args.optLong("seq",-1)) return status.put("unchanged",true);
            return status.put("active",current.getJSONObject("active"));
        }
        if (method.equals("list")) {
            only(args,"type","limit","offset");
            require("task".equals(args.optString("type","task")), "UNSUPPORTED_TARGET");
            JSONArray rows=sources.list(), page=new JSONArray();
            int start=args.optInt("offset",0),limit=args.optInt("limit",20);
            require(start>=0 && limit>=1 && limit<=50,"INVALID_PAGE");
            for(int i=start;i<rows.length() && page.length()<limit;i++) page.put(rows.get(i));
            return new JSONObject().put("items",page).put("offset",start)
                    .put("hasMore",start+page.length()<rows.length()).put("source","fusion-recent");
        }
        if(method.equals("resolve") || method.equals("get")) {
            only(args,"type","selector","objectRef");
            require("task".equals(args.optString("type","task")), "UNSUPPORTED_TARGET");
            JSONObject selector=args.has("selector")?args.getJSONObject("selector"):
                    new JSONObject().put("objectRef",key(args,"objectRef"));
            return LiveCapabilitySources.resolve(sources.list(),selector);
        }
        if(method.equals("inspect") || method.equals("state")) {
            only(args,"capId");
            JSONObject current = store.snapshot();
            JSONObject entry=current.getJSONObject("active").optJSONObject(key(args,"capId"));
            require(entry!=null,"CAPABILITY_NOT_FOUND");
            return entry.put("rootRev",current.getString("rootRev"));
        }
        if (method.equals("receipt")) {
            only(args, "operationId", "requestId");
            require(args.length() == 1, "INVALID_ARGUMENT");
            String field = args.has("operationId") ? "operationId" : "requestId";
            JSONObject receipt = store.find(field, key(args, field));
            require(receipt != null, "RECEIPT_NOT_FOUND");
            return receipt;
        }
        switch(method) {
            case "history": case "diff": case "export": return new LiveCapabilityHistory(store).query(method,args);
            case "import-preview": {
                only(args,"definition");
                JSONObject def=args.getJSONObject("definition");
                LiveCapabilityDefinitions.validate(def);
                JSONObject trial=store.snapshot().getJSONObject("active");
                trial.put(def.getString("capId"),new JSONObject().put("enabled",true).put("definition",def));
                LiveCapabilityDefinitions.checkGraph(trial);
                return new JSONObject().put("compatible",true).put("installed",false).put("capId",def.getString("capId"));
            }
            case "plan": return definitions.plan(args);
            case "preview": {
                only(args,"planId","planDigest","targets");
                JSONObject plan=definitions.preview(args);
                String id=plan.getJSONObject("definition").getString("capId");
                JSONObject current=store.snapshot();
                require(current.getString("rootRev").equals(plan.getString("expectedRootRev")),"PLAN_STALE");
                return plan.put("previous",current.getJSONObject("active").opt(id)).put("effectCount",0);
            }
            case "apply": case "disable": case "enable": case "undo": return definitions.mutate(method,args);
            default: throw new Refusal("LIVE_CAP_NOT_READY");
        }
    }
}
