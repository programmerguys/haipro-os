// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;
import static org.agentos.lab.LiveCapabilityTest.*;
import static org.agentos.lab.CapabilityRegistryTest.*;
import static org.agentos.lab.LiveCapabilityStore.*;

public final class CapabilityRecoveryTest {
    private static File folder() throws Exception {
        return Files.createTempDirectory("capability-recovery").toFile();
    }

    private static String add(LiveCapabilityStore store, String cap, String show, String requestId) throws Exception {
        var defs = new LiveCapabilityDefinitions(store, System::currentTimeMillis);
        var result = defs.mutate("apply", install(store, defs, def(cap, show), requestId));
        return result.getJSONObject("detail").getString("revId");
    }

    private static void bindings() throws Exception {
        File dir = folder();
        var store = new LiveCapabilityStore(dir);
        String rev = add(store, "a", "elapsed", "req-a");
        JSONObject before = store.snapshot();
        AtomicInteger called = new AtomicInteger();
        check(!store.updateBindings(next -> {
            next.getJSONObject("bindings").put("bad", new JSONObject());
            return null;
        }), "null callback result does not publish");
        check(store.snapshot().getJSONObject("bindings").length() == 0, "mutating a discarded snapshot has no effect");
        JSONObject row = new JSONObject().put("revId", rev).put("phase", "waiting");
        check(store.updateBindings(next -> {
            called.incrementAndGet();
            next.getJSONObject("active").remove("a");
            next.put("seq", 999).put("rootRev", "forged");
            next.getJSONObject("bindings").put("group", row);
            return new JSONObject();
        }), "successful binding update");
        row.put("phase", "forged");
        JSONObject after = new LiveCapabilityStore(dir).snapshot();
        check(called.get() == 1 && "waiting".equals(after.getJSONObject("bindings").getJSONObject("group").getString("phase")), "private copy");
        for (String key : new String[]{"active", "seq", "rootRev", "receipts", "history"}) {
            check(EvolveObjects.canonical(before.get(key)).equals(EvolveObjects.canonical(after.get(key))), "only bindings change: " + key);
        }
        fails("EVIDENCE_TOO_LARGE", () -> store.updateBindings(next -> {
            next.getJSONObject("bindings").put("giant", new JSONObject().put("evidence", new JSONArray().put("字".repeat(3000))));
            return new JSONObject();
        }));
        fails("GROUP_TOO_LARGE", () -> store.updateBindings(next -> {
            next.getJSONObject("bindings").put("giant", new JSONObject().put("summary", "中".repeat(6000)));
            return new JSONObject();
        }));
        fails("GROUP_CAPACITY", () -> store.updateBindings(next -> {
            for (int i = 0; i < 16; i++) next.getJSONObject("bindings").put("group-" + i, new JSONObject());
            return new JSONObject();
        }));
        fails("STORE_FULL", () -> store.commit("apply", change(store, "giant"), next -> {
            next.put("tooMuch", "x".repeat(2 * 1024 * 1024));
            return new JSONObject();
        }));
        check(EvolveObjects.canonical(after).equals(EvolveObjects.canonical(store.snapshot())), "failed update did not publish");
    }

    private static void fallbackAndRescue() throws Exception {
        File dir = folder();
        var store = new LiveCapabilityStore(dir);
        String first = add(store, "a", "elapsed", "req-a");
        store.updateBindings(next -> {
            next.getJSONObject("bindings").put("wait", new JSONObject().put("phase", "waiting").put("revId", first));
            return new JSONObject();
        });
        JSONObject old = store.snapshot();
        String second = add(store, "a", "compact", "req-b");
        Files.writeString(store.blobs.path(second).toPath(), "broken");
        var recovered = new LiveCapabilityStore(dir);
        JSONObject back = recovered.snapshot();
        check(back.optBoolean("readOnly") && "STORE_DAMAGED".equals(back.opt("recoveryReason")), "bad active blob recovered");
        check(old.get("rootRev").equals(back.get("rootRev")), "prior valid root");
        check(first.equals(back.getJSONObject("active").getJSONObject("a").get("revId")), "prior active definition");
        check(back.getJSONObject("bindings").length() == 0, "never reanimate old bindings");
        fails("STORE_READ_ONLY", () -> recovered.updateBindings(next -> { throw new AssertionError("read only"); }));
        fails("STORE_READ_ONLY", () -> recovered.commit("apply", change(recovered, "req-c"), next -> {
            throw new AssertionError("read only");
        }));
        recovered.rescue();
        JSONObject clean = new LiveCapabilityStore(dir).snapshot();
        check(!clean.optBoolean("readOnly") && clean.getJSONObject("active").length() == 0, "explicit rescue succeeds");
        check(clean.getJSONObject("bindings").length() == 0 && !clean.get("rootRev").equals(old.get("rootRev")), "no stale root resurrection");
        Files.writeString(new File(dir, "current.json").toPath(), "broken after clean");
        JSONObject fallback = recovered.snapshot();
        check(fallback.optBoolean("readOnly") && fallback.getJSONObject("active").length() == 0
                && fallback.getJSONObject("bindings").length() == 0, "fallback after clean remains clean");
        Files.writeString(new File(dir, "previous.json").toPath(), "also broken");
        var bothBad = new LiveCapabilityStore(dir);
        fails("STORE_DAMAGED", bothBad::snapshot);
        bothBad.rescue();
        check(new LiveCapabilityStore(dir).snapshot().getJSONObject("active").length() == 0, "both damaged roots recovered");
        add(bothBad, "a", "progress", "req-new");
        Files.createFile(new File(dir, "clean.pending").toPath());
        var interrupted = new LiveCapabilityStore(dir);
        check("CLEAN_PENDING".equals(interrupted.snapshot().get("recoveryReason"))
                && interrupted.snapshot().getJSONObject("active").length() == 0, "persistent clean barrier");
        interrupted.rescue();
        check(new LiveCapabilityStore(dir).snapshot().getJSONObject("active").length() == 0, "can finish interrupted rescue");
    }

    private static void collectionAndLinks() throws Exception {
        File dir = folder();
        var store = new LiveCapabilityStore(dir);
        String first = add(store, "a", "elapsed", "a1");
        String second = add(store, "a", "compact", "a2");
        String orphan = store.blobs.putJson(new JSONObject().put("never", true));
        add(store, "a", "progress", "a3");
        check(!store.blobs.path(orphan).exists(), "unreferenced object collected");
        check(store.blobs.path(first).isFile() && store.blobs.path(second).isFile(), "history pins older objects");
        var defs = new LiveCapabilityDefinitions(store, System::currentTimeMillis);
        defs.mutate("undo", change(store, "undo").put("capId", "a").put("targetRev", first));
        check(first.equals(store.snapshot().getJSONObject("active").getJSONObject("a").get("revId")), "older revision still works");
        // Exercise retention compaction without 512 full filesystem transactions.
        store.commit("compact", change(store, "truncate"), next -> next.put("history", new JSONArray()).put("active", new JSONObject()).getJSONObject("active"));
        check(store.blobs.path(second).isFile(), "previous root pins the prior history");
        store.commit("compact", change(store, "collect"), next -> new JSONObject());
        check(!store.blobs.path(first).exists() && !store.blobs.path(second).exists(), "old objects dropped only after both roots release them");

        File other = folder();
        File link = new File(dir, "alias");
        Files.createSymbolicLink(link.toPath(), other.toPath());
        fails("STORE_UNAVAILABLE", () -> new LiveCapabilityStore(link).snapshot());
        File target = new File(other, "target");
        Files.writeString(target.toPath(), "untouched");
        File head = new File(dir, "current.json");
        Files.delete(head.toPath());
        Files.createSymbolicLink(head.toPath(), target.toPath());
        check(store.snapshot().getBoolean("readOnly"), "head symlink cannot serve a foreign document");
        store.rescue();
        check("untouched".equals(Files.readString(target.toPath())), "rescue did not follow head link");
        File test = folder();
        Files.createSymbolicLink(new File(test, "objects").toPath(), other.toPath());
        try { add(new LiveCapabilityStore(test), "a", "elapsed", "a"); throw new AssertionError("symlink write"); }
        catch (IOException blocked) { check(other.listFiles().length == 1, "no write through objects link"); }
    }

    private static void rotationAndArchive() throws Exception {
        File dir = folder();
        var store = new LiveCapabilityStore(dir);
        String rev = add(store, "only-in-archive", "elapsed", "install");
        JSONObject original = store.snapshot();
        JSONObject archived = new JSONObject().put("groupId","retired").put("revId",rev)
                .put("summary", "收件 / 🧾 / \n / \"quoted\"").put("detached",true)
                .put("members",new JSONArray().put(new JSONObject().put("title","甲")));
        store.commit("archive", change(store,"archive"), draft -> {
            draft.put("active",new JSONObject()).put("history",new JSONArray());
            draft.put("retiredGroups",new JSONArray().put(archived));
            return new JSONObject();
        });
        String expected = EvolveObjects.canonical(archived);
        // The prior file must be a full independent generation after each successful head swap.
        var prior = new JSONObject(Files.readString(new File(dir,"previous.json").toPath()));
        check(EvolveObjects.canonical(prior).equals(EvolveObjects.canonical(original)), "previous root is exactly the old head");
        archived.getJSONArray("members").getJSONObject(0).put("title","untrusted late mutation");
        var snapshot = store.snapshot().getJSONArray("retiredGroups").getJSONObject(0);
        check(EvolveObjects.canonical(snapshot).equals(expected), "nested callback references cannot affect state");
        snapshot.put("summary","mutated snapshot");
        check(EvolveObjects.canonical(store.snapshot().getJSONArray("retiredGroups").getJSONObject(0)).equals(expected),
                "nested read references cannot affect state");
        for (int n = 0; n < 3; n++) store.commit("advance", change(store, "move" + n), draft -> new JSONObject());
        check(store.blobs.path(rev).isFile(), "retired group still references old revision after both roots changed");
        var reopened = new LiveCapabilityStore(dir);
        check(EvolveObjects.canonical(reopened.snapshot().getJSONArray("retiredGroups").getJSONObject(0)).equals(expected),
                "Unicode content survived a cold canonical checksum read");
        reopened.commit("advance", change(reopened,"sweep"), draft -> new JSONObject());
        check(store.blobs.path(rev).isFile(), "retired group protected on cold sweep");
        reopened.commit("forget", change(reopened,"drop"), draft -> {
            draft.remove("retiredGroups");
            return new JSONObject();
        });
        check(store.blobs.path(rev).isFile(), "previous root protects dropped archive");
        reopened.commit("advance", change(reopened,"rotate"), draft -> new JSONObject());
        check(!store.blobs.path(rev).exists(), "collected after the last archive reference expired");
    }

    public static void main(String[] args) throws Exception {
        bindings();
        fallbackAndRescue();
        collectionAndLinks();
        rotationAndArchive();
        System.out.println("CapabilityRecoveryTest: binding-only transactions, quotas, prior root, rescue, GC and symlinks passed");
    }
}
