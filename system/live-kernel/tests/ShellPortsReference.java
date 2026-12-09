// SPDX-License-Identifier: Apache-2.0
import java.util.Set;

/**
 * The SystemUI rules C1 turned into tables, frozen verbatim from origin/main fbe62b17 (before C1) so the built-in
 * tables can be compared with the code they replace on every input. Constants are inlined: IslandStore.TIER_ALARM = 1,
 * TIER_ACTIVITY = 4; IslandLockScreenPolicy.HIDDEN/GLYPH/FULL = 0/1/2, MEDIA = "media". Never edit this file to make
 * a test pass: a difference means a table changed behaviour.
 *
 * <p>Used by ShellPortsEquivalenceTest (tables against this) and by system/island's IslandShellPortsTest (the real
 * policy classes, reading the tables through ShellLivePolicy, against this).
 */
final class ShellPortsReference {
    private ShellPortsReference() {}

    static final int TIER_ALARM = 1, TIER_ACTIVITY = 4;
    static final int HIDDEN = 0, GLYPH = 1, FULL = 2;

    // IslandLockScreenPolicy.exposure
    static int exposure(boolean enabled, int tier, boolean assistant, boolean authenticated,
            boolean secret, boolean allowedOnLockScreen, boolean needsRedaction, boolean profileLocked) {
        if (!enabled) return HIDDEN;
        if (tier < TIER_ACTIVITY) return FULL;
        if (secret || !allowedOnLockScreen) return HIDDEN;
        if (assistant && !authenticated) return HIDDEN;
        return needsRedaction && (!authenticated || profileLocked) ? GLYPH : FULL;
    }

    // IslandLockScreenPolicy.openWhileLocked
    static boolean openWhileLocked(int tier) {
        return tier <= TIER_ALARM;
    }

    // IslandLockScreenPolicy.actionWhileLocked (four-argument form; the three-argument form passes false)
    static boolean actionWhileLocked(int tier, boolean nativeAction, String category, boolean authenticationRequired) {
        if (authenticationRequired) return false;
        return nativeAction || tier < TIER_ACTIVITY || "media".equals(category);
    }

    // IslandSourcePolicy.category
    static String category(String category, boolean callStyle, boolean system, boolean dialer,
            boolean ownCalls, boolean ongoing, boolean fullScreen, boolean countdown) {
        if (callStyle && (dialer || ownCalls || system)) return "call";
        if ("call".equals(category) && dialer && (ongoing || fullScreen)) return "call";
        if ("alarm".equals(category) && (fullScreen || ongoing)) {
            return !fullScreen && countdown ? "timer" : "alarm";
        }
        if ("stopwatch".equals(category) && ongoing) return "timer";
        return null;
    }

    // IslandAccessPolicy's sets
    static final Set<String> PUBLIC = Set.of("capabilities", "canShowIsland");
    static final Set<String> GLOBAL = Set.of("next");
    static final Set<String> ADMIN = Set.of("setEnabled", "setAllowed", "setProtocol", "setLockScreen");
    static final Set<String> TARGETED = Set.of("get", "select", "expand", "tap", "dismiss", "hide", "open", "action");

    /** IslandAccessPolicy.tier, as a name: PUBLIC, GLOBAL, ADMIN or CONTROL. */
    static String tier(String method) {
        if (method != null && PUBLIC.contains(method)) return "PUBLIC";
        if (method != null && GLOBAL.contains(method)) return "GLOBAL";
        if (method != null && ADMIN.contains(method)) return "ADMIN";
        return "CONTROL";
    }

    static boolean targeted(String method) {
        return method != null && TARGETED.contains(method);
    }

    /** Every method name the reference knows, plus names it does not (unknowns must stay CONTROL / untargeted). */
    static final String[] METHODS = {
        "capabilities", "canShowIsland", "next", "setEnabled", "setAllowed", "setProtocol", "setLockScreen",
        "get", "select", "expand", "tap", "dismiss", "hide", "open", "action",
        "list", "state", "collapse", "settings", "", " next", "Next", "next,", "get ", "unknown", null,
    };

    // TakuLockscreenPolicy (system/lockscreen TakuKeyguardBlueprint.kt) constants that became params
    static final boolean INSTANT_WAKE = true;
    static final boolean HIDE_NOTIFICATIONS_UNTIL_AUTHENTICATED = true;
    static final long FADE_MS = 200L;
    static final float SHORTCUT_FILL_ALPHA = 0.92f;

    // image/recents taku-recents.patch: TaskCornerRadius / TakuRecentsDepth literals that became params
    static final float CORNER_RADIUS_DP = 36f;
    static final float DECK_OVERLAP = 0.82f;
    static final float MIN_PAGE_STRIDE_DP = 48f;
    static final float REAR_SCALE_DROP = 0.04f;
    static final float REAR_TINT = 0.14f;
}
