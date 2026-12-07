package org.agentos.lab;

import org.json.JSONObject;

/**
 * Host adapter for the conversation list's activity record. The reply projection only notifies it;
 * its own behaviour is covered by test-thread-activity-host.sh against the production class.
 */
final class ThreadActivity {
    static boolean hasName(JSONObject thread) { return thread != null && !thread.optString("name").isEmpty(); }
    static void event(String method, JSONObject params, boolean named, long now, String reply) { }
    static boolean replyPending(String thread) { return false; }
    static void restoreReply(String thread, String reply) { }
    static JSONObject fields(String thread, JSONObject row) { return row; }
    static void forget(String thread) { }
}
