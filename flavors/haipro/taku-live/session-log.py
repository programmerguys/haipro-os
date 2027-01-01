#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Reads a Taku Live session log from the phone and shows what it cost, how fast it was and how well the model kept to its prompt.

  session-log.py                     the newest session on the phone
  session-log.py --list              the names of all logs on the phone
  session-log.py --name NAME         one of them
  session-log.py FILE.jsonl          a log on this computer
  session-log.py --save DIRECTORY    also keep the file (it holds what the user said)

Needs adb for everything but a local file. Set ADB to use another one.
"""
import argparse
from collections import Counter
from decimal import Decimal
import json
import os
from pathlib import Path
import subprocess
import sys
import unicodedata

LOGS = "content://org.agentos.agent.home-assistant/taku-live-logs"
KINDS = [
    ("input_text", "输入 文本"),
    ("input_image", "输入 图片"),
    ("input_audio", "输入 音频"),
    ("output_text", "输出 文本"),
    ("output_audio", "输出 音频"),
]
LATENCIES = [
    ("capture_ms", "截屏"),
    ("outline_ms", "读控件"),
    ("ttft_ms", "模型首个 token"),
    ("response_done_ms", "模型答完"),
    ("action_exec_ms", "手机执行"),
    ("tts_first_audio_ms", "开口到出声"),
    ("e2e_ms", "端到端"),
]
TRIGGERS = {
    "voice": "说话",
    "text": "打字",
    "tool_result": "操作结果",
    "background_agent": "后台 Agent",
    "resumed": "噪音后继续",
    None: "未知",
}
INTERRUPTIONS = {"sound_heard": "听到声音", "noise": "只是噪音", "user_typed": "用户打字", "user_touched": "用户动手接管", "session_ended": "会话结束"}
PICTURES = {"full": "清晰图", "small": "小图", "none": "未变化不发图"}
SYMBOLS = {"CNY": "¥", "USD": "$"}


class Problem(Exception):
    pass


def read_phone(serial, path=""):
    command = [os.environ.get("ADB", "adb"), *(["-s", serial] if serial else []), "exec-out", "content", "read", "--uri", LOGS + path]
    try:
        done = subprocess.run(command, capture_output=True, timeout=60)
    except FileNotFoundError:
        raise Problem("找不到 adb。请安装 Android platform-tools，或用环境变量 ADB 指定。")
    except subprocess.TimeoutExpired:
        raise Problem("手机没有回应。")
    text = done.stdout.decode("utf-8", "replace")
    # `content` reports its errors as text and still exits with 0.
    if done.returncode or text.startswith(("Error while", "[ERROR]")) or (not text and done.stderr):
        raise Problem("读不到日志：" + (done.stderr.decode("utf-8", "replace") or text).strip()[:500])
    return text


def parse(text):
    """The lines, and how many were cut off."""
    lines, broken = [], 0
    for raw in text.splitlines():
        if not raw.strip():
            continue
        try:
            lines.append(json.loads(raw, parse_float=Decimal))
        except json.JSONDecodeError:
            broken += 1
    return lines, broken


def percentile(values, percent):
    ordered = sorted(values)
    return ordered[(len(ordered) * percent + 99) // 100 - 1]


def wide(text):
    return sum(2 if unicodedata.east_asian_width(letter) in "WF" else 1 for letter in text)


def table(rows):
    """The first column is aligned left, the others right."""
    widths = [max(wide(row[i]) for row in rows) for i in range(len(rows[0]))]
    lines = []
    for number, row in enumerate(rows):
        cells = [cell + " " * (width - wide(cell)) if not i else " " * (width - wide(cell)) + cell for i, (cell, width) in enumerate(zip(row, widths))]
        lines.append("  " + "  ".join(cells).rstrip())
        if not number:
            lines.append("  " + "  ".join("─" * width for width in widths))
    return lines


def share(part, whole):
    return f"{100 * float(part) / float(whole):.1f}%" if whole else "–"


def counts(counter):
    return "，".join(f"{name} {count}" for name, count in counter.most_common()) or "无"


def costs(start, turns):
    used = [turn for turn in turns if turn.get("total_tokens") is not None]
    if not used:
        return ["  这个后端不提供 token 用量，也没有公开单价，无法估算费用。"]
    pricing = start.get("pricing") or {}
    symbol = SYMBOLS.get(pricing.get("currency"), (pricing.get("currency") or "") + " ")
    prices = pricing.get("per_million_tokens") or {}
    tokens = {kind: sum(turn.get(kind + "_tokens") or 0 for turn in used) for kind, _ in KINDS}
    money = {kind: Decimal(tokens[kind]) * Decimal(prices.get(kind, 0)) / 1_000_000 for kind, _ in KINDS}
    all_tokens, all_money = sum(tokens.values()), sum(money.values())
    rows = [["", "token", "占比", "单价/百万", "费用", "占比"]]
    for kind, label in KINDS:
        rows.append([label, f"{tokens[kind]:,}", share(tokens[kind], all_tokens), f"{symbol}{prices.get(kind, '?')}", f"{symbol}{money[kind]:.4f}", share(money[kind], all_money)])
    rows.append(["合计", f"{all_tokens:,}", "", "", f"{symbol}{all_money:.4f}", ""])
    lines = table(rows)
    lines.append("")
    cached = [turn["cached_tokens"] for turn in used if turn.get("cached_tokens") is not None]
    lines.append(f"  平均每轮 {symbol}{all_money / len(used):.4f}，最后一轮 {symbol}{used[-1].get('turn_cost') or 0:.4f}。缓存命中：" + (f"{sum(cached):,} token" if cached else "服务端没有报告"))

    def size(turn):
        return sum(turn.get(kind + "_tokens") or 0 for kind, _ in KINDS if kind.startswith("input"))

    places = sorted({0, len(used) // 4, len(used) // 2, 3 * len(used) // 4, len(used) - 1})
    lines.append(f"  平均每轮输入 {sum(map(size, used)) // len(used):,} token：" + " → ".join(f"第 {used[i]['turn']} 轮 {size(used[i]):,}（图片 {used[i].get('input_image_tokens') or 0:,}）" for i in places))
    if used[-1].get("context_frames") is not None:
        lines.append(f"  最后一轮带着 {used[-1]['context_frames']} 张图、{used[-1].get('context_items')} 条历史。")
    if len(used) < len(turns):
        lines.append(f"  有 {len(turns) - len(used)} 轮没有用量（多半是被打断的），实际费用会略高。")
    return lines


def speed(turns):
    rows = [["毫秒", "P50", "P95", "最大", "次数"]]
    for key, label in LATENCIES:
        values = [turn[key] for turn in turns if turn.get(key) is not None]
        rows.append([label, *([f"{percentile(values, 50):,}", f"{percentile(values, 95):,}", f"{max(values):,}"] if values else ["–"] * 3), str(len(values))])
    return table(rows)


def senses(turns, summary):
    """What the phone itself knew about its screen and its user."""
    pictures = Counter(PICTURES.get(turn["picture"], turn["picture"]) for turn in turns if turn.get("picture"))
    listed = [turn["outline_controls"] for turn in turns if turn.get("outline_controls") is not None]
    compared = [turn["outline_changes"] for turn in turns if turn.get("outline_changes") is not None]
    numbers = [turn["frame_generation"] for turn in turns if turn.get("frame_generation") is not None]
    lines = []
    if pictures:
        lines.append("  发给模型的画面：" + counts(pictures))
        lines.append(f"  附带控件清单：{len(listed)} / {len(turns)} 轮" + (f"，平均 {sum(listed) / len(listed):.0f} 个控件" if listed else "") + (f"。操作后对比 {len(compared)} 次，{sum(map(bool, compared))} 次有变化" if compared else ""))
    if numbers:
        lines.append(f"  画面代际：{numbers[0]} → {numbers[-1]}")
    if summary and summary.get("late_actions") is not None:
        lines.append(f"  拦下的过期动作：{summary['late_actions']} 次。用户动手接管：{summary.get('taken_over')} 次")
    return lines or ["  这份日志没有记录。"]


def adherence(turns, errors):
    answered = [turn for turn in turns if turn.get("status") == "completed"]
    calls = [call["name"] for turn in turns for call in turn.get("tool_calls") or []]
    results = [result for turn in turns for result in turn.get("results") or []]
    direct = [turn for turn in turns if turn.get("direct_text")]
    empty = sum(1 for turn in turns for result in turn.get("results") or [] if result["action"] == "say" and result["status"] == "refused")
    repaired = [turn for turn in turns if turn.get("repairs")]
    failed = [result for result in results if result["status"] == "failed"]
    refused = [result for result in results if result["status"] == "refused"]
    executed = len(results) - len(refused)
    interrupted = [turn for turn in turns if turn.get("interrupted")]
    disconnects = [error for error in errors if error.get("kind") == "connection"]
    others = [error for error in errors if error.get("kind") != "connection"]

    def row(label, part, whole, detail=""):
        return [label, f"{part} / {whole}", share(part, whole), detail]

    rows = [
        ["", "次数", "比率", ""],
        row("违规直出文字", len(direct), len(answered)),
        row("空 say", empty, calls.count("say")),
        row("参数靠兼容修复", len(repaired), len(answered)),
        row("调用看不懂，退回", len(refused), len(calls)),
        row("操作失败", len(failed), executed),
        row("被打断", len(interrupted), len(turns)),
        ["服务报错", str(len(others)), "", ""],
        ["断线", str(len(disconnects)), "", ""],
    ]
    lines = table([line[:3] for line in rows])
    lines.append("")
    lines.append("  触发来源：" + counts(Counter(TRIGGERS.get(turn.get("trigger"), str(turn.get("trigger"))) for turn in turns)))
    lines.append("  调用的工具：" + counts(Counter(calls)))
    for label, counter in [
        ("修复类型", Counter(repair for turn in repaired for repair in turn["repairs"])),
        ("退回原因", Counter(f"{result['action']}：{result.get('reason')}" for result in refused)),
        ("失败原因", Counter(f"{result['action']}：{result.get('reason')}" for result in failed)),
        ("打断原因", Counter(INTERRUPTIONS.get(turn.get("interrupt_reason"), str(turn.get("interrupt_reason"))) for turn in interrupted)),
        ("直出的文字", Counter(str(turn.get("text"))[:60] for turn in direct)),
        ("错误", Counter(str(error.get("message"))[:160] for error in errors)),
    ]:
        if counter:
            lines.append(f"  {label}：{counts(counter)}")
    return lines


def report(name, lines, broken=0):
    start = next((line for line in lines if line.get("type") == "session_start"), None)
    if start is None:
        raise Problem("这不是 Taku Live 的会话日志，或者会话还没有连上。")
    turns = [line for line in lines if line.get("type") == "turn_record"]
    errors = [line for line in lines if line.get("type") == "error"]
    summary = next((line for line in lines if line.get("type") == "session_summary"), None)
    voice = " ".join(str(start[key]) for key in ("tts_engine", "tts_voice") if start.get(key))
    out = [f"Taku Live 会话 {name}", f"  {start['backend']} · {start['model']} · prompt {start.get('prompt_version')} · 语音 {voice}"]
    out.append(f"  {start['at']} 开始，连接 {start.get('connect_ms')} ms，可用 {start.get('ready_ms')} ms")
    if summary:
        minutes, seconds = divmod(summary["duration_ms"] // 1000, 60)
        out.append(f"  时长 {minutes} 分 {seconds} 秒，{len(turns)} 轮，{summary.get('actions')} 次手机操作。结果：{summary['outcome']} {summary.get('reason') or ''}".rstrip())
    else:
        out.append(f"  {len(turns)} 轮。没有结尾：会话还在进行，或者进程中途被结束了。")
    if broken:
        out.append(f"  有 {broken} 行不完整，已跳过。")
    for title, body in [("成本（按官方单价估算，不含免费额度）", costs(start, turns)), ("速度", speed(turns)), ("端侧感知", senses(turns, summary)), ("Prompt 遵循度与异常", adherence(turns, errors))]:
        out += ["", title, *body]
    return "\n".join(out)


def main(arguments=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("file", nargs="?", type=Path)
    parser.add_argument("--serial", help="which phone, as `adb devices` names it")
    parser.add_argument("--list", action="store_true")
    parser.add_argument("--name")
    parser.add_argument("--save", type=Path)
    options = parser.parse_args(arguments)
    try:
        if options.file:
            name, text = options.file.name, options.file.read_text(encoding="utf-8")
        else:
            names = read_phone(options.serial).split()
            if not names:
                raise Problem("手机上还没有会话日志。")
            if options.list:
                print("\n".join(names))
                return 0
            name = options.name or names[0]
            if name not in names:
                raise Problem(f"手机上没有 {name}。用 --list 查看。")
            text = read_phone(options.serial, "/" + name)
        if options.save:
            options.save.mkdir(parents=True, exist_ok=True)
            (options.save / name).write_text(text, encoding="utf-8")
        print(report(name, *parse(text)))
        return 0
    except (Problem, OSError) as problem:
        print(problem, file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
