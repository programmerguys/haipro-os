package org.agentos.lab;

import org.json.*;
import java.io.*;
import java.util.*;

/**
 * The main assistant's model: one Gemini model served by {@code agy acp} (Antigravity CLI) with the
 * user's own subscription. Separate from Codex's native protocol and conversation history; Codex is
 * kept only to read and continue the conversations it already owns.
 */
final class ModelConnection {
    // Not final: host tests point these at a temporary directory.
    static File ROOT = new File("/data/local/agentos/acp");
    static File SETTINGS = new File(ROOT, "connection.json");

    static JSONObject settings() throws Exception { return ModelConnectionFile.read(SETTINGS); }

    /** Always {@code agy_acp}: the one runtime for new conversations. */
    static String mode() { return ModelConnectionFile.AGY; }

    /** New conversations go to {@code agy acp} directly (always). */
    static boolean agyDefault() { return true; }

    /** The assistant's Gemini model, or the default one when the record cannot be read. */
    static String model() {
        try { return settings().getString("model"); } catch (Exception unreadable) { return AgyAcpPolicy.DEFAULT_MODEL; }
    }

    static JSONObject read() throws Exception {
        JSONObject result = settings();
        result.put("agy", AgyAcpChat.connectionView());
        return result;
    }

    static boolean busy() {
        if (CodexAppServer.currentRequest != null || !NativeBridge.calls.isEmpty() || AgyAcpChat.anyRunning()) return true;
        try (CleanupWork.Held bridgeHeld = NativeBridge.lock()) {
            for (JSONObject state : NativeBridge.state.values())
                if (!state.optString("activeTurnId").isEmpty()) return true;
        }
        File[] pending = TaskBroker.TASKS.listFiles();
        if (pending != null) for (File task : pending)
            if (new File(task, "ready").exists() && !new File(task, "done").exists()) return true;
        return false;
    }

    static JSONObject control(JSONObject params) throws Exception {
        switch (params.optString("action", "read")) {
            case "read": return read();
            // Mode and model only, without an agy status, for overview screens.
            case "settings": return settings();
            case "select":
                String mode = params.optString("mode", ModelConnectionFile.AGY);
                if (!ModelConnectionFile.AGY.equals(mode)) throw new IOException("Unknown model connection");
                if (busy()) throw new IOException("Tasks are still running or queued. Switch models after they finish.");
                JSONObject next = ModelConnectionFile.next(AgyAcpChat.prepareUse(params.optString("model")));
                write(next);
                AgentAccount.refreshRequested = true;
                return next;
            default: throw new IOException("Unknown model connection operation");
        }
    }

    static void write(JSONObject next)throws Exception{ModelConnectionFile.write(SETTINGS,next);}

    /** Codex's command line: the legacy reader of the conversations it owns (signed-in ChatGPT account). */
    static List<String> command() {
        ArrayList<String> command = new ArrayList<>(Arrays.asList("/system_ext/bin/codex", "app-server"));
        // Codex counts the main session in: one main session and up to ten sub-agents, as many as
        // there can be dedicated screens.
        command.addAll(Arrays.asList("-c", "features.multi_agent_v2.max_concurrent_threads_per_session=11"));
        return command;
    }
}
