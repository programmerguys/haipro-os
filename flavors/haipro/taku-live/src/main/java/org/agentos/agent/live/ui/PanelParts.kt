package org.agentos.agent.live.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.agentos.agent.home.design.TakuIcon
import org.agentos.agent.home.design.TakuIcons
import org.agentos.agent.home.design.TakuRadius
import org.agentos.agent.home.design.TakuSize
import org.agentos.agent.home.design.TakuSpacing
import org.agentos.agent.home.design.TakuSwitch
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.ui.assistant.WorkingDots

/** The page and the cards on it. Cards differ from the page by tone alone: no borders, no shadows. */
internal object PanelColors {
    val page: Color
        @Composable get() = TakuTheme.colors.run { if (isDark) canvas else surfaceMuted }
    val card: Color
        @Composable get() = TakuTheme.colors.run { if (isDark) fillPlaceholder else surfaceCard }
}

@Composable
internal fun PanelText(
    text: String,
    style: TextStyle,
    modifier: Modifier = Modifier,
    color: Color = TakuTheme.colors.textPrimary,
    align: TextAlign = TextAlign.Start,
    maxLines: Int = Int.MAX_VALUE,
) = BasicText(text, modifier, style.copy(color = color, textAlign = align), maxLines = maxLines, overflow = TextOverflow.Ellipsis)

internal enum class OrbMode { READY, BUSY, PAUSED, OFF }

/**
 * The one thing to press. Its light has the colours of the glow around a shared screen, so the panel and a running
 * session look like the same thing. It is dark when nothing can start.
 */
@Composable
internal fun StartOrb(
    mode: OrbMode,
    label: String,
    onClick: () -> Unit,
) {
    val colors = TakuTheme.colors
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.96f else 1f, label = "press")
    Box(Modifier.size(240.dp), contentAlignment = Alignment.Center) {
        if (mode != OrbMode.OFF) OrbLight(quick = mode == OrbMode.BUSY)
        Box(
            modifier =
                Modifier
                    .size(136.dp)
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                    }.clip(CircleShape)
                    .background(if (mode == OrbMode.OFF) colors.fillControl else colors.surfaceInverse)
                    .clickable(source, indication = null, enabled = mode != OrbMode.BUSY, role = Role.Button, onClick = onClick)
                    .semantics { contentDescription = label },
            contentAlignment = Alignment.Center,
        ) {
            when (mode) {
                OrbMode.BUSY -> WorkingDots(Modifier.graphicsLayer(scaleX = 1.75f, scaleY = 1.75f), ink = colors.iconOnInverse)
                OrbMode.PAUSED -> TakuIcon(TakuIcons.Play, 34.dp, tint = colors.iconOnInverse)
                OrbMode.READY -> TakuIcon(TakuIcons.Mic, 36.dp, tint = colors.iconOnInverse)
                OrbMode.OFF -> TakuIcon(TakuIcons.Mic, 36.dp, tint = colors.textPlaceholder)
            }
        }
    }
}

/** One even ring of light: the colours run into each other around it and fade out evenly. */
@Composable
private fun OrbLight(quick: Boolean) {
    val colors = TakuTheme.colors
    val ring = colors.workingGlow.let { it + it.first() }
    val strength = if (colors.isDark) 0.5f else 0.42f
    val motion = rememberInfiniteTransition(label = "orb")
    val turn = motion.animateFloat(0f, 360f, infiniteRepeatable(tween(if (quick) 5_000 else 24_000, easing = LinearEasing)), label = "turn")
    val breath = motion.animateFloat(0.94f, 1f, infiniteRepeatable(tween(if (quick) 900 else 3_600), RepeatMode.Reverse), label = "breath")
    Canvas(
        Modifier.fillMaxSize().graphicsLayer {
            compositingStrategy = CompositingStrategy.Offscreen
            rotationZ = turn.value
            scaleX = breath.value
            scaleY = breath.value
            alpha = strength
        },
    ) {
        drawCircle(Brush.sweepGradient(ring))
        drawCircle(Brush.radialGradient(0.5f to Color.Black, 0.72f to Color.Black.copy(alpha = 0.4f), 1f to Color.Transparent), blendMode = BlendMode.DstIn)
    }
}

internal enum class PanelButtonStyle { PRIMARY, QUIET }

@Composable
internal fun PanelButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: PanelButtonStyle = PanelButtonStyle.PRIMARY,
    enabled: Boolean = true,
) {
    val colors = TakuTheme.colors
    val loud = style == PanelButtonStyle.PRIMARY
    Box(
        modifier =
            modifier
                .heightIn(min = 48.dp)
                .clip(CircleShape)
                .background(if (loud) colors.surfaceInverse else colors.fillPlaceholder)
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .graphicsLayer { alpha = if (enabled) 1f else 0.4f }
                .padding(horizontal = TakuSpacing.xl, vertical = TakuSpacing.md),
        contentAlignment = Alignment.Center,
    ) { PanelText(label, TakuTheme.type.bodyLg, color = if (loud) colors.textOnInverse else colors.textPrimary, align = TextAlign.Center) }
}

/** Round 48 dp target around a small glyph. */
@Composable
internal fun GlyphButton(
    icon: TakuIcons,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    fill: Color = Color.Transparent,
    tint: Color = TakuTheme.colors.icon,
    size: Dp = 20.dp,
) {
    Box(
        modifier =
            modifier
                .size(48.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = onClick)
                .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(TakuSize.control).clip(CircleShape).background(fill), contentAlignment = Alignment.Center) {
            TakuIcon(icon, size, tint = tint)
        }
    }
}

@Composable
internal fun Group(
    title: String? = null,
    footnote: String? = null,
    footnoteColor: Color = TakuTheme.colors.textTertiary,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(TakuSpacing.sm)) {
        if (title != null) {
            PanelText(title, TakuTheme.type.bodyMd, Modifier.padding(horizontal = TakuSpacing.lg), TakuTheme.colors.textTertiary)
        }
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(TakuRadius.card)).background(PanelColors.card),
            content = content,
        )
        if (footnote != null) {
            PanelText(footnote, TakuTheme.type.bodySm, Modifier.padding(horizontal = TakuSpacing.lg), footnoteColor)
        }
    }
}

@Composable
internal fun Hairline() =
    Box(Modifier.padding(horizontal = TakuSpacing.lg).fillMaxWidth().height(1.dp).background(TakuTheme.colors.fillSubtle))

@Composable
internal fun PanelRow(
    title: String,
    modifier: Modifier = Modifier,
    detail: String? = null,
    value: String? = null,
    ink: Color = TakuTheme.colors.textPrimary,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
                .heightIn(min = 56.dp)
                .padding(horizontal = TakuSpacing.lg, vertical = TakuSpacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TakuSpacing.md),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(TakuSpacing.xxs)) {
            PanelText(title, TakuTheme.type.bodyLg, color = ink)
            if (detail != null) PanelText(detail, TakuTheme.type.bodySm, color = TakuTheme.colors.textTertiary)
        }
        if (value != null) PanelText(value, TakuTheme.type.bodyMd, color = TakuTheme.colors.textTertiary, maxLines = 1)
        trailing?.invoke()
    }
}

@Composable
internal fun SwitchRow(
    title: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    detail: String? = null,
) = PanelRow(title, Modifier.toggleable(checked, role = Role.Switch, onValueChange = onChange), detail) { TakuSwitch(checked) }

/** A setting whose few choices all fit in one line. */
@Composable
internal fun <T> ChoiceRow(
    title: String,
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
) {
    val colors = TakuTheme.colors
    val lifted = if (colors.isDark) colors.fillControl else colors.surfaceIcon
    Column(
        Modifier.fillMaxWidth().padding(TakuSpacing.lg),
        verticalArrangement = Arrangement.spacedBy(TakuSpacing.md),
    ) {
        PanelText(title, TakuTheme.type.bodyLg)
        Row(
            Modifier.fillMaxWidth().clip(CircleShape).background(colors.fillPlaceholder).padding(TakuSpacing.xs).selectableGroup(),
        ) {
            options.forEach { (value, label) ->
                val chosen = value == selected
                Box(
                    modifier =
                        Modifier
                            .weight(1f)
                            .heightIn(min = 36.dp)
                            .clip(CircleShape)
                            .background(if (chosen) lifted else Color.Transparent)
                            .selectable(chosen, role = Role.RadioButton) { onSelect(value) }
                            .padding(horizontal = TakuSpacing.xs),
                    contentAlignment = Alignment.Center,
                ) {
                    PanelText(
                        label,
                        TakuTheme.type.bodyMd,
                        color = if (chosen) colors.textPrimary else colors.textTertiary,
                        align = TextAlign.Center,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/** One of a long list of choices. */
@Composable
internal fun OptionRow(
    title: String,
    chosen: Boolean,
    detail: String? = null,
    onSelect: () -> Unit,
) = PanelRow(title, Modifier.selectable(chosen, role = Role.RadioButton, onClick = onSelect), detail) {
    if (chosen) TakuIcon(TakuIcons.Check, 18.dp)
}
