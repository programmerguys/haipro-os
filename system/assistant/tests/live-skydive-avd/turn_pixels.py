"""Offline: python3 -B turn_pixels.py run

Use original frame indices and Android elapsedRealtimeNanos from clock_frames.py.
Find new content using labels and rectangles from matching native receipts and
pixel templates from the final Android screenshots. No assumed FPS or draw delay.
"""
import argparse
import hashlib
import json
import subprocess
from fractions import Fraction
from pathlib import Path

import numpy as np
from PIL import Image
from turn_timeline import check, controls, measure, ms


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def validate_movie(path, source):
    check(source['sha256'] == digest(path), 'different source movie')
    check(source['clock'] == 'Android elapsedRealtimeNanos', 'unexpected clock domain')
    info = json.loads(subprocess.check_output([
        'ffprobe', '-v', 'error', '-select_streams', 'v:0', '-show_packets',
        '-show_entries', 'packet=pts:stream=time_base,nb_frames,width,height',
        '-of', 'json', str(path)], timeout=60))
    stream, = info['streams']
    pts = [int(p['pts']) for p in info['packets']]
    tb = Fraction(stream['time_base'])
    frames = source['frames']
    check(len(pts) == len(frames) == int(stream['nb_frames']) == source['frame_count'],
          'frame count mismatch')
    for i, fr in enumerate(frames):
        check(fr['index'] == i and fr['pts'] == pts[i] and
              (i == 0 or (fr['ns'] > frames[i-1]['ns'] and pts[i] > pts[i-1])),
              f'bad timestamp order at frame {i}')
        check(abs(fr['video_ms'] - float(pts[i]*tb*1000)) < .001 and
              abs(fr['ns'] - frames[0]['ns'] - round((pts[i]-pts[0])*tb*10**9)) < 10**6,
              f'PTS disagrees with frame timestamp at frame {i}')
    return (stream['width'], stream['height'])


def decode_panel(movie, box, frames):
    x, y, w, h = box
    # Preserve variable-rate source order. Use demux timebase to prevent DTS rounding.
    args = ['ffmpeg', '-v', 'error', '-i', str(movie), '-map', '0:v:0',
            '-vf', f'format=gray,crop={w}:{h}:{x}:{y}:exact=1', '-fps_mode', 'passthrough',
            '-enc_time_base', 'demux', '-f', 'rawvideo', '-pix_fmt', 'gray', 'pipe:1']
    with subprocess.Popen(args, stdout=subprocess.PIPE) as pipe:
        for frame in frames:
            raw = pipe.stdout.read(w*h)
            check(len(raw) == w*h, 'incomplete video decode')
            yield frame, np.frombuffer(raw, dtype=np.uint8).reshape(h, w)
        check(not pipe.stdout.read(1) and pipe.wait() == 0, 'extra frames or decode error')


def key(it):
    return tuple(it[k] for k in ('type', 'label', 'x', 'y', 'w', 'h'))


class Patch:
    """A fully visible business label or button, in panel-relative screenshot pixels."""
    def __init__(self, item, rect, target):
        self.item = item
        self.rect = rect
        ref = target[rect]
        self.std = ref.std()
        check(self.std > 4, f"low-information template {item['label']}")
        self.norm = (ref - ref.mean()) / self.std
        self.ref = ref

    def score(self, image):
        a = image[self.rect].astype(np.float32)
        dev = a.std()
        corr = float(((a - a.mean()) * self.norm).mean() / dev) if dev > 1 else 0.
        return min(corr, 1.), float(dev / self.std), float(np.abs(a-self.ref).mean())


def prepare(folder, log, row, box, video_size):
    def event(point):
        return log['events'][row['receipts'][point]['event_index']]

    final = event('complete')
    shot = folder / f"turn{row['id']}.png"
    x, y, w, h = box
    with Image.open(shot) as image:
        check(image.size == video_size, 'screenshot and video dimensions differ')
        ref = np.asarray(image.crop((x,y,x+w,y+h)).convert('L'), dtype=np.float32)
    density = final['frame']['density']
    for point in ('first_content', 'first_control', 'complete'):
        frame = event(point)['frame']
        check(tuple(frame[k] for k in ('x','y','w','h')) == box and frame['density'] == density,
              'panel moved or changed density')
    previous = event('action')['tree']['items'] if 'action' in row['receipts'] else []
    old = {(it['type'], it['label']) for it in previous}
    first = {key(it) for it in event('first_content')['tree']['items']
             if (it['type'], it['label']) not in old}
    buttons = {key(it) for it in controls(event('first_control'))}
    patches, clipped = [], []
    groups = dict(first_content=[], first_control=[], complete=[])
    for it in final['tree']['items']:
        if it['label'] in ('收起浮层','关闭浮层') or not it['label'].strip():
            continue
        a, b, width, height = [round(it[k]*density) for k in ('x','y','w','h')]
        if a < 0 or b < 0 or a+width > w or b+height > h:
            clipped.append(dict(label=it['label'], panel_relative_px=[a,b,width,height]))
            continue
        pos = len(patches)
        if key(it) in first and it['type'] == 'text':
            groups['first_content'].append(pos)
        if key(it) in buttons:
            groups['first_control'].append(pos)
        groups['complete'].append(pos)
        patches.append(Patch(it, np.s_[b:b+height, a:a+width], ref))
    check(all(groups.values()), 'need distinct initial text and fully visible button targets')
    result = dict(id=row['id'], label=row['label'], tap_ns=row['tap_ns'],
                  screenshot_sha256=digest(shot), clipped_or_outside=clipped,
                  templates=[dict(type=p.item['type'], label=p.item['label']) for p in patches],
                  groups=groups)
    return result, patches


def find(result, row, frames, indices, scores, point):
    group = 'complete' if point == 'settled' else point
    corr, contrast, error = scores[:, result['groups'][group], :].transpose(2,0,1)

    def crossing(c, d):
        ok = (corr >= c) & (contrast >= d)
        if point == 'settled':
            ok &= (contrast <= 1.02) & (error <= 5)
        # The first control may be any enabled button. For every other event,
        # require every reference label, including the earlier streamed title.
        hit = np.any(ok, axis=1) if group == 'first_control' else np.all(ok, axis=1)
        pair = np.flatnonzero(hit[:-1] & hit[1:])
        check(len(pair), f"turn {row['id']} has no confirmed {point}")
        pos = int(pair[0])
        check(pos > 0 and not hit[:pos].any(), f'ambiguous early {point} match')
        return pos

    if point == 'settled':
        pos = crossing(.97, .98)
    else:
        pos = crossing(.90, .30)
        check(crossing(.80, .20) == pos == crossing(.95, .40),
              f"turn {row['id']} ambiguous contrast/correlation for {point}")
    index = indices[pos]
    frame, prior = frames[index], frames[index-1]
    ns, tap = frame['ns'], row['tap_ns']
    native = row['receipts'][group]['ns']
    active = [int(np.argmax(corr[pos] * (contrast[pos] >= .3)))] if group == 'first_control' else slice(None)
    scores_before = corr[:pos].max(axis=1) if group == 'first_control' else corr[:pos].min(axis=1)
    return dict(frame=index, ns=ns, video_ms=frame['video_ms'], after_tap_ms=ms(ns-tap),
                native_ms=ms(native-tap), minus_native_ms=ms(ns-native),
                previous_frame=index-1, previous_after_tap_ms=ms(prior['ns']-tap),
                frame_gap_ms=ms(ns-prior['ns']), confirmed_next_frame=index+1,
                min_corr=round(float(corr[pos,active].min()), 5),
                min_contrast_ratio=round(float(contrast[pos,active].min()), 5),
                max_mean_abs_error=round(float(error[pos,active].max()), 4),
                best_prior_corr=round(float(scores_before.max()), 5))


def analyze(folder):
    movie = folder / 'sample.mp4'
    log, timing, source = [json.loads((folder / name).read_bytes()) for name in
                           ('log.json', 'timing.json', 'frames.json')]
    check(timing['log_sha256'] == digest(folder/'log.json') and
          timing['turns'] == measure(log)['turns'], 'native timing mismatch')
    size = validate_movie(movie, source)
    rows, frames = timing['turns'], source['frames']
    panel = log['events'][rows[0]['receipts']['complete']['event_index']]['frame']
    box = tuple(panel[k] for k in ('x','y','w','h'))
    targets = [prepare(folder, log, r, box, size) for r in rows]
    # Scan from the frame preceding DOWN through the last frame before the next
    # DOWN. Do not gate on receipt time. A recorded frame can precede a receipt.
    starts = [log['events'][r['tap_event_index']].get('down',{}).get('ns',r['tap_ns']) for r in rows]
    begins = [max(0, sum(fr['ns'] < n for fr in frames) - 1) for n in starts]
    ends = [n + 1 for n in begins[1:]] + [len(frames)]
    values = [[] for _ in rows]
    for frame, image in decode_panel(movie, box, frames):
        for j, (_, templates) in enumerate(targets):
            if begins[j] <= frame['index'] < ends[j]:
                values[j].append([p.score(image) for p in templates])
    turns = []
    for j, row in enumerate(rows):
        result, _ = targets[j]
        indices = list(range(begins[j], ends[j]))
        scores = np.asarray(values[j])
        result['scan_inclusive'] = [indices[0], indices[-1]]
        order = ['first_content','first_control','complete','settled']
        for point in order:
            result[point] = find(result, row, frames, indices, scores, point)
        stamps = [result[p]['ns'] for p in order]
        check(stamps == sorted(stamps) and stamps[0] >= row['tap_ns'], 'bad video milestone order')
        turns.append(result)
    return dict(video_sha256=source['sha256'], log_sha256=timing['log_sha256'],
                clock=source['clock'], max_pts_drift_ns=source['max_pts_drift_ns'],
                frame_count=len(frames), panel_xywh_px=box,
                method=[
                    '0-based, source-order video frames. Durations use original Android timestamps.',
                    'First recorded match, not a display latency measurement. See previous frame and gap.',
                    'Compare final screenshot pixels inside fully visible native text and button bounds.',
                    'First content requires distinct initial text. First control requires at least one button.',
                    'Complete requires every fully visible business template, not offscreen or clipped content.',
                    'Visible if grayscale NCC >= 0.90 and SD ratio >= 0.30 for two consecutive frames.',
                    'Same onset required with NCC/SD thresholds 0.80/0.20 and 0.95/0.40.',
                    'Settled uses NCC >= 0.97, SD ratio 0.98–1.02, mean absolute error <= 5 of 255.',
                    'minus_native_ms is signed. Settled is compared to the complete native receipt.'],
                turns=turns)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('run', type=Path)
    folder = parser.parse_args().run
    report = analyze(folder)
    (folder/'pixels.json').write_text(json.dumps(report, indent=2, ensure_ascii=False)+'\n', encoding='utf-8')
    for row in report['turns']:
        print(row['id'], row['label'], *(f"{k} #{row[k]['frame']} {row[k]['after_tap_ms']} ms"
                 for k in ('first_content','first_control','complete','settled')))
