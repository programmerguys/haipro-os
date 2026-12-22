package org.haipro.liveos.floatqa;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.provider.Settings;

/** A visible launch arms a single bounded session. No bundle or command is accepted via Intent. */
public final class MainActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        FloatApp app = (FloatApp)getApplication();
        if (!Settings.canDrawOverlays(this)) {
            app.write("error", "OVERLAY_PERMISSION");
        } else {
            try {
                startForegroundService(new Intent(this, FloatService.class));
            } catch (RuntimeException e) {
                app.write("error", "START_" + e.getClass().getSimpleName());
            }
        }
        finish();
    }
}
