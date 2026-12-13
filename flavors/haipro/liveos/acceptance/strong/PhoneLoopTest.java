// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.nio.file.Files;
import java.nio.file.Path;
import org.json.JSONObject;

/** Host regression checks for the emulator-only ACP adapter. No model or device required. */
public final class PhoneLoopTest {
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    public static void main(String[] args) throws Exception {
        String reply = new JSONObject().put("answer", "已提交").toString();
        String source = "const ok = ready || active;\n".repeat(1700);
        String request = new JSONObject().put("action", "preview").put("content", source).toString();
        String fallback = PhoneLoop.displayText(null);
        check(!fallback.isBlank() && !fallback.contains("||"));
        check(PhoneLoop.displayText(PhoneLoop.decode(reply)).equals("已提交"));
        check(PhoneLoop.displayText(PhoneLoop.decode("```json\n" + reply + "\n```")).equals("已提交"));
        check(PhoneLoop.decode(request).getString("content").equals(source));
        for (String bad : new String[] {request + "]}", request + reply, request + "\0" + reply,
                request.substring(0, request.length()-1), "```json", "raw || source ||"}) {
            check(PhoneLoop.decode(bad) == null);
            check(PhoneLoop.displayText(PhoneLoop.decode(bad)).equals(fallback));
        }
        for (String bad : new String[] {request, "{\"answer\":false}", "{\"answer\":\" \"}",
                "{\"answer\":\"done\",\"action\":\"publish\"}"})
            check(PhoneLoop.displayText(PhoneLoop.decode(bad)).equals(fallback));
        for (String path : args) {
            String raw = Files.readString(Path.of(path));
            check(PhoneLoop.decode(raw) == null);
            check(PhoneLoop.displayText(PhoneLoop.decode(raw)).equals(fallback));
        }
        System.out.println("PhoneLoopTest passed, captured rejected frames checked: " + args.length);
    }
}
