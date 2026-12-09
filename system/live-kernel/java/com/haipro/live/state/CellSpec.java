// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.state;

/**
 * One cell type: its name, the schema major version this generation writes, the oldest it can still read, its
 * size bound and lifetime, and its {@link Codec}. The constructor enforces the evolution rules of spec §3.3:
 *
 * <ul>
 *   <li>every step from {@code minRead} up to {@code version} has a migration (rule 4);</li>
 *   <li>a type at version 2 or later can be written one version down (rule 2: trial-time writes stay readable
 *       by the generation a rollback returns to). Version 1 has nothing older to stay compatible with, apart
 *       from a bare pre-envelope value, so its downgrade to 0 is optional.</li>
 * </ul>
 */
public final class CellSpec<T> {
    public final String type;
    public final int version;
    public final int minRead;
    public final int maxBytes;
    public final long ttlMs;
    public final Codec<T> codec;

    public CellSpec(String type, int version, int minRead, int maxBytes, long ttlMs, Codec<T> codec) {
        if (type == null || !type.matches("[a-z_][a-z0-9_]*(\\.[a-z][a-z0-9_]*)*") || type.length() > 64) {
            throw new IllegalArgumentException("type " + type);
        }
        if (version < 0 || version > Envelope.MAX_VERSION || minRead < 0 || minRead > version) {
            throw new IllegalArgumentException(type + ": version " + version + " minRead " + minRead);
        }
        if (maxBytes < 1 || maxBytes > Envelope.MAX_PAYLOAD_BYTES) throw new IllegalArgumentException(type + ": maxBytes " + maxBytes);
        if (ttlMs < 0) throw new IllegalArgumentException(type + ": ttlMs " + ttlMs);
        if (codec == null) throw new IllegalArgumentException(type + ": codec");
        for (int v = minRead; v < version; v++) {
            if (!codec.canMigrate(v)) throw new IllegalArgumentException(type + ": no migration v" + v + "->v" + (v + 1));
        }
        if (version >= 2 && !codec.canDowngrade(version)) {
            throw new IllegalArgumentException(type + ": v" + version + " needs a downgrade to v" + (version - 1) + " for trial-time writes");
        }
        this.type = type;
        this.version = version;
        this.minRead = minRead;
        this.maxBytes = maxBytes;
        this.ttlMs = ttlMs;
        this.codec = codec;
    }
}
