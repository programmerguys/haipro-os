// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.json.JSONObject;
import static org.agentos.lab.LiveUiHostTest.*;

/** A source hint can only point at a fresh, unique, complete line in a confirmed deployment. */
final class LiveAuthorFocusTest {
    private static final String CALLER = "owner-focus";
    private static final String PATH = "src/livehome/Card.tsx";
    private static final String NOTE = "src/nodeps.ts";
    private static final String HEADER = "import {View, Text} from 'react-native';\r\n// 🪐\r\n"
            + "export function Card({open}: {open: boolean}) {\r\n  return <View>\r\n";
    private static final String EXISTING = "    <Text>Weekend planner</Text>\r\n";
    private static final String CONTROL = "    {open ? <View style={{padding: 4}} onTouchStart={() => { const n = 1; }}>"
            + "<Text>Archive season</Text></View> : null}  ";
    private static final String NAMED = "    <View accessibilityLabel=\"回看月历\" />";
    private static final String FOOTER = "  </View>;\r\n}\r\nexport default Card;\r\n";
    private static final String ASK = "Change “Archive season” to a shorter title";

    static void run(File esbuild, String pin) throws Exception {
        Rig rig = new Rig();
        try {
            check(rig.liveui.authorFocus(CALLER, ASK) == null, "no bootstrap for a navigation hint");
            rig.service.enable();
            rig.service.installKit(evolveKitZip().getPath());
            Map<String, String> sources = LiveUiHistoryHostTest.sources();
            sources.put(PATH, HEADER + EXISTING + FOOTER);
            rig.call("liveui/kit/install", new JSONObject().put("path", writeZip(kitEntries(
                    BASE, sources, Files.readAllBytes(esbuild.toPath()), pin)).getPath()));
            check(rig.liveui.authorFocus(CALLER, "Change Weekend planner") == null, "factory must use normal discovery");
            String candidate = HEADER + CONTROL + "\r\n" + EXISTING + NAMED + "\r\n" + FOOTER;
            rig.write(PATH, candidate);
            check(rig.liveui.authorFocus(CALLER, ASK) == null, "unpublished target");
            eq("committed", rig.apply().getString("outcome"), "publish the independent example");
            String stamp = rig.liveui.authorStamp(CALLER);
            long index = rig.appMaxIndex();
            LiveAuthorFocus focus = rig.liveui.authorFocus(CALLER, ASK);
            check(focus != null, "visible label located in the new source");
            eq(PATH, focus.path(), "focus path");
            eq(focus, rig.liveui.authorFocus(CALLER, "把Archive season改成别的名字"), "explicit mixed-script mention");
            eq(sha(candidate), focus.hash(), "digest binds the whole source");
            eq(5, focus.line(), "CRLF lines counted once");
            eq(HEADER.length(), focus.offset(), "UTF-16 offset includes surrogate pairs");
            eq(CONTROL, focus.content(), "complete expression with original whitespace");
            LiveAuthorFocus named = rig.liveui.authorFocus(CALLER, "修改「回看月历」的布局");
            check(named != null && NAMED.equals(named.content()), "literal accessibility label");
            for (String request : List.of("Archive seasons", "Archive season / Archive season",
                    "Archive season or 回看月历", "Weekend planner", "Nothing here", "open")) {
                check(rig.liveui.authorFocus(CALLER, request) == null, "ambiguous or not new: " + request);
            }
            eq(stamp, rig.liveui.authorStamp(CALLER), "no edit or history change");
            eq(index, rig.appMaxIndex(), "no hot update");
            rig.write(NOTE, NODEPS + "// unsent\n");
            check(rig.liveui.authorFocus(CALLER, ASK) == null, "another file has an owner draft");
            rig.write(NOTE, NODEPS);
            check(rig.liveui.authorFocus(CALLER, ASK) != null, "draft resolved");
            parserChecks(rig, pin);
            eq("committed", rig.service.reset(5000, null).getString("outcome"), "foreign reset");
            check(rig.liveui.authorFocus(CALLER, ASK) == null, "editing head no longer effective");
        } finally {
            rig.close();
        }
    }

    private static String sha(String value) throws Exception {
        return HotPatchSigner.sha256Hex(value.getBytes(StandardCharsets.UTF_8));
    }

    private static void parserChecks(Rig rig, String pin) throws Exception {
        LiveUiKit kit = LiveUiKit.open(new File(rig.liveui.kitsDir(), BASE), Set.of(pin));
        LiveUiWorkspace ws = LiveUiWorkspace.scratch(Files.createTempDirectory(rig.root.toPath(), "labels-").toFile());
        String path = "src/view/Poster.jsx";
        String row = "<Text>Archive season</Text>";
        for (String source : List.of(row + "\n" + row, row + " " + row, "/*\n" + row + "\n*/",
                "const names = \u0060\n" + row + "\n\u0060;", "<View>\n<Text>Archive season</Text></View>",
                "<Text>{'Archive season'}</Text>", "<View accessibilityLabel={name} />",
                "<View accessibilityLabel='Archive season'\n onFocus={click} />", "{'" + row + "'}",
                "<View accessibilityLabel='Archive season'><Text>Archive season</Text></View>")) {
            ws.write(path, source.getBytes(StandardCharsets.UTF_8));
            check(LiveAuthorFocus.find(ws, kit, Map.of(path, sha(source)), ASK) == null, "reject ambiguous, split or opaque markup");
        }
        String tiny = "<Text>Go</Text>";
        ws.write(path, tiny.getBytes(StandardCharsets.UTF_8));
        check(LiveAuthorFocus.find(ws, kit, Map.of(path, sha(tiny)), "Please use Go") == null, "short token");
        String wide = "<Text title='" + "界".repeat(610) + "'>Archive season</Text>";
        wide += " ".repeat(1900 - wide.getBytes(StandardCharsets.UTF_8).length);
        ws.write(path, wide.getBytes(StandardCharsets.UTF_8));
        LiveAuthorFocus exact = LiveAuthorFocus.find(ws, kit, Map.of(path, sha(wide)), ASK);
        check(exact != null && wide.equals(exact.content()), "whole 1900-byte line");
        String over = wide + " ";
        ws.write(path, over.getBytes(StandardCharsets.UTF_8));
        check(LiveAuthorFocus.find(ws, kit, Map.of(path, sha(over)), ASK) == null, "never clip a long line");
        Map<String,String> tree = new TreeMap<>();
        for (int i = 0; i < 9; i++) {
            String key = "src/view/Label" + i + ".tsx";
            String source = i == 0 ? row : "<Text>Unrelated</Text>";
            ws.write(key, source.getBytes(StandardCharsets.UTF_8));
            tree.put(key, sha(source));
            if (i == 7) check(LiveAuthorFocus.find(ws, kit, tree, ASK) != null, "eight sources in scope");
        }
        check(LiveAuthorFocus.find(ws, kit, tree, ASK) == null, "ninth source requires full discovery");
        tree.remove("src/view/Label8.tsx");
        tree.put(path, sha(row));
        tree.remove("src/view/Label7.tsx");
        ws.write(path, row.getBytes(StandardCharsets.UTF_8));
        check(LiveAuthorFocus.find(ws, kit, tree, ASK) == null, "same label in two controls across files");
        tree.remove(path);
        String big = " ".repeat(LiveUiWorkspace.MAX_FILE_BYTES);
        for (int i = 1; i <= 4; i++) {
            String key = "src/view/Label" + i + ".tsx";
            ws.write(key, big.getBytes(StandardCharsets.UTF_8));
            tree.put(key, sha(big));
        }
        check(LiveAuthorFocus.find(ws, kit, tree, ASK) == null, "never infer uniqueness after a partial scan");
    }
}
