"""Offline tests with synthetic pictures and known, nonuniform recorder clocks."""
import hashlib
import json
from pathlib import Path
import subprocess as sp
import tempfile
import unittest

import numpy as np
from PIL import Image, ImageDraw

import aa_playback as aa
from aa_playback import MS, ft
from test_overlay_time import draw

TIMES = (1000, 1124, 1325, 1540, 1800, 1876, 1938, 2012, 2201, 2468, 2711, 2844)
OFFSET = 5_000 * MS


def clock(ms, crop):
    wall = ms + OFFSET // MS
    mark = draw(f'0800{wall//1000:02d}{wall%1000:03d}')
    patch = Image.new('L', (180, 36))
    patch.paste(Image.fromarray(mark))
    return patch.resize((crop*5, crop), Image.Resampling.NEAREST)


def sound():
    t = np.arange(19200) / aa.replay.RATE
    data = (17000*np.sin(2*np.pi*(300*t + 2200*t*t))).astype('<i2')
    data[-1] = 104
    return data.tobytes() + bytes(9600)  # extra 100 ms trailing silence


def report(data):
    return dict(events=[
        dict(type='SPEECH_START', ms=6200, ns=150*MS),
        dict(type='SPEECH_END', ms=6600, ns=550*MS, text='sample=19200'),
        dict(type='RTC_AUDIO_END', text='packets=41 energy=true')],
        pcm_sha256=hashlib.sha256(data).hexdigest(),
        first_tap=dict(x=780, y=1460, start_ns=2000*MS, end_ns=2100*MS,
                       before=dict(start_ns=1940*MS, end_ns=1990*MS),
                       after=dict(start_ns=2300*MS, end_ns=2390*MS)))


def fixture(folder, size, crop, *, with_button=False):
    data = sound()
    (folder/'speech.pcm').write_bytes(data)
    meta = report(data)
    initial = Image.new('RGB', (1080, 2424), (29, 42, 60))
    times = TIMES
    if with_button:
        times = tuple(sorted(TIMES + (1680, 1740, 1760, 1780, 1790)))
        button = initial.copy()
        ImageDraw.Draw(button).rectangle((700, 1800, 890, 1924), fill=(234, 120, 40))
        for x in range(740, 858, 28):
            ImageDraw.Draw(button).rectangle((x, 1830, x+12, 1890), fill=(12, 12, 12))
        button.save(folder/'button.png')
        meta.update(button=dict(ms=6670, ns=620*MS, x=700, y=1800, w=190, h=124),
                    open=dict(ms=6750, ns=700*MS))
    (folder/'report.json').write_text(json.dumps(meta))
    panel = initial.copy()
    paint = ImageDraw.Draw(panel)
    paint.rectangle((100, 600, 960, 1650), fill=(198, 144, 65))
    for row in range(720, 1540, 160):
        paint.rectangle((160, row, 630, row+64), fill=(52, 54, 70))
    action = panel.copy()
    ImageDraw.Draw(action).rectangle((280, 820, 465, 1130), fill=(221, 240, 223))
    if with_button:
        panel = initial.copy()
        ImageDraw.Draw(panel).rectangle((100, 1320, 960, 2260), fill=(204, 138, 75))
        action = panel.copy()
        ImageDraw.Draw(action).rectangle((300, 1600, 490, 1950), fill=(40, 40, 40))
    initial.save(folder/'before.png')
    panel.save(folder/'tap-before.png')
    action.save(folder/'tap-after.png')
    source = folder/'frames.h264'
    command = [ft.FFMPEG, '-nostdin', '-v', 'error', '-f', 'rawvideo', '-pix_fmt', 'rgb24',
               '-s', f'{size[0]}x{size[1]}', '-i', '-', '-threads', '1', '-c:v', 'libx264',
               '-pix_fmt', 'yuv420p', '-preset', 'ultrafast', '-crf', '14', '-bf', '0',
               '-f', 'h264', str(source)]
    with sp.Popen(command, stdin=sp.PIPE) as enc:
        enc.stdin.write(Image.new('RGB', size, 'white').tobytes())  # metadata slate
        for ms in times:
            image = initial if ms < 1800 else panel if ms < 2201 else action
            if ms == 1800:
                image = Image.blend(initial, panel, .5)
            if with_button and ms in (1680, 1740):
                image = button
            image = image.copy()
            marks = ImageDraw.Draw(image)
            if with_button and ms == 1760:
                marks.ellipse((765, 1832, 825, 1892), fill='white')
            if with_button and ms == 1780:
                marks.rectangle((0, 0, 1079, 2423), fill='white')
            if with_button and ms == 1790:
                marks.rectangle((100, 2350, 960, 2423), fill=(204, 138, 75))
            if ms >= 1325:
                marks.rectangle((0, 120, 1079, 232), fill=(34, 210, 166))
            if ms == 2012:
                marks.ellipse((743, 1423, 817, 1497), fill='white')
            rec = image.resize(size, Image.Resampling.BOX)
            rec.paste(clock(ms, crop))
            enc.stdin.write(rec.tobytes())
    assert enc.returncode == 0
    frames = json.loads(sp.check_output([
        ft.FFPROBE, '-v', 'error', '-f', 'h264', '-show_entries',
        'frame=pkt_pos,pkt_size', '-of', 'json', str(source)]))['frames']
    assert len(frames) == len(times) + 1
    chunks = [[int(row['pkt_pos'])+int(row['pkt_size']), (ms+33)*MS]
              for row, ms in zip(frames, (800,)+times)]
    sync = dict(offset_ns=OFFSET, error_ns=3*MS)
    meta = dict(pre=sync, post=sync, stop_ns=2951*MS, chunks=chunks)
    (folder/'frametime-capture.json').write_text(json.dumps(meta))


class ReplayTests(unittest.TestCase):
    def test_buttons_together_requires_same_frame_and_selected_slot_can_be_second(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            base = np.zeros((1212, 540, 3), np.int16)
            target = base.copy()
            entries = []
            for x in (15, 190, 365):
                entries.append(dict(x=x, y=50, w=153, h=52))
                target[50:102, x:x+153] = 110
                target[66:87, x+40:x+110:8] = 255
            Image.fromarray(target.astype(np.uint8)).save(folder/'button.png')
            report = dict(buttons=entries, button=dict(entries[1], ms=900, ns=900*MS),
                          open=dict(ms=1200, ns=1200*MS))
            opening = aa.Opening(folder, report, base, aa.BASE)
            partial, alternate = target.copy(), target.copy()
            partial[:, 360:] = 0
            alternate[:, :180] = 0
            prior = None
            for i, active in enumerate((base, partial, alternate, target), 1):
                row = dict(index=i, android_ms=800+i*50, after_speech_ms=i*50,
                           previous_after_speech_ms=(i-1)*50, pts_us=i*50000)
                raw = active.astype(np.uint8)
                opening.observe(row, active, raw, prior)
                prior = raw
            stages = opening.result(folder/'three.mp4', 800, {})
            self.assertEqual([r['frame_index'] for r in stages['buttons']], [2, 2, 3])
            self.assertEqual(stages['button'], stages['buttons'][1])
            self.assertEqual(stages['buttons_together']['frame_index'], 4)
            self.assertEqual(stages['buttons_together']['count'], 3)

    def test_top_button_requires_right_strokes_and_nearby_time(self):
        base = np.zeros((1212, 540, 3), np.int16)
        target = base.copy()
        target[43:105, 195:345] = 120
        microphone = target.copy()
        target[62:86, 245:310:7] = 255
        microphone[52:63, 210:285:5] = 255
        box = (195, 43, 345, 105)
        self.assertGreater(aa.Change(base, target, bounds=box).pixels, 1000)
        ink = aa.Ink(target, box, dict(ms=2500), button=True)
        self.assertTrue(ink.match(target, 2530)['shape_match'])
        self.assertFalse(ink.match(target, 1500)['shape_match'])
        self.assertFalse(ink.match(microphone, 2499)['shape_match'])

    def test_animated_text_matches_at_a_common_offset_and_shell_does_not(self):
        placeholder = np.zeros((1212, 540, 3), np.int16)
        placeholder[720:1110, 25:515] = 64
        part = placeholder.copy()
        part[760:802, 60:268:8] = 255
        full = part.copy()
        full[895:925, 50:275:7] = 255
        full[985:1015, 50:445:8] = 255
        box = (25, 720, 515, 1110)
        ink = aa.Ink(full, box, dict(ms=3200))
        self.assertFalse(ink.match(placeholder, 3220, slide=True)['shape_match'])
        self.assertFalse(ink.match(part, 3220, slide=True)['shape_match'])
        moved = np.roll(full, 40, axis=0)
        self.assertFalse(ink.match(moved, 3220)['shape_match'])
        observed = ink.match(moved, 3220, slide=True)
        self.assertTrue(observed['shape_match'])
        self.assertEqual(observed['vertical_shift_px'], 40)
        self.assertTrue(ink.match(full, 3260)['shape_match'])

    def test_early_touch_mask_is_independent_of_button_and_shadow(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            base = Image.new('RGB', aa.BASE, (250, 250, 250))
            for name in ('part', 'button', 'tap-before'):
                base.save(folder/(name+'.png'))
            bounds = dict(x=20, y=700, w=500, h=400)
            report = dict(button=dict(x=200, y=44, w=154, h=63, ms=100, ns=100*MS),
                          open=dict(ms=500, ns=500*MS),
                          part_frame=dict(bounds, ms=1300), frame=dict(bounds, ms=1800),
                          early_touch=dict(x=495, y=825,
                              receipt=dict(down=dict(ms=1400), up=dict(ms=1500))))
            original = aa.sample(base)
            opening = aa.Opening(folder, report, original, aa.BASE)
            shadow = original.copy()
            shadow[780:800] -= 45
            opening.drawer(dict(index=1, android_ms=520), shadow, base, base)
            self.assertIsNone(opening.first)
            sheet = original.copy()
            sheet[850:1100, 20:520] -= 190
            opening.drawer(dict(index=2, android_ms=560), sheet, base, base)
            self.assertEqual(opening.first[0]['index'], 2)
            opening.early_change(dict(index=3, android_ms=1390), sheet, base, base)
            dot = sheet.copy()
            dot[810:840, 480:510] = 0
            opening.early_change(dict(index=4, android_ms=1510), dot, base, base)
            self.assertNotIn('early_touch', opening.matched)
            dot[880:906, 100:120] = 200
            opening.early_change(dict(index=5, android_ms=1520), dot, base, base)
            self.assertEqual(opening.matched['early_touch'][0]['index'], 5)

    def test_button_press_early_sheet_and_tool_are_separate(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            fixture(folder, (720, 1616), 48, with_button=True)
            audit = aa.playback(folder, folder/'sheet.mp4', align_end=True)
            self.assertEqual(audit['button']['after_speech_ms'], 80)
            self.assertEqual(audit['button']['after_button_event_ms'], 10)
            self.assertEqual(audit['panel_open']['after_open_ms'], 40)
            self.assertEqual(audit['panel_open']['after_speech_ms'], 190)
            self.assertEqual(audit['panel']['after_open_ms'], 126)
            self.assertEqual(audit['first_tap']['after_speech_ms'], 601)
            self.assertTrue((folder/'sheet-button.png').is_file())
            self.assertTrue((folder/'sheet-panel_open-previous.png').is_file())
            self.assertIn('button.png', audit['input_sha256'])

    def test_real_mux_and_packet_times_all_sizes(self):
        for size, crop in [((540, 1212), 36), ((720, 1616), 48), ((1080, 2424), 72)]:
            with self.subTest(size=size), tempfile.TemporaryDirectory() as tmp:
                folder = Path(tmp)
                fixture(folder, size, crop)
                out = folder/'result.mp4'
                aa.playback(folder, out)
                audit = json.loads(out.with_suffix('.json').read_text())
                self.assertEqual(audit['video_size'], [size[0], size[1]-crop])
                self.assertEqual(audit['frame_count'], len(TIMES))
                self.assertEqual(audit['duration_ms'], 1951)
                self.assertEqual(audit['audio_start_ms'], 200)
                self.assertEqual(audit['speech_end_ms'], 600)
                self.assertEqual(audit['last_audible_sample'], 19200)
                self.assertEqual(audit['panel']['partial_candidate']['after_speech_ms'], 200)
                self.assertEqual(audit['panel']['after_speech_ms'], 276)
                click = audit['first_tap']
                self.assertEqual(click['after_speech_ms'], 601)
                self.assertEqual(click['previous_after_speech_ms'], 412)
                self.assertEqual(click['after_tap_start_ms'], 201)
                self.assertEqual(click['confidence'], 'high')
                self.assertEqual(audit['frames'][7]['tap']['kind'], 'old')
                self.assertEqual((ft.WIDTH, ft.HEIGHT, aa.replay.CROP), (540, 1212, 36))
                for name in ('png', 'previous_png'):
                    with Image.open(folder/click[name]) as png:
                        self.assertEqual(png.size, size)
                pts = json.loads(sp.check_output([
                    ft.FFPROBE, '-v', 'error', '-select_streams', 'v:0',
                    '-show_entries', 'packet=pts,duration', '-of', 'json', str(out)]))['packets']
                self.assertEqual([p['pts'] for p in pts], [(ms-1000)*1000 for ms in TIMES])
                self.assertEqual(pts[-1]['duration'], (2951 - TIMES[-1])*1000)
                first = sp.check_output([ft.FFMPEG, '-v', 'error', '-i', str(out), '-frames:v', '1',
                                         '-pix_fmt', 'rgb24', '-f', 'rawvideo', '-'])
                # Neither the white slate nor the bright timestamp survived.
                self.assertLess(np.frombuffer(first, np.uint8)[:size[0]*16*3].max(), 90)
                with self.assertRaisesRegex(ValueError, 'new MP4'):
                    aa.playback(folder, out)

    def test_fixed_size_overlay_and_missing_clock(self):
        image = Image.new('RGB', (1080, 2424))
        image.paste(clock(2000, 36))
        self.assertEqual(aa.clock(np.asarray(image), 2012*MS, OFFSET, 1*MS, None), (2000*MS, 36))
        with self.assertRaisesRegex(ValueError, 'overlay'):
            aa.clock(np.zeros((72,360,3), np.uint8), 2012*MS, OFFSET, 1*MS, 36)

    def test_delayed_packet_keeps_painted_time_without_receipt_substitution(self):
        image = Image.new('RGB', (1080, 2424))
        image.paste(clock(2000, 72))
        self.assertEqual(aa.clock(np.asarray(image), 4500*MS, OFFSET, MS, 72), (2000*MS, 72))
        with self.assertRaisesRegex(ValueError, 'overlay'):
            aa.clock(np.asarray(image), 7100*MS, OFFSET, MS, 72)

    def test_end_alignment_preserves_entire_pcm_and_reports_start_drift(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            fixture(folder, (540, 1212), 36)
            file = folder/'report.json'
            meta = aa.read(file)
            meta['events'][0].update(ms=6100, ns=50*MS)
            file.write_text(json.dumps(meta))
            out = folder/'aligned.mp4'
            with self.assertRaisesRegex(ValueError, 'Inconsistent PCM'):
                aa.playback(folder, out)
            audit = aa.playback(folder, out, align_end=True)
            self.assertEqual(audit['audio_alignment'], 'SPEECH_END')
            self.assertEqual(audit['audio_start_minus_event_ms'], 100)
            self.assertEqual(audit['audible_end_minus_event_samples'], 0)
            self.assertEqual(audit['audio_start_ms'], 200)
            self.assertEqual(audit['pcm_duration_ms'], 500)
            self.assertEqual(audit['frame_count'], len(TIMES))
            self.assertEqual(audit['video_pts_error_us'], 0)

    def test_touch_dot_and_status_alone_are_inconclusive(self):
        old = np.zeros((1212, 540, 3), np.int16)
        new = old.copy()
        new[:121] = 255
        new[700:725, 370:392] = 255
        change = aa.Change(old, new, (380, 710))
        self.assertGreater(change.excluded, 0)
        self.assertEqual(change.compare(new)['kind'], 'unresolved')
        track = aa.Track(change, 'tap')
        self.assertEqual(track.result(None, 520)['reason'], 'no_distinct_pixels')

    def test_change_before_trigger_is_not_a_timed_response(self):
        old = np.zeros((1212, 540, 3), np.int16)
        new = old.copy()
        new[225:250, 50:150] = 255
        track = aa.Track(aa.Change(old, new), 'tap')
        track.observe(dict(index=1), old, None, None, False)
        track.observe(dict(index=2), new, None, None, False)
        track.observe(dict(index=3), new, None, None, True)
        result = track.result(None, 850)
        self.assertEqual(result['reason'], 'distinct_screenshot_only')
        self.assertEqual(result['screenshot_upper_ms'], 850)
        self.assertNotIn('after_speech_ms', result)

    def test_pre_tap_settling_motion_excluded_without_selecting_post_tap_pixels(self):
        old = np.zeros((1212, 540, 3), np.int16)
        old[350:600:4, 100:450] = 220
        settled = np.roll(old, -2, axis=0)
        new = settled.copy()
        new[750:810, 240:310] = 200
        change = aa.Change(old, new)
        track = aa.Track(change, 'tap')
        history = []
        for i in range(3):
            row = dict(index=i+1)
            track.observe(row, settled, None, None, False)
            self.assertEqual(row['tap']['kind'], 'new')
            history.append((row, settled))
        self.assertIsNone(track.old)
        track.anchor_before_tap(history)
        self.assertEqual(track.old['index'], 3)
        self.assertEqual(track.anchor['stable_pixels'], 60*70)
        track.observe(dict(index=4), new, None, None, True)
        self.assertEqual(track.matched[0]['index'], 4)
        self.assertIsNone(change.stable_subset([settled, new, new]))
        self.assertIsNone(change.stable_subset([new, new, new]))

    def test_reject_audio_substitution_and_clock_jump(self):
        data = sound()
        meta = report(data)
        with self.assertRaisesRegex(ValueError, 'hash'):
            aa.voice(meta, data[:-2])
        meta['events'][1]['ns'] += 10*MS
        with self.assertRaisesRegex(ValueError, 'clock'):
            aa.voice(meta, data)
        meta = report(data)
        meta['events'].pop()
        with self.assertRaisesRegex(ValueError, 'energy'):
            aa.voice(meta, data)

    def test_bad_capture_has_no_movie_or_evidence(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            fixture(folder, (540, 1212), 36)
            file = folder/'frametime-capture.json'
            meta = json.loads(file.read_text())
            meta['chunks'][-1][0] -= 1
            file.write_text(json.dumps(meta))
            with self.assertRaisesRegex(ValueError, 'receipts'):
                aa.playback(folder, folder/'result.mp4')
            self.assertFalse(list(folder.glob('result*')))


if __name__ == '__main__':
    unittest.main()
