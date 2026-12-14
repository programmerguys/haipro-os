// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant

import org.json.JSONObject

/** Run with MirrorActivity.kt compiled against the existing Assistant classes and Android SDK. */
fun main() {
    val key = "mirrorIntervalMs"
    val status = JSONObject()
    check(mirrorFrameIntervalMs(status) == 200L)
    check(mirrorFrameIntervalMs(status.put(key, 80)) == 80L)
    check(mirrorFrameIntervalMs(status.put(key, 123L)) == 123L)
    check(mirrorFrameIntervalMs(status.put(key, 200)) == 200L)
    for (invalid in listOf(79, 201, Long.MAX_VALUE, 4294967376L, "80", 98.5, 100.0, true, JSONObject.NULL)) {
        check(mirrorFrameIntervalMs(status.put(key, invalid)) == 200L) { "Unexpected interval for $invalid" }
    }
    check(mirrorFrameIntervalMs(JSONObject("""{"mirrorIntervalMs":95}""")) == 95L)
    check(mirrorFrameIntervalMs(JSONObject("""{"other":{"mirrorIntervalMs":95}}""")) == 200L)
    println("PASS mirror polling interval")
}
