from pathlib import Path
from unittest import TestCase
from unittest.mock import Mock,patch
import tempfile,sys

import flow
sys.path.insert(0,str(Path(__file__).resolve().parent.parent/'live-voice-edit'))
import ui_agent
import design_review
import mdx_screen


class Review(TestCase):
    def run_editor(self,editor,current=lambda:True):
        with tempfile.TemporaryDirectory() as out:
            return editor.run(dict(event='desktop',context={},answers=[dict(answer='test')]),
                              work=Path(out),is_current=current)

    def editor(self):
        checker=Mock(return_value={'ok':True,'issue':''})
        return flow.ScreenEditor(ui_agent,Mock(),checker,
                 mdx=mdx_screen.MDXModel(ui_agent,None),quality='reviewed')

    def test_independent_pass_even_if_first_compiles(self):
        editor=self.editor()
        with patch.object(mdx_screen.MDXModel,'draft',return_value='draft'), \
             patch.object(mdx_screen,'compile_screen',side_effect=[('first',''),('final','')]), \
             patch.object(design_review,'review',return_value='revision') as reviewer:
            result=self.run_editor(editor)
        self.assertEqual(result.source,'final')
        self.assertEqual(reviewer.call_args.args[1],'draft')
        self.assertEqual([row['action'] for row in result.rounds],['draft','design'])

    def test_repair_does_not_ship_a_known_bad_candidate(self):
        editor=self.editor()
        with patch.object(mdx_screen.MDXModel,'draft',return_value='draft'), \
             patch.object(mdx_screen,'compile_screen',return_value=(None,'MDX_PARSE')), \
             patch.object(design_review,'review',return_value='revision') as reviewer:
            result=self.run_editor(editor)
        self.assertEqual(result.stop,'review_failed')
        self.assertEqual(reviewer.call_count,2)
        self.assertIsNone(result.source)

    def test_cancelled_before_review(self):
        editor=self.editor()
        with patch.object(mdx_screen.MDXModel,'draft') as generate:
            result=self.run_editor(editor,lambda:False)
        self.assertEqual(result.stop,'superseded')
        generate.assert_not_called()

    def test_review_timeout_does_not_install_unreviewed_draft(self):
        editor=self.editor()
        with patch.object(mdx_screen.MDXModel,'draft',return_value='draft'), \
             patch.object(mdx_screen,'compile_screen',return_value=('first','')), \
             patch.object(design_review,'review',side_effect=TimeoutError('DESIGN_REVIEW_TIMEOUT')):
            result=self.run_editor(editor)
        self.assertEqual(result.stop,'unavailable')
        self.assertIsNone(result.source)

    def test_unrecognized_quality_does_not_run(self):
        with self.assertRaises(ValueError),flow.edit_session('gpt-oss-120b',quality='mystery'):
            self.fail('unexpected editor')

