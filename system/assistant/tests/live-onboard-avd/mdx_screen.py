"""GPT OSS authors MDX. The existing Home/Onboarding publisher only sees checked TSX."""
import json
from pathlib import Path
import re
import subprocess
import time

COMPILER = Path(__file__).resolve().parents[3] / 'agent-app/scripts/live-mdx.mjs'


def compile_screen(source, event, deadline):
    """Compile in a child process. Never evaluate model code or surface raw stderr."""
    target = 'home' if event['event'] == 'desktop' else 'onboarding'
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise TimeoutError()
    try:
        proc = subprocess.run(['node', str(COMPILER), target], input=source,
                              encoding='utf-8', capture_output=True, timeout=remaining)
    except subprocess.TimeoutExpired:
        raise TimeoutError() from None
    if proc.returncode == 0 and proc.stdout.strip():
        return proc.stdout, ''
    issue = proc.stderr.strip()
    if issue.startswith('MDX_QUALITY ') and len(issue)<800:
        return None,issue
    if not re.fullmatch(r'MDX_[A-Z_]{1,40}(?: L\d{1,6}:\d{1,6})?', issue):
        raise RuntimeError('MDX_COMPILER_UNAVAILABLE')
    return None, issue


class MDXModel:
    """Use the ordinary budget, provider, exact edits and stale-revision checks."""
    def __init__(self, runtime, key):
        self.runtime = runtime
        self._key = key

    def loop_home(self, event, checker, *, current, observe=None, channel=None):
        from agent_loop import run
        return run(self.runtime, self._key, event, checker, current=current, observe=observe, channel=channel)

    def single_home(self,event,checker,*,current,observe=None,channel=None):
        from single_pass import attempt
        return attempt(self.runtime,self._key,event,checker,current=current,observe=observe,channel=channel)

    def reviewed_home(self, event, prompt, checker, *, current, work, observe=None):
        from design_review import checked_home
        return checked_home(self.runtime,self._key,event,prompt,checker,current=current,work=work,observe=observe)

    def draft(self, event, prompt, deadline):
        text, _ = self.runtime.provider.generate_screen(
            self._key, event, prompt, deadline=deadline)
        if text.startswith('```mdx\n') and text.endswith('```'):
            text = text[7:-3].strip()
        return text

    def edit(self, event, prompt, current, problem, deadline):
        # The unmodified TSX editor's draft and repair instructions specify full TSX.
        # Keep edits on the original MDX, including during an indexed retry.
        runtime = self.runtime
        indexed = problem.startswith(runtime.INDEXED)
        if indexed:
            current = '\n'.join(f'@L{i}|{line}' for i,line in enumerate(current.split('\n'),1))
            problem = problem[len(runtime.INDEXED):]
        edit = runtime.INDEXED_PROMPT if indexed else runtime.EDIT
        task = json.dumps(event, ensure_ascii=False) + '\nCurrent MDX:\n' + current
        task += '\nCorrect this issue in the MDX source:\n' + problem[:3800]
        provider = runtime.provider
        return provider.complete(self._key, {
            'model': provider.MODEL, 'stream': True, 'reasoning_effort': 'low',
            'reasoning_format': 'hidden', 'max_completion_tokens': 3000, 'temperature': 0.1,
            'response_format': provider.SCHEMA,
            'messages': [{'role':'system','content':prompt+'\n'+edit.replace('TSX', 'MDX')},
                         {'role':'user','content':task}],
        }, deadline=deadline)[0]

    def run(self, event, prompt, checker, work, *, current, request, observe, review):
        approved = {}

        def preflight(source, evt, deadline):
            tsx, issue = compile_screen(source, evt, deadline)
            if issue:
                return dict(ok=False, issue=issue)
            if not current():
                raise self.runtime.Superseded()
            if not self.runtime.source_ok(tsx):
                return dict(ok=False, issue='MDX_SIZE')
            feedback = checker(tsx, evt, deadline)
            if not feedback['ok']:
                # A TSX line number points into generated code. It must never
                # target a different MDX line when the editor resolves @D handles.
                issue = re.sub(r' L\d+(?::\d+)?|\[jsx:\d+-\d+\]', '', feedback['issue'])
                if 'TS2304' in issue:
                    issue += ' Use literal event facts. Only props, ui, built-in and explicitly declared names exist.'
                if 'TS7006' in issue:
                    issue += ' Prefer typed array.map parameters inferred from the array or simple parameter defaults.'
                if 'TS2345' in issue or 'TS2322' in issue:
                    issue += ' Check exact binding types. Use an inferred number, boolean or string rather than unknown.'
                return dict(ok=False, issue=issue)
            accepted = feedback.get('prepared', tsx)
            if not self.runtime.source_ok(accepted):
                return dict(ok=False, issue='MDX_SIZE')
            approved[source] = accepted
            return dict(ok=True, issue='')

        result = self.runtime.run(
            event, prompt, self, preflight, work, current=current, request=request,
            observe=observe, review=(lambda source: review(approved[source])) if review else None)
        if result.source is not None:
            result.source = approved[result.source]
        return result
