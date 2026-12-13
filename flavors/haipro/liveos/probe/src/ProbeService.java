// SPDX-License-Identifier: Apache-2.0
package org.agentos.liveprobe;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/** One isolated UID per evaluation. No host objects, callbacks or file descriptors enter JS. */
public final class ProbeService extends Service {
    static final int LIMIT = 65536;
    static final int DEADLINE_MS = 1500;
    static final int RUN = IBinder.FIRST_CALL_TRANSACTION;
    static final int START = RUN + 1;
    static final int FINISH = RUN + 2;
    private final AtomicBoolean used = new AtomicBoolean();

    private static native int evaluate(byte[] setup, byte[] body, byte[] check);
    private static final String CALLBACK = "LIVEOS-CALLBACK/1\n";

    private static byte[] field(org.json.JSONObject data, String key) throws org.json.JSONException {
        Object v = data.get(key);
        if (!(v instanceof String s) || s.isBlank() || !StandardCharsets.UTF_8.newEncoder().canEncode(s))
            throw new org.json.JSONException("invalid probe field");
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static int execute(byte[] input) {
        String s = new String(input, StandardCharsets.UTF_8);
        if (!s.startsWith(CALLBACK)) return evaluate(input, null, null);
        try {
            var data = new org.json.JSONObject(s.substring(CALLBACK.length()));
            if (data.length() != 3) return -1;
            return evaluate(field(data,"setup"), field(data,"body"), field(data,"check"));
        } catch (org.json.JSONException invalid) {
            return -1;
        }
    }

    static boolean valid(byte[] source) {
        if (source == null || source.length == 0 || source.length > LIMIT) return false;
        try {
            StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(source));
            return true;
        } catch (CharacterCodingException invalid) {
            return false;
        }
    }

    @Override public IBinder onBind(Intent intent) {
        if (!Process.isIsolated() || !ProbeProvider.emulator()) return null;
        return new Binder() {
            @Override protected boolean onTransact(int code, Parcel in, Parcel reply, int flags)
                    throws RemoteException {
                if (code != RUN) return super.onTransact(code, in, reply, flags);
                if (!used.compareAndSet(false, true)) return false;
                IBinder callback = in.readStrongBinder();
                byte[] source = in.createByteArray();
                in.enforceNoDataAvail();
                if (!valid(source) || callback == null) return false;
                new Thread(() -> runOnce(callback, source), "probe-once").start();
                return true;
            }
        };
    }

    private static void runOnce(IBinder callback, byte[] source) {
        try {
            if (!signal(callback, START, 0)) return;
            // This thread must be able to terminate a VM stuck in a synchronous JS loop.
            long expires = SystemClock.elapsedRealtime() + DEADLINE_MS;
            new Thread(() -> {
                SystemClock.sleep(DEADLINE_MS);
                Process.killProcess(Process.myPid());
            }, "probe-deadline").start();
            int result = -2;
            try {
                // Android Hermes uses FBJNI on its own worker threads. This installs
                // the JVM thread scope support only, no React modules or JS bindings.
                com.facebook.soloader.nativeloader.NativeLoader.init(
                        new com.facebook.soloader.nativeloader.SystemDelegate());
                System.loadLibrary("fbjni");
                System.loadLibrary("liveprobe");
                result = execute(source);
            } catch (LinkageError | RuntimeException unavailable) {
                // Native failures never carry exception text to the caller.
            }
            if (SystemClock.elapsedRealtime() < expires) signal(callback, FINISH, result);
        } finally {
            Process.killProcess(Process.myPid());
        }
    }

    // Synchronous callback so the parent sees a kernel-supplied sender PID as well as the UID.
    private static boolean signal(IBinder callback, int code, int status) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInt(status);
            return callback.transact(code, data, reply, 0) && reply.readInt() == 1;
        } catch (RemoteException | RuntimeException disconnected) {
            return false;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }
}
