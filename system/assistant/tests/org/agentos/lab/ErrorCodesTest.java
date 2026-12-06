package org.agentos.lab;

import java.util.List;

/** The shared public error-code grammar: structured codes pass, free text is masked. */
public final class ErrorCodesTest {
    static int checks;

    static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        // Every real structured code the broker and remote nodes produce must survive.
        for (String code : List.of(
                "SOURCE_UNAVAILABLE", "INVALID_ARGUMENT", "STORAGE_ERROR", "RUNTIME_UNAVAILABLE",
                "REMOTE_CALL_REJECTED:SCREEN_PERMISSION_REQUIRED",
                "REMOTE_CALL_REJECTED:SESSION_NOT_FOUND",
                "REMOTE_CALL_REJECTED:HTTP_502",
                "OTA_HTTP_502", "OTA_HTTP_404",
                "OTA_SHA256_MISMATCH:broker",
                "OTA_SHA256_MISMATCH:AgentOSAssistant.apk",
                "OTA_SHA256_MISMATCH:task-broker.jar",
                "HTTP_500", "E2E_TIMEOUT", "AB",
                "REMOTE_CALL_REJECTED:A:B:C:D"))
            check(ErrorCodes.publicCode(code, "SOURCE_UNAVAILABLE").equals(code), "structured code passes: " + code);

        // Anything else is masked: free text, stack traces, paths, URLs, secrets, injection.
        for (String raw : java.util.Arrays.asList(
                null, "", "A", "a", "_FOO", "1FOO", "foo_bar", "Foo",
                "Cannot establish runtime process owner",
                "java.io.IOException: boom",
                "java.lang.NullPointerException",
                "SCREEN_LIMIT_REACHED: retry in 30 seconds",
                "OTA_FAILED:/data/local/agentos/secret.apk",
                "REMOTE_CALL_REJECTED:https://mac.local/token=abc",
                "REMOTE_CALL_REJECTED:{\"token\":\"x\"}",
                "BAD_CODE:",
                "BAD::CODE",
                ":LEADING",
                "TOO:MANY:DETAIL:PARTS:HERE:NOW",
                "CODE\nInjected",
                "CODE WITH SPACES",
                "CODE:detail with space",
                "CODE:" + "x".repeat(65),
                "A" + "B".repeat(96),
                "REMOTE_CALL_REJECTED:" + "A".repeat(64) + ":" + "B".repeat(64) + ":" + "C".repeat(10)))
            check(ErrorCodes.publicCode(raw, "SOURCE_UNAVAILABLE").equals("SOURCE_UNAVAILABLE"), "masked: " + raw);

        // The real-device chain: the Mac refuses a screen call, the screen hub keeps the code, and
        // open-access (fallback SOURCE_UNAVAILABLE) must hand it to the phone caller unchanged.
        String rejected = ScreenHubManager.code(new IllegalStateException("REMOTE_CALL_REJECTED:SCREEN_PERMISSION_REQUIRED"));
        check(rejected.equals("REMOTE_CALL_REJECTED:SCREEN_PERMISSION_REQUIRED"), "screen hub keeps the remote code: " + rejected);
        check(ErrorCodes.publicCode(rejected, "SOURCE_UNAVAILABLE").equals(rejected), "open-access keeps the remote code");
        check(ScreenHubManager.code(new java.io.IOException("connect timed out after 5000 ms")).equals("REMOTE_NODE_UNREACHABLE"),
                "screen hub still masks free text");
        check(ScreenHubManager.code(new java.io.IOException()).equals("REMOTE_NODE_UNREACHABLE"), "and a missing message");

        check(!ErrorCodes.structured(null), "null is not a code");
        check(ErrorCodes.publicCode("OTA_HTTP_502", "X").equals("OTA_HTTP_502"), "fallback is not used for a code");
        System.out.println("ErrorCodesTest: " + checks + " checks passed");
    }
}
