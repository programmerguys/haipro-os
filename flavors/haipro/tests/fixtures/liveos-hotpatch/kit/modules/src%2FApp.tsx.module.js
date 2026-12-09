// @module src/App.tsx
// @deps ["node_modules/react/index.js","src/minusone/Feed.tsx","../assistant/design-system/tokens.json"]
"use strict";Object.defineProperty(e,'__esModule',{value:!0});var t=r("node_modules/react/index.js"),n=r("src/minusone/Feed.tsx"),o='r(d[0]) is text',s=`tpl ${r("../assistant/design-system/tokens.json").label} r(d[1]) ${`in ${n.x}`}`,c=/["'\/]r\(d\[0\]\)/g,l=t.a/2/1,p=/r(d[0])x/.source,u=c.test(o)?1:0;/*r(d[1]) in a comment*/e.default=function(){return n.Feed(t,l,s,u,p)}
