package org.haipro.liveos.stagehost;

import com.facebook.react.BaseReactPackage;
import com.facebook.react.bridge.NativeModule;
import com.facebook.react.bridge.ReactApplicationContext;
import com.facebook.react.bridge.ReactContextBaseJavaModule;
import com.facebook.react.bridge.ReactMethod;
import com.facebook.react.module.annotations.ReactModule;
import com.facebook.react.module.model.ReactModuleInfo;
import com.facebook.react.module.model.ReactModuleInfoProvider;
import java.util.Collections;

public final class StagePackage extends BaseReactPackage {
    static final String NAME = "StageStore";
    @Override public NativeModule getModule(String name, ReactApplicationContext context) {
        return NAME.equals(name) ? new StageStore(context) : null;
    }
    @Override public ReactModuleInfoProvider getReactModuleInfoProvider() {
        return () -> Collections.singletonMap(NAME, new ReactModuleInfo(
            NAME, StageStore.class.getName(), false, false, false, false));
    }

    @ReactModule(name=NAME)
    public static final class StageStore extends ReactContextBaseJavaModule {
        private final StageApp app;
        private final String id;
        StageStore(ReactApplicationContext context) {
            super(context);
            app = (StageApp)context.getApplicationContext();
            id = app.digest;
        }
        @Override public String getName() { return NAME; }
        @ReactMethod(isBlockingSynchronousMethod = true)
        public String read() { return app.read(); }
        @ReactMethod(isBlockingSynchronousMethod = true)
        public boolean write(String json) { return app.write(id, json); }
        @ReactMethod(isBlockingSynchronousMethod = true)
        public boolean ready() { return app.ready(id); }
    }
}
