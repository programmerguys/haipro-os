package org.haipro.liveos.floatqa;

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
        private final FloatService session;
        private final long revision;
        StageStore(ReactApplicationContext context) {
            super(context);
            session = ((FloatApp)context.getApplicationContext()).current;
            revision = session == null ? -1 : session.revision;
        }
        @Override public String getName() { return NAME; }
        @ReactMethod(isBlockingSynchronousMethod = true)
        public boolean ready(double heightDp) {
            return session != null && session.ready(revision, heightDp);
        }
        @ReactMethod(isBlockingSynchronousMethod = true)
        public boolean readyAt(double heightDp, double version, double slot) {
            return session != null && session.readyAt(revision, heightDp, (long)version, (int)slot);
        }
        @ReactMethod(isBlockingSynchronousMethod = true)
        public double viewport() {
            return session == null ? 0 : session.viewport(revision);
        }
        @ReactMethod(isBlockingSynchronousMethod = true)
        public double selected() {
            return session == null ? -1 : session.selected(revision);
        }
        @ReactMethod(isBlockingSynchronousMethod = true)
        public boolean close() {
            return session != null && session.close(revision);
        }
        @ReactMethod(isBlockingSynchronousMethod = true)
        public boolean report(String jsonString) {
            return session != null && session.report(revision, jsonString);
        }
        @ReactMethod(isBlockingSynchronousMethod = true)
        public boolean pin(String jsonString) {
            return session != null && session.pin(revision, jsonString);
        }
        @ReactMethod(isBlockingSynchronousMethod = true)
        public boolean unpin(String cardId) {
            return session != null && session.unpin(revision, cardId);
        }
        @ReactMethod(isBlockingSynchronousMethod = true)
        public String meta() {
            return session == null ? "{}" : session.meta(revision);
        }
        @ReactMethod(isBlockingSynchronousMethod = true)
        public String slotImages(double slot) {
            return session == null ? "" : session.slotImages(revision, (int)slot);
        }
    }
}
