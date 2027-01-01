package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.json.JSONObject;

/**
 * Broker-side mechanical bridge to Visor's exported ContentProvider
 * ({@code content://com.macedonga.visor.glasses-bridge}).
 * Zero hardcoded filtering or semantic heuristics: exposes raw state and speech/capture
 * primitives to Personal Agent, Project Bots, InvokeBus, and RuleBundles.
 */
final class GlassesActions implements LiveOsFamilies.Family {
    static final String URI = "content://com.macedonga.visor.glasses-bridge";
    static final Set<String> SUPPORTED = Set.of(
            "glasses/status", "glasses/describe", "glasses/speak",
            "glasses/stop", "glasses/inject_live", "glasses/capture_frame",
            "glasses/start_live_call");
    static final Set<String> CALL_ACTIONS = GlassesCallStore.ACTIONS;
    private static final Pattern DECLINE_PATTERN = Pattern.compile(
            "不用|算了|稍后|先不管|不接|挂断|没事|一会再说|(?i)\\b(no|nope|later|skip|cancel|busy)\\b");
    private static final File NULL = new File("/dev/null");
    private static final long STATUS_CACHE_MS = 1_500L;

    interface Caller {
        JSONObject call(String method, JSONObject arg, long timeoutSeconds) throws Exception;
    }

    interface DispatchHandler {
        JSONObject dispatch(JSONObject spec) throws Exception;
    }

    /** Injectable for host tests; production invokes Android's {@code content call}. */
    static volatile Caller caller = GlassesActions::callAndroid;
    private static volatile long cachedStatusAt = 0L;
    private static volatile JSONObject cachedStatus = null;
    private static volatile GlassesCallStore sharedCalls = null;
    private static volatile GlassesCallStore.ContextSource pendingContextSource = null;
    private static volatile GlassesCallStore.BubblePublisher pendingBubblePublisher = null;
    private static volatile DispatchHandler dispatchHandler = null;

    final GlassesCallStore calls;

    GlassesActions(File haiproDirectory) {
        if (haiproDirectory != null) {
            GlassesCallStore store = new GlassesCallStore(
                    new File(haiproDirectory, "glasses-calls"), System::currentTimeMillis, ZoneId.systemDefault());
            if (pendingContextSource != null) store.attachContextSource(pendingContextSource);
            if (pendingBubblePublisher != null) store.attachBubblePublisher(pendingBubblePublisher);
            this.calls = store;
            sharedCalls = store;
        } else {
            this.calls = null;
        }
    }

    static void attachContextSource(GlassesCallStore.ContextSource source) {
        pendingContextSource = source;
        GlassesCallStore store = sharedCalls;
        if (store != null) store.attachContextSource(source);
    }

    static void attachBubblePublisher(GlassesCallStore.BubblePublisher publisher) {
        pendingBubblePublisher = publisher;
        GlassesCallStore store = sharedCalls;
        if (store != null) store.attachBubblePublisher(publisher);
    }

    static void attachDispatchHandler(DispatchHandler handler) {
        dispatchHandler = handler;
    }

    static GlassesCallStore callsQuietly() { return sharedCalls; }

    static JSONObject recentCallsContextQuietly() {
        GlassesCallStore store = sharedCalls;
        return store == null ? null : store.recentContextBlock(4);
    }

    @Override
    public JSONObject control(String action, JSONObject spec, String callerConversationId) throws Exception {
        JSONObject payload = spec == null ? new JSONObject() : new JSONObject(spec.toString());
        if ("glasses/notify_call".equals(action)) {
            return notifyCall(payload);
        }
        if ("glasses/dispatch".equals(action)) {
            DispatchHandler handler = dispatchHandler;
            if (handler == null) throw new IllegalStateException("GLASSES_DISPATCH_UNAVAILABLE");
            return handler.dispatch(payload);
        }
        if (CALL_ACTIONS.contains(action)) {
            if (calls == null) throw new IllegalStateException("GLASSES_CALLS_UNAVAILABLE");
            return calls.control(action, payload);
        }
        if (!SUPPORTED.contains(action)) throw new IllegalArgumentException("GLASSES_ACTION_UNKNOWN:" + action);
        long timeout = "glasses/speak".equals(action) ? 120L
                : ("glasses/capture_frame".equals(action) || "glasses/start_live_call".equals(action) ? 15L : 10L);
        JSONObject result = caller.call(action, payload, timeout);
        if ("glasses/status".equals(action)) {
            cachedStatus = new JSONObject(result.toString());
            cachedStatusAt = System.currentTimeMillis();
        }
        return result;
    }

    private JSONObject notifyCall(JSONObject payload) throws Exception {
        String announcement = payload.opt("announcement") instanceof String s ? s.trim() : "";
        String eventContext = payload.opt("eventContext") instanceof String s ? s.trim() : "";
        if (announcement.isEmpty() || announcement.length() > 400) {
            throw new IllegalArgumentException("GLASSES_ANNOUNCEMENT_INVALID");
        }
        if (eventContext.isEmpty() || eventContext.length() > 3000) {
            throw new IllegalArgumentException("GLASSES_EVENT_CONTEXT_INVALID");
        }
        String topic = payload.opt("topic") instanceof String s ? s.trim() : "";
        if (topic.length() > 120) topic = topic.substring(0, 120);
        long ttlSec = payload.has("ttlSec") ? payload.getLong("ttlSec") : 90L;
        if (ttlSec < 15L || ttlSec > 300L) throw new IllegalArgumentException("GLASSES_FIELD_INVALID");
        boolean followUp = !payload.has("followUp") || payload.getBoolean("followUp");
        int followUpMaxMs = payload.has("followUpMaxMs") ? payload.getInt("followUpMaxMs") : 8000;
        if (followUpMaxMs < 3000 || followUpMaxMs > 15000) throw new IllegalArgumentException("GLASSES_FIELD_INVALID");

        String alertId = "alert_" + System.currentTimeMillis();
        if (calls != null) {
            calls.setPendingAlert(alertId, topic, announcement, eventContext, ttlSec);
        }

        JSONObject st;
        try {
            st = caller.call("glasses/status", new JSONObject(), 4L);
            cachedStatus = new JSONObject(st.toString());
            cachedStatusAt = System.currentTimeMillis();
        } catch (Exception unavailable) {
            return new JSONObject()
                    .put("status", "NOT_CONNECTED")
                    .put("alertId", alertId)
                    .put("alertStored", calls != null)
                    .put("expiresInSec", ttlSec);
        }

        String livePhase = st.optString("liveAiPhase", "OFF");
        if (!"OFF".equals(livePhase)) {
            JSONObject injected = caller.call("glasses/inject_live",
                    new JSONObject()
                            .put("text", "[重要提醒] " + announcement + "\n详细背景：" + eventContext)
                            .put("triggerResponse", true),
                    10L);
            if (calls != null && injected.optBoolean("injected", false)) {
                calls.consumePendingAlert(alertId);
            }
            return new JSONObject()
                    .put("status", injected.optBoolean("injected", false) ? "INJECTED_LIVE_AI" : "AWAITING_TEMPLE_PRESS")
                    .put("alertId", alertId)
                    .put("liveAiPhase", livePhase);
        }

        boolean connected = st.optBoolean("connected", false);
        boolean worn = Boolean.TRUE.equals(st.opt("worn"));
        if (!connected || !worn) {
            return new JSONObject()
                    .put("status", connected ? "NOT_WORN" : "NOT_CONNECTED")
                    .put("alertId", alertId)
                    .put("alertStored", calls != null)
                    .put("expiresInSec", ttlSec);
        }

        JSONObject speakRes = caller.call("glasses/speak", new JSONObject()
                .put("text", announcement)
                .put("requireWorn", true)
                .put("requireA2dp", true)
                .put("livePolicy", "inject")
                .put("collisionPolicy", "wait")
                .put("followUp", followUp)
                .put("followUpSilenceMs", 2000)
                .put("followUpMaxMs", followUpMaxMs), 120L);

        String speakStatus = speakRes.optString("status", "");
        if ("INJECTED_LIVE_AI".equals(speakStatus)) {
            if (calls != null) calls.consumePendingAlert(alertId);
            return new JSONObject().put("status", "INJECTED_LIVE_AI").put("alertId", alertId);
        }

        String reply = speakRes.optString("followUpTranscript", "").trim();
        if (reply.isEmpty()) {
            return new JSONObject()
                    .put("status", "ANNOUNCED_PENDING_CONFIRM")
                    .put("alertId", alertId)
                    .put("speakStatus", speakStatus)
                    .put("expiresInSec", ttlSec);
        }
        if (DECLINE_PATTERN.matcher(reply).find()) {
            if (calls != null) calls.clearPendingAlert(alertId);
            return new JSONObject()
                    .put("status", "DECLINED")
                    .put("alertId", alertId)
                    .put("followUpTranscript", reply);
        }
        JSONObject callArgs = new JSONObject()
                .put("alertId", alertId)
                .put("topic", topic)
                .put("userReply", reply);
        JSONObject startRes;
        try {
            startRes = caller.call("glasses/start_live_call", callArgs, 15L);
        } catch (Exception unavailable) {
            return new JSONObject()
                    .put("status", "AWAITING_TEMPLE_PRESS")
                    .put("alertId", alertId)
                    .put("followUpTranscript", reply)
                    .put("fallbackReason", unavailable.getMessage() == null ? "START_FAILED" : unavailable.getMessage());
        }
        if (startRes.optBoolean("started", false)) {
            return new JSONObject()
                    .put("status", "LIVE_CALL_STARTED")
                    .put("alertId", alertId)
                    .put("followUpTranscript", reply)
                    .put("mode", startRes.optString("mode", "HFP_LIVE"));
        }
        return new JSONObject()
                .put("status", "AWAITING_TEMPLE_PRESS")
                .put("alertId", alertId)
                .put("followUpTranscript", reply)
                .put("fallbackReason", startRes.optString("reason", "UNAVAILABLE"));
    }

    static void clearCache() {
        cachedStatus = null;
        cachedStatusAt = 0L;
    }

    /** Fast, non-throwing status read for HarnessContext / callbacks (cached 1.5 s, 2 s timeout). */
    static JSONObject statusQuietly() {
        long now = System.currentTimeMillis();
        JSONObject kept = cachedStatus;
        if (kept != null && now - cachedStatusAt >= 0L && now - cachedStatusAt < STATUS_CACHE_MS) {
            try { return new JSONObject(kept.toString()); } catch (Exception ignored) {}
        }
        try {
            JSONObject fresh = caller.call("glasses/status", new JSONObject(), 2L);
            cachedStatus = new JSONObject(fresh.toString());
            cachedStatusAt = now;
            return fresh;
        } catch (Exception unavailable) {
            JSONObject fallback = new JSONObject();
            try { fallback.put("connected", false).put("unavailable", true); } catch (Exception ignored) {}
            return fallback;
        }
    }

    static JSONObject callQuietly(String method, JSONObject arg, long timeoutSeconds) {
        try {
            return caller.call(method, arg == null ? new JSONObject() : arg, timeoutSeconds);
        } catch (Exception unavailable) {
            JSONObject out = new JSONObject();
            try { out.put("ok", false).put("error", unavailable.getMessage() == null ? "GLASSES_UNAVAILABLE" : unavailable.getMessage()); }
            catch (Exception ignored) {}
            return out;
        }
    }

    private static JSONObject callAndroid(String method, JSONObject arg, long timeoutSeconds) throws Exception {
        Process process = new ProcessBuilder(
                "/system/bin/content", "call", "--user", "0",
                "--uri", URI, "--method", method, "--arg", arg.toString())
                .redirectInput(ProcessBuilder.Redirect.from(NULL))
                .redirectErrorStream(true)
                .start();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            try (InputStream in = process.getInputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (out.size() < 8 * 1024 * 1024) out.write(buf, 0, n);
                }
            } catch (Exception ignored) {}
        }, "glasses-bridge-read");
        reader.setDaemon(true);
        reader.start();
        try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                throw new IllegalStateException("GLASSES_BRIDGE_TIMEOUT");
            }
            reader.join(2_000L);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
        String raw = out.toString(StandardCharsets.UTF_8);
        int start = raw.indexOf("result=");
        int end = raw.lastIndexOf("}]");
        if (start < 0 || end < start) throw new IllegalStateException("GLASSES_BRIDGE_UNAVAILABLE");
        JSONObject env = new JSONObject(raw.substring(start + 7, end).trim());
        if (!env.optBoolean("ok")) throw new IllegalStateException(env.optString("code", "GLASSES_BRIDGE_ERROR"));
        return env.getJSONObject("result");
    }
}
