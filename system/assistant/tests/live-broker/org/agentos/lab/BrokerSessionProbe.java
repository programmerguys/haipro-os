// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Process;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Test-only companion to BrokerTurnProbe on a fresh emulator. The socket must belong to the running
 * TaskBroker. Never reconnect or replay here. Print no user content. The client separately exercises
 * the real advisory IPC with bounded test facts. No model or turn execution is implied.
 */
public final class BrokerSessionProbe {
    private static void require(boolean ok) throws IOException {
        if (!ok) throw new IOException("PROBE_INVARIANT");
    }

    public static void main(String[] args) throws Exception {
        require(args.length == 3 && "--disposable-avd".equals(args[0]) && Process.myUid() == 0
                && "1".equals(TaskBroker.command("/system/bin/getprop", "ro.kernel.qemu").trim())
                && "ranchu".equals(TaskBroker.command("/system/bin/getprop", "ro.hardware").trim()));
        int pid = Integer.parseInt(args[1]);
        String session = args[2];
        require(session.matches("[0-9a-f-]{36}") && pid > 1
                && Integer.toString(pid).equals(TaskBroker.read(new File(TaskBroker.ROOT, "broker.pid")).trim()));
        try (LocalSocket socket = new LocalSocket()) {
            socket.connect(new LocalSocketAddress("taku-agent-native"));
            require(socket.getPeerCredentials().getPid() == pid && socket.getPeerCredentials().getUid() == 0);
            socket.setSoTimeout(16000);
            JSONObject request = new JSONObject().put("op", "subscribeSession").put("threadId", session);
            socket.getOutputStream().write(request.toString().getBytes(StandardCharsets.UTF_8));
            socket.shutdownOutput();
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String epoch = null;
            long sequence = -1;
            for (String line; (line = reader.readLine()) != null;) {
                JSONObject event = new JSONObject(line);
                require(session.equals(event.getString("threadId")) && SessionEvents.SCHEMA.equals(event.getString("schema")));
                if (epoch == null) {
                    require("session/snapshot".equals(event.getString("method")));
                    epoch = event.getString("brokerEpoch");
                    sequence = event.getLong("seq") - 1;
                }
                require(epoch.equals(event.getString("brokerEpoch")));
                if ("session/heartbeat".equals(event.getString("method"))) {
                    require(sequence == event.getLong("seq"));
                    continue;
                }
                require("session/snapshot".equals(event.getString("method")) && ++sequence == event.getLong("seq"));
                JSONObject state = event.getJSONObject("params").getJSONObject("thread");
                require(session.equals(state.getString("id")));
                String title = state.optString("name");
                require(title.equals("LiveOS Test") || title.matches("LiveOS Turn [0-9]+"));
                JSONObject result = new JSONObject().put("brokerPid", pid).put("connectionPid", Process.myPid())
                        .put("epoch", epoch).put("seq", sequence).put("title", title);
                JSONObject answer = BrokerProgramClient.invoke(BrokerSkillHint.TARGET, new JSONObject()
                        .put("prompt", title).put("skills", new JSONArray().put("haipro-live-os").put("haipro-fusion"))
                        .put("builtin", JSONObject.NULL));
                result.put("answer", answer == null ? JSONObject.NULL : answer);
                System.out.println(result);
                System.out.flush();
                if ("LiveOS Turn 6".equals(title)) return;
            }
        }
        throw new IOException("LOST_SUBSCRIPTION");
    }
}
