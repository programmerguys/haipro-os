package org.haipro.liveos.floatqa;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.SystemClock;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;

/**
 * One opt-in, local QA session. Creation requires a private files/fast-enable
 * marker. Only adb shell or root may submit a split; neither a socket peer
 * nor this class can launch a tool, inject input, or load the initial bundle.
 * Positive int32be length, SHA-256 bytes, then UTF-8 source. Zero samples the clock.
 * -1, slot, turn (three int32be values) notifies JS of first model content.
 * -2, slot, turn, htmlLen (four int32be values), SHA-256 bytes, UTF-8 HTML loads HTML5 WebView. Events: JSONL.
 * -3, slot, iconLen (three int32be values), UTF-8 normalized 8x8 iconMatrix updates the card header badge.
 * -4, slot, turn, jsonLen (four int32be values), UTF-8 JSON {"images":{id:dataUri},"missing":[id]} patches Stage 2 slot images.
 * -5, slot, turn, jsonLen (four int32be values), UTF-8 JSON {"state":"updating"|"streaming"|"error"|"idle","message":...,"chars":N,"previewHtml":...} updates the transitional loading/streaming overlay.
 */
final class FastLane implements Closeable {
    private static final int MAX_SPLIT = 256 * 1024;
    private static final int MAX_HTML = 512 * 1024;
    private static final int MAX_ICON = 256;
    private static final int MAX_SLOT_IMAGES = 512 * 1024;
    private static final Pattern ENTRY = Pattern.compile(
        "^\\s*;globalThis\\.__liveFloat(?:Mount\\(([0-3]),function\\(React,require,exports\\)\\{|Fail\\(([0-3])\\);)");
    private final FloatApp app;
    private final FloatService owner;
    private final LocalServerSocket server;
    private final String socketName;
    private final ArrayBlockingQueue<String> events = new ArrayBlockingQueue<>(128);
    private final ExecutorService snapshots = Executors.newSingleThreadExecutor();
    private final AtomicBoolean writing = new AtomicBoolean();
    private volatile LocalSocket client;
    private volatile ParcelFileDescriptor peerFd;
    private volatile OutputStream peerOut;
    private volatile boolean closed;
    private final Thread reader;
    private volatile Thread writer;

    FastLane(FloatApp app, FloatService owner) throws IOException {
        this.app = app;
        this.owner = owner;
        String name = "livefloat_" + UUID.randomUUID().toString().replace("-", "");
        socketName = name;
        server = new LocalServerSocket(name);
        if (!app.write("fast-socket", name)) {
            server.close();
            throw new IOException("CANNOT_ADVERTISE");
        }
        reader = new Thread(this::accept, "FloatSplitReader");
        reader.start();
    }

    /** Creates a direct in-process-handed-off socketpair lane (no abstract socket, SELinux-safe). */
    FastLane(FloatApp app, FloatService owner, ParcelFileDescriptor peer) throws IOException {
        this.app = app;
        this.owner = owner;
        this.server = null;
        this.socketName = "fd_peer";
        this.peerFd = peer;
        this.peerOut = new FileOutputStream(peer.getFileDescriptor());
        app.write("fast-socket", socketName);
        Thread output = new Thread(this::writeEvents, "FloatEventWriter");
        writer = output;
        output.start();
        send("ready", time() + ",\"turnSignal\":true");
        reader = new Thread(() -> readPeer(new FileInputStream(peer.getFileDescriptor())), "FloatSplitReader");
        reader.start();
    }

    String socketName() {
        return closed ? null : socketName;
    }

    void evidence(Runnable task) {
        if (!closed) snapshots.execute(task);
    }

    void send(String type, String fields) {
        if (!closed && (client != null || peerOut != null) &&
            !events.offer("{\"type\":\"" + type + "\"," + fields + "}\n")) {
            owner.fail("FAST_BACKPRESSURE");
        }
    }

    void accepted() {
        writing.set(false);
    }

    private static String time() {
        return "\"ms\":" + System.currentTimeMillis() + ",\"ns\":" + SystemClock.elapsedRealtimeNanos();
    }

    private void readPeer(InputStream in) {
        try {
            readSplits(new DataInputStream(in));
        } catch (EOFException end) {
            if (!closed) owner.fail("FAST_DISCONNECTED");
        } catch (IOException | RuntimeException e) {
            if (!closed) owner.fail("FAST_TRANSPORT");
        }
    }

    private void accept() {
        try {
            while (!closed) {
                LocalSocket remote = server.accept();
                int uid = remote.getPeerCredentials().getUid();
                if (closed || (uid != Process.SHELL_UID && uid != 0 &&
                    !FloatBridgeProvider.isAllowedAgentUid(app, uid))) {
                    remote.close();
                    continue;
                }
                client = remote;
                peerOut = remote.getOutputStream();
                server.close(); // one peer per armed session
                Thread output = new Thread(this::writeEvents, "FloatEventWriter");
                writer = output;
                output.start();
                send("ready", time() + ",\"turnSignal\":true");
                readSplits(new DataInputStream(remote.getInputStream()));
                break;
            }
        } catch (EOFException end) {
            if (!closed) owner.fail("FAST_DISCONNECTED");
        } catch (IOException | RuntimeException e) {
            if (!closed) owner.fail("FAST_TRANSPORT");
        }
    }

    private void readSplits(DataInputStream stream) throws IOException {
        while (!closed) {
            int length = stream.readInt();
            if (length == 0) {
                send("clock", time());
                continue;
            }
            if (length == -1) {
                int slot = stream.readInt();
                int turn = stream.readInt();
                if (slot < 0 || slot > 3 || turn < 1 || turn > 1_000_000) {
                    throw new IOException("TURN_SIGNAL");
                }
                owner.fastTurnStarted(this, slot, turn);
                continue;
            }
            if (length == -2) {
                int slot = stream.readInt();
                int turn = stream.readInt();
                int htmlLen = stream.readInt();
                if (slot < 0 || slot > 3 || turn < 1 || turn > 1_000_000 ||
                    htmlLen < 1 || htmlLen > MAX_HTML) {
                    throw new IOException("HTML_FRAME");
                }
                byte[] expected = new byte[32];
                byte[] htmlBytes = new byte[htmlLen];
                stream.readFully(expected);
                stream.readFully(htmlBytes);
                String stamp = time();
                byte[] actual = FloatApp.hash(htmlBytes);
                if (!MessageDigest.isEqual(expected, actual)) {
                    send("error", stamp + ",\"reason\":\"REJECTED_HTML\"");
                    continue;
                }
                String sha = FloatApp.hex(actual);
                String html = new String(htmlBytes, StandardCharsets.UTF_8);
                send("received", stamp + ",\"kind\":\"html\",\"sha256\":" + JSONObject.quote(sha));
                owner.fastHtml(this, slot, turn, html, sha);
                continue;
            }
            if (length == -3) {
                int slot = stream.readInt();
                int iconLen = stream.readInt();
                if (slot < 0 || slot > 3 || iconLen < 1 || iconLen > MAX_ICON) {
                    throw new IOException("ICON_FRAME");
                }
                byte[] iconBytes = new byte[iconLen];
                stream.readFully(iconBytes);
                String normalized = FloatService.normalizeIconMatrix(new String(iconBytes, StandardCharsets.UTF_8));
                if (normalized != null) {
                    owner.fastIcon(this, slot, normalized);
                }
                continue;
            }
            if (length == -4) {
                int slot = stream.readInt();
                int turn = stream.readInt();
                int jsonLen = stream.readInt();
                if (slot < 0 || slot > 3 || turn < 1 || turn > 1_000_000 ||
                    jsonLen < 1 || jsonLen > MAX_SLOT_IMAGES) {
                    throw new IOException("SLOT_IMAGES_FRAME");
                }
                byte[] jsonBytes = new byte[jsonLen];
                stream.readFully(jsonBytes);
                String stamp = time();
                String rawJson = new String(jsonBytes, StandardCharsets.UTF_8);
                String[] sanitized = FloatService.sanitizeSlotImages(rawJson);
                if (sanitized == null) {
                    send("slot_images_rejected", stamp + ",\"slot\":" + slot + ",\"turn\":" + turn);
                    continue;
                }
                send("slot_images", stamp + ",\"slot\":" + slot + ",\"turn\":" + turn +
                    ",\"images\":" + sanitized[1] + ",\"missing\":" + sanitized[2]);
                owner.fastSlotImages(this, slot, turn, sanitized[0]);
                continue;
            }
            if (length == -5) {
                int slot = stream.readInt();
                int turn = stream.readInt();
                int jsonLen = stream.readInt();
                if (slot < 0 || slot > 3 || turn < 1 || turn > 1_000_000 ||
                    jsonLen < 1 || jsonLen > MAX_HTML) {
                    throw new IOException("UPDATE_STATUS_FRAME");
                }
                byte[] jsonBytes = new byte[jsonLen];
                stream.readFully(jsonBytes);
                String statusJson = new String(jsonBytes, StandardCharsets.UTF_8);
                owner.fastUpdateStatus(this, slot, turn, statusJson);
                continue;
            }
            if (length < 0 || length > MAX_SPLIT) throw new IOException("SIZE");
            byte[] expected = new byte[32];
            byte[] source = new byte[length];
            stream.readFully(expected);
            stream.readFully(source);
            String stamp = time();
            byte[] actual = FloatApp.hash(source);
            String head = new String(source, 0, Math.min(length, 125), StandardCharsets.UTF_8);
            Matcher entry = ENTRY.matcher(head);
            if (!entry.find() || !MessageDigest.isEqual(expected, actual)) {
                send("error", stamp + ",\"reason\":\"REJECTED_SPLIT\"");
                continue;
            }
            if (!writing.compareAndSet(false,true)) {
                send("error", stamp + ",\"reason\":\"BUSY\"");
                continue;
            }
            int slot = Integer.parseInt(entry.group(1) != null ? entry.group(1) : entry.group(2));
            // Stage privately, before posting to the main looper. The main
            // thread checks this session and actual tap history before load.
            String sha = FloatApp.hex(actual);
            app.installSplit(source);
            send("received", stamp + ",\"sha256\":" + JSONObject.quote(sha));
            owner.fastSplit(this, slot, sha);
        }
    }

    private void writeEvents() {
        try {
            OutputStream out = peerOut;
            if (out == null) return;
            while (!closed) {
                out.write(events.take().getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            if (!closed) owner.fail("FAST_WRITER");
        }
    }

    @Override public void close() {
        closed = true;
        app.file("fast-socket").delete();
        if (server != null) {
            try { server.close(); } catch (IOException ignored) {}
        }
        LocalSocket remote = client;
        if (remote != null) {
            try { remote.shutdownInput(); } catch (IOException ignored) {}
            try { remote.close(); } catch (IOException ignored) {}
        }
        ParcelFileDescriptor pfd = peerFd;
        peerFd = null;
        if (pfd != null) {
            try { pfd.close(); } catch (IOException ignored) {}
        }
        if (writer != null) writer.interrupt();
        reader.interrupt();
        snapshots.shutdown();
    }
}
