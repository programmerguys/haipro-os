package org.agentos.lab;

import java.io.File;
import java.util.Set;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Self-describing AI-native cross-device capability hub ({@code device/list}, {@code device/describe},
 * {@code device/invoke}). Discovers local peripherals (Ray-Ban Meta glasses via Visor, phone background
 * screen) and remote HaiPro Connect nodes dynamically without fixed device-type enums or keyword tables.
 */
final class DeviceHubActions implements LiveOsFamilies.Family {
    static final Set<String> SUPPORTED = Set.of("device/list", "device/describe", "device/invoke");

    interface Backend {
        JSONObject glassesStatus();
        JSONObject glassesDescribe() throws Exception;
        JSONObject glassesCall(String action, JSONObject payload) throws Exception;
        JSONObject localScreenInfo() throws Exception;
        JSONObject remoteNodes() throws Exception;
        JSONObject remoteDispatchOrCall(String nodeId, String task, JSONObject input) throws Exception;
    }

    static volatile Backend backend = new DefaultBackend();

    DeviceHubActions(File haiproDirectory) {}

    @Override
    public JSONObject control(String action, JSONObject spec, String callerConversationId) throws Exception {
        JSONObject input = spec == null ? new JSONObject() : spec;
        switch (action) {
            case "device/list": {
                WorkItemStore.only(input, Set.of());
                return list();
            }
            case "device/describe": {
                WorkItemStore.only(input, Set.of("target"));
                String target = input.optString("target").trim();
                if (target.isEmpty()) throw new IllegalArgumentException("DEVICE_TARGET_REQUIRED");
                return describe(target);
            }
            case "device/invoke": {
                WorkItemStore.only(input, Set.of("target", "capability", "payload"));
                String target = input.optString("target").trim();
                String capability = input.optString("capability").trim();
                if (target.isEmpty()) throw new IllegalArgumentException("DEVICE_TARGET_REQUIRED");
                if (capability.isEmpty()) throw new IllegalArgumentException("DEVICE_CAPABILITY_REQUIRED");
                JSONObject payload = input.optJSONObject("payload");
                if (payload == null) payload = new JSONObject();
                return invoke(target, capability, payload);
            }
            default:
                throw new IllegalArgumentException("DEVICE_ACTION_UNKNOWN:" + action);
        }
    }

    private JSONObject list() throws Exception {
        Backend b = backend;
        JSONArray devices = new JSONArray();

        JSONObject glasses = b.glassesStatus();
        devices.put(new JSONObject()
                .put("target", "local:glasses")
                .put("kind", "wearable")
                .put("platform", "ray-ban-meta")
                .put("online", glasses.optBoolean("connected"))
                .put("status", glasses));

        try {
            JSONObject screen = b.localScreenInfo();
            devices.put(new JSONObject()
                    .put("target", "local:phone_bg")
                    .put("kind", "screen")
                    .put("platform", "android")
                    .put("online", true)
                    .put("status", screen));
        } catch (Exception unavailable) {
            devices.put(new JSONObject()
                    .put("target", "local:phone_bg")
                    .put("kind", "screen")
                    .put("platform", "android")
                    .put("online", false)
                    .put("error", unavailable.getMessage() == null ? "UNAVAILABLE" : unavailable.getMessage()));
        }

        try {
            JSONObject remote = b.remoteNodes();
            JSONArray nodes = remote.optJSONArray("nodes");
            if (nodes != null) {
                for (int i = 0; i < nodes.length(); i++) {
                    JSONObject node = nodes.optJSONObject(i);
                    if (node == null) continue;
                    String id = node.optString("id");
                    if (id.isEmpty()) continue;
                    JSONObject poll = node.optJSONObject("poll");
                    boolean online = poll != null && poll.optBoolean("ok");
                    devices.put(new JSONObject()
                            .put("target", "remote:" + id)
                            .put("kind", "node")
                            .put("label", node.optString("label", id))
                            .put("transport", node.optString("transport", "direct"))
                            .put("online", online)
                            .put("tasks", node.optJSONArray("tasks") == null ? new JSONArray() : node.optJSONArray("tasks"))
                            .put("labels", node.optJSONArray("labels") == null ? new JSONArray() : node.optJSONArray("labels"))
                            .put("poll", poll == null ? JSONObject.NULL : poll));
                }
            }
        } catch (Exception unavailable) {
            // Remote node discovery must never hide local devices.
        }
        return new JSONObject().put("schema", "haipro.devices/1").put("devices", devices);
    }

    private JSONObject describe(String target) throws Exception {
        Backend b = backend;
        if ("local:glasses".equals(target)) {
            return b.glassesDescribe();
        }
        if ("local:phone_bg".equals(target)) {
            JSONObject info = b.localScreenInfo();
            return new JSONObject()
                    .put("id", target)
                    .put("kind", "screen")
                    .put("platform", "android")
                    .put("status", info)
                    .put("capabilities", screenCaps(info.optJSONArray("capabilities")));
        }
        if (target.startsWith("remote:")) {
            String nodeId = target.substring("remote:".length());
            JSONArray nodes = b.remoteNodes().optJSONArray("nodes");
            if (nodes != null) {
                for (int i = 0; i < nodes.length(); i++) {
                    JSONObject node = nodes.optJSONObject(i);
                    if (node != null && nodeId.equals(node.optString("id"))) {
                        JSONArray caps = new JSONArray();
                        JSONArray tasks = node.optJSONArray("tasks");
                        if (tasks != null) {
                            for (int j = 0; j < tasks.length(); j++) {
                                String t = tasks.optString(j);
                                if (!t.isEmpty()) {
                                    caps.put(new JSONObject()
                                            .put("name", t)
                                            .put("description", "Remote node task `" + t + "` on " + node.optString("label", nodeId)));
                                }
                            }
                        }
                        return new JSONObject()
                                .put("id", target)
                                .put("kind", "node")
                                .put("label", node.optString("label", nodeId))
                                .put("capabilities", caps);
                    }
                }
            }
            throw new IllegalArgumentException("DEVICE_NOT_FOUND:" + target);
        }
        throw new IllegalArgumentException("DEVICE_TARGET_INVALID:" + target);
    }

    private JSONObject invoke(String target, String capability, JSONObject payload) throws Exception {
        Backend b = backend;
        if ("local:glasses".equals(target)) {
            String norm = capability.replace('.', '/');
            String action = norm.startsWith("glasses/") ? norm : "glasses/" + norm;
            return b.glassesCall(action, payload);
        }
        if (target.startsWith("remote:")) {
            String nodeId = target.substring("remote:".length());
            return b.remoteDispatchOrCall(nodeId, capability, payload);
        }
        if ("local:phone_bg".equals(target)) {
            String norm = capability.replace('.', '/');
            String op = norm.startsWith("screen/") ? norm : "screen/" + norm;
            JSONObject withTarget = new JSONObject(payload.toString()).put("target", "local:bg");
            HaiproControl ctrl = HaiproControl.shared();
            if (ctrl.screens == null) throw new IllegalStateException("SCREEN_UNAVAILABLE");
            return ctrl.screens.control(op, withTarget);
        }
        throw new IllegalArgumentException("DEVICE_TARGET_INVALID:" + target);
    }

    private static JSONArray screenCaps(JSONArray raw) throws Exception {
        JSONArray out = new JSONArray();
        if (raw == null) return out;
        for (int i = 0; i < raw.length(); i++) {
            String op = raw.optString(i);
            if (!op.isEmpty()) {
                out.put(new JSONObject()
                        .put("name", "screen/" + op)
                        .put("description", "Operate phone background screen: " + op));
            }
        }
        return out;
    }

    private static final class DefaultBackend implements Backend {
        private final GlassesActions glasses = new GlassesActions(null);

        @Override public JSONObject glassesStatus() { return GlassesActions.statusQuietly(); }

        @Override public JSONObject glassesDescribe() throws Exception {
            return glasses.control("glasses/describe", new JSONObject(), null);
        }

        @Override public JSONObject glassesCall(String action, JSONObject payload) throws Exception {
            return glasses.control(action, payload, null);
        }

        @Override public JSONObject localScreenInfo() throws Exception {
            HaiproControl ctrl = HaiproControl.shared();
            if (ctrl.screens == null || ctrl.screens.local == null) throw new IllegalStateException("SCREEN_LOCAL_UNAVAILABLE");
            return ctrl.screens.local.info();
        }

        @Override public JSONObject remoteNodes() throws Exception {
            return HaiproControl.shared().remote.nodes(new JSONObject());
        }

        @Override public JSONObject remoteDispatchOrCall(String nodeId, String task, JSONObject input) throws Exception {
            HaiproControl ctrl = HaiproControl.shared();
            boolean sync = task.startsWith("screen.") || task.startsWith("sessions.")
                    || task.startsWith("delegate.") || "capabilities.list".equals(task)
                    || "files.read".equals(task);
            if (sync) return ctrl.remote.call(nodeId, task, input);
            return ctrl.remote.dispatch(new JSONObject()
                    .put("nodeId", nodeId)
                    .put("task", task)
                    .put("input", input));
        }
    }
}
