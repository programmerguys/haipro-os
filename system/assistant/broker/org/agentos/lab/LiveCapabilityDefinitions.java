// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;
import static org.agentos.lab.LiveCapabilityStore.*;
import static org.agentos.lab.LiveCapabilityActions.only;

/** Closed, data-only algebra. Rendering and execution use the same verified definition.
 * A plan is a short-lived proposal. Neither a caller nor an exported action can inject code.
 */
final class LiveCapabilityDefinitions {
    static final String ABI = "haipro.live-capability/1";
    static final int MAX_CAPS = 32;
    private final LiveCapabilityStore store;
    private final LongSupplier clock;
    private final Map<String, JSONObject> plans = new LinkedHashMap<>();

    LiveCapabilityDefinitions(LiveCapabilityStore store, LongSupplier clock) {
        this.store = store;
        this.clock = clock;
    }

    static String type(JSONObject def) throws Exception { return def.getJSONObject("targets").getString("type"); }
    static int arity(JSONObject def) throws Exception { return def.getJSONObject("targets").getInt("arity"); }
    static String show(JSONObject def) throws Exception {
        JSONArray steps = def.getJSONArray("steps");
        return steps.getJSONObject(steps.length()-1).getString("show");
    }

    static void validate(JSONObject def) throws Exception {
        only(def, "schema","capId","abi","targets","requires","dependsOn","writeSet","steps","notify");
        require(ABI.equals(def.opt("schema")) && Integer.valueOf(1).equals(def.opt("abi")), "BASE_INCOMPATIBLE");
        require(key(def,"capId").matches("[a-z][a-z0-9.-]{0,63}"), "BAD_CAP_ID");
        JSONObject target = def.getJSONObject("targets");
        only(target,"type","arity","distinctRuns");
        String type = type(def);
        int n = arity(def);
        require(Integer.valueOf(n).equals(target.opt("arity")) && (n==1 || n==2) &&
                (type.equals("task") || (type.equals("screenshot") && n==1)), "UNSUPPORTED_TARGET");
        require(n==1 || Boolean.TRUE.equals(target.opt("distinctRuns")), "DISTINCT_RUNS_REQUIRED");
        for (String field : List.of("requires","dependsOn","writeSet")) {
            if (!def.has(field)) continue;
            JSONArray values = def.getJSONArray(field);
            Set<String> seen = new HashSet<>();
            require(values.length()<=16,"TOO_MANY_KEYS");
            for (int i=0;i<values.length();i++) {
                Object v = values.get(i);
                require(v instanceof String && ((String)v).matches("[a-z][a-z0-9.-]{0,63}") && seen.add((String)v), "INVALID_KEYS");
                if (field.equals("requires")) require(Set.of("task.terminal.v1","task.result.v1","task.region.v1","screenshot.source.v1").contains(v),
                        "BASE_INCOMPATIBLE");
            }
        }
        JSONArray steps = def.getJSONArray("steps");
        require(steps.length()==(n==2 ? 3 : 1), "UNSUPPORTED_OPERATOR");
        Set<String> ids = new HashSet<>();
        for(int i=0;i<steps.length();i++) {
            JSONObject s = steps.getJSONObject(i);
            require(ids.add(key(s,"id")), "DUPLICATE_STEP");
            String kind = s.getString("kind");
            if(i>0) {
                JSONArray after = s.getJSONArray("after");
                require(after.length()==1 && steps.getJSONObject(i-1).getString("id").equals(after.get(0)), "BAD_GRAPH");
            }
            if(n==2 && i==0) {
                only(s,"id","kind","inputs");
                require(kind.equals("allTerminal") && "[\"left\",\"right\"]".equals(s.getJSONArray("inputs").toString()), "UNSUPPORTED_OPERATOR");
            } else if(n==2 && i==1) {
                only(s,"id","kind","after","coverage");
                require(kind.equals("compareClaims") && "full".equals(s.opt("coverage")),"UNSUPPORTED_OPERATOR");
            } else {
                only(s,"id","kind","after","show","equal");
                require(i!=0 || !s.has("after"), "BAD_GRAPH");
                require(kind.equals("project"), "UNSUPPORTED_OPERATOR");
                Set<String> views = n==2 ? Set.of("all","differences") :
                        type.equals("task") ? Set.of("elapsed","progress","compact") : Set.of("citation");
                require(views.contains(s.get("show")), "UNSUPPORTED_PROJECTION");
                require(!s.has("equal") || (n==2 && "oneLine".equals(s.get("equal"))), "UNSUPPORTED_PROJECTION");
            }
        }
        if(def.has("notify")) {
            JSONObject notify=def.getJSONObject("notify");
            only(notify,"memberDone","needs","failed","groupDone");
            require(n==2 && "inherit".equals(notify.opt("needs")) && "inherit".equals(notify.opt("failed"))
                    && "once".equals(notify.opt("groupDone")) && Set.of("defer","inherit").contains(notify.getString("memberDone")),
                    "UNSUPPORTED_NOTIFICATION");
        }
    }

    synchronized JSONObject plan(JSONObject args) throws Exception {
        only(args,"requestId","expectedRootRev","scope","definition");
        key(args,"requestId");
        require("type".equals(args.opt("scope")),"UNSUPPORTED_SCOPE");
        JSONObject definition=copy(args.getJSONObject("definition"));
        validate(definition);
        JSONObject current=store.snapshot();
        require(current.getString("rootRev").equals(args.opt("expectedRootRev")),"REV_CONFLICT");
        String id=definition.getString("capId");
        JSONObject candidate=copy(current.getJSONObject("active"));
        candidate.put(id,new JSONObject().put("definition", definition).put("enabled",true));
        checkGraph(candidate);
        String planId = "plan-"+UUID.randomUUID();
        JSONObject plan = new JSONObject().put("planId",planId).put("planDigest",digest("definition",args))
                .put("expectedRootRev",args.get("expectedRootRev")).put("definition",definition)
                .put("expiresAtMs",clock.getAsLong()+300_000).put("route","genui").put("requiresReload",false)
                .put("affectedTargets",new JSONArray().put(type(definition))).put("scope","type");
        if (plans.size()>=64) plans.remove(plans.keySet().iterator().next());
        plans.put(planId,plan);
        return copy(plan);
    }

    synchronized JSONObject preview(JSONObject args) throws Exception {
        JSONObject p=plans.get(key(args,"planId"));
        require(p!=null && clock.getAsLong()<p.getLong("expiresAtMs") && p.getString("planDigest").equals(args.opt("planDigest"))
                && p.getString("expectedRootRev").equals(store.snapshot().getString("rootRev")), "PLAN_STALE");
        return copy(p);
    }

    private static void visit(String cap, JSONObject all, Set<String> visiting, Set<String> visited) throws Exception {
        if (visited.contains(cap)) return;
        JSONObject row = all.optJSONObject(cap);
        require(row!=null && row.getBoolean("enabled"), "DEPENDENCY_CONFLICT");
        require(visiting.add(cap),"DEPENDENCY_CYCLE");
        JSONArray deps=row.getJSONObject("definition").optJSONArray("dependsOn");
        for(int i=0;deps!=null && i<deps.length();i++) visit(deps.getString(i),all,visiting,visited);
        visiting.remove(cap);
        visited.add(cap);
    }

    static void checkGraph(JSONObject all) throws Exception {
        require(all.length()<=MAX_CAPS,"CAPACITY_EXCEEDED");
        Set<String> outputs = new HashSet<>(), visited = new HashSet<>();
        for (var keys=all.keys(); keys.hasNext();) {
            String name=keys.next();
            JSONObject row=all.getJSONObject(name);
            if(!row.getBoolean("enabled")) continue;
            visit(name,all,new HashSet<>(),visited);
            JSONObject definition=row.getJSONObject("definition");
            JSONArray writes=definition.optJSONArray("writeSet");
            for(int i=0;writes!=null && i<writes.length();i++) require(outputs.add(writes.getString(i)),"WRITE_CONFLICT");
        }
    }

    JSONObject mutate(String op, JSONObject args) throws Exception {
        JSONObject duplicate=store.replay(op,args);
        if(duplicate!=null) return duplicate;
        boolean install=op.equals("apply");
        if(install) only(args,"requestId","expectedRootRev","planId","planDigest");
        else only(args,"requestId","expectedRootRev","capId","targetRev","scope");
        require("type".equals(args.optString("scope","type")),"UNSUPPORTED_SCOPE");
        JSONObject plan=install?preview(args):null;
        String id=install?plan.getJSONObject("definition").getString("capId"):key(args,"capId");
        return store.commit(op,args,next->{
            JSONObject active=next.getJSONObject("active");
            JSONObject old=active.optJSONObject(id);
            if(!install && !op.equals("undo")) require(old!=null,"CAPABILITY_NOT_FOUND");
            JSONObject item;
            if(install) {
                require(plan.getString("expectedRootRev").equals(next.getString("rootRev")) &&
                        clock.getAsLong()<plan.getLong("expiresAtMs"),"PLAN_STALE");
                item=new JSONObject().put("definition",plan.getJSONObject("definition")).put("enabled",true);
            } else if(op.equals("disable") || op.equals("enable")) {
                item=copy(old).put("enabled",op.equals("enable"));
            } else if(op.equals("undo")) {
                item=new LiveCapabilityHistory(store).restore(next,id,args.optString("targetRev",""));
            } else {
                throw new Refusal("LIVE_CAP_NOT_READY");
            }
            String before=old==null?"absent":old.getString("revId");
            String rev="absent";
            if(item==null) active.remove(id);
            else {
                item.remove("revId");
                if(!op.equals("undo")) item.put("parent",before);
                rev=store.blobs.putJson(item);
                item.put("revId",rev);
                active.put(id,item);
            }
            if (item==null || !item.getBoolean("enabled")) LiveCapabilityGroups.deactivate(next,id);
            checkGraph(active);
            LiveCapabilityHistory.entry(next,id,op,before,rev);
            return new JSONObject().put("capId",id).put("revId",rev).put("enabled",item!=null && item.getBoolean("enabled"));
        });
    }
}
