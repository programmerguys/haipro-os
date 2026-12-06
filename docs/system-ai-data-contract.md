# System AI settings: current data contract and integration status

System AI (input method, Memory, screen understanding, Jev decisions, Notebook filing and
other app scenes) runs on the user's Gemini subscription through Google's Antigravity CLI
(`agy acp`). The task service (Broker) starts agy itself from a trusted path and opens a
one-shot ACP session per request; there is no separate model gateway, provider list,
routing group or API key for text and image models.

## Current values

All values live in `Settings.Global`; a `settings put` replaces the **entire value**,
not an individual entry. Read the latest value before an edit and preserve unrelated
entries.

| Key | Shape | Meaning |
| --- | --- | --- |
| `taku_ai_enabled` | `1` / `0` | Master switch for system AI. |
| `taku_ai_audio_enabled` | `1` / `0` | Audio features switch. |
| `taku_ai_app_<app>` | `1` / `0` | Per-app switch. |
| `taku_system_ai_config` | JSON object | `{"version":2,"scenes":{"<scene>":"<Gemini model id>"},"updated_at":…,"updated_by":…}`. A scene that is absent (or holds a value that is not a Gemini model id, such as one written by an older build) follows the assistant's default Gemini model. |

Scene ids are stable: `assistant`, `memory.text`, `ime.text`, `ime.vision`, `screen`,
`agent-ui.text`, `org.agentos.audio.text`, `org.agentos.notebook.filing`, and other
app-specific `<app>.<role>` keys; preserve keys you do not own.

Credentials, headers and tokens must never be put in Settings. agy keeps its own Google
sign-in in its private profile `/data/local/agentos/acp/home` (SELinux `taku_secret_file`,
readable only by the task service); Taku never reads or copies it.

## Task service operations

Apps call the Broker's `systemAi` op rather than writing Settings directly:

* `read` returns the switches and per-app settings plus `models` (the Gemini models agy
  reports, each `{id,name,kind:"generation",imageInput:true,textInput:true}`),
  `connected` (agy installed and signed in), `scenes` (scene → model id, or empty to follow
  the default) and `defaultModel` (the assistant's Gemini model).
* `bindScene` `{scene, model}` binds a scene to a model; `model: ""` makes it follow the
  default again. Invalid scene ids and model ids are rejected (`INVALID_SCENE`,
  `INVALID_MODEL`).
* `generate`, `agentAction`, `resolve`, `notebookFile`, `resolveSocialSource` and
  `configure` keep their request shapes and run on Gemini through agy.

Errors surfaced to apps: `AGY_NOT_INSTALLED`, `AGY_SIGN_IN_REQUIRED`, other `AGY_*` codes
from the ACP runtime, and `MODEL_UNAVAILABLE`.

## Known gaps

* Settings provides atomic replacement of one key, not an atomic transaction or
  compare-and-swap across keys. Concurrent read/modify/write on
  `taku_system_ai_config` can lose updates; prefer `systemAi/bindScene`, which the task
  service serializes.
* Model availability comes from agy at request time. A scene bound to a model the
  account no longer offers fails with `MODEL_UNAVAILABLE` instead of silently switching.

GUI and CLI checks must be repeated against the final runtime and interface.
