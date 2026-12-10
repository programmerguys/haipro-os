// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The side (power) key's press and release edges, read as root from its input device (Fusion contract §2.7.4, FM-2).
 * Android never hands the assistant session the power key's release ("nothing would ever release that hold"), so the
 * broker, which runs as root on the phone, reads it itself and publishes it as the feed's {@code sidekey} section.
 *
 * <ul>
 *   <li><b>Which device.</b> At start, every block of {@code /proc/bus/input/devices} whose {@code B: KEY=} bitmap has
 *       {@code KEY_POWER} (116) and whose handlers name an {@code eventN}; devices named like a power key are tried
 *       first, at most {@link #MAX_DEVICES}. No such device: unavailable ({@code NO_POWER_KEY_DEVICE}).</li>
 *   <li><b>What is read.</b> One daemon thread per device blocks on {@code read()}; it wakes only when that device
 *       reports something and keeps nothing but {@code EV_KEY}/{@code KEY_POWER} press (1) and release (0). Autorepeat
 *       (2), every other key and every other event type are dropped on the spot. The device is never grabbed: the
 *       system still gets every event (screen off, power menu, camera double press are unaffected).</li>
 *   <li><b>Unknown start.</b> The broker may start while the key is held. The state starts as released and a release
 *       seen while released is ignored, so an unknown state always reads as "released" (contract: hold falls back to
 *       text).</li>
 *   <li><b>Failure.</b> A device that fails or ends is dropped; when none is left the watch is unavailable, the
 *       section turns {@code null} and nothing retries on its own (no log flood). {@link #rearm} probes again, at
 *       most once per interval and never twice at once (the {@code fusion/sidekey/arm} action).</li>
 *   <li><b>Malformed input.</b> Bytes are taken in fixed-size {@code input_event} records (24 bytes for a 64-bit
 *       broker, 16 for 32-bit); a record of any content is either an edge or ignored, so no byte sequence can stop a
 *       reader.</li>
 * </ul>
 *
 * <p>Times are wall-clock milliseconds taken when the edge is read (microseconds after the kernel stamped it), the
 * clock Home compares them with. {@code edge} counts accepted edges since this broker started ({@code boot} tells a
 * reader when it restarted).
 */
final class FusionSideKeyWatch {
    static final int EV_KEY = 1, KEY_POWER = 116, MAX_DEVICES = 4;
    static final String DEVICES_FILE = "/proc/bus/input/devices";
    static final String NO_DEVICE = "NO_POWER_KEY_DEVICE", READ_FAILED = "READ_FAILED", NOT_STARTED = "NOT_STARTED";
    private static final Pattern EVENT_HANDLER = Pattern.compile("\\bevent(\\d{1,4})\\b");
    private static final Pattern POWERISH = Pattern.compile("(?i)pwrkey|power|pon\\b|pmic");
    private static final int MAX_DEVICES_FILE = 64 * 1024;

    /** Opens a device node for reading (tests stand in recorded byte streams). */
    interface Opener { InputStream open(String path) throws IOException; }

    /** The text of {@code /proc/bus/input/devices}. */
    interface Source { String read() throws IOException; }

    private final Source source;
    private final Opener opener;
    private final LongSupplier wallClock;
    private final LongSupplier elapsedClock;
    private final int eventSize;
    private volatile Runnable onChange = () -> {};

    private boolean down;
    private long downAt, upAt, edge;
    private boolean available;
    private String reason = NOT_STARTED;
    private List<String> devices = Collections.emptyList();
    private int live;
    /** Bumped by every probe: readers of an older probe stop touching the state. */
    private int generation;
    private long probedAtElapsed = Long.MIN_VALUE / 2;
    /** A {@link #rearm} probe is running: concurrent re-arms back off instead of starting a second one. */
    private boolean probing;

    FusionSideKeyWatch() {
        this(() -> readDevicesFile(DEVICES_FILE), FileInputStream::new, System::currentTimeMillis,
                () -> System.nanoTime() / 1_000_000L, defaultEventSize());
    }

    FusionSideKeyWatch(Source source, Opener opener, LongSupplier wallClock, LongSupplier elapsedClock, int eventSize) {
        if (eventSize != 16 && eventSize != 24) throw new IllegalArgumentException("FUSION_SIDEKEY_EVENT_SIZE");
        this.source = source;
        this.opener = opener;
        this.wallClock = wallClock;
        this.elapsedClock = elapsedClock;
        this.eventSize = eventSize;
    }

    /** {@code struct input_event} of this process: two longs of time, then type, code, value. */
    static int defaultEventSize() {
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        return arch.contains("64") ? 24 : 16;
    }

    /**
     * Called outside the lock after every accepted edge and every availability change (the feed's
     * {@code touch("sidekey")}, so the section turns {@code null} when the last device fails).
     */
    void onChange(Runnable listener) { this.onChange = listener == null ? () -> {} : listener; }

    /** Finds the power key devices and starts one reader per device. Returns whether the watch is available. */
    boolean start() {
        List<String> found;
        String failure = null;
        try {
            found = powerKeyDevices(source.read());
        } catch (IOException | RuntimeException unreadable) {
            found = Collections.emptyList();
            failure = READ_FAILED + ": " + DEVICES_FILE;
        }
        int gen;
        synchronized (this) {
            gen = ++generation;
            probedAtElapsed = elapsedClock.getAsLong();
            down = false;
            devices = Collections.unmodifiableList(new ArrayList<>(found));
            live = found.size();
            available = !found.isEmpty();
            reason = available ? null : failure != null ? failure : NO_DEVICE;
        }
        for (String path : found) {
            Thread reader = new Thread(() -> read(path, gen), "fusion-sidekey-" + path.substring(path.lastIndexOf('/') + 1));
            reader.setDaemon(true);
            reader.start();
        }
        changed();
        return !found.isEmpty();
    }

    /**
     * Probes again when unavailable and the last probe is at least {@code minIntervalMs} old. Returns whether it
     * probed. An available watch is left alone.
     */
    boolean rearm(long minIntervalMs) {
        synchronized (this) {
            long now = elapsedClock.getAsLong();
            if (available || probing || now - probedAtElapsed < minIntervalMs) return false;
            // Claim the probe under the same lock as the check: a second caller sees it and backs off.
            probing = true;
            probedAtElapsed = now;
        }
        try {
            start();
        } finally {
            synchronized (this) { probing = false; }
        }
        return true;
    }

    /** The feed section: {@code {down, downAt, upAt, edge}} while available, else {@code null}. */
    synchronized Object section() {
        if (!available) return JSONObject.NULL;
        JSONObject out = new JSONObject();
        put(out, "down", down);
        put(out, "downAt", downAt);
        put(out, "upAt", upAt);
        put(out, "edge", edge);
        return out;
    }

    /** {@code fusion/sidekey/state}: the section's fields plus availability, devices and reason. */
    synchronized JSONObject state() {
        JSONObject out = new JSONObject();
        put(out, "available", available);
        put(out, "down", available && down);
        put(out, "downAt", downAt);
        put(out, "upAt", upAt);
        put(out, "edge", edge);
        put(out, "devices", new JSONArray(devices));
        put(out, "reason", reason == null ? JSONObject.NULL : reason);
        put(out, "now", wallClock.getAsLong());
        return out;
    }

    synchronized boolean available() { return available; }

    private void read(String path, int gen) {
        String failure;
        try (InputStream in = opener.open(path)) {
            byte[] buffer = new byte[eventSize * 32];
            byte[] record = new byte[eventSize];
            int filled = 0;
            while (true) {
                int n = in.read(buffer);
                if (n < 0) { failure = READ_FAILED + ": " + path + " ended"; break; }
                synchronized (this) { if (gen != generation) return; }
                for (int i = 0; i < n; i++) {
                    record[filled++] = buffer[i];
                    if (filled == eventSize) {
                        filled = 0;
                        event(record, gen);
                    }
                }
            }
        } catch (IOException | RuntimeException error) {
            failure = READ_FAILED + ": " + path + ": " + error.getClass().getSimpleName();
        }
        synchronized (this) {
            if (gen != generation) return;
            if (--live > 0) return;
            available = false;
            down = false;
            reason = failure;
        }
        System.err.println("HaiPro Fusion side key unavailable: " + failure);
        changed();
    }

    /** One {@code input_event} record (little-endian): only KEY_POWER press / release become edges. */
    private void event(byte[] r, int gen) {
        int base = eventSize - 8;
        int type = (r[base] & 0xff) | (r[base + 1] & 0xff) << 8;
        int code = (r[base + 2] & 0xff) | (r[base + 3] & 0xff) << 8;
        int value = (r[base + 4] & 0xff) | (r[base + 5] & 0xff) << 8 | (r[base + 6] & 0xff) << 16 | (r[base + 7] & 0xff) << 24;
        if (type != EV_KEY || code != KEY_POWER || (value != 0 && value != 1)) return;
        synchronized (this) {
            if (gen != generation || !available) return;
            long now = wallClock.getAsLong();
            if (value == 1) {
                // A press while pressed means a release was missed: it is still a fresh press.
                down = true;
                downAt = now;
            } else {
                if (!down) return; // released while (believed) released: unknown start, or a repeat
                down = false;
                upAt = now;
            }
            edge++;
        }
        changed();
    }

    private void changed() {
        try { onChange.run(); }
        catch (RuntimeException listenerFailed) { System.err.println("HaiPro Fusion side key listener failed: " + listenerFailed); }
    }

    /**
     * The {@code /dev/input/eventN} nodes of devices that report KEY_POWER, power-named ones first, at most
     * {@link #MAX_DEVICES}. Blocks without a KEY bitmap or an event handler are skipped.
     */
    static List<String> powerKeyDevices(String text) {
        List<String> preferred = new ArrayList<>(), other = new ArrayList<>();
        if (text == null) return preferred;
        String name = "", handlers = "", keys = "";
        for (String raw : (text + "\n\n").split("\n", -1)) {
            String line = raw.trim();
            if (line.isEmpty()) {
                Matcher m = EVENT_HANDLER.matcher(handlers);
                if (!keys.isEmpty() && m.find() && hasKey(keys, KEY_POWER)) {
                    String path = "/dev/input/event" + Integer.parseInt(m.group(1));
                    List<String> into = POWERISH.matcher(name).find() ? preferred : other;
                    if (!preferred.contains(path) && !other.contains(path)) into.add(path);
                }
                name = ""; handlers = ""; keys = "";
            } else if (line.startsWith("N: Name=")) {
                name = line.substring("N: Name=".length());
            } else if (line.startsWith("H: Handlers=")) {
                handlers = line.substring("H: Handlers=".length());
            } else if (line.startsWith("B: KEY=")) {
                keys = line.substring("B: KEY=".length()).trim();
            }
        }
        preferred.addAll(other);
        return preferred.size() > MAX_DEVICES ? new ArrayList<>(preferred.subList(0, MAX_DEVICES)) : preferred;
    }

    /**
     * Whether a {@code B: KEY=} bitmap has [code]. The kernel prints the bitmap as unpadded hex longs, most significant
     * first ({@code %lx}, leading zero words dropped), so the word width is the kernel's long: 64 bits on every arm64
     * phone (Pixel 9: {@code KEY=10000000000000 0} is KEY_POWER), whatever this process's own width.
     */
    static boolean hasKey(String bitmap, int code) { return hasKey(bitmap, code, 64); }

    /** [hasKey] for a kernel whose long is [wordBits] (32 or 64) wide; a word wider than that is malformed. */
    static boolean hasKey(String bitmap, int code, int wordBits) {
        if (wordBits != 32 && wordBits != 64) return false;
        String[] words = bitmap.trim().split("\\s+");
        if (words.length == 0 || words[0].isEmpty()) return false;
        int index = code / wordBits;
        if (index >= words.length) return false;
        String word = words[words.length - 1 - index];
        for (String w : words) if (w.length() > wordBits / 4) return false;
        try {
            long value = Long.parseUnsignedLong(word, 16);
            for (String w : words) Long.parseUnsignedLong(w, 16);
            return (value >>> (code % wordBits) & 1L) == 1L;
        } catch (NumberFormatException malformed) {
            return false;
        }
    }

    private static String readDevicesFile(String path) throws IOException {
        try (InputStream in = new FileInputStream(path)) {
            byte[] data = in.readNBytes(MAX_DEVICES_FILE);
            return new String(data, StandardCharsets.UTF_8);
        }
    }

    /** JSONObject.put without android.jar's checked JSONException (keys and values here are always valid). */
    private static void put(JSONObject target, String key, Object value) {
        try { target.put(key, value); }
        catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }
}
