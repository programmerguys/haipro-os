"""Offline checks using the user-visible messages in the AA group fixture."""
import json
import unittest

from aa_facts import AAContext, bind_amounts


GROUP = {
    'members': ['小林', '我', '小夏', '阿哲'],
    'messages': [
        '小林：晚饭我先付了 328 元，咱们四个平摊吧', '小林：车费谁付的呀？',
        '我：打车 60 元我付了，小夏没坐，咱仨分', '小夏：嗯，我自己骑车回来的',
        '阿哲：奶茶 48 元我垫的，四个人都有', '小夏：那杯桂花乌龙真的好喝',
        '小林：下次还去这家！', '我：我来算下今天的账',
    ],
}


class FactsTests(unittest.TestCase):
    def test_group_and_current_state_only(self):
        facts = AAContext(GROUP)
        original = facts({})
        self.assertEqual(json.loads(json.dumps(original)), original)
        self.assertEqual(original['总额'], 436)
        self.assertEqual([row['人均'] for row in original['账单']], [82, 20, 12])
        self.assertEqual(original['各人净额'], {'小林': 214, '我': -54, '小夏': -94, '阿哲': -66})
        self.assertEqual(original['转账'], [{'转出': who, '转入': '小林', '金额': amount}
                                        for who, amount in [('我', 54), ('小夏', 94), ('阿哲', 66)]])
        changed = facts({'e2': '小林,我,小夏,阿哲'})
        self.assertEqual(changed['账单'][1]['人均'], 15)
        self.assertEqual(changed['各人净额'], {'小林': 219, '我': -49, '小夏': -109, '阿哲': -61})
        self.assertEqual(facts({'e2': None, 'other': 42}), original)

    def test_bound_people_and_amounts_follow_the_same_selection(self):
        ledger = AAContext(GROUP)
        for state, count, amount in [({},3,'94 元'), ({'e2':'小林,我,小夏,阿哲'},4,'109 元'),
                                      ({'e2':'小林,我,阿哲'},3,'94 元')]:
            facts, values = bind_amounts(ledger(state))
            trip = facts['账单'][1]
            self.assertEqual(trip['人数'], count)
            self.assertEqual(len(trip['参与人']), count)
            self.assertEqual(values['【小夏转给小林】'], amount)
            self.assertEqual(values['【小夏需付】'], amount)
            self.assertEqual(values[trip['金额']], '60 元')

    def test_changed_amounts_names_and_fractional_cents(self):
        facts = AAContext({'members': ['甲', '乙', '丙', '丁'], 'messages': [
            '乙：午饭我先付了 4 元，咱们四个平摊吧',
            '丁：包车 3.01 元我付了，甲没坐，咱仨分',
            '丙：果汁 4 元我垫的，四个人都有']})
        current = facts({})
        self.assertEqual(current['账单'][1], {'id': 'e2', '标题': '包车', '付款人': '丁',
            '金额': 3.01, '人均': 1, '参与人': ['乙', '丙', '丁'], '实际分摊': {'乙': 1.01, '丙': 1, '丁': 1}})
        self.assertEqual(current['各人净额'], {'甲': -2, '乙': .99, '丙': 1, '丁': .01})
        self.assertEqual(round(sum(x['金额'] for x in current['转账']), 2), 2)

    def test_only_unambiguous_source_prices_get_bound(self):
        ledger = AAContext(GROUP)
        self.assertEqual(ledger.ground_expenses('打车 60.00 元，另有 2 元，4 人'),
                         '打车 【e2金额】，另有 2 元，4 人')
        duplicate = AAContext({**GROUP,'messages':[m.replace("48 元", "60 元") for m in GROUP['messages']]})
        self.assertEqual(duplicate.ground_expenses('两笔 60 元'), '两笔 60 元')

    def test_invalid_data_rejected(self):
        facts = AAContext(GROUP)
        for state in ({'e4': None}, {'e2': ''}, {'e1': '我,我'}, {'e1': '外人'}, {'e3': 1}):
            with self.assertRaises(ValueError):
                facts(state)
        with self.assertRaises(ValueError):
            AAContext(dict(GROUP, members=['小林', '我', '我', '阿哲']))


if __name__ == '__main__':
    unittest.main()
