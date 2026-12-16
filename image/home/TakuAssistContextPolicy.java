/* SPDX-License-Identifier: Apache-2.0 */
package com.android.server.voiceinteraction;

/**
 * Product default for the assistant's screen context: the READ_SCREEN_CONTEXT app op, which
 * VoiceInteractionManagerService mirrors into Settings.Secure {@code assist_structure_enabled}
 * and {@code assist_screenshot_enabled}.
 *
 * <p>Android 17 defaults that op to MODE_IGNORED, so a fresh user starts with both keys at 0.
 * AppOps stores no uid mode equal to the op's default, so "the user turned it off" and "nobody
 * ever chose" look the same there. The default is therefore decided once per user and recorded
 * in {@link #STATE_KEY}; the op is set to MODE_ALLOWED at most once. A later OFF (Android
 * Settings, or either key written to 0) stays off across reboots, role repairs and OTAs.
 * Sensitive-app and FLAG_SECURE capture rules are separate and unchanged.
 */
final class TakuAssistContextPolicy {
    static final String PACKAGE = "org.agentos.agent";
    /** Per-user Settings.Secure record of the one-time decision. */
    static final String STATE_KEY = "taku_assist_context_default";
    /** A fresh user: allow screen context once Taku holds the ASSISTANT role. */
    static final String PENDING = "pending";
    /** MODE_ALLOWED was set once; never set again. */
    static final String SEEDED = "seeded";
    /** The user already had assist state (e.g. an OTA onto existing data); never changed. */
    static final String KEPT = "kept";

    private TakuAssistContextPolicy() {}

    /** The next {@link #STATE_KEY} value for a user, or null to leave it unchanged. */
    static String decide(String configuredPackage, String state, boolean deviceUpgrading,
            String structure, String screenshot) {
        if (!PACKAGE.equals(configuredPackage) || state != null) return null;
        // Only a user on which neither key was ever written is a first init: a value from an
        // earlier build (even this service's own mirror) may be the user's choice.
        return deviceUpgrading || structure != null || screenshot != null ? KEPT : PENDING;
    }

    /** Whether to set READ_SCREEN_CONTEXT to MODE_ALLOWED for the role holder now. */
    static boolean shouldSeed(String configuredPackage, String state, String holder) {
        return PACKAGE.equals(configuredPackage) && PENDING.equals(state)
                && PACKAGE.equals(holder);
    }

    /**
     * Whether an assist-key change means someone turned screen context off (Taku's settings,
     * the agent, adb), so the op must follow; otherwise the mirror would write it back to 1.
     * Only a 0 the mirror did not write itself counts, so its own late notifications never
     * undo the op. A 0 in either key turns both off; nothing here ever turns anything on.
     */
    static boolean isUserDisable(String configuredPackage, String holder, int lastMirrored,
            String structure, String screenshot, boolean opEnabled) {
        return PACKAGE.equals(configuredPackage) && PACKAGE.equals(holder) && opEnabled
                && lastMirrored != 0 && ("0".equals(structure) || "0".equals(screenshot));
    }
}
