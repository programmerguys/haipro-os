// SPDX-License-Identifier: Apache-2.0
import com.haipro.live.policy.FsmMachine;
import com.haipro.live.policy.FsmObserver;
import com.haipro.live.policy.PolicySlot;
import com.haipro.live.policy.PolicyTrace;
import java.util.ArrayList;
import java.util.List;

/**
 * The FsmMachine + an ime-focus table behind the same eight methods and the same log format as
 * {@code ImeFocusProxyTest} ("grant", "revoke", "hide", "report=true|false"), so the Kotlin tests transliterate
 * line by line.
 */
final class ImeHarness implements ImeModel {
    final List<String> log = new ArrayList<>();
    final FsmMachine machine;

    ImeHarness(PolicySlot slot) {
        this(slot, null, null);
    }

    ImeHarness(PolicySlot slot, FsmObserver observer, PolicyTrace trace) {
        machine = new FsmMachine(slot, (op, arg) -> log.add(entry(op, arg)), observer, trace);
    }

    static String entry(String op, long arg) {
        switch (op) {
            case "grantEmbeddedFocus": return "grant";
            case "revokeEmbeddedFocus": return "revoke";
            case "hideIme": return "hide";
            case "reportImeShown": return "report=" + (arg != 0);
            default: throw new AssertionError("unknown op " + op);
        }
    }

    @Override public List<String> log() { return log; }
    @Override public String state() { return machine.state(); }
    @Override public void onRemoteImeRequest(boolean show) { machine.dispatch("remoteImeRequest", show ? 1 : 0); }
    @Override public void onImeInsets(boolean visible) { machine.dispatch("imeInsets", visible ? 1 : 0); }
    @Override public void onHostWindowFocus(boolean focused) { machine.dispatch("hostWindowFocus", focused ? 1 : 0); }
    @Override public void onHostAttached(boolean windowHasFocus) { machine.dispatch("hostAttached", windowHasFocus ? 1 : 0); }
    @Override public void onHostDetached() { machine.dispatch("hostDetached", 0); }
    @Override public void onHostActive(boolean active) { machine.dispatch("hostActive", active ? 1 : 0); }
    @Override public void onShellVisible(boolean visible) { machine.dispatch("shellVisible", visible ? 1 : 0); }
    @Override public void onSurfaceLost() { machine.dispatch("surfaceLost", 0); }
}
