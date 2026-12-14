# Live-OS kernel

Pure Java shared by the broker and TakuAgent. Nothing here may import `android.*`: the same sources are compiled
into `task-broker.jar` (`system/assistant/build.sh`) and into the `taku-agent` Expo module
(`modules/taku-agent/android/build.gradle`), and the host tests compile them with a plain JDK.

| Package | What | PR |
| --- | --- | --- |
| `com.haipro.live` | `LiveKernel` (version constant) | A0 |
| `com.haipro.live.policy` | policy kernel `haipro.policy/1`: parser, FSM / params / decision tables, `PolicyHost`, trace, replay | A1 |
| `com.haipro.live.state` | `StateCells` externalized state store | B1 |

The kernel currently ships through the APK, broker and both shell builds, with source-specific
exclusions. Those cold paths remain in the [system scope](../../docs/live-os/whole-system.md).
A service policy or program can change independently of this loader. A change to the loader
must account for all compiled consumers and preserve a separate recovery path.

Design: [`docs/live-os/README.md`](../../docs/live-os/README.md).
