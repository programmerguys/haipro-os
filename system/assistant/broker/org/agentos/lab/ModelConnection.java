package org.agentos.lab;

import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Device connection settings, separate from Codex's native protocol and conversation history. */
final class ModelConnection {
    // Not final: host tests point these at a temporary directory.
    static File ROOT = new File("/data/local/agentos/magpie");
    static File SETTINGS = new File(ROOT, "connection.json");
    static final String BASE = "http://127.0.0.1:3425/v1";
    static final String WORKER_BASE = MagpieWorkerRelay.BASE_URL;
    private static String installedVersion;

    static String version() {
        if (installedVersion == null) try {
            String output = TaskBroker.command("/system_ext/bin/magpie", "--version").trim();
            installedVersion = output.matches("magpie [0-9.]+") ? output.substring(7) : "Unknown version";
        } catch (Exception unavailable) { return "Not installed"; }
        return installedVersion;
    }

    static JSONObject settings() throws Exception {
        JSONObject value = ModelConnectionFile.read(SETTINGS);
        String mode = value.getString("mode");
        if (mode.equals(ModelConnectionFile.AGY)) {
            // Records from before the Codex route was kept: a bound Magpie assistant scene means Codex was
            // on Magpie, and its conversations must not be moved to the ChatGPT account.
            String codex = value.optString("codex", "");
            if (codex.isEmpty()) codex = MagpieSettings.scene("assistant").isEmpty() ? ModelConnectionFile.OPENAI : ModelConnectionFile.MAGPIE;
            return new JSONObject().put("mode", mode).put("model", value.getString("model")).put("codex", codex);
        }
        // Legacy records kept the Magpie model here; it now lives in the Magpie assistant scene.
        String old=value.optString("model","");
        if(mode.equals("magpie")&&!old.isEmpty()) MagpieSettings.bindModel("assistant",old,false);
        if(value.has("model")){value.remove("model");write(value);}
        value.put("model",mode.equals("magpie")?MagpieSettings.scene("assistant"):"");
        return value;
    }

    /**
     * The route Codex runs on: the mode itself for {@code openai}/{@code magpie}; in {@code agy_acp},
     * the route kept for the conversations Codex already owns.
     */
    static String codexRoute() throws Exception {
        JSONObject value = settings();
        String mode = value.getString("mode");
        return mode.equals(ModelConnectionFile.AGY) ? value.getString("codex") : mode;
    }

    /** Codex runs through local Magpie (its conversations, the memory scene's gateway). */
    static boolean local() throws Exception { return codexRoute().equals(ModelConnectionFile.MAGPIE); }

    /** The model Codex is started with on Magpie: the Magpie assistant scene binding; empty otherwise. */
    static String codexModel() throws Exception { return local() ? MagpieSettings.scene("assistant") : ""; }

    /** The default connection mode; {@code openai} when the record cannot be read. */
    static String mode() { try { return settings().getString("mode"); } catch (Exception unreadable) { return ModelConnectionFile.OPENAI; } }

    /** New conversations go to {@code agy acp} directly. */
    static boolean agyDefault() { return ModelConnectionFile.AGY.equals(mode()); }

    static JSONArray catalog() throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(BASE + "/codex/models")
                .openConnection(Proxy.NO_PROXY);
        connection.setConnectTimeout(1500);
        connection.setReadTimeout(4000);
        connection.setRequestProperty("Authorization", MagpieGatewayAuth.bearerHeader(ROOT));
        connection.setRequestProperty("User-Agent", "taku-android/1");
        try {
            if (connection.getResponseCode() != 200) throw new IOException("Local Magpie is not ready");
            try (InputStream in = connection.getInputStream()) {
                JSONObject response = new JSONObject(NativeBridge.read(in, 1048576));
                JSONArray models = response.optJSONArray("models");
                if (models == null) throw new IOException("Invalid Magpie model catalog format");
                return models;
            }
        } finally { connection.disconnect(); }
    }

    static JSONArray publicModels(JSONArray catalog) throws Exception {
        JSONArray models = new JSONArray();
        for (int i = 0; i < catalog.length(); i++) {
            JSONObject model = catalog.getJSONObject(i);
            String id = model.optString("slug");
            if (!id.isEmpty()) models.put(new JSONObject().put("id", id)
                    .put("name", model.optString("display_name", id)));
        }
        return models;
    }

    static JSONObject read() throws Exception {
        JSONObject result = settings();
        try {
            JSONArray models = publicModels(catalog());
            result.put("running", true).put("models", models)
                    .put("message", models.length() == 0 ? "Service started. Add a model service first." : "Local gateway is ready");
        } catch (Exception unavailable) {
            result.put("running", false).put("models", new JSONArray())
                    .put("message", "Local Magpie is temporarily unavailable. Refresh later.");
        }
        result.put("version", version());
        // The direct Gemini lane never involves Magpie: its own cached status, for listing and switching.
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
            // Mode and model only: no Magpie catalog request and no agy status, for overview screens.
            case "settings": return settings();
            case "manage":
                File key = new File(ROOT, "web.key");
                if (!key.isFile()) throw new IOException("Local Magpie has not started");
                String token = TaskBroker.read(key).trim();
                if (!token.matches("[a-f0-9]{64}")) throw new IOException("The Magpie management endpoint is not ready");
                // Only the UID-scoped memory socket returns this URL; never queue/project it.
                return new JSONObject().put("url", "http://127.0.0.1:3430/?k=" + token);
            case "select":
                if (busy()) throw new IOException("Tasks are still running or queued. Switch model connections after they finish.");
                String mode = params.getString("mode"), model = params.optString("model");
                if (!ModelConnectionFile.MODES.contains(mode)) throw new IOException("Unknown model connection");
                if (mode.equals(ModelConnectionFile.AGY)) {
                    // Direct agy: the Magpie assistant scene stays bound as it is, for switching back.
                    model = AgyAcpChat.prepareUse(model);
                    // Codex keeps its current route for the conversations it owns; it is not restarted,
                    // because nothing about how it runs changes.
                    JSONObject next = ModelConnectionFile.next(mode, model, codexRoute());
                    write(next);
                    AgentAccount.refreshRequested = true;
                    return next;
                }
                if (mode.equals("magpie")) {
                    JSONArray models = publicModels(catalog());
                    boolean found = false;
                    for (int i = 0; i < models.length(); i++)
                        found |= model.equals(models.getJSONObject(i).getString("id"));
                    if (!found) throw new IOException("Add a model service first, then select a model or routing group from the catalog.");
                } else model = "";
                if(mode.equals("magpie")) model=MagpieSettings.bindModel("assistant",model,true);
                JSONObject next = new JSONObject().put("mode", mode).put("model", model);
                write(new JSONObject().put("mode",mode));
                if (CodexAppServer.shared != null) { CodexAppServer.shared.close(); CodexAppServer.shared = null; }
                AgentAccount.refreshRequested = true;
                return next;
            default: throw new IOException("Unknown model connection operation");
        }
    }

    static void write(JSONObject next)throws Exception{ModelConnectionFile.write(SETTINGS,next);}

    static List<String> command() throws Exception {
        ArrayList<String> command = new ArrayList<>(Arrays.asList("/system_ext/bin/codex", "app-server"));
        // Codex counts the main session in: one main session and up to ten sub-agents, as many as
        // there can be dedicated screens.
        command.addAll(Arrays.asList("-c", "features.multi_agent_v2.max_concurrent_threads_per_session=11"));
        if (local()) {
            String model = codexModel();
            if(model.isEmpty())throw new IOException("Configure a routing group for the main assistant scene");
            option(command, "model_provider", "magpie");
            option(command, "model", model);
            option(command, "model_providers.magpie.name", "Magpie · Local");
            option(command, "model_providers.magpie.base_url", WORKER_BASE);
            option(command, "model_providers.magpie.model_catalog_url", WORKER_BASE + "/codex/models");
            option(command, "model_providers.magpie.wire_api", "responses");
            option(command, "model_providers.magpie.env_key", "TAKU_MAGPIE_WORKER_TOKEN");
            command.addAll(Arrays.asList("-c", "model_providers.magpie.requires_openai_auth=false",
                    "-c", "model_providers.magpie.supports_websockets=false"));
        }
        return command;
    }

    private static void option(List<String> command, String key, String value) {
        command.add("-c"); command.add(key + "=" + JSONObject.quote(value).replace("\\/", "/"));
    }
}
