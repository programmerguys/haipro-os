"""Synthetic inputs and independent validation. No MDX or visual templates."""
import re

TITLE = '读懂做空'
TEXT = '模拟行情 · 练习仓位\n\n借入 10 股，以每股 100 元卖出。\n如果在不同价格买回，会赚还是亏？\n\n只讨论价差，忽略费用。'
REQUEST = ('我在学看 K 线，想直观理解做空。模拟以 100 元卖空 10 股，不计手续费、利息和借券费。'
           '我想拖动回补价格从 90 到 110 元，步长 1 元，初始 100 元，实时看盈亏。'
           '模拟历史 K 线，依次为开、高、低、收：[[96,101,94,99],[99,103,97,102],[102,105,98,100],'
           '[100,102,95,97],[97,101,96,99],[99,104,98,103],[103,104,98,100]]。'
           '最新一根开盘为 100，收盘用我拖动的价格，高低取这两者的最大和最小值。')

def amount(event):
    for item in event['tree']['items']:
        if item['type']!='text':continue
        raw=item.get('label','')
        value=re.sub(r'\s+', '',raw.translate(str.maketrans('−＋－','-+-')))
        if '盈亏' in value and re.search(r'[-+]?\d',value):
            return item
    return None

def candles(event):
    return next((i for i in event['tree']['items'] if i['type']=='candles' and i['h']>0 and i['w']>0),None)

def literal_math_issue(source):
    # A model may add a second, static example that contradicts its own live formula.
    # Only compare entire, self-contained products with numeric operands.
    for text in re.findall(r'>([^<>{}]+)</Text>', source):
        product=re.fullmatch(r'\s*(\d+)\s*(?:元|股)?\s*[×*]\s*(\d+)\s*(?:股|步|元)?\s*[=＝]\s*(\d+)\s*元(?:盈亏)?\s*',text)
        if product:
            x,y,total=map(int,product.groups())
            if x*y!=total:
                return 'Static multiplication does not balance. Omit this claim. Show only the live result.'
    return ''
