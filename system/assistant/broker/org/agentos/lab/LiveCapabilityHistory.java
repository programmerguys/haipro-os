// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.util.HashSet;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import static org.agentos.lab.LiveCapabilityStore.*;

/** The history of declarations does not contain the source objects, the draft, or real task effects. */
final class LiveCapabilityHistory {
    private final LiveCapabilityStore store;

    LiveCapabilityHistory(LiveCapabilityStore store) { this.store=store; }

    static JSONObject entry(JSONObject next, String cap, String op, String previous, String rev) throws Exception {
        JSONObject action = new JSONObject().put("capId",cap).put("method",op)
                .put("seq",next.getLong("seq")+1).put("previous",previous).put("revId",rev);
        JSONArray history=next.getJSONArray("history");
        history.put(action);
        if (history.length()>512) history.remove(0);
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

    JSONObject restore(JSONObject next,String cap, String requested) throws Exception {
        JSONArray history=entries(next,cap);
        require(history.length()>0,"HISTORY_EMPTY");
        JSONObject latest=history.getJSONObject(0);
        JSONObject active=next.getJSONObject("active").optJSONObject(cap);
        String current=active==null?"absent":active.getString("revId");
        require(current.equals(latest.getString("revId")),"REV_CONFLICT");
        String target=requested.isEmpty()?latest.getString("previous"):requested;
        Set<String> known=new HashSet<>();
        for(int i=0;i<history.length();i++) {
            known.add(history.getJSONObject(i).getString("previous"));
            known.add(history.getJSONObject(i).getString("revId"));
        }
        require(known.contains(target),"UNKNOWN_REVISION");
        return version(cap,target);
    }

    JSONObject query(String method, JSONObject args) throws Exception {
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
        JSONObject a=restore(root,cap,left),b=restore(root,cap,right);
        return out.put("from",a==null?JSONObject.NULL:a).put("to",b==null?JSONObject.NULL:b);
    }
}
