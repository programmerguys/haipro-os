"""Tap-driven continuations on one Codex thread; the exercise driver supplies no routes."""
from time import monotonic_ns as ns,monotonic,sleep
import ast
import json
import re
import unicodedata
import aa_one as capture
from generative_turns import ActionStream,buttons,patch_state
from lesson_turns import TRIGGER,slider
import float_runtime as f
import short_lesson
import tool_stream

def price(tree,case=None):
    field=next(x for x in tree['items'] if x['type']=='slider')
    x=float(field['value']['text'])
    lo,hi=(case.lo,case.hi) if case else (90,110)
    f.guard(x.is_integer() and lo<=x<=hi,'VALUE_OUTSIDE_LESSON' if case else 'PRICE_OUTSIDE_LESSON')
    return int(x)

def result_text(tree):
    return [i['label'] for i in tree['items'] if i['type']=='text']

def has_amount(tree,p):
    pnl=(100-p)*10
    for line in result_text(tree):
        line=unicodedata.normalize('NFKC',line).replace('−','-').replace('–','-')
        if re.search(r'[+-]\s*[+-]\s*\d',line):continue
        nums=re.findall(r'[+-]?\d+(?:\.\d+)?',re.sub(r'[\s¥￥]','',line))
        if '盈亏' in line and any(float(x)==pnl for x in nums):return True
    return False

def visible_buttons(event):
    return [b for b in buttons(event) if b['y']>=58 and
            (b['y']+b['h'])*event['frame']['density']<=event['frame']['h']+2]

def choose(event,visited):
    options=visible_buttons(event)
    f.guard(options,'NO_VISIBLE_NEXT')
    return min(options,key=lambda b:(b['label'] in visited,b['y'],b['x']))

def arithmetic_value(node,x):
    if isinstance(node,ast.Name) and node.id=='x':return x
    if isinstance(node,ast.Constant) and type(node.value) in (int,float):return float(node.value)
    if isinstance(node,ast.UnaryOp) and isinstance(node.op,ast.USub):return -arithmetic_value(node.operand,x)
    if isinstance(node,ast.BinOp):
        a,b=arithmetic_value(node.left,x),arithmetic_value(node.right,x)
        if isinstance(node.op,ast.Add):return a+b
        if isinstance(node.op,ast.Sub):return a-b
        if isinstance(node.op,ast.Mult):return a*b
        if isinstance(node.op,ast.Div):return a/b
    raise ValueError

def size_issue(doc,case,max_height=92):
    """Check arithmetical dp sizes at all allowed inputs, without running JSX."""
    for key,expr in re.findall(r'\b(width|height)\s*:\s*([^,}\n]+)',doc):
        if 'ui.p' not in expr or len(expr)>128:continue
        limit=334 if key=='width' else max_height
        try:
            raw=expr.strip().replace('ui.p','x')
            node=ast.parse(raw,mode='eval').body
            for n in range(case.lo,case.hi+1):
                size=arithmetic_value(node,n)
                if not 0<=size<=limit:
                    return f'At input {n}, {key}={size:g}dp exceeds the graphic. Scale the drawing to fit 334 by {max_height} including labels for ALL inputs.'
        except (ValueError,ArithmeticError,SyntaxError):continue
    return ''

def plot_issue(doc):
    """Check the lesson's chart units at every reachable price without executing JSX."""
    for match in re.finditer(r'<Plot\b(.*?)(?:/>|</Plot>)',doc,re.S):
        attrs=re.sub(r'\s+','',match.group(1))
        if 'mark={ui.p}' not in attrs:
            return 'The chart marker must track the current price via mark={ui.p}.'
        fn=re.search(r'fn=\{(?:x|\(x\))=>([^{}]+)\}',attrs)
        try:
            if not fn or len(fn[1])>128:raise ValueError
            expr=ast.parse(fn[1],mode='eval').body
            for x in range(90,111):
                if not abs(arithmetic_value(expr,x)-(100-x)*10)<1e-6:
                    return 'Plot the signed total for 10 shares at each buyback price x. Check the plotted value at '+str(x)+'.'
        except (ValueError,ArithmeticError,SyntaxError):
            return 'Use plain arithmetic on x and numeric constants for the total P/L chart.'
    return ''

def scroll_to_controls(event):
    frame=event['frame']
    density=frame['density']
    items=event['tree']['items']
    # Start outside the slider and all buttons even when the content overflows.
    for y in range(int(frame['h']/density)-12,118,-6):
        if any(it['type'] in ('slider','button') and it['y']-8<y<it['y']+it['h']+8 for it in items):continue
        x=round(frame['x']+frame['w']*.5)
        y1=round(frame['y']+y*density)
        y2=round(frame['y']+max(72,y-167)*density)
        f.focus()
        f.adc('shell',f'input touchscreen swipe {x} {y1} {x} {y2} 490')
        return
    raise ValueError('NO_SAFE_SCROLL_AREA')

def check_source(doc,opening,quote,previous):
    if not f.ui_agent.source_ok(doc):return 'Need complete MDX in source.'
    if previous and doc.strip()==previous.strip():return 'Respond to the tapped action with a new interaction or insight.'
    issue=plot_issue(doc)
    if issue:return issue
    if '<Scrub' not in doc or '<Next' not in doc or '盈亏' not in doc:
        return 'Include live Scrub, one Text with 盈亏 and live yuan value, and a new Next button.'
    if opening and '<Candles' not in doc:return 'Start with a Candles chart of the input data.'
    if not re.search(r'\buseState\(\s*'+str(quote)+r'(?:\.0+)?\s*\)',doc):
        return f'Use useState({quote}) for the actual current price. Keep it adjustable.'
    return short_lesson.literal_math_issue(doc)

class LessonSession(ActionStream):
    def __init__(self,lane,client,build,request,rpt,out):
        super().__init__(lane,request,TRIGGER,rpt)
        self.client=client
        self.compiler=build
        self.out=out
        self.choices={}
        self.source=''

    def advance(self,deadline):
        action,prior=self._event(max(.1,deadline-monotonic()))
        self._check()
        index=len(self.history)+1
        quote=price(prior) if prior else 100
        choices=patch_state(self.choices,action['patch'])
        t=dict(id=index,**action,price=quote,attempts=[],renders=[],received_ns=ns(),
               audit_start=len(self.report['responses']))
        self.turns.append(t)
        if index==1:self.report['tap_ns']=action['tap_ns']
        root=self.out/f'turn-{index:02d}'
        root.mkdir(mode=0o700)
        message=dict(click=action['label'],intent=action['intent'],current_price=quote,
            selected=choices,seen_actions=[i['label'] for i in self.history],current_screen=result_text(prior) if prior else [])
        if index==1:
            payload=self.request+' 请让我通过不断点击有用的新问题或操作深入探索，每次只实现我刚点的内容，不要预先规划后面的页面。'
        else:
            payload=json.dumps(message,ensure_ascii=False,separators=(',',':'))+(
                f'\n这一次我点了「{action["label"]}」。围绕这个问题重新创作当前工具，用具体数字和视觉变化展示答案，'
                f'回补价从 {quote} 元开始。继续保留可拖动回补价、正确的盈亏金额和新的 Next 操作。'
                '只提交这一屏的完整 MDX，final=true。')
        (root/'input.txt').write_text(payload)
        def publish(arg,arrived):
            self._check()
            doc=arg.get('source','')
            n=len(t['attempts'])+1
            rec=dict(received_ns=arrived,attempt=n,final=arg.get('final'))
            t['attempts'].append(rec)
            if not isinstance(doc,str):doc=''
            (root/f'call-{n}.mdx').write_text(doc)
            rec['source_sha']=f.digest(doc.encode())
            issue=check_source(doc,index==1,quote,self.source)
            if not issue:
                module,_,issue=self.compiler(dict(source=doc,stream='final',state=choices))
            rec.update(issue=issue,checked_ns=ns())
            print('PUBLISH',index,n,issue[:160] or 'ok',flush=True)
            if issue:return dict(ok=False,error=issue[:350],instruction='Correct the error. Use one usePage returning an object, blank line, then root View with inline expressions. Return full MDX via publish.')
            if t['renders']:return dict(ok=False,error='Already applied for this action')
            code=tool_stream.mount(module,0,False,turn=index)
            self._check()
            version=self.revision+1
            start=ns()
            sha,tree,frame=self.lane.push(code,version)
            self.revision=version
            f.guard(tree.get('complete') and tree.get('turn')==index,'INCORRECT_TURN')
            t.update(first_revision=version,final_revision=version,source_sha=rec['source_sha'],device_ns=frame['ns'])
            t['renders'].append(dict(revision=version,sha=sha,frame=frame,partial=False,
                                     start_ns=start,ack_ns=ns(),source_sha=rec['source_sha']))
            (root/'screen.mdx').write_text(doc)
            self.source=doc
            return dict(ok=True,finished=True,revision=version,instruction='Stop now. No more pages until another click.')
        try:
            self.client.run(payload,publish,lambda:self.lane.model_started(0,index),
                            timeout=max(.1,min(32,deadline-monotonic())),turn_report=t)
            f.guard(len(t['renders'])==1,'NO_COMMIT')
        except Exception:
            if not t['renders'] and self.lane.valid():
                self._check()
                self.lane.push(b'\n;globalThis.__liveFloatFail(0);\n',self.revision+1)
            raise
        finally:t['audit_end']=len(self.report['responses'])
        self.history.append(action)
        self.choices=choices
        return t

def exercise(lane,client,build,request,rpt,rect,out,worker,count,manual,snap,save,*,deltas=None,case=None):
    if deltas:
        from delta_lesson import RegionSession
        session=RegionSession(lane,client,build,request,rpt,out,deltas,case=case)
    else:session=LessonSession(lane,client,build,request,rpt,out)
    def read_value(tree):return price(tree,case)
    validate=case.matches if case else has_amount
    def fraction(i):return case.fraction(i-1) if case else (.25,.10,.75,.90,.50)[(i-1)%5]
    def destination(q):return case.lo+round((case.hi-case.lo)*q) if case else 90+round(20*q)
    compare=rpt.get('action_views',False)
    rpt['followups']=count
    rpt['manual']=manual
    def current():
        return next(e for e in reversed(lane.events) if e['type']=='tree' and e.get('slot')==0 and e['revision']==session.revision)
    def gesture(x1,y,x2,ms,kind):
        f.focus()
        coords=[round(v) for v in (x1,y,x2,y)]
        rpt['actions'].append(dict(kind=kind,xy=coords,host_ns=ns(),revision=session.revision))
        f.adc('shell','input touchscreen swipe %d %d %d %d %d'%(*coords,ms))
    def drag(fraction,ev=None):
        if ev is None:ev=current()
        f.guard(slider(ev),'NO_SLIDER')
        x,y,w,item=slider(ev)
        pad=11*ev['frame']['density']
        location=lambda q:x+pad+q*(w-2*pad)
        target=destination(fraction)
        if read_value(ev['tree'])==target:return ev
        pos=len(lane.events)
        f.guard(w>160*ev['frame']['density'],'SLIDER_TOO_NARROW')
        gesture(location(item['value']['now']/100),y,location(fraction),690 if deltas else 815,'drag')
        step=lane.wait(lambda e:e['type']=='tree' and e['slot']==0 and e['revision']>=ev['revision'] and
             slider(e) and read_value(e['tree'])==target and validate(e['tree'],target),pos,timeout=3)
        print('LOCAL',target,result_text(step['tree'])[:12],flush=True)
        sleep(.46)
        return step
    visited=set()
    with capture.film('sample'):
        deadline=monotonic()+85
        try:
            for i in range(1,count+2):
                if not manual:
                    if i==1:
                        sleep(1.28)
                        x,y=rect['x']+rect['w']/2,rect['y']+rect['h']/2
                    else:
                        ev=current()
                        for _ in range(2):
                            if visible_buttons(ev):break
                            old=read_value(ev['tree'])
                            scroll_to_controls(ev)
                            sleep(.94);ev=current()
                            f.guard(old==read_value(ev['tree']),'SCROLL_CHANGED_PRICE')
                        chosen=choose(ev,visited)
                        visited.add(chosen['label'])
                        target=chosen.get('face')
                        x,y=capture.target(ev,dict(target,w=0,h=0) if target else chosen)
                    at=len(lane.events)
                    pending=worker.submit(session.advance,deadline)
                    gesture(x,y,x,80,'open' if i==1 else 'press')
                    if deltas and not compare:
                        # Drag across the stream, including across a patch boundary.
                        # Never wait to click until the model has already written the next answer.
                        if i==1:
                            ev=lane.wait(lambda e:e['type']=='tree' and e.get('slot')==0 and
                                e['tree'].get('turn')==i and slider(e),at,timeout=15)
                        else:
                            sleep(.44)
                            ev=current()
                        drag(fraction(i),ev)
                    t=pending.result(timeout=max(1,deadline-monotonic()+2))
                    if compare:
                        # Show both sides of this click with the SAME value.
                        # The source is still streamed. Only the test finger waits.
                        sleep(.55)
                        received=current()
                        f.guard(read_value(received['tree'])==t['price'],'INPUT_RESET_DURING_PATCH')
                        t['before_drag_ns']=received['ns']
                        snap('arrival'+str(i))
                        drag(fraction(i),received)
                else:t=session.advance(deadline)
                ev=current()
                first=next(e for e in lane.events if e['type']=='tree' and e.get('slot')==0
                           and e['revision']==t['final_revision'] and e['sha256']==t['renders'][-1]['sha'])
                check_live=deltas and not manual
                expected=destination(fraction(i)) if check_live else t['price']
                t['exit_price']=read_value(ev['tree'])
                t['prices_match']=t['exit_price']==expected if check_live else read_value(first['tree'])==t['price']
                t['pnl_match']=validate(first['tree'],read_value(first['tree'])) and validate(ev['tree'],t['exit_price'])
                if case:t['result_matches']=t.pop('pnl_match')
                correct=t['result_matches'] if case else t['pnl_match']
                t['controls']=[item['label'] for item in buttons(ev)]
                t['visible_text']=result_text(ev['tree'])
                print('TURN',i,t['label'],t['price'],correct,round((t['device_ns']-t['tap_ns'])/1e6),t['controls'],t['visible_text'][:12],flush=True)
                f.guard(t['prices_match'] and correct,'POSITION_MISMATCH')
                if not manual:sleep(.22)
                snap('turn'+str(i));save()
                if not manual:
                    sleep(.63)
                    if deltas:continue
                    if i==1:drag(.25)
                    elif i==3:drag(.75)
                    elif i==count+1:drag(.5)
                    else:sleep(.55)
            sleep(1.2);rpt['completed']=True
        except Exception as err:
            rpt['failure']=str(err)[:240]
            print('FAIL',rpt['failure'],flush=True)
            snap('problem')
        finally:
            session.closed=True
            snap('final');save()
    if lane.valid():rpt['sync2']=lane.samples(15)
    save()
    f.guard(rpt.get('completed'),rpt.get('failure','INCOMPLETE'))
