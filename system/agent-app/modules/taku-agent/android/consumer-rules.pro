# Hot-bundle split loader (hotbundle/HotBundleSplitLoader.kt) reaches these private members by name
# through reflection. R8 would otherwise rename or strip them in a minified release and the L2 split
# loader would silently stay uninstalled (split slots unlaunchable). Keep the names exactly as
# HotBundleSplitLoader.kt spells them; plugins/withTakuReactHost.test.js fails on any drift.
# The same file is appended to android/app/proguard-rules.pro by plugins/withTakuReactHost.js.
-keepclassmembers class com.facebook.react.runtime.ReactHostImpl {
  com.facebook.react.runtime.ReactHostDelegate reactHostDelegate;
}
-keepclassmembers class expo.modules.ExpoReactHostFactory$ExpoReactHostDelegate {
  com.facebook.react.bridge.JSBundleLoader _jsBundleLoader;
}
# TakuReactHost delegates ReactHost by `host`; the loader finds that field by type, so keep it.
-keepclassmembers class org.agentos.agent.home.TakuReactHost {
  com.facebook.react.ReactHost *;
}
# Live-OS installers (liveos/LiveOsHost.kt INSTALLERS) are found by class name; a Kotlin `object` through INSTANCE.
-keep class * implements org.agentos.agent.bridge.liveos.LiveOsHost$Installer {
  <init>();
  public static ** INSTANCE;
}
# Fusion Mode (bridge/fusion/FusionInstaller.kt HOST_CLASS) starts Home's FusionHost by class name, through its Kotlin
# `object` INSTANCE and `install(Application)`; FusionHost then loads its parts (FusionHost.PARTS, one per
# home/fusion/<part>) by class name too, each through INSTANCE or its no-argument constructor. Renamed or stripped,
# `fusion/state` says "Fusion Mode is not installed" and no part runs. home/fusion/FusionKeepRulesTest.kt pins these
# names against the real classes.
-keep class org.agentos.agent.home.fusion.core.FusionHost {
  public static ** INSTANCE;
  public void install(android.app.Application);
}
-keep class * implements org.agentos.agent.home.fusion.core.FusionHost$Part {
  <init>();
  public static ** INSTANCE;
}
