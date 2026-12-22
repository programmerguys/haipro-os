"""Offline replay of a single successful Android FrameProbe plus its original PCM.

Usage from skydive-loop:
  /usr/bin/python3 -B "$SKY/hybrid_playback.py" duet-01 02 hybrid-audio-v1 out.mp4
Only the recorder's metadata slate and the 36-pixel timestamp strip are removed.
Each remaining captured picture is encoded exactly once, at the observed PTS.
No synthetic frames, constant-rate conversion, speed changes or source edits.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess as sp
import sys
import tempfile

import numpy as np

try:
    import frametime as ft
except ModuleNotFoundError:
    # The ordinary isolated QA worktree also works without PYTHONPATH.
    sys.path.append(str(Path(__file__).resolve().parents[6] / 'out/live-onboard-qa/cerebras-live'))
    import frametime as ft
from overlay_time import stamp

MS = 1_000_000
RATE = 48_000
CROP = 36


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def read(file):
    return json.loads(file.read_text(encoding="utf-8"))


def samples(ns):
    return (ns * RATE + 500_000_000) // 1_000_000_000


def choose(session, number, audio):
    require(re.fullmatch(r'[0-9]{2}', number), 'Expected a two-digit stage directory')
    matches = [r for r in read(session / 'summary.json')['trials']
               if r.get('stage', {}).get('dir') == number and r.get('ok') is True]
    require(len(matches) == 1, 'Stage incomplete, missing or ambiguous')
    row = matches[0]
    clip = row['clip']
    require(re.fullmatch(r'[a-z]+-[0-9]+\.pcm', clip), 'Unexpected clip path')
    def items(base):
        return [p for p in read(base / 'plan.json')
                if p['clip'] == clip and p['case'] == row['case']]
    recorded = items(session)
    require(len(recorded) == 1 and recorded == items(audio), 'Plan/PCM reference mismatch')
    pcm = audio / clip
    require(not pcm.is_symlink() and pcm.is_file(), 'Missing PCM')
    data = pcm.read_bytes()
    require(0 < len(data) <= RATE * 60 and not len(data) % 2, 'Bad mono 48 kHz S16LE clip')
    require(any(e['type'] == 'RTC_AUDIO_END' and e.get('energy') for e in row['events']),
            'No recorded RTC energy evidence')
    def event(name):
        timestamps = [e['ms'] for e in row['events'] if e['type'] == name]
        require(len(timestamps) == 1 and type(timestamps[0]) is int, 'Missing speech timestamp')
        return timestamps[0] * MS
    start, end = event('SPEECH_START'), event('SPEECH_END')
    require(0 < end - start and abs((end - start) / MS - len(data) / 96) <= 80,
            'Speech duration is inconsistent with original PCM; no resampling attempted')
    return row, data, start, end


def timeline(folder, row, start, end):
    meta = read(folder / 'frametime-capture.json')
    receipt = meta["receipt"]
    require(receipt.get('status') == 'COMMITTED' and receipt.get('buildId') == row['stage']['build'],
            'Capture does not match publication')
    require(not meta.get('elapsed_limit') and not meta.get('note'), 'Incomplete screen recording')
    a, b = meta['pre'], meta['post']
    offset = (a['offset_ns'] + b['offset_ns']) // 2
    error = max(a['error_ns'], b['error_ns']) + abs(a['offset_ns'] - b['offset_ns']) // 2 + MS
    require(0 < error <= 100 * MS, 'Unreliable device clock')
    require(abs(row['speech_end_ns'] + offset - end) <= MS, 'Capture and speech clocks do not match')
    pts, upper = [], []
    for index, recv, raw in ft._decode(folder / 'frames.h264', meta['chunks']):
        require(index == len(pts) + 1, 'Missing recorded frame')
        host = stamp(raw, recv, offset, error)
        if host is None:
            host = recv
            upper.append(index)
        require(not pts or host > pts[-1], 'Conflicting or repeated timestamp; cannot preserve order')
        pts.append(host)
    require(len(pts) >= 2, 'Not enough images to establish presentation')
    first = pts[0]
    # Capture was still running when the host finished the end screenshot.
    # Its pixels are never used here. Do not extend the last hold beyond that.
    stop = meta['after']['end_ns']
    require(first + offset <= start < end <= stop + offset and pts[-1] < stop,
            'Speech or last image is outside the verified capture interval')
    matched = row['timing'].get('frame_index')
    if matched is None:
        # A logic edit can legitimately have no visible pixel change. Keep
        # that recording only when the audio and every frame are clocked.
        require(row['timing'].get('reason') in {'no_distinct_pixels', 'distinct_screenshot_only'} and not upper,
                'No verified screen-change frame')
        observed = None
    else:
        require(type(matched) is int and 1 <= matched <= len(pts), 'Invalid screen-change frame')
        observed = (pts[matched-1] + offset - end) / MS
        require(observed >= 0 and abs(observed - row['timing']['first_ms']) <= .01,
                'Recorded first-screen timing disagrees with replay')
    require(len(upper) < len(pts), 'No usable on-screen clock')
    # Microsecond MP4 time base. Sparse captures retain their long holds.
    times = [(n - first + 500) // 1000 for n in pts + [stop]]
    require(all(a < b for a, b in zip(times, times[1:])), 'Duplicate frame presentation time')
    lead = samples(start - offset - first)
    details = dict(frames=len(pts), overlay_frames=len(pts)-len(upper), arrival_upper_bound_frames=upper,
                   clock_error_ms=round(error/MS, 3), first_change_frame=matched,
                   first_change_ms=round(times[matched-1]/1000, 3) if matched else None,
                   after_speech_ms=round(observed, 3) if matched else None,
                   upper_bound=matched in upper if matched else row['timing'].get('upper_bound'),
                   screenshot_upper_ms=row['timing'].get('first_upper_ms') if not matched else None,
                   match_reason=row['timing'].get('reason'),
                   match_confidence=row['timing'].get('confidence'),
                   audio_start_ms=round(lead / 48, 3), duration_ms=round(times[-1]/1000, 3))
    return times, lead, details


def expression(values, lo=0, hi=None):
    """A balanced packet-index lookup, independent of any guessed FPS."""
    hi = len(values) if hi is None else hi
    if hi - lo == 1:
        return str(values[lo])
    mid = (lo + hi) // 2
    return f"if(lt(N,{mid}),{expression(values, lo, mid)},{expression(values, mid, hi)})"


def encode(video, data, times, delay, output):
    frames = len(times) - 1
    last = times[-1] - times[-2]
    total = samples(times[-1] * 1000)
    require(delay >= 0 and delay + len(data)//2 <= total, 'PCM would be cut short')
    # No B frames: display order and packet order coincide. MP4 derives each
    # non-final duration from consecutive decoding timestamps.
    bsf = (f"setts=ts='{expression(times[:-1])}':"
           f"duration='if(eq(N,{frames-1}),{last},DURATION)':time_base=1/1000000")
    require(len(bsf) < 115_000, 'Capture exceeds safe lookup size')
    cmd = [ft.FFMPEG, '-nostdin', '-v', 'error', '-filter_threads', '1', '-threads', '1', '-f', 'h264', '-i', str(video),
           '-f', 's16le', '-ar', str(RATE), '-ac', '1', '-i', 'pipe:0',
           '-map', '0:v:0', '-vf', f'trim=start_frame=1,crop={ft.WIDTH}:{ft.HEIGHT-CROP}:0:{CROP},setpts=PTS-STARTPTS',
           '-fps_mode', 'passthrough', '-c:v', 'libx264', '-crf', '15', '-preset', 'veryfast',
           '-bf', '0', '-threads:v', '1', '-pix_fmt', 'yuv420p', '-enc_time_base:v', '1:1000000',
           '-video_track_timescale', '1000000', '-bsf:v', bsf,
           '-map', '1:a:0', '-af', f'adelay={delay}S:all=1,apad=whole_len={total}',
           '-c:a', 'aac', '-b:a', '128k', '-map_metadata', '-1', '-movflags', '+faststart', str(output)]
    sp.run(cmd, input=data, check=True, timeout=180)


def verify(video, data, times, lead):
    info = json.loads(sp.check_output([
        ft.FFPROBE, '-v', 'error', '-select_streams', 'v:0', '-show_entries',
        'packet=pts,duration:stream=codec_name,width,height,pix_fmt,time_base',
        '-of', 'json', str(video)], timeout=30))
    stream, = info['streams']
    require(stream['codec_name'] == 'h264' and stream['pix_fmt'] == 'yuv420p' and
            (stream['width'], stream['height']) == (ft.WIDTH, ft.HEIGHT-CROP) and
            stream['time_base'] == '1/1000000', 'Unexpected encoded format')
    packets = info['packets']
    require(len(packets) == len(times) - 1, 'Encoder added or dropped frames')
    for packet, pts, next_pts in zip(packets, times, times[1:]):
        require(packet['pts'] == pts and packet['duration'] == next_pts - pts,
                'Encoded packet timing mismatch')
    # Recover the decoded AAC offset by waveform correlation at both ends of
    # the original clip. No speed, timestamp or sample correction follows.
    out = sp.check_output([ft.FFMPEG, '-v', 'error', '-i', str(video), '-map', '0:a:0',
                           '-f', 's16le', '-ar', str(RATE), '-ac', '1', '-'], timeout=60)
    audio = np.frombuffer(out, dtype='<i2')
    raw = np.frombuffer(data, dtype='<i2')
    require(abs(len(audio) - samples(times[-1]*1000)) <= 1024, 'Unexpected audio duration')
    lags, confidence = [], []
    for left, right in ((0, len(raw)//2), (len(raw)//2, len(raw))):
        peak = left + int(np.argmax(np.abs(raw[left:right].astype(np.int32))))
        start, end = max(0, peak-4000), min(len(raw), peak+4000)
        reference = raw[start:end].astype(float)
        origin = max(0, lead + start - 480)
        region = audio[origin:lead+end+480].astype(float)
        require(len(region) >= len(reference), 'Missing audio window')
        i = int(np.argmax(np.correlate(region, reference, mode='valid')))
        lag = origin + i - lead - start
        sample = region[i:i+len(reference)]
        corr = float(np.dot(reference, sample)) / max(1., float(np.linalg.norm(reference) * np.linalg.norm(sample)))
        require(abs(lag) <= 48 and corr > .90, 'Original PCM did not align with decoded audio')
        lags.append(round(lag / 48, 4))
        confidence.append(round(corr, 5))
    return dict(aac_offset_ms=lags, audio_correlation=confidence, video_pts_error_us=0)


def playback(session, stage, audio, destination):
    session, audio = session.resolve(), audio.resolve()
    require(not destination.is_symlink(), 'Output cannot be a link')
    destination = destination.resolve()
    require(destination.suffix.lower() == '.mp4' and not destination.exists()
            and session not in destination.parents and audio not in destination.parents,
            'Choose a new MP4 outside the recording and audio directories')
    row, data, start, end = choose(session, stage, audio)
    source = session / stage / 'frames.h264'
    times, lead, result = timeline(source.parent, row, start, end)
    with tempfile.TemporaryDirectory(dir=destination.parent) as tmp:
        output = Path(tmp) / 'verified.mp4'
        encode(source, data, times, lead, output)
        result.update(verify(output, data, times, lead))
        os.link(output, destination)
    result.update(stage=stage, clip=row['clip'], pcm_sha256=hashlib.sha256(data).hexdigest(),
                  pcm_duration_ms=len(data) / 96,
                  pcm_end_minus_event_ms=round(len(data) / 96 - (end - start) / MS, 3),
                  size_bytes=destination.stat().st_size)
    return result


if __name__ == '__main__':
    os.umask(0o077)
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('session', type=Path)
    p.add_argument('stage')
    p.add_argument('audio', type=Path)
    p.add_argument('output', type=Path)
    args = p.parse_args()
    try:
        print(json.dumps(playback(args.session, args.stage, args.audio, args.output),
                         ensure_ascii=False, indent=2))
    except (OSError, ValueError, TypeError, KeyError, sp.SubprocessError) as exc:
        p.exit(str(exc) + '\n' if isinstance(exc, ValueError) else type(exc).__name__ + '\n')
