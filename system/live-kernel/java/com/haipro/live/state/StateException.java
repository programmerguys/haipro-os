// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.state;

/**
 * A StateCells failure whose message is exactly an upper-case code ({@code STATE_VALUE_TOO_LARGE}, …), so the
 * TakuAgent bridge (LiveOsHost) hands it to JS as {@code {"ok":false,"code":…}} unchanged.
 */
public final class StateException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public static final String KEY_INVALID = "STATE_KEY_INVALID";
    public static final String VALUE_TOO_LARGE = "STATE_VALUE_TOO_LARGE";
    public static final String LOG_FULL = "STATE_LOG_FULL";
    public static final String IO = "STATE_IO";
    public static final String CLOSED = "STATE_CLOSED";
    public static final String QUARANTINE_FULL = "STATE_QUARANTINE_FULL";
    public static final String BAD_VERSION = "STATE_BAD_VERSION";
    public static final String ENCODE_FAILED = "STATE_ENCODE_FAILED";

    public final String code;

    public StateException(String code) {
        super(code);
        this.code = code;
    }

    public StateException(String code, Throwable cause) {
        super(code, cause);
        this.code = code;
    }
}
