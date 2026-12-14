// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Process;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import org.json.JSONObject;
import org.json.JSONTokener;

/** One optional decision per call. The broker retains the conversation, task and fallback policy. */
final class BrokerProgramClient {
    private BrokerProgramClient() {}

    private static final String SOCKET = "org.agentos.agent.systemcode.v1";
    private static final String PACKAGE = "org.agentos.agent";
    private static final Pattern REVISION = Pattern.compile("[0-9a-f]{64}");
    private static final int REQUEST_LIMIT = 16384, RESPONSE_LIMIT = 4096;
    static final int TIMEOUT_MS = 750;
    // LocalSocket.connect and Binder calls can outlive an interrupt. Never queue work behind them
    // or make the conversation lane close a socket a blocked worker owns.
    private static final ThreadPoolExecutor WORKERS = new ThreadPoolExecutor(
            0, 4, 30, TimeUnit.SECONDS, new SynchronousQueue<>(), task -> {
                Thread worker = new Thread(task, "broker-program-client");
                worker.setDaemon(true);
                return worker;
            }, new ThreadPoolExecutor.AbortPolicy());

    /** Null means use the built-in implementation. Do not log facts or peer-supplied diagnostics. */
    static JSONObject invoke(String target, JSONObject facts) throws Exception {
        return bounded(deadline -> {
            byte[] payload = request(target, facts);
            if (payload == null || expired(deadline)) return null;
            try (LocalSocket socket = new LocalSocket()) {
                socket.connect(new LocalSocketAddress(SOCKET, LocalSocketAddress.Namespace.ABSTRACT));
                if (expired(deadline)) return null;
                socket.setSoTimeout(TIMEOUT_MS);
                int uid = socket.getPeerCredentials().getUid();
                Object pm = Class.forName("android.app.ActivityThread")
                        .getDeclaredMethod("getPackageManager").invoke(null);
                return exchange(deadline, payload, uid, pm, Class.forName("android.content.pm.IPackageManager"),
                        socket.getInputStream(), socket.getOutputStream());
            }
        });
    }

    interface Call { JSONObject run(long deadline) throws Exception; }

    static JSONObject bounded(Call call) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS);
        if (Thread.currentThread().isInterrupted()) return null;
        Future<JSONObject> future;
        try {
            future = WORKERS.submit(() -> call.run(deadline));
        } catch (RejectedExecutionException busy) {
            return null;
        }
        try {
            JSONObject result = future.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            return expired(deadline) ? null : result;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (TimeoutException | ExecutionException unavailable) {
            return null;
        } finally {
            future.cancel(true);
        }
    }

    private static boolean expired(long deadline) {
        return Thread.currentThread().isInterrupted() || deadline - System.nanoTime() <= 0;
    }

    static byte[] request(String target, JSONObject facts) throws Exception {
        if (target == null || target.isBlank() || facts == null) return null;
        byte[] bytes = new JSONObject().put("target", target).put("facts", facts)
                .toString().getBytes(StandardCharsets.UTF_8);
        return bytes.length <= REQUEST_LIMIT ? bytes : null;
    }

    // The abstract socket name alone is not an identity. Require a user-0 application UID, exactly
    // one package, and the platform signature on every connection (including after reinstall).
    private static boolean trusted(int uid, Object pm, Class<?> api) throws Exception {
        if (uid < Process.FIRST_APPLICATION_UID || uid > Process.LAST_APPLICATION_UID) return false;
        String[] packages = (String[]) api.getMethod("getPackagesForUid", int.class).invoke(pm, uid);
        if (packages == null || packages.length != 1 || !PACKAGE.equals(packages[0])) return false;
        Object match;
        try {
            match = api.getMethod("checkUidSignatures", int.class, int.class, int.class)
                    .invoke(pm, uid, Process.SYSTEM_UID, 0);
        } catch (NoSuchMethodException olderApi) {
            match = api.getMethod("checkUidSignatures", int.class, int.class)
                    .invoke(pm, uid, Process.SYSTEM_UID);
        }
        return Integer.valueOf(0).equals(match);
    }

    static JSONObject exchange(long deadline, byte[] payload, int uid, Object pm, Class<?> api,
                               InputStream input, OutputStream output) throws Exception {
        if (expired(deadline) || !trusted(uid, pm, api) || expired(deadline)) return null;
        DataOutputStream out = new DataOutputStream(output);
        out.writeInt(payload.length);
        out.write(payload);
        out.flush();
        DataInputStream in = new DataInputStream(input);
        int length = in.readInt();
        if (length <= 0 || length > RESPONSE_LIMIT) return null;
        byte[] reply = new byte[length];
        for (int offset = 0; offset < length;) {
            if (expired(deadline)) return null;
            int n = in.read(reply, offset, length - offset);
            if (n <= 0) return null;
            offset += n;
        }
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(reply)).toString();
        if (text.indexOf(0) >= 0) return null;
        JSONTokener json = new JSONTokener(text);
        Object value = json.nextValue();
        if (!(value instanceof JSONObject answer) || json.nextClean() != 0 || answer.length() != 2
                || !(answer.opt("revision") instanceof String revision) || !REVISION.matcher(revision).matches()
                || answer.optJSONObject("output") == null) return null;
        return answer;
    }
}
