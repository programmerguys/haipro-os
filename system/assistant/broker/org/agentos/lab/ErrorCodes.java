package org.agentos.lab;

import java.util.regex.Pattern;

/**
 * The one grammar for a public, structured error code, used wherever an exception message crosses
 * a trust boundary (open-access, the Agent gateway) and anything not a code must be masked.
 *
 * <p>A code is an upper-case head that may carry digits ({@code OTA_HTTP_502}, {@code OTA_SHA256_MISMATCH}),
 * optionally followed by up to four {@code :detail} parts. A detail is a short token that may be
 * mixed-case ({@code REMOTE_CALL_REJECTED:SCREEN_PERMISSION_REQUIRED}, {@code OTA_SHA256_MISMATCH:broker},
 * {@code OTA_SHA256_MISMATCH:AgentOSAssistant.apk}). No whitespace, slash, quote, parenthesis or
 * other punctuation is allowed, so free text, stack traces, paths, URLs and JSON never match and
 * are replaced by the caller's fallback.
 */
public final class ErrorCodes {
    public static final int MAX_LENGTH = 160;
    private static final Pattern CODE =
            Pattern.compile("[A-Z][A-Z0-9_]{1,95}(?::[A-Za-z0-9_.-]{1,64}){0,4}");

    private ErrorCodes() {}

    public static boolean structured(String value) {
        return value != null && value.length() <= MAX_LENGTH && CODE.matcher(value).matches();
    }

    /** The value when it is a structured code, otherwise the fallback (never the raw message). */
    public static String publicCode(String value, String fallback) {
        return structured(value) ? value : fallback;
    }
}
