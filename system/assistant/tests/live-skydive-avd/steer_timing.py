"""Offline evidence for steering a running model at the next turn boundary.

All comparisons use host monotonic nanoseconds. Turn numbers are one-based.
A locked claim closes the input snapshot. Only actual request intervals can
show overlap. Abandoned turns contribute to concurrency, never source lineage.
Only PANEL_PARTIAL and PANEL events with a revision entered the mailbox.
'ok' covers scheduling and source lineage, never rendering or semantic correctness.
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import re

_STEERS = ("PANEL_PARTIAL", "PANEL")


def _number(x):
    return type(x) is int and x >= 0


def _sha(x):
    return isinstance(x, str) and re.fullmatch("[0-9a-fA-F]{64}", x) is not None


def _ms(end, start):
    return round((end - start) / 1_000_000, 3) if _number(end) and _number(start) else None


def _boolean(x):
    return x if type(x) is bool else None


def analyze(summary: dict) -> dict:
    """Check every accepted revision, including coalesced updates and the final PANEL."""
    issues = []
    if not isinstance(summary, dict):
        summary = {}
        issues.append("invalid_summary")
    raw = summary.get("events")
    rows = summary.get("turns")
    if not isinstance(raw, list):
        raw = []
        issues.append("missing_events")
    if not isinstance(rows, list) or not rows:
        rows = []
        issues.append("missing_turns")
    events = {}
    finals = []
    prev = None
    for i, item in enumerate(raw, 1):
        if not isinstance(item, dict):
            issues.append(f"event_{i}_invalid")
            continue
        typ = item.get("type")
        if typ not in _STEERS or "revision" not in item:
            continue
        rev, at = item.get("revision"), item.get("host_ns")
        if not _number(rev) or not _number(at):
            issues.append(f"event_{i}_invalid_revision_or_host_time")
            continue
        if rev in events or (prev is not None and (rev <= prev or at < events[prev][0])):
            issues.append(f"event_{i}_out_of_order")
            continue
        events[rev] = (at, typ)
        if typ == "PANEL":
            finals.append(rev)
        prev = rev

    final_rev = finals[0] if len(finals) == 1 and finals[0] == prev else None
    if final_rev is None:
        issues.append("invalid_final_panel")

    # If a call is incomplete, known intervals can prove parallelism but not its absence.
    edges = []
    intervals = []
    consumed = {}
    turns = []
    handoffs = []
    current = None
    latest_sha = source_turn = previous_end = None
    abandoned_turns = []
    excluded_overlaps = []
    for i, item in enumerate(rows, 1):
        label = f"turn_{i}_"
        if not isinstance(item, dict):
            item = {}
        start, first, end = (item.get(k) for k in ("request_ns", "first_token_ns", "completion_ns"))
        claimed = item.get("claimed_ns", start)
        if not _number(claimed) or (_number(start) and claimed > start):
            issues.append(label + "invalid_claim")
        abandoned = item.get("abandoned") is True
        if abandoned:
            abandoned_turns.append(i)
            end = item.get("ended_ns", end)
        if not (_number(start) and _number(end) and start < end):
            issues.append(label + "invalid_interval")
        else:
            edges.extend(((start, 1), (end, -1)))
            intervals.append((i, start, first, end))
            if (not abandoned or first is not None) and not (_number(first) and start <= first <= end):
                issues.append(label + "invalid_first_token")
        if not isinstance(item.get("kind"), str) or not item["kind"].strip():
            issues.append(label + "missing_kind")
        if not abandoned and not _sha(item.get("sha256")):
            issues.append(label + "missing_output_hash")

        rev, batch = item.get("revision"), item.get("revisions")
        if not isinstance(batch, list) or not all(_number(r) for r in batch):
            issues.append(label + "invalid_batch")
            batch = []
        if not _number(rev):
            issues.append(label + "invalid_revision")
            rev = None
        if _number(claimed):
            # Arrivals in the gap between an atomic claim and an HTTP request
            # belong to the next batch, not the one already taken.
            pending = [r for r, (at, _) in events.items() if at < claimed and r not in consumed]
            if any(at == claimed for at, _ in events.values()):
                issues.append(label + ("arrival_tied_with_claim" if "claimed_ns" in item
                                       else "arrival_tied_with_request"))
        else:
            pending = None
        if pending != batch:
            issues.append(label + "pending_mismatch")
        for r in batch:
            if r not in events or r in consumed:
                issues.append(label + "duplicate_or_unknown_revision")
            else:
                consumed[r] = i
        if batch:
            current = batch[-1]
        if current is None or current != rev:
            issues.append(label + "watermark_mismatch")
        expected_final = rev == final_rev and final_rev is not None
        if _boolean(item.get("final")) is not expected_final:
            issues.append(label + "final_flag_mismatch")
        turn = dict(turn=i, revision=rev, revisions=batch, pending=pending, abandoned=abandoned,
                    all_pending_consumed=batch == pending, claim_to_request_ms=_ms(start, claimed),
                    duration_ms=_ms(end, start), first_token_ms=_ms(first, start))
        turns.append(turn)
        if i > 1:
            base = item.get("base_sha")
            match = None
            if source_turn is not None:
                if _sha(latest_sha) and _sha(base):
                    match = latest_sha.lower() == base.lower()
                if match is not True:
                    issues.append(label + "wrong_or_missing_base")
            elif base not in ("", None):
                issues.append(label + "base_without_prior_output")
            previous = rows[i-2] if isinstance(rows[i-2], dict) else {}
            if _number(start) and _number(previous.get("request_ns")) and start < previous["request_ns"]:
                issues.append(label + "out_of_order")
            # Keep the original immediate-predecessor metric. When that turn
            # failed, explicitly identify the earlier good version instead.
            handoffs.append(dict(during_turn=i-1, next_turn=i,
                                 base_reused=match if source_turn == i-1 else None,
                                 source_turn=source_turn, base_matches_last_success=match,
                                 pending=pending, revisions=batch, all_pending_consumed=batch == pending,
                                 claim_gap_ms=_ms(claimed, previous_end),
                                 handoff_ms=_ms(start, previous_end)))
        previous_end = end
        if not abandoned:
            latest_sha = item.get("sha256")
            source_turn = i

    if rows and turns[-1]["abandoned"]:
        issues.append("abandoned_last_turn")
    unconsumed = [r for r in events if r not in consumed]
    if unconsumed:
        issues.append("unconsumed_revisions")
    count = peak = 0
    for _, step in sorted(edges):  # End before start at the same nanosecond.
        count += step
        peak = max(peak, count)
    complete = bool(rows) and len(intervals) == len(rows)
    serial = False if peak > 1 else True if complete else None
    if serial is False:
        issues.append("parallel_calls")

    overlaps = []
    for i, start, first, end in intervals:
        for r, (at, typ) in events.items():
            if not start < at < end:
                continue
            next_link = handoffs[i-1] if i <= len(handoffs) else {}
            next_idx = next_link.get("next_turn")
            used = consumed.get(r)
            consumer = rows[used-1] if used is not None else {}
            if i in abandoned_turns or used in abandoned_turns:
                excluded_overlaps.append(dict(revision=r, during_turn=i, consumed_turn=used,
                    reason="abandoned_source" if i in abandoned_turns else "abandoned_consumer"))
                continue
            token_valid = _number(first) and start <= first <= end
            direct = next_idx is not None and used == next_idx
            if not direct:
                issues.append(f"turn_{i}_revision_{r}_not_consumed_next")
            overlaps.append(dict(revision=r, event_type=typ, during_turn=i,
                                 next_turn=next_idx, consumed_turn=used,
                                 after_first_token=(at > first) if token_valid else None,
                                 elapsed_ms=_ms(at, start), after_token_ms=_ms(at, first) if token_valid else None,
                                 remaining_ms=_ms(end, at), wait_ms=_ms(consumer.get("request_ns"), at),
                                 handoff_ms=next_link.get("handoff_ms"), consumed_next=direct,
                                 all_pending_consumed=next_link.get("all_pending_consumed"),
                                 base_reused=next_link.get("base_reused")))
    if not overlaps:
        issues.append("no_observed_overlap")
    return dict(ok=not issues, issues=issues, serial=serial, max_parallel=peak if complete else None,
                known_parallel_peak=peak, accepted_revisions=list(events), unconsumed=unconsumed,
                final_revision=final_rev, final_turn=consumed.get(final_rev),
                run_ok=_boolean(summary.get("ok")), restored=_boolean(summary.get("restored")),
                turns=turns, handoffs=handoffs, abandoned_turns=abandoned_turns,
                excluded_overlaps=excluded_overlaps, overlaps=overlaps, overlap_count=len(overlaps),
                streaming_overlap_count=sum(o["after_first_token"] is True for o in overlaps))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("run", type=Path, help="Directory containing summary.json")
    args = parser.parse_args()
    try:
        path = args.run / "summary.json"
        if path.is_symlink():
            raise ValueError()
        report = analyze(json.loads(path.read_text(encoding="utf-8")))
    except (OSError, ValueError, RecursionError):
        parser.error("Could not read the run summary")
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0 if report["ok"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
