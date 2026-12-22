"""Stream named MDX siblings to a single mounted RN tree on the QA emulator."""
from concurrent.futures import ThreadPoolExecutor
import json,re
from pathlib import Path
from time import monotonic,monotonic_ns as ns

import float_runtime as f
from flash_direct import source_prefix
from generative_turns import ActionStream
from lesson_turns import TRIGGER
from live_followups import price,plot_issue,size_issue
from short_lesson import literal_math_issue,REQUEST
import tool_stream
from card_cases import ACTION_FACTS

# The compiler checks fragment syntax and typechecks the shared binding. The
# hook is discarded during lowering; only the device owns live input state.
HEADER='export function usePage(){const [p,setP]=useState(100);return {p,setP}}\n\n'
LINE=re.compile(r'^[ \t]*([^\W\d_][\w-]{0,30})[ \t]*[:：][ \t]*',re.M)
def regions(text,complete):
    # Sometimes the author labels the slider nested inside an open
    # readout View. Only fuse this unambiguous pair, preserving JSX and
    # leaving the normal MDX and TS checks in place.
    text=re.sub(r'(?m)^([^\n]+?:[ \t]*<View\b[^\n]*?</Text>)[ \t]*\r?\n'
                r'[ \t]*[^\W\d_][\w-]{0,30}[ \t]*[:：][ \t]*(<Scrub\b[^\n]*?/>)[ \t]*'
                r'(?:\r?\n[ \t]*)?</View>[ \t]*$',r'\1\2</View>',text)
    matches=list(LINE.finditer(text))
    if not matches or text[:matches[0].start()].strip():
        if complete:raise ValueError('Each line needs a name: followed by JSX.')
        return {}
    result={}
    for j,m in enumerate(matches):
        last=j==len(matches)-1
        if last and not complete and not text.endswith('\n'):break
        part=text[m.end():matches[j+1].start() if not last else len(text)].strip()
        key=m[1]
        if not part.startswith('<') or not part.endswith('>'):
            if complete:raise ValueError('Incomplete JSX in '+key)
            break
        if key in result or key in ('constructor','prototype') or len(result)>=10:
            raise ValueError('Use each distinct region name only once.')
        result[key]=part
    return result

# The case supplies the data array once. It is a data binding, never a page.
OHLC=json.loads(re.search(r'\[\[.*?\]\]',REQUEST)[0])
def bind(source):
    # Handle a bare live value only in an otherwise literal Text child.
    # Never interpret arbitrary identifiers or JS inside a string/attribute.
    def live_text(match):
        label=re.sub(r'(?<![A-Za-z0-9_$.])ui\.p(?![A-Za-z0-9_$.])','{ui.p}',match[2])
        return match[1]+label+'</Text>'
    source=re.sub(r'(<Text(?:\s[^<>]*)?>)([^<>{}\n]*ui\.p[^<>{}\n]*)</Text>',live_text,source)
    # A standalone trailing Next can belong to the same region as a Text.
    # MDX otherwise interprets this newline as the start of a Markdown block.
    source=re.sub(r'(?<=</Text>)[ \t]*\r?\n[ \t]*(?=<Next\b)','',source)
    # Plain MDX link text and question attributes carry the same accessible
    # name. Leave ambiguous or dynamic attributes to the typed checker.
    source=re.sub(r'<Next\s*>([^<>{}&\n]+)</Next>',lambda m:
        '<Next label={'+json.dumps(m[1].strip(),ensure_ascii=False)+'} />',source)
    source=re.sub(r'(<Next\s+)question(\s*=\s*["\x27])',r'\1label\2',source)
    return re.sub(r'(\bdata\s*=\s*\{)\s*ui\.ohlc\s*\}',lambda m:m[1]+json.dumps(OHLC,separators=(',',':'))+'}',source)

def unit(source):
    source=bind(source)
    return '<View style={{paddingHorizontal:18}}>'+source+'</View>'

def header(case=None):
    return HEADER if case is None else HEADER.replace('useState(100)',f'useState({case.start})')

def factory(build,source,case=None,*,action_views=False):
    if case and '<Candles' in source:raise ValueError('No OHLC data in this exercise.')
    if '<Candles' in source:
        match=re.search(r'\bdata\s*=\s*\{\s*(\[.*?\])\s*\}',bind(source))
        try:valid=match and json.loads(match[1])==OHLC
        except ValueError:valid=False
        if not valid:raise ValueError('Use data={ui.ohlc}. The live candle is automatic.')
    failure=size_issue(source,case,166 if action_views else 92) if case else plot_issue(source) or literal_math_issue(source)
    if case and case.id=='show':
        # The requested event and arrival time are immutable lesson inputs.
        if any(t not in ('00','15') for t in re.findall(r'(?<!\d)19[:：](\d{2})(?!\d)',source)):
            raise ValueError('The event is at 19:15 and arrival stays 19:00. Keep those times fixed in the question and all rows.')

    if failure:raise ValueError(failure)
    if re.search(r'\b(?:usePage|useState|useEffect|useMemo|useRef)\b',source):raise ValueError('No local hook. Bind ui.p directly.')
    bundle,_,issue=build(dict(source=header(case)+unit(source),stream='partial',state={},region=True))
    if issue:
        hint=' Use <Next label="具体问题" />.' if '<Next' in source else ''
        if 'TS2353' in issue:
            hint+=' Use valid React Native names: borderWidth instead of border; put color only on Text, not View.'
        if 'TS2362' in issue:
            hint+=' A mixed array inferred string | number. Use separate text nodes with ordinary expressions; do not map over tuples.'
        raise ValueError(issue+hint)
    f.guard(bundle.count(tool_stream.MARK)==1 and bundle.endswith(tool_stream.END),'BAD_REGION_MODULE')
    return bundle.split(tool_stream.MARK)[1][:-len(tool_stream.END)]+b'}'

def patch(turn,pending,changes,initial=100):
    members=[json.dumps(key).encode()+b':'+value for key,value in changes.items()]
    return (b'\n;globalThis.__liveFloatMount(0,function(React,require,exports){exports.initial='+str(int(initial)).encode()+b';exports.regions={'
            +b','.join(members)+b'};},'+(b'true' if pending else b'false')+b','+str(turn).encode()+b',null,true);\n')

class DeltaStream:
    """Only enqueue prefixes at record boundaries. No compiler work on HTTPS."""
    listener=None
    def __call__(self,row,raw):
        send=self.listener
        if not send:return
        text=source_prefix(raw)
        if '\n' in text:
            prefix=text[:text.rindex('\n')+1]
            send(row,prefix)

def retained_inputs(parts,caption='盈亏'):
    # An explanation may also mention P/L and the current price. Only the
    # first readout is paired with the slider, leaving later prose editable.
    inputs=[k for k,v in parts.items() if '<Scrub' in v]
    if not any(caption in parts[k] for k in inputs):
        for name,text in parts.items():
            if caption in text and 'ui.p' in text and not any(tag in text for tag in ('<Next','<Plot','<Candles')):
                inputs.append(name)
                break
    return inputs

def work_area(parts,controls):
    return [v for k,v in parts.items() if k not in controls and '<Next' not in v]

def visual_structure(fragments):
    """Ignore all caption, color and number edits when comparing structure."""
    result=[]
    for line in fragments:
        for tag in re.finditer(r'<(/?)(View|Text|Plot)\b([^>]*?)(/?)>',line):
            closing,name,attrs,single=tag.groups()
            if name=='Text':
                result.append((closing,name,'',single))
                continue
            axis='row' if re.search(r"""flexDirection\s*:\s*['"]row""",attrs) else 'column'
            result.append((closing,name,axis,single))
    return tuple(result)

def require_view(previous,updated,controls):
    area=work_area(updated,controls)
    signature=visual_structure(area)
    if not any('<Plot' in v for v in area) and sum(1 for end,tag,*_ in signature if not end and tag=='View')<2:
        raise ValueError('Draw a functional diagram, comparison or visual tool. Plain prose is insufficient.')
    if not any('ui.p' in v for v in area):
        raise ValueError('Bind the main visualization to ui.p. It must respond when the slider moves.')
    if previous and signature==visual_structure(work_area(previous,controls)):
        raise ValueError('Recompose the work area using a different visual structure for this operation. Changing values or copy alone is insufficient.')

class RegionSession(ActionStream):
    def __init__(self,lane,client,build,request,report,out,deltas,*,case=None):
        super().__init__(lane,request,TRIGGER,report)
        self.client,self.build,self.out,self.stream=client,build,out,deltas
        self.case=case
        self.action_views=report.get("action_views",False)
        self.fragments={}
        self.modules={}

    def advance(self,deadline):
        action,prior=self._event(max(.1,deadline-monotonic()))
        self._check()
        index=len(self.history)+1
        case=self.case
        initial=case.start if case else 100
        caption=case.result if case else '盈亏'
        quote=price(prior,case) if prior else initial
        t=dict(id=index,**action,price=quote,attempts=[],renders=[],received_ns=ns(),
               audit_start=len(self.report['responses']))
        self.turns.append(t)
        root=Path(self.out)/f'turn-{index:02d}'
        root.mkdir(mode=0o700)
        base=dict(self.fragments)
        controls=retained_inputs(base,caption)
        if not base:
            self.report['tap_ns']=t['tap_ns']
            payload=self.request if case else re.sub(r'\[\[.*?\]\]', 'ui.ohlc（已绑定）',self.request)+' 每次只做我刚点的这一步，接下来想继续边点边学。'
        else:
            # Keep the gesture snapshot for evidence, but give the author a live
            # binding. A literal in the prompt goes stale while a finger moves.
            payload=json.dumps(dict(click=action['label'],**({'value':'ui.p'} if case else {'price':'ui.p'}),keep=controls,
                replace=[k for k in base if k not in controls],asked=[r['label'] for r in self.history[1:]],
                **({'question_region':next(k for k,v in base.items() if '<Next' in v)} if case else {})),
                ensure_ascii=False,separators=(',',':'))+'\n只写变动的区域，先回答，再给新问题。'
        if self.action_views and base:
            payload=payload.split('\n')[0]+'\n'+ACTION_FACTS[case.id]+'\n请执行刚点的操作，重做中间整个可视化区域，绑定 ui.p。新视图要与刚才的构图明显不同。保留顶部控件，最后给一个全新操作。'
        if self.action_views and not base:
            payload+=f'\n严格输出三行。input: 顶部必须是一个 View，内含一个以「{caption}」开头的实时数值 Text 和滑杆 Scrub。work: 独立的主视觉 View。q: 只放一个 Next 按钮。'
        (root/'input.txt').write_text(payload)
        sent={}
        futures=[]
        def apply(parts,pending,arrived):
            self._check()
            for key,line in parts.items():
                if self.action_views and re.search(r'''position\s*:\s*['"]absolute''',line):
                    raise ValueError('Please use a compact flex layout with no position:absolute to keep labels separate.')
                if self.action_views and '<Scrub' in line:
                    if re.search(r'''\bcolor\s*:\s*['"]#(?:fff|ffffff)['"]''',line,re.I):
                        raise ValueError('The fixed input area is white. Use dark text on the input and no background.')
                    if case.id=='coffee' and not re.search(r'270|18\s*\*|\*\s*18',line):
                        raise ValueError('Total water = cups × 270 grams. The slider displays cups. Correct only the numeric readout expression in input.')
                    if case.id=='show' and re.search(r'(?<!\d)17[:：]',line):
                        raise ValueError('Departure hour is always 18. Minutes are 60 minus ui.p.')
                    if case.id=='show' and not re.search(r'18[:：]|1140|19\s*\*\s*60',line):
                        raise ValueError('Use full clock text including hour 18 and colon, e.g. 18:30, then the slider.')
                if self.action_views and '<Scrub' in line and (caption not in line or '<Text' not in line):
                    raise ValueError(f'In the same View as Scrub, the first Text must start with {caption} and show its live value. Send the corrected input, work and q.')
                if case and '<Next' in line and re.search(r'<Next\s+[^>]*label=["\x27][^"\x27]*[{}]',line):
                    raise ValueError('Use a short concrete button label in plain Chinese without any placeholder or braces.')
                if not case and re.search(r'(现价|当前回补价|现在的回补价)\s*[为是：:]?\s*\d',line):
                    raise ValueError('The price is moving. Bind the current price to {ui.p} and derive all current numbers from it.')
                if sum(tag in line for tag in ('<Next','<Scrub','<Candles'))>1:
                    raise ValueError('Use separate lines. Total and Scrub together, Candles and Next in their own regions.')
                if '<Scrub' in line and re.search(r'\bwidth\s*=|flexDirection\s*:\s*["\x27]row',line):
                    raise ValueError('Give the slider a full-width vertical parent, no width prop.')
                if not case and '<Scrub' in line and re.search(r'["\x27]\+["\x27]',line):
                    raise ValueError('Keep only arithmetic. Do not append a plus sign, a negative result already includes its sign.')
            if base and any('<Scrub' in v and k not in controls for k,v in parts.items()):
                raise ValueError('The input is already present in the retained area.')
            if controls and any(k in controls and v!=base[k] for k,v in parts.items()):
                raise ValueError('Omit the retained slider region. Only replace the illustration and Next.')
            if base and set(parts)-base.keys():
                raise ValueError('Replace existing regions by name: '+','.join(k for k in base if k not in controls))
            changes={k:v for k,v in parts.items() if v!=self.fragments.get(k)}
            if pending:
                if self.action_views and base and 'work' in changes:
                    require_view(base,{**base,**parts},controls)
                # Keep the actual tapped control in place until its replacement is live.
                changes={k:v for k,v in changes.items() if '<Next' not in v and '<Next' not in base.get(k,'')}
                if not changes:return
            else:
                # A repair can omit regions already checked and mounted for
                # this click. Requiring them again wastes a model round trip.
                merged={**(self.fragments if case else base),**parts}
                if not all(k in merged for k in self.fragments):raise ValueError('Keep these already mounted names: '+','.join(self.fragments))
                changes={k:v for k,v in merged.items() if v!=self.fragments.get(k)}
                doc='\n'.join(merged.values())
                if doc.count('<Scrub')!=1 or caption not in doc or '<Next' not in doc:
                    raise ValueError(f'Require Scrub with {caption}, an illustration, and a Next in distinct regions.')
                if self.action_views:
                    if doc.count('<Next')!=1:raise ValueError('Only one Next in q. No extra action region.')
                    require_view(base,merged,controls or retained_inputs(merged,caption))
                if not case and not base and '<Candles' not in doc:raise ValueError('Include the input Candles.')
                if base and not any('<Next' not in v and v!=base.get(k) for k,v in merged.items()):
                    raise ValueError('Answer the question in a live MDX region.')
                if base and not any('<Next' in v and v!=base.get(k) for k,v in parts.items()):
                    raise ValueError('Replace the previous Next with a fresh question.')
            compiled={}
            for key,source in changes.items():
                if source not in self.modules:self.modules[source]=factory(self.build,source,case,action_views=self.action_views)
                compiled[key]=self.modules[source]
            code=patch(index,pending,compiled,initial)
            self._check()
            start=ns()
            sha,tree,frame=self.lane.push(code,self.revision+1)
            self.revision+=1
            f.guard(tree['turn']==index and tree['complete']!=pending,'WRONG_REGION_REVISION')
            self.fragments.update(changes)
            t['renders'].append(dict(revision=self.revision,sha=sha,frame=frame,partial=pending,keys=list(changes),
                bytes=len(code),received_ns=arrived,start_ns=start,ack_ns=ns()))
            t.setdefault('first_revision',self.revision)
            print('PATCH',index,self.revision,list(changes),pending,round((frame['ns']-t['tap_ns'])/1e6),flush=True)
            if not pending:
                t.update(final_revision=self.revision,device_ns=frame['ns'])
                (root/'screen.mdx').write_text(header(case)+'\n\n'.join(unit(v) for v in self.fragments.values()))
                (root/'regions.json').write_text(json.dumps(self.fragments,ensure_ascii=False,indent=2))
        def preview(row,text,stamp):
            # When Fabric is slower than the model, let the latest cumulative
            # prefix or the final commit take any still unsent siblings together.
            if t['renders'] and (row.get('done_ns') or sent[id(row)]>len(text)):
                t['coalesced']=t.get('coalesced',0)+1
                return
            try:apply(regions(text,False),True,stamp)
            except ValueError as e:t.setdefault('preview_issues',[]).append(str(e)[:200])
        def queue(row,text):
            if t.get('final_revision'):return
            if row.get('start_ns',0)<t['received_ns'] or len(text)<=sent.get(id(row),0):return
            sent[id(row)]=len(text)
            futures.append(writer.submit(preview,row,text,ns()))
        def finish():
            while futures:futures.pop(0).result()
        def publish(arg,stamp):
            finish()
            raw=arg.get('source') or ''
            rec=dict(received_ns=stamp,source_sha=f.digest(raw.encode()),final=arg.get('final'))
            t['attempts'].append(rec)
            (root/f"call-{len(t['attempts'])}.mdx").write_text(raw)
            try:apply(regions(raw,True),False,stamp)
            except ValueError as e:
                rec['issue']=str(e)[:350]
                print('REPAIR',index,rec['issue'],flush=True)
                return dict(ok=False,error=rec['issue'],instruction='Reissue only this turn’s named changes. Mounted names: '+','.join(self.fragments))
            t['source_sha']=rec['source_sha']
            return dict(ok=True,finished=True,revision=self.revision)
        try:
            with ThreadPoolExecutor(1) as writer:
                self.stream.listener=queue
                try:self.client.run(payload,publish,lambda:self.lane.model_started(0,index),
                    timeout=max(.1,min(31,deadline-monotonic())),turn_report=t)
                finally:self.stream.listener=None
                finish()
                f.guard(t.get('final_revision')==self.revision,'NO_FINAL_REGION')
        except Exception:
            if not t.get('final_revision') and self.lane.valid():
                self._check()
                self.lane.push(b'\n;globalThis.__liveFloatFail(0);\n',self.revision+1)
            raise
        finally:t['audit_end']=len(self.report['responses'])
        self.history.append(action)
        return t
