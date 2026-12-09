// @module src/App.tsx
// @deps ["node_modules/react/index.js","src/minusone/Feed.tsx","../assistant/design-system/tokens.json"]
"use strict";
Object.defineProperty(e, '__esModule', {value: !0});
var t = r( 'node_modules/react/index.js' ), n = r("src/minusone/Feed.tsx"), b = r("src/minusone/Badge.tsx");
var o = 'r("src/never-linked.ts") stays text';  // r("src/comment.ts") too
var s = `line one
line two ${r("../assistant/design-system/tokens.json").label}`;
/* a block
   comment */
e.default = function () {
  return n.Feed(t, b.Badge(s), o)
}
