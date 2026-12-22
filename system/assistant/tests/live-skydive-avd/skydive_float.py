"""Skydive placement and concurrent on-demand native MDX in the isolated QA host."""
from concurrent.futures import ThreadPoolExecutor
from time import monotonic, monotonic_ns as ns, sleep
import json
import math
import re

import early
import float_runtime as f
import single_pass
import ui_agent


def _unique(pairs):
    data=dict(pairs)
    if len(data)!=len(pairs):
        raise ValueError('Duplicate placement field')
    return data


def decision(text,*,group=False):
    obj=json.loads(single_pass.decode(text),object_pairs_hook=_unique)
    f.guard(type(obj) is dict and set(obj)=={'label','x','y','request','bg','fg','shape'},'TRIGGER_SCHEMA')
    for field in ('x','y'):
        value=obj[field]
        f.guard(type(value) in (float,int) and math.isfinite(value) and 0<=value<=1,'TRIGGER_POINT')
    for field in ('bg','fg'):
        f.guard(type(obj[field]) is str and re.fullmatch('#[0-9a-fA-F]{6}',obj[field]),'TRIGGER_COLOR')
    f.guard(obj['shape'] in ('pill','rounded'),'TRIGGER_SHAPE')
    f.guard(type(obj['label']) is str and obj['label'].isprintable() and (1 if group else 2)<=len(obj['label'].strip())<=(4 if group else 6),'TRIGGER_TITLE')
    request=obj.pop('request')
    f.guard(type(request) is str and 0<len(request.strip())<=1000 and not early.withdrawn(request),'EMPTY_INTENT')
    return request,obj


def wait_file(name, seconds=6):
    deadline=monotonic()+seconds
    while monotonic()<deadline:
        item=f.read(name)
        if item:return item
        sleep(.02)
    raise RuntimeError('FLOAT_NO_'+name.split('.')[0].upper())


def split_bundle(bundle):
    mark=b'\n;globalThis.__liveFloatRegister(function(React,require,exports){'
    i=bundle.find(mark)
    f.guard(i>0 and bundle.count(mark)==1,'INVALID_INCREMENT')
    return bundle[i:].replace(b'__liveFloatRegister',b'__liveFloatApply',1)


def write_block(request,context,prior,build,key,channel,folder,report):
    """Write only at a complete layout boundary and retain the previous source byte for byte."""
    phase='append' if prior else 'stream'
    guide=f.guide_for(phase)
    data=json.dumps({'request':request,'visible':context},ensure_ascii=False)
    messages=[dict(role='system',content=guide),dict(role='user',content=data)]
    if prior:
        messages.extend([dict(role='assistant',content=prior),
                         dict(role='user',content='现在只续写第二段 View，沿用已有的 ui 字段和真实动作，绝不重复第一段。')])
    deadline=monotonic()+28
    for attempt in range(2):
        t=dict(start_ns=ns(),phase=phase,guide_hash=f.digest(guide.encode()),chunks=0)
        report['calls'].append(t)
        def delta(_):
            t['chunks']+=1
            t.setdefault('first_delta_ns',ns())
        raw,m=ui_agent.provider.complete(key,dict(
            model=ui_agent.provider.MODEL,stream=True,reasoning_format='hidden',
            reasoning_effort='medium',temperature=.09,max_completion_tokens=6500,
            messages=messages),deadline=deadline,channel=channel,on_delta=delta)
        t.update(m)
        block=single_pass.decode(raw)
        f.guard(ui_agent.source_ok(block),'INVALID_WIDGET')
        (folder/f'{phase}-{attempt}.mdx').write_text(block)
        # An omitted module marker on a named MDX hook is unambiguous.
        # Preserve the raw model text separately; never add any business logic.
        if not prior and re.match(r'^function\s+usePage\s*\(',block):
            block='export '+block
            t['normalized_export']=True
        doc=prior+'\n\n'+block if prior else block
        if prior and (not block.startswith('<View') or re.search(r'\b(?:export|use[A-Z]\w*)\b',block)):
            issue='Append one View only. Use the first block state via ui. Never repeat existing source.'
        else:
            bundle,tsx,issue=build(doc)
        t.update(check_ns=ns(),issue=issue,source_hash=f.digest(doc.encode()))
        if not issue:
            (folder/(phase+'.tsx')).write_text(tsx)
            (folder/(phase+'.mdx')).write_text(doc)
            return (split_bundle(bundle) if prior else bundle),doc
        if 'MDX_PARSE' in issue:
            issue+=' Check paired JSX tags, balanced braces, and return exactly one element per map callback. Put borders inside styles instead of another element.'
        messages.extend([dict(role='assistant',content=block),dict(role='user',content=(
            '预检未通过。修正后仅输出刚才这一段。'+issue[:620]))])
    raise RuntimeError('REJECTED_'+phase.upper())


def present(voice,context,build,key,channel,folder,report,*,current,click,on_part=None):
    """The QA click driver observes the real button. Production interaction can wait for the owner."""
    f.guard(voice.done and voice.ended and voice.audible,'VOICE_INCOMPLETE')
    voice.require_live()
    raw=voice.take(timeout=0)
    request,trigger=decision(raw)
    f.guard(current(),'STALE_SCREEN')
    f.guard(ui_agent.provider.MODEL=='gpt-oss-120b','WRONG_PROVIDER')
    report.update(model=ui_agent.provider.MODEL,calls=[],panel=request,trigger=trigger,decided_ns=ns())
    with ThreadPoolExecutor(1) as writer:
        f.write('mic','off')
        f.write('trigger',json.dumps(trigger,ensure_ascii=False))
        button=wait_file('button.json')
        report['button']=button
        f.guard(button['label']==trigger['label'],'CHANGED_TITLE')
        if click:click(button)
        opened=wait_file('open.json',60)
        report['open']=opened
        # Only the native button callback can start a paid generation.
        f.guard(current(),'STALE_SCREEN')
        voice.require_live()
        report['open_received_ns']=ns()
        bundle,doc=write_block(request,context,'',build,key,channel,folder,report)
        f.guard(current(),'STALE_SCREEN')
        voice.require_live()
        report['publish_start_ns']=ns()
        report['part_sha']=f.publish(bundle)
        report['part_ack_ns']=ns()
        # The first independent section now handles taps. Model output for
        # the next MDX segment arrives while it is mounted.
        extra=writer.submit(write_block,request,context,doc,build,key,channel,folder,report)
        report['part_frame']=f.read('frame.json')
        report['part_tree']=f.tree()
        (folder/'part.png').write_bytes(f.adc('exec-out','screencap','-p'))
        if on_part:
            on_part(report['part_frame'], report['part_tree'])
        delta,full=extra.result()
        f.guard(full.startswith(doc+'\n\n') and current(),'STALE_DOCUMENT')
        voice.require_live()
        report['append_ns']=ns()
        report['bundle_sha']=f.publish(delta,split=True)
        report['ack_ns']=ns()
        f.guard(f.read('frame.json')['sha256']==report['bundle_sha'],'SPLIT_NOT_ACTIVE')


def decisions(text):
    obj=json.loads(single_pass.decode(text),object_pairs_hook=_unique)
    f.guard(isinstance(obj,dict) and set(obj)=={'widgets'} and
            type(obj['widgets']) is list and 1<=len(obj['widgets'])<=4,'WIDGETS_SCHEMA')
    return [decision(json.dumps(entry,ensure_ascii=False),group=True) for entry in obj['widgets']]

