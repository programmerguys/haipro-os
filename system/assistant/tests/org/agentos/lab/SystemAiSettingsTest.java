package org.agentos.lab;
import org.json.*;
import java.util.*;
public final class SystemAiSettingsTest {
 static final class Store implements SystemAiSettings.Store {
  final Map<String,String> values=new HashMap<>();
  public String get(String key){return values.get(key);}
  public void put(String key,String value){values.put(key,value);}
  public void delete(String key){values.remove(key);}
  public Map<String,String> list(){return new HashMap<>(values);}
 }
 static void check(boolean value){if(!value)throw new AssertionError();}
 public static void main(String[] args)throws Exception{
  Store store=new Store();JSONObject legacy=AiPolicy.defaults().put("enabled",false).put("textModel","old/text").put("imageModel","old/image");legacy.getJSONObject("apps").put("org.example.app",true);
  SystemAiSettings.migrate(store,legacy);
  check(!SystemAiSettings.read(store).getBoolean("enabled"));check(SystemAiSettings.read(store).getJSONObject("apps").getBoolean("org.example.app"));
  check(!SystemAiSettings.read(store).has("textModel")&&!SystemAiSettings.read(store).has("imageModel"));
  SystemAiSettings.writePatch(store,new JSONObject().put("apps",new JSONObject().put("memory",false)));check(!SystemAiSettings.read(store).getJSONObject("apps").getBoolean("memory"));
  // Scenes: a Gemini model per scene, else the assistant's model; older routing values are ignored.
  Store scenes=new Store();
  scenes.put(SystemAiSettings.CONFIG,"{\"groups\":[{\"id\":\"g\"}],\"scenes\":{\"memory.text\":\"group/g\",\"screen\":\"gemini-3.8-flash\"}}");
  check(SystemAiSettings.binding(scenes,"memory","text","gemini-4-neon").equals("gemini-4-neon"));
  check(SystemAiSettings.binding(scenes,"org.agentos.assistant","image","x").equals("gemini-3.8-flash"));
  check(SystemAiSettings.binding(scenes,"org.agentos.notebook","image","x").equals("gemini-3.8-flash"));
  long before=SystemAiSettings.read(scenes).getLong("revision");
  SystemAiSettings.bindScene(scenes,"memory.text","gemini-4-neon");
  check(SystemAiSettings.binding(scenes,"memory","text","x").equals("gemini-4-neon"));
  check(before!=SystemAiSettings.read(scenes).getLong("revision"));
  check(!new JSONObject(scenes.get(SystemAiSettings.CONFIG)).has("groups"));
  SystemAiSettings.bindScene(scenes,"memory.text","");check(!SystemAiSettings.scenes(scenes).has("memory.text"));
  try{SystemAiSettings.bindScene(scenes,"memory.text","group/g");throw new AssertionError("group accepted");}catch(IllegalArgumentException expected){}
  try{SystemAiSettings.bindScene(scenes,"../x","gemini-4-neon");throw new AssertionError("bad scene accepted");}catch(IllegalArgumentException expected){}
  check(SystemAiSettings.scene("ime","image").equals("ime.vision")&&SystemAiSettings.scene("agent-ui","text").equals("agent-ui.text"));
  JSONObject uiOff=AiPolicy.update(AiPolicy.defaults(),new JSONObject().put("apps",new JSONObject().put("agent-ui",false)),new JSONArray());SystemAiSettings.writePatch(scenes,new JSONObject().put("apps",uiOff.getJSONObject("apps")));check(!SystemAiSettings.read(scenes).getJSONObject("apps").getBoolean("agent-ui"));
  notebookPolicy();
  System.out.println("PASS SystemAiSettingsTest: switches, Gemini scene bindings and Notebook AI defaults");
 }

 static void notebookPolicy()throws Exception{
  String notebook="org.agentos.notebook";
  Store store=new Store();
  check(SystemAiSettings.read(store).getJSONObject("apps").getBoolean(notebook));
  AiPolicy.allowed(SystemAiSettings.read(store),notebook);

  SystemAiSettings.writePatch(store,new JSONObject().put("enabled",false));
  check(!SystemAiSettings.read(store).getBoolean("enabled"));
  rejectsNotebook(store,notebook);

  SystemAiSettings.writePatch(store,new JSONObject().put("enabled",true)
    .put("apps",new JSONObject().put(notebook,false)));
  check(!SystemAiSettings.read(store).getJSONObject("apps").getBoolean(notebook));
  rejectsNotebook(store,notebook);
 }

 static void rejectsNotebook(Store store,String notebook)throws Exception{
  JSONObject settings=SystemAiSettings.read(store);
  try{AiPolicy.allowed(settings,notebook);}catch(SecurityException expected){return;}
  throw new AssertionError("Notebook AI should be paused");
 }
}
