package org.haipro.liveos.floatqa;

import android.app.Application;
import android.os.ParcelFileDescriptor;
import android.util.AtomicFile;
import android.util.Log;
import java.util.concurrent.atomic.AtomicReference;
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

/** Transfers use only the QA app's private files. No on-device package or network lookup. */
public final class FloatApp extends Application implements ReactApplication {
    private ReactHost host;
    volatile FloatService current;
    final AtomicReference<ParcelFileDescriptor> pendingPeerSocket = new AtomicReference<>();

    @Override public void onCreate() {
        super.onCreate();
        try { SoLoader.init(this, OpenSourceMergedSoMapping.INSTANCE); }
        catch (IOException e) { throw new IllegalStateException(e); }
        DefaultNewArchitectureEntryPoint.load();
        file("armed").delete();
        file("visible").delete();
    }

    @Override public synchronized ReactHost getReactHost() {
        if (host == null) {
            host = DefaultReactHost.getDefaultReactHost(this,
                Arrays.asList(new MainReactPackage(), new StagePackage()),
                "index", "index.android.bundle", file("active.js").getAbsolutePath(), null,
                false, Collections.emptyList(), error -> {
                    FloatService session = current;
                    if (session != null) session.fail("JS_" + error.getClass().getSimpleName());
                    return kotlin.Unit.INSTANCE;
                }, null);
        }
        return host;
    }

    File file(String name) { return new File(getFilesDir(), name); }

    static byte[] hash(byte[] bytes) {
        try { return MessageDigest.getInstance("SHA-256").digest(bytes); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    static String sha(byte[] bytes) { return hex(hash(bytes)); }

    static String hex(byte[] hash) {
        StringBuilder s = new StringBuilder(64);
        for (byte b : hash) s.append(Integer.toHexString(256 + (b & 255)), 1, 3);
        return s.toString();
    }

    void installSplit(byte[] bytes) throws IOException {
        save("active-split.js", bytes);
    }

    String readSmall(String name) throws IOException {
        File input = file(name);
        if (input.length() > 96) throw new IOException("SIZE");
        return new String(Files.readAllBytes(input.toPath()), StandardCharsets.US_ASCII).trim();
    }

    private void save(String name, byte[] bytes) throws IOException {
        AtomicFile af = new AtomicFile(file(name));
        FileOutputStream out = af.startWrite();
        try {
            out.write(bytes);
            af.finishWrite(out);
        } catch (IOException e) {
            af.failWrite(out);
            throw e;
        }
    }

    boolean write(String name, String text) {
        try {
            save(name, text.getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (IOException e) {
            Log.w("LiveFloat", "Cannot write " + name);
            return false;
        }
    }

    /** A marker commits one bundle. Hash the same bytes we install, never a second read. */
    String install(boolean split) throws IOException {
        File incoming = file(split ? "split.js" : "index.android.bundle");
        String request = readSmall(split ? "split-ready" : "ready");
        if (!request.matches("[a-f0-9]{64}") || !incoming.isFile() || incoming.length() < 1 ||
            incoming.length() > 16L * 1024 * 1024) throw new IOException("FORMAT");
        byte[] bytes = Files.readAllBytes(incoming.toPath());
        if (!sha(bytes).equals(request)) throw new IOException("DIGEST");
        save(split ? "active-split.js" : "active.js", bytes);
        return request;
    }
}
