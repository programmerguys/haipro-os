"""Per-utterance steering. One serial model writer, one serial signed publisher.

The reader never waits for the model. A revision simply describes where a
snapshot ends in the ordered input list. The list and TSX are not telemetry.
"""
from dataclasses import dataclass, field
from queue import Queue
import re
from time import monotonic, monotonic_ns

import early
import measure
import milestones
import ui_agent


# The first command can be followed by a quantity modifier during preflight.
# A different task or a replacement of an existing quantity must still supersede it.
_QUANTITY = re.compile(
    r"(?<![\d一二三四五六七八九十百千零两])"
    r"(?:\d{1,7}|[一二三四五六七八九十百千零两]{1,7})"
    r"(?:分钟|小时|秒钟?|天|周|个月|公里|千米|米|公斤|千克|元|人|次|项|组|个|条|页|minutes?|hours?|seconds?)的?"
)


def adds_quantity(first, newer):
    def normalize(text):
        return re.sub(r"[。、，,！!？?\s]+", "", text.casefold())
    before, after = map(normalize, (first, newer))
    # An unchanged article (做一个… → 做一个… ) is not a replaced value.
    if len(before) < 3 or re.search(r"\d", before) or _QUANTITY.search(before.replace("一个","")):
        return False
    # Check all the surrounding words. A mere common prefix is insufficient.
    for m in _QUANTITY.finditer(after):
        left, right = after[:m.start()], after[m.end():]
        if left+right == before:
            return True
        if left.startswith(before) and not right and left[len(before):] in {
                "时长", "时长为", "时长是", "设为", "设置为", "默认", "共", "为", "每次", "总长"}:
            return True
    return False


@dataclass(frozen=True)
class Batch:
    revision: int
    after: int
    requests: tuple[str, ...] = field(repr=False)
    final: bool
    claimed_ns: int
    base_revision: int
    issue: str = field(default="", repr=False)
    prior_issue: str = field(default="", repr=False)

    @property
    def revisions(self):
        return list(range(self.after + 1, self.revision + 1))


@dataclass(frozen=True)
class Candidate:
    batch: Batch
    text: str = field(repr=False)
    end_ns: int
    turn: int


class Voice(early.Voice):
    """All changes and the publication boundary use the same short critical section."""

    def __init__(self):
        super().__init__(True)
        self.requests = []
        self.terminal = False
        self.feedback = None
        self.accepted = False
        self.results = Queue()
        self.draft_repaired = False
        self.rejected_source = None

    def emit(self, evt):
        kind = evt.get("type")
        with self.condition:
            if self.closed:
                return
            super().emit(evt)
            if self.failure:
                self.results.put(None)
                return
            if kind not in ("PANEL_PARTIAL", "PANEL"):
                return
            text = evt.get("text", "")
            final = kind == "PANEL"
            if (not isinstance(text, str) or not text.strip() or len(text) > 1000
                    or (not final and len(text.strip()) < 2)):
                return
            text = text.strip()
            if early.withdrawn(text):
                self.failure = "DRAFT_WITHDRAWN"
            elif self.terminal or (final and not self.ended):
                self.failure = "INVALID_FINAL_SEQUENCE"
            elif not final and self.requests and text == self.requests[-1]:
                return
            elif not final and len(self.requests) >= 4:
                self.failure = "TOO_MANY_PARTIALS"
            else:
                self.terminal = final
                self.feedback = None
                self.requests.append(text)
                self.events[-1].update(revision=len(self.requests), chars=len(text))
            if self.failure:
                self.results.put(None)
            self.condition.notify_all()

    def current(self, batch):
        with self.condition:
            self.require_live()
            return (batch.revision == len(self.requests) and
                    (self.terminal if batch.final else not self.ended))

    def publishable(self, batch, empty):
        with self.condition:
            if self.current(batch):
                return True
            return (empty and not self.terminal and not self.ended
                    and batch.revision == 1 and len(self.requests) == 2
                    and adds_quantity(*self.requests))

    def claim(self, cursor, base_revision=0, timeout=65, *, final_only=False):
        with self.condition:
            def ready():
                return (self.failure or self.closed or self.accepted or
                        ((self.terminal or (not final_only and not self.ended)) and
                         (len(self.requests) > cursor or self.feedback)))
            if not self.condition.wait_for(ready, timeout):
                raise measure.MeasurementError('STEER_WAIT_TIMEOUT')
            self.require_live()
            if self.accepted:
                return None
            issue = self.feedback if cursor == len(self.requests) else ""
            self.feedback = None
            if issue and not self.terminal:
                self.draft_repaired = True
            previous = self.rejected_source
            hint = previous[1] if previous and previous[0]==base_revision and not issue else ""
            self.rejected_source = None
            return Batch(len(self.requests), cursor, tuple(self.requests), self.terminal,
                         monotonic_ns(), base_revision, issue or "", hint)

    def rejected(self, batch, issue):
        # Use this feedback with the next real instruction even when a separate
        # repair would use up the final-turn budget. Never revive an old request.
        with self.condition:
            self.rejected_source = (batch.revision, issue)
            if not batch.issue:
                self.correct(batch, issue)

    def correct(self, batch, issue):
        with self.condition:
            # One speculative repair across all partials. Final has its own attempt.
            if self.current(batch) and (batch.final or not self.draft_repaired):
                self.feedback = issue or "The previous module failed validation."
                self.condition.notify_all()

    def finish(self):
        with self.condition:
            self.accepted = True
            self.condition.notify_all()

    def release(self):
        with self.condition:
            self.requests.clear()
            self.rejected_source = None
            self.feedback = None
            super().release()
            self.condition.notify_all()


def generate(key, system, batch, previous, timing, on_delta=None, channel=None):
    """Exactly one request per call. Earlier proposals may be fragments or restatements."""
    history = [{"role":"user", "content":text} for text in batch.requests[:batch.base_revision]]
    if previous:
        history.append({"role":"assistant", "content":previous})
    history.extend({"role":"user","content":text} for text in batch.requests[batch.base_revision:])
    if batch.issue or batch.prior_issue:
        history.append({"role":"user","content":"Fix this diagnostic in your latest source and keep all user requirements:\n"+(batch.issue or batch.prior_issue)[:1150]})
    if not previous and not batch.final and len(batch.requests)==1:
        return milestones.first(key, batch.requests[0], timing, monotonic()+9, system,
                                on_delta=on_delta, channel=channel, effort="medium")
    direction = """You are editing ONE working React Native file as the user speaks.
The user messages are ordered. Some restate the request, some append a detail.
Combine all distinct requirements, do not double-count repeated statements. The most recent
correction replaces only what it contradicts. If the user changes task, discard incompatible assumptions.
The assistant source is the last complete draft, not necessarily visible. Keep working behavior,
layout and storage field meanings for unchanged requirements. Return ONE complete self-contained
module, every import included, no separators. Preserve the user's explicit color and title choices.
If a visual component is requested, add a real named function component with typed props.
Only numbers and colors go to custom visuals; bind all writers directly to Action onPress.
Every requested action must work. No storage initialization. Never use saveData during rendering or in an effect. Only directly-bound Action onPress handlers may call saveData. Initial defaults are read-only fallback expressions. No NodeJS namespace.
For countdowns: on EVERY start and resume directly call props.saveData with a positive deadline in epoch ms.
Always read back props.data.deadline and props.data.remaining. Only the clock tick is local state.
The fresh screen MUST show the full configured duration. Empty props.data.remaining defaults to
the configured duration, never 0. Use a positive conventional duration if the user hasn't specified it yet. Render zero only for an expired countdown.
Use named imports useState and useEffect. Use a timestamp in local state updated
every 250ms. Derive seconds from any positive persistent deadline, even expired; clamp at zero.
Use 开始 for idle and 暂停 for running. Never render 继续 on an untouched tool.
Adding time extends the remaining value or absolute deadline, never changes the reset duration.
If adding seconds while paused or expired, increment the DISPLAYED number (including zero) and save
deadline:0 and remaining together in ONE saveData call. The idle/expired path must not keep a stale deadline.
Use clock imported from ../livekit. clock takes SECONDS, always display MM:SS using <Metric value={clock(secondsLeft)} size={62} /> with seconds directly. No conversion to milliseconds here. Use distinct named selectable buttons for different modes.
If drawing a dial, illuminate the remaining fraction with the requested accent.
Place tick marks at actual polar coordinates. The time belongs in a centered absolute View
inside the dial's square with pointerEvents="none". Keep the control row visible below.
"""
    if batch.final:
        direction += "This is the final request. Implement every requested action including the last one, with an explicit visible button for each requested control. Remove superseded choices. Arrange related secondary actions side by side in an equal-width row below the main value."
    else:
        direction += "The user is still speaking. Keep this fully functional draft compact and local, without placeholder controls."
    return milestones.source(milestones._complete(
        key, [{"role":"system","content":system+"\n"+direction}, *history],
        on_delta, timing, monotonic()+(27 if batch.final else 9), channel=channel))


def compose(voice, produce, results, turns):
    """Model writer. Never wait for a prior check or hot-cut before consuming queued input."""
    # Failed attempts advance only the mailbox cursor. Instructions since
    # the last usable draft still belong *after* that draft in model context.
    cursor, base_revision, working = 0, 0, ""
    try:
        while True:
            # Four input events plus repairs can exhaust a burst before the last
            # word. After three speculative calls, fold the rest into the final
            # turn, leaving room for one final check-driven repair.
            batch = voice.claim(cursor, base_revision, final_only=len(turns) >= 3)
            if batch is None:
                return
            voice.require_live()
            timing = dict(revision=batch.revision, revisions=batch.revisions,
                          kind="repair" if batch.issue else ("final" if batch.final else "draft"),
                          final=batch.final, base_sha=measure._sha(working) if working else "",
                          claimed_ns=batch.claimed_ns, base_revision=batch.base_revision)
            turns.append(timing)
            try:
                output = produce(batch, working, timing)
                if not ui_agent.source_ok(output):
                    raise milestones.InvalidStream("invalid_checkpoint")
            except Exception as exc:
                failure = re.match(r"^CEREBRAS_([0-9]{3})_",str(exc))
                if failure:
                    timing["http_status"] = int(failure[1])
                if batch.final or not early.recoverable(exc):
                    raise
                timing.update(abandoned=True, ended_ns=monotonic_ns())
                cursor = batch.revision
                continue
            timing["sha256"] = measure._sha(output)
            working, cursor, base_revision = output, batch.revision, batch.revision
            results.put(Candidate(batch, output, timing["completion_ns"], len(turns)))
    finally:
        results.put(None)


def drive(voice, pool, produce, validate, commit, confirm, report):
    """Single commit lane. Never allow stale validation, repairs or completions to overtake."""
    results = voice.results
    turns = report["turns"] = []
    worker = pool.submit(compose,voice,produce,results,turns)
    accepted = ""
    try:
        while True:
            candidate = results.get(timeout=85)
            if candidate is None:
                voice.require_live()
                worker.result()
                if not voice.accepted:
                    raise measure.MeasurementError("MISSING_FINAL_BUILD")
                return
            batch = candidate.batch
            row = dict(turn=candidate.turn, revision=batch.revision, final=batch.final,
                       provisional=not batch.final, source_ns=candidate.end_ns,
                       state="checking", check_ns=monotonic_ns())
            report["received"].append(row)
            if not voice.publishable(batch, not accepted):
                row["state"]="superseded"
                continue
            result = validate(candidate)
            row["checked_ns"]=monotonic_ns()
            if not voice.publishable(batch, not accepted):
                row["state"]="superseded"
                continue
            if not result["ok"]:
                row["state"]="rejected"
                row["diagnostics"] = sorted(set(re.findall(
                    r"\b(?:TS\d{3,5}|EARLY_[A-Z_]{2,40})\b", result["issue"])))
                if batch.issue and batch.final:
                    raise measure.MeasurementError("FINAL_CHECK_FAILED")
                voice.rejected(batch,result["issue"])
                continue
            source = result.get("prepared") or candidate.text
            if not ui_agent.source_ok(source):
                raise measure.MeasurementError("BAD_CHECKED_SOURCE")
            row["normalized"]=source!=candidate.text
            if batch.final:
                confirm()
            with voice.condition:
                if not voice.publishable(batch, not accepted):
                    row["state"]="superseded"
                    continue
                if not voice.current(batch):
                    row["pending_quantity"] = True
                if source == accepted:
                    row["state"]="confirmed_same" if batch.final else "unchanged"
                    row["sha256"]=measure._sha(source)
                else:
                    row["state"]="dispatching"
                    row["handoff_ns"]=monotonic_ns()
            if row["state"]=="dispatching":
                # The handoff above is the point of no return. A newer update may be
                # queued while this signed bundle is in flight, but cannot race it.
                commit(row,source)
                accepted=source
            voice.require_live()
            if batch.final:
                report["final_validated_ns"]=monotonic_ns()
                report["final_sha256"]=measure._sha(source)
                voice.finish()
    except BaseException:
        voice.release()
        raise

