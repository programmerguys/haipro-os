// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;
import static org.agentos.lab.LiveCapabilityStore.*;

public final class LiveCapabilityTest {
    static void check(boolean condition, String msg) {
        if (!condition) throw new AssertionError(msg);
    }
    interface Call {void run() throws Exception;}
    static void fails(String code, Call call) throws Exception {
        try { call.run(); }
        catch (Refusal e) { check(code.equals(e.getMessage()),"expected " + code + ", got " + e); return; }
        throw new AssertionError("expected failure " + code);
    }
    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("livecap-test").toFile();
        LiveCapabilityStore store = new LiveCapabilityStore(root);
        AtomicInteger user = new AtomicInteger(0);
        LiveCapabilityActions api = new LiveCapabilityActions(store, user::get);
        check(api.control("livecap/describe", null, null).getJSONArray("operations").length() == 24, "discoverable ops");
        check(api.control("livecap/status", null, null).getString("rootRev").equals("r0"), "empty graph");
        check(!api.control("livecap/status",new JSONObject().put("user",0),null).getBoolean("ok"),"no forged scope");
        user.set(10);
        check(!api.control("livecap/status", null, null).getBoolean("ok"), "owner only");
        user.set(0);
        check(!api.control("livecap/status", null, "otherThread").getBoolean("ok"), "no project leak");
        AtomicInteger writes = new AtomicInteger();
        Change set = draft -> {
            writes.incrementAndGet();
            JSONObject item = new JSONObject().put("enabled", true).put("definition", CapabilityRegistryTest.def("demo", "elapsed"));
            item.put("revId", store.blobs.putJson(item));
            draft.getJSONObject("active").put("demo", item);
            return new JSONObject();
        };
        JSONObject req = new JSONObject().put("requestId","r1").put("expectedRootRev","r0");
        JSONObject first = store.commit("apply",req,set);
        String op=first.getString("operationId");
        for (int i=0;i<100;i++) check(op.equals(store.commit("apply",req,set).getString("operationId")), "operation drift");
        check(writes.get()==1,"duplicate effect");
        check("not_applicable".equals(first.getString("acceptance")) && first.getJSONArray("targets").length()==0, "no false presentation");
        check(op.equals(api.control("livecap/receipt",new JSONObject().put("operationId", op),null).getString("operationId")),"operation lookup");
        check(op.equals(new LiveCapabilityStore(root).replay("apply",req).getString("operationId")), "durable receipt");
        fails("IDEMPOTENCY_CONFLICT", ()->store.commit("apply",copy(req).put("other",true),set));
        fails("IDEMPOTENCY_CONFLICT", ()->store.commit("undo",req,set));
        fails("REV_CONFLICT", ()->store.commit("apply",copy(req).put("requestId","r2"),set));
        JSONObject concurrent = new JSONObject().put("expectedRootRev",first.getString("rootRev"));
        var executor = Executors.newFixedThreadPool(4);
        var succeeded = new AtomicInteger();
        var conflicted = new AtomicInteger();
        for(int i=0;i<16;i++){
            String id="race"+i;
            executor.execute(()->{
                try {store.commit("apply",copy(concurrent).put("requestId",id),set);succeeded.incrementAndGet();}
                catch(Exception e){if("REV_CONFLICT".equals(e.getMessage()))conflicted.incrementAndGet();}
            });
        }
        executor.shutdown();
        check(executor.awaitTermination(5,TimeUnit.SECONDS)&&succeeded.get()==1&&conflicted.get()==15,"CAS");
        JSONObject before=store.snapshot();
        fails("BAD_CHANGE",()->store.commit("apply",new JSONObject().put("requestId","bad").put("expectedRootRev",before.getString("rootRev")),
                tmp->{ tmp.getJSONObject("active").put("shouldNeverBeWritten",true);throw new Refusal("BAD_CHANGE"); }));
        check(EvolveObjects.canonical(store.snapshot()).equals(EvolveObjects.canonical(before)), "no half write");
        Files.writeString(new File(root,"current.json").toPath(),before.put("seq",111).toString());
        JSONObject recovery = new LiveCapabilityStore(root).snapshot();
        check(recovery.getBoolean("readOnly") && recovery.getString("rootRev").equals(first.getString("rootRev")),
                "corruption falls back to the prior, verified read-only root");
        System.out.println("LiveCapabilityTest: owner, CAS, receipt replay x100, conflicts, restart and corruption passed");
    }
}
