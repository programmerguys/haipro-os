package org.agentos.lab;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The versioned general instruction bus: {@code invoke(capability, payload)} on the `haipro` native op.
 *
 * <pre>{"action":"invoke","v":1,"capability":"ambient.recent","payload":{"limit":5}}
 *  -> {"schema":"haipro.invoke/1","ok":true,"capability":"ambient.recent","resolved":"ambient.recent","bundleRevision":3,"result":{...}}</pre>
 *
 * <p>One request reads one {@link RuleBundleRegistry.Snapshot} and uses only that snapshot (routes, deny policy,
 * payload limit), so a bundle reload in the middle of a call can never mix two rule sets. A capability resolves in
 * this order: a route bundle may alias it to another capability (exactly one hop; chains are refused at load time);
 * a policy bundle may deny it (by the asked or the resolved name); then a native capability registered here
 * ({@code bundles.status}, {@code invoke.capabilities}, ...) or, for compatibility, the existing RPC action with dots
 * for slashes ({@code ambient.recent} -> {@code ambient/recent}), with exactly the validation and errors that
 * action already has. {@code invoke} itself is never reachable through {@code invoke}.
 */
final class InvokeBus {
    static final String SCHEMA = "haipro.invoke/1";
    static final int VERSION = 1;

    interface Handler { JSONObject call(JSONObject payload) throws Exception; }
    interface Legacy { JSONObject call(String action, JSONObject spec) throws Exception; }

    private final Supplier<RuleBundleRegistry> bundles;
    private final Set<String> legacyActions;
    private final Map<String, Handler> natives = new TreeMap<>();

    /** {@code bundles} may supply null (no registry yet): the empty rule set applies. */
    InvokeBus(Supplier<RuleBundleRegistry> bundles, Set<String> legacyActions) {
        this.bundles = bundles;
        this.legacyActions = legacyActions;
        register("invoke.capabilities", payload -> new JSONObject().put("capabilities", new JSONArray(capabilities())));
        register("bundles.status", payload -> {
            RuleBundleRegistry registry = bundles.get();
            return registry == null ? new JSONObject().put("revision", 0) : registry.status();
        });
        register("bundles.prompt", payload -> {
            RuleBundleRegistry.Snapshot s = snapshot();
            String id = payload.optString("id");
            String text = s.prompts.get(id);
            if (text == null) throw new IllegalArgumentException("BUNDLE_PROMPT_NOT_FOUND");
            return new JSONObject().put("id", id).put("text", text).put("bundleRevision", s.revision);
        });
        register("bundles.triggers", payload -> {
            RuleBundleRegistry.Snapshot s = snapshot();
            String source = payload.optString("source", "");
            JSONArray out = new JSONArray();
            // Copies: the snapshot's objects are shared by every reader and must never be handed out mutable.
            for (JSONObject t : s.triggers) if (source.isEmpty() || source.equals(t.optString("source"))) out.put(new JSONObject(t.toString()));
            return new JSONObject().put("triggers", out).put("bundleRevision", s.revision);
        });
    }

    void register(String capability, Handler handler) {
        if (!RuleBundleRegistry.CAPABILITY.matcher(capability).matches()) throw new IllegalArgumentException("INVOKE_CAPABILITY_INVALID");
        natives.put(capability, handler);
    }

    private RuleBundleRegistry.Snapshot snapshot() {
        RuleBundleRegistry registry = bundles.get();
        return registry == null ? RuleBundleRegistry.Snapshot.empty() : registry.current();
    }

    static String capabilityOf(String action) { return action.replace('/', '.'); }

    /** Every capability: native ones and the existing actions under their dotted names. */
    Set<String> capabilities() {
        Set<String> all = new TreeSet<>(natives.keySet());
        for (String action : legacyActions) {
            String c = capabilityOf(action);
            if (!"invoke".equals(action) && RuleBundleRegistry.CAPABILITY.matcher(c).matches()) all.add(c);
        }
        return all;
    }

    /** The `invoke` action: {v, capability, payload?}; {@code legacy} runs an existing action for this caller. */
    JSONObject invoke(JSONObject spec, Legacy legacy) throws Exception {
        WorkItemStore.only(spec, Set.of("v", "capability", "payload"));
        Object v = spec.opt("v");
        if (v != null && !(v instanceof Integer && (Integer) v == VERSION)) throw new IllegalArgumentException("INVOKE_VERSION_UNSUPPORTED");
        Object raw = spec.opt("capability");
        if (!(raw instanceof String) || !RuleBundleRegistry.CAPABILITY.matcher((String) raw).matches()) throw new IllegalArgumentException("INVOKE_CAPABILITY_INVALID");
        String capability = (String) raw;
        Object p = spec.opt("payload");
        if (p != null && !(p instanceof JSONObject)) throw new IllegalArgumentException("INVOKE_PAYLOAD_INVALID");
        // A private copy: a handler or legacy action that mutates its payload must not change the caller's
        // request object (which may be reused or still be read), nor what the size check below measured.
        JSONObject payload = p == null ? new JSONObject() : new JSONObject(p.toString());
        RuleBundleRegistry.Snapshot rules = snapshot(); // one snapshot for the whole call
        if (payload.toString().getBytes(StandardCharsets.UTF_8).length > rules.maxPayloadBytes) throw new IllegalArgumentException("INVOKE_PAYLOAD_TOO_LARGE");
        String resolved = rules.resolve(capability);
        if (rules.denied(capability) || rules.denied(resolved)) throw new SecurityException("INVOKE_DENIED:" + capability);
        JSONObject result;
        Handler handler = natives.get(resolved);
        if (handler != null) {
            result = handler.call(payload);
        } else {
            String action = resolved.replace('.', '/');
            if (!legacyActions.contains(action) || "invoke".equals(action)) throw new IllegalArgumentException("INVOKE_CAPABILITY_UNKNOWN:" + resolved);
            result = legacy.call(action, payload);
        }
        return new JSONObject().put("schema", SCHEMA).put("ok", true).put("capability", capability).put("resolved", resolved)
                .put("bundleRevision", rules.revision).put("result", result);
    }
}
