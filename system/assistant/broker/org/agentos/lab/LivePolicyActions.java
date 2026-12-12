// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import com.haipro.live.policy.MiniJson;
import com.haipro.live.policy.PolicyRejected;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * The {@code policy/*} family of the {@code haipro} op (spec §1.6), loaded by {@link LiveOsFamilies}. This class
 * only checks arguments and converts between {@code org.json} and the bus's plain maps; {@link LivePolicyBus} does
 * the work. Arguments are flat, as everywhere in the {@code haipro} op; unknown ones are refused
 * ({@code POLICY_ARG_INVALID}). A table may be given as a JSON object or as a JSON string (a string keeps the
 * author's bytes, so numbers like {@code 1.0} are not rewritten on the way).
 *
 * <table>
 *   <tr><td>{@code policy/ports}</td><td>—</td></tr>
 *   <tr><td>{@code policy/list}</td><td>—</td></tr>
 *   <tr><td>{@code policy/get}</td><td>{@code id}, optional {@code seq}</td></tr>
 *   <tr><td>{@code policy/lint}</td><td>{@code table}</td></tr>
 *   <tr><td>{@code policy/put}</td><td>{@code table}, optional {@code trialMode} (auto|pin), {@code trialMs}, {@code note}</td></tr>
 *   <tr><td>{@code policy/revert}</td><td>{@code id}, optional {@code to}</td></tr>
 *   <tr><td>{@code policy/reset}</td><td>{@code id}</td></tr>
 *   <tr><td>{@code policy/status}</td><td>optional {@code id}</td></tr>
 *   <tr><td>{@code policy/trace}</td><td>{@code id}, {@code host}, optional {@code limit} (1..4096, default 64)</td></tr>
 *   <tr><td>{@code policy/replay}</td><td>{@code id}, {@code host}, {@code table}</td></tr>
 * </table>
 *
 * <p>The constructor is short (it runs under {@link LiveOsFamilies}' lock); boot work (recovery, re-delivery of
 * pending tables, the inbox watcher) runs on a daemon thread. Mutating calls wait for recovery, at most
 * {@link #READY_WAIT_MS}, so nothing is stamped before the sequence number is known.
 */
final class LivePolicyActions implements LiveOsFamilies.Family {
    static final long READY_WAIT_MS = 10_000, PENDING_TICK_MS = 30_000;
    static final int MAX_LIMIT = 4096, DEFAULT_LIMIT = 64;
    final LivePolicyBus bus;
    private final CountDownLatch ready = new CountDownLatch(1);
    private volatile Thread worker;

    /** Production: {@code <haipro>/policy}, the platform's files and properties, the compiled-in ports. */
    LivePolicyActions(File haiproDirectory) {
        this(new LivePolicyBus(new File(haiproDirectory, "policy"), LivePolicyHosts.platform(),
            LivePolicyBus.Ports.builtins(), LivePolicyHosts.Props.platform()), true);
    }

    /** {@code start} false: the caller (a test) runs {@link #recoverNow} and {@link LivePolicyBus#scanInbox} itself. */
    LivePolicyActions(LivePolicyBus bus, boolean start) {
        this.bus = bus;
        if (start) {
            Thread t = new Thread(this::run, "HaiPro policy bus");
            t.setDaemon(true);
            worker = t;
            t.start();
        }
    }

    /** Recovery on the caller's thread (tests). */
    void recoverNow() throws Exception {
        try {
            bus.recover();
        } finally {
            ready.countDown();
        }
    }

    private void run() {
        try {
            bus.recover();
        } catch (Exception | LinkageError e) {
            System.err.println("HaiPro policy bus: recovery failed: " + e);
        } finally {
            ready.countDown();
        }
        watchInbox();
    }

    /** Inbox watcher: a WatchService on {@code inbox/} (polling every 2 s where there is none), plus the pending tick. */
    private void watchInbox() {
        File inbox = new File(bus.path("inbox"));
        WatchService watcher = null;
        try {
            watcher = FileSystems.getDefault().newWatchService();
            inbox.toPath().register(watcher, StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_MODIFY);
        } catch (IOException | RuntimeException e) {
            if (watcher != null) try { watcher.close(); } catch (IOException ignored) { /* falling back to polling */ }
            watcher = null;
            System.err.println("HaiPro policy bus: inbox watch unavailable (" + e + "); polling");
        }
        long lastTick = System.nanoTime();
        while (!Thread.currentThread().isInterrupted()) {
            try {
                bus.scanInbox();
                if (watcher != null) {
                    WatchKey key = watcher.poll(PENDING_TICK_MS, TimeUnit.MILLISECONDS);
                    if (key != null) {
                        key.pollEvents();
                        if (!key.reset()) break;
                    }
                } else {
                    Thread.sleep(2000);
                }
                if (System.nanoTime() - lastTick >= PENDING_TICK_MS * 1_000_000L) {
                    lastTick = System.nanoTime();
                    bus.reconcilePending();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception | LinkageError e) {
                System.err.println("HaiPro policy bus: inbox: " + e);
                try { Thread.sleep(2000); } catch (InterruptedException i) { Thread.currentThread().interrupt(); }
            }
        }
    }

    private void awaitReady() throws InterruptedException {
        if (!ready.await(READY_WAIT_MS, TimeUnit.MILLISECONDS)) {
            System.err.println("HaiPro policy bus: still recovering after " + READY_WAIT_MS + " ms; serving anyway");
        }
    }

    @Override public JSONObject control(String action, JSONObject spec, String caller) throws Exception {
        try {
            return serve(action, spec, caller);
        } catch (LivePolicyBus.Failure | InterruptedException expected) {
            throw expected;
        } catch (IllegalArgumentException invalid) {
            if ("HAIPRO_ACTION_INVALID".equals(invalid.getMessage())) throw invalid;
            throw internal(action, invalid);
        } catch (RuntimeException | java.io.IOException | LinkageError bug) {
            throw internal(action, bug);
        }
    }

    /** A bug or an I/O failure reaches the caller as a code, never as a class name or a stack (logged instead). */
    private static LivePolicyBus.Failure internal(String action, Throwable t) {
        System.err.println("HaiPro policy bus: " + action + " failed: " + t);
        t.printStackTrace();
        return new LivePolicyBus.Failure(LivePolicyBus.BUS_FAILED, action + " could not complete (" + t.getClass().getSimpleName() + ")");
    }

    private JSONObject serve(String action, JSONObject spec, String caller) throws Exception {
        JSONObject in = spec == null ? new JSONObject() : spec;
        String origin = "broker" + (caller == null || caller.isEmpty() ? "" : ":" + caller);
        Map<String, Object> out;
        switch (action) {
            case "policy/ports":
                only(in);
                out = bus.portsList();
                break;
            case "policy/list":
                only(in);
                out = bus.list();
                break;
            case "policy/get":
                only(in, "id", "seq");
                out = bus.get(text(in, "id", true), number(in, "seq"));
                break;
            case "policy/lint":
                only(in, "table");
                out = bus.lint(table(in));
                break;
            case "policy/put": {
                only(in, "table", "trialMode", "trialMs", "note");
                byte[] table = table(in);
                String mode = text(in, "trialMode", false);
                Long ms = number(in, "trialMs");
                if (ms != null && (ms < Integer.MIN_VALUE || ms > Integer.MAX_VALUE)) throw new LivePolicyBus.Failure(PolicyRejected.ARG_INVALID, "trialMs");
                awaitReady();
                out = bus.put(table, mode, ms == null ? null : (int) (long) ms, text(in, "note", false), origin);
                break;
            }
            case "policy/revert":
                only(in, "id", "to");
                awaitReady();
                out = bus.revert(text(in, "id", true), number(in, "to"), origin);
                break;
            case "policy/reset":
                only(in, "id");
                awaitReady();
                out = bus.reset(text(in, "id", true));
                break;
            case "policy/status":
                only(in, "id");
                out = bus.status(text(in, "id", false));
                break;
            case "policy/trace": {
                only(in, "id", "host", "limit");
                Long limit = number(in, "limit");
                if (limit != null && (limit < 1 || limit > MAX_LIMIT)) throw new LivePolicyBus.Failure(PolicyRejected.ARG_INVALID, "limit must be 1.." + MAX_LIMIT);
                out = bus.trace(text(in, "id", true), text(in, "host", true), limit == null ? DEFAULT_LIMIT : (int) (long) limit);
                break;
            }
            case "policy/replay":
                only(in, "id", "host", "table", "traceId");
                out = bus.replay(text(in, "id", true), text(in, "host", true), table(in), text(in, "traceId", false));
                break;
            default:
                throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        }
        return new JSONObject(MiniJson.write(out, -1));
    }

    // ---- arguments (opt* only: none of them throws JSONException, checked or not) ----------------------------------

    private static void only(JSONObject in, String... keys) {
        Set<String> allowed = new HashSet<>(Arrays.asList(keys));
        for (Iterator<String> it = in.keys(); it.hasNext(); ) {
            String k = it.next();
            if (!allowed.contains(k)) throw new LivePolicyBus.Failure(PolicyRejected.ARG_INVALID, "unknown argument " + LivePolicyBus.clip(k, 64));
        }
    }

    private static String text(JSONObject in, String key, boolean required) {
        Object v = in.opt(key);
        if (v == null || v == JSONObject.NULL) {
            if (required) throw new LivePolicyBus.Failure(PolicyRejected.ARG_INVALID, key + " is required");
            return null;
        }
        if (!(v instanceof String)) throw new LivePolicyBus.Failure(PolicyRejected.ARG_INVALID, key + " must be a string");
        String s = (String) v;
        if (s.length() > LivePolicyBus.MAX_NOTE) throw new LivePolicyBus.Failure(PolicyRejected.ARG_INVALID, key + " is longer than " + LivePolicyBus.MAX_NOTE);
        return s;
    }

    private static Long number(JSONObject in, String key) {
        Object v = in.opt(key);
        if (v == null || v == JSONObject.NULL) return null;
        if (v instanceof Integer || v instanceof Long) return ((Number) v).longValue();
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (d == Math.rint(d) && Math.abs(d) < 9e15) return (long) d;
        }
        throw new LivePolicyBus.Failure(PolicyRejected.ARG_INVALID, key + " must be an integer");
    }

    private static byte[] table(JSONObject in) {
        Object v = in.opt("table");
        if (v instanceof String) return ((String) v).getBytes(StandardCharsets.UTF_8);
        if (v instanceof JSONObject) return v.toString().getBytes(StandardCharsets.UTF_8);
        throw new LivePolicyBus.Failure(PolicyRejected.ARG_INVALID, "table must be a JSON object or a JSON string");
    }

    /**
     * The phone-side client {@code haipro live policybus} runs over adb (spec §5.4: "经原生 socket"):
     * <pre>  su 0 sh -c 'CLASSPATH=&lt;broker jar&gt; app_process /system/bin org.agentos.lab.LivePolicyActions\$Client &lt;base64&gt;'</pre>
     * The argument is the base64 of {@code {"action":"policy/…", …}}; the client adds {@code "op":"haipro"}, sends it
     * to the broker's {@code taku-agent-native} socket and prints the broker's answer ({@code {"ok":…}}) on stdout.
     * A shell-uid caller (what {@code adb forward} would give) may not use the {@code haipro} op, hence root here.
     * Like {@code PluginCli}, it only talks to a socket owned by root or system (a squatter gets nothing). A nested
     * class so that nothing on the broker's own path ever loads {@code android.net.LocalSocket} for it.
     */
    static final class Client {
        private Client() {}

        public static void main(String[] args) throws Exception {
            if (args.length != 1) {
                System.out.println("{\"ok\":false,\"message\":\"POLICY_ARG_INVALID: usage: Client <base64 request>\"}");
                System.exit(2);
            }
            JSONObject request = new JSONObject(new String(android.util.Base64.decode(args[0], android.util.Base64.DEFAULT), StandardCharsets.UTF_8));
            request.put("op", "haipro");
            try (android.net.LocalSocket socket = new android.net.LocalSocket()) {
                socket.connect(new android.net.LocalSocketAddress("taku-agent-native"));
                int peer = socket.getPeerCredentials().getUid();
                if (peer != 0 && peer != android.os.Process.SYSTEM_UID) throw new IOException("POLICY_BUS_FAILED: native socket owned by uid " + peer);
                socket.setSoTimeout(45_000);
                socket.getOutputStream().write(request.toString().getBytes(StandardCharsets.UTF_8));
                socket.shutdownOutput();
                java.io.ByteArrayOutputStream answer = new java.io.ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                for (int n; (n = socket.getInputStream().read(buffer)) != -1; ) {
                    answer.write(buffer, 0, n);
                    if (answer.size() > 8 * 1024 * 1024) throw new IOException("POLICY_BUS_FAILED: answer larger than 8 MB");
                }
                System.out.println(answer.toString("UTF-8"));
            }
        }
    }

    /** Tests: stop the worker thread. */
    void stop() {
        Thread t = worker;
        if (t != null) t.interrupt();
    }
}
