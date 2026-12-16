package com.android.server.voiceinteraction;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

/**
 * Drives the patched TakuAssistContextPolicy through the same sequence VoiceInteractionManagerService
 * runs on Android 17: boot sync, role-holder change, app-op change and assist-key observer.
 */
public class AssistContextPolicyTest {
    static final String TAKU = TakuAssistContextPolicy.PACKAGE;
    static final String STRUCTURE = "assist_structure_enabled", SCREENSHOT = "assist_screenshot_enabled";
    static final int ALLOWED = 0, IGNORED = 1, OP_DEFAULT = IGNORED; // Android 17: "Default mode: ignore"
    static int checks;

    static void check(boolean value, String what) {
        checks++;
        if (!value) throw new AssertionError(what);
    }

    /** One user's persistent state plus the per-boot service state. */
    static final class Device {
        String product = TAKU;
        // Persistent: Settings.Secure (user 0) and AppOps uid modes, which never store the default.
        final Map<String, String> secure = new HashMap<>();
        final Map<String, Integer> uidModes = new HashMap<>();
        // Per boot.
        String holder;
        boolean upgrading;
        int lastMirrored = -1;
        final ArrayDeque<Runnable> pending = new ArrayDeque<>(); // async observer callbacks
        int grants;

        int mode() { return uidModes.getOrDefault(holder, OP_DEFAULT); }
        boolean opEnabled() { return holder != null && mode() == ALLOWED; }

        void setUidMode(int mode) {
            if (mode == OP_DEFAULT) uidModes.remove(holder); else uidModes.put(holder, mode);
            pending.add(this::mirror); // ReadScreenContextAppOpObserver.onOpChanged
        }

        void putKey(String key, String value) {
            if (value.equals(secure.get(key))) return; // unchanged values do not notify
            secure.put(key, value);
            pending.add(this::keysChanged);
        }

        /** VIMS.applyTakuAssistContextDefault. */
        void applyDefault() {
            String state = secure.get(TakuAssistContextPolicy.STATE_KEY);
            String next = TakuAssistContextPolicy.decide(product, state, upgrading,
                    secure.get(STRUCTURE), secure.get(SCREENSHOT));
            if (next != null) secure.put(TakuAssistContextPolicy.STATE_KEY, state = next);
            if (!TakuAssistContextPolicy.shouldSeed(product, state, holder)) return;
            secure.put(TakuAssistContextPolicy.STATE_KEY, TakuAssistContextPolicy.SEEDED);
            grants++;
            setUidMode(ALLOWED);
        }

        /** VIMS.updateAssistStructureSecureSettingsForUser (boot, role change, op change). */
        void mirror() {
            applyDefault();
            String value = opEnabled() ? "1" : "0";
            putKey(STRUCTURE, value);
            putKey(SCREENSHOT, value);
            lastMirrored = opEnabled() ? 1 : 0;
        }

        /** VIMS.disableTakuAssistContextIfUserChose. */
        void keysChanged() {
            if (TakuAssistContextPolicy.isUserDisable(product, holder, lastMirrored,
                    secure.get(STRUCTURE), secure.get(SCREENSHOT), opEnabled())) {
                setUidMode(IGNORED);
            }
        }

        void settle() { while (!pending.isEmpty()) pending.poll().run(); }

        /** activityManagerReady, then RoleController assigns Taku (role-home.patch). */
        Device boot(boolean upgrade) {
            holder = null; lastMirrored = -1; pending.clear(); upgrading = upgrade;
            mirror(); // initial sync: on a fresh user the role is not assigned yet
            holder = TAKU;
            mirror(); // onRoleHoldersChanged
            settle();
            return this;
        }

        /** Android Settings > Digital assistant > Use screen context. */
        void androidSettingsToggle(boolean on) { setUidMode(on ? ALLOWED : IGNORED); settle(); }

        /** Taku setAssistScreenshots, the agent skill or adb `settings put secure ...`. */
        void writeKey(String key, String value) { putKey(key, value); settle(); }

        String structure() { return secure.get(STRUCTURE); }
        String screenshot() { return secure.get(SCREENSHOT); }
        boolean both(String value) { return value.equals(structure()) && value.equals(screenshot()); }
    }

    public static void main(String[] args) {
        // Pure decisions.
        check(TakuAssistContextPolicy.PENDING.equals(
                TakuAssistContextPolicy.decide(TAKU, null, false, null, null)), "fresh user is pending");
        check(TakuAssistContextPolicy.KEPT.equals(
                TakuAssistContextPolicy.decide(TAKU, null, true, null, null)), "OTA keeps");
        check(TakuAssistContextPolicy.KEPT.equals(
                TakuAssistContextPolicy.decide(TAKU, null, false, "0", null)), "written structure keeps");
        check(TakuAssistContextPolicy.KEPT.equals(
                TakuAssistContextPolicy.decide(TAKU, null, false, null, "0")), "written screenshot keeps");
        check(TakuAssistContextPolicy.decide(TAKU, "pending", false, "0", "0") == null, "decided once");
        check(TakuAssistContextPolicy.decide(TAKU, "seeded", false, null, null) == null, "seeded is final");
        check(TakuAssistContextPolicy.decide("", null, false, null, null) == null, "non-Taku product untouched");
        check(!TakuAssistContextPolicy.shouldSeed(TAKU, "pending", null), "waits for the role");
        check(!TakuAssistContextPolicy.shouldSeed(TAKU, "pending", "com.other.assistant"), "only Taku");
        check(!TakuAssistContextPolicy.shouldSeed(TAKU, "kept", TAKU), "kept never seeds");
        check(!TakuAssistContextPolicy.shouldSeed(TAKU, "seeded", TAKU), "seeded never seeds again");
        check(!TakuAssistContextPolicy.shouldSeed("", "pending", TAKU), "non-Taku product never seeds");
        check(!TakuAssistContextPolicy.isUserDisable(TAKU, TAKU, 0, "0", "0", true), "mirror's own 0");
        check(!TakuAssistContextPolicy.isUserDisable(TAKU, TAKU, 1, "1", "1", true), "no 0");
        check(!TakuAssistContextPolicy.isUserDisable(TAKU, TAKU, 1, "0", "0", false), "already off");
        check(!TakuAssistContextPolicy.isUserDisable(TAKU, "x", 1, "0", "0", true), "other holder");
        check(TakuAssistContextPolicy.isUserDisable(TAKU, TAKU, 1, "1", "0", true), "partial 0 disables");

        // 1. Fresh flash: both keys initialize to 1, granted exactly once, stable across reboots.
        Device d = new Device().boot(false);
        check(d.both("1"), "first boot: both keys 1");
        check(TakuAssistContextPolicy.SEEDED.equals(d.secure.get(TakuAssistContextPolicy.STATE_KEY)), "seeded");
        d.boot(false).boot(false);
        check(d.both("1") && d.grants == 1, "reboots keep 1 without a second grant");

        // 2. User turns it off in Android Settings: AppOps stores nothing (== default), as on a fresh user.
        d.androidSettingsToggle(false);
        check(d.both("0") && d.uidModes.isEmpty(), "Android Settings off: both 0, no stored mode");
        for (int i = 0; i < 3; i++) d.boot(false);
        check(d.both("0") && d.grants == 1, "Android Settings off survives reboots");
        d.holder = null; d.mirror(); d.holder = TAKU; d.mirror(); d.settle(); // role removed and repaired
        check(d.both("0") && d.grants == 1, "Android Settings off survives role repair");
        d.boot(true);
        check(d.both("0") && d.grants == 1, "Android Settings off survives an OTA");
        d.androidSettingsToggle(true);
        check(d.both("1"), "user can turn it back on");

        // 3. Off from either key (Taku settings, agent, adb), alone or both: never written back to 1.
        String[][] writes = {{SCREENSHOT}, {STRUCTURE}, {STRUCTURE, SCREENSHOT}};
        for (String[] keys : writes) {
            Device u = new Device().boot(false);
            for (String key : keys) u.writeKey(key, "0");
            check(u.both("0"), "key 0 turns the op off: " + String.join("+", keys));
            for (int i = 0; i < 3; i++) u.boot(false);
            u.androidSettingsToggle(false); // another op change re-runs the mirror
            check(u.both("0") && u.grants == 1, "key 0 survives reboots: " + String.join("+", keys));
        }
        // Partial 1/0 is never promoted to 1/1; Android 17 keeps one op, so it settles at 0/0.
        Device partial = new Device().boot(false);
        partial.writeKey(STRUCTURE, "1");
        partial.writeKey(SCREENSHOT, "0");
        partial.boot(false);
        check("0".equals(partial.screenshot()) && "0".equals(partial.structure()), "partial 1/0 never becomes 1");

        // 4. The mirror's own late 0 notifications must not undo an ON: first boot's initial sync,
        // and a user switching it on in Android Settings while the mirror's 0 writes are still queued.
        Device race = new Device();
        race.holder = null; race.mirror(); // writes 0/0, queues key callbacks
        race.holder = TAKU; race.mirror(); // grants: op ALLOWED, queues another mirror
        race.settle();
        check(race.both("1") && race.opEnabled(), "late mirror notifications do not revoke the default");
        race.androidSettingsToggle(false);
        race.pending.add(race::keysChanged); // stale notification of the mirror's own 0
        race.pending.add(race::keysChanged);
        race.setUidMode(ALLOWED); // user turns it on; its mirror runs after the stale callbacks
        race.settle();
        check(race.both("1") && race.opEnabled(), "stale 0 notifications do not revoke a user's ON");

        // 5. Existing data (OTA, or keys already written by an older build) is never changed.
        Device ota = new Device();
        ota.secure.put(STRUCTURE, "0"); ota.secure.put(SCREENSHOT, "0");
        ota.boot(true);
        check(ota.both("0") && ota.grants == 0, "OTA onto 0/0 keeps 0/0");
        ota.boot(false);
        check(ota.both("0") && ota.grants == 0, "and stays kept afterwards");
        Device older = new Device();
        older.secure.put(SCREENSHOT, "0");
        older.boot(false);
        check(older.both("0") && older.grants == 0, "a key written before this build is kept");
        Device on = new Device();
        on.secure.put(STRUCTURE, "1"); on.secure.put(SCREENSHOT, "1"); on.uidModes.put(TAKU, ALLOWED);
        on.boot(true);
        check(on.both("1") && on.grants == 0, "an existing explicit ON is left alone");

        // 6. Non-Taku product: stock Android behaviour.
        Device stock = new Device();
        stock.product = "";
        stock.boot(false);
        check(stock.both("0") && stock.grants == 0
                && !stock.secure.containsKey(TakuAssistContextPolicy.STATE_KEY), "stock product untouched");
        stock.uidModes.put(TAKU, ALLOWED); stock.mirror(); stock.writeKey(SCREENSHOT, "0");
        check(stock.opEnabled(), "stock product: keys do not drive the op");

        System.out.println("Assist context policy: " + checks + " assertions passed");
    }
}
