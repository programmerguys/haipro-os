// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant;

import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import kotlin.jvm.functions.Function1;
import org.json.JSONArray;
import org.json.JSONObject;

/** Real Assistant page projection with only the isolated transport supplied by each test. */
public final class ThreadOrderTest {
    private static final String MAIN = id(1);
    private static final String TOKEN = id(456);
    private static final String VERSION = "a".repeat(64);
    private static int checks;

    private static String id(int n) {
        return "16862f0c-c10a-4749-87ab-" + String.format(java.util.Locale.ROOT, "%012x", n);
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
        checks++;
    }

    private static JSONObject page(int n) {
        JSONArray data = new JSONArray();
        for (int i = 0; i < n; i++) {
            data.put(new JSONObject().put("id", id(i)).put("name", "private title")
                    .put("lastUserText", "private user").put("lastReplyText", "private reply")
                    .put("preview", "private preview").put("packageName", "private package")
                    .put("updatedAt", 1_600_000_111_999L).put("createdAt", "1700000100")
                    .put("unread", true).put("status", new JSONObject().put("type", "active").put("detail", "private state")));
        }
        return new JSONObject().put("data", data).put("source", "app-server").put("nextCursor", "private cursor");
    }

    private static JSONObject response(JSONArray order) {
        return new JSONObject().put("revision", VERSION).put("activation", TOKEN)
                .put("output", new JSONObject().put("order", order));
    }

    private static JSONObject reverse() { return response(new JSONArray().put(1).put(0)); }

    private static JSONObject project(JSONObject page, Function1<JSONObject, JSONObject> invoke) {
        return ThreadOrder.INSTANCE.project(page, MAIN, invoke);
    }

    private static void privacy() {
        JSONObject original = page(2);
        JSONArray data = original.getJSONArray("data");
        JSONObject sorted = project(original, facts -> {
            check(facts.length() == 1 && !facts.toString().contains("private") && !facts.toString().contains(MAIN), "content escaped");
            JSONArray items = facts.getJSONArray("items");
            check(items.length() == 2, "wrong number of facts");
            for (int i = 0; i < 2; i++) {
                JSONObject row = items.getJSONObject(i);
                check(row.keySet().equals(Set.of("id", "updatedAt", "createdAt", "main", "unread", "active")), "unexpected fields");
                check(row.get("id").equals(i) && row.getBoolean("main") == (i == 1), "identity leakage");
                check(row.getBoolean("unread") && row.getBoolean("active"), "state missing");
                check(row.getLong("createdAt") == 1_700_000_100L && row.getLong("updatedAt") == 1_600_000_111L, "mixed units");
            }
            items.getJSONObject(1).put("name", "forgery");
            return reverse();
        });
        check(sorted.getJSONArray("data").get(0) == data.get(1) && sorted.getJSONArray("data").get(1) == data.get(0), "wrong records");
        check(sorted.getJSONArray("data").getJSONObject(0).getString("name").equals("private title"), "row modified");
        check(sorted.getString("source").equals("app-server") && sorted.getString("nextCursor").equals("private cursor"), "page changed");
        check(sorted.getJSONObject("liveOrder").getString("revision").equals(VERSION)
                && sorted.getJSONObject("liveOrder").getString("activation").equals(TOKEN), "receipt mismatch");
        check(!original.has("liveOrder") && data.getJSONObject(0).getString("id").equals(id(0)), "source mutated");
    }

    private static void coldRows() {
        JSONObject page = page(2);
        page.getJSONArray("data").put(0, new JSONObject().put("id", id(0)));
        page.getJSONArray("data").getJSONObject(1).put("status", "active").put("updatedAt", JSONObject.NULL);
        JSONObject result = ThreadOrder.INSTANCE.project(page, "", facts -> {
            JSONObject row = facts.getJSONArray("items").getJSONObject(0);
            check(!row.getBoolean("main") && !row.getBoolean("unread") && !row.getBoolean("active"), "invented status");
            check(row.getLong("createdAt") == 0 && row.getLong("updatedAt") == 0, "missing timestamps");
            JSONObject other = facts.getJSONArray("items").getJSONObject(1);
            check(other.getBoolean("active") && !other.getBoolean("main") && other.getLong("updatedAt") == 0, "optional metadata");
            return reverse();
        });
        check(result.has("liveOrder") && result.getJSONArray("data").getJSONObject(1).length() == 1, "cold row changed");
    }

    private static void selection() {
        JSONObject p = page(2);
        for (String main : new String[]{null, id(7), "invalid", " "}) {
            JSONObject result = ThreadOrder.INSTANCE.project(p, main, facts -> {
                throw new AssertionError("main missing, stale or invalid: cannot risk changing startup selection");
            });
            check(result == p && !result.has("liveOrder"), "startup fallback order changed");
        }
        JSONObject cleared = ThreadOrder.INSTANCE.project(p, "", facts -> {
            JSONArray rows = facts.getJSONArray("items");
            check(!rows.getJSONObject(0).getBoolean("main") && !rows.getJSONObject(1).getBoolean("main"), "invented main");
            return reverse();
        });
        check(cleared.has("liveOrder"), "explicit empty selection cannot adopt a thread");
    }

    private static void refuse(JSONObject input) {
        check(project(input, unused -> { throw new AssertionError("must not send invalid data"); }) == input, "missing native fallback");
    }

    private static void rejection() {
        refuse(page(0));
        refuse(page(129));
        refuse(new JSONObject().put("data", "invalid"));
        for (Object invalid : new Object[]{JSONObject.NULL, new JSONObject(), new JSONObject().put("id", MAIN),
                new JSONObject().put("id", "../elsewhere"), new JSONObject().put("id", 123),
                new JSONObject().put("id", id(0)).put("status", 1),
                new JSONObject().put("id", id(0)).put("unread", "false"),
                new JSONObject().put("id", id(0)).put("createdAt", 1.2)}) {
            JSONObject p = page(2);
            p.getJSONArray("data").put(0, invalid);
            refuse(p);
        }
        JSONObject p = page(2);
        for (String invalid : new String[]{"[]", "[0]", "[0,1,2]", "[0,-1]", "[0,2]", "[1,1]", "[0,1.5]",
                "[0,4294967297]", "[0,\"1\"]", "[true,0]", "[0,null]"}) {
            check(project(p, unused -> response(new JSONArray(invalid))) == p, "invalid order accepted: " + invalid);
        }
        JSONObject extra = reverse();
        extra.getJSONObject("output").put("extra", 1);
        for (JSONObject invalid : new JSONObject[]{null, new JSONObject(), extra, reverse().put("other", 1),
                reverse().put("revision", "A".repeat(64)), reverse().put("revision", 1),
                reverse().put("activation", "forged"), reverse().put("output", JSONObject.NULL)}) {
            check(project(p, unused -> invalid) == p, "bad envelope accepted");
        }
        check(project(p, unused -> { throw new IllegalStateException(); }) == p, "transport failure lost page");
        check(!p.has("liveOrder"), "failure produced a receipt");
        JSONObject limit = page(128);
        JSONArray unchanged = new JSONArray();
        for (int i = 0; i < 128; i++) unchanged.put(i);
        check(project(limit, unused -> response(unchanged)).has("liveOrder"), "complete identity order rejected");
    }

    private static void concurrency() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        FutureTask<JSONObject> slow = new FutureTask<>(() -> project(page(2), unused -> {
            entered.countDown();
            try { if (!release.await(4, TimeUnit.SECONDS)) throw new AssertionError("request blocked"); }
            catch (InterruptedException cancelled) { throw new AssertionError(cancelled); }
            return reverse();
        }));
        new Thread(slow, "order-first").start();
        try {
            check(entered.await(3, TimeUnit.SECONDS), "first request not running");
            JSONObject other = ThreadOrder.INSTANCE.project(page(1), id(0),
                    unused -> response(new JSONArray().put(0)).put("activation", id(123)));
            check(other.getJSONObject("liveOrder").getString("activation").equals(id(123)), "new generation lost");
        } finally { release.countDown(); }
        JSONObject first = slow.get(3, TimeUnit.SECONDS);
        check(first.getJSONArray("data").length() == 2 && first.getJSONObject("liveOrder").getString("activation").equals(TOKEN),
                "in-flight page mixed with successor");
    }

    public static void main(String[] args) throws Exception {
        privacy();
        coldRows();
        selection();
        rejection();
        concurrency();
        System.out.println("ThreadOrderTest: " + checks + " checks passed");
    }
}
