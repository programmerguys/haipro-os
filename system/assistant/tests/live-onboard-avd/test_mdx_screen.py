"""Exercise the first-run MDX adapter without a provider, device or live workspace."""
import json
import os
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import time
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

import flow
import mdx_screen

sys.path.insert(0, str(flow.HERE.parent / 'live-voice-edit'))
import ui_agent


SETUP = '''<Canvas top={props.topInset} bottom={props.bottomInset}>
  <Ink>你今天想先做哪件事？</Ink>
  <Action label="写下灵感" onPress={() => props.save({...props.state, lastAnswer: {question:"你今天想先做哪件事？", answer:"写下灵感"}})} />
  <Action label="稍后设置" onPress={() => props.enter()} />
</Canvas>'''
HOME = '''<Canvas top={props.topInset} bottom={props.bottomInset}>
  <props.Wallpaper />
  <Now />
  <Action label="应用" onPress={() => props.openAllApps()} />
</Canvas>'''


WITH_HOOK = """import {useState} from 'react'

export function Counter() {
  const [count, setCount] = useState(0)
  return <Action label={String(count)} onPress={() => setCount(count + 1)} />
}

<Canvas top={props.topInset} bottom={props.bottomInset}>

# 我的记录

仅在**本次**使用中计数。

<Counter />
<Action label="全部应用" onPress={() => props.openAllApps()} />
</Canvas>"""


def event(home=False):
    if not home:
        return flow.event_for({})
    return flow.event_for({'answers':[{'question':'写什么','answer':'故事'}],
                           'desktopRequested': True})


class MDXScreenTests(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.work = Path(tmp.name)

    def test_prompt_targets_and_output_contracts(self):
        for kind in ('initialize','answered','revised','desktop'):
            home = kind == 'desktop'
            evt = dict(event(home), event=kind)
            p = flow.screen_prompt(evt, mdx=True)
            self.assertIn('全屏 MDX', p)
            self.assertIn('DesktopProps' if home else 'OnboardProps', p)
            self.assertNotIn('OnboardProps' if home else 'DesktopProps', p)
            self.assertIn('props.openAllApps' if home else 'props.enter', p)
            self.assertNotIn('props.enter' if home else 'props.openAllApps', p)
            self.assertNotIn('No Markdown', p)
            self.assertNotIn('仅返回完整的 Onboard.tsx', p)
            self.assertNotIn('全屏 MDX', flow.screen_prompt(evt))
            self.assertNotIn('故事', p)

    def test_both_targets_compiled_via_stdin(self):
        for home, target in ((True,'home'),(False,'onboarding')):
            with patch.object(mdx_screen.subprocess, 'run',
                              return_value=SimpleNamespace(returncode=0,stdout='tsx')) as run:
                source, issue = mdx_screen.compile_screen('private text',event(home),time.monotonic()+10)
                self.assertEqual((source,issue),('tsx',''))
                self.assertEqual(run.call_args.args[0], ['node',str(mdx_screen.COMPILER),target])
                self.assertEqual(run.call_args.kwargs['input'],'private text')

    def test_fail_closed_and_budget(self):
        args = ('mdx',event(),time.monotonic()+1)
        with patch.object(mdx_screen.subprocess,'run') as run:
            run.return_value=SimpleNamespace(returncode=1,stderr='MDX_PARSE L2:1\n')
            self.assertEqual(mdx_screen.compile_screen(*args),(None,'MDX_PARSE L2:1'))
            run.return_value.stderr='MDX_PARSE L2:1 private text'
            with self.assertRaisesRegex(RuntimeError,'^MDX_COMPILER_UNAVAILABLE$'):
                mdx_screen.compile_screen(*args)
            run.side_effect = subprocess.TimeoutExpired('node',1)
            with self.assertRaises(TimeoutError):
                mdx_screen.compile_screen(*args)
            with self.assertRaises(TimeoutError):
                mdx_screen.compile_screen('mdx',event(),0)
            self.assertEqual(run.call_count,3)

    def test_local_correction_edits_mdx_and_delivers_checked_tsx(self):
        compiler = Mock(side_effect=[(None,'MDX_PARSE L1:3'),('compiled','')])
        checker = Mock(return_value=dict(ok=True,issue='',prepared='normalized'))
        editor = flow.ScreenEditor(ui_agent, Mock(), checker, mdx=mdx_screen.MDXModel(ui_agent,None))
        with patch.object(mdx_screen, 'compile_screen',compiler), \
             patch.object(ui_agent.provider,'generate_screen',return_value=('```mdx\n'+HOME+'\n```',{})), \
             patch.object(ui_agent.provider,'complete',
                          return_value=(json.dumps({'edits':[{'find':'<Now />','replace':'<Now date />'}]}),{})) as edit:
            result=editor.run(event(True), work=self.work, is_current=lambda:True)
        self.assertEqual(result.source,'normalized')
        self.assertEqual(len(result.rounds),2)
        self.assertIn(HOME,edit.call_args.args[1]['messages'][-1]['content'])
        self.assertIn('<Now date />',compiler.call_args.args[0])
        self.assertEqual(checker.call_args.args[0],'compiled')
        self.assertEqual(list(self.work.iterdir()),[])

    def test_tsx_diagnostic_positions_cannot_target_an_unrelated_mdx_line(self):
        checker=Mock(side_effect=[dict(ok=False,issue='TS2322 L8:6 内部属性不匹配 [jsx:7-9]'),
                                  dict(ok=True,issue='')])
        editor=flow.ScreenEditor(ui_agent,Mock(),checker,mdx=mdx_screen.MDXModel(ui_agent,None))
        with patch.object(mdx_screen,'compile_screen',side_effect=[('invalid',''),('valid','')]), \
             patch.object(ui_agent.provider,'generate_screen',return_value=(HOME,{})), \
             patch.object(ui_agent.provider,'complete',
                          return_value=(json.dumps({'edits':[{'find':'<Now />','replace':'<Now date />'}]}),{})) as edit:
            result=editor.run(event(True),work=self.work,is_current=lambda:True)
        message = edit.call_args.args[1]['messages'][-1]['content']
        self.assertIn('TS2322',message)
        self.assertNotIn('L8:6',message)
        self.assertNotIn('[jsx:',message)
        self.assertEqual(result.source,'valid')

    def test_expired_request_never_enters_checker(self):
        stale = Mock(return_value=True)
        checker = Mock()
        def compile_then_expire(*_):
            stale.return_value=False
            return 'tsx',''
        with patch.object(mdx_screen,'compile_screen',side_effect=compile_then_expire), \
             patch.object(ui_agent.provider,'generate_screen',return_value=(SETUP,{})):
            editor=flow.ScreenEditor(ui_agent,Mock(),checker,mdx=mdx_screen.MDXModel(ui_agent,None))
            result=editor.run(event(),work=self.work,is_current=stale)
        self.assertEqual((result.stop,result.source),('superseded',None))
        checker.assert_not_called()

    def test_existing_tsx_and_explicit_tsx_stay_on_their_own_path(self):
        runtime, model, checker, mdx = Mock(), Mock(), Mock(), Mock()
        editor=flow.ScreenEditor(runtime, model, checker, mdx=mdx)
        editor.run(event(True),work=self.work,is_current=lambda:True,existing='code',request='再大些')
        mdx.run.assert_not_called()
        self.assertEqual(runtime.run.call_args.kwargs['existing'],'code')
        self.assertNotIn('全屏 MDX',runtime.run.call_args.args[1])
        for fmt in ('mdx','tsx'):
            fd,w=os.pipe()
            with os.fdopen(w,'wb') as stream:
                stream.write(b'test\n')
            with flow.edit_session('gpt-oss-120b',fd,source_format=fmt) as editor:
                self.assertEqual(editor.mdx is not None, fmt=='mdx')

    def test_real_mdx_compiler_and_types_without_model_or_device(self):
        # Use the same CLI and resident checker as a live first boot.
        fd,w=os.pipe()
        with os.fdopen(w,'wb') as stream:
            stream.write(b'test\n')
        with flow.edit_session('gpt-oss-120b',fd) as editor, \
             patch.object(ui_agent.provider, 'complete',side_effect=AssertionError('unexpected model request')):
            for home, doc in ((False,SETUP),(True,HOME),(True,WITH_HOOK)):
                with patch.object(ui_agent.provider,'generate_screen',return_value=(doc,{})):
                    result=editor.run(event(home),work=self.work,is_current=lambda:True)
                self.assertEqual(result.stop,'accepted',result.rounds)
                self.assertIn('export default',result.source)
                self.assertIn('DesktopProps' if home else 'OnboardProps',result.source)
                self.assertEqual(len(result.rounds),1)
                if doc == WITH_HOOK:
                    self.assertIn('export function Counter',result.source)
                    self.assertIn('<Ink weight="bold"',result.source)
                    self.assertIn('useState(0)',result.source)
                if home:
                    self.assertIn('Desktop.ownsCanvas = true',result.source)

    def test_compiler_rejects_a_second_entry_or_incomplete_tag(self):
        for bad in ['export default function Home() {}\n\n# 重复入口', '<Stack>']:
            doc, issue = mdx_screen.compile_screen(bad,event(True),time.monotonic()+10)
            self.assertIsNone(doc)
            self.assertRegex(issue,r'^MDX_(PARSE|CONTRACT)')


if __name__=='__main__':
    unittest.main()
