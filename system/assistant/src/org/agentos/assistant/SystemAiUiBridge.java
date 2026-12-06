package org.agentos.assistant;

import android.content.Context;
import android.content.Intent;
import android.provider.Settings;
import java.io.IOException;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Narrow UI adapter over the Broker's System AI settings (the same values the CLI reads): the master
 * switch, per-app switches and which Gemini model each scene uses ("" follows the assistant's model).
 */
final class SystemAiUiBridge {
  private static final String ASSIST_SCREENSHOTS = "assist_screenshot_enabled";
  private SystemAiUiBridge() {}
  private static JSONObject systemAi(String action) throws Exception {
    return NativeClient.exchange(new JSONObject().put("op", "systemAi").put("action", action));
  }
  private static JSONObject bind(String scene, String model) throws Exception {
    return NativeClient.exchange(new JSONObject().put("op", "systemAi").put("action", "bindScene")
        .put("scene", scene).put("model", model));
  }
  static synchronized JSONObject execute(Context c, String action, JSONObject input)
      throws Exception {
    switch (action) {
      case "readSystemAi": {
        JSONObject state = systemAi("read");
        return new JSONObject()
            .put("enabled", state.optBoolean("enabled"))
            .put("assistScreenshotsEnabled", Settings.Secure.getInt(c.getContentResolver(), ASSIST_SCREENSHOTS, 1) != 0)
            .put("apps", apps(c, state.getJSONObject("apps")))
            .put("usage", usage(state.optJSONArray("usage")))
            .put("audioAvailable", AudioEngine.available(c))
            .put("connected", state.optBoolean("connected"))
            .put("jevEnabled",
                c.getSharedPreferences("agent-settings", 0).getBoolean("jevEnabled", false))
            .put("models", state.optJSONArray("models") == null ? new JSONArray() : state.getJSONArray("models"))
            .put("scenes", state.optJSONObject("scenes") == null ? new JSONObject() : state.getJSONObject("scenes"))
            .put("defaultModel", state.optString("defaultModel"));
      }
      case "manageSystemAi":
        return manage(c, input);
      case "setSystemAi": {
        Object enabled = input.get("enabled");
        if (!(enabled instanceof Boolean))
          throw new IOException("INVALID_ENABLED");
        boolean previous = systemAi("read").getBoolean("enabled");
        NativeClient.exchange(new JSONObject()
                                  .put("op", "systemAi")
                                  .put("action", "configure")
                                  .put("patch", new JSONObject().put("enabled", enabled)));
        return receipt(
            new JSONObject().put("kind", "enabled").put("before", previous).put("after", enabled));
      }
      case "bindSystemAiModel": {
        String scene = input.getString("scene"), model = input.optString("model");
        if (!scene.matches("[A-Za-z0-9_.-]{1,128}") || model.length() > 128)
          throw new IOException("INVALID_SELECTION");
        JSONObject state = systemAi("read");
        if (!model.isEmpty()) {
          JSONArray catalog = state.optJSONArray("models");
          boolean listed = catalog == null || catalog.length() == 0;
          if (catalog != null)
            for (int i = 0; i < catalog.length(); i++)
              listed |= model.equals(catalog.getJSONObject(i).optString("id"));
          if (!listed) throw new IOException("MODEL_UNAVAILABLE");
        }
        JSONObject scenes = state.optJSONObject("scenes");
        String before = scenes == null ? "" : scenes.optString(scene, "");
        bind(scene, model);
        return receipt(new JSONObject()
                           .put("kind", "binding")
                           .put("scene", scene)
                           .put("before", before)
                           .put("after", model));
      }
      case "restoreSystemAi": {
        JSONObject undo = input.getJSONObject("undo");
        String kind = undo.getString("kind");
        if (kind.equals("enabled")) {
          boolean current = systemAi("read").getBoolean("enabled");
          if (current != undo.getBoolean("after"))
            throw new IOException("SETTINGS_CHANGED");
          NativeClient.exchange(
              new JSONObject()
                  .put("op", "systemAi")
                  .put("action", "configure")
                  .put("patch", new JSONObject().put("enabled", undo.getBoolean("before"))));
        } else if (kind.equals("binding")) {
          String scene = undo.getString("scene"), before = undo.getString("before"),
                 after = undo.getString("after");
          JSONObject scenes = systemAi("read").optJSONObject("scenes");
          if (!after.equals(scenes == null ? "" : scenes.optString(scene, "")))
            throw new IOException("SETTINGS_CHANGED");
          bind(scene, before);
        } else
          throw new IOException("INVALID_UNDO");
        return new JSONObject();
      }
      default:
        throw new IOException("UNSUPPORTED_ACTION");
    }
  }
  private static JSONArray apps(Context c, JSONObject permissions) throws Exception {
    java.util.List<String> ids = new java.util.ArrayList<>();
    for (java.util.Iterator<String> it = permissions.keys(); it.hasNext();) ids.add(it.next());
    java.util.Collections.sort(ids);
    JSONArray result = new JSONArray();
    for (String id : ids) {
      String name;
      switch (id) {
        case "ime": name = "Input method"; break;
        case "memory": name = "Memory"; break;
        case "agent-ui": name = "Agent UI cards"; break;
        default:
          try {
            name = c.getPackageManager().getApplicationLabel(
                c.getPackageManager().getApplicationInfo(id, 0)).toString();
          } catch (android.content.pm.PackageManager.NameNotFoundException missing) {
            name = id;
          }
      }
      result.put(new JSONObject().put("id", id).put("name", name)
          .put("enabled", permissions.getBoolean(id)));
    }
    return result;
  }
  private static JSONArray usage(JSONArray records) throws Exception {
    JSONArray result = new JSONArray();
    if (records != null) for (int i = 0; i < records.length(); i++) {
      JSONObject record = records.optJSONObject(i);
      if (record == null) continue;
      JSONObject visible = new JSONObject();
      for (String key : new String[]{"consumer", "model", "at", "elapsedMs", "status", "code"})
        if (record.has(key)) visible.put(key, record.get(key));
      result.put(visible);
    }
    return result;
  }
  private static void fields(JSONObject input, String... expected) throws IOException {
    if (input.length() != expected.length + 1) throw new IOException("INVALID_ARGUMENT");
    for (String field : expected)
      if (!input.has(field) || input.isNull(field)) throw new IOException("INVALID_ARGUMENT");
  }
  private static String string(JSONObject input, String key) throws Exception {
    Object value = input.opt(key);
    if (!(value instanceof String) || ((String) value).length() > 512)
      throw new IOException("INVALID_ARGUMENT");
    String text = (String) value;
    for (int i = 0; i < text.length(); i++)
      if (Character.isISOControl(text.charAt(i))) throw new IOException("INVALID_ARGUMENT");
    return text;
  }
  private static boolean bool(JSONObject input, String key) throws Exception {
    Object value = input.opt(key);
    if (!(value instanceof Boolean)) throw new IOException("INVALID_ARGUMENT");
    return (Boolean) value;
  }
  private static JSONObject manage(Context c, JSONObject input) throws Exception {
    String operation = string(input, "operation");
    switch (operation) {
      case "setApp": {
        fields(input, "app", "enabled");
        String app = string(input, "app");
        boolean enabled = bool(input, "enabled");
        JSONObject state = systemAi("read");
        if (!state.getJSONObject("apps").has(app)) throw new IOException("APP_NOT_FOUND");
        NativeClient.exchange(new JSONObject().put("op", "systemAi").put("action", "configure")
            .put("patch", new JSONObject().put("apps", new JSONObject().put(app, enabled))));
        return new JSONObject().put("app", app).put("enabled", enabled);
      }
      case "readConnection":
        fields(input);
        return ComposerOptions.readConnection(c);
      case "selectConnection": {
        fields(input, "mode", "model");
        String mode = string(input, "mode"), model = string(input, "model");
        if (!mode.equals("agy_acp") || model.isEmpty())
          throw new IOException("INVALID_CONNECTION");
        return ComposerOptions.switchConnection(c, mode, model);
      }
      case "readComposerScreenshots":
      case "setComposerScreenshots": {
        boolean write = operation.equals("setComposerScreenshots");
        if (write) fields(input, "enabled");
        else fields(input);
        synchronized (ComposerPreferences.class) {
          android.content.SharedPreferences prefs = c.getSharedPreferences("agent-settings", 0);
          if (write) {
            boolean enabled = bool(input, "enabled");
            boolean previous = prefs.getBoolean("includeScreenshot", false);
            if (!prefs.edit().putBoolean("includeScreenshot", enabled).commit()) {
              prefs.edit().putBoolean("includeScreenshot", previous).apply();
              throw new IOException("SETTINGS_WRITE_FAILED");
            }
          }
          // The power-key one-shot screenshot attaches to the overlay's next message regardless of
          // this switch; Android's assist_screenshot_enabled turns it off with every other capture.
          return new JSONObject().put("enabled", prefs.getBoolean("includeScreenshot", false))
              .put("invocationScreenshotPending", AssistantInvocationCapture.grantPending(c));
        }
      }
      case "setAssistScreenshots": {
        fields(input, "enabled");
        boolean enabled = bool(input, "enabled");
        if (!Settings.Secure.putInt(c.getContentResolver(), ASSIST_SCREENSHOTS, enabled ? 1 : 0))
          throw new IOException("SETTINGS_WRITE_FAILED");
        if (!enabled) AssistantInvocationCapture.clear();
        return new JSONObject().put("enabled", enabled);
      }
      case "readJev":
        fields(input);
        return jev(c, operation, false);
      case "setJev":
        fields(input, "enabled");
        return jev(c, operation, bool(input, "enabled"));
      case "testJev":
        fields(input);
        return jev(c, operation, false);
      case "openFeature": {
        fields(input, "feature");
        Intent intent;
        switch (string(input, "feature")) {
          case "audio": intent = AudioEngine.homeIntent(); break;
          case "ime": intent = new Intent().setClassName("org.agentos.inputmethod",
              "org.fcitx.fcitx5.android.input.ai.AiRepliesSettingsActivity"); break;
          case "memory": intent = new Intent().setClassName("org.agentos.memory",
              "org.agentos.memory.MemoryActivity").putExtra("page", "settings"); break;
          default: throw new IOException("INVALID_FEATURE");
        }
        try { c.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
        catch (android.content.ActivityNotFoundException unavailable) { throw new IOException("FEATURE_UNAVAILABLE"); }
        return new JSONObject();
      }
      default: throw new IOException("UNSUPPORTED_OPERATION");
    }
  }
  private static JSONObject jev(Context c, String operation, boolean enabled) throws Exception {
    java.util.concurrent.CompletableFuture<JSONObject> result = new java.util.concurrent.CompletableFuture<>();
    try (AgentRepository repository = new AgentRepository(c)) {
      AgentRepository.Callback<JSONObject> callback = new AgentRepository.Callback<JSONObject>() {
        public void ready(JSONObject value) { result.complete(value); }
        public void failed(String message) { result.completeExceptionally(new IOException(message)); }
      };
      if (operation.equals("readJev")) repository.jevConfig(callback);
      else if (operation.equals("testJev")) repository.testJev(callback);
      else repository.saveJevConfig(SceneRoutes.get(c, "jev"), enabled, new AgentRepository.Callback<Boolean>() {
        public void ready(Boolean value) {
          try { result.complete(new JSONObject().put("enabled", value)); }
          catch (Exception error) { result.completeExceptionally(error); }
        }
        public void failed(String message) { result.completeExceptionally(new IOException(message)); }
      });
      try {
        JSONObject value = result.get(90, java.util.concurrent.TimeUnit.SECONDS);
        return operation.equals("testJev") ? new JSONObject().put("connected", true) : value;
      } catch (java.util.concurrent.ExecutionException error) {
        throw new IOException(error.getCause().getMessage());
      }
    }
  }
  private static JSONObject receipt(JSONObject undo) throws Exception {
    return new JSONObject().put("undo", undo);
  }
}
