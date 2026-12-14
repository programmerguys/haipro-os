# The isolated region evaluator exposes one JNI method by its fully qualified name.
-keep class org.agentos.agent.bridge.regions.RegionProgramService {
  public <init>();
  native <methods>;
}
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
# A collected FileObserver stops watching: AOSP's ObserverThread holds observers weakly and FileObserver.finalize()
# calls stopWatching(). A field that only stores an observer is write-only to R8, which deletes it, and the watch dies
# at the first GC. The Pixel 9 release round lost Home's files/fusion watch about 300 ms after start this way: R8
# removed SharedDirectoryObserver$Entry.stop, the observer's only strong holder. Keep every field typed FileObserver
# (LivePolicy, HotBundleRuntime, SharedDirectoryObserver's AndroidWatch) and the chain from the object down to the
# watch. bridge/fusion/SharedDirectoryObserverKeepRulesTest.kt pins these names against the real fields.
-keepclassmembers class * {
  android.os.FileObserver *;
}
-keepclassmembers class org.agentos.agent.bridge.fusion.SharedDirectoryObserver {
  java.util.HashMap entries;
}
-keepclassmembers class org.agentos.agent.bridge.fusion.SharedDirectoryObserver$Entry {
  org.agentos.agent.bridge.fusion.SharedDirectoryObserver$Watch watch;
}
# Anti-brick escape hatch (bridge/hotbundle/EscapeHatchAndroid.kt). The receiver is named only in the module
# manifest (aapt2's manifest rules keep it today; this keeps it if those rules ever miss a merged library
# receiver), and the controller is the volume-key state machine the window wrapper feeds. Both are on the
# recovery path that must work when everything else is broken, so neither may be renamed or stripped.
# hotbundle/EscapeHatchKeepRulesTest.kt pins these names against the real classes and the manifest.
-keep class org.agentos.agent.bridge.hotbundle.EscapeHatchReceiver {
  public <init>();
  public void onReceive(android.content.Context, android.content.Intent);
}
-keep class org.agentos.agent.bridge.hotbundle.EscapeHatchController {
  *;
}
# Live shell Wave 2B (bridge/liveshell/). Expo instantiates its modules by the class names in expo-module.config.json
# (ExpoModulesPackageList, by reflection), the notification listener is named only in the module manifest, and the
# overlay's InsetsRegionHook hands the framework a java.lang.reflect.Proxy whose handler matches the hidden
# listener's method by name. Renamed or stripped, the control center loses its bridges, notification access binds
# to nothing, and the overlay could not turn touchable at all. liveshell/LiveShellKeepRulesTest.kt pins these names
# against the real classes, the manifest and expo-module.config.json.
-keep class org.agentos.agent.bridge.liveshell.control.SystemControlBridgeModule {
  public <init>();
}
-keep class org.agentos.agent.bridge.liveshell.notif.NotificationBridgeModule {
  public <init>();
}
-keep class org.agentos.agent.bridge.liveshell.overlay.OverlayWindowBridgeModule {
  public <init>();
}
-keep class org.agentos.agent.bridge.liveshell.notif.LiveNotificationListenerService {
  public <init>();
  public void onListenerConnected();
  public void onListenerDisconnected();
  public void onNotificationPosted(android.service.notification.StatusBarNotification);
  public void onNotificationRemoved(android.service.notification.StatusBarNotification);
}
-keep class org.agentos.agent.bridge.liveshell.overlay.InsetsRegionHook {
  *;
}
-keep class org.agentos.agent.bridge.liveshell.overlay.TouchableRegionController {
  *;
}
# Live shell native hosts (bridge/livehosts/, liveshell/overlay/LiveControlCenterLauncher.kt). Expo builds TakuLockCanvas
# and TakuSysApps from expo-module.config.json by class name; the two Activities and the automation receiver are named
# only in the module manifest. Renamed or stripped in a minified release, the lock canvas and system tools would bind
# to their in-memory mocks, `liveapp://` and the adb entries would resolve to nothing, and the hosts' first-frame
# watchdogs could never hear `reportReady`. livehosts/LiveHostsKeepRulesTest.kt pins these names against the real
# classes, the manifest and expo-module.config.json.
-keep class org.agentos.agent.bridge.livehosts.lock.LockCanvasBridgeModule {
  public <init>();
}
-keep class org.agentos.agent.bridge.livehosts.sysapps.SysAppsBridgeModule {
  public <init>();
}
-keep class org.agentos.agent.bridge.livehosts.lock.LiveLockCanvasActivity {
  public <init>();
}
-keep class org.agentos.agent.bridge.livehosts.sysapps.LiveSysAppActivity {
  public <init>();
}
-keep class org.agentos.agent.bridge.liveshell.overlay.LiveHostsReceiver {
  public <init>();
  public void onReceive(android.content.Context, android.content.Intent);
}
-keep class org.agentos.agent.bridge.liveshell.overlay.LiveControlCenterLauncher {
  public static ** INSTANCE;
  public void open(android.content.Context, java.lang.String);
}
# Living OS data bus (bridge/liveshell/data/). Expo builds TakuLiveData from expo-module.config.json by class name;
# renamed or stripped, every live surface would read an empty data bus. liveshell/LiveShellKeepRulesTest.kt pins the
# name against the real class and expo-module.config.json. (The camera-cutout island is SystemUI's: system/island.)
-keep class org.agentos.agent.bridge.liveshell.data.LiveDataBridgeModule {
  public <init>();
}

# Live Lab (bridge/livelab/): the launcher entry is named only in the manifest, and its card buttons come back through
# PendingIntents that name the class. Renamed, the "Live Lab" icon would start nothing. livelab/LiveLabKeepRulesTest.kt
# pins these against the real classes and the manifest.
-keep class org.agentos.agent.bridge.livelab.LiveLabActivity {
  public <init>();
}
-keep class org.agentos.agent.bridge.livelab.LiveLabIsland {
  public <init>(android.content.Context);
}
-keep class org.agentos.agent.bridge.livelab.LiveLabIslandPayloads {
  public static ** INSTANCE;
}
-keep class org.agentos.agent.bridge.livelab.LiveLabMorph {
  public static ** INSTANCE;
}

# Proactive scenes (bridge/livemorph/): the broker's `am broadcast -n org.agentos.agent/…LiveMorphReceiver` names the
# receiver class, and the manifest is the only other reference. Renamed, livemorph/trigger {island:true} would reach
# nothing. livelab/LiveLabKeepRulesTest.kt pins these against the real classes and the manifest.
-keep class org.agentos.agent.bridge.livemorph.LiveMorphReceiver {
  public <init>();
}
-keep class org.agentos.agent.bridge.livemorph.LiveMorphIsland {
  public <init>(android.content.Context);
}
-keep class org.agentos.agent.bridge.livemorph.LiveMorphIslandPayloads {
  public static ** INSTANCE;
}
