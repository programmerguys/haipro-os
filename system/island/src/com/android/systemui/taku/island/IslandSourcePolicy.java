/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island;

import com.haipro.live.shell.ShellLivePolicy;
import java.util.HashMap;
import java.util.Map;

/**
 * Pure classification rules; inputs come from Android notification fields/roles, never Taku JSON.
 * Live-OS (C1): the {@code systemui.island.source-category} decision table. Built in, in order: a
 * CallStyle from the dialer, the app's own calls or the system is a call; category {@code call} from the
 * dialer that is ongoing or full-screen is a call; category {@code alarm} that is full-screen is an alarm,
 * an ongoing countdown one a timer, any other ongoing one an alarm; an ongoing {@code stopwatch} is a
 * timer; anything else is not a system source (null).
 */
public final class IslandSourcePolicy {
    static final ShellLivePolicy.Port CATEGORY = ShellLivePolicy.port("systemui.island.source-category");

    private IslandSourcePolicy() {}
    public static String category(String category, boolean callStyle, boolean system, boolean dialer,
            boolean ownCalls, boolean ongoing, boolean fullScreen, boolean countdown) {
        Map<String, Object> in = new HashMap<>(16);
        if (category != null) in.put("category", category);
        in.put("callStyle", callStyle);
        in.put("system", system);
        in.put("dialer", dialer);
        in.put("ownCalls", ownCalls);
        in.put("ongoing", ongoing);
        in.put("fullScreen", fullScreen);
        in.put("countdown", countdown);
        String out = CATEGORY.decide(in);
        return "none".equals(out) ? null : out;
    }
}
