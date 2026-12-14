package org.agentos.lab;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.os.Bundle;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import org.json.JSONObject;

/** Run one event under the test app's normal Android lifecycle. Only a status crosses Binder. */
public final class InstrumentedGeneration extends Instrumentation {
    private String job;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        job = arguments == null ? null : arguments.getString("job");
        start();
    }

    @Override public void onStart() {
        boolean ok = false;
        try {
            Context target = getTargetContext();
            if (job == null || !job.matches("[a-f0-9]{24}") || !"lab.liveos.device".equals(target.getPackageName())) {
                return;
            }
            String prefix = "live-onboard-" + job;
            File input = new File(target.getCacheDir(), prefix + ".in.json");
            File output = new File(target.getCacheDir(), prefix + ".out.json");
            if (!input.isFile() || input.length() > 512 * 1024 || output.exists()) return;
            File executable = new File(target.getApplicationInfo().nativeLibraryDir, "libagy.so");
            File base = new File(target.getFilesDir(), "runtime");
            JSONObject result = Generate.run(executable, base, Files.readAllBytes(input.toPath()));
            Files.write(output.toPath(), result.toString().getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            ok = !result.has("error") && !result.optString("text").isEmpty();
        } catch (Exception ignored) {
            // Do not log inputs, generated code, raw failures or paths in instrumentation output.
        } finally {
            Bundle status = new Bundle();
            status.putString("stream", ok ? "OK" : "FAIL");
            finish(ok ? Activity.RESULT_OK : Activity.RESULT_CANCELED, status);
        }
    }
}
