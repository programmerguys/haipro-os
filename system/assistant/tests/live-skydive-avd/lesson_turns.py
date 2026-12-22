"""One real DeepSeek generation, then purely local slider interactions on the QA AVD."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, closing
import json
import os
from pathlib import Path
import sys
from time import monotonic_ns as ns, sleep

import aa_one as capture
from deepseek_flash import Flash
import fast_lane
import float_runtime as f
from generative_turns import TurnSession
import liveui


PACKAGE = 'org.haipro.liveos.fiveqa'
TITLE = '探索二次函数'
TEXT = 'y = ax²\n\n改变 a 的大小和正负，图像会发生什么变化？\n\n当 a = 0 时呢？'
TRIGGER = dict(label='试一试', x=.22, y=.82, shape='pill', bg='#171717', fg='#FFFFFF')


def slider(event):
    frame = event['frame']
    scale = frame['density']
    for item in event['tree']['items']:
        if item.get('type') != 'slider' or item.get('disabled'):
            continue
        x, y, w, h = (item[k] * scale for k in ('x', 'y', 'w', 'h'))
        if w > 35 * scale and h > 0 and x >= -1 and x+w <= frame['w']+1 and 0 < y+h/2 < frame['h']:
            return frame['x']+x, frame['y']+y+h/2, w, item
    return None


def run(out, prefix, request, guide, port, key):
    f.guard(f.ADB[-1] == 'emulator-5588', 'WRONG_SERIAL')
    f.target()
    f.EVENT = PACKAGE
    f.guard(not f.adc('shell', 'pidof org.haipro.liveos.skyqa || true').strip(), 'SKY_NOT_OFF')
    note = dict(label=TITLE, hidden=False, rows=[dict(title=TEXT)])
    visible = dict(title=TITLE, content=TEXT)
    events = []
    report = dict(events=events, actions=[], snapshots=[], anchors=[], context=visible,
                  original_request=request, tap_policy='open once, drag measured slider')
    capture.out = out

    def save():
        temp = out/'temp.json'
        temp.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding='utf-8')
        temp.replace(out/'log.json')

    def snap(name):
        f.focus()
        report['anchors'].append(f.read('buttons.json')[0])
        report['snapshots'].append(dict(name=name, host_ns=ns(), event_limit=len(events)))
        (out/(name+'.png')).write_bytes(f.adc('exec-out', 'screencap', '-p'))

    def swipe(label, x, y, end, duration, **fields):
        f.focus()
        x, y, end = round(x), round(y), round(end)
        report['actions'].append(dict(label=label, x=x, y=y, end_x=end, end_y=y,
                                      duration_ms=duration, host_ns=ns(), event_start=len(events), **fields))
        print('INPUT', label, x, y, end, duration, flush=True)
        f.adc('shell', f'input touchscreen swipe {x} {y} {end} {y} {duration}')

    try:
        with ExitStack() as stack:
            stack.enter_context(liveui._lock())
            build = stack.enter_context(f.compiler(prefix, turns=True))
            stack.enter_context(capture.touches())
            f.adc('shell', '-T', f"run-as {PACKAGE} sh -c 'mkdir -p files && cat > files/note.json'",
                  data=json.dumps(note, ensure_ascii=False).encode())
            fast_lane.FastLane.arm()
            f.launch()
            stack.callback(f.stop)
            f.guard(f.from_ledger() == note, 'WRONG_LESSON')
            lane = stack.enter_context(closing(fast_lane.FastLane(lambda: f.from_ledger() == note, events)))
            provider = Flash(tunnel_port=port)
            session = stack.enter_context(closing(TurnSession(lane, build, provider, key, request,
                visible, TRIGGER, out, report, guide=guide)))
            rect = session.start()
            report['sync1'] = lane.samples(16)
            snap('start')
            pool = stack.enter_context(ThreadPoolExecutor(1))
            with capture.film('sample'):
                try:
                    pending = pool.submit(session.advance, 24)
                    sleep(1.15)
                    x = rect['x']+rect['w']/2
                    swipe(TRIGGER['label'], x, rect['y']+rect['h']/2, x, 86)
                    turn = pending.result(timeout=70)
                    f.guard(1 <= len(turn['calls']) <= 2, 'UNEXPECTED_MODEL_CALLS')
                    print('TURN', turn['label'], 'renders', len(turn['renders']), flush=True)

                    def latest():
                        return next(e for e in reversed(events) if e['type']=='tree'
                                    and e['slot']==0 and e['revision']==session.revision)

                    sleep(.60)
                    snap('turn1')
                    save()
                    sleep(.65)
                    # Fractions of the measured track, never fixed screen pixels.
                    # The intermediate stop at the centre tests zero on symmetric ranges.
                    start = .68
                    for n, (end, duration) in enumerate(((.94, 720), (.50, 1050),
                                                          (.08, 980), (.78, 1450)), 1):
                        target = slider(latest())
                        f.guard(target is not None, 'NO_VISIBLE_SLIDER')
                        left, y, width, item = target
                        if n == 1:
                            value = item.get('value')
                            if not isinstance(value, dict):
                                value = item.get('accessibilityValue') or item
                            lo, hi, now = (value.get(k) for k in ('min','max','now'))
                            if all(isinstance(v,(int,float)) for v in (lo, hi, now)) and lo <= now <= hi and hi > lo:
                                start = min(.97,max(.03,(now-lo)/(hi-lo)))
                        swipe('drag'+str(n), left+width*start, y, left+width*end, duration,
                              slider=item, start_fraction=start, end_fraction=end)
                        action = report['actions'][-1]
                        receipt = lane.wait(lambda e:e['type']=='touch' and e.get('up') and e['slot']==0
                                            and e['revision']==session.revision, action['event_start'], timeout=2)
                        action['touch_ns'] = receipt['up']['ns']
                        sleep(.42)
                        snap('drag'+str(n))
                        print('STATE', n, 'x', receipt['up']['x'], 'y', receipt['up']['y'],
                              [i.get('label') for i in latest()['tree']['items'] if i['type']=='text'], flush=True)
                        save()
                        start = end
                    sleep(1.15)
                    f.guard(len(report['turns'])==1, 'NEW_REQUEST_DURING_GESTURE')
                    report['completed'] = True
                except Exception as err:
                    report['failure'] = str(err)[:180]
                    print('ERROR', type(err).__name__, report['failure'], flush=True)
                    snap('problem')
                    sleep(.85)
                finally:
                    save()
            if not lane.done.is_set():
                report['sync2'] = lane.samples(16)
            f.guard(report.get('completed'), report.get('failure','INCOMPLETE'))
    finally:
        save()


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('out', type=Path)
    parser.add_argument('--prefix', type=Path, required=True)
    parser.add_argument('--request', required=True)
    parser.add_argument('--guide', type=Path, required=True)
    parser.add_argument('--flash-port', type=int, default=13445)
    args = parser.parse_args()
    if not 1 <= args.flash_port <= 65535:
        parser.error('invalid loopback port')
    os.umask(0o077)
    f.guard(not sys.stdin.isatty(), 'PIPE_PROVIDER_CREDENTIAL')
    credential = sys.stdin.readline(4096).strip()
    f.guard(bool(credential), 'NO_PROVIDER_CREDENTIAL')
    args.out.mkdir(mode=0o700)
    run(args.out, args.prefix, args.request, args.guide.read_text(encoding='utf-8'),
        args.flash_port, credential)
