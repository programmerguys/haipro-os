import unittest
from types import SimpleNamespace
from unittest.mock import Mock
from codex_lesson import await_release
from short_lesson import literal_math_issue,amount

class TestShort(unittest.TestCase):
    def test_balance(self):
        self.assertTrue(literal_math_issue('<Text>10 元 × 1 步 = 100 元盈亏</Text>'))
        self.assertFalse(literal_math_issue('<Text>10 元 × 10 股 = 100 元</Text>'))
        self.assertFalse(literal_math_issue('<Text>100 元 × 10 股</Text>'))

    def test_wait_on_active_touch_only(self):
        gesture=dict(type='touch',slot=0,down={'ns':98})
        end={**gesture,'up':{'ns':114}}
        lane=SimpleNamespace(events=[gesture],wait=Mock(return_value=end))
        self.assertEqual(await_release(lane),114)
        match=lane.wait.call_args[0][0]
        self.assertFalse(match({**end,'down':{'ns':100}}))
        self.assertFalse(match({**end,'slot':1}))
        self.assertTrue(match(end))
        lane.events.append(end)
        self.assertIsNone(await_release(lane))
        lane.wait.assert_called_once()

    def test_rendered_pnl(self):
        e={'tree':{'items':[dict(type='text',label='盈亏'),dict(type='text',label='盈亏 −50 元')]}}
        self.assertEqual(amount(e)['label'],'盈亏 −50 元')
