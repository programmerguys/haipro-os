package org.agentos.lab;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The agy lane's skill catalog and its app-development routing: built from the shipped SKILL.md
 * files without Codex, merged with Codex's catalog when there is one, and the bundled
 * taku-app-development documents matching the build helper they describe. Run from the repository root.
 */
public final class AgySkillIndexTest {
    private static int checks;
    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }
    private static final Path ASSETS = Path.of("system/assistant/assets/skills");

    public static void main(String[] args) throws Exception {
        File home = Files.createTempDirectory("agy-skill-index-").toRealPath().toFile();
        try {
            catalogWithoutCodex(home);
            mergeWithCodex(home);
            routing();
            hint(home);
            assets();
        } finally { SkillUninstall.deleteTree(home.toPath()); }
        System.out.println("AgySkillIndexTest: " + checks + " checks passed");
    }

    @SuppressWarnings("unchecked")
    static List<String> builtins() throws Exception {
        Field field = AgentSkills.class.getDeclaredField("BUILTINS");
        field.setAccessible(true);
        return (List<String>) field.get(null);
    }

    static JSONObject row(JSONArray rows, String name) throws Exception {
        for (int i = 0; i < rows.length(); i++) if (rows.getJSONObject(i).optString("name").equals(name)) return rows.getJSONObject(i);
        return null;
    }

    static void put(File file, String text) throws Exception { file.getParentFile().mkdirs(); TaskBroker.write(file, text); }

    static void copyTree(Path from, Path to) throws Exception {
        try (var walk = Files.walk(from)) {
            for (Path source : (Iterable<Path>) walk::iterator) {
                Path target = to.resolve(from.relativize(source).toString());
                if (Files.isDirectory(source)) Files.createDirectories(target); else Files.copy(source, target);
            }
        }
    }

    /** A phone that never ran Codex: every built-in is still listed, taku-app-development with its real description. */
    static void catalogWithoutCodex(File home) throws Exception {
        for (String name : builtins()) copyTree(ASSETS.resolve(name), home.toPath().resolve(name));
        // Things that are not skills: a broken frontmatter, a folder/name mismatch, a hidden folder, a symlink out.
        put(new File(home, "broken/SKILL.md"), "no frontmatter\n");
        put(new File(home, "renamed/SKILL.md"), "---\nname: other-name\ndescription: Mismatch.\n---\n");
        put(new File(home, ".system/SKILL.md"), "---\nname: .system\ndescription: Hidden.\n---\n");
        File outside = Files.createTempDirectory("agy-skill-outside-").toRealPath().toFile();
        try {
            put(new File(outside, "SKILL.md"), "---\nname: escaped\ndescription: Outside the home.\n---\n");
            Files.createSymbolicLink(home.toPath().resolve("escaped"), outside.toPath());
            JSONArray rows = SkillIndex.scan(home);
            check(rows.length() == builtins().size(), "exactly the built-ins are indexed: " + rows);
            for (String name : builtins()) check(row(rows, name) != null, "built-in indexed without Codex: " + name);
            JSONObject app = row(rows, SkillIndex.APP_DEVELOPMENT);
            String bundled = Files.readString(ASSETS.resolve("taku-app-development/SKILL.md"));
            check(app.getString("description").equals(AgentSkills.metadata(bundled).getString("description")), "the real description is indexed");
            check(app.getString("path").equals(new File(home, "taku-app-development/SKILL.md").getPath())
                    && app.getBoolean("enabled") && app.getBoolean("nativeRecognized")
                    && app.getString("bodySha256").equals(HarnessStore.hash(bundled)), "row carries path, state and body digest");
            for (String skipped : new String[]{"broken", "other-name", "renamed", ".system", "escaped"})
                check(row(rows, skipped) == null, "not a skill: " + skipped);
            check(SkillIndex.scan(new File(home, "missing")).length() == 0, "a missing home is an empty index, not an error");
        } finally {
            Files.deleteIfExists(home.toPath().resolve("escaped"));
            SkillUninstall.deleteTree(outside.toPath());
            for (String junk : new String[]{"broken", "renamed", ".system"}) SkillUninstall.deleteTree(home.toPath().resolve(junk));
        }
    }

    /** Codex's catalog keeps the last word on what it listed; the files fill what it lacks or has lost. */
    static void mergeWithCodex(File home) throws Exception {
        JSONArray scanned = SkillIndex.scan(home);
        check(SkillIndex.merge(new JSONArray(), scanned).toString().equals(scanned.toString()), "an empty Codex catalog becomes the file index");
        String appPath = new File(home, "taku-app-development/SKILL.md").getPath();
        JSONArray codex = new JSONArray()
                .put(new JSONObject().put("name", "taku-app-development").put("path", appPath).put("enabled", false).put("nativeRecognized", true))
                .put(new JSONObject().put("name", "uninstalled").put("path", new File(home, "uninstalled/SKILL.md").getPath()).put("enabled", true).put("nativeRecognized", true))
                .put(new JSONObject().put("name", "pending").put("path", new File(home, "pending/SKILL.md").getPath()).put("enabled", false).put("nativeRecognized", false));
        JSONArray merged = SkillIndex.merge(codex, scanned);
        check(!row(merged, "taku-app-development").getBoolean("enabled"), "a skill disabled in Codex stays disabled");
        check(row(merged, "uninstalled") == null, "a listed skill whose file is gone is dropped");
        check(row(merged, "pending") != null, "a receipt-only placeholder stays visible");
        check(row(merged, "haipro-personal-workflow") != null, "a skill Codex did not list is added from its file");
        int count = 0;
        for (int i = 0; i < merged.length(); i++) if (merged.getJSONObject(i).getString("name").equals("taku-app-development")) count++;
        check(count == 1, "no duplicate rows");
        for (int i = 1; i < merged.length(); i++)
            check(merged.getJSONObject(i - 1).getString("path").compareTo(merged.getJSONObject(i).getString("path")) <= 0, "rows sorted by path (stable context bytes)");
    }

    static void routing() {
        String[] hits = {
            "帮我做一个记分 App", "做个轻量原生App", "给我写个装到桌面的小App", "帮我开发记账应用", "做一个计时器APK",
            "能不能把这个做成桌面上的小应用", "我想要一个轻量 App 记录喝水", "build me a tally app", "Make me a scoring app",
            "make a native android app for counting", "use taku-app-development", "搭一款打卡应用",
            // HaiPro hosts no HTML mini apps: a sidebar or HTML tool the owner keeps is a native APK too.
            "帮我做一个侧栏 HTML 小工具", "做个番茄钟小工具", "用 miniapps/publish 做个计时器应用"};
        for (String prompt : hits) check(SkillIndex.APP_DEVELOPMENT.equals(SkillIndex.suggest(prompt)), "routes to taku-app-development: " + prompt);
        String[] misses = {
            "打开微信 App", "这个App怎么卸载", "App Store 上有什么好玩的", "帮我做个PPT", "做完App的设置之后提醒我",
            "开发者模式下App闪退了", "这个小工具怎么用", "今天天气怎么样", "", null};
        for (String prompt : misses) check(SkillIndex.suggest(prompt) == null, "no app-development route: " + prompt);
    }

    static void hint(File home) throws Exception {
        JSONArray catalog = SkillIndex.scan(home);
        JSONObject hinted = SkillIndex.hint("帮我做一个记分 App", catalog, new JSONArray());
        check(hinted != null && hinted.getString("path").endsWith("taku-app-development/SKILL.md"), "the hint points at the indexed file");
        check(SkillIndex.hint("帮我做一个记分 App", catalog, new JSONArray().put(new JSONObject().put("name", "x"))) == null, "the user's own selection wins");
        check(SkillIndex.hint("今天天气怎么样", catalog, new JSONArray()) == null, "no hint for an unrelated request");
        JSONArray disabled = new JSONArray(catalog.toString());
        row(disabled, SkillIndex.APP_DEVELOPMENT).put("enabled", false);
        check(SkillIndex.hint("帮我做一个记分 App", disabled, new JSONArray()) == null, "a disabled skill is not hinted");
        check(SkillIndex.hint("帮我做一个记分 App", new JSONArray(), new JSONArray()) == null, "an absent skill is not hinted");
    }

    /** The bundled skill is complete and matches the build helper it documents. */
    static void assets() throws Exception {
        String skill = Files.readString(ASSETS.resolve("taku-app-development/SKILL.md"));
        String description = AgentSkills.metadata(skill).getString("description");
        for (String phrase : new String[]{"记分", "轻量原生", "装到桌面", "APK", "build-native.sh", "小工具"})
            check(description.contains(phrase), "the skill index (description) carries the trigger phrase: " + phrase);
        Matcher links = Pattern.compile("\\]\\((references/[^)]+)\\)").matcher(skill);
        int linked = 0;
        while (links.find()) { linked++; check(Files.isRegularFile(ASSETS.resolve("taku-app-development").resolve(links.group(1))), "linked reference exists: " + links.group(1)); }
        check(linked >= 2 && skill.contains("references/native.md"), "SKILL.md links native.md and menu-scan.md");

        String helper = Files.readString(Path.of("tooling/app-kit/build-native.sh"));
        String nativeDoc = Files.readString(ASSETS.resolve("taku-app-development/references/native.md"));
        check(nativeDoc.contains("/system_ext/etc/taku/app-kit/build-native.sh") && Files.readString(Path.of("image/app-kit-files.txt")).lines().anyMatch("build-native.sh"::equals),
                "native.md names the helper path the image actually installs");
        Matcher tools = Pattern.compile("\\$TOOLS/([A-Za-z0-9._-]+)").matcher(helper);
        int toolCount = 0;
        while (tools.find()) { toolCount++; check(nativeDoc.contains("toolchain/" + tools.group(1)) || nativeDoc.contains("`" + tools.group(1) + "`"), "native.md lists toolchain file " + tools.group(1)); }
        Matcher nativeTools = Pattern.compile("native_tool ([a-z0-9]+)").matcher(helper);
        while (nativeTools.find()) check(nativeDoc.contains("`" + nativeTools.group(1) + "`"), "native.md lists native tool " + nativeTools.group(1));
        check(toolCount >= 6, "the helper's toolchain files were found: " + toolCount);
        for (String needle : new String[]{"/data/local/agentos/light-app-lab/toolchain", "/data/local/agentos/light-app-lab/native", "TAKU_APP_DISPLAY", "INSTALL_STATUS=", "--install-only", "targetSdkVersion"})
            check(nativeDoc.contains(needle), "native.md documents " + needle);

        for (String name : builtins()) {
            String body = Files.readString(ASSETS.resolve(name).resolve("SKILL.md"));
            JSONObject meta = AgentSkills.metadata(body);
            check(meta.getString("name").equals(name), "frontmatter name matches folder: " + name);
            // Codex skips a skill whose description is longer than 1024 characters.
            check(meta.getString("description").length() <= 1024, name + " description fits 1024 characters: " + meta.getString("description").length());
            // A plain YAML scalar ends at ": " or " #"; a strict parser (Codex) would then reject the whole skill.
            check(!meta.getString("description").contains(": ") && !meta.getString("description").contains(" #"), name + " description is a valid plain YAML scalar");
        }
        String workflow = Files.readString(ASSETS.resolve("haipro-personal-workflow/SKILL.md"));
        String workflowDescription = AgentSkills.metadata(workflow).getString("description");
        check(workflowDescription.contains("taku-app-development"), "the HaiPro workflow index hands installable apps to taku-app-development");
        check(workflow.contains("taku-app-development") && !Pattern.compile("miniapps/[a-z]").matcher(workflow).find(), "the HaiPro workflow body sends every kept tool to native APKs and documents no miniapps/* call");
        check(!description.contains("miniapps") && !workflowDescription.contains("miniapps"), "no skill index points at the removed mini-app library");
    }
}
