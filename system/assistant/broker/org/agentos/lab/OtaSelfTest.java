package org.agentos.lab;

import java.io.File;
import java.util.List;
import java.util.Map;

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
            type.getDeclaredMethods(); // Forces linking: a missing class or method fails here, not after the swap.
        }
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
