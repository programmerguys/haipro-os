package org.haipro.liveos.stagehost;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import android.util.AtomicFile;
import android.util.Log;
import com.facebook.react.ReactApplication;
import com.facebook.react.ReactHost;
import com.facebook.react.defaults.DefaultNewArchitectureEntryPoint;
import com.facebook.react.defaults.DefaultReactHost;
import com.facebook.react.shell.MainReactPackage;
import com.facebook.react.soloader.OpenSourceMergedSoMapping;
import com.facebook.soloader.SoLoader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Collections;
import org.json.JSONObject;

/** QA-only, app-private delivery. ADB pushes into files/ via run-as, never external storage. */
public final class StageApp extends Application implements ReactApplication {
    private static final String TAG = "LiveStage";
    private final Handler main = new Handler(Looper.getMainLooper());
    private ReactHost host;
    MainActivity foreground;
    volatile String digest = "";
    private boolean loading;

    private File file(String name) { return new File(getFilesDir(), name); }

    @Override public void onCreate() {
        super.onCreate();
        try { SoLoader.init(this, OpenSourceMergedSoMapping.INSTANCE); }
        catch (IOException e) { throw new IllegalStateException(e); }
        DefaultNewArchitectureEntryPoint.load();
        file("visible").delete();
        if (file("active.js").isFile()) {
            try { digest = sha(Files.readAllBytes(file("active.js").toPath())); }
            catch (IOException ignored) { report("BAD_ACTIVE"); }
        }
    }

    @Override public synchronized ReactHost getReactHost() {
        if (host == null) {
            host = DefaultReactHost.getDefaultReactHost(this,
                Arrays.asList(new MainReactPackage(), new StagePackage()),
                "index", "index.android.bundle", file("active.js").getAbsolutePath(), null,
                false, Collections.emptyList(), error -> {
                    report("JS_" + error.getClass().getSimpleName());
                    throw new IllegalStateException(error);
                }, null);
        }
        return host;
    }

    static String sha(byte[] bytes) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder s = new StringBuilder(64);
            for (byte b : hash) s.append(Integer.toHexString(256 + (b & 255)), 1, 3);
            return s.toString();
        } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    private static void save(File dest, byte[] bytes) throws IOException {
        AtomicFile af = new AtomicFile(dest);
        FileOutputStream out = af.startWrite();
        try {
            out.write(bytes);
            af.finishWrite(out);
        } catch (IOException e) {
            af.failWrite(out);
            throw e;
        }
    }

    private void report(String reason) {
        Log.w(TAG, reason);
        try { save(file("error"), reason.getBytes(StandardCharsets.UTF_8)); }
        catch (IOException ignored) { }
    }

    /** The host driver waits for visible before submitting the next marker. */
    synchronized boolean stage() {
        File marker = file("ready");
        if (loading || !marker.isFile()) return false;
        File incoming = file("index.android.bundle");
        try {
            if (marker.length() > 96 || !incoming.isFile() || incoming.length() == 0 ||
                incoming.length() > 16L * 1024 * 1024) throw new IOException("SIZE");
            String request = new String(Files.readAllBytes(marker.toPath()), StandardCharsets.US_ASCII).trim();
            if (!request.matches("[a-f0-9]{64}( reset)?")) throw new IOException("FORMAT");
            byte[] bytes = Files.readAllBytes(incoming.toPath());
            String id = sha(bytes);
            if (!id.equals(request.substring(0,64))) throw new IOException("DIGEST");
            file("visible").delete();
            file("error").delete();
            save(file("active.js"), bytes);
            if (request.endsWith(" reset")) new AtomicFile(file("state.json")).delete();
            digest = id;
            loading = true;
            marker.delete();
            Log.i(TAG, "stage " + id.substring(0,12));
            return true;
        } catch (IOException e) {
            report("REJECTED_BUNDLE");
            marker.delete();
            return false;
        }
    }

    synchronized String read() {
        File state = file("state.json");
        if (!state.exists()) return "{}";
        try {
            return new String(Files.readAllBytes(state.toPath()), StandardCharsets.UTF_8);
        } catch (IOException e) { report("READ_STATE"); return "{}"; }
    }

    synchronized boolean write(String id, String text) {
        if (!digest.equals(id) || text == null || text.length() > 131072) return false;
        try {
            new JSONObject(text);
            save(file("state.json"), text.getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (Exception e) { report("WRITE_STATE"); return false; }
    }

    boolean ready(String id) {
        if (id.isEmpty() || !digest.equals(id)) return false;
        main.post(() -> {
            if (foreground != null && digest.equals(id)) foreground.onRendered(id);
        });
        return true;
    }

    synchronized void acknowledge(String id) {
        if (!digest.equals(id)) return;
        loading = false;
        try {
            save(file("visible"), (id + "\n").getBytes(StandardCharsets.US_ASCII));
            Log.i(TAG, "visible " + id.substring(0,12));
        } catch (IOException e) { report("ACK_WRITE"); }
    }
}
