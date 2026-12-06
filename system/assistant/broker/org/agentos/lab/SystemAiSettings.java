package org.agentos.lab;

import org.json.*;
import java.util.*;

/**
 * System AI settings in Settings.Global (the Settings provider atomically replaces each value): the
 * master and audio switches, per-app switches, and which Gemini model each scene uses. A scene with
 * no model (or a value written by an older build that is not a model id) follows the assistant's
 * Gemini model.
 */
final class SystemAiSettings {
 static final String ENABLED="taku_ai_enabled", AUDIO_ENABLED="taku_ai_audio_enabled", APP="taku_ai_app_";
 interface Store { String get(String key)throws Exception; void put(String key,String value)throws Exception; void delete(String key)throws Exception; Map<String,String> list()throws Exception; }
 /** Shared JSON value: {@code {"version":2,"scenes":{"<scene>":"<model id>"},"updated_at":…,"updated_by":…}}. */
 static final String CONFIG="taku_system_ai_config";
 static boolean bool(String raw,boolean fallback)throws Exception{
  if(raw==null)return fallback;
  if(raw.equals("1")||raw.equals("true"))return true;
  if(raw.equals("0")||raw.equals("false"))return false;
  throw new IllegalArgumentException("Invalid system AI toggle format");
 }
 /** Settings saved by the first file-based release: switches only. */
 static void migrate(Store store,JSONObject old)throws Exception{
  putMissing(store,ENABLED,old.getBoolean("enabled")?"1":"0");
  JSONObject apps=old.getJSONObject("apps");for(String app:AiPolicy.keys(apps)){AiPolicy.requireApp(app);putMissing(store,APP+app,apps.getBoolean(app)?"1":"0");}
 }
 static void putMissing(Store store,String key,String value)throws Exception{if(store.get(key)==null)store.put(key,value);}

 static boolean validScene(String scene){return scene!=null&&scene.matches("[A-Za-z0-9_.-]{1,128}");}

 /** Every scene with an explicit Gemini model. Legacy routing values (not model ids) are left out. */
 static JSONObject scenes(Store store)throws Exception{
  String raw=store.get(CONFIG);JSONObject result=new JSONObject();
  if(raw==null)return result;
  JSONObject stored;try{stored=new JSONObject(raw).optJSONObject("scenes");}catch(JSONException damaged){return result;}
  if(stored==null)return result;
  for(String scene:AiPolicy.keys(stored)){String model=stored.optString(scene);if(validScene(scene)&&AgyAcpPolicy.validModel(model))result.put(scene,model);}
  return result;
 }
 /** Binds [scene] to [model]; an empty [model] makes it follow the assistant's model again. */
 static JSONObject bindScene(Store store,String scene,String model)throws Exception{
  if(!validScene(scene))throw new IllegalArgumentException("INVALID_SCENE");
  if(model==null)model="";
  if(!model.isEmpty()&&!AgyAcpPolicy.validModel(model))throw new IllegalArgumentException("INVALID_MODEL");
  JSONObject scenes=scenes(store);
  if(model.isEmpty())scenes.remove(scene);else scenes.put(scene,model);
  store.put(CONFIG,new JSONObject().put("version",2).put("scenes",scenes).put("updated_at",System.currentTimeMillis()).put("updated_by","taku").toString());
  return scenes;
 }
 /** The scene id an app's role reads, as the settings screens name it. */
 static String scene(String app,String role){
  if("image".equals(role)){
   if("ime".equals(app))return "ime.vision";
   if("org.agentos.assistant".equals(app))return "screen";
   if("org.agentos.notebook".equals(app))return "org.agentos.notebook.filing";
  }
  return app+"."+role;
 }
 /** The model [app]'s [role] uses: its scene's model, else [fallback] (the assistant's model). */
 static String binding(Store store,String app,String role,String fallback)throws Exception{
  JSONObject scenes=scenes(store);
  String model=scenes.optString(scene(app,role),"");
  if(model.isEmpty()&&"image".equals(role))model=scenes.optString("screen","");
  return model.isEmpty()?fallback:model;
 }

 static JSONObject read(Store store)throws Exception{
  Map<String,String> values=store.list();JSONObject defaults=AiPolicy.defaults(),apps=defaults.getJSONObject("apps");
  for(Map.Entry<String,String> e:values.entrySet())if(e.getKey().startsWith(APP)){
   String app=e.getKey().substring(APP.length());AiPolicy.requireApp(app);apps.put(app,bool(e.getValue(),false));
  }
  JSONObject scenes=scenes(store);
  JSONObject result=defaults.put("enabled",bool(values.get(ENABLED),true)).put("audioEnabled",bool(values.get(AUDIO_ENABLED),true)).put("apps",apps).put("scenes",scenes);
  // Compatibility token for in-flight consumers; never stored or used as a write version.
  List<String> keys=new ArrayList<>(AiPolicy.keys(apps));Collections.sort(keys);StringBuilder snapshot=new StringBuilder().append(result.getBoolean("enabled")).append('\0').append("audio=").append(result.getBoolean("audioEnabled"));
  for(String key:keys)snapshot.append('\0').append(key).append('=').append(apps.getBoolean(key));
  List<String> bound=new ArrayList<>(AiPolicy.keys(scenes));Collections.sort(bound);
  for(String scene:bound)snapshot.append('\0').append("scene:").append(scene).append('=').append(scenes.getString(scene));
  byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest(snapshot.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
  return result.put("revision",java.nio.ByteBuffer.wrap(digest).getLong() & Long.MAX_VALUE);
 }
 static void writePatch(Store store,JSONObject patch)throws Exception{
  if(patch.has("enabled"))store.put(ENABLED,patch.getBoolean("enabled")?"1":"0");
  if(patch.has("audioEnabled"))store.put(AUDIO_ENABLED,patch.getBoolean("audioEnabled")?"1":"0");
  if(patch.has("apps")){JSONObject apps=patch.getJSONObject("apps");for(String app:AiPolicy.keys(apps)){AiPolicy.requireApp(app);store.put(APP+app,apps.getBoolean(app)?"1":"0");}}
 }
}
