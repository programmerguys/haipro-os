package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.json.JSONObject;

/** Host stand-ins for ModelConnection's neighbours. ModelConnection and ModelConnectionFile are production sources. */
final class TaskBroker {
    static File TASKS = new File(System.getProperty("java.io.tmpdir"), "agy-connection-tasks-unused");
    static String read(File f) throws Exception { return new String(Files.readAllBytes(f.toPath()), "UTF-8"); }
    static String command(String... a) throws Exception { throw new IOException("no device"); }
}
final class MagpieSettings {
    /** Settings.Global stand-in for the Magpie scene bindings. */
    static final Map<String, String> scenes = new HashMap<>();
    static final List<String> binds = new ArrayList<>();
    static String bindModel(String scene, String model, boolean replace) { binds.add(scene + "=" + model); scenes.put(scene, "group/route-" + scene); return scenes.get(scene); }
    static String scene(String scene) { return scenes.getOrDefault(scene, ""); }
}
final class NativeBridge {
    static final Map<Integer, Object> calls = new ConcurrentHashMap<>();
    static final Map<String, JSONObject> state = new LinkedHashMap<>();
    private static final ReentrantLock lock = new ReentrantLock();
    static CleanupWork.Held lock() { return CleanupWork.lock(lock); }
    static String read(InputStream in, int limit) throws IOException { return new String(in.readAllBytes(), "UTF-8"); }
}
final class CodexAppServer {
    static JSONObject currentRequest;
    static CodexAppServer shared;
    static int closes;
    void close() { closes++; }
}
final class AgentAccount { static boolean refreshRequested; }
final class AgyAcpChat {
    static boolean running;
    static String offered = "gemini-3.8-flash";
    static final List<String> prepared = new ArrayList<>();
    static boolean anyRunning() { return running; }
    static JSONObject connectionView() throws Exception { return new JSONObject().put("state", "ready"); }
    static String prepareUse(String model) throws Exception {
        prepared.add(model);
        String picked = model.isEmpty() ? offered : model;
        if (!picked.equals(offered) && !picked.equals("gemini-4-pro")) throw new IOException("AGY_MODEL_UNAVAILABLE");
        return picked;
    }
}
