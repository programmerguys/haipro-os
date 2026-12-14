package org.agentos.lab;

import java.io.File;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Pre-swap boot test for a staged Broker jar. {@link OtaUpdateManager} runs it in a separate
 * {@code app_process} with {@code CLASSPATH} set to the staged jar, before the live jar is touched: the
 * Broker's entry classes must load and link, and the update engine must start on a scratch directory (so the
 * new jar can still read OTA state, commit its own swap and roll back). Prints {@link OtaUpdateManager#SELFTEST_OK}
 * and exits 0, or exits 1. It never binds a socket, takes the Broker lock or touches live state.
 */
public final class OtaSelfTest {
    static final List<String> ENTRY_CLASSES = List.of("org.agentos.lab.TaskBroker", "org.agentos.lab.NativeBridge",
            "org.agentos.lab.HaiproControl", "org.agentos.lab.RemoteNodeBridge", "org.agentos.lab.OtaUpdateManager",
            "org.agentos.lab.ProactiveEvents", "org.json.JSONObject");

    private OtaSelfTest() {}

    // Loading one consumer does not link every method it might call. Resolve the actual descriptors
    // without initializing the live catalog, opening a connection or requiring an installed program.
    // Class names keep the small, Android-free OTA host fixture independent of the full broker.
    private static Class<?> brokerType(String name) throws ClassNotFoundException {
        return Class.forName("org.agentos.lab." + name, false, OtaSelfTest.class.getClassLoader());
    }

    private static void method(Class<?> owner, String name, boolean isStatic, Class<?> result,
                               Class<?>... arguments) throws NoSuchMethodException {
        var member = owner.getDeclaredMethod(name, arguments);
        if (member.getReturnType() != result || Modifier.isPrivate(member.getModifiers())
                || Modifier.isStatic(member.getModifiers()) != isStatic)
            throw new NoSuchMethodException(owner.getName() + "." + name);
    }

    private static void field(Class<?> owner, String name, boolean isStatic, Class<?> type)
            throws NoSuchFieldException {
        var member = owner.getDeclaredField(name);
        if (member.getType() != type || Modifier.isPrivate(member.getModifiers())
                || Modifier.isStatic(member.getModifiers()) != isStatic)
            throw new NoSuchFieldException(owner.getName() + "." + name);
    }

    private static void linkChatInput() throws ReflectiveOperationException {
        Class<?> hint = brokerType("BrokerSkillHint");
        Class<?> chat = brokerType("AgyAcpChat");
        Class<?> prepared = brokerType("AgyAcpChat$PreparedInput");
        Class<?> files = brokerType("AgyAcpPrompt$Files");
        field(hint, "LIVE", true, hint);
        method(brokerType("ThreadActivity"), "mainThread", true, String.class);
        method(brokerType("AgentSkills"), "refreshFromFiles", true, JSONArray.class);
        method(brokerType("AgentSkills"), "selected", true, JSONArray.class, String.class);
        method(brokerType("BrokerProgramClient"), "invoke", true, JSONObject.class, String.class, JSONObject.class);
        method(hint, "append", false, JSONObject.class, JSONArray.class, File.class, String.class, JSONObject.class);
        method(chat, "input", true, prepared, File.class, JSONObject.class, String.class, hint);
        field(prepared, "hint", false, JSONObject.class);
        field(prepared, "content", false, JSONArray.class);
        method(brokerType("AgyAcpPrompt"), "blocks", true, JSONArray.class, JSONArray.class, boolean.class, files);
        method(brokerType("AgyAcpPrompt"), "prompt", true, JSONArray.class, List.class, JSONArray.class, boolean.class, files);
        field(brokerType("AgyAcpRuntime$TurnRequest"), "promptWritten", false, boolean.class);
        method(chat, "confirmHintWrite", true, void.class, File.class, String.class, String.class);
    }

    public static void main(String[] args) {
        try {
            System.out.println(run(args.length == 1 ? new File(args[0]) : null));
            System.exit(0);
        } catch (Throwable failure) {
            System.out.println("HAIPRO_OTA_SELFTEST_FAILED " + failure.getClass().getSimpleName() + ": " + failure.getMessage());
            System.exit(1);
        }
    }

    static String run(File scratch) throws Exception {
        if (scratch == null || !scratch.isDirectory()) throw new IllegalArgumentException("SCRATCH_REQUIRED");
        ClassLoader loader = OtaSelfTest.class.getClassLoader();
        for (String name : ENTRY_CLASSES) {
            Class<?> type = Class.forName(name, false, loader);
            type.getDeclaredMethods(); // Resolve types referenced by the entry signatures.
        }
        linkChatInput();
        OtaUpdateManager.Device inert = new OtaUpdateManager.Device() {
            @Override public OtaUpdateManager.Result exec(List<String> argv, Map<String, String> env, long timeoutMs) { return new OtaUpdateManager.Result(1, ""); }
            @Override public void restartBroker() { throw new IllegalStateException("SELFTEST_NO_RESTART"); }
            @Override public void halt(int status) { throw new IllegalStateException("SELFTEST_NO_HALT"); }
        };
        OtaUpdateManager manager = new OtaUpdateManager(scratch, url -> { throw new java.io.IOException("SELFTEST_OFFLINE"); }, inert,
                System::currentTimeMillis, Runnable::run, false);
        if (!"idle".equals(manager.status().optString("state"))) throw new IllegalStateException("SELFTEST_STATE");
        if (!"none".equals(manager.guard())) throw new IllegalStateException("SELFTEST_GUARD");
        return OtaUpdateManager.SELFTEST_OK + " v" + OtaUpdateManager.VERSION;
    }
}
