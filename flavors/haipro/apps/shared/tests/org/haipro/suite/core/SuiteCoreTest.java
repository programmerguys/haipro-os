package org.haipro.suite.core;

import org.json.JSONArray;
import org.json.JSONObject;

/** Host tests for the HaiPro Suite's pure core: the open-access envelope, text and signals. */
public final class SuiteCoreTest {
    static int checks;

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    public static void main(String[] args) throws Exception {
        envelope();
        text();
        signals();
        people();
        System.out.println("SuiteCoreTest: " + checks + " checks passed");
    }

    static void envelope() {
        Envelope ok = Envelope.parse("{\"ok\":true,\"result\":{\"count\":2}}");
        check(ok.ok && ok.result.optInt("count") == 2 && ok.resultUri.isEmpty(), "inline result");
        check(Envelope.parse("{\"ok\":true}").result.length() == 0, "missing result is an empty object");
        Envelope denied = Envelope.parse("{\"ok\":false,\"code\":\"PERMISSION_DENIED\",\"message\":\"PERMISSION_DENIED\"}");
        check(!denied.ok && denied.needsGrant(), "PERMISSION_DENIED asks for the grant");
        check(!Envelope.parse("{\"ok\":false,\"code\":\"ASSET_CARD_STALE\"}").needsGrant(), "other codes do not");
        check(denied.reason.isEmpty() && !denied.blocked(), "an older Assistant sends no reason");
        Envelope blocked = Envelope.parse("{\"ok\":false,\"code\":\"PERMISSION_DENIED\",\"scope\":\"taku.root\",\"reason\":\"BLOCKED\"}");
        check(blocked.needsGrant() && blocked.blocked() && blocked.reason.equals("BLOCKED"), "Block mode is told apart");
        Envelope unset = Envelope.parse("{\"ok\":false,\"code\":\"PERMISSION_DENIED\",\"reason\":\"NOT_GRANTED\"}");
        check(unset.needsGrant() && !unset.blocked() && unset.reason.equals("NOT_GRANTED"), "not granted yet");
        check(Envelope.parse("{\"ok\":false,\"code\":\"PERMISSION_DENIED\",\"reason\":\"<script>\"}").reason.isEmpty(), "a malformed reason is dropped");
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

    }

    static void factRefused(String d, String k, String v, String code) {
        try { Signals.factUpsert(d, k, v, null); throw new AssertionError("expected " + code); }
        catch (IllegalArgumentException refused) { check(refused.getMessage().equals(code), "expected " + code + " got " + refused.getMessage()); }
    }

    static void people() throws Exception {
        JSONObject zhang = new JSONObject().put("id", "card_1").put("name", "张敏").put("organization", "Robotics Lab").put("role", "Research lead")
                .put("relation", "导师").put("tags", new JSONArray().put("keep-in-touch").put("ai"))
                .put("notes", "\n  Met at the robotics meetup.\nLikes green tea.").put("channels", new JSONArray().put(new JSONObject().put("type", "wechat").put("value", "zm_ai")))
                .put("lastInteraction", new JSONObject().put("summary", "Sent the paper"));
        JSONObject li = new JSONObject().put("id", "li").put("name", "lina").put("relation", "朋友").put("tags", new JSONArray().put("ai"));
        JSONObject wu = new JSONObject().put("id", "wu").put("name", "Wu").put("relation", "导师");
        JSONObject loose = new JSONObject().put("id", "x").put("name", "Loose");
        JSONArray cards = new JSONArray().put(zhang).put(li).put(wu).put(loose);
        check(People.matches(zhang, "robotics") && People.matches(zhang, "RESEARCH lead") && People.matches(zhang, "zm_ai") && People.matches(zhang, "paper"), "search covers firm, role, channels, last contact");
        check(People.matches(zhang, "导师 tea") && !People.matches(zhang, "导师 coffee") && People.matches(zhang, "  "), "every term must match; blank matches");
        check(People.filter(cards, "", "导师", "").size() == 2 && People.filter(cards, "", "", "ai").size() == 2 && People.filter(cards, "lab", "导师", "ai").size() == 1, "relation, tag and query combine");
        java.util.List<java.util.Map.Entry<String, Integer>> relations = People.relations(cards);
        check(relations.size() == 2 && relations.get(0).getKey().equals("导师") && relations.get(0).getValue() == 2, "relations by count, blanks skipped");
        check(People.topTags(cards, 1).size() == 1 && People.topTags(cards, 1).get(0).getKey().equals("ai"), "top tags");
        java.util.LinkedHashMap<String, java.util.List<JSONObject>> shelves = People.shelves(People.filter(cards, "", "", ""), "未分类");
        check(new java.util.ArrayList<>(shelves.keySet()).equals(java.util.List.of("导师", "朋友", "未分类")) && shelves.get("导师").get(0) == zhang, "shelves: fullest first, unfiled last, order kept");
        check(People.initial("张敏").equals("张") && People.initial(" lina").equals("L") && People.initial("").equals("·") && People.initial("😀x").equals("😀"), "badge initial");
        check(People.printedLine(zhang).equals("Research lead · Robotics Lab") && People.printedLine(li).isEmpty()
                && People.printedLine(new JSONObject().put("organization", "Acme")).equals("Acme"), "printed line");
        check(People.background(zhang, 12).equals("Met at the …") && People.background(li, 10).isEmpty(), "first non-blank line of notes");
        check(People.channelName("wechat", true).equals("微信") && People.channelName("fax", false).equals("fax"), "channel names");
        check(People.domainName("living", true).equals("居住") && People.domainName("finance", false).equals("Finance") && People.domainName("garden", true).equals("garden"), "domain names");
        JSONArray channels = People.channels(java.util.List.of(new People.Channel("wechat", " zm ", ""), new People.Channel("phone", "  ", ""), new People.Channel("email", "a", "work")));
        check(channels.length() == 2 && channels.getJSONObject(0).getString("value").equals("zm") && !channels.getJSONObject(0).has("label")
                && channels.getJSONObject(1).getString("label").equals("work"), "blank channels dropped, labels optional");
        try { People.channels(java.util.List.of(new People.Channel("Bad Type", "x", ""))); check(false, "bad type"); }
        catch (IllegalArgumentException expected) { check(expected.getMessage().equals("ASSET_CARD_CHANNELS_INVALID"), "bad channel type code"); }
        JSONObject create = People.cardArgs(null, 0, " New ", "Acme", "CTO", "朋友", "a, B", "note", null);
        check(!create.has("id") && !create.has("channels") && create.getString("name").equals("New") && create.getJSONArray("tags").getString(1).equals("b"), "create body");
        JSONObject edit = People.cardArgs("card_1", 42, "Z", "", "", "", "", "", channels);
        check(edit.getLong("expectedUpdatedAt") == 42 && edit.getJSONArray("channels").length() == 2 && edit.getString("organization").isEmpty(), "edit body carries the version and channels");
        try { People.cardArgs(null, 0, " ", "", "", "", "", "", null); check(false, "blank name"); }
        catch (IllegalArgumentException expected) { check(expected.getMessage().equals("ASSET_CARD_NAME_REQUIRED"), "name required"); }
        JSONObject log = People.logArgs("card_1", " Coffee ", "meet", 0);
        check(log.length() == 2 && log.getJSONObject("interaction").getString("summary").equals("Coffee") && !log.getJSONObject("interaction").has("at") && !log.has("expectedUpdatedAt"), "log body appends only");
        try { People.logArgs("card_1", "", "", 0); check(false, "blank log"); }
        catch (IllegalArgumentException expected) { check(expected.getMessage().equals("ASSET_CARD_INTERACTION_INVALID"), "log needs a summary"); }
        JSONObject node = People.nodeArgs("n1", 7, " T ", "s", "b", "x", "current");
        check(node.getString("title").equals("T") && node.getLong("expectedUpdatedAt") == 7 && node.getString("temporalState").equals("current"), "node body");
    }
}
