package org.agentos.assistant;

import org.json.JSONObject;

/**
 * The side-key invocation's context rules (InvocationCapturePolicy): the app the user was in always reaches the
 * request, never Taku's own windows; the screenshot is skipped honestly (sensitive app, FLAG_SECURE, Android's
 * setting off, the user's ×) and never taken from a protected window; the raw-frame reader of the fallback capture.
 * Pixel 9 bug: browsing Xiaohongshu, a side-key wake persisted `foreground: "Taku Agent"`, no screenshot, no reason.
 */
public final class InvocationCapturePolicyTest {
    private static final InvocationCapturePolicy P = InvocationCapturePolicy.INSTANCE;
    private static final String XHS = "com.xingin.xhs/.index.v2.IndexActivityV2";
    private static final String BANK = "com.chase.sig.android/.MainActivity";

    public static void main(String[] args) throws Exception {
        // ---- the app the user was in -------------------------------------------------------------------------------
        check(XHS.equals(P.real(XHS)), "a component of another app is a real foreground");
        check("com.xingin.xhs".equals(P.real("com.xingin.xhs")), "a bare package is too");
        check(P.real("org.agentos.agent/.home.assistant.AssistantOverlayActivity") == null, "the overlay is never where the user was");
        check(P.real("org.agentos.assistant/.BScreenActivity") == null, "nor the gateway's own windows");
        check(P.real("Current app") == null && P.real("Taku Agent") == null, "placeholders are not apps");
        check(P.real("") == null && P.real(null) == null && P.real("x".repeat(513)) == null, "empty, missing or oversized");
        check(XHS.equals(P.pick("org.agentos.agent/.home.assistant.AssistantOverlayActivity", "Current app", XHS)),
                "the first real candidate wins: Home's view over the overlay, then the Display-0 top task");
        check(P.pick(null, "Current app") == null, "no candidate, no app");

        // ---- why the screenshot does not go (and that it never goes from a protected or sensitive screen) -----------
        check(P.skipReason(XHS, true, null, true) == null, "an ordinary app with a screenshot keeps it");
        check("sensitive_app".equals(P.skipReason(BANK, true, null, true)), "a banking app never keeps one");
        check("sensitive_app".equals(P.skipReason(BANK, false, "flag_secure", true)), "sensitive is named first");
        check("flag_secure".equals(P.skipReason(XHS, true, "flag_secure", true)), "a protected window keeps no image, whatever arrived");
        check("screenshot_disabled".equals(P.skipReason(XHS, false, null, true)), "assist_screenshot_enabled=0 keeps none (the Pixel 9 case)");
        check("unavailable".equals(P.skipReason(XHS, true, "unavailable", true)), "Home's veto (a fallback the overlay overtook) wins over an image");
        check("unavailable".equals(P.skipReason(XHS, true, null, false)), "nothing delivered");
        check("sensitive_app".equals(P.handOffSkip(BANK, XHS, true, null)), "a sensitive app latched at begin refuses the hand-off even when Home names another app (split screen)");
        check("sensitive_app".equals(P.handOffSkip(XHS, BANK, true, null)), "a sensitive app Home names at receive refuses it");
        check(P.handOffSkip(XHS, XHS, true, null) == null && P.handOffSkip(null, XHS, true, null) == null, "an ordinary app keeps the hand-off");
        check("screenshot_disabled".equals(P.handOffSkip(XHS, XHS, false, null)) && "flag_secure".equals(P.handOffSkip(XHS, XHS, true, "flag_secure")), "the live setting and Home's protected window still refuse");
        check(P.policySkip("sensitive_app") && P.policySkip("flag_secure") && P.policySkip("screenshot_disabled"), "policy reasons");
        check(!P.policySkip("unavailable") && !P.policySkip("user_detached") && !P.policySkip(null), "not policy reasons");

        // ---- what a submission naming its invocation takes ------------------------------------------------------------
        InvocationCapturePolicy.Decision d = P.decide(true, XHS, true, null, true, false, 0);
        check(d.getAttach() && XHS.equals(d.getForeground()) && d.getSkip() == null, "the first message carries app and screenshot");
        d = P.decide(true, XHS, false, "screenshot_disabled", false, false, 0);
        check(!d.getAttach() && XHS.equals(d.getForeground()) && "screenshot_disabled".equals(d.getSkip()),
                "Pixel 9: screenshots off: the app still goes (never `Taku Agent`), with the reason");
        d = P.decide(true, BANK, false, "sensitive_app", false, false, 0);
        check(!d.getAttach() && BANK.equals(d.getForeground()) && "sensitive_app".equals(d.getSkip()), "a sensitive app: name only, never the screen");
        d = P.decide(true, XHS, false, "flag_secure", false, false, 0);
        check(!d.getAttach() && "flag_secure".equals(d.getSkip()), "a protected window: no screenshot, reason recorded");
        d = P.decide(true, XHS, true, null, true, true, 0);
        check(!d.getAttach() && XHS.equals(d.getForeground()) && "user_detached".equals(d.getSkip()), "× sends text only and keeps the app");
        d = P.decide(false, XHS, false, null, true, false, 0);
        check(!d.getAttach() && XHS.equals(d.getForeground()) && "unavailable".equals(d.getSkip()),
                "sent before the capture arrived: the app latched at begin still goes");
        d = P.decide(true, XHS, true, null, false, false, 0);
        check(!d.getAttach() && XHS.equals(d.getForeground()) && d.getSkip() == null, "a later message of the same overlay: app, no screenshot due");
        d = P.decide(true, XHS, true, null, true, false, 8);
        check(!d.getAttach() && "attachment_limit".equals(d.getSkip()), "a message with eight attachments takes no ninth");
        d = P.decide(true, "org.agentos.agent/.home.HomeActivity", true, null, true, false, 0);
        check(d.getForeground() == null, "Taku's own window never becomes the foreground");

        // ---- receive / capture fields ----------------------------------------------------------------------------------
        check(P.validReceive(receive(), 2048), "token and foreground");
        check(P.validReceive(receive().put("skip", "flag_secure").put("fusion", new JSONObject().put("type", "screen")), 2048), "with skip and fusion");
        check(!P.validReceive(receive().put("skip", "sensitive_app"), 2048), "Home cannot claim reasons the gateway decides");
        check(!P.validReceive(receive().put("skip", true), 2048), "skip is a string");
        check(!P.validReceive(receive().put("extra", 1), 2048), "unknown fields are refused");
        check(!P.validReceive(receive().put("foreground", "x".repeat(513)), 2048), "foreground at most 512");
        check(!P.validReceive(receive().put("fusion", new JSONObject().put("t", "x".repeat(3000))), 2048), "fusion at most 2048 bytes");
        check(!P.validReceive(new JSONObject().put("operation", "receive").put("token", "t"), 2048), "foreground is required");
        check(P.validCapture(new JSONObject().put("operation", "capture").put("token", "t")), "capture takes the token alone");
        check(!P.validCapture(new JSONObject().put("operation", "capture").put("token", "t").put("secure", false)),
                "capture takes no claims from the caller");

        // ---- the fallback capture's raw frame --------------------------------------------------------------------------
        check(frame(raw(4, 2, 1, 16), 4, 2, 16), "an Android 9+ RGBA frame (16-byte header)");
        check(frame(raw(4, 2, 2, 12), 4, 2, 12), "an older RGBX frame (12-byte header)");
        check(P.rawFrame(raw(4, 2, 4, 16), 16 + 32) == null, "RGB_565 and other formats are refused");
        check(P.rawFrame(raw(4, 2, 1, 16), 16 + 31) == null, "a truncated frame is refused");
        check(P.rawFrame(new byte[8], 8) == null, "no header");
        System.out.println("PASS InvocationCapturePolicyTest");
    }

    private static JSONObject receive() throws Exception {
        return new JSONObject().put("operation", "receive").put("token", "t").put("foreground", XHS);
    }

    private static byte[] raw(int width, int height, int format, int header) {
        byte[] bytes = new byte[header + width * height * 4];
        int[] fields = {width, height, format};
        for (int i = 0; i < 3; i++) for (int b = 0; b < 4; b++) bytes[i * 4 + b] = (byte) (fields[i] >>> (8 * b));
        return bytes;
    }

    private static boolean frame(byte[] bytes, int width, int height, int offset) {
        int[] f = P.rawFrame(bytes, bytes.length);
        return f != null && f[0] == width && f[1] == height && f[2] == offset;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
