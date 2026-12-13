// SPDX-License-Identifier: Apache-2.0
package org.agentos.liveprobe;

import android.content.ComponentName;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Emulator-only diagnostic transport. Stores neither input nor output on disk. */
public final class ProbeProvider extends ContentProvider {
    private static final int MAX_JOBS = 8;
    private static final int MAX_ACTIVE = 2;
    private static final int WAIT_MS = 8000;
    private static final int RETAIN_MS = 30000;
    private final Map<String, Job> jobs = new HashMap<>();
    private final Handler expiry = new Handler(Looper.getMainLooper());
    private int active;

    static boolean emulator() {
        return "ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE);
    }

    @Override public boolean onCreate() { return true; }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        int uid = Binder.getCallingUid();
        if (!emulator() || (uid != Process.ROOT_UID && uid != Process.SYSTEM_UID && uid != Process.SHELL_UID))
            throw new SecurityException("denied");
        boolean write = "w".equals(mode) || "wt".equals(mode);
        if ((!write && !"r".equals(mode)) || !uri.toString().matches(
                "content://org[.]agentos[.]liveprobe/" + (write ? "run" : "result") + "/[0-9a-fA-F]{32}"))
            throw new FileNotFoundException("invalid");
        String key = uid + "/" + uri.getLastPathSegment();
        try {
            synchronized (jobs) {
                Job previous = jobs.get(key);
                if (write) {
                    if (previous != null || active >= MAX_ACTIVE || jobs.size() >= MAX_JOBS)
                        throw new FileNotFoundException("busy");
                    ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
                    Job job = new Job(getContext());
                    jobs.put(key, job);
                    active++;
                    new Thread(() -> {
                        try {
                            job.execute(pipe[0]);
                        } finally {
                            synchronized (jobs) {
                                active--;
                                if (!job.claimed) expiry.postDelayed(() -> {
                                    synchronized (jobs) { jobs.remove(key, job); }
                                }, job, RETAIN_MS);
                            }
                        }
                    }, "probe-input").start();
                    return pipe[1];
                }
                if (previous == null || previous.claimed) throw new FileNotFoundException("unavailable");
                ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
                previous.claimed = true;
                expiry.removeCallbacksAndMessages(previous);
                new Thread(() -> {
                    try (var out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                        out.write(previous.result().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    } catch (IOException closed) {
                        // A disconnected reader cannot retry this result.
                    } finally {
                        synchronized (jobs) { jobs.remove(key, previous); }
                    }
                }, "probe-result").start();
                return pipe[0];
            }
        } catch (IOException error) {
            if (error instanceof FileNotFoundException) throw (FileNotFoundException) error;
            throw new FileNotFoundException("unavailable");
        }
    }

    private static final class Job extends Binder implements ServiceConnection {
        final Context context;
        final long deadline = SystemClock.elapsedRealtime() + WAIT_MS;
        final CountDownLatch done = new CountDownLatch(1);
        boolean claimed;
        volatile byte[] input;
        String digest;
        int uid = -1;
        int pid = -1;
        long started;
        String status;

        Job(Context context) { this.context = context; }

        int remaining() {
            return (int) Math.max(0, deadline - SystemClock.elapsedRealtime());
        }

        synchronized void finish(String outcome) {
            if (status != null) return;
            status = outcome;
            done.countDown();
        }

        void await() {
            try {
                if (!done.await(remaining(), TimeUnit.MILLISECONDS)) finish("timeout");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                finish("unavailable");
            }
        }

        String result() {
            await();
            synchronized (this) {
                String sha = started == 0 ? "null" : "\"" + digest + "\"";
                return "{\"status\":\"" + status + "\",\"isolatedUid\":" + uid
                        + ",\"pid\":" + pid + ",\"sha256\":" + sha + "}\n";
            }
        }

        // A writer may never close its descriptor. Bound both byte count and time to EOF.
        byte[] read(ParcelFileDescriptor pipe) throws IOException, ErrnoException {
            try (var stream = new ParcelFileDescriptor.AutoCloseInputStream(pipe)) {
                byte[] bytes = new byte[ProbeService.LIMIT + 1];
                StructPollfd poll = new StructPollfd();
                poll.fd = pipe.getFileDescriptor();
                poll.events = (short) OsConstants.POLLIN;
                int used = 0;
                while (used < bytes.length) {
                    int left = remaining();
                    if (left == 0 || Os.poll(new StructPollfd[]{poll}, left) == 0) {
                        finish("timeout");
                        return null;
                    }
                    int count = stream.read(bytes, used, bytes.length - used);
                    if (count < 0) return java.util.Arrays.copyOf(bytes, used);
                    used += count;
                }
                return null;
            }
        }

        void execute(ParcelFileDescriptor pipe) {
            boolean bound = false;
            try {
                byte[] source = read(pipe);
                if (!ProbeService.valid(source)) {
                    finish("invalid");
                    return;
                }
                byte[] hash = MessageDigest.getInstance("SHA-256").digest(source);
                StringBuilder hex = new StringBuilder(64);
                for (byte b : hash) hex.append(Integer.toHexString(256 + (b & 255)), 1, 3);
                digest = hex.toString();
                input = source;
                String instance = "test" + UUID.randomUUID().toString().replace("-", "");
                if (remaining() == 0) {
                    finish("timeout");
                    return;
                }
                bound = context.bindIsolatedService(new Intent(context, ProbeService.class),
                        Context.BIND_AUTO_CREATE, instance, context.getMainExecutor(), this);
                if (!bound) finish("unavailable");
                await();
            } catch (IOException | ErrnoException | NoSuchAlgorithmException | RuntimeException error) {
                finish("unavailable");
            } finally {
                input = null;
                if (bound) {
                    try { context.unbindService(this); } catch (RuntimeException ignored) { }
                }
            }
        }

        @Override public void onServiceConnected(ComponentName name, IBinder service) {
            byte[] source = input;
            if (source == null || done.getCount() == 0) return;
            Parcel data = Parcel.obtain();
            try {
                data.writeStrongBinder(this);
                data.writeByteArray(source);
                if (!service.transact(ProbeService.RUN, data, null, IBinder.FLAG_ONEWAY)) finish("unavailable");
            } catch (RemoteException | RuntimeException error) {
                finish("unavailable");
            } finally {
                data.recycle();
                input = null;
            }
        }

        @Override public synchronized void onServiceDisconnected(ComponentName name) {
            boolean expired = started != 0 && SystemClock.elapsedRealtime() - started >= ProbeService.DEADLINE_MS;
            finish(expired ? "timeout" : "unavailable");
        }

        @Override public void onNullBinding(ComponentName name) { finish("unavailable"); }
        @Override public void onBindingDied(ComponentName name) { finish("unavailable"); }

        @Override protected synchronized boolean onTransact(int code, Parcel in, Parcel reply, int flags) {
            int sender = Binder.getCallingUid();
            int process = Binder.getCallingPid();
            if (!Process.isIsolatedUid(sender) || process <= 0 || reply == null || status != null) return false;
            int value = in.readInt();
            in.enforceNoDataAvail();
            if (code == ProbeService.START && started == 0) {
                uid = sender;
                pid = process;
                started = SystemClock.elapsedRealtime();
            } else if (code == ProbeService.FINISH && started != 0 && uid == sender && pid == process) {
                if (SystemClock.elapsedRealtime() - started >= ProbeService.DEADLINE_MS) finish("timeout");
                else if (value == 1) finish("passed");
                else if (value == 0) finish("failed");
                else if (value == -1) finish("exception");
                else finish("unavailable");
            } else return false;
            reply.writeInt(1);
            return true;
        }
    }

    @Override public String getType(Uri uri) { return null; }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { throw new UnsupportedOperationException(); }
    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}
