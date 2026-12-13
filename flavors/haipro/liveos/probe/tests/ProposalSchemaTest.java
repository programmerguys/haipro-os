// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import android.os.Build;
import org.json.JSONArray;
import org.json.JSONObject;

/** Inspect the built phone-tool surface without starting a session or model. */
public final class ProposalSchemaTest {
    public static void main(String[] args) throws Exception {
        if (!"ranchu".equals(Build.HARDWARE)) throw new AssertionError("AVD required");
        JSONArray published = AgyMcpServer.mcpTools(PhoneNativeTools.definitions());
        JSONObject found = null;
        for (int i=0; i<published.length(); i++) {
            JSONObject row = published.getJSONObject(i);
            if (!"live_ui".equals(row.opt("name"))) continue;
            if (found != null) throw new AssertionError("duplicate registration");
            found = row.getJSONObject("inputSchema");
        }
        if (found == null || found.getBoolean("additionalProperties")
                || !found.getJSONArray("required").toString().equals("[\"action\"]"))
            throw new AssertionError("live_ui schema");
        JSONObject props = found.getJSONObject("properties");
        if (props.has("threadId") || props.has("turnId") || props.has("callerConversationId"))
            throw new AssertionError("caller fields");
        JSONArray operations = props.getJSONObject("action").getJSONArray("enum");
        if (operations.length()!=8 || !operations.toString().contains("\"history\"")
                || !operations.toString().contains("\"undo\"") || !props.has("expectedRev") || !props.has("expectedBuildId")
                || !props.getJSONObject("files").getJSONObject("items")
                .getJSONObject("properties").has("test")) throw new AssertionError("incomplete schema");
        JSONObject response = PhoneNativeTools.execute(new JSONObject().put("tool","live_ui")
                .put("arguments",new JSONObject().put("action","status")));
        if (response.getBoolean("success") || !response.toString().contains("LIVE_UI_TURN_REQUIRED"))
            throw new AssertionError("unbound route");
        System.out.println(new JSONObject().put("scope","offline Android tool schema and unbound-call rejection")
                .put("registeredOnce",true).put("actions",operations).put("testSupported",true).put("unboundRefused",true));
    }
}
