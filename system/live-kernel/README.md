# Live-OS kernel

Pure Java shared by the broker and TakuAgent. Nothing here may import `android.*`: the same sources are compiled
into `task-broker.jar` (`system/assistant/build.sh`) and into the `taku-agent` Expo module
(`modules/taku-agent/android/build.gradle`), and the host tests compile them with a plain JDK.

| Package | What | PR |
| --- | --- | --- |
| `com.haipro.live` | `LiveKernel` (version constant) | A0 |
| `com.haipro.live.policy` | policy kernel `haipro.policy/1`: parser, FSM / params / decision tables, `PolicyHost`, trace, replay | A1 |
| `com.haipro.live.state` | `StateCells` externalized state store | B1 |

This tree is part of the self-heal core (spec §0.5): it ships with the APK and the broker jar, never through a hot
lane. `haipro ship --hot` routes a change here to both the Priv-App and the broker tracks.

Design: [`docs/live-os/README.md`](../../docs/live-os/README.md).
