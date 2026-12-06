package org.haipro.daily.core;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Everything HaiPro Daily decides about a sheet that is not drawing: how an issue's stories fall into lead, side
 * stories and briefs, the masthead's words, which issue the other slot of the same day is, the arguments the app
 * sends to the broker's {@code daily/*} and a sentence for each of its error codes. Pure Java on org.json, so it is
 * tested on the JVM (PaperTest) and against the real broker (HaiproSuiteContractTest).
 */
public final class Paper {
    public static final String MORNING = "morning", EVENING = "evening";
    public static final String LIKE = "like", MUTE = "mute";

    private Paper() {}

    // ---------------------------------------------------------------- the sheet

    /** An issue's stories by their place on the sheet, each group in ordinal order. */
    public static final class Sheet {
        public final JSONObject lead;
        public final List<JSONObject> sides, briefs;
        Sheet(JSONObject lead, List<JSONObject> sides, List<JSONObject> briefs) { this.lead = lead; this.sides = sides; this.briefs = briefs; }
        public int size() { return (lead == null ? 0 : 1) + sides.size() + briefs.size(); }
    }

    public static Sheet sheet(JSONObject edition) {
        List<JSONObject> all = new ArrayList<>();
        JSONArray items = edition == null ? null : edition.optJSONArray("items");
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            // A story without a headline or text cannot be printed; the rest still are.
            if (item != null && !item.optString("title").isEmpty() && !item.optString("id").isEmpty()) all.add(item);
        }
        all.sort((a, b) -> Integer.compare(a.optInt("ordinal"), b.optInt("ordinal")));
        JSONObject lead = null;
        List<JSONObject> sides = new ArrayList<>(), briefs = new ArrayList<>();
        for (JSONObject item : all) {
            String position = item.optString("position");
            if (position.equals("lead") && lead == null) lead = item;
            else if (position.equals("brief")) briefs.add(item);
            else sides.add(item);
        }
        return new Sheet(lead, Collections.unmodifiableList(sides), Collections.unmodifiableList(briefs));
    }

    /** One story by id in an issue, or null. */
    public static JSONObject item(JSONObject edition, String id) {
        JSONArray items = edition == null ? null : edition.optJSONArray("items");
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null && item.optString("id").equals(id)) return item;
        }
        return null;
    }

    /** Running text as paragraphs: the broker keeps a blank line between them. */
    public static List<String> paragraphs(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        for (String part : text.split("\\n\\s*\\n|\\n")) {
            String p = part.trim();
            if (!p.isEmpty()) out.add(p);
        }
        return out;
    }

    /** The original article, only when it is an http(s) address; anything else is never opened. */
    public static String safeLink(String url) {
        if (url == null) return null;
        String lower = url.trim().toLowerCase(Locale.ROOT);
        return (lower.startsWith("https://") || lower.startsWith("http://")) && url.indexOf(' ') < 0 ? url.trim() : null;
    }

    // ---------------------------------------------------------------- the masthead

    public static String pad3(int n) { return n >= 1000 ? String.valueOf(n) : String.format(Locale.ROOT, "%03d", Math.max(0, n)); }

    public static String volLabel(int vol, boolean zh) { return zh ? "第 " + pad3(vol) + " 号" : "No. " + pad3(vol); }

    public static String slotLabel(String slot, boolean zh) {
        boolean evening = EVENING.equals(slot);
        return zh ? (evening ? "夜刊" : "晨刊") : (evening ? "Evening" : "Morning");
    }

    public static String readingLabel(int minutes, boolean zh) {
        int m = Math.max(1, minutes);
        return zh ? "预计阅时 " + m + " 分钟" : m + " min read";
    }

    /** "2027年1月15日 星期五" / "Friday, January 15, 2027"; the raw text when it is not a date. */
    public static String dateLine(String isoDate, boolean zh) {
        LocalDate day;
        try { day = LocalDate.parse(isoDate); } catch (Exception notADate) { return isoDate == null ? "" : isoDate; }
        if (zh) return day.getYear() + "年" + day.getMonthValue() + "月" + day.getDayOfMonth() + "日 "
                + day.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.CHINA);
        return DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy", Locale.ENGLISH).format(day);
    }

    /** "1月15日" / "Jan 15" for the shelf. */
    public static String shortDate(String isoDate, boolean zh) {
        try {
            LocalDate day = LocalDate.parse(isoDate);
            return zh ? day.getMonthValue() + "月" + day.getDayOfMonth() + "日" : DateTimeFormatter.ofPattern("MMM d", Locale.ENGLISH).format(day);
        } catch (Exception notADate) { return isoDate == null ? "" : isoDate; }
    }

    /** The newest issue of {@code slot} on the same day as {@code edition}, from the shelf; null when there is none. */
    public static JSONObject slotSibling(JSONArray shelf, JSONObject edition, String slot) {
        if (edition == null || shelf == null) return null;
        if (slot.equals(edition.optString("slot"))) return edition;
        JSONObject best = null;
        for (int i = 0; i < shelf.length(); i++) {
            JSONObject e = shelf.optJSONObject(i);
            if (e == null || !e.optString("date").equals(edition.optString("date")) || !e.optString("slot").equals(slot)) continue;
            if (best == null || e.optInt("vol") > best.optInt("vol")) best = e;
        }
        return best;
    }

    public static boolean sealed(JSONObject edition) { return edition != null && edition.optLong("sealedAt") > 0; }

    /** The verdict a story's feedback field holds: like, mute or null. */
    public static String verdict(JSONObject item) {
        String v = item == null || item.isNull("feedback") ? "" : item.optString("feedback");
        return LIKE.equals(v) || MUTE.equals(v) ? v : null;
    }

    /** Pressing a verdict the story already has takes it back. */
    public static String nextVerdict(String current, String pressed) { return pressed.equals(current) ? null : pressed; }

    public static String weightText(double weight) { return "×" + String.format(Locale.ROOT, "%.2f", weight); }

    /** What the broker answered to a verdict, as the line under the buttons. */
    public static String verdictNote(JSONObject result, boolean zh) {
        String category = result.optString("category");
        String weight = weightText(result.optDouble("categoryWeight", 1.0));
        String action = result.isNull("feedback") ? null : result.optString("feedback");
        if (action == null) return zh ? "已取消 · 「" + category + "」" + weight : "Taken back · " + category + " " + weight;
        if (action.equals(LIKE)) return zh ? "以后多印「" + category + "」 · 本栏权重 " + weight : "More " + category + " from now on · column weight " + weight;
        return zh ? "以后少印「" + category + "」 · 本栏权重 " + weight : "Less " + category + " from now on · column weight " + weight;
    }

    /** A source's last fetch, as the line under its name. */
    public static String fetchLine(JSONObject source, long now, boolean zh) {
        long at = source.optLong("lastFetchedAt");
        String status = source.optString("lastStatus");
        if (at <= 0 || status.isEmpty()) return zh ? "尚未抓取" : "Not fetched yet";
        String ago = org.haipro.suite.core.Fmt.ago(at, now, zh);
        switch (status) {
            case "failed": {
                String error = source.optString("lastError");
                return (zh ? "抓取失败" : "Fetch failed") + (error.isEmpty() ? "" : (zh ? "：" : ": ") + error) + " · " + ago;
            }
            case "empty": return (zh ? "没有新稿" : "Nothing new") + " · " + ago;
            default: return (zh ? "抓到 " + source.optInt("lastEntryCount") + " 条" : source.optInt("lastEntryCount") + " entries") + " · " + ago;
        }
    }

    // ---------------------------------------------------------------- broker arguments

    private static JSONObject obj(Object... pairs) {
        JSONObject out = new JSONObject();
        try { for (int i = 0; i + 1 < pairs.length; i += 2) out.put((String) pairs[i], pairs[i + 1]); }
        catch (Exception impossible) { throw new IllegalStateException(impossible); }
        return out;
    }

    public static JSONObject frontArgs() { return obj("limit", 60); }

    public static JSONObject editionArgs(String id) { return obj("id", id); }

    public static JSONObject olderArgs(int beforeVol) { return obj("before", beforeVol, "limit", 30); }

    public static JSONObject sealArgs(String id) { return obj("id", id); }

    /** {@code daily/feedback/set}: {@code verdict} null takes it back. */
    public static JSONObject feedbackArgs(String itemId, String verdict) { return obj("itemId", itemId, "verdict", verdict == null ? JSONObject.NULL : verdict); }

    /**
     * {@code daily/sources/add} from the form. Blank weight means 1; a weight that is not a number is sent as text
     * so the broker answers {@code DAILY_WEIGHT_INVALID} with the code the form shows.
     */
    public static JSONObject sourceAdd(String name, String url, String category, String weight) {
        JSONObject out = obj("name", name.trim(), "url", url.trim(), "category", category.trim());
        putWeight(out, weight);
        return out;
    }

    public static JSONObject sourceEdit(String id, String name, String url, String category, String weight) {
        JSONObject out = obj("id", id, "name", name.trim(), "url", url.trim(), "category", category.trim());
        putWeight(out, weight);
        return out;
    }

    private static void putWeight(JSONObject out, String weight) {
        String w = weight == null ? "" : weight.trim().replace('×', ' ').trim();
        if (w.isEmpty()) return;
        try { out.put("weight", Double.parseDouble(w)); }
        catch (NumberFormatException notNumber) {
            try { out.put("weight", w); } catch (Exception impossible) { throw new IllegalStateException(impossible); }
        } catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }

    public static JSONObject sourceToggle(String id, boolean enabled) { return obj("id", id, "enabled", enabled); }

    public static JSONObject sourceRemove(String id) { return obj("id", id); }

    /** Sources grouped by column, in the broker's order (column, then name). */
    public static List<List<JSONObject>> byColumn(JSONArray sources) {
        List<List<JSONObject>> groups = new ArrayList<>();
        String current = null;
        for (int i = 0; sources != null && i < sources.length(); i++) {
            JSONObject s = sources.optJSONObject(i);
            if (s == null) continue;
            if (!s.optString("category").equals(current)) { groups.add(new ArrayList<>()); current = s.optString("category"); }
            groups.get(groups.size() - 1).add(s);
        }
        return groups;
    }

    /** The draft "print one now" hands the Agent: HaiPro has no press, the Agent is the press. */
    public static String pressDraft(String slot, boolean zh) {
        String label = slotLabel(slot, zh);
        if (zh) return "请按 HaiPro 日报的规则现印一期" + label + "：先读 daily/sources/list，逐个抓取启用的信源并用 daily/sources/update 回报 lastStatus；"
                + "挑出值得读的稿件，写 1 条头条（lead）、1～4 条要闻（side）、最多 12 条简讯（brief），附一段社评，每条注明来源与原文链接；"
                + "最后用 daily/editions/publish 发布（slot: " + slot + "）。我在「喜欢」「少看这类」里的偏好见 daily/feedback/list。";
        return "Print a " + label.toLowerCase(Locale.ROOT) + " issue of HaiPro Daily: read daily/sources/list, fetch each enabled source and report "
                + "lastStatus with daily/sources/update; pick what is worth reading, write 1 lead, 1-4 side stories and up to 12 briefs plus a leader, "
                + "each with its source and link; publish with daily/editions/publish (slot: " + slot + "). My likes and mutes are in daily/feedback/list.";
    }

    // ---------------------------------------------------------------- errors

    /** A sentence for a {@code daily/*} error code; null for codes the suite explains itself. */
    public static String explain(String code, boolean zh) {
        if (code == null) return null;
        switch (code) {
            case "DAILY_UNAVAILABLE": return zh ? "任务服务里的日报存储没有启用" : "HaiPro Daily storage is not enabled in the task service";
            case "HAIPRO_ACTION_INVALID": return zh ? "任务服务版本过旧，还不支持日报（daily/*）" : "The task service is too old for HaiPro Daily (daily/*)";
            case "PERMISSION_DENIED": return zh ? "还没有授权本应用读取 HaiPro 数据" : "This app has not been granted HaiPro access";
            case "DAILY_EDITION_NOT_FOUND": return zh ? "这一期已不在报架上" : "That issue is no longer on the shelf";
            case "DAILY_ITEM_NOT_FOUND": return zh ? "这条稿件已不在了" : "That story is gone";
            case "DAILY_SOURCE_NOT_FOUND": return zh ? "这个信源已不在了" : "That source is gone";
            case "DAILY_SOURCE_DUPLICATE": return zh ? "这个地址已经是一个信源了" : "That address is already a source";
            case "DAILY_SOURCES_FULL": return zh ? "信源已到上限（80 个），先去掉不看的" : "Source limit reached (80); remove one first";
            case "DAILY_URL_INVALID": return zh ? "地址要以 http:// 或 https:// 开头的公开网址" : "Use a public http:// or https:// address";
            case "DAILY_WEIGHT_INVALID": return zh ? "权重是 0.1 到 5 之间的数，1 是平常" : "Weight is a number from 0.1 to 5; 1 is normal";
            case "DAILY_CATEGORY_INVALID": return zh ? "栏目不能为空，最多 12 个字" : "Column is required, at most 12 characters";
            case "DAILY_SOURCE_NAME_INVALID": return zh ? "名称不能为空" : "Name is required";
            case "DAILY_TEXT_TOO_LONG": return zh ? "有一栏太长了（名称 40、栏目 12 个字以内）" : "A field is too long (name 40, column 12 characters)";
            case "DAILY_ACTION_INVALID": return zh ? "反馈只能是喜欢或少看这类" : "Feedback is like or less like this";
            case "DAILY_STORE_UNSUPPORTED_VERSION": return zh ? "日报存储版本不兼容" : "Unsupported HaiPro Daily storage version";
            case "STATE_STORE_FULL": return zh ? "日报存储已满" : "HaiPro Daily storage is full";
            case "UNSUPPORTED_PARAMETER": return zh ? "任务服务不认识这次请求的参数" : "The task service did not accept these arguments";
            default: return null;
        }
    }
}
