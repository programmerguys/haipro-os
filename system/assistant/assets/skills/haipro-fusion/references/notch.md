# Notch: tasks, needs-you cards, lit results (FM-1)

The notch shows the phone's and the Macs' work in three quiet states. A 2 dp line under the camera means something
runs. A card means something needs the user. A line lit for 10 s means a result is ready. A one-line hint covers
short answers to the user's own actions and failures that happened outside any chat. Nothing on the notch
vibrates, plays a sound or takes focus.

Everything below uses the same data the notch draws from: the snapshot `fusion/status` (`tasks`, `counts`,
`budget`) and Home's provider.

## Broker actions (`content call --uri content://org.agentos.assistant.open-access --method <action> --arg '<json>'`)

| Action | Arguments | Answer |
| --- | --- | --- |
| `fusion/task/list` | — | `{tasks: [task…], counts: {running, needs, done}}`, the same list as the snapshot |
| `fusion/task/get` | `taskId` | `{task, answer?}`; `answer` is `{askId, optionId, at}` once the card was answered |
| `fusion/task/answer` | `taskId`, `askId`, `optionId` | Answers a needs card the way its button does. A phone question goes to its open card (the same path as tapping it in the chat). An event proposal: `approve` = `events/confirm`, `reject` = `events/decline`, `later` = `events/snooze` 60 min |
| `fusion/task/hide` / `unhide` | `taskId` | Keeps the task off the notch whatever it does next. It stays in the -1 page |
| `fusion/task/open` | `taskId` | `{taskId, threadId, state}`. Opening an ended task counts as seeing it: it never lights again |
| `fusion/task/track` | `taskId` | "Do it in the background": the line shows without the 20 s wait |
| `fusion/task/inject` | `state` (`running needs done failed stopped`), `title`, `id` (`probe-…`, replaces that probe), `ageMs`, `threadId`, `progress {done,total}`, `needs {text, options: [label…]}`, `result`, `tracked` | A probe task (`source: "probe"`, in memory only) for tests and demos. Never inject unless the user asked for a test |
| `fusion/task/clear` | `taskId`? | Removes one probe, or all of them |
| `fusion/notch/shown` | `taskId`, `kind` (`needs`, `hint`, `silenced`), `hourLimit`? | Home's report of a system-caused card or hint (it spends the hourly budget once per task and kind). Not for the Agent |
| `fusion/ledger/get` | — | `{budget, day, stamps, hidden, tracked, answered}` |
| `fusion/ledger/reset` | `what`: `budget` (default), `hidden`, `all` | Clears the book. Only when the user asks |

A task in the snapshot: `id`, `source` (`task` = phone, `event` = event proposal, `delegate` = Mac, `probe`),
`state`, `title`, `origin {node, nodeLabel, agent}`, `threadId`, `startedAt`, `updatedAt`, `progress`, `needs
{askId, text, options [{id, label, primary?}], answerable}`, `result {text}` (the first 1200 code points), `ack`,
`tracked`, `hidden`. A needs card with `answerable: false` can only be looked at, for example a confirmation with
facts, or a sign-in. A phone task waiting on a question (`ask_user` / `confirm_action`) is `needs` with
`hidden: true` while that question has its own system card over other apps: the notch does not show a second one,
and `fusion/task/answer` still answers it.

Error codes: `FUSION_TASK_NOT_FOUND`; `FUSION_ASK_CLOSED` (already answered, by anyone); `FUSION_ASK_STALE` (the
task no longer asks that); `FUSION_OPTION_INVALID`; `FUSION_ANSWER_UNSUPPORTED` (view-only cards, and Mac asks until
FM-6B); `FUSION_ARGUMENT_INVALID`; `FUSION_PROBES_FULL` (32 probes); `FUSION_GROUP_UNAVAILABLE` (FM-1 is not
installed).

## Home (`content://org.agentos.agent.home-assistant`)

- `fusion/state` → `{notch: {…}}`: `presentation` (`idle line lit hint needs card`), `taskId`, `askId`,
  `remainingMs`, `text`, `solid`, `progress`, `flash` (`green` / `red`), `queue` (needs waiting for the one card),
  `lit` (tasks already lit once), `fidelity` (`trusted` = opacity 1, `alpha80` = drawn at 0.8), `lineWindow`,
  `hintWindow`, `seq` (snapshot), `admissionSeq` / `paramsSeq` (policy table versions).
- `fusion/act {part: "notch", action}`:
  - `hint {text, cause?, plain?, permission?}`: one line, at most 24 code points (`hintMaxChars`). `cause` is
    `UserActionResult` (default) or `TaskFailureOutsideChat`. Anything else is refused with `FUSION_SURFACE_CAUSE`.
  - `answer {taskId, askId, optionId}`: presses that button.
  - `dismiss`: the open card goes away, as when the user swipes it.
  - `open`: opens the lit result, as when the user taps the capsule.
  - `refresh`: re-reads now.

From the Mac: `haipro fusion task list|get|answer|hide|unhide|open|track|inject|clear|ledger|notch`.

## How the notch decides

The `fusion.notch.admission` table runs for every task on every snapshot (`haipro live policybus status --id
fusion.notch.admission`). By default:

- Running: a line once the task is 20 s old, or at once after "do it in the background". No line in that
  conversation, on a locked screen or in full-screen apps.
- Needs: the card, one at a time. A second one, a locked screen, another card or the user's own input bar turns it
  into a solid line. So does an empty budget: 2 system-caused cards or hints per hour (`fusion.notch.params
  hourLimit`).
- Done: the line flashes green and stays lit 10 s with an icon-only capsule. Tapping the capsule opens the reply.
  A result that arrives on a dark or locked screen lights after the next unlock, within an hour. Each task lights
  once. A short answer to something the user just did becomes a hint instead.
- Failed: in a conversation, a red flash and then a lit line. Outside any chat, a plain hint while the budget
  lasts, otherwise only the flash.

Pushing a table with no rows and default `none` turns all of this off. A conversation the user left then opens its
card again, as before Fusion.

## Grouped task results

For a LiveOS comparison, `fusion/task/list` may include a phone task's `turnId` and `groupDisposition`
(`groupId, generation, expiresAtMs, taskId, threadId, turnId, deferDone`). A valid lease defers only that
member's ordinary success on the island and legacy reply card. A question or failure keeps its normal path.
Existing task records and low-priority status notifications remain available.

Use `content call --uri content://org.agentos.agent.home-assistant --method fusion/state --arg '{}'`.
`notch.groupAcks` must contain both exact, unexpired members at the current generation. A missing, old, stale
or unavailable reply gives no assurance that individual success alerts are deferred. An ACK confirms the host
read the policy. It cannot prove that a summary was actually displayed.

The group result appears in the feed as a `workspace` item named `live-group:<groupId>`. Edits retain this ID
to avoid new result alerts. Its full-view action opens the first member's conversation. Group details remain
available through `livecap/group/get` with `groupId`. If a source is missing, for example when the host has
dropped the original member from its recent list, report that the group alert could not be verified.
`notch.decisionIds` can be correlated with `policy/trace` for sampled admission decisions.

## Rules

- Never answer a needs card for the user unless they said what to answer, and never `reset` the ledger on your own.
- Do not inject probe tasks on the user's phone unless they asked for a test, and `clear` them afterwards.
- A hint is for something the user just did or a failure they cannot see elsewhere. It is not for news.
