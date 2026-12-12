// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.nio.file.Files;
import org.json.JSONObject;
import static org.agentos.lab.LiveCapabilityTest.*;
import static org.agentos.lab.CapabilityRegistryTest.*;

public final class CapabilityHistoryTest {
    private static void legacyRescue() throws Exception {
        var folder = Files.createTempDirectory("legacy-clean").toFile();
        var store = new LiveCapabilityStore(folder);
        var defs = new LiveCapabilityDefinitions(store, System::currentTimeMillis);
        String a1 = defs.mutate("apply", install(store, defs, def("a", "elapsed"), "a1")).getJSONObject("detail").getString("revId");
        defs.mutate("apply", install(store, defs, def("b", "progress"), "b1"));
        defs.mutate("undo", change(store, "remove-b").put("capId", "b"));
        // Prior clean roots have a rescue receipt but no per-capability entries or epoch.
        store.commit("rescue", change(store, "legacy-rescue"), next -> {
            next.put("active", new JSONObject());
            return new JSONObject().put("clean", true);
        });
        JSONObject legacy = store.snapshot();
        legacy.remove("lastRescueSeq");
        legacy.remove("checksum");
        legacy.put("checksum", EvolveObjects.sha256(EvolveObjects.canonical(legacy)));
        Files.writeString(folder.toPath().resolve("current.json"), legacy.toString());
        var reopened = new LiveCapabilityStore(folder);
        var history = new LiveCapabilityHistory(reopened);
        JSONObject diff = history.query("diff", new JSONObject().put("capId", "a").put("fromRev", "absent").put("toRev", a1));
        check(diff.isNull("from") && a1.equals(diff.getJSONObject("to").get("revId")), "legacy clean can still diff");
        var edits = new LiveCapabilityDefinitions(reopened, System::currentTimeMillis);
        for (String cap : new String[]{"a", "b"})
            fails("HISTORY_EMPTY", () -> edits.mutate("undo", change(reopened, "implicit-" + cap).put("capId", cap)));
        edits.mutate("undo", change(reopened, "pick-a").put("capId", "a").put("targetRev", a1));
        check(reopened.snapshot().getJSONObject("active").length() == 1, "legacy clean can explicitly restore one item");
        check(reopened.snapshot().getLong("lastRescueSeq") == legacy.getLong("seq"), "legacy barrier survives receipt pruning");
    }

    private static void rescueBoundary() throws Exception {
        var folder = Files.createTempDirectory("history-rescue").toFile();
        var store = new LiveCapabilityStore(folder);
        var defs = new LiveCapabilityDefinitions(store, System::currentTimeMillis);
        String a1 = defs.mutate("apply", install(store, defs, def("a", "elapsed"), "a1")).getJSONObject("detail").getString("revId");
        String a2 = defs.mutate("apply", install(store, defs, def("a", "compact"), "a2")).getJSONObject("detail").getString("revId");
        String b1 = defs.mutate("apply", install(store, defs, def("b", "progress"), "b1")).getJSONObject("detail").getString("revId");
        defs.mutate("undo", change(store, "remove-b").put("capId", "b"));
        JSONObject stale = change(store, "stale").put("capId", "a").put("targetRev", a1);
        store.rescue();
        var reopened = new LiveCapabilityStore(folder);
        var edits = new LiveCapabilityDefinitions(reopened, System::currentTimeMillis);
        var history = new LiveCapabilityHistory(reopened);
        JSONObject versions = new JSONObject().put("capId", "a").put("fromRev", a1).put("toRev", a2);
        JSONObject diff = history.query("diff", versions);
        check(a1.equals(diff.getJSONObject("from").get("revId")) && a2.equals(diff.getJSONObject("to").get("revId")),
                "clean preserves comparison of earlier revisions");
        JSONObject newest = history.query("history", new JSONObject().put("capId", "a")).getJSONArray("revisions").getJSONObject(0);
        check("rescue".equals(newest.get("method")) && a2.equals(newest.get("previous")) && "absent".equals(newest.get("revId")),
                "clean is an explicit removal in the history of active declarations");
        fails("REV_CONFLICT", () -> edits.mutate("undo", stale));
        fails("UNKNOWN_REVISION", () -> history.query("diff", versions.put("toRev", b1)));
        fails("UNKNOWN_REVISION", () -> edits.mutate("undo", change(reopened, "wrong").put("capId", "a").put("targetRev", b1)));
        for (String cap : new String[]{"a", "b"}) {
            fails("HISTORY_EMPTY", () -> edits.mutate("undo", change(reopened, "implicit-" + cap).put("capId", cap)));
        }
        check(reopened.snapshot().getJSONObject("active").length() == 0, "implicit undo cannot cross clean");
        String c1 = edits.mutate("apply", install(reopened, edits, def("c", "compact"), "c1")).getJSONObject("detail").getString("revId");
        edits.mutate("undo", change(reopened, "restore-one").put("capId", "a").put("targetRev", a1));
        JSONObject active = new LiveCapabilityStore(folder).snapshot().getJSONObject("active");
        check(active.length() == 2 && a1.equals(active.getJSONObject("a").get("revId"))
                && c1.equals(active.getJSONObject("c").get("revId")), "explicit restore preserves unrelated work");
        edits.mutate("undo", change(reopened, "undo-restore").put("capId", "a"));
        check(!reopened.snapshot().getJSONObject("active").has("a"), "new changes can still be undone after rescue");
    }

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
        rescueBoundary();
        legacyRescue();
        System.out.println("CapabilityHistoryTest: targeted undo, rescue boundary, replay, restart, damaged blob and isolated export passed");
    }
}
