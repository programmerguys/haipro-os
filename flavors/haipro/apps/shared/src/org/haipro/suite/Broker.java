package org.haipro.suite;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.haipro.suite.core.Envelope;
import org.json.JSONObject;

/**
 * The suite's only path to the task service: the Assistant's open-access provider
 * ({@code content://org.agentos.assistant.open-access}), which maps {@code brief/*}, {@code assets/*},
 * {@code workitems/*}, {@code delegate/*}, {@code ambient/*}, {@code ota/*} and {@code miniapps/*} onto the
 * broker's {@code haipro} op. Those methods need the {@code taku.root} scope, which only the owner can grant
 * one app at a time in the App Permission Center; until then every call answers {@code PERMISSION_DENIED}
 * and the screen shows {@link AccessGate}. Arguments are flat, never wrapped in {@code params}.
 */
public final class Broker {
    private static final Uri URI = Uri.parse("content://" + Envelope.AUTHORITY);
    private static final int MAX_RESULT = 8 * 1024 * 1024;
    private static final ExecutorService IO = Executors.newFixedThreadPool(3, r -> {
        Thread t = new Thread(r, "haipro-broker"); t.setDaemon(true); return t;
    });

    public interface Callback { void done(Envelope reply); }

    private Broker() {}

    /** One blocking call; never throws. Run it off the main thread. */
    public static Envelope call(Context context, String method, JSONObject args) {
        ContentResolver resolver = context.getContentResolver();
        try {
            Bundle out = resolver.call(URI, method, args == null ? "{}" : args.toString(), null);
            if (out == null) return Envelope.failure("ASSISTANT_UNAVAILABLE");
            Envelope reply = Envelope.parse(out.getString("result"));
            if (!reply.ok || reply.resultUri.isEmpty()) return reply;
            return Envelope.parse(read(resolver, Uri.parse(reply.resultUri)));
        } catch (IllegalArgumentException | SecurityException missing) {
            // No such authority (Assistant missing or not visible) or the provider refused the binder call.
            return Envelope.failure("ASSISTANT_UNAVAILABLE");
        } catch (Exception failure) {
            return Envelope.failure("SOURCE_UNAVAILABLE");
        }
    }

    /** Runs {@link #call} on a worker and answers on the main thread, unless the activity is gone by then. */
    public static void call(Activity activity, String method, JSONObject args, Callback callback) {
        Context app = activity.getApplicationContext();
        IO.execute(() -> {
            Envelope reply = call(app, method, args);
            activity.runOnUiThread(() -> {
                if (!activity.isFinishing() && !activity.isDestroyed()) callback.done(reply);
            });
        });
    }

    public static void background(Runnable work) { IO.execute(work); }

    private static String read(ContentResolver resolver, Uri uri) throws Exception {
        try (InputStream in = resolver.openInputStream(uri)) {
            if (in == null) return null;
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[16 * 1024];
            for (int n; (n = in.read(chunk)) >= 0; ) {
                if (buffer.size() + n > MAX_RESULT) throw new IllegalStateException("RESULT_TOO_LARGE");
                buffer.write(chunk, 0, n);
            }
            return buffer.toString(StandardCharsets.UTF_8);
        }
    }

    /** Small helper so call sites stay one line: {@code Broker.args("limit", 20, "status", "running")}. */
    public static JSONObject args(Object... pairs) {
        JSONObject out = new JSONObject();
        try { for (int i = 0; i + 1 < pairs.length; i += 2) out.put((String) pairs[i], pairs[i + 1]); }
        catch (Exception impossible) { throw new IllegalStateException(impossible); }
        return out;
    }
}
