"""Verify and replay a single continuous --bugreport H.264 capture, offline.

  /usr/bin/python3 -B aa_playback.py [--align-end] RUN NEW.mp4

RUN contains frames.h264, frametime-capture.json (FrameProbe chunks, pre, post,
stop_ns or after.end_ns), speech.pcm (48 kHz mono S16LE), report.json (events,
first_tap), before.png, tap-before.png and tap-after.png. first_tap supplies
physical screenshot x/y, start_ns, end_ns and before/after screencap intervals
on the host monotonic clock. Only Android event ms and the painted frame times
share a wall clock. Android elapsed ns are *not* host monotonic ns.

For a button-triggered sheet, include button.png (full screen), button
(Android ms/ns and physical left/top x,y,w,h) and open (Android ms/ns) in
report.json. first_tap still denotes the first actual business interaction.
For a split render supply part.png and part_frame with frame bounds and Android
clock. early_touch.receipt.down/up may precede full rendering. Its visual
candidate must be checked against the saved adjacent frames.
With buttons[] the same button.png supplies a reference for each physical
rectangle. button and open identify the first selected entry. Later openings
remain part of the continuous video, even after the first interaction match.

Output: one H.264/AAC MP4, a same-stem JSON audit and adjacent PNG frame pairs.
No device calls. Never fill a missing clock with guessed FPS or arrival time.
--align-end shifts the complete original PCM such that its final audible sample
ends at SPEECH_END. No audio or video time stretching. Start drift is reported.
"""
from __future__ import annotations

import argparse
from collections import deque
from contextlib import contextmanager
from copy import copy
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess as sp
import tempfile

import numpy as np
from PIL import Image

import hybrid_playback as replay
from hybrid_playback import MS, ft, read, require, samples
from overlay_time import _read, stamp

SIZES = {(540, 1212), (720, 1616), (1080, 2424)}
BASE = (540, 1212)
TOP, BOTTOM = 122, 68  # native speech/progress indicators and system navigation
TOUCH_RADIUS = 32  # pixels at the analysis resolution only


def digest(path):
    h = hashlib.sha256()
    with path.open('rb') as source:
        for block in iter(lambda: source.read(1 << 20), b''):
            h.update(block)
    return h.hexdigest()


def dimensions(source):
    stream, = json.loads(sp.check_output([
        ft.FFPROBE, '-v', 'error', '-f', 'h264', '-select_streams', 'v:0',
        '-show_entries', 'stream=width,height', '-of', 'json', str(source)
    ], timeout=30))['streams']
    size = stream['width'], stream['height']
    require(size in SIZES, 'Unexpected capture dimensions')
    return size


@contextmanager
def geometry(size):
    # Both existing helpers use module constants. This CLI handles one take at
    # a time. Restore the defaults even when decoding or verification fails.
    old = ft.WIDTH, ft.HEIGHT, replay.CROP
    ft.WIDTH, ft.HEIGHT = size
    try:
        yield
    finally:
        ft.WIDTH, ft.HEIGHT, replay.CROP = old


def clock(raw, recv, offset, error, crop):
    # Different recorder builds size the glyphs in pixels or in screen units.
    # Resize only the top-left clock patch, never a frame sent to the encoder.
    choices = [crop] if crop else sorted({36, raw.shape[1] // 15})
    readings = []
    for height in choices:
        original = raw[:height, :height * 5, 1]
        patch = np.asarray(Image.fromarray(original).resize((180, 36), Image.Resampling.BOX))
        value = stamp(patch, recv, offset, error)
        if value is None:
            # The 1080p encoder can buffer more than stamp()'s 1.5 seconds.
            # Accept a late packet only when a second resampling agrees on
            # all nine painted digits. Receipt only disambiguates the date.
            local_ms = _read(patch)
            cross = np.asarray(Image.fromarray(original).resize((180, 36), Image.Resampling.BILINEAR))
            if local_ms is not None and _read(cross) == local_ms:
                day = 86_400_000 * MS
                utc = (local_ms - 8*3_600_000) * MS
                late = utc + (recv + offset - utc + day//2)//day*day - offset
                if 1500*MS < recv - late <= 5000*MS:
                    value = late
        if value is not None:
            readings.append((value, height))
    require(len(readings) == 1, 'Missing or ambiguous Android overlay')
    return readings[0]


def voice(report, data, align_end=False):
    events = report['events']

    def event(name):
        found = [e for e in events if e['type'] == name]
        require(len(found) == 1 and type(found[0]['ms']) is int, 'Missing or repeated speech event')
        return found[0]

    a, b = event('SPEECH_START'), event('SPEECH_END')
    start, end = a['ms'] * MS, b['ms'] * MS
    require(any(e['type'] == 'RTC_AUDIO_END' and (e.get('energy') is True or
                re.search(r'\benergy=true\b', e.get('text', ''))) for e in events),
            'No RTC audio energy evidence')
    require(0 < len(data) <= 60 * replay.RATE and len(data) % 2 == 0, 'Invalid speech.pcm')
    sha = hashlib.sha256(data).hexdigest()
    require(report.get('pcm_sha256', sha) == sha, 'PCM hash mismatch')
    # VoiceSession emits SPEECH_END in the final *audible* 10 ms buffer,
    # possibly earlier than AUDIO_END when PCM includes trailing silence.
    signal = np.flatnonzero(np.abs(np.frombuffer(data, '<i2').astype(np.int32)) >= 104)
    require(len(signal), 'No audible speech samples')
    last = int(signal[-1]) + 1
    sample = re.search(r'\bsample=(\d+)\b', b.get('text', ''))
    require(not sample or int(sample[1]) == last, 'PCM speech sample mismatch')
    require(0 < end-start and (align_end or abs(last/48 - (end-start)/MS) <= 80),
            'Inconsistent PCM and Android speech duration')
    if 'ns' in a and 'ns' in b:
        require(abs((b['ns'] - a['ns']) - (end - start)) <= 5 * MS,
                'Android wall clock changed during speech')
    return start, end, dict(pcm_sha256=sha, pcm_duration_ms=len(data)/96,
                            pcm_hash_confirmed='pcm_sha256' in report,
                            last_audible_sample=last,
                            rtc_speech_duration_ms=(end-start)//MS,
                            unshifted_audible_end_minus_event_ms=round(last/48 - (end-start)/MS, 4))


def sample(image):
    return np.asarray(image.resize(BASE, Image.Resampling.BOX), dtype=np.int16)


def references(folder, tap, report):
    refs = []
    size = None
    for name in ('before.png', 'tap-before.png', 'tap-after.png'):
        with Image.open(folder / name) as image:
            size = size or image.size
            require(size == image.size and size in SIZES, 'Mismatched full-screen references')
            refs.append(sample(image.convert('RGB')))
    x, y = tap['x'], tap['y']
    require(0 <= x < size[0] and 0 <= y < size[1], 'Tap outside reference')
    return (Change(refs[0], refs[1]),
            Change(refs[1], refs[2], (x*BASE[0]/size[0], y*BASE[1]/size[1])),
            Opening(folder, report, refs[0], size) if 'button' in report else None)


class Change:
    """Compare only discriminating pixels outside the status/touch overlays."""
    def __init__(self, old, new, touch=None, bounds=None):
        mask = ft._different(old, new)
        if bounds:
            x0, y0, x1, y1 = bounds
            mask[:y0] = mask[y1:] = False
            mask[:, :x0] = mask[:, x1:] = False
        mask[:(36 if bounds else TOP)] = False
        mask[-BOTTOM:] = False
        count = int(mask.sum())
        if touch:
            yy, xx = np.ogrid[:BASE[1], :BASE[0]]
            mask &= (xx-touch[0])**2 + (yy-touch[1])**2 > TOUCH_RADIUS**2
        self.pixels = int(mask.sum())
        self.excluded = count - self.pixels
        self.usable = self.pixels >= 40
        self.yx = np.nonzero(mask)
        self.old, self.new = old[self.yx], new[self.yx]
        self.scale = np.max(np.abs(self.old - self.new), axis=1)
        # In a large surface replacement, matching the solid background alone
        # cannot establish that the content has appeared. Check its edges too.
        edges = np.zeros_like(mask)
        for axis in (0, 1):
            edges |= ft._different(new, np.roll(new, 2, axis=axis))
        detail = edges[self.yx]
        self.detail = detail if detail.sum() >= 80 else None

    def stable_subset(self, screens):
        """Exclude movement already underway in the pre-tap screenshot.

        Only *remove* pixels from the two-screenshot difference mask. Require
        every retained pixel to agree with the old screenshot, disagree with
        the new one, and remain stable through three consecutive pre-tap
        frames. No post-tap video pixels participate in selecting this mask.
        """
        stable = np.ones(self.pixels, dtype=bool)
        previous = None
        for screen in screens:
            current = screen[self.yx]
            stable &= np.max(np.abs(current-self.old), axis=1) <= 28
            stable &= np.max(np.abs(current-self.new), axis=1) > 28
            if previous is not None:
                stable &= np.max(np.abs(current-previous), axis=1) <= 28
            previous = current
        count = int(stable.sum())
        if count < 40 or (self.detail is not None and self.detail[stable].sum() < 80):
            return None
        subset = copy(self)
        subset.pixels = count
        subset.yx = tuple(axis[stable] for axis in self.yx)
        subset.old, subset.new = self.old[stable], self.new[stable]
        subset.scale = self.scale[stable]
        subset.detail = self.detail[stable] if self.detail is not None else None
        return subset

    def compare(self, screen):
        if not self.usable:
            return dict(kind='unresolved')
        current = screen[self.yx]

        def score(ref):
            distance = np.max(np.abs(current - ref), axis=1)
            ratio = np.minimum(1., distance / self.scale)
            return float(ratio.mean()), float(ratio[self.detail].mean()
                                              if self.detail is not None else ratio.mean())

        old, old_detail = score(self.old)
        new, new_detail = score(self.new)
        kind = 'transition'
        if old <= .30 and new >= .60 and old_detail <= .38:
            kind = 'old'
        elif new <= .30 and old >= .60 and new_detail <= .38:
            kind = 'new'
        return dict(kind=kind, old_error=round(old, 4), new_error=round(new, 4),
                    old_detail_error=round(old_detail, 4), new_detail_error=round(new_detail, 4))


class Track:
    """Keep actual consecutive frames as evidence, never insert them in playback."""
    def __init__(self, change, name):
        self.change = change
        self.name = name
        self.old = self.matched = self.onset = None
        self.anchor = None

    def anchor_before_tap(self, history):
        if self.old or len(history) != 3 or not self.change.usable:
            return
        subset = self.change.stable_subset([screen for _, screen in history])
        if subset is None:
            return
        metrics = [subset.compare(screen) for _, screen in history]
        if not all(metric['kind'] == 'old' for metric in metrics):
            return
        self.anchor = dict(reference_pixels=self.change.pixels,
                           stable_pixels=subset.pixels,
                           baseline_frames=[row['index'] for row, _ in history])
        for (row, _), metric in zip(history, metrics):
            row['tap_unfiltered'] = row[self.name]
            row[self.name] = metric
        self.change = subset
        self.old = history[-1][0]

    def observe(self, frame, screen, raw, previous, eligible, shape=None):
        if self.matched:
            return
        metric = self.change.compare(screen)
        if shape is not None:
            metric.update(shape)
            if metric['kind'] == 'new' and not shape['shape_match']:
                metric['kind'] = 'transition'
        frame[self.name] = metric
        if metric['kind'] == 'old':
            self.old = frame
            self.onset = None
        elif not eligible or not self.old:
            # A match already present before the trigger cannot prove a response.
            if metric['kind'] == 'new':
                self.old = None
        elif metric['kind'] == 'new':
            self.matched = (frame, raw, previous)
        elif (metric['kind'] == 'transition' and self.name == 'panel' and not self.onset and shape is None
              and metric['old_error'] >= .20 and metric['new_error'] <= .82
              and metric['old_detail_error'] >= .18 and metric['new_detail_error'] <= .85):
            # A partial fade or progressive render, reported separately and
            # only retained if a full match follows without a return to old.
            self.onset = (frame, raw, previous)

    def result(self, path, screenshot_ms):
        result = dict(changed_pixels=self.change.pixels, masked_touch_pixels=self.change.excluded,
                      baseline_frame=self.old['index'] if self.old else None)
        if self.anchor:
            result['stable_pre_tap_mask'] = self.anchor
        if not self.matched:
            if not self.change.usable:
                return dict(result, reason='no_distinct_pixels', confidence='none')
            return dict(result, reason='distinct_screenshot_only', confidence='upper_bound',
                        upper_bound=True,
                        screenshot_upper_ms=screenshot_ms)

        full = evidence(path, self.matched, self.name)
        result.update(full, reason='matched', upper_bound=False, confidence=(
            'high' if full['new_error'] <= .16 and full['old_error'] >= .79 else 'medium'))
        if self.onset:
            result['partial_candidate'] = evidence(path, self.onset, self.name, '-partial')
        return result


def evidence(path, pair, label, extra=''):
    row, raw, prior = pair
    files = []
    for suffix, image in (('-previous', prior), ('', raw)):
        file = path.parent / (path.stem + '-' + label + extra + suffix + '.png')
        Image.fromarray(image).save(file)
        files.append(file.name)
    return dict(frame_index=row['index'], video_ms=row['pts_us']/1000,
                previous_after_speech_ms=row['previous_after_speech_ms'],
                after_speech_ms=row['after_speech_ms'], previous_png=files[0],
                png=files[1], **row[label])


def box(event, size):
    x, y, w, h = (event[k] for k in ('x', 'y', 'w', 'h'))
    require(0 <= x < x+w <= size[0] and 0 <= y < y+h <= size[1], 'Invalid frame geometry')
    return tuple(round(k*BASE[0]/size[0]) for k in (x, y, x+w, y+h))


class Ink:
    """Signed stroke gradients. A matching flat background earns no credit."""
    @staticmethod
    def edges(image):
        gray = (image[:, :, 0]+2*image[:, :, 1]+image[:, :, 2]) // 4
        dx, dy = np.zeros_like(gray), np.zeros_like(gray)
        dx[:, 1:-1] = gray[:, 2:]-gray[:, :-2]
        dy[1:-1, :] = gray[2:, :]-gray[:-2, :]
        return np.stack((dx, dy), axis=2)

    def __init__(self, image, bounds, event, *, button=False):
        x, y, right, bottom = bounds
        self.ms = event['ms']
        # Ignore the outline and the recorder strip. Buttons can sit entirely
        # inside the area normally reserved for microphone/progress indicators.
        inset = max(8, (right-x)//8) if button else 8
        self.left, self.right = x+inset, right-inset
        self.top = max(36, y+6)
        patch = self.edges(image)[self.top:bottom-6, self.left:self.right]
        iy, ix = np.nonzero(np.max(abs(patch), axis=2) > 50)
        self.iy, self.ix = iy, ix+self.left
        self.expected = patch[iy, ix].astype(np.float32)
        self.rows = np.zeros(len(patch))
        np.add.at(self.rows, iy, np.abs(self.expected).sum(axis=1))
        self.bands = iy//48
        self.strong = np.bincount(self.bands) >= 55

    def match(self, screen, ms, *, slide=False):
        # The notification can be a few refreshes before or after the pixels.
        # Do not search the entire recording for a coincidentally similar icon.
        info = dict(after_event_ms=ms-self.ms, shape_match=False)
        if not -250 <= ms-self.ms <= 1200 or not self.strong.any():
            return info
        field = self.edges(screen)
        choices = [self.top]
        if slide:
            # A resize can move the entire panel hundreds of pixels. Locate
            # plausible offsets by row energy; verify actual signed strokes
            # and each occupied horizontal band at a single common offset.
            profile = np.abs(field[:, self.left:self.right]).sum(axis=(1, 2)).astype(float)
            power = np.convolve(profile**2, np.ones(len(self.rows)), 'valid')
            score = np.correlate(profile, self.rows, 'valid')/np.sqrt(np.maximum(power, 1))
            choices.extend(int(v) for v in np.argsort(-score)[:8] if v >= 36)
        best = -2.
        for top in choices:
            current = field[top+self.iy, self.ix].astype(np.float32)
            agreement = 2*(self.expected*current).sum(axis=1)
            power = (self.expected**2 + current**2).sum(axis=1)
            score = float(agreement.sum()/power.sum())
            if score <= best:
                continue
            best = score
            bands = np.bincount(self.bands, agreement)/np.maximum(1, np.bincount(self.bands, power))
            weakest = float(bands[self.strong].min())
            info.update(shape_score=round(score, 4), weakest_band=round(weakest, 4),
                        vertical_shift_px=top-self.top, shape_match=score >= .78 and weakest >= .60)
        return info


class Opening:
    """Measure the floating button, then the sheet entrance before its content settles."""
    def __init__(self, folder, report, original, size):
        button, opened = report['button'], report['open']
        self.button_ms, self.open_ms = button['ms'], opened['ms']
        require(self.button_ms <= self.open_ms and button['ns'] <= opened['ns'],
                'Button and open events out of order')
        def reference(name):
            with Image.open(folder / name) as image:
                require(image.size == size, 'Stage screenshot is not full-screen')
                return sample(image.convert('RGB'))
        target = reference('button.png')
        self.entries, self.slots = {}, []
        self.together = None
        self.ignore = np.zeros(original.shape[:2], bool)

        def add_button(event, name):
            bounds = box(event, size)
            if bounds not in self.entries:
                left, top, right, bottom = bounds
                self.ignore[max(0, top-TOUCH_RADIUS):bottom+TOUCH_RADIUS,
                            max(0, left-TOUCH_RADIUS):right+TOUCH_RADIUS] = True
                track = Track(Change(original, target, bounds=bounds), name)
                self.entries[bounds] = (track, Ink(target, bounds, event, button=True))
            return self.entries[bounds][0]

        self.button = add_button(button, 'button')
        if 'buttons' in report:
            require(isinstance(report['buttons'], list) and report['buttons'], 'Invalid buttons list')
            for i, entry in enumerate(report['buttons'], 1):
                slot = add_button(dict({'ms': self.button_ms}, **entry), f'button-{i}')
                require(slot not in self.slots, 'Duplicate button rectangle')
                self.slots.append(slot)
            require(self.button in self.slots, 'Selected button missing from list')
        self.content = {}
        self.matched = {}
        for name, key, file in (('part', 'part_frame', 'part.png'), ('panel_content', 'frame', 'tap-before.png')):
            if report.get(key):
                event = report[key]
                self.content[name] = Ink(reference(file), box(event, size), event)
        self.early = report.get('early_touch')
        self.baseline = None
        if self.early:
            receipt = self.early['receipt']
            self.down, self.up = receipt['down']['ms'], receipt['up']['ms']
            require(self.content['part'].ms <= self.down <= self.up < self.content['panel_content'].ms,
                    'Invalid early touch chronology')
            x, y, right, bottom = box(report['part_frame'], size)
            yy, xx = np.ogrid[:BASE[1], :BASE[0]]
            tx, ty = (self.early[k]*BASE[0]/size[0] for k in ('x', 'y'))
            self.early_area = ((xx >= x) & (xx < right) & (yy >= y) & (yy < bottom)
                               & ((xx-tx)**2 + (yy-ty)**2 > (2*TOUCH_RADIUS)**2))
        self.original = original
        self.first = self.confirmed = None

    def observe(self, row, screen, raw, previous):
        if row['android_ms'] < self.open_ms:
            simultaneous = bool(self.slots and not self.together)
            for track, ink in self.entries.values():
                if track.matched and not simultaneous:
                    continue
                shape = ink.match(screen, row['android_ms'])
                if not track.matched:
                    track.observe(row, screen, raw, previous, row['after_speech_ms'] >= 0, shape)
                elif simultaneous:
                    row[track.name] = dict(track.change.compare(screen), **shape)
                if simultaneous:
                    simultaneous = bool(track.matched and shape['shape_match']
                                        and row[track.name]['kind'] == 'new')
            if simultaneous and previous is not None:
                row['buttons_together'] = dict(count=len(self.slots), reason='simultaneous_stroke_match')
                self.together = (row, raw, previous)
            return
        for name, ink in self.content.items():
            if name in self.matched:
                continue
            match = ink.match(screen, row['android_ms'], slide=True)
            row[name] = match
            if match['shape_match'] and previous is not None:
                self.matched[name] = (row, raw, previous)
        if not self.confirmed:
            self.drawer(row, screen, raw, previous)
        if self.early and 'part' in self.matched and 'panel_content' not in self.matched:
            self.early_change(row, screen, raw, previous)
        if 'panel_content' in self.content:
            return self.content['panel_content'].match(screen, row['android_ms'])

    def early_change(self, row, screen, raw, previous):
        ms = row['android_ms']
        if ms < self.down:
            self.baseline = (row['index'], screen)
        elif self.baseline and self.up <= ms < self.content['panel_content'].ms and 'early_touch' not in self.matched:
            index, baseline = self.baseline
            delta = (np.max(abs(screen-baseline), axis=2) > 48) & self.early_area
            count = int(delta.sum())
            # Extra animation, press highlight and a whole new layout are
            # intentionally not accepted as a timed result on their own.
            row['early_touch'] = dict(changed_pixels=count, baseline_frame=index,
                                      after_down_ms=ms-self.down, after_up_ms=ms-self.up)
            if 80 <= count <= .20*self.early_area.sum() and previous is not None:
                self.matched['early_touch'] = (row, raw, previous)

    def drawer(self, row, screen, raw, previous):
        # Look for the first wide lower-screen change persisting into the
        # next frame. Ignore the entire button and press footprint, and reject
        # global flashes. The first few rows need not match the final layout.
        # A window shadow alone can meet the ordinary 28-level difference.
        delta = np.max(np.abs(screen-self.original), axis=2) > 72
        delta[self.ignore] = False
        mid = BASE[1]//2
        broad = delta[mid:].sum(axis=1) >= .40*BASE[0]
        bands = np.flatnonzero(broad[:-2] & broad[1:-1] & broad[2:])
        upper = float(delta[TOP:mid].mean())
        visible = bool(len(bands) and upper < .20)
        row['panel_open'] = dict(kind='bottom_band' if visible else 'pending',
                                 top_row=int(bands[0]+mid) if visible else None,
                                 upper_change_fraction=round(upper, 4),
                                 after_open_ms=row['android_ms']-self.open_ms)
        if not visible:
            self.first = None
        elif self.first:
            self.confirmed = row['index']
        elif previous is not None:
            self.first = (row, raw, previous)

    def result(self, path, end, panel):
        button = self.button.result(path, self.open_ms-end)
        button['event_after_speech_ms'] = self.button_ms-end
        if self.button.matched:
            button['after_button_event_ms'] = button['after_speech_ms'] - (self.button_ms-end)
        if self.confirmed and panel.get('frame_index') and self.first[0]['index'] <= panel['frame_index']:
            sheet = evidence(path, self.first, 'panel_open')
            sheet.update(reason='persistent_lower_band', confirmed_by=self.confirmed,
                         confidence='visual_candidate', upper_bound=False)
        else:
            sheet = dict(reason='no_confirmed_lower_band', confidence='none')
        sheet['open_after_speech_ms'] = self.open_ms-end
        if 'after_speech_ms' in panel:
            panel['after_open_ms'] = panel['after_speech_ms']-sheet['open_after_speech_ms']
        stages = dict(button=button, panel_open=sheet)
        if self.slots:
            stages['buttons'] = [button if item is self.button else item.result(path, self.open_ms-end)
                                 for item in self.slots]
            stages['buttons_together'] = (evidence(path, self.together, 'buttons_together')
                                          if self.together else dict(reason='no_simultaneous_match'))
        if self.early:
            touch = self.matched.get('early_touch')
            stages['early_touch'] = (dict(evidence(path, touch, 'early_touch'),
                                          reason='change_outside_touch', confidence='visual_candidate')
                                     if touch else dict(reason='no_distinct_pixels', confidence='none'))
        for name, ink in self.content.items():
            if name not in self.matched:
                stages[name] = dict(reason='no_distinct_stroke_match', confidence='none')
                continue
            result = evidence(path, self.matched[name], name)
            result.update(after_open_ms=result['after_speech_ms']-sheet['open_after_speech_ms'],
                          reason='stroke_match', event_after_speech_ms=ink.ms-end)
            stages[name] = result
        return stages


def analyse(folder, path, report, start, end, last_sample, align_end):
    meta = read(folder / 'frametime-capture.json')
    require(not meta.get('note') and not meta.get('elapsed_limit'), 'Incomplete capture')
    pre, post = meta['pre'], meta['post']
    offset = (pre['offset_ns'] + post['offset_ns']) // 2
    error = (max(pre['error_ns'], post['error_ns']) + MS
             + abs(pre['offset_ns'] - post['offset_ns']) // 2)
    require(0 < error <= 100*MS, 'Unreliable host clock')
    stop = meta.get('stop_ns') or meta['after']['end_ns']
    tap = report['first_tap']
    before, after = tap['before'], tap['after']
    begin = tap['start_ns']
    require(end-offset <= before['start_ns'] <= before['end_ns'] <= begin
            <= tap['end_ns'] <= after['start_ns'] <= after['end_ns'] <= stop,
            'Invalid tap or screenshot chronology')
    if 'ms' in tap:
        begin = tap['ms']*MS - offset
        require(tap['start_ns']-error <= begin <= tap['end_ns']+error,
                'Android tap clock outside host interval')
    source = folder / 'frames.h264'
    chunks = meta['chunks']
    require(chunks and chunks[-1][0] == source.stat().st_size
            and all(a[0] < b[0] and a[1] <= b[1] for a, b in zip(chunks, chunks[1:])),
            'Incomplete or out-of-order packet receipts')
    first, second, opening = references(folder, tap, report)
    trigger = opening.open_ms*MS if opening else end
    require(end <= trigger < begin+offset, 'Invalid open time')
    panel, action = Track(first, 'panel'), Track(second, 'tap')
    frames, hosts = [], []
    previous = crop = None
    pre_tap = deque(maxlen=3)
    for idx, recv, raw in ft._decode(source, chunks):
        require(idx == len(hosts)+1, 'Skipped source frame')
        try:
            host, crop = clock(raw, recv, offset, error, crop)
        except ValueError as exc:
            raise ValueError(f'Frame {idx}: {exc}') from exc
        require(not hosts or host > hosts[-1], f'Frame {idx}: non-increasing Android clock')
        hosts.append(host)
        frame = dict(index=idx, pts_us=(host-hosts[0])//1000, android_ms=(host+offset)//MS,
                     after_speech_ms=(host+offset-end)//MS, receive_ns=recv,
                     previous_after_speech_ms=frames[-1]['after_speech_ms'] if frames else None,
                     arrival_delay_ms=round((recv-host)/MS, 3))
        frames.append(frame)
        if host <= after['end_ns'] and not action.matched:
            screen = sample(Image.fromarray(raw))
            if host < begin:
                shape = opening.observe(frame, screen, raw, previous) if opening else None
                # One real old-state anchor suffices prior to the eligible
                # window. Never search a placeholder for the final content.
                if not panel.old or not opening or (host+offset >= trigger and
                                                     (shape is None or shape['after_event_ms'] >= -250)):
                    panel.observe(frame, screen, raw, previous, host+offset >= trigger, shape)
            if host >= end-offset and (panel.matched or host >= before['start_ns']):
                if host >= begin and pre_tap:
                    action.anchor_before_tap(pre_tap)
                    pre_tap.clear()
                action.observe(frame, screen, raw, previous, host >= begin)
                if before['start_ns'] <= host < begin:
                    pre_tap.append((frame, screen))
        previous = raw
    require(len(hosts) >= 2 and hosts[0]+offset <= start and hosts[-1] < stop,
            'Speech or video outside verified recording interval')
    times = [f['pts_us'] for f in frames] + [round((stop-hosts[0])/1000)]
    require(times[-1] > times[-2], 'Empty final frame duration')
    start_sample = samples(start-offset-hosts[0])
    end_sample = samples(end-offset-hosts[0])
    lead = end_sample - last_sample if align_end else start_sample
    require(lead >= 0, 'Aligned speech would start before recording')
    # Screenshot timing must include host calibration uncertainty. The actual
    # frame-to-speech differences use two Android wall timestamps directly.
    panel_result = panel.result(path, round((before['end_ns'] + offset + error - end)/MS, 3))
    click_result = action.result(path, round((after['end_ns'] + offset + error - end)/MS, 3))
    stages = opening.result(path, end//MS, panel_result) if opening else {}
    if action.matched:
        click_result['after_tap_start_ms'] = round((hosts[click_result['frame_index']-1]-begin)/MS, 3)
    return times, lead, dict(
        frame_count=len(hosts), crop_top_px=crop, timestamp='android_overlay', frames=frames,
        delayed_frames=[row['index'] for row in frames if row['arrival_delay_ms'] > 1500],
        max_arrival_delay_ms=max(row['arrival_delay_ms'] for row in frames),
        duration_ms=times[-1]/1000, audio_start_ms=round(lead/48, 4),
        audio_alignment='SPEECH_END' if align_end else 'SPEECH_START',
        audio_start_minus_event_ms=round((lead-start_sample)/48, 4),
        audible_end_minus_event_samples=lead+last_sample-end_sample,
        speech_start_ms=start_sample/48,
        speech_end_ms=(end-offset-hosts[0])//MS, host_clock_error_ms=round(error/MS, 3),
        analysis_size=BASE, ignored_top_px=TOP, ignored_bottom_px=BOTTOM, touch_radius_px=TOUCH_RADIUS,
        tap_clock='android_event' if 'ms' in tap else 'host_command_start',
        panel=panel_result, first_tap=click_result, **stages,
        note='Earliest recorded match. The recorder can skip refreshes. '
             'A partial candidate is not a full match. Host clock error applies to host events. '
             'Screenshot bounds include capture time.')


def playback(folder, destination, align_end=False):
    folder = folder.resolve()
    require(destination.suffix.lower() == '.mp4' and not destination.is_symlink()
            and not destination.exists(), 'Choose a new MP4')
    source = folder / 'frames.h264'
    names = ('frames.h264', 'frametime-capture.json', 'report.json', 'speech.pcm',
             'before.png', 'tap-before.png', 'tap-after.png')
    require(all((folder/name).is_file() and not (folder/name).is_symlink() for name in names),
            'Missing or linked capture input')
    report = read(folder / 'report.json')
    if 'button' in report or 'open' in report:
        require('button' in report and 'open' in report and (folder/'button.png').is_file()
                and not (folder/'button.png').is_symlink(), 'Incomplete button/open evidence')
        names += ('button.png',)
        if report.get('part_frame'):
            require((folder/'part.png').is_file() and not (folder/'part.png').is_symlink(),
                    'Missing part screenshot')
            names += ('part.png',)
    data = (folder / 'speech.pcm').read_bytes()
    start, end, audio = voice(report, data, align_end)
    size = dimensions(source)
    with tempfile.TemporaryDirectory(dir=destination.parent) as tmp, geometry(size):
        movie = Path(tmp) / destination.name
        hashes = {name: digest(folder/name) for name in names}
        times, lead, audit = analyse(folder, movie, report, start, end,
                                     audio['last_audible_sample'], align_end)
        replay.CROP = audit['crop_top_px']
        replay.encode(source, data, times, lead, movie)
        audit.update(replay.verify(movie, data, times, lead), **audio)
        require(hashes == {name: digest(folder/name) for name in names}, 'Capture changed during replay')
        audit.update(source_size=size, video_size=[size[0], size[1]-replay.CROP],
                     input_sha256=hashes, mp4_sha256=digest(movie), size_bytes=movie.stat().st_size)
        movie.with_suffix('.json').write_text(json.dumps(audit, indent=2) + '\n')
        outputs = list(Path(tmp).iterdir())
        require(not any(os.path.lexists(destination.parent / f.name) for f in outputs),
                'Existing output or evidence with the same name')
        for f in outputs:
            os.link(f, destination.parent / f.name)
    return audit


if __name__ == '__main__':
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--align-end', action='store_true', help='align final audible sample to SPEECH_END')
    parser.add_argument('run', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    try:
        summary = playback(args.run, args.output, args.align_end)
        summary.pop('frames')
        print(json.dumps(summary, indent=2))
    except (ValueError, TypeError, KeyError, OSError, sp.SubprocessError) as exc:
        parser.exit(1, (str(exc) if isinstance(exc, ValueError) else type(exc).__name__) + '\n')
