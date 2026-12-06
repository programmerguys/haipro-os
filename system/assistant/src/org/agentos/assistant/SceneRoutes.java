package org.agentos.assistant;

import android.content.Context;
import android.provider.Settings;
import org.json.*;

/**
 * Scene → Gemini model bindings, the shared selection the Broker reads (Settings.Global
 * {@code taku_system_ai_config}, {@code scenes}). An empty value follows the assistant's model; a
 * value from an older build that is not a model id reads as empty.
 */
final class SceneRoutes {
 static final String CONFIG="taku_system_ai_config";
 private static final String MODEL="[A-Za-z0-9][A-Za-z0-9._-]{0,127}";
 static String get(Context context,String scene)throws Exception{
  return scene(Settings.Global.getString(context.getContentResolver(),CONFIG),scene);
 }
 static String scene(String rawConfig,String scene)throws Exception{
  if(rawConfig==null)return "";
  JSONObject scenes=new JSONObject(rawConfig).optJSONObject("scenes");
  String model=scenes==null?"":scenes.optString(scene,"");
  return model.matches(MODEL)?model:"";
 }
 static String bind(Context context,String scene,String model,boolean overwrite)throws Exception{
  String raw=Settings.Global.getString(context.getContentResolver(),CONFIG);
  JSONObject config=raw==null?new JSONObject():new JSONObject(raw);
  String result=bind(config,scene,model,overwrite);
  if(raw!=null&&!raw.equals(Settings.Global.getString(context.getContentResolver(),CONFIG)))throw new IllegalStateException("Configuration changed. Retry");
  if(!Settings.Global.putString(context.getContentResolver(),CONFIG,config.toString()))throw new IllegalStateException("Could not save scene binding");
  return result;
 }
 /** Binds [scene] to the Gemini [model] in [config] (kept: other scenes); returns the scene's model afterwards. */
 static String bind(JSONObject config,String scene,String model,boolean overwrite)throws Exception{
  if(!model.matches(MODEL))throw new IllegalArgumentException("INVALID_MODEL");
  JSONObject stored=config.optJSONObject("scenes"),scenes=new JSONObject();
  if(stored!=null)for(java.util.Iterator<String> it=stored.keys();it.hasNext();){String key=it.next();String value=stored.optString(key);if(value.matches(MODEL))scenes.put(key,value);}
  if(overwrite||!scenes.has(scene))scenes.put(scene,model);
  config.remove("groups");config.remove("providers");config.remove("models");
  config.put("version",2).put("scenes",scenes).put("updated_at",System.currentTimeMillis()).put("updated_by","taku");
  return scenes.getString(scene);
 }
}
