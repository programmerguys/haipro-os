# Chat chrome icons

Original vectors exported from the Figma "Chat Polish" section
(internal Figma frames `1-0 chat` `1628-1774`,
`1-1 +menu` `1482-1018`):

| File | Figma component |
| --- | --- |
| `burger.svg` | Burger (1482:2555), Color=Light frame 1482:2557 |
| `sidebarSettings.svg` | The sidebar title row's 18 dp Settings sliders (0-0 1725:3033) |
| `chevronRight.svg` | The sidebar's 18 dp close chevron (0-0 1725:3036) |
| `newTask.svg` | New Chat at 18 dp beside the Tasks heading (0-0 1725:3066), Color=Light |
| `botMessage.svg` | The 12 dp Chat glyph on Taku Bot's new-message badge (0-1 1725:2956) |
| `unreadDot.svg` | The 8 dp Main/Brand unread dot of a Task row (0-1 1725:2976); keeps its own colour |
| `stepEdit.svg` / `stepWeb.svg` / `stepPanel.svg` | The 14 dp step glyphs of a pinned Task capsule: Edit, Internet and Panels (1-0 1725:1991 / 1725:1997 / 1725:2003) |
| `stepDone.svg` / `stepRunning.svg` | A Task plan's finished step (Check 1:3397 at 16 dp, its own 64 % stroke) and the running step's spinner ring (1-2 1725:2897); kept from the Figma set, not drawn since a capsule enters its Task directly |
| `reply.svg` | Reply at 16 dp (1-1 1725:2782), Color=Dark; kept from the Figma set, not drawn since the expanded Task card's "Ask Taku" pill was removed |
| `burgerTitle.svg` | The title row's 18 dp Burger ("Single Chat Flow" 1-0 1725:2042, side task 1725:5519): its 14 / 10 dp lines, 1.5 dp stroke |
| `collapse.svg` | Expand and Collapse, Type=Collapse (1:3410) |
| `camera.svg` | Camera (1482:2653) |
| `photos.svg` | Photos (1482:2660) |
| `files.svg` | File attachment (1482:2669) |
| `plugins.svg` | Plugins (1482:2575) |
| `panels.svg` / `panelsSmall.svg` | Panels (1482:2564), 24 dp and the 18 dp panel-chip glyph (1482:2639) |
| `settings.svg` | Settings (339:31) |
| `search.svg` / `searchField.svg` | Search (1:3393), 24 dp and the 18 dp Surface/500 field glyph (2-2) |
| `close.svg` / `closeSmall.svg` | Close (297:355), 24 dp and the 8 dp chip close (1482:2641) |
| `newChat.svg` | New Chat (300:653), Color=Dark (#1B1B1B) as on the white New Chat pill |
| `chevron.svg` | Chevron back (1482:1498) |
| `more.svg` | More (1482:800) |
| `edit.svg` / `aiEdit.svg` / `trash.svg` | Edit (1482:935), AI Edit and Trash (#FF4856) menu glyphs, 20 dp (3-1-2) |

Sources are from frames 1-0, 1-1, 2-1, 2-2, 3-1-2, 3-2-1 and 4-1. The files are the Color=Light
(white) artwork, except `newChat.svg` (Color=Dark) and the red Trash. Each component's Color=Dark variant is the same
geometry in Main/Foreground (#1B1B1B), so `ChromeIcon` paints the white (or #1B1B1B) artwork in the active
chat palette's icon colour instead of shipping a second copy. `icons.json` holds the same SVG
source for `SvgXml`; keep it synchronized when replacing an SVG.
