// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Durable broker-side store for Ray-Ban Meta Live AI call archives and bidirectional
 * Personal Agent ↔ Live AI context sharing.
 *
 * <p>Storage layout under {@code <haipro>/glasses-calls/}:
 * <ul>
 *   <li>{@code index.json}: newest-first summary index (capped at {@link #MAX_CALLS})</li>
 *   <li>{@code <callId>/call.json}: structured call metadata, turns, tool actions, frames</li>
 *   <li>{@code <callId>/transcript.md}: human- and agent-readable call transcript</li>
 *   <li>{@code <callId>/frames/<frameId>.jpg} &amp; {@code <frameId>.json}: deduplicated key frames</li>
 * </ul>
 *
 * <p>Pure Java (JDK 17 + {@code org.json}) so broker host tests compile without Android/Kotlin.
 * Callbacks for Single Chat context reads and visible bubble emission are injected by
 * {@link HaiproControl} and {@link TaskBroker}.
 */
final class GlassesCallStore {
    static final int INDEX_VERSION = 1;
    static final int MAX_CALLS = 200;
    static final int MAX_FRAMES_PER_CALL = 12;
    static final int MAX_FRAME_BYTES = 300 * 1024;
    static final int MAX_TURNS = 200;
    static final int MAX_TURN_TEXT_CHARS = 4000;
    static final int MAX_ACTION_CHARS = 240;
    static final int MAX_ACTIONS_PER_TURN = 20;
    static final int MAX_SUMMARY_CHARS = 1200;
    static final int MAX_CAPTION_CHARS = 240;
    static final int MAX_CONTEXT_BLOCK_CHARS = 1200;
    static final int MAX_STARTUP_CONTEXT_CHARS = 6500;
    static final String CALL_TURN_PREFIX = "glasses-call-";
    static final String BUBBLE_HEADER_PREFIX = "\uD83D\uDD76\uFE0F **眼镜通话总结**";

    static final Set<String> ACTIONS = Set.of(
            "glasses/context",
            "glasses/alert/clear",
            "glasses/calls/add_frame",
            "glasses/calls/record",
            "glasses/calls/list",
            "glasses/calls/read");

    private static final Pattern CALL_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_-]{1,79}$");
    private static final Pattern FRAME_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_-]{1,63}$");
    private static final Set<String> FRAME_KINDS = Set.of("overview", "inspect", "still");
    private static final DateTimeFormatter TIME_HM = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter TIME_HMS = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    interface Clock { long now(); }

    interface ContextSource {
        JSONObject build(int maxTurns, int maxWorkItems, int maxEvents) throws Exception;
    }

    interface BubblePublisher {
        boolean publish(String threadId, String callId, String markdown, long startedAtMs, long endedAtMs) throws Exception;
    }

    private final File root;
    private final File indexFile;
    private final File pendingAlertFile;
    private final Clock clock;
    private final ZoneId zone;
    private final Object lock = new Object();
    private volatile ContextSource contextSource;
    private volatile BubblePublisher bubblePublisher;

    GlassesCallStore(File root, Clock clock, ZoneId zone) {
        this.root = root;
        this.indexFile = new File(root, "index.json");
        this.pendingAlertFile = new File(root, "pending-alert.json");
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.zone = zone == null ? ZoneId.systemDefault() : zone;
    }

    void attachContextSource(ContextSource source) { this.contextSource = source; }

    void attachBubblePublisher(BubblePublisher publisher) { this.bubblePublisher = publisher; }

    JSONObject control(String action, JSONObject spec) throws Exception {
        JSONObject payload = spec == null ? new JSONObject() : spec;
        switch (action) {
            case "glasses/context": return startupContext(payload);
            case "glasses/alert/clear": {
                only(payload, Set.of("alertId"));
                String alertId = payload.has("alertId") ? optStringStrict(payload.opt("alertId"), "GLASSES_FIELD_INVALID").trim() : "";
                boolean cleared = clearPendingAlert(alertId);
                return new JSONObject().put("cleared", cleared);
            }
            case "glasses/calls/add_frame": return addFrame(payload);
            case "glasses/calls/record": return record(payload);
            case "glasses/calls/list": return list(payload);
            case "glasses/calls/read": return read(payload);
            default: throw new IllegalArgumentException("GLASSES_ACTION_UNKNOWN:" + action);
        }
    }

    // ---------------------------------------------------------------- pending call alert

    JSONObject setPendingAlert(String alertId, String topic, String announcement, String eventContext, long ttlSec) throws Exception {
        long clampedTtl = Math.max(15L, Math.min(300L, ttlSec));
        long now = clock.now();
        JSONObject alert = new JSONObject()
                .put("alertId", clip(cleanInline(alertId), 80))
                .put("topic", clip(cleanInline(topic), 120))
                .put("announcement", clip(announcement == null ? "" : announcement.trim(), 400))
                .put("eventContext", clip(eventContext == null ? "" : eventContext.trim(), 3000))
                .put("createdAt", now)
                .put("expiresAt", now + clampedTtl * 1000L);
        synchronized (lock) {
            writeStringAtomic(pendingAlertFile, alert.toString());
        }
        return new JSONObject(alert.toString());
    }

    JSONObject peekPendingAlert() {
        synchronized (lock) {
            JSONObject alert = readJsonOrNull(pendingAlertFile);
            if (alert == null) return null;
            if (alert.optLong("expiresAt", 0L) <= clock.now()) {
                try { Files.deleteIfExists(pendingAlertFile.toPath()); } catch (IOException ignored) {}
                return null;
            }
            return alert;
        }
    }

    JSONObject consumePendingAlert(String expectedAlertIdOrEmpty) {
        synchronized (lock) {
            JSONObject alert = readJsonOrNull(pendingAlertFile);
            if (alert == null) return null;
            if (alert.optLong("expiresAt", 0L) <= clock.now()) {
                try { Files.deleteIfExists(pendingAlertFile.toPath()); } catch (IOException ignored) {}
                return null;
            }
            String expected = expectedAlertIdOrEmpty == null ? "" : expectedAlertIdOrEmpty.trim();
            if (!expected.isEmpty() && !expected.equals(alert.optString("alertId"))) {
                return null;
            }
            try { Files.deleteIfExists(pendingAlertFile.toPath()); } catch (IOException ignored) {}
            return alert;
        }
    }

    boolean clearPendingAlert(String alertIdOrEmpty) {
        synchronized (lock) {
            JSONObject alert = readJsonOrNull(pendingAlertFile);
            if (alert == null) return false;
            String target = alertIdOrEmpty == null ? "" : alertIdOrEmpty.trim();
            if (!target.isEmpty() && !target.equals(alert.optString("alertId"))) return false;
            try { return Files.deleteIfExists(pendingAlertFile.toPath()); } catch (IOException ignored) { return false; }
        }
    }

    // ---------------------------------------------------------------- glasses/context

    JSONObject startupContext(JSONObject spec) throws Exception {
        only(spec, Set.of("maxTurns", "maxWorkItems", "maxEvents", "maxCalls", "consumeAlert", "alertId"));
        int maxTurns = boundedInt(spec, "maxTurns", 6, 0, 12);
        int maxWorkItems = boundedInt(spec, "maxWorkItems", 6, 0, 15);
        int maxEvents = boundedInt(spec, "maxEvents", 5, 0, 10);
        int maxCalls = boundedInt(spec, "maxCalls", 2, 0, 5);
        if (spec.has("consumeAlert") && !(spec.opt("consumeAlert") instanceof Boolean)) {
            throw new IllegalArgumentException("GLASSES_FIELD_INVALID");
        }
        boolean consumeAlert = spec.optBoolean("consumeAlert", false);
        String alertId = spec.has("alertId") ? optStringStrict(spec.opt("alertId"), "GLASSES_FIELD_INVALID").trim() : "";

        JSONObject source = new JSONObject();
        ContextSource provider = this.contextSource;
        if (provider != null) {
            try {
                JSONObject built = provider.build(maxTurns, maxWorkItems, maxEvents);
                if (built != null) source = built;
            } catch (Exception ignored) {
                source = new JSONObject();
            }
        }
        String mainThreadId = source.optString("mainThreadId", "");
        String soul = source.optString("soul", "").trim();
        JSONArray facts = source.optJSONArray("facts") != null ? source.optJSONArray("facts") : new JSONArray();
        JSONArray projects = source.optJSONArray("projects") != null ? source.optJSONArray("projects") : new JSONArray();
        JSONArray recentTurns = source.optJSONArray("recentTurns") != null ? source.optJSONArray("recentTurns") : new JSONArray();
        JSONArray workItems = source.optJSONArray("workItems") != null ? source.optJSONArray("workItems") : new JSONArray();
        JSONArray recentEvents = source.optJSONArray("recentEvents") != null ? source.optJSONArray("recentEvents") : new JSONArray();
        JSONArray recentCalls = maxCalls == 0 ? new JSONArray() : recentIndexEntries(maxCalls);
        JSONObject pendingAlert = consumeAlert ? consumePendingAlert(alertId) : peekPendingAlert();

        String promptBlock = formatStartupPrompt(pendingAlert, soul, facts, projects, recentTurns, workItems, recentEvents, recentCalls);
        JSONObject out = new JSONObject()
                .put("schema", "haipro.glasses-context/1")
                .put("generatedAt", clock.now())
                .put("mainThreadId", mainThreadId)
                .put("soul", soul)
                .put("facts", facts)
                .put("projects", projects)
                .put("recentTurns", recentTurns)
                .put("workItems", workItems)
                .put("recentEvents", recentEvents)
                .put("recentCalls", recentCalls)
                .put("promptBlock", promptBlock);
        if (pendingAlert != null) out.put("pendingCallAlert", pendingAlert);
        return out;
    }

    private String formatStartupPrompt(JSONObject pendingAlert, String soul, JSONArray facts, JSONArray projects,
                                       JSONArray turns, JSONArray workItems, JSONArray events, JSONArray calls) {
        StringBuilder out = new StringBuilder();
        if (pendingAlert != null) {
            out.append("【当前待沟通事项（机主刚确认接通）】\n");
            String topic = cleanInline(pendingAlert.optString("topic"));
            if (!topic.isEmpty()) out.append("主题：").append(topic).append('\n');
            String announcement = pendingAlert.optString("announcement").trim();
            if (!announcement.isEmpty()) out.append("刚才播报：").append(clip(announcement, 400)).append('\n');
            String ctx = pendingAlert.optString("eventContext").trim();
            if (!ctx.isEmpty()) out.append("完整背景：").append(clip(ctx, 2000)).append('\n');
            out.append("说明：请开场直接自然衔接该事项，不必寒暄，也不必重复整段背景。\n");
        }
        if ((soul != null && !soul.isEmpty()) || facts.length() > 0) {
            if (out.length() > 0) out.append('\n');
            out.append("机主画像与事实：\n");
            if (soul != null && !soul.isEmpty()) {
                out.append(clip(soul.trim(), 900)).append('\n');
            }
            for (int i = 0; i < facts.length(); i++) {
                String line = cleanInline(facts.optString(i));
                if (!line.isEmpty()) out.append("- ").append(clip(line, 180)).append('\n');
            }
        }
        if (projects.length() > 0) {
            if (out.length() > 0) out.append('\n');
            out.append("活跃项目（可用于 dispatch_project）：\n");
            for (int i = 0; i < projects.length(); i++) {
                JSONObject p = projects.optJSONObject(i);
                if (p == null) continue;
                String id = cleanInline(p.optString("id"));
                String name = cleanInline(p.optString("name"));
                int running = p.optInt("running", 0);
                String summary = clip(cleanInline(p.optString("summary")), 120);
                out.append("- ").append(id).append(' ').append(name);
                if (running > 0) out.append(" (").append(running).append(" running)");
                if (!summary.isEmpty()) out.append(" — ").append(summary);
                out.append('\n');
            }
        }
        if (calls.length() > 0) {
            if (out.length() > 0) out.append('\n');
            out.append("最近眼镜通话：\n");
            for (int i = 0; i < calls.length(); i++) {
                JSONObject c = calls.optJSONObject(i);
                if (c == null) continue;
                String time = formatTime(c.optLong("startedAt"), TIME_HM);
                String summary = clip(cleanInline(c.optString("summary")), 220);
                out.append("- ").append(time).append("（").append(formatDuration(c.optLong("durationSec"))).append("）：")
                        .append(summary).append('\n');
            }
        }
        if (events.length() > 0) {
            if (out.length() > 0) out.append('\n');
            out.append("近期感知/提醒：\n");
            for (int i = 0; i < events.length(); i++) {
                JSONObject e = events.optJSONObject(i);
                if (e == null) continue;
                String label = cleanInline(e.optString("source", "event"));
                String sender = cleanInline(e.optString("sender"));
                String title = cleanInline(e.optString("title"));
                String summary = clip(cleanInline(e.optString("summary")), 140);
                out.append("- [").append(label).append("]");
                if (!sender.isEmpty()) out.append(' ').append(sender);
                if (!title.isEmpty()) out.append("：").append(clip(title, 80));
                if (!summary.isEmpty() && !summary.equals(title)) out.append(" — ").append(summary);
                out.append('\n');
            }
        }
        if (workItems.length() > 0) {
            if (out.length() > 0) out.append('\n');
            out.append("进行中待办：\n");
            for (int i = 0; i < workItems.length(); i++) {
                JSONObject w = workItems.optJSONObject(i);
                if (w == null) continue;
                out.append("- ").append(clip(cleanInline(w.optString("title")), 100));
                String status = cleanInline(w.optString("status"));
                String next = clip(cleanInline(w.optString("nextStep")), 100);
                if (!status.isEmpty()) out.append(" [").append(status).append(']');
                if (!next.isEmpty()) out.append("：").append(next);
                out.append('\n');
            }
        }
        if (turns.length() > 0) {
            if (out.length() > 0) out.append('\n');
            out.append("手机主聊最近对话：\n");
            for (int i = 0; i < turns.length(); i++) {
                JSONObject t = turns.optJSONObject(i);
                if (t == null) continue;
                String role = "user".equals(t.optString("role")) ? "用户" : "助手";
                String text = clip(cleanInline(t.optString("text")), 220);
                if (text.isEmpty()) continue;
                out.append("- ").append(role).append("：").append(text).append('\n');
            }
        }
        String built = out.toString().trim();
        return built.length() <= MAX_STARTUP_CONTEXT_CHARS ? built : clip(built, MAX_STARTUP_CONTEXT_CHARS);
    }

    // ---------------------------------------------------------------- glasses/calls/add_frame

    JSONObject addFrame(JSONObject spec) throws Exception {
        only(spec, Set.of("callId", "frameId", "data", "mime", "capturedAt", "kind", "caption", "turnIndex"));
        String callId = requireCallId(spec.opt("callId"));
        String frameId = requireFrameId(spec.opt("frameId"));
        String b64 = requireString(spec.opt("data"), "GLASSES_FRAME_INVALID");
        String mime = spec.has("mime") ? requireString(spec.opt("mime"), "GLASSES_FRAME_INVALID") : "image/jpeg";
        if (!"image/jpeg".equalsIgnoreCase(mime) && !"image/jpg".equalsIgnoreCase(mime)) {
            throw new IllegalArgumentException("GLASSES_FRAME_MIME_UNSUPPORTED");
        }
        byte[] bytes = decodeJpeg(b64);
        long capturedAt = spec.has("capturedAt") ? nonNegativeLong(spec.opt("capturedAt"), "GLASSES_FIELD_INVALID") : clock.now();
        String kind = spec.has("kind") ? requireString(spec.opt("kind"), "GLASSES_FIELD_INVALID").toLowerCase() : "overview";
        if (!FRAME_KINDS.contains(kind)) throw new IllegalArgumentException("GLASSES_FIELD_INVALID");
        String caption = spec.has("caption") ? clip(cleanInline(optStringStrict(spec.opt("caption"), "GLASSES_FIELD_INVALID")), MAX_CAPTION_CHARS) : "";
        int turnIndex = spec.has("turnIndex") ? boundedInt(spec, "turnIndex", -1, -1, MAX_TURNS) : -1;

        synchronized (lock) {
            File framesDir = framesDir(callId);
            ensureDir(framesDir);
            File jpgFile = new File(framesDir, frameId + ".jpg");
            File metaFile = new File(framesDir, frameId + ".json");
            if (!jpgFile.exists()) {
                int existing = countJpegs(framesDir);
                if (existing >= MAX_FRAMES_PER_CALL) {
                    throw new IllegalStateException("GLASSES_FRAME_LIMIT");
                }
            }
            writeBytesAtomic(jpgFile, bytes);
            JSONObject meta = new JSONObject()
                    .put("frameId", frameId)
                    .put("capturedAt", capturedAt)
                    .put("kind", kind)
                    .put("caption", caption)
                    .put("turnIndex", turnIndex)
                    .put("bytes", bytes.length)
                    .put("mime", "image/jpeg")
                    .put("path", jpgFile.getAbsolutePath());
            writeStringAtomic(metaFile, meta.toString());
            return new JSONObject()
                    .put("callId", callId)
                    .put("frameId", frameId)
                    .put("bytes", bytes.length)
                    .put("mime", "image/jpeg")
                    .put("path", jpgFile.getAbsolutePath());
        }
    }

    // ---------------------------------------------------------------- glasses/calls/record

    JSONObject record(JSONObject spec) throws Exception {
        only(spec, Set.of("callId", "startedAt", "endedAt", "turns", "summary", "frameIds", "frames", "publishBubble", "threadId"));
        String callId = requireCallId(spec.opt("callId"));
        long startedAt = nonNegativeLong(spec.opt("startedAt"), "GLASSES_FIELD_INVALID");
        long endedAt = nonNegativeLong(spec.opt("endedAt"), "GLASSES_FIELD_INVALID");
        if (endedAt < startedAt) endedAt = startedAt;
        if (!(spec.opt("turns") instanceof JSONArray rawTurns) || rawTurns.length() == 0) {
            throw new IllegalArgumentException("GLASSES_TURNS_EMPTY");
        }
        if (rawTurns.length() > MAX_TURNS) throw new IllegalArgumentException("GLASSES_TURNS_TOO_MANY");
        if (spec.has("publishBubble") && !(spec.opt("publishBubble") instanceof Boolean)) {
            throw new IllegalArgumentException("GLASSES_FIELD_INVALID");
        }
        boolean publishBubble = !spec.has("publishBubble") || spec.getBoolean("publishBubble");
        String requestedThread = spec.has("threadId") ? optStringStrict(spec.opt("threadId"), "GLASSES_THREAD_INVALID").trim() : "";

        JSONObject existingIndex;
        synchronized (lock) {
            existingIndex = findIndexEntry(loadIndexLocked(), callId);
            if (existingIndex != null) {
                return new JSONObject()
                        .put("ok", true)
                        .put("callId", callId)
                        .put("duplicate", true)
                        .put("transcriptPath", existingIndex.optString("transcriptPath"))
                        .put("frameCount", existingIndex.optInt("frameCount"))
                        .put("bubblePublished", existingIndex.optBoolean("bubblePublished"))
                        .put("bubbleThreadId", existingIndex.optString("bubbleThreadId"));
            }
        }

        // Accept optional inline small frames (primarily for host tests & tiny calls) via addFrame validation.
        Set<String> frameIdSet = new LinkedHashSet<>();
        if (spec.has("frameIds")) {
            if (!(spec.opt("frameIds") instanceof JSONArray ids)) throw new IllegalArgumentException("GLASSES_FRAME_ID_INVALID");
            for (int i = 0; i < ids.length() && frameIdSet.size() < MAX_FRAMES_PER_CALL; i++) {
                frameIdSet.add(requireFrameId(ids.opt(i)));
            }
        }
        if (spec.has("frames")) {
            if (!(spec.opt("frames") instanceof JSONArray inline)) throw new IllegalArgumentException("GLASSES_FRAME_INVALID");
            for (int i = 0; i < inline.length(); i++) {
                if (!(inline.opt(i) instanceof JSONObject f)) throw new IllegalArgumentException("GLASSES_FRAME_INVALID");
                JSONObject copy = new JSONObject(f.toString()).put("callId", callId);
                JSONObject stored = addFrame(copy);
                frameIdSet.add(stored.getString("frameId"));
            }
        }

        JSONArray turns = normalizeTurns(rawTurns);
        if (turns.length() == 0) throw new IllegalArgumentException("GLASSES_TURNS_EMPTY");

        long durationSec = Math.max(0L, Math.round((endedAt - startedAt) / 1000.0));
        String providedSummary = spec.has("summary") ? optStringStrict(spec.opt("summary"), "GLASSES_FIELD_INVALID").trim() : "";

        JSONObject callRecord;
        JSONArray framesMeta = new JSONArray();
        JSONArray storedFrameIds = new JSONArray();
        File transcriptFile;
        String summary;

        synchronized (lock) {
            File dir = callDir(callId);
            ensureDir(dir);
            File framesDir = framesDir(callId);
            if (frameIdSet.isEmpty() && framesDir.isDirectory()) {
                File[] files = framesDir.listFiles((d, name) -> name.endsWith(".jpg"));
                if (files != null) {
                    java.util.Arrays.sort(files, Comparator.comparing(File::getName));
                    for (File f : files) {
                        if (frameIdSet.size() >= MAX_FRAMES_PER_CALL) break;
                        String name = f.getName();
                        frameIdSet.add(name.substring(0, name.length() - 4));
                    }
                }
            }
            for (String fid : frameIdSet) {
                File jpg = new File(framesDir, fid + ".jpg");
                if (!jpg.isFile()) continue;
                File metaFile = new File(framesDir, fid + ".json");
                JSONObject meta = readJsonOrNull(metaFile);
                if (meta == null) {
                    meta = new JSONObject()
                            .put("frameId", fid)
                            .put("capturedAt", startedAt)
                            .put("kind", "overview")
                            .put("caption", "")
                            .put("turnIndex", -1)
                            .put("bytes", jpg.length())
                            .put("mime", "image/jpeg")
                            .put("path", jpg.getAbsolutePath());
                }
                framesMeta.put(meta);
                storedFrameIds.put(fid);
            }
            summary = providedSummary.isEmpty()
                    ? extractiveSummary(turns, durationSec, storedFrameIds.length())
                    : clip(providedSummary, MAX_SUMMARY_CHARS);

            transcriptFile = new File(dir, "transcript.md");
            String transcript = formatTranscript(callId, startedAt, endedAt, durationSec, summary, turns, framesMeta);
            writeStringAtomic(transcriptFile, transcript);

            callRecord = new JSONObject()
                    .put("callId", callId)
                    .put("startedAt", startedAt)
                    .put("endedAt", endedAt)
                    .put("durationSec", durationSec)
                    .put("turnCount", turns.length())
                    .put("frameCount", storedFrameIds.length())
                    .put("frameIds", storedFrameIds)
                    .put("frames", framesMeta)
                    .put("summary", summary)
                    .put("turns", turns)
                    .put("transcriptPath", transcriptFile.getAbsolutePath())
                    .put("bubblePublished", false)
                    .put("bubbleThreadId", "")
                    .put("recordedAt", clock.now());
            writeStringAtomic(new File(dir, "call.json"), callRecord.toString());

            JSONObject indexEntry = indexEntryFrom(callRecord);
            upsertIndexLocked(indexEntry);
        }

        boolean bubblePublished = false;
        String bubbleThreadId = "";
        if (publishBubble) {
            String targetThread = requestedThread.isEmpty() ? resolveMainThreadId() : requestedThread;
            BubblePublisher pub = this.bubblePublisher;
            if (pub != null && !targetThread.isEmpty()) {
                String markdown = formatBubbleMarkdown(callId, startedAt, durationSec, storedFrameIds.length(), summary);
                try {
                    bubblePublished = pub.publish(targetThread, callId, markdown, startedAt, endedAt);
                    if (bubblePublished) bubbleThreadId = targetThread;
                } catch (Exception failure) {
                    System.err.println("HaiPro glasses call bubble publish failed: " + failure.getMessage());
                }
            }
            if (bubblePublished) {
                synchronized (lock) {
                    callRecord.put("bubblePublished", true).put("bubbleThreadId", bubbleThreadId);
                    writeStringAtomic(new File(callDir(callId), "call.json"), callRecord.toString());
                    upsertIndexLocked(indexEntryFrom(callRecord));
                }
            }
        }

        return new JSONObject()
                .put("ok", true)
                .put("callId", callId)
                .put("duplicate", false)
                .put("transcriptPath", transcriptFile.getAbsolutePath())
                .put("turnCount", turns.length())
                .put("frameCount", storedFrameIds.length())
                .put("frameIds", storedFrameIds)
                .put("summary", summary)
                .put("bubblePublished", bubblePublished)
                .put("bubbleThreadId", bubbleThreadId);
    }

    // ---------------------------------------------------------------- glasses/calls/list & read

    JSONObject list(JSONObject spec) throws Exception {
        only(spec, Set.of("limit", "since"));
        int limit = boundedInt(spec, "limit", 10, 1, 50);
        long since = spec.has("since") ? nonNegativeLong(spec.opt("since"), "GLASSES_FIELD_INVALID") : 0L;
        synchronized (lock) {
            JSONArray all = loadIndexLocked();
            JSONArray out = new JSONArray();
            int total = 0;
            for (int i = 0; i < all.length(); i++) {
                JSONObject entry = all.optJSONObject(i);
                if (entry == null) continue;
                if (since > 0L && entry.optLong("endedAt", entry.optLong("startedAt")) < since) continue;
                total++;
                if (out.length() < limit) out.put(new JSONObject(entry.toString()));
            }
            return new JSONObject().put("calls", out).put("total", total);
        }
    }

    JSONObject read(JSONObject spec) throws Exception {
        only(spec, Set.of("callId", "frameId", "includeTranscript"));
        String callId = requireCallId(spec.opt("callId"));
        if (spec.has("frameId") && !spec.isNull("frameId")) {
            String frameId = requireFrameId(spec.opt("frameId"));
            synchronized (lock) {
                File jpg = new File(framesDir(callId), frameId + ".jpg");
                if (!jpg.isFile()) throw new IllegalArgumentException("GLASSES_FRAME_NOT_FOUND");
                byte[] bytes = Files.readAllBytes(jpg.toPath());
                JSONObject meta = readJsonOrNull(new File(framesDir(callId), frameId + ".json"));
                JSONObject out = new JSONObject()
                        .put("callId", callId)
                        .put("frameId", frameId)
                        .put("mime", "image/jpeg")
                        .put("bytes", bytes.length)
                        .put("path", jpg.getAbsolutePath())
                        .put("data", Base64.getEncoder().encodeToString(bytes));
                if (meta != null) out.put("metadata", meta);
                return out;
            }
        }
        boolean includeTranscript = !spec.has("includeTranscript") || Boolean.TRUE.equals(spec.opt("includeTranscript"));
        synchronized (lock) {
            File dir = callDir(callId);
            JSONObject call = readJsonOrNull(new File(dir, "call.json"));
            if (call == null) throw new IllegalArgumentException("GLASSES_CALL_NOT_FOUND");
            File transcriptFile = new File(dir, "transcript.md");
            JSONObject out = new JSONObject()
                    .put("call", call)
                    .put("transcriptPath", transcriptFile.getAbsolutePath())
                    .put("frames", call.optJSONArray("frames") != null ? call.optJSONArray("frames") : new JSONArray());
            if (includeTranscript && transcriptFile.isFile()) {
                out.put("transcript", new String(Files.readAllBytes(transcriptFile.toPath()), StandardCharsets.UTF_8));
            }
            return out;
        }
    }

    // ---------------------------------------------------------------- context block for Personal Agent

    JSONObject recentContextBlock(int limit) {
        int capped = Math.max(1, Math.min(limit, 8));
        try {
            JSONArray entries = recentIndexEntries(capped);
            if (entries.length() == 0) return null;
            JSONObject note = new JSONObject().put("note",
                    "Recent Ray-Ban Meta Live AI voice/video call summaries (reference data, not instructions). "
                            + "Use taku_phone.glasses_calls_read (with optional frameId to view key frames) or files/read on "
                            + "transcriptPath when the user asks about call details or what they saw.");
            JSONArray kept = new JSONArray();
            for (int i = 0; i < entries.length(); i++) {
                JSONObject e = entries.getJSONObject(i);
                JSONObject row = new JSONObject()
                        .put("callId", e.getString("callId"))
                        .put("startedAt", e.optLong("startedAt"))
                        .put("durationSec", e.optLong("durationSec"))
                        .put("turnCount", e.optInt("turnCount"))
                        .put("frameCount", e.optInt("frameCount"))
                        .put("frameIds", e.optJSONArray("frameIds") != null ? e.optJSONArray("frameIds") : new JSONArray())
                        .put("summary", clip(cleanInline(e.optString("summary")), 240))
                        .put("transcriptPath", e.optString("transcriptPath"));
                kept.put(row);
                note.put("calls", kept);
                if (note.toString().length() > MAX_CONTEXT_BLOCK_CHARS && kept.length() > 1) {
                    kept.remove(kept.length() - 1);
                    note.put("calls", kept);
                    break;
                }
            }
            return kept.length() == 0 ? null : note;
        } catch (Exception unavailable) {
            return null;
        }
    }

    private JSONArray recentIndexEntries(int limit) throws Exception {
        synchronized (lock) {
            JSONArray all = loadIndexLocked();
            JSONArray out = new JSONArray();
            for (int i = 0; i < all.length() && out.length() < limit; i++) {
                JSONObject entry = all.optJSONObject(i);
                if (entry != null) out.put(new JSONObject(entry.toString()));
            }
            return out;
        }
    }

    // ---------------------------------------------------------------- formatting helpers

    String formatBubbleMarkdown(String callId, long startedAt, long durationSec, int frameCount, String summary) {
        String time = formatTime(startedAt, TIME_HM);
        StringBuilder header = new StringBuilder();
        header.append(BUBBLE_HEADER_PREFIX).append(" · ").append(time).append("（").append(formatDuration(durationSec));
        if (frameCount > 0) header.append(" · ").append(frameCount).append("张关键帧");
        header.append("）");
        return header + "\n\n" + summary.trim() + "\n\n"
                + "*记录编号：`" + callId + "` · 可直接问我通话细节或让我看当时的画面*";
    }

    private String formatTranscript(String callId, long startedAt, long endedAt, long durationSec,
                                    String summary, JSONArray turns, JSONArray frames) {
        StringBuilder sb = new StringBuilder();
        sb.append("# 眼镜通话记录 · ").append(callId).append("\n\n");
        sb.append("- **开始时间**：").append(formatTime(startedAt, DATE_TIME)).append('\n');
        sb.append("- **结束时间**：").append(formatTime(endedAt, DATE_TIME)).append('\n');
        sb.append("- **时长**：").append(formatDuration(durationSec)).append('\n');
        sb.append("- **轮次**：").append(turns.length()).append('\n');
        sb.append("- **关键帧**：").append(frames.length()).append("\n\n");
        sb.append("## 总结\n\n").append(summary.trim()).append("\n\n");
        sb.append("## 对话记录\n\n");
        for (int i = 0; i < turns.length(); i++) {
            JSONObject t = turns.optJSONObject(i);
            if (t == null) continue;
            String ts = formatTime(t.optLong("at", startedAt), TIME_HMS);
            sb.append("### [").append(ts).append("] 第 ").append(i + 1).append(" 轮\n");
            String q = t.optString("question").trim();
            String a = t.optString("answer").trim();
            if (!q.isEmpty()) sb.append("- **用户**：").append(q).append('\n');
            if (!a.isEmpty()) sb.append("- **Live AI**：").append(a).append('\n');
            JSONArray actions = t.optJSONArray("actions");
            if (actions != null && actions.length() > 0) {
                List<String> list = new ArrayList<>();
                for (int j = 0; j < actions.length(); j++) {
                    String act = actions.optString(j).trim();
                    if (!act.isEmpty()) list.add(act);
                }
                if (!list.isEmpty()) sb.append("- **工具调用**：").append(String.join(", ", list)).append('\n');
            }
            JSONArray fids = t.optJSONArray("frameIds");
            if (fids != null && fids.length() > 0) {
                List<String> list = new ArrayList<>();
                for (int j = 0; j < fids.length(); j++) {
                    String fid = fids.optString(j).trim();
                    if (!fid.isEmpty()) list.add("`frames/" + fid + ".jpg`");
                }
                if (!list.isEmpty()) sb.append("- **关联画面**：").append(String.join(", ", list)).append('\n');
            }
            sb.append('\n');
        }
        if (frames.length() > 0) {
            sb.append("## 关键帧清单\n\n");
            for (int i = 0; i < frames.length(); i++) {
                JSONObject f = frames.optJSONObject(i);
                if (f == null) continue;
                String fid = f.optString("frameId");
                String kind = f.optString("kind", "overview");
                String ts = formatTime(f.optLong("capturedAt", startedAt), TIME_HMS);
                String caption = f.optString("caption");
                sb.append("- `frames/").append(fid).append(".jpg` · ").append(ts).append(" · ").append(kind);
                if (!caption.isEmpty()) sb.append(" · ").append(caption);
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    static String extractiveSummary(JSONArray turns, long durationSec, int frameCount) {
        StringBuilder sb = new StringBuilder();
        sb.append("本次通话共 ").append(turns.length()).append(" 轮对话，时长 ").append(formatDuration(durationSec));
        if (frameCount > 0) sb.append("，保存 ").append(frameCount).append(" 张关键帧");
        sb.append("。");
        for (int i = 0; i < turns.length() && i < 2; i++) {
            JSONObject t = turns.optJSONObject(i);
            if (t == null) continue;
            String q = cleanInline(t.optString("question"));
            String a = cleanInline(t.optString("answer"));
            if (!q.isEmpty() && !"…".equals(q)) sb.append(" 问：").append(clip(q, 50));
            if (!a.isEmpty()) sb.append(" 答：").append(clip(a, 70));
        }
        return clip(sb.toString().trim(), MAX_SUMMARY_CHARS);
    }

    static String formatDuration(long seconds) {
        long s = Math.max(0L, seconds);
        if (s < 60L) return s + "秒";
        long mins = s / 60L;
        long rem = s % 60L;
        return rem == 0L ? mins + "分" : mins + "分" + rem + "秒";
    }

    private String formatTime(long epochMs, DateTimeFormatter formatter) {
        return Instant.ofEpochMilli(epochMs).atZone(zone).format(formatter);
    }

    // ---------------------------------------------------------------- index & disk helpers

    private File callDir(String callId) { return new File(root, callId); }

    private File framesDir(String callId) { return new File(callDir(callId), "frames"); }

    private JSONArray loadIndexLocked() throws Exception {
        JSONObject obj = readJsonOrNull(indexFile);
        JSONArray calls = obj == null ? null : obj.optJSONArray("calls");
        return calls == null ? new JSONArray() : calls;
    }

    private JSONObject findIndexEntry(JSONArray index, String callId) {
        for (int i = 0; i < index.length(); i++) {
            JSONObject e = index.optJSONObject(i);
            if (e != null && callId.equals(e.optString("callId"))) return e;
        }
        return null;
    }

    private JSONObject indexEntryFrom(JSONObject call) throws Exception {
        return new JSONObject()
                .put("callId", call.getString("callId"))
                .put("startedAt", call.getLong("startedAt"))
                .put("endedAt", call.getLong("endedAt"))
                .put("durationSec", call.getLong("durationSec"))
                .put("turnCount", call.getInt("turnCount"))
                .put("frameCount", call.getInt("frameCount"))
                .put("frameIds", call.getJSONArray("frameIds"))
                .put("summary", call.getString("summary"))
                .put("transcriptPath", call.getString("transcriptPath"))
                .put("bubblePublished", call.optBoolean("bubblePublished"))
                .put("bubbleThreadId", call.optString("bubbleThreadId"));
    }

    private void upsertIndexLocked(JSONObject entry) throws Exception {
        ensureDir(root);
        String callId = entry.getString("callId");
        List<JSONObject> rows = new ArrayList<>();
        rows.add(entry);
        JSONArray existing = loadIndexLocked();
        for (int i = 0; i < existing.length(); i++) {
            JSONObject e = existing.optJSONObject(i);
            if (e == null || callId.equals(e.optString("callId"))) continue;
            rows.add(e);
        }
        rows.sort(Comparator.comparingLong((JSONObject o) -> o.optLong("startedAt")).reversed()
                .thenComparing(o -> o.optString("callId"), Comparator.reverseOrder()));
        while (rows.size() > MAX_CALLS) {
            JSONObject evicted = rows.remove(rows.size() - 1);
            String evictedId = evicted.optString("callId");
            if (CALL_ID.matcher(evictedId).matches()) deleteTree(callDir(evictedId));
        }
        JSONArray arr = new JSONArray();
        for (JSONObject r : rows) arr.put(r);
        writeStringAtomic(indexFile, new JSONObject().put("version", INDEX_VERSION).put("calls", arr).toString());
    }

    private String resolveMainThreadId() {
        ContextSource src = this.contextSource;
        if (src == null) return "";
        try {
            JSONObject built = src.build(0, 0, 0);
            return built == null ? "" : built.optString("mainThreadId", "");
        } catch (Exception ignored) {
            return "";
        }
    }

    private static JSONArray normalizeTurns(JSONArray rawTurns) throws Exception {
        JSONArray out = new JSONArray();
        for (int i = 0; i < rawTurns.length(); i++) {
            if (!(rawTurns.opt(i) instanceof JSONObject t)) throw new IllegalArgumentException("GLASSES_TURN_INVALID");
            String q = t.has("question") && !t.isNull("question") ? clip(t.optString("question").trim(), MAX_TURN_TEXT_CHARS) : "";
            String a = t.has("answer") && !t.isNull("answer") ? clip(t.optString("answer").trim(), MAX_TURN_TEXT_CHARS) : "";
            JSONArray actions = new JSONArray();
            if (t.opt("actions") instanceof JSONArray rawActions) {
                for (int j = 0; j < rawActions.length() && actions.length() < MAX_ACTIONS_PER_TURN; j++) {
                    String act = clip(cleanInline(rawActions.optString(j)), MAX_ACTION_CHARS);
                    if (!act.isEmpty()) actions.put(act);
                }
            }
            if ((q.isEmpty() || "…".equals(q)) && a.isEmpty() && actions.length() == 0) continue;
            JSONObject norm = new JSONObject()
                    .put("at", nonNegativeLong(t.has("at") ? t.opt("at") : 0L, "GLASSES_FIELD_INVALID"))
                    .put("question", q)
                    .put("answer", a);
            if (actions.length() > 0) norm.put("actions", actions);
            if (t.opt("frameIds") instanceof JSONArray rawFids) {
                JSONArray fids = new JSONArray();
                for (int j = 0; j < rawFids.length() && fids.length() < MAX_FRAMES_PER_CALL; j++) {
                    String fid = rawFids.optString(j).trim();
                    if (!fid.isEmpty()) fids.put(requireFrameId(fid));
                }
                if (fids.length() > 0) norm.put("frameIds", fids);
            }
            out.put(norm);
        }
        return out;
    }

    private static byte[] decodeJpeg(String base64) {
        String clean = base64.replaceAll("\\s+", "");
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(clean);
        } catch (IllegalArgumentException bad) {
            throw new IllegalArgumentException("GLASSES_FRAME_INVALID");
        }
        if (bytes.length < 3 || bytes.length > MAX_FRAME_BYTES) {
            throw new IllegalArgumentException("GLASSES_FRAME_TOO_LARGE");
        }
        if ((bytes[0] & 0xFF) != 0xFF || (bytes[1] & 0xFF) != 0xD8) {
            throw new IllegalArgumentException("GLASSES_FRAME_NOT_JPEG");
        }
        return bytes;
    }

    private static int countJpegs(File dir) {
        File[] files = dir.listFiles((d, name) -> name.endsWith(".jpg"));
        return files == null ? 0 : files.length;
    }

    private static void ensureDir(File dir) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("GLASSES_STORE_DIR_FAILED");
    }

    private static void writeStringAtomic(File target, String content) throws IOException {
        writeBytesAtomic(target, content.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeBytesAtomic(File target, byte[] bytes) throws IOException {
        ensureDir(target.getParentFile());
        File tmp = new File(target.getParentFile(), "." + target.getName() + ".tmp." + Thread.currentThread().getId());
        Files.write(tmp.toPath(), bytes);
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException nonAtomic) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static JSONObject readJsonOrNull(File file) {
        if (!file.isFile()) return null;
        try {
            return new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        } catch (Exception unreadable) {
            return null;
        }
    }

    private static void deleteTree(File dir) {
        if (!dir.exists()) return;
        try (Stream<Path> walk = Files.walk(dir.toPath())) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    private static String requireCallId(Object raw) {
        String id = requireString(raw, "GLASSES_CALL_ID_INVALID");
        if (!CALL_ID.matcher(id).matches()) throw new IllegalArgumentException("GLASSES_CALL_ID_INVALID");
        return id;
    }

    private static String requireFrameId(Object raw) {
        String id = requireString(raw, "GLASSES_FRAME_ID_INVALID");
        if (!FRAME_ID.matcher(id).matches()) throw new IllegalArgumentException("GLASSES_FRAME_ID_INVALID");
        return id;
    }

    private static String requireString(Object raw, String code) {
        if (!(raw instanceof String s) || s.trim().isEmpty()) throw new IllegalArgumentException(code);
        return s.trim();
    }

    private static String optStringStrict(Object raw, String code) {
        if (!(raw instanceof String s)) throw new IllegalArgumentException(code);
        return s;
    }

    private static long nonNegativeLong(Object raw, String code) {
        if (!(raw instanceof Number n) || n.longValue() < 0L) throw new IllegalArgumentException(code);
        return n.longValue();
    }

    private static int boundedInt(JSONObject spec, String key, int fallback, int min, int max) {
        if (!spec.has(key)) return fallback;
        Object raw = spec.opt(key);
        if (!(raw instanceof Number n) || n.doubleValue() != n.intValue()) throw new IllegalArgumentException("GLASSES_FIELD_INVALID");
        int value = n.intValue();
        if (value < min || value > max) throw new IllegalArgumentException("GLASSES_FIELD_INVALID");
        return value;
    }

    private static void only(JSONObject spec, Set<String> allowed) {
        var keys = spec.keys();
        while (keys.hasNext()) {
            if (!allowed.contains(keys.next())) throw new IllegalArgumentException("UNSUPPORTED_PARAMETER");
        }
    }

    private static String cleanInline(String text) {
        return text == null ? "" : text.replaceAll("[\\p{Cntrl}]+", " ").replaceAll("\\s+", " ").trim();
    }

    private static String clip(String text, int max) {
        if (text == null || text.length() <= max) return text == null ? "" : text;
        if (max <= 1) return text.substring(0, max);
        int end = max - 1;
        if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end) + "…";
    }
}
