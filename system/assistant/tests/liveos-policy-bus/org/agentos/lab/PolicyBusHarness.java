// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import com.haipro.live.policy.Builtins;
import com.haipro.live.policy.FsmMachine;
import com.haipro.live.policy.MiniJson;
import com.haipro.live.policy.PolicyHost;
import com.haipro.live.policy.PolicyParser;
import com.haipro.live.policy.PolicyRejected;
import com.haipro.live.policy.PolicyTrace;
import com.haipro.live.policy.PortSpec;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * Shared rig for the PR A3 host tests: a bus over a temporary {@code <policy>} root, a fake app process that runs
 * the real kernel {@link PolicyHost} over a temporary {@code live_policy/} (a polling thread stands in for
 * {@code FileObserver}), fake system properties, and three ports: the compiled-in ime-focus port (host
 * {@code agent}, file transport), {@code system.home} (params, host {@code system_server}, sysprop) and
 * {@code broker.demo} (fsm, host {@code broker}, inproc).
 */
final class PolicyBusHarness {
    static int checks;
    static final String IME = "home.minusone.ime-focus", SYS = "system.home", DEMO = "broker.demo";
    static final Path SPEC = Paths.get(System.getProperty("spec", "spec/live-policy"));
    static final Path TMP = Paths.get(System.getProperty("tmp", "out/liveos-policy-bus-host/tmp"));

    interface Action { void run() throws Exception; }

    /** A killed broker: an Error, so no {@code catch (Exception)} in the bus can swallow it. */
    static final class SimulatedCrash extends Error {
        private static final long serialVersionUID = 1L;
        SimulatedCrash(String at) { super("simulated crash at " + at); }
    }

    static void check(boolean value, String reason) {
        checks++;
        if (!value) throw new AssertionError(reason);
    }

    static void eq(Object expected, Object actual, String what) {
        checks++;
        boolean same = expected == null ? actual == null
            : expected instanceof Number && actual instanceof Number ? ((Number) expected).longValue() == ((Number) actual).longValue()
            : expected.equals(actual);
        if (!same) throw new AssertionError(what + ": expected " + expected + " but got " + actual);
    }

    /** Runs {@code a}; returns the code of the refusal it must throw. */
    static String code(Action a) {
        try {
            a.run();
        } catch (LivePolicyBus.Failure f) {
            String m = f.getMessage();
            check(m.startsWith(f.code), "message starts with its code: " + m);
            check(!m.contains("Exception") && !m.contains("\tat ") && !m.contains("org.agentos.lab."), "no stack or class names: " + m);
            return f.code;
        } catch (Exception other) {
            throw new AssertionError("expected a Failure, got " + other, other);
        }
        throw new AssertionError("expected a Failure");
    }

    static void test(String name, Action a) throws Exception {
        int before = checks;
        long t0 = System.nanoTime();
        try {
            a.run();
        } catch (Throwable t) {
            System.out.println("FAIL " + name);
            throw t;
        }
        System.out.printf("ok   %-78s %3d checks %6.1f ms%n", name, checks - before, (System.nanoTime() - t0) / 1e6);
    }

    static byte[] utf8(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    static String text(byte[] b) { return new String(b, StandardCharsets.UTF_8); }

    static byte[] read(Path p) throws IOException { return Files.readAllBytes(p); }

    static byte[] imeTable() throws IOException { return read(SPEC.resolve("tables/" + IME + ".json")); }
    static byte[] pre143() throws IOException { return read(SPEC.resolve("fixtures/" + IME + ".pre143.json")); }

    /** The same table with {@code meta.note} set: a different digest, same rules. */
    @SuppressWarnings("unchecked")
    static byte[] variant(byte[] table, String note) throws PolicyRejected {
        Map<String, Object> root = new LinkedHashMap<>((Map<String, Object>) MiniJson.parse(table, PolicyParser.MAX_BYTES));
        Map<String, Object> meta = root.get("meta") instanceof Map ? new LinkedHashMap<>((Map<String, Object>) root.get("meta")) : new LinkedHashMap<>();
        meta.put("note", note);
        root.put("meta", meta);
        return utf8(MiniJson.write(root, 2));
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> json(byte[] b) throws PolicyRejected {
        return (Map<String, Object>) MiniJson.parse(b, 4 * 1024 * 1024);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Object o) { return (Map<String, Object>) o; }

    @SuppressWarnings("unchecked")
    static List<Object> list(Object o) { return (List<Object>) o; }

    static long num(Object o) { return ((Number) o).longValue(); }

    // ---- ports ----------------------------------------------------------------------------------------------------

    static final String SYS_PORT = "{\"schema\":\"haipro.policy-port/1\",\"id\":\"system.home\",\"abi\":1,\"host\":\"system_server\",\"kind\":\"params\","
        + "\"params\":{\"package\":{\"type\":\"string\",\"maxLength\":200,\"default\":\"org.agentos.agent\"},"
        + "\"own_group\":{\"type\":\"bool\",\"default\":true},"
        + "\"scale\":{\"type\":\"float\",\"min\":0.25,\"max\":4.0,\"default\":1.0},"
        + "\"slots\":{\"type\":\"int\",\"min\":0,\"max\":8,\"default\":2}}}";

    static byte[] sysTable(String params) {
        return utf8("{\"schema\":\"haipro.policy/1\",\"id\":\"system.home\",\"kind\":\"params\",\"port\":{\"id\":\"system.home\",\"abi\":1},\"params\":" + params + "}");
    }

    static final String DEMO_PORT = "{\"schema\":\"haipro.policy-port/1\",\"id\":\"broker.demo\",\"abi\":1,\"host\":\"broker\",\"kind\":\"fsm\","
        + "\"states\":[\"A\",\"B\"],\"events\":{\"go\":\"none\"},\"ops\":{\"ping\":\"none\"}}";

    static byte[] demoTable(String note) {
        return utf8("{\"schema\":\"haipro.policy/1\",\"id\":\"broker.demo\",\"kind\":\"fsm\",\"port\":{\"id\":\"broker.demo\",\"abi\":1},"
            + "\"meta\":{\"note\":\"" + note + "\"},"
            + "\"fsm\":{\"states\":[\"A\",\"B\"],\"initial\":\"A\",\"rules\":[{\"on\":\"go\",\"if\":{\"state\":\"A\"},\"goto\":\"B\",\"do\":[\"ping\"]}]}}");
    }

    static LivePolicyBus.Ports ports() throws PolicyRejected {
        LivePolicyBus.Ports builtins = LivePolicyBus.Ports.builtins();
        PortSpec sys = PortSpec.parse(utf8(SYS_PORT)), demo = PortSpec.parse(utf8(DEMO_PORT));
        return new LivePolicyBus.Ports() {
            @Override public List<String> ids() { return Arrays.asList(IME, SYS, DEMO); }
            @Override public PortSpec port(String id) {
                if (SYS.equals(id)) return sys;
                if (DEMO.equals(id)) return demo;
                return builtins.port(id);
            }
            @Override public byte[] builtin(String id) {
                if (DEMO.equals(id)) return demoTable("builtin");
                if (SYS.equals(id)) return sysTable("{}");
                return Builtins.table(id);
            }
        };
    }

    // ---- fakes ----------------------------------------------------------------------------------------------------

    /** System properties in a map; keys in {@link #drop} silently keep their old value, {@link #fail} throws. */
    static final class FakeProps implements LivePolicyHosts.Props {
        final Map<String, String> values = new ConcurrentHashMap<>();
        final Set<String> drop = ConcurrentHashMap.newKeySet(), fail = ConcurrentHashMap.newKeySet();
        int sets;

        @Override public String get(String key) { return values.getOrDefault(key, ""); }

        @Override public void set(String key, String value) throws Exception {
            sets++;
            if (fail.contains(key)) throw new IllegalStateException("setprop refused " + key);
            if (drop.contains(key)) return;
            if (value.isEmpty()) values.remove(key);
            else values.put(key, value);
        }
    }

    /**
     * The app process: the kernel's PolicyHost over {@code dir}, fed by a thread that polls the directory the way
     * FileObserver reports MOVED_TO / CLOSE_WRITE / DELETE. {@link #paused} stops it answering (a hung host).
     */
    static final class FakeHost implements AutoCloseable {
        final Path dir;
        final PolicyHost host;
        final ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "fake-host-timer");
            t.setDaemon(true);
            return t;
        });
        volatile boolean paused, running = true;
        final Thread watcher;
        final List<String> ops = Collections.synchronizedList(new ArrayList<>());

        FakeHost(Path dir) throws PolicyRejected {
            this.dir = dir;
            this.host = new PolicyHost("agent", new Io(), 4242);
            host.register(PortSpec.parse(Builtins.port(IME)), Builtins.table(IME));
            watcher = new Thread(this::watch, "fake-host-observer");
            watcher.setDaemon(true);
            watcher.start();
        }

        private void watch() {
            Map<String, Object> seen = new HashMap<>();
            while (running) {
                if (!paused) {
                    Map<String, Object> now = new HashMap<>();
                    String[] names = dir.toFile().list();
                    if (names != null) {
                        for (String n : names) {
                            if (n.startsWith(".") || !n.endsWith(".json")) continue;
                            try {
                                BasicFileAttributes a = Files.readAttributes(dir.resolve(n), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                                // Content too: a recycled inode with the same size and mtime is still a new file.
                                java.util.zip.CRC32 crc = new java.util.zip.CRC32();
                                crc.update(Files.readAllBytes(dir.resolve(n)));
                                now.put(n, a.fileKey() + "/" + a.lastModifiedTime().toMillis() + "/" + a.size() + "/" + crc.getValue());
                            } catch (IOException gone) {
                                // raced with a rename
                            }
                        }
                    }
                    for (Map.Entry<String, Object> e : now.entrySet()) {
                        if (!e.getValue().equals(seen.get(e.getKey()))) host.onFileEvent(e.getKey());
                    }
                    for (String n : seen.keySet()) if (!now.containsKey(n)) host.onFileEvent(n);
                    seen = now;
                }
                LockSupport.parkNanos(300_000);
            }
        }

        /** A machine on the host's slot with its trace ring, as A2's ImeFocusProxy builds one. */
        FsmMachine machine() {
            return new FsmMachine(host.slot(IME), (op, arg) -> ops.add(op + ":" + arg), null, host.trace(IME));
        }

        @Override public void close() throws InterruptedException {
            running = false;
            watcher.join(2000);
            timers.shutdownNow();
        }

        final class Io implements PolicyHost.Io {
            @Override public byte[] readBounded(String name, int max) throws IOException {
                Path p = dir.resolve(name);
                if (Files.isSymbolicLink(p)) throw new IOException("symlink refused");
                try {
                    byte[] b = Files.readAllBytes(p);
                    return b.length > max + 1 ? Arrays.copyOf(b, max + 1) : b;
                } catch (NoSuchFileException e) {
                    throw new FileNotFoundException(name);
                }
            }

            @Override public void writeAtomic(String name, byte[] bytes) throws IOException {
                Path p = dir.resolve(name);
                Files.createDirectories(p.getParent());
                Path tmp = p.resolveSibling("." + p.getFileName() + ".w" + System.nanoTime());
                Files.write(tmp, bytes);
                Files.move(tmp, p, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }

            @Override public void delete(String name) {
                try { Files.deleteIfExists(dir.resolve(name)); } catch (IOException ignored) { /* test */ }
            }

            @Override public long nowNanos() { return System.nanoTime(); }
            @Override public void log(String line) {}
            @Override public void schedule(long delayMs, Runnable task) { timers.schedule(task, delayMs, TimeUnit.MILLISECONDS); }

            @Override public PolicyTrace openTrace(String name, int capacity) throws IOException {
                File f = dir.resolve(name).toFile();
                Files.createDirectories(f.getParentFile().toPath());
                return PolicyTrace.map(f, capacity);
            }
        }
    }

    // ---- the rig --------------------------------------------------------------------------------------------------

    static int rigs;

    static Path fresh(String name) throws IOException {
        Path p = TMP.resolve(String.format("%03d-%s", ++rigs, name));
        deleteTree(p);
        Files.createDirectories(p);
        return p.toRealPath();
    }

    static void deleteTree(Path p) throws IOException {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
            String[] names = p.toFile().list();
            if (names != null) for (String n : names) deleteTree(p.resolve(n));
        }
        Files.delete(p);
    }

    static final class Rig implements AutoCloseable {
        final Path base, root, files, agentDir;
        final FakeProps props = new FakeProps();
        LivePolicyHosts.FileOps ops;
        LivePolicyBus bus;
        FakeHost host;

        Rig(String name, boolean agentDirExists, boolean hostRunning) throws Exception {
            this(name, agentDirExists, hostRunning, new LivePolicyHosts.Jvm());
        }

        Rig(String name, boolean agentDirExists, boolean hostRunning, LivePolicyHosts.FileOps ops) throws Exception {
            base = fresh(name);
            root = base.resolve("runtime/haipro/policy");
            files = base.resolve("data/org.agentos.agent/files");
            agentDir = files.resolve("live_policy");
            Files.createDirectories(root);
            Files.createDirectories(files);
            if (agentDirExists) Files.createDirectories(agentDir);
            Files.write(root.resolve("hosts.json"), utf8(hostsJson(agentDir.toString())));
            this.ops = ops;
            bus = newBus();
            bus.recover();
            if (hostRunning) startHost();
        }

        static String hostsJson(String agentDir) {
            return "{\"schema\":\"haipro.policy-hosts/1\",\"hosts\":["
                + "{\"id\":\"agent\",\"transport\":\"file\",\"package\":\"org.agentos.agent\",\"dir\":\"" + agentDir + "\"},"
                + "{\"id\":\"system_server\",\"transport\":\"sysprop\",\"prefix\":\"persist.haipro.policy.\"},"
                + "{\"id\":\"broker\",\"transport\":\"inproc\"}]}";
        }

        LivePolicyBus newBus() throws PolicyRejected {
            LivePolicyBus b = new LivePolicyBus(root.toFile(), ops, ports(), props);
            b.ackWaitMs = 500; // generous on a busy CI box; the timeout test sets its own
            return b;
        }

        void startHost() throws Exception {
            Files.createDirectories(agentDir);
            host = new FakeHost(agentDir);
        }

        /** A broker restart: a new bus over the same root, recovered. */
        LivePolicyBus restart() throws Exception {
            bus = newBus();
            bus.recover();
            return bus;
        }

        Map<String, Object> put(byte[] table) throws Exception {
            return bus.put(table, null, null, null, "test");
        }

        Map<String, Object> truth() throws Exception {
            Path p = root.resolve("tables/" + IME + ".json");
            return Files.exists(p) ? json(read(p)) : null;
        }

        Map<String, Object> hostInbox() throws Exception {
            Path p = agentDir.resolve(IME + ".json");
            return Files.exists(p) ? json(read(p)) : null;
        }

        Map<String, Object> receipt() throws Exception {
            Path p = agentDir.resolve(".status/" + IME + ".json");
            try {
                return Files.exists(p) ? json(read(p)) : null;
            } catch (PolicyRejected | IOException torn) {
                return null; // a test tore it on purpose
            }
        }

        /** Waits (bounded) until the host's receipt shows {@code seq} as its active table. */
        Map<String, Object> awaitActive(long seq) throws Exception {
            long deadline = System.nanoTime() + 3_000_000_000L;
            while (System.nanoTime() < deadline) {
                Map<String, Object> r = receipt();
                if (r != null && num(map(r.get("active")).get("seq")) == seq) return r;
                Thread.sleep(2);
            }
            throw new AssertionError("host never activated seq " + seq + "; receipt " + receipt());
        }

        @Override public void close() throws Exception {
            if (host != null) host.close();
        }
    }

    static long seqOf(Map<String, Object> table) {
        return table == null ? -1 : num(map(table.get("bus")).get("seq"));
    }

    static Set<String> names(Path dir) {
        String[] n = dir.toFile().list();
        return n == null ? Collections.emptySet() : new HashSet<>(Arrays.asList(n));
    }
}
