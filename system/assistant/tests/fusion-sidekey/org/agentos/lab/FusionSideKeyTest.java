// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;

/** FM-2 host test, see test-fusion-sidekey-host.sh. Feeds recorded {@code input_event} bytes to the watch. */
public final class FusionSideKeyTest {
    private static int checks;

    static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        checks++;
        System.out.println("  ok   " + message);
    }

    static void eventually(BooleanSupplier condition, String message) throws InterruptedException {
        long deadline = System.nanoTime() + 3_000_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out: " + message);
            Thread.sleep(2);
        }
        check(true, message);
    }

    // ---- recorded input ---------------------------------------------------------------------------------------

    /** One {@code struct input_event} (little-endian) of [size] bytes. */
    static byte[] ev(int size, int type, int code, int value) {
        ByteBuffer b = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
        if (size == 24) { b.putLong(1_765_339_440L); b.putLong(123_456L); }
        else { b.putInt(1_765_339_440); b.putInt(123_456); }
        b.putShort((short) type).putShort((short) code).putInt(value);
        return b.array();
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.writeBytes(p);
        return out.toByteArray();
    }

    static final int EV_SYN = 0, EV_ABS = 3, KEY_VOLUMEDOWN = 114;

    static byte[] press(int size) { return concat(ev(size, 1, 116, 1), ev(size, EV_SYN, 0, 0)); }
    static byte[] release(int size) { return concat(ev(size, 1, 116, 0), ev(size, EV_SYN, 0, 0)); }

    /** A device stream the test writes into, byte by byte when asked. */
    static final class Device {
        final PipedOutputStream out = new PipedOutputStream();
        final PipedInputStream in;
        Device() throws IOException { in = new PipedInputStream(out, 4096); }
        void write(byte[] bytes) throws IOException { out.write(bytes); out.flush(); }
        void trickle(byte[] bytes) throws IOException { for (byte b : bytes) { out.write(b); out.flush(); } }
        void end() throws IOException { out.close(); }
    }

    static final String PIXEL_DEVICES = String.join("\n",
            "I: Bus=0019 Vendor=0001 Product=0001 Version=0100",
            "N: Name=\"gpio-keys\"",
            "P: Phys=gpio-keys/input0",
            "H: Handlers=kbd event1 ",
            "B: PROP=0",
            "B: EV=3",
            "B: KEY=c000000000000 0",                         // volume up / down only (114, 115)
            "",
            "I: Bus=0000 Vendor=0000 Product=0000 Version=0000",
            "N: Name=\"s2mpg14-power-keys\"",
            "H: Handlers=kbd event2 ",
            "B: EV=3",
            "B: KEY=10000000000000 0",                        // KEY_POWER (116 = word 1, bit 52)
            "",
            "N: Name=\"touchscreen\"",
            "H: Handlers=event3 ",
            "B: EV=b",
            "B: KEY=400 0 0 0 0 0",                           // BTN_TOUCH (330)
            "B: ABS=6618000 0",
            "",
            "N: Name=\"hall-and-key\"",
            "H: Handlers=kbd event5 ",
            "B: KEY=10000000000000 0",                        // also KEY_POWER, not power-named
            "");

    final AtomicLong wall = new AtomicLong(1_765_339_440_000L), elapsed = new AtomicLong(10_000);
    final Map<String, Device> devices = new ConcurrentHashMap<>();
    final AtomicInteger changes = new AtomicInteger();
    /** Device opens by readers of {@link #watch}: a test swapping a stream waits until the old one was taken. */
    final AtomicInteger opens = new AtomicInteger();

    FusionSideKeyWatch watch(String devicesText, int size) {
        FusionSideKeyWatch w = new FusionSideKeyWatch(() -> devicesText, path -> {
            Device d = devices.get(path);
            if (d == null) throw new IOException("ENOENT " + path);
            opens.incrementAndGet();
            return d.in;
        }, wall::get, elapsed::get, size);
        w.onChange(changes::incrementAndGet);
        return w;
    }

    // ---- tests ------------------------------------------------------------------------------------------------

    void bitmapAndDiscovery() {
        System.out.println("== KEY bitmap and device discovery");
        check(FusionSideKeyWatch.hasKey("10000000000000 0", 116), "64-bit words: bit 52 of word 1 is KEY_POWER");
        check(!FusionSideKeyWatch.hasKey("c000000000000 0", 116), "volume keys only: no KEY_POWER");
        check(FusionSideKeyWatch.hasKey("100000 0 0 0", 116, 32), "32-bit kernel: bit 20 of word 3 is KEY_POWER");
        check(!FusionSideKeyWatch.hasKey("100000 0 0 0", 116), "the same text on a 64-bit kernel is not KEY_POWER");
        check(!FusionSideKeyWatch.hasKey("ffffffffffffffff", 116), "one word cannot hold code 116");
        check(!FusionSideKeyWatch.hasKey("zz 0", 116), "malformed hex is not a key");
        check(!FusionSideKeyWatch.hasKey("", 116), "empty bitmap");
        check(!FusionSideKeyWatch.hasKey("1 100000000000000000 0", 116), "a word wider than the long is malformed");
        check(!FusionSideKeyWatch.hasKey("10000000000000 0", 116, 16), "only 32 or 64 bit words");
        List<String> found = FusionSideKeyWatch.powerKeyDevices(PIXEL_DEVICES);
        check(found.equals(List.of("/dev/input/event2", "/dev/input/event5")), "power-named device first, others after: " + found);
        check(FusionSideKeyWatch.powerKeyDevices("N: Name=\"x\"\nH: Handlers=kbd\nB: KEY=10000000000000 0\n").isEmpty(),
                "a block without an event handler is skipped");
        check(FusionSideKeyWatch.powerKeyDevices(null).isEmpty() && FusionSideKeyWatch.powerKeyDevices("garbage\n\n").isEmpty(),
                "no text, no devices");
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 9; i++) many.append("N: Name=\"pwrkey").append(i).append("\"\nH: Handlers=event").append(i)
                .append("\nB: KEY=10000000000000 0\n\n");
        check(FusionSideKeyWatch.powerKeyDevices(many.toString()).size() == FusionSideKeyWatch.MAX_DEVICES, "at most four devices");
    }

    void onlyThePowerKey(int size) throws Exception {
        System.out.println("== only KEY_POWER press / release (" + size + "-byte records)");
        devices.clear();
        Device d = new Device();
        devices.put("/dev/input/event2", d);
        FusionSideKeyWatch w = watch("N: Name=\"pon\"\nH: Handlers=event2\nB: KEY=10000000000000 0\n", size);
        check(w.start(), "available with one power key device");
        check(w.section() instanceof JSONObject, "section is an object while available");
        // Noise: other keys, autorepeat of the power key, touch, sync. None of it is an edge.
        d.write(concat(ev(size, 1, KEY_VOLUMEDOWN, 1), ev(size, 1, KEY_VOLUMEDOWN, 0), ev(size, EV_ABS, 0x35, 300),
                ev(size, EV_SYN, 0, 0), ev(size, 1, 116, 2)));
        // The unknown start: the first thing seen is a release (the broker started mid-press). Stays released.
        d.write(release(size));
        wall.set(1_765_339_441_000L);
        d.write(press(size));
        eventually(() -> state(w).optBoolean("down"), "press: down");
        JSONObject s = state(w);
        check(s.getLong("edge") == 1 && s.getLong("downAt") == 1_765_339_441_000L, "one edge, downAt stamped: " + s);
        d.write(ev(size, 1, 116, 2));                                // autorepeat while held
        wall.set(1_765_339_441_400L);
        d.trickle(release(size));                                    // split across reads, one byte at a time
        eventually(() -> !state(w).optBoolean("down"), "release (byte by byte): up");
        s = state(w);
        check(s.getLong("edge") == 2 && s.getLong("upAt") == 1_765_339_441_400L, "two edges, upAt stamped: " + s);
        d.write(release(size));                                      // repeated release: ignored
        wall.set(1_765_339_442_000L);
        d.write(press(size));
        d.write(press(size));                                        // repeated press: a missed release, still a press
        eventually(() -> state(w).getLong("edge") == 4, "repeated release ignored, repeated press counted");
        JSONObject section = (JSONObject) w.section();
        check(section.length() == 4 && section.has("down") && section.has("downAt") && section.has("upAt")
                && section.has("edge"), "section has exactly the schema's four fields: " + section);
        d.end();
        eventually(() -> !w.available(), "stream ended: unavailable");
        check(w.section() == JSONObject.NULL, "section turns null");
        check(state(w).getString("reason").startsWith(FusionSideKeyWatch.READ_FAILED), "reason names the failure");
        check(!state(w).getBoolean("down"), "an unavailable key never reads as down");
    }

    void malformedBytesDoNotStopTheReader() throws Exception {
        System.out.println("== malformed bytes");
        devices.clear();
        Device d = new Device();
        devices.put("/dev/input/event2", d);
        FusionSideKeyWatch w = watch(PIXEL_DEVICES.replace("event5", "event9"), 24);
        check(w.start(), "started");
        byte[] junk = new byte[24 * 40];
        new Random(7).nextBytes(junk);
        // Junk that happens to decode as a power press would be one edge at most per record; force none to.
        for (int i = 0; i < junk.length; i += 24) junk[i + 16] = 9;  // type 9: not EV_KEY
        d.write(junk);
        d.write(press(24));
        eventually(() -> state(w).optBoolean("down"), "after 40 junk records the next press still reads");
        check(state(w).getLong("edge") == 1, "junk produced no edge");
        check(w.available(), "event9 failing to open left event2 serving: still available");
        d.end();
        eventually(() -> !w.available(), "last device gone: unavailable");
    }

    void rearm() throws Exception {
        System.out.println("== re-arm");
        devices.clear();
        String[] text = {"N: Name=\"nothing\"\nH: Handlers=event1\nB: KEY=c000000000000 0\n"};
        FusionSideKeyWatch w = new FusionSideKeyWatch(() -> text[0], path -> {
            Device dv = devices.get(path);
            if (dv == null) throw new IOException("ENOENT");
            return dv.in;
        }, wall::get, elapsed::get, 24);
        check(!w.start(), "no power key device: unavailable");
        check(FusionSideKeyWatch.NO_DEVICE.equals(state(w).getString("reason")), "reason NO_POWER_KEY_DEVICE");
        check(!w.rearm(30_000), "re-arm inside the interval does nothing");
        Device d = new Device();
        devices.put("/dev/input/event2", d);
        text[0] = PIXEL_DEVICES.replace("event5", "event9");
        elapsed.addAndGet(30_000);
        check(w.rearm(30_000), "re-arm after the interval probes again");
        check(w.available() && state(w).isNull("reason"), "now available, no reason");
        check(!w.rearm(0), "an available watch is never re-probed");
        d.write(press(24));
        eventually(() -> state(w).optBoolean("down"), "the new reader serves edges");
        FusionSideKeyWatch broken = new FusionSideKeyWatch(() -> { throw new IOException("EACCES"); },
                path -> { throw new IOException("no"); }, wall::get, elapsed::get, 24);
        check(!broken.start(), "unreadable devices file: unavailable");
        check(state(broken).getString("reason").startsWith(FusionSideKeyWatch.READ_FAILED), "reason READ_FAILED");
        d.end();
    }

    void concurrentRearmProbesOnce() throws Exception {
        System.out.println("== concurrent re-arms probe once");
        devices.clear();
        AtomicInteger reads = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        boolean[] block = {false};
        FusionSideKeyWatch w = new FusionSideKeyWatch(() -> {
            reads.incrementAndGet();
            if (block[0]) {
                try { release.await(3, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            return "N: Name=\"nothing\"\nH: Handlers=event1\nB: KEY=c000000000000 0\n";
        }, path -> { throw new IOException("ENOENT"); }, wall::get, elapsed::get, 24);
        check(!w.start(), "no power key device: unavailable");
        reads.set(0);
        block[0] = true;
        elapsed.addAndGet(30_000);
        int callers = 8;
        CyclicBarrier go = new CyclicBarrier(callers);
        AtomicInteger probed = new AtomicInteger();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < callers; i++) {
            Thread t = new Thread(() -> {
                try { go.await(3, TimeUnit.SECONDS); }
                catch (Exception e) { throw new IllegalStateException(e); }
                if (w.rearm(30_000)) probed.incrementAndGet();
            });
            threads.add(t);
            t.start();
        }
        eventually(() -> reads.get() >= 1, "one re-arm is probing (blocked on the devices file)");
        Thread.sleep(100);  // the other callers have had time to slip past an unguarded check
        check(reads.get() == 1, "while one probe runs, no second probe starts: " + reads.get() + " reads");
        release.countDown();
        for (Thread t : threads) t.join(3_000);
        check(probed.get() == 1 && reads.get() == 1, "exactly one of " + callers + " concurrent re-arms probed: "
                + probed.get() + " probed, " + reads.get() + " reads");
        block[0] = false;
        check(!w.rearm(30_000), "the claimed probe counts toward the interval");
        elapsed.addAndGet(30_000);
        check(w.rearm(30_000) && reads.get() == 2, "after the probe finished and the interval passed, re-arm probes again");
    }

    void staleReadersAreIgnored() throws Exception {
        System.out.println("== a re-probe retires the old readers");
        devices.clear();
        Device first = new Device();
        devices.put("/dev/input/event2", first);
        String text = "N: Name=\"pwrkey\"\nH: Handlers=event2\nB: KEY=10000000000000 0\n";
        FusionSideKeyWatch w = watch(text, 24);
        int opened = opens.get();
        check(w.start(), "started on the first stream");
        // The first reader must have taken the first stream before it is swapped, or both readers share the second.
        eventually(() -> opens.get() > opened, "the first reader opened its stream");
        // A second probe (as if the old device had failed and re-arm ran) opens a new stream.
        Device second = new Device();
        devices.put("/dev/input/event2", second);
        w.start();
        first.write(press(24));
        Thread.sleep(100);
        check(state(w).getLong("edge") == 0, "an edge on the retired stream is ignored");
        second.write(press(24));
        eventually(() -> state(w).getLong("edge") == 1, "the current stream counts");
        first.end();
        Thread.sleep(50);
        check(w.available(), "the retired stream ending does not make the watch unavailable");
        second.end();
    }

    void eventSizeGuard() {
        System.out.println("== event size");
        try {
            new FusionSideKeyWatch(() -> "", p -> null, wall::get, elapsed::get, 20);
            throw new AssertionError("expected a refusal");
        } catch (IllegalArgumentException refused) {
            check("FUSION_SIDEKEY_EVENT_SIZE".equals(refused.getMessage()), "only 16 or 24 byte records");
        }
        int size = FusionSideKeyWatch.defaultEventSize();
        check(size == 16 || size == 24, "this JVM's record size is " + size);
    }

    void groupAndFeed() throws Exception {
        System.out.println("== group: actions, hook, feed section");
        devices.clear();
        Device d = new Device();
        devices.put("/dev/input/event2", d);
        FusionSideKeyWatch w = watch("N: Name=\"pwrkey\"\nH: Handlers=event2\nB: KEY=10000000000000 0\n", 24);
        List<byte[]> delivered = new ArrayList<>();
        FusionFeed feed = new FusionFeed(bytes -> { synchronized (delivered) { delivered.add(bytes); } return true; });
        try {
            FusionSideKeyActions group = new FusionSideKeyActions(w);
            group.start(feed);
            eventually(() -> feed.current().optJSONObject("sidekey") != null, "feed carries the sidekey section");
            long before = feed.current().getLong("seq");
            long t0 = System.nanoTime();
            d.write(press(24));
            eventually(() -> feed.current().getJSONObject("sidekey").getBoolean("down"), "a press is in the feed");
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            check(ms < FusionFeed.COALESCE_MS + 40, "published at once, not coalesced (" + ms + " ms)");
            check(feed.current().getLong("seq") > before, "seq grew");
            JSONObject s = group.control("fusion/sidekey/state", new JSONObject(), null);
            check(s.getBoolean("available") && s.getBoolean("down") && s.getJSONArray("devices").length() == 1, "state: " + s);
            JSONObject armed = group.control("fusion/sidekey/arm", new JSONObject(), null);
            check(!armed.getBoolean("rearmed") && armed.getBoolean("available"), "arm on an available key: no re-probe");
            check(FusionActions.callHook("sidekey.state", null).getBoolean("down"), "hook sidekey.state");
            try {
                group.control("fusion/sidekey/nope", new JSONObject(), null);
                throw new AssertionError("expected a refusal");
            } catch (IllegalArgumentException refused) {
                check("HAIPRO_ACTION_INVALID".equals(refused.getMessage()), "unknown action refused");
            }
            d.end();
            eventually(() -> feed.current().isNull("sidekey"), "device lost: the feed's section is null");
        } finally {
            feed.close();
            FusionActions.resetForTest();
        }
    }

    void loadedByTheFamily() throws Exception {
        System.out.println("== loaded by name through fusion/*");
        java.io.File dir = java.nio.file.Files.createTempDirectory("fusion-sidekey").toFile();
        List<byte[]> sink = new ArrayList<>();
        FusionActions actions = new FusionActions(dir, new FusionFeed(bytes -> { sink.add(bytes); return true; }));
        try {
            check(actions.loadedGroups().contains("sidekey"), "the sidekey group loads from the jar by name");
            JSONObject s = actions.control("fusion/sidekey/state", new JSONObject(), null);
            // On a host without /proc/bus/input/devices (or without a power key) the key is honestly unavailable.
            check(s.has("available") && s.has("reason"), "state answers on this host: " + s);
            check(!actions.loadedGroups().contains("task"), "no other group came along");
        } finally {
            FusionActions.resetForTest();
        }
    }

    static JSONObject state(FusionSideKeyWatch w) { return w.state(); }

    public static void main(String[] args) throws Exception {
        FusionSideKeyTest t = new FusionSideKeyTest();
        t.bitmapAndDiscovery();
        t.onlyThePowerKey(24);
        t.onlyThePowerKey(16);
        t.malformedBytesDoNotStopTheReader();
        t.rearm();
        t.concurrentRearmProbesOnce();
        t.staleReadersAreIgnored();
        t.eventSizeGuard();
        t.groupAndFeed();
        t.loadedByTheFamily();
        System.out.println("FusionSideKeyTest: " + checks + " checks passed");
        System.exit(0);
    }
}
