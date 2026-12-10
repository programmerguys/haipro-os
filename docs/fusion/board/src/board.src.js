// SPDX-License-Identifier: Apache-2.0
(() => {
'use strict';
/* Icons: inlined from the Taku Mobile Design System package (ui = Taku icons, fallback = Material Symbols Rounded). */
const IC = /*__ICONS__*/{};
/* Stand-ins the design system has no drawing for yet. */
Object.assign(IC, {
  translate: {vb: '0 0 24 24', f: 'none', d: '<path d="M3.5 6.5h9.5M8.2 4.2v2.3M11.2 6.5c-.7 3.5-3 6.3-6.7 7.9M5.9 9.6c1 2 2.8 3.6 5.2 4.6" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"/><path d="M12.6 20.2l3.7-8.7 3.7 8.7M13.8 17.5h5" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"/>'},
});
const ic = (n, s = 20) => { const i = IC[n]; return i ? `<svg class="ic" width="${s}" height="${s}" viewBox="${i.vb}" fill="${i.f}" aria-hidden="true">${i.d}</svg>` : ''; };
const FLAG = 'M108.939 36.2588C107.769 36.2791 106.386 37.4337 103.622 39.7441L30.6357 100.748C29.9327 101.336 29.5813 101.63 29.3291 101.99C29.1058 102.309 28.9407 102.665 28.8408 103.041C28.728 103.466 28.7297 103.924 28.7334 104.841L28.9268 152.732C28.9413 156.335 28.9487 158.137 29.6875 159.045C30.3298 159.834 31.2997 160.285 32.3174 160.268C33.4881 160.247 34.8704 159.092 37.6348 156.781L110.621 95.7773C111.324 95.1898 111.676 94.8961 111.928 94.5361C112.151 94.2171 112.317 93.8608 112.417 93.4844C112.53 93.0597 112.527 92.6015 112.523 91.6855L112.33 43.7939C112.315 40.1917 112.308 38.3898 111.569 37.4814C110.927 36.6919 109.957 36.2412 108.939 36.2588Z';
const mark = (flag, s = 24) => `<svg class="ic" width="${s}" height="${s}" viewBox="0 0 214 214" fill="none" aria-hidden="true"><path d="${FLAG}" style="fill:${flag}"/><circle cx="156.8" cy="127.6" r="42.9" fill="#ff5a1f"/></svg>`;
const $ = (s, r = document) => r.querySelector(s);
const $$ = (s, r = document) => [...r.querySelectorAll(s)];
const q = new URLSearchParams(location.search);
const EXPORT = q.get('export');
let UID = 0;

/* ================= shared screen parts ================= */
const sb = () => `<div class="sb"><span>16:24</span><span>${ic('signal', 16)}${ic('wifi', 16)}<svg class="ic" width="24" height="12" viewBox="0 0 24 12" fill="none" aria-hidden="true"><rect x=".7" y=".7" width="20" height="10.6" rx="3.2" stroke="currentColor" stroke-width="1.2" opacity=".5"/><rect x="2.4" y="2.4" width="13.5" height="7.2" rx="1.8" fill="currentColor"/><path d="M22.4 4v4" stroke="currentColor" stroke-width="1.4" stroke-linecap="round" opacity=".5"/></svg></span></div>`;
const BARS = [10, 18, 30, 22, 38, 26, 14, 34, 44, 28, 16, 36, 24, 40, 30, 12, 26, 38, 20, 32, 16, 28, 42, 22, 12, 30, 18, 8];
const bars = (n = 28, k = 1) => BARS.slice(0, n).map(h => `<i style="height:${Math.round(h * k)}px"></i>`).join('');

function nBody(state, o = {}) {
  if (state === 'hint') return `<div class="nband"></div><div class="nhintw"><div class="nhint">${o.plain ? '' : ic('check', 18)}<span>${o.text}</span></div></div>`;
  if (state === 'needs' || state === 'answer') return `<div class="nband"><span>${o.lead || ''}</span><span>${o.trail || ''}</span></div><div class="ncontent">${o.html || ''}</div>`;
  return '';
}
function island(state = 'idle', o = {}) {
  return `<div class="island${o.live ? ' live' : ''}" data-state="${state}"><i class="nhalo"></i><div class="notch"${o.act ? ` data-act="${o.act}"` : ''}><div class="eyes"><i></i><i></i></div><div class="nline"><b${o.p != null ? ` style="width:${o.p * 100}%"` : ''}></b></div><div class="nbody">${nBody(state, o)}</div></div></div>`;
}
function fitIsland(isl) {
  const st = isl.dataset.state, n = $('.notch', isl), b = $('.nbody', isl);
  if (st === 'hint') {
    const h = $('.nhint', b);
    if (h && h.offsetWidth) isl.style.setProperty('--nw', Math.max(184, Math.ceil(h.offsetWidth) + 52) + 'px');
    n.style.removeProperty('--nh');
  } else if (st === 'needs' || st === 'answer') {
    isl.style.setProperty('--nw', '396px');
    if (b.offsetHeight) n.style.setProperty('--nh', b.offsetHeight + 'px');
  } else n.style.removeProperty('--nh');
}
const fitAll = (root = document) => $$('.island', root).forEach(fitIsland);

const EXPAND = `<button data-act="expand" aria-label="展开">${ic('expand', 20)}</button>`;
const NEEDS = {lead: 'Mac mini · Claude', trail: '<i class="dot"></i>等你', html: `<p class="ntext one">要把修复推送到 PR #148 吗？</p><div class="nchips"><button class="nchip primary" data-act="approve">批准</button><button class="nchip" data-act="reject">拒绝</button></div>`};
const REPLY = {lead: '<i class="dot ok"></i>完成 · Claude', trail: EXPAND, html: `<p class="ntext">3 个不稳定的测试已修好，CI 全绿。改动在 PR #148，等你合并。</p><div class="nchips"><button class="nchip" data-act="view">查看完整回复</button></div>`};
const ANS2 = {lead: '问这一屏 · 微信', trail: EXPAND, html: `<p class="ntext">周六 19:30，鲤鱼门望京店。Alex 订了 6 人位，报他的名字；车停 B2。</p><div class="nchips"><button class="nchip" data-act="cal">加到日历</button><button class="nchip" data-act="keep">存入收藏</button></div>`};
const ANS_NOREF = {lead: '问 Taku', trail: EXPAND, html: `<p class="ntext">这一条没有带上这一屏，我看不到群里说了什么。要带上再问一次吗？</p>`};
const TRANS = {lead: '翻译 · 选中的文字', trail: EXPAND, html: `<p class="ntext">它等你伸手才出现，就地回答，然后让开。</p><div class="nchips"><button class="nchip" data-act="copy-tr">复制译文</button><button class="nchip" data-act="keep">存入收藏</button></div>`};
const ORAL = {lead: '问 Taku · 选中的文字', trail: EXPAND, html: `<p class="ntext">口语一点：你叫它，它才来；当场答完，马上走开。</p><div class="nchips"><button class="nchip" data-act="copy-tr">复制</button></div>`};
const SUMM = {lead: '问这一屏 · 浏览器', trail: EXPAND, html: `<p class="ntext">这篇只讲一件事：好工具等你伸手才出现，答完就让开。衡量标准是打扰得多少、丢得多少。</p><div class="nchips"><button class="nchip" data-act="keep">存入收藏</button></div>`};
const MACDONE = {lead: '<i class="dot ok"></i>完成 · Mac mini', trail: EXPAND, html: `<p class="ntext">已把这篇整理成一页中文笔记，放进了收藏。</p><div class="nchips"><button class="nchip" data-act="view">查看完整回复</button></div>`};
const HOMEANS = {lead: '问 Taku', trail: EXPAND, html: `<p class="ntext">现在只有一件事等你：Claude 想把修复推送到 PR #148。</p><div class="nchips"><button class="nchip primary" data-act="approve2">批准</button><button class="nchip" data-act="reject2">拒绝</button></div>`};

/* ================= host apps: neutral wireframes ================= */
const msg = (av, who, text, me) => `<div class="msg${me ? ' me' : ''}">${me ? '' : `<i class="av">${av}</i>`}<div>${who ? `<small class="who">${who}</small>` : ''}<p class="bub">${text}</p></div></div>`;
function hWechat() {
  return `<div class="host"><div class="h-top">${ic('chevron-left', 24)}<div class="h-title"><b>周末局</b><small>微信 · 5 人</small></div>${ic('more', 24)}</div>
<div class="h-list">${msg('A', 'Alex', '周六晚上去鲤鱼门？我订了 6 人位')}${msg('M', 'Maya', '可以。几点？我 7 点前到不了')}${msg('A', 'Alex', '那就 19:30，望京店，报我名字')}${msg('J', 'Jun', '我带酒。车停 B2')}${msg('', '', '收到，准时到', true)}${msg('M', 'Maya', '顺便订个蛋糕？周日 Jun 生日')}${msg('A', 'Alex', '行，我来订，到店再拿')}</div>
<div class="h-input">${ic('mic', 24)}<div class="h-field"></div>${ic('plus', 24)}</div></div>`;
}
function hFeishu(o = {}) {
  return `<div class="host"><div class="h-top">${ic('chevron-left', 24)}<div class="h-title"><b>Ricky</b><small>飞书</small></div>${ic('more', 24)}</div>
<div class="h-list">${msg('R', '', '明天 10 点和脏老师过评审')}${msg('', '', '好，我把画板带上', true)}${msg('R', '', 'Fusion 手机版的评审稿，周五前能给吗？')}${msg('R', '', '脏老师想先看刘海三态那几屏')}${(o.sent || []).map(t => msg('', '', t, true)).join('')}</div>
<div class="h-input"><div class="h-field${o.focus ? ' focus' : ''}" data-act="focus-field">${o.text ? `<span>${o.text}</span>` : (o.focus ? '' : '<em>发送给 Ricky</em>')}${o.focus ? '<i class="caret"></i>' : ''}</div><button class="h-send${o.text ? ' ready' : ''}" data-act="host-send">发送</button></div></div>`;
}
function hBrowser(o = {}) {
  return `<div class="host"><div class="h-url"><div class="h-pill">${ic('internet', 16)}<span>example.com/essays/quiet-software</span></div><button class="h-ib" data-act="share" aria-label="分享">${ic('share', 22)}</button></div>
<article class="h-art" lang="en"><small>ESSAY · 4 MIN</small><h1>Quiet software</h1>
<p>Most assistants compete for attention. They surface cards, badges and summaries nobody asked for.</p>
<p>A calm one does the opposite. <span class="selable${o.sel ? ' sel' : ''}" data-act="select"><i class="hd s"></i>It waits until you reach for it, answers in place, and then gets out of the way.<i class="hd e"></i></span></p>
<p>The measure is simple: how rarely it interrupts, and how little it loses.</p>
<p>Nothing here is new. Good tools have always behaved this way.</p></article></div>`;
}
const selmenu = (o = {}) => `<div class="selmenu${o.in ? ' in' : ''}"><button>复制</button><button>全选</button><button class="tk" data-act="menu-taku">${mark('var(--logo)', 18)}Taku</button></div>`;
const selbar = (o = {}) => `<div class="selbar${o.in ? ' in' : ''}"><button data-act="sb-save" aria-label="收藏"${o.on === 'save' ? ' class="on"' : ''}>${ic('bookmark', 22)}</button><button data-act="sb-tr" aria-label="翻译">${ic('translate', 22)}</button><button data-act="sb-ask" aria-label="问 Taku">${mark('#f3efe4', 28)}</button></div>`;
const APPICON = `<svg viewBox="0 0 214 214" fill="none" aria-hidden="true"><path d="${FLAG}" fill="#f3efe4"/><circle cx="156.8" cy="127.6" r="42.9" fill="#ff5a1f"/></svg>`;
const shareSheet = (o = {}) => `<div class="scrim" data-act="dismiss"></div><div class="sheet-n${o.in ? ' in' : ''}"><i class="grab" style="display:block"></i><h6>分享</h6><div class="pv"><i>${ic('link', 20)}</i><div><b>Quiet software</b><small>example.com/essays/quiet-software</small></div></div><div class="targets"><button class="tk" data-act="share-taku"><i>${APPICON}</i>Taku</button>${[['微信', 'chat'], ['飞书', 'comment'], ['邮件', 'mail'], ['复制', 'copy']].map(([n, i]) => `<button><i>${ic(i, 24)}</i>${n}</button>`).join('')}</div></div>`;
const tcard = (o = {}) => `<div class="scrim" data-act="dismiss" style="opacity:.6"></div><div class="tcard${o.in ? ' in' : ''}"><div class="pv"><i>${ic('link', 22)}</i><div><b>Quiet software</b><small>浏览器 · example.com</small></div></div><div class="what">要它做什么（可不填）</div><div class="dest"><button class="btn ink" data-act="dest-save">收藏</button><button class="btn" data-act="dest-ask">问 Taku</button><button class="btn" data-act="dest-mac">交给 Mac</button><small>不填就是收藏</small></div></div>`;

const REFS = {
  wechat: {icon: 'window', t: '微信 · 周末局', s: '窗口内容 · 118 字'},
  field: {icon: 'pencil', t: '飞书 · Ricky', tag: '可写回', s: '输入框 · 光标处'},
  sel: {icon: 'at', t: '浏览器 · 选中的文字', s: '78 个字符'},
};
function ask(o = {}) {
  const r = o.ref;
  const ref = r ? `<div class="ref">${ic(r.icon, 20)}<div><b>${r.t}${r.tag ? `<em>${r.tag}</em>` : ''}</b><small>${r.s}</small></div><button class="ref-x" data-act="ref-x" aria-label="去掉引用">${ic('close', 16)}</button></div>` : '';
  const ph = o.ph || '问点什么，或按住说话';
  const mid = o.wave ? `<div class="wave"><div class="bars">${bars(9, .6)}</div><span>${o.text || ''}</span></div>` : o.input ? `<input type="text" placeholder="${ph}" value="${o.text || ''}" enterkeyhint="send" autocomplete="off">` : `<span class="ph${o.text ? ' has' : ''}">${o.text || ph}</span>`;
  return `<div class="ask${o.in ? ' in' : ''}${o.above ? ' above' : ''}">${ref}${o.sugg ? `<div class="sugg">${o.sugg.map(s => `<button data-act="sugg">${s}</button>`).join('')}</div>` : ''}<div class="bar"><span class="mic">${ic('mic', 22)}</span>${mid}<button class="send" data-act="send" aria-label="发送">${ic('arrow-up', 22)}</button></div></div>`;
}
const DRAFTS = ['可以，周五前给到。今晚我先把初稿发你，刘海三态那几屏放在最前面。', '没问题，周五前交。今晚先发你一版初稿，重点是刘海三态。'];
const draft = (o = {}) => `<div class="draft${o.in ? ' in' : ''}"><div class="draft-h"><i></i><span><b>草稿</b> · 会写进飞书</span></div><p>${o.text == null ? DRAFTS[0] : o.text}</p><div class="draft-a"><button class="btn ink" data-act="insert">插入</button><button class="btn" data-act="rewrite">重写</button><small>不会替你发送</small></div></div>`;

/* ================= 负一屏 ================= */
const RUN = {
  needs: (o) => o.ok ? `<div class="run-r"><span class="st work">在跑</span><p><small>Mac mini · Claude</small>推送 PR #148</p><span class="steps"><i class="d"></i><i class="d"></i><i class="d"></i><i class="d"></i><i class="c"></i></span></div>` : `<div class="run-r"><span class="st needs">等你</span><p><small>Mac mini · Claude</small>推送到 PR #148？</p><button class="btn ink" data-act="run-ok">批准</button></div>`,
  work1: `<div class="run-r"><span class="st work">在跑</span><p><small>MacBook Air · Claude</small>整理 Q4 复盘</p><span class="steps"><i class="d"></i><i class="d"></i><i class="c"></i><i></i><i></i></span></div>`,
  work2: `<div class="run-r"><span class="st work">在跑</span><p><small>Mac mini · Codex</small>重写任务通知</p><span class="steps"><i class="d"></i><i class="c"></i><i></i><i></i><i></i></span></div>`,
  work3: `<div class="run-r"><span class="st work">在跑</span><p><small>本机 · Taku</small>汇总今天的通知</p><span class="steps"><i class="d"></i><i class="d"></i><i class="d"></i><i class="c"></i><i></i></span></div>`,
  done: `<div class="run-r"><span class="st done">完成</span><p><small>Mac mini · Claude</small>修好 3 个测试</p><time>2 分钟前</time></div>`,
};
const M1 = {
  chat: () => `<div class="thread"><div class="tk-m"><small><i></i>Taku · 07:30</small><p><b>晨间简报</b><br>今天 3 件事：10:00 设计评审（Ricky、脏老师）；PR #148 等你批；20:00 汇总通知。</p></div>
<div class="tk-u">评审稿里把刘海三态放最前面</div>
<div class="tk-m"><small><i></i>Taku · 09:12</small><p>好。顺序已调整，稿子在收藏里，随时 @ 它。</p></div>
<div class="tk-m quiet"><small>静默汇总 · 昨天 20:00</small><p>37 条通知已归档，2 条命中你的规则。</p></div></div>`,
  apps: () => `<div class="m1-h"><b>应用</b><small>在 Taku 里做出来的</small></div><div class="grid2">${[['记账本', '扫小票，自动归类', 'data', 'sand'], ['习惯打卡', '连续 11 天', 'check', 'sage'], ['旅行清单', '京都 · 3 月', 'calendar', 'mist'], ['读书摘录', '收藏里的 42 条', 'bookmark', 'lavender'], ['评审白板', '和 Ricky 共用', 'pencil', 'peach']].map(([n, d, i, c]) => `<div class="appc" style="background:var(--${c})"><i>${ic(i, 22)}</i><b>${n}</b><small>${d}</small></div>`).join('')}<div class="appc new">${ic('plus', 20)}说一句，做一个</div></div>`,
  saved: () => `<div class="m1-h"><b>收藏</b><small>Notebook · 只在本机</small></div><div class="srch">${ic('search', 18)}搜索，或在对话里用 @ 引用</div>
<div class="nb new"><i>${ic('at', 18)}</i><div><b lang="en">It waits until you reach for it, answers in place, and then gets out of the way.</b><small>浏览器 · 选中的文字 · 刚刚</small></div></div>
<div class="nb"><i>${ic('link', 18)}</i><div><b>Quiet software</b><small>浏览器 · 分享 · 今天 16:20</small></div></div>
<div class="nb"><i>${ic('image', 18)}</i><div><b>鲤鱼门望京店 · 周六 19:30 · 6 人位</b><small>微信 · 截图 · 今天 15:02</small></div></div>
<div class="nb"><i>${ic('document', 18)}</i><div><b>Fusion Mode 评审稿 v2</b><small>飞书 · 文件 · 昨天</small></div></div>`,
  settings: () => `<div class="met"><div><small>今天放行</small><b><span class="num">2</span>次</b></div><div><small>今天静默</small><b><span class="num">37</span>条</b></div></div>
<div class="set"><h6>谁可以打断我</h6><div class="set-r"><p>老板 @ 我<small>原话上刘海，一行</small></p><i class="sw2 on"></i></div><div class="set-r"><p>家人群 @ 我<small>原话上刘海，一行</small></p><i class="sw2 on"></i></div><div class="set-r"><p>其余全部<small>不响，每天 20:00 汇总到聊天</small></p><em>静默</em></div></div>
<div class="set"><div class="set-r"><p>打断预算<small>刘海每小时最多长字</small></p><em>2 次</em></div><div class="set-r"><p>长任务上刘海<small>离开对话且跑超 20 秒</small></p><i class="sw2 on"></i></div><div class="set-r"><p>唤醒词常听</p><i class="sw2"></i></div></div>`,
};
function hMinus(tab = 'chat', o = {}) {
  const tabs = [['chat', '聊天'], ['apps', '应用'], ['saved', '收藏'], ['settings', '设置']];
  const run = o.open ? RUN.needs(o) + RUN.work2 + RUN.work1 + RUN.work3 + RUN.done : RUN.needs(o) + RUN.work1;
  return `<div class="host m1"><div class="m1-run" data-act="run-toggle">${run}</div>
<div class="tabs">${tabs.map(([k, n]) => `<button class="tab${k === tab ? ' on' : ''}" data-act="tab" data-tab="${k}">${n}</button>`).join('')}</div>
<div class="m1-body">${M1[tab](o)}</div>
${tab === 'chat' ? `<div class="m1-bar bar"><span class="mic">${ic('mic', 22)}</span><span class="ph">问点什么，或按住说话</span><span class="send">${ic('arrow-up', 22)}</span></div>` : ''}</div>`;
}

/* ================= 桌面 + Mac Agent 军团 ================= */
const fleet = () => `<div class="fleet" data-act="open-fleet"><div class="fleet-h"><b>Mac Agent 军团</b><span class="st needs">1 件等你</span></div>
<div class="fleet-r"><i></i><b>Mac mini</b><em>Claude · Codex</em><span><u class="num">2</u>在跑</span></div>
<div class="fleet-r"><i></i><b>MacBook Air</b><em>Claude</em><span><u class="num">1</u>在跑</span></div>
<div class="fleet-r"><i></i><b>本机</b><em>Taku</em><span><u class="num">1</u>在跑</span></div>
<div class="fleet-f">${ic('check', 18)}<span>刚结束 · 修好 PR #148 的 3 个测试</span><time>2 分钟前</time></div></div>`;
function hHome() {
  return `<div class="host home"><div class="hm-top"><small class="kick">THURSDAY · DEC 10</small><div class="clock" aria-label="16:24"><u>16</u><span class="colon"><i></i><i></i></span><u>24</u></div></div>${fleet()}
<div class="hm-apps">${[['微信', 'chat'], ['飞书', 'comment'], ['浏览器', 'internet'], ['相机', 'camera']].map(([n, i]) => `<div class="app"><i>${ic(i, 26)}</i><span>${n}</span></div>`).join('')}</div>
<div class="hm-bar bar"><span class="mic">${ic('mic', 22)}</span><span class="ph">问点什么，或按住说话</span><span class="his">${ic('history', 22)}</span></div></div>`;
}

/* ================= 按住：弧形双键 + 轮盘 ================= */
const ARC = {cx: 206, cy: 917 + 274.35, r: 483.7, r2: 563.7, step: 8.13};
const pt = (deg, r = ARC.r) => [ARC.cx + r * Math.cos(deg * Math.PI / 180), ARC.cy + r * Math.sin(deg * Math.PI / 180)];
const arcPath = (a0, a1, r = ARC.r) => { const [x0, y0] = pt(a0, r), [x1, y1] = pt(a1, r); return `M${x0.toFixed(2)} ${y0.toFixed(2)}A${r} ${r} 0 0 1 ${x1.toFixed(2)} ${y1.toFixed(2)}`; };
const WKEYS = [{id: 'ask', n: '问这一屏', i: 'window'}, {id: 'shot', n: '截图', i: 'scissors'}, {id: 'rec', n: '总结这页', i: 'list-bullet', rec: 1}, {id: 'save', n: '收藏', i: 'bookmark'}, {id: 'tr', n: '翻译', i: 'translate'}];
const keyPos = i => pt(-90 + (i - 2) * ARC.step, ARC.r2);
function voice(o = {}) {
  const id = 'v' + (++UID);
  const keys = o.wheel ? WKEYS.map((k, i) => { const [x, y] = keyPos(i); return `<div class="wkey${o.arm === k.id ? ' on' : ''}${k.rec ? ' rec' : ''}" data-key="${k.id}" style="left:${(x - 32).toFixed(1)}px;top:${(y - 32).toFixed(1)}px;animation-delay:${i * 30}ms"><span>${k.n}</span>${ic(k.i, 24)}</div>`; }).join('') : '';
  let thumb = '';
  if (o.thumb === 'nav') thumb = '<i class="thumb" style="left:206px;top:886px"></i>';
  else if (o.thumb != null) { const [x, y] = keyPos(o.thumb); thumb = `<svg class="arcs" viewBox="0 0 412 917" aria-hidden="true"><path class="trail" d="M206 890L206 752C206 706 ${(x - 44).toFixed(0)} ${(y + 96).toFixed(0)} ${(x + 2).toFixed(0)} ${(y + 44).toFixed(0)}"/></svg><i class="thumb" style="left:${(x + 6).toFixed(0)}px;top:${(y + 10).toFixed(0)}px"></i>`; }
  const L = arcPath(-124.32, -94.74), R = arcPath(-85.26, -55.68);
  return `<div class="voice${o.in ? ' in' : ''}"><div class="veil"></div>
<div class="vmid">${o.live ? '<span class="live-tag">Live · 松手也在听</span>' : ''}<div class="bars">${bars()}</div><p>${o.text ? `“${o.text}”` : ''}</p></div>
<svg class="arcs" viewBox="0 0 412 917" aria-hidden="true"><defs><path id="${id}l" d="${arcPath(-118, -91.5, ARC.r - 6)}"/><path id="${id}r" d="${arcPath(-88.5, -62, ARC.r - 6)}"/></defs>
<ellipse class="vglass" cx="206" cy="885.5" rx="269" ry="129.5"/>
<g class="arcg"><path class="arc-rim" d="${L}"/><path class="arc-rim" d="${R}"/>
<path class="arc${o.arm === 'cancel' ? ' on' : ''}" data-zone="cancel" d="${L}"/><path class="arc${o.arm === 'keep' ? ' on' : ''}" data-zone="keep" d="${R}"/></g>
<text class="arct${o.arm === 'cancel' ? ' on' : ''}" data-zone="cancel"><textPath href="#${id}l" startOffset="50%" text-anchor="middle">Cancel</textPath></text>
<text class="arct${o.arm === 'keep' ? ' on' : ''}" data-zone="keep"><textPath href="#${id}r" startOffset="50%" text-anchor="middle">Keep talking</textPath></text></svg>${keys}${thumb}</div>`;
}

/* ================= device frame ================= */
const frame = (o = {}) => `<div class="device">${o.side ? `<span class="keytag">${o.side === 2 ? '按住<br>侧键' : '长按<br>侧键'}</span>` : ''}<i class="key key-power${o.side ? ' on' : ''}"></i><i class="key key-vol"></i><div class="screen"><div class="inner"><div class="layer${o.blur ? ' blur' : ''}">${o.host || ''}</div>${o.over || ''}${o.island || island('idle')}${sb()}${o.nav === false ? '' : '<i class="nav"></i>'}</div></div></div>`;

/* ================= board content ================= */
const F = {
  run: () => frame({host: hWechat(), island: island('running', {p: .45})}),
  needs: () => frame({host: hWechat(), island: island('needs', NEEDS)}),
  done: () => frame({host: hWechat(), island: island('done')}),
  open: () => frame({host: hWechat(), island: island('answer', REPLY)}),
  a1: () => frame({host: hWechat(), side: 1}),
  a2: () => frame({host: hWechat(), side: 2, over: ask({ref: REFS.wechat, wave: 1, text: '他们定了几点、在哪？'})}),
  a3: () => frame({host: hWechat(), island: island('answer', ANS2)}),
  a4: () => frame({host: hWechat(), island: island('hint', {text: '已加到日历 · 周六 19:30'})}),
  b1: () => frame({host: hFeishu({focus: 1}), side: 2, over: ask({above: 1, ref: REFS.field, wave: 1, text: '帮我回：周五前给，今晚先发初稿'})}),
  b2: () => frame({host: hFeishu({focus: 1}), over: draft()}),
  b3: () => frame({host: hFeishu({focus: 1, text: DRAFTS[0]}), island: island('hint', {text: '已插入 · 检查后再发送'})}),
  b4: () => frame({host: hFeishu({sent: [DRAFTS[0]]})}),
  c1: () => frame({host: hBrowser({sel: 1}), over: selbar()}),
  c2: () => frame({host: hBrowser({sel: 1}), island: island('hint', {text: '已存入收藏（Notebook）'})}),
  c3: () => frame({host: hBrowser(), over: shareSheet()}),
  c4: () => frame({host: hBrowser(), over: tcard()}),
  d1: () => frame({host: hMinus('chat')}),
  d2: () => frame({host: hMinus('apps')}),
  d3: () => frame({host: hMinus('saved')}),
  d4: () => frame({host: hMinus('settings')}),
  e1: () => frame({blur: 1, host: hHome(), over: voice({text: '今天还有什么要我批的', thumb: 'nav'}), nav: false}),
  e2: () => frame({blur: 1, host: hBrowser(), over: voice({wheel: 1, arm: 'save', thumb: 3, text: '把这篇存一下'}), nav: false}),
  e3: () => frame({host: hHome()}),
  e4: () => frame({host: hMinus('chat', {open: 1})}),
};
const ARROW = '<svg viewBox="0 0 36 10" fill="none" aria-hidden="true"><path d="M1 5h33M30 1l4 4-4 4" stroke="currentColor" stroke-width="1.2" stroke-linecap="round" stroke-linejoin="round"/></svg>';
const S = [
  {no: '01', zh: '顶部刘海任务三态', en: 'Task 3-State Notch', tags: ['F3', '对应 Desktop 刘海 · #421'],
    def: '跑着只有一条线，等你才长出字，完成亮着等你点。判据只有一条：这件事是不是必须读了才能动，而且没有别的地方可去。',
    frames: [
      {k: 'run', t: '运行态', trig: '离开对话，且任务已跑超 20 秒', chg: '刘海不变大、不出字，只在下沿亮一条 2px 橙线', red: '不震动，不写「思考中」；20 秒内的问答不出线', next: '任务需要<br>你点头'},
      {k: 'needs', t: '等你 · 唯一长字态', trig: '任务要你批准才能继续', chg: '刘海长出一行原话和两个按钮，就地批', red: '不切走当前 App；批完立刻收回', next: '批准后<br>跑完'},
      {k: 'done', t: '完成态', trig: '任务结束', chg: '线闪一下绿，然后常亮 10 秒，等你点', red: '不自动铺开回复，不发通知', next: '点亮着的<br>刘海'},
      {k: 'open', t: '点开才看', trig: '你点了亮着的刘海', chg: '回复就地展开，最高三分之一屏', red: '点右上角「展开」才进完整对话'},
    ],
    side: `<div class="side open"><p class="kicker att">待对齐 · Ricky</p><h4>任务完成后，要不要自动展开？</h4>
<div class="ab"><figure><div class="mini"><i class="mn lit"></i><i class="gl" style="top:44px;right:40px"></i><i class="gl" style="top:58px"></i><i class="gl" style="top:72px;right:28px"></i></div><figcaption><b>A · 亮着等点<em>建议</em></b><span>Desktop 现行规则（#421）。九天前刚做过自动预览，后来拿掉了。</span></figcaption></figure>
<figure><div class="mini"><i class="mn card"></i><i class="gl" style="top:100px;right:40px"></i><i class="gl" style="top:114px"></i></div><figcaption><b>B · 自动展开</b><span>上游手机现行规格（BUG-0027）：结果卡自动展开，且不自动收。</span></figcaption></figure></div>
<p>两个 Taku 产品现在是反的。建议手机跟 A。手机常常不在眼前，所以只把「亮多久」放长：亮到被点开，或一小时后熄灭。</p>
<div class="pair foot2"><b>锁屏</b><span>同一件事是一条实时进度；批准要先解锁。</span><b>多任务</b><span>刘海只表示「有东西在跑」，明细放负一屏顶部。</span></div></div>`},
  {no: '02', zh: '任意 App 侧键就地唤起，原地回答', en: 'In-Place Ask', tags: ['F1', '对应 ⌥Space · ⌥W'],
    def: '侧键就是那颗 ⌥。按住说话，点一下打字。这一屏自动成为看得见、去得掉的引用。答案落在刘海上，原来的 App 一直在前台。',
    frames: [
      {k: 'a1', t: '长按侧键', trig: '在微信、飞书、浏览器里长按侧键', chg: '原 App 不动，也不变暗', red: '不全屏，不朗读，不先开口', next: '0.3 秒后'},
      {k: 'a2', t: '这一屏就是引用', trig: '按下的那一刻取一次屏', chg: '底部升起输入条，上方一枚引用标签，点 × 就不带', red: '只跟这一条消息走；你不说话，它就是空输入框', next: '松手即发'},
      {k: 'a3', t: '答案落在刘海', trig: '松开侧键，或点橙色发送键', chg: '刘海就地长成回答卡：一句结论，最多三个后续动作', red: '只显示真给出的动作；不把人带回 Taku', next: '点「加到<br>日历」'},
      {k: 'a4', t: '人还在原地', trig: '点卡片上的动作，或点卡片外', chg: '卡片收回，刘海提示一行，1.8 秒后回到待机', red: '点「展开」才进完整对话'},
    ],
    side: `<div class="side"><p class="kicker">引用标签</p><h4>目标看得见，也去得掉</h4>
<div class="anat"><div class="ref">${ic('window', 20)}<div><b>微信 · 周末局</b><small>窗口内容 · 118 字</small></div><span class="ref-x">${ic('close', 16)}</span></div><small>第一行「App · 标题」，第二行「窗口内容 · N 字」或「窗口截图」。写法照 Desktop 的窗口引用。</small></div>
<div class="pair"><b>按住</b><span>说话，松手就发</span><b>点一下</b><span>打字；和 ⌥Space 同一个语法，0.3 秒分界</span><b>目标</b><span>≤ 1 秒：从按键到能输入</span></div>
<p class="kicker" style="margin-top:6px">问完之后</p><p>要花时间的事，卡片上会给「后台去做」；有可用的 Mac 时多一个「交给 Mac」。点了就进入 01 的刘海三态。</p>
<p class="foot">没有常驻浮标，没有悬浮球。唤醒词常听默认关。</p></div>`},
  {no: '03', zh: '就地写回', en: 'In-Place Draft & Insert', tags: ['F6', '对应 Desktop「写入不是提交」'],
    def: '光标在别人的输入框里时叫 Taku，这个输入框就是目标。回答先是草稿，点「插入」才写进去。发送键永远是你自己的。',
    frames: [
      {k: 'b1', t: '输入框就是目标', trig: '光标在飞书输入框里，长按侧键', chg: '引用标签标着「可写回」', red: '密码框、搜索框、地址栏不参与', next: '松手'},
      {k: 'b2', t: '草稿态气泡', trig: '说出想回什么', chg: '输入框上方出现「草稿 · 会写进飞书」', red: '草稿还没进输入框；可以重写，可以不要', next: '点「插入」'},
      {k: 'b3', t: '点「插入」才写', trig: '你点了「插入」', chg: '文字填进对方输入框，刘海提示「检查后再发送」', red: '不点不写；写了也不发', next: '你自己<br>按发送'},
      {k: 'b4', t: '发送键是你的', trig: '你按了飞书自己的发送键', chg: '消息由你发出', red: 'Taku 从不替你按发送'},
    ],
    side: `<div class="side"><p class="kicker">一条铁律</p><h4>写入不是提交</h4>
<ul><li><b>先草稿，后插入。</b>回答永远先停在草稿态，虚线框就是它的记号。</li><li><b>不替你发送。</b>插入之后刘海只提示一行「检查后再发送」。</li><li><b>不进敏感框。</b>密码框、搜索框、地址栏、终端都不参与。</li></ul>
<p class="kicker att" style="margin-top:6px">待定 · 技术验证 2–3 天</p><p>Desktop 是在光标处追加；手机现有的写入能力主要是整框替换。先验证，再定语义。</p>
<div class="chain foot2"><span>草稿</span>${ARROW}<span>插入</span>${ARROW}<span class="you">你按发送</span></div><p class="foot" style="margin-top:0">Taku 止步于第二步。</p></div>`},
  {no: '04', zh: '选中文字动作条，系统分享直给 Taku', en: 'Selection Bar & Share Sheet', tags: ['F2', '对应 Desktop 选中动作条'],
    def: '不造常驻入口，只借安卓自己的文字菜单和分享面板。不点就不存在。默认去向是收藏，人留在原来的 App。',
    frames: [
      {k: 'c1', t: '选中文字', trig: '选中文字，在系统菜单里点「Taku」', chg: '右侧出现一条极窄的黑色动作条：收藏、翻译、问 Taku', red: '不选中不出现；不自动执行任何一项', next: '点「收藏」'},
      {k: 'c2', t: '存入收藏', trig: '点了第一枚「收藏」', chg: '刘海轻提示「已存入收藏（Notebook）」，1.8 秒后收回', red: '不跳进 Taku，不发通知', next: '另一条路：<br>系统分享'},
      {k: 'c3', t: '分享面板直达', trig: '任意 App 里点系统分享', chg: '分享面板里有一个 Taku，排在直达位', red: '只放一个图标，不塞一排', next: '点 Taku'},
      {k: 'c4', t: '半屏小卡', trig: '在分享面板里点了 Taku', chg: '预览、一行「要它做什么」、三个去向；不填就是收藏', red: '不猜意图；点完卡片收起，人还在原 App'},
    ],
    side: `<div class="side"><p class="kicker">和 Desktop 的对应</p><h4>同一套动作，手机上更窄</h4>
<div class="anat"><div class="legend"><figure><i>${ic('bookmark', 22)}</i>收藏</figure><figure><i>${ic('translate', 22)}</i>翻译</figure><figure><i>${mark('#f3efe4', 28)}</i>问 Taku</figure></div></div>
<div class="pair"><b>动作条</b><span>Desktop 四项：收藏、翻译、解释、问 Taku。手机收成三枚图标，「解释」并入「问 Taku」。</span><b>分享面板</b><span>手机特有的补充。微信这类拦读屏的 App，分享是它们自己给的出口。</span><b>默认去向</b><span>收藏。之后在对话里用 @ 引用，主对话不会变成收件箱。</span></div>
<p class="foot">「翻译」图标是临时画的，设计系统里还没有这一枚。</p></div>`},
  {no: '05', zh: '负一屏 4 标签面板', en: 'The −1 Page as the Notch Panel', tags: ['F4', '对应 Desktop 刘海面板'],
    def: '负一屏就是手机上的刘海面板。所有不紧急的主动内容只静静放在这里，等你自己滑过来看，绝不乱推通知。',
    frames: [
      {k: 'd1', t: '聊天', trig: '桌面右滑', chg: '顶部一条紧凑的运行状态，下面是和 Taku 的对话', red: '简报只是一条普通消息；不放红点', next: '点「应用」'},
      {k: 'd2', t: '应用', trig: '点第二个标签', chg: '在 Taku 里做出来的应用', red: '不做信息流，不放推荐位', next: '点「收藏」'},
      {k: 'd3', t: '收藏（Notebook）', trig: '点第三个标签', chg: '分享和选中存下来的东西；对话里用 @ 引用', red: '只在本机，不同步', next: '点「设置」'},
      {k: 'd4', t: '设置', trig: '点第四个标签', chg: '谁可以打断我：规则、今天放行与静默、打断预算', red: '默认不叫你；每次破例都说得出是哪条规则'},
    ],
    side: `<div class="side"><p class="kicker">只拉不推</p><h4>出了这一页，主动内容只剩两种</h4>
<ul><li><b>刘海上的「等你」。</b>必须读了才能动，而且没有别的地方可去。</li><li><b>主人点过名的规则。</b>命中的原话上刘海，其余进 20:00 的汇总。</li></ul>
<p>顶部状态区只有状态词和一行标题。没有内容时整块消失，不留空壳。</p>
<p class="kicker" style="margin-top:6px">四个标签各放什么</p><div class="pair"><b>聊天</b><span>对话、晨间简报、静默汇总</span><b>应用</b><span>在 Taku 里做出来的应用</span><b>收藏</b><span>Notebook：分享和选中的默认去向</span><b>设置</b><span>规则、放行与静默、打断预算</span></div>
<p class="foot">不做每日简报推送、AI 问候和红点角标。</p></div>`},
  {no: '06', zh: '按住弧形轮盘，桌面 Mac Agent 军团', en: 'Hold Wheel & Mac Agent Fleet', tags: ['F5', 'H2 · HaiPro 定制层'],
    def: '「Cancel / Keep talking」两道弧升级成手机版轮盘：拇指上方一排扇区，滑到哪格，松手就执行哪格。真干活的是 Mac 上的 Claude 和 Codex，手机只当遥控器。',
    frames: [
      {k: 'e1', t: '标志性弧形双键', trig: '在桌面按住导航条说话', chg: '拇指上方两道弧：Cancel、Keep talking', red: '松手即发；滑到 Cancel 才取消', next: 'App 里<br>按住'},
      {k: 'e2', t: '扇区轮盘', trig: '在有内容的 App 里按住，向上滑', chg: '多出一排：四个固定扇区，中间一格是推荐位', red: '模型只排序：不自己弹，不自己执行，不解释', next: '回到桌面'},
      {k: 'e3', t: 'Mac Agent 军团小组件', trig: '回到桌面第 0 页', chg: '每台机器一行：在线、在跑几件；等你的那件单独标出', red: '只在桌面；不做常驻动画；没任务不拿示例充数', next: '点小组件'},
      {k: 'e4', t: '手机只当遥控器', trig: '点了小组件', chg: '进入负一屏顶部的状态区，就地批', red: '不是打开一个新 App；组件上不放输入框'},
    ],
    side: `<div class="side"><p class="kicker">推荐位 · Jev</p><h4>模型只排序，不乱弹</h4>
<ul><li><b>按下之后才请求。</b>只决定中间那一格放什么。</li><li><b>超时就保持原顺序。</b>已经显示的项从不移动。</li><li><b>在哪儿，决定有什么。</b>桌面上只有说话；App 里才有这一排。</li></ul>
<p class="kicker" style="margin-top:6px">H2 不属于 Fusion 本体</p><p>Desktop 写明 Fusion 不含外部 Agent。军团是 HaiPro 定制层，状态走同一套刘海三态。</p>
<p class="foot">1 月的轮盘可以先只做四个固定扇区，推荐位后补。</p></div>`},
];
const T = {};
S.forEach(s => s.frames.forEach(f => { T[f.k] = [f.trig, f.chg, f.red]; }));

const cap = (f, i) => `<div class="cap"><h3><i>${i + 1}</i>${f.t}</h3><dl><dt>触发</dt><dd>${f.trig}</dd><dt>变化</dt><dd>${f.chg}</dd><dt class="red">红线</dt><dd class="red">${f.red}</dd></dl></div>`;
const SHEET = `<div class="sheet">${[
  ['idle', {}, '待机', '124 × 36，两只眼睛。平时就是摄像头旁那块黑。'],
  ['running', {p: .45}, '运行', '不变大，不出字。下沿一条 2px Taku 橙，来回扫或跟进度。'],
  ['done', {}, '完成', '线闪一下绿，然后常亮 10 秒。不预览回复。'],
  ['hint', {text: '已存入收藏（Notebook）'}, '一行提示', '只给操作指引和对话之外的失败。1.8 秒后收回。'],
].map(([st, o, t, d]) => `<figure><div class="pad"><div class="zoom" style="top:calc((150px - ${st === 'hint' ? 70 : 36}px*var(--z,1.3))/2 - 12px*var(--z,1.3))">${island(st, o)}</div></div><figcaption><b>${t}</b><span>${d}</span></figcaption></figure>`).join('')}</div>`;
function section(s) {
  return `<section class="sec" id="sec-${s.no}"><header class="sec-h"><div class="sec-no">${s.no}</div><div class="sec-t"><h2>${s.zh}</h2><p>${s.en}</p><div class="tags">${s.tags.map((t, i) => `<span class="tag${i ? '' : ' h'}">${t}</span>`).join('')}</div></div><p class="sec-d">${s.def}</p></header>
${s.no === '01' ? SHEET : ''}<div class="row"><div class="strip">${s.frames.map((f, i) => `<div class="col">${F[f.k]()}${cap(f, i)}</div>${f.next ? `<div class="flow"><span>${f.next}</span>${ARROW}</div>` : ''}`).join('')}</div>${s.side}</div></section>`;
}
const KICK = 'Taku Mobile OS · HaiPro OS · 2026.12 评审稿';
const THESIS = '侧键就是那颗 ⌥，当前这一屏和选中的文字是「指着的东西」，摄像头旁的刘海负责反馈。入口全部由用户发起，反馈默认只是一条线。';
const HERO = `<section class="hero"><div><p class="kicker">${KICK}</p><h1>Fusion Mode<small>手机版 · 全景设计画板</small></h1><p class="thesis">${THESIS}</p></div>
<div class="goals"><div class="goal"><b>1<i>秒内</i></b><h4>叫得到</h4><p>任意 App 里，从按键到能输入</p></div><div class="goal"><b>100<i>%</i></b><h4>不丢</h4><p>离开对话后结束的任务，结果都回到刘海</p></div><div class="goal"><b>&lt;10<i>次 / 天</i></b><h4>不被烦</h4><p>刘海主动长字的次数。唯一做多了会变差的指标</p></div></div></section>`;
const SWL = [['--bg', 'Canvas', '#E3E3E3', '#0D0D0F'], ['--page', 'Wall', '#F1F1F3', '#111113'], ['--card', 'Surface', '#FFFFFF', '#18181B'], ['--inverse', 'Ink', '#1B1B1B', '#F2F2F2'], ['--brand', 'Ember', '#FF5A1F', '#FF5A1F']];
const genes = () => { const dk = document.documentElement.dataset.theme === 'dark'; return `<section class="genes"><div class="gene"><h5>色 · ${dk ? 'Dark 提案' : 'Light'}</h5><div class="sw">${SWL.map(([v, n, l, d]) => `<div><i style="background:var(${v})"></i><b>${n}</b><span>${dk ? d : l}</span></div>`).join('')}</div></div>
<div class="gene"><h5>字</h5><div class="ty"><div><b style="font-family:var(--f-display);letter-spacing:-.03em">Aa 01</b><span>Space Grotesk</span><em>标题 · 数字</em></div><div><b style="font-family:var(--f-body);letter-spacing:-.01em">Aa</b><span>Hanken Grotesk</span><em>正文 · 标签</em></div><div><b style="font-family:var(--f-cjk);font-size:34px;line-height:40px">刘海</b><span>Noto Sans SC</span><em>中文 400 / 500</em></div><div><b class="num" style="font-size:40px">1624</b><span>Doto</span><em>Board 数字</em></div></div></div>
<div class="gene"><h5>形</h5><div class="sh"><figure><i class="r40"></i><span><b>40</b>外框 · 刘海卡</span></figure><figure><i class="r24"></i><span><b>24</b>卡片</span></figure><figure><i class="rf"></i><span><b>9999</b>胶囊</span></figure><figure><i class="nt"><i></i><i></i></i><span><b>刘海</b>两只眼睛</span></figure></div></div>
<p class="gene-note">视觉基因取自脏老师的 Taku Mobile Design System v0.8（tokens 0.7.0 · Figma DS 2026），字体和图标用的是设计系统包里的原文件。设计系统目前只定义了 Light，本稿的 Dark 是提案，待脏老师确认。</p></section>`; };
const RULES = `<section class="rules">${[['0', '不自己冒出来', '手机上每个 App 都是全屏的。只有用户要的才打开。'], ['1', '默认只是一条线', '跑着一条线，完成亮着等点。任务状态里只有「等你」会长出字。'], ['2', '不跳走', '回答、确认、写回都在当前 App 上完成，点「展开」才进完整对话。'], ['3', '写入不是提交', '草稿要点「插入」才写，发送键永远是你自己的。']].map(([n, t, d]) => `<div class="rule"><i>守则 ${n}</i><b>${t}</b><p>${d}</p></div>`).join('')}</section>`;
const ALIGN = `<section class="align"><div><p class="kicker">明天会上</p><h2>六件要当场对齐的事</h2><p>前三件是 Desktop 和手机两端产品的口径，后三件是 1 月范围和归属。</p></div><ol>
<li><b>完成后，手机跟谁</b><p>Desktop 亮着等点、不预览；上游手机结果卡自动展开且不收。建议跟 Desktop，只把亮的时间放长。</p></li>
<li><b>「等你」由谁定义</b><p>Desktop 的 Fusion 没有审批界面。手机没有并排的主窗口，需要这一态：一行原话加两个按钮。</p></li>
<li><b>四个名字</b><p>刘海还是岛（Pixel 9 是挖孔屏）；收藏还是 Notebook；说「就地」，不说「沉浸」；助手在设计系统里叫 Tako，Desktop 中文界面写「问 Taku」。</p></li>
<li><b>1 月做到哪一条</b><p>必做 F1 到 F3，加 F4 的面板结构。F5 轮盘先做固定扇区；F6 就地写回先做 2–3 天技术验证。</p></li>
<li><b>Fusion 本体和 HaiPro 定制层</b><p>Mac Agent 军团和主人规则不在 Desktop 的 Fusion 定义里。并回上游，还是 HaiPro 版本独有。</p></li>
<li><b>Dark 要不要进设计系统</b><p>设计系统 v0.8 只有 Light。本稿的 Dark 用 #0D0D0F 画布、#18181B 卡片加 1px 描边，请脏老师定。</p></li></ol></section>`;
const COLO = '本稿是设计提案，不是已经实现的功能。屏幕里的第三方 App 是中性线框示意，文案均为示例。来源：Fusion Mode 策略报告第二版（2026-12-10）、Taku Desktop Fusion 源码对照、Taku Mobile Design System v0.8。';

function xhead(sub, note) { return `<header class="xhead"><div><p class="kicker">${KICK}</p><h1>Fusion Mode<small>${sub}</small></h1></div><p class="thesis">${note}</p></header>`; }
const DK = [
  ['刘海三态与就地问答', 'Notch states · In-place ask', [['run', '01', '运行态', '不变大，不出字，只有一条 2px 橙线'], ['needs', '01', '等你', '唯一长字态：一行原话，就地批'], ['done', '01', '完成态', '亮着等你点，不自动铺开'], ['open', '01', '点开才看', '回复就地展开，最高三分之一屏'], ['a3', '02', '答案落在刘海', '微信一直在前台']]],
  ['写回、动作条、负一屏与轮盘', 'Write-back · Selection · −1 page · Wheel', [['b2', '03', '草稿态气泡', '点「插入」才写，从不替你发送'], ['c1', '04', '选中动作条', '收藏、翻译、问 Taku'], ['d1', '05', '负一屏 · 聊天', '主动内容只放这里，等你来看'], ['e2', '06', '扇区轮盘', '滑到哪格，松手执行哪格'], ['e3', '06', 'Mac Agent 军团', '手机只当遥控器']]],
];
function renderBoard() {
  const b = $('#board');
  if (EXPORT === '1') b.innerHTML = HERO + genes() + RULES + S.slice(0, 3).map(section).join('') + `<footer class="xfoot"><span>Board 1 / 3 · 刘海三态 · 就地问答 · 就地写回</span><span>${COLO}</span></footer>`;
  else if (EXPORT === '2') b.innerHTML = xhead('手机版 · 分享、负一屏与轮盘', '借安卓自己的文字菜单和分享面板进来，不紧急的内容只放负一屏，按住是一圈扇区。入口都由用户发起。') + S.slice(3).map(section).join('') + ALIGN + `<footer class="xfoot"><span>Board 2 / 3 · 选中与分享 · 负一屏 · 轮盘与 Mac Agent 军团</span><span>${COLO}</span></footer>`;
  else if (EXPORT === '3') b.innerHTML = xhead('Dark · 核心模块合集', '刘海在两种外观里都是黑的。深色下画布 #0D0D0F、卡片 #18181B，靠一圈 1px 描边把层级分开，橙色仍然只出现在线、发送键和「等你」上。Dark 是本稿提案，设计系统目前只定义了 Light。') + DK.map(([t, en, fs]) => `<section class="dk-row"><h3>${t}<i>${en}</i></h3><div class="dk-strip">${fs.map(([k, no, n, d]) => `<div class="col">${F[k]()}<div class="cap"><h3><i>${no}</i>${n}</h3><p>${d}</p></div></div>`).join('')}</div></section>`).join('') + `<footer class="xfoot"><span>Board 3 / 3 · Dark Mode</span><span>${COLO}</span></footer>`;
  else b.innerHTML = HERO + genes() + RULES + S.map(section).join('') + ALIGN + `<p class="colophon">${COLO}</p>`;
  fitBoard(); fitAll(b);
}
function fitBoard() {
  const b = $('#board');
  if (EXPORT) { b.style.setProperty('--z', '1.6'); return; }
  if (b.hidden) return;
  const cs = getComputedStyle(b), W = b.clientWidth - parseFloat(cs.paddingLeft) - parseFloat(cs.paddingRight);
  const inline = W >= 1500;
  let s = (W - 192 - (inline ? 344 : 0)) / 1728;
  const scrolls = s < .56;
  if (scrolls) s = .62;
  s = Math.min(.72, s);
  b.classList.toggle('wrapside', !inline);
  b.classList.toggle('scrolls', scrolls);
  b.style.setProperty('--s', s.toFixed(4));
  const pad = $('.sheet .pad', b);
  if (pad) b.style.setProperty('--z', Math.max(.8, Math.min(1.6, (pad.clientWidth - 28) / 236)).toFixed(3));
}

/* ================= prototype ================= */
const P = {sc: null, timers: [], st: {}};
let pHost, pOver, pIsl, pKey, pInner, coachEl, ctlEl;
const later = (f, ms) => { const t = setTimeout(f, ms); P.timers.push(t); return t; };
const stopAll = () => { P.timers.forEach(clearTimeout); P.timers = []; };
function setIsl(state, o = {}) {
  pIsl.className = 'island live' + (o.cls ? ' ' + o.cls : '');
  pIsl.dataset.state = state;
  const n = $('.notch', pIsl);
  if (o.act) n.dataset.act = o.act; else delete n.dataset.act;
  if (state === 'hint' || state === 'needs' || state === 'answer') $('.nbody', pIsl).innerHTML = nBody(state, o);
  fitIsland(pIsl);
}
const idle = () => setIsl('idle', {cls: 'blink'});
const think = () => setIsl('idle', {cls: 'think'});
function hint(text, then, plain) { setIsl('hint', {text, plain}); later(() => { idle(); if (then) then(); }, 1800); }
function coach(next, tri) { coachEl.innerHTML = `<p class="next">${next}</p>` + (tri ? `<dl><dt>触发</dt><dd>${tri[0]}</dd><dt>变化</dt><dd>${tri[1]}</dd><dt>红线</dt><dd>${tri[2]}</dd></dl>` : ''); }
function ctl(btns) { ctlEl.innerHTML = btns.map(([l, a, k]) => `<button class="btn${k ? ' ink' : ''}" data-ctl="${a}">${l}</button>`).join(''); }
const hotKey = on => pKey.classList.toggle('hot', !!on);
function typeInto(el, text, ms = 24) { if (!el) return; el.textContent = ''; [...text].forEach((ch, i) => later(() => { if (el.isConnected) el.textContent += ch; }, ms * (i + 1))); return ms * text.length; }
const cur = () => SC[P.sc];

const SC = {
  s1: {n: '刘海三态',
    enter() { pHost.innerHTML = hWechat(); idle(); coach('点下面的按钮切换三态，或者「自动走一遍」。', ['你把活交给了 Mac 上的 Claude，然后切到微信', '离开对话之后，刘海是唯一的反馈面', '任务状态里，只有「等你」会长出字']); ctl([['自动走一遍', 'auto', 1], ['运行', 'run'], ['等你', 'needs'], ['完成', 'done']]); },
    ctl(a) { stopAll(); this[a](); },
    auto() { this.run(); later(() => this.needs(), 3200); },
    run() { setIsl('running'); coach('任务在 Mac 上跑着。刘海没有变大，也没有字。', T.run); },
    needs() { setIsl('needs', NEEDS); coach('点「批准」或「拒绝」。你还在微信里。', T.needs); },
    done() { setIsl('done', {act: 'open-reply'}); coach('刘海亮着等你。10 秒内点它一下。', T.done); later(() => { idle(); coach('10 秒到了，线熄灭，没有弹任何东西。结果在负一屏顶部等你。', T.done); }, 10000); },
    act(a) {
      if (a === 'approve') { stopAll(); setIsl('running'); coach('已批准，继续跑。卡片收回，刘海又只剩一条线。', T.run); later(() => this.done(), 2600); }
      else if (a === 'reject') { stopAll(); hint('已拒绝 · 任务已停', null, 1); coach('已拒绝。刘海提示一行，1.8 秒后收回。', T.needs); }
      else if (a === 'open-reply') { stopAll(); setIsl('answer', REPLY); coach('回复就地展开。点卡片外任意处收回。', T.open); }
      else if (a === 'view' || a === 'expand') coach('到这里才进入完整对话（原型到此为止）。点卡片外任意处收回。', T.open);
    },
    hostTap() { if (pIsl.dataset.state === 'answer') { idle(); coach('卡片收回，人还在微信。', T.open); } },
  },
  s2: {n: '就地问答',
    enter() { P.st = {}; pHost.innerHTML = hWechat(); idle(); hotKey(1); coach('点一下右侧的侧键（打字），或者按住不放（说话）。', T.a1); ctl([]); },
    keyTap() { this.open(false); }, keyHold() { this.open(true); }, keyUp() { this.send(); },
    open(v) {
      stopAll(); idle(); hotKey(0); P.st.noref = 0; const Q = '他们定了几点、在哪？';
      pOver.innerHTML = ask({in: 1, ref: REFS.wechat, input: !v, wave: v, sugg: v ? null : [Q]});
      if (v) { typeInto($('.wave span', pOver), Q, 30); coach('说完松开侧键，就发出去了。', T.a2); }
      else coach('点那句建议的问题，或自己打一句，再点橙色发送键。', T.a2);
    },
    act(a, t) {
      if (a === 'sugg') { const i = $('input', pOver); if (i) i.value = t.textContent; }
      else if (a === 'send') this.send();
      else if (a === 'ref-x') { t.closest('.ref').remove(); P.st.noref = 1; coach('引用去掉了：这一条消息不带这一屏。', T.a2); }
      else if (a === 'cal') { stopAll(); hint('已加到日历 · 周六 19:30'); coach('后续动作也在原地完成。再按侧键可以重来。', T.a4); hotKey(1); }
      else if (a === 'keep') { stopAll(); hint('已存入收藏（Notebook）'); coach('后续动作也在原地完成。再按侧键可以重来。', T.a4); hotKey(1); }
      else if (a === 'expand') coach('点「展开」才进完整对话（原型到此为止）。', T.a3);
    },
    send() { if (!$('.ask', pOver)) return; stopAll(); const nr = P.st.noref; pOver.innerHTML = ''; think(); later(() => { setIsl('answer', nr ? ANS_NOREF : ANS2); coach('答案落在刘海上，微信没有动。点卡片上的动作，或点卡片外收回。', T.a3); }, 900); },
    hostTap() {
      if (pIsl.dataset.state === 'answer') { idle(); hotKey(1); coach('卡片收回。再按一次侧键可以重来。', T.a4); }
      else if ($('.ask', pOver)) { pOver.innerHTML = ''; hotKey(1); coach('输入条收起，什么都没发生。再按一次侧键可以重来。', T.a1); }
    },
  },
  s3: {n: '就地写回',
    enter() { P.st = {focus: false, text: '', sent: [], alt: 0}; this.host(); idle(); hotKey(0); coach('先点飞书底部的输入框，让光标进去。', T.b1); ctl([]); },
    host() { pHost.innerHTML = hFeishu(P.st); },
    keyTap() { this.open(); }, keyHold() { this.open(); },
    open() { stopAll(); idle(); if (!P.st.focus) { P.st.focus = true; this.host(); } hotKey(0); pOver.innerHTML = ask({in: 1, above: 1, ref: REFS.field, sugg: ['帮我回：周五前给，今晚先发初稿']}); coach('引用标签标着「可写回」。点那句建议，或点发送键。', T.b1); },
    act(a) {
      if (a === 'focus-field') { if (!P.st.focus) { P.st.focus = true; this.host(); } hotKey(1); coach('光标在输入框里了。现在按右侧的侧键叫 Taku。', T.b1); }
      else if (a === 'send' || a === 'sugg') { stopAll(); pOver.innerHTML = draft({in: 1, text: ''}); typeInto($('.draft p', pOver), DRAFTS[P.st.alt % 2], 16); coach('这是草稿，还没进飞书。点「插入」才写进去。', T.b2); }
      else if (a === 'insert') { stopAll(); P.st.text = DRAFTS[P.st.alt % 2]; pOver.innerHTML = ''; this.host(); hint('已插入 · 检查后再发送'); coach('文字进了飞书的输入框。发送键是飞书的，你自己按。', T.b3); }
      else if (a === 'rewrite') { stopAll(); P.st.alt++; typeInto($('.draft p', pOver), DRAFTS[P.st.alt % 2], 16); }
      else if (a === 'host-send') { if (P.st.text) { P.st.sent.push(P.st.text); P.st.text = ''; this.host(); coach('发出去了。是你按的，不是 Taku。', T.b4); } else coach('输入框还是空的。先按侧键让 Taku 起草。', T.b1); }
      else if (a === 'ref-x') coach('去掉引用，这次就不写回，只是普通问答。', T.b1);
    },
    hostTap() { if ($('.ask', pOver)) { pOver.innerHTML = ''; hotKey(1); } },
  },
  s4: {n: '选中与分享',
    enter() { P.st = {sel: false}; this.host(); idle(); hotKey(0); coach('点正文里带下划线的那句话（当作长按选中）。右上角的分享键是另一条路。', T.c1); ctl([]); },
    host() { pHost.innerHTML = hBrowser(P.st); },
    clear() { pOver.innerHTML = ''; P.st.sel = false; this.host(); },
    act(a) {
      if (a === 'select') { stopAll(); idle(); P.st.sel = true; this.host(); pOver.innerHTML = selmenu({in: 1}); coach('这是安卓自己的文字菜单，里面多了一项 Taku。点它。', T.c1); }
      else if (a === 'menu-taku') { pOver.innerHTML = selbar({in: 1}); coach('右侧一条极窄的动作条：收藏、翻译、问 Taku。点任意一枚。', T.c1); }
      else if (a === 'sb-save') { this.clear(); hint('已存入收藏（Notebook）'); coach('存好了。刘海提示一行，人还在浏览器。', T.c2); }
      else if (a === 'sb-tr') { this.clear(); setIsl('answer', TRANS); coach('译文就地给出。点卡片外收回。', T.c2); }
      else if (a === 'sb-ask') { pOver.innerHTML = ask({in: 1, ref: REFS.sel, sugg: ['这句话换个更口语的说法']}); coach('选中的文字成了引用。点那句建议，或点发送键。', T.c1); }
      else if (a === 'send' || a === 'sugg') { this.clear(); think(); later(() => setIsl('answer', ORAL), 900); coach('答案落在刘海上。点卡片外收回。', T.a3); }
      else if (a === 'share') { stopAll(); idle(); this.clear(); pOver.innerHTML = shareSheet({in: 1}); coach('安卓的分享面板，里面只有一个 Taku。点它。', T.c3); }
      else if (a === 'share-taku') { pOver.innerHTML = tcard({in: 1}); coach('一张半屏小卡：三个去向，不填就是收藏。', T.c4); }
      else if (a === 'dest-save') { pOver.innerHTML = ''; hint('已存入收藏（Notebook）'); coach('存好了，人还在浏览器。', T.c4); }
      else if (a === 'dest-ask') { pOver.innerHTML = ''; think(); later(() => setIsl('answer', SUMM), 900); coach('答案同样落在刘海上。', T.c4); }
      else if (a === 'dest-mac') { pOver.innerHTML = ''; setIsl('running'); coach('交给 Mac 了。之后走刘海三态：跑着一条线，完成亮着等你点。', T.run); later(() => { setIsl('done', {act: 'open-mac'}); coach('Mac 那边做完了。刘海亮着，点它。', T.done); }, 3200); }
      else if (a === 'open-mac') { setIsl('answer', MACDONE); coach('回复就地展开。点卡片外收回。', T.open); }
      else if (a === 'dismiss') pOver.innerHTML = '';
      else if (a === 'copy-tr') { stopAll(); hint('已复制'); }
      else if (a === 'keep') { stopAll(); hint('已存入收藏（Notebook）'); }
      else if (a === 'ref-x') coach('去掉引用，这一条就不带选中的文字。', T.a2);
    },
    hostTap() { if (pIsl.dataset.state === 'answer') idle(); else if (pOver.innerHTML && !$('.scrim', pOver)) this.clear(); },
  },
  s5: {n: '负一屏',
    enter(o = {}) { P.st = {tab: 'chat', open: !!o.open, ok: false}; this.host(); idle(); hotKey(0); coach(o.open ? '从桌面小组件进来的：落在负一屏顶部的状态区，可以就地批。' : '点四个标签切换。顶部的运行状态点一下可以展开，也可以就地批。', o.open ? T.e4 : T.d1); ctl([]); },
    host() { pHost.innerHTML = hMinus(P.st.tab, P.st); },
    act(a, t) {
      if (a === 'tab') { P.st.tab = t.dataset.tab; this.host(); const m = {chat: ['聊天：简报只是一条普通消息。', T.d1], apps: ['应用：在 Taku 里做出来的应用。', T.d2], saved: ['收藏就是 Notebook：分享和选中存下来的东西都在这里。', T.d3], settings: ['设置：谁可以打断我，写成能读、能改的规则。', T.d4]}[P.st.tab]; coach(m[0], m[1]); }
      else if (a === 'run-ok') { P.st.ok = true; this.host(); coach('就地批了。这一行变成「在跑」。', T.e4); }
      else if (a === 'run-toggle') { P.st.open = !P.st.open; this.host(); }
    },
    hostTap() {},
  },
  s6: {n: '弧形轮盘',
    enter(o = {}) { P.st = {where: o.where || 'web', live: false}; this.host(); idle(); hotKey(0); this.say(); ctl([[P.st.where === 'web' ? '换到桌面试试' : '换到浏览器试试', 'swap']]); },
    host() { pHost.classList.remove('blur'); pHost.innerHTML = P.st.where === 'web' ? hBrowser() : hHome(); pOver.innerHTML = '<i class="navhit" data-hold="1"></i>'; },
    say() { coach(P.st.where === 'web' ? '按住屏幕最底部的导航条不放，向上滑到任意一格，再松手。' : '在桌面按住导航条：这里只有两道弧。点「Mac Agent 军团」小组件可以进负一屏。', P.st.where === 'web' ? T.e2 : T.e1); },
    ctl() { stopAll(); this.enter({where: P.st.where === 'web' ? 'home' : 'web'}); },
    down() { stopAll(); idle(); pHost.classList.add('blur'); const w = P.st.where === 'web'; P.st.arm = ''; P.st.q = w ? '这篇讲了什么' : '今天还有什么要我批的'; pOver.insertAdjacentHTML('afterbegin', voice({in: 1, wheel: w})); typeInto($('.vmid p', pOver), `“${P.st.q}”`, 60); coach(w ? '别松手。向上滑到某一格，它会变黑；松手就执行。' : '别松手。滑到 Cancel 是取消，滑到 Keep talking 是连续对话；直接松手就发。', w ? T.e2 : T.e1); },
    move(x, y) { const z = this.zone(x, y); if (z === P.st.arm) return; P.st.arm = z; $$('.wkey', pOver).forEach(k => k.classList.toggle('on', k.dataset.key === z)); $$('[data-zone]', pOver).forEach(k => k.classList.toggle('on', k.dataset.zone === z)); },
    zone(x, y) {
      for (let i = 0; i < 5; i++) { const [kx, ky] = keyPos(i); if (P.st.where === 'web' && Math.hypot(x - kx, y - ky) < 42) return WKEYS[i].id; }
      const d = Math.hypot(x - ARC.cx, y - ARC.cy); if (Math.abs(d - ARC.r) > 46) return '';
      const a = Math.atan2(y - ARC.cy, x - ARC.cx) * 180 / Math.PI;
      return a <= -92 ? 'cancel' : a >= -88 ? 'keep' : '';
    },
    up() {
      const z = P.st.arm, w = P.st.where === 'web', v = $('.voice', pOver); stopAll(); if (z !== 'keep') pHost.classList.remove('blur');
      if (z === 'keep') { P.st.live = true; if (v) { $('.vmid', v).insertAdjacentHTML('afterbegin', '<span class="live-tag">Live · 松手也在听</span>'); $$('[data-zone="keep"]', v).forEach(k => k.classList.add('on')); } coach('进入连续对话。点左边那道 Cancel 结束。', T.e1); return; }
      if (v) v.remove();
      if (z === 'cancel') { coach('取消了，什么都没发出去。', T.e1); return; }
      if (z === 'save') { hint('已存入收藏（Notebook）'); coach('收藏：存好了，人还在浏览器。', T.e2); }
      else if (z === 'shot') { hint('截图已并入这句话', () => { think(); later(() => setIsl('answer', SUMM), 700); }, 1); coach('截图：把这一屏并入你正在说的话，再一起发。', T.e2); }
      else if (z === 'tr') { think(); later(() => setIsl('answer', {lead: '翻译 · 这一屏', trail: EXPAND, html: '<p class="ntext">安静的软件：多数助手在争夺注意力。安静的那个等你伸手才出现，就地回答，然后让开。</p>'}), 900); coach('翻译：译文就地给出。', T.e2); }
      else { think(); later(() => setIsl('answer', w ? SUMM : HOMEANS), 900); coach(z === 'rec' ? '推荐位：这一格放什么由模型排，但执行的是你。' : z === 'ask' ? '问这一屏：带着这一屏把话发出去。' : '松手即发。答案落在刘海上。', w ? T.e2 : T.e1); }
    },
    act(a) {
      if (a === 'open-fleet') go('s5', {open: 1});
      else if (a === 'approve2') { stopAll(); hint('已批准 · 继续跑'); }
      else if (a === 'reject2') { stopAll(); hint('已拒绝 · 任务已停', null, 1); }
      else if (a === 'keep') { stopAll(); hint('已存入收藏（Notebook）'); }
    },
    hostTap(e) {
      if (P.st.live && e && e.target.closest('[data-zone="cancel"]')) { const v = $('.voice', pOver); if (v) v.remove(); pHost.classList.remove('blur'); P.st.live = false; coach('连续对话结束。', T.e1); return; }
      if (pIsl.dataset.state === 'answer') idle();
    },
  },
};
function go(id, o) {
  stopAll(); P.sc = id; P.st = {}; $('#pphone').dataset.scene = id;
  pOver.innerHTML = ''; ctlEl.innerHTML = ''; pHost.classList.remove('blur');
  $$('.pl-list button').forEach(b => b.classList.toggle('on', b.dataset.sc === id));
  SC[id].enter(o);
}
function renderPlay() {
  const el = $('#play');
  el.innerHTML = `<aside class="pl-panel"><p class="kicker">Pixel 9 · 412 × 917 dp · 可点击原型</p><h2>真机交互试玩</h2><p>六个模块都能点。左边告诉你下一步，以及这一步对应的触发、变化和红线。</p>
<ol class="pl-list">${Object.entries(SC).map(([k, v], i) => `<li><button data-sc="${k}"><i>0${i + 1}</i>${v.n}<small>${S[i].tags[0]}</small></button></li>`).join('')}</ol>
<div class="coach" id="coach"></div><div class="ctl" id="ctl"></div></aside>
<section class="pl-stage"><div class="pl-wrap"><div class="device proto" id="pphone"><i class="key key-power" id="pkey"></i><i class="key key-vol"></i><div class="screen"><div class="inner" id="pinner"><div class="layer" id="phost"></div><div class="layer" id="pover" style="pointer-events:none"></div>${island('idle', {live: 1})}${sb()}<i class="nav"></i></div></div></div><div class="keytip" id="pkeytip"><span>侧键<small>点一下打字 · 按住说话</small></span></div></div></section>`;
  pHost = $('#phost'); pOver = $('#pover'); pIsl = $('#pinner .island'); pKey = $('#pkey'); pInner = $('#pinner'); coachEl = $('#coach'); ctlEl = $('#ctl');
  const phone = $('#pphone');
  phone.addEventListener('click', e => {
    if (e.target.closest('.key')) return;
    const t = e.target.closest('[data-act]');
    if (t && phone.contains(t)) { const a = t.dataset.act; if (a === 'run-toggle' && e.target.closest('button')) return; cur().act(a, t, e); return; }
    if (e.target.closest('.notch,.ask,.draft,.selbar,.selmenu,.tcard,.sheet-n,.navhit')) return;
    cur().hostTap && cur().hostTap(e);
  });
  phone.addEventListener('keydown', e => { if (e.key === 'Enter' && e.target.matches('.bar input')) cur().act('send', e.target, e); });
  el.addEventListener('click', e => { const s = e.target.closest('[data-sc]'); if (s) go(s.dataset.sc); const c = e.target.closest('[data-ctl]'); if (c) cur().ctl && cur().ctl(c.dataset.ctl); });
  /* side key: tap vs hold at 0.3 s, like Desktop's ⌥ */
  const kd = e => { e.preventDefault(); pKey.classList.add('on'); P.held = false; clearTimeout(P.kt); P.kdown = true; P.kt = setTimeout(() => { if (!P.kdown) return; P.held = true; const c = cur(); (c.keyHold || c.keyTap || (() => {})).call(c); }, 300); };
  const ku = () => { if (!P.kdown) return; P.kdown = false; clearTimeout(P.kt); pKey.classList.remove('on'); const c = cur(); if (P.held) { c.keyUp && c.keyUp(); } else c.keyTap && c.keyTap(); };
  [pKey, $('#pkeytip')].forEach(k => { k.addEventListener('pointerdown', kd); });
  window.addEventListener('pointerup', ku); window.addEventListener('pointercancel', ku);
  /* hold on the navigation bar: arcs and wheel */
  const xy = e => { const r = pInner.getBoundingClientRect(), s = r.width / 412; return [(e.clientX - r.left) / s, (e.clientY - r.top) / s]; };
  pOver.addEventListener('pointerdown', e => { if (!e.target.closest('[data-hold]') || !cur().down) return; e.preventDefault(); P.hold = true; try { e.target.setPointerCapture(e.pointerId); } catch (_) {} cur().down(); });
  window.addEventListener('pointermove', e => { if (P.hold) cur().move(...xy(e)); });
  const hu = () => { if (!P.hold) return; P.hold = false; cur().up(); };
  window.addEventListener('pointerup', hu); window.addEventListener('pointercancel', hu);
  go(P.sc || 's1');
}
function fitPlay() {
  const w = $('.pl-wrap'); if (!w || $('#play').hidden) return;
  const mobile = innerWidth <= 900;
  let s = mobile ? (innerWidth - 28) / 432 : Math.min((innerHeight - 64 - 76) / 937, ($('.pl-stage').clientWidth - 190) / 432);
  s = Math.max(.5, Math.min(1, s));
  w.style.setProperty('--s', s.toFixed(4));
}

/* ================= chrome ================= */
const store = {get(k) { try { return localStorage.getItem(k); } catch (_) { return null; } }, set(k, v) { try { localStorage.setItem(k, v); } catch (_) {} }};
function setTheme(t, save) {
  document.documentElement.dataset.theme = t;
  $$('[data-theme-set]').forEach(b => b.classList.toggle('on', b.dataset.themeSet === t));
  if (save) store.set('tk-fusion-theme', t);
  const g = $('#board .genes'); if (g) g.outerHTML = genes();
}
function setView(v, save) {
  document.documentElement.dataset.view = v;
  $('#board').hidden = v !== 'board'; $('#play').hidden = v !== 'play';
  $$('[data-view]').forEach(b => b.classList.toggle('on', b.dataset.view === v));
  if (save) { store.set('tk-fusion-view', v); try { history.replaceState(null, '', '#' + v); } catch (_) {} }
  if (v === 'board') { fitBoard(); fitAll($('#board')); } else { fitPlay(); fitAll($('#play')); }
  window.scrollTo(0, 0);
}
/* ?frame=<id>&theme=<light|dark>: one phone screen alone at 412 x 917 dp, no board chrome or bezel (reference frames
   for QA: docs/fusion/board/frames, export-frames.mjs). Unknown ids list the known ones. */
function bootFrame(id, theme) {
  const root = document.documentElement;
  root.classList.add('frame');
  setTheme(theme === 'dark' ? 'dark' : 'light');
  $('#board').hidden = false; $('#play').hidden = true;
  const make = F[id];
  $('#board').innerHTML = make ? make() : `<pre class="frame-missing">unknown frame ${id}; frames: ${Object.keys(F).join(' ')}</pre>`;
  root.dataset.frames = Object.keys(F).join(' ');
  const settle = () => { fitAll($('#board')); root.dataset.ready = make ? '1' : 'missing'; };
  if (document.fonts && document.fonts.ready) document.fonts.ready.then(settle); else settle();
}
function boot() {
  if (q.get('frame')) { bootFrame(q.get('frame'), q.get('theme')); return; }
  const theme = q.get('theme') || (EXPORT === '3' ? 'dark' : EXPORT ? 'light' : store.get('tk-fusion-theme')) || 'light';
  if (EXPORT) document.documentElement.classList.add('export');
  setTheme(theme);
  renderBoard();
  if (!EXPORT) {
    renderPlay();
    const hv = location.hash.replace('#', '');
    setView(q.get('view') || (hv === 'play' || hv === 'board' ? hv : '') || store.get('tk-fusion-view') || 'board');
    $$('[data-view]').forEach(b => b.addEventListener('click', () => setView(b.dataset.view, true)));
    $$('[data-theme-set]').forEach(b => b.addEventListener('click', () => setTheme(b.dataset.themeSet, true)));
    let rt; window.addEventListener('resize', () => { clearTimeout(rt); rt = setTimeout(() => { fitBoard(); fitPlay(); fitAll(); }, 80); });
  }
  if (document.fonts && document.fonts.ready) document.fonts.ready.then(() => { fitBoard(); fitAll(); document.documentElement.dataset.ready = '1'; });
  else document.documentElement.dataset.ready = '1';
}
boot();
})();
