// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import org.json.JSONObject;

/** Host-test stand-in with the real signature (the real class needs a phone); FusionSavedTest never calls it. */
final class NotebookBridge {
    private NotebookBridge() {}
    static JSONObject provider(int user, String method, JSONObject args) throws Exception {
        throw new java.io.IOException("NOTEBOOK_UNAVAILABLE");
    }
}
