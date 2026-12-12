// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import org.json.JSONObject;

/**
 * The phone's signals for {@code livemorph/*} ({@link LiveMorphActions}). Loaded by name so host tests of the family
 * compile without Android or the HaiPro control.
 *
 * <ul>
 *   <li>Island: an {@code am broadcast --async} with an explicit component to TakuAgent's {@code LiveMorphReceiver}
 *       (bridge/livemorph/), which posts or cancels the scene's {@code taku.island.v2} activity; SystemUI is the only
 *       island presenter. The receiver is exported only behind {@code android.permission.DUMP} (root, shell and the
 *       platform hold it; an ordinary app cannot reach it), the same guard as the escape hatch and the live hosts'
 *       automation receiver. {@link BroadcastNotifier#deliver} keeps the call bounded and pipe-free.</li>
 *   <li>Wake: one {@code livemorph} event into the ambient hub ({@code ambient/ingest}); the owner's rules, quiet hours,
 *       cooldown and hourly budget decide whether it starts a (read-only) turn or rides along as context.</li>
 * </ul>
 */
final class LiveMorphSignals implements LiveMorphActions.Signals {
    static final String ACTION = "org.agentos.agent.livemorph.ISLAND";
    static final String COMPONENT = "org.agentos.agent/org.agentos.agent.bridge.livemorph.LiveMorphReceiver";
    static final String EXTRA_OP = "op";
    static final String EXTRA_MORPH = "morph";

    LiveMorphSignals() {}

    static String[] islandBroadcast(String op, String morphJson) {
        return new String[] {
            "/system/bin/am", "broadcast", "--async",
            "-a", ACTION,
            "-n", COMPONENT,
            "--es", EXTRA_OP, op,
            "--es", EXTRA_MORPH, morphJson,
        };
    }

    @Override
    public boolean island(String op, JSONObject morph) {
        return BroadcastNotifier.deliver(BroadcastNotifier.TIMEOUT_MS, islandBroadcast(op, morph == null ? "{}" : morph.toString()));
    }

    @Override
    public JSONObject receipt() throws Exception {
        byte[] raw = LivePolicyHosts.platform().readNoFollow(LiveDataActions.DELIVERY_DIR + "/island-receipt.json", 1024);
        return raw == null || raw.length > 1024 ? null : new JSONObject(new String(raw, java.nio.charset.StandardCharsets.UTF_8));
    }

    @Override
    public JSONObject wake(JSONObject event) throws Exception {
        return HaiproControl.shared().control(new JSONObject().put("action", "ambient/ingest").put("event", event));
    }
}
