// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.state;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * How one cell type turns into payload bytes and back, plus its schema history (spec §3.3):
 *
 * <ul>
 *   <li>{@link Builder#migrate migrations} {@code vN → vN+1}, pure functions on payload bytes, run lazily on read
 *       (never written back: a rolled-back older generation must still find the format it knows);</li>
 *   <li>{@link Builder#downgrade downgrades} {@code vN → vN-1}, used while the writing generation is still in
 *       its trial (rule 2): what the user typed during those seconds must survive a rollback to the older
 *       generation, so it is written in the previous major version.</li>
 * </ul>
 *
 * Payloads are bytes (normally UTF-8 JSON); the kernel itself never parses them.
 */
public final class Codec<T> {
    public interface Decoder<T> {
        T decode(byte[] payload) throws Exception;
    }

    public interface Encoder<T> {
        byte[] encode(T value) throws Exception;
    }

    /** One schema step on payload bytes. Must be pure: same input, same output, no side effects. */
    public interface Step {
        byte[] apply(byte[] payload) throws Exception;
    }

    private final Decoder<T> decoder;
    private final Encoder<T> encoder;
    private final Map<Integer, Step> up;
    private final Map<Integer, Step> down;

    private Codec(Decoder<T> decoder, Encoder<T> encoder, Map<Integer, Step> up, Map<Integer, Step> down) {
        this.decoder = decoder;
        this.encoder = encoder;
        this.up = Collections.unmodifiableMap(new HashMap<>(up));
        this.down = Collections.unmodifiableMap(new HashMap<>(down));
    }

    public static <T> Builder<T> builder(Decoder<T> decoder, Encoder<T> encoder) {
        return new Builder<>(decoder, encoder);
    }

    /** UTF-8 text, no history. */
    public static Codec<String> utf8() {
        return builder(p -> new String(p, StandardCharsets.UTF_8), (String s) -> s.getBytes(StandardCharsets.UTF_8)).build();
    }

    public T decode(byte[] payload) throws Exception {
        return decoder.decode(payload);
    }

    public byte[] encode(T value) throws Exception {
        return encoder.encode(value);
    }

    public boolean canMigrate(int from) {
        return up.containsKey(from);
    }

    public boolean canDowngrade(int from) {
        return down.containsKey(from);
    }

    /** Runs {@code from → from+1 → … → to}. */
    public byte[] upgrade(byte[] payload, int from, int to) throws Exception {
        byte[] current = payload;
        for (int v = from; v < to; v++) {
            Step step = up.get(v);
            if (step == null) throw new IllegalStateException("no migration v" + v + "->v" + (v + 1));
            current = step.apply(current);
            if (current == null) throw new IllegalStateException("migration v" + v + " returned null");
        }
        return current;
    }

    /** Runs the single step {@code from → from-1}. */
    public byte[] downgrade(byte[] payload, int from) throws Exception {
        Step step = down.get(from);
        if (step == null) throw new IllegalStateException("no downgrade v" + from);
        byte[] out = step.apply(payload);
        if (out == null) throw new IllegalStateException("downgrade v" + from + " returned null");
        return out;
    }

    public static final class Builder<T> {
        private final Decoder<T> decoder;
        private final Encoder<T> encoder;
        private final Map<Integer, Step> up = new HashMap<>();
        private final Map<Integer, Step> down = new HashMap<>();

        private Builder(Decoder<T> decoder, Encoder<T> encoder) {
            if (decoder == null || encoder == null) throw new IllegalArgumentException("decoder and encoder");
            this.decoder = decoder;
            this.encoder = encoder;
        }

        /** Registers the migration {@code from → from+1}. */
        public Builder<T> migrate(int from, Step step) {
            if (from < 0 || step == null || up.put(from, step) != null) throw new IllegalArgumentException("migrate v" + from);
            return this;
        }

        /** Registers the trial-time downgrade {@code from → from-1}. */
        public Builder<T> downgrade(int from, Step step) {
            if (from < 1 || step == null || down.put(from, step) != null) throw new IllegalArgumentException("downgrade v" + from);
            return this;
        }

        public Codec<T> build() {
            return new Codec<>(decoder, encoder, up, down);
        }
    }
}
