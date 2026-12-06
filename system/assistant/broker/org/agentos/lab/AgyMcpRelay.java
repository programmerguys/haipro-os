package org.agentos.lab;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * The stdio end of {@link AgyMcpServer}: agy starts it as an ACP {@code McpServerStdio}
 * ({@code app_process /system/bin org.agentos.lab.AgyMcpRelay}, CLASSPATH = the broker jar). It connects
 * to the broker on {@code 127.0.0.1:$TAKU_MCP_PORT}, presents {@code $TAKU_MCP_TOKEN} as its first line
 * and then copies bytes both ways until either side ends. It interprets nothing: every decision is the
 * broker's. It never prints the token.
 */
public final class AgyMcpRelay {
    private AgyMcpRelay() {}

    public static void main(String[] args) throws Exception {
        String port = System.getenv(AgyMcpServer.PORT_VARIABLE), token = System.getenv(AgyMcpServer.TOKEN_VARIABLE);
        if (port == null || token == null || !port.matches("\\d{1,5}") || !token.matches("[0-9a-f]{64}")) {
            System.err.println("taku_phone relay: missing configuration");
            System.exit(2);
        }
        Socket socket = new Socket(InetAddress.getByName("127.0.0.1"), Integer.parseInt(port));
        OutputStream toBroker = socket.getOutputStream();
        toBroker.write(("{\"token\":\"" + token + "\"}\n").getBytes(StandardCharsets.UTF_8));
        toBroker.flush();
        Thread up = new Thread(() -> copy(System.in, toBroker), "relay-up");
        up.setDaemon(true);
        up.start();
        copy(socket.getInputStream(), System.out);
        System.exit(0);
    }

    static void copy(InputStream in, OutputStream out) {
        byte[] buffer = new byte[16384];
        try {
            int n;
            while ((n = in.read(buffer)) != -1) { out.write(buffer, 0, n); out.flush(); }
        } catch (Exception ended) {
            // One side went away.
        }
        // stdin ended (agy closed the server) or the broker closed the connection: the relay ends.
        if (in == System.in) System.exit(0);
    }
}
