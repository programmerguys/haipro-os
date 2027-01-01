// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.util.ArrayList;
import java.util.List;

/** Synthetic XML only. No shell or phone operation runs on the host. */
public final class LiveAuthorSurfaceTest {
    private static int checks;
    private static final String OPEN = "<hierarchy rotation=\"0\">";
    private static final String END = "</hierarchy>";
    private static final String APP = "org.agentos.agent";
    private static final String TARGET = "Review 评审 😀";
    private static final String BUTTON = node("Button", "quick-start-quickTicket", "", TARGET, "");
    private static final String LABEL = node("TextView", "", TARGET, "", "");

    private static String node(String type, String id, String text, String desc, String child) {
        return "<node package=\"" + APP + "\" class=\"android.widget." + type + "\" resource-id=\"" + id
                + "\" text=\"" + text + "\" content-desc=\"" + desc + "\" clickable=\"true\" password=\"false\""
                + " enabled=\"true\" bounds=\"[10,80][800,350]\">" + child + "</node>";
    }

    private static void check(boolean ok, String reason) {
        checks++;
        if (!ok) throw new AssertionError(reason);
    }

    private static void expect(boolean expected, String content, String reason) {
        check(LiveAuthorSurface.matches("<?xml version=\"1.0\"?>" + OPEN + content + END
                + "\nUI hierchary dumped to: /proc/self/fd/1", TARGET) == expected, reason);
    }

    private static String wrap(String content) {
        return OPEN + node("FrameLayout", "", "", "", content) + END;
    }

    private static void controlChecks() {
        String one = node("Button", "first-action", "Private title", "not-the-id", "");
        String two = node("Switch", "next_option", "", "private", "");
        String input = node("EditText", "sampleField", "typed data", "", "")
                .replace(" clickable=", " focusable=\"true\" clickable=");
        check(LiveAuthorSurface.controlIds(wrap(one + two + input)).equals(
                List.of("first-action", "next_option", "sampleField")), "ordered unique interactive IDs only");
        check(LiveAuthorSurface.controlIds(wrap(one + two + one + input + one)).equals(
                List.of("next_option", "sampleField")), "ambiguous visible IDs are omitted");
        check(LiveAuthorSurface.controlIds(wrap(one + one.replace(" text=", " displayed=\"false\" text=")))
                .equals(List.of("first-action")), "hidden copy does not shadow a visible control");
        for (String id : List.of("a", "ab", "x".repeat(49), "three-3", "李明", "_bad", "x/y",
                "email", "credentials", "row-Alice", "account-menu", "message-time-private", "user-message-title",
                "task-turn-detail", "voice-login", "username", "bot-Alice", "contact-number", "thread-person",
                "quick-start-dynamic", "private-draft", "active-session", "guest-password", "keyboard", "x y")) {
            check(LiveAuthorSurface.controlIds(wrap(node("Button", id, TARGET, TARGET, ""))).isEmpty(),
                    "dynamic or sensitive ID rejected");
        }
        for (String type : List.of("TextView", "WebView", "FrameLayout", "KeyboardView", "EditText", "ImageView")) {
            check(LiveAuthorSurface.controlIds(wrap(node(type, "generic", TARGET, TARGET, ""))).isEmpty(),
                    "no unactionable controls");
        }
        for (String sensitive : List.of("login-screen", "reply-body-user", "account-list", "message-list",
                "user-message-3", "task-turn-13", "turn-artifacts-entry", "history-row-abc")) {
            check(LiveAuthorSurface.controlIds(wrap(node("ViewGroup", sensitive, "", "", one))).isEmpty(),
                    "private subtree ignored");
        }
        for (String field : List.of("password=\"true\"", "password=\"\"", "visible-to-user=\"false\"",
                "displayed=\"false\"", "clickable=\"false\"", "enabled=\"false\"", "bounds=\"[1,2][1,2]\"")) {
            String name = field.substring(0, field.indexOf('='));
            String replaced = one.replaceAll(" " + name + "=\"[^\"]*\"", "").replace(" text=", " " + field + " text=");
            check(LiveAuthorSurface.controlIds(wrap(replaced)).isEmpty(), "not a visible enabled business control");
        }
        StringBuilder all = new StringBuilder();
        List<String> first = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            String id = "action_" + (char)('a' + i);
            if (i < 12) first.add(id);
            all.append(node("Button", id, "", "", ""));
        }
        check(LiveAuthorSurface.controlIds(wrap(all.toString())).equals(first), "twelve ID limit");
        check(LiveAuthorSurface.controlIds(wrap(all + node("Button", first.get(0), "", "", "")))
                .equals(first.subList(1,12)), "duplicate after the limit still invalidates an earlier ID");
        check(LiveAuthorSurface.controlIds(wrap(all + one.replace(APP, "other"))).isEmpty(), "foreign package after limit");
        check(LiveAuthorSurface.controlIds(wrap(one + two.replace(APP, "com.android.inputmethod.latin"))).isEmpty(),
                "keyboard package invalidates snapshot");
        check(LiveAuthorSurface.controlIds(wrap(one + "<node ")).isEmpty(), "malformed XML after match");
        check(LiveAuthorSurface.controlIds(OPEN + one).isEmpty(), "truncated XML");
        check(LiveAuthorSurface.controlIds(null).isEmpty(), "unavailable XML");
        check(LiveAuthorSurface.controlIds(OPEN + one + two + END).isEmpty(), "multiple roots");
    }

    public static void main(String[] args) throws Exception {
        controlChecks();
        if (args.length == 1) {
            String dump = java.nio.file.Files.readString(java.nio.file.Path.of(args[0]));
            List<String> ids = LiveAuthorSurface.controlIds(dump);
            check(ids.equals(List.of("open-history", "open-all-tasks", "composer-tools", "message-input", "voice-input",
                    "live-talk-start")), "unexpected static controls on the supplied initial screen");
            check(LiveAuthorSurface.controlIds(dump.replace("resource-id=\"message-input\"",
                    "resource-id=\"account-input\"")).size() == 5, "exclude sensitive identifiers");
            check(LiveAuthorSurface.controlIds(dump.substring(0, dump.length() / 2)).isEmpty(), "reject partial real frame");
            System.out.println("Supplied Android XML verified: " + ids.size() + " static control candidates");
        }
        if (args.length == 2) {
            String real = java.nio.file.Files.readString(java.nio.file.Path.of(args[0]));
            check(Boolean.TRUE.equals(LiveAuthorSurface.inspect(real, args[1])), "expected control absent from device XML");
            check(Boolean.FALSE.equals(LiveAuthorSurface.inspect(real, args[1] + "-mismatch")), "unexpected match");
            if (real.contains("resource-id=\"message-input\"") && real.contains("resource-id=\"live-talk-start\"")) {
                // Keep the user's message and answer untouched. Only the composer's empty-state proof changes.
                String occupied = real.replace("resource-id=\"live-talk-start\"", "resource-id=\"send-message\"");
                check(Boolean.FALSE.equals(LiveAuthorSurface.inspect(occupied, args[1])), "matching text in a draft cannot count");
                String other = real.replace("resource-id=\"message-input\"", "resource-id=\"unrelated-input\"");
                check(Boolean.FALSE.equals(LiveAuthorSurface.inspect(other, args[1])), "message content alone cannot count");
                String negative = real.replace("resource-id=\"message-input\"",
                        "resource-id=\"message-input\" showing-hint-text=\"false\"");
                check(Boolean.FALSE.equals(LiveAuthorSurface.inspect(negative, args[1])), "known input value cannot count");
            }
            System.out.println("Device XML replay verified without storing its content");
        }
        String window = "Window{cafe012 u0 " + APP + "/org.agentos.agent.MainActivity}";
        String focus = "WINDOW MANAGER\n  mCurrentFocus=" + window + "\n  mFocusedApp=ActivityRecord...\n";
        check(window.equals(LiveAuthorSurface.focus(focus)), "matching focused window token");
        check(LiveAuthorSurface.focus(focus.replace(" u0 ", " u10 ")) == null, "no other Android owner");
        check(LiveAuthorSurface.focus(focus.replace(APP + "/", APP + ".clone/")) == null, "reject similar package");
        check(LiveAuthorSurface.focus(focus.replace("mCurrentFocus", "mLastFocus")) == null, "ignore old window");
        check(LiveAuthorSurface.focus(focus + focus) == null, "ambiguous focus");
        check(LiveAuthorSurface.focus("  mCurrentFocus=null\n") == null, "no foreground window");
        expect(true, BUTTON, "button description");
        expect(true, node("Button", "generic-action", TARGET, "", ""), "button text");
        expect(true, node("Button", "next-action", "", "", LABEL), "button child text");
        expect(true, node("Switch", "", "", TARGET, ""), "switch description");
        expect(false, BUTTON.replace(TARGET, TARGET + "..."), "not a substring");
        expect(false, BUTTON.replace(TARGET, " " + TARGET), "not a whitespace-normalized match");
        expect(false, BUTTON.replace("clickable=\"true\"", "clickable=\"false\""), "no action");
        expect(false, BUTTON.replace("enabled=\"true\"", "enabled=\"false\""), "disabled");
        expect(false, BUTTON.replace("password=\"false\"", "password=\"true\""), "password");
        expect(false, BUTTON.replace("password=\"false\"", ""), "missing sensitivity flag");
        expect(false, BUTTON.replace("password=", "visible-to-user=\"false\" password="), "not visible");
        expect(false, BUTTON.replace("password=", "displayed=\"false\" password="), "hidden");
        expect(false, BUTTON.replace(APP, "com.android.inputmethod.latin"), "IME");
        expect(false, BUTTON.replace(APP, APP + ".clone"), "other package");
        expect(false, BUTTON.replace("[800,350]", "[10,350]"), "zero width");
        expect(false, BUTTON.replace("[800,350]", "[800,80]"), "zero height");
        expect(false, BUTTON.replace("[800,350]", "[1,2]"), "inverted bounds");
        expect(false, BUTTON.replace("[10,80]", "bad"), "malformed bounds");
        expect(false, node("FrameLayout", "", "", "", BUTTON.replace("[10,80][800,350]", "[0,2][7,60]")), "outside parent");
        expect(false, node("FrameLayout", "", "", "", BUTTON).replaceFirst("password=\"false\"", "password=\"true\""), "password ancestor");
        expect(false, node("WebView", "", "", "", BUTTON), "web content");
        expect(false, LABEL, "standalone text can be a reply");
        for (String id : new String[]{"user-message-7", "reply-body-4", "message-time-abc", "run-block-prompt",
                "task-turn-808", "steer-block-xyz", "turn-artifacts-a", "history-row-a", "task-prompt-text",
                "pending-submission", "keyboard-input"}) {
            expect(false, node("FrameLayout", id, "", "", BUTTON), "button inside " + id);
            expect(false, node("Button", id, TARGET, "", ""), "message control " + id);
        }
        expect(true, node("EditText", "message-input", "", TARGET, ""), "empty editor description");
        expect(true, node("EditText", "subject", "", "", "").replace(" text=", " hint=\"" + TARGET + "\" text="), "empty editor hint");
        expect(false, node("EditText", "message-input", TARGET, TARGET, ""), "input value cannot count");
        expect(false, node("EditText", "subject", "present", TARGET, ""), "occupied editor");
        expect(false, node("EditText", "subject", "", TARGET, "").replace("password=\"false\"", "password=\"true\""), "password editor");
        expect(false, node("EditText", "subject", "", "", BUTTON), "editor descendant");
        check(!LiveAuthorSurface.matches(OPEN + BUTTON + END + OPEN + BUTTON + END, TARGET), "reject multiple snapshots");
        check(!LiveAuthorSurface.matches("<!DOCTYPE x><hierarchy>" + BUTTON + END, TARGET), "DTD forbidden");
        check(!LiveAuthorSurface.matches(OPEN + BUTTON, TARGET), "require complete dump");
        check(!LiveAuthorSurface.matches(OPEN + BUTTON + END, ""), "empty marker rejected");
        check(!LiveAuthorSurface.matches(OPEN + BUTTON + END, " ".repeat(100)), "whitespace marker rejected");
        check(!LiveAuthorSurface.matches(OPEN + BUTTON + END, TARGET.repeat(18)), "oversize marker rejected");
        check(LiveAuthorSurface.matches(OPEN + BUTTON.replace(TARGET, "A &amp; B") + END, "A & B"), "exact XML decoding");
        check(Boolean.TRUE.equals(LiveAuthorSurface.inspect(OPEN + BUTTON + END, TARGET)), "tri-state observed");
        check(Boolean.FALSE.equals(LiveAuthorSurface.inspect(OPEN + BUTTON + END, "other")), "tri-state absent");
        check(LiveAuthorSurface.inspect(OPEN + BUTTON, TARGET) == null, "partial dump is unknown");
        check(LiveAuthorSurface.inspect(OPEN + BUTTON.replace(APP, "other.app") + END, TARGET) == null, "wrong hierarchy is unknown");
        check(LiveAuthorSurface.inspect(OPEN + END, TARGET) == null, "empty hierarchy is unknown");
        check(LiveAuthorSurface.inspect(OPEN + LABEL + END, TARGET) == null, "unattributed text is unknown");
        check(LiveAuthorSurface.inspect(OPEN + node("EditText", "message-input", TARGET, TARGET, "") + END, TARGET) == null,
                "occupied composer cannot prove prior absence");
        check(LiveAuthorSurface.inspect(OPEN + node("EditText", "message-input", "", TARGET, "").replace("text=\"\"", "") + END,
                TARGET) == null, "missing text attribute cannot prove the input is empty");
        String mirrored = node("EditText", "message-input", TARGET, TARGET, "")
                .replace(" text=", " focused=\"false\" hint=\"" + TARGET + "\" text=");
        String emptyAction = node("Button", "live-talk-start", "", "audio", "");
        String send = node("Button", "send-message", "", "post", "");
        String reply = node("FrameLayout", "user-message-37", TARGET, "", LABEL);
        expect(true, reply + mirrored + emptyAction, "verified empty composer with mirrored hint");
        expect(true, emptyAction + mirrored, "order independent");
        expect(false, mirrored, "mirror alone is ambiguous");
        expect(false, reply + send + mirrored, "typed placeholder is user content");
        expect(false, mirrored + emptyAction + send, "conflicting composer state");
        expect(false, mirrored + emptyAction + send.replace("enabled=\"true\"", "enabled=\"false\""),
                "disabled Send still means occupied");
        expect(false, mirrored + emptyAction.replace("enabled=\"true\"", "enabled=\"false\""), "disabled empty action");
        expect(false, mirrored + node("FrameLayout", "", "", "", emptyAction), "different parent");
        expect(false, mirrored + mirrored + emptyAction, "ambiguous input");
        expect(false, mirrored.replace("message-input", "other-input") + emptyAction, "not another form");
        expect(false, mirrored.replace("focused=\"false\"", "focused=\"true\"") + emptyAction, "focused input uncertain");
        expect(false, mirrored.replace(" text=", " showing-hint-text=\"false\" text=") + emptyAction, "negative Android flag wins");
        expect(false, mirrored.replace(" text=", " showing-hint=\"false\" text=") + emptyAction, "alternate negative Android flag");
        expect(false, mirrored.replace("text=\"" + TARGET + "\"", "text=\"typed\"") + emptyAction, "another draft");
        expect(false, mirrored.replace("hint=\"" + TARGET + "\"", "hint=\"different\"") + emptyAction, "hint mismatch");
        expect(false, mirrored.replace("content-desc=\"" + TARGET + "\"", "content-desc=\"different\"") + emptyAction,
                "description mismatch");
        expect(false, node("ViewGroup", "reply-body-4", "", "", mirrored + emptyAction), "reply cannot impersonate composer");
        expect(false, mirrored.replace("password=\"false\"", "password=\"true\"") + emptyAction, "hidden value");
        expect(true, mirrored.replace("message-input", "other-input").replace(" text=", " showing-hint-text=\"true\" text="),
                "generic explicit Android hint");
        expect(false, LABEL + reply + send, "literal answer elsewhere cannot verify placeholder");
        System.out.println("LiveAuthorSurfaceTest: " + checks + " host checks passed" + (args.length > 0 ? " with supplied XML" : ", synthetic XML only"));
    }
}
