package org.agentos.lab;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

/**
 * The OTA self-check of a freshly swapped Broker: one real `haipro` / `ota/status` request through its own
 * native socket ({@link NativeBridge#SOCKET}). It passes only when the listener accepted the connection,
 * authorized the caller, routed the op to {@link HaiproControl} and answered {@code ok}. Android only; host
 * tests give {@link OtaUpdateManager} their own probe.
 */
final class OtaNativeHealth {
    private OtaNativeHealth() {}

    static boolean check() throws Exception {
        try (LocalSocket socket = new LocalSocket()) {
            socket.connect(new LocalSocketAddress(NativeBridge.SOCKET, LocalSocketAddress.Namespace.ABSTRACT));
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            out.write(new JSONObject().put("op", "haipro").put("action", "ota/status").toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
            socket.shutdownOutput();
            InputStream in = socket.getInputStream();
            JSONObject answer = new JSONObject(NativeBridge.read(in, 1 << 20));
            return answer.optBoolean("ok") && answer.optJSONObject("result") != null && answer.getJSONObject("result").has("state");
        }
    }
}
