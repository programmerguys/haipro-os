// SPDX-License-Identifier: Apache-2.0
import com.haipro.live.policy.Builtins;
import com.haipro.live.policy.DecisionTable;
import com.haipro.live.policy.ParamsView;
import com.haipro.live.policy.PolicyRejected;
import com.haipro.live.policy.PolicySlot;
import com.haipro.live.policy.PolicyTable;
import com.haipro.live.policy.PortSpec;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * C1 (spec §5.10 DoD): the SystemUI and Launcher3 built-in tables against the code they replace
 * ({@link ShellPortsReference}), on every input combination. {@code exposure} has 7 booleans and a tier: all 2^7
 * combinations for every tier from -2 to 7 (the store's 0..4 plus out-of-range values on both sides, so an
 * off-by-one at a tier boundary cannot hide). Also: the spec files are the tables compiled into {@link Builtins},
 * each port's defaults equal its table, and the params equal the literals they replaced.
 */
public final class ShellPortsEquivalenceTest {
    static final String[] SHELL_IDS = {
        "systemui.island.lock-exposure", "systemui.island.open-while-locked", "systemui.island.action-while-locked",
        "systemui.island.source-category", "systemui.island.access", "systemui.lockscreen.params", "launcher.recents.params",
    };
    static final int TIER_MIN = -2, TIER_MAX = 7;
    static final String[] CATEGORIES = {null, "call", "alarm", "stopwatch", "media", "progress", "", "Call", "ALARM"};

    static PortSpec port(String id) throws PolicyRejected {
        return PortSpec.parse(Check.read("ports/" + id + ".json"));
    }

    static PolicySlot slot(String id) throws PolicyRejected {
        return PolicySlot.fixed(Check.table(port(id), Check.read("tables/" + id + ".json")));
    }

    static boolean bit(int mask, int i) {
        return (mask & (1 << i)) != 0;
    }

    public static void main(String[] args) {
        Check.test("every shell port is built in, with the spec's port and table", () -> {
            Set<String> ids = new HashSet<>(Arrays.asList(Builtins.IDS));
            for (String id : SHELL_IDS) {
                Check.ok(ids.contains(id), id + " missing from Builtins.IDS");
                PortSpec p = port(id);
                Check.ok(Arrays.equals(p.canonicalBytes(), PortSpec.parse(Builtins.port(id)).canonicalBytes()), id + " port differs");
                PolicyTable t = Check.table(p, Check.read("tables/" + id + ".json"));
                Check.eq(t.digest, Builtins.digest(id), id + " digest");
                Check.eq(t.digest, Check.table(p, Builtins.table(id)).digest, id + " embedded table");
                Check.eq(id.startsWith("launcher.") ? "launcher" : "systemui", p.host, id + " host");
            }
        });

        Check.test("lock-exposure: 2^7 x tiers -2..7 equal IslandLockScreenPolicy.exposure", () -> {
            DecisionTable d = new DecisionTable(slot("systemui.island.lock-exposure"));
            int n = 0;
            Map<String, Integer> out = Map.of("HIDDEN", 0, "GLYPH", 1, "FULL", 2);
            for (int tier = TIER_MIN; tier <= TIER_MAX; tier++) {
                for (int m = 0; m < 128; m++) {
                    boolean enabled = bit(m, 0), assistant = bit(m, 1), authenticated = bit(m, 2), secret = bit(m, 3),
                        allowed = bit(m, 4), redaction = bit(m, 5), profileLocked = bit(m, 6);
                    Map<String, Object> in = new HashMap<>();
                    in.put("enabled", enabled);
                    in.put("tier", tier);
                    in.put("assistant", assistant);
                    in.put("authenticated", authenticated);
                    in.put("secret", secret);
                    in.put("allowedOnLockScreen", allowed);
                    in.put("needsRedaction", redaction);
                    in.put("profileLocked", profileLocked);
                    int want = ShellPortsReference.exposure(enabled, tier, assistant, authenticated, secret, allowed, redaction, profileLocked);
                    Check.eq(want, out.get(d.decide(in)), "exposure tier=" + tier + " mask=" + m);
                    n++;
                }
            }
            Check.eq(128 * (TIER_MAX - TIER_MIN + 1), n, "combinations");
        });

        Check.test("open-while-locked: tiers -2..7 equal openWhileLocked", () -> {
            DecisionTable d = new DecisionTable(slot("systemui.island.open-while-locked"));
            for (int tier = TIER_MIN; tier <= TIER_MAX; tier++) {
                Map<String, Object> in = new HashMap<>();
                in.put("tier", tier);
                Check.eq(ShellPortsReference.openWhileLocked(tier), "ALLOW".equals(d.decide(in)), "tier=" + tier);
            }
        });

        Check.test("action-while-locked: 2^2 x tiers x categories equal actionWhileLocked", () -> {
            DecisionTable d = new DecisionTable(slot("systemui.island.action-while-locked"));
            for (int tier = TIER_MIN; tier <= TIER_MAX; tier++) {
                for (String category : CATEGORIES) {
                    for (int m = 0; m < 4; m++) {
                        boolean nativeAction = bit(m, 0), auth = bit(m, 1);
                        Map<String, Object> in = new HashMap<>();
                        in.put("tier", tier);
                        in.put("nativeAction", nativeAction);
                        if (category != null) in.put("category", category);
                        in.put("authenticationRequired", auth);
                        Check.eq(ShellPortsReference.actionWhileLocked(tier, nativeAction, category, auth), "ALLOW".equals(d.decide(in)),
                            "tier=" + tier + " category=" + category + " mask=" + m);
                    }
                }
            }
        });

        Check.test("source-category: 2^7 x categories equal IslandSourcePolicy.category", () -> {
            DecisionTable d = new DecisionTable(slot("systemui.island.source-category"));
            for (String category : CATEGORIES) {
                for (int m = 0; m < 128; m++) {
                    boolean callStyle = bit(m, 0), system = bit(m, 1), dialer = bit(m, 2), ownCalls = bit(m, 3),
                        ongoing = bit(m, 4), fullScreen = bit(m, 5), countdown = bit(m, 6);
                    Map<String, Object> in = new HashMap<>();
                    if (category != null) in.put("category", category);
                    in.put("callStyle", callStyle);
                    in.put("system", system);
                    in.put("dialer", dialer);
                    in.put("ownCalls", ownCalls);
                    in.put("ongoing", ongoing);
                    in.put("fullScreen", fullScreen);
                    in.put("countdown", countdown);
                    String got = d.decide(in);
                    Check.eq(ShellPortsReference.category(category, callStyle, system, dialer, ownCalls, ongoing, fullScreen, countdown),
                        "none".equals(got) ? null : got, "category=" + category + " mask=" + m);
                }
            }
        });

        Check.test("access: the four lists are exactly IslandAccessPolicy's sets", () -> {
            ParamsView v = new ParamsView(slot("systemui.island.access"));
            Check.eq(ShellPortsReference.PUBLIC, split(v.text("public")), "public");
            Check.eq(ShellPortsReference.GLOBAL, split(v.text("global")), "global");
            Check.eq(ShellPortsReference.ADMIN, split(v.text("admin")), "admin");
            Check.eq(ShellPortsReference.TARGETED, split(v.text("targeted")), "targeted");
            Set<String> seen = new HashSet<>();
            for (Set<String> s : Arrays.asList(ShellPortsReference.PUBLIC, ShellPortsReference.GLOBAL, ShellPortsReference.ADMIN)) {
                for (String name : s) Check.ok(seen.add(name), name + " in two tiers");
            }
        });

        Check.test("lockscreen params equal TakuLockscreenPolicy's constants", () -> {
            ParamsView v = new ParamsView(slot("systemui.lockscreen.params"));
            Check.eq(ShellPortsReference.INSTANT_WAKE, v.bool("instantWake"), "instantWake");
            Check.eq(ShellPortsReference.HIDE_NOTIFICATIONS_UNTIL_AUTHENTICATED, v.bool("hideNotificationsUntilAuthenticated"), "hide");
            Check.eq(true, v.bool("compactClockWhenExpanded"), "compactClockWhenExpanded");
            Check.eq(true, v.bool("normalizeLargeClockScale"), "normalizeLargeClockScale");
            Check.eq(ShellPortsReference.FADE_MS, (long) v.number("fadeMs"), "fadeMs");
            Check.eq(ShellPortsReference.SHORTCUT_FILL_ALPHA, (float) v.number("shortcutFillAlpha"), "shortcutFillAlpha");
        });

        Check.test("recents params equal the taku-recents.patch literals", () -> {
            ParamsView v = new ParamsView(slot("launcher.recents.params"));
            Check.eq(ShellPortsReference.CORNER_RADIUS_DP, (float) v.number("cornerRadiusDp"), "cornerRadiusDp");
            Check.eq(ShellPortsReference.DECK_OVERLAP, (float) v.number("deckOverlap"), "deckOverlap");
            Check.eq(ShellPortsReference.MIN_PAGE_STRIDE_DP, (float) v.number("minPageStrideDp"), "minPageStrideDp");
            Check.eq(ShellPortsReference.REAR_SCALE_DROP, (float) v.number("rearScaleDrop"), "rearScaleDrop");
            Check.eq(ShellPortsReference.REAR_TINT, (float) v.number("rearTint"), "rearTint");
        });

        Check.test("params ports: an empty table reads the same values as the built-in table", () -> {
            for (String id : new String[] {"systemui.island.access", "systemui.lockscreen.params", "launcher.recents.params"}) {
                PortSpec p = port(id);
                ParamsView full = new ParamsView(slot(id));
                ParamsView empty = new ParamsView(PolicySlot.fixed(p, Check.utf8(
                    "{\"schema\":\"haipro.policy/1\",\"id\":\"" + id + "\",\"kind\":\"params\",\"port\":{\"id\":\"" + id + "\",\"abi\":1},\"params\":{}}")));
                for (String key : keys(id)) {
                    Object a = value(full, key), b = value(empty, key);
                    Check.eq(a, b, id + "." + key + " default");
                }
            }
        });

        Check.test("an edited table changes the answer (the port is live, not a constant)", () -> {
            PortSpec p = port("systemui.island.lock-exposure");
            DecisionTable d = new DecisionTable(PolicySlot.fixed(p, Check.utf8(
                "{\"schema\":\"haipro.policy/1\",\"id\":\"systemui.island.lock-exposure\",\"kind\":\"decision\","
                + "\"port\":{\"id\":\"systemui.island.lock-exposure\",\"abi\":1},"
                + "\"decision\":{\"rows\":[{\"if\":{\"authenticated\":false},\"out\":\"GLYPH\"}],\"default\":\"FULL\"}}")));
            Map<String, Object> in = new HashMap<>();
            in.put("enabled", true);
            in.put("tier", 0);
            in.put("authenticated", false);
            Check.eq("GLYPH", d.decide(in), "edited table");
        });

        Check.finish("ShellPortsEquivalenceTest");
    }

    static Set<String> split(String csv) {
        Set<String> out = new HashSet<>();
        for (String item : csv.split(",")) {
            String name = item.trim();
            if (!name.isEmpty()) out.add(name);
        }
        return out;
    }

    static String[] keys(String id) {
        switch (id) {
            case "systemui.island.access": return new String[] {"public", "global", "admin", "targeted"};
            case "systemui.lockscreen.params": return new String[] {"instantWake", "hideNotificationsUntilAuthenticated",
                "compactClockWhenExpanded", "normalizeLargeClockScale", "fadeMs", "shortcutFillAlpha"};
            default: return new String[] {"cornerRadiusDp", "deckOverlap", "minPageStrideDp", "rearScaleDrop", "rearTint"};
        }
    }

    static Object value(ParamsView v, String key) {
        try {
            return v.number(key);
        } catch (IllegalArgumentException notNumber) {
            try {
                return v.bool(key);
            } catch (IllegalArgumentException notBool) {
                return v.text(key);
            }
        }
    }
}
