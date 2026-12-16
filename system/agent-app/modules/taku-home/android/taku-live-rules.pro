# Loaded by the WebRTC JNI runtime. Keep binary names across system release builds.
-keep class org.webrtc.** { *; }
# WebRTC 150 also calls org.jni_zero.JniZero from JNI_OnLoad by its binary name.
# Dropping this separate package makes the VM abort before WebRTC can connect.
-keep class org.jni_zero.JniZero {
    private static java.lang.Object[] init();
    private static void crashIfMultiplexingMisaligned(long, long);
}
