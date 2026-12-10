// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import org.json.JSONObject;

/**
 * Fusion group {@code sidekey} (FM-2, contract §3.3): the side key's press / release edges for "release to send".
 *
 * <ul>
 *   <li>{@code fusion/sidekey/state}: {@code {available, down, downAt, upAt, edge, devices, reason, now}}.</li>
 *   <li>{@code fusion/sidekey/arm}: Home calls it when a long press opened the ask bar. An unavailable watch probes
 *       the input devices again (at most once per {@link #REARM_INTERVAL_MS}); the answer is the state, plus
 *       {@code rearmed}.</li>
 * </ul>
 *
 * The feed section {@code sidekey} is the same {@code {down, downAt, upAt, edge}}, or {@code null} while the key
 * cannot be read; every edge publishes it at once ({@link FusionFeed#touch}). Hook {@code sidekey.state} gives other
 * groups the state by name.
 */
final class FusionSideKeyActions implements FusionActions.Group {
    static final long REARM_INTERVAL_MS = 30_000;
    private final FusionSideKeyWatch watch;

    FusionSideKeyActions() { this(new FusionSideKeyWatch()); }

    FusionSideKeyActions(FusionSideKeyWatch watch) { this.watch = watch; }

    @Override
    public void start(FusionFeed feed) {
        watch.onChange(() -> feed.touch(FusionFeed.SIDEKEY));
        feed.register(FusionFeed.SIDEKEY, watch::section);
        FusionActions.hook("sidekey.state", spec -> watch.state());
        // Reads one small /proc file and starts the blocked readers: nothing slow on the start thread.
        watch.start();
    }

    @Override
    public JSONObject control(String action, JSONObject spec, String callerConversationId) throws Exception {
        switch (action) {
            case "fusion/sidekey/state":
                return watch.state();
            case "fusion/sidekey/arm": {
                boolean rearmed = watch.rearm(REARM_INTERVAL_MS);
                return watch.state().put("rearmed", rearmed);
            }
            default:
                throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        }
    }

    FusionSideKeyWatch watch() { return watch; }
}
