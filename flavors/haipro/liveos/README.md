# Live-OS host tools

`scripts/haipro live TOOL [ARGS...]` runs `cli/TOOL.py`'s `main(argv) -> int`. A tool is any module in `cli/`
whose name matches `[a-z][a-z0-9_]*`; modules starting with `_` are shared helpers. Design and PR list:
[`docs/live-os/`](../../../docs/live-os/README.md).

| Path | What | PR |
| --- | --- | --- |
| `cli/inventory.py` | `inventory --serial SERIAL --json` reads system metadata, compares broker init/launcher declarations to the source tree and records the JAR digest and mount flags on one authorized device | [W1](../../../docs/live-os/whole-system.md) |
| `cli/coverage.py` | `coverage --check --json --paths`, optional `--target-files ZIP` | [W1](../../../docs/live-os/whole-system.md) |
| `cli/_adb.py` | `resolve_serial` (`--serial` → `$HAIPRO_SERIAL` / `$ANDROID_SERIAL` → the only device), `root_shell` (`sh -c` when `adb shell` is already uid 0, else `su 0 sh -c`), `atomic_push` (stage → `.part` with the reference directory's owner and SELinux label → `mv`) | A0 |
| `cli/policy.py` | `lint`, `replay`, `diff`, `gen-builtins [--check]` | A1 |
| `cli/policybus.py` | `put`, `status`, `revert`, `reset`, `trace`, `replay` | A3 |
| `cli/shell.py`, `shell/` | `units`, `golden`, `build`, `diff`, `cut`, `status`, `rollback`, `drill`; `units.json`, `guard.sh` | A4 |
| `cli/state.py` | `dump`, `diff` | B1 |
| `cli/hotpatch.py` | `kit build`, `kit push`, `enable`, `apply`, `status`, `reset` | B3 |
| `cli/evolve.py` | the ledger from the Mac | B4 |

Contract for `cli/shell.py` (A4) with `haipro ship --hot` (`flavors/haipro/ota/haipro_hot.py`):

- `ship_backend(repo_root: pathlib.Path) -> str | None`: `"tree"` or `"prebuilt"` when a unit APK can be built from
  this checkout, else `None`. While it is absent or answers `None`, SystemUI / Launcher3 changes block with exit
  code 3 and the plan prints the commands below as advisory.
- `build --unit U --backend B --out DIR` writes `DIR/U.apk`; `cut --unit U --apk PATH --json [--serial S]`.

Tests go in `flavors/haipro/tests/test_liveos_<tool>.py`; use `cli/_adb.py`'s `runner=` parameter for a fake adb.
