package org.agentos.assistant;

import android.content.Context;
import android.graphics.Bitmap;
import java.io.File;
import java.nio.file.Files;
import org.json.JSONArray;
import org.json.JSONObject;

/** Device boundaries for exercising ComposerDelivery.call on the host JVM. */
final class MatterRuntime {
    final PanelNativeServices services;
    private MatterRuntime(Context context) { services = new PanelNativeServices(context); }
    static MatterRuntime get(Context context) { return new MatterRuntime(context); }
    MatterRuntime getPanels() { return this; }
    JSONObject composerReceipt(JSONObject request) throws Exception {
        if (!"sendMessage".equals(request.optString("action"))) throw new AssertionError(request);
        return services.getSubmissions().lookup(request.getString("requestId"), request.getString("threadId"),
                request.getString("text"), null, null, request.has("options"));
    }
    JSONObject continueComposer(JSONObject request) { throw new AssertionError(request); }
}

final class SourceAdapters {
    static JSONObject readObject(File file) throws Exception { return new JSONObject(Files.readString(file.toPath())); }
}

final class AssistantInvocationCapture {
    /**
     * A side-key wake capture for tests that name an invocation: [reserve] then adds what the real one adds for a
     * claimed screenshot (one more `composer-attachments/<UUID>` image in `attachments[]`, the app the user was in,
     * `invocationAttachment`), so ComposerDelivery's routes can be checked to carry it. Null: reserve adds nothing.
     */
    static File wakeScreenshot;
    static String wakeForeground;
    /** Every receipt [settle] saw, in order. */
    static final java.util.List<JSONObject> settled = new java.util.ArrayList<>();
    static void reserve(Context context, String id, JSONObject options, String invocationId, boolean includeScreenshot) {
        if (invocationId == null || wakeScreenshot == null) return;
        try {
            JSONArray attachments = options.optJSONArray("attachments");
            if (attachments == null) options.put("attachments", attachments = new JSONArray());
            attachments.put(InvocationCapturePolicy.attachment(wakeScreenshot.getPath(), wakeScreenshot.length()));
            options.put("includeScreenshot", false).put("invocationAttachment", wakeScreenshot.getName())
                    .put("invocationForeground", wakeForeground);
        } catch (Exception failure) { throw new AssertionError(failure); }
    }
    static void awaitReceived(String invocationId, long timeoutMs) { }
    static void discard(Context context, String id) { }
    static void settle(Context context, JSONObject request, JSONObject receipt) { settled.add(receipt); }
    static void append(Context context, JSONObject request, JSONArray input) { }
    static void check(Context context, JSONObject request) { }
    static Bitmap image(Context context, JSONObject request) { return null; }
}

final class ComposerAttachments {
    static void sweep(Context context) { }
}

final class DiningPollSend {
    static void checkSubmission(Context context, String intentId, String thread) {
        throw new AssertionError("Unexpected dining poll submission: " + intentId);
    }
}

final class PluginManagerBridge {
    static JSONObject execute(JSONObject request) { throw new AssertionError(request); }
}
