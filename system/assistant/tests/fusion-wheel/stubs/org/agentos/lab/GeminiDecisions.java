// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import org.json.JSONObject;

/** Host-test stand-in with the real signature; FusionWheelTest stands its own model in and never calls it. */
final class GeminiDecisions {
    private GeminiDecisions() {}
    static JSONObject answer(String model, Object state, JSONObject questions) throws Exception {
        throw new java.io.IOException("AGY_AGENT_ERROR");
    }
}
