package org.agentos.lab;

import java.io.File;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The skill index read straight from the SKILL.md files under the skills home, and the one routing
 * hint the agy lane adds to a turn.
 *
 * <p>Codex fills {@link AgentSkills}' catalog with its own {@code skills/list}. A direct agy
 * conversation never talks to Codex, so on a phone that only runs agy that catalog stayed empty and
 * agy's context said "no skills" — the built-in {@code taku-app-development} included. This index
 * gives agy the same rows from the files themselves; Codex's rows, when present, keep the last word
 * (they carry its enable state).
 */
final class SkillIndex {
    private SkillIndex() {}

    static final String APP_DEVELOPMENT = "taku-app-development";

    /** One row per valid {@code <home>/<name>/SKILL.md}; a broken or escaping skill is skipped, never fatal. */
    static JSONArray scan(File home) {
        JSONArray rows = new JSONArray();
        File[] folders = home.listFiles();
        if (folders == null) return rows;
        for (File folder : folders) {
            File body = new File(folder, "SKILL.md");
            try {
                if (folder.getName().startsWith(".") || !body.isFile()) continue;
                // A symlink out of the skills home is not a skill this phone installed.
                if (!body.getCanonicalPath().equals(body.getAbsolutePath())) continue;
                String text = TaskBroker.read(body);
                JSONObject meta = AgentSkills.metadata(text);
                if (!meta.getString("name").equals(folder.getName())) continue;
                rows.put(new JSONObject().put("name", meta.getString("name")).put("description", meta.getString("description"))
                        .put("path", body.getPath()).put("enabled", true).put("nativeRecognized", true)
                        .put("bodySha256", HarnessStore.hash(text)).put("source", "skill-files"));
            } catch (Exception unreadable) { /* Not a usable skill; the others still count. */ }
        }
        return sorted(rows);
    }

    /**
     * [discovered] (Codex's catalog, possibly empty or stale) completed by [scanned]: a row Codex
     * listed stays as it is while its file exists, a skill only the files know is added, and a row
     * whose file is gone is dropped unless it is a receipt-only placeholder (not recognized).
     */
    static JSONArray merge(JSONArray discovered, JSONArray scanned) throws Exception {
        JSONArray rows = new JSONArray();
        Set<String> names = new HashSet<>(), paths = new HashSet<>();
        for (int i = 0; i < discovered.length(); i++) {
            JSONObject row = discovered.getJSONObject(i);
            String path = row.optString("path");
            if (row.optBoolean("nativeRecognized", true) && !new File(path).isFile()) continue;
            rows.put(row);
            names.add(row.optString("name"));
            paths.add(path);
        }
        for (int i = 0; i < scanned.length(); i++) {
            JSONObject row = scanned.getJSONObject(i);
            if (paths.contains(row.getString("path")) || names.contains(row.getString("name"))) continue;
            rows.put(row);
        }
        return sorted(rows);
    }

    private static JSONArray sorted(JSONArray rows) {
        List<JSONObject> list = new ArrayList<>();
        for (int i = 0; i < rows.length(); i++) { JSONObject row = rows.optJSONObject(i); if (row != null) list.add(row); }
        list.sort(Comparator.comparing(row -> row.optString("path")));
        JSONArray out = new JSONArray();
        for (JSONObject row : list) out.put(row);
        return out;
    }

    // ---- routing hint -------------------------------------------------------------------------

    /** A strong verb is enough on its own: 开发记分 App, 创建应用, build an app. */
    private static final Pattern STRONG = Pattern.compile(
            "(开发(?!者)|创建|生成|做成|做出|build|develop|create)[^，。,.!?！？;；\\n]{0,12}?(app|apk|应用)(?![a-z])");
    /** A common verb needs a measure word, so 做完 App 的设置 is not a build request: 做一个/写个/搭一款 … App. */
    private static final Pattern MEASURED = Pattern.compile(
            "(做|写|搭|造|整|编|弄|make|write)\\s*(一个|一款|个|款|me an?|me|an?)\\s*[^，。,.!?！？;；\\n]{0,12}?(app|apk|应用)(?![a-z])");
    /** Phrases that only mean an installable native app. */
    private static final Pattern NATIVE = Pattern.compile(
            "装到桌面|放到桌面|桌面上的?小?(app|应用)|原生(轻量)?\\s*(app|应用|apk)|轻量(原生)?\\s*(app|应用)|native\\s+(android\\s+)?app|android\\s+app|(?<![a-z])apk(?![a-z])");
    /** The sidebar HTML mini app is a different route (haipro-personal-workflow, miniapps/*). */
    private static final Pattern SIDEBAR = Pattern.compile("侧栏|侧边栏|sidebar|html|mini\\s*apps?|miniapps?/");

    /**
     * The skill [prompt] plainly asks for, or null: an installable app ("帮我做一个记分 App",
     * "轻量原生 App", "装到桌面的小 App") names {@link #APP_DEVELOPMENT}. A request for a sidebar
     * HTML tool does not, and neither does merely mentioning an app ("打开微信 App").
     */
    static String suggest(String prompt) {
        if (prompt == null) return null;
        String text = prompt.toLowerCase(Locale.ROOT);
        if (text.contains(APP_DEVELOPMENT)) return APP_DEVELOPMENT;
        if (SIDEBAR.matcher(text).find()) return null;
        if (NATIVE.matcher(text).find() || STRONG.matcher(text).find() || MEASURED.matcher(text).find()) return APP_DEVELOPMENT;
        return null;
    }

    /**
     * The skill row to point this turn at, or null: [prompt]'s suggestion when [catalog] has it
     * recognized and enabled and the user has not already selected skills ([selected]) themselves.
     */
    static JSONObject hint(String prompt, JSONArray catalog, JSONArray selected) {
        if (selected != null && selected.length() > 0) return null;
        String name = suggest(prompt);
        if (name == null || catalog == null) return null;
        for (int i = 0; i < catalog.length(); i++) {
            JSONObject row = catalog.optJSONObject(i);
            if (row != null && name.equals(row.optString("name")) && row.optBoolean("nativeRecognized", true) && row.optBoolean("enabled", true))
                return row;
        }
        return null;
    }
}
