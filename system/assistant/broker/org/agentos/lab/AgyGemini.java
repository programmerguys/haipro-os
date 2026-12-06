package org.agentos.lab;

import java.io.*;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Taku AI → Accounts and model services → Gemini (Antigravity): the direct lane. Taku itself runs
 * Google's Antigravity CLI from a trusted system path in its default ACP mode ({@code agy acp}); no
 * Magpie process or endpoint is involved. Taku never reads agy's sign-in: {@code agy acp --login}
 * runs agy's own Google sign-in in the private profile {@link AgyAcpPolicy#DIRECT_HOME}, and the ACP
 * handshake (initialize + a scratch session) says whether that profile is signed in and which models
 * and thought levels it offers. The command lines are fixed by {@link AgyAcpRuntime#argv}.
 *
 * <p>Broker op {@code agyGemini}: {@code read}, {@code refresh}, {@code signIn},
 * {@code signInCode} (the code Google's page shows, or the URL it landed on), {@code signInCancel};
 * {@code use} is handled by {@link NativeBridge}, which queues the connection switch to
 * {@code agy_acp}.
 */
final class AgyGemini {
 private AgyGemini(){}
 static final long STATUS_FRESH_MS=10*60_000L, SIGN_IN_BUDGET_MS=10*60_000L;

 // Status: the handshake starts the agent (seconds, ~240MB), so it runs in the background and is cached.
 private static JSONObject status;
 private static long statusAt;
 private static boolean probing;
 private static String version;
 // Sign-in: one at a time. The URL is kept in memory for the settings screen only; never logged or written.
 private static AgyAcpRuntime.Agent login;
 private static String phase="idle", url="", error="";
 private static long loginStarted;

 static String binary(){return new File(AgyAcpPolicy.SYSTEM_BINARY).canExecute()?AgyAcpPolicy.SYSTEM_BINARY:AgyAcpPolicy.DATA_BINARY;}
 static boolean installed(){return new File(binary()).canExecute();}

 static JSONObject control(JSONObject input)throws Exception{
  switch(input.optString("action","read")){
   case "read":return read(false);
   case "refresh":return read(true);
   case "signIn":signIn();return read(false);
   case "signInCode":signInCode(input.optString("code"));input.remove("code");return read(false);
   case "signInCancel":cancel();return read(false);
   default:throw new IOException("UNKNOWN_METHOD");
  }
 }

 static synchronized JSONObject read(boolean refresh)throws Exception{
  boolean installed=installed();
  if(installed&&version==null)version=AgyAcpRuntime.version(AgyAcpRuntime.PROCESS,binary(),System.getenv(),5000);
  if(installed&&!probing&&login==null&&(refresh||status==null||System.currentTimeMillis()-statusAt>STATUS_FRESH_MS))probe(refresh);
  JSONObject view=status==null?empty():new JSONObject(status.toString());
  String state=!installed?"agy_missing":status==null?"checking":view.getString("state");
  view.put("state",state).put("checking",probing).put("installed",installed)
   .put("binary",installed?binary():"").put("version",installed&&version!=null?version:"")
   .put("mode",AgyAcpPolicy.DIRECT_MODE).put("defaultModel",AgyAcpPolicy.DEFAULT_MODEL);
  JSONObject connection=null;try{connection=ModelConnection.settings();}catch(Exception ignored){}
  boolean active=connection!=null&&AgyAcpPolicy.DIRECT_MODE.equals(connection.optString("mode"));
  view.put("assistantModel",active?connection.optString("model"):"").put("active",active);
  expireSignIn();
  return view.put("signIn",new JSONObject().put("phase",phase).put("url","pending".equals(phase)?url:"").put("error",error));
 }

 static JSONObject empty()throws Exception{
  return new JSONObject().put("state","checking").put("models",new JSONArray()).put("modelOptions",new JSONArray())
   .put("efforts",new JSONArray()).put("effortOptions",new JSONArray()).put("currentModel","").put("currentEffort","")
   .put("protocolVersion",-1).put("agentVersion","").put("loadSession",false).put("image",false).put("authMethods",new JSONArray())
   .put("plan","").put("restingUntil","");
 }

 /** The settings view of a probe: handshake capabilities plus the session's models and thought levels. */
 static JSONObject view(JSONObject probe)throws Exception{
  JSONObject view=empty();
  for(String key:new String[]{"state","protocolVersion","agentVersion","loadSession","image","authMethods"})if(probe.has(key))view.put(key,probe.get(key));
  JSONObject catalog=probe.optJSONObject("catalog");
  if(catalog!=null){
   JSONArray models=catalog.optJSONArray("models"),efforts=catalog.optJSONArray("efforts");
   if(models!=null){view.put("modelOptions",models);for(int i=0;i<models.length();i++)view.getJSONArray("models").put(models.getJSONObject(i).getString("id"));}
   if(efforts!=null){view.put("effortOptions",efforts);for(int i=0;i<efforts.length();i++)view.getJSONArray("efforts").put(efforts.getJSONObject(i).getString("id"));}
   view.put("currentModel",catalog.optString("currentModel")).put("currentEffort",catalog.optString("currentEffort"));
  }
  return view;
 }

 private static void probe(boolean restart){
  probing=true;
  Thread worker=new Thread(()->{
   JSONObject next=null;
   try{
    // A refresh after a sign-in must see the new profile state, so an idle agent is restarted.
    if(restart)AgyAcpChat.restartIdle();
    next=view(AgyAcpChat.probe());
   }catch(Exception e){try{next=empty().put("state","unavailable");}catch(Exception impossible){}}
   finally{synchronized(AgyGemini.class){if(next!=null)status=next;statusAt=System.currentTimeMillis();probing=false;}
    // The account view in agy_acp follows the handshake; the broker loop republishes it.
    AgentAccount.refreshRequested=true;}
  },"agy-status");
  worker.setDaemon(true);worker.start();
 }

 /** The last known status (possibly null) without starting a probe. */
 static synchronized JSONObject cached(){try{return status==null?null:new JSONObject(status.toString());}catch(Exception e){return null;}}

 /**
  * Starts {@code agy acp --login} in the private profile. agy prints Google's sign-in link and then
  * either reads the code Google's page shows (or the URL the browser landed on) from stdin, or
  * finishes on its own when the browser returns to it.
  */
 static void signIn()throws Exception{
  if(!installed())throw new IOException("AGY_NOT_INSTALLED");
  synchronized(AgyGemini.class){
   expireSignIn();
   if(login!=null)return;
   new File(AgyAcpPolicy.DIRECT_HOME,".tmp").mkdirs();
   AgyAcpRuntime.Agent process=AgyAcpRuntime.launch(AgyAcpRuntime.PROCESS,AgyAcpRuntime.Purpose.LOGIN,binary(),System.getenv());
   login=process;phase="starting";url="";error="";loginStarted=System.currentTimeMillis();
   for(InputStream stream:new InputStream[]{process.stdout(),process.stderr()}){
    Thread reader=new Thread(()->follow(process,stream),"agy-sign-in");reader.setDaemon(true);reader.start();
   }
   Thread waiter=new Thread(()->finish(process),"agy-sign-in-exit");waiter.setDaemon(true);waiter.start();
  }
 }

 private static void follow(AgyAcpRuntime.Agent process,InputStream stream){
  if(stream==null)return;
  try(BufferedReader out=new BufferedReader(new InputStreamReader(stream,StandardCharsets.UTF_8))){
   String line;
   while((line=out.readLine())!=null){
    String found=AgyAcpPolicy.signInUrl(line);
    if(found!=null)synchronized(AgyGemini.class){if(login==process&&url.isEmpty()){url=found;phase="pending";}}
   }
  }catch(IOException ignored){}
 }

 private static void finish(AgyAcpRuntime.Agent process){
  while(process.alive()){try{Thread.sleep(250);}catch(InterruptedException e){return;}}
  int exit=process.exitCode();
  synchronized(AgyGemini.class){
   if(login!=process)return;
   login=null;url="";
   if(exit==0){phase="done";error="";statusAt=0;}
   else if(!"cancelled".equals(phase)){phase="failed";error="SIGN_IN_FAILED";}
  }
  // A finished sign-in changes what the handshake says.
  try{read(true);}catch(Exception ignored){}
 }

 static void signInCode(String raw)throws Exception{
  String code=AgyAcpPolicy.code(raw);
  synchronized(AgyGemini.class){
   expireSignIn();
   if(login==null||!"pending".equals(phase))throw new IOException("SIGN_IN_NOT_PENDING");
   OutputStream in=login.stdin();
   in.write((code+"\n").getBytes(StandardCharsets.UTF_8));in.flush();
   phase="verifying";
  }
 }

 static synchronized void cancel(){
  if(login==null)return;
  phase="cancelled";url="";error="";
  AgyAcpRuntime.Agent process=login;
  try{process.stdin().close();}catch(IOException ignored){}
  process.destroy();
 }

 private static synchronized void expireSignIn(){
  if(login!=null&&System.currentTimeMillis()-loginStarted>SIGN_IN_BUDGET_MS){cancel();phase="failed";error="SIGN_IN_TIMEOUT";}
 }

 /**
  * Before the assistant switches to [model] in direct mode: agy is installed at a trusted path, its
  * profile is signed in, and the session catalog offers the model (when it lists any). Returns it.
  */
 static String prepareUse(String model)throws Exception{
  String picked=model==null||model.isEmpty()?"":model;
  if(!picked.isEmpty()&&!AgyAcpPolicy.validModel(picked))throw new IOException("INVALID_ARGUMENT");
  if(!installed())throw new IOException("AGY_NOT_INSTALLED");
  // The handshake can take longer than the caller's socket allows: use the cached result and, when
  // there is none yet, start one and let the screen retry once it reads "ready".
  JSONObject known;boolean checking;synchronized(AgyGemini.class){known=status;checking=probing;}
  if(known==null||checking){read(known==null);throw new IOException("AGY_STATUS_CHECKING");}
  String state=known.optString("state");
  if(!"ready".equals(state))throw new IOException("needs_login".equals(state)?"AGY_SIGN_IN_REQUIRED":"AGY_UNAVAILABLE");
  JSONArray offered=known.getJSONArray("models");
  if(picked.isEmpty())picked=offered.length()==0||contains(offered,AgyAcpPolicy.DEFAULT_MODEL)?AgyAcpPolicy.DEFAULT_MODEL:offered.getString(0);
  if(offered.length()>0&&!contains(offered,picked))throw new IOException("AGY_MODEL_UNAVAILABLE");
  return picked;
 }

 static boolean contains(JSONArray list,String value){for(int i=0;i<list.length();i++)if(value.equals(list.optString(i)))return true;return false;}

}
