package org.agentos.lab;

import java.util.function.Predicate;
import org.agentos.assistant.AgentOpenAccessPolicy;

/**
 * The open-access provider forwards every well-formed {@code family/action} it does not answer itself to the broker's
 * {@code haipro} op, so a new broker family needs no provider change. Families outside the reviewed, owner-grantable
 * set answer the on-device Agent and trusted platform components only.
 */
public final class OpenAccessHaiproForwardTest {
    private static final Predicate<String> ROOT_GRANT = "taku.root"::equals, CONTROL_GRANT = "taku.control"::equals,
            ANY = scope -> true, NONE = scope -> false;

    public static void main(String[] args) {
        forwardsEveryLiveFamilyAndTomorrowsOne();
        everyBrokerActionIsReachable();
        refusesMalformedAndLocalMethods();
        liveFamiliesAnswerTrustedCallersOnly();
        reviewedFamiliesKeepTheirGrants();
        destructiveActionsAreNotExposed();
        for (String m : AgentOpenAccessPolicy.SOURCE_WRITES)
            check(AgentOpenAccessPolicy.forwardsToHaipro(m) && AgentOpenAccessPolicy.trustedCallerOnly(m),
                    "a large-request action is an Agent-only forward: " + m);
        System.out.println("OpenAccessHaiproForwardTest: ok");
    }

    private static void forwardsEveryLiveFamilyAndTomorrowsOne() {
        for (String m : new String[]{"liveui/status", "liveui/list", "liveui/read", "liveui/write", "liveui/apply",
                "liveui/revert", "liveui/kit/install", "liveui/history", "liveui/undo", "liveui/checkout", "liveui/tag",
                "liveui/export", "evolve/undo", "evolve/clean", "evolve/status", "hotpatch/status",
                "hotpatch/apply", "policy/put", "shell/cut", "state/get", "fusion/status", "fusion/task/list",
                "engine/status", "bundles/status", "rollback/get", "projects/trigger-event", "foo/bar", "foo/bar-baz/qux2"})
            check(AgentOpenAccessPolicy.forwardsToHaipro(m), "forwards to haipro: " + m);
        // Zero regression: what the old prefix list forwarded still goes to the broker.
        for (String m : new String[]{"workitems/list", "workitems/add", "heartbeat/status", "remote/dispatch",
                "remote/connect/identity", "remote/events/poll", "delegate/start", "assets/facts/list", "brief/context",
                "daily/front", "ota/check", "ota/apply", "ambient/main-thread", "inkboard/save", "pulse/get", "goals/add",
                "projects/list", "artifacts/publish", "files/read", "github/token/set", "sessions/list", "sessions/send",
                "screen/click"})
            check(AgentOpenAccessPolicy.forwardsToHaipro(m), "still forwards: " + m);
    }

    private static void everyBrokerActionIsReachable() {
        for (String action : HaiproControl.ACTIONS) {
            if (action.indexOf('/') < 0) continue; // `invoke` is its own op, not a family/action
            boolean exposed = !AgentOpenAccessPolicy.NOT_EXPOSED.contains(action);
            check(AgentOpenAccessPolicy.forwardsToHaipro(action) == exposed, "broker action reachability: " + action);
        }
    }

    private static void refusesMalformedAndLocalMethods() {
        for (String m : new String[]{null, "", "liveui", "liveui/", "/liveui", "liveui//status", "LiveUI/status",
                "liveui/Status", "liveui/status ", " liveui/status", "liveui/../evolve", "liveui/status?x=1", "liveui/st atus",
                "liveui\n/status", "1foo/bar", "foo/-bar", "a/b/c/d/e/f", "invoke", "manageAssistant", "readTaskDetail", "interrupt"})
            check(!AgentOpenAccessPolicy.forwardsToHaipro(m), "malformed stays local (UNKNOWN_METHOD): " + m);
        // Families the provider answers itself are never shadowed by the broker, not even an unknown action in them.
        for (String m : new String[]{"composer/read", "composer/submit", "capture/read", "accounts/read", "requests/list",
                "dining/poll/create", "workspaces/list", "panels/get", "events/list", "card-view/read", "matter/read",
                "reply/read", "skills/read", "plugin/list", "config/value/write", "account/status", "account/usage/read",
                "reactions/set", "thread/usage", "thread/step", "jev/status", "sessions/removals", "composer/futureThing"})
            check(!AgentOpenAccessPolicy.forwardsToHaipro(m), "answered locally: " + m);
    }

    private static void liveFamiliesAnswerTrustedCallersOnly() {
        for (String m : new String[]{"liveui/status", "liveui/apply", "liveui/write", "liveui/undo", "liveui/checkout",
                "liveui/tag", "liveui/export", "liveui/history", "evolve/undo", "hotpatch/status",
                "policy/put", "shell/cut", "fusion/status", "engine/set", "foo/bar",
                "glasses/status", "glasses/describe", "glasses/speak", "glasses/stop", "glasses/inject_live", "glasses/capture_frame",
                "glasses/notify_call", "glasses/start_live_call", "glasses/dispatch", "glasses/alert/clear"}) {
            check(AgentOpenAccessPolicy.trustedCallerOnly(m), "trusted callers only: " + m);
            check("taku.root".equals(AgentOpenAccessPolicy.requiredScope(m)), "needs root scope: " + m);
            // The on-device Agent (root/system/shell) and trusted platform components pass.
            check(AgentOpenAccessPolicy.denial(m, ROOT_GRANT, true) == null, "agent reaches " + m);
            // An ordinary app is refused even with an owner's taku.root grant, and is told why.
            check("PERMISSION_DENIED".equals(AgentOpenAccessPolicy.denial(m, ANY, false)), "granted app refused: " + m);
            check("TRUSTED_CALLER_ONLY".equals(AgentOpenAccessPolicy.denialReason(m, false, "manual:allow", "ask")),
                    "reason for " + m);
            check("PERMISSION_DENIED".equals(AgentOpenAccessPolicy.denial(m, CONTROL_GRANT, false)), "control app refused: " + m);
            check("PERMISSION_DENIED".equals(AgentOpenAccessPolicy.denial(m, NONE, false)), "unknown app refused: " + m);
            // Trusted standing never bypasses the store's verdict itself (fail closed if the scope check fails).
            check("PERMISSION_DENIED".equals(AgentOpenAccessPolicy.denial(m, NONE, true)), "fail closed: " + m);
        }
    }

    private static void reviewedFamiliesKeepTheirGrants() {
        for (String m : new String[]{"workitems/list", "ota/apply", "remote/dispatch", "sessions/read", "files/read",
                "assets/soul/get", "screen/click", "github/status",
                "glasses/context", "glasses/calls/add_frame", "glasses/calls/record",
                "glasses/calls/list", "glasses/calls/read"}) {
            check(!AgentOpenAccessPolicy.trustedCallerOnly(m), "owner-grantable as before: " + m);
            check("taku.root".equals(AgentOpenAccessPolicy.requiredScope(m)), "root scope as before: " + m);
            check(AgentOpenAccessPolicy.denial(m, ROOT_GRANT, false) == null, "granted app still reaches " + m);
            check("PERMISSION_DENIED".equals(AgentOpenAccessPolicy.denial(m, CONTROL_GRANT, false)), "control-only refused: " + m);
        }
        for (String m : new String[]{"panels/get", "reactions/set", "composer/read", "skills/read"})
            check(AgentOpenAccessPolicy.denial(m, CONTROL_GRANT, false) == null, "control reads unchanged: " + m);
    }

    private static void destructiveActionsAreNotExposed() {
        check(!AgentOpenAccessPolicy.forwardsToHaipro("rollback/raise"), "rollback/raise is not forwarded");
        check("PERMISSION_DENIED".equals(AgentOpenAccessPolicy.denial("rollback/raise", ANY, true)), "not even for the Agent");
        check("NOT_EXPOSED".equals(AgentOpenAccessPolicy.denialReason("rollback/raise", true, "trusted", "")), "reason");
    }

    private static void check(boolean cond, String msg) { if (!cond) throw new AssertionError(msg); }
}
