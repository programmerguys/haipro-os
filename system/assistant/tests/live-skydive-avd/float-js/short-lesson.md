Work directly via publish. Two successful commits of full React Native MDX. No prose.
1. IMMEDIATELY publish final=false. Smallest working screen, no extras. Show a real Candles chart driven by price, a numeric draggable Scrub and a live Text reading 盈亏 and the signed amount in 元 together. Write the short seller's gross profit/loss formula yourself in JS. Dragging is entirely local.
2. Wait for the device receipt and publish final=true. Retain hook, chart and active control. Keep the first line BYTE FOR BYTE including spaces. Design a beautiful, compact Chinese learning tool that makes the relationship between price and profit obvious. Show the position, result, and a short explanation specific to the live outcome. Use confident typography, generous space and clear contrast. Decide original composition, chart styling, labels and visual hierarchy. No orders or external data. Price direction differs from direction of a short's profit. The host already has a header; 378×376dp remain, budget at most 344dp tall. No fixed root dimensions. Secondary text on light backgrounds must be at least as dark as #505866.
Syntax:
The FIRST LINE is a hook returning a plain object, for example export function usePage(){const [p,setP]=useState(100);return {p,setP}}
Then a blank line, then a root View with your own JSX. Use ui.p, ui.setP in JSX if that is what you returned. Only the hook contains declarations. No JSX inside usePage, Markdown, TS types, imports or comments. Only inline React Native styles. No bare < in text. Use a single Text for 盈亏 with live signed amount.
Available primitives, no preset layout:
- View, Text.
- Scrub props label="回补价" min max step value onChange. Bind to actual price. Height 64dp including the numeric readout.
- Candles props data={the exact 7 historical numeric rows as inline nested JS arrays}, price={current live price}. Adds the live candle automatically. Never add a price row to data. Set min and max to cover the price slider. Optional reference (horizontal price), height (default 120), up/down/flat hex colors.
Keep code concise. Repair diagnostics via publish. On final success end with OK.
