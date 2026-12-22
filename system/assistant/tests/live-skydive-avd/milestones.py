"""Generate complete RN checkpoints inside one streamed answer. No fixture code is given to the model."""
import re
import time
from pathlib import Path

import cerebras_patch as provider
import ui_agent

HERE = Path(__file__).resolve().parent
LIMIT = 3
SEPARATOR = "// @live-next"
MAX_BYTES = 48000


class InvalidStream(ValueError):
    pass


def source(raw):
    text = raw.strip()
    if text.startswith(("\x60\x60\x60tsx\n", "\x60\x60\x60typescript\n", "\x60\x60\x60\n")) and text.endswith("\x60\x60\x60"):
        text = text.split("\n", 1)[1][:-3].strip()
    if (not ui_agent.source_ok(text) or len(text.encode()) > MAX_BYTES or
            not re.search(r"\bexport\s+default\s+function\s+Desktop\s*\(", text) or
            text.count(SEPARATOR) or not re.search(r"\bimport\s", text)):
        raise InvalidStream("invalid_checkpoint")
    return text + "\n"


class Splitter:
    """Only a complete line can close an intermediate version. The tail needs provider STOP."""
    def __init__(self, emit):
        self.emit = emit
        self.tail = ""
        self.count = 0
        self.done = False

    def _stage(self, raw, last):
        if self.count >= LIMIT:
            raise InvalidStream("too_many_checkpoints")
        text = source(raw)
        self.count += 1
        self.emit(self.count, text, last)

    def push(self, delta):
        if self.done or not isinstance(delta, str):
            raise InvalidStream("unexpected_delta")
        self.tail += delta
        while True:
            m = re.search(r'(?m)^[ \t]*// @live-next[ \t]*\r?\n', self.tail)
            if m is None:
                break
            if self.count >= LIMIT - 1:
                raise InvalidStream("too_many_checkpoints")
            self._stage(self.tail[:m.start()], False)
            self.tail = self.tail[m.end():]
        if len(self.tail) > MAX_BYTES:
            raise InvalidStream("large_checkpoint")

    def finish(self):
        if self.done:
            raise InvalidStream("duplicate_stop")
        self.done = True
        self._stage(self.tail, True)
        self.tail = ""


def instructions():
    return provider.design_for("application")+"\n"+(HERE / "create-stream.md").read_text()


OPENING = """
Include React useState and useEffect when tracking a countdown. First deliver ONE very compact, functional first screen only. Give an immediate solution to the primary task with real initial state, a large textual value and the primary interaction, including the reverse interaction (for example start/pause). Here the only UI building blocks are View, Canvas, Metric and Action; make the value bold in scale and the main action full width. Graphics and secondary actions have another generator, do not build them during this phase. Only do the central interaction yet. Defer extra modes, all graphics, secondary controls, progress indicators and enhancements to the next call. Do not yet implement multiple versions. Output one complete short module. Use named React imports for hooks. Use no timer refs or Node types.
For a clock display import clock with the other symbols from ../livekit. Use just one render-time local state for the current timestamp. Only a button can call props.saveData. Treat props.data as the single durable source of truth. The timer updates local now via a state setter, including at expiration; it must NEVER call saveData, even via a helper. Type narrow unknown fields into local constants before arithmetic. Choose exactly two primary labels for start-pause tasks. Always say 开始 when not running, 暂停 when running. Do not add a third or continue label. For a countdown, name the handler handleToggle and bind it directly to Action onPress. Expiry must stop at zero: calculate remaining using the existence of a positive deadline, even when this deadline is in the past. Use the comparison to now only to choose the action. A full initial default never says 继续. Never modify a configured default duration while editing the current session. No useRef, no useCallback, no repeated property casts, no comments.
"""

SPOKEN_OPENING = """A user is still speaking. Generate one compact, complete React Native TSX file for their current request. Start from an empty screen. Focus on one working interaction, with its reverse when applicable. No placeholders, decorative controls or secondary features. Raw TSX only, no markdown, no commentary.
If using either hook you must import it. Use these import paths for the following names, adding actual dependencies as needed and omitting unused names:
import {useState, useEffect} from 'react';
import {View} from 'react-native';
import {Canvas, Metric, Label, Action, clock} from '../livekit';
import type {DesktopProps} from './desktopContract';
Write export default function Desktop(props:DesktopProps). Use real OS APIs under current permissions. For app actions, use props.apps and props.openApp(app.packageName) or props.openAllApps() on tap. Use direct typed props. No Node types. Keep it short.
The root is <Canvas top={props.topInset} bottom={props.bottomInset}>…</Canvas>. An inner flex View centers the content, with 22dp horizontal padding. Dark theme, high contrast. Livekit API: <Metric value={stringOrNumber} size={62} />. Label takes children. <Action label={buttonText} onPress={handler} kind="primary" style={{width:'100%',marginTop:24}} />. No unrequested titles. Honor requested names, colors and values.
Durable data lives in props.data: Record<string,unknown>. Narrow with typeof. Only a direct button handler may write via props.saveData({...props.data, ...changes}). Never save on render, mount, expiry or effects.
For a countdown, both of these statements are MANDATORY in Desktop. Copy both statements exactly to drive the live display. Never replace them by a single Date.now() read:
const [now,setNow]=useState(Date.now());
useEffect(()=>{const id=setInterval(()=>setNow(Date.now()),250);return ()=>clearInterval(id)},[]);
No other useState for countdowns. Show time exactly once, centered. Import clock from '../livekit', whose argument is SECONDS and return type is string MM:SS. With the variable in seconds render <Metric value={clock(secondsLeft)} size={62} /> directly. Never show raw seconds or send milliseconds to clock. Center the containing View with alignItems:'center' and justifyContent:'center'. Use the duration the user asks for. If the user has only named the tool so far, choose its conventional positive default so the primary action works immediately. Write it as a positive numeric constant in seconds before reading stored data. When no saved state exists, derive the displayed duration from a local positive constant, without calling saveData. Never initialize any values in storage on mount. No useRef. The initial display shows this conventional duration even while the user is still talking. Each render read numeric props.data.deadline (default 0) and props.data.remaining. For remaining use typeof props.data.remaining === "number" ? props.data.remaining : duration. Empty storage must display full duration. If deadline > 0 use ceil((deadline-now)/1000) clamped at 0, including expiry. Running means deadline > now. Use 开始 when idle and 暂停 while running. Inside the one primary action, call props.saveData on BOTH paths. Save remaining and deadline:0 on pause. Save deadline:Date.now()+seconds*1000 on start. Resume remaining time, or restart full duration at zero. No other controls yet."""

GROW = """
Continue an app in use. The current module below has passed checks and has been activated. Output TWO successive COMPLETE, ready-to-compile TSX modules in ONE stream, separated by exactly this line:
// @live-next
The first module must be independently usable while you write the second. Each starts again with its own imports. No code, names or imports inherit automatically. No separator after the final version.
Preserve all existing field names, their units and the meaning of every user action. The user may have already started using the tool.
MODULE A (before the separator): Add ONLY the new visual and reset to the existing app. No secondary modes, no +1 in this module. This must define a NEW FUNCTION COMPONENT outside Desktop. Give it a name and typed props, render it in the page. Your task is to design the visual yourself in code. For a circular progress request draw a true 360 degree dial of precisely aligned thin radial tick marks around the central value. Use math for spacing, slight accents on major marks, logical active vs inactive ticks, a luminous color on dark charcoal and easy-to-read high contrast. Use actual polar coordinates calculated by Math.sin and Math.cos for every individual tick in the returned JSX map. A rotate transform only changes orientation. Set distinct positions. For tall narrow strokes the radius at twelve o’clock is vertical, so rotate each by its clockwise angle FROM TWELVE, not the absolute math angle. Make every fifth tick longer to give the dial a deliberate rhythm; always use the remaining fraction clamped to 0..1. Place the live time at the center of this dial and do not repeat it outside the ring. Show remaining fraction so the dial is illuminated on first impression. A single strong focal point, centered on the screen. Use a generous primary control. Keep the interactive time display intact.
Output the separator line immediately when module A is complete.
MODULE B (after separator): now introduce the additional mode choices and adjustment controls that the user requested. Preserve your custom visual component definition, event behaviour, colors and precise progress indication, no shortcuts. Add a concise title, make the modes distinct and easy to tap with a selected state. Give each mode a visible separate button labeled by its name; use a gap between them. Keep secondary actions paired in a row rather than redundant full-width stacked bars. Make the main action and adjustment area purposeful and balanced. Preserve existing progress between updates; each requested control must be wired to an implemented handler. No unrelated features. Layout contract in both modules: Metric and Label are native Text, not flex containers. Put an absolute full-bleed View over your graph with top/left/bottom/right zero, alignItems and justifyContent center, and the plain Metric inside that View. Do not position Metric absolutely. In module B when the user asks to add time, it MUST work in both states and extend past the default without capping. Keep a running countdown running by extending its absolute deadline. Keep an idle or paused countdown still by increasing remaining and updating the display. Clamp only the graphic. Never disable that action. No extra panels, checkboxes or dialogs. No unsupplied names, stats or dates. Review both Dial implementations for an actual circular distribution: x = center + radius * Math.sin(theta), y = center - radius * Math.cos(theta) with theta in radians measured clockwise from noon. A different theta must change x, y and orientation for every tick. Use these quantities in the actual left/top. For time, store remaining seconds only when paused or idle; running state is derived from deadline. Changing modes and reset must update displayed seconds immediately. When starting at zero reload duration. Strict typed component props throughout.
"""


def _complete(key, messages, on_delta, timing, deadline, *, channel=None, effort="medium"):
    def delta(text):
        timing.setdefault("first_token_ns", time.monotonic_ns())
        if on_delta:
            on_delta(text)
    opts = {"channel":channel} if channel is not None else {}
    timing["effort"] = effort
    timing["request_ns"] = time.monotonic_ns()
    max_tokens = (2200 if effort=="low" else 3600) if channel and not timing.get("final") else 7200
    response, metrics = provider.complete(key, {
        "model": provider.MODEL, "stream": True, "reasoning_effort": effort,
        "reasoning_format": "hidden", "temperature": 0.17, "max_completion_tokens": max_tokens,
        "messages": messages,
    }, deadline=deadline, on_delta=delta, **opts)
    timing["completion_ns"] = time.monotonic_ns()
    timing["usage"] = metrics.get("usage", {})
    for name in ("sent_ns", "headers_ns", "warm_connection"):
        if name in metrics:
            timing[name] = metrics[name]
    return response


def first(key, request, timing, deadline, system, *, on_delta=None, channel=None, effort="medium"):
    if not isinstance(request, str) or not 0 < len(request.strip()) <= 1000:
        raise InvalidStream("missing_user_request")
    intro = provider.design_for("application")+"\n"+SPOKEN_OPENING if channel is not None else system.split("Geometry review:")[0]+OPENING
    return source(_complete(key,[{"role":"system","content":intro},
                                 {"role":"user","content":request}],on_delta,timing,deadline,channel=channel,effort=effort))


def generate(key, request, emit, timing, deadline, system=None, previous=None):
    if not isinstance(request, str) or not 0 < len(request.strip()) <= 1000:
        raise InvalidStream("missing_user_request")
    stream = Splitter(emit)
    messages = [{"role":"system","content":(system or instructions())+GROW},
                {"role":"user","content":request}]
    if previous:
        messages.extend([{"role":"assistant","content":previous},
                         {"role":"user","content":"The first build is on screen. Continue the same user request with the two complete modules now. Preserve working state."}])
    _complete(key,messages,stream.push,timing,deadline)
    stream.finish()
    timing["checkpoints"]=stream.count


def repair(key, request, previous, issue, timing, deadline, system):
    """One bounded retry using real preflight feedback. No local changes to the candidate."""
    return source(_complete(key, [
        {"role":"system","content":system+"\nRepair exactly ONE complete module in place. Return the whole corrected source only. Preserve all of its interactions and storage fields. No separators."},
        {"role":"user","content":request},
        {"role":"assistant","content":previous},
        {"role":"user","content":"Compiler feedback for this module follows. Correct all errors using the API in the system message.\n"+issue[:1300]}],
        None, timing, deadline))


def review(code):
    """Screen obvious empty callbacks and collapsed polar arrays before signing."""
    faults = []
    bare = re.sub(r"/\*.*?\*/|//[^\n]*", "", code, flags=re.S)
    if ("clock(" in bare and "暂停" in bare and "开始" in bare and "Date.now()" in bare
            and not any(token in bare for token in ("setInterval(", "setTimeout(", "requestAnimationFrame(", "useElapsed("))):
        faults.append("There is no live clock. Add a local timestamp state and update it every 250ms with an effect and cleanup.")
    if re.search(r"\bsetInterval\s*\(\s*(?:\(\s*\)\s*=>|function\s*\(\s*\))\s*\{\s*\}", bare):
        faults.append("The interval is empty. Refresh the rendered value using a React useState setter on ticks derived from Date.now(). No useRef or NodeJS namespace.")
    if ("rotate:" in bare and re.search(r"\b(?:ticks?|tickcount|totalticks)\b",bare,re.I)
            and "translate" not in bare and "transformOrigin" not in bare
            and not ("Math.sin(" in bare and "Math.cos(" in bare)):
        faults.append("The radial ticks all overlap. Use a DIFFERENT left and top per tick via Math.cos(angle) and Math.sin(angle) with angle in radians; orient each tall stroke radially by its clockwise angle from twelve.")
    if re.search(r"""<Metric\s[^<>]*position\s*:\s*['"]absolute['"][^<>]*?/>""", bare):
        faults.append("Metric is Text and cannot center itself using justifyContent/alignItems. Put the absolute style on a separate enclosing View and render the unstyled Metric inside it.")
    if re.search(r"Math\.min\(\s*(?:max|duration|total|limit)\s*,\s*\w+\s*\+\s*60\b", bare):
        faults.append("Do not cap a time extension by the configured duration. The add-minute action must add 60 seconds both when paused and while running.")
    if re.search(r"""[?]\s*['"]暂停['"]\s*:\s*\w+\s*===?\s*0\s*[?]\s*['"]开始['"]\s*:\s*['"]继续['"]""", bare):
        faults.append("The primary action wrongly says 继续 from idle. Use 暂停 when running and 开始 otherwise.")
    if ("继续" in bare and "暂停" in bare and
            re.search(r"""if\s*\(\s*\w*[Dd]eadline\s*===?\s*0\s*&&\s*\w+\s*>\s*0\s*\)\s*\{[^}]*['"]继续['"]""",bare)):
        faults.append("Your fresh app would say resume even though it never ran. Show 开始 on idle, 暂停 when running.")
    if ("setInterval" in bare and "暂停" in bare and "开始" in bare and
            re.search(r"\b(?:setDeadline|deadline)\b", bare) and
            not re.search(r"\bsaveData\s*\(\s*\{[^{}]{0,600}\bdeadline\b\s*(?=[:,}])",bare)):
        faults.append("The running deadline would be lost during hot reload. On start persist a positive deadline with props.saveData and read it back from props.data.deadline.")
    if ("setInterval" in bare and "暂停" in bare and "开始" in bare and
            re.search(r"\bnow\s*=\s*Date\.now\(\)",bare) and
            re.search(r"\bsetInterval\s*\(\s*\(\s*\)\s*=>\s*\{?\s*set\w+\(\s*\w+\(\s*\)\s*\)",bare)):
        faults.append("Avoid closing over stale render time. Only set the current timestamp with setNow(Date.now()) inside the interval, derive all displayed time in render.")
    # A positive configured countdown must be visible on a fresh mount, before
    # any user data exists. A zero fallback passed through unmodified is a
    # common failure even when the start button creates the right deadline.
    remaining_field = r"(?:props\.)?data(?:\.remaining|\[['\"]remaining['\"]\])"
    saved_zero = re.search(
        r"\bconst\s+(\w+)\s*=\s*typeof\s+"+remaining_field+r"\s*===?\s*['\"]number['\"]"
        r"\s*\?\s*\(?"+remaining_field+r"(?:\s+as\s+number)?\)?\s*:\s*0\s*(?:;|\n)", bare)
    if saved_zero and "deadline" in bare and "暂停" in bare and "开始" in bare:
        seen = re.search(r"\bconst\s+(\w+)\s*=\s*\w+\s*\?\s*Math\.max\([^;?:]*?\)\s*:\s*"
                         +re.escape(saved_zero[1])+r"\s*(?:;|\n)", bare)
        if seen and re.search(r"\bclock\(\s*"+re.escape(seen[1])+r"\s*\)", bare):
            faults.append("Empty storage shows 00:00 for a new countdown. Default the stored remaining seconds to the configured duration, and retain 0 for expired deadlines.")
    if re.search(r"\bclock\(\s*(?:\w*[Ss]ec\w*|remaining|duration)\s*\*\s*(?:1000|1_000)\s*\)",bare):
        faults.append("clock() accepts seconds. Remove the conversion to milliseconds and display the value only once via Metric.")
    # A countdown that selects zero for expired deadlines ignores a new
    # remaining value until its old deadline has also been cleared. Restrict
    # this to the direct, flat data updates used by the generator.
    if (re.search(r"\b(?:isExpired|expired)\s*\?\s*0\s*:",bare)
            and re.search(r"\bdeadline\s*<=\s*(?:now|Date\.now\(\))",bare)
            and re.search(r"\bclock\s*\(",bare)):
        increments = re.findall(
            r"\bconst\s+(\w+)\s*=\s*[^;{}\n]{1,130}\+\s*(?:60|60\s*\*\s*\d+)\s*(?:;|\n)",bare)
        for update in re.findall(r"\bsaveData\s*\(\s*\{([^{}]{1,500})\}\s*\)",bare):
            if not re.search(r"\.\.\.\s*(?:props\.)?data\b",update):
                continue
            if re.search(r"\bdeadline\s*(?:[:,]|$)",update.strip()):
                continue
            if any(re.search(r"\bremaining\s*:\s*"+re.escape(v)+r"\b",update) for v in increments):
                faults.append("An expired deadline still forces zero after adding time. For a non-running timer extend the displayed seconds, including zero, and save deadline:0 together with remaining.")
                break
    return " ".join(faults)


def extend(key, request, previous, timing, deadline, system, *, final):
    """Grow one verified checkpoint. No second round trip or repeated module in the final answer."""
    if not isinstance(request, str) or not 0 < len(request.strip()) <= 1000:
        raise InvalidStream("missing_user_request")
    if final:
        direction = """This is the COMPLETE spoken request. It supersedes the provisional interpretation.
Return ONE finished, self-contained TSX module with all requested actions. Correct or remove earlier assumptions
contradicted by the full request. If an explicit time or mode is specified it supersedes provisional defaults. Do not implement unrelated features. Preserve working state for the same task.
Use a title, legible progression, clear primary and secondary actions, and keep the main value in its instrument.
For timed tasks, reset always restores the specified mode default. A one-time duration adjustment affects
only remaining time or the running deadline, never the default length. If a positive deadline expires, the
display must reach 00:00 and stop. For time values never use a future-only branch to update a tick: derive from any positive deadline, including past deadlines. Use 开始 for idle, 暂停 while running. When requested to add time, preserve the configured reset value; do not change the mode default or cap an extension. The next start after expiry must reload a full duration.
Use two named choices if modes are requested. Visually distinguish selection. For a dial retain
its custom component and put the main value at its exact center inside the same square using a centered
absolute View over the dial, with pointerEvents="none". Place the other controls outside the square."""
    else:
        direction = """The speaker is still talking. Return ONE complete updated module.
Keep the existing primary action, its inverse and all saved state. Add a new named visual component
and a useful local interaction for what is known now. Do not preemptively implement unrequested features.
Use a pure visual component without passing event handlers to it; connect handlers directly to Action. Custom graphics must be pure: only pass numbers and colors into them, no callback props. Keep interaction on independent Action buttons. Show a countdown and dial as one layered instrument. Give the parent View a fixed square size, inside it use a dial and a separate absolute centered View containing the time. Do not render the value below the graphic. Illuminate remaining ticks, not elapsed ones, so they start illuminated and grow dim over time. For a dial, create a precise radial array of major and minor ticks using real x,y coordinates on the
perimeter and clock-relative rotation. Keep the main value inside the same square in a centered View.
For timed work restore the initial duration on reset. Defer secondary choices and adjustments for now."""
    common = """\nYou are receiving an incremental request. The existing module is real and may already be
in use. Preserve the same state fields, units and semantics for unchanged actions. Derive the initial value
from stored timestamps immediately on render so reload does not show a reset. Use the same import graph,
strict React Native TSX. No separators or markdown.\n"""
    return source(_complete(key, [
        {"role":"system","content":system+common+direction},
        {"role":"user","content":"Existing application source is supplied for context."},
        {"role":"assistant","content":previous},
        {"role":"user","content":request}
    ], None, timing, deadline))
