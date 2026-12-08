import test from 'node:test';
import assert from 'node:assert/strict';
import {registerHooks} from 'node:module';
import {existsSync, readFileSync} from 'node:fs';
import ts from 'typescript';

// Exhaustive geometry, proportion, and animation-smoothness tests for TakuBotAvatar and BotAvatar.
// Covers every expression in FACE_POSES, every keyframe of motionPlanFor, and every rendered size
// of both components (capturing actual Animated.timing / Animated.spring targets from useEffect).
const runtime = {effects: [], timings: [], springs: []};
globalThis[Symbol.for('taku.avatar-face-test')] = runtime;
const access = "const runtime = globalThis[Symbol.for('taku.avatar-face-test')];";
const moduleUrl = source => `data:text/javascript,${encodeURIComponent(`${access}\n${source}`)}`;
const stub = names => moduleUrl(names.map(name => `export const ${name} = '${name}';`).join('\n'));

const mocks = new Map([
  ['react', moduleUrl(`
    export const Fragment = 'Fragment';
    export const createElement = (type, props, ...children) => ({type, props: {...props, ...(children.length ? {children: children.length === 1 ? children[0] : children} : {})}});
    export const memo = component => component;
    export const useEffect = fn => { runtime.effects.push(fn); };
    export const useRef = value => ({current: value});
    export const useMemo = build => build();
    export const useCallback = fn => fn;
    export const useState = initial => [typeof initial === 'function' ? initial() : initial, () => {}];
    export const useSyncExternalStore = (_subscribe, snapshot) => snapshot();
    export default {createElement, Fragment};
  `)],
  ['react-native', moduleUrl(`
    export const View = 'View', Text = 'Text';
    export const Appearance = {getColorScheme: () => 'light', addChangeListener: () => ({remove() {}})};
    export const Platform = {OS: 'android', select: v => v.android ?? v.default};
    export const StyleSheet = {create: value => value, hairlineWidth: 1, absoluteFill: {}};
    class Value {
      constructor(v) { this.v = v; this._value = v; }
      setValue(v) { this.v = v; this._value = v; }
      interpolate() { return this; }
    }
    const composite = {start() {}, stop() {}};
    export const Animated = {
      View: 'Animated.View',
      Value,
      add: (a, b) => ({op: 'add', a, b, interpolate() { return this; }}),
      multiply: (a, b) => ({op: 'multiply', a, b, interpolate() { return this; }}),
      timing: (value, config) => { runtime.timings.push({value, config}); return composite; },
      spring: (value, config) => { runtime.springs.push({value, config}); return composite; },
      delay: () => composite,
      parallel: () => composite,
      sequence: () => composite,
      loop: () => composite,
    };
    export const Easing = {
      inOut: f => f,
      in: f => f,
      out: f => f,
      sin: t => t,
      quad: t => t,
      cubic: t => t,
      linear: t => t,
    };
  `)],
  ['react-native-svg', moduleUrl(`export default 'Svg'; export const Path = 'Path', Circle = 'Circle', Rect = 'Rect';`)],
  ['./ChromeIcon', stub(['ChromeIcon'])],
  ['./WorkingDots', stub(['WorkingDots'])],
  ['./useMotionAllowed', moduleUrl(`export const useMotionAllowed = () => true;`)],
]);

const root = new URL('../', import.meta.url).href;
registerHooks({
  resolve(specifier, context, nextResolve) {
    if (mocks.has(specifier) && context.parentURL?.startsWith(root)) return {url: mocks.get(specifier), shortCircuit: true};
    if (context.parentURL?.startsWith(root) && specifier.startsWith('.') && !/\.[a-z]+$/i.test(specifier)) {
      for (const suffix of ['.tsx', '.ts', '/index.ts']) {
        const url = new URL(`${specifier}${suffix}`, context.parentURL);
        if (existsSync(url)) return {url: url.href, shortCircuit: true};
      }
    }
    if (mocks.has(specifier)) return {url: mocks.get(specifier), shortCircuit: true};
    return nextResolve(specifier, context);
  },
  load(url, context, nextLoad) {
    if (url.startsWith('file:') && url.endsWith('.json')) return {format: 'module', shortCircuit: true, source: `export default ${readFileSync(new URL(url), 'utf8')};`};
    if (url.startsWith(root) && /\.tsx?$/.test(url)) return {format: 'module', shortCircuit: true,
      source: ts.transpileModule(readFileSync(new URL(url), 'utf8'), {compilerOptions: {jsx: ts.JsxEmit.React, module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022}}).outputText};
    return nextLoad(url, context);
  },
});

const {AVATAR_EXPRESSIONS} = await import('./avatarExpression.ts');
const {
  EYE_GAP, EYE_HEIGHT, EYE_WIDTH, FACE_POSES, FACE_RADIUS, FACE_SIZE, POSE_SPRING, motionPlanFor, scaledRigLayout,
} = await import('./avatarFace.ts');
const {TakuBotAvatar} = await import('./TakuBotAvatar.tsx');
const {BotAvatar} = await import('./BotAvatar.tsx');

function* walk(node) {
  if (node == null || typeof node !== 'object') return;
  if (Array.isArray(node)) { for (const child of node) yield* walk(child); return; }
  yield node;
  yield* walk(node.props?.children);
}

function flattenStyle(style) {
  if (!style) return {};
  if (Array.isArray(style)) return Object.assign({}, ...style.map(flattenStyle));
  return typeof style === 'object' ? style : {};
}

/** Checks whether point (x, y) lies inside the 80×80 rounded-square face (with borderRadius 24) by at least `margin` dp. */
function insideRoundedFace(x, y, margin = 4) {
  if (x < margin || x > FACE_SIZE - margin || y < margin || y > FACE_SIZE - margin) return false;
  const r = FACE_RADIUS;
  const cx = x < r ? r : x > FACE_SIZE - r ? FACE_SIZE - r : x;
  const cy = y < r ? r : y > FACE_SIZE - r ? FACE_SIZE - r : y;
  const dx = x - cx, dy = y - cy;
  return Math.hypot(dx, dy) <= r - margin;
}

test('every FACE_POSES expression and motionPlanFor keyframe keeps natural eye proportions inside the face', () => {
  for (const name of AVATAR_EXPRESSIONS) {
    const pose = FACE_POSES[name];
    const plan = motionPlanFor(pose.motion);
    assert.ok(plan.steps.length > 0, `${name}: motion has steps`);

    const state = {mx: 0, my: 0, ms: 0, mt: 0};
    const keyframes = [{...state}];
    for (const step of plan.steps) {
      assert.ok(step.duration >= 100, `${name}: step duration ${step.duration}ms is smooth (no snap jump)`);
      if (step.type === 'to') {
        if (step.mx !== undefined) state.mx = step.mx;
        if (step.my !== undefined) state.my = step.my;
        if (step.ms !== undefined) state.ms = step.ms;
        if (step.mt !== undefined) state.mt = step.mt;
        keyframes.push({...state});
      }
    }

    // Every motion (looping or one-shot) must settle cleanly back to zero micro-offset.
    assert.deepEqual(state, {mx: 0, my: 0, ms: 0, mt: 0}, `${name} (${pose.motion}): returns cleanly to rest with no seam`);

    for (const kf of keyframes) {
      const scale = pose.scale + kf.ms;
      const gx = pose.gaze.x + kf.mx;
      const gy = pose.gaze.y + kf.my;
      const tilt = pose.tilt + kf.mt;

      assert.ok(scale >= 0.92 && scale <= 1.06, `${name}: effective scale ${scale} stays in [0.92, 1.06]`);
      assert.ok(Math.abs(kf.ms) <= 0.04, `${name}: micro scale delta ${kf.ms} stays restrained`);
      assert.ok(Math.abs(gx) <= 13, `${name}: horizontal gaze ${gx} stays in safe zone`);
      assert.ok(Math.abs(gy) <= 12, `${name}: vertical gaze ${gy} stays in safe zone`);
      assert.ok(Math.abs(tilt) <= 10, `${name}: tilt ${tilt}° stays restrained`);

      const pairHalfW = ((EYE_WIDTH * 2 + EYE_GAP) * scale) / 2;
      for (const side of ['left', 'right']) {
        const eye = pose[side];
        const effW = EYE_WIDTH * scale;
        const effH = EYE_HEIGHT * eye.open * scale;
        assert.ok(effW >= 9.2 && effW <= 10.6, `${name}.${side}: eye width ${effW.toFixed(2)}dp stays natural`);
        assert.ok(effH >= 16.5 && effH <= 27, `${name}.${side}: eye height ${effH.toFixed(2)}dp stays natural`);
        assert.ok(effW / FACE_SIZE >= 0.115 && effW / FACE_SIZE <= 0.133, `${name}.${side}: width ratio stays natural`);
        assert.ok(effH / FACE_SIZE >= 0.205 && effH / FACE_SIZE <= 0.34, `${name}.${side}: height ratio stays natural`);

        const eyeHalfH = effH / 2;
        const cx = FACE_SIZE / 2 + gx;
        const cy = FACE_SIZE / 2 + gy;
        const xMin = side === 'left' ? cx - pairHalfW : cx + pairHalfW - effW;
        const xMax = xMin + effW;
        const yMin = cy - eyeHalfH;
        const yMax = cy + eyeHalfH;
        for (const [px, py] of [[xMin, yMin], [xMax, yMin], [xMin, yMax], [xMax, yMax]]) {
          assert.ok(insideRoundedFace(px, py, 4), `${name}.${side}: eye corner (${px.toFixed(1)}, ${py.toFixed(1)}) stays inside face`);
        }
      }
    }
  }
});

test('POSE_SPRING is well-damped so transitions feel silky without rubbery overshoot', () => {
  const zeta = POSE_SPRING.damping / (2 * Math.sqrt(POSE_SPRING.stiffness * POSE_SPRING.mass));
  assert.ok(zeta >= 0.72 && zeta <= 1.0, `damping ratio ${zeta.toFixed(3)} is well-damped`);
});

test('TakuBotAvatar renders centered, properly scaled eyes with bounded animations across sizes and expressions', () => {
  for (const size of [40, 64, 80]) {
    for (const expression of AVATAR_EXPRESSIONS) {
      runtime.effects = [];
      runtime.timings = [];
      runtime.springs = [];

      const tree = TakuBotAvatar({state: expression === 'idle' ? 'idle' : 'working', expression, size, badge: false});
      for (const fn of runtime.effects) {
        const cleanup = fn();
        if (typeof cleanup === 'function') cleanup();
      }

      const nodes = [...walk(tree)];
      for (const node of nodes) {
        const style = flattenStyle(node.props?.style);
        assert.equal(style.transformOrigin, undefined, `TakuBotAvatar(${size}, ${expression}): never relies on transformOrigin`);
      }

      if (size !== FACE_SIZE) {
        const expected = scaledRigLayout(size);
        const wrapper = nodes.find(n => {
          const s = flattenStyle(n.props?.style);
          return s.width === FACE_SIZE && s.height === FACE_SIZE && Array.isArray(s.transform) && s.transform.some(t => t.scale === expected.scale);
        });
        assert.ok(wrapper, `TakuBotAvatar(${size}, ${expression}): has centered 80×80 scaled rig`);
        const ws = flattenStyle(wrapper.props.style);
        assert.equal(ws.left, expected.offset);
        assert.equal(ws.top, expected.offset);
      }

      // Inspect the eyes Animated.View scale expression and all Animated.timing / spring targets on its scale values.
      const faceNode = nodes.find(n => n.props?.testID === `taku-bot-face-${expression}`);
      assert.ok(faceNode, `TakuBotAvatar(${size}, ${expression}): renders face node`);
      const scaleEntry = flattenStyle(faceNode.props.style).transform.find(t => 'scale' in t);
      const {a: baseScaleVal, b: microScaleVal} = scaleEntry.scale;

      for (const {value, config} of runtime.timings) {
        assert.ok(config.duration >= 70, `TakuBotAvatar(${expression}): timing duration ${config.duration}ms is non-instant`);
        if (value === microScaleVal) {
          assert.ok(Math.abs(config.toValue) <= 0.04, `TakuBotAvatar(${expression}): micro scale ${config.toValue} stays tiny`);
        }
      }
      for (const {value, config} of runtime.springs) {
        if (value === baseScaleVal) {
          assert.ok(config.toValue >= 0.94 && config.toValue <= 1.04, `TakuBotAvatar(${expression}): base scale ${config.toValue} stays natural`);
        }
      }
    }
  }
});

test('BotAvatar renders centered, properly scaled eyes and never blows up scale across sizes and expressions', () => {
  for (const size of [32, 40, 44, 64]) {
    const faceSize = (size * 32) / 48;
    const expected = scaledRigLayout(faceSize);
    for (const expression of AVATAR_EXPRESSIONS.filter(e => e !== 'idle')) {
      for (const icon of ['folder', 'code', 'chart']) {
        runtime.effects = [];
        runtime.timings = [];
        runtime.springs = [];

        const tree = BotAvatar({icon, size, mood: expression});
        for (const fn of runtime.effects) {
          const cleanup = fn();
          if (typeof cleanup === 'function') cleanup();
        }

        const nodes = [...walk(tree)];
        for (const node of nodes) {
          const style = flattenStyle(node.props?.style);
          assert.equal(style.transformOrigin, undefined, `BotAvatar(${icon}, ${size}, ${expression}): never relies on transformOrigin`);
        }

        // For non-shades icons, verify centered 80×80 rig scaling matches resting idle SVG eye ratio (0.125w × 0.30h).
        if (icon !== 'chart') {
          const rigBox = nodes.find(n => {
            const s = flattenStyle(n.props?.style);
            return s.width === FACE_SIZE && s.height === FACE_SIZE && Array.isArray(s.transform) && s.transform.some(t => t.scale === expected.scale);
          });
          assert.ok(rigBox, `BotAvatar(${icon}, ${size}, ${expression}): has centered 80×80 scaled rig`);
          const rs = flattenStyle(rigBox.props.style);
          assert.equal(rs.left, expected.offset);
          assert.equal(rs.top, expected.offset);
          assert.ok(Math.abs((EYE_WIDTH * expected.scale) / faceSize - 4 / 32) < 1e-9, 'active eye width ratio matches idle SVG');
          assert.ok(Math.abs((EYE_HEIGHT * expected.scale) / faceSize - 9.6 / 32) < 1e-9, 'active eye height ratio matches idle SVG');
        }

        // Verify the scale Animated.Value targets (catches the previous BotAvatar breathe ms=3 -> 4x scale bug!).
        const animatedWithScale = nodes.find(n => {
          const t = flattenStyle(n.props?.style).transform;
          return Array.isArray(t) && t.some(entry => entry && typeof entry.scale === 'object' && entry.scale?.op === 'add');
        });
        assert.ok(animatedWithScale, `BotAvatar(${icon}, ${size}, ${expression}): has animated scale transform`);
        const scaleEntry = flattenStyle(animatedWithScale.props.style).transform.find(t => 'scale' in t);
        const {a: baseScaleVal, b: microScaleVal} = scaleEntry.scale;

        for (const {value, config} of runtime.timings) {
          assert.ok(config.duration >= 70, `BotAvatar(${icon}, ${expression}): timing duration ${config.duration}ms is non-instant`);
          if (value === microScaleVal) {
            assert.ok(Math.abs(config.toValue) <= 0.04, `BotAvatar(${icon}, ${expression}): micro scale ${config.toValue} never blows up`);
          }
        }
        for (const {value, config} of runtime.springs) {
          if (value === baseScaleVal) {
            assert.ok(config.toValue >= 0.94 && config.toValue <= 1.04, `BotAvatar(${icon}, ${expression}): base scale ${config.toValue} stays natural`);
          }
        }
      }
    }
  }
});
