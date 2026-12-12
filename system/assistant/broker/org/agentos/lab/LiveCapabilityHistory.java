// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.util.HashSet;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import static org.agentos.lab.LiveCapabilityStore.*;

/** The history of declarations does not contain the source objects, the draft, or real task effects. */
final class LiveCapabilityHistory {
    static final int MAX_HISTORY = 512;
    private final LiveCapabilityStore store;

    /** Blob roots for the active graph, pending work and every undo/diff target. Digests in
     * untrusted source text are never treated as paths. */
    static Set<String> references(JSONObject root) throws Exception {
        Set<String> live = new HashSet<>();
        for (String field : new String[]{"active", "bindings"}) {
            JSONObject rows = root.getJSONObject(field);
            for (var keys = rows.keys(); keys.hasNext();) {
                JSONObject row = rows.getJSONObject(keys.next());
                for (String key : new String[]{"revId", "parent", "previous", "targetRev", "definitionRev"}) {
                    String rev = row.optString(key);
                    if (EvolveObjects.isId(rev)) live.add(rev);
                }
            }
        }
        JSONArray retired = root.optJSONArray("retiredGroups");
        for (int i = 0; retired != null && i < retired.length(); i++) {
            String id = retired.getJSONObject(i).optString("revId");
            if (EvolveObjects.isId(id)) live.add(id);
        }
        JSONArray history = root.getJSONArray("history");
        for (int i = 0; i < history.length(); i++) {
            JSONObject row = history.getJSONObject(i);
            for (String key : new String[]{"previous", "revId"}) {
                String rev = row.getString(key);
                if (EvolveObjects.isId(rev)) live.add(rev);
            }
        }
        return live;
    }

    LiveCapabilityHistory(LiveCapabilityStore store) { this.store=store; }

    static JSONObject entry(JSONObject next, String cap, String op, String previous, String rev) throws Exception {
        JSONObject action = new JSONObject().put("capId",cap).put("method",op)
                .put("seq",next.getLong("seq")+1).put("previous",previous).put("revId",rev);
        JSONArray history=next.getJSONArray("history");
        history.put(action);
        if (history.length()>MAX_HISTORY) history.remove(0);
        return action;
    }

    static JSONArray entries(JSONObject root,String cap) throws Exception {
        JSONArray history=root.getJSONArray("history"), rows=new JSONArray();
        for(int i=history.length()-1;i>=0;i--) {
            JSONObject edit=history.getJSONObject(i);
            if(cap.equals(edit.opt("capId"))) rows.put(edit);
        }
        return rows;
    }

    private JSONObject version(String cap, String rev) throws Exception {
        if("absent".equals(rev))return null;
        require(EvolveObjects.isId(rev),"UNKNOWN_REVISION");
        JSONObject value;
        try { value=store.blobs.getJson(rev); }
        catch(java.io.IOException absent){throw new Refusal("REVISION_DAMAGED");}
        JSONObject definition=value.getJSONObject("definition");
        require(cap.equals(definition.get("capId")),"UNKNOWN_REVISION");
        LiveCapabilityDefinitions.validate(definition);
        return value.put("revId",rev);
    }

    private JSONObject retainedVersion(JSONArray history, String cap, String target) throws Exception {
        require(history.length()>0,"HISTORY_EMPTY");
        for(int i=0;i<history.length();i++) {
            JSONObject row = history.getJSONObject(i);
            if (target.equals(row.getString("previous")) || target.equals(row.getString("revId"))) return version(cap,target);
        }
        throw new Refusal("UNKNOWN_REVISION");
    }

    JSONObject restore(JSONObject next,String cap, String requested) throws Exception {
        JSONArray history=entries(next,cap);
        // Explicit restores still run through commit's root CAS and the candidate graph check.
        // Earlier versions of clean emptied active without appending a history transition.
        if (!requested.isEmpty()) return retainedVersion(history, cap, requested);
        require(history.length()>0,"HISTORY_EMPTY");
        JSONObject latest=history.getJSONObject(0);
        require(latest.getLong("seq") > lastRescueSeq(next), "HISTORY_EMPTY");
        JSONObject active=next.getJSONObject("active").optJSONObject(cap);
        String current=active==null?"absent":active.getString("revId");
        require(current.equals(latest.getString("revId")),"REV_CONFLICT");
        return version(cap, latest.getString("previous"));
    }

    JSONObject query(String method, JSONObject args) throws Exception {
        // Keep reads of a root and its referenced immutable objects on one side of collection.
        synchronized (store) { return queryLocked(method, args); }
    }

    private JSONObject queryLocked(String method, JSONObject args) throws Exception {
        LiveCapabilityActions.only(args,"capId","fromRev","toRev","scope");
        require("type".equals(args.optString("scope","type")),"UNSUPPORTED_SCOPE");
        String cap=key(args,"capId");
        JSONObject root=store.snapshot(),active=root.getJSONObject("active").optJSONObject(cap);
        JSONArray rows=entries(root,cap);
        JSONObject out = new JSONObject().put("rootRev",root.getString("rootRev")).put("capId",cap);
        if(method.equals("history")) return out.put("revisions",rows);
        if(method.equals("export")) {
            require(active!=null,"CAPABILITY_NOT_FOUND");
            // No credentials, bindings, user data or history. Validated enum-only program.
            return out.put("definition",active.getJSONObject("definition")).put("abi",1);
        }
        String left=key(args,"fromRev"),right=key(args,"toRev");
        JSONObject a=retainedVersion(rows,cap,left),b=retainedVersion(rows,cap,right);
        return out.put("from",a==null?JSONObject.NULL:a).put("to",b==null?JSONObject.NULL:b);
    }
}
