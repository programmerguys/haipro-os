// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import org.json.JSONObject;

/** Host-test stand-in: only the Persistence interface HaiproStateFile implements (the real bus pulls in the event engine). */
final class ProactiveEventBus {
    private ProactiveEventBus() {}
    interface Persistence {
        JSONObject load() throws Exception;
        void save(JSONObject state) throws Exception;
    }
}
