// SPDX-License-Identifier: Apache-2.0
import java.util.ArrayList;
import java.util.List;

/**
 * Branch-for-branch Java transliteration of {@code ImeFocusProxy.kt}: {@code post143 = true} is a1b4bdd1 (#143,
 * the built-in table), {@code false} is 0357a667^ (the pre143 fixture). The fuzz test checks the kernel against it
 * on random event sequences; it is test-only and never ships.
 */
final class ImeFocusReference implements ImeModel {
    private final boolean post143;
    final List<String> log = new ArrayList<>();
    private String state = "IDLE";
    private boolean windowFocused = true, shellVisible = false, hostActive = true, handedOff = false;

    ImeFocusReference(boolean post143) {
        this.post143 = post143;
    }

    @Override public List<String> log() { return log; }
    @Override public String state() { return state; }

    @Override public void onRemoteImeRequest(boolean show) {
        if (!show) { release(true); return; }
        if (!state.equals("IDLE")) return;
        if (!windowFocused || !shellVisible || (post143 && !hostActive)) { log.add("report=false"); return; }
        log.add("grant");
        state = "REQUESTED";
    }

    @Override public void onImeInsets(boolean visible) {
        if (visible && state.equals("REQUESTED")) {
            state = "SHOWN";
            log.add("report=true");
        } else if (!visible && state.equals("SHOWN")) {
            log.add("revoke");
            state = "IDLE";
            handedOff = false;
            log.add("report=false");
        }
    }

    @Override public void onHostWindowFocus(boolean focused) {
        if (!post143) {
            windowFocused = focused;
            if (!focused) release(true);
            return;
        }
        if (!state.equals("IDLE")) {
            if (!focused) { handedOff = true; return; }
            if (handedOff) { release(true); return; }
            return;
        }
        windowFocused = focused;
    }

    @Override public void onHostAttached(boolean windowHasFocus) {
        if (!post143) { onHostWindowFocus(windowHasFocus); return; }
        windowFocused = windowHasFocus;
    }

    @Override public void onHostDetached() {
        if (!post143) { onHostWindowFocus(false); return; }
        release(true);
        windowFocused = false;
    }

    @Override public void onHostActive(boolean active) {
        if (!post143) return; // no such method before #143
        hostActive = active;
        if (!active) release(true);
    }

    @Override public void onShellVisible(boolean visible) {
        shellVisible = visible;
        if (!visible) release(true);
    }

    @Override public void onSurfaceLost() { release(false); }

    private void release(boolean reportHidden) {
        if (state.equals("IDLE")) return;
        log.add("revoke");
        log.add("hide");
        state = "IDLE";
        handedOff = false;
        if (reportHidden) log.add("report=false");
    }
}
