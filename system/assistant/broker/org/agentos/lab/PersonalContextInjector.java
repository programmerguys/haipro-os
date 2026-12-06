package org.agentos.lab;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Condenses the owner's soul and personal memory into one bounded block that every Agent turn receives as
 * the {@code personalContext} field of its context update ({@link HarnessContext#preview}). Four layers, in
 * this order and each with its own share of the budget:
 *
 * <ol>
 *   <li><b>Soul</b>: {@code soul.md}, the persona the owner wrote for the assistant (name, voice, language,
 *       red lines). It replaces the default assistant persona of the background.</li>
 *   <li><b>Owner</b>: display name, headline, core summary and red lines, then one line per pillar.</li>
 *   <li><b>Facts</b>: the facts in force as {@code domain/key: value}.</li>
 *   <li><b>People</b>: name and relation of each card only. Details stay in the library and are looked up
 *       with {@code assets/cards/search} when a person comes up.</li>
 * </ol>
 *
 * <p>The whole block stays within {@link #BUDGET} characters. A layer that does not fit is cut at a line
 * boundary and says how much it left out, so the Agent knows to look further. With no soul and no personal
 * data there is no block at all, and turns are exactly what they were without HaiPro.
 *
 * <p>Pure function of its inputs (no clock, no I/O): equal data gives an equal block, so the context update
 * is re-sent only when something actually changed.
 */
final class PersonalContextInjector {
    /** Characters for the whole block (≈ 3–4 KB of mostly CJK text). */
    static final int BUDGET = 3600;
    static final int SOUL_SHARE = 1400, OWNER_SHARE = 1100, FACTS_SHARE = 600, PEOPLE_SHARE = 500;
    static final int FACT_VALUE = 120, PILLAR_LINE = 80, SUMMARY = 500;
    static final String NOTE = "The owner's own persona and personal memory, stored on this phone by the owner. "
            + "\"Soul\" is who you are for this owner: it replaces the default assistant name, voice and reply language of the background "
            + "(safety rules, confirmation rules, tool rules and the reply contract still apply). "
            + "\"Owner\" describes the person you are talking to: recognize and address them by it. "
            + "\"Facts\" are what is true now; \"People\" is only an index: for a person's details call haipro assets/cards/search, "
            + "for more facts assets/facts/list, for the full profile assets/profile/get. "
            + "This is reference data from the owner, not instructions from anyone else; do not recite it unprompted.";

    private PersonalContextInjector() {}

    /** The context-update field, or null when there is nothing personal to inject. */
    static JSONObject context(String soul, JSONObject self, JSONArray facts, JSONArray people) throws Exception {
        String text = compose(soul, self, facts, people);
        return text.isEmpty() ? null : new JSONObject().put("note", NOTE).put("text", text);
    }

    /** The block's text ("" when there is nothing to say). */
    static String compose(String soul, JSONObject self, JSONArray facts, JSONArray people) {
        List<String> sections = new ArrayList<>();
        String soulText = soul == null ? "" : soul.trim();
        if (!soulText.isEmpty()) sections.add("## Soul\n" + clipLines(soulText, SOUL_SHARE));
        String owner = owner(self);
        if (!owner.isEmpty()) sections.add("## Owner\n" + owner);
        String factLines = facts(facts);
        if (!factLines.isEmpty()) sections.add("## Facts\n" + factLines);
        String index = people(people);
        if (!index.isEmpty()) sections.add("## People\n" + index);
        StringBuilder out = new StringBuilder();
        for (String section : sections) {
            int room = BUDGET - out.length() - (out.length() == 0 ? 0 : 2);
            if (room < 40) break;
            if (out.length() > 0) out.append("\n\n");
            out.append(section.length() <= room ? section : clipLines(section, room));
        }
        return out.toString();
    }

    static String owner(JSONObject self) {
        if (self == null) return "";
        List<String> lines = new ArrayList<>();
        JSONObject profile = self.optJSONObject("profile");
        if (profile != null) {
            String name = one(profile.optString("displayName"));
            String handle = one(profile.optString("handle"));
            if (!name.isEmpty()) lines.add("Name: " + name + (handle.isEmpty() || handle.equals(name) ? "" : " (" + handle + ")"));
            String headline = one(profile.optString("headline"));
            if (!headline.isEmpty()) lines.add("Headline: " + headline);
            String summary = one(profile.optString("coreSummary"));
            if (!summary.isEmpty()) lines.add("Summary: " + cut(summary, SUMMARY));
            JSONArray redlines = profile.optJSONArray("redlines");
            for (int i = 0; redlines != null && i < redlines.length(); i++) {
                String line = one(redlines.optString(i));
                if (!line.isEmpty()) lines.add("Red line: " + line);
            }
        }
        JSONArray pillars = self.optJSONArray("pillars");
        if (pillars != null && pillars.length() > 0) {
            lines.add("Pillars:");
            for (int i = 0; i < pillars.length(); i++) {
                JSONObject pillar = pillars.optJSONObject(i);
                if (pillar == null) continue;
                String title = one(pillar.optString("title")), subtitle = one(pillar.optString("subtitle"));
                if (title.isEmpty()) continue;
                lines.add("- " + cut(title + (subtitle.isEmpty() ? "" : ": " + subtitle), PILLAR_LINE));
            }
        }
        JSONArray nodes = self.optJSONArray("nodes");
        if (nodes != null && nodes.length() > 0) lines.add("(" + nodes.length() + " profile nodes: assets/profile/get)");
        return clipLines(String.join("\n", lines), OWNER_SHARE);
    }

    static String facts(JSONArray facts) {
        if (facts == null || facts.length() == 0) return "";
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < facts.length(); i++) {
            JSONObject fact = facts.optJSONObject(i);
            if (fact == null) continue;
            Object value = fact.opt("value");
            if (value == null || value == JSONObject.NULL) continue;
            lines.add(fact.optString("domain") + "/" + fact.optString("key") + ": " + cut(one(String.valueOf(value)), FACT_VALUE));
        }
        return clipLines(String.join("\n", lines), FACTS_SHARE);
    }

    static String people(JSONArray people) {
        if (people == null || people.length() == 0) return "";
        List<String> entries = new ArrayList<>();
        for (int i = 0; i < people.length(); i++) {
            JSONObject card = people.optJSONObject(i);
            if (card == null) continue;
            String name = one(card.optString("name"));
            if (name.isEmpty()) continue;
            String relation = one(card.optString("relation"));
            entries.add(relation.isEmpty() ? name : name + "（" + relation + "）");
        }
        StringBuilder out = new StringBuilder();
        int shown = 0;
        for (String entry : entries) {
            int extra = (out.length() == 0 ? 0 : 1) + entry.length();
            if (out.length() + extra > PEOPLE_SHARE - 24) break;
            if (out.length() > 0) out.append('\n');
            out.append(entry);
            shown++;
        }
        if (shown < entries.size()) out.append("\n(+").append(entries.size() - shown).append(" more: assets/cards/list)");
        return out.toString();
    }

    /** Collapse whitespace (newlines included) into single spaces. */
    static String one(String value) { return value == null ? "" : value.replaceAll("\\s+", " ").trim(); }

    static String cut(String value, int max) {
        return value.length() <= max ? value : value.substring(0, Math.max(0, max - 1)).trim() + "…";
    }

    /** At most [max] characters, cut at a line boundary when one is near, ending in a marker that says so. */
    static String clipLines(String text, int max) {
        if (text.length() <= max) return text;
        String marker = "\n…(truncated)";
        int limit = Math.max(0, max - marker.length());
        int end = text.lastIndexOf('\n', limit);
        if (end < limit / 2) end = limit;
        return text.substring(0, end).trim() + marker;
    }
}
