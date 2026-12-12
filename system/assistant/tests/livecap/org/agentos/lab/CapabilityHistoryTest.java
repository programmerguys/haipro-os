// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.nio.file.Files;
import org.json.JSONObject;
import static org.agentos.lab.LiveCapabilityTest.*;
import static org.agentos.lab.CapabilityRegistryTest.*;

public final class CapabilityHistoryTest {
    public static void main(String[] args) throws Exception {
        var folder=Files.createTempDirectory("history").toFile();
        var store=new LiveCapabilityStore(folder);
        var defs=new LiveCapabilityDefinitions(store,System::currentTimeMillis);
        String a1=defs.mutate("apply",install(store,defs,def("a","elapsed"),"a1")).getJSONObject("detail").getString("revId");
        String b1=defs.mutate("apply",install(store,defs,def("b","progress"),"b1")).getJSONObject("detail").getString("revId");
        defs.mutate("apply",install(store,defs,def("a","compact"),"a2"));
        defs.mutate("apply",install(store,defs,def("c","compact"),"c1"));
        JSONObject before=store.snapshot().getJSONObject("active");
        fails("UNKNOWN_REVISION",()->defs.mutate("undo",change(store,"wrong").put("capId","a").put("targetRev",b1)));
        JSONObject undo=change(store,"only-a").put("capId","a");
        JSONObject result=defs.mutate("undo",undo);
        var next=new LiveCapabilityStore(folder);
        JSONObject active=next.snapshot().getJSONObject("active");
        check(a1.equals(active.getJSONObject("a").getString("revId")),"restore A1");
        for(String key : new String[]{"b","c"})
            check(EvolveObjects.canonical(active.get(key)).equals(EvolveObjects.canonical(before.get(key))),"unchanged "+key);
        check(result.getString("operationId").equals(next.replay("undo",undo).getString("operationId")),"undo replay");
        var history=new LiveCapabilityHistory(next);
        check(!history.query("export",new JSONObject().put("capId","a")).has("bindings"),"portable");
        defs.mutate("undo",change(store,"remove").put("capId","b"));
        check(!store.snapshot().getJSONObject("active").has("b"),"initial undo removes action");
        Files.writeString(store.blobs.path(b1).toPath(),"broken");
        fails("REVISION_DAMAGED",()->defs.mutate("undo",change(store,"corrupt").put("capId","b")));
        check(!store.snapshot().getJSONObject("active").has("b"),"no partial restore");
        System.out.println("CapabilityHistoryTest: targeted undo, replay, restart, damaged blob and isolated export passed");
    }
}
