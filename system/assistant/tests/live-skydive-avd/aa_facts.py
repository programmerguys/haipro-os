"""Extract explicit group expenses and settle only the supplied participation state."""
from decimal import Decimal
import re


_BILL = re.compile(r'(.+?)(我先付了)?\s*(\d+(?:\.\d{1,2})?)\s*元(.*)')


def _settle(net):
    debt = [[name, -v] for name, v in net.items() if v < 0]
    credit = [[name, v] for name, v in net.items() if v > 0]
    transfers = []
    for sender, amount in debt:
        for receiver in credit:
            paid = min(amount, receiver[1])
            if paid:
                transfers.append({'转出': sender, '转入': receiver[0], '金额': paid / 100})
                amount -= paid
                receiver[1] -= paid
            if not amount:
                break
    return transfers


class AAContext:
    def __init__(self, context):
        self.members = tuple(context['members'])
        if (len(self.members) != 4 or len(set(self.members)) != len(self.members)
                or any(not name.strip() or re.search('[,，]', name) for name in self.members)):
            raise ValueError('群成员与四人分摊描述不符或姓名重复')
        self.bills = {}
        for message in context['messages']:
            payer, _, body = message.partition('：')
            if not re.search(r'\d\s*元', message):
                continue
            match = _BILL.fullmatch(body)
            if not match or payer not in self.members:
                raise ValueError('无法识别账单或付款人')
            title, prepaid, amount, tail = match.groups()
            skipped = re.fullmatch(r'我付了，(.+?)没坐，咱仨分', tail)
            if skipped and not prepaid and skipped[1] in self.members:
                people = tuple(name for name in self.members if name != skipped[1])
            elif (prepaid and tail == '，咱们四个平摊吧') or (not prepaid and tail == '我垫的，四个人都有'):
                people = self.members
            else:
                raise ValueError('无法确认参与人')
            cents = int(Decimal(amount) * 100)
            self.bills[f'e{len(self.bills)+1}'] = (title.strip(), cents, payer, people)
        if not self.bills:
            raise ValueError('未识别到明确账单')

    def ground_expenses(self, text):
        """Give repeated references to a unique source price one stable display key."""
        keys = {}
        for key, (_, cents, _, _) in self.bills.items():
            keys.setdefault(cents, []).append(key)
        def replace(m):
            ids = keys.get(int(Decimal(m[1]) * 100), [])
            return '【'+ids[0]+'金额】' if len(ids)==1 else m[0]
        return re.sub(r'(?<![.0-9])([0-9]+(?:[.][0-9]{1,2})?) *元', replace, text)

    def __call__(self, state):
        for key in state:
            if re.fullmatch(r'e\d+', key) and key not in self.bills:
                raise ValueError('未知账单 ' + key)
        net = dict.fromkeys(self.members, 0)
        rows = []
        total = 0
        for key, (title, cents, payer, defaults) in self.bills.items():
            value = state.get(key)
            people = list(defaults)
            if value is not None:
                if not isinstance(value, str):
                    raise ValueError('参与人须为逗号分隔的姓名')
                people = [name.strip() for name in re.split('[,，]', value)]
                if len(set(people)) != len(people) or not set(people) <= set(self.members):
                    raise ValueError('参与人重复或不在群内')
            total += cents
            net[payer] += cents
            base, remainder = divmod(cents, len(people))
            # Assign residual cents in participant order. Every cent is accounted for.
            shares = {name: base + (i < remainder) for i, name in enumerate(people)}
            for name, share in shares.items():
                net[name] -= share
            row = {'id': key, '标题': title, '金额': cents / 100, '付款人': payer,
                   '参与人': people, '人均': (base + (2 * remainder >= len(people))) / 100}
            if remainder:
                row['实际分摊'] = {name: v / 100 for name, v in shares.items()}
            rows.append(row)
        return {'成员': list(self.members), '账单': rows, '总额': total / 100,
                '各人净额': {name: v / 100 for name, v in net.items()},
                '转账': _settle(net)}


def bind_amounts(facts):
    """Keep money as display data, not generated digits or executable source."""
    values = {}
    def price(key, value):
        token='【'+key+'】'
        values[token]=format(abs(Decimal(str(value))).normalize(),'f')+' 元'
        return token
    rows=[]
    for item in facts['账单']:
        row=dict(item,人数=len(item['参与人']))
        for k in ('金额','人均'):
            row[k]=price(row['id']+k,item[k])
        if '实际分摊' in item:
            row['实际分摊']={p:price(item['id']+p,v) for p,v in item['实际分摊'].items()}
        rows.append(row)
    net={}
    for name,v in facts['各人净额'].items():
        key='应收' if v>0 else '需付' if v<0 else '结清'
        net[name]={key:price(name+key,v)}
    pairs=[]
    for item in facts['转账']:
        token=item['转出']+'转给'+item['转入']
        pairs.append({**item,'金额':price(token,item['金额'])})
    return {**facts,'总额':price('总额',facts['总额']),'账单':rows,'各人净额':net,'转账':pairs},values
