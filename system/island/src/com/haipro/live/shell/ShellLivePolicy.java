// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.shell;

import com.haipro.live.policy.Builtins;
import com.haipro.live.policy.DecisionTable;
import com.haipro.live.policy.ParamsView;
import com.haipro.live.policy.PolicyHost;
import com.haipro.live.policy.PolicyRejected;
import com.haipro.live.policy.PolicySlot;
import com.haipro.live.policy.PolicyTable;
import com.haipro.live.policy.PortSpec;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The policy ports of one shell process (SystemUI, host {@code systemui}; Launcher3, host {@code launcher}), spec
 * §1.5 and §5.10. Pure Java: the Android side builds a {@link PolicyHost} over its {@code live_policy/} directory
 * ({@link ShellPolicyDirectory}) and hands it to {@link #attach}; host tests never attach and read built-ins.
 *
 * <p>Callers keep a {@link Port} in a static field and ask it on every decision. Before {@link #attach} (early
 * start-up, host tests, or a process whose directory could not be prepared) a port answers from its built-in table
 * ({@link Builtins}), parsed once. After it, the port follows the host's slot: inbox table, {@code .last_good}, built
 * in, swapped atomically when the bus renames a table in. A port object never changes identity, so a static field
 * taken before {@link #attach} keeps working after it.
 *
 * <p>Cost on the caller's thread (often SystemUI's main thread): one volatile read of the binding, one of the slot
 * entry inside {@link DecisionTable} / {@link ParamsView}, and one identity compare that calls
 * {@link PolicyHost#noteUse} once per table (that starts the trial clock; it is the only call that takes the host's
 * lock). No I/O, no parsing.
 */
public final class ShellLivePolicy {
    private ShellLivePolicy() {}

    private static final Map<String, Port> PORTS = new ConcurrentHashMap<>();
    private static volatile PolicyHost host;

    /** The port {@code id}; it must be one of {@link Builtins#IDS}. */
    public static Port port(String id) {
        Port p = PORTS.get(id);
        return p != null ? p : PORTS.computeIfAbsent(id, Port::new);
    }

    /**
     * Binds every built-in port whose {@code host} is {@code h.hostId()} to {@code h} (reads its files: call off the
     * main thread). One host per process: a second call is ignored and returns false.
     */
    public static synchronized boolean attach(PolicyHost h) {
        if (host != null || h == null) return false;
        host = h;
        // Register every port first, publish the bindings after: register() reads files under the host's lock, and
        // a published port calls noteUse() (same lock) from the caller's thread, which must not wait on that I/O.
        java.util.List<Port> mine = new java.util.ArrayList<>();
        java.util.List<PolicySlot> slots = new java.util.ArrayList<>();
        for (String id : Builtins.IDS) {
            Port p = port(id);
            if (!p.spec.host.equals(h.hostId())) continue;
            mine.add(p);
            slots.add(h.register(p.spec, Builtins.table(id)));
        }
        for (int i = 0; i < mine.size(); i++) mine.get(i).bind(h, slots.get(i));
        return true;
    }

    /** The attached host, or null. */
    public static PolicyHost host() {
        return host;
    }

    /**
     * Host tests only: forget the host and return every port to its built-in table. Port objects keep their
     * identity (callers hold them in static fields).
     */
    public static synchronized void resetForTest() {
        host = null;
        for (Port p : PORTS.values()) p.unbind();
    }

    /** What a port reads from: a slot and the matching view. Immutable; swapped as a whole. */
    private static final class Binding {
        final PolicySlot slot;
        final DecisionTable decision;
        final ParamsView params;
        final PolicyHost host;

        Binding(PortSpec spec, PolicySlot slot, PolicyHost host) {
            this.slot = slot;
            this.host = host;
            this.decision = "decision".equals(spec.kind) ? new DecisionTable(slot) : null;
            this.params = "params".equals(spec.kind) ? new ParamsView(slot) : null;
        }
    }

    /** One port of this process. Thread-safe; see the class comment for the cost of a call. */
    public static final class Port {
        public final String id;
        final PortSpec spec;
        private volatile Binding binding;
        private volatile PolicyTable noted;

        Port(String id) {
            byte[] port = Builtins.port(id);
            byte[] table = Builtins.table(id);
            if (port == null || table == null) throw new IllegalArgumentException("no built-in policy port " + id);
            try {
                this.spec = PortSpec.parse(port);
                this.binding = new Binding(spec, PolicySlot.fixed(spec, table), null);
            } catch (PolicyRejected r) {
                throw new IllegalArgumentException("built-in policy " + id + " is invalid: " + r.getMessage(), r);
            }
            this.id = id;
        }

        void unbind() {
            try {
                binding = new Binding(spec, PolicySlot.fixed(spec, Builtins.table(id)), null);
            } catch (PolicyRejected r) {
                throw new IllegalStateException(r);
            }
            noted = null;
        }

        void bind(PolicyHost h, PolicySlot slot) {
            binding = new Binding(spec, slot, h);
        }

        private Binding use() {
            Binding b = binding;
            if (b.host != null) {
                PolicyTable t = b.slot.current();
                if (t != noted) {
                    noted = t;
                    b.host.noteUse(id);
                }
            }
            return b;
        }

        /** A {@code decision} port's output for {@code inputs} (leave an input out for "none", never put null). */
        public String decide(Map<String, Object> inputs) {
            Binding b = use();
            if (b.decision == null) throw new IllegalStateException(id + " is not a decision port");
            return b.decision.decide(inputs);
        }

        public double number(String key) {
            return params(use()).number(key);
        }

        public boolean bool(String key) {
            return params(use()).bool(key);
        }

        public String text(String key) {
            return params(use()).text(key);
        }

        /** The active table: callers that derive a value from it (a parsed list) cache by its identity. */
        public PolicyTable table() {
            return use().slot.current();
        }

        /** A params view that reads exactly {@code table} (for values derived once per table). */
        public static ParamsView paramsOf(PolicyTable table) {
            return new ParamsView(PolicySlot.fixed(table));
        }

        /** The slot this port reads now (a fixed built-in slot before {@link ShellLivePolicy#attach}). */
        public PolicySlot slot() {
            return binding.slot;
        }

        /** Where the active table came from: {@code inbox}, {@code last_good} or {@code builtin}. */
        public String source() {
            return binding.slot.source();
        }

        private ParamsView params(Binding b) {
            if (b.params == null) throw new IllegalStateException(id + " is not a params port");
            return b.params;
        }
    }
}
