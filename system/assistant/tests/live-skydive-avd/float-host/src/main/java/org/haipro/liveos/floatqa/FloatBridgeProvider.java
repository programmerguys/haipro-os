package org.haipro.liveos.floatqa;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.provider.Settings;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Local IPC control bridge allowing the platform-signed system assistant (org.agentos.agent),
 * shell, system, or root to start/stop/trigger bounded LiveFloat sessions directly on-device
 * without ADB or any external host. No network permission is held or granted.
 */
public final class FloatBridgeProvider extends ContentProvider {
    static final String AGENT_PKG = "org.agentos.agent";
    private static final int MAX_TRIGGER_BYTES = 16384;
    private static final int MAX_MIC_BYTES = 64;
    private static final Pattern SOCKET_NAME = Pattern.compile("^livefloat_[0-9a-f]{32}$");

    @Override public boolean onCreate() { return true; }

    static boolean isAllowedAgentUid(Context context, int uid) {
        if (uid == 0 || uid == Process.SYSTEM_UID || uid == Process.SHELL_UID || uid == Process.myUid()) {
            return true;
        }
        PackageManager pm = context.getPackageManager();
        if (pm.checkSignatures(Process.SYSTEM_UID, uid) != PackageManager.SIGNATURE_MATCH) {
            return false;
        }
        String[] pkgs = pm.getPackagesForUid(uid);
        if (pkgs == null) return false;
        for (String pkg : pkgs) {
            if (AGENT_PKG.equals(pkg)) return true;
        }
        return false;
    }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        Context ctx = requireContext();
        int uid = Binder.getCallingUid();
        if (!isAllowedAgentUid(ctx, uid)) {
            return reply(errorJson("PERMISSION_DENIED", "Caller is not allowed to control LiveFloat"));
        }
        long identity = Binder.clearCallingIdentity();
        try {
            FloatApp app = (FloatApp) ctx.getApplicationContext();
            return switch (method == null ? "" : method) {
                case "start" -> handleStart(ctx, app, arg, extras);
                case "trigger" -> handleTrigger(app, arg);
                case "mic" -> handleMic(app, arg);
                case "stop" -> handleStop(app);
                case "status" -> handleStatus(app);
                default -> reply(errorJson("UNKNOWN_METHOD", "Unknown method: " + method));
            };
        } catch (JSONException e) {
            return reply(errorJson("INVALID_JSON", e.getMessage()));
        } catch (RuntimeException e) {
            return reply(errorJson("INTERNAL_ERROR", e.getClass().getSimpleName() + ": " + e.getMessage()));
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @SuppressWarnings("deprecation")
    private static ParcelFileDescriptor extractPeerSocket(Bundle extras) {
        if (extras == null) return null;
        if (Build.VERSION.SDK_INT >= 33) {
            return extras.getParcelable("peerSocket", ParcelFileDescriptor.class);
        }
        return extras.getParcelable("peerSocket");
    }

    private Bundle handleStart(Context ctx, FloatApp app, String arg, Bundle extras) throws JSONException {
        if (!Settings.canDrawOverlays(ctx)) {
            return reply(errorJson("OVERLAY_PERMISSION", "SYSTEM_ALERT_WINDOW is not granted for LiveFloat"));
        }
        ParcelFileDescriptor incomingPeer = extractPeerSocket(extras);
        JSONObject req = (arg == null || arg.trim().isEmpty()) ? new JSONObject() : new JSONObject(arg);
        boolean restart = req.optBoolean("restart", true);
        String triggerJson = null;
        if (req.has("trigger") && !req.isNull("trigger")) {
            triggerJson = req.getJSONObject("trigger").toString();
            if (triggerJson.getBytes(StandardCharsets.UTF_8).length > MAX_TRIGGER_BYTES) {
                closeQuietly(incomingPeer);
                return reply(errorJson("TRIGGER_TOO_LARGE", "Trigger exceeds 16KB"));
            }
        }

        FloatService existing = app.current;
        if (existing != null) {
            if (!restart && incomingPeer == null) {
                String sock = existing.fastSocketName();
                if (sock != null && (SOCKET_NAME.matcher(sock).matches() || "fd_peer".equals(sock))) {
                    if (triggerJson != null) {
                        app.write("trigger", triggerJson);
                        existing.pokePoll();
                    }
                    return reply(new JSONObject()
                        .put("ok", true)
                        .put("armed", true)
                        .put("reused", true)
                        .put("socketName", sock));
                }
            }
            existing.requestStop();
            waitUntilStopped(app, 2000L);
        }

        ParcelFileDescriptor oldPeer = app.pendingPeerSocket.getAndSet(null);
        closeQuietly(oldPeer);

        app.file("stop").delete();
        app.file("error").delete();
        app.file("closed").delete();
        app.file("fast-socket").delete();
        app.file("buttons.json").delete();
        app.file("button.json").delete();
        app.file("trigger").delete();
        if (incomingPeer != null) {
            app.pendingPeerSocket.set(incomingPeer);
        }
        if (!app.write("fast-enable", "1")) {
            closeQuietly(app.pendingPeerSocket.getAndSet(null));
            return reply(errorJson("FAST_SETUP", "Could not write fast-enable"));
        }

        try {
            ctx.startForegroundService(new Intent(ctx, FloatService.class));
        } catch (IllegalStateException fgsBlocked) {
            // On Android 14-17, starting a specialUse FGS directly from a ContentProvider call
            // while backgrounded can be blocked even with SYSTEM_ALERT_WINDOW; launch our
            // translucent no-animation MainActivity trampoline (which calls startForegroundService and finishes).
            Intent launch = new Intent(ctx, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
            ctx.startActivity(launch);
        }

        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline) {
            FloatService cur = app.current;
            if (cur != null) {
                String sock = cur.fastSocketName();
                if (sock != null && (SOCKET_NAME.matcher(sock).matches() || "fd_peer".equals(sock))) {
                    // Write trigger AFTER FloatService.onCreate() finishes clearing stale files.
                    if (triggerJson != null) {
                        if (!app.write("trigger", triggerJson)) {
                            return reply(errorJson("TRIGGER_WRITE", "Could not write trigger"));
                        }
                        cur.pokePoll();
                    }
                    return reply(new JSONObject()
                        .put("ok", true)
                        .put("armed", true)
                        .put("reused", false)
                        .put("mode", incomingPeer != null ? "fd" : "abstract")
                        .put("socketName", sock));
                }
            }
            String err = readTrimmed(app, "error");
            String closed = readTrimmed(app, "closed");
            if (cur == null && (!err.isEmpty() || !closed.isEmpty())) {
                closeQuietly(app.pendingPeerSocket.getAndSet(null));
                return reply(errorJson(err.isEmpty() ? closed : err, "FloatService exited before arming"));
            }
            try {
                Thread.sleep(20L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                closeQuietly(app.pendingPeerSocket.getAndSet(null));
                return reply(errorJson("INTERRUPTED", "Interrupted while waiting for FloatService"));
            }
        }
        closeQuietly(app.pendingPeerSocket.getAndSet(null));
        return reply(errorJson("ARM_TIMEOUT", "Timed out waiting for FloatService fast socket"));
    }

    private static void closeQuietly(ParcelFileDescriptor fd) {
        if (fd != null) {
            try { fd.close(); } catch (IOException ignored) {}
        }
    }

    private Bundle handleTrigger(FloatApp app, String arg) throws JSONException {
        if (arg == null || arg.trim().isEmpty()) {
            return reply(errorJson("INVALID_ARGUMENT", "Trigger JSON is required"));
        }
        byte[] bytes = arg.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_TRIGGER_BYTES) {
            return reply(errorJson("TRIGGER_TOO_LARGE", "Trigger exceeds 16KB"));
        }
        new JSONObject(arg); // validate JSON syntax before writing
        if (!app.write("trigger", arg)) {
            return reply(errorJson("TRIGGER_WRITE", "Could not persist trigger"));
        }
        FloatService cur = app.current;
        if (cur != null) cur.pokePoll();
        return reply(new JSONObject().put("ok", true));
    }

    private Bundle handleMic(FloatApp app, String arg) throws JSONException {
        String state = arg == null ? "" : arg.trim();
        if (state.length() > MAX_MIC_BYTES) {
            return reply(errorJson("INVALID_ARGUMENT", "Mic state too long"));
        }
        if (state.isEmpty()) {
            app.file("mic").delete();
        } else {
            app.write("mic", state);
        }
        FloatService cur = app.current;
        if (cur != null) cur.pokePoll();
        return reply(new JSONObject().put("ok", true));
    }

    private Bundle handleStop(FloatApp app) throws JSONException {
        app.write("stop", "1");
        FloatService cur = app.current;
        if (cur != null) {
            cur.requestStop();
            waitUntilStopped(app, 2000L);
        }
        return reply(new JSONObject().put("ok", true).put("stopped", app.current == null));
    }

    private Bundle handleStatus(FloatApp app) throws JSONException {
        FloatService cur = app.current;
        String sock = cur != null ? cur.fastSocketName() : readTrimmed(app, "fast-socket");
        JSONObject out = new JSONObject()
            .put("ok", true)
            .put("armed", cur != null)
            .put("socketName", sock == null ? "" : sock)
            .put("error", readTrimmed(app, "error"))
            .put("closed", readTrimmed(app, "closed"))
            .put("buttons", readTrimmed(app, "buttons.json"));
        return reply(out);
    }

    private static void waitUntilStopped(FloatApp app, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (app.current != null && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(20L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static String readTrimmed(FloatApp app, String name) {
        try {
            if (!app.file(name).isFile()) return "";
            return new String(Files.readAllBytes(app.file(name).toPath()), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return "";
        }
    }

    private static JSONObject errorJson(String code, String message) {
        try {
            return new JSONObject()
                .put("ok", false)
                .put("error", code)
                .put("message", message == null ? "" : message);
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    private static Bundle reply(JSONObject json) {
        Bundle b = new Bundle();
        b.putString("result", json.toString());
        return b;
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        throw new UnsupportedOperationException("Use content call");
    }
    @Override public String getType(Uri uri) { return "application/json"; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException("Use content call"); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { throw new UnsupportedOperationException("Use content call"); }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { throw new UnsupportedOperationException("Use content call"); }
}
