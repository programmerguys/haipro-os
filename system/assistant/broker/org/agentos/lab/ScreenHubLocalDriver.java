package org.agentos.lab;

import java.util.Base64;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The Screen Hub's {@code local:bg} driver on the device: this phone's background screen exactly as the existing
 * dedicated-screen code already serves it, nothing new underneath.
 *
 * <ul>
 *   <li>{@code info} and {@code snapshot} read the dedicated-screen ledger ({@link DedicatedScreens#list}).</li>
 *   <li>{@code screenshot} takes the compact model frame ({@link PhoneGestures#capture}, 720x1280 JPEG), the frame
 *       the agent's own {@code observe_background} sees. Looking never changes who controls the screen.</li>
 *   <li>{@code click}, {@code scroll} and {@code press} ({@code back}/{@code escape}) go through
 *       {@link WorkspaceControl} {@code input}: the screen's control lock, the quiescence proof and the
 *       {@code controlOwner == "user"} gate of the workspace page. While the agent holds the screen they are refused
 *       ({@code SCREEN_USER_CONTROL_REQUIRED}); the agent drives its own screen with its native phone tools.</li>
 *   <li>{@code type} and {@code launch} are not offered: the mirror channel has no text input, and apps start
 *       through the agent's {@code request_apps}/{@code open_app} leases.</li>
 * </ul>
 *
 * <p>Coordinates are normalized or, with {@code space:"screen"}, in the 720x1280 frame space; both become the
 * mirror display's own pixels here.
 */
final class ScreenHubLocalDriver implements ScreenHubManager.LocalDriver {
    static final int FRAME_WIDTH = 720, FRAME_HEIGHT = 1280, SWIPE_MS = 300;
    /** One wheel notch moves the content by this share of the screen height. */
    static final double SCROLL_STEP = 0.06;
    static final JSONArray CAPABILITIES = new JSONArray().put("snapshot").put("screenshot").put("click").put("scroll").put("press");

    @Override
    public JSONObject info() throws Exception {
        JSONArray items = DedicatedScreensOnDevice.shared().list(null), screens = new JSONArray();
        boolean user = false;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.getJSONObject(i);
            screens.put(summary(item));
            user |= item.optString("controlOwner").equals("user");
        }
        String status = screens.length() == 0 ? "idle" : user ? "user" : "agent";
        return new JSONObject().put("online", screens.length() > 0).put("status", status).put("width", FRAME_WIDTH).put("height", FRAME_HEIGHT)
                .put("capabilities", CAPABILITIES).put("screens", screens);
    }

    private static JSONObject summary(JSONObject item) throws Exception {
        return new JSONObject().put("threadId", item.optString("threadId")).put("screenKey", item.optString("screenKey"))
                .put("generation", item.optString("generation")).put("taskTitle", item.optString("taskTitle"))
                .put("packageName", item.optString("packageName")).put("status", item.optString("status"))
                .put("controlOwner", item.optString("controlOwner"));
    }

    @Override
    public JSONObject run(String operation, JSONObject request) throws Exception {
        if (operation.equals("type") || operation.equals("launch")) throw new IllegalStateException("SCREEN_CAPABILITY_UNSUPPORTED");
        JSONObject item = pick(request.optJSONObject("lease"));
        DedicatedScreens registry = DedicatedScreensOnDevice.shared();
        String thread = item.getString("threadId"), key = item.getString("screenKey"), generation = item.getString("generation");
        switch (operation) {
            case "snapshot":
                return summary(item).put("app", item.optString("packageName")).put("width", FRAME_WIDTH).put("height", FRAME_HEIGHT)
                        .put("elements", new JSONArray());
            case "screenshot": {
                PhoneExecutionScreens.Screen screen = registry.exact(thread, key, generation).screenHandle();
                PhoneExecutionScreens.Frame frame = PhoneGestures.capture(screen, "compact", -1, 0);
                JSONObject meta = frame.metadata();
                return new JSONObject().put("mime", meta.getString("mime")).put("width", meta.getInt("width")).put("height", meta.getInt("height"))
                        .put("data", Base64.getEncoder().encodeToString(frame.image())).put("capturedAt", System.currentTimeMillis())
                        .put("coordinateSpace", new JSONObject().put("width", FRAME_WIDTH).put("height", FRAME_HEIGHT));
            }
            case "press": {
                String pressed = request.getString("key");
                if (request.has("modifiers") || !pressed.equals("back") && !pressed.equals("escape")) throw new IllegalStateException("SCREEN_CAPABILITY_UNSUPPORTED");
                return input(registry, item, new JSONObject().put("type", "key").put("keyCode", 4));
            }
            case "click": {
                if (request.has("button") || request.has("count")) throw new IllegalStateException("SCREEN_CAPABILITY_UNSUPPORTED");
                int[] size = mirrorSize(registry, thread, key, generation);
                return input(registry, item, new JSONObject().put("type", "tap")
                        .put("x", pixel(normalized(request, "x", FRAME_WIDTH), size[0])).put("y", pixel(normalized(request, "y", FRAME_HEIGHT), size[1])));
            }
            case "scroll": {
                int[] size = mirrorSize(registry, thread, key, generation);
                double x = request.has("x") ? normalized(request, "x", FRAME_WIDTH) : 0.5, y = request.has("y") ? normalized(request, "y", FRAME_HEIGHT) : 0.5;
                // Content moves down the page (dy > 0) when the finger drags up.
                double toX = clamp(x - request.optInt("dx") * SCROLL_STEP), toY = clamp(y - request.optInt("dy") * SCROLL_STEP);
                return input(registry, item, new JSONObject().put("type", "swipe").put("durationMs", SWIPE_MS)
                        .put("fromX", pixel(x, size[0])).put("fromY", pixel(y, size[1])).put("toX", pixel(toX, size[0])).put("toY", pixel(toY, size[1])));
            }
            default: throw new IllegalStateException("SCREEN_CAPABILITY_UNSUPPORTED");
        }
    }

    /** The named lease, or the screen the user controls, or the first live one. */
    private static JSONObject pick(JSONObject lease) throws Exception {
        JSONArray items = DedicatedScreensOnDevice.shared().list(null);
        JSONObject first = null;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.getJSONObject(i);
            if (lease != null) {
                if (lease.getString("threadId").equals(item.optString("threadId")) && lease.getString("screenKey").equals(item.optString("screenKey"))
                        && lease.getString("generation").equals(item.optString("generation"))) return item;
                continue;
            }
            if (item.optString("status").equals("cleanup_failed")) continue;
            if (item.optString("controlOwner").equals("user")) return item;
            if (first == null) first = item;
        }
        if (lease != null) throw new IllegalStateException("SCREEN_LEASE_NOT_FOUND");
        if (first == null) throw new IllegalStateException("SCREEN_LOCAL_IDLE");
        return first;
    }

    private static JSONObject input(DedicatedScreens registry, JSONObject item, JSONObject input) throws Exception {
        JSONObject answer = WorkspaceControl.control(new JSONObject().put("action", "input").put("threadId", item.getString("threadId"))
                .put("screenKey", item.getString("screenKey")).put("generation", item.getString("generation"))
                .put("controlRevision", item.getLong("controlRevision")).put("input", input));
        return new JSONObject().put("ok", answer.optBoolean("inputAccepted"));
    }

    private static int[] mirrorSize(DedicatedScreens registry, String thread, String key, String generation) throws Exception {
        try (WorkspaceControl.Channel channel = new WorkspaceControl.Channel(registry.exact(thread, key, generation).screenHandle())) {
            JSONObject meta = channel.status();
            return new int[]{meta.getInt("width"), meta.getInt("height")};
        }
    }

    private static double normalized(JSONObject request, String field, int frame) throws Exception {
        if (request.optString("space").equals("screen")) {
            int value = request.getInt(field);
            if (value >= frame) throw new IllegalArgumentException("SCREEN_POINT_INVALID");
            return value / (double) frame;
        }
        return request.getDouble(field);
    }

    private static double clamp(double value) { return Math.max(0, Math.min(1, value)); }

    private static int pixel(double normalized, int limit) { return (int) Math.max(0, Math.min(limit - 1, Math.round(normalized * (limit - 1)))); }
}
