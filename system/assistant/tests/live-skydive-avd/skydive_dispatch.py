"""One versioned MDX document per Home. Only a final Skydive write can change it."""
from dataclasses import dataclass, field
from hashlib import sha256
import re
from threading import Lock
from time import monotonic, monotonic_ns as ns

import early
import loop_feedback
import mdx_screen
import ui_agent

# A local edit must name an operation or a property. A broad request wins over
# a property word (e.g. "redesign the whole screen, keep the title red").
STRUCTURE = re.compile(
    r'重做|重新设计|重构|大改|重写|翻新|从零|从头|全新|(?:新增|增加|添加|新建|创建|生成|加入|集成|接入|接通|实现|设计).{0,18}'
    r'(?:组件|功能|能力|模块|手势|联动|交互|流程|接口|页面|布局|应用|桌面|主屏|登录|同步|图表|数据源|服务|小部件)|'
    r'(?:整个|全局|整套|全部|整体|全屏).{0,16}(?:风格|主题|布局|改造|设计|变成|改成)|'
    r'数据源|持久化|跨应用|跨页面|后台同步|自动化|数据库|权限|跨端|定时任务|'
    r'\b(?:redesign|rebuild|recreate|rework|integrate|refactor|from scratch|new (?:home|screen|feature|app|widget)|'
    r'(?:add|create|build|implement) (?:an? )?(?:widget|feature|dashboard|panel|app|service|interaction)|'
    r'api|database|persist|sync|authentication)\b', re.I)
LOCAL = re.compile(
    r'文案|文字|字体|字号|标题|颜色|背景色|间距|加粗|大小|对齐|数值|默认值|步长|幅度|增量|每次|单位|图标|'
    r'标签|改名|改为|改成|调整为|换成|放大|缩小|往[上下左右]|[加减]大|透明度|圆角|按钮名|替换|调高|调低|'
    r'\b(?:label|title|rename|font|text|copy|caption|bigger|larger|smaller|increase|decrease|step|increment|'
    r'change|replace|adjust|colou?r|size|spacing|padding|contrast|move|align|radius|opacity|shrink)\b', re.I)


def route(request, current):
    if not request.strip() or early.withdrawn(request):
        raise ValueError('NO_FINAL_REQUEST')
    if not current:
        return 'agy','new_document'
    if STRUCTURE.search(request):
        return 'agy','structural'
    if LOCAL.search(request):
        return 'gpt-oss-120b','local'
    return 'agy','uncertain'


def digest(text):
    return sha256(text.encode()).hexdigest()


def validate(doc, check, until):
    if not ui_agent.source_ok(doc):
        return None,'MDX_SOURCE'
    event={'event':'desktop'}
    code,issue=mdx_screen.compile_screen(doc,event,until)
    if not issue and code and ui_agent.source_ok(code):
        report=check(code,event,until)
        issue=report['issue']
        if report['ok'] and not issue:
            prepared=report.get('prepared',code)
            if prepared==code or (ui_agent.source_ok(prepared) and loop_feedback.equivalent(code,prepared,until)):
                return prepared,''
            issue='REQUIRES_SOURCE_CHANGE'
    hints=loop_feedback.syntax(issue or '',code)
    return None,((issue or 'MDX_SOURCE')+'\n'+'\n'.join(hints)).strip()[:1500]


@dataclass(frozen=True)
class Revision:
    number: int = 0
    mdx: str = field(default='',repr=False)
    code: str = field(default='',repr=False)


class DesktopSession:
    """No task labels or expected results are used as routing inputs.

    Serialize callers against the last *committed* version. The publisher must
    atomically verify its expected host source and return the Android receipt.
    """
    def __init__(self, author, tune, check, initial=None):
        self.author,self.tune,self.check=author,tune,check
        self.head=initial or Revision()
        self.writer=Lock()

    def dispatch(self, voice, publish, trace, *, current=lambda:True):
        if not voice.done or not voice.ended or not voice.audible:
            raise ValueError('MISSING_SKYDIVE_RECEIPT')
        request=voice.take(timeout=0)
        def active():
            voice.require_live()
            return current()

        with self.writer:
            return self._change(request,publish,trace,active)

    def _change(self, request, publish, trace, current):
        base=self.head
        name,reason=route(request,base.mdx)
        trace.update(route=name,reason=reason,base=digest(base.mdx),version=base.number,
                     dispatched_ns=ns(),calls=[])
        # At most two local patch attempts, then hand off once to the author.
        # A new document gets at most one correction of its own rejected draft.
        plan=[name,name]+(['agy'] if name!='agy' else [])
        issue=''
        draft=base.mdx
        for backend in plan:
            if not current():
                raise RuntimeError('SUPERSEDED')
            row=dict(backend=backend,start_ns=ns())
            trace['calls'].append(row)
            try:
                fn=self.author if backend=='agy' else self.tune
                doc,metrics=fn(request,current=draft if backend=='agy' else base.mdx,
                               issue=issue,deadline=monotonic()+(150 if backend=='agy' else 25))
                row.update(end_ns=ns())
                row['metrics']={k:v for k,v in metrics.items() if k in {
                    'ms','calls','model_ms','usage','warm_connection','touched_lines','request_ns',
                    'completion_ns','first_code_ns','device_ms','adb_ms','wall_ms','engine_ms'}}
            except (RuntimeError,TimeoutError,ValueError,OSError) as exc:
                issue=str(exc) if re.fullmatch('[A-Z0-9_]{1,90}',str(exc)) else type(exc).__name__
                row.update(end_ns=ns(),failure=issue)
                if backend=='agy' or issue.startswith('CEREBRAS_'):
                    raise RuntimeError(issue) from None
                continue
            if not current():
                raise RuntimeError('SUPERSEDED')
            if not doc or doc==base.mdx:
                code,issue=None,'NO_CHANGE'
            else:
                code,issue=validate(doc,self.check,monotonic()+15)
            if code and code==base.code:
                code,issue=None,'NO_RUNTIME_CHANGE'
            row.update(check_ns=ns(),accepted=bool(code))
            if not code:
                row['failure']=issue.splitlines()[0][:160]
                if backend=='agy' and ui_agent.source_ok(doc):
                    draft=doc
                continue
            if not current():
                raise RuntimeError('SUPERSEDED')
            next_rev=Revision(base.number+1,doc,code)
            receipt=publish(base,next_rev)
            if not receipt or receipt.get('status')!='COMMITTED' or receipt.get('outcome')!='cut':
                raise RuntimeError('UNCONFIRMED_PUBLICATION')
            self.head=next_rev
            trace.update(published_by=backend,version=next_rev.number,mdx_sha=digest(doc),
                         checked_sha=digest(code))
            return receipt
        raise RuntimeError('NO_VALID_REVISION')
