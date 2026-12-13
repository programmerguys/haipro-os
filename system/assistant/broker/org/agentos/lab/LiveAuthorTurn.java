// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONArray;
import org.json.JSONObject;

/** Development-only, owner-attested local text turns. The conversation retains its original owner.
 * Never use attachment, invocation, event, bot, panel or queued-steer tasks as code-authoring input. */
final class LiveAuthorTurn {
    private LiveAuthorTurn() {}

    static final String RUNTIME = "liveos-local";
    private static final Set<String> FIELDS = Set.of("id", "createdAt", "conversationId", "prompt",
            "foreground", "screenshot", "composerRequestId", "permissionMode", "includeScreenshot",
            "responseStyle", "model", "effort", "serviceTier", "multiAgentMode", "attachments");
    interface Runner {
        String run(File directory, JSONObject request, String thread, String turnId, BooleanSupplier cancelled) throws Exception;
    }
    private static volatile Runner runner;
    private static byte[] epoch;
    private static final ConcurrentHashMap<String, LiveAuthorTurn.Active> ACTIVE = new ConcurrentHashMap<>();

    private static final class Active {
        final String id = UUID.randomUUID().toString();
        final AtomicBoolean stopped = new AtomicBoolean();
        final File cancel;
        final byte[] permission;
        Active(File directory, byte[] permission) {
            cancel = new File(directory, "cancel");
            this.permission = permission;
        }
        boolean stopped() { return stopped.get() || cancel.exists() || Thread.currentThread().isInterrupted(); }
        synchronized boolean cancel(String turn) {
            if (finished || (!turn.isEmpty() && !id.equals(turn))) return false;
            stopped.set(true);
            return true;
        }
        boolean finished;
        synchronized boolean finish() {
            finished = true;
            return !stopped.get();
        }
    }

    static void install(BooleanSupplier available, Runner run) {
        File key = new File(TaskBroker.ROOT, "local-author.epoch");
        runner = null;
        try {
            if (!"1".equals(System.getProperty("haipro.liveui.localAuthor")) || AgyGemini.installed() || !available.getAsBoolean()) {
                if (Files.isRegularFile(key.toPath(), LinkOption.NOFOLLOW_LINKS)) Files.delete(key.toPath());
                return;
            }
            // TaskBroker.write uses 0640 root:system. Only the Assistant signs a fresh owner
            // submission with this epoch. A broker restart invalidates every older attestation.
            String fresh = UUID.randomUUID().toString();
            TaskBroker.write(key, fresh);
            epoch = fresh.getBytes(StandardCharsets.UTF_8);
            NativeBridge.localAuthorRunning = thread -> !activeTurn(thread).isEmpty();
            NativeBridge.localAuthorRevoke = LiveAuthorTurn::revoke;
            NativeBridge.localAuthorTarget = LiveAuthorTurn::target;
            runner = run;
        } catch (Exception unavailable) {
            System.err.println("Local author disabled: cannot prepare private owner attestation");
        }
    }

    static boolean installed() { return runner != null; }

    /** The queue binding is durable even when the runner, epoch or original engine is gone.
     * A damaged marker still forbids sending the text to another provider. */
    static boolean bound(File directory) {
        return !Files.notExists(new File(directory, "local-author.origin").toPath(), LinkOption.NOFOLLOW_LINKS)
                || !Files.notExists(new File(directory, "local-author.claim").toPath(), LinkOption.NOFOLLOW_LINKS);
    }

    private static boolean target(String thread) {
        if (runner == null || AgyGemini.installed()) return false;
        try {
            return NativeBridge.agySessions.agy(thread) && NativeBridge.agySessions.acpSession(thread).isEmpty()
                    && NativeBridge.agySessions.removal(thread).isEmpty() && !SessionRemovalRuntime.pending(thread)
                    && !T3EngineManager.routedToT3(thread);
        } catch (Exception unavailable) { return false; }
    }

    /** Called only after the queue has selected a local task. Never dispatch another backend,
     * including when its proof disappears between selection and execution on the lane. */
    static void executeBound(File directory, JSONObject request) throws Exception {
        if (new File(directory, "done").exists()) return;
        String thread = request.getString("conversationId");
        String status, detail;
        if (new File(directory, "cancel").exists()) {
            status = "cancelled";
            detail = "Cancelled before execution.";
        } else if (!eligible(directory, request)) {
            status = "failed";
            detail = "This on-device request is no longer authorized. It was not sent to any other runtime.";
        } else if (!DedicatedScreensOnDevice.shared().agentAdmitted(thread)) {
            status = "needs_user";
            detail = "You are using this conversation's background screen. Give control back to Taku, then send again.";
        } else {
            AgyAcpChat.ensureView(thread);
            run(directory, request, thread);
            return;
        }
        TaskBroker.state(directory, request, status, detail);
        CodexAppServer.writePanelCompletion(directory, request, status);
        TaskBroker.write(new File(directory, "done"), status);
    }

    static boolean eligible(File directory, JSONObject request) {
        return authorization(directory, request) != null;
    }

    private static File policy(String thread) {
        return new File(new File(TaskBroker.ROOT, "local-author-policy"), thread);
    }

    private static byte[] version(String thread) throws IOException {
        File file = policy(thread);
        if (!Files.isDirectory(file.getParentFile().toPath(), LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) || file.length() != 36)
            throw new IOException("LOCAL_AUTHOR_REVOKED");
        byte[] value = Files.readAllBytes(file.toPath());
        if (value.length != 36) throw new IOException("LOCAL_AUTHOR_REVOKED");
        return value;
    }

    /** Also fence a native full → ask → full transition between two tool calls. */
    private static void revoke(String thread) {
        if (runner == null || !AgyAcpSessions.validThread(thread)) return;
        cancel(thread, "");
        try { Files.deleteIfExists(policy(thread).toPath()); }
        catch (Exception unavailable) { runner = null; }
    }

    private static boolean queued(File directory, JSONObject request) throws Exception {
        for (String name : new String[]{"done", "cancel", "local-author.claim", "runtime-info.json", "result.txt"})
            if (!Files.notExists(new File(directory, name).toPath(), LinkOption.NOFOLLOW_LINKS)) return false;
        File ready = new File(directory, "ready"), state = new File(directory, "state.json");
        if (!Files.isRegularFile(ready.toPath(), LinkOption.NOFOLLOW_LINKS)
                || ready.length() != 1 || !"1".equals(TaskBroker.read(ready))
                || !Files.isRegularFile(state.toPath(), LinkOption.NOFOLLOW_LINKS) || state.length() > 128_000)
            return false;
        JSONObject queued = new JSONObject(TaskBroker.read(state));
        return "queued".equals(queued.opt("state")) && request.getString("id").equals(queued.opt("id"))
                && request.getString("prompt").equals(queued.opt("prompt"));
    }

    /** An absent native override uses the normal full default only with a current signed
     * full-mode composer snapshot. Never write a new permission while starting this turn. */
    private static boolean permitted(String thread) {
        return "full".equals(NativeBridge.phonePermissions.getOrDefault(thread, "full"))
                && NativeBridge.phonePolicyChanges.keySet().stream().noneMatch(key -> key.startsWith(thread + "\n"));
    }

    @SuppressWarnings("try")
    private static byte[] authorization(File directory, JSONObject request) {
        if (runner == null || AgyGemini.installed()) return null;
        try {
            String thread = request.getString("conversationId");
            String task = request.getString("id");
            if (!AgyAcpSessions.validThread(thread) || !AgyAcpSessions.validThread(request.getString("composerRequestId"))
                    || !task.matches("[0-9]{1,20}") || !directory.equals(new File(TaskBroker.TASKS, task))
                    || !Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)
                    || !"full".equals(request.opt("permissionMode"))
                    || !"Taku Agent".equals(request.opt("foreground"))
                    || !"".equals(request.opt("screenshot")) || request.optBoolean("includeScreenshot")
                    || !(request.opt("prompt") instanceof String) || request.getString("prompt").isBlank()
                    || request.getString("prompt").length() > 16_000) return null;
            for (var it = request.keys(); it.hasNext();) if (!FIELDS.contains(it.next())) return null;
            JSONArray images = request.optJSONArray("attachments");
            if (request.has("attachments") && (images == null || images.length() != 0)) return null;
            if (!queued(directory, request)) return null;
            byte[] permission = version(thread);
            File origin = new File(directory, "local-author.origin");
            File source = new File(directory, "request.json");
            if (!Files.isRegularFile(origin.toPath(), LinkOption.NOFOLLOW_LINKS) || origin.length() != 44
                    || !Files.isRegularFile(source.toPath(), LinkOption.NOFOLLOW_LINKS) || source.length() > 128_000) return null;
            byte[] bytes = Files.readAllBytes(source.toPath());
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(epoch, "HmacSHA256"));
            mac.update(permission);
            if (!MessageDigest.isEqual(mac.doFinal(bytes), Base64.getDecoder().decode(TaskBroker.read(origin)))) return null;
            // Use the same task bytes that were attested, never an altered in-memory request.
            if (!new JSONObject(new String(bytes, StandardCharsets.UTF_8)).toString().equals(request.toString())) return null;
            if (!target(thread) || PhoneSurf.currentUser() != 0) return null;
            try (var ignored = NativeBridge.lock()) {
                JSONObject current = NativeBridge.state.get(thread);
                if (!permitted(thread) || current != null && !current.optString("activeTurnId").isEmpty()) return null;
            }
            return permission;
        } catch (Exception invalid) {
            return null;
        }
    }

    static String activeTurn(String thread) {
        Active active = ACTIVE.get(thread);
        return active == null ? "" : active.id;
    }

    static boolean anyRunning() { return !ACTIVE.isEmpty(); }

    static boolean cancel(String thread, String turn) {
        Active active = ACTIVE.get(thread);
        return active != null && active.cancel(turn);
    }

    /** Check before issuing each operation. Callers also check the original turn's cancellation
     * supplier so a new task in the same conversation can never authorize a late operation. */
    @SuppressWarnings("try")
    static boolean mayWork(String thread) {
        Active active = ACTIVE.get(thread);
        if (active == null || active.stopped()) return false;
        try {
            if (runner == null || !MessageDigest.isEqual(active.permission, version(thread))
                    || !Files.notExists(new File(active.cancel.getParentFile(), "done").toPath(), LinkOption.NOFOLLOW_LINKS)
                    || PhoneSurf.currentUser() != 0 || AgyGemini.installed() || !NativeBridge.agySessions.agy(thread)
                    || !NativeBridge.agySessions.acpSession(thread).isEmpty() || !NativeBridge.agySessions.removal(thread).isEmpty()
                    || T3EngineManager.routedToT3(thread)
                    || SessionRemovalRuntime.pending(thread) || !DedicatedScreensOnDevice.shared().agentAdmitted(thread))
                return false;
            try (var ignored = NativeBridge.lock()) {
                return ACTIVE.get(thread) == active && !active.stopped()
                        && permitted(thread)
                        && NativeBridge.phoneTurnActive(new JSONObject().put("threadId", thread).put("turnId", active.id));
            }
        } catch (Exception unavailable) { return false; }
    }

    private static void emit(String thread, String turn, String method, JSONObject params) throws Exception {
        params.put("threadId", thread);
        if (!params.has("turn")) params.put("turnId", turn);
        JSONObject event = new JSONObject().put("method", method).put("params", params);
        NativeBridge.agyEvent(event);
        AgentViews.event(event);
    }

    private static String failure(Exception error) {
        String code = error.getMessage();
        return code != null && code.matches("[A-Z][A-Z0-9_]{1,95}") ? code : "LOCAL_AUTHOR_FAILED";
    }

    private enum Delivery { NOT_SENT, FAILED_PREVIEW, PENDING, COMMITTED, ROLLED_BACK, UNKNOWN }

    /** A failure code says why a turn stopped, never whether the proposal left the broker.
     * Match the terminal private journal to this turn. A throw during publish can be after
     * the handoff, so only a complete sequence of preview-only attempts proves no send. */
    private static Delivery delivery(File directory, String turn) {
        try {
            var file = new File(directory, "live-author.json").toPath();
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return Delivery.UNKNOWN;
            byte[] bytes;
            try (var stream = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                bytes = stream.readNBytes(65_537);
            }
            if (bytes.length > 65_536) return Delivery.UNKNOWN;
            JSONObject trace = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            if (!"haipro.live-author/1".equals(trace.opt("schema")) || !directory.getName().equals(trace.opt("taskId"))
                    || !turn.equals(trace.opt("turnId")) || !Set.of("failed", "finished").contains(trace.getString("phase")))
                return Delivery.UNKNOWN;
            JSONObject timings = trace.getJSONObject("timings");
            JSONArray calls = timings.getJSONArray("calls"), steps = trace.getJSONArray("steps");
            int previews = 0;
            JSONObject apply = null, result = null;
            for (int i = 0; i < calls.length(); i++) {
                JSONObject call = calls.getJSONObject(i);
                if ("MODEL_REQUEST".equals(call.opt("stage"))) continue;
                if (!"PUBLISH".equals(call.opt("stage")) || !Boolean.TRUE.equals(call.opt("returned")) || apply != null)
                    return Delivery.UNKNOWN;
                if (call.has("apply")) apply = call.getJSONObject("apply");
                else if (call.optJSONObject("preview") != null) previews++;
                else return Delivery.UNKNOWN;
            }
            if (timings.getJSONObject("stagesMs").has("PUBLISH") != (previews > 0 || apply != null))
                return Delivery.UNKNOWN;
            int rejected = 0, privateRejected = 0;
            for (int i = 0; i < steps.length(); i++) {
                JSONObject step = steps.getJSONObject(i);
                if (!"publish".equals(step.getString("tool")) || "repeated".equals(step.opt("state"))) continue;
                if (result != null) return Delivery.UNKNOWN;
                if ("compile_failed".equals(step.opt("state"))) {
                    if (step.optBoolean("privateRejection")) privateRejected++;
                    else rejected++;
                } else result = step;
            }
            if (previews != rejected) return Delivery.UNKNOWN;
            if (apply == null) {
                if (result != null || trace.has("committedBuildId")) return Delivery.UNKNOWN;
                if (privateRejected > 0 && !timings.getJSONObject("stagesMs").has("REPAIR_PREVIEW")) return Delivery.UNKNOWN;
                return previews == 0 && privateRejected == 0 ? Delivery.NOT_SENT : Delivery.FAILED_PREVIEW;
            }
            if (!(apply.opt("deliverMs") instanceof Number elapsed) || !(elapsed.doubleValue() >= 0))
                return Delivery.UNKNOWN;
            if (trace.has("committedBuildId")) {
                String id = trace.getString("committedBuildId");
                if (id.isBlank() || result != null && (!"committed".equals(result.opt("state"))
                        || !id.equals(result.opt("buildId")))) return Delivery.UNKNOWN;
                return Delivery.COMMITTED;
            }
            if (result == null || result.optString("buildId", "").isBlank()) return Delivery.UNKNOWN;
            return switch (result.getString("state")) {
                case "pending" -> Delivery.PENDING;
                case "rolled_back" -> Delivery.ROLLED_BACK;
                default -> Delivery.UNKNOWN;
            };
        } catch (Exception unreadable) { return Delivery.UNKNOWN; }
    }

    /** The ordinary chat banner renders error.message verbatim. Only fixed copy crosses
     * that boundary. The original machine code remains available in state.json. */
    private static JSONObject turnError(String code, Delivery delivery) throws Exception {
        String reason = switch (code) {
            case "LIVE_AUTHOR_CANCELLED" -> "已停止。";
            case "LIVE_AUTHOR_STEP_LIMIT", "LIVE_AUTHOR_LIMIT" -> "本次修改已达步骤上限。";
            case "LIVE_AUTHOR_CONTEXT_LIMIT", "LIVE_AUTHOR_REQUEST_TOO_LARGE" -> "要处理的内容太长。";
            case "LIVE_AUTHOR_GENERATION_LIMIT", "LIVE_AUTHOR_INFERENCE_FAILED", "LIVE_AUTHOR_PROCESS_EXIT",
                    "LIVE_AUTHOR_BAD_RESPONSE" -> "代码生成未完成。";
            case "LIVE_AUTHOR_REPEATED_CALL", "LIVE_AUTHOR_REPEATED_EDIT" -> "重复操作未能解决问题，已停止。";
            case "LIVE_AUTHOR_INVALID_REPAIR", "LIVE_AUTHOR_UNCHANGED_REPAIR", "LIVE_AUTHOR_DUPLICATE_ANCHOR",
                    "LIVE_AUTHOR_REPAIR_NOT_CONFIRMED" -> "代码修复未完成。";
            case "LIVE_UI_PLAN_STALE", "LIVE_UI_WRITE_CONFLICT", "LIVE_UI_OVERLAY_CONFLICT",
                    "HOTPATCH_REV_CONFLICT" -> "版本发生冲突。";
            case "LIVE_AUTHOR_DRAFT_EXISTS" -> "已有未发布的修改，已暂停处理。";
            case "LIVE_AUTHOR_NOT_ADMITTED", "LOCAL_AUTHOR_REVOKED" -> "本次修改的授权已失效。";
            case "LIVE_AUTHOR_TIMEOUT" -> "本次修改超时。";
            case "LIVE_AUTHOR_TYPE_UNAVAILABLE", "LIVE_AUTHOR_TYPE_TIMEOUT" -> "本地类型检查未完成。";
            case "LIVE_AUTHOR_BUSY", "HOTPATCH_INBOX_BUSY" -> "另一项修改仍在处理中。";
            case "LIVE_AUTHOR_UNCONFIRMED", "LIVE_AUTHOR_PENDING", "LIVE_AUTHOR_ROLLED_BACK",
                    "LIVE_AUTHOR_REJECTED", "LIVE_AUTHOR_HOST_UNCONFIRMED", "LIVE_AUTHOR_BASE_UNCONFIRMED" -> "";
            default -> null;
        };
        String notice = switch (delivery) {
            case NOT_SENT -> "这次修改尚未发布。";
            case FAILED_PREVIEW -> "修改未通过编译，没有发布。";
            case PENDING -> "修改已发出，尚未确认生效。请先检查当前版本。";
            case COMMITTED -> "系统已接收新版，请检查当前版本和实际效果。";
            case ROLLED_BACK -> "系统已撤回这次修改，请检查当前版本。";
            case UNKNOWN -> "无法确认这次修改是否生效，请先检查当前版本。";
        };
        return new JSONObject().put("code", reason == null ? "LOCAL_AUTHOR_FAILED" : code)
                .put("message", (reason == null ? "本次修改未完成。" : reason) + notice);
    }

    /** This runs on the existing per-conversation lane. A turn is never retried as an agy request. */
    static void run(File directory, JSONObject request, String thread) throws Exception {
        if (new File(directory, "done").exists()) return;
        byte[] permission = authorization(directory, request);
        if (permission == null || !thread.equals(request.getString("conversationId")))
            throw new IOException("LOCAL_AUTHOR_NOT_AUTHORIZED");
        Active active = new Active(directory, permission);
        if (ACTIVE.putIfAbsent(thread, active) != null) throw new IOException("THREAD_BUSY");
        String turn = active.id;
        String id = request.getString("id");
        String itemId = turn + "-agent-1";
        BooleanSupplier cancelled = () -> active.stopped() || ACTIVE.get(thread) != active;
        String status = "failed";
        String detail = "LOCAL_AUTHOR_FAILED";
        boolean started = false, entered = false;
        JSONObject runtime = new JSONObject();
        try {
            // Claim exactly once before any model or conversation side effect. A crash or
            // another scan cannot convert a partially completed task back into a fresh turn.
            Files.createFile(new File(directory, "local-author.claim").toPath());
            if (!MessageDigest.isEqual(permission, version(thread))) throw new IOException("LOCAL_AUTHOR_REVOKED");
            TaskBroker.write(new File(directory, "runtime-info.json"), runtime.put("taskId", id)
                    .put("threadId", thread).put("conversationId", thread).put("turnId", turn)
                    .put("runtime", RUNTIME).put("model", LiveAuthorModel.NAME).put("modelSha256", LiveAuthorModel.MODEL_SHA)
                    .put("turnStarted", true).put("screenshotAttached", false).toString());
            TaskBroker.state(directory, request, "running", "LiveOS is working on this device.");
            JSONObject user = new JSONObject().put("id", turn + "-user").put("type", "userMessage")
                    .put("content", ComposerInput.text(request.getString("prompt")));
            started = true;
            emit(thread, turn, "turn/started", new JSONObject().put("turn", new JSONObject().put("id", turn)
                    .put("status", "inProgress").put("items", new JSONArray().put(user))));
            if (!mayWork(thread)) active.cancel(turn);
            if (!cancelled.getAsBoolean()) {
                entered = true;
                String text = runner.run(directory, request, thread, turn, cancelled);
                if (text == null || text.isBlank()) throw new IOException("LOCAL_AUTHOR_EMPTY_REPLY");
                if (!mayWork(thread)) active.cancel(turn);
                if (!cancelled.getAsBoolean() && active.finish()) {
                    JSONObject answer = new JSONObject().put("id", itemId).put("type", "agentMessage")
                            .put("phase", JSONObject.NULL).put("text", "");
                    emit(thread, turn, "item/started", new JSONObject().put("item", answer));
                    emit(thread, turn, "item/completed", new JSONObject().put("item", new JSONObject(answer.toString()).put("text", text)));
                    TaskBroker.write(new File(directory, "result.txt"), text);
                    status = "completed";
                    detail = "This on-device turn has ended. See the reply for the results.";
                }
            }
        } catch (Exception error) {
            detail = failure(error);
        } finally {
            try {
                if (!active.finished && cancelled.getAsBoolean()) {
                    status = "interrupted";
                    detail = "Stopped. Completed actions will not be automatically undone.";
                }
                active.finish();
                if (started) {
                    JSONObject done = new JSONObject().put("id", turn).put("status", status).put("items", new JSONArray());
                    if ("failed".equals(status) || "interrupted".equals(status)) {
                        String code = "interrupted".equals(status) ? "LIVE_AUTHOR_CANCELLED" : detail;
                        JSONObject notice = turnError(code, entered ? delivery(directory, turn) : Delivery.NOT_SENT);
                        done.put("error", notice);
                        // Keep state.json's machine message intact. The UI may resume after the
                        // native event was evicted, so persist the exact same fixed notice.
                        if ("failed".equals(status)) {
                            try {
                                runtime.put("localFailure", new JSONObject(notice.toString())
                                        .put("taskId", id).put("threadId", thread).put("turnId", turn));
                                TaskBroker.write(new File(directory, "runtime-info.json"), runtime.toString());
                            } catch (Exception unavailable) { /* the task must still settle */ }
                        }
                    }
                    emit(thread, turn, "turn/completed", new JSONObject().put("turn", done));
                }
            } finally {
                ACTIVE.remove(thread, active);
            }
        }
        String result = "interrupted".equals(status) ? "cancelled" : status;
        TaskBroker.state(directory, request, result, detail);
        CodexAppServer.writePanelCompletion(directory, request, result);
        TaskBroker.write(new File(directory, "done"), result);
    }
}
