// SPDX-License-Identifier: Apache-2.0
import java.util.List;

/** The public surface of {@code ImeFocusProxy}: eight events, a state and the port log. */
interface ImeModel {
    List<String> log();
    String state();
    void onRemoteImeRequest(boolean show);
    void onImeInsets(boolean visible);
    void onHostWindowFocus(boolean focused);
    void onHostAttached(boolean windowHasFocus);
    void onHostDetached();
    void onHostActive(boolean active);
    void onShellVisible(boolean visible);
    void onSurfaceLost();
}
