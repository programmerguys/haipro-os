package org.haipro.liveos.stagehost;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import com.facebook.react.ReactActivity;
import java.io.File;

/** Activity of a separate debug app. No service, overlay permission or network access. */
public final class MainActivity extends ReactActivity {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private StageApp app;
    private boolean mounted;
    private BitmapDrawable hold;

    @Override protected void onCreate(Bundle savedState) {
        app = (StageApp)getApplication();
        app.foreground = this;
        app.stage();
        super.onCreate(null);
        getWindow().setDecorFitsSystemWindows(false);
        immersive();
        if (!app.digest.isEmpty()) mount();
    }

    private void immersive() {
        WindowInsetsController c = getWindow().getInsetsController();
        if (c == null) return;
        c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        c.hide(WindowInsets.Type.systemBars());
    }

    private void mount() {
        loadApp("LiveStage");
        mounted = true;
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) immersive();
    }

    @Override protected void onResume() {
        app.foreground = this;
        super.onResume();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        handler.post(poll);
    }

    @Override protected void onPause() {
        handler.removeCallbacks(poll);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        super.onPause();
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        clearHold();
        if (app.foreground == this) app.foreground = null;
        super.onDestroy();
    }

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (app.foreground != MainActivity.this) return;
            if (new File(getFilesDir(), "ready").exists() && app.stage()) {
                if (!mounted) {
                    mount();
                } else {
                    holdPreviousFrame();
                    app.getReactHost().reload("verified LiveStage update");
                }
            }
            handler.postDelayed(this, 32);
        }
    };

    // Keep only this app's most recent rendered pixels in memory during a React reload.
    private void holdPreviousFrame() {
        clearHold();
        View root = getWindow().getDecorView();
        if (root.getWidth() <= 0 || root.getHeight() <= 0) return;
        Bitmap previous = Bitmap.createBitmap(root.getWidth(), root.getHeight(), Bitmap.Config.ARGB_8888);
        try {
            root.draw(new Canvas(previous));
            hold = new BitmapDrawable(getResources(), previous);
            hold.setBounds(0,0,root.getWidth(),root.getHeight());
            root.getOverlay().add(hold);
            handler.postDelayed(this::clearHold, 6000);
        } catch (RuntimeException ignored) {
            clearHold();
        }
    }

    private void clearHold() {
        if (hold != null) {
            getWindow().getDecorView().getOverlay().remove(hold);
            hold = null;
        }
    }

    void onRendered(String id) {
        if (app.foreground != this || !id.equals(app.digest)) return;
        clearHold();
        getWindow().getDecorView().postOnAnimation(() -> app.acknowledge(id));
    }
}
