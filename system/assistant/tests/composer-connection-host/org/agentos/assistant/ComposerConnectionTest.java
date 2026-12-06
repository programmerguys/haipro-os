package org.agentos.assistant;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

public final class ComposerConnectionTest {
    private static final String THREAD = "01a22265-3e17-7e91-83a6-b5e7662ded3f";
    private static final class TestContext extends Context {
        final MemoryPreferences prefs = new MemoryPreferences();
        public SharedPreferences getSharedPreferences(String name, int mode) { return prefs; }
    }
    private static ComposerOptions.Catalog catalog() throws Exception {
        return new ComposerOptions.Catalog(new JSONArray().put(new JSONObject().put("model", "old-model"))
                .put(new JSONObject().put("model", "gemini-current")));
    }
    private static JSONObject selected(String mode) throws Exception {
        return new JSONObject().put("mode", mode).put("model", "agy_acp".equals(mode) ? "gemini-current" : "");
    }
    private static void await(CountDownLatch latch) throws Exception {
        if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("test barrier timed out");
    }
    private static void join(Thread thread) throws Exception {
        thread.join(5000);
        if (thread.isAlive()) throw new AssertionError("connection/send deadlock");
    }
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private static void switchWindow(boolean loseReply) throws Exception {
        TestContext context = new TestContext();
        context.prefs.edit().putString("modelConnectionMode", "agy_acp").putString("model", "old-model").commit();
        ComposerOptions.SubmissionOptions old = new ComposerOptions.SubmissionOptions(catalog(), null);
        CountDownLatch remoteChanged = new CountDownLatch(1), releaseReply = new CountDownLatch(1), applying = new CountDownLatch(1);
        AtomicReference<Throwable> switchResult = new AtomicReference<>(), applyResult = new AtomicReference<>();
        NativeClient.transport = request -> {
            remoteChanged.countDown(); // Broker has changed mode; its response is still in flight.
            await(releaseReply);
            if (loseReply) throw new IOException("lost select reply");
            return selected("agy_acp");
        };
        JSONObject untouched = new JSONObject().put("marker", true);
        Thread switching = new Thread(() -> {
            try { ComposerOptions.switchConnection(context, "agy_acp", "gemini-current"); }
            catch (Throwable error) { switchResult.set(error); }
        });
        Thread sending = new Thread(() -> {
            try {
                applying.countDown();
                // Real composer reservation already owns this monitor when invoking apply.
                synchronized (ComposerPreferences.class) { old.apply(context.prefs, THREAD, untouched); }
            } catch (Throwable error) { applyResult.set(error); }
        });
        switching.start();
        try {
            await(remoteChanged);
            sending.start();
            await(applying);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (sending.isAlive() && sending.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline)
                Thread.yield();
            check(sending.getState() == Thread.State.BLOCKED,
                    "send used old preferences while broker select was in flight");
        } finally {
            releaseReply.countDown();
            join(switching);
            if (sending.getState() != Thread.State.NEW) join(sending);
        }
        check(loseReply ? switchResult.get() instanceof IOException : switchResult.get() == null, "unexpected switch result");
        check(applyResult.get() instanceof ComposerOptions.ConnectionChanged, "old send must retry after switch");
        check(untouched.length() == 1, "rejected send modified its request");
        if (loseReply) {
            ComposerOptions.SubmissionOptions uncertain = new ComposerOptions.SubmissionOptions(catalog(), null);
            try {
                uncertain.apply(context.prefs, THREAD, new JSONObject());
                throw new AssertionError("uncertain connection accepted a send");
            } catch (ComposerOptions.ConnectionChanged expected) { }
            NativeClient.transport = request -> { throw new IOException("read unavailable"); };
            try {
                ComposerOptions.prepareSubmission(context);
                throw new AssertionError("failed reconciliation accepted a send");
            } catch (IOException expected) { }
        }
        NativeClient.transport = request -> "rpc".equals(request.optString("op"))
                ? new JSONObject().put("data", catalog().getModels()) : selected("agy_acp");
        JSONObject fresh = new JSONObject();
        ComposerOptions.prepareSubmission(context).apply(context.prefs, THREAD, fresh);
        check("gemini-current".equals(fresh.optString("model")), "fresh send did not use new connection: " + fresh + " prefs=" + context.prefs.getString("model", "?"));
        check("agy_acp".equals(context.prefs.getString("modelConnectionMode", "")), "preferences not reconciled");
    }
    private static void sendBeforeSwitch() throws Exception {
        TestContext context = new TestContext();
        context.prefs.edit().putString("modelConnectionMode", "agy_acp").putString("model", "old-model").commit();
        ComposerOptions.SubmissionOptions options = new ComposerOptions.SubmissionOptions(catalog(), null);
        CountDownLatch reserved = new CountDownLatch(1), finishReservation = new CountDownLatch(1);
        CountDownLatch switchingStarted = new CountDownLatch(1), remoteCalled = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        JSONObject request = new JSONObject();
        NativeClient.transport = input -> { remoteCalled.countDown(); return selected("agy_acp"); };
        Thread sending = new Thread(() -> {
            try {
                synchronized (ComposerPreferences.class) {
                    options.apply(context.prefs, THREAD, request);
                    reserved.countDown();
                    await(finishReservation); // reservation persists before releasing this lock
                }
            } catch (Throwable error) { failure.set(error); }
        });
        Thread switching = new Thread(() -> {
            try {
                switchingStarted.countDown();
                ComposerOptions.switchConnection(context, "agy_acp", "gemini-current");
            } catch (Throwable error) { failure.set(error); }
        });
        sending.start();
        try {
            await(reserved);
            switching.start();
            await(switchingStarted);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (switching.isAlive() && switching.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline)
                Thread.yield();
            check(switching.getState() == Thread.State.BLOCKED && remoteCalled.getCount() == 1,
                    "broker switched before the existing reservation finished");
        } finally {
            finishReservation.countDown();
            join(sending);
            if (switching.getState() != Thread.State.NEW) join(switching);
        }
        check(failure.get() == null && "old-model".equals(request.getString("model")), "send-first ordering failed");
        check(remoteCalled.getCount() == 0, "switch never completed");
    }
    public static void main(String[] args) throws Exception {
        sendBeforeSwitch();
        switchWindow(false);
        switchWindow(true);
        System.out.println("PASS ComposerConnectionTest: send-first ordering, in-flight switch, stale send, lost reply, failed read, recovery");
    }
}
