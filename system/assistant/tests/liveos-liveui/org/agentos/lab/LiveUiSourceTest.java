// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import static org.agentos.lab.LiveUiHostTest.*;

/** Exercise the same family and workspace as a checked apply. Nothing here talks to a phone. */
final class LiveUiSourceTest {
    private static final String PATH = "src/feature/Multi.ts";
    private static JSONObject target() { return new JSONObject().put("path", PATH); }
    private static JSONObject pair(String before, String after) {
        return new JSONObject().put("before", before).put("after", after);
    }
    private static JSONObject edit(String sha, JSONObject... edits) {
        return target().put("expectSha256", sha).put("edits", new JSONArray(List.of(edits)));
    }
    private static JSONObject query(String value) { return new JSONObject().put("query", value).put("prefix", "src/feature"); }

    static void run(File esbuild, String esbuildSha) throws Exception {
        Rig rig = new Rig();
        try {
            rejects("LIVE_UI_NO_KIT", () -> rig.call("liveui/search", query("x")));
            rejects("LIVE_UI_NO_KIT", () -> rig.call("liveui/slice", target()));
            rejects("LIVE_UI_NO_KIT", () -> rig.call("liveui/edit", edit("0".repeat(64), pair("a", "b"))));
            LiveUiHistoryHostTest.deploy(rig, esbuild, esbuildSha);
            long baseline = rig.appMaxIndex();
            String panel = "src/feature/Panel.tsx";
            rig.write(panel, "const p = <View>\r\n<Pressable testID='notice-toggle' />\r\n"
                    + "<TextInput testID = \"query-box\"/>\n<View testID='shared-id'/><View testID='shared-id'/>\n"
                    + "<View testID={id}/><View testID='secret-284'/></View>;");
            eq(List.of("query-box " + panel + ":3", "notice-toggle " + panel + ":2"),
                    rig.liveui.authorControls(List.of("query-box", "missing-id", "secret-284", "shared-id", "notice-toggle")),
                    "only visible controls linked to a unique static id, in display order");
            rig.call("liveui/write", new JSONObject().put("path", panel).put("delete", true));
            String raw = "first\r\n甲😀.$*+[] second\nthird\rfinal\u2028.$*+[] aaabc";
            String sha = rig.write(PATH, raw).getString("sha256");
            rig.write("src/feature/Other.ts", ".$*+[] and .$*+[]\n");
            rig.write("src/elsewhere/Outside.ts", ".$*+[]");
            JSONObject hits = rig.call("liveui/search", query(".$*+[]"));
            JSONArray rows = hits.getJSONArray("matches");
            eq(3, rows.length(), "literal match once per line, directory scoped");
            eq(false, hits.getBoolean("truncated"), "no extra hits");
            eq(PATH, rows.getJSONObject(0).getString("path"), "ordered path");
            eq(2, rows.getJSONObject(0).getInt("line"), "one-based line");
            eq(5, rows.getJSONObject(1).getInt("line"), "unicode separator counts");
            eq("甲😀.$*+[] second", rows.getJSONObject(0).getString("text"), "source snippet");
            JSONObject limited = rig.call("liveui/search", query(".$*+[]").put("limit", 1));
            eq(1, limited.getJSONArray("matches").length(), "bounded match count");
            check(limited.getBoolean("truncated"), "extra rows reported");
            eq(0, rig.call("liveui/search", query("missing")).getJSONArray("matches").length(), "no matches");
            JSONObject portion = rig.call("liveui/slice", target().put("start", 2).put("count", 2));
            eq("甲😀.$*+[] second\nthird\r", portion.getString("content"), "exact original line endings");
            eq(sha, portion.getString("sha256"), "hash of full source");
            eq(5, portion.getInt("totalLines"), "physical line count");
            eq(4, portion.getInt("nextStart"), "next line");
            eq(0, portion.getInt("nextOffset"), "next line offset");
            check(portion.getBoolean("truncated"), "more lines");
            for (JSONObject bad : List.of(query(""), query("a\n"), query("x").put("limit", "2"),
                    query("x").put("query", 1), query("x").put("limit", 41), query("x").put("regex", true),
                    query("x").put("prefix", false), query("x").put("maxBytes", 511), query("😀".repeat(33)))) {
                rejects("LIVE_UI_ARG_INVALID", () -> rig.call("liveui/search", bad));
            }
            rejects("LIVE_UI_PATH_INVALID", () -> rig.call("liveui/search", query("x").put("prefix", "../")));
            rejects("LIVE_UI_PATH_EXCLUDED", () -> rig.call("liveui/slice", target().put("path", "src/a.test.ts")));
            rejects("LIVE_UI_PATH_OUTSIDE", () -> rig.call("liveui/edit", edit(sha, pair("a", "b")).put("path", "private/a.ts")));
            rejects("LIVE_UI_FILE_MISSING", () -> rig.call("liveui/edit", edit(sha, pair("a", "b")).put("path", "src/not-there.ts")));
            for (JSONObject bad : List.of(target().put("start", 0), target().put("start", 6),
                    target().put("count", 201), target().put("count", 1.5), target().put("offset", 6),
                    target().put("start", 2).put("offset", 2), target().put("baseline", true), target().put("path", 3)))
                rejects("LIVE_UI_ARG_INVALID", () -> rig.call("liveui/slice", bad));

            rejects("LIVE_UI_MATCH_MISSING", () -> rig.call("liveui/edit", edit(sha, pair("first", "inserted"), pair("inserted", "x"))));
            rejects("LIVE_UI_MATCH_AMBIGUOUS", () -> rig.call("liveui/edit", edit(sha, pair("aa", "x"))));
            rejects("LIVE_UI_EDITS_OVERLAP", () -> rig.call("liveui/edit", edit(sha, pair("first", "x"), pair("irst", "y"))));
            for (JSONObject bad : List.of(edit(sha), edit("absent", pair("a", "b")), edit(sha, pair("", "b")),
                    edit(sha, pair("first", "\ud800")), edit(sha, pair("first", "x").put("regex", false)),
                    edit(sha, pair("first", "x")).put("apply", true), edit(sha, pair("first", "x".repeat(32768))),
                    edit(sha, pair("first", "x").put("after", 1)), edit(sha, new JSONObject().put("before", "first"))))
                rejects("LIVE_UI_ARG_INVALID", () -> rig.call("liveui/edit", bad));
            eq(raw, rig.call("liveui/read", target()).getString("content"), "all failed batches leave file intact");

            JSONObject result = rig.call("liveui/edit", edit(sha, pair("final", ""), pair("first", "third"), pair("third", "first")));
            String expected = "third\r\n甲😀.$*+[] second\nfirst\r\u2028.$*+[] aaabc";
            eq(expected, rig.call("liveui/read", target()).getString("content"), "simultaneous edits against the same source");
            eq(HotPatchSigner.sha256Hex(expected.getBytes(StandardCharsets.UTF_8)), result.getString("sha256"), "next hash");
            check(!result.getBoolean("applied"), "edit never publishes");
            rejects("LIVE_UI_WRITE_CONFLICT", () -> rig.call("liveui/edit", edit(sha, pair("third", "x"))));
            eq(expected, rig.call("liveui/read", target()).getString("content"), "stale hash preserved");
            eq(baseline, rig.appMaxIndex(), "no effect on slots");

            // A single line can be larger than the transport. Respect UTF-8 byte budgets without
            // splitting a supplementary code point or a CRLF, and guarantee a cursor makes progress.
            String large = "A".repeat(511) + "😀".repeat(300) + "hit" + "B".repeat(140000) + "\r\nend\n";
            String bigSha = rig.write(PATH, large).getString("sha256");
            JSONObject page = rig.call("liveui/slice", target().put("maxBytes", 512));
            eq(511, page.getString("content").length(), "byte cut before whole emoji");
            StringBuilder all = new StringBuilder();
            for (;;) {
                eq(bigSha, page.getString("sha256"), "same snapshot");
                all.append(page.getString("content"));
                if (!page.getBoolean("truncated")) break;
                page = rig.call("liveui/slice", target().put("start", page.getInt("nextStart"))
                        .put("offset", page.getInt("nextOffset")).put("maxBytes", 8192));
                int bytes = page.getString("content").getBytes(StandardCharsets.UTF_8).length;
                check(bytes > 0 && bytes <= 8192, "payload bounds");
            }
            eq(large, all.toString(), "all pages reconstruct a large source file");
            JSONObject snippet = rig.call("liveui/search", query("hit")).getJSONArray("matches").getJSONObject(0);
            check(snippet.getBoolean("clipped") && snippet.getString("text").contains("hit"), "long line centered on actual match");
            rig.call("liveui/edit", edit(bigSha, pair("hit", "new")));
            eq(large.replace("hit", "new"), rig.call("liveui/read", target()).getString("content"), "small request edits a large file");
            String full = rig.write(PATH, "a".repeat(LiveUiWorkspace.MAX_FILE_BYTES - 1) + "b").getString("sha256");
            rejects("LIVE_UI_FILE_TOO_LARGE", () -> rig.call("liveui/edit", edit(full, pair("b", "xx"))));
            eq(full, rig.call("liveui/read", target()).getString("sha256"), "no write over size limit");
            rig.write(PATH, "");
            JSONObject empty = rig.call("liveui/slice", target());
            eq("", empty.getString("content"), "empty file");
            eq(0, empty.getInt("totalLines"), "empty physical lines");
            eq(0, rig.call("liveui/search", query("absent")).getJSONArray("matches").length(), "empty search");

            Path file = rig.liveui.workspaceDir().toPath().resolve(PATH);
            Files.write(file, new byte[]{(byte) 0xc3, 0x28});
            rejects("LIVE_UI_NOT_TEXT", () -> rig.call("liveui/slice", target()));
            rejects("LIVE_UI_NOT_TEXT", () -> rig.call("liveui/search", query("x")));
            rejects("LIVE_UI_NOT_TEXT", () -> rig.call("liveui/edit", edit("0".repeat(64), pair("a", "b"))));
            Files.delete(file);
            Files.createSymbolicLink(file, rig.liveui.stateFile().toPath());
            rejects("LIVE_UI_SYMLINK", () -> rig.call("liveui/search", query("x")));
            rejects("LIVE_UI_SYMLINK", () -> rig.call("liveui/slice", target()));
            rejects("LIVE_UI_SYMLINK", () -> rig.call("liveui/edit", edit(sha, pair("a", "b"))));
            Files.delete(file);
        } finally {
            rig.close();
        }
    }
}
