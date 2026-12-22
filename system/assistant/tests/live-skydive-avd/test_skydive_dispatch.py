"""Exercise the real dispatcher and Skydive voice events, without external I/O."""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import sys
from threading import Event
import unittest
from unittest.mock import Mock, call, patch

for module in ('live-voice-edit', 'live-onboard-avd'):
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent / module))

import skydive_dispatch as dispatch


MDX = '<Canvas><Ink>光线</Ink></Canvas>'
SECOND = MDX.replace('光线', '晨曦')
THIRD = SECOND.replace('Ink>', 'Ink size={20}>', 1)
OSS = 'gpt-oss-120b'


def voice(text, *, omit=()):
    v = dispatch.early.Voice(True)
    for kind in ('RTC_AUDIO', 'SPEECH_END', 'RTC_AUDIO_END', 'PANEL_RECEIVED', 'PANEL', 'DONE'):
        if kind not in omit:
            v.emit({'type': kind, 'text': text if kind == 'PANEL' else ''})
    return v


def revision(number, text):
    return dispatch.Revision(number, text, 'compiled:' + text)


def committed():
    return {'status': 'COMMITTED', 'outcome': 'cut'}


class DispatchTests(unittest.TestCase):
    def setUp(self):
        self.author = Mock(return_value=(MDX, {'model_ms': 12, 'private': 'redact this'}))
        self.tune = Mock(return_value=(SECOND, {'model_ms': 2}))
        self.check = Mock(return_value={'ok': True, 'issue': ''})
        self.publish = Mock(return_value=committed())
        self.base = revision(7, MDX)
        self.session = dispatch.DesktopSession(self.author, self.tune, self.check, self.base)
        compiler = patch.object(dispatch.mdx_screen, 'compile_screen',
                                side_effect=lambda doc, event, until: ('compiled:' + doc, ''))
        self.compile = compiler.start()
        self.addCleanup(compiler.stop)

    def submit(self, request, **kwargs):
        trace = {}
        receipt = self.session.dispatch(voice(request), self.publish, trace, **kwargs)
        self.assertEqual(receipt, committed())
        return trace

    def test_empty_home_always_uses_author_then_edits_latest_committed_mdx(self):
        self.session = dispatch.DesktopSession(self.author, self.tune, self.check)
        self.tune.side_effect = [(SECOND, {}), (THIRD, {})]
        first = self.submit('主屏标题显示光线')
        second = self.submit('标题换成晨曦')
        third = self.submit('字号调高到20')
        self.assertEqual((first['route'], first['reason']), ('agy', 'new_document'))
        self.assertEqual((second['route'], third['route']), (OSS, OSS))
        self.assertNotIn('redact this', str(first))
        self.assertEqual(first['calls'][0]['metrics']['model_ms'], 12)
        self.assertEqual(self.author.call_args.kwargs['current'], '')
        self.assertEqual([c.kwargs['current'] for c in self.tune.call_args_list], [MDX, SECOND])
        self.assertEqual(first['mdx_sha'], second['base'])
        self.assertEqual(second['mdx_sha'], third['base'])
        self.assertEqual(third['checked_sha'], dispatch.digest(self.session.head.code))
        a, b, c = revision(1, MDX), revision(2, SECOND), revision(3, THIRD)
        self.assertEqual(self.publish.call_args_list, [call(dispatch.Revision(), a), call(a, b), call(b, c)])
        self.assertEqual(self.session.head, c)

    def test_structural_request_takes_priority_over_local_properties(self):
        self.author.return_value = THIRD, {}
        trace = self.submit('重新设计整个桌面，标题颜色仍是蓝色')
        self.assertEqual((trace['published_by'], trace['reason']), ('agy', 'structural'))
        self.assertEqual(self.author.call_args.kwargs['current'], MDX)
        self.tune.assert_not_called()
        self.assertEqual(dispatch.route('Add a widget and rename its title', MDX), ('agy', 'structural'))
        self.assertEqual(dispatch.route('来点特别的', MDX), ('agy', 'uncertain'))
        self.assertEqual(dispatch.route('取消按钮的文字改成返回', MDX), (OSS, 'local'))

    def test_cancelled_missing_audio_or_nonfinal_requests_do_not_dispatch(self):
        for missing in ('RTC_AUDIO', 'SPEECH_END', 'DONE'):
            with self.subTest(missing=missing), self.assertRaisesRegex(ValueError, 'MISSING_SKYDIVE_RECEIPT'):
                self.session.dispatch(voice('换个标题', omit={missing}), self.publish, {})
        for request in ('取消刚才的请求', '算了。', 'STOP!'):
            with self.subTest(request=request), self.assertRaisesRegex(ValueError, 'NO_FINAL_REQUEST'):
                self.submit(request)
        with self.assertRaisesRegex(RuntimeError, 'NO_PANEL'):
            self.session.dispatch(voice('', omit={'PANEL'}), self.publish, {})
        cancelled = voice('把标题改成晨曦')
        cancelled.emit({'type': 'CANCELLED'})
        with self.assertRaisesRegex(RuntimeError, 'VOICE_CANCELLED'):
            self.session.dispatch(cancelled, self.publish, {})
        self.author.assert_not_called()
        self.tune.assert_not_called()
        self.publish.assert_not_called()
        self.assertIs(self.session.head, self.base)

    def test_local_failure_retries_from_original_then_escalates_only_once(self):
        self.tune.side_effect = [RuntimeError('OSS_INVALID_ANCHOR'), (SECOND, {})]
        self.check.side_effect = [{'ok': False, 'issue': 'TS2322'}, {'ok': True, 'issue': ''}]
        self.author.return_value = THIRD, {}
        trace = self.submit('把标题改成晨曦')
        self.assertEqual([r['backend'] for r in trace['calls']], [OSS, OSS, 'agy'])
        self.assertEqual((trace['route'], trace['published_by']), (OSS, 'agy'))
        self.assertEqual(self.tune.call_args_list[1].kwargs['issue'], 'OSS_INVALID_ANCHOR')
        for c in [*self.tune.call_args_list, self.author.call_args]:
            self.assertEqual(c.args[0], '把标题改成晨曦')
            self.assertEqual(c.kwargs['current'], MDX)
        self.assertIn('TS2322', self.author.call_args.kwargs['issue'])
        self.publish.assert_called_once_with(self.base, revision(8, THIRD))

    def test_author_correction_only_uses_its_own_rejected_draft(self):
        self.author.side_effect = [(SECOND, {}), (THIRD, {})]
        self.compile.side_effect = [(None, 'MDX_PARSE'), ('compiled:' + THIRD, '')]
        trace = self.submit('重做这个桌面')
        retry = self.author.call_args_list[1]
        self.assertEqual(retry.kwargs['current'], SECOND)
        self.assertIn('MDX_PARSE', retry.kwargs['issue'])
        self.assertEqual([r['accepted'] for r in trace['calls']], [False, True])
        self.publish.assert_called_once_with(self.base, revision(8, THIRD))

    def test_no_runtime_change_retries_before_upgrade(self):
        # Different MDX, identical compiled JavaScript. Never publish the no-op.
        for upgrade in (False, True):
            with self.subTest(upgrade=upgrade):
                self.author.reset_mock()
                self.tune.reset_mock()
                self.publish.reset_mock()
                self.session = dispatch.DesktopSession(self.author, self.tune, self.check, self.base)
                self.tune.side_effect = [(MDX + ' ', {}), (MDX + '  ' if upgrade else THIRD, {})]
                self.author.return_value = THIRD, {}
                no_op = (self.base.code, '')
                self.compile.side_effect = [no_op] * (2 if upgrade else 1) + [('compiled:' + THIRD, '')]
                trace = self.submit('字号加大')
                self.assertEqual(self.tune.call_count, 2)
                self.assertEqual(self.tune.call_args.kwargs['issue'], 'NO_RUNTIME_CHANGE')
                self.assertEqual(self.tune.call_args.kwargs['current'], MDX)
                self.assertEqual(trace['calls'][0]['failure'], 'NO_RUNTIME_CHANGE')
                self.assertEqual(trace['published_by'], 'agy' if upgrade else OSS)
                self.assertEqual(self.author.call_count, int(upgrade))
                if upgrade:
                    self.assertEqual(self.author.call_args.kwargs['issue'], 'NO_RUNTIME_CHANGE')
                    self.assertEqual(self.author.call_args.kwargs['current'], MDX)
                self.publish.assert_called_once_with(self.base, revision(8, THIRD))

    def test_cancelled_voice_during_edit_or_preflight_cannot_publish(self):
        for stage in ('model', 'validation'):
            with self.subTest(stage=stage):
                live = voice('字号加大')

                def tune(*args, **kwargs):
                    if stage == 'model':
                        live.emit({'type': 'CANCELLED'})
                    return SECOND, {}

                def check(*args):
                    live.emit({'type': 'CANCELLED'})
                    return {'ok': True, 'issue': ''}

                self.tune.side_effect = tune
                self.check.side_effect = check
                self.check.reset_mock()
                with self.assertRaisesRegex(RuntimeError, 'VOICE_CANCELLED'):
                    self.session.dispatch(live, self.publish, {})
                self.assertEqual(self.check.call_count, int(stage == 'validation'))
                self.assertIs(self.session.head, self.base)
                self.publish.assert_not_called()
                self.author.assert_not_called()

    def test_all_attempts_rejected_or_rate_limited_keep_head(self):
        self.tune.return_value = MDX, {}
        with self.assertRaisesRegex(RuntimeError, 'NO_VALID_REVISION'):
            self.submit('把标题改成晨曦')
        self.assertEqual(self.tune.call_count, 2)
        self.author.assert_called_once()
        self.tune.reset_mock()
        self.author.reset_mock()
        self.tune.side_effect = RuntimeError('CEREBRAS_429')
        with self.assertRaisesRegex(RuntimeError, 'CEREBRAS_429'):
            self.submit('改下字号')
        self.tune.assert_called_once()
        self.author.assert_not_called()
        self.publish.assert_not_called()
        self.assertIs(self.session.head, self.base)

    def test_no_commit_without_confirmed_publication(self):
        for failure in (None, {'status': 'ROLLED_BACK', 'outcome': 'cut'},
                        {'status': 'COMMITTED', 'outcome': 'rollback'}, RuntimeError('FAILED_CUT')):
            self.publish.side_effect = [failure]
            with self.subTest(failure=failure), self.assertRaisesRegex(RuntimeError,
                    'FAILED_CUT|UNCONFIRMED_PUBLICATION'):
                self.submit('换个标题')
            self.assertIs(self.session.head, self.base)
        self.publish.side_effect = None
        self.submit('修改字体')
        self.assertEqual(self.tune.call_args.kwargs['current'], MDX)
        self.assertEqual(self.session.head, revision(8, SECOND))

    def test_superseded_before_during_or_after_validation(self):
        for when in ('before', 'model', 'check'):
            expired = Event()
            if when == 'before':
                expired.set()
            def tune(*args, **kwargs):
                if when == 'model':
                    expired.set()
                return SECOND, {}

            def check(*args):
                if when == 'check':
                    expired.set()
                return {'ok': True, 'issue': ''}

            self.tune.side_effect = tune
            self.check.side_effect = check
            self.tune.reset_mock()
            self.check.reset_mock()
            with self.subTest(when=when), self.assertRaisesRegex(RuntimeError, 'SUPERSEDED'):
                self.submit('修改标题', current=lambda: not expired.is_set())
            self.assertEqual(self.tune.call_count, int(when != 'before'))
            self.assertEqual(self.check.call_count, int(when == 'check'))
            self.publish.assert_not_called()
            self.assertIs(self.session.head, self.base)

    def test_pending_dispatch_serializes_with_publication_or_expires(self):
        # Block the first publication until the second voice reaches dispatch.
        # No sleeps or timing assumptions about which core runs either worker.
        for stale, reason in (('valid', None), ('expired', 'SUPERSEDED'),
                              ('released', 'SESSION_CLOSED'), ('cancelled', 'VOICE_CANCELLED')):
            publishing, release, pending, expired = Event(), Event(), Event(), Event()
            self.session = dispatch.DesktopSession(self.author, self.tune, self.check, self.base)
            self.tune.reset_mock()
            self.tune.side_effect = [(SECOND, {}), (THIRD, {})]

            def commit(old, new):
                if old == self.base:
                    publishing.set()
                    self.assertTrue(release.wait(5))
                return committed()

            self.publish.side_effect = commit
            second = voice('字号加大')
            read_final = second.take

            def take(*, timeout):
                text = read_final(timeout=timeout)
                pending.set()
                return text

            second.take = take
            with self.subTest(stale=stale), ThreadPoolExecutor(2) as pool:
                first = pool.submit(self.submit, '换个标题')
                try:
                    self.assertTrue(publishing.wait(5))
                    queued = pool.submit(self.session.dispatch, second, self.publish, {},
                                         current=lambda: not expired.is_set())
                    self.assertTrue(pending.wait(5))
                    if stale == 'expired':
                        expired.set()
                    elif stale == 'released':
                        second.release()
                    elif stale == 'cancelled':
                        second.emit({'type': 'CANCELLED'})
                    self.assertEqual(self.tune.call_count, 1)
                    self.assertIs(self.session.head, self.base)
                finally:
                    release.set()
                self.assertEqual(first.result(timeout=5)['version'], 8)
                if reason:
                    with self.assertRaisesRegex(RuntimeError, reason):
                        queued.result(timeout=5)
                    self.assertEqual(self.session.head, revision(8, SECOND))
                    self.assertEqual(self.tune.call_count, 1)
                else:
                    self.assertEqual(queued.result(timeout=5), committed())
                    self.assertEqual(self.tune.call_args.kwargs['current'], SECOND)
                    self.assertEqual(self.session.head, revision(9, THIRD))
