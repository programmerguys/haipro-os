// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.state;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.ToLongFunction;

/**
 * The externalized state store of one code unit (spec §3.2–§3.3): small named cells that a new generation of the
 * unit's code reads back exactly as the previous generation left them, across a hot cut, a rollback, an APK swap
 * or a {@code kill -9}. Values live in a {@link StateLog} (HCS1) wrapped in an {@link Envelope}.
 *
 * <p>The evolution rules, enforced here so no caller can forget them:
 * <ol>
 *   <li><b>Trial writes go one version down.</b> While {@link TrialProbe#inTrial} (this generation's code has not
 *       committed yet), a typed {@link Cell#set} of a version-N cell is written as version N-1 through the codec's
 *       downgrade, and {@link #putRaw} writes the caller's previous-version payload, so whatever the user did in
 *       the trial window is still readable after the watchdog rolls back.</li>
 *   <li><b>Never touch what you cannot read.</b> A value whose major version is above the reader's is treated as
 *       absent and parked under {@code quarantine/<key>@<version>}; nothing is deleted. A later read by code that
 *       knows that version claims it back (last write wins against whatever was written meanwhile). At most
 *       {@link #QUARANTINE_MAX} values are parked; past that a newer value stays where it is and a write over it
 *       is refused ({@code STATE_QUARANTINE_FULL}) rather than destroying it.</li>
 *   <li><b>Migrations are lazy and pure.</b> A typed read upgrades an old payload in memory and never writes the
 *       result back, so a rolled-back generation still finds its own format.</li>
 *   <li><b>Lifetimes use the wall clock, defensively.</b> A value older than its TTL reads as absent; so does one
 *       written more than a TTL "in the future" (the clock was set back), because its age is unknowable.
 *       {@link #sweep} deletes only values whose age is positive and past the TTL; values without a TTL and
 *       parked values are never swept.</li>
 * </ol>
 *
 * Thread-safe: every operation holds this object's lock. Cell keys are at most {@link #MAX_CELL_KEY_BYTES} bytes
 * so the quarantine key still fits HCS1's 256.
 */
public final class StateCells {
    public static final String QUARANTINE_PREFIX = "quarantine/";
    public static final int QUARANTINE_MAX = 64;
    public static final int MAX_CELL_KEY_BYTES = 200;

    /** Read outcomes, also the {@code reason} JS sees. */
    public static final String OK = "OK";
    public static final String ABSENT = "ABSENT";
    public static final String UNKNOWN_VERSION = "UNKNOWN_VERSION";
    public static final String TORN = "TORN";
    public static final String TOO_OLD = "TOO_OLD";
    public static final String EXPIRED = "EXPIRED";
    public static final String CORRUPT = "CORRUPT";

    /** Whether this generation of the unit's code is still in its trial (not committed by its watchdog). */
    public interface TrialProbe {
        boolean inTrial();
    }

    public interface Cell<T> {
        /** The value, or null when absent, expired, too old, of an unknown version or undecodable. */
        T get();

        /** Writes {@code value}; null clears. Throws {@link StateException} with a code. */
        void set(T value);

        void clear();

        /** What a {@link #get} right now would see, without decoding the payload. */
        Meta meta();
    }

    public static final class Meta {
        public final String reason;
        public final int version;
        public final long epoch;
        public final long writtenAtMs;

        Meta(String reason, int version, long epoch, long writtenAtMs) {
            this.reason = reason;
            this.version = version;
            this.epoch = epoch;
            this.writtenAtMs = writtenAtMs;
        }

        public boolean present() {
            return OK.equals(reason);
        }
    }

    /** An enveloped value as stored, for bridges whose codecs live elsewhere (TakuAgent's JS). */
    public static final class Raw {
        public final boolean found;
        public final String reason;
        public final int version;
        public final long epoch;
        public final long writtenAtMs;
        public final byte[] payload;
        /** The newest parked version of this key the reader cannot read, or -1. */
        public final int parkedVersion;

        Raw(boolean found, String reason, int version, long epoch, long writtenAtMs, byte[] payload, int parkedVersion) {
            this.found = found;
            this.reason = reason;
            this.version = version;
            this.epoch = epoch;
            this.writtenAtMs = writtenAtMs;
            this.payload = payload;
            this.parkedVersion = parkedVersion;
        }
    }

    /** One stored value as {@link #dump} lists it. {@code envelope} is null for a torn value. */
    public static final class Entry {
        public final String key;
        public final Envelope envelope;

        Entry(String key, Envelope envelope) {
            this.key = key;
            this.envelope = envelope;
        }
    }

    private final StateLog log;
    private final String unit;
    private final IntSupplier epoch;
    private final LongSupplier clockMs;
    private final TrialProbe trial;
    /** key → parked versions, mirrored from the {@code quarantine/} keys of the log. */
    private final TreeMap<String, TreeSet<Integer>> parked = new TreeMap<>();

    public StateCells(StateLog log, String unit, int epoch, LongSupplier clockMs, TrialProbe trial) {
        this(log, unit, () -> epoch, clockMs, trial);
    }

    /** As above with an epoch that can move during the process (a hot cut starts a new generation). */
    public StateCells(StateLog log, String unit, IntSupplier epoch, LongSupplier clockMs, TrialProbe trial) {
        if (log == null || unit == null || epoch == null || clockMs == null || trial == null) throw new IllegalArgumentException();
        this.log = log;
        this.unit = unit;
        this.epoch = epoch;
        this.clockMs = clockMs;
        this.trial = trial;
        for (String key : log.keys(QUARANTINE_PREFIX)) {
            int at = key.lastIndexOf('@');
            if (at <= QUARANTINE_PREFIX.length()) continue;
            try {
                int version = Integer.parseInt(key.substring(at + 1));
                parked.computeIfAbsent(key.substring(QUARANTINE_PREFIX.length(), at), k -> new TreeSet<>()).add(version);
            } catch (NumberFormatException ignored) {
                // Not ours; left alone.
            }
        }
    }

    public String unit() {
        return unit;
    }

    public StateLog log() {
        return log;
    }

    public <T> Cell<T> cell(String key, CellSpec<T> spec) {
        checkCellKey(key);
        if (spec == null) throw new IllegalArgumentException("spec");
        return new TypedCell<>(key, spec);
    }

    // ------------------------------------------------------------------------------------------------ raw API

    /** Reads {@code key} as a reader of major versions up to {@code maxVersion}. */
    public synchronized Raw getRaw(String key, int maxVersion) {
        checkCellKey(key);
        checkVersion(maxVersion);
        park(key, maxVersion); // false = quarantine full: the newer value stays live and is refused below
        claim(key, maxVersion, true);
        int newerParked = newestParkedAbove(key, maxVersion);
        byte[] value = log.get(key);
        if (value == null) {
            return new Raw(false, newerParked >= 0 ? UNKNOWN_VERSION : ABSENT, -1, 0, 0, null, newerParked);
        }
        Envelope e = Envelope.decode(value);
        if (e == null) return new Raw(false, TORN, -1, 0, 0, null, newerParked);
        if (e.version > maxVersion) {
            // The quarantine is full: the newer value stays in place and reads as absent.
            return new Raw(false, UNKNOWN_VERSION, -1, 0, 0, null, e.version);
        }
        return new Raw(true, OK, e.version, e.epoch, e.writtenAtMs, e.payload, newerParked);
    }

    /**
     * Writes {@code payload} as {@code version}, or, while in trial, {@code prevPayload} as {@code prevVersion}
     * when the caller supplied one ({@code prevVersion < version}). Returns the version written.
     */
    public synchronized int putRaw(String key, int version, byte[] payload, int prevVersion, byte[] prevPayload) {
        checkCellKey(key);
        checkVersion(version);
        if (payload == null) throw new IllegalArgumentException("payload");
        boolean down = prevPayload != null && prevVersion >= 0 && prevVersion < version && trial.inTrial();
        int writeVersion = down ? prevVersion : version;
        byte[] body = down ? prevPayload : payload;
        byte[] value = Envelope.encode(writeVersion, epoch.getAsInt(), clockMs.getAsLong(), body);
        if (!park(key, version)) throw new StateException(StateException.QUARANTINE_FULL);
        // Anything parked that this writer could read is older than this write: superseded.
        claim(key, version, false);
        log.put(key, value);
        return writeVersion;
    }

    /** Clears {@code key} for a reader of up to {@code maxVersion}; a newer value is parked, not deleted. */
    public synchronized void removeRaw(String key, int maxVersion) {
        checkCellKey(key);
        checkVersion(maxVersion);
        if (!park(key, maxVersion)) throw new StateException(StateException.QUARANTINE_FULL);
        claim(key, maxVersion, false);
        log.remove(key);
    }

    /** Live cell keys starting with {@code prefix}; parked values only when the prefix asks for them. */
    public synchronized List<String> keys(String prefix) {
        List<String> out = new ArrayList<>();
        boolean wantParked = prefix.startsWith(QUARANTINE_PREFIX);
        for (String key : log.keys(prefix)) {
            if (!wantParked && key.startsWith(QUARANTINE_PREFIX)) continue;
            out.add(key);
        }
        return out;
    }

    /** Every stored value, parked ones included, without TTL or version filtering. */
    public synchronized List<Entry> dump() {
        List<Entry> out = new ArrayList<>();
        for (String key : log.keys("")) {
            byte[] value = log.get(key);
            if (value != null) out.add(new Entry(key, Envelope.decode(value)));
        }
        return out;
    }

    public synchronized int parkedCount() {
        int n = 0;
        for (TreeSet<Integer> versions : parked.values()) n += versions.size();
        return n;
    }

    /** Deletes live values whose age is positive and past {@code ttlForKey(key)} (0 = keep). Returns how many. */
    public synchronized int sweep(ToLongFunction<String> ttlForKey) {
        long now = clockMs.getAsLong();
        int removed = 0;
        for (String key : log.keys("")) {
            if (key.startsWith(QUARANTINE_PREFIX)) continue;
            long ttl = ttlForKey.applyAsLong(key);
            if (ttl <= 0) continue;
            byte[] value = log.get(key);
            Envelope e = value == null ? null : Envelope.decode(value);
            if (e == null || e.legacy) continue;
            if (now - e.writtenAtMs > ttl) {
                log.remove(key);
                removed += 1;
            }
        }
        return removed;
    }

    /** True when {@code writtenAtMs} is past {@code ttlMs} either way from now (0 = never expires). */
    public boolean expired(long writtenAtMs, long ttlMs) {
        if (ttlMs <= 0) return false;
        long age = clockMs.getAsLong() - writtenAtMs;
        return age > ttlMs || -age > ttlMs;
    }

    public boolean inTrial() {
        return trial.inTrial();
    }

    // ------------------------------------------------------------------------------------------------ quarantine

    /**
     * Moves the live value of {@code key} to {@code quarantine/<key>@<v>} when its version is above
     * {@code maxVersion}. False only when it must move and the quarantine is full (the value stays in place).
     */
    private boolean park(String key, int maxVersion) {
        byte[] value = log.get(key);
        if (value == null) return true;
        Envelope e = Envelope.decode(value);
        if (e == null || e.version <= maxVersion) return true;
        TreeSet<Integer> versions = parked.get(key);
        boolean exists = versions != null && versions.contains(e.version);
        String qkey = QUARANTINE_PREFIX + key + "@" + e.version;
        if (exists) {
            // Two values of the same key and version: keep the later write.
            byte[] old = log.get(qkey);
            Envelope previous = old == null ? null : Envelope.decode(old);
            if (previous == null || previous.writtenAtMs <= e.writtenAtMs) log.put(qkey, value);
        } else {
            if (parkedCount() >= QUARANTINE_MAX) return false;
            log.put(qkey, value);
            parked.computeIfAbsent(key, k -> new TreeSet<>()).add(e.version);
        }
        log.remove(key);
        return true;
    }

    /**
     * Resolves parked values of {@code key} that a reader of {@code maxVersion} understands. With {@code restore},
     * the latest-written of them comes back as the live value unless the live value is newer; either way they leave
     * the quarantine (last write wins, as if the rollback had never happened).
     */
    private void claim(String key, int maxVersion, boolean restore) {
        TreeSet<Integer> versions = parked.get(key);
        if (versions == null) return;
        List<Integer> claimable = new ArrayList<>(versions.headSet(maxVersion, true));
        if (claimable.isEmpty()) return;
        byte[] best = null;
        long bestAt = Long.MIN_VALUE;
        for (int v : claimable) {
            byte[] value = log.get(QUARANTINE_PREFIX + key + "@" + v);
            Envelope e = value == null ? null : Envelope.decode(value);
            if (e != null && e.writtenAtMs >= bestAt) {
                best = value;
                bestAt = e.writtenAtMs;
            }
        }
        if (restore && best != null) {
            byte[] live = log.get(key);
            Envelope current = live == null ? null : Envelope.decode(live);
            if (current == null || current.writtenAtMs < bestAt) log.put(key, best);
        }
        for (int v : claimable) {
            log.remove(QUARANTINE_PREFIX + key + "@" + v);
            versions.remove(v);
        }
        if (versions.isEmpty()) parked.remove(key);
    }

    private int newestParkedAbove(String key, int maxVersion) {
        TreeSet<Integer> versions = parked.get(key);
        if (versions == null) return -1;
        Integer v = versions.higher(maxVersion);
        return v == null ? -1 : versions.last();
    }

    // ------------------------------------------------------------------------------------------------ helpers

    static void checkCellKey(String key) {
        byte[] bytes = StateLog.checkKey(key);
        if (bytes.length > MAX_CELL_KEY_BYTES || key.startsWith(QUARANTINE_PREFIX)) throw new StateException(StateException.KEY_INVALID);
    }

    private static void checkVersion(int version) {
        if (version < 0 || version > Envelope.MAX_VERSION) throw new StateException(StateException.BAD_VERSION);
    }

    private final class TypedCell<T> implements Cell<T> {
        private final String key;
        private final CellSpec<T> spec;

        TypedCell(String key, CellSpec<T> spec) {
            this.key = key;
            this.spec = spec;
        }

        @Override
        public T get() {
            Raw raw = read();
            if (raw == null) return null;
            try {
                return spec.codec.decode(spec.codec.upgrade(raw.payload, raw.version, spec.version));
            } catch (Exception e) {
                return null;
            }
        }

        @Override
        public void set(T value) {
            if (value == null) {
                clear();
                return;
            }
            byte[] payload;
            byte[] previous = null;
            try {
                payload = spec.codec.encode(value);
                if (payload == null) throw new StateException(StateException.ENCODE_FAILED);
                if (spec.version >= 1 && spec.codec.canDowngrade(spec.version) && trial.inTrial()) {
                    previous = spec.codec.downgrade(payload, spec.version);
                }
            } catch (StateException e) {
                throw e;
            } catch (Exception e) {
                throw new StateException(StateException.ENCODE_FAILED, e);
            }
            if (payload.length > spec.maxBytes || (previous != null && previous.length > spec.maxBytes)) {
                throw new StateException(StateException.VALUE_TOO_LARGE);
            }
            putRaw(key, spec.version, payload, previous == null ? -1 : spec.version - 1, previous);
        }

        @Override
        public void clear() {
            removeRaw(key, spec.version);
        }

        @Override
        public Meta meta() {
            Raw raw = getRaw(key, spec.version);
            if (!raw.found) return new Meta(raw.reason, -1, 0, 0);
            String reason = raw.version < spec.minRead ? TOO_OLD : expired(raw.writtenAtMs, spec.ttlMs) ? EXPIRED : OK;
            if (OK.equals(reason)) {
                try {
                    spec.codec.decode(spec.codec.upgrade(raw.payload, raw.version, spec.version));
                } catch (Exception e) {
                    reason = CORRUPT;
                }
            }
            return new Meta(reason, raw.version, raw.epoch, raw.writtenAtMs);
        }

        private Raw read() {
            Raw raw = getRaw(key, spec.version);
            if (!raw.found || raw.version < spec.minRead || expired(raw.writtenAtMs, spec.ttlMs)) return null;
            return raw;
        }
    }

    /** UTF-8 helper for bridges. */
    public static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /** Unmodifiable view for diagnostics: parked key → versions. */
    public synchronized Map<String, List<Integer>> parked() {
        TreeMap<String, List<Integer>> out = new TreeMap<>();
        for (Map.Entry<String, TreeSet<Integer>> e : parked.entrySet()) out.put(e.getKey(), new ArrayList<>(e.getValue()));
        return Collections.unmodifiableMap(out);
    }
}
