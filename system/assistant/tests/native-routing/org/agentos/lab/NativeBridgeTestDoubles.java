package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import org.json.JSONArray;
import org.json.JSONObject;

final class LiveUiPhoneTool {
    static volatile String discarded;
    static volatile java.util.function.BooleanSupplier last;
    static final AtomicInteger count = new AtomicInteger();
    static JSONObject call(String thread,String turn,JSONObject args,java.util.function.BooleanSupplier cancelled) throws Exception {
        if(NativeBridge.lockHeld())throw new IllegalStateException("UI work cannot hold the bridge lock");
        count.incrementAndGet();
        last = cancelled;
        JSONObject result = new JSONObject().put("thread",thread).put("turn",turn).put("action",args.getString("action"));
        if ("preview".equals(args.getString("action"))) result.put("outcome","checked")
                .put("planDigest","opaque").put("checks",new JSONObject().put("outcome","compile_only"));
        return result;
    }
    static void discardTurn(String thread,String turn) { discarded=thread+"/"+turn; }
}

/** Host-only endpoints. NativeBridge and its confirmation validation are production sources. */
final class PhoneNativeTools {
    @FunctionalInterface interface Dispatch { JSONObject run() throws Exception; }
    static boolean observedAction(JSONObject call){return false;}
    static JSONObject bindActionTarget(JSONObject call){return call;}
    static void actionTurnEnded(String thread,String turn) {}
    static void clearActionReceipts() {}
    static JSONObject rejected(JSONObject call,String reason) throws Exception {return failure(reason);}
    static Dispatch bindForDispatch(JSONObject call,boolean approved) { return () -> execute(call); }
    static void bookingTurnStarted(String thread, String turn) {}
    static void clearBookingTurns() {}
    static final AtomicInteger executions=new AtomicInteger();
    static volatile CountDownLatch entered=new CountDownLatch(1),interrupted=new CountDownLatch(1);
    static JSONArray definitions() { return new JSONArray(); }
    static JSONObject text(String value) throws Exception { return new JSONObject().put("success",true).put("text",value); }
    static JSONObject failure(String value) throws Exception { return text(value).put("success",false); }
    static JSONObject execute(JSONObject params) throws Exception {
        executions.incrementAndGet();
        JSONObject args=params.optJSONObject("arguments");
        if(args!=null && args.optBoolean("block")) {
            entered.countDown();
            try { new CountDownLatch(1).await(); }
            catch(InterruptedException stopped) { interrupted.countDown();throw stopped; }
        }
        return text("executed");
    }
    static void nextBlockingCall() { entered=new CountDownLatch(1);interrupted=new CountDownLatch(1); }
}
final class PhoneSurf {
    static final class Action { final boolean write = false; }
    record Request(Action action) {}
    record Prepared(Request request) {}
    static Prepared prepare(JSONObject params) { throw new AssertionError("Surf requires Android"); }
    static JSONObject execute(Prepared prepared, boolean approved) { throw new AssertionError("Surf requires Android"); }
    static JSONObject failure(Exception error) throws Exception { return PhoneNativeTools.failure(error.getMessage()); }
    static JSONObject toolResult(JSONObject result) throws Exception { return PhoneNativeTools.failure(result.getString("message")); }
    static JSONObject error(String code, String message) { return new JSONObject().put("code", code).put("message", message); }
    static void turnEnded(String thread, String turn) {}
}

final class PhoneGestures {
    static volatile String badCancellation="";
    static final java.util.List<String> cancellations=new java.util.concurrent.CopyOnWriteArrayList<>();
    static void cancelThreadChecked(String thread)throws Exception {
        cancellations.add(thread);
        if(thread.equals(badCancellation))throw new IOException("synthetic cancellation failure");
    }
    static void releaseTurn(String thread,String turn) {}
    static void endTurn(String thread,String turn) {}
    static void startTurn(String thread,String turn) {}
    static void cancelAll() {}
}
final class WorkspaceExecutionRuntime {static void initialize() {}}
final class GeminiDecisions { JSONObject control(JSONObject input) { return new JSONObject(); } }
final class HarnessCatalog {
    static volatile boolean unavailable;
    static String asset(String path) throws IOException {
        if (unavailable) throw new IOException("older APK");
        if (NativeBridge.lockHeld()) throw new AssertionError("design reference read under bridge lock");
        return java.nio.file.Files.readString(java.nio.file.Path.of("system/assistant",path));
    }
    static File apk() { return new File("unused-host-test.apk"); }
    static JSONObject replyContract() { return new JSONObject(); }
}
final class ModelConnection {
    static JSONArray catalog() { throw new AssertionError("Model catalog is outside this routing test"); }
    static JSONArray publicModels(JSONArray catalog) { throw new AssertionError("Model catalog is outside this routing test"); }
    static boolean local() {return false;}
    static volatile boolean agyDefault;
    static boolean agyDefault() {return agyDefault;}
    static String mode() {return agyDefault?"agy_acp":"openai";}
    /** Set by tests that need Codex to fail to start. */
    static volatile java.util.List<String> commandOverride;
    static java.util.List<String> command() {if(commandOverride!=null)return commandOverride;return java.util.List.of(System.getProperty("java.home")+"/bin/java","-cp",System.getProperty("java.class.path"),"org.agentos.lab.CodexTaskOwnershipTest","runtime");}
    static String codexModel() {return "host-model";}
    static JSONObject settings() {return new JSONObject().put("model","host-model");}
    static JSONObject read() {return new JSONObject();}
    static JSONObject control(JSONObject input) {return new JSONObject();}
}
final class TakuChatMemory { static void request(String method,JSONObject params,boolean fromClient,java.util.concurrent.CompletableFuture<JSONObject> result) {} static void taskTurn(JSONObject task,JSONObject params) {} static void event(JSONObject event) {} }
final class MemoryBridge { static JSONObject control(JSONObject input) { return new JSONObject(); } }
final class MemoryGen {
    static final java.util.List<JSONObject> events=new java.util.ArrayList<>();
    static void event(JSONObject event) { events.add(new JSONObject(event.toString())); }
    static boolean owns(String thread) {return false;}
}
final class AudioConfigBridge { static void start() { throw new AssertionError("Audio service is outside this routing test"); } }
final class AppPermissionPolicy {
    static boolean isRootSocketAllowed(int uid) { throw new AssertionError("App permissions are outside this routing test"); }
    static JSONObject control(JSONObject input, int uid) { throw new AssertionError("App permissions are outside this routing test"); }
}
final class MatterBridge { static JSONObject control(JSONObject input) { throw new AssertionError("Matter service is outside this routing test"); } }
final class AudioBridge { static JSONObject control(JSONObject input) { throw new AssertionError("Audio commands are outside this routing test"); } }
final class DiningPollInput { static JSONObject control(JSONObject input) { throw new AssertionError("Dining input is covered by DiningBrokerTest"); } }
final class SystemAi {
    static final SystemAiSettings.Store SETTINGS = null;
    static JSONObject config() throws Exception { return new JSONObject().put("revision",1); }
    static void requireEnabled() {}
    static JSONObject control(JSONObject input) { return new JSONObject(); }
    static JSONObject ui(JSONObject input) { throw new AssertionError("UI generation is outside this routing test"); }
}
final class PhoneExecutionScreens {
    static final class Admission {final long revision;Admission(long revision){this.revision=revision;}}
    interface Ledger {
        boolean agentAdmitted(String thread)throws Exception;
        Admission admission(String thread)throws Exception;
        boolean admissionCurrent(Admission grant)throws Exception;
        boolean turnStarted(String thread,Admission grant)throws Exception;
    }
}
final class DedicatedScreensOnDevice {
    static final DedicatedScreens shared = new DedicatedScreens();
    static DedicatedScreens shared() { return shared; }
}
final class DedicatedScreens implements PhoneExecutionScreens.Ledger {
    java.util.List<String> family=java.util.List.of("parent","child");
    private java.util.function.Predicate<String> fence=thread->false;
    void removalFence(java.util.function.Predicate<String> fence){this.fence=fence;}
    void observeRemovalThread(JSONObject thread){}
    java.util.Set<String> removalFamily(String root){java.util.Set<String> result=new java.util.LinkedHashSet<>(family);result.add(root);return result;}
    org.json.JSONArray removalResources(java.util.Set<String> sessions){
        org.json.JSONArray result=new org.json.JSONArray();
        for(String session:sessions)result.put(new JSONObject().put("session",session).put("resourceId",session));
        return result;
    }
    void removalCancelled(String thread){}
    void cleanupRemoval(JSONObject resource){gone.add(resource.getString("session"));}
    void forgetRemoved(java.util.Set<String> sessions){}
    long revision;boolean allowed=true,resumeRequired;
    public boolean agentAdmitted(String thread){return allowed&&!fence.test(thread);}
    public PhoneExecutionScreens.Admission admission(String thread)throws Exception {if(!allowed)throw new IOException("SCREEN_AGENT_PAUSED");return new PhoneExecutionScreens.Admission(revision);}
    public boolean admissionCurrent(PhoneExecutionScreens.Admission grant){return allowed&&grant!=null&&grant.revision==revision;}
    public boolean turnStarted(String thread,PhoneExecutionScreens.Admission grant){if(grant!=null?!admissionCurrent(grant):!allowed||resumeRequired)return false;resumeRequired=false;return true;}
    final java.util.Map<String,String> nativeTurns = new java.util.HashMap<>();
    final java.util.List<String> nativeCompletions = new java.util.ArrayList<>();
    void nativeTurnStarted(String thread,String turn) { nativeTurns.put(thread,turn); }
    final java.util.Set<String> handbackTurns = new java.util.HashSet<>();
    void nativeTurnStarted(String thread,String turn,boolean handback) { nativeTurnStarted(thread,turn); if(handback)handbackTurns.add(turn); }
    interface CloseDecision { void request(Runnable close); }
    Thread turnEnded(String thread,String turn,boolean successful,CloseDecision decision) {
        nativeCompletions.add(thread+" "+turn+" "+successful);
        nativeTurns.remove(thread,turn);
        return turnEnded(thread);
    }
    public JSONObject describe(String thread) {return new JSONObject().put("bound",false);}

    final java.util.List<String> turnsEnded = new java.util.concurrent.CopyOnWriteArrayList<>();
    Thread turnEnded(String thread) {
        turnsEnded.add(thread);
        return null;
    }
    /** Each session archived or deleted. */
    final java.util.List<String> gone = new java.util.concurrent.CopyOnWriteArrayList<>();
    Thread sessionGone(String thread) {
        gone.add(thread);
        return null;
    }
    void idleTimeout(long ms) {}
    /** Times Codex went away. */
    final java.util.concurrent.atomic.AtomicInteger codexGone = new java.util.concurrent.atomic.AtomicInteger();
    Thread codexGone() {
        codexGone.incrementAndGet();
        return null;
    }
    /** The sessions the last codexGone(keep) was told to leave alone. */
    volatile java.util.function.Predicate<String> lastKeep;
    Thread codexGone(java.util.function.Predicate<String> keep) {
        lastKeep = keep;
        return codexGone();
    }
    record ParentNote(String parent, String text) {}
    /** What a refused turn of each closed sub-agent tells its parent. */
    final java.util.Map<String, ParentNote> closed = new java.util.concurrent.ConcurrentHashMap<>();
    ParentNote closedNote(String thread) {
        return closed.get(thread);
    }
    /** Each card shown, as "thread text returnTo"; each card ended, by thread. */
    final java.util.List<String> asked = new java.util.concurrent.CopyOnWriteArrayList<>(),
            ended = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** What the next questionEnded returns. */
    volatile JSONObject handedOver;
    void asked(String thread, String text, String returnTo) {
        asked.add(thread + " " + text + " " + returnTo);
    }
    JSONObject questionEnded(String thread) {
        ended.add(thread);
        JSONObject note = handedOver;
        handedOver = null;
        return note;
    }
}
final class WorkspaceControl {
    static JSONObject control(JSONObject input){return new JSONObject();}
    static boolean isQuiescent(JSONObject runtime){throw new AssertionError("Workspace cleanup is outside this routing test");}
}
final class WorkspaceLaunch {
    static JSONObject launch(JSONObject input){throw new AssertionError("Workspace launch is outside this routing test");}
}
final class WorkspaceJevClose {
    static DedicatedScreens.CloseDecision forTurn(String thread,JSONObject completed){return close -> {};}
}
final class PhoneAppCatalog {static JSONObject requireLaunchable(String pkg){return new JSONObject();}}
final class PluginCreator {static JSONObject catalogAdd(java.nio.file.Path path){return new JSONObject();}}
final class SkillCredentials {static JSONObject control(JSONObject input){return new JSONObject();}}

/** These tests route phone tools; unrelated credential endpoints must not execute. */
final class ByokProviders {
    JSONObject control(JSONObject input) {throw new AssertionError("BYOK is outside this routing test");}
}

final class TurnProcesses {
    static final String OWNER_ENV="TAKU_TEST_OWNER";
    TurnProcesses(String instance) {}
    void starting(String thread) {}
    void interrupting(String thread,String turn) {}
    JSONObject event(JSONObject event) {return null;}
    JSONObject workspaceProof(String thread) {return new JSONObject();}
    void close() {}
}
final class HarnessContext {
    interface PrepareHook {void accept(JSONObject request) throws Exception;}
    static PrepareHook prepareHook;
    static boolean auditIncomplete;
    static void prepare(CodexAppServer server,String thread,JSONObject request) throws Exception {if(prepareHook!=null)prepareHook.accept(request);}
    static void event(JSONObject event) {}
    static String background(String thread) {return "";}
    static JSONObject seed() {return new JSONObject().put("text","");}
    static void started(String thread,JSONObject seed) {}
    static void turnStarted(String thread,String turn,String task) {}
    static JSONObject read(String thread) {return new JSONObject();}
}
final class AgentAccount {
    static void agyDirect(boolean ready, String message) {}
    static boolean refreshRequested;
    static void event(JSONObject event) {}
    static void gateway(boolean ready,String message) {}
    static void read(JSONObject account) {}
    static String loginId() {return "";}
    static void starting() {}
    static void started(JSONObject login) {}
    static void cancelled() {}
    static void failed() {}
}
final class AgentSkills {
    static void refresh(CodexAppServer server,boolean force) {}
    static JSONObject readWhileRunning(String thread) {return new JSONObject();}
    static JSONObject control(CodexAppServer server,String method,JSONObject params) {return new JSONObject();}
    static JSONArray selected(String thread) {return new JSONArray();}
}
final class SkillUninstall {static void recover(CodexAppServer server) {}}
final class NotebookBridge {
    static volatile BiConsumer<JSONArray, Boolean> refreshHook;

    static void refreshReferenceGrants(JSONArray turns, boolean newestFirst) {
        BiConsumer<JSONArray, Boolean> hook = refreshHook;
        if (hook != null) hook.accept(turns, newestFirst);
    }
}

// The routing fixtures keep conversation activity persistence outside their scope.
final class ThreadActivity {
    static void forget(String thread) {}
    static void titleSetByUser(String thread) {}
    static JSONObject regenerateTitle(String thread, boolean force) { throw new AssertionError("Titles are outside this fixture"); }
    static boolean replyPending(String thread) {return false;}
    static void restoreReply(String thread, String reply) {}
    static JSONObject fields(String thread, JSONObject row) {return row;}
    static void event(String method, JSONObject params, boolean named, long now, String reply) {}
    static boolean hasName(JSONObject thread) {return !thread.optString("name").isBlank();}
    static JSONObject markRead(String thread, long now) {
        throw new AssertionError("Thread activity is outside this fixture");
    }
}
