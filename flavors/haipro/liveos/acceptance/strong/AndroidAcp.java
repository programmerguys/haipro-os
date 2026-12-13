// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

/** Disposable AVD-only entry point. It never ships inside the production Broker.
 * The peer runs agy acp. The device owns conversation, tools, approval and cancellation. */
public final class AndroidAcp implements AgyAcpChat.LabAcp {
    private final String thread;
    private final long until, elapsedLimit;
    private final LocalServerSocket server;
    private final CompletableFuture<LocalSocket> peer = new CompletableFuture<>();
    private final AtomicBoolean used = new AtomicBoolean();
    private volatile boolean closed;

    private AndroidAcp(byte[] key, String thread, long until) throws Exception {
        this.thread = thread;
        this.until = until;
        this.elapsedLimit = SystemClock.elapsedRealtime() + until - System.currentTimeMillis();
        server = new LocalServerSocket("taku-live-acp-" + new String(key,0,16,StandardCharsets.US_ASCII));
        Thread accept = new Thread(() -> {
            try {
                while (!closed) {
                    LocalSocket client = server.accept();
                    boolean granted = false;
                    try {
                        int uid = client.getPeerCredentials().getUid();
                        if (uid != 0 && uid != 2000) continue;
                        client.setSoTimeout(3000);
                        byte[] line = client.getInputStream().readNBytes(65);
                        boolean valid = line.length==65 && line[64]=='\n' && MessageDigest.isEqual(key,Arrays.copyOf(line,64));
                        Arrays.fill(line,(byte)0);
                        if (!valid || closed) continue;
                        client.setSoTimeout(0);
                        granted = peer.complete(client);
                        return;
                    } catch (IOException invalid) {
                        // Failed handshakes get no reply or second attempt on this socket.
                    } finally { if (!granted) close(client); }
                }
            } catch (IOException stopped) {
                peer.completeExceptionally(new IOException("LAB_ACP_CLOSED"));
            } finally {
                Arrays.fill(key,(byte)0);
                try { server.close(); } catch (IOException ignored) { }
            }
        }, "lab-acp-accept");
        accept.setDaemon(true);
        accept.start();
        Thread watchdog = new Thread(() -> {
            while (permits(thread)) SystemClock.sleep(250);
            shutdown();
        }, "lab-acp-end");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    private static void close(LocalSocket socket) {
        try { socket.shutdownInput(); } catch (IOException ignored) {}
        try { socket.shutdownOutput(); } catch (IOException ignored) {}
        try { socket.close(); } catch (IOException ignored) {}
    }

    private void shutdown() {
        closed = true;
        try { server.close(); } catch (IOException ignored) {}
        peer.thenAccept(AndroidAcp::close);
        peer.completeExceptionally(new IOException("LAB_ACP_CLOSED"));
    }

    @Override public boolean permits(String id) {
        return !closed && thread.equals(id) && System.currentTimeMillis()<until && SystemClock.elapsedRealtime()<elapsedLimit;
    }

    boolean authorized() { return permits(thread); }

    @Override public boolean admit(String id, JSONObject request) {
        if (!permits(id) || !AgyAcpSessions.validThread(request.optString("composerRequestId"))
                || !"Taku Agent".equals(request.optString("foreground")) || request.optBoolean("includeScreenshot")
                || !request.optString("screenshot").isEmpty() || request.has("kind") || request.has("panelUpdate")
                || request.has("quote") || request.has("invocationFusion")
                || (request.has("attachments") && (request.optJSONArray("attachments")==null || request.optJSONArray("attachments").length()!=0))
                || (request.has("plugins") && (request.optJSONArray("plugins")==null || request.optJSONArray("plugins").length()!=0))
                || !request.optString("steerOf").isEmpty() || request.optString("prompt").isBlank()
                || request.optString("prompt").length()>16000) return false;
        try {
            if (!NativeBridge.agySessions.agy(thread) || PhoneSurf.currentUser()!=0) return false;
            if (!used.get() && !NativeBridge.agySessions.acpSession(thread).isEmpty()) return false;
            String value = TaskBroker.command("/system/bin/content","call","--uri",
                    "content://org.agentos.assistant.open-access","--method","manageAssistant","--arg",
                    "{\"operation\":\"mainThread/get\"}").trim();
            int pos = value.indexOf("result=");
            if (pos<0 || !value.endsWith("}]")) return false;
            JSONObject data = new JSONObject(value.substring(pos+7,value.length()-2));
            return data.optBoolean("ok") && thread.equals(data.getJSONObject("result").optString("threadId"));
        } catch (Exception unavailable) { return false; }
    }

    @Override public AgyAcpRuntime.Agent start(List<String> command, Map<String,String> env, File cwd) throws IOException {
        AgyAcpRuntime.requireAllowed(AgyAcpRuntime.Purpose.INFERENCE,command);
        if (!permits(thread) || !used.compareAndSet(false,true)) throw new IOException("LAB_ACP_DISABLED");
        try {
            LocalSocket socket = peer.get(20,TimeUnit.SECONDS);
            if (!permits(thread)) throw new IOException("LAB_ACP_CLOSED");
            InputStream from = socket.getInputStream();
            OutputStream to = socket.getOutputStream();
            PhoneLoop loop = new PhoneLoop(this,from,to);
            return new AgyAcpRuntime.Agent() {
                @Override public InputStream stdout() { return loop.stdout(); }
                @Override public OutputStream stdin() { return loop.stdin(); }
                @Override public InputStream stderr() { return new ByteArrayInputStream(new byte[0]); }
                @Override public boolean alive() { return permits(thread) && loop.open(); }
                @Override public void destroy() { loop.close(); shutdown(); }
            };
        } catch (Exception failure) {
            shutdown();
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IOException("LAB_ACP_UNAVAILABLE");
        }
    }

    private static byte[] line(int length) throws IOException {
        byte[] value = System.in.readNBytes(length);
        if (value.length!=length || System.in.read()!='\n') throw new IOException("LAB_ACP_INPUT");
        return value;
    }

    public static void main(String[] args) throws Exception {
        long until = Math.multiplyExact(Long.parseLong(System.getProperty("haipro.liveui.labUntil","0")),1000L);
        long remaining = until-System.currentTimeMillis();
        if (args.length!=0 || !"1".equals(System.getProperty("haipro.liveui.labAcp"))
                || "1".equals(System.getProperty("haipro.liveui.localAuthor")) || remaining<=0 || remaining>3600000L
                || !"ranchu".equals(Build.HARDWARE) || Process.myUid()!=0 || RuntimeQueueRoot.production(TaskBroker.ROOT)
                || !"1".equals(TaskBroker.command("/system/bin/getprop","ro.kernel.qemu").trim())
                || AgyGemini.installed()) throw new IOException("LAB_ACP_DISABLED");
        byte[] key = line(64);
        for (byte b : key) if (!(b>='0' && b<='9' || b>='a' && b<='f')) throw new IOException("LAB_ACP_INPUT");
        String id = new String(line(36),StandardCharsets.US_ASCII);
        if (!AgyAcpSessions.validThread(id) || !UUID.fromString(id).toString().equals(id))
            throw new IOException("LAB_ACP_THREAD");
        AndroidAcp lab = new AndroidAcp(key,id,until);
        AgyAcpChat.installLabAcp(lab);
        TaskBroker.main(args);
    }
}
