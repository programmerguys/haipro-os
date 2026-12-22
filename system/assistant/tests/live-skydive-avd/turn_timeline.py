"""Offline AA timing. Run python3 -B turn_timeline.py run against the unedited log.

Native intervals use Android elapsedRealtimeNanos. Model-only intervals use
host monotonic_ns. Only tap-to-host metrics require a clock estimate. A tree
paired with a draw is a native layout receipt, not a verified video frame.
"""
import argparse
import hashlib
import json
import math
from pathlib import Path


def check(condition, reason):
    if not condition:
        raise ValueError(reason)


def ms(ns):
    return round(ns / 1_000_000, 3)


def clock(log):
    # FastLane.samples records the host receive time of the matching clock echo.
    echoes = {(e['ns'], e['host_ns']) for e in log['events'] if e['type'] == 'clock'}

    def best(batch):
        check(batch, 'empty calibration batch')
        for p in batch:
            rtt = p['host_recv'] - p['host_send']
            check(rtt >= 0 and p.get('rtt_ns', rtt) == rtt and
                  (p['device'], p['host_recv']) in echoes, 'invalid clock echo')
        p = min(batch, key=lambda s: s['host_recv'] - s['host_send'])
        half = (p['host_recv'] - p['host_send']) / 2
        return p['device'] - p['host_send'] - half, half

    a, ea = best(log['sync1'])
    b, eb = best(log['sync2'])
    offset = (a + b) / 2
    # Assumes no excursions between probes. Round estimated uncertainty up.
    error = math.ceil((max(ea, eb) + abs(b-a) / 2) / 1000) * 1000
    return dict(device_minus_host_ns=offset, max_half_rtt_ms=ms(max(ea, eb)),
                offset_change_ms=ms(abs(b-a)), estimated_error_ms=ms(error),
                sync1_best_rtt_ms=ms(2*ea), sync2_best_rtt_ms=ms(2*eb))


def native_trees(events):
    """Pair visible trees with their own draw, not a nearby later frame."""
    draws = {}
    trees = []
    for i, e in enumerate(events):
        if e['type'] not in ('tree', 'draw') or e['slot'] != 0:
            continue
        key = (e['revision'], e['batch'], e['ns'], e['sha256'])
        if e['type'] == 'draw':
            check(key not in draws, f'duplicate draw {i}')
            draws[key] = e
            continue
        draw = draws.pop(key, None)
        tree = e['tree']
        check(draw and draw['frame'] == e['frame'] and
              e['frame']['sha256'] == e['sha256'], f'unpaired draw {i}')
        check(all(tree[k] == e[k] for k in ('slot', 'revision', 'batch')) and
              tree.get('turn') == tree['slots'][0].get('turn') and
              all(tree['slots'][0][k] == tree[k] for k in ('samples', 'complete', 'failed')),
              f'inconsistent native tree {i}')
        if trees:
            prev = trees[-1][1]
            check(prev['ns'] < e['ns'] and prev['batch'] < e['batch'] and
                  prev['revision'] <= e['revision'], f'out of order tree {i}')
        trees.append((i, e))
    check(not draws, 'unmatched draw')
    return trees


def visible(item, frame):
    return (min(item['w'], item['h']) > 0 and
            all(0 < (item[pos] + item[size]/2) * frame['density'] < frame[size]
                for pos, size in (('x', 'w'), ('y', 'h'))))


def controls(e):
    return [it for it in e['tree']['items'] if it['type'] == 'button'
            and it['label'] not in ('收起浮层', '关闭浮层') and it['label'].strip()
            and not it['disabled'] and min(it['w'], it['h']) > 10
            and visible(it, e['frame'])]


def hit(item, frame, point):
    return all(0 <= (point[pos] - frame[pos]) / frame['density'] - item[pos] <= item[size]
               for pos, size in (('x', 'w'), ('y', 'h')))


def trigger(turn, events, trees, previous):
    """Resolve the tap independently of any later model or render timestamp."""
    tap = turn['tap_ns']
    if previous is None:
        found = [(i, e) for i, e in enumerate(events) if e['type'] == 'selection'
                 and e['ns'] == tap and e['index'] == 0]
        check(len(found) == 1, 'no unique native selection')
        return found[0], None, None

    found = [(i, e) for i, e in enumerate(events) if e['type'] == 'touch'
             and e.get('up', {}).get('ns') == tap and e['slot'] == 0]
    check(len(found) == 1, 'no unique native touch UP')
    i, touch = found[0]
    before = [e for _, e in trees if e['ns'] <= touch['down']['ns']]
    check(before and before[-1]['revision'] == touch['revision'] == previous['final_revision']
          and touch['down']['ns'] < tap <= touch['ns'], 'touch outside previous screen')
    screen = before[-1]
    targets = [it for it in controls(screen) if it['label'] == turn['label']
               and hit(it, screen['frame'], touch['down']) and hit(it, screen['frame'], touch['up'])]
    check(len(targets) == 1, 'tap missed enabled business control')
    action = turn['action_id']
    serial = turn['serial']
    check(serial == turn['id'] - 1 and action == f"{previous['id']}:{serial}",
          'missing action ID or discontinuous serial')
    matches = [(j, e) for j, e in trees if (e['tree']['event'] or {}).get('serial') == serial]
    check(matches, 'missing action receipt')
    j, receipt = matches[0]  # The serial persists across draws, including the new screen.
    evt = receipt['tree']['event']
    check(i < j and tap < receipt['ns'] and receipt['revision'] == touch['revision'] == evt['revision']
          and screen['tree']['turn'] == receipt['tree']['turn'] == evt['turn'] == previous['id']
          and evt['slot'] == 0 and evt['label'] == turn['label'] and evt['action_id'] == action,
          'action receipt and tapped control disagree')
    check(all(e['tree']['event'] == evt for _, e in matches), 'conflicting action serial')
    return (i, touch), (j, receipt), screen


def signature(e):
    if not e:
        return set()
    # The host's title and activity indicator are not observed RN text nodes.
    # Ignore close controls, status copy, scrolling geometry and disabled changes.
    ignore = {'', '收起浮层', '关闭浮层', '正在生成', '正在补充操作', '加载中', '未能加载此工具', '剩余内容未能加载'}
    return {(it['type'], it['label'].strip()) for it in e['tree']['items']
            if it['label'].strip() and it['label'].strip().rstrip('.…') not in ignore}


def render_matches(render, e):
    check(render['revision'] == e['revision'], 'revision mismatch')
    if 'sha' in render:
        check(render['sha'] == e['sha256'], 'render hash mismatch')
    if 'frame' in render:
        check(render['frame'] == e['frame'], 'wrong frame for render')
    if 'ack_ns' in render:
        check(render.get('start_ns', 0) <= e['host_ns'] <= render['ack_ns'],
              'tree receipt outside render window')


def measure_turn(turn, previous, end, events, trees, sync):
    tap = turn['tap_ns']
    lo, hi = turn['first_revision'], turn['final_revision']
    check(lo == (previous['final_revision'] + 1 if previous else 1) and lo <= hi,
          'reused, missing or out-of-order revisions')
    (index, origin), action, old = trigger(turn, events, trees, previous)
    request, delta, done = (turn[k] for k in ('request_ns', 'first_delta_ns', 'completion_ns'))
    trigger_ns = action[1]['host_ns'] if action else origin['host_ns']
    check(origin['host_ns'] <= trigger_ns <= request <= delta <= done,
          'invalid request or model callback order')
    offset = sync['device_minus_host_ns']
    tolerance = sync['estimated_error_ms'] * 1e6
    check(request + offset >= tap - tolerance, 'request precedes tap outside clock uncertainty')

    renders = turn['renders']
    check([r['revision'] for r in renders] == list(range(lo, hi+1)), 'incomplete render history')
    window = [(i, e) for i, e in trees if lo <= e['revision'] <= hi and tap <= e['ns'] < end]
    check(window, 'no native draw for turn')
    stale = signature(old)
    if action:
        stale |= signature(action[1])
    expected = action[1]['tree']['event'] if action else None
    first = ready = final = None
    seen = set()
    for i, e in window:
        tree, rev = e['tree'], e['revision']
        if final is not None:
            break
        check(i > (action[0] if action else index) and tree['event'] == expected and
              tree['turn'] == turn['id'],
              'wrong action while awaiting render')
        check(not tree['failed'] and tree['samples'] > 0 and tree['complete'] == (rev == hi),
              'failed, empty or incorrect terminal revision')
        if rev not in seen:
            render_matches(renders[rev-lo], e)
            seen.add(rev)
        check(e['host_ns'] >= delta and e['ns'] >= delta + offset - tolerance,
              'render precedes first model content')
        fresh = signature(e) - stale
        visible_new = any((it['type'], it['label'].strip()) in fresh and visible(it, e['frame'])
                          for it in tree['items'])
        if not visible_new:
            continue
        first = first or (i, e)
        if not ready and controls(e):
            ready = (i, e)
        if tree['complete']:
            final = (i, e)

    check(final and len(seen) == len(renders), 'no complete new content or missing revision')
    check(done <= final[1]['host_ns'] and done + offset - tolerance <= final[1]['ns'],
          'terminal receipt precedes model completion')
    result = dict(id=turn['id'], label=turn['label'], action_id=turn.get('action_id'),
                  serial=turn.get('serial'), tap_ns=tap, tap_type='touch.up' if action else 'selection',
                  tap_event_index=index, request_ms=ms(request + offset - tap),
                  first_delta_ms=ms(delta + offset - tap), completion_ms=ms(done + offset - tap),
                  request_to_first_delta_ms=ms(delta - request),
                  request_to_completion_ms=ms(done - request), receipts={})
    for name, pair in (('action', action), ('first_content', first), ('first_control', ready),
                       ('complete', final)):
        result[name + '_ms'] = ms(pair[1]['ns'] - tap) if pair else None
        if pair:
            i, e = pair
            result['receipts'][name] = dict(event_index=i, ns=e['ns'], revision=e['revision'],
                                            batch=e['batch'], sha256=e['sha256'],
                                            enabled_controls=[it['label'] for it in controls(e)])
    return result


def measure(log):
    events, turns = log['events'], log['turns']
    check(turns and not log.get('offline'), 'missing turns or offline capture')
    sync = clock(log)
    trees = native_trees(events)
    check(log['sync1'][-1]['device'] <= turns[0]['tap_ns'] < log['sync2'][0]['device'],
          'clock probes do not bracket run')
    rows = []
    for i, turn in enumerate(turns):
        end = turns[i+1]['tap_ns'] if i+1 < len(turns) else log['sync2'][0]['device']
        try:
            check(turn['id'] == i+1 and turn['tap_ns'] < end, 'invalid turn ID or tap order')
            rows.append(measure_turn(turn, turns[i-1] if i else None, end, events, trees, sync))
        except (KeyError, ValueError, TypeError, IndexError) as exc:
            raise ValueError(f'turn {i+1}: {exc}') from exc
    return dict(clock=sync, turns=rows,
                all_turns_have_visible_control=all(row['first_control_ms'] is not None for row in rows))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('run', type=Path)
    folder = parser.parse_args().run
    try:
        data = (folder / 'log.json').read_bytes()
        report = measure(json.loads(data))
        report['log_sha256'] = hashlib.sha256(data).hexdigest()
        (folder / 'timing.json').write_text(json.dumps(report, indent=2, ensure_ascii=False) + '\n',
                                           encoding='utf-8')
    except (OSError, ValueError, KeyError, IndexError, TypeError) as exc:
        parser.error(str(exc))
    print('单位 ms，从原生 selection 或 touch.up 起算。星号表示跨时钟估计，误差估计 ±%s ms。'
          % report['clock']['estimated_error_ms'])
    print('轮次\t点击\t模型首内容*\t模型完成*\t新内容布局\t启用按钮\t完整布局')
    for row in report['turns']:
        print(*(row[k] if row[k] is not None else '—' for k in
                ('id', 'label', 'first_delta_ms', 'completion_ms', 'first_content_ms',
                 'first_control_ms', 'complete_ms')), sep='\t')
    if not report['all_turns_have_visible_control']:
        parser.error('已写入明细，存在未观测到可见且启用业务按钮的轮次')


if __name__ == '__main__':
    main()
