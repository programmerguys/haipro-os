// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;
import static org.agentos.lab.LiveCapabilityStore.*;
import static org.agentos.lab.LiveCapabilityActions.only;

/** Coordinates pairs, without steering, restarting, answering or otherwise modifying either task.
 * The Fusion worker reads projection() so no call back into Fusion can be made under the store lock.
 */
final class LiveCapabilityGroups {
    static final long WAIT_MS=600_000L;
    private final LiveCapabilityStore store;
    private final LiveCapabilitySources sources;
    private final LongSupplier clock;
    private final Object signal = new Object();
    private final Map<String,JSONObject> plans=new LinkedHashMap<>();
    private boolean dirty=true;

    LiveCapabilityGroups(LiveCapabilityStore store, LiveCapabilitySources sources, LongSupplier clock) {
        this.store=store;
        this.sources=sources;
        this.clock=clock;
    }

    void start(java.util.function.IntSupplier foreground) {
        Thread worker=new Thread(()->{
            boolean active=false;
            while(!Thread.currentThread().isInterrupted()){
                try {
                    synchronized(signal){
                        while(!dirty && !active)signal.wait();
                        if(!dirty)signal.wait(1500);
                        dirty=false;
                    }
                    active=hasWork();
                    if(active && foreground.getAsInt()==0) refresh();
                } catch(InterruptedException stopped) {Thread.currentThread().interrupt();}
                catch(Exception e){active=true;}
            }
        },"livecap-comparison");
        worker.setDaemon(true);
        worker.start();
    }

    private boolean hasWork() throws Exception {
        JSONObject all=store.snapshot().getJSONObject("bindings");
        for(var keys=all.keys();keys.hasNext();)if("waiting".equals(all.getJSONObject(keys.next()).opt("phase")))return true;
        return false;
    }

    private static void publish() {
        try {Class.forName("org.agentos.lab.LiveGroupAlerts").getMethod("changed").invoke(null);}
        catch(ReflectiveOperationException | LinkageError ignored){ /* Old Home: task result remains readable. */ }
    }

    private static boolean acknowledged(String id,long generation) {
        try {return Boolean.TRUE.equals(Class.forName("org.agentos.lab.LiveGroupAlerts")
                .getMethod("acknowledged",String.class,long.class).invoke(null,id,generation));}
        catch(ReflectiveOperationException | LinkageError ignored){return false;}
    }

    void wake(){
        synchronized(signal){dirty=true;signal.notifyAll();}
        publish();
    }

    static void deactivate(JSONObject root,String cap) throws Exception {
        JSONObject all=root.getJSONObject("bindings");
        for(var keys=all.keys();keys.hasNext();){
            JSONObject g=all.getJSONObject(keys.next());
            if(!cap.equals(g.opt("capId")))continue;
            if("waiting".equals(g.opt("phase")))g.put("phase","stopped").put("reason","CAPABILITY_DISABLED");
            g.put("generation",g.getLong("generation")+1).put("deferDone",false).put("detached",true);
        }
    }

    static JSONObject member(JSONObject row) throws Exception {
        require("phone".equals(row.opt("source")) && !row.isNull("runRef"),"RESULT_INCOMPLETE");
        JSONObject compact=new JSONObject();
        for(String k:List.of("source","objectRef","runRef","brokerTaskId","carrierTaskId","threadId","turnId","state")){
            String v=row.getString(k);
            require(!v.isEmpty() && v.length()<=128,"INVALID_IDENTITY");
            compact.put(k,v);
        }
        String title=row.optString("title","");
        return compact.put("title",title.substring(0,title.offsetByCodePoints(0,Math.min(160,title.codePointCount(0,title.length())))));
    }

    /** Keep completed comparisons readable without allocating a permanent live slot to every past pair.
     * Only retired leases qualify. Keep the last 32 retired local views, never remove an underlying task. */
    private static void freeSlot(JSONObject root, JSONObject bindings,long now) throws Exception {
        if(bindings.length()<16)return;
        JSONObject oldest=null;
        for(var keys=bindings.keys();keys.hasNext();){
            JSONObject item=bindings.getJSONObject(keys.next());
            if("waiting".equals(item.get("phase")) ||
                    (item.optBoolean("deferDone") && item.optLong("expiresAtMs")>now))continue;
            if(oldest==null || oldest.getLong("createdAtMs")>item.getLong("createdAtMs"))oldest=item;
        }
        require(oldest!=null,"GROUP_CAPACITY");
        JSONArray archive=root.optJSONArray("retiredGroups");
        if(archive==null){archive=new JSONArray();root.put("retiredGroups",archive);}
        bindings.remove(oldest.getString("groupId"));
        archive.put(oldest.put("detached",true).put("deferDone",false));
        if(archive.length()>32)archive.remove(0);
    }

    JSONObject bind(JSONObject args,JSONObject def) throws Exception {
        JSONObject seen=store.replay("invoke",args);
        if(seen!=null)return seen;
        JSONArray targets=args.getJSONArray("targets"), tasks=sources.list(), members=new JSONArray();
        require(targets.length()==2,"INVALID_TARGETS");
        for(int i=0;i<2;i++){
            JSONObject ref=targets.getJSONObject(i);
            only(ref,"objectRef","runRef");
            key(ref,"objectRef"); key(ref,"runRef");
            members.put(member(LiveCapabilitySources.resolve(tasks,ref)));
        }
        JSONObject a=members.getJSONObject(0),b=members.getJSONObject(1);
        for(String id:List.of("objectRef","runRef","carrierTaskId"))require(!a.get(id).equals(b.get(id)),"SAME_RUN");
        require(!a.get("threadId").equals(b.get("threadId")) || !a.get("turnId").equals(b.get("turnId")), "SAME_RUN");
        JSONObject notify=def.optJSONObject("notify");
        boolean defer=notify!=null && "defer".equals(notify.opt("memberDone"));
        long now=clock.getAsLong();
        String id="g-"+UUID.randomUUID();
        JSONObject g=new JSONObject().put("groupId",id).put("capId",args.get("capId")).put("revId",args.get("revId"))
                .put("generation",1).put("phase","waiting").put("members",members).put("createdAtMs",now)
                .put("expiresAtMs",now+WAIT_MS).put("deferDone",defer).put("show",LiveCapabilityDefinitions.show(def))
                .put("summary","等待两项任务完成");
        JSONObject receipt=store.commit("invoke",args,next->{
            JSONObject installed=next.getJSONObject("active").getJSONObject(args.getString("capId"));
            require(installed.getBoolean("enabled") && installed.get("revId").equals(args.get("revId")),"STALE_TARGET");
            JSONObject bindings=next.getJSONObject("bindings");
            freeSlot(next,bindings,now);
            for(var keys=bindings.keys();keys.hasNext();){
                JSONObject prior=bindings.getJSONObject(keys.next());
                if(!prior.optBoolean("deferDone") || prior.optLong("expiresAtMs")<=now || !defer)continue;
                JSONArray priorMembers=prior.getJSONArray("members");
                for(int i=0;i<priorMembers.length();i++){
                    Object run=priorMembers.getJSONObject(i).get("runRef");
                    require(!run.equals(a.get("runRef")) && !run.equals(b.get("runRef")),"WRITE_CONFLICT");
                }
            }
            bindings.put(id,g);
            return new JSONObject().put("groupId",id).put("generation",1).put("acknowledged",false);
        });
        wake();
        return receipt;
    }

    // A Fusion refresh already owns the feed lock. Validate pinned physical runs without asking
    // Fusion for the task list again. Fusion separately checks the row identities before use.
    private void verifyResult(JSONObject group,int index,JSONObject member) throws Exception {
        if(!group.has("leftDigest") && !group.has("rightDigest") && !"finished".equals(group.opt("phase")))return;
        String expected=group.optString(index==0?"leftDigest":"rightDigest","");
        require(!expected.isEmpty() && expected.equals(EvolveObjects.sha256(sources.fullText(member))),"SOURCE_CHANGED");
    }

    /** Called only by Fusion. Exclude titles, result text and evidence from this projection. */
    JSONObject projection() throws Exception {
        JSONObject all=store.snapshot().getJSONObject("bindings");
        JSONArray result=new JSONArray();
        for(var keys=all.keys();keys.hasNext();) {
            JSONObject g=all.getJSONObject(keys.next());
            if(g.optBoolean("detached") || g.optString("phase").equals("stopped"))continue;
            try {
                for(int i=0;i<2;i++) verifyResult(g,i,g.getJSONArray("members").getJSONObject(i));
            } catch(Refusal changed) {
                // Do not issue a stale announcement or silence either original task.
                continue;
            }
            for(int i=0;i<2;i++){
                JSONObject member=g.getJSONArray("members").getJSONObject(i);
                member.remove("title");member.remove("carrierTaskId");member.remove("runRef");member.remove("objectRef");
            }
            for(String field:List.of("leftDigest","rightDigest","evidence","previousShow"))g.remove(field);
            result.put(g);
        }
        return new JSONObject().put("groups",result);
    }

    static JSONObject lookup(JSONObject root,String id) throws Exception {
        JSONObject g=root.getJSONObject("bindings").optJSONObject(id);
        require(g!=null,"GROUP_NOT_FOUND");
        return g;
    }

    private JSONObject visible(JSONObject g,JSONArray rows,boolean detail) throws Exception {
        JSONArray members=g.getJSONArray("members");
        boolean unavailable=false;
        for(int i=0;i<2;i++){
            JSONObject target=members.getJSONObject(i);
            try{
                JSONObject current=LiveCapabilitySources.resolve(rows,new JSONObject()
                        .put("objectRef",target.get("objectRef")).put("runRef",target.get("runRef")));
                verifyResult(g,i,current);
            }catch(Refusal absent){
                target.put("title","").put("state","unavailable");
                unavailable=true;
            }
        }
        if(!detail || unavailable) g.remove("evidence");
        if(unavailable){
            for(int i=0;i<2;i++)members.getJSONObject(i).put("title","");
            g.put("summary","原始来源暂不可核验").put("reason","SOURCE_UNAVAILABLE");
            g.put("deferDone",false);
            for(String field:List.of("leftDigest","rightDigest","decision","coverage","basis"))g.remove(field);
        }
        return g;
    }

    private static JSONObject selected(JSONObject root, String id) throws Exception {
        if(!root.optBoolean("readOnly")){
            JSONArray retired=root.optJSONArray("retiredGroups");
            for(int i=0;retired!=null && i<retired.length();i++)
                if(id.equals(retired.getJSONObject(i).opt("groupId")))return retired.getJSONObject(i);
        }
        return lookup(root,id);
    }

    private JSONObject readSource(JSONObject group,JSONObject args,JSONArray rows) throws Exception {
        Object n=args.opt("member"),at=args.opt("offset");
        require(Integer.valueOf(0).equals(n)||Integer.valueOf(1).equals(n),"INVALID_ARGUMENT");
        require(at==null||at instanceof Integer,"INVALID_PAGE");
        int index=args.getInt("member"),offset=args.optInt("offset",0);
        JSONObject member=group.getJSONArray("members").getJSONObject(index);
        JSONObject current=LiveCapabilitySources.resolve(rows,new JSONObject().put("objectRef",member.get("objectRef")).put("runRef",member.get("runRef")));
        String text=sources.fullText(current);
        String sha=EvolveObjects.sha256(text);
        require(sha.equals(group.opt(index==0?"leftDigest":"rightDigest")),"SOURCE_UNAVAILABLE");
        require(offset>=0 && offset<text.length() && !Character.isLowSurrogate(text.charAt(offset)), "INVALID_PAGE");
        int end=Math.min(text.length(),offset+4096);
        if(end<text.length() && Character.isLowSurrogate(text.charAt(end)))end--;
        return new JSONObject().put("text",text.substring(offset,end)).put("offset",offset)
                .put("nextOffset",end==text.length()?JSONObject.NULL:end).put("runRef",member.get("runRef")).put("sha256",sha);
    }

    JSONObject get(JSONObject args) throws Exception {
        only(args,"groupId","member","offset");
        require(!args.has("offset") || args.has("member"),"INVALID_ARGUMENT");
        require(!args.has("member") || args.has("groupId"),"INVALID_ARGUMENT");
        JSONObject root=store.snapshot();
        JSONObject out=new JSONObject().put("rootRev",root.get("rootRev"));
        JSONArray available=sources.list();
        if(args.has("groupId")){
            String id=key(args,"groupId");
            JSONObject group=selected(root,id);
            if(args.has("member")) return out.put("source",readSource(group,args,available));
            return out.put("group",visible(group,available,true)).put("acknowledged",group.optBoolean("deferDone")
                    && group.getLong("expiresAtMs")>clock.getAsLong() && acknowledged(id,group.getLong("generation")));
        }
        JSONArray retired=root.optJSONArray("retiredGroups");
        JSONObject bindings=root.getJSONObject("bindings");
        JSONArray rows=new JSONArray();
        for(var keys=bindings.keys();keys.hasNext();)rows.put(visible(bindings.getJSONObject(keys.next()),available,false));
        if(!root.optBoolean("readOnly") && retired!=null)for(int i=retired.length()-1;i>=0;i--)
            rows.put(visible(retired.getJSONObject(i),available,false));
        return out.put("groups",rows);
    }

    private static void requireCurrent(JSONObject g,JSONObject args) throws Exception {
        Object expected=args.opt("expectedGeneration");
        require((expected instanceof Long || expected instanceof Integer) && g.getLong("generation")==((Number)expected).longValue(),"STALE_TARGET");
    }

    synchronized JSONObject plan(JSONObject args) throws Exception {
        only(args,"scope","bindingId","requestId","expectedRootRev","expectedGeneration","edit");
        key(args,"requestId");
        JSONObject root=store.snapshot(),g=lookup(root,key(args,"bindingId"));
        requireCurrent(g,args);
        require(root.get("rootRev").equals(args.opt("expectedRootRev")),"REV_CONFLICT");
        JSONObject edit=args.getJSONObject("edit");
        only(edit,"stepId","field","value");
        require("view".equals(edit.opt("stepId")) && "show".equals(edit.opt("field")) &&
                ("all".equals(edit.opt("value"))||"differences".equals(edit.opt("value"))),"UNSUPPORTED_OPERATOR");
        String id="instance-"+UUID.randomUUID();
        JSONObject plan=copy(args).put("planId",id).put("planDigest",digest("instance",args))
                .put("effectCount",0).put("expiresAtMs",clock.getAsLong()+300000).put("previous",g.get("show"));
        if(plans.size()>=64)plans.remove(plans.keySet().iterator().next());
        plans.put(id,plan);
        return copy(plan);
    }

    synchronized JSONObject preview(JSONObject args) throws Exception {
        JSONObject p=plans.get(key(args,"planId"));
        require(p!=null && clock.getAsLong()<p.getLong("expiresAtMs") && p.get("planDigest").equals(args.opt("planDigest")),"PLAN_STALE");
        JSONObject root=store.snapshot();
        require(root.get("rootRev").equals(p.get("expectedRootRev")),"PLAN_STALE");
        requireCurrent(lookup(root,p.getString("bindingId")),p);
        return copy(p);
    }

    JSONObject change(String method,JSONObject args) throws Exception {
        if(method.equals("apply")) only(args,"scope","bindingId","expectedGeneration","requestId","expectedRootRev","planId","planDigest");
        else if(method.equals("undo")) only(args,"scope","bindingId","expectedGeneration","requestId","expectedRootRev");
        else only(args,"groupId","expectedGeneration","requestId","expectedRootRev");
        JSONObject duplicate=store.replay(method,args);
        if(duplicate!=null)return duplicate;
        String id=key(args,method.startsWith("group/")?"groupId":"bindingId");
        JSONObject p=method.equals("apply")?preview(args):null;
        if(p!=null)require(id.equals(p.get("bindingId")) && p.get("expectedRootRev").equals(args.opt("expectedRootRev")),"PLAN_STALE");
        JSONObject receipt=store.commit(method,args,root->{
            JSONObject g=lookup(root,id);
            requireCurrent(g,args);
            require(!g.optBoolean("detached"),"CAPABILITY_DISABLED");
            switch(method){
                case "group/stop":
                    g.put("phase","stopped").put("deferDone",false).put("summary","已停止组合，原任务不受影响");
                    break;
                case "group/retry":
                    require("partial".equals(g.opt("phase")),"GROUP_RETRY_UNAVAILABLE");
                    g.put("phase","waiting").put("deferDone",false).put("expiresAtMs",clock.getAsLong()+WAIT_MS)
                            .put("summary","正在重新读取两项结果");
                    for(String field:List.of("decision","evidence","reason","finishedAtMs"))g.remove(field);
                    break;
                case "undo":
                    require(g.has("previousShow"),"HISTORY_EMPTY");
                    g.put("show",g.remove("previousShow"));
                    break;
                case "apply":
                    g.put("previousShow",g.get("show")).put("show",p.getJSONObject("edit").getString("value"));
                    break;
                default:throw new Refusal("LIVE_CAP_NOT_READY");
            }
            long generation=g.getLong("generation")+1;
            g.put("generation",generation);
            return new JSONObject().put("groupId",id).put("generation",generation);
        });
        wake();
        return receipt;
    }

    /** No source reads under the store lock. Only publish if the input generation is still current. */
    void refresh() throws Exception {
        JSONObject pending=store.snapshot().getJSONObject("bindings");
        if(pending.length()==0)return;
        JSONArray rows;
        try {rows=sources.list();}
        catch(Exception unavailable){ rows=new JSONArray(); }
        boolean changed=false;
        long now=clock.getAsLong();
        for(var keys=pending.keys();keys.hasNext();){
            String id=keys.next();
            JSONObject g=pending.getJSONObject(id);
            if(!"waiting".equals(g.get("phase")))continue;
            String before=EvolveObjects.canonical(g);
            evaluate(g,rows,now);
            if(before.equals(EvolveObjects.canonical(g)))continue;
            changed |= store.updateBindings(root->{
                JSONObject actual=root.getJSONObject("bindings").optJSONObject(id);
                if(actual==null || !before.equals(EvolveObjects.canonical(actual)))return null;
                root.getJSONObject("bindings").put(id,g);
                return g;
            });
        }
        if(changed)publish();
    }

    private void evaluate(JSONObject g,JSONArray rows,long now) throws Exception {
        JSONArray members=g.getJSONArray("members");
        String[] texts=new String[2];
        if(now>=g.getLong("expiresAtMs")) {
            g.put("decision","partial").put("phase","partial").put("reason","GROUP_TIMEOUT")
                    .put("deferDone",false).put("finishedAtMs",now).put("summary","等待超时，原任务仍可查看");
            return;
        }
        JSONObject result=null;
        int finished=0;
        for(int i=0;i<2;i++){
            JSONObject target=members.getJSONObject(i);
            try {
                JSONObject current=LiveCapabilitySources.resolve(rows,new JSONObject().put("objectRef",target.get("objectRef"))
                        .put("runRef",target.get("runRef")));
                String state=current.getString("state");
                target.put("state",state);
                if(state.equals("failed") || state.equals("stopped")){result=LiveCapabilityComparison.partial("MEMBER_FAILED");break;}
                if(state.equals("done"))finished++;
            } catch(Refusal missing){target.put("state","unavailable");}
        }
        if(result==null && finished==2){
            try{
                for(int i=0;i<2;i++)texts[i]=sources.fullText(members.getJSONObject(i));
                result=LiveCapabilityComparison.compare(texts[0],texts[1]);
            } catch(Refusal missing){result=LiveCapabilityComparison.partial(missing.getMessage());}
        }
        if(result==null)return;
        for(var keys=result.keys();keys.hasNext();){String key=keys.next();g.put(key,result.get(key));}
        if ("partial".equals(result.get("decision"))) g.put("deferDone",false);
        g.put("finishedAtMs",now).put("phase","partial".equals(result.get("decision"))?"partial":"finished");
    }
}
