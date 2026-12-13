# Disposable Hermes tests for callback repairs

This is a local Android development APK for an offline ARM64 AOSP emulator. It has no launcher activity, platform signature, runtime permissions, React host or persistent session state. The installed launcher and the hot bundle loading path stay unchanged. No piece of the probe belongs on a user's daily device.

## Build and reproduce

Run in the worktree root. This build consumes the signed ARM64 development Agent APK and the exact release archives already cached by the matching local Android build. It verifies SHA-256 for each input library and header archive. Use JDK 17+, the Android SDK platform and Build Tools 36, the NDK 28.0.13004108 macOS toolchain, Python 3 and zip. No network is required. The output directory must be new.

```sh
bash flavors/haipro/liveos/probe/build.sh "$AGENT_APK" out/test-probe
(cd out/test-probe && shasum -a 256 -c artifacts.sha256)
```

The APK is signed using a fresh, disposable test identity. Each build has a different digest. Use a clean dedicated AVD without a prior copy. The test expects root adbd, user 0, enforcing SELinux, and no active default network route. Verify the serial and AVD name before installation.

```sh
set -eu
case "$SERIAL" in emulator-[0-9]*) ;; *) exit 1 ;; esac
test "$(adb -s "$SERIAL" emu avd name | head -1 | tr -d '\r')" = "$AVD"
test "$(adb -s "$SERIAL" shell getprop ro.kernel.qemu)" = 1
test -z "$(adb -s "$SERIAL" shell pm path org.agentos.liveprobe)"
adb -s "$SERIAL" install out/test-probe/LiveProbe.apk
python3 -B flavors/haipro/liveos/probe/test_probe.py --serial "$SERIAL" --avd "$AVD" \
  --apk out/test-probe/LiveProbe.apk --out out/test-probe/results.json
```

Start the local development author as described in [the guide](../../../../docs/live-os/local-author.md). Include `-Dhaipro.liveui.checkTypes=1` and `-Dhaipro.liveui.probeSha256=<SHA-256 of installed LiveProbe.apk>`. The package path and APK digest are checked before and after the probe exchange. The private trace links the checked preview, function body and test input by digest. A test never authorizes publication on its own.

## What the result covers

The model generates a synthetic fixture and a Boolean expression. The broker supplies the parser-verified body unchanged. Setup, invocation and assertion are separate source programs in one disposable runtime. A second, fresh runtime repeats the same fixture with an empty body. A result is positive only if the first observation changes from false to true while the empty-body observation remains false. The service executes only synchronous JavaScript. An unexpected input, compiler error, unconfirmed result, exception or timeout prevents confirmation. Setup and assertions are model-authored and can be incomplete, non-deterministic or stateful.

No real component, event parameters, native services, user files or React closures are attached to this VM. The compiler refuses to certify async and parameterized arrows for this mode. TypeScript-only syntax or JSX in the extracted block may fail to parse in Hermes. Initial proposals and changes outside the scoped repair path remain untested. Real UI validation is still required. The APK is a development dependency and the ordinary author path has no dependency on its presence when the flag is absent.

The underlying one-shot command, limits and status values are documented in the [on-device reference](../../../../system/assistant/assets/skills/haipro-live-os/references/liveui.md). The provider uses a bounded in-memory pipe, an 8 s exchange deadline, two active jobs, at most eight retained jobs and a 30 s unread result TTL. The worker's 1500 ms limit and 32 MiB JS heap target are separate from those transport limits. Never supply secrets or user data. Every test here uses synthetic inputs.

## Additional Android regressions

`tests/ProbeObserverTest.java` runs the Broker's actual recorder against synthetic callbacks,
including attempts to replace the recorder and its argument array. It checks only the last
call to each tracked function. Nested argument objects are still references. A positive
result does not establish that the real UI behaved correctly or emitted only one event.

`tests/ProbeTransportTest.java` calls the real Broker exchange three times with synthetic data. `tests/ProbeReplayTest.java` invokes the installed model with the same test-generation grammar used by the author, then compares archived function bodies using exactly one generated test. The latter does not invoke the composer, edit source, or deploy a version. Only previously published development evidence is used. `tests/prepare-replay.cjs` extracts the original blocks by AST and does not generate any test or expected result.

To reproduce from the repository root, build `system/assistant` first. Use the same isolated emulator, the same signed probe APK, and the matching Broker JAR and local model. Stop other inference on that emulator first. Read `BROKER` as the absolute on-device path of the verified, uncompressed JAR. `APK` is the local probe file and `RUNNER_SHA` is the installed runner digest from the local author guide.

```bash
set -eu
source scripts/android-env.sh
case "$SERIAL" in emulator-[0-9]*) ;; *) exit 1 ;; esac
test "$(adb -s "$SERIAL" emu avd name | head -1 | tr -d '\r')" = "$AVD"
test "$(adb -s "$SERIAL" shell getprop ro.kernel.qemu)" = 1
test "$(adb -s "$SERIAL" shell id -u)" = 0
test "$(adb -s "$SERIAL" shell getenforce)" = Enforcing
test "$(adb -s "$SERIAL" shell am get-current-user)" = 0
test -z "$(adb -s "$SERIAL" shell 'ip route show table all | grep "^default" | grep -v "dev dummy0 " || true')"
[[ "$BROKER" =~ ^/data/local/tmp/[a-zA-Z0-9_.-]+[.]jar$ ]]
[[ "$RUNNER_SHA" =~ ^[a-f0-9]{64}$ ]]
test "$(adb -s "$SERIAL" shell sha256sum "$BROKER" | cut -d' ' -f1)" = "$(shasum -a256 system/assistant/out/task-broker.jar | cut -d' ' -f1)"
SHA="$(shasum -a256 "$APK" | cut -d' ' -f1)"
D="$(mktemp -d)"
P=flavors/haipro/liveos/probe
mkdir "$D/classes" "$D/dex"
CP=system/assistant/out/broker-classes.jar
"$JDK/bin/javac" --release 17 -cp "$CP:$ANDROID_JAR" -d "$D/classes" "$P"/tests/*.java
"$JDK/bin/jar" --create --file "$D/tests.jar" -C "$D/classes" .
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --classpath "$CP" --output "$D/dex" "$D/tests.jar"
"$JDK/bin/jar" --create --no-compress --file "$D/driver.jar" -C "$D/dex" classes.dex
TEST="/data/local/tmp/probe-test-$(shasum -a256 "$D/driver.jar" | cut -c1-16).jar"
adb -s "$SERIAL" shell test ! -e "$TEST"
adb -s "$SERIAL" push "$D/driver.jar" "$TEST"
adb -s "$SERIAL" shell chmod 444 "$TEST"
test "$(adb -s "$SERIAL" shell sha256sum "$TEST" | cut -d' ' -f1)" = "$(shasum -a256 "$D/driver.jar" | cut -d' ' -f1)"
node "$P/tests/prepare-replay.cjs" >"$D/pair.json"
for NAME in ProbeTransportTest ProbeObserverTest ProbeReplayTest; do
  adb -s "$SERIAL" shell -T "CLASSPATH=$TEST:$BROKER app_process -Dhaipro.liveui.localAuthor=1 -Dhaipro.liveui.checkTypes=1 -Dhaipro.liveui.probeSha256=$SHA -Dhaipro.liveui.runnerSha256=$RUNNER_SHA /system/bin org.agentos.lab.$NAME" <"$D/pair.json"
done
```
