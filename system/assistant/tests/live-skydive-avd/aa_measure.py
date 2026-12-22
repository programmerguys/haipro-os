"""Join the original screenrecord timestamps, local clock probes, app and SSE traces."""
from pathlib import Path
import argparse
import json
import hashlib
from clock_frames import inspect


def offset(batch):
    sample=min(batch,key=lambda p:p['host_recv']-p['host_send'])
    return (sample['device']-(sample['host_send']+sample['host_recv'])/2,
            (sample['host_recv']-sample['host_send'])/2)


def measure(folder,first=None,response=None):
    r=json.loads((folder/'result.json').read_text())
    if r.get('offline') or not r['completed'] or len(r['widgets'])!=1:
        raise ValueError('Requires a completed, real, single-tool capture')
    origin=r['visits'][0]['receipt']['ns']
    timeline=inspect(folder/'sample.mp4',origin)
    a,ea=offset(r['sync1'])
    b,eb=offset(r['sync2'])
    def ms(t):return round((t-origin)/1e6,3)
    def host(t):return ms(t+(a+b)/2)
    events=r['events']
    calls=r['widgets'][0]['calls']
    for i,call in enumerate(calls):
        data=(folder/'tool-0'/f'raw-{i+1}.mdx').read_bytes()
        if hashlib.sha256(data).hexdigest()!=call['raw_sha']:raise ValueError('Changed model output')
    button=next(e for e in events if e['type']=='tree' and e['tree']['revision'] and
                e.get('slot')==0 and any(item['type']=='button' and not item['disabled']
                  and '收起' not in item['label'] and min(item['w'],item['h'])>10
                  for item in e['tree']['items']))
    touch=next(e for e in events if e['type']=='touch' and 'up' in e and e['ns']>=button['ns'])
    action=next(e for e in events if e['type']=='tree' and e['tree'].get('event',{} )
                and e['tree']['event']['serial']==1)
    if action['tree']['event']['label']!=r['early_button']:
        raise ValueError('The intended control did not receive the test tap')
    end=host(calls[-1]['last_content_ns'])
    up=ms(touch['up']['ns'])
    result=dict(duration=timeline['video']['duration'],frames=timeline['frame_count'],
        click_video_ms=timeline['click_video_ms'],rtt_half_ms=round(max(ea,eb)/1e6,4),
        clock_drift_ms=round(abs(b-a)/1e6,4),pts_error_ms=timeline['max_pts_drift_ns']/1e6,
        calls=len(calls),first_content_delta_ms=host(calls[0]['first_delta_ns']),
        first_control_draw_ms=ms(button['ns']),touch_down_ms=ms(touch['down']['ns']),
        touch_up_ms=up,content_end_ms=end,transport_done_ms=host(calls[-1]['completion_ns']),
        ahead_ms=round(end-up,3),response_receipt_ms=ms(action['ns']))
    if first is not None or response is not None:
        if first is None or response is None or not (0<=first<response<result['frames']):
            raise ValueError('Visually verify the two zero-based frame numbers on the unedited source')
        result.update(first_frame_ms=timeline['frames'][first]['after_click_ms'],
                      response_frame_ms=timeline['frames'][response]['after_click_ms'])
    return result


if __name__=='__main__':
    p=argparse.ArgumentParser()
    p.add_argument('run',type=Path)
    p.add_argument('--first',type=int)
    p.add_argument('--response',type=int)
    args=p.parse_args()
    print(json.dumps(measure(args.run,args.first,args.response),indent=2))

