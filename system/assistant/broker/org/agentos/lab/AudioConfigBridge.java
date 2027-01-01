// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import android.net.*;
import java.io.*;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

/** Root-owned settings subscription for the separately signed audio host. No credentials in snapshots. */
final class AudioConfigBridge {
 private static final Map<LocalSocket,BlockingQueue<String>> subscribers=new ConcurrentHashMap<>();
 private static final String GROK_LIVE_PROFILE="fal-grok";
 private static final String GEMINI_LIVE_PROFILE="gemini-live";
 static final String DEFAULT_LIVE_MODEL="gemini-live-1";
 static final List<String> LIVE_MODELS=List.of("gemini-live-1","gemini-4-live","gemini-3.8-live","gemini-3.8-live-extended-thinking");
 static final String DEFAULT_LIVE_VOICE="Zephyr";
 static final List<String> LIVE_VOICES=List.of("Zephyr","Kore","Puck","Aoede","Leda","Sulafat","Charon","Fenrir","Orus","Achernar");
 private static final java.util.regex.Pattern LIVE_MODEL_PATTERN=java.util.regex.Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
 private static final java.util.regex.Pattern LIVE_VOICE_PATTERN=java.util.regex.Pattern.compile("^[A-Za-z]{2,32}$");
 /** Live Talk's provider until the user picks one in Taku Audio; Grok Voice via fal stays selectable. */
 static final String DEFAULT_LIVE_PROFILE=GEMINI_LIVE_PROFILE;
 static final Set<String> LIVE_PROFILES=Set.of(GROK_LIVE_PROFILE,GEMINI_LIVE_PROFILE);
 static final String DEFAULT_FISH_MODEL="s2-pro";
 static final String DEFAULT_FISH_VOICE_ID="faccba1a8ac54016bcfc02761285e67f";
 private static final java.util.regex.Pattern FISH_MODEL_PATTERN=java.util.regex.Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
 private static final java.util.regex.Pattern FISH_VOICE_ID_PATTERN=java.util.regex.Pattern.compile("^[A-Za-z0-9_-]{4,64}$");
 private static final String[][] FISH_VOICES={
  {"NEIGHBOUR","温柔邻家","faccba1a8ac54016bcfc02761285e67f"},
  {"STUDENT","女大学生","5c353fdb312f4888836a9a5680099ef0"},
  {"HONG_KONG_DUB","经典港片配音","ef1550af3f524846ac0413c7934e572a"},
  {"RADIO_HOST","磁性电台女生","213197c413fa4f158ca451b093914428"},
  {"LIVELY","活力女声","bf6c479f5a384b8d857310030035824b"},
  {"TONY_LEUNG","无间道梁朝伟","5472806bfdbd48d3b10bc4a554b8b480"},
  {"ANDY_LAU","无间道刘德华","f323df466afd4a2cba08676f95b2ed66"},
 };
 private static boolean started;
 private static LocalServerSocket early;
 /** Takes the socket name before the user unlocks, so an app can't hold it first (see TaskBroker). */
 static synchronized void bindEarly()throws java.io.IOException { if(early==null&&!started)early=new LocalServerSocket("taku-audio-config"); }
 static synchronized void start()throws Exception {
  if(started)return;LocalServerSocket server=early!=null?early:new LocalServerSocket("taku-audio-config");early=null;started=true;
  Thread accept=new Thread(()->{while(true){LocalSocket socket;try{socket=server.accept();}catch(Exception e){break;}
   try{REQUESTS.execute(()->serve(socket));}catch(RejectedExecutionException busy){closeQuietly(socket);}}},"audio-config-listener");accept.setDaemon(true);accept.start();
 }
 /**
  * Any app can connect to the abstract socket, so connections are checked and answered by a small
  * bounded pool and refused when it is full, never by a thread each. Only the audio host passes
  * the check; its long-lived subscriptions get their own threads, at most [MAX_SUBSCRIPTIONS].
  */
 static final int REQUEST_WORKERS=4,REQUEST_QUEUE=16,MAX_SUBSCRIPTIONS=4;
 private static final ExecutorService REQUESTS=new ThreadPoolExecutor(REQUEST_WORKERS,REQUEST_WORKERS,0,TimeUnit.SECONDS,
  new ArrayBlockingQueue<>(REQUEST_QUEUE),r->{Thread t=new Thread(r,"audio-config-peer");t.setDaemon(true);return t;});
 static final Semaphore SUBSCRIPTIONS=new Semaphore(MAX_SUBSCRIPTIONS);
 private static void closeQuietly(LocalSocket socket){try{socket.close();}catch(IOException ignored){}}
 private static boolean trusted(int uid)throws Exception {
  Object pm=Class.forName("android.app.ActivityThread").getDeclaredMethod("getPackageManager").invoke(null);
  Class<?> api=Class.forName("android.content.pm.IPackageManager");
  String[] packages=(String[])api.getMethod("getPackagesForUid",int.class).invoke(pm,uid);
  if(packages==null||packages.length!=1||!packages[0].equals("org.agentos.audio"))return false;
  for(Method method:api.getMethods())if(method.getName().equals("checkUidSignatures")) {
   Object result=method.getParameterCount()==2?method.invoke(pm,uid,1000):method.invoke(pm,uid,1000,0);
   return ((Integer)result)==0;
  }
  return false;
 }
 private static JSONObject audioSettings()throws Exception {
  File file=new File(SystemAi.ROOT,"audio-settings.json");
  return file.isFile()?new JSONObject(TaskBroker.read(file)):new JSONObject().put("revision",0).put("profiles",new JSONObject());
 }
 private static final String DICTATION_SCOPE="assistant-entry";
 private static final Set<String> DICTATION_PROFILES=Set.of("zipformer","fal-whisper");
 private static final Set<String> DICTATION_LANGUAGES=Set.of("system","zh-CN","en-US");
 /** Raw saved scope map for the audio host; absent means defaults, a wrong shape is forwarded intact. */
 private static Object dictation(JSONObject settings){return settings.has("dictation")?settings.opt("dictation"):new JSONObject();}
 private static JSONObject dictationProfile(JSONObject request)throws Exception {
  Object primary=request.opt("primaryProfileId");
  if(!DICTATION_SCOPE.equals(request.optString("scope"))||!(primary instanceof String)||!DICTATION_PROFILES.contains(primary))
   throw new AudioConfigFailure("INVALID_ARGUMENT","Select an available home dictation backend and settings scope");
  Object rawFallback=request.opt("fallbackProfileId");
  if(!(rawFallback instanceof String)&&!JSONObject.NULL.equals(rawFallback))
   throw new AudioConfigFailure("INVALID_ARGUMENT","Select an available fallback backend");
  String fallback=rawFallback instanceof String?(String)rawFallback:null;
  if(fallback!=null&&(!DICTATION_PROFILES.contains(fallback)||fallback.equals(primary)))
   throw new AudioConfigFailure("INVALID_ARGUMENT","The fallback backend must differ from the primary backend");
  Object language=request.opt("language");
  if(!(language instanceof String)||!DICTATION_LANGUAGES.contains(language))
   throw new AudioConfigFailure("INVALID_ARGUMENT","Select an available recognition language");
  if("fal-whisper".equals(primary)||"fal-whisper".equals(fallback)) {
   JSONObject fal=NativeBridge.byok.falSettings();
   if(!fal.optBoolean("configured"))throw new AudioConfigFailure("PROVIDER_NOT_CONFIGURED","First add or save your fal Key again in Taku Audio");
  }
  return new JSONObject().put("primaryProfileId",primary).put("fallbackProfileId",fallback==null?JSONObject.NULL:fallback).put("language",language);
 }
 /** Same root monitor as reading writes; BYOK reads stay unsynchronized so no lock order reverses. */
 private static synchronized void writeDictation(JSONObject request,boolean reset)throws Exception {
  if(!DICTATION_SCOPE.equals(request.optString("scope")))
   throw new AudioConfigFailure("INVALID_ARGUMENT","Select an available home dictation settings scope");
  JSONObject current;
  try {current=audioSettings();current.getLong("revision");current.getJSONObject("profiles");}
  catch(Exception unreadable){throw new AudioConfigFailure("SETTINGS_UNREADABLE","Saved voice settings cannot be read; no configuration was changed");}
  Object existing=current.opt("dictation");
  JSONObject dictation;
  if(existing==null)dictation=new JSONObject();
  else if(existing instanceof JSONObject)dictation=(JSONObject)existing;
  else if(reset)throw new AudioConfigFailure("SETTINGS_UNREADABLE","Saved voice settings cannot be read; no configuration was changed");
  else dictation=new JSONObject();
  if(reset) {
   if(!dictation.has(DICTATION_SCOPE))return;
   dictation.remove(DICTATION_SCOPE);
  } else dictation.put(DICTATION_SCOPE,dictationProfile(request));
  current.put("dictation",dictation);
  current.put("revision",current.getLong("revision")+1);
  SystemAi.save(new File(SystemAi.ROOT,"audio-settings.json"),current);changed();
 }
 private static JSONObject readingProfile(JSONObject request,boolean reset)throws Exception {
  String language=request.getString("language");
  if(!Set.of("zh-CN","en-US").contains(language))throw new IOException("Select an available language");
  if(reset)return null;
  String voice=request.getString("voiceId");double speed=request.getDouble("speed");
  if(!voice.matches(java.util.regex.Pattern.quote(language)+"-local-[0-9]{1,3}")||!Double.isFinite(speed)||speed<.5||speed>2)throw new IOException("Select an available voice and speed");
  return new JSONObject().put("voiceId",voice).put("speed",speed);
 }
 private static synchronized void writeReading(String language,JSONObject profile)throws Exception {
  JSONObject current=audioSettings();
  if(profile==null)current.getJSONObject("profiles").remove(language);
  else current.getJSONObject("profiles").put(language,profile);
  current.put("revision",current.getLong("revision")+1);
  SystemAi.save(new File(SystemAi.ROOT,"audio-settings.json"),current);changed();
 }
 private static JSONObject configureReading(JSONObject request)throws Exception {
  JSONObject profile=readingProfile(request,request.optString("op").equals("resetReading"));
  writeReading(request.getString("language"),profile);return snapshot();
 }
 private static JSONObject liveSettings(JSONObject audio,JSONObject fal)throws Exception {
  Object profileId=audio.has("liveProfileId")?audio.opt("liveProfileId"):DEFAULT_LIVE_PROFILE;
  if(!(profileId instanceof String)||!LIVE_PROFILES.contains(profileId))
   throw new AudioConfigFailure("SETTINGS_UNREADABLE","Select the Live Talk provider again");
  JSONObject gemini=new JSONObject(NativeBridge.byok.geminiSettings().toString());
  String model=audio.opt("liveModel") instanceof String s&&LIVE_MODEL_PATTERN.matcher(s.trim().replaceFirst("^models/","")).matches()?s.trim().replaceFirst("^models/",""):DEFAULT_LIVE_MODEL;
  String voice=audio.has("liveVoice")&&audio.opt("liveVoice") instanceof String vs&&(vs.isEmpty()||LIVE_VOICE_PATTERN.matcher(vs).matches())?vs:DEFAULT_LIVE_VOICE;
  boolean proactive=audio.opt("liveProactive") instanceof Boolean pb?pb:true;
  boolean clearSpeech=audio.opt("liveClearSpeech") instanceof Boolean cb?cb:true;
  gemini.put("model",model).put("voice",voice).put("proactive",proactive).put("clearSpeech",clearSpeech)
   .put("models",new JSONArray(LIVE_MODELS)).put("voices",new JSONArray(LIVE_VOICES));
  boolean configured=(GEMINI_LIVE_PROFILE.equals(profileId)?gemini:fal).getBoolean("configured");
  return new JSONObject().put("profileId",profileId).put("configured",configured).put("gemini",gemini);
 }
 private static synchronized void writeLive(JSONObject request)throws Exception {
  JSONObject current;
  try {current=audioSettings();current.getLong("revision");current.getJSONObject("profiles");}
  catch(Exception unreadable){throw new AudioConfigFailure("SETTINGS_UNREADABLE","Saved voice settings cannot be read; no configuration was changed");}
  boolean changed=false;
  if(request.has("model")) {
   String normalized=request.getString("model").trim();
   if(normalized.startsWith("models/"))normalized=normalized.substring("models/".length());
   if(!LIVE_MODEL_PATTERN.matcher(normalized).matches())throw new AudioConfigFailure("INVALID_ARGUMENT","Select a valid Live model ID");
   current.put("liveModel",normalized);changed=true;
  }
  if(request.has("voice")) {
   String voice=request.getString("voice").trim();
   if(!voice.isEmpty()&&!LIVE_VOICE_PATTERN.matcher(voice).matches())throw new AudioConfigFailure("INVALID_ARGUMENT","Select a valid Live voice name");
   current.put("liveVoice",voice);changed=true;
  }
  if(request.has("proactive")) {
   current.put("liveProactive",request.getBoolean("proactive"));changed=true;
  }
  if(request.has("clearSpeech")) {
   current.put("liveClearSpeech",request.getBoolean("clearSpeech"));changed=true;
  }
  if(!changed)throw new AudioConfigFailure("INVALID_ARGUMENT","Specify at least one Live setting to update");
  current.put("revision",current.getLong("revision")+1);
  SystemAi.save(new File(SystemAi.ROOT,"audio-settings.json"),current);changed();
 }
 private static synchronized void selectLiveProvider(String profileId)throws Exception {
  if(!LIVE_PROFILES.contains(profileId))
   throw new AudioConfigFailure("INVALID_ARGUMENT","Select an available Live Talk provider");
  JSONObject current;
  try {current=audioSettings();current.getLong("revision");current.getJSONObject("profiles");}
  catch(Exception unreadable){throw new AudioConfigFailure("SETTINGS_UNREADABLE","Saved voice settings cannot be read; no configuration was changed");}
  Object previous=current.has("liveProfileId")?current.opt("liveProfileId"):DEFAULT_LIVE_PROFILE;
  if(profileId.equals(previous))return;
  current.put("liveProfileId",profileId).put("revision",current.getLong("revision")+1);
  SystemAi.save(new File(SystemAi.ROOT,"audio-settings.json"),current);changed();
 }
 private static String resolveFishVoiceId(String raw)throws Exception {
  String trimmed=raw==null?"":raw.trim();
  if(trimmed.isEmpty())return DEFAULT_FISH_VOICE_ID;
  for(String[] v:FISH_VOICES)if(v[0].equalsIgnoreCase(trimmed)||v[2].equals(trimmed))return v[2];
  if(!FISH_VOICE_ID_PATTERN.matcher(trimmed).matches())
   throw new AudioConfigFailure("INVALID_ARGUMENT","Select a valid Fish Audio voice ID");
  return trimmed;
 }
 private static String fishVoiceLabel(String voiceId){
  for(String[] v:FISH_VOICES)if(v[2].equals(voiceId))return v[1];
  return voiceId;
 }
 private static JSONObject fishSettings(JSONObject audio)throws Exception {
  JSONObject fish=new JSONObject(NativeBridge.byok.fishSettings().toString());
  String model=audio.opt("fishModel") instanceof String ms&&FISH_MODEL_PATTERN.matcher(ms.trim()).matches()?ms.trim():DEFAULT_FISH_MODEL;
  String voiceId=audio.opt("fishVoiceId") instanceof String vs&&FISH_VOICE_ID_PATTERN.matcher(vs.trim()).matches()?vs.trim():DEFAULT_FISH_VOICE_ID;
  JSONArray voices=new JSONArray();
  for(String[] v:FISH_VOICES)voices.put(new JSONObject().put("code",v[0]).put("label",v[1]).put("id",v[2]));
  return fish.put("model",model).put("voiceId",voiceId).put("voiceLabel",fishVoiceLabel(voiceId)).put("voices",voices);
 }
 private static synchronized void writeFish(JSONObject request)throws Exception {
  JSONObject current;
  try {current=audioSettings();current.getLong("revision");current.getJSONObject("profiles");}
  catch(Exception unreadable){throw new AudioConfigFailure("SETTINGS_UNREADABLE","Saved voice settings cannot be read; no configuration was changed");}
  boolean changed=false;
  if(request.has("model")) {
   String model=request.getString("model").trim();
   if(!FISH_MODEL_PATTERN.matcher(model).matches())throw new AudioConfigFailure("INVALID_ARGUMENT","Select a valid Fish Audio model ID");
   current.put("fishModel",model);changed=true;
  }
  if(request.has("voiceId")) {
   current.put("fishVoiceId",resolveFishVoiceId(request.getString("voiceId")));changed=true;
  }
  if(!changed)throw new AudioConfigFailure("INVALID_ARGUMENT","Specify at least one Fish Audio setting to update");
  current.put("revision",current.getLong("revision")+1);
  SystemAi.save(new File(SystemAi.ROOT,"audio-settings.json"),current);changed();
 }
 private static JSONObject snapshot()throws Exception {
  JSONObject c=SystemAi.config(),reading=audioSettings();
  JSONObject fal=NativeBridge.byok.falSettings();
  return new JSONObject().put("enabled",c.optBoolean("enabled")).put("audioEnabled",c.optBoolean("audioEnabled",true))
   .put("textTranslationConfigured",true).put("systemRevision",c.optLong("revision")).put("audioRevision",reading.getLong("revision")).put("reading",reading.getJSONObject("profiles")).put("dictation",dictation(reading)).put("apps",consumers(c.getJSONObject("apps")))
   .put("fal",fal).put("live",liveSettings(reading,fal)).put("fish",fishSettings(reading));
 }
 private static JSONObject settingsSnapshot(JSONObject fal)throws Exception {
  JSONObject config=SystemAi.config(),audio=audioSettings();
  if(fal==null)fal=NativeBridge.byok.falSettings();
  return new JSONObject().put("enabled",config.getBoolean("enabled")).put("audioEnabled",config.optBoolean("audioEnabled",true))
   .put("systemRevision",config.getLong("revision")).put("audioRevision",audio.getLong("revision"))
   .put("reading",audio.getJSONObject("profiles")).put("dictation",dictation(audio))
   .put("fal",fal).put("live",liveSettings(audio,fal)).put("fish",fishSettings(audio));
 }
 static JSONObject settings(JSONObject request)throws Exception {
  String action=settingsAction(request);
  try {
   JSONObject fal=null;
   switch(action){
    case "read":break;
    case "saveFalKey","removeFalKey","selectFalModel":fal=NativeBridge.byok.falControl(request);break;
    case "saveLiveKey","removeLiveKey":NativeBridge.byok.liveControl(request);break;
    case "saveFishKey","removeFishKey":NativeBridge.byok.fishControl(request);break;
    case "configureFish":writeFish(request);break;
    case "selectLiveProvider":selectLiveProvider(request.getString("profileId"));break;
    case "configureLive":writeLive(request);break;
    case "setAudioEnabled":SystemAi.control(new JSONObject().put("action","configure").put("patch",new JSONObject().put("audioEnabled",request.getBoolean("enabled"))));break;
    case "configureReading","resetReading":{
     JSONObject profile;
     try{profile=readingProfile(request,action.equals("resetReading"));}
     catch(IOException|JSONException invalid){throw new AudioConfigFailure("INVALID_ARGUMENT","Select an available reading language, voice, and speed");}
     writeReading(request.getString("language"),profile);break;
    }
    case "configureDictation":writeDictation(request,false);break;
    case "resetDictation":writeDictation(request,true);break;
   }
   return settingsSnapshot(fal);
  }catch(AudioConfigFailure failure){throw failure;}
  catch(Exception failure){throw new AudioConfigFailure(action.equals("read")?"CONFIG_UNAVAILABLE":"SETTINGS_NOT_SAVED","Voice settings are temporarily unavailable. Refresh and check their status");}
 }
 private static String settingsAction(JSONObject request)throws Exception {
  if(!"settings".equals(request.opt("op"))||!(request.opt("action") instanceof String))throw new AudioConfigFailure("INVALID_ARGUMENT","Invalid voice settings parameters");
  String action=request.getString("action");
  if("configureLive".equals(action)) {
   Set<String> allowed=Set.of("op","action","model","voice","proactive","clearSpeech");
   int optional=0;
   for(Iterator<String> keys=request.keys();keys.hasNext();) {
    String field=keys.next();
    if(!allowed.contains(field))throw new AudioConfigFailure("INVALID_ARGUMENT","Invalid voice settings parameters");
    Object value=request.opt(field);
    boolean valid=field.equals("proactive")||field.equals("clearSpeech")?value instanceof Boolean:value instanceof String;
    if(!valid)throw new AudioConfigFailure("INVALID_ARGUMENT","Invalid voice settings parameter type");
    if(!field.equals("op")&&!field.equals("action"))optional++;
   }
   if(optional==0)throw new AudioConfigFailure("INVALID_ARGUMENT","Specify at least one Live setting to update");
   return action;
  }
  if("configureFish".equals(action)) {
   Set<String> allowed=Set.of("op","action","model","voiceId");
   int optional=0;
   for(Iterator<String> keys=request.keys();keys.hasNext();) {
    String field=keys.next();
    if(!allowed.contains(field))throw new AudioConfigFailure("INVALID_ARGUMENT","Invalid voice settings parameters");
    if(!(request.opt(field) instanceof String))throw new AudioConfigFailure("INVALID_ARGUMENT","Invalid voice settings parameter type");
    if(!field.equals("op")&&!field.equals("action"))optional++;
   }
   if(optional==0)throw new AudioConfigFailure("INVALID_ARGUMENT","Specify at least one Fish Audio setting to update");
   return action;
  }
  Set<String> fields=switch(action){
   case "read","removeFalKey","removeLiveKey","removeFishKey"->Set.of("op","action");
   case "saveFalKey","saveLiveKey","saveFishKey"->Set.of("op","action","key");
   case "selectFalModel"->Set.of("op","action","model");
   case "selectLiveProvider"->Set.of("op","action","profileId");
   case "setAudioEnabled"->Set.of("op","action","enabled");
   case "configureReading"->Set.of("op","action","language","voiceId","speed");
   case "resetReading"->Set.of("op","action","language");
   case "configureDictation"->Set.of("op","action","scope","primaryProfileId","fallbackProfileId","language");
   case "resetDictation"->Set.of("op","action","scope");
   default->throw new AudioConfigFailure("UNSUPPORTED_OPERATION","Voice settings operation is unavailable");
  };
  if(request.length()!=fields.size())throw new AudioConfigFailure("INVALID_ARGUMENT","Invalid voice settings parameters");
  for(Iterator<String> keys=request.keys();keys.hasNext();)if(!fields.contains(keys.next()))throw new AudioConfigFailure("INVALID_ARGUMENT","Invalid voice settings parameters");
  for(String field:fields){
   Object value=request.opt(field);
   boolean valid=field.equals("enabled")?value instanceof Boolean
    :field.equals("speed")?value instanceof Number&&Double.isFinite(((Number)value).doubleValue())
    :field.equals("fallbackProfileId")?value instanceof String||JSONObject.NULL.equals(value)
    :value instanceof String;
   if(!valid)throw new AudioConfigFailure("INVALID_ARGUMENT","Invalid voice settings parameter type");
  }
  return action;
 }
 /**
  * The engine authorizes callers by package. First-party app keys are not packages, so the
  * Agent UI's key (agent-ui, on unless the user turned it off) also stands for its package: the
  * chat and home voice input there use the engine under that one switch.
  */
 static final String AGENT_UI_PACKAGE="org.agentos.agent";
 static JSONObject consumers(JSONObject apps)throws Exception {
  return new JSONObject(apps.toString()).put(AGENT_UI_PACKAGE,apps.optBoolean("agent-ui",true));
 }
 static synchronized void credentialsChanged()throws Exception {
  try {
   JSONObject current=audioSettings();current.put("revision",current.getLong("revision")+1);
   SystemAi.save(new File(SystemAi.ROOT,"audio-settings.json"),current);
  } finally {changed();}
 }
 private static synchronized void attach(LocalSocket socket,BlockingQueue<String> queue)throws Exception {
  queue.add(snapshot().toString());subscribers.put(socket,queue);
 }
 static synchronized void changed() {
  try {String next=snapshot().toString();for(var entry:subscribers.entrySet())if(!entry.getValue().offer(next)){try{entry.getKey().close();}catch(Exception ignored){}subscribers.remove(entry.getKey());}}
  catch(Exception e){for(LocalSocket socket:subscribers.keySet())try{socket.close();}catch(Exception ignored){}subscribers.clear();}
 }
 /** Reason codes the engine maps to user messages; exception text is not forwarded. */
 static String failureCode(String operation,Exception error){
  if(error instanceof AudioConfigFailure)return ((AudioConfigFailure)error).code;
  return switch(operation){
   case "read"->"CONFIG_UNAVAILABLE";
   case "settings"->"CONFIG_UNAVAILABLE";
   case "configureReading","resetReading"->"SETTINGS_NOT_SAVED";
   case "configureDictation","resetDictation"->"SETTINGS_NOT_SAVED";
   case "falCredential","liveCredential","fishCredential"->"PROVIDER_NOT_CONFIGURED";
   case "prepareTranslation","translate"->"TEXT_TRANSLATION_FAILED";
   default->"UNSUPPORTED_OPERATION";
  };
 }
 private static String failureMessage(String operation,String code){
  return switch(code){
   case "POLICY_REVOKED"->"Voice AI is paused";
   case "PROVIDER_NOT_CONFIGURED"->operation.equals("liveCredential")?"Add or save your Gemini API key again in Taku Audio":operation.equals("fishCredential")?"Add or save your Fish Audio API key in Taku Audio":"Add or save your fal Key again in Taku Audio";
   case "SETTINGS_UNREADABLE"->"Saved voice settings cannot be read. Select them again in Taku Audio";
   case "SETTINGS_NOT_SAVED"->"Voice settings could not be saved";
   case "TEXT_TRANSLATION_FAILED"->"Text translation did not complete";
   case "CONFIG_UNAVAILABLE"->"Voice configuration is temporarily unavailable";
   case "INVALID_ARGUMENT"->"Invalid voice settings parameters. Check the language, voice, speed, or key";
   case "UNSUPPORTED_OPERATION"->"Voice settings operation is unavailable";
   default->"Voice configuration operation is unavailable";
  };
 }
 private static void serve(LocalSocket socket) {
  boolean handedOff=false;
  try{LocalSocket s=socket;
   if(!trusted(s.getPeerCredentials().getUid()))return;
   s.setSoTimeout(5000);InputStream input=s.getInputStream();ByteArrayOutputStream request=new ByteArrayOutputStream();int value;
   while((value=input.read())!=-1&&value!=10){if(request.size()>=16384)return;request.write(value);}
   JSONObject message=new JSONObject(request.toString("UTF-8"));String operation=message.optString("op");
   if(!operation.equals("subscribe")){
    JSONObject response;
    try {
     JSONObject result=switch(operation){
      case "settings"->settings(message);
      case "read"->snapshot();
      case "falCredential"->NativeBridge.byok.falCredential();
      case "liveCredential"->NativeBridge.byok.liveCredential();
      case "fishCredential"->NativeBridge.byok.fishCredential();
      case "prepareTranslation"->AudioTextTranslation.prepare();
      case "translate"->AudioTextTranslation.translate(message);
      case "configureReading","resetReading"->configureReading(message);
      default->throw new IOException("Unknown voice configuration operation");
     };
     response=new JSONObject().put("ok",true).put("result",result);
    } catch(Exception error) {
     String code=failureCode(operation,error);
     response=new JSONObject().put("ok",false).put("code",code).put("message",failureMessage(operation,code));
    }
    s.getOutputStream().write((response.toString()+"\n").getBytes(StandardCharsets.UTF_8));return;
   }
   if(!SUBSCRIPTIONS.tryAcquire())return;
   Thread stream;
   try{stream=new Thread(()->{try{subscribe(socket);}finally{SUBSCRIPTIONS.release();}},"audio-config-subscriber");stream.setDaemon(true);stream.start();}
   catch(Throwable unavailable){SUBSCRIPTIONS.release();throw unavailable;}
   handedOff=true;
  }catch(Exception ignored){}finally{if(!handedOff)closeQuietly(socket);}
 }
 private static void subscribe(LocalSocket s){
  try(s){
   BlockingQueue<String> queue=new ArrayBlockingQueue<>(16);attach(s,queue);
   while(true){String next=queue.poll(2,TimeUnit.SECONDS);if(next==null)next=snapshot().toString();s.getOutputStream().write((next+"\n").getBytes(StandardCharsets.UTF_8));s.getOutputStream().flush();}
  }catch(Exception ignored){}finally{subscribers.remove(s);}
 }
}
