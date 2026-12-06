package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import org.json.JSONObject;

/** connection.json: agy_acp is saved atomically with its raw model id, and the Magpie scene binding survives for fallback. */
public final class ModelConnectionTest {
    private static int checks;
    private static void check(boolean ok, String what) { checks++; if (!ok) throw new AssertionError(what); }
    private static JSONObject stored() throws Exception { return new JSONObject(new String(Files.readAllBytes(ModelConnection.SETTINGS.toPath()), "UTF-8")); }

    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("agy-connection").toFile();
        ModelConnection.ROOT = root;
        ModelConnection.SETTINGS = new File(root, "connection.json");

        check(ModelConnection.settings().getString("mode").equals("openai") && ModelConnection.mode().equals("openai") && !ModelConnection.agyDefault(), "absent record is openai");

        // A user on Magpie with a bound assistant scene.
        MagpieSettings.scenes.put("assistant", "group/route-assistant");
        ModelConnectionFile.write(ModelConnection.SETTINGS, new JSONObject().put("mode", "magpie"));
        check(ModelConnection.settings().getString("model").equals("group/route-assistant"), "magpie reads its scene binding");

        // Switch to direct agy while Codex runs the user's Magpie conversations.
        CodexAppServer.shared = new CodexAppServer();
        JSONObject next = ModelConnection.control(new JSONObject().put("action", "select").put("mode", "agy_acp").put("model", "gemini-4-pro"));
        check(next.getString("mode").equals("agy_acp") && next.getString("model").equals("gemini-4-pro"), "select answers the new connection");
        JSONObject file = stored();
        check(file.length() == 3 && file.getString("mode").equals("agy_acp") && file.getString("model").equals("gemini-4-pro"), "connection.json holds mode and the raw agy model id: " + file);
        // P1: Codex keeps the Magpie route for the conversations it owns; they are never moved to ChatGPT.
        check(file.getString("codex").equals("magpie") && ModelConnection.codexRoute().equals("magpie"), "Codex route kept as Magpie: " + file);
        check(ModelConnection.local() && ModelConnection.codexModel().equals("group/route-assistant"), "Codex still runs through Magpie with the assistant scene");
        java.util.List<String> magpieCommand = ModelConnection.command();
        String joined = String.join(" ", magpieCommand);
        check(joined.contains("model_provider=\"magpie\"") && joined.contains("model=\"group/route-assistant\"") && joined.contains("model_providers.magpie.base_url"),
                "a Codex restart in agy mode still injects the Magpie provider and model: " + magpieCommand);
        check(!joined.contains("gemini"), "the agy model never reaches Codex: " + magpieCommand);
        check(CodexAppServer.closes == 0 && CodexAppServer.shared != null, "switching new conversations to agy does not restart Codex");
        // Re-selecting agy (another model) keeps the route.
        ModelConnection.control(new JSONObject().put("action", "select").put("mode", "agy_acp").put("model", "gemini-3.8-flash"));
        check(stored().getString("codex").equals("magpie") && ModelConnection.local(), "agy → agy keeps the Codex route");
        ModelConnection.control(new JSONObject().put("action", "select").put("mode", "agy_acp").put("model", "gemini-4-pro"));
        CodexAppServer.shared = null;
        file = stored();
        // The overview snapshot: mode and model only, never the Magpie catalog.
        JSONObject summary = ModelConnection.control(new JSONObject().put("action", "settings"));
        check(summary.getString("mode").equals("agy_acp") && summary.getString("model").equals("gemini-4-pro") && !summary.has("models") && !summary.has("running") && !summary.has("agy"),
                "settings action reads no Magpie catalog: " + summary);
        check(!new File(root, "connection.json.tmp").exists(), "no temporary file left behind");
        check(MagpieSettings.binds.isEmpty(), "the Magpie assistant scene was not rebound");
        check(MagpieSettings.scene("assistant").equals("group/route-assistant"), "the Magpie assistant scene binding is preserved");
        check(ModelConnection.agyDefault() && ModelConnection.mode().equals("agy_acp"), "agy is the default for new conversations");
        check(ModelConnection.settings().getString("model").equals("gemini-4-pro"), "settings read back the agy model");
        check(stored().equals(file) || stored().toString().equals(file.toString()), "reading never rewrites an agy record");
        check(CodexAppServer.closes == 0, "no Codex runtime was running to close");
        check(AgentAccount.refreshRequested, "account status refresh requested");
        // A user who was on ChatGPT: Codex stays on ChatGPT, with no Magpie options.
        ModelConnectionFile.write(ModelConnection.SETTINGS, new JSONObject().put("mode", "openai"));
        ModelConnection.control(new JSONObject().put("action", "select").put("mode", "agy_acp").put("model", "gemini-4-pro"));
        check(stored().getString("codex").equals("openai") && !ModelConnection.local() && ModelConnection.codexModel().isEmpty(), "ChatGPT user: Codex route openai");
        java.util.List<String> command = ModelConnection.command();
        check(!String.join(" ", command).contains("magpie"), "Codex is not pointed at Magpie for a ChatGPT user: " + command);
        // Records written before the route was kept: a bound Magpie scene means Codex was on Magpie.
        ModelConnectionFile.write(ModelConnection.SETTINGS, new JSONObject().put("mode", "agy_acp").put("model", "gemini-4-pro"));
        check(ModelConnection.codexRoute().equals("magpie"), "legacy agy record with a bound Magpie scene keeps Codex on Magpie");
        MagpieSettings.scenes.remove("assistant");
        check(ModelConnection.codexRoute().equals("openai"), "legacy agy record without a Magpie scene: openai");
        MagpieSettings.scenes.put("assistant", "group/route-assistant");
        ModelConnectionFile.write(ModelConnection.SETTINGS, new JSONObject().put("mode", "agy_acp").put("model", "gemini-4-pro").put("codex", "codeassist"));
        try { ModelConnection.settings(); throw new AssertionError("bad codex route"); }
        catch (IOException expected) { check(expected.getMessage().startsWith("Invalid model connection"), "an unknown Codex route is refused"); }
        try { ModelConnectionFile.next("agy_acp", "gemini-4-pro", "agy_acp"); throw new AssertionError("agy as codex route"); }
        catch (IOException expected) { check(true, "Codex cannot be routed to agy"); }
        ModelConnectionFile.write(ModelConnection.SETTINGS, file);

        // Empty model: the default agy model (resolved by the agy lane) is stored, never an empty one.
        ModelConnection.control(new JSONObject().put("action", "select").put("mode", "agy_acp").put("model", ""));
        check(stored().getString("model").equals("gemini-3.8-flash"), "default agy model stored");

        // Refusals leave the record untouched.
        String before = stored().toString();
        try { ModelConnection.control(new JSONObject().put("action", "select").put("mode", "agy_acp").put("model", "gpt-5")); throw new AssertionError("unknown model"); }
        catch (IOException expected) { check(expected.getMessage().equals("AGY_MODEL_UNAVAILABLE"), "unknown agy model refused"); }
        AgyAcpChat.running = true;
        try { ModelConnection.control(new JSONObject().put("action", "select").put("mode", "openai")); throw new AssertionError("busy"); }
        catch (IOException expected) { check(expected.getMessage().startsWith("Tasks are still running"), "a running agy turn blocks switching"); }
        AgyAcpChat.running = false;
        try { ModelConnection.control(new JSONObject().put("action", "select").put("mode", "codeassist")); throw new AssertionError("unknown mode"); }
        catch (IOException expected) { check(expected.getMessage().equals("Unknown model connection"), "unknown mode refused"); }
        check(stored().toString().equals(before), "refused selects never write");

        // Back to ChatGPT: the Magpie scene is still there for a later switch back to Magpie.
        ModelConnection.control(new JSONObject().put("action", "select").put("mode", "openai"));
        check(stored().toString().equals("{\"mode\":\"openai\"}"), "openai record");
        ModelConnectionFile.write(ModelConnection.SETTINGS, new JSONObject().put("mode", "magpie"));
        check(ModelConnection.settings().getString("model").equals("group/route-assistant"), "Magpie fallback restores the original route");

        // File rules.
        try { ModelConnectionFile.next("agy_acp", "bad model!"); throw new AssertionError("invalid id"); }
        catch (IOException expected) { check(true, "invalid agy model id refused"); }
        ModelConnectionFile.write(ModelConnection.SETTINGS, new JSONObject().put("mode", "agy_acp"));
        try { ModelConnection.settings(); throw new AssertionError("agy without model"); }
        catch (IOException expected) { check(expected.getMessage().startsWith("Invalid model connection"), "agy record without a model is invalid"); }
        check(ModelConnection.mode().equals("openai") && !ModelConnection.agyDefault(), "an unreadable record never routes new conversations to agy");
        System.out.println("ModelConnectionTest: " + checks + " checks passed");
    }
}
