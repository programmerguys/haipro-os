// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;

/**
 * PR A0: the Live-OS seam in the {@code haipro} op. Three cases for a family (unknown action, class missing,
 * class present), the zero-behaviour-change proof for the existing actions, and the edges a reviewer would
 * probe: errors passing through unchanged, constructor retry, idempotent install, concurrent first use, and
 * {@code invoke} reaching an uninstalled family.
 */
public final class LiveOsFamiliesTest {
    private static int checks;
    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }
    interface Action { void run() throws Exception; }
    static void rejects(Class<? extends Exception> type, String code, Action action) throws Exception {
        try { action.run(); }
        catch (Exception expected) {
            check(type.isInstance(expected), "expected " + type.getSimpleName() + " " + code + " but got " + expected);
            check(code.equals(expected.getMessage()), "expected " + code + " but got " + expected.getMessage());
            return;
        }
        throw new AssertionError("expected " + code);
    }

    static final class Memory implements ProactiveEventBus.Persistence {
        JSONObject saved;
        public JSONObject load() { return saved == null ? null : new JSONObject(saved.toString()); }
        public void save(JSONObject state) { saved = new JSONObject(state.toString()); }
    }

    /** Stand-in for LivePolicyActions: records what reached it. */
    static final class FakePolicy implements LiveOsFamilies.Family {
        static final AtomicInteger built = new AtomicInteger();
        static final List<String> calls = new ArrayList<>();
        final File directory;
        FakePolicy(File directory) { this.directory = directory; built.incrementAndGet(); }
        public JSONObject control(String action, JSONObject spec, String caller) throws Exception {
            synchronized (calls) { calls.add(action + " " + spec + " " + caller); }
            if (action.equals("policy/lint")) throw new IllegalArgumentException("POLICY_TABLE_INVALID:rules");
            if (action.equals("policy/trace")) throw new java.io.IOException("trace ring unreadable");
            return new JSONObject().put("action", action).put("dir", directory.getPath());
        }
    }

    /** Fails to start once (e.g. its directory is not there yet), then works. */
    static final class FlakyHotPatch implements LiveOsFamilies.Family {
        static int attempts;
        FlakyHotPatch(File directory) { if (++attempts == 1) throw new IllegalStateException("kit dir missing"); }
        public JSONObject control(String action, JSONObject spec, String caller) { return new JSONObject().put("attempts", attempts); }
    }

    /** Wrong shapes: no (File) constructor; not a Family. */
    static final class NoFileConstructor implements LiveOsFamilies.Family {
        NoFileConstructor() {}
        public JSONObject control(String action, JSONObject spec, String caller) { return new JSONObject(); }
    }
    static final class NotAFamily { NotAFamily(File directory) {} }

    public static void main(String[] args) throws Exception {
        contract();
        uninstalledFamiliesAndExistingActions();
        presentFamilyGetsTheCallerAndACleanSpec();
        wrongShapesAndRetry();
        idempotentInstallAndConcurrentFirstUse();
        interruptedCleanReentersRescue();
        System.out.println("LiveOsFamiliesTest: " + checks + " checks passed");
    }

    static final class RescueProbe implements LiveOsFamilies.Family, LiveOsFamilies.Rescue {
        static int rescues;
        RescueProbe(File directory) {}
        public JSONObject control(String action, JSONObject spec, String caller) { return new JSONObject(); }
        public void cleanCapabilities() { rescues++; }
    }

    static void interruptedCleanReentersRescue() throws Exception {
        LiveOsFamilies.resetForTest();
        LiveOsFamilies.resolver = name -> {
            if (name.equals("LiveCapabilityActions")) return RescueProbe.class;
            throw new ClassNotFoundException(name);
        };
        File dir = tempDir();
        LiveOsFamilies.install(dir);
        LiveOsFamilies.cleanCapabilities();
        check(RescueProbe.rescues == 0, "untouched store is left alone");
        File store = new File(dir, "livecap/0");
        Files.createDirectories(store.toPath());
        File marker = new File(store, "clean.pending");
        Files.createFile(marker.toPath());
        LiveOsFamilies.cleanCapabilities();
        check(RescueProbe.rescues == 1, "resume when damaged current was moved aside");
        Files.move(marker.toPath(), new File(store, "previous.json").toPath());
        LiveOsFamilies.cleanCapabilities();
        check(RescueProbe.rescues == 2, "can clear fallback after loss of current");
    }

    static HaiproControl control() throws Exception {
        return new HaiproControl(new WorkItemStore(new Memory(), () -> 1_800_000_000_000L), null, null, null, null, ZoneId.of("UTC"));
    }

    static File tempDir() throws Exception {
        File dir = Files.createTempDirectory("liveos-families").toFile();
        dir.deleteOnExit();
        return dir;
    }

    static void contract() {
        check(LiveOsFamilies.FAMILIES.equals(Map.of("policy/", "LivePolicyActions", "shell/", "ShellLaneActions",
                "state/", "StateActions", "hotpatch/", "HotPatchActions", "evolve/", "EvolveActions",
                "fusion/", "FusionActions", "liveui/", "LiveUiActions", "livedata/", "LiveDataActions", "livemorph/", "LiveMorphActions",
                "livecap/", "LiveCapabilityActions")),
                "the ten families (Fusion FM-0 added fusion/, on-device self-evolve liveui/, the live data bus livedata/, Proactive triggers livemorph/)");
        for (String action : LiveOsFamilies.ACTIONS) {
            check(LiveOsFamilies.prefixOf(action) != null, "every Live-OS action has a family: " + action);
            check(LiveOsFamilies.owns(action), "owned: " + action);
            check(action.matches("[a-z]+(/[a-z][a-z-]*)+"), "flat action grammar: " + action);
        }
        for (String prefix : List.of("policy/", "shell/", "hotpatch/", "evolve/", "fusion/", "liveui/", "livedata/", "livemorph/", "livecap/"))
            check(LiveOsFamilies.ACTIONS.stream().anyMatch(a -> a.startsWith(prefix)), "family has actions: " + prefix);
        check(LiveOsFamilies.ACTIONS.stream().noneMatch(a -> a.startsWith("state/")), "state/* has no broker actions yet");
        check(LiveOsFamilies.ACTIONS.size() == 29 + 35 + 15 + 5 + 4 + 24, "29 actions from spec §1.6, §2.8, §4.3, §4.5, 35 from the Fusion contract §3.1, 15 liveui/*, 5 livedata/* 4 livemorph/* and 24 livecap/*: "
                + LiveOsFamilies.ACTIONS.size());
        check(LiveOsFamilies.ACTIONS.containsAll(Set.of("policy/put", "policy/revert", "shell/cut", "hotpatch/apply",
                "hotpatch/kit/install", "hotpatch/module/get", "evolve/undo", "evolve/clean")), "the write entries");

        // ACTIONS = CORE ∪ Live-OS, disjoint, and the core is still what HaiproControl serves itself.
        check(HaiproControl.ACTIONS.size() == HaiproControl.CORE_ACTIONS.size() + LiveOsFamilies.ACTIONS.size(), "disjoint union");
        check(HaiproControl.ACTIONS.containsAll(HaiproControl.CORE_ACTIONS) && HaiproControl.ACTIONS.containsAll(LiveOsFamilies.ACTIONS), "union");
        check(HaiproControl.CORE_ACTIONS.containsAll(Set.of("workitems/list", "invoke", "bundles/status", "rollback/raise",
                "ota/apply", "projects/trigger-event", "sessions/send")), "core actions kept");
        for (String core : HaiproControl.CORE_ACTIONS) check(!LiveOsFamilies.owns(core), "core action not routed to a family: " + core);

        for (String other : new String[]{null, "", "policy", "policy/", "policy/nope", "state/put", "workitems/list", "POLICY/put", "hotpatch/kit"})
            check(!LiveOsFamilies.owns(other), "not owned: " + other);
    }

    static void uninstalledFamiliesAndExistingActions() throws Exception {
        LiveOsFamilies.resetForTest();
        HaiproControl control = control();
        // Before install (host tests, or a broker whose core failed): unavailable, never a crash.
        rejects(IllegalStateException.class, "LIVE_FAMILY_UNAVAILABLE", () -> control.control(new JSONObject().put("action", "policy/list")));
        rejects(IllegalArgumentException.class, "HAIPRO_ACTION_INVALID", () -> LiveOsFamilies.dispatch("workitems/list", new JSONObject(), null));

        // Installed with no family class in the jar (this test compiles none of them).
        LiveOsFamilies.install(tempDir());
        check(LiveOsFamilies.installed().isEmpty(), "no family loaded");
        for (String action : LiveOsFamilies.ACTIONS)
            rejects(IllegalStateException.class, "LIVE_FAMILY_UNAVAILABLE", () -> control.control(new JSONObject().put("action", action)));
        // invoke reaches an uninstalled family through the union and gets the same code, not INVOKE_CAPABILITY_UNKNOWN.
        rejects(IllegalStateException.class, "LIVE_FAMILY_UNAVAILABLE", () -> control.control(new JSONObject().put("action", "invoke")
                .put("v", 1).put("capability", "policy.list")));
        rejects(IllegalStateException.class, "LIVE_FAMILY_UNAVAILABLE", () -> control.control(new JSONObject().put("action", "invoke")
                .put("v", 1).put("capability", "hotpatch.kit.install").put("payload", new JSONObject().put("path", "/x"))));
        check(control.invokeBus.capabilities().contains("evolve.undo"), "invoke lists the Live-OS capabilities");

        // Zero behaviour change for what was there: core actions answer as before, unknown ones are still invalid.
        JSONObject added = control.control(new JSONObject().put("action", "workitems/add").put("title", "t").put("nextStep", "n"));
        check(added.getJSONObject("item").getString("title").equals("t"), "workitems/add still served");
        check(control.control(new JSONObject().put("action", "workitems/list")).getJSONArray("items").length() == 1, "workitems/list still served");
        rejects(IllegalStateException.class, "BUNDLES_UNAVAILABLE", () -> control.control(new JSONObject().put("action", "bundles/status")));
        rejects(IllegalStateException.class, "OTA_UNAVAILABLE", () -> control.control(new JSONObject().put("action", "ota/status")));
        rejects(IllegalArgumentException.class, "HAIPRO_ACTION_INVALID", () -> control.control(new JSONObject().put("action", "policy/nope")));
        rejects(IllegalArgumentException.class, "HAIPRO_ACTION_INVALID", () -> control.control(new JSONObject().put("action", "state/put")));
        rejects(IllegalArgumentException.class, "INVOKE_CAPABILITY_UNKNOWN:policy.nope", () -> control.control(new JSONObject().put("action", "invoke")
                .put("v", 1).put("capability", "policy.nope")));
    }

    static void presentFamilyGetsTheCallerAndACleanSpec() throws Exception {
        LiveOsFamilies.resetForTest();
        FakePolicy.calls.clear();
        FakePolicy.built.set(0);
        LiveOsFamilies.resolver = name -> {
            if (name.equals("LivePolicyActions")) return FakePolicy.class;
            throw new ClassNotFoundException(name);
        };
        File dir = tempDir();
        LiveOsFamilies.install(dir);
        check(LiveOsFamilies.installed().equals(Set.of("policy/")), "only policy/ loaded");
        check(FakePolicy.built.get() == 1, "built once at install (boot-time work can start there)");

        HaiproControl control = control();
        JSONObject out = control.control(new JSONObject().put("op", "haipro").put("action", "policy/put").put("callerConversationId", "conv-1")
                .put("callerSessionId", "s").put("table", new JSONObject().put("id", "home.minusone.ime-focus")));
        check(out.getString("action").equals("policy/put") && out.getString("dir").equals(dir.getPath()), "dispatched with the haipro directory");
        String call = FakePolicy.calls.get(0);
        check(call.startsWith("policy/put {\"table\":{\"id\":\"home.minusone.ime-focus\"}} conv-1"), "spec without op/action/caller fields, caller passed: " + call);

        // The explicit caller argument wins, as for every other action.
        control.control(new JSONObject().put("action", "policy/status").put("callerConversationId", "inner"), "outer");
        check(FakePolicy.calls.get(1).endsWith(" outer"), "explicit caller wins: " + FakePolicy.calls.get(1));

        // invoke routes to the family for the same caller.
        JSONObject invoked = control.control(new JSONObject().put("action", "invoke").put("v", 1).put("capability", "policy.get")
                .put("payload", new JSONObject().put("id", "x")).put("callerConversationId", "conv-2"));
        check(invoked.getJSONObject("result").getString("action").equals("policy/get"), "invoke → family");
        check(FakePolicy.calls.get(2).equals("policy/get {\"id\":\"x\"} conv-2"), "invoke keeps the caller: " + FakePolicy.calls.get(2));

        // A family's own errors reach the caller unchanged (type and message), never masked as UNAVAILABLE.
        rejects(IllegalArgumentException.class, "POLICY_TABLE_INVALID:rules", () -> control.control(new JSONObject().put("action", "policy/lint")));
        rejects(java.io.IOException.class, "trace ring unreadable", () -> control.control(new JSONObject().put("action", "policy/trace")));
        // The other families stay unavailable; core actions are untouched.
        rejects(IllegalStateException.class, "LIVE_FAMILY_UNAVAILABLE", () -> control.control(new JSONObject().put("action", "hotpatch/status")));
        check(control.control(new JSONObject().put("action", "workitems/list")).has("items"), "core still served");
        check(FakePolicy.built.get() == 1, "never rebuilt");
    }

    static void wrongShapesAndRetry() throws Exception {
        LiveOsFamilies.resetForTest();
        FlakyHotPatch.attempts = 0;
        AtomicInteger lookups = new AtomicInteger();
        LiveOsFamilies.resolver = name -> {
            lookups.incrementAndGet();
            switch (name) {
                case "HotPatchActions": return FlakyHotPatch.class;
                case "EvolveActions": return NoFileConstructor.class;
                case "ShellLaneActions": return NotAFamily.class;
                default: throw new ClassNotFoundException(name);
            }
        };
        LiveOsFamilies.install(tempDir()); // FlakyHotPatch fails its first start here
        check(LiveOsFamilies.installed().isEmpty(), "nothing loaded: flaky failed, wrong shapes refused");
        int afterInstall = lookups.get();
        HaiproControl control = control();
        check(control.control(new JSONObject().put("action", "hotpatch/status")).getInt("attempts") == 2, "constructor failure retried on next use");
        for (String action : List.of("evolve/log", "shell/units", "policy/list"))
            for (int i = 0; i < 3; i++)
                rejects(IllegalStateException.class, "LIVE_FAMILY_UNAVAILABLE", () -> control.control(new JSONObject().put("action", action)));
        check(lookups.get() == afterInstall + 1, "absent and wrong-shape classes are not looked up again: " + (lookups.get() - afterInstall));
    }

    static void idempotentInstallAndConcurrentFirstUse() throws Exception {
        LiveOsFamilies.resetForTest();
        FakePolicy.built.set(0);
        FakePolicy.calls.clear();
        LiveOsFamilies.install(null);
        LiveOsFamilies.resolver = name -> {
            if (name.equals("LivePolicyActions")) return FakePolicy.class;
            throw new ClassNotFoundException(name);
        };
        // A null directory is ignored, so first use still finds no directory.
        rejects(IllegalStateException.class, "LIVE_FAMILY_UNAVAILABLE", () -> LiveOsFamilies.dispatch("policy/list", new JSONObject(), null));
        check(FakePolicy.built.get() == 0, "nothing built without a directory");

        // The first start fails (so nothing is cached at install); then many threads hit policy/* at once and
        // exactly one instance is built, with the first directory.
        LiveOsFamilies.resetForTest();
        File dir = tempDir();
        AtomicInteger starts = new AtomicInteger();
        LiveOsFamilies.resolver = name -> {
            if (!name.equals("LivePolicyActions")) throw new ClassNotFoundException(name);
            return starts.getAndIncrement() == 0 ? FlakyPolicy.class : FakePolicy.class;
        };
        LiveOsFamilies.install(dir);
        LiveOsFamilies.install(tempDir()); // ignored: the first directory wins
        int threads = 8;
        CountDownLatch go = new CountDownLatch(1), done = new CountDownLatch(threads);
        List<Throwable> errors = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            new Thread(() -> {
                try { go.await(); LiveOsFamilies.dispatch("policy/list", new JSONObject(), null); }
                catch (Throwable e) { synchronized (errors) { errors.add(e); } }
                finally { done.countDown(); }
            }).start();
        }
        go.countDown();
        done.await();
        check(errors.isEmpty(), "concurrent first use: " + errors);
        check(FakePolicy.built.get() == 1, "one instance under concurrent first use: " + FakePolicy.built.get());
        check(FakePolicy.calls.size() == threads, "every call served");
        JSONObject out = LiveOsFamilies.dispatch("policy/status", new JSONObject(), null);
        check(out.getString("dir").equals(dir.getPath()), "the first directory wins");
        LiveOsFamilies.resetForTest();
    }

    /** Fails its first start, so the real instance is built lazily on first use. */
    static final class FlakyPolicy implements LiveOsFamilies.Family {
        FlakyPolicy(File directory) { throw new IllegalStateException("not yet"); }
        public JSONObject control(String action, JSONObject spec, String caller) { return new JSONObject(); }
    }
}
