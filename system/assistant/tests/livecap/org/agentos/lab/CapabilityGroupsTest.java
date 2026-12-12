// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;
import static org.agentos.lab.LiveCapabilityTest.*;
import static org.agentos.lab.LiveCapabilityStore.*;
import static org.agentos.lab.CapabilityRegistryTest.*;

public final class CapabilityGroupsTest {
    static final class World {
        final File dir;
        final JSONArray rows=new JSONArray();
        final LiveCapabilityStore store;
        final LiveCapabilityActions service;
        final JSONObject invoke;
        final String group;

        World() throws Exception {
            dir=Files.createTempDirectory("live-compare").toFile();
            store=new LiveCapabilityStore(new File(dir,"state"));
            for(int i=0;i<2;i++) {
                File task=new File(dir,"100"+i);
                check(task.mkdir(),"new directory");
                String thread="t"+i;
                Files.writeString(new File(task,"runtime-info.json").toPath(),new JSONObject()
                        .put("taskId",task.getName()).put("threadId",thread).put("turnId","turn"+i).toString());
                Files.writeString(new File(task,"request.json").toPath(),new JSONObject()
                        .put("id",task.getName()).put("conversationId",thread).toString());
                rows.put(new JSONObject().put("source","task").put("id",task.getName()).put("threadId",thread)
                        .put("state","running").put("title","work "+i).put("result",new JSONObject().put("text","same truncated summary")));
            }
            var sources=new LiveCapabilitySources(dir,()->rows);
            service=new LiveCapabilityActions(store,()->0,sources);
            var defs=new LiveCapabilityDefinitions(store,System::currentTimeMillis);
            var definition=new JSONObject(Files.readString(java.nio.file.Path.of("spec/live-capability/fixtures/compare.json")));
            String rev=defs.mutate("apply",install(store,defs,definition,"install")).getJSONObject("detail").getString("revId");
            JSONArray targets=new JSONArray(), objects=sources.list();
            for(int i=0;i<2;i++)targets.put(new JSONObject().put("objectRef",objects.getJSONObject(i).get("objectRef"))
                    .put("runRef",objects.getJSONObject(i).get("runRef")));
            invoke=change(store,"pair").put("capId","task.compare").put("revId",rev).put("targets",targets);
            var bad=copy(invoke);
            bad.getJSONArray("targets").put(1,targets.get(0));
            check(call("invoke",bad).getString("code").equals("SAME_RUN"),"same task");
            var accepted=call("invoke",invoke);
            group=accepted.getJSONObject("detail").getString("groupId");
            check(accepted.get("operationId").equals(call("invoke",invoke).get("operationId")), "no duplicate");
        }
        JSONObject call(String op,JSONObject args)throws Exception {return service.control("livecap/"+op,args,null);}
        JSONObject group() throws Exception {
            return call("group/get",new JSONObject().put("groupId",group)).getJSONObject("group");
        }
        void finish(int i,String text)throws Exception{
            File task=new File(dir,"100"+i);
            Files.writeString(new File(task,"result.txt").toPath(),text);
            Files.writeString(new File(task,"done").toPath(),"completed");
            rows.getJSONObject(i).put("state","done");
            service.refreshGroups();
        }
    }
    static String claim(int n,String scope)throws Exception{
        return new JSONObject().put("claims",new JSONArray().put(new JSONObject().put("key","builds")
                .put("scope",scope).put("unit","count").put("value",n))).toString();
    }
    public static void main(String[] args)throws Exception{
        var w=new World();
        check(w.group().getString("phase").equals("waiting"),"waiting");
        w.finish(0,claim(12,"today"));
        check(!w.group().has("decision"),"first alone does not settle");
        var edit=change(w.store,"edit").put("scope","instance").put("bindingId",w.group).put("expectedGeneration",1);
        var plan=w.call("plan",copy(edit).put("edit",new JSONObject().put("stepId","view").put("field","show").put("value","all")));
        var applied=w.call("apply",copy(edit).put("planId",plan.get("planId")).put("planDigest",plan.get("planDigest")));
        check(applied.getBoolean("ok") && w.group().getString("show").equals("all"),"edit in flight");
        w.finish(1,claim(15,"today"));
        JSONObject result=w.group();
        check(result.getString("decision").equals("different") && result.getJSONArray("evidence").length()==1,"full input difference");
        var rebooted=new LiveCapabilityActions(new LiveCapabilityStore(w.store.directory),()->0,new LiveCapabilitySources(w.dir,()->w.rows));
        rebooted.refreshGroups();
        check(EvolveObjects.canonical(result).equals(EvolveObjects.canonical(rebooted.control("livecap/group/get",
                new JSONObject().put("groupId",w.group),null).get("group"))),"stable after restart");
        JSONObject rev=change(w.store,"revert").put("scope","instance").put("bindingId",w.group).put("expectedGeneration",2);
        check(w.call("undo",rev).getBoolean("ok") && w.group().get("show").equals("differences"),"revert presentation");
        check(w.group().get("finishedAtMs").equals(result.get("finishedAtMs")),"never repeat calculation");
        check(!w.service.groupProjection().toString().contains("evidence"),"no raw comparison in feed");
        check(w.call("disable",change(w.store,"off").put("capId","task.compare")).getBoolean("ok"),"turn off type");
        check(w.service.groupProjection().getJSONArray("groups").length()==0 && w.group().has("evidence"),"release routing but retain work");
        JSONObject read=new JSONObject().put("groupId",w.group).put("member",1).put("offset",0);
        check(w.call("group/get",read).getJSONObject("source").getString("text").equals(claim(15,"today")),"correct exact turn");
        check(!w.call("group/get",new JSONObject()).getJSONArray("groups").getJSONObject(0).has("evidence"),"no raw evidence in index");
        Files.writeString(new File(w.dir,"1001/result.txt").toPath(),"replaced");
        check(!w.group().has("evidence") && !w.call("group/get",read).getBoolean("ok"),"changed result obstructs evidence");
        w.rows.remove(1);
        check(!w.group().has("decision") && w.group().getJSONArray("members").getJSONObject(1).getString("title").isEmpty(),"deleted source redacted");
        World eq=new World();eq.finish(1,claim(12,"today"));eq.finish(0,claim(12,"today"));
        check(eq.group().getString("decision").equals("equal"),"same explicit claim");
        JSONObject ok=eq.service.groupProjection().getJSONArray("groups").getJSONObject(0);
        check(eq.group().getString("summary").equals(ok.get("summary")),"verified decision reaches Fusion");
        Files.writeString(new File(eq.dir,"1001/result.txt").toPath(),claim(13,"today"));
        JSONObject changed=eq.call("group/get",new JSONObject()).getJSONArray("groups").getJSONObject(0);
        check(!changed.has("decision") && !changed.has("coverage") && !changed.has("leftDigest")
                && !changed.getBoolean("deferDone") && !ok.get("summary").equals(changed.get("summary")),
                "replaced result withdraws index conclusion and member deferral");
        check(eq.service.groupProjection().getJSONArray("groups").length()==0,
                "withdraw stale Fusion announcement and member routing");
        Files.writeString(new File(eq.dir,"1001/result.txt").toPath(),claim(12,"today"));
        check(eq.service.groupProjection().getJSONArray("groups").length()==1,"unchanged originals readable again");
        Files.delete(new File(eq.dir,"1000/result.txt").toPath());
        check(eq.service.groupProjection().getJSONArray("groups").length()==0,"missing original suppresses projection");
        World missing=new World();missing.rows.getJSONObject(1).put("state","failed");missing.service.refreshGroups();
        check(missing.group().getString("phase").equals("partial"),"failed member");
        check(!missing.group().getBoolean("deferDone"),"failure releases the other member");
        check(LiveCapabilityComparison.compare(claim(12,"today")+" accepted",claim(12,"today")+" rejected")
                .getString("decision").equals("inconclusive"),"do not ignore text after JSON");
        World expired=new World();expired.rows.remove(1);
        AtomicLong clock=new AtomicLong(expired.group().getLong("expiresAtMs"));
        new LiveCapabilityGroups(expired.store,new LiveCapabilitySources(expired.dir,()->expired.rows),clock::get).refresh();
        check(expired.store.snapshot().getJSONObject("bindings").getJSONObject(expired.group).getString("reason").equals("GROUP_TIMEOUT"),"missing source never treated as success");
        World halt=new World();
        check(halt.call("group/stop",change(halt.store,"stop").put("groupId",halt.group).put("expectedGeneration",1)).getBoolean("ok"),"stop group");
        check(halt.rows.getJSONObject(0).get("state").equals("running") && !halt.group().getBoolean("deferDone"),"no side effect");
        for(int i=0;i<17;i++){
            JSONObject repeat=copy(halt.invoke).put("requestId","pair-"+i).put("expectedRootRev",halt.store.snapshot().get("rootRev"));
            JSONObject accepted=halt.call("invoke",repeat);
            String gid=accepted.getJSONObject("detail").getString("groupId");
            check(halt.call("group/stop",change(halt.store,"stop-"+i).put("groupId",gid).put("expectedGeneration",1)).getBoolean("ok"),"retire group");
        }
        check(halt.group().getBoolean("detached") && halt.store.snapshot().getJSONObject("bindings").length()==16,"free retired slot");
        String longText="x".repeat(1400);
        JSONObject diff=LiveCapabilityComparison.compare(longText+"12",longText+"15");
        check(diff.getString("decision").equals("inconclusive") && diff.getJSONArray("evidence")
                .getJSONObject(0).getInt("offsetUtf16")>1200,"different beyond summary");
        check(LiveCapabilityComparison.compare(claim(12,"yesterday"),claim(12,"today")).get("decision").equals("inconclusive"),"different scope");
        System.out.println("CapabilityGroupsTest: independent runs, replay, projection, active edits, restore, timeout, stop and evidence passed");
    }
}
