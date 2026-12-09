package org.agentos.lab;

import org.json.JSONObject;

/** MemoryContext's production provider (the on-device memory service); the four-way run never reaches it. */
final class MemoryBridge {
    static JSONObject provider(String method, JSONObject params) throws Exception { throw new IllegalStateException("MEMORY_UNAVAILABLE"); }
}
