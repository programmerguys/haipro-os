/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island;

import com.haipro.live.policy.ParamsView;
import com.haipro.live.policy.PolicyTable;
import com.haipro.live.shell.ShellLivePolicy;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Who may call which island provider operation. Pure rules; Android identity lookups live in
 * IslandProvider. Agents and ADB (UID 0/1000/2000), SystemUI itself and platform-signed packages
 * are trusted. Ordinary third-party apps may only learn whether their own package can publish,
 * unless the App Permission Center grants them {@code taku.control}. That grant reaches only the
 * activities the caller's own UID published: other apps' activities are invisible to it and cannot
 * be operated, so it can never fire another app's action or send a {@code RemoteInput} reply on
 * its behalf. {@code collapse} names no activity, so it folds the open card only when the caller
 * published it. {@code next}, which moves between every app's capsule, island settings and the
 * publisher allow-list stay with trusted callers.
 *
 * <p>Live-OS (C1): the four method-name sets are the {@code systemui.island.access} params table
 * (comma-separated lists), hot-swappable through the policy bus. The built-in values are the sets this
 * class had in code; the lists are parsed once per table and cached by its identity.
 */
public final class IslandAccessPolicy {
    public enum Tier { PUBLIC, CONTROL, GLOBAL, ADMIN }

    public static final String CONTROL_SCOPE = "taku.control";
    public static final String DENIED = "permission_denied";
    public static final String NOT_FOUND = "not_found";
    /** Scope of a trusted caller: every activity. Any other scope is the caller's own UID. */
    public static final int ALL_ACTIVITIES = -1;

    static final ShellLivePolicy.Port ACCESS = ShellLivePolicy.port("systemui.island.access");

    /**
     * The four sets of one table. {@code public}: anyone may call (canShowIsland only for its own
     * package). {@code global}: act on whichever activity the island presents, whoever published it.
     * {@code admin}: island settings and the allow-list. {@code targeted}: name one activity by key; a
     * scoped caller must have published it.
     */
    private static final class Sets {
        final PolicyTable table;
        final Set<String> publicSet, global, admin, targeted;

        Sets(PolicyTable table) {
            this.table = table;
            ParamsView values = ShellLivePolicy.Port.paramsOf(table);
            publicSet = split(values.text("public"));
            global = split(values.text("global"));
            admin = split(values.text("admin"));
            targeted = split(values.text("targeted"));
        }
    }

    private static volatile Sets sets;

    private IslandAccessPolicy() {}

    private static Sets sets() {
        PolicyTable t = ACCESS.table();
        Sets s = sets;
        if (s == null || s.table != t) {
            s = new Sets(t);
            sets = s;
        }
        return s;
    }

    /** A comma-separated list of names; spaces and empty items are ignored. */
    static Set<String> split(String csv) {
        Set<String> out = new HashSet<>();
        for (String item : csv.split(",")) {
            String name = item.trim();
            if (!name.isEmpty()) out.add(name);
        }
        return Collections.unmodifiableSet(out);
    }

    /** Unknown names fall into CONTROL so an untrusted caller learns nothing about them. */
    public static Tier tier(String method) {
        if (method == null) return Tier.CONTROL;
        Sets s = sets();
        if (s.publicSet.contains(method)) return Tier.PUBLIC;
        if (s.global.contains(method)) return Tier.GLOBAL;
        if (s.admin.contains(method)) return Tier.ADMIN;
        return Tier.CONTROL;
    }

    public static boolean targeted(String method) {
        return method != null && sets().targeted.contains(method);
    }

    /** The activities a caller may read and operate: all of them, or only its own UID's. */
    public static int scope(boolean trusted, int callerUid) {
        return trusted ? ALL_ACTIVITIES : callerUid;
    }

    /** Whether an activity published by {@code ownerUid} is within {@code scope}. */
    public static boolean owns(int scope, int ownerUid) {
        return scope == ALL_ACTIVITIES || scope == ownerUid;
    }

    /**
     * A targeted operation on one activity. Another app's activity answers exactly like a missing
     * one, so a scoped caller cannot probe which keys exist.
     *
     * @param ownerUid publishing UID of the addressed activity, or null when there is none
     * @return null when allowed, else the error code returned to the caller
     */
    public static String target(int scope, Integer ownerUid) {
        return ownerUid != null && owns(scope, ownerUid) ? null : NOT_FOUND;
    }

    /**
     * {@code collapse} folds the expanded card into its capsule. A trusted caller may always ask
     * (with no card open it does nothing); a scoped caller only while the open card is its own.
     * No card and another app's card answer alike, so the refusal does not reveal which it is.
     *
     * @param cardOwnerUid publishing UID of the expanded card, or null when no card is open
     * @return null when allowed, else the error code returned to the caller
     */
    public static String collapse(int scope, Integer cardOwnerUid) {
        if (scope == ALL_ACTIVITIES) return null;
        return cardOwnerUid != null && scope == cardOwnerUid ? null : DENIED;
    }

    public static boolean trustedUid(int uid, int selfUid) {
        return uid == 0 || uid == 1000 || uid == 2000 || uid == selfUid;
    }

    /** Whether the App Permission Center must be consulted for this call. */
    public static boolean needsGrant(String method, boolean trusted) {
        return !trusted && tier(method) == Tier.CONTROL;
    }

    /**
     * @param ownPackage for canShowIsland: the queried package belongs to the caller's UID
     * @return null when allowed, else the error code returned to the caller
     */
    public static String decide(String method, boolean trusted, boolean controlGranted, boolean ownPackage) {
        if (trusted) return null;
        switch (tier(method)) {
            case PUBLIC:
                return !"canShowIsland".equals(method) || ownPackage ? null : DENIED;
            case CONTROL:
                return controlGranted ? null : DENIED;
            default:
                return DENIED;
        }
    }
}
