package org.agentos.lab;

import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;

final class ByokProviders {
    private static final String GEMINI_FILE = "gemini-live.json";
    private static final String FISH_FILE = "fish-audio.json";
    private final File directory;
    private final boolean notifyAudio;
    ByokProviders() { this(new File("/data/local/agentos/ai/credentials"), true); }
    ByokProviders(File directory) { this(directory, false); }
    private ByokProviders(File directory, boolean notifyAudio) {
        this.directory = directory; this.notifyAudio = notifyAudio;
    }

    synchronized JSONObject control(JSONObject request) throws Exception {
        String action = request.optString("action", "read");
        if (action.equals("read")) return status();
        if (action.equals("falSettings")) return falControl(new JSONObject().put("action", "read"));
        if (action.equals("selectFalModel")) return falControl(new JSONObject().put("action", action).put("model", request.opt("model")));
        String provider = request.optString("provider");
        if (!provider.equals("fal")) throw new IOException("Select fal");
        if (!action.equals("save") && !action.equals("remove"))
            throw new IOException("Unknown BYOK operation");
        JSONObject command = new JSONObject().put("action", action.equals("remove") ? "removeFalKey" : "saveFalKey");
        if (action.equals("save")) command.put("key", request.opt("key"));
        falControl(command);
        return status();
    }

    synchronized JSONObject falControl(JSONObject request) throws Exception {
        String action = request.optString("action");
        switch (action) {
            case "read": return falSettings();
            case "saveFalKey": {
                Object value = request.opt("key");
                if (!(value instanceof String)) throw new AudioConfigFailure("INVALID_ARGUMENT", "Enter one complete fal API Key");
                String key;
                try { key = validate((String)value); }
                catch (IOException invalid) { throw new AudioConfigFailure("INVALID_ARGUMENT", "Enter one complete fal API Key"); }
                store("fal.json", new JSONObject().put("key", key));
                break;
            }
            case "removeFalKey":
                Files.deleteIfExists(new File(directory, "fal.json").toPath());
                break;
            case "selectFalModel": {
                Object value = request.opt("model");
                if (!(value instanceof String) || !isFalModel((String)value))
                    throw new AudioConfigFailure("INVALID_ARGUMENT", "Select an available fal voice model");
                if (!falSettings().getBoolean("configured"))
                    throw new AudioConfigFailure("PROVIDER_NOT_CONFIGURED", "Add or save your fal Key again in Taku Audio");
                store("fal-model.json", new JSONObject().put("model", value));
                break;
            }
            default: throw new AudioConfigFailure("UNSUPPORTED_OPERATION", "Unknown fal settings operation");
        }
        if (notifyAudio) AudioConfigBridge.credentialsChanged();
        return falSettings();
    }

    synchronized void liveControl(JSONObject request) throws Exception {
        switch (request.getString("action")) {
            case "saveLiveKey": {
                String key;
                try { key = validate(request.getString("key")); }
                catch (IOException invalid) { throw new AudioConfigFailure("INVALID_ARGUMENT", "Enter one complete Gemini API key"); }
                store(GEMINI_FILE, new JSONObject().put("key", key));
                break;
            }
            case "removeLiveKey":
                if (!Files.deleteIfExists(new File(directory, GEMINI_FILE).toPath())) return;
                break;
            default: throw new AudioConfigFailure("UNSUPPORTED_OPERATION", "Unknown Gemini Live settings operation");
        }
        if (notifyAudio) AudioConfigBridge.credentialsChanged();
    }

    private String savedGeminiKey() throws Exception {
        File file = new File(directory, GEMINI_FILE);
        if (!file.exists()) return null;
        Object value = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)).get("key");
        if (!(value instanceof String)) throw new IOException("Invalid Gemini API key format");
        return validate((String)value);
    }

    JSONObject geminiSettings() throws JSONException {
        String key = null;
        boolean unreadable = false;
        try { key = savedGeminiKey(); }
        catch (Exception error) { unreadable = true; }
        return new JSONObject().put("configured", key != null)
                .put("masked", key == null ? JSONObject.NULL : masked(key))
                .put("error", unreadable ? "KEY_UNREADABLE" : JSONObject.NULL);
    }

    synchronized void fishControl(JSONObject request) throws Exception {
        switch (request.getString("action")) {
            case "saveFishKey": {
                String key;
                try { key = validate(request.getString("key")); }
                catch (IOException invalid) { throw new AudioConfigFailure("INVALID_ARGUMENT", "Enter one complete Fish Audio API key"); }
                store(FISH_FILE, new JSONObject().put("key", key));
                break;
            }
            case "removeFishKey":
                if (!Files.deleteIfExists(new File(directory, FISH_FILE).toPath())) return;
                break;
            default: throw new AudioConfigFailure("UNSUPPORTED_OPERATION", "Unknown Fish Audio settings operation");
        }
        if (notifyAudio) AudioConfigBridge.credentialsChanged();
    }

    private String savedFishKey() throws Exception {
        File file = new File(directory, FISH_FILE);
        if (!file.exists()) return null;
        Object value = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)).get("key");
        if (!(value instanceof String)) throw new IOException("Invalid Fish Audio API key format");
        return validate((String)value);
    }

    JSONObject fishSettings() throws JSONException {
        String key = null;
        boolean unreadable = false;
        try { key = savedFishKey(); }
        catch (Exception error) { unreadable = true; }
        return new JSONObject().put("configured", key != null)
                .put("masked", key == null ? JSONObject.NULL : masked(key))
                .put("error", unreadable ? "KEY_UNREADABLE" : JSONObject.NULL);
    }

    private static boolean isFalModel(String model) {
        return model.equals("kotoba") || model.equals("grok") || model.equals("whisper");
    }

    private static String masked(String key) {
        return key.length() > 8 ? "•••• " + key.substring(key.length() - 4) : "••••";
    }

    JSONObject status() throws Exception {
        JSONArray items = new JSONArray();
        File fal = new File(directory, "fal.json");
        if (fal.isFile()) {
            String key;
            try { key = new JSONObject(new String(Files.readAllBytes(fal.toPath()), StandardCharsets.UTF_8)).getString("key"); }
            catch (Exception e) { throw new IOException("The fal key cannot be read. Save it again in Taku Audio"); }
            items.put(summary("fal", "fal", "fal", "fal", key));
        }
        return new JSONObject().put("keys", items).put("falRealtimeAvailable", false);
    }
    JSONObject falSettings() throws Exception {
        File keyFile = new File(directory, "fal.json"), modelFile = new File(directory, "fal-model.json");
        // Read by the settings page and by every Audio Engine config snapshot: an unreadable
        // file must degrade to "not configured" (with a reason), never fail those reads.
        boolean configured = false;
        String masked = null, error = null;
        if (keyFile.isFile()) {
            try {
                JSONObject stored = new JSONObject(new String(Files.readAllBytes(keyFile.toPath()), StandardCharsets.UTF_8));
                Object value = stored.get("key");
                if (!(value instanceof String)) throw new IOException("Invalid fal Key format");
                String key = validate((String)value);
                configured = true;
                masked = masked(key);
            } catch (Exception unreadable) { error = "KEY_UNREADABLE"; }
        }
        String model = "kotoba";
        if (modelFile.isFile()) {
            try {
                String stored = new JSONObject(new String(Files.readAllBytes(modelFile.toPath()), StandardCharsets.UTF_8)).optString("model", "kotoba");
                if (isFalModel(stored)) model = stored;
                else if (error == null) error = "MODEL_UNREADABLE";
            } catch (Exception unreadable) { if (error == null) error = "MODEL_UNREADABLE"; }
        }
        JSONArray models = new JSONArray()
                .put(new JSONObject().put("id", "kotoba").put("name", "Kotoba STS"))
                .put(new JSONObject().put("id", "grok").put("name", "Grok Voice"))
                .put(new JSONObject().put("id", "whisper").put("name", "Whisper · Segmented captions"));
        return new JSONObject().put("configured", configured).put("masked", masked == null ? JSONObject.NULL : masked).put("model", model)
                .put("models", models).put("realtimeAvailable", false).put("error", error == null ? JSONObject.NULL : error);
    }
    /** Only the UID-verified engine configuration socket may return this object. */
    JSONObject falCredential() throws Exception {
        requireVoiceEnabled();
        File file = new File(directory, "fal.json");
        if (!file.isFile()) throw new AudioConfigFailure("PROVIDER_NOT_CONFIGURED", "Add a fal Key in Taku Audio");
        String key;
        try { key = validate(new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)).getString("key")); }
        catch (Exception unreadable) { throw new AudioConfigFailure("PROVIDER_NOT_CONFIGURED", "The fal Key cannot be read. Save it again in Taku Audio"); }
        return new JSONObject().put("key", key);
    }

    /** Used by the signed Audio Engine for Gemini Live sessions. */
    JSONObject liveCredential() throws Exception {
        requireVoiceEnabled();
        String key;
        try { key = savedGeminiKey(); }
        catch (Exception unreadable) { key = null; }
        if (key == null) throw new AudioConfigFailure("PROVIDER_NOT_CONFIGURED", "Add or save your Gemini API key again in Taku Audio");
        return new JSONObject().put("key", key);
    }

    /** Only the UID-verified Audio Engine socket may read the Fish Audio API key. */
    JSONObject fishCredential() throws Exception {
        requireVoiceEnabled();
        String key;
        try { key = savedFishKey(); }
        catch (Exception unreadable) { key = null; }
        if (key == null) throw new AudioConfigFailure("PROVIDER_NOT_CONFIGURED", "Add or save your Fish Audio API key in Taku Audio");
        return new JSONObject().put("key", key);
    }

    private static void requireVoiceEnabled() throws Exception {
        JSONObject config = SystemAi.config();
        if (!config.optBoolean("enabled") || !config.optBoolean("audioEnabled", true))
            throw new AudioConfigFailure("POLICY_REVOKED", "Voice features are paused");
    }
    private JSONObject summary(String provider, String id, String ref, String name, String key) throws Exception {
        return new JSONObject().put("provider", provider).put("id", id).put("ref", ref)
                .put("name", name).put("masked", masked(key));
    }
    static String validate(String value) throws IOException {
        String key = value.trim();
        if (key.isEmpty() || key.length() > 4096 || key.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c) || c == ','))
            throw new IOException("Enter one complete API Key without spaces or line breaks");
        return key;
    }
    private void store(String name, JSONObject value) throws Exception {
        Files.createDirectories(directory.toPath()); android.system.Os.chmod(directory.getPath(), 0700);
        File temp = new File(directory, name + ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(temp)) {
                android.system.Os.chmod(temp.getPath(), 0600);
                out.write(value.toString().getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            Files.move(temp.toPath(), new File(directory, name).toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp.toPath()); }
    }

}
