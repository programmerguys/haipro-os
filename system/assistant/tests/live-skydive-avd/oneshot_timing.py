"""Summarise one text-to-screen attempt using only host monotonic ns.

A displayed time requires a matched video frame. Arrival-based times for
matched frames are explicitly upper bounds. A standalone screenshot can
bound delivery, but cannot establish a first matching video frame.
"""
from __future__ import annotations

import subprocess

import stage_frames


def _timestamp(n):
    return type(n) is int and n >= 0


def _ms(start, end):
    if _timestamp(start) and _timestamp(end) and start <= end:
        return round((end - start) / 1_000_000, 3)
    return None


def measure(folder, stage, events) -> dict:
    """Return a JSON-ready timing record. Never write reports or generate UI.

    The analyser may extract its own reference PNGs alongside the recording.
    Model intervals remain available if dispatch or capture did not complete.
    """
    start, request, token, done, checked = (
        events.get(key) for key in
        ("start_ns", "request_ns", "first_code_ns", "completion_ns", "check_ns")
    )
    result = dict(
        model_ms=_ms(request, done),
        generate_ms=_ms(start, done),
        first_token_ms=_ms(start, token),
        check_ms=_ms(done, checked),
        after_check_ms=None,
        first_ms=None,
        first_upper_ms=None,
        method="unresolved",
        confidence="none",
        frame_index=None,
        clock_error_ms=None,
        upper_bound=None,
        blank_frames=None,
        reason="unpublished",
    )
    if _timestamp(token) and ((_timestamp(request) and token < request)
                              or (_timestamp(done) and token > done)):
        result["first_token_ms"] = None

    if not stage or not _timestamp(stage.get("dispatch_ns")) or not _timestamp(stage.get("confirmed_ns")):
        return result

    dispatch = stage["dispatch_ns"]
    if not _timestamp(start) or start > dispatch or dispatch > stage["confirmed_ns"]:
        return dict(result, reason="invalid_window")
    if _timestamp(checked) and checked > dispatch:
        return dict(result, reason="invalid_window")

    try:
        analysis = stage_frames.analyse(folder, [stage])
        row = analysis["stages"][0]
    except (OSError, ImportError, ValueError, KeyError, IndexError, TypeError,
            RuntimeError, subprocess.SubprocessError):
        return dict(result, reason="analysis_failed")
    result.update(clock_error_ms=analysis.get("clock_error_ms"),
                  blank_frames=analysis.get("blank_frames"),
                  reason=row.get("reason") or "no_match")

    stamp = row.get("visible_ns")
    method = row.get("method")
    if not _timestamp(stamp) or method == "unresolved":
        return result
    if stamp < dispatch or row.get("before_hot"):
        return dict(result, reason="before_hot" if row.get("before_hot") else "before_dispatch")

    if method == "screencap_upper_bound":
        return dict(result, first_upper_ms=_ms(start, stamp), method=method,
                    upper_bound=True, confidence=row.get("confidence", "none"),
                    reason="distinct_screenshot_only")

    index = row.get("frame_index")
    if method not in ("android_overlay", "arrival_upper_bound") or not _timestamp(index):
        return dict(result, reason="no_video_frame")
    upper = method == "arrival_upper_bound" or row.get("upper_bound") is True
    first = _ms(start, stamp)
    return dict(result, first_ms=first, after_check_ms=_ms(checked, stamp),
                first_upper_ms=first if upper else None,
                method=method, confidence=row.get("confidence", "none"),
                frame_index=index, upper_bound=upper, reason="matched")
