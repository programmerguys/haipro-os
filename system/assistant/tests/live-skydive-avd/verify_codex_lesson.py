"""Offline verification: python3 -B verify_codex_lesson.py run [--plot-dp x y w h] [--tag short].
Never writes to the run. Outputs verify-*.png and verify-*.json beside the run directory."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
from fractions import Fraction
import numpy as np
from PIL import Image, ImageDraw, ImageFont

parser=argparse.ArgumentParser(description=__doc__)
parser.add_argument('run',type=Path)
parser.add_argument('--tag')
parser.add_argument('--plot-dp',type=float,nargs=4,metavar=('X','Y','W','H'))
parser.add_argument('--final',type=Path)
args=parser.parse_args()
root=args.run.resolve()
target=root.parent/('verify-'+re.sub(r'[^A-Za-z0-9_-]','_',args.tag or root.name))
load=lambda n:json.loads((root/n).read_bytes())
digest=lambda p:hashlib.sha256(p.read_bytes()).hexdigest()
log=load('log.json')
meta=load('frames.json')
events,frames=log['events'],meta['frames']
movie=root/'sample.mp4'
S=next(e['ns'] for e in events if e['type']=='selection' and e.get('index',0)>=0)
ts=np.asarray([r['ns'] for r in frames],dtype=np.int64)
def check(ok,reason):
    if not ok:raise SystemExit(reason)
check(digest(movie)==meta['sha256'] and np.all(np.diff(ts)>0) and
      [r['index'] for r in frames]==list(range(len(frames))),'frame clock/hash mismatch')
info=json.loads(subprocess.check_output(['ffprobe','-v','error','-select_streams','v:0',
         '-show_entries','packet=pts,duration:stream=time_base,duration,width,height','-of','json',str(movie)]))
stream=info['streams'][0]
pts=sorted(int(p['pts']) for p in info['packets'])
check(pts==[r['pts'] for r in frames],'wrong frame presentation order')
drift=np.max(np.abs((np.array(pts)-pts[0])*float(Fraction(stream['time_base']))-(ts-ts[0])/1e9))
check(drift<.002,'invalid pts clock alignment')
stop=ts[0]+round(float(stream['duration'])*1e9)
hold=np.diff(np.r_[ts,stop])/1e6
check(np.all(hold>0),'invalid VFR duration')
ms=lambda t:round(float(t-S)/1e6,3)
key=lambda e:tuple(e[k] for k in ('batch','slot','revision','ns','sha256'))
draws={key(e):e for e in events if e['type']=='draw' and e.get('slot')==0}
trees=[e for e in events if e['type']=='tree' and e.get('slot')==0 and e['revision']>0]
check(trees and all(key(e) in draws and draws[key(e)]['frame']==e['frame'] and e['tree']['revision']==e['revision'] for e in trees),'unpaired native tree/draw')
check(all(a['revision']<=b['revision'] and a['ns']<b['ns'] for a,b in zip(trees,trees[1:])),'tree timing order')
starts={}
for e in trees:starts.setdefault(e['revision'],e)
print('VFR',len(frames),'frames, duration',stream['duration'],'s; selection video ms',round((S-ts[0])/1e6,1))
print('draw+tree: ms from selection',[(i,ms(e['ns'])) for i,e in starts.items()])
fr=trees[0]['frame']
x,y,w,h=[fr[k] for k in ('x','y','w','h')]
d=fr['density']
check(all(tuple(e['frame'][k] for k in ('x','y','w','h'))==(x,y,w,h) for e in trees),'panel moved; inspect manually')
def inside(t,b):
    return all(b[k] <= (t[k]-fr[k])/d <= b[k]+b[m] for k,m in [('x','w'),('y','h')])
def sliders(t):
    return [b for b in t['tree']['items'] if b['type']=='slider' and not b.get('disabled')]
native=next((e for e in trees if sliders(e)),None)
check(native,'no slider in Android layout')
for ev in events:
    if ev['type']!='touch' or not ev.get('up') or ev.get('slot')!=0: continue
    dw,up=ev['down'],ev['up']
    if up['ns']<=dw['ns'] or abs(up['x']-dw['x'])<15*d:continue
    before=next((e for e in reversed(trees) if e['ns']<=dw['ns']),None)
    if before is None:continue
    slider=next((s for s in sliders(before) if inside(dw,s)),None)
    if slider: break
else: raise SystemExit('no recorded slider drag')
D,U=dw['ns'],up['ns']
print('slider available',ms(native['ns']),'ms; drag on revision',before['revision'],'from',ms(D),'to',ms(U),'ms, dx',up['x']-dw['x'])

# Native values only corroborate frame measurements. They are never used as
# evidence that a changed curve was visible on the display.
def native_values(e):
    return {b['type']:b['value'].get('text') for b in e['tree']['items']
            if b['type'] in ['plot','slider'] and isinstance(b.get('value'),dict)}
initial_values=native_values(before)
native_changes=[]
last=initial_values
for e in trees:
    if not D<e['ns']<=U or e['revision']!=before['revision']: continue
    pair=native_values(e)
    if pair and pair!=last and set(last)<=set(pair):
        native_changes.append({'frame_ms':ms(e['ns']),'after_down_ms':round((e['ns']-D)/1e6,3),'values':pair})
        last=pair
if initial_values:
    print('native corroboration start',initial_values,'changes',len(native_changes),'first',native_changes[:1])
bounds=lambda it:tuple(it[k] for k in ('x','y','w','h'))
plot=next((it for it in before['tree']['items'] if it['type'].lower() in ('plot','graph','chart')),None)
kind='manual' if args.plot_dp else 'native' if plot else 'inferred'
if args.plot_dp or plot:
    px,py,pw,ph=args.plot_dp or bounds(plot)
else:
    above=(64, slider['y']-8)
    below=(slider['y']+slider['h']+8,h/d-6)
    top,bottom=max([above,below],key=lambda p:p[1]-p[0])
    px,py,pw,ph=8,top,w/d-16,bottom-top
print('plot dp',kind,np.round([px,py,pw,ph],1).tolist())
W,H=480,552
sx,sy=W*d/w,H*d/h
def rect(rx,ry,rw,rh,pad=0):
    i,j=max(0,int((rx-pad)*sx)),max(0,int((ry-pad)*sy))
    return np.s_[j:min(H,int((ry+rh+pad)*sy)),i:min(W,int((rx+rw+pad)*sx))]
area=rect(px,py,pw,ph)
allowed=np.zeros((H,W),bool)
allowed[area]=True
allowed[:round(64*sy),:]=False
for it in before['tree']['items']:
    if it['type'] in ('slider','progress','button'):
        allowed[rect(*bounds(it),pad=5)[0],:]=False
    elif it['type']=='text':
        allowed[rect(*bounds(it),pad=3)]=False
allowed[rect(0,min(dw['y'],up['y'])/d-y/d,w/d,abs(dw['y']-up['y'])/d,pad=23)[0],:]=False
allowed=allowed[area]
hh,ww=allowed.shape
check(np.count_nonzero(allowed)>1000,'plot area too small; inspect --plot-dp')
# Identify thin, high contrast features which differ from BOTH vertical neighbours.
# This suppresses broad cards, backgrounds and vertical grid lines.
def salient(img):
    z=img[area].astype(np.int16)
    gap=max(5,round(6*sy))
    a=(z-np.roll(z,gap,axis=0))
    b=(z-np.roll(z,-gap,axis=0))
    score=np.maximum(np.minimum(a,b),np.minimum(-a,-b)).max(axis=2)
    score[~allowed]=0
    score[:gap]=0
    score[-gap:]=0
    return score
xx=np.arange(ww)
t=(xx-ww/2)/(ww/2)
def fit(score):
    # Sample across separated horizontal bands. A straight horizontal axis
    # is not a parabola. Reject weakly covered or off-centre hypotheses.
    peaks=score.argmax(axis=0)
    ok=score[peaks,xx]>=44
    pools=[xx[ok & (t>=a)&(t<=b)] for a,b in [(-.99,-.18),(-.18,.18),(.18,.99)]]
    if min(map(len,pools))<6:return None
    rng=np.random.default_rng(5)
    a,b,c=[rng.choice(p,220) for p in pools]
    xa,xb,xc=t[a],t[b],t[c]
    ya,yb,yc=peaks[a],peaks[b],peaks[c]
    ab=(yb-ya)/(xb-xa)
    m=((yc-yb)/(xc-xb)-ab)/(xc-xa)
    n=ab-m*(xa+xb)
    q=ya-m*xa*xa-n*xa
    valid=(np.abs(m)>.08*hh)&(np.abs(n)<.62*np.abs(m))&(q>0)&(q<hh)
    if not valid.any():return None
    pred=(m[valid,None]*t+n[valid,None])*t+q[valid,None]
    good=(np.abs(pred-peaks)<4)&ok
    num=good.sum(axis=1)
    best=good[num.argmax()]
    if min(sum(best&(t<-.11)),sum(best&(t>.11)))<.066*ww:return None
    coeff=np.polyfit(t[best],peaks[best],2)
    curve=np.polyval(coeff,t)
    use=(np.abs(curve-peaks)<3.8)&ok
    if use.sum()<.23*ww:return None
    return (curve,peaks,use,coeff)
def packets():
    cmd=['ffmpeg','-nostdin','-v','error','-i',str(movie),'-map','0:v:0',
         '-vf',f'crop={w}:{h}:{x}:{y}:exact=1,scale={W}:{H}:flags=area',
         '-fps_mode','passthrough','-enc_time_base','demux','-pix_fmt','rgb24','-f','rawvideo','-']
    with subprocess.Popen(cmd,stdout=subprocess.PIPE) as proc:
        for i in range(len(ts)):
            raw=proc.stdout.read(W*H*3)
            check(len(raw)==W*H*3,'short decode')
            yield i,np.frombuffer(raw,np.uint8).reshape(H,W,3)
        check(not proc.stdout.read(1) and proc.wait()==0,'extra frames')
final=args.final or root/'final.png'
if not final.exists() and (root/'drag4.png').exists() and len(starts)==1:
    final=root/'drag4.png'
check(final.exists(),'no final.png. Supply --final with the actual last screenshot.')
ref=Image.open(final).convert('RGB')
check(ref.size==(stream['width'],stream['height']),'reference size differs from movie')
ref=np.asarray(ref.crop((x,y,x+w,y+h)).resize((W,H),Image.Resampling.BOX),dtype=np.int16)
first_rev=trees[0]['ns']
cutoff=min(U,next((e['ns'] for e in trees if e['ns']>D and e['revision']!=before['revision']),U))
# Save a small time window in memory, never modifying the input movie.
samples={}
thumbs={}
errors=[]
start_idx=max(0,ts.searchsorted(first_rev-230e6)-1)
end_idx=min(len(ts),ts.searchsorted(cutoff+100e6)+1)
for i,img in packets():
    if start_idx<=i<end_idx:samples[i]=img
    if i%3==0 or i==len(ts)-1 or start_idx<=i<end_idx:
        thumbs[i]=Image.fromarray(img).resize((240,276),Image.Resampling.BOX)
    if ts[i]>=starts[max(starts)]['ns']-80e6:
        diff=np.abs(img-ref)
        peak=diff.reshape(23,24,20,24,3).mean(axis=(1,3,4)).max()
        errors.append((i,float(diff.mean()),float(peak)))
def stamp(i):
    return dict(frame=int(i),selection_ms=ms(ts[i]),down_ms=round(float(ts[i]-D)/1e6,3),
                previous_gap_ms=round(float(hold[i-1]),3) if i else None,held_ms=round(float(hold[i]),3))
def confirm(lst,i):
    return i+1 in lst or hold[i]>=90
final_hits={i for i,mae,peak in errors if mae<=4 and peak<=18}
# The same coefficient can recur during an earlier drag. Require a terminal
# consecutive match, rather than returning a fortuitous intermediate match.
settle=None
for i,_,_ in reversed(errors):
    if i not in final_hits:break
    settle=i
if settle is not None and not confirm(final_hits,settle):settle=None
print('reference',final.name,'last frame MAE/peak:',np.round(errors[-1][1:],2),'start of final sustained match',stamp(settle) if settle else None)
baseline=None
for i in sorted([i for i in samples if first_rev-30e6<=ts[i]<=D+220e6],key=lambda i:(ts[i]>=D,abs(ts[i]-D))):
    score=salient(samples[i])
    f=fit(score)
    if f is not None:baseline=i;break
result=dict(video_sha256=meta['sha256'],reference=final.name,reference_sha256=digest(final),
 run=root.name,selection_ns=S,slider_ms=ms(native['ns']),down_ms=ms(D),up_ms=ms(U),
 plot=[px,py,pw,ph],plot_source=kind,revision_ms={k:ms(e['ns']) for k,e in starts.items()},
 last_error=errors[-1],first_stable_final=stamp(settle) if settle is not None else None,
 initial_native=initial_values,first_native_change=native_changes[0] if native_changes else None,
 last_frame=stamp(len(ts)-1),
 final_frame_match=(len(ts)-1 in final_hits))
print('curve baseline',stamp(baseline) if baseline is not None else None)
picked=[]
if baseline is not None:
    curve,peaks,use,coeff=f
    print('quadratic coefficients',np.round(coeff,2),'support',int(use.sum()),'of',ww,'columns')
    arms=[xx[use&(t<-.1)],xx[use&(t>.1)]]
    hit=set()
    moved=set()
    details={}
    for i,img in samples.items():
        if ts[i]>cutoff:break
        score=salient(img)
        pos=score.argmax(axis=0)
        strength=score[pos,xx]
        overlap=[]
        movement=[]
        for arm in arms:
            anchor=peaks[arm]
            amp=np.maximum.reduce([score[np.clip(anchor+k,0,hh-1),arm] for k in range(-2,3)])
            overlap.append(np.mean(amp>=24))
            delta=pos[arm]-anchor
            movement.append([np.mean((delta*sign>=3)&(strength[arm]>=30)) for sign in (1,-1)])
        # Require a coherent displacement in the same direction on BOTH branches.
        shift=max(np.min(movement,axis=0))
        details[i]=(round(float(min(overlap)),3),round(float(shift),3))
        if min(overlap)>=.78:hit.add(i)
        if ts[i]>=D and i>baseline and shift>=.23 and min(overlap)<=.84:moved.add(i)
    initial=next((i for i in sorted(hit) if confirm(hit,i)),None)
    changed=next((i for i in sorted(moved) if confirm(moved,i)),None)
    for name,idx in [('initial',initial),('first_drag',changed)]:
        result[name]=stamp(idx) if idx else None
        print(name,result[name])
        if idx:
            print(' frame, weaker branch prior-shape overlap, same-direction moved fraction',
                  [(k,details.get(k)) for k in range(idx-1,idx+2)])
            picked.extend([(idx-1,'before '+name),(idx,name),(idx+1,'after '+name)])
if baseline is not None:
    result['baseline']=stamp(baseline)
    result['before_down_baseline']=bool(ts[baseline]<D)
    if ts[baseline]>=D:print('No visible pre-DOWN reference. First observation bounds change after the first fitted frame only.')
if not picked:
    picked.extend([(int(i),'review') for i in np.linspace(ts.searchsorted(first_rev),ts.searchsorted(U),9)])
for rev,e in list(starts.items())[1:]:
    picked.append((int(ts.searchsorted(e['ns']+100e6)),'revision '+str(rev)))
picked.extend([(int(ts.searchsorted(D)),'DOWN'),(int(ts.searchsorted(U)),'UP'),(len(ts)-1,'last frame')])
font=ImageFont.load_default()
sheet=Image.new('RGB',(3*256,((len(picked)+2)//3)*322),'#e8ebed')
draw=ImageDraw.Draw(sheet)
for j,(near,label) in enumerate(picked):
    i=min(thumbs,key=lambda z:abs(z-near))
    cx,cy=(j%3)*256+8,(j//3)*322+6
    sheet.paste(thumbs[i],(cx,cy+30))
    draw.text((cx,cy),f'#{i}   {label}',font=font,fill='#051c38')
    draw.text((cx,cy+12),f'entry {ms(ts[i]):+.0f}ms   DOWN {(ts[i]-D)/1e6:+.0f}ms',font=font,fill='#051c38')
sheet.save(str(target)+'.png')
Path(str(target)+'.json').write_text(json.dumps(result,ensure_ascii=False,indent=2,default=lambda v:v.item())+'\n')
print('Read-only VFR sample bounds; curve witness tests two arms, excluding text and slider. No sub-frame interpolation.')
print('verification',target.name)
if not (result.get('initial') and result.get('first_drag') and result['final_frame_match']):sys.exit(2)
