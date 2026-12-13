package org.agentos.lab;

import android.net.*;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipFile;

/** Root-owned, UID-scoped IPC for native RPC and ephemeral interactive data. No credential logs. */
final class NativeBridge {
    private static final java.util.concurrent.locks.ReentrantLock stateLock = new java.util.concurrent.locks.ReentrantLock();
    static CleanupWork.Held lock() { return CleanupWork.lock(stateLock); }
    static boolean lockHeld() { return stateLock.isHeldByCurrentThread(); }

 static final class SteerNotSubmitted extends IOException { SteerNotSubmitted(){super("TURN_CHANGED");} }
 static final GeminiDecisions decisions=new GeminiDecisions();
 static final class Call {
  interface Guard { void check()throws Exception; }
  final String method; JSONObject params; final CompletableFuture<JSONObject> result=new CompletableFuture<>();
  WorkspaceAdmissions.Ticket admission;
  String workspaceRequestId="";
  volatile boolean nativeSent,responseReceived;
  Guard workspaceGuard;
  boolean cleanup, workspaceHandback;
  /** Sent by a bridge client (the Taku app) rather than made by the Broker itself. */
  boolean fromClient;
  Call(String m,JSONObject p){method=m;params=p;}
 }
 static final ScheduledExecutorService streamExpiry=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"session-stream-expiry");t.setDaemon(true);return t;});
 // A burst of history reads keeps only the newest pending refreshes.
 private static final Executor referenceGrantRefresh = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
         new ArrayBlockingQueue<>(4), task -> {
          Thread worker = new Thread(task, "notebook-reference-grants");
          worker.setDaemon(true);
          return worker;
         }, new ThreadPoolExecutor.DiscardOldestPolicy());
 static final ByokProviders byok=new ByokProviders();
 static final BlockingQueue<Call> inbox=new LinkedBlockingQueue<>(64);
 /**
  * Per-conversation runtime ownership (Taku thread ↔ runtime, and for agy the ACP session id).
  * A conversation keeps the runtime it was created with; the default connection only decides new ones.
  */
 static volatile AgyAcpSessions agySessions=new AgyAcpSessions(new File("/data/user/0/org.agentos.assistant/files/runtime/agy-acp/sessions.json"));
 /** {@code agy_acp} or {@code codex}: which runtime serves [thread]. */
 static String runtimeFor(String thread)throws IOException{return agySessions.runtime(thread);}
 /** For cleanup only: true when [thread] is agy-owned or ownership cannot be read (its state is then kept). */
 static boolean agyOrUnknown(String thread){try{return agySessions.agy(thread);}catch(IOException unreadable){return true;}}
 /** Pending agy permission requests (request key → the user's decision). */
 static final Map<String,CompletableFuture<String>> agyAnswers=new ConcurrentHashMap<>();
 /**
  * Where a phone tool call's answer goes: Codex's app-server (by its request id) or one agy MCP
  * {@code tools/call} ({@link AgyMcpServer}). Both reach the same {@link #phoneCall} decisions,
  * cards, workers and {@link PhoneNativeTools} executors; only the reply transport differs.
  */
 interface Replies {
  void nativeReply(Object id,JSONObject result)throws Exception;
  void nativeReject(Object id)throws Exception;
  /** The call ended without an answer (its turn stopped, its card went, its worker was interrupted). Codex needs nothing. */
  default void abandoned(Object id){}
  /**
   * False once the call may no longer act: an agy MCP call's own turn ended, was cancelled or ran past
   * its deadline, or its grant was revoked or its connection dropped. Checked before a card is shown,
   * before an approved action starts and right before it runs. Codex calls stay valid (their turn
   * check is {@link #phoneTurnActive}).
   */
  default boolean stillValid(){return true;}
 }
 /** [sink]'s call ended (answered or abandoned): any card still shown for it is withdrawn. */
 static void withdraw(Replies sink){ try(CleanupWork.Held held=lock()){
  for(Iterator<Map.Entry<String,Replies>> it=replySinks.entrySet().iterator();it.hasNext();){
   Map.Entry<String,Replies> entry=it.next();if(entry.getValue()!=sink)continue;
   it.remove();JSONObject card=requests.remove(entry.getKey());
   if(card!=null)try{questionGone(card);}catch(Exception ignored){}
  }
 } }
 /** The reply transport of each pending card that is not Codex's (request key → transport). */
 static final Map<String,Replies> replySinks=new HashMap<>();
 /** Cards removed without an answer: agy permission questions are cancelled, MCP calls are told their turn stopped. */
 static void settleRemoved(){ try(CleanupWork.Held held=lock()){
  for(Iterator<Map.Entry<String,Replies>> it=replySinks.entrySet().iterator();it.hasNext();){
   Map.Entry<String,Replies> entry=it.next();if(requests.containsKey(entry.getKey()))continue;
   it.remove();entry.getValue().abandoned(null);
  }
  for(Iterator<Map.Entry<String,CompletableFuture<String>>> it=agyAnswers.entrySet().iterator();it.hasNext();){
   Map.Entry<String,CompletableFuture<String>> entry=it.next();if(requests.containsKey(entry.getKey()))continue;
   it.remove();entry.getValue().complete("cancel");
  }
 } }
 /**
  * Socket operations for agy-owned conversations, answered without Codex; null means "not agy,
  * continue on the Codex path". Codex conversations never reach the agy runtime and vice versa.
  */
 /**
  * True for a conversation whose chat turns run on a broker lane, one after another: agy-owned ones, and
  * those T3 owns, mirrors (the main chat) or still runs a turn of. Codex conversations steer natively.
  */
 static boolean queuesFollowUps(String thread)throws IOException{
  if(thread==null||thread.isEmpty())return false;
  return agySessions.agy(thread)||T3EngineManager.routedToT3(thread)||!T3EngineManager.chatActiveTurn(thread).isEmpty();
 }
 // Optional owner-attested on-device turn. This does not change the conversation's owning runtime.
 static volatile java.util.function.Predicate<String> localAuthorRunning = thread -> false;
 static volatile java.util.function.Predicate<String> localAuthorTarget = thread -> false;
 static volatile java.util.function.Consumer<String> localAuthorRevoke = thread -> {};
 static JSONObject routeAgy(String op,JSONObject input)throws Exception{
  switch(op){
   case "rpc":{
    String method=input.optString("method");JSONObject params=input.optJSONObject("params");
    String thread=params==null?"":params.optString("threadId");
    if(!thread.isEmpty()){
     // Neither agy (ACP v1: one session/prompt at a time, session/cancel the only mid-turn control) nor the T3
     // Engine (its CLI's send queues, stop stops) takes input into a running turn. Refusing a steer here
     // proves nothing was sent, so the Assistant publishes the message as the conversation's next task.
     if(method.equals("turn/steer")&&queuesFollowUps(thread))throw new SteerNotSubmitted();
     // The live half of an agy steer: that next task is a durable continuation, and the running turn yields
     // to it at its next safe tool boundary (AgyAcpChat.yieldTo). The T3 Engine exposes no tool boundary
     // (its CLI reports only run status), so nothing there is ever stopped for a steer: it stays queued.
     if(method.equals("turn/yield")){
      if(agySessions.agy(thread)&&!T3EngineManager.routedToT3(thread)&&T3EngineManager.chatActiveTurn(thread).isEmpty())return AgyAcpChat.yieldTo(params);
      throw new IOException("STEER_QUEUE_ONLY");
     }
     // T3-owned conversations (the phone's own T3 Engine) answer first; none exist unless the engine switch was set to t3.
     JSONObject t3=T3EngineManager.chatRpc(method,params);
     if(t3!=null)return t3;
     if(!agySessions.agy(thread))return null;
     // Archive/delete use the same durable removal store, screens and result semantics as Codex.
     if(method.equals("thread/archive")||method.equals("thread/delete"))return SessionRemovalRuntime.submit(thread,method.equals("thread/delete")?"delete":"archive");
     return AgyAcpChat.rpc(method,params);
    }
    if(method.equals("model/list")&&ModelConnection.agyDefault())return AgyAcpChat.models();
    return null;
   }
   case "state":{
    String thread=input.optString("threadId");
    if(!queuesFollowUps(thread))return null;
    JSONObject r=state(thread).put("ready",true).put("followUps","queue");
    boolean local=localAuthorRunning.test(thread);
    if(local)r.put("runtime","liveos-local");
    else if(agySessions.agy(thread))r.put("runtime",AgyAcpSessions.AGY);
    else r.put("runtime",T3EngineBackend.RUNTIME);
    // A T3 turn streams into the projection, not through this bridge's turn bookkeeping: report it here,
    // so a steer (queued, above) and a stop (TaskRequests.interrupt) name the turn that really runs.
    String t3Turn=T3EngineManager.chatActiveTurn(thread);
    if(!t3Turn.isEmpty())r.put("activeTurnId",t3Turn);
    else if(!local && localAuthorTarget.test(thread))r.put("localAuthorTarget",true);
    // How a user's steer reaches the running turn: "boundary" (agy yields at its next safe tool boundary and
    // runs the steer next in the same session) or "queue" (T3: after the turn ends; nothing is interrupted).
    r.put("steer",!local&&agySessions.agy(thread)&&!T3EngineManager.routedToT3(thread)&&t3Turn.isEmpty()?"boundary":"queue");
    return r;
   }
   case "respond":case "reject":{
    String key=input.optString("key");
    if(!agyAnswers.containsKey(key))return null;
    if(op.equals("reject"))return agyAnswer(key,new JSONObject().put("decision","cancel"));
    return agyAnswer(key,input.getJSONObject("response"));
   }
   default:return null;
  }
 }
 /**
  * Turn bookkeeping for agy turns: exactly the Codex path ({@link #event}): active turn, phone
  * gestures, dedicated-screen lifecycle (start, keep/release at the end, Jev close), phone workers,
  * policy barriers and cards. Only a refused start differs: it cancels the agy turn instead of
  * asking Codex to interrupt.
  */
 static void agyEvent(JSONObject event)throws Exception{ try(CleanupWork.Held held=lock()){
  try{event(event,true);}finally{if(event.optString("method").equals("turn/completed"))settleRemoved();}
  // An agy turn ends only once its agent confirmed the stop or its process was ended, and its phone
  // actions are broker workers already stopped above: its screen may be handed over (isQuiescent).
  JSONObject p=event.optJSONObject("params"),turn=p==null?null:p.optJSONObject("turn");
  if(event.optString("method").equals("turn/completed")&&turn!=null&&"interrupted".equals(turn.optString("status")))
   cancellation(p.optString("threadId"),new JSONObject().put("complete",true).put("turnId",turn.optString("id")).put("reason","agy-acp-stopped"));
 } }
 /** An agy permission request, shown with the existing approval card ({@code phone/action/requestApproval} shape). */
 static CompletableFuture<String> agyPermission(String thread,String turn,JSONObject request)throws Exception{ try(CleanupWork.Held held=lock()){
  JSONObject call=request.optJSONObject("toolCall");String title=call==null?"":AgyAcpPolicy.clip(call.optString("title"),160);
  if(title.isEmpty())title="a Gemini action";
  String key=UUID.randomUUID().toString();CompletableFuture<String> answer=new CompletableFuture<>();
  JSONObject params=new JSONObject().put("threadId",thread).put("turnId",turn).put("tool",title).put("arguments",new JSONObject())
    .put("reason","Allow Gemini to run: "+title+"?");
  requests.put(key,new JSONObject().put("key",key).put("id",key).put("runtime",AgyAcpSessions.AGY).put("method","phone/action/requestApproval").put("params",params));
  agyAnswers.put(key,answer);
  // However the question ends (answered, the turn stopped, the runtime withdrew it), its card goes with it.
  answer.whenComplete((decision,failure)->{try(CleanupWork.Held h=lock()){requests.remove(key);agyAnswers.remove(key,answer);}});
  return answer;
 } }
 static JSONObject agyAnswer(String key,JSONObject payload)throws Exception{ try(CleanupWork.Held held=lock()){
  Object decision=payload==null?null:payload.opt("decision");
  if(!(decision instanceof String)||!Set.of("accept","decline","cancel").contains(decision))throw new IOException("Select an action that is actually displayed");
  CompletableFuture<String> answer=agyAnswers.remove(key);requests.remove(key);
  if(answer==null)throw new IOException("The request has ended. Check the latest task status");
  answer.complete((String)decision);
  return new JSONObject();
 } }
 static final WorkspaceAdmissions admissions=new WorkspaceAdmissions(() -> DedicatedScreensOnDevice.shared());
 static boolean enqueue(Call call)throws Exception {
  if(!call.cleanup && (call.method.equals("thread/archive")||call.method.equals("thread/delete"))){
   call.result.complete(SessionRemovalRuntime.submit(call.params.getString("threadId"),call.method.equals("thread/delete")?"delete":"archive"));
   return true;
  }
  if(call.params!=null && WorkspaceAdmissions.execution(call.method) && SessionRemovalRuntime.pending(call.params.optString("threadId")))
   throw new IOException("SCREEN_SESSION_REMOVING");
  return enqueuePrepared(call);
 }
 private static boolean enqueuePrepared(Call call)throws Exception {
  call.admission=admissions.queue(call.method,call.params==null?"":call.params.optString("threadId"),call.workspaceRequestId);
  if (call.workspaceHandback && call.admission != null) call.admission.handback = true;
  if(inbox.offer(call))return true;admissions.failedBeforeSend(call.admission);return false;
 }
 /** Cancellation is per member; joining happens outside the shared state lock. */
 static void cancelRemovedSession(String thread)throws Exception {
  Set<Thread> stopped=new LinkedHashSet<>();Exception first=null;
  try(CleanupWork.Held held=lock()){
   revokeLiveUi(thread,"");
   Set<String> turns=new LinkedHashSet<>();JSONObject current=state.get(thread);
   if(current!=null)turns.add(current.optString("activeTurnId"));
   for(JSONObject request:requests.values()){
    JSONObject params=request.optJSONObject("params");
    if(params!=null&&thread.equals(params.optString("threadId")))turns.add(params.optString("turnId"));
   }
   for(Map.Entry<String,Set<Thread>> entry:phoneWorkers.entrySet())if(entry.getKey().startsWith(thread+"\n"))stopped.addAll(entry.getValue());
   phonePolicyChanges.keySet().removeIf(owner->owner.startsWith(thread+"\n"));
   if(turns.isEmpty())turns.add("");
   for(String turn:turns)try{stopPhoneTurn(thread,turn);}catch(Exception error){if(first==null)first=error;else first.addSuppressed(error);}
   for(Thread worker:stopped)interruptPhoneWorker(worker);
  }
  for(Thread worker:stopped)try{
   worker.join(CleanupWork.timeout());
   if(worker.isAlive())throw new TimeoutException("SESSION_LOCAL_WORKER_STILL_RUNNING");
  }catch(Exception error){if(first==null)first=error;else first.addSuppressed(error);}
  try{PhoneGestures.cancelThreadChecked(thread);}catch(Exception error){if(first==null)first=error;else first.addSuppressed(error);}
  if(first!=null)throw first;
 }
 static JSONObject askCleanupCodex(String method,JSONObject params)throws Exception {
  Call call=new Call(method,params);call.cleanup=true;
  if(!inbox.offer(call))throw new IOException("WORKSPACE_RUNTIME_BUSY");
  try{return call.result.get(CleanupWork.timeout(),TimeUnit.MILLISECONDS);}
  finally{
   call.result.cancel(false);inbox.remove(call);
   calls.entrySet().removeIf(entry->entry.getValue()==call);
  }
 }
 /** A request to Codex from a broker thread, never the app-server pump (it would wait for itself). */
 static JSONObject askCodex(String method, JSONObject params) throws Exception {
  if (CleanupWork.active()) return askCleanupCodex(method, params);
  Call call = new Call(method, params);
  if (!enqueue(call)) throw new IOException("WORKSPACE_RUNTIME_BUSY");
  return call.result.get(25, TimeUnit.SECONDS);
 }
 static final Map<Integer,Call> calls=new ConcurrentHashMap<>();
 static final Map<String,JSONObject> requests=new LinkedHashMap<>();
 static final Map<String,JSONObject> state=new LinkedHashMap<>();
 static final Map<String,String> phonePermissions=new HashMap<>();
 static final Map<String,Set<Thread>> phoneWorkers=new HashMap<>();
 // Mutate only under stateLock. The author fence must not re-enter it while holding the workspace lock.
 private static final Map<String,LiveUiTurn> liveUiTurns=new HashMap<>();
 // The cancellation flag is checked up to the inbox handoff. An asynchronous
 // interrupt after handoff must not tear a file write in the version ledger.
 private static final Set<Thread> liveUiWorkers=new HashSet<>();
 private static void interruptPhoneWorker(Thread worker){
  if(!liveUiWorkers.contains(worker))worker.interrupt();
 }
 private static void revokeLiveUi(String thread,String turn){
  boolean revoked=false;
  for(var it=liveUiTurns.entrySet().iterator();it.hasNext();){
   var entry=it.next();
   if(turn.isEmpty()?entry.getKey().startsWith(thread+"\n"):entry.getKey().equals(thread+"\n"+turn)){
    entry.getValue().stopped=true;
    it.remove();
    revoked=true;
   }
  }
  if(revoked)LiveUiPhoneTool.discardTurn(thread,turn);
 }
 private static PhoneNativeTools.Dispatch bindLiveUi(Replies server,JSONObject params,String owner){
  String thread=params.optString("threadId"),turn=params.optString("turnId");
  JSONObject args=params.optJSONObject("arguments");
  if(!Set.of("live_ui","taku_phone.live_ui","taku_phone/live_ui","taku_phone__live_ui").contains(params.optString("tool"))
      ||thread.indexOf('\n')>=0||turn.indexOf('\n')>=0||args==null||args.has("threadId")||args.has("turnId")
      ||args.has("thread")||args.has("turn"))
   return ()->PhoneNativeTools.failure("LIVE_UI_ARG_INVALID");
  String snapshot=args.toString();
  LiveUiTurn ui=liveUiTurns.computeIfAbsent(owner,k->new LiveUiTurn());
  return ()->{
   Thread worker=Thread.currentThread();
   BooleanSupplier cancelled=()->ui.stopped||worker.isInterrupted()||!server.stillValid();
   if(cancelled.getAsBoolean())return PhoneNativeTools.failure("TURN_NOT_ACTIVE");
   JSONObject input=new JSONObject(snapshot);
   JSONObject result=LiveUiPhoneTool.call(thread,turn,input,cancelled);
   return PhoneNativeTools.text(ui.annotate(input.getString("action"),result).toString());
  };
 }
 static final Map<String,List<CompletableFuture<String>>> phonePolicyChanges=new HashMap<>();
 private static final Map<JSONObject,PhoneSurf.Prepared> surfCalls=new WeakHashMap<>();
 // Issued under the bridge lock with the permission check. MOVE only reads the grant.
 private static final Map<String,Object> swipeGrants = new ConcurrentHashMap<>();
 static BooleanSupplier swipeGrant(String thread) {
  Object grant = swipeGrants.computeIfAbsent(thread, key -> new Object());
  return () -> swipeGrants.get(thread) == grant;
 }
 private static void revokeTurnSwipe(String thread, String turn) {
  JSONObject current = state.get(thread);
  if (turn.isEmpty() || current != null && turn.equals(current.optString("activeTurnId"))) swipeGrants.remove(thread);
 }
 private static void markPhoneTurnStopped(String thread, String turn) throws JSONException {
  revokeLiveUi(thread,turn);
  revokeTurnSwipe(thread, turn);
  state.computeIfAbsent(thread, key -> new JSONObject()).put("phoneStoppedTurnId", turn);
 }
 /** A policy change belongs to this running turn, never a later turn of the same thread. */
 static CompletableFuture<String> phonePolicyChanged(String thread){ try (CleanupWork.Held held2 = lock()) {
  JSONObject current=state.get(thread);String turn=current==null?"":current.optString("activeTurnId");
  if(turn.isEmpty()||turn.equals(current.optString("phoneStoppedTurnId")))return null;
  swipeGrants.remove(thread);
  revokeLiveUi(thread,turn);
  CompletableFuture<String> notice=new CompletableFuture<>();
  phonePolicyChanges.computeIfAbsent(thread+"\n"+turn,k->new ArrayList<>()).add(notice);
  return notice;
 } }
 static void setPhonePermission(String thread,String mode){ try (CleanupWork.Held held3 = lock()) {
  String previous = phonePermissions.put(thread,mode);
  if (!mode.equals(previous) && !"full".equals(mode)) { revokeLiveUi(thread,"");localAuthorRevoke.accept(thread); }
  if (!mode.equals(previous) && (mode.equals("readOnly") || mode.equals("ask"))) swipeGrants.remove(thread);
 } }
 static final Map<String,List<JSONObject>> audio=new HashMap<>();
 static final JSONArray globalEvents=new JSONArray();static JSONObject protocol;static long audioSequence;static boolean started, initializing;
 static JSONObject protocol() throws Exception { try (CleanupWork.Held held4 = lock()) {
  if(protocol==null)try(ZipFile apk=new ZipFile(HarnessCatalog.apk());InputStream in=apk.getInputStream(apk.getEntry("assets/native/protocol.json"))){protocol=new JSONObject(read(in,1000000));}
  return protocol;
 } }
 static JSONArray methods() throws Exception{return protocol().getJSONArray("methods");}
 static boolean allowed(String method)throws Exception {JSONArray list=methods();for(int i=0;i<list.length();i++)if(list.getJSONObject(i).getString("method").equals(method))return true;return false;}
 static void start()throws Exception {
  SessionRemovalRuntime.initialize();
  try (CleanupWork.Held held5 = lock()) {
  if(started)return;
  PhoneNativeTools.clearActionReceipts();
  WorkspaceExecutionRuntime.initialize();LocalServerSocket server=early!=null?early:new LocalServerSocket(SOCKET);early=null;started=true;
  try{AudioConfigBridge.start();}catch(Exception unavailable){System.err.println("audio config bridge unavailable");}
  // Root and system keep a thread per connection (session streams stay open). Shell and apps,
  // which may only reach plugin operations, share small bounded pools so they can't exhaust the broker.
  ExecutorService shell=boundedPool("native-shell-rpc"),apps=boundedPool("native-app-rpc");
  Thread listener=new Thread(()->{while(true){LocalSocket socket;try{socket=server.accept();}catch(Exception ignored){break;}
   int uid;try{uid=socket.getPeerCredentials().getUid();}catch(Exception unreadable){closeQuietly(socket);continue;}
   if(uid==0||uid==1000){Thread worker=new Thread(()->serve(socket),"native-ui-rpc");worker.setDaemon(true);worker.start();continue;}
   try{(uid==2000?shell:apps).execute(()->serve(socket));}catch(RejectedExecutionException busy){closeQuietly(socket);}}},"native-ui-listener");listener.setDaemon(true);listener.start();
 } }
 static final String SOCKET="taku-agent-native";
 private static LocalServerSocket early;
 /** Takes the socket name before the user unlocks, so an app can't hold it first (see TaskBroker). */
 static synchronized void bindEarly()throws IOException { if(early==null&&!started)early=new LocalServerSocket(SOCKET); }
 private static ExecutorService boundedPool(String name){
  return new ThreadPoolExecutor(2,2,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(8),r->{Thread t=new Thread(r,name);t.setDaemon(true);return t;});
 }
 private static void closeQuietly(LocalSocket socket){try{socket.close();}catch(IOException ignored){}}
 static String read(InputStream in,int limit)throws IOException {
  ByteArrayOutputStream out=new ByteArrayOutputStream();
  byte[] buffer=new byte[4096];
  int count;
  while((count=in.read(buffer,0,Math.min(buffer.length,limit-out.size()+1)))!=-1){
   if(count>limit-out.size())throw new IOException("Message exceeds the limit");
   out.write(buffer,0,count);
  }
  return out.toString("UTF-8");
 }
 static boolean pluginClient(JSONObject input) {
  if("pluginCatalogAdd".equals(input.optString("op")))return true;
  if(!"rpc".equals(input.optString("op")))return false;
  String method=input.optString("method");
  if(Arrays.asList("plugin/list","plugin/install","plugin/uninstall","mcpServerStatus/list","config/mcpServer/reload").contains(method))return true;
  if(!method.equals("config/value/write"))return false;
  JSONObject params=input.optJSONObject("params");
  return params!=null && params.optString("keyPath").matches("plugins\\.\"[A-Za-z0-9_.@-]+\"\\.enabled")
    && params.opt("value") instanceof Boolean && "upsert".equals(params.optString("mergeStrategy"));
 }
 static boolean isCallerAuthorized(int uid, JSONObject input, java.util.function.IntPredicate permissionProvider) {
  if (uid == 0 || uid == 1000) return true;
  return pluginClient(input) && (uid == 2000 || permissionProvider.test(uid));
 }
 static final int MAX_REQUEST=3_000_000;
 static final int MAX_APP_REQUEST=64*1024;
 /**
  * Root, system and shell send up to 2 MB. An app is checked against the Permission Center before
  * anything is read, and may then send one small plugin request.
  */
 static JSONObject readAuthorizedRequest(InputStream stream, int uid, java.util.function.IntPredicate permissionProvider) throws Exception {
  boolean privileged=uid==0||uid==1000||uid==2000;
  if(!privileged&&!(uid>=10000&&permissionProvider.test(uid)))return null;
  JSONObject input=new JSONObject(read(stream, privileged?MAX_REQUEST:MAX_APP_REQUEST));
  return isCallerAuthorized(uid,input,privileged?permissionProvider:granted->true) ? input : null;
 }
 static void serve(LocalSocket socket){try(LocalSocket s=socket){int uid=s.getPeerCredentials().getUid();s.setSoTimeout(uid==0||uid==1000||uid==2000?45000:5000);JSONObject input=readAuthorizedRequest(s.getInputStream(),uid,AppPermissionPolicy::isRootSocketAllowed);if(input==null)return;if("subscribeSession".equals(input.optString("op"))){if(agySessions.agy(input.optString("threadId")))AgyAcpChat.ensureView(input.optString("threadId"));serveSession(s,input);return;}JSONObject answer;
  try { JSONObject routed=routeAgy(input.getString("op"),input); if(routed!=null)answer=routed; else switch(input.getString("op")){
   case "state":answer=state(input.optString("threadId"));break;
   case "pendingPhoneQuestions":answer=pendingPhoneQuestions();break;
   case "workspaces":answer=WorkspaceControl.control(input);break;
   case "workspaceLaunch":answer=WorkspaceLaunch.launch(input);break;
   case "appPermissions":answer=AppPermissionPolicy.control(input,uid);break;
   case "sessionRemovals":answer=SessionRemovalRuntime.control(input);break;
   case "dedicatedScreensDebug":answer=dedicatedScreensDebug(uid,input);break;
   case "protocol":answer=protocol();break;
   case "pluginCatalogAdd":answer=PluginCreator.catalogAdd(java.nio.file.Paths.get(input.getString("path")));break;
   case "audio":answer=audio(input.optString("threadId"),input.optLong("after"));break;
   case "respond":answer=respond(input.getString("key"),input.getJSONObject("response"));break;
   case "reject":reject(input.getString("key"));answer=new JSONObject();break;
   case "modelConnection":Call local=new Call("taku/modelConnection",input);if(!enqueue(local))throw new IOException("Runtime is busy. Please retry later");answer=local.result.get(40,TimeUnit.SECONDS);break;
   case "decision":if(input.optString("action").equals("decide")){long revision=SystemAi.config().getLong("revision");SystemAi.requireEnabled();answer=decisions.control(input);SystemAi.requireEnabled();if(revision!=SystemAi.config().getLong("revision"))throw new IOException("System AI settings changed; this result was cancelled");}else answer=decisions.control(input);break;
   case "skillCredential":answer=SkillCredentials.control(input);break;
   case "workspaceTextFiles":answer=WorkspaceTextFiles.control(input);break;
   case "memory":answer=MemoryBridge.control(input);break;
   case "proactiveEvents":if(uid!=0&&uid!=1000&&uid!=2000)throw new SecurityException("PERMISSION_DENIED");answer=ProactiveEvents.shared().control(input);break;
   // First-party event producers: only the Assistant's signature-checked event-source provider (UID 1000) or root names a producer.
   case "proactiveEventSource":if(uid!=0&&uid!=1000)throw new SecurityException("PERMISSION_DENIED");answer=ProactiveEvents.shared().produce(input);break;
   // HaiPro work items, heartbeat and remote nodes: the Agent and ADB (root/system/shell) only.
   case "liveBase":answer=LiveOsFamilies.installedBase(uid,input);break;
   case "haipro":if(uid!=0&&uid!=1000&&uid!=2000)throw new SecurityException("PERMISSION_DENIED");answer=HaiproControl.shared().control(input);break;
   case "systemAi":answer=SystemAi.control(input);break;
   case "byok":answer=byok.control(input);break;
   case "ui":answer=SystemAi.ui(input);break;
   case "matter":answer=MatterBridge.control(input);break;
   case "matterAudio":answer=AudioBridge.control(input);break;
   case "mainReply":answer=AgentViews.mainReplyRead(input);break;
   case "diningPollInput":answer=DiningPollInput.control(input);break;
   case "liveTask":Call live=new Call("taku/liveTask",input);if(!enqueue(live))throw new IOException("BUSY");answer=live.result.get(40,TimeUnit.SECONDS);break;
   case "agyGemini":
    if("use".equals(input.optString("action"))){
     // The switch itself is the existing connection select: refused while tasks run.
     String model=AgyGemini.prepareUse(input.optString("model"));
     Call use=new Call("taku/modelConnection",new JSONObject().put("action","select").put("mode",AgyAcpSessions.AGY).put("model",model));
     if(!enqueue(use))throw new IOException("Runtime is busy. Please retry later");
     use.result.get(30,TimeUnit.SECONDS);answer=AgyGemini.read(false);
    }else answer=AgyGemini.control(input);
    break;
   case "rpc": {
    String method=input.getString("method");
    if(!allowed(method))throw new IOException("This interface is not part of the locked native protocol");
    JSONObject params=input.optJSONObject("params");
    if(method.equals("plugin/list")) {
     if(params==null)params=new JSONObject();
     if(params.isNull("marketplaceKinds"))params.put("marketplaceKinds",new JSONArray().put("local"));
    }
    Call call=new Call(method,params);call.fromClient=true;
    if(!enqueue(call))throw new IOException("Runtime is busy. Please retry later");
    answer=call.result.get(40,TimeUnit.SECONDS);
    // A client's rename is a title set by hand: a generated title never replaces it.
    if(method.equals("thread/name/set")&&params!=null)ThreadActivity.titleSetByUser(params.optString("threadId"));
    break;
   }
   default:throw new IOException("Unsupported native operation");
  } } catch(Exception failure) {
   JSONObject error=new JSONObject().put("ok",false).put("message",publicError(failure));
   Throwable cause=failure;
   while(cause.getCause()!=null)cause=cause.getCause();
   if(cause instanceof SteerNotSubmitted)error.put("code","STEER_NOT_SUBMITTED");
   // The method-specific exception carries a stable code separately from its private diagnostic.
   if (("haipro".equals(input.optString("op")) || "liveBase".equals(input.optString("op"))) && cause instanceof HotPatchRejected issue)
       error.put("code", issue.code);
   if("systemAi".equals(input.optString("op")) && cause instanceof ImeReplyError ai
           && "rate_limited".equals(ai.code))error.put("code",ai.code);
   s.getOutputStream().write(error.toString().getBytes(StandardCharsets.UTF_8));
   return;
  }
  s.getOutputStream().write(new JSONObject().put("ok",true).put("result",answer).toString().getBytes(StandardCharsets.UTF_8));
 }catch(Exception failure){try{socket.getOutputStream().write(new JSONObject().put("ok",false).put("message",publicError(failure)).toString().getBytes(StandardCharsets.UTF_8));socket.close();}catch(Exception ignored){}}}
 /**
  * Root-only entry for scripted e2e (no model): run a phone tool as a session, or end its turn;
  * idleTimeout shortens how long screens that go idle afterwards stay open.
  */
 static JSONObject dedicatedScreensDebug(int uid, JSONObject input) throws Exception {
  if (uid != 0) throw new IOException("DEBUG_ROOT_ONLY");
  String thread = input.optString("threadId");
  switch (input.getString("action")) {
   case "tool": {
    String turn = UUID.randomUUID().toString();
    PhoneGestures.startTurn(thread, turn);
    JSONObject arguments = input.optJSONObject("arguments");
    try {
     return PhoneNativeTools.execute(new JSONObject().put("threadId", thread).put("turnId", turn)
       .put("tool", input.getString("tool")).put("arguments", arguments == null ? new JSONObject() : arguments));
    } finally {
     PhoneGestures.endTurn(thread, turn);
    }
   }
   case "turnEnded": {
    Thread release = DedicatedScreensOnDevice.shared().turnEnded(thread);
    if (release != null) release.join(30000);
    return new JSONObject().put("released", release != null);
   }
   case "idleTimeout": {
    long ms = input.getLong("ms");
    DedicatedScreensOnDevice.shared().idleTimeout(ms);
    return new JSONObject().put("idleMs", ms);
   }
   default:
    throw new IOException("UNKNOWN_DEBUG_ACTION");
  }
 }
 static void serveSession(LocalSocket socket,JSONObject input)throws Exception {
  try(SessionEvents.Subscription subscription=AgentViews.subscribe(input)){
   // Neither this writer nor its bounded queue executes on the app-server pump.
   ScheduledFuture<?> expiry=streamExpiry.schedule(()->{try{socket.close();}catch(IOException ignored){}},5,TimeUnit.MINUTES);
   try{
    socket.setSoTimeout(15000);
    OutputStream out=socket.getOutputStream();
    while(!subscription.ended()){
     String line=subscription.next(10000);
     if(line==null){if(subscription.ended())break;line=AgentViews.events.heartbeat(subscription.thread);}
     out.write((line+"\n").getBytes(StandardCharsets.UTF_8));out.flush();
    }
   }finally{expiry.cancel(false);}
  }
 }
 static JSONObject workspaceRuntime(String thread)throws Exception { try (CleanupWork.Held held6 = lock()) {
  JSONObject current=state.get(thread);JSONObject result=new JSONObject().put("activeTurnId",current==null?"":current.optString("activeTurnId"))
    .put("waitingForUser",hasPhoneQuestion(thread)).put("runtimeReady",CodexAppServer.shared!=null);
  int workers=0;for(Map.Entry<String,Set<Thread>> entry:phoneWorkers.entrySet())if(entry.getKey().startsWith(thread+"\n"))workers+=entry.getValue().size();
  result.put("workers",workers);
  result.put("pendingExecutions",admissions.pending(thread)).put("realtimeActive",admissions.realtimeActive(thread));
  if(current!=null)for(String key:new String[]{"completedTurn","cancellationCleanup"})if(current.has(key))result.put(key,new JSONObject(current.getJSONObject(key).toString()));
  return result;
 } }
 static void applyWorkspaceClose(String thread, String turn, Runnable close) throws Exception {
  try (CleanupWork.Held held = lock()) {
   synchronized (admissions) {
    JSONObject runtime = workspaceRuntime(thread);
    JSONObject completed = runtime.optJSONObject("completedTurn");
    if (completed != null && turn.equals(completed.optString("id")) && WorkspaceControl.isQuiescent(runtime)) close.run();
   }
  }
 }
 static String publicError(Throwable e){Throwable value=e;while(value.getCause()!=null)value=value.getCause();String text=value.getMessage();if(text==null||text.isEmpty())text="The native interface cannot complete this operation right now";return redact(text).substring(0,Math.min(500,redact(text).length()));}
 static String redact(String s){return s.replaceAll("eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+","[Authorization information hidden]").replaceAll("(?i)(Bearer\\s+|(?:token|secret|password|api_key)=)[^\\s&\"']+","$1[hidden]").replaceAll("sk-[A-Za-z0-9_-]{20,}","[Key hidden]").replaceAll("apikey_[A-Za-z0-9_-]{8,}","[Key hidden]");}
 static JSONArray toolDefinitions()throws Exception {return PhoneNativeTools.definitions();}
 /** Inbox calls run one at a time. A blocking call made while handling one (liveTask's goal read,
  * workspace preflight) still pumps provider events but never starts another inbox call. */
 static void tick()throws Exception {if(initializing||CodexAppServer.booting||draining)return;draining=true;try{drainInbox();}finally{draining=false;}}
 private static boolean draining;
 private static void drainInbox()throws Exception {for(int n=0;n<4;n++){Call call=inbox.poll();if(call==null)break;if(call.result.isDone())continue;try{if(call.method.equals("taku/modelConnection")){call.result.complete(ModelConnection.control(call.params));continue;}if(call.method.equals("taku/liveTask")){call.result.complete(CodexAppServer.liveTask(call.params));continue;}if(Set.of("turn/start","turn/steer","thread/realtime/start").contains(call.method)&&call.params!=null&&!DedicatedScreensOnDevice.shared().agentAdmitted(call.params.optString("threadId")))throw new IOException("SCREEN_AGENT_PAUSED");initializing=true;CodexAppServer server;try{server=CodexAppServer.shared();}finally{initializing=false;}if(call.method.equals("thread/start")){JSONObject p=call.params;if(p==null)p=new JSONObject();if(!p.has("cwd"))p.put("cwd","/data/local/agentos/work");if(!p.has("approvalPolicy"))p.put("approvalPolicy","never");if(!p.has("sandbox"))p.put("sandbox","danger-full-access");if(!p.has("dynamicTools"))p.put("dynamicTools",toolDefinitions());call.params=p;}server.nativeRequest(call);}catch(Exception e){admissions.failedBeforeSend(call.admission);call.result.completeExceptionally(e);}}}
 static boolean complete(JSONObject response)throws Exception {int id=response.optInt("id",-1);Call c=calls.remove(id);if(c==null)return false;c.responseReceived=true;if(response.has("error")){JSONObject error=response.getJSONObject("error");if(c.method.equals("turn/steer")&&error.optInt("code")==-32600&&error.optString("message").equals("no active turn to steer"))c.result.completeExceptionally(new SteerNotSubmitted());else c.result.completeExceptionally(new IOException(error.optString("message","The native interface returned an error")));return true;}JSONObject result=response.optJSONObject("result");if(result==null)result=new JSONObject().put("value",response.opt("result"));if(!c.cleanup){if(c.method.equals("thread/list"))SessionRemovalRuntime.filter(result);observe(c.method,c.params,result);}c.result.complete(result);return true;}
 static void observe(String method,JSONObject params,JSONObject result)throws Exception { try(CleanupWork.Held observeHeld=lock()){
  CodexAppServer.shared.rememberModel(method,params,result);
  if(method.equals("turn/start")&&params!=null)CodexAppServer.shared.nativeTurnStarted(params.optString("threadId"));
  if(method.equals("thread/realtime/stop")&&params!=null)admissions.realtimeStopped(params.getString("threadId"));
  if(method.equals("turn/interrupt")&&params!=null){PhoneGestures.endTurn(params.optString("threadId"),params.optString("turnId"));cancelPhoneWorkers(params.optString("threadId"),params.optString("turnId"));requests.values().removeIf(q->q.optJSONObject("params")!=null && q.optJSONObject("params").optString("threadId").equals(params.optString("threadId")));}
  if(method.equals("turn/interrupt")&&params!=null)AgentViews.interruptReply(params.optString("threadId"),params.optString("turnId"));
  if(result.has("thread")){
   JSONObject thread=result.getJSONObject("thread");String id=thread.getString("id");
   DedicatedScreensOnDevice.shared().observeRemovalThread(thread);
   if(method.equals("thread/start")||method.equals("thread/read")||method.equals("thread/resume"))threadAvailability(id,"current");
   if((method.equals("thread/read")||method.equals("thread/resume"))&&!MemoryGen.owns(id))AgentViews.prepareReply(id,HarnessCatalog.replyContract(),true);
   boolean metadata=method.equals("thread/resume")&&params!=null&&params.optBoolean("excludeTurns")||method.equals("thread/read")&&(params==null||!params.optBoolean("includeTurns"));
   if(metadata)AgentViews.saveMetadata(thread);else AgentViews.save(thread);
   if(method.equals("thread/start"))CodexAppServer.shared.rememberNativeThread(result);
   JSONObject view=AgentViews.snapshot(id);if(view!=null)result.put("thread",view);
   scheduleReferenceGrantRefresh(thread.optJSONArray("turns"), false);
  }
  if(method.equals("thread/turns/list")&&params!=null){
   String id=params.getString("threadId");if(!MemoryGen.owns(id))AgentViews.prepareReply(id,HarnessCatalog.replyContract(),true);
   boolean descending=!params.optString("sortDirection","desc").equals("asc"),hasCursor=!params.optString("cursor").isEmpty();
   JSONArray page=result.getJSONArray("data");
   AgentViews.mergeTurnPage(id,page,descending,descending?hasCursor:!hasCursor,params.optString("itemsView").equals("full"));
   JSONObject view=AgentViews.snapshot(id);if(view!=null)result.put("data",view.getJSONArray("turns"));
   scheduleReferenceGrantRefresh(page, descending);
  }
 } }

 /** Send read-only native turns because display projection can fold receipt text. */
 private static void scheduleReferenceGrantRefresh(JSONArray turns, boolean newestFirst) {
  if(turns!=null&&turns.length()>0)referenceGrantRefresh.execute(() -> NotebookBridge.refreshReferenceGrants(turns, newestFirst));
 }

 static JSONObject state(String thread)throws Exception { try (CleanupWork.Held held9 = lock()) {
  JSONObject r=state.containsKey(thread)?new JSONObject(state.get(thread).toString()):new JSONObject();JSONArray pending=new JSONArray();for(JSONObject q:requests.values()){String t=q.optJSONObject("params").optString("threadId");if(t.isEmpty()||t.equals(thread))pending.put(q);}r.put("executionScreen",DedicatedScreensOnDevice.shared().describe(thread));r.put("requests",pending);r.put("runtimeEvents",new JSONArray(globalEvents.toString()));r.put("ready",CodexAppServer.shared!=null);return r;
 } }
 /** Ordered, read-only snapshot for the system question cards. */
 static JSONObject pendingPhoneQuestions() throws Exception {
  try (CleanupWork.Held held = lock()) {
   JSONArray pending = new JSONArray();
   for (JSONObject request : requests.values()) {
    String method = request.getString("method");
    if (!method.equals("phone/askUser") && !method.equals("phone/confirmAction")) continue;
    JSONObject params = request.getJSONObject("params");
    if (!phoneTurnActive(params)) continue;
    JSONObject question = new JSONObject()
      .put("threadId", params.getString("threadId"))
      .put("turnId", params.getString("turnId"))
      .put("arguments", new JSONObject(params.getJSONObject("arguments").toString()));
    pending.put(new JSONObject().put("key", request.getString("key")).put("method", method).put("params", question));
   }
   return new JSONObject().put("requests", pending);
  }
 }
 static void threadAvailability(String thread,String state){AgentViews.threadAvailability(thread,state);}
 static void cancellation(String thread,JSONObject result)throws Exception { try (CleanupWork.Held held10 = lock()) {
  JSONObject current=state.computeIfAbsent(thread,k->new JSONObject());current.put("cancellationCleanup",result);
  if(!result.optBoolean("complete"))current.put("error","The conversation was interrupted, but the underlying process has not confirmed stopping. Check the results of any actions.");
 } }
 static JSONObject audio(String thread,long after)throws Exception { try (CleanupWork.Held held11 = lock()) {JSONArray data=new JSONArray();for(JSONObject a:audio.getOrDefault(thread,Collections.emptyList()))if(a.getLong("sequence")>after)data.put(a);return new JSONObject().put("frames",data);} }
 static void event(JSONObject event)throws Exception { event(event,false); }
 private static void event(JSONObject event,boolean agy)throws Exception { try (CleanupWork.Held held12 = lock()) {
  MemoryGen.event(event);
  String method=event.optString("method");JSONObject p=event.optJSONObject("params");if(p==null)return;
  if(p.optJSONObject("thread")!=null)DedicatedScreensOnDevice.shared().observeRemovalThread(p.getJSONObject("thread"));
  if(method.equals("serverRequest/resolved")){
   Object id=p.opt("requestId");
   for(Iterator<JSONObject> it=requests.values().iterator();it.hasNext();){
    JSONObject q=it.next();
    if(Objects.equals(String.valueOf(q.opt("id")),String.valueOf(id))){it.remove();questionGone(q);}
   }
   return;
  }
  String thread=p.optString("threadId");if(thread.isEmpty()){if(method.startsWith("fs/")||method.startsWith("hook/")||method.startsWith("remoteControl/")||method.equals("warning")||method.equals("configWarning")||method.equals("model/rerouted")||method.startsWith("project/")){globalEvents.put(new JSONObject().put("method",method).put("detail",redact(p.toString())));while(globalEvents.length()>16)globalEvents.remove(0);}return;}JSONObject s=state.computeIfAbsent(thread,k->new JSONObject());
  TurnStep.observe(s,method,p);
  if (method.equals("turn/started")) {
   String turn = p.getJSONObject("turn").getString("id");
   if (!turn.equals(s.optString("activeTurnId"))) {
    revokeLiveUi(thread,"");
    swipeGrants.remove(thread);
   }
   PhoneGestures.startTurn(thread, turn);
   s.put("activeTurnId", turn);
   phonePolicyChanges.keySet().removeIf(owner -> owner.startsWith(thread + "\n") && !owner.equals(thread + "\n" + turn));
   s.remove("error"); s.remove("plan"); s.remove("cancellationCleanup");
   WorkspaceAdmissions.TurnStart start = admissions.turnStarted(thread);
   if (start == WorkspaceAdmissions.TurnStart.REJECTED) {
    markPhoneTurnStopped(thread, turn);
    if (agy) AgyAcpChat.refused(thread, turn);
    else enqueue(new Call("turn/interrupt", new JSONObject().put("threadId", thread).put("turnId", turn)));
    tellParentIfClosed(thread);
   } else {
    PhoneNativeTools.bookingTurnStarted(thread, turn);
    if (start == WorkspaceAdmissions.TurnStart.HANDBACK) s.put("workspaceCloseSuppressedTurn", turn);
    DedicatedScreensOnDevice.shared().nativeTurnStarted(thread, turn, start == WorkspaceAdmissions.TurnStart.HANDBACK);
   }
  }
  if(method.equals("turn/completed")){JSONObject completed=p.getJSONObject("turn");String turn=completed.getString("id");PhoneGestures.endTurn(thread,turn);cancelPhoneWorkers(thread,turn);
   PhoneNativeTools.actionTurnEnded(thread,turn);
   phonePolicyChanges.remove(thread+"\n"+turn);
   boolean current=turn.equals(s.optString("activeTurnId"));
   requests.values().removeIf(q->{JSONObject params=q.optJSONObject("params");return params!=null&&thread.equals(params.optString("threadId"))&&(turn.equals(params.optString("turnId"))||(current&&params.optString("turnId").isEmpty()));});
   // Only a completion for a different running turn is stale. With no turn recorded (state rebuilt
   // after a reconnect, or a turn/started never seen) it still ends the turn: DedicatedScreens
   // checks its own active turn (or, for a lost start, the allocation the turn itself requested),
   // and completedTurn/error must be recorded (code review).
   if(!current){
    if(!s.optString("activeTurnId").isEmpty())return;
    // A repeated completion of the turn already recorded is a duplicate, not a lost start.
    JSONObject done=s.optJSONObject("completedTurn");
    if(done!=null&&turn.equals(done.optString("id")))return;
   }
   boolean successful=completed.getString("status").equals("completed")&&!turn.equals(s.optString("phoneStoppedTurnId"));
   boolean internalSteer = turn.equals(s.optString("workspaceCloseSuppressedTurn"));
   if (internalSteer) s.remove("workspaceCloseSuppressedTurn");
   DedicatedScreensOnDevice.shared().turnEnded(thread,turn,successful,
           internalSteer ? null : WorkspaceJevClose.forTurn(thread,completed));
   s.put("completedTurn",new JSONObject().put("id",turn).put("status",completed.getString("status")));s.remove("activeTurnId");JSONObject error=completed.optJSONObject("error");if(error!=null)s.put("error",redact(error.optString("message")));}
  if(method.equals("turn/plan/updated"))s.put("plan",p);
  if(method.equals("turn/diff/updated"))s.put("diff",redact(p.optString("diff")));
  if(method.equals("thread/tokenUsage/updated"))s.put("usage",p.optJSONObject("tokenUsage"));
  if(method.equals("thread/goal/updated"))s.put("goal",p.optJSONObject("goal"));
  if(method.equals("thread/goal/cleared"))s.remove("goal");
  if(method.equals("thread/queue/changed"))s.put("queue",p);
  if(method.equals("item/commandExecution/outputDelta")||method.equals("item/mcpToolCall/progress")){
   JSONObject outputs=s.optJSONObject("outputs");if(outputs==null){outputs=new JSONObject();s.put("outputs",outputs);}String id=p.optString("itemId");String previous=outputs.optString(id);String next=previous+redact(p.optString("delta",p.optString("message")));outputs.put(id,next.substring(Math.max(0,next.length()-16000)));
  }
  if(method.startsWith("thread/realtime/")){
   if(method.equals("thread/realtime/outputAudio/delta")){JSONObject a=new JSONObject(p.getJSONObject("audio").toString()).put("sequence",++audioSequence);List<JSONObject> frames=audio.computeIfAbsent(thread,k->new ArrayList<>());frames.add(a);while(frames.size()>24)frames.remove(0);}
   else if(method.contains("transcript/")){String transcript=s.optString("transcript")+p.optString("delta",p.optString("text"));s.put("transcript",transcript.substring(Math.max(0,transcript.length()-16000)));}
   else {s.put("realtime",new JSONObject().put("event",method).put("detail",redact(p.toString())));if(method.endsWith("closed")){audio.remove(thread);admissions.realtimeStopped(thread);}}
  }
 } }
 static void suppressWorkspaceClose(String thread, String turn) throws JSONException {
  try (CleanupWork.Held held = lock()) {
   JSONObject runtime = state.get(thread);
   if (runtime != null && turn.equals(runtime.optString("activeTurnId")))
    runtime.put("workspaceCloseSuppressedTurn", turn);
  }
 }
 /** A sub-agent whose screen the user closed was woken again: its parent is told why it never answers. */
 static void tellParentIfClosed(String thread) {
  DedicatedScreens.ParentNote note = DedicatedScreensOnDevice.shared().closedNote(thread);
  if (note != null) tellRunningTurn(note.parent(), note.text());
 }
 /**
  * Into the session's running turn only: a turn started for it would wake a session the user may
  * have stopped. Nobody waits for Codex's answer: a session left untold only waits longer.
  */
 static void tellRunningTurn(String thread, String text) {
  String why;
  try (CleanupWork.Held held = lock()) {
   JSONObject runtime = state.get(thread);
   if (runtime == null) return;
   String turn = runtime.optString("activeTurnId");
   if (turn.isEmpty()) return;
   JSONObject words = new JSONObject().put("type", "text").put("text", text);
   JSONObject params = new JSONObject().put("threadId", thread).put("expectedTurnId", turn);
   params.put("input", new JSONArray().put(words));
   if (enqueue(new Call("turn/steer", params))) {
    runtime.put("workspaceCloseSuppressedTurn", turn);
    return;
   }
   why = "Codex queue full";
  } catch (Exception error) {
   why = error.getMessage();
  }
  android.util.Log.w("TakuDedicatedScreens", "closed screen not told to " + thread + ": " + why);
 }
 static void request(CodexAppServer server,JSONObject event)throws Exception { try (CleanupWork.Held held13 = lock()) {
  String method=event.getString("method");JSONObject params=event.getJSONObject("params");
  if(method.equals("currentTime/read")){server.nativeReply(event.get("id"),new JSONObject().put("currentTimeAt",System.currentTimeMillis()/1000));return;}
  if(method.equals("item/tool/call")&&retiredPanelTool(params)){server.nativeReply(event.get("id"),PhoneNativeTools.failure("Scenario panel tools have been retired. Answer directly or use existing native capabilities."));return;}
  if(method.equals("item/tool/call")&&(params.optString("tool").startsWith("taku_phone")||params.optString("namespace").equals("taku_phone"))){phoneCall(server,event.get("id"),params);return;}
  String key=UUID.randomUUID().toString();requests.put(key,new JSONObject().put("key",key).put("id",event.get("id")).put("method",method).put("params",params));
 } }
 /**
  * One {@code taku_phone} tool call of [params]' thread and turn, from Codex or from agy's MCP adapter:
  * active-turn check, read-only/ask modes, question cards, policy barriers, then {@link #executePhone}.
  */
 static void phoneCall(Replies server,Object id,JSONObject params)throws Exception { try (CleanupWork.Held held = lock()) {
   if(!phoneTurnActive(params)||!server.stillValid()){server.nativeReply(id,matchesTool(params.optString("tool"),"surf")?PhoneSurf.toolResult(PhoneSurf.error("TURN_NOT_ACTIVE","The execution turn has stopped")):PhoneNativeTools.rejected(params,"This execution turn has stopped; the late phone operation was not performed"));return;}
   if(phonePolicyChanges.containsKey(params.optString("threadId")+"\n"+params.optString("turnId"))){executePhone(server,id,params);return;}
   String tool=params.optString("tool"), mode=phonePermissions.getOrDefault(params.optString("threadId"),"full");
   PhoneSurf.Prepared surf=null;
   if(matchesTool(tool,"surf")){
    try{params=new JSONObject(params.toString());surf=PhoneSurf.prepare(params);surfCalls.put(params,surf);}
    catch(Exception invalid){server.nativeReply(id,PhoneSurf.failure(invalid));return;}
   }
   boolean confirmation=matchesTool(tool,"confirm_action");
   if(matchesTool(tool,"ask_user") || confirmation) {
    PhoneGestures.releaseTurn(params.optString("threadId"),params.optString("turnId"));
    if(hasPhoneQuestion(params.optString("threadId"))) {
     server.nativeReply(id,PhoneNativeTools.failure("Wait for the user to answer the current question before asking for another choice"));return;
    }
    JSONObject snapshot=new JSONObject(params.toString());
    try { if(confirmation)snapshot.put("arguments",PhoneConfirmation.validate(params.getJSONObject("arguments")));else PhoneAskUser.validate(params.getJSONObject("arguments")); }
    catch(Exception invalid) { server.nativeReply(id,PhoneNativeTools.failure(confirmation?"A confirmation card requires a clear title, summary, 1 to 8 facts, and a confirmation button":"A question must be within 160 characters and contain 1 to 3 clear options"));return; }
    JSONObject shown=params.getJSONObject("arguments");
    DedicatedScreensOnDevice.shared().asked(params.optString("threadId"),shown.optString(confirmation?"title":"question"),shown.optString("returnTo"));
    queuePhoneCard(server,id,confirmation?"phone/confirmAction":"phone/askUser",snapshot);return;
   }
   boolean observation=matchesTool(tool,"propose_field_text")||tool.endsWith("device_info")||matchesTool(tool,"screen_status")||matchesTool(tool,"inspect_uber_upcoming")||tool.endsWith("observe_background")||tool.endsWith("memory_search")||tool.endsWith("memory_get")||matchesTool(tool,"notebook_recall")||matchesTool(tool,"notebook_read_video")||matchesTool(tool,"notebook_lists")||matchesTool(tool,"notebook_query")||matchesTool(tool,"apps")||(matchesTool(tool,"matter")&&params.optJSONObject("arguments")!=null&&params.getJSONObject("arguments").optString("action").equals("read"))||(matchesTool(tool,"events")&&ProactiveEvents.observation(params.optJSONObject("arguments")))||(matchesTool(tool,"audio")&&params.optJSONObject("arguments")!=null&&(params.getJSONObject("arguments").optString("action").equals("capabilities")||params.getJSONObject("arguments").optString("operation").equals("status")));
   if(surf!=null)observation=!surf.request().action().write;
   if(!observation&&mode.equals("readOnly")){server.nativeReply(id,PhoneNativeTools.rejected(params,"This conversation is read-only; the phone operation was blocked"));return;}
   if(!observation&&hasPhoneQuestion(params.optString("threadId"))){server.nativeReply(id,surf==null?PhoneNativeTools.rejected(params,"Wait for the user to handle the current confirmation before continuing phone operations"):PhoneSurf.toolResult(PhoneSurf.error("PERMISSION_DENIED","Wait for the current confirmation before another Surf write")));return;}
   if(PhoneNativeTools.observedAction(params)){
    try{params=PhoneNativeTools.bindActionTarget(params);}
    catch(Exception denied){server.nativeReply(id,PhoneNativeTools.rejected(params,publicError(denied)));return;}
   }
   if(!observation&&mode.equals("ask")){
    JSONObject visible=new JSONObject(params.toString()).put("reason",phoneApprovalReason(tool,params.optJSONObject("arguments")));
    if(surf!=null)surfCalls.put(visible,surf);
    queuePhoneCard(server,id,"phone/action/requestApproval",visible);return;
   }
   executePhone(server,id,params);return;
  } }
 private static String phoneApprovalReason(String tool,JSONObject args){
  if(matchesTool(tool,"live_ui"))return switch(args==null ? "" : args.optString("action")){
   case "publish" -> "Apply the checked LiveOS change to the running phone interface?";
   case "preview" -> "Compile and check this LiveOS proposal privately without applying it?";
   case "discard" -> "Discard this private LiveOS proposal?";
   case "undo" -> "Undo the latest LiveOS interface change and restore the previous version?";
   default -> "Allow this agent to inspect LiveOS interface source and version state?";
  };
  if(matchesTool(tool,"events"))return "Allow publishing this conversation event to other conversations that subscribed to it?";
  if(matchesTool(tool,"surf"))return "Allow Surf action "+(args==null?"":args.optString("action"))+" with the displayed arguments on this exact screen allocation?";
  if(matchesTool(tool,"prepare_foreground_draft"))return "Allow preparing a draft in the current conversation input field without sending it?";
  if(matchesTool(tool,"notebook_open"))return args!=null&&args.optString("destination").equals("source")
      ? "Allow opening the original post for this Notebook item on the main screen?"
      : "Allow opening this Notebook item on the main screen?";
  if(matchesTool(tool,"notebook_create_list"))return "Allow creating this Notebook list?";
  if(matchesTool(tool,"notebook_edit_list"))return "Allow updating this Notebook list?";
  if(matchesTool(tool,"notebook_edit"))return "Allow updating this Notebook item?";
  if(matchesTool(tool,"notebook_batch"))return args!=null&&args.optString("operation").equals("delete")
      ? "Allow deleting the selected Notebook items?" : "Allow moving the selected Notebook items?";
  return "Allow this phone operation on the independent background screen: "+tool+"?";
 }
 private static void queuePhoneCard(Replies server, Object id, String method, JSONObject params) throws JSONException {
  swipeGrants.remove(params.getString("threadId"));
  String key = UUID.randomUUID().toString();
  requests.put(key,new JSONObject().put("key",key).put("id",id).put("method",method).put("params",params));
  replySinks.put(key,server);
 }
 static boolean matchesTool(String tool,String name){return tool.equals(name)||tool.endsWith("."+name)||tool.endsWith("/"+name)||tool.endsWith("__"+name);}
 /** A frozen thread can still call the retired namespace; answer it with a real failure, never an approval card. */
 static boolean retiredPanelTool(JSONObject params){
  String tool=params.optString("tool");
  return params.optString("namespace").equals("taku_panel")||tool.startsWith("taku_panel.")||tool.startsWith("taku_panel/")||tool.startsWith("taku_panel__");
 }
 static boolean phoneTurnActive(JSONObject params){if(SessionRemovalRuntime.pending(params.optString("threadId")))return false;JSONObject s=state.get(params.optString("threadId"));String turn=params.optString("turnId");return s!=null&&!turn.isEmpty()&&turn.equals(s.optString("activeTurnId"))&&!turn.equals(s.optString("phoneStoppedTurnId"));}
 /** Seal later phone calls without interrupting the handoff worker. An ended turn has no input to seal. */
 static void sealReviewInputs(JSONObject params)throws Exception { try (CleanupWork.Held held = lock()) {
  if(phoneTurnActive(params)) markPhoneTurnStopped(params.getString("threadId"),params.getString("turnId"));
 } }
 static boolean hasPhoneQuestion(String thread){return requests.values().stream().anyMatch(q->q.optJSONObject("params")!=null && thread.equals(q.optJSONObject("params").optString("threadId")) && (q.optString("method").equals("phone/askUser")||q.optString("method").equals("phone/confirmAction")||q.optString("method").equals("phone/action/requestApproval")));}
 static void executePhone(Replies server,Object id,JSONObject params){executePhone(server,id,params,false);}
 static void executePhone(Replies server,Object id,JSONObject params,boolean approved){ try (CleanupWork.Held held14 = lock()) {
  if(!phoneTurnActive(params)||!server.stillValid()){try{server.nativeReply(id,matchesTool(params.optString("tool"),"surf")?PhoneSurf.toolResult(PhoneSurf.error("TURN_NOT_ACTIVE","The execution turn has stopped")):PhoneNativeTools.rejected(params,"This execution turn has stopped; the phone operation was not performed"));}catch(Exception ignored){}return;}
  String owner=params.optString("threadId")+"\n"+params.optString("turnId");
  List<CompletableFuture<String>> changes=phonePolicyChanges.containsKey(owner)?new ArrayList<>(phonePolicyChanges.get(owner)):List.of();
  PhoneSurf.Prepared surf=surfCalls.remove(params);
  boolean surfTool=matchesTool(params.optString("tool"),"surf");
  boolean liveUi=matchesTool(params.optString("tool"),"live_ui");
  boolean turnBound = liveUi || surfTool || PhoneNativeTools.observedAction(params);
  String mode=phonePermissions.getOrDefault(params.optString("threadId"),"full");
  PhoneNativeTools.Dispatch dispatch=liveUi
    ? ("full".equals(mode)||(approved&&"ask".equals(mode))
        ? bindLiveUi(server,params,owner) : ()->PhoneNativeTools.failure("PERMISSION_DENIED"))
    : PhoneNativeTools.bindForDispatch(params,approved);
  Thread worker=new Thread(()->{
   boolean answered=false;
   try{
    if(Thread.currentThread().isInterrupted())return;
    // The last check before acting: an agy call whose turn or grant ended meanwhile does nothing.
    if(!server.stillValid()){answered=true;server.nativeReply(id,PhoneNativeTools.failure("This execution turn has stopped; the phone operation was not performed"));return;}
    JSONObject result;
    if(changes.isEmpty())result=surf==null?dispatch.run():PhoneSurf.execute(surf,approved);
    else {StringJoiner text=new StringJoiner("\n");for(CompletableFuture<String> change:changes)text.add(change.get());result=surfTool?PhoneSurf.toolResult(PhoneSurf.error("PERMISSION_DENIED",text.toString())):PhoneNativeTools.rejected(params,text.toString());}
    if(!Thread.currentThread().isInterrupted()){
     try (CleanupWork.Held held23 = lock()){
      if(turnBound&&!phoneTurnActive(params))return;
      answered=true;
      server.nativeReply(id,result);
      // Keep the barrier until delivery, so concurrent calls cannot act before reevaluation.
      List<CompletableFuture<String>> pending=phonePolicyChanges.get(owner);if(pending!=null){pending.removeAll(changes);if(pending.isEmpty())phonePolicyChanges.remove(owner);}
     }
    }
   }catch(Exception error){if(!answered && !Thread.currentThread().isInterrupted() && !(error instanceof InterruptedException))try{
     try(CleanupWork.Held held=lock()){if(!turnBound||phoneTurnActive(params)){answered=true;server.nativeReply(id,surfTool?PhoneSurf.failure(error):PhoneNativeTools.failure(publicError(error)));}}
    }catch(Exception ignored){}
   }finally{if(!answered)server.abandoned(id);try (CleanupWork.Held held24 = lock()){liveUiWorkers.remove(Thread.currentThread());Set<Thread> workers=phoneWorkers.get(owner);if(workers!=null){workers.remove(Thread.currentThread());if(workers.isEmpty())phoneWorkers.remove(owner);}}}
  },"phone-native-tool");
  if(liveUi)liveUiWorkers.add(worker);
  phoneWorkers.computeIfAbsent(owner,k->new HashSet<>()).add(worker);worker.start();
 } }
 static void cancelPhoneWorkers(String thread,String turn){ try (CleanupWork.Held held16 = lock()) {
  revokeLiveUi(thread,turn);
  revokeTurnSwipe(thread,turn);
  for(Map.Entry<String,Set<Thread>> entry:phoneWorkers.entrySet())if(entry.getKey().equals(thread+"\n"+turn) || (turn.isEmpty()&&entry.getKey().startsWith(thread+"\n")))for(Thread worker:entry.getValue())interruptPhoneWorker(worker);
  PhoneSurf.turnEnded(thread,turn);
 } }
 static void stopPhoneTurn(String thread,String turn)throws Exception{ try (CleanupWork.Held held18 = lock()) {
  markPhoneTurnStopped(thread,turn);
  phonePolicyChanges.remove(thread+"\n"+turn);
  cancelPhoneWorkers(thread,turn);
  requests.values().removeIf(q->{JSONObject p=q.optJSONObject("params");return p!=null&&thread.equals(p.optString("threadId"))&&(turn.equals(p.optString("turnId"))||p.optString("turnId").isEmpty());});
  settleRemoved();
 } }
 static void reject(String key)throws Exception { try (CleanupWork.Held held19 = lock()) {JSONObject r=requests.remove(key);Replies sink=replySinks.remove(key);if(r!=null){questionGone(r);if(sink==null)sink=CodexAppServer.shared;sink.nativeReject(r.get("id"));}} }
 /** A validated answer to a card ends it; adds the Apps handed over while it waited, if any. */
 static JSONObject handedOver(JSONObject params,JSONObject answer)throws Exception {
  JSONObject note=DedicatedScreensOnDevice.shared().questionEnded(params.optString("threadId"));
  return note==null?answer:answer.put("handedOver",note);
 }
 /** A card gone unanswered no longer holds the session's Apps for the user. */
 static void questionGone(JSONObject request)throws Exception {
  String method=request.optString("method");JSONObject params=request.optJSONObject("params");
  if(params!=null&&(method.equals("phone/askUser")||method.equals("phone/confirmAction")))DedicatedScreensOnDevice.shared().questionEnded(params.optString("threadId"));
 }
 static JSONObject respond(String key,JSONObject payload)throws Exception { try (CleanupWork.Held held20 = lock()) {
  JSONObject r=requests.get(key);if(r==null)throw new IOException("The request has ended. Check the latest task status");
  String method=r.optString("method");JSONObject params=r.getJSONObject("params");Object id=r.get("id");
  if(Set.of("phone/action/requestApproval","phone/confirmAction","phone/askUser").contains(method)&&!phoneTurnActive(params)){
   requests.remove(key);settleRemoved();throw new IOException("The turn associated with this confirmation has stopped");
  }
  if(payload==null)throw new IOException("Invalid response format");
  Replies server=replySinks.get(key);if(server==null)server=CodexAppServer.shared;if(server==null)throw new IOException("The runtime is temporarily unavailable. Check the latest task status");
  JSONObject reply;boolean executePhoneApproved=false;
  if(method.equals("phone/action/requestApproval")) {
   Object decision=payload.get("decision");
   if(!(decision instanceof String)||!Set.of("accept","decline","cancel").contains(decision))throw new IOException("Select an action that is actually displayed");
   executePhoneApproved=decision.equals("accept");reply=executePhoneApproved?null:
     matchesTool(params.optString("tool"),"surf")?PhoneSurf.toolResult(PhoneSurf.error("PERMISSION_DENIED","The user cancelled this Surf operation")):PhoneNativeTools.rejected(params,"The user cancelled this phone operation");
  }else if(method.equals("phone/confirmAction")) {
   JSONObject answer=PhoneConfirmation.answer(params.getJSONObject("arguments"),payload)
     .put("confirmationId",key).put("threadId",params.optString("threadId")).put("turnId",params.optString("turnId"));
   reply=PhoneNativeTools.text(handedOver(params,answer).toString());
  }else if(method.equals("phone/askUser")) {
   reply=PhoneNativeTools.text(handedOver(params,PhoneAskUser.answer(params.getJSONObject("arguments"),payload)).toString());
  }else reply=new JSONObject(payload.toString());
  // Consume only a fully validated response, before publishing it or starting its action.
  // Delivery can be uncertain after a write failure: never restore a replayable approval.
  requests.remove(key);replySinks.remove(key);
  try { if(executePhoneApproved)executePhone(server,id,params,true);else server.nativeReply(id,reply); }
  catch(Exception error){IOException uncertain=new IOException("Response delivery has not been confirmed. Check the latest task status and do not confirm again.");uncertain.addSuppressed(error);throw uncertain;}
  return new JSONObject();
 } }
 static void closed(){ try (CleanupWork.Held held21 = lock()) {
  // Agy conversations do not run on Codex: a Codex restart leaves their turns, screens, phone
  // workers, cards, permission modes and projections alone (ownership unknown counts as agy).
  java.util.function.Predicate<String> agy=NativeBridge::agyOrUnknown;
  // Only Codex conversations' admission tickets go: an agy hand-back ticket in flight stays.
  swipeGrants.keySet().removeIf(thread->!agy.test(thread));
  AgentViews.runtimeClosed(agy);admissions.clear(agy);
  for(String thread:new ArrayList<>(state.keySet()))if(!agy.test(thread)){revokeLiveUi(thread,"");PhoneSurf.turnEnded(thread,"");}
  surfCalls.keySet().removeIf(call->!agy.test(call.optString("threadId")));
  if(AgyAcpChat.anyRunning()){for(String thread:new ArrayList<>(state.keySet()))if(!agy.test(thread))try{PhoneGestures.cancelThreadChecked(thread);}catch(Exception ignored){}}
  else PhoneGestures.cancelAll();
  // No Codex turn running now ever ends, so nothing else would free their dedicated screens.
  DedicatedScreensOnDevice.shared().codexGone(agy);
  for(Iterator<Map.Entry<String,Set<Thread>>> it=phoneWorkers.entrySet().iterator();it.hasNext();){
   Map.Entry<String,Set<Thread>> entry=it.next();if(agy.test(ownerThread(entry.getKey())))continue;
   for(Thread worker:entry.getValue())interruptPhoneWorker(worker);it.remove();
  }
  phonePolicyChanges.keySet().removeIf(owner->!agy.test(ownerThread(owner)));PhoneNativeTools.clearBookingTurns();
  requests.values().removeIf(q->!AgyAcpSessions.AGY.equals(q.optString("runtime"))&&!agy.test(q.optJSONObject("params")==null?"":q.optJSONObject("params").optString("threadId")));
  state.keySet().removeIf(thread->!agy.test(thread));audio.clear();phonePermissions.keySet().removeIf(thread->!agy.test(thread));
  while(globalEvents.length()>0)globalEvents.remove(0);for(Call c:calls.values())c.result.completeExceptionally(new IOException("The runtime restarted"));calls.clear();
  PhoneNativeTools.clearActionReceipts();
  settleRemoved();
 } }
 private static String ownerThread(String owner){int cut=owner.indexOf('\n');return cut<0?owner:owner.substring(0,cut);}
}
