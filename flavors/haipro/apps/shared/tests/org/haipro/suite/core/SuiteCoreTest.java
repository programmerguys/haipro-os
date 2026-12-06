package org.haipro.suite.core;

import org.json.JSONArray;
import org.json.JSONObject;

/** Host tests for the HaiPro Suite's pure core: the open-access envelope, the mini-app guard, text and signals. */
public final class SuiteCoreTest {
    static int checks;

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    public static void main(String[] args) throws Exception {
        envelope();
        guard();
        wrap();
        text();
        signals();
        System.out.println("SuiteCoreTest: " + checks + " checks passed");
    }

    static void envelope() {
        Envelope ok = Envelope.parse("{\"ok\":true,\"result\":{\"count\":2}}");
        check(ok.ok && ok.result.optInt("count") == 2 && ok.resultUri.isEmpty(), "inline result");
        check(Envelope.parse("{\"ok\":true}").result.length() == 0, "missing result is an empty object");
        Envelope denied = Envelope.parse("{\"ok\":false,\"code\":\"PERMISSION_DENIED\",\"message\":\"PERMISSION_DENIED\"}");
        check(!denied.ok && denied.needsGrant(), "PERMISSION_DENIED asks for the grant");
        check(!Envelope.parse("{\"ok\":false,\"code\":\"ASSET_CARD_STALE\"}").needsGrant(), "other codes do not");
        check(Envelope.parse("{\"ok\":false,\"code\":\"java.lang.NullPointerException: x\"}").code.equals("SOURCE_UNAVAILABLE"), "free text is masked");
        check(Envelope.parse("{\"ok\":false,\"error\":\"UNKNOWN_METHOD\"}").code.equals("UNKNOWN_METHOD"), "error field shape");
        check(Envelope.parse("not json").code.equals("SOURCE_UNAVAILABLE"), "malformed");
        check(Envelope.parse(null).code.equals("SOURCE_UNAVAILABLE"), "null");
        String uri = "content://org.agentos.assistant.open-access/result/0b0f6a6e-3c43-4d7e-9a43-4b9c3f1c2d11";
        Envelope big = Envelope.parse("{\"ok\":true,\"resultUri\":\"" + uri + "\"}");
        check(big.ok && big.resultUri.equals(uri) && big.result == null, "large result URI");
        check(!Envelope.parse("{\"ok\":true,\"resultUri\":\"content://evil.example/result/0b0f6a6e\"}").ok, "foreign authority refused");
        check(!Envelope.isResultUri("content://org.agentos.assistant.open-access/result/../../x"), "path tricks refused");
        check(!Envelope.isResultUri("content://org.agentos.assistant.open-access/other/0b0f6a6e"), "only /result/");
    }

    static void guard() throws Exception {
        MiniAppGuard.Call get = MiniAppGuard.request("focus-timer", "{\"id\":1,\"method\":\"get\",\"key\":\"settings\"}");
        check(get.method.equals("miniapps/storage/get"), "get method");
        check(get.args.getString("slug").equals("focus-timer") && get.args.getString("key").equals("settings") && get.args.length() == 2, "get args bound to slug");
        MiniAppGuard.Call set = MiniAppGuard.request("focus-timer", "{\"id\":2,\"method\":\"set\",\"key\":\"a.b:c-d_e\",\"value\":\"{\\\"n\\\":1}\"}");
        check(set.method.equals("miniapps/storage/set") && set.args.getString("value").equals("{\"n\":1}"), "set");
        check(MiniAppGuard.request("focus-timer", "{\"id\":3,\"method\":\"list\"}").args.length() == 1, "list without prefix");
        check(MiniAppGuard.request("focus-timer", "{\"id\":3,\"method\":\"list\",\"prefix\":\"\"}").args.getString("prefix").isEmpty(), "empty prefix");
        refused("focus-timer", "{\"id\":4,\"method\":\"get\",\"key\":\"k\",\"slug\":\"other-app\"}", "UNSUPPORTED_PARAMETER");
        refused("focus-timer", "{\"id\":4,\"method\":\"get\",\"key\":\"k\",\"action\":\"assets/soul/get\"}", "UNSUPPORTED_PARAMETER");
        refused("focus-timer", "{\"id\":4,\"method\":\"publish\"}", "BRIDGE_METHOD_UNSUPPORTED");
        refused("focus-timer", "{\"id\":4,\"method\":7}", "BRIDGE_METHOD_UNSUPPORTED");
        refused("focus-timer", "{\"method\":\"get\",\"key\":\"k\"}", "BRIDGE_REQUEST_INVALID");
        refused("focus-timer", "{\"id\":1.5,\"method\":\"get\",\"key\":\"k\"}", "BRIDGE_REQUEST_INVALID");
        refused("focus-timer", "{\"id\":4,\"method\":\"get\",\"key\":\"has space\"}", "MINIAPP_STORAGE_KEY_INVALID");
        refused("focus-timer", "{\"id\":4,\"method\":\"set\",\"key\":\"k\",\"value\":5}", "MINIAPP_STORAGE_VALUE_INVALID");
        refused("focus-timer", "{\"id\":4,\"method\":\"list\",\"prefix\":\"a/b\"}", "MINIAPP_STORAGE_KEY_INVALID");
        refused("Bad--slug", "{\"id\":4,\"method\":\"list\"}", "MINIAPP_SLUG_INVALID");
        refused("focus-timer", "{\"id\":4,\"method\":\"set\",\"key\":\"k\",\"value\":\"" + "x".repeat(MiniAppGuard.MAX_REQUEST) + "\"}", "MINIAPP_STORAGE_VALUE_TOO_LARGE");
        refused("focus-timer", "nope", "BRIDGE_REQUEST_INVALID");
        check(MiniAppGuard.isSlug("ab") && !MiniAppGuard.isSlug("a") && !MiniAppGuard.isSlug("ab-") && !MiniAppGuard.isSlug("a--b") && !MiniAppGuard.isSlug("1ab"), "slug rule");
        check(MiniAppGuard.id("{\"id\":9}") == 9 && MiniAppGuard.id("{\"id\":0}") == 0 && MiniAppGuard.id("x") == 0, "id");
        JSONObject reply = new JSONObject(MiniAppGuard.reply(5, Envelope.parse("{\"ok\":true,\"result\":{\"found\":true,\"value\":\"1\"}}")));
        check(reply.getLong("id") == 5 && reply.getBoolean("ok") && reply.getJSONObject("result").getBoolean("found"), "reply ok");
        JSONObject bad = new JSONObject(MiniAppGuard.reply(6, Envelope.parse("{\"ok\":false,\"code\":\"MINIAPP_STORAGE_FULL\"}")));
        check(!bad.getBoolean("ok") && bad.getString("code").equals("MINIAPP_STORAGE_FULL"), "reply failure keeps code");
        check(new JSONObject(MiniAppGuard.failure(7, "lower case")).getString("code").equals("SOURCE_UNAVAILABLE"), "failure masks free text");
    }

    static void refused(String slug, String message, String code) {
        try { MiniAppGuard.request(slug, message); throw new AssertionError("expected " + code + " for " + message); }
        catch (MiniAppGuard.Refused refused) { check(refused.code.equals(code), "expected " + code + " got " + refused.code); }
    }

    static void wrap() {
        String tag = "<script>" + MiniAppGuard.SHIM + "</script>";
        check(MiniAppGuard.wrap("<!doctype html><html><head><title>x</title></head></html>").startsWith("<!doctype html><html><head>" + tag + "<title>"), "after <head>, doctype kept");
        check(MiniAppGuard.wrap("<HTML lang=\"en\"><body>x</body></HTML>").startsWith("<HTML lang=\"en\"><head>" + tag + "</head><body>"), "after <html>");
        check(MiniAppGuard.wrap("<p>x</p>").equals(tag + "<p>x</p>"), "fragment");
        check(MiniAppGuard.wrap("<head data-x=\"1\">").contains("<head data-x=\"1\">" + tag), "head with attributes");
        check(!MiniAppGuard.wrap("<header>").startsWith("<header>" + tag), "<header> is not <head>");
        check(MiniAppGuard.SHIM.contains("delete window.__haiproNative") && MiniAppGuard.SHIM.contains("'BRIDGE_TIMEOUT'"), "shim removes the handle and times out");
    }

    static void text() {
        long now = 1_800_000_000_000L;
        check(Fmt.ago(0, now, true).equals("—"), "never");
        check(Fmt.ago(now - 10_000, now, true).equals("刚刚") && Fmt.ago(now - 10_000, now, false).equals("just now"), "just now");
        check(Fmt.ago(now - 5 * 60_000, now, true).equals("5 分钟前"), "minutes");
        check(Fmt.ago(now - 3 * 3_600_000L, now, false).equals("3 h ago"), "hours");
        check(Fmt.ago(now - 2 * 86_400_000L, now, true).equals("2 天前"), "days");
        check(Fmt.ago(now + 60_000, now, true).equals("刚刚"), "future reads as now");
        check(Fmt.duration(185_000).equals("3m 5s") && Fmt.duration(3_720_000).equals("1h 02m") && Fmt.duration(12_400).equals("12s"), "duration");
        check(Fmt.clip("  hello  ", 10).equals("hello") && Fmt.clip("abcdef", 4).equals("abc…"), "clip");
        check(Fmt.clip("😀😀😀😀", 3).equals("😀😀…"), "clip by code point");
        check(Fmt.tags("Mentor, keep-in-touch ,,KEEP-IN-TOUCH、家人").equals(java.util.List.of("mentor", "keep-in-touch", "家人")), "tags");
        check(Fmt.shortSha("e628a9ee0123").equals("e628a9ee") && Fmt.shortSha("").equals("—"), "sha");
        check(Fmt.bytes(512).equals("512 B") && Fmt.bytes(7 * 1024).equals("7.0 KB"), "bytes");
        check(Fmt.monogram(" focus").equals("F") && Fmt.monogram("番茄钟").equals("番") && Fmt.monogram("").equals("·"), "monogram");
    }

    static void signals() throws Exception {
        long now = 1_800_000_000_000L;
        JSONObject fresh = new JSONObject().put("pollSeconds", 60).put("lastPoll", new JSONObject().put("at", now - 30_000).put("ok", true));
        check(Signals.node(fresh, now) == Signals.NodeState.ONLINE, "fresh poll online");
        check(Signals.node(new JSONObject().put("pollSeconds", 60).put("lastPoll", new JSONObject().put("at", now - 600_000).put("ok", true)), now) == Signals.NodeState.STALE, "old poll stale");
        check(Signals.node(new JSONObject().put("lastPoll", new JSONObject().put("at", now - 5_000).put("ok", false).put("error", "offline")), now) == Signals.NodeState.UNREACHABLE, "failed poll");
        check(Signals.node(new JSONObject().put("lastHeardAt", now - 60_000), now) == Signals.NodeState.ONLINE, "heartbeat without poll");
        check(Signals.node(new JSONObject(), now) == Signals.NodeState.UNKNOWN, "never seen");
        check(Signals.node(new JSONObject().put("pollSeconds", 300).put("lastPoll", new JSONObject().put("at", now - 800_000).put("ok", true)), now) == Signals.NodeState.ONLINE, "window follows pollSeconds");
        check(Signals.lastSeen(new JSONObject().put("lastHeardAt", 5).put("lastPoll", new JSONObject().put("at", 9).put("ok", true))) == 9, "lastSeen");

        JSONArray items = new JSONArray()
                .put(new JSONObject().put("id", "wi_1").put("status", "blocked").put("title", "B"))
                .put(new JSONObject().put("id", "wi_2").put("status", "active").put("title", "A").put("delegateRef", "remote:mac-mini/rt_1"))
                .put(new JSONObject().put("id", "wi_3").put("status", "waiting_user").put("title", "W"));
        check(Signals.lead(items).getString("id").equals("wi_2"), "lead is the first active item");
        check(Signals.lead(new JSONArray().put(new JSONObject().put("id", "x").put("status", "blocked"))).getString("id").equals("x"), "else the first open one");
        check(Signals.lead(new JSONArray()) == null && Signals.lead(null) == null, "no lead");
        check(Signals.delegated(items).size() == 1, "delegated");
        check(Signals.needsOwner(items).size() == 2, "needs owner");
        JSONArray facts = new JSONArray().put(new JSONObject().put("domain", "car")).put(new JSONObject().put("domain", "car")).put(new JSONObject().put("domain", "home"));
        check(Signals.domains(facts).equals(java.util.List.of("car", "home")), "domains");

        JSONObject fact = Signals.factUpsert(" car ", "plate", " A-1 ", "owner");
        check(fact.getString("domain").equals("car") && fact.getString("value").equals("A-1") && fact.getString("source").equals("owner"), "fact args");
        check(!Signals.factUpsert("car", "plate", "x", " ").has("source"), "blank source omitted");
        factRefused("Car", "plate", "x", "ASSET_FACT_DOMAIN_INVALID");
        factRefused("car", "Plate", "x", "ASSET_FACT_KEY_INVALID");
        factRefused("car", "plate", "  ", "ASSET_FACT_VALUE_INVALID");

        JSONObject create = Signals.cardUpsert(null, 0, " Lin ", "mentor", "Keep-in-touch, ai", "notes", "");
        check(create.getString("name").equals("Lin") && !create.has("id") && !create.has("expectedUpdatedAt") && !create.has("interaction"), "new card");
        check(create.getJSONArray("tags").length() == 2 && create.getJSONArray("tags").getString(0).equals("keep-in-touch"), "card tags");
        JSONObject edit = Signals.cardUpsert("card_3", 42, "Lin", "", "", "", "Coffee chat");
        check(edit.getString("id").equals("card_3") && edit.getLong("expectedUpdatedAt") == 42, "edit carries expectedUpdatedAt");
        check(edit.getJSONObject("interaction").getString("summary").equals("Coffee chat"), "interaction appended");
        try { Signals.cardUpsert(null, 0, " ", "", "", "", ""); throw new AssertionError("name required"); }
        catch (IllegalArgumentException expected) { check(expected.getMessage().equals("ASSET_CARD_NAME_REQUIRED"), "name required"); }
    }

    static void factRefused(String d, String k, String v, String code) {
        try { Signals.factUpsert(d, k, v, null); throw new AssertionError("expected " + code); }
        catch (IllegalArgumentException refused) { check(refused.getMessage().equals(code), "expected " + code + " got " + refused.getMessage()); }
    }
}
