"""Generate one HaiPro OS root as MDX and validated native TSX. No deployment."""
import json
import math
from pathlib import Path
import re
import subprocess
import time

import cerebras_patch as provider
from os_design import design_for, read

APP = Path(__file__).resolve().parents[3] / 'agent-app'
COMPILER = APP / 'scripts/live-mdx.mjs'
CONTRACT = APP / 'src/livemdx/contract.ts'
TARGETS = {'controls':'ControlsProps', 'lock':'LockProps', 'application':'SysAppsProps',
           'assistant':'ChatProps', 'minusone':'MinusOneProps'}

# The interface is read from its owner. Only describe the nested types and
# host behavior that cannot be inferred from a single interface declaration.
NOTES = {
    'controls': """Host already applied topInset. Keep close reachable. tiles entries have key,
label, on (boolean or null), pending, status (localized string). toggle(tile.key) returns
{ok,status}. LevelId is brightness, media or ring. Level values are 0 to 1 or null.
state.battery is null or {level,charging}. Notification rows have key, appLabel, title,
text (nullable), openable, clearable, replyable. Use real host callbacks on user action.""",
    'lock': """The lock canvas is read-only. The system owns touch, unlock, authentication and
insets. Display actual props.time and props.date. status has agent, headline and todos
(list of {title,due}). Prefer agentLabel and a count for sensitive data. Use tokens.page,
tokens.ink, tokens.secondary or tokens.accent for colors. Respect tokens.reduceMotion.""",
    'application': """SysApp is a string, one of clock, calc, files or settings. Use props.app,
props.apps.map and props.go(app) for navigation. Localized names are props.text.tab_clock,
tab_calc, tab_files, tab_settings. Render {props.activeTool} directly as a React node
with room to operate. Insets are applied. Colors include tokens.page, ink, surface and accent.""",
    'assistant': """Inherited fields include draft:string, loading:boolean, busy:boolean,
draftReady?:boolean, error?:string, onDraftChange(text), onSend(), onStop(), onCreateThread().
{props.stockChat} is a React node. Preserve draft and conversation. onCollapse() minimizes
the assistant. onSendPrompt(text) is a real send operation, only after explicit user action.""",
    'minusone': """Inherited fields are status ('ready', 'loading' or 'error') and updates.
Each update has id, app, summary, label, detail, value (strings), pinned (boolean) and
createdAt (number or null). change(op,id) takes pin, unpin, remove, restore or retry.
Honor canChange, preserve scrollProps and listRef on ScrollView. today, before and after
are React nodes. Render them as {props.today}, {props.before}, {props.after} as appropriate."""
}

def prompt_for(surface):
    if surface not in TARGETS:
        raise ValueError('UNKNOWN_MDX_SURFACE')
    name = TARGETS[surface]
    match = re.search(r'^export interface '+name+r'\b[^\n]*\{\n.*?^\}', CONTRACT.read_text(), re.M|re.S)
    if not match:
        raise RuntimeError('MDX_CONTRACT_NOT_FOUND')
    mdx = read('mdx.md').split('### Home\n',1)[0]
    # Home and onboarding receive both inset props. The other hosts either
    # apply the edges themselves or expose only a top edge to the program.
    mdx = mdx.replace('props.bottomInset', '0')
    if surface != 'minusone':
        mdx = mdx.replace('props.topInset', '0')
    return '\n\n'.join([design_for(surface), mdx, NOTES[surface],
        'The following read-only reference defines props for this screen. Do not output the type declaration.',
        match.group(), """Return only the MDX document. This surface has its own props, not Home or onboarding props.
Use actual OS services as needed. Use the exact property names declared above on props. If an inset
is absent, the host handles it. If using Canvas, supply numeric top and bottom (0 for
host-handled edges). Markdown text, native JSX, plain JavaScript expressions and imports
are supported. Use curly braces for dynamic values. Prefer inline event handlers and maps
with inferred types. React hooks belong inside exported helper components. No TypeScript
annotations in MDX, no export default, no code fences. Choose any composition.
Directly output one complete MDX tree. Prefer concise JSX and short inline JS expressions.
Do not declare bare statements, variables, unbound components, TypeScript types or top-level functions.
Place each block tag on its own line. Use Ink for strings, or Markdown headings surrounded by blank lines.
Built-in JSX aliases need no imports. Row and Stack take gap, align="center"|"start"|"end"|"stretch",
spread (boolean), grow and RN style. Ink accepts size (number), weight="regular"|"medium"|"bold",
color and style. Action takes label and onPress; use inline functions with the real host.
No comments or headings outside the document."""])

def check(surface, source, deadline):
    if surface not in TARGETS:
        raise ValueError('UNKNOWN_MDX_SURFACE')
    remaining = deadline-time.monotonic()
    if remaining <= 0:
        raise TimeoutError('MDX_DEADLINE')
    try:
        p = subprocess.run(['node', str(COMPILER), surface, '--check'], input=source,
                           encoding='utf-8', capture_output=True, timeout=remaining)
    except subprocess.TimeoutExpired:
        raise TimeoutError('MDX_DEADLINE') from None
    if not p.returncode and p.stdout.strip():
        return p.stdout, ''
    diagnostic = p.stderr.strip()
    sig = r'TS\d{3,6}(?: L\d+:\d+)?(?: [a-zA-Z_$][\w$]{0,43})?'
    if diagnostic.startswith('MDX_QUALITY ') and len(diagnostic)<800:
        return None,diagnostic
    if (diagnostic in {'MDX_TYPECHECK','MDX_CONFIG','MDX_UNBOUND','MDX_TARGET'}
            or not re.fullmatch(r'MDX_[A-Z_]{1,40}(?: L\d+:\d+)?|'+sig+r'(?: / '+sig+r'){0,3}', diagnostic)):
        raise RuntimeError('MDX_CHECK_UNAVAILABLE')
    return None, diagnostic

def generate(key, surface, request, *, max_calls=3, seconds=60, channel=None):
    """Return an in-memory {surface, mdx, tsx, rounds} for a separate signer."""
    if (not isinstance(request,str) or not request.strip() or type(max_calls) is not int
            or not 1<=max_calls<=3 or not math.isfinite(seconds) or seconds<=0):
        raise ValueError('INVALID_MDX_REQUEST')
    guide = prompt_for(surface)
    if not COMPILER.is_file():
        raise RuntimeError('MDX_COMPILER_MISSING')
    deadline = time.monotonic()+seconds
    rounds, seen = [], set()
    instructions = [{'role':'system','content':guide}, {'role':'user','content':request}]
    messages = instructions
    for _ in range(max_calls):
        start = time.monotonic()
        if start >= deadline:
            raise TimeoutError('MDX_DEADLINE')
        raw, _metrics = provider.complete(key, {
            'model':provider.MODEL, 'stream':True, 'reasoning_effort':'medium',
            'reasoning_format':'hidden', 'temperature':0.18, 'max_completion_tokens':5500,
            'messages':messages,
        }, deadline=deadline, channel=channel)
        received = time.monotonic()
        mdx = raw.strip()
        if mdx.startswith(('```mdx\n','```jsx\n','```\n')) and mdx.endswith('```'):
            mdx = mdx.split('\n', 1)[1][:-3].strip()
        if mdx in seen:
            raise RuntimeError('MDX_NO_PROGRESS')
        seen.add(mdx)
        tsx, diagnostic = check(surface,mdx,deadline)
        done = time.monotonic()
        if done >= deadline:
            raise TimeoutError('MDX_DEADLINE')
        rounds.append(dict(model_ms=round((received-start)*1000), check_ms=round((done-received)*1000),
                           accepted=not diagnostic, diagnostics=re.findall(r'MDX_[A-Z_]+|TS\d+',diagnostic)))
        if tsx is not None:
            return dict(surface=surface, mdx=mdx, tsx=tsx, rounds=rounds)
        messages = instructions + [
            {'role':'assistant','content':mdx},
            {'role':'user','content':'Fix only the reported issue. Preserve working behavior. Return the complete corrected MDX. '
             'TS locations refer to the compiled module. Check the actual props above. '+diagnostic}]
    raise RuntimeError('MDX_REJECTED_'+rounds[-1]['diagnostics'][0])
