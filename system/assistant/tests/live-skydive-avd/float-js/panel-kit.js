// Taku Feed & Panel Design System tokens and refined stateless components
// aligned with Taku-Panel-Delivery_latest (2026-12-22).
import React from 'react';
import {View} from 'react-native';

export const TAKU = {
  // Surfaces
  surface: '#FFFFFF',
  surfaceSecondary: '#F1F1F3',
  // Labels & Icons (Light)
  ink: '#1B1B1B',
  textPrimary: 'rgba(0,0,0,0.92)',
  textSecondary: 'rgba(0,0,0,0.80)',
  textTertiary: 'rgba(0,0,0,0.64)',
  textQuaternary: 'rgba(0,0,0,0.48)',
  textOnPrimary: '#FFFFFF',
  // Neutral Fills & Hairlines
  fillControl: 'rgba(0,0,0,0.08)',
  fillInset: 'rgba(0,0,0,0.06)',
  fillTag: 'rgba(0,0,0,0.04)',
  separator: 'rgba(0,0,0,0.08)',
  tickInactive: 'rgba(0,0,0,0.12)',
  // Semantic Accents
  brand: '#FF5A1F',
  brandSoft: 'rgba(255,90,31,0.12)',
  brandInk: '#C93E0A',
  positive: '#64CE74',
  positiveFill: 'rgba(100,206,116,0.24)',
  warning: '#FFC53D',
  warningFill: 'rgba(255,197,61,0.26)',
  critical: '#F14E42',
  criticalFill: 'rgba(241,78,66,0.14)',
  criticalInk: '#C4281E',
  // Radii
  radiusCard: 24,
  radiusCompact: 16,
  radiusInner: 12,
  radiusTag: 8,
  radiusPill: 9999,
};

export function hasCjk(value) {
  return /[\u3400-\u9fff]/.test(String(value ?? ''));
}

export function fontFor(value, role = 'body') {
  const cjk = hasCjk(value);
  if (role === 'display') return cjk ? 'TakuChineseMedium' : 'TakuDisplay';
  if (role === 'medium') return cjk ? 'TakuChineseMedium' : 'TakuBodyMedium';
  return cjk ? 'TakuChinese' : 'TakuBody';
}

const TONE_MAP = {
  neutral: {bg: TAKU.fillInset, accent: TAKU.ink, badgeBg: TAKU.fillTag, badgeFg: TAKU.textTertiary},
  brand: {bg: TAKU.brandSoft, accent: TAKU.brand, badgeBg: TAKU.brandSoft, badgeFg: TAKU.brandInk},
  positive: {bg: TAKU.positiveFill, accent: TAKU.positive, badgeBg: TAKU.positiveFill, badgeFg: TAKU.ink},
  warning: {bg: TAKU.warningFill, accent: TAKU.warning, badgeBg: TAKU.warningFill, badgeFg: TAKU.ink},
  critical: {bg: TAKU.criticalFill, accent: TAKU.critical, badgeBg: TAKU.criticalFill, badgeFg: TAKU.criticalInk},
  solid: {bg: TAKU.ink, accent: TAKU.ink, badgeBg: TAKU.ink, badgeFg: TAKU.textOnPrimary},
};

const SEGMENT_COLORS = [TAKU.brand, TAKU.ink, '#5A5A5E', '#9C9CA1', '#D0D0D4'];

export function createPanelKit({Text}) {
  const fitNum = {numberOfLines: 1, adjustsFontSizeToFit: true, minimumFontScale: 0.78};

  // Compact inset metric tile (12dp radius, --fills-inset-content-background or semantic wash).
  function StatTile({label, value, unit, detail, tone = 'neutral', style}) {
    const spec = TONE_MAP[tone] || TONE_MAP.neutral;
    const dark = tone === 'solid';
    const valStr = String(value ?? '');
    const fgPrimary = dark ? TAKU.textOnPrimary : TAKU.textPrimary;
    const fgMuted = dark ? 'rgba(255,255,255,0.72)' : TAKU.textTertiary;
    return (
      <View style={[{
        flex: 1,
        minWidth: 0,
        borderRadius: TAKU.radiusInner,
        backgroundColor: spec.bg,
        paddingHorizontal: 12,
        paddingVertical: 9,
        gap: 2,
      }, style]}>
        <Text numberOfLines={1} style={{
          fontFamily: fontFor(label, 'medium'),
          fontSize: 12,
          lineHeight: 16,
          fontWeight: '500',
          color: fgMuted,
          includeFontPadding: false,
        }}>{label}</Text>
        <Text {...fitNum} style={{
          fontFamily: fontFor(valStr, 'display'),
          fontSize: 24,
          lineHeight: 28,
          letterSpacing: -0.5,
          fontWeight: hasCjk(valStr) ? '600' : '400',
          fontVariant: ['tabular-nums'],
          color: tone === 'brand' ? TAKU.brandInk : tone === 'critical' ? TAKU.criticalInk : fgPrimary,
          includeFontPadding: false,
        }}>
          {valStr}
          {unit ? (
            <Text style={{
              fontFamily: fontFor(unit, 'body'),
              fontSize: 12,
              lineHeight: 16,
              fontWeight: '400',
              letterSpacing: 0,
              color: fgMuted,
              includeFontPadding: false,
            }}>{(unit === '%' || unit === '°' ? '' : ' ') + unit}</Text>
          ) : null}
        </Text>
        {detail ? (
          <Text numberOfLines={1} style={{
            fontFamily: fontFor(detail, 'body'),
            fontSize: 11,
            lineHeight: 15,
            color: fgMuted,
            includeFontPadding: false,
          }}>{detail}</Text>
        ) : null}
      </View>
    );
  }

  // Direct RN adaptation of Taku Panel RangeScale (tick bar + active accent marker + endpoints).
  function RangeMeter({value, min = 0, max = 100, label, status, note, tone = 'brand', style}) {
    const safeMin = Number.isFinite(min) ? min : 0;
    const safeMax = Number.isFinite(max) && max > safeMin ? max : safeMin + 100;
    const safeVal = Number.isFinite(value) ? value : safeMin;
    const ratio = Math.max(0, Math.min(1, (safeVal - safeMin) / (safeMax - safeMin)));
    const ticks = 27;
    const activeIdx = Math.round(ratio * (ticks - 1));
    const accent = (TONE_MAP[tone] || TONE_MAP.brand).accent;
    const showHeader = !!(label || status || note);
    return (
      <View style={[{gap: 6}, style]}>
        {showHeader ? (
          <View style={{flexDirection: 'row', alignItems: 'baseline', justifyContent: 'space-between', gap: 8}}>
            {label ? (
              <Text numberOfLines={1} style={{
                fontFamily: fontFor(label, 'medium'),
                fontSize: 13,
                lineHeight: 18,
                fontWeight: '500',
                color: TAKU.textSecondary,
                flexShrink: 1,
                includeFontPadding: false,
              }}>{label}</Text>
            ) : <View/>}
            <View style={{flexDirection: 'row', alignItems: 'baseline', gap: 6, flexShrink: 0}}>
              {status ? (
                <Text numberOfLines={1} style={{
                  fontFamily: fontFor(status, 'medium'),
                  fontSize: 13,
                  lineHeight: 18,
                  fontWeight: '600',
                  color: tone === 'neutral' ? TAKU.ink : accent,
                  includeFontPadding: false,
                }}>{status}</Text>
              ) : null}
              {note ? (
                <Text numberOfLines={1} style={{
                  fontFamily: fontFor(note, 'body'),
                  fontSize: 12,
                  lineHeight: 16,
                  color: TAKU.textTertiary,
                  includeFontPadding: false,
                }}>{note}</Text>
              ) : null}
            </View>
          </View>
        ) : null}
        <View style={{height: 20, flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between'}}>
          {Array.from({length: ticks}, (_, i) => {
            const isMarker = i === activeIdx;
            const filled = i < activeIdx;
            return (
              <View key={i} style={{
                width: isMarker ? 3.5 : 2,
                height: isMarker ? 20 : 12,
                borderRadius: 2,
                backgroundColor: isMarker ? accent : filled ? TAKU.ink : TAKU.tickInactive,
              }}/>
            );
          })}
        </View>
        <View style={{flexDirection: 'row', justifyContent: 'space-between'}}>
          <Text style={{
            fontFamily: 'TakuDisplay',
            fontSize: 11,
            lineHeight: 14,
            fontVariant: ['tabular-nums'],
            color: TAKU.textQuaternary,
            includeFontPadding: false,
          }}>{safeMin}</Text>
          <Text style={{
            fontFamily: 'TakuDisplay',
            fontSize: 11,
            lineHeight: 14,
            fontVariant: ['tabular-nums'],
            color: TAKU.textQuaternary,
            includeFontPadding: false,
          }}>{safeMax}</Text>
        </View>
      </View>
    );
  }

  // Direct RN adaptation of Taku Panel SegmentedBar (proportional rounded segments + dot legend).
  function SegmentBar({segments = [], height = 24, legend = true, style}) {
    const clean = (Array.isArray(segments) ? segments : [])
      .map((s, i) => ({
        label: s?.label ? String(s.label) : '',
        value: Number.isFinite(Number(s?.value)) && Number(s.value) > 0 ? Number(s.value) : 0,
        color: typeof s?.color === 'string' && s.color ? s.color : SEGMENT_COLORS[i % SEGMENT_COLORS.length],
      }))
      .filter(s => s.value > 0);
    const total = clean.reduce((sum, s) => sum + s.value, 0);
    const barH = Number.isFinite(height) && height >= 10 && height <= 48 ? height : 24;
    if (!clean.length || total <= 0) return null;
    return (
      <View style={[{gap: 8}, style]}>
        <View style={{
          flexDirection: 'row',
          height: barH,
          padding: 3,
          gap: 3,
          borderRadius: 12,
          backgroundColor: TAKU.fillInset,
          overflow: 'hidden',
        }}>
          {clean.map((seg, i) => (
            <View key={i} style={{
              flexGrow: seg.value,
              flexBasis: 0,
              minWidth: 6,
              borderRadius: 9,
              backgroundColor: seg.color,
            }}/>
          ))}
        </View>
        {legend && clean.some(s => s.label) ? (
          <View style={{flexDirection: 'row', flexWrap: 'wrap', columnGap: 12, rowGap: 4}}>
            {clean.map((seg, i) => seg.label ? (
              <View key={i} style={{flexDirection: 'row', alignItems: 'center', gap: 5}}>
                <View style={{width: 7, height: 7, borderRadius: 4, backgroundColor: seg.color}}/>
                <Text numberOfLines={1} style={{
                  fontFamily: fontFor(seg.label, 'body'),
                  fontSize: 12,
                  lineHeight: 16,
                  color: TAKU.textSecondary,
                  includeFontPadding: false,
                }}>{seg.label}</Text>
              </View>
            ) : null)}
          </View>
        ) : null}
      </View>
    );
  }

  // Micro status/category pill (--fills-tag-background or semantic wash).
  function StatusTag({label, tone = 'neutral', style}) {
    const spec = TONE_MAP[tone] || TONE_MAP.neutral;
    const text = String(label ?? '');
    if (!text) return null;
    return (
      <View style={[{
        alignSelf: 'flex-start',
        borderRadius: TAKU.radiusTag,
        backgroundColor: spec.badgeBg,
        paddingHorizontal: 8,
        paddingVertical: 3,
      }, style]}>
        <Text numberOfLines={1} style={{
          fontFamily: fontFor(text, 'medium'),
          fontSize: 12,
          lineHeight: 16,
          fontWeight: '500',
          color: spec.badgeFg,
          includeFontPadding: false,
        }}>{text}</Text>
      </View>
    );
  }

  // Compact list/comparison row; highlight=true applies Taku's 24% Positive proactive recommendation wash.
  function InfoRow({label, value, detail, highlight = false, tone, divider = false, style}) {
    const valStr = String(value ?? '');
    const bg = highlight
      ? TAKU.positiveFill
      : tone && TONE_MAP[tone]
        ? TONE_MAP[tone].bg
        : 'transparent';
    const padded = bg !== 'transparent';
    return (
      <View style={[{
        flexDirection: 'row',
        alignItems: 'center',
        justifyContent: 'space-between',
        gap: 10,
        minHeight: 36,
        paddingHorizontal: padded ? 10 : 2,
        paddingVertical: padded ? 7 : 6,
        borderRadius: padded ? TAKU.radiusInner : 0,
        backgroundColor: bg,
        borderBottomWidth: divider && !padded ? 1 : 0,
        borderBottomColor: TAKU.separator,
      }, style]}>
        <View style={{flex: 1, minWidth: 0, gap: 1}}>
          <Text numberOfLines={1} style={{
            fontFamily: fontFor(label, 'medium'),
            fontSize: 14,
            lineHeight: 20,
            fontWeight: '500',
            color: TAKU.textPrimary,
            includeFontPadding: false,
          }}>{label}</Text>
          {detail ? (
            <Text numberOfLines={1} style={{
              fontFamily: fontFor(detail, 'body'),
              fontSize: 12,
              lineHeight: 16,
              color: TAKU.textTertiary,
              includeFontPadding: false,
            }}>{detail}</Text>
          ) : null}
        </View>
        <Text {...fitNum} style={{
          fontFamily: fontFor(valStr, 'display'),
          fontSize: 16,
          lineHeight: 21,
          fontWeight: hasCjk(valStr) ? '600' : '500',
          fontVariant: ['tabular-nums'],
          color: tone === 'brand' ? TAKU.brandInk : tone === 'critical' ? TAKU.criticalInk : TAKU.textPrimary,
          maxWidth: '48%',
          textAlign: 'right',
          includeFontPadding: false,
        }}>{valStr}</Text>
      </View>
    );
  }

  return {StatTile, RangeMeter, SegmentBar, StatusTag, InfoRow};
}
