// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;
import static org.agentos.lab.LiveCapabilityTest.*;
import static org.agentos.lab.LiveCapabilityStore.*;

public final class CapabilityRegistryTest {
    static JSONObject def(String name,String show) throws Exception {
        return new JSONObject().put("schema", LiveCapabilityDefinitions.ABI).put("abi",1).put("capId",name)
                .put("targets",new JSONObject().put("type","task").put("arity",1))
                .put("steps",new JSONArray().put(new JSONObject().put("id","view").put("kind","project").put("show",show)));
    }
    static JSONObject change(LiveCapabilityStore store,String id) throws Exception {
        return new JSONObject().put("requestId",id).put("expectedRootRev",store.snapshot().getString("rootRev"));
    }
    static JSONObject install(LiveCapabilityStore store,LiveCapabilityDefinitions defs,JSONObject definition,String id) throws Exception {
        JSONObject plan=defs.plan(change(store,"plan-"+id).put("scope","type").put("definition",definition));
        return change(store,id).put("planId",plan.get("planId")).put("planDigest",plan.get("planDigest"));
    }
    public static void main(String[] args) throws Exception {
        File root=Files.createTempDirectory("registry").toFile();
        LiveCapabilityStore store=new LiveCapabilityStore(root);
        AtomicLong now=new AtomicLong(0);
        var defs=new LiveCapabilityDefinitions(store,now::get);
        JSONObject a=def("time","elapsed").put("writeSet",new JSONArray().put("slot.a"));
        JSONObject req=install(store,defs,a,"first");
        check(store.snapshot().getString("rootRev").equals("r0"), "plan does not write");
        fails("PLAN_STALE",()->defs.mutate("apply",copy(req).put("planDigest","bad")));
        JSONObject receipt=defs.mutate("apply",req);
        now.set(999999);
        check(receipt.get("operationId").equals(defs.mutate("apply",req).get("operationId")), "replay after plan expired");
        JSONObject stale=install(store,defs,def("other","progress"),"other");
        now.addAndGet(300001);
        fails("PLAN_STALE",()->defs.mutate("apply",stale));
        fails("WRITE_CONFLICT",()->install(store,defs,copy(a).put("capId","another"),"bad1"));
        fails("DEPENDENCY_CYCLE",()->install(store,defs,copy(a).put("dependsOn",new JSONArray().put("time")),"bad2"));
        fails("UNSUPPORTED_PARAMETER",()->install(store,defs,copy(a).put("code","unexpected"),"bad3"));
        var dep=def("detail","compact").put("dependsOn",new JSONArray().put("time"));
        defs.mutate("apply",install(store,defs,dep,"detail"));
        fails("DEPENDENCY_CONFLICT",()->defs.mutate("disable",change(store,"off").put("capId","time")));
        defs.mutate("disable",change(store,"off-detail").put("capId","detail"));
        check(new LiveCapabilityStore(root).snapshot().getJSONObject("active").getJSONObject("time").getBoolean("enabled"),"unrelated item unchanged");
        JSONArray rows=new JSONArray();
        for(int i=0;i<2;i++) {
            File task=new File(root,"1"+i);
            check(task.mkdir(),"task directory");
            JSONObject runtime=new JSONObject().put("taskId",task.getName()).put("threadId","shared").put("turnId","sameTurn");
            if(i==1)runtime.put("carrierTaskId","10");
            Files.writeString(new File(task,"runtime-info.json").toPath(),runtime.toString());
            rows.put(new JSONObject().put("id",task.getName()).put("state","running").put("source","task").put("threadId","shared"));
        }
        rows.put(new JSONObject().put("id","probe-1").put("source","probe"));
        LiveCapabilitySources src=new LiveCapabilitySources(root,()->rows);
        JSONArray tasks=src.list();
        check(tasks.length()==2 && tasks.getJSONObject(0).getString("runRef").equals(tasks.getJSONObject(1).getString("runRef")),"carrier shared");
        fails("OBJECT_AMBIGUOUS",()->LiveCapabilitySources.resolve(tasks,new JSONObject().put("threadId","shared")));
        check(LiveCapabilitySources.resolve(tasks,new JSONObject().put("brokerTaskId","11")).getString("carrierTaskId").equals("10"),"bound");
        System.out.println("CapabilityRegistryTest: plans, expiry, graph, selectors, follower and restart passed");
    }
}
