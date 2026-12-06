package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import org.json.JSONObject;

/** connection.json: one agy_acp record with its raw Gemini model id, saved atomically; older records read as the default. */
public final class ModelConnectionTest {
    private static int checks;
    private static void check(boolean ok, String what) { checks++; if (!ok) throw new AssertionError(what); }
    private static JSONObject stored() throws Exception { return new JSONObject(new String(Files.readAllBytes(ModelConnection.SETTINGS.toPath()), "UTF-8")); }

    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("agy-connection").toFile();
        ModelConnection.ROOT = root;
        ModelConnection.SETTINGS = new File(root, "connection.json");

        JSONObject absent = ModelConnection.settings();
        check(absent.getString("mode").equals("agy_acp") && absent.getString("model").equals(AgyAcpPolicy.DEFAULT_MODEL), "absent record is the default Gemini model: " + absent);
        check(ModelConnection.mode().equals("agy_acp") && ModelConnection.agyDefault() && ModelConnection.model().equals("gemini-4-neon"), "agy is the only runtime");

        // Records from older builds (other modes) land on the default model without a manual step.
        for (String mode : new String[]{"openai", "gateway", "codeassist"}) {
            ModelConnectionFile.write(ModelConnection.SETTINGS, new JSONObject().put("mode", mode).put("model", "group/route-assistant"));
            check(ModelConnection.settings().getString("model").equals(AgyAcpPolicy.DEFAULT_MODEL), "an older " + mode + " record reads as the default model");
        }

        JSONObject next = ModelConnection.control(new JSONObject().put("action", "select").put("model", "gemini-4-pro"));
        check(next.getString("mode").equals("agy_acp") && next.getString("model").equals("gemini-4-pro"), "select answers the new model");
        JSONObject file = stored();
        check(file.length() == 2 && file.getString("mode").equals("agy_acp") && file.getString("model").equals("gemini-4-pro"), "connection.json holds mode and the raw model id: " + file);
        check(ModelConnection.control(new JSONObject().put("action", "select").put("mode", "agy_acp").put("model", "gemini-3.8-flash")).getString("model").equals("gemini-3.8-flash"), "an explicit agy_acp mode is accepted");
        ModelConnection.control(new JSONObject().put("action", "select").put("model", "gemini-4-pro"));
        file = stored();
        JSONObject summary = ModelConnection.control(new JSONObject().put("action", "settings"));
        check(summary.getString("mode").equals("agy_acp") && summary.getString("model").equals("gemini-4-pro") && !summary.has("agy"), "settings action reads no agy status: " + summary);
        JSONObject read = ModelConnection.control(new JSONObject().put("action", "read"));
        check(read.getJSONObject("agy").getString("state").equals("ready"), "read carries the agy view");
        check(!new File(root, "connection.json.tmp").exists(), "no temporary file left behind");
        check(stored().toString().equals(file.toString()), "reading never rewrites the record");
        check(AgentAccount.refreshRequested, "account status refresh requested");
        java.util.List<String> command = ModelConnection.command();
        check(command.get(0).equals("/system_ext/bin/codex") && !String.join(" ", command).contains("model_provider"), "Codex (legacy reader) gets no extra provider: " + command);

        // Empty model: the default agy model (resolved by the agy lane) is stored, never an empty one.
        ModelConnection.control(new JSONObject().put("action", "select").put("model", ""));
        check(stored().getString("model").equals("gemini-3.8-flash"), "default agy model stored");

        // Refusals leave the record untouched.
        String before = stored().toString();
        try { ModelConnection.control(new JSONObject().put("action", "select").put("model", "gpt-5")); throw new AssertionError("unknown model"); }
        catch (IOException expected) { check(expected.getMessage().equals("AGY_MODEL_UNAVAILABLE"), "unknown agy model refused"); }
        AgyAcpChat.running = true;
        try { ModelConnection.control(new JSONObject().put("action", "select").put("model", "gemini-4-pro")); throw new AssertionError("busy"); }
        catch (IOException expected) { check(expected.getMessage().startsWith("Tasks are still running"), "a running agy turn blocks switching"); }
        AgyAcpChat.running = false;
        for (String mode : new String[]{"openai", "gateway"}) {
            try { ModelConnection.control(new JSONObject().put("action", "select").put("mode", mode)); throw new AssertionError("other mode"); }
            catch (IOException expected) { check(expected.getMessage().equals("Unknown model connection"), mode + " is no longer a connection"); }
        }
        try { ModelConnection.control(new JSONObject().put("action", "manage")); throw new AssertionError("manage"); }
        catch (IOException expected) { check(expected.getMessage().equals("Unknown model connection operation"), "no management console"); }
        check(stored().toString().equals(before), "refused selects never write");

        // File rules.
        try { ModelConnectionFile.next("bad model!"); throw new AssertionError("invalid id"); }
        catch (IOException expected) { check(true, "invalid agy model id refused"); }
        ModelConnectionFile.write(ModelConnection.SETTINGS, new JSONObject().put("mode", "agy_acp"));
        try { ModelConnection.settings(); throw new AssertionError("agy without model"); }
        catch (IOException expected) { check(expected.getMessage().startsWith("Invalid model connection"), "agy record without a model is invalid"); }
        check(ModelConnection.model().equals(AgyAcpPolicy.DEFAULT_MODEL), "an unreadable record falls back to the default model");
        System.out.println("ModelConnectionTest: " + checks + " checks passed");
    }
}
