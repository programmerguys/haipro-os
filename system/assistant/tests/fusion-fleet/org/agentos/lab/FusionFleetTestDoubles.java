// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import org.json.JSONObject;

/** The memory service MemoryContext names; HaiPro's delegate records never reach it (see test-fusion-fleet-host.sh). */
final class MemoryBridge {
    private MemoryBridge() {}
    static JSONObject provider(String method, JSONObject params) throws Exception { throw new AssertionError("no memory service in host tests"); }
}
