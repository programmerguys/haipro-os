// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import org.json.JSONArray;

/** Host-test stand-in with the real signatures; FusionSavedTest never calls it. */
final class AgyOneShot {
    private AgyOneShot() {}
    static boolean ready() { return false; }
    static String complete(String model, String instructions, JSONArray content, long timeoutMillis) throws Exception {
        throw new java.io.IOException("AGY_AGENT_ERROR");
    }
}
