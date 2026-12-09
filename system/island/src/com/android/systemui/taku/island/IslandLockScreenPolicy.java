/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island;

import com.haipro.live.shell.ShellLivePolicy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What the lock screen may show and run for one island activity. Pure rules; the inputs come from
 * Android (notification visibility, the user's lock-screen notification settings, the keyguard),
 * never from the publisher's JSON.
 *
 * Activities stay on the lock screen in full while the phone is locked, like Live Activities on
 * iOS; ordinary notifications keep the lock screen's own hide-until-authenticated rule.
 *
 * <p>Live-OS (C1): {@link #exposure}, {@link #openWhileLocked} and {@link #actionWhileLocked} are
 * {@code decision} tables (spec/live-policy/tables/systemui.island.*.json), hot-swappable through the
 * policy bus without restarting SystemUI. The comments below describe the built-in tables, which are
 * exactly the rules this class had in code (system/live-kernel/tests/ShellPortsEquivalenceTest
 * compares every input combination).
 */
public final class IslandLockScreenPolicy {
    /** Not on the lock screen. */
    public static final int HIDDEN = 0;
    /** Present, but only as its glyph: no text, timer, number or card. */
    public static final int GLYPH = 1;
    /** Capsule and card with their content. */
    public static final int FULL = 2;

    /** Field [IslandActivity#category] of a Now Playing activity. */
    public static final String MEDIA = "media";

    static final ShellLivePolicy.Port EXPOSURE = ShellLivePolicy.port("systemui.island.lock-exposure");
    static final ShellLivePolicy.Port OPEN_WHILE_LOCKED = ShellLivePolicy.port("systemui.island.open-while-locked");
    static final ShellLivePolicy.Port ACTION_WHILE_LOCKED = ShellLivePolicy.port("systemui.island.action-while-locked");

    private IslandLockScreenPolicy() {}

    /**
     * @param enabled the "show activities on the lock screen" setting
     * @param tier {@link IslandStore} tier; calls, alarms, recording and casting, and Taku AI work
     *     ({@link IslandStore#TIER_TAKU_AI}) are below {@link IslandStore#TIER_ACTIVITY}
     * @param assistant Taku Agent's assistant activity, available only after authentication
     * @param authenticated the keyguard can be dismissed without a credential
     * @param secret the notification is {@code VISIBILITY_SECRET}
     * @param allowedOnLockScreen the user shows this user's notifications on the lock screen
     * @param needsRedaction Android would show this notification's public version on a locked
     *     screen (sensitive content hidden by the user's setting, a one-time code). Android keeps
     *     reporting it while the keyguard shows, also after the user has authenticated.
     * @param profileLocked the notification's profile has its own challenge and is still locked
     */
    public static int exposure(boolean enabled, int tier, boolean assistant, boolean authenticated,
            boolean secret, boolean allowedOnLockScreen, boolean needsRedaction, boolean profileLocked) {
        // Built-in table, in order: !enabled -> HIDDEN. Calls, alarms, recording and Taku AI work
        // (tier < TIER_ACTIVITY) -> FULL: stock Android already shows those over the lock screen, and
        // Taku AI work is SystemUI's own text about the user's own request. secret or not allowed on
        // the lock screen -> HIDDEN. The assistant before authentication -> HIDDEN. Needs redaction
        // while not authenticated, or in a profile that is still locked -> GLYPH. Otherwise FULL.
        Map<String, Object> in = new HashMap<>(16);
        in.put("enabled", enabled);
        in.put("tier", tier);
        in.put("assistant", assistant);
        in.put("authenticated", authenticated);
        in.put("secret", secret);
        in.put("allowedOnLockScreen", allowedOnLockScreen);
        in.put("needsRedaction", needsRedaction);
        in.put("profileLocked", profileLocked);
        switch (EXPOSURE.decide(in)) {
            case "HIDDEN": return HIDDEN;
            case "GLYPH": return GLYPH;
            default: return FULL;
        }
    }

    /**
     * Whether a tap may open the activity's screen while the phone is locked: calls and alarms,
     * whose screens show over the keyguard as in stock Android. Anything else needs the user first.
     */
    public static boolean openWhileLocked(int tier) {
        // Built-in table: tier < TIER_ALARM + 1 -> ALLOW, else DENY.
        Map<String, Object> in = new HashMap<>(2);
        in.put("tier", tier);
        return "ALLOW".equals(OPEN_WHILE_LOCKED.decide(in));
    }

    /**
     * Whether an action button runs while the phone is locked: SystemUI's own controller actions
     * (stop recording, stop casting), call and alarm actions, and Now Playing transport controls.
     * Everything else, and opening the app, needs the user to authenticate first. Taku AI work has no
     * actions, so an Agent's `action` on it answers `action_unavailable`, not `locked`.
     */
    public static boolean actionWhileLocked(int tier, boolean nativeAction, String category) {
        return actionWhileLocked(tier, nativeAction, category, false);
    }

    /**
     * As above, for one button: an app button that asks for the user itself
     * ({@code Notification.Action#isAuthenticationRequired}) waits for authentication even on a
     * call, alarm or Now Playing card, as the stock shade's buttons do.
     */
    public static boolean actionWhileLocked(int tier, boolean nativeAction, String category, boolean authenticationRequired) {
        // Built-in table: authenticationRequired -> DENY; nativeAction, tier < TIER_ACTIVITY or
        // category MEDIA -> ALLOW; else DENY. A null category is left out (it matches no row).
        Map<String, Object> in = new HashMap<>(8);
        in.put("tier", tier);
        in.put("nativeAction", nativeAction);
        if (category != null) in.put("category", category);
        in.put("authenticationRequired", authenticationRequired);
        return "ALLOW".equals(ACTION_WHILE_LOCKED.decide(in));
    }

    /**
     * The key of the activity whose card the lock screen pins, or null.
     *
     * @param order the activities the lock screen may show, in island order
     * @param shown the one the lock screen shows (the island's selection)
     * @param capsuleOnly activities without a card (Taku AI work)
     * @param full activities the lock screen may show in full ({@link #FULL})
     * @return the shown activity when it has a card and may show in full. While the shown one has a
     *     capsule only, the first activity in order that has a card and may show in full: the card
     *     already pinned stays in the list while Taku works, instead of the column jumping.
     */
    public static String cardKey(List<String> order, String shown, Set<String> capsuleOnly, Set<String> full) {
        if (shown == null) return null;
        if (!capsuleOnly.contains(shown)) return full.contains(shown) ? shown : null;
        for (String key : order) {
            if (!capsuleOnly.contains(key) && full.contains(key)) return key;
        }
        return null;
    }
}
