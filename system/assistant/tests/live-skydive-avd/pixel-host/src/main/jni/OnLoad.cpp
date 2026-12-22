// Registers the built-in TurboModules used by this standalone React Native host.
// No third-party autolinked modules are needed here.
#include <DefaultTurboModuleManagerDelegate.h>
#include <FBReactNativeSpec.h>
#include <fbjni/fbjni.h>

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
  return facebook::jni::initialize(vm, [] {
    facebook::react::DefaultTurboModuleManagerDelegate::javaModuleProvider =
        &facebook::react::FBReactNativeSpec_ModuleProvider;
  });
}
