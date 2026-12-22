"""Interaction evidence for a separate replay of the generated stages on QA Home.

No emulator work at import. Public find()/wait_text()/tap() accept one label
or a list of alternative labels. Match visible Android text or content-desc.
Use first(folder) after stage one. Pass its result to continuity(folder, result)
after the remaining signed updates, in the same mount and state namespace.
"""
from __future__ import annotations

import base64
from contextvars import ContextVar
from contextlib import contextmanager
from dataclasses import dataclass
import json
from pathlib import Path
import re
import time
import unicodedata
from xml.etree import ElementTree as ET

_physical = ContextVar("_physical", default=None)

@contextmanager
def pixel9(device):
    if device.package != "org.haipro.liveos.stagehost":
        raise CheckError("WRONG_TEST_HOST")
    device._target()
    token = _physical.set(device)
    try:
        yield
    finally:
        _physical.reset(token)

def package():
    return _physical.get().package if _physical.get() is not None else PACKAGE


PACKAGE = "org.agentos.agent"
START = ("开始", "开始专注", "启动", "启动专注", "开始计时", "开始倒计时", "开始番茄钟", "开始番茄", "Start")
PAUSE = ("暂停", "暂停专注", "暂停计时", "暂停倒计时", "Pause")
ADD = ("+1", "+1分", "+1分钟", "+1min", "+1m", "加1分钟", "加一分钟", "加一分", "增加1分钟", "增加一分钟", "延长1分钟", "延长一分钟", "再加1分钟", "延时1分钟", "Add 1 minute")
RESET = ("重置", "重置计时", "重置计时器", "重置番茄钟", "复位", "重新计时", "Reset")
REST = ("休息", "短休", "短休息", "休息模式", "切换到休息", "切换休息", "切换至休息", "小憩", "Break", "Rest")
FOCUS = ("专注", "专注模式", "切换到专注", "切换专注", "切换至专注", "工作", "番茄", "Focus")
GROUPS = dict(start=START, pause=PAUSE, add=ADD, reset=RESET, rest=REST, focus=FOCUS,
              switch=("切换模式", "切换计时模式", "切换", "Switch mode"),
              resume=("继续", "恢复", "继续专注", "继续计时", "Resume"))
STAMP = 'echo QA_TIME=$(date +%s%N)'
TIMES = re.compile(rb"QA_TIME=([0-9]{19})")
TIMER = re.compile(r"(?<![0-9:])(?:00:)?(\d{1,2})(?::|分)([0-5]\d|\d(?=秒))秒?(?![0-9:])")
SEP = r"[\s,，、|/;；·•:：()（）\[\]]+"
META = re.compile(r"(?:\d{1,2}(?:分钟|分|min|m)?|(?:\d{1,2}:)?\d{1,2}:[0-5]\d|按钮|按键|双击激活|已选择|已选中|button)")


class CheckError(RuntimeError):
    """Only diagnostic codes and a known set of action names are exposed."""


@dataclass(frozen=True)
class Node:
    labels: tuple
    rect: tuple
    target: tuple | None


@dataclass(frozen=True)
class Screen:
    nodes: tuple
    start_ms: int
    end_ms: int


def _normalize(s):
    return ''.join(unicodedata.normalize("NFKC", s).casefold().split()).strip("⏸▶▷▸⏵⏯↺↻⟳️⏱🍅")


def _matches(raw, labels):
    value = _normalize(raw)
    if value in labels:
        return True
    # Combined accessibility labels often contain the duration or a role.
    parts = [s for p in re.split(SEP, raw) if (s := _normalize(p))]
    if any(s in labels and all(x == s or META.fullmatch(x) for x in parts) for s in parts):
        return True
    for label in labels:
        if label and not label[-1].isdigit() and value.startswith(label) and META.fullmatch(value[len(label):]):
            return True
        if label and not label[0].isdigit() and value.endswith(label) and META.fullmatch(value[:-len(label)]):
            return True
    return False


def _rect(s):
    match = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", s)
    if match:
        left, top, right, bottom = map(int, match.groups())
        if right > left and bottom > top:
            return left, top, right, bottom


def _parse(raw):
    i, j = raw.find(b"<hierarchy"), raw.find(b"</hierarchy>")
    if not (0 <= i < j and len(raw) < 3_000_000):
        raise CheckError("NO_UI_TREE")
    stamps = _times(raw)
    try:
        tree = ET.fromstring(raw[i:j+len(b"</hierarchy>")])
    except ET.ParseError:
        raise CheckError("INVALID_UI_TREE") from None
    if len(tree) != 1 or tree[0].get("package") != package():
        raise CheckError("UNEXPECTED_WINDOW")
    frame = _rect(tree[0].get("bounds", ""))
    if not frame:
        raise CheckError("INVALID_WINDOW_BOUNDS")
    nodes = []

    def add(el, parent=None):
        a = el.attrib
        if (a.get("package") != package() or a.get("password") == "true"
                or a.get("visible-to-user") == "false" or a.get("enabled") == "false"):
            return
        box = _rect(a.get("bounds", ""))
        if not box or box[0] < frame[0] or box[1] < frame[1] or box[2] > frame[2] or box[3] > frame[3]:
            return
        target = box if a.get("clickable") == "true" else parent
        labels = tuple(value for key in ("text", "content-desc") if (value := a.get(key, "").strip()))
        if labels:
            nodes.append(Node(labels, box, target))
        for child in el:
            add(child, target)
    add(tree[0])
    return Screen(tuple(nodes), *stamps)


def _times(raw):
    stamps = [int(ms) // 1_000_000 for ms in TIMES.findall(raw)]
    if len(stamps) != 2 or not 0 <= stamps[1] - stamps[0] < 18000:
        raise CheckError("CLOCK_UNAVAILABLE")
    return stamps


def _guard():
    if _physical.get() is not None:
        device = _physical.get()
        device._target()
        return device
    import liveui as ui
    if ui.ADB[-2:] != ["-s", "emulator-5588"]:
        raise CheckError("WRONG_DEVICE")
    try:
        ui._target()
    except Exception:
        raise CheckError("HOME_NOT_READY") from None
    return ui


def _command(cmd, timeout):
    ui = _guard()
    try:
        return ui._cmd(ui.ADB + ["exec-out", cmd], timeout=timeout)
    except Exception:
        raise CheckError("DEVICE_COMMAND_FAILED") from None


def _probe_result(raw):
    if len(raw) > 186000:
        raise CheckError("PROBE_LIMIT")
    lines = raw.splitlines()
    for key in (b"NO_AUTOMATION", b"NO_ROOT", b"TARGET", b"WINDOW_CHANGED", b"LIMIT",
                b"UNEXPECTED_NODE", b"SNAPSHOT_FAILED", b"WRONG_APP", b"PROTECTED_ROOT",
                b"ROOT_BOUNDS", b"ACCESS_DENIED"):
        if b"INSTRUMENTATION_RESULT: stage_error=" + key in lines:
            raise CheckError("PROBE_" + key.decode("ascii"))
    prefix = b"INSTRUMENTATION_RESULT: stage_tree="
    payloads = [line[len(prefix):] for line in lines if line.startswith(prefix)]
    if len(payloads) != 1 or lines.count(b"INSTRUMENTATION_CODE: -1") != 1:
        raise CheckError("PROBE_NOT_READY")
    try:
        tree = base64.b64decode(payloads[0], validate=True)
    except ValueError:
        raise CheckError("PROBE_ENCODING") from None
    if len(tree) > 131072:
        raise CheckError("PROBE_LIMIT")
    return _parse(tree)


def _screen():
    # Instrumentation targets its own no-permission test process. No idle wait,
    # no screenshots, no event injection. _command calls liveui._target first.
    name = "Pixel9QA" if _physical.get() is not None else "emulator-5588"
    command = (f"am instrument -w -r -e serial {name} "
               "org.haipro.liveos.stageprobe/.StageProbe")
    return _probe_result(_command(command, 12))


def _match(screen, labels, clickable):
    labels = {_normalize(s) for s in ([labels] if isinstance(labels, str) else labels)}
    if not labels or "" in labels:
        raise CheckError("INVALID_LABEL")
    matches = {}
    for node in screen.nodes:
        if clickable and not node.target:
            continue
        if any(_matches(s, labels) for s in node.labels):
            box = node.target if clickable else node.rect
            matches[box] = node
    if len(matches) > 1:
        raise CheckError("AMBIGUOUS_CONTROL")
    return next(iter(matches.values()), None)


def _actions(screen):
    names = []
    for key, group in GROUPS.items():
        try:
            if _match(screen, group, True):
                names.append(key)
        except CheckError:
            names.append(key+"?")
    return names


def find(labels, *, clickable=False, screen=None):
    """One fresh dump unless a Screen is supplied. Returns None when absent."""
    return _match(screen or _screen(), labels, clickable)


def _wait(labels, timeout, clickable):
    until = time.monotonic() + max(0, min(timeout, 30))
    while True:
        screen = _screen()
        node = _match(screen, labels, clickable)
        if node:
            return screen, node
        if time.monotonic() >= until:
            raise CheckError("LABEL_NOT_FOUND visible=" + ",".join(_actions(screen)))
        time.sleep(.18)


def wait_text(labels, timeout=7, *, clickable=False):
    return _wait(labels, timeout, clickable)[1]


def _press(node):
    if not node.target:
        raise CheckError("NOT_CLICKABLE")
    left, top, right, bottom = node.target
    x, y = (left + right)//2, (top + bottom)//2
    # The target check immediately precedes each input. No arbitrary label or
    # content from the device is interpolated into this command.
    activity = ("org.haipro.liveos.stagehost/org.haipro.liveos.stagehost.MainActivity" if _physical.get() is not None else
                "org.agentos.agent.home.HomeActivity")
    cmd = (f"dumpsys window | grep mCurrentFocus | grep -Fq '{activity}' || exit 1; "
           + STAMP + f"; input tap {x:d} {y:d} && " + STAMP)
    start, end = _times(_command(cmd, 7))
    return dict(start_ms=start, end_ms=end)


def tap(labels, timeout=7):
    return _press(wait_text(labels, timeout, clickable=True))


def _timer(screen):
    choices = {}
    # A generated dial can have separate adjacent minute and second text nodes.
    # Accept only a single unambiguous pair of explicit units outside controls.
    parts = {"分": set(), "秒": set()}
    for n in screen.nodes:
        for label in n.labels:
            text = _normalize(label)
            unit = re.fullmatch(r"(\d{1,2})(分|秒)", text)
            if unit and n.target is None:
                parts[unit[2]].add((int(unit[1]), n.rect))
            for m in TIMER.finditer(text):
                seconds = int(m[1]) * 60 + int(m[2])
                height = n.rect[3] - n.rect[1]
                rank = (n.target is None, m[0] == text, height)
                choices[seconds] = max(choices.get(seconds, (False, False, 0)), rank)
    if len(parts["分"]) == len(parts["秒"]) == 1:
        mins, m = next(iter(parts["分"]))
        secs, s = next(iter(parts["秒"]))
        height = max(m[3] - m[1], s[3] - s[1])
        dx, dy = max(m[0], s[0]) - min(m[2], s[2]), max(m[1], s[1]) - min(m[3], s[3])
        if secs < 60 and (dy <= 0 and dx <= height or dx <= 0 and dy <= height):
            choices[60*mins + secs] = (True, True, height)
    values = sorted(choices, key=choices.get, reverse=True)
    if not values:
        raise CheckError("NO_COUNTDOWN")
    if len(values) > 1 and choices[values[1]] == choices[values[0]]:
        raise CheckError("AMBIGUOUS_COUNTDOWN")
    return values[0]


def _expect(value, code):
    if not value:
        raise CheckError(code)


def _elapsed(earlier, later):
    lower = later["start_ms"] - earlier["end_ms"]
    upper = later["end_ms"] - earlier["start_ms"]
    elapsed = earlier["seconds"] - later["seconds"]
    _expect(lower >= 0 and elapsed > 0, "NO_DECREMENT")
    # A ceil-to-seconds readout lags elapsed time by <1s. The observed QA clock
    # also refreshes every 250ms. Allow one such tick, never a stalled or reset value.
    slack_ms = 1000 + 250
    _expect(lower-slack_ms <= elapsed*1000 <= upper+slack_ms, "CLOCK_DRIFT_OR_RESET")
    return dict(decrement=elapsed, min_ms=lower, max_ms=upper, display_slack_ms=slack_ms)


class _Checks:
    def __init__(self, folder, phase):
        self.folder = Path(folder)
        self.folder.mkdir(mode=0o700, exist_ok=True, parents=True)
        self.name = self.folder / ("checks-" + phase + ".json")
        self.result = dict(ok=False, phase=phase, readings={}, actions={})
        self.step = phase

    def _shot(self, name):
        ui = _guard()
        dest = self.folder / ("check-" + name + ".png")
        if dest.is_symlink():
            raise CheckError("BAD_SCREENSHOT_PATH")
        ui._capture(dest)
        return dest.name

    def observe(self, name, screen=None):
        self.step = name
        if screen is None:
            screen = _screen()
        row = dict(start_ms=screen.start_ms, end_ms=screen.end_ms, controls=_actions(screen))
        self.result["readings"][name] = row
        row["seconds"] = _timer(screen)
        row["screenshot"] = self._shot(name)
        return row

    def press(self, name):
        self.step = name
        if name in ("rest", "focus"):
            screen = _screen()
            button = _match(screen, GROUPS[name], True)
            if button is None:
                # A generic toggle is safe only when the visible current mode
                # explicitly names the opposite state.
                current = "rest" if name == "focus" else "focus"
                active = _match(screen, GROUPS[current], False)
                button = _match(screen, GROUPS["switch"], True)
                if active is None or button is None:
                    raise CheckError("MODE_NOT_FOUND visible=" + ",".join(_actions(screen)))
            result = _press(button)
        else:
            result = tap(GROUPS[name])
        self.result["actions"][name] = result
        time.sleep(.36)
        return result

    def save(self):
        if self.name.is_symlink():
            raise CheckError("BAD_CHECK_PATH")
        self.name.write_text(json.dumps(self.result, indent=2, ensure_ascii=False) + "\n")

    def run(self, action, *args):
        try:
            action(*args)
            self.result["ok"] = True
        except Exception as exc:
            code = str(exc) if isinstance(exc, CheckError) else "CHECK_IO_FAILURE"
            self.result.update(error=code, failed_step=self.step)
            try:
                self.result["failure_screenshot"] = self._shot("failure-" + self.step)
            except Exception:
                self.result["failure_screenshot"] = None
            raise CheckError(self.step + ": " + code) from None
        finally:
            self.save()
        return self.result

    def start(self):
        initial = self.observe("initial", _wait(START, 8, True)[0])
        _expect(initial["seconds"] == 1500, "EXPECTED_25_MINUTES")
        anchor = self.press("start")
        time.sleep(.95)
        running = self.observe("running", _wait(PAUSE, 8, True)[0])
        self.result["since_start"] = _elapsed(dict(anchor, seconds=1500), running)

    def finish(self, previous, modes=True):
        _expect(previous.get("ok") is True and previous.get("phase") == "first", "NO_FIRST_PROOF")
        before = previous["readings"]["running"]
        start = previous["actions"]["start"]
        after = self.observe("after-cut", _wait(PAUSE, 8, True)[0])
        self.result["across_cut"] = _elapsed(before, after)
        self.result["since_start"] = _elapsed(dict(start, seconds=1500), after)
        time.sleep(1.2)
        ticking = self.observe("still-running")
        self.result["after_cut_tick"] = _elapsed(after, ticking)
        pressed = self.press("pause")
        paused = self.observe("paused")
        self.result["pause_at"] = _elapsed(dict(start, seconds=1500), dict(pressed, seconds=paused["seconds"]))
        time.sleep(1.5)
        still = self.observe("still-paused")
        _expect(still["seconds"] == paused["seconds"], "PAUSE_UNSTABLE")
        self.press("add")
        added = self.observe("added")
        _expect(added["seconds"] == paused["seconds"] + 60, "EXPECTED_PLUS_ONE_MINUTE")
        self.press("reset")
        reset = self.observe("reset")
        _expect(reset["seconds"] == 1500, "EXPECTED_RESET_25_MINUTES")
        if not modes:
            return
        self.press("rest")
        rest = self.observe("rest")
        _expect(rest["seconds"] == 300, "EXPECTED_REST_5_MINUTES")
        self.press("focus")
        focus = self.observe("focus")
        _expect(focus["seconds"] == 1500, "EXPECTED_FOCUS_25_MINUTES")


def first(folder: Path) -> dict:
    checks = _Checks(folder, "first")
    return checks.run(checks.start)


def continuity(folder: Path, previous: dict, *, modes=True) -> dict:
    checks = _Checks(folder, "continuity")
    return checks.run(checks.finish, previous, modes)
