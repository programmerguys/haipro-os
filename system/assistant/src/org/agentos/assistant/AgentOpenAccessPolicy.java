package org.agentos.assistant;

import java.util.Set;
import java.util.function.Predicate;

/** Scope selection happens before parsing or dispatch and before clearing Binder identity. */
public final class AgentOpenAccessPolicy {
    /** HaiPro conversation desk (looking up and managing the owner's conversations); Surf's own `sessions/*` live on Surf's provider. */
    public static final Set<String> HAIPRO_SESSION_METHODS = Set.of("sessions/list", "sessions/read", "sessions/create",
            "sessions/send", "sessions/stop", "sessions/rename", "sessions/archive", "sessions/unarchive", "sessions/delete");
    private static final Set<String> ROOT_METHODS = Set.of(
            "plugin/install", "plugin/uninstall", "config/value/write", "config/mcpServer/reload",
            // Gate the entire multiplexed endpoint, including future inner operations.
            "manageAssistant", "manageSystemAi", "setSystemAi",
            "bindSystemAiModel", "restoreSystemAi",
            "panels/continue", "matter/dispatch", "sessions/removals",
            "interrupt", "cancelQueued", "readTaskDetail");
    private static final Set<String> CONTROL_READS = Set.of(
            "requests/list", "requests/read", "accounts/read", "accounts/agyRead",
            "composer/read", "composer/receipt", "composer/options/read",
            "skills/read", "skills/community/catalog", "skills/community/detail",
            "skills/community/check-update", "skills/credentials/status");

    private AgentOpenAccessPolicy() {}

    public static String requiredScope(String method) {
        // Draft/option writes can alter a later GUI submission; protect those as well as submit.
        boolean sensitiveFamily = method.startsWith("requests/") || method.startsWith("accounts/")
                || method.startsWith("composer/") || method.startsWith("skills/")
                || method.startsWith("capture/") || method.startsWith("jev/")
                || method.startsWith("dining/poll/")
                // Event bindings can let an event start an agent turn, and buffers hold outside content.
                || method.startsWith("events/")
                // HaiPro: the work-item board, heartbeat autonomy, remote-node dispatch/ingest and delegated Mac work.
                || method.startsWith("workitems/") || method.startsWith("heartbeat/") || method.startsWith("remote/")
                || method.startsWith("delegate/")
                // HaiPro: looking up and managing the owner's conversations (their words, on this phone and their Macs).
                || HAIPRO_SESSION_METHODS.contains(method)
                // HaiPro: the Unified Screen Hub (look at and operate the phone's background screen and opted-in Macs).
                || method.startsWith("screen/")
                // HaiPro: the owner's personal facts, contacts and places and the daily-brief context.
                || method.startsWith("assets/") || method.startsWith("brief/")
                // HaiPro Daily: the owner's private newspaper, what they liked or muted, and the feeds they read.
                || method.startsWith("daily/")
                // HaiPro: the owner's ink boards (explainer boards the Agent drew for them, and their edits).
                || method.startsWith("inkboard/")
                // HaiPro v2.0 Projects: the owner's projects, their isolated conversations and their work.
                || method.startsWith("projects/")
                // HaiPro: signed hot update (check, apply, status and its trust settings).
                || method.startsWith("ota/")
                // HaiPro: ambient perception rules, injected events and the recent-event buffer (other apps' messages).
                || method.startsWith("ambient/")
                // HaiPro: the owner's life pulse (mood, energy, scene, focus) and long-term goals.
                || method.startsWith("pulse/") || method.startsWith("goals/")
                // HaiPro: the phone's GitHub PR/CI watcher and its read-only token (the owner's repositories, private ones too).
                || method.startsWith("github/")
                // HaiPro: durable artifact deliverables and controlled read-only file previews.
                || method.startsWith("artifacts/") || method.equals("files/read")
                // HaiPro: runtime engine switch (agy vs local T3 Engine).
                || method.startsWith("engine/");
        return ROOT_METHODS.contains(method) || sensitiveFamily && !CONTROL_READS.contains(method)
                ? "taku.root" : "taku.control";
    }

    public static String denial(String method, Predicate<String> allowed) {
        return allowed.test(requiredScope(method)) ? null : "PERMISSION_DENIED";
    }

    /**
     * Why a {@code PERMISSION_DENIED} happened, from the permission store's verdict ({@code by}, {@code mode}),
     * as a code the refused app may see and act on. It only describes the caller's own standing; no other app's
     * grant is revealed. {@code BLOCKED}: the App Permission Center is in Block mode, where a per-app grant of
     * this scope does not count until the owner switches to manual approval. {@code DENIED_BY_OWNER}: the
     * owner turned this scope off for the app. {@code NOT_GRANTED}: approval is possible but not given yet.
     * {@code UNVERIFIED}: the caller's identity or the store could not be checked (fails closed).
     */
    public static String denialReason(String by, String mode) {
        String verdict = by == null ? "" : by;
        if (verdict.equals("ambiguous_or_missing_uid") || verdict.startsWith("error:") || verdict.isEmpty()) return "UNVERIFIED";
        if ("deny".equals(mode) || verdict.equals("mode:deny")) return "BLOCKED";
        if (verdict.equals("manual:deny")) return "DENIED_BY_OWNER";
        return "NOT_GRANTED";
    }
}
