package org.agentos.assistant;

import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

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

    /**
     * Families this provider answers itself (or through the RPC/system-AI bridges). A method in one of them is never
     * forwarded to the broker, so a typo stays {@code UNKNOWN_METHOD} instead of reaching another component.
     */
    private static final Set<String> LOCAL_FAMILIES = Set.of(
            "composer", "capture", "accounts", "requests", "dining", "workspaces", "panels", "events", "card-view",
            "matter", "reply", "skills", "plugin", "config", "mcpServerStatus", "account", "reactions", "thread", "jev");
    /** Single local methods inside an otherwise forwarded family. */
    private static final Set<String> LOCAL_METHODS = Set.of("sessions/removals");
    /**
     * HaiPro families an owner may grant to a third-party app ({@code taku.root}); they were reviewed one by one when
     * they were opened here. Every other forwarded family is for the on-device Agent itself: see {@link #trustedCallerOnly}.
     */
    private static final Set<String> GRANTABLE_HAIPRO_FAMILIES = Set.of(
            "workitems", "heartbeat", "remote", "delegate", "assets", "brief", "daily", "ota", "ambient", "inkboard",
            "pulse", "goals", "projects", "artifacts", "github", "sessions", "screen");
    private static final Set<String> GRANTABLE_HAIPRO_METHODS = Set.of(
            "files/read",
            "glasses/context", "glasses/calls/add_frame", "glasses/calls/record",
            "glasses/calls/list", "glasses/calls/read");
    /**
     * Broker actions no open-access caller may reach, Agent included. {@code rollback/raise} lifts an anti-downgrade
     * floor for good (no action lowers it), so one wrong index would lock a component out of every older build;
     * the Mac's deploy tools raise it through the root client instead.
     */
    public static final Set<String> NOT_EXPOSED = Set.of("rollback/raise");
    /**
     * Forwarded actions that carry a whole source file or module (a liveui file is up to 512 KB): they get a larger
     * request budget than the gateway's 48 000 characters. The broker still enforces its own per-file limits.
     */
    public static final Set<String> SOURCE_WRITES = Set.of("liveui/write", "hotpatch/apply", "evolve/commit", "policy/put");
    /** {@code family/action[/sub…]}: lower-case segments, the same shape the broker's action names have. */
    private static final Pattern ACTION = Pattern.compile("[a-z][a-z0-9_-]{0,39}(/[a-z][a-z0-9_-]{0,39}){1,4}");

    private AgentOpenAccessPolicy() {}

    private static String family(String method) {
        int slash = method.indexOf('/');
        return slash < 0 ? method : method.substring(0, slash);
    }

    /**
     * Whether {@code method} goes to the broker's {@code haipro} op as it is. Any well-formed {@code family/action} that
     * this provider does not answer itself does, so a new broker family (liveui/*, evolve/*, …) needs no change here;
     * the broker refuses an action it does not know ({@code HAIPRO_ACTION_INVALID}) and checks every argument.
     */
    public static boolean forwardsToHaipro(String method) {
        return method != null && ACTION.matcher(method).matches() && !LOCAL_METHODS.contains(method)
                && !LOCAL_FAMILIES.contains(family(method)) && !NOT_EXPOSED.contains(method);
    }

    /**
     * A forwarded action outside the reviewed families: the on-device Agent (root, system, shell) and trusted
     * platform components only. An owner's {@code taku.root} grant to an ordinary app does not reach it, because
     * these families rewrite the running system (UI code, policy tables, system APKs).
     */
    public static boolean trustedCallerOnly(String method) {
        return forwardsToHaipro(method) && !GRANTABLE_HAIPRO_FAMILIES.contains(family(method))
                && !GRANTABLE_HAIPRO_METHODS.contains(method);
    }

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
                // HaiPro: Ray-Ban Meta glasses context, call archives and control (control actions remain trustedCallerOnly).
                || method.startsWith("glasses/")
                // HaiPro: runtime engine switch (agy vs local T3 Engine).
                || method.startsWith("engine/");
        return ROOT_METHODS.contains(method) || sensitiveFamily && !CONTROL_READS.contains(method)
                || NOT_EXPOSED.contains(method) || trustedCallerOnly(method)
                ? "taku.root" : "taku.control";
    }

    public static String denial(String method, Predicate<String> allowed) {
        return denial(method, allowed, false);
    }

    /**
     * {@link #denial(String, Predicate)} with the caller's standing: {@code trustedCaller} is root/system/shell or a
     * trusted platform component ({@code AppPermissionCatalog.isTrustedSubject} for {@code taku.root}).
     */
    public static String denial(String method, Predicate<String> allowed, boolean trustedCaller) {
        if (NOT_EXPOSED.contains(method)) return "PERMISSION_DENIED";
        if (trustedCallerOnly(method) && !trustedCaller) return "PERMISSION_DENIED";
        return allowed.test(requiredScope(method)) ? null : "PERMISSION_DENIED";
    }

    /** {@link #denialReason(String, String)}, plus the two refusals no grant can lift. */
    public static String denialReason(String method, boolean trustedCaller, String by, String mode) {
        if (NOT_EXPOSED.contains(method)) return "NOT_EXPOSED";
        if (trustedCallerOnly(method) && !trustedCaller) return "TRUSTED_CALLER_ONLY";
        return denialReason(by, mode);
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
