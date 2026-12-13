// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.json.JSONObject;

/** Count requests at each external backend boundary, including prefetch before model startup. */
final class AgyAcpChat {
    static int calls;
    static void run(File dir, JSONObject r, boolean pump) { calls++; }
    static void run(File dir, JSONObject r) { calls++; }
    static void ensureView(String thread) {}
    static boolean adoptedTask(String task) { return false; }
    static void reattachOrReap() {}
    static void restoreViews() {}
    static void resumeAdopted() {}
}
final class T3EngineChat {
    static int lookups, calls;
    static final Object HOOK = null;
    static JSONObject turn(File dir) {
        lookups++;
        try { return T3EngineManager.routed ? new JSONObject(TaskBroker.read(new File(dir, "request.json"))) : null; }
        catch (Exception e) { throw new AssertionError(e); }
    }
    static boolean anyBusy() { return false; }
    static boolean busy(String thread) { return false; }
    static void run(File dir, JSONObject r) { calls++; }
}
final class TurnPrefetch {
    static int calls;
    static void turn(String text) { calls++; }
    static void device() {}
}

// TaskBroker also links boot and Android services. Its main() is not run on the host.
final class RuntimeQueueRoot {
    static File select() { return new File(System.getProperty("java.io.tmpdir"), "live-author-turn"); }
    static boolean production(File root) { return false; }
}
final class LiveAuthor {
    static boolean enabled() { return false; }
    static String run(File dir, JSONObject request, String thread, String id, BooleanSupplier cancel) {
        throw new AssertionError("real model must not run");
    }
}
final class SkillUninstall { static void deleteTree(Path path) {} }
final class OtaNativeHealth { static void check() {} }
final class OtaUpdateManager {
    static void bootGuard(File root, Runnable health) {}
    static void brokerServing() {}
}
final class BoundedCommand {
    static String run(File dir, int timeout, String... args) { throw new AssertionError("device call"); }
}
final class CleanupWork {
    static boolean active() { return true; }
    static int timeout() { return 0; }
}
final class ProactiveEvents {
    static void taskFinishedShared(File dir, String outcome) {}
    static void install(File bus, File tasks, Consumer<String> notify) {}
}
final class HaiproControl {
    static void install(File root) {}
    static void hideSessions(Predicate<String> hidden) {}
    static void controlSessions(Object controller) {}
    static void attachLocalScreen(Object driver) {}
}
final class MemoryGen { static boolean owns(String id) { return false; } }
final class BrokerSessionActuator {}
final class ScreenHubLocalDriver {}
final class ModelConnection { static boolean agyDefault() { return false; } }
final class AccountBridge { static void bindEarly() {} static void start() {} }
final class AudioConfigBridge { static void bindEarly() throws IOException {} }
final class BroadcastNotifier {
    static final BroadcastNotifier SHARED = new BroadcastNotifier();
    void notifyTask(String task) {}
    void open() {}
}
