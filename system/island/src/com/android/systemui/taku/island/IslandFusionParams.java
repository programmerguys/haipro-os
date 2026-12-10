/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island;

import com.haipro.live.policy.ParamsView;
import com.haipro.live.policy.PolicyTable;
import com.haipro.live.shell.ShellLivePolicy;

/**
 * The {@code systemui.island.fusion.params} policy port (FM-C1; the port and its built-in table come from FM-0):
 * {@code nativeLine} turns the island-native line and hint on (and with them the {@code fusion-line/1} and
 * {@code fusion-hint/1} capabilities Taku Agent reads), {@code idlePlate} the optional idle plate; the rest override
 * token geometry and timing. The built-in table equals the tokens, so an unset port draws exactly the board.
 *
 * <p>Read once per layout pass and per table, never per frame: {@link #current} compares the active table's identity
 * (one volatile read) and parses a new table once.
 */
public final class IslandFusionParams {
    public static final String PORT = "systemui.island.fusion.params";
    static final ShellLivePolicy.Port FUSION = ShellLivePolicy.port(PORT);

    public final boolean nativeLine, idlePlate;
    public final float lineWidthDp, lineHeightDp, lineOffsetDp;
    public final long sweepMs, doneFlashMs, morphMs;
    final PolicyTable table;

    IslandFusionParams(PolicyTable table) {
        this.table = table;
        ParamsView v = ShellLivePolicy.Port.paramsOf(table);
        nativeLine = v.bool("nativeLine");
        idlePlate = v.bool("idlePlate");
        lineWidthDp = (float) v.number("lineWidthDp");
        lineHeightDp = (float) v.number("lineHeightDp");
        lineOffsetDp = (float) v.number("lineOffsetDp");
        sweepMs = (long) v.number("sweepMs");
        doneFlashMs = (long) v.number("doneFlashMs");
        morphMs = (long) v.number("morphMs");
    }

    private static volatile IslandFusionParams cached;

    /** The values of the port's active table (the built-in one until SystemUI's policy host attaches). */
    public static IslandFusionParams current() {
        PolicyTable t = FUSION.table();
        IslandFusionParams c = cached;
        if (c == null || c.table != t) {
            c = new IslandFusionParams(t);
            cached = c;
        }
        return c;
    }

    /**
     * Writes the overrides into {@code spec} (whose other fields hold the tokens). The flash keeps its token
     * proportion: the hold is 55 % of {@code doneFlashMs}, as 550 of 1000 ms.
     */
    public IslandFusionGeometry.Spec apply(IslandFusionGeometry.Spec spec) {
        float hold = spec.flashMs > 0 ? (float) spec.flashHoldMs / spec.flashMs : 0.55f;
        spec.lineWidth = lineWidthDp;
        spec.lineHeight = lineHeightDp;
        spec.lineRadius = lineHeightDp / 2;
        spec.lineOffsetY = lineOffsetDp;
        // The halo's centre stays 1 dp below the line's centre (contract 2.4): 15 + 1 + 1 = 17 with the tokens.
        spec.haloOffsetY = lineOffsetDp + lineHeightDp / 2 + 1;
        spec.sweepMs = sweepMs;
        spec.flashMs = doneFlashMs;
        spec.flashHoldMs = Math.round(doneFlashMs * hold);
        spec.morphMs = morphMs;
        return spec;
    }
}
