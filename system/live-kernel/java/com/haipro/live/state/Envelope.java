// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.state;

/**
 * The value envelope StateCells puts around every payload it writes (spec §3.2):
 *
 * <pre>
 *   0xC1 · u16 schema major version · u32 writer epoch · u48 written-at ms · payload (UTF-8 JSON or raw bytes)
 * </pre>
 *
 * All integers little-endian, like the HCS1 log around it. {@code 0xC1} can never start a UTF-8 string, so a
 * value without it is an older writer's bare value and reads as version 0, epoch 0, written at 0. A value that
 * starts with {@code 0xC1} but is shorter than the header is torn: {@link #decode} answers null.
 */
public final class Envelope {
    public static final int MAGIC = 0xC1;
    public static final int HEADER_BYTES = 13;
    public static final int MAX_VERSION = 0xFFFF;
    public static final long MAX_WRITTEN_AT = (1L << 48) - 1;
    /** The largest payload that still fits one HCS1 value (both implementations refuse more than 16 KB). */
    public static final int MAX_PAYLOAD_BYTES = StateLog.MAX_VALUE_BYTES - HEADER_BYTES;

    public final int version;
    /** The writer generation, as an unsigned 32-bit number. */
    public final long epoch;
    public final long writtenAtMs;
    public final byte[] payload;
    /** True for a bare value (no envelope): version 0. */
    public final boolean legacy;

    private Envelope(int version, long epoch, long writtenAtMs, byte[] payload, boolean legacy) {
        this.version = version;
        this.epoch = epoch;
        this.writtenAtMs = writtenAtMs;
        this.payload = payload;
        this.legacy = legacy;
    }

    public static byte[] encode(int version, int epoch, long writtenAtMs, byte[] payload) {
        if (version < 0 || version > MAX_VERSION) throw new StateException(StateException.BAD_VERSION);
        if (payload.length > MAX_PAYLOAD_BYTES) throw new StateException(StateException.VALUE_TOO_LARGE);
        long at = Math.max(0L, Math.min(MAX_WRITTEN_AT, writtenAtMs));
        byte[] out = new byte[HEADER_BYTES + payload.length];
        out[0] = (byte) MAGIC;
        out[1] = (byte) version;
        out[2] = (byte) (version >>> 8);
        for (int i = 0; i < 4; i++) out[3 + i] = (byte) (epoch >>> (8 * i));
        for (int i = 0; i < 6; i++) out[7 + i] = (byte) (at >>> (8 * i));
        System.arraycopy(payload, 0, out, HEADER_BYTES, payload.length);
        return out;
    }

    /** Null only for a torn envelope (0xC1 and fewer than 13 bytes). */
    public static Envelope decode(byte[] value) {
        if (value.length == 0 || (value[0] & 0xFF) != MAGIC) return new Envelope(0, 0, 0, value.clone(), true);
        if (value.length < HEADER_BYTES) return null;
        int version = (value[1] & 0xFF) | ((value[2] & 0xFF) << 8);
        long epoch = 0;
        for (int i = 0; i < 4; i++) epoch |= (long) (value[3 + i] & 0xFF) << (8 * i);
        long at = 0;
        for (int i = 0; i < 6; i++) at |= (long) (value[7 + i] & 0xFF) << (8 * i);
        byte[] payload = new byte[value.length - HEADER_BYTES];
        System.arraycopy(value, HEADER_BYTES, payload, 0, payload.length);
        return new Envelope(version, epoch, at, payload, false);
    }
}
