// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;

/** Exercises the production wire, peer checks and deadline without a phone, credentials or a listener. */
public final class BrokerProgramClientTest {
    private static int checks;
    private static final int UID = 10235;
    private static final String PACKAGE = "org.agentos.agent";
    private static final String TARGET = "agy.skillHint";
    private static final String REVISION = "f0".repeat(32);
    private static final String OK = "{\"revision\":\"" + REVISION + "\",\"output\":{\"skill\":null}}";

    public static class Packages {
        String[] packages = {PACKAGE};
        int signature;
        public String[] getPackagesForUid(int uid) { return packages; }
        public int checkUidSignatures(int uid, int other) {
            return uid == UID && other == 1000 ? signature : -1;
        }
    }

    public static class NewPackages extends Packages {
        @Override public int checkUidSignatures(int uid, int other) { throw new AssertionError("legacy overload"); }
        public int checkUidSignatures(int uid, int other, int user) {
            return user == 0 ? super.checkUidSignatures(uid, other) : -1;
        }
    }

    private static void check(boolean result, String reason) {
        checks++;
        if (!result) throw new AssertionError(reason);
    }

    private static byte[] frame(String value) throws Exception {
        byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(utf8.length);
        out.write(utf8);
        return bytes.toByteArray();
    }

    private static JSONObject exchange(int uid, Packages pm, byte[] reply, ByteArrayOutputStream sent) {
        return BrokerProgramClient.bounded(deadline -> BrokerProgramClient.exchange(deadline,
                BrokerProgramClient.request(TARGET, new JSONObject().put("prompt", "查快递")),
                uid, pm, pm.getClass(), new ByteArrayInputStream(reply) {
                    @Override public int read(byte[] dst, int offset, int count) {
                        return super.read(dst, offset, Math.min(3, count));
                    }
                }, sent));
    }

    private static void reject(int uid, Packages pm) throws Exception {
        ByteArrayOutputStream sent = new ByteArrayOutputStream();
        check(exchange(uid, pm, frame(OK), sent) == null && sent.size() == 0, "refused before disclosing facts");
    }

    private static void framingAndIdentity() throws Exception {
        for (Packages pm : new Packages[]{new Packages(), new NewPackages()}) {
            ByteArrayOutputStream sent = new ByteArrayOutputStream();
            JSONObject result = exchange(UID, pm, frame(OK), sent);
            check(result != null && REVISION.equals(result.getString("revision"))
                    && result.getJSONObject("output").isNull("skill"), "fragmented response");
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(sent.toByteArray()));
            check(in.readInt() == in.available(), "big-endian UTF-8 byte length");
            JSONObject request = new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            check(request.length() == 2 && TARGET.equals(request.getString("target"))
                    && "查快递".equals(request.getJSONObject("facts").getString("prompt")), "request shape");
            pm.signature = -1;
            reject(UID, pm);
        }
        Packages claimsAll = new Packages() {
            @Override public int checkUidSignatures(int uid, int other) { return 0; }
        };
        // The permissive package service above must not make these non-app or other-user UIDs eligible.
        for (int uid : new int[]{0, 1000, 2000, 9999, 99001, UID + 100000}) reject(uid, claimsAll);
        for (String[] packages : new String[][]{null, {}, {PACKAGE, "another"}, {"org.agentos.agent.fake"}}) {
            Packages pm = new Packages();
            pm.packages = packages;
            reject(UID, pm);
        }
        reject(UID, new Packages() {
            @Override public String[] getPackagesForUid(int uid) { throw new IllegalStateException(); }
        });
        reject(UID, new Packages() {
            @Override public int checkUidSignatures(int uid, int other) {
                Thread.currentThread().interrupt(); // cancellation while the platform call was outstanding
                return 0;
            }
        });
        int base = BrokerProgramClient.request(TARGET, new JSONObject().put("prompt", "")).length;
        String text = "x".repeat(16384 - base);
        check(BrokerProgramClient.request(TARGET, new JSONObject().put("prompt", text)).length == 16384, "request limit");
        check(BrokerProgramClient.request(TARGET, new JSONObject().put("prompt", text + "界")) == null, "oversized request");
    }

    private static void invalidResponses() throws Exception {
        Packages pm = new Packages();
        for (String bad : new String[]{"", "{}", "{\"error\":\"NO_PROGRAM\"}", OK + "{}",
                OK.replace(REVISION, "a".repeat(63)), OK.replace(REVISION, "A".repeat(64)),
                OK.replace("{\"skill\":null}", "null"), OK.replace("\"output\"", "\"error\":1,\"output\""),
                OK + "\u0000", OK + " ".repeat(4097 - OK.length())})
            check(exchange(UID, pm, frame(bad), new ByteArrayOutputStream()) == null, "malformed or error response");
        check(exchange(UID, pm, frame(OK + " ".repeat(4096 - OK.length())), new ByteArrayOutputStream()) != null,
                "response byte limit");
        byte[] valid = frame(OK);
        byte[] invalid = frame(OK.replace("null", "\"x\""));
        invalid[invalid.length - 4] = (byte) 0xff;
        for (byte[] bad : new byte[][]{new byte[0], {-1, -1, -1, -1}, Arrays.copyOf(valid, valid.length - 1), invalid})
            check(exchange(UID, pm, bad, new ByteArrayOutputStream()) == null, "invalid frame or encoding");
    }

    private static void deadlineAndSaturation() throws Exception {
        check(BrokerProgramClient.bounded(deadline -> { throw new IOException("missing"); }) == null, "no listener");
        ByteArrayOutputStream sent = new ByteArrayOutputStream();
        check(BrokerProgramClient.exchange(System.nanoTime() - 1, new byte[]{1}, UID, new Packages(), Packages.class,
                new ByteArrayInputStream(frame(OK)), sent) == null && sent.size() == 0, "no late dispatch");
        Thread.currentThread().interrupt();
        check(BrokerProgramClient.bounded(deadline -> new JSONObject()) == null && Thread.interrupted(),
                "preserve caller interruption");
        CountDownLatch started = new CountDownLatch(4), release = new CountDownLatch(1);
        AtomicInteger fallbacks = new AtomicInteger();
        Thread[] callers = new Thread[4];
        try {
            for (int i = 0; i < callers.length; i++) {
                callers[i] = new Thread(() -> {
                    if (BrokerProgramClient.bounded(deadline -> {
                        started.countDown();
                        // Simulate an uninterruptible platform call, not just a slow read.
                        for (;;) {
                            try { release.await(); break; } catch (InterruptedException ignored) {}
                        }
                        return new JSONObject();
                    }) == null) fallbacks.incrementAndGet();
                });
                callers[i].start();
            }
            check(started.await(2, TimeUnit.SECONDS), "four in flight");
            long start = System.nanoTime();
            check(BrokerProgramClient.bounded(deadline -> new JSONObject()) == null, "no unbounded overflow");
            check(System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(BrokerProgramClient.TIMEOUT_MS),
                    "saturation must reject promptly rather than waiting for the deadline");
            for (Thread caller : callers) caller.join(2L * BrokerProgramClient.TIMEOUT_MS);
            check(fallbacks.get() == 4, "all lanes released despite non-cooperative workers");
        } finally {
            release.countDown();
        }
    }

    public static void main(String[] args) throws Exception {
        framingAndIdentity();
        invalidResponses();
        deadlineAndSaturation();
        System.out.println("BrokerProgramClientTest: " + checks + " checks passed");
    }
}
