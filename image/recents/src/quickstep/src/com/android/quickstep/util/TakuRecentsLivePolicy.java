/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.quickstep.util;

import android.app.Application;
import android.content.Context;
import android.os.FileObserver;
import android.os.Process;
import android.util.Log;
import com.haipro.live.policy.ParamsView;
import com.haipro.live.policy.PolicyHost;
import com.haipro.live.policy.PolicyTable;
import com.haipro.live.shell.ShellLivePolicy;
import com.haipro.live.shell.ShellPolicyDirectory;
import java.io.File;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Launcher3's policy host (Live-OS spec §1.5, §5.10; host id {@code launcher}): one {@link PolicyHost} over
 * {@code /data/user/0/com.android.launcher3/files/live_policy/}, the directory LivePolicyBus (A3) delivers to, and
 * the {@code launcher.recents.params} table: the Taku overview deck's corner radius ({@link TaskCornerRadius}) and
 * its overlap, page stride, rear-card scale and veil ({@link TakuRecentsDepth}).
 *
 * <p>{@link #values} is what the deck reads, once per call: one volatile read and an identity compare, the values
 * themselves parsed once per table. Until {@link #install} has attached the host they are the built-in table, the
 * literals the patch had before C1. A new table applies to the next layout or frame, without restarting Launcher3.
 *
 * <p>{@link #install} is called lazily from {@link TaskCornerRadius#get} (the first overview layout has a Context)
 * and moves all file work to the policy thread. A failure leaves the deck on its built-in values.
 */
public final class TakuRecentsLivePolicy {
    public static final String HOST_ID = "launcher";
    public static final String DIRECTORY = "live_policy";
    private static final String TAG = "TakuRecentsLivePolicy";
    private static final ShellLivePolicy.Port PARAMS = ShellLivePolicy.port("launcher.recents.params");
    private static final AtomicBoolean INSTALLED = new AtomicBoolean();
    /** Kept referenced: a collected FileObserver stops watching. */
    private static volatile FileObserver observer;
    private static volatile Values values;

    private TakuRecentsLivePolicy() {}

    /** One table's values, in the units the deck uses. */
    public static final class Values {
        final PolicyTable table;
        public final float cornerRadiusDp, deckOverlap, minPageStrideDp, rearScaleDrop, rearTint;

        Values(PolicyTable table) {
            this.table = table;
            ParamsView v = ShellLivePolicy.Port.paramsOf(table);
            cornerRadiusDp = (float) v.number("cornerRadiusDp");
            deckOverlap = (float) v.number("deckOverlap");
            minPageStrideDp = (float) v.number("minPageStrideDp");
            rearScaleDrop = (float) v.number("rearScaleDrop");
            rearTint = (float) v.number("rearTint");
        }
    }

    public static Values values() {
        PolicyTable t = PARAMS.table();
        Values v = values;
        if (v == null || v.table != t) {
            v = new Values(t);
            values = v;
        }
        return v;
    }

    /** Starts the host once per process (main process only); returns at once, the work runs off the caller. */
    public static void install(Context context) {
        if (!INSTALLED.compareAndSet(false, true)) return;
        try {
            if (!context.getPackageName().equals(Application.getProcessName())) return;
            Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
            ScheduledExecutorService scheduler = ShellPolicyDirectory.defaultScheduler();
            scheduler.execute(() -> {
                try {
                    ShellPolicyDirectory dir = new ShellPolicyDirectory(new File(app.getFilesDir(), DIRECTORY), scheduler,
                            line -> Log.i(TAG, line));
                    dir.prepare();
                    PolicyHost host = new PolicyHost(HOST_ID, dir, Process.myPid());
                    // Watch first, then register: a table renamed in meanwhile is read by register() or delivered after.
                    observer = dir.watch(host::onFileEvent);
                    ShellLivePolicy.attach(host);
                } catch (Exception | LinkageError e) {
                    Log.w(TAG, "live policy unavailable; built-in recents values only", e);
                }
            });
        } catch (RuntimeException e) {
            Log.w(TAG, "live policy unavailable; built-in recents values only", e);
        }
    }
}
