// SPDX-License-Identifier: Apache-2.0
/**
 * The flight card on the desktop: one Feed card in the place of the first three icon rows, above the stock icons.
 *
 * Built on the design system's Feed shell (a white 92 % card, corner 24, inset 12, with an inner block of corner 12)
 * and its flight card (Figma "Taku Mobile OS" 300:889): the sky photograph is the one textured surface, the route flies
 * across it on the dashed arc, and everything else is type on white. Four sizes only (48, 32, 24, 14, with 12 for the
 * smallest notes), so one thing leads: how long until boarding.
 *
 * Facts come from ./flightData.ts and the live data topic it names; ./flightModel.ts works the rest out.
 */
import React, {useEffect, useMemo, useState} from 'react';
import {AppState, Image, StyleSheet, Text, View, type StyleProp, type TextStyle} from 'react-native';
import Svg, {Circle, Defs, G, LinearGradient, Path, Stop} from 'react-native-svg';
import type {Language} from '../../i18n';
import {useLiveData} from '../../liveshell/useLiveData';
import type {LiveValue} from '../../liveshell/liveDataStore';
import {GRID, gridMetrics} from '../liveHomeGrid';
import {FLIGHT, FLIGHT_TOPIC} from './flightData';
import {countdownAt, flightFacts, runsOf, withLive, words, type CountPart, type FlightFacts, type Stop as RouteStop} from './flightModel';
import {FLIGHT_SKY} from './flightSky';

/** Icon rows the card and the air above it stand in for: the rows under it stay on the stock desktop's own rhythm. */
const ROWS = 3;
/**
 * Home frosts the first 28 dp under the status bar (HomeScreen.kt, TopEdgeBlur) and the grid starts 12 dp under it. An
 * icon does not mind; a line of small type does. The card starts where the frosting has ended.
 */
const CLEAR_OF_FROST = 16;
const PADDING = 12, HEADER = 20, PHOTO = 112;
/** A clock time at 32 dp, and the air between it and the arc's end dots. */
const TIME_WIDTH = 85, ARC_AIR = 17;

const ink = (alpha: number) => `rgba(0,0,0,${alpha})`;
/** Content/900, /800 and /700. */
const tone = {primary: ink(0.92), secondary: ink(0.8), tertiary: ink(0.64)} as const;
/** Main/Brand: "look here", never alone (its label says the same). */
const ATTENTION = '#FF5A1F';

/**
 * Where Space Grotesk's baseline sits in a line: half the line height plus 0.346 of the size. Two sizes on one baseline
 * in separate columns are `0.346 × the difference` apart.
 */
const baselineDrop = (large: number, small: number) => 0.346 * (large - small);

/** Text set by script: Chinese in Noto Sans SC, the rest in Hanken Grotesk, with a thin gap where they meet. */
function Line({text, style, medium = false}: {text: string; style?: StyleProp<TextStyle>; medium?: boolean}) {
  const latin = medium ? 'TakuBodyMedium' : 'TakuBody', han = medium ? 'TakuChineseMedium' : 'TakuChinese';
  return <Text numberOfLines={1} allowFontScaling={false} style={[styles.line, {fontFamily: latin}, style]}>
    {runsOf(text).map((run, at) => <React.Fragment key={at}>
      {run.gap ? <Text style={styles.gap}>{' '}</Text> : null}
      <Text style={{fontFamily: run.han ? han : latin}}>{run.text}</Text>
    </React.Fragment>)}
  </Text>;
}

/** The design system's airplane (Material Symbols Rounded, Apache-2.0), nose up in a 960 box. */
const AIRPLANE = 'M404.7-415.74 135.57-306.93q-21.92 8.71-41.73-4.36-19.82-13.08-19.82-37.75v-19.44q0-11.72 5.24-20.93 5.24-9.22 14.2-15.94l311.24-219v-186.56q0-30.68 22.19-52.99 22.2-22.32 53.11-22.32t53.11 22.32q22.19 22.31 22.19 52.99v186.56l311.48 219q8.72 6.72 14.08 15.94 5.36 9.21 5.36 20.93v19.44q0 24.67-19.94 37.75-19.93 13.07-41.85 4.36L555.3-415.74v164.83l108.05 75.28q7.72 5.24 12.19 13.58 4.48 8.33 4.48 17.29v20.43q0 18.92-14.81 30.25-14.82 11.34-33.25 5.86L480-134.46 328.04-88.22q-18.43 5.48-33.25-5.86-14.81-11.33-14.81-30.25v-20.43q0-8.96 4.48-17.29 4.47-8.34 12.19-13.58l108.05-75.28v-164.83Z';
/** The drawing's height; how far its end dots keep from its edges; where the crest is; the aircraft, and the air round it and the dots. */
const ARC = {height: 37, edge: 3, dot: 2.25, crest: 9, plane: 16, clear: 14, start: 7, dash: 2.8, gap: 4.2} as const;

/**
 * The route: a dashed arc from the departure dot to the arrival dot, fading as it goes, with the aircraft at its crest.
 * Both halves are dashed from their dot towards the aircraft, with the gaps evened out so that each ends on a whole dash.
 */
const Arc = React.memo(function Arc({width}: {width: number}) {
  const left = ARC.edge, span = width - ARC.edge * 2, ground = ARC.height - ARC.edge;
  const half = (mirrored: boolean) => {
    const from = ARC.start / span, to = 0.5 - ARC.clear / span;
    const points = Array.from({length: 33}, (_, i) => {
      const t = from + (to - from) * i / 32;
      return {x: left + span * (mirrored ? 1 - t : t), y: ground - (ground - ARC.crest) * 4 * t * (1 - t)};
    });
    const length = points.slice(1).reduce((sum, point, i) => sum + Math.hypot(point.x - points[i].x, point.y - points[i].y), 0);
    const dashes = Math.max(2, Math.round((length + ARC.gap) / (ARC.dash + ARC.gap)));
    const gap = (length - dashes * ARC.dash) / (dashes - 1);
    return {d: points.map((point, i) => `${i ? 'L' : 'M'}${point.x.toFixed(2)} ${point.y.toFixed(2)}`).join(''), dashes: `${ARC.dash} ${gap.toFixed(3)}`};
  };
  return <Svg width={width} height={ARC.height}>
    <Defs><LinearGradient id="flightArc" x1={left} y1={0} x2={left + span} y2={0} gradientUnits="userSpaceOnUse">
      <Stop offset="0" stopColor="#000" stopOpacity={0.56}/><Stop offset="1" stopColor="#000" stopOpacity={0.24}/>
    </LinearGradient></Defs>
    {[half(false), half(true)].map(line => <Path key={line.d} d={line.d} stroke="url(#flightArc)" strokeWidth={1.5} strokeLinecap="round"
      strokeDasharray={line.dashes} fill="none"/>)}
    <G transform={`translate(${width / 2 + ARC.plane / 2} ${ARC.crest - ARC.plane / 2}) rotate(90) scale(${ARC.plane / 960}) translate(0 960)`}>
      <Path d={AIRPLANE} fill="#1B1B1B"/>
    </G>
    <Circle cx={left} cy={ground} r={ARC.dot} fill="#1B1B1B"/>
    <Circle cx={left + span} cy={ground} r={ARC.dot} fill="#000" fillOpacity={0.4}/>
  </Svg>;
});

function End({stop, arriving = false}: {stop: RouteStop; arriving?: boolean}) {
  return <View style={arriving ? styles.arriving : undefined}>
    <Line text={stop.code} style={styles.note}/>
    <Text allowFontScaling={false} style={styles.time}>{stop.time}</Text>
    <Line text={stop.place} style={styles.note}/>
  </View>;
}

/** The time, moved on at every whole second while the app is in front. */
function useSecond(): number {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    let timer: ReturnType<typeof setTimeout> | null = null;
    const stop = () => { if (timer) clearTimeout(timer); timer = null; };
    const tick = () => {
      stop();
      const at = Date.now();
      setNow(at);
      timer = setTimeout(tick, 1004 - at % 1000);
    };
    const subscription = AppState.addEventListener('change', state => { if (state === 'active') tick(); else stop(); });
    tick();
    return () => { stop(); subscription.remove(); };
  }, []);
  return now;
}

/** `15小时32分43秒`: hours and minutes lead, the seconds follow at half the size. Digits are all one width, so nothing shifts. */
function Digits({parts, language}: {parts: readonly CountPart[]; language: Language}) {
  const han = language === 'zh';
  return <Text numberOfLines={1} allowFontScaling={false} style={styles.digits}>
    {parts.map((part, at) => {
      const quiet = at === 2;
      const size = quiet ? 24 : 48;
      return <React.Fragment key={part.unit}>
        {at > 0 ? ' ' : null}
        <Text style={{fontSize: size, letterSpacing: -0.03 * size, color: quiet ? tone.tertiary : tone.primary}}>{part.value}</Text>
        {' '}
        <Text style={[han ? styles.hanUnit : styles.latinUnit, quiet && (han ? styles.hanUnitQuiet : styles.latinUnitQuiet)]}>{part.unit}</Text>
      </React.Fragment>;
    })}
  </Text>;
}

function Countdown({facts, language, at}: {facts: FlightFacts; language: Language; at?: number}) {
  const second = useSecond();
  const now = at ?? second;
  const {phase, parts} = countdownAt(facts, now, language);
  const text = words[language];
  return <View>
    <View style={styles.labelRow}>
      {phase === 'boarding' ? <View style={styles.attention}/> : null}
      <Line text={phase === 'ahead' ? text.boards(facts.boards) : phase === 'boarding' ? text.departs(facts.from.time) : text.arrives} style={styles.note}/>
    </View>
    {phase === 'gone' ? <Text allowFontScaling={false} style={styles.digits}>{facts.to.time}</Text> : <Digits parts={parts} language={language}/>}
  </View>;
}

function Fact({label, value}: {label: string; value: string | null}) {
  return <View>
    <Line text={label} style={styles.note}/>
    <Text numberOfLines={1} allowFontScaling={false} style={styles.fact}>{value ?? '—'}</Text>
  </View>;
}

/** The card itself, from worked-out facts. `at` freezes its clock (off-device shots). */
export const FlightCard = React.memo(function FlightCard({facts, language, width, height, at}: {
  facts: FlightFacts; language: Language; width: number; height: number; at?: number;
}) {
  const text = words[language];
  const arc = Math.max(48, width - PADDING * 4 - (TIME_WIDTH + ARC_AIR) * 2);
  return <View testID="live-home-flight" accessible accessibilityLabel={text.summary(facts)} style={[styles.card, {width, height}]}>
    <View style={styles.header}>
      <View style={styles.title}>
        <Line medium text={facts.code} style={styles.code}/>
        {facts.airline ? <Line text={facts.airline} style={styles.note}/> : null}
      </View>
      <Line text={facts.date} style={styles.date}/>
    </View>
    <View style={styles.window}>
      <View style={styles.air}/>
      {/* fadeDuration 0: the sky is there with the card, not faded in after it. */}
      <Image source={{uri: FLIGHT_SKY}} fadeDuration={0} resizeMode="cover" style={[styles.sky, {width: width - PADDING * 2}]}/>
      <End stop={facts.from}/>
      <View style={styles.flight}>
        <Arc width={arc}/>
        {facts.duration ? <Line text={facts.duration} style={styles.duration}/> : null}
      </View>
      <End stop={facts.to} arriving/>
    </View>
    <View style={styles.footer}>
      <Countdown facts={facts} language={language} at={at}/>
      <View style={styles.facts}>
        <Fact label={text.terminal} value={facts.terminal}/>
        <Fact label={text.gate} value={facts.gate}/>
      </View>
    </View>
  </View>;
});

/** A card that fails to draw leaves the desktop as the stock one has it, instead of handing the whole page back to it. */
class FlightBoundary extends React.Component<{children: React.ReactNode}, {failed: boolean}> {
  state = {failed: false};
  static getDerivedStateFromError() { return {failed: true}; }
  componentDidCatch(error: unknown) { console.warn('FlightCard: render failed, left off the desktop', error); }
  render() { return this.state.failed ? null : this.props.children; }
}

function LiveFlight({pageWidth, language}: {pageWidth: number; language: Language}) {
  const live = useLiveData<LiveValue>(FLIGHT_TOPIC, null);
  const flight = useMemo(() => withLive(FLIGHT, live), [live]);
  const spoken = flight.language === 'auto' ? language : flight.language;
  const facts = useMemo(() => flightFacts(flight, spoken), [flight, spoken]);
  if (!flight.show || !facts) return null;
  const grid = gridMetrics(pageWidth);
  return <View style={styles.place}>
    <FlightCard facts={facts} language={spoken} width={pageWidth - GRID.side * 2} height={grid.rowHeight * ROWS + grid.gap * (ROWS - 1) - CLEAR_OF_FROST}/>
  </View>;
}

/** What the desktop puts above its first row of icons: the flight card, or nothing. */
export function HomeFlight(props: {pageWidth: number; language: Language}) {
  return <FlightBoundary><LiveFlight {...props}/></FlightBoundary>;
}

const styles = StyleSheet.create({
  place: {marginTop: CLEAR_OF_FROST},
  // Surface/900 on the wallpaper, as every Feed card.
  card: {padding: PADDING, borderRadius: 24, backgroundColor: 'rgba(255,255,255,0.92)'},
  // minHeight: a line with nothing to say still keeps its place, so both ends of the route stay level.
  line: {minHeight: 20, fontSize: 14, lineHeight: 20, includeFontPadding: false, color: tone.tertiary},
  gap: {fontFamily: 'TakuDisplay'},
  note: {color: tone.tertiary},

  header: {height: HEADER, flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between'},
  title: {flexDirection: 'row', columnGap: 6},
  code: {color: tone.primary},
  date: {color: tone.secondary},

  window: {
    height: PHOTO, marginTop: PADDING, paddingHorizontal: PADDING, flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between',
  },
  // The photo's own average blue until it has decoded; 1 dp in, so it never shows as a line round the photo's corners.
  air: {position: 'absolute', left: 1, top: 1, right: 1, bottom: 1, borderRadius: 11, backgroundColor: '#BFE0FB'},
  // Sized in dp: on the phone a percentage here would be of the window less its padding, and leave the right edge bare.
  sky: {position: 'absolute', left: 0, top: 0, height: PHOTO, borderRadius: 12},
  arriving: {alignItems: 'flex-end'},
  time: {
    fontFamily: 'TakuDisplay', fontSize: 32, lineHeight: 38, letterSpacing: -0.64, fontVariant: ['tabular-nums'], includeFontPadding: false,
    color: tone.primary,
  },
  // The end dots sit at half the height of the times' digits, which is the middle of the photo.
  flight: {position: 'absolute', left: 0, right: 0, top: PHOTO / 2 + ARC.edge - ARC.height, alignItems: 'center'},
  duration: {minHeight: 16, marginTop: 6, fontSize: 12, lineHeight: 16},

  footer: {marginTop: PADDING, flexDirection: 'row', justifyContent: 'space-between'},
  labelRow: {height: 20, flexDirection: 'row', alignItems: 'center', columnGap: 6},
  attention: {width: 6, height: 6, borderRadius: 3, backgroundColor: ATTENTION},
  // left −2.5: the figures' own left bearing at this size, so the first one stands under its label's edge. Moved, not
  // pulled by a margin: a margin would take that much off the width the line is measured in, and cut the seconds off.
  digits: {
    marginTop: 6, left: -2.5, fontFamily: 'TakuDisplay', fontSize: 48, lineHeight: 54, letterSpacing: 0, fontVariant: ['tabular-nums'],
    includeFontPadding: false, color: tone.primary,
  },
  hanUnit: {fontFamily: 'TakuChinese', fontSize: 14, letterSpacing: 0, color: tone.tertiary},
  hanUnitQuiet: {fontSize: 12},
  latinUnit: {fontSize: 20, letterSpacing: 0, color: tone.tertiary},
  latinUnitQuiet: {fontSize: 14},
  facts: {flexDirection: 'row', columnGap: 24},
  fact: {
    marginTop: 6 + baselineDrop(48, 24), fontFamily: 'TakuDisplay', fontSize: 24, lineHeight: 54, letterSpacing: -0.24, fontVariant: ['tabular-nums'],
    includeFontPadding: false, color: tone.primary,
  },
});
