# On-device native Java development

A small native APK (a score keeper, counter, timer, checklist) is written, compiled, signed,
installed and launched on the phone itself by one command, usually within seconds. The image ships
the helper at `/system_ext/etc/taku/app-kit/build-native.sh`; the compiler, signing files and native
tools it calls live in `/data/local/agentos/light-app-lab` and are provisioned separately from the ROM.

## 1. Toolchain preflight

Check the real files before promising an app. The helper reads them from these two directories
(override with `APP_KIT_TOOLCHAIN_DIR` / `APP_KIT_NATIVE_DIR` only when they were provisioned elsewhere):

| Path | Used for |
| --- | --- |
| `/data/local/agentos/light-app-lab/toolchain/android.jar` | aapt2 link and D8 library |
| `/data/local/agentos/light-app-lab/toolchain/android.classes.jar` | ECJ compile classpath |
| `/data/local/agentos/light-app-lab/toolchain/ecj.jar` | Java compiler, run with `dalvikvm` |
| `/data/local/agentos/light-app-lab/toolchain/d8.dex` | class files → `classes.dex` |
| `/data/local/agentos/light-app-lab/toolchain/apksigner.dex` | sign and verify |
| `/data/local/agentos/light-app-lab/toolchain/debug.pk8`, `toolchain/debug.x509.pem` | the dedicated development signature |
| `/data/local/agentos/light-app-lab/native/` `aapt2`, `aapt`, `zipalign` and `lib/` | resource link, dex add, badging, alignment |

```sh
L=/data/local/agentos/light-app-lab
ls -l /system_ext/etc/taku/app-kit/build-native.sh \
  $L/toolchain/android.jar $L/toolchain/android.classes.jar $L/toolchain/ecj.jar \
  $L/toolchain/d8.dex $L/toolchain/apksigner.dex $L/toolchain/debug.pk8 $L/toolchain/debug.x509.pem \
  $L/native/aapt2 $L/native/aapt $L/native/zipalign
getprop ro.build.version.sdk
```

When any file is missing, name it to the user and stop or switch route: this helper is not an
installer, and account state or personal signing material must never be copied in. Never use a
different keystore for an update of an app built here.

## 2. Project

Create one directory per app under `/data/local/agentos/light-app-lab/generated/<app>/`, keep source,
data and build output there, and write only your own code:

```
<project>/AndroidManifest.xml        package, versionCode, <uses-sdk android:targetSdkVersion="SDK"/>, a launcher Activity
<project>/src/<package path>/MainActivity.java
<project>/res/                       optional; compiled with aapt2
<project>/assets/                    optional
```

Set `targetSdkVersion` to the device's `ro.build.version.sdk` and follow that level's permission and
foreground-service rules. Play Protect blocks apps built for an older Android
(`INSTALL_FAILED_VERIFICATION_FAILURE`), so the helper stops before compiling with
`BUILD_STATUS=target_sdk_missing` or `BUILD_STATUS=target_sdk_too_old` when the manifest targets less.
It reads the value from the manifest as aapt2 linked it, so any valid XML spelling works. Declare the
launcher Activity with `android.intent.action.MAIN` / `android.intent.category.LAUNCHER` so the app
appears in the launcher and the helper can start it.

Use Android framework classes only, Java 16 or earlier (ECJ `-16`, D8 `--min-api 30`). Build the UI
in code or with `res/` layouts; persist state with `SharedPreferences` or a file in the app's own
data directory. Gradle, AndroidX, Kotlin and third-party libraries are not available.

## 3. Build, install and launch

One command does ECJ → D8 → aapt2/aapt → zipalign → apksigner (sign and verify) → `pm install` →
`am start`, using the actual background display ID from the current Harness context:

```sh
TAKU_APP_DISPLAY=<backgroundDisplayId> sh /system_ext/etc/taku/app-kit/build-native.sh <project>
```

`sh /system_ext/etc/taku/app-kit/build-native.sh --install-only <project>` builds the same way but
installs with `pm install --user current` and does not launch, so it needs no display. The helper
prints the APK's `sha256sum` last.

The helper reports the install on one `INSTALL_STATUS=` line, and the app is launched only after a confirmed install:

| Status | Exit | Meaning and next step |
| --- | --- | --- |
| `waiting_for_user` | (still running) | A Play Protect verifier or package-installer page took focus after this install began and the install is still blocked. An ordinary Play Store page does not count. You cannot read the page: ask the user to respond there. Their answer is not the result; wait for the final status. |
| `installed` | 0 | The package is installed with this APK's `versionCode`. |
| `cancelled` | 4 | The user or a restriction stopped it (`INSTALL_FAILED_ABORTED`, `INSTALL_FAILED_USER_RESTRICTED`). Do not retry without asking. |
| `blocked` | 3 | Package verification refused it (`INSTALL_FAILED_VERIFICATION_FAILURE` / `_TIMEOUT`). Ask the user for the reason shown, fix the cause (usually the target SDK) and rebuild. An "install anyway" answer applies to a new install, not this failed one. |
| `target_sdk_too_old` | 3 | `INSTALL_FAILED_DEPRECATED_SDK_VERSION`: raise `targetSdkVersion`. |
| `failed` | 1 | Any other `CODE=` (or `VERSION_MISMATCH`); read `build/install.log`. |

A compile error exits non-zero before any `INSTALL_STATUS=` line: fix the reported Java and run the
same command again. Diagnose from the status and code before retrying; repeating the same install
does not change a verification result.

## 4. Acceptance

Report build, install, on-screen behaviour and real data results separately. Confirm the package and
`versionCode` (`dumpsys package <package>`) and that the Activity is actually displayed. Test the
meaningful interactions and persistence, then restore test settings. For a requested update raise
`versionCode`, keep the same signature and let the helper reinstall with `pm install -r`; never
uninstall to hide an update failure, which would also delete the user's data.

A generated ordinary APK does not inherit Agent root permissions. For an Agent-callable business
interface, keep UI and API on the same business implementation. Android ContentProvider is one tested
option; expose it under an explicit permission appropriate to the caller. Validate parameters and real
state, because the `content` CLI can print an application exception while returning exit code zero.
