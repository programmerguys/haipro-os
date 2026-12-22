r"""Inspect Android screenrecord native MP4 timestamps, offline and read-only.

    python3 clock_frames.py sample.mp4 --out frames.json --click-ns 660861010523830
    python3 clock_frames.py sample.mp4 --out frames.json --result result.json --visit 0
    python3 clock_frames.py sample.mp4 --out frames.json --frame 37 --frame 42

Uses Android's dual Winscope timestamp metadata plus ffprobe's per-sample
presentation times to verify the frame order. No assumed frame rate.
'index' is 0-based, equivalent to ffmpeg select=eq(n\,index).
All 'ns' clock values are the Android elapsedRealtimeNanos clock. A host
monotonic time or a Java uptime timestamp cannot be substituted for this clock.
"""
from __future__ import annotations
import argparse
from bisect import bisect_left
from fractions import Fraction
import hashlib
import json
from pathlib import Path
import struct
import subprocess
import sys


def require(ok, message):
    if not ok: raise ValueError(message)


def boxes(data,start,end):
    off=start
    while off<end:
        require(off+8<=end,'truncated MP4 box')
        size,typ=struct.unpack_from('>I4s',data,off)
        h=8
        if size==1:
            require(off+16<=end,'truncated extended size')
            size=struct.unpack_from('>Q',data,off+8)[0]
            h=16
        elif size==0:
            size=end-off
        require(h<=size<=end-off,'invalid box size')
        yield typ,off+h,off+size
        off+=size


def unique(seq, description):
    contents=list(seq)
    require(len(contents)==1, f'expected 1 {description}, got {len(contents)}')
    return contents[0]


def child(data,parent,name):
    return unique((box for box in boxes(data,*parent[1:]) if box[0]==name),name.decode('ascii'))


def chunks(data):
    top=list(boxes(data,0,len(data)))
    moov=unique((b for b in top if b[0]==b'moov'),'movie')
    mdats=[b for b in top if b[0]==b'mdat']
    for track in boxes(data,*moov[1:]):
        if track[0]!=b'trak':continue
        mdia=child(data,track,b'mdia')
        _,h,_=child(data,mdia,b'hdlr')
        if data[h+8:h+12]!=b'meta':continue
        stbl=child(data,child(data,mdia,b'minf'),b'stbl')
        _,d,_=child(data,stbl,b'stsd')
        if data[d+12:d+16]!=b'mett':continue
        _,i,end=child(data,stbl,b'stsz')
        size,n=struct.unpack_from('>II',data,i+4)
        if n!=1:continue
        if size==0:
            require(i+16<=end,'no metadata sample size')
            size=struct.unpack_from('>I',data,i+12)[0]
        kind,i,end=unique((b for b in boxes(data,*stbl[1:]) if b[0] in (b'co64',b'stco')),'chunk index')
        require(struct.unpack_from('>I',data,i+4)[0]==1, 'unexpected chunk count')
        offset=struct.unpack_from('>Q' if kind==b'co64' else '>I',data,i+8)[0]
        require(any(first<=offset and offset+size<=last for _,first,last in mdats),'sample is not in an mdat')
        yield data[offset:offset+size]


def native(data):
    tracks=list(chunks(data))
    old=unique((m for m in tracks if m.startswith(b'#VV1NSC0PET1ME!#')),'v1 clock')
    current=unique((m for m in tracks if m.startswith(b'#VV1NSC0PET1ME2#')),'v2 clock')
    v,offset,n=struct.unpack_from('<IqI',current,16)
    require(v==2 and 0<n and 32+n*8==len(current), 'bad v2 metadata')
    require(struct.unpack_from('<I',old,16)[0]==n and len(old)==20+8*n,'bad v1 metadata')
    v1=struct.unpack_from(f'<{n}Q',old,20)
    v2=struct.unpack_from(f'<{n}Q',current,32)
    delta={ns-us*1000 for ns,us in zip(v2,v1)}
    require(len(delta)==1 and abs(next(iter(delta)))<1000,'clock tracks disagree')
    require(all(b>a for a,b in zip(v2,v2[1:])),'elapsedRealtime did not strictly increase')
    return v2,offset,next(iter(delta))


def inspect(path,click_ns=None):
    data=Path(path).read_bytes()
    stamps,wall_offset,sub_us=native(data)
    media=json.loads(subprocess.check_output(['ffprobe','-v','error','-select_streams','v:0','-show_packets',
                    '-show_entries','packet=pts,dts:stream=time_base,nb_frames,width,height,codec_name,duration',
                    '-of','json',str(path)],timeout=60))
    track,=media['streams']
    timebase=Fraction(track['time_base'])
    pts=[int(p['pts']) for p in media['packets']]
    require(len(pts)==len(stamps)==int(track['nb_frames']),'video and timestamp counts disagree')
    require(all(a<b for a,b in zip(pts,pts[1:])),'non-monotonic PTS')
    if click_ns is not None:
        require(stamps[0]<=click_ns<=stamps[-1], 'click not on recorded device clock')
    frames=[]
    for index,(ns,p) in enumerate(zip(stamps,pts)):
        err=ns-stamps[0]-round((p-pts[0])*timebase*1_000_000_000)
        require(abs(err)<1_000_000,f'frame {index} PTS disagrees with native clock by {err} ns')
        entry=dict(index=index,ns=ns,pts=p,video_ms=round(p*timebase*1e3,6),
                   wall_ns=ns+wall_offset,pts_drift_ns=err)
        if click_ns is not None:entry['after_click_ms']=round((ns-click_ns)/1e6,6)
        frames.append(entry)
    return dict(sha256=hashlib.sha256(data).hexdigest(),video=track,clock='Android elapsedRealtimeNanos',
                frame_count=len(stamps),wall_offset_ns=wall_offset,v2_minus_v1_ns=sub_us,first_ns=stamps[0],last_ns=stamps[-1],
                max_pts_drift_ns=max(abs(f['pts_drift_ns']) for f in frames),click_ns=click_ns,
                click_video_ms=round((click_ns-stamps[0])/1e6+frames[0]['video_ms'],6) if click_ns is not None else None,
                frames=frames)


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('mp4',type=Path)
    g=p.add_mutually_exclusive_group()
    g.add_argument('--click-ns',type=int)
    g.add_argument('--result',type=Path,help='result.json with visits[visit].receipt.ns')
    p.add_argument('--visit',type=int,default=0)
    p.add_argument('--out',type=Path)
    p.add_argument('--frame',type=int,action='append',default=[])
    args=p.parse_args()
    try:
        event=None
        click=args.click_ns
        if args.result:
            event=json.loads(args.result.read_text())['visits'][args.visit]['receipt']
            click=event['ns']
        a=inspect(args.mp4,click)
        if event and 'ms' in event:
            skew=click+a['wall_offset_ns']-event['ms']*1_000_000
            require(abs(skew)<4_000_000, 'clock absent or mismatch with event ms')
            a['event_ms_clock_skew_ns']=skew
        if args.out:
            with args.out.open('x') as f: json.dump(a,f,indent=2)
        if args.out or args.frame:
            frames=a.pop('frames')
            for i in args.frame:require(0<=i<len(frames),'frame index is zero based')
            a['frames']=[frames[i] for i in args.frame]
        print(json.dumps(a,ensure_ascii=False))
    except (OSError,ValueError,subprocess.SubprocessError,struct.error,IndexError,KeyError) as e:
        p.error(str(e))


if __name__=='__main__': main()
