"""Align the original synthetic S16LE stream to the proven final speech buffer.

Uses Winscope v2 native frame clocks. Remuxes every frame unchanged.
Run from the prepared skydive-loop scratch directory.
"""
from pathlib import Path
import sys
import argparse
import json
import os
import hashlib
import struct
import subprocess as sp


def packets(path):
    result=sp.check_output(['ffprobe','-v','error','-select_streams','v:0','-show_packets',
        '-show_data_hash','sha256','-show_entries','packet=pts,dts,data_hash:stream=time_base','-of','json',path])
    return json.loads(result)


def main():
    os.umask(0o077)
    p=argparse.ArgumentParser()
    p.add_argument('folder',type=Path)
    a=p.parse_args().folder.resolve()
    sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
    import clock_frames
    r=json.loads((a/'report.json').read_text())
    ev={e['type']:e for e in r['events']}
    assert r['complete'] and r['sky_stopped'] and 'RTC_AUDIO_END' in ev
    f=clock_frames.inspect(a/'screen.mp4')
    speech=(a/'speech.pcm').read_bytes()
    assert hashlib.sha256(speech).hexdigest()==r['pcm_sha256']
    total=len(speech)//2
    last=next(i+1 for i in reversed(range(total)) if abs(struct.unpack_from('<h',speech,2*i)[0])>=104)
    def frame(t):
        return (ev[t]['ns']-f['first_ns'])*48000/1e9
    lead=round(frame('SPEECH_END'))-last
    assert 0<=lead and f['last_ns'] >= f['first_ns']+(lead+total)*1e9/48000
    out=a/'sample.mp4'
    sp.run(['ffmpeg','-v','error','-n','-i',a/'screen.mp4','-f','s16le','-ar','48000','-ac','1','-i',a/'speech.pcm',
            '-map','0:v:0','-map','1:a:0','-c:v','copy','-c:a','aac','-b:a','128k','-af',f'adelay={lead}S:all=1,apad',
            '-shortest','-movflags','+faststart','-video_track_timescale','90000',out],check=True)
    source=packets(a/'screen.mp4')
    encoded=packets(out)
    assert source['streams'][0]['time_base']==encoded['streams'][0]['time_base']
    before=[(p['pts'],p['dts'],p['data_hash']) for p in source['packets']]
    after=[(p['pts'],p['dts'],p['data_hash']) for p in encoded['packets']]
    assert len(before)==len(f['frames']) and before==after
    audit=dict(frames=len(before),mp4_sha256=hashlib.sha256(out.read_bytes()).hexdigest(),
               video_untouched=True,max_pts_drift_ns=f['max_pts_drift_ns'],audio_lead_samples=lead,
               aligning='last audible S16LE sample to SPEECH_END',
               start_minus_event_ms=(lead-frame('SPEECH_START'))/48,
               marks=[dict(type=e['type'],video_ms=(e['ns']-f['first_ns'])/1e6,
                       after_speech_ms=(e['ns']-ev['SPEECH_END']['ns'])/1e6)
                      for e in r['events'] if e['type'].startswith('INK_') or e['type'] in ['SPEECH_END','SPEECH_START']])
    (a/'audit.json').write_text(json.dumps(audit,indent=2))
    print(json.dumps(audit))


if __name__=='__main__':main()
