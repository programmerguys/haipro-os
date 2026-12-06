package org.haipro.daily.core;

import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** HaiPro Daily's sheet logic on the JVM: layout, masthead words, slot siblings, verdicts, arguments, error sentences. */
public final class PaperTest {
    static int checks;

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    static JSONObject story(String id, String position, int ordinal) {
        return new JSONObject().put("id", id).put("position", position).put("ordinal", ordinal).put("title", "T " + id).put("body", "b");
    }

    public static void main(String[] args) {
        sheet();
        masthead();
        siblings();
        verdicts();
        arguments();
        errors();
        System.out.println("PaperTest: " + checks + " checks passed");
    }

    static void sheet() {
        JSONObject edition = new JSONObject().put("items", new JSONArray()
                .put(story("b2", "brief", 5)).put(story("s1", "side", 1)).put(story("l", "lead", 0)).put(story("b1", "brief", 4))
                .put(story("s2", "side", 2)).put(new JSONObject().put("id", "x").put("position", "side")) // no headline: left off
                .put("not an object"));
        Paper.Sheet s = Paper.sheet(edition);
        check(s.lead != null && s.lead.getString("id").equals("l"), "lead");
        check(s.sides.size() == 2 && s.sides.get(0).getString("id").equals("s1"), "sides in ordinal order");
        check(s.briefs.size() == 2 && s.briefs.get(0).getString("id").equals("b1"), "briefs in ordinal order");
        check(s.size() == 5, "unprintable stories left off");
        check(Paper.sheet(null).size() == 0 && Paper.sheet(new JSONObject()).lead == null, "no issue, no sheet");
        check(Paper.item(edition, "s2") != null && Paper.item(edition, "nope") == null, "item by id");
        List<String> paras = Paper.paragraphs("One.\n\n  Two.  \n\n\nThree.");
        check(paras.size() == 3 && paras.get(1).equals("Two."), "paragraphs");
        check(Paper.paragraphs(null).isEmpty(), "no text");
        check("https://example.org/a".equals(Paper.safeLink("https://example.org/a")), "https link");
        check(Paper.safeLink("javascript:alert(1)") == null && Paper.safeLink("intent://x") == null && Paper.safeLink(null) == null, "only web links open");
    }

    static void masthead() {
        check(Paper.volLabel(7, true).equals("第 007 号") && Paper.volLabel(7, false).equals("No. 007") && Paper.pad3(1234).equals("1234"), "vol");
        check(Paper.slotLabel("morning", true).equals("晨刊") && Paper.slotLabel("evening", true).equals("夜刊")
                && Paper.slotLabel("evening", false).equals("Evening"), "slot");
        check(Paper.readingLabel(0, true).equals("预计阅时 1 分钟") && Paper.readingLabel(6, false).equals("6 min read"), "reading time");
        check(Paper.dateLine("2027-01-15", true).equals("2027年1月15日 星期五"), "zh date line: " + Paper.dateLine("2027-01-15", true));
        check(Paper.dateLine("2027-01-15", false).equals("Friday, January 15, 2027"), "en date line");
        check(Paper.dateLine("garbage", true).equals("garbage") && Paper.shortDate("2027-01-15", true).equals("1月15日"), "fallbacks");
    }

    static void siblings() {
        JSONArray shelf = new JSONArray()
                .put(new JSONObject().put("id", "ed3").put("vol", 3).put("date", "2027-01-15").put("slot", "evening"))
                .put(new JSONObject().put("id", "ed2").put("vol", 2).put("date", "2027-01-15").put("slot", "morning"))
                .put(new JSONObject().put("id", "ed1").put("vol", 1).put("date", "2027-01-14").put("slot", "evening"));
        JSONObject morning = shelf.getJSONObject(1);
        check(Paper.slotSibling(shelf, morning, "evening").getString("id").equals("ed3"), "evening of the same day");
        check(Paper.slotSibling(shelf, morning, "morning") == morning, "own slot is itself");
        check(Paper.slotSibling(shelf, shelf.getJSONObject(2), "morning") == null, "no morning that day");
        check(!Paper.sealed(morning) && Paper.sealed(new JSONObject().put("sealedAt", 5)), "sealed");
    }

    static void verdicts() {
        check(Paper.verdict(new JSONObject().put("feedback", JSONObject.NULL)) == null, "no verdict");
        check(Paper.LIKE.equals(Paper.verdict(new JSONObject().put("feedback", "like"))), "like");
        check(Paper.verdict(new JSONObject().put("feedback", "clip")) == null, "unknown verdict ignored");
        check(Paper.nextVerdict(null, "like").equals("like") && Paper.nextVerdict("like", "like") == null
                && Paper.nextVerdict("like", "mute").equals("mute"), "toggle");
        JSONObject liked = new JSONObject().put("feedback", "like").put("category", "AI").put("categoryWeight", 1.25);
        check(Paper.verdictNote(liked, true).equals("以后多印「AI」 · 本栏权重 ×1.25"), "like note");
        check(Paper.verdictNote(new JSONObject().put("feedback", JSONObject.NULL).put("category", "AI").put("categoryWeight", 1.0), true)
                .startsWith("已取消"), "taken back note");
        long now = 1_800_000_000_000L;
        check(Paper.fetchLine(new JSONObject(), now, true).equals("尚未抓取"), "never fetched");
        String failed = Paper.fetchLine(new JSONObject().put("lastFetchedAt", now - 3_600_000L).put("lastStatus", "failed").put("lastError", "timeout"), now, true);
        check(failed.startsWith("抓取失败：timeout · "), "failed fetch: " + failed);
        check(Paper.fetchLine(new JSONObject().put("lastFetchedAt", now).put("lastStatus", "ok").put("lastEntryCount", 12), now, false).startsWith("12 entries"), "ok fetch");
    }

    static void arguments() {
        check(Paper.feedbackArgs("it5", null).isNull("verdict") && Paper.feedbackArgs("it5", "mute").getString("verdict").equals("mute")
                && !Paper.feedbackArgs("it5", "like").has("action"), "feedback args never use the routing key");
        JSONObject add = Paper.sourceAdd(" Feed ", " https://example.org/f ", " AI ", "");
        check(add.getString("name").equals("Feed") && add.getString("url").equals("https://example.org/f") && !add.has("weight"), "blank weight left out");
        check(Paper.sourceAdd("a", "b", "c", "1.5").getDouble("weight") == 1.5, "weight number");
        check(Paper.sourceAdd("a", "b", "c", "lots").getString("weight").equals("lots"), "bad weight sent as text so the broker names it");
        JSONObject edit = Paper.sourceEdit("src1", "a", "b", "c", "×2");
        check(edit.getString("id").equals("src1") && edit.getDouble("weight") == 2.0, "edit args");
        check(Paper.sourceToggle("src1", false).getBoolean("enabled") == false && Paper.sourceRemove("src1").getString("id").equals("src1"), "toggle/remove");
        check(Paper.olderArgs(12).getInt("before") == 12 && Paper.frontArgs().getInt("limit") == 60, "paging args");
        List<List<JSONObject>> groups = Paper.byColumn(new JSONArray()
                .put(new JSONObject().put("category", "AI").put("name", "a")).put(new JSONObject().put("category", "AI").put("name", "b"))
                .put(new JSONObject().put("category", "Dev").put("name", "c")));
        check(groups.size() == 2 && groups.get(0).size() == 2, "grouped by column");
        check(Paper.pressDraft("evening", true).contains("daily/editions/publish") && Paper.pressDraft("evening", true).contains("夜刊"), "press draft");
    }

    static void errors() {
        for (String code : new String[]{"DAILY_UNAVAILABLE", "HAIPRO_ACTION_INVALID", "DAILY_URL_INVALID", "DAILY_SOURCE_DUPLICATE",
                "DAILY_SOURCES_FULL", "DAILY_WEIGHT_INVALID", "DAILY_CATEGORY_INVALID", "DAILY_EDITION_NOT_FOUND", "PERMISSION_DENIED"})
            check(Paper.explain(code, true) != null && Paper.explain(code, false) != null, "explained: " + code);
        check(Paper.explain("SOURCE_UNAVAILABLE", true) == null && Paper.explain(null, true) == null, "suite codes left to the suite");
    }
}
