"""Synthetic tasks and independent numerical oracles, never UI code."""
from dataclasses import dataclass
import re
import unicodedata

@dataclass(frozen=True)
class Case:
    id:str
    title:str
    text:str
    goal:str
    parameter:str
    result:str
    lo:int
    hi:int
    start:int
    targets:tuple

    @property
    def request(self):
        return (self.goal+f' 我想拖动「{self.parameter}」从 {self.lo} 到 {self.hi}，步长 1，初值 {self.start}，'
                f'在同一行看到「{self.result}」和随拖动即时更新的结果。请带我继续探索，每次只生成我点的这一步。')

    def fraction(self,index):
        return (self.targets[index%len(self.targets)]-self.lo)/(self.hi-self.lo)

    def expected(self,p):
        if self.id=='garden':return p*(20-p)
        if self.id=='coffee':return p*270
        if self.id=='show':return f'18:{60-p:02d}'
        raise ValueError(self.id)

    def matches(self,tree,p):
        # The primary readout precedes the slider. Explanations, examples and
        # question labels can contain the expected number even on wrong pages.
        expected=self.expected(p)
        items=sorted(tree['items'],key=lambda node:node.get('y',0))
        for item in items:
            if item['type']=='slider' and 'y' in item:break
            if item['type']!='text':continue
            text=re.sub(r'\s+','',unicodedata.normalize('NFKC',item.get('label','')))
            left,caption,right=text.partition(self.result)
            if not caption:continue
            if isinstance(expected,str):
                value=r'(\d{2}[:时点]\d{2})分?'
                link=r'(?:时间)?'
            else:
                unit=r'(?:平方米|平米|m2)' if self.id=='garden' else r'(?:克|g)'
                value=r'((?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d+)?)'+unit+'?'
                link=r'(?:\('+unit+r'\))?'
            link+=r'(?:为|是)?[:=·|]?'
            # Match the adjacent value in either order, never a substring of
            # a longer number, a malformed clock, or a negative quantity.
            m=re.match(link+value+r'(?=$|[,;。·|(=])(?!,\d)',right)
            if not m and right in ('','时间'):
                m=re.search(r'(?:^|[;。·|])'+value+r'[:=·|]?$',left)
            if not m:return False
            if isinstance(expected,str):
                return m[1].replace('点',':').replace('时',':')==expected
            return float(m[1].replace(',',''))==expected
        return False

CASES={x.id:x for x in (
    Case('garden','一圈围栏，多少面积？','我有 40 米围栏，想围一个长方形花园。\n\n同样的围栏，改变一条边的长度，能种花的面积会变吗？',
         '用完 40 米围栏围一个长方形花园。边长都是米，想看长宽变化和花园实际形状，理解面积的变化。长宽用同一比例，最长边可达 18 米，请确保每米在图中最多占 4 个单位，尺寸放图外，始终让图形跟随滑杆的当前边长，不把例子的尺寸画成当前值。结果用平方米。','一边长','面积',2,18,10,(6,9,14,16,10)),
    Case('coffee','来客人了，咖啡怎么冲？','每杯用 18 克咖啡粉，粉水比 1 比 15。\n\n有人临时加入，怎么重新算粉量和注水量？',
         '我准备给几位朋友冲手冲咖啡。每杯 18 克咖啡粉，粉水比为 1 比 15。总水量指注入的水，单位克，不计吸水损耗。让我看到配方随人数如何变化，分清每杯和整壶的粉量和水量。','杯数','总水量',1,8,2,(3,5,7,4,2)),
    Case('show','今晚的演出','19:15 开演。需要提前 15 分钟到场。\n\n车程有变化，最晚几点出门才来得及？',
         '今晚 19:15 开演，我要提前 15 分钟到场。门到场馆的路程时间以分钟计，不另加等待。请按 24 小时制 HH:MM 显示最晚出发时间，让我能直观看到出门、到场、开演的关系。到场的时间为 19:00（当天第1140分钟，已经扣过提前量），开演为 19:15，保持这两个时间不变。只需从到场时间减去路程，所有结果都在18点这一小时内。','路程分钟','最晚出发',10,50,30,(20,14,37,45,30))
)}


# Tasks describe useful outcomes and input facts only. There is no button list
# or sequence here. Actual navigation comes from each received Next action.
ACTION_GOALS={
    'coffee': '杯数是输入量。顶部总水量为杯数乘270克（2杯540克），咖啡粉量为杯数乘18克。初始只看整壶配方，用很直观的主视觉显示粉和水。我要点按钮后再展开分段注水量。首屏切勿出现分段内容。',
    'garden': '先画每米相当于4dp的花园俯视图，直观看形状，然后提供一个比较方案的操作，方便把当前长方形和同周长的正方形放在一起比较。对比时需要两种图形和实际相差的平方米数。后续考虑图表或规划类工具，避免重复数字例题。',
    'show': '初始先让我看到行程时间线，最晚出发时间必须用完整的时分，例如路程为30分钟就展示「最晚出发 18:30」，HH 部分恒为 18，分钟为 60 减去路程。希望点按钮后再倒推出门前的准备安排。首屏只展示出门以后的时间。'
}

def action_request(case):
    brief=case.request.partition('请带我继续探索')[0]
    if case.id=='show':
        brief=('今晚 19:15 开演，固定 19:00 到场，路程分钟滑杆从 10 到 50，初始值 30，步长 1。'
               '顶部标题「最晚出发」，只显示完整的时钟，如 18:30。所有出门、准备时刻都在18点这一个小时内，必须按 HH:MM 书写。路上如果花10、30、50分钟，最晚出门就是18:50、18:30、18:10。绝对不能显示17点。')
    return brief+ACTION_GOALS[case.id]+' 只生成当前视图，点按钮后才实现它的功能。'


# Facts describe the task, not a component inventory or a route graph.
# Introduce secondary assumptions only after the first action.
ACTION_FACTS={
    'coffee':'仅在分析分段注水时采用整壶20%、30%、50%的例子，即每杯分三次加54、81、135克，明确区分本段新增和累计水量。',
    'garden':'围栏总长40米，正方形10×10，任一边为 p 时面积 p×(20−p)。正方形比它多 (p−10)² 平方米。图中每米采用4dp，标注放在图形外。',
    'show':'出门前先收拾6分钟再穿衣4分钟。收拾开始、穿衣开始、出门依次为18点的(50−路程)、(56−路程)、(60−路程)分。到场19:00，开演19:15。准备到到场共10+路程分钟，准备到开演共25+路程分钟。出门前准备始终只有10分钟。准确区分起止点。不要虚构交通或路线。'
}
