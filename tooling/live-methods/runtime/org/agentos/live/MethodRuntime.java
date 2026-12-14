// SPDX-License-Identifier: Apache-2.0
package org.agentos.live;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Invocation scope for generated, side-effect-free numeric code. There is no global setter
 * and no public transport. The owning service selects a trusted immutable snapshot at entry.
 * Calls outside that scope execute the original compiled method.
 */
public final class MethodRuntime {
    private MethodRuntime() {}
    private static final ThreadLocal<Scope> IN_FLIGHT = new ThreadLocal<>();

    public static final class Fault extends RuntimeException {
        private static final long serialVersionUID = 1L;
        public final String target;
        public final String revision;
        private Fault(Body body, RuntimeException cause) {
            super("INVALID_NUMERIC_RESULT", cause);
            target = body.target;
            revision = body.revision;
        }
    }

    public static final class Body {
        public final String target;
        public final String revision;
        private final NumericProgram compiled;

        public Body(String target, String revision, String expression, String[] symbols) {
            if (target == null || target.isEmpty() || revision == null || revision.isEmpty()) {
                throw new IllegalArgumentException("MISSING_IDENTITY");
            }
            this.target = target;
            this.revision = revision;
            compiled = NumericProgram.compile(expression, symbols);
        }
        private double run(double[] values) {
            try {
                return compiled.evaluate(values);
            } catch (IllegalArgumentException | ArithmeticException invalid) {
                throw new Fault(this, invalid);
            }
        }
        public double asDouble(double[] values) { return run(values); }
        public float asFloat(double[] values) {
            float value = (float) run(values);
            if (!Float.isFinite(value)) throw new Fault(this, new ArithmeticException("FLOAT_RANGE"));
            return value;
        }
        public int asInt(double[] values) {
            double value = run(values);
            if (value != (int) value) throw new Fault(this, new ArithmeticException("INT_RANGE"));
            return (int) value;
        }
    }

    public static final class Snapshot {
        private final Map<String, Body> programs;
        public Snapshot(Map<String, Body> programs) {
            Map<String, Body> copy = new LinkedHashMap<>(programs);
            for (Map.Entry<String, Body> entry : copy.entrySet()) {
                if (!entry.getValue().target.equals(entry.getKey())) throw new IllegalArgumentException("OWNER_MISMATCH");
            }
            this.programs = Collections.unmodifiableMap(copy);
        }

        public <T> Result<T> read(Reader<T> call) throws Exception {
            Scope outer = IN_FLIGHT.get();
            if (outer != null) {
                if (outer.owner != this) throw new IllegalStateException("MIXED_GENERATIONS");
                return new Result<>(call.read(), outer.used);
            }
            Scope scope = new Scope(this);
            IN_FLIGHT.set(scope);
            try {
                return new Result<>(call.read(), scope.used);
            } finally {
                IN_FLIGHT.remove();
            }
        }
    }

    public interface Reader<T> { T read() throws Exception; }

    public static final class Result<T> {
        public final T value;
        public final Map<String, String> used;
        private Result(T value, Map<String, String> used) {
            this.value = value;
            this.used = Collections.unmodifiableMap(new LinkedHashMap<>(used));
        }
    }

    private static final class Scope {
        final Snapshot owner;
        final Map<String, String> used = new LinkedHashMap<>();
        Scope(Snapshot owner) { this.owner = owner; }
    }

    /** The generator inserts this call only on the approved source set. */
    public static Body lookup(String descriptor) {
        Scope scope = IN_FLIGHT.get();
        if (scope == null) return null;
        Body body = scope.owner.programs.get(descriptor);
        if (body != null) scope.used.put(descriptor, body.revision);
        return body;
    }
}
