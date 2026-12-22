"""Adapt the upstream renderer window to a disposable non-privileged API 31+ QA package.

All replacements target the archived version, never the repository. The original
path renderer, ink colors, background placement, leader lines, screen detail
and overlap algorithm are left intact. No normal handoff or remote pointer mode.
"""
from pathlib import Path
import sys
p=Path(sys.argv[1])
s=p.read_text()
for name in ('android.accessibilityservice.AccessibilityService','androidx.annotation.RequiresApi',
             'androidx.core.graphics.ColorUtils','androidx.core.content.res.ResourcesCompat',
             'androidx.core.view.ViewCompat','org.agentos.live.handoff.Handoff'):
    assert s.count('import '+name+'\n')==1
    s=s.replace('import '+name+'\n','')
for a,b in [
 ('import androidx.core.graphics.Insets','import android.graphics.Insets'),
 ('import androidx.core.view.WindowInsetsCompat','import android.view.WindowInsets'),
 ('WindowInsetsCompat.Type.','WindowInsets.Type.'),
 ('ViewCompat.setOnApplyWindowInsetsListener(this)', 'setOnApplyWindowInsetsListener'),
 ('@RequiresApi(26)\n',''),
 ('WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY','WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY'),
 ('requireNotNull(context as? AccessibilityService) { "Taku Live 需要已连接的屏幕辅助服务。" }','context'),
 ('title = "Taku Live 标注"','title = "LiveOS · SkyInk QA"\n                    alpha = 0.79f'),
 ('if (Handoff.state.value.role == "host") feedbacks.lastOrNull()?.let { drawHostPointer(canvas, it) }',''),
 ('ResourcesCompat.getFont(context, id)','resources.getFont(id)'),
 ('ColorUtils.setAlphaComponent(', 'OverlayPalette.withAlpha('),
]:
    assert a in s,a
    s=s.replace(a,b)
p.write_text(s)
# Timestamp a completed Android drawing pass. Capture real callout bounds
# after the original insets, quiet-space selection and overlap algorithm.
assert s.count('        fun apply(mark: SkydiveInk.Mark)')==1
assert s.count('    private val windowType =')==1
s=s.replace('    private val windowType =','    var onInkDraw: ((List<Rect>) -> Unit)? = null\n    private val windowType =')
s=s.replace('        fun apply(mark: SkydiveInk.Mark)', '''        override fun dispatchDraw(canvas: Canvas) {
            super.dispatchDraw(canvas)
            onInkDraw?.invoke(labels.map { Rect(it.box).apply { offset(position[0], position[1]) } })
        }

        fun apply(mark: SkydiveInk.Mark)''')
p.write_text(s)

# Local label style. Keep the upstream anchor, measurement, quiet-area search,
# leader, erasing and path logic. A wrapped line changes the corner rule after
# actual text layout, independent of language, density and font scaling.
s=s.replace('val card = OverlayPalette.card(color)','val card = OverlayPalette.Card.LIGHT')
a=s.index('            val multiLine = text.length')
b=s.index('            requestLayout()',a)
s=s[:a]+'''            labelView.text = text
            labelView.typeface = labelFont(text)
            labelView.letterSpacing = 0f
            labelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            labelView.setTextColor(0xff111113.toInt())
            labelView.setLineSpacing(dpF(2f), 1f)
            val pad = InkLabelBackground.padding()
            labelView.setPadding(dp(pad[0]), dp(pad[1]), dp(pad[2]), dp(pad[3]))
            labelView.background = InkLabelBackground(color, resources.displayMetrics.density) {
                labelView.lineCount > 1
            }
            labelView.outlineProvider = ViewOutlineProvider.BACKGROUND
            labelView.elevation = dpF(4f)
            labelView.outlineAmbientShadowColor = 0x24000000
            labelView.outlineSpotShadowColor = 0x29000000
'''+s[b:]
p.write_text(s)
bg=p.with_name("InkLabelBackground.kt")
s=bg.read_text()
a=s.index('/**')
b=s.index('    private val fillAlpha')
s=s[:a]+'''/** Thin white label, matched to the mark by a small ink dot. */
internal class InkLabelBackground(
    private val accent: Int,
    private val density: Float,
    private val wraps: () -> Boolean,
) : Drawable() {
    private val fill=Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style=Paint.Style.FILL
        color=0xffffffff.toInt()
    }
    private val edge=Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style=Paint.Style.STROKE
        strokeWidth=1f
        color=0x1c000000
    }
'''+s[b:]
s=s.replace('    private val bar = RectF()\n','')
s=s.replace('bounds.height() > ONE_LINE_MAX_DP * density','wraps()')
a=s.index('        if (multiLine) {')
b=s.index('    override fun getOutline',a)
s=s[:a]+'''        val cy = if(multiLine) bounds.top+19f*density else bounds.exactCenterY()
        canvas.drawCircle(bounds.left+14f*density, cy, 2.5f*density, mark)
    }

'''+s[b:]
s=s[:s.index('    companion object {')]+'''    companion object {
        const val CARD_RADIUS_DP = 17f
        fun padding() = intArrayOf(23, 9, 14, 9)
    }
}
'''
bg.write_text(s)
