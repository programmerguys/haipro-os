'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');

const {
  APP_ROOT,
  isProductionInvocation,
  resolveTransformMode,
  applyTransformMode,
} = require('./metro-transform-mode.cjs');
const appConfigFn = require('../app.config.js');
const staticAppJson = require('../app.json');

const resolveApp = id => require.resolve(id, {paths: [APP_ROOT]});

test('production invocations always force stock Babel even when fast-track env vars are set', () => {
  const prodCases = [
    {env: {NODE_ENV: 'production', HAIPRO_NOXCTURNAL: '1'}, argv: ['node', 'expo', 'start']},
    {env: {CI: '1', HAIPRO_FAST_TRANSFORM: 'swc'}, argv: ['node', 'expo', 'start']},
    {env: {CI: 'true', HAIPRO_NOXCTURNAL: '1'}, argv: ['node', 'expo', 'start']},
    {env: {HAIPRO_SPLIT_LAYER: 'app', HAIPRO_NOXCTURNAL: '1'}, argv: ['node', 'expo', 'start']},
    {env: {HAIPRO_NOXCTURNAL: '1'}, argv: ['node', 'expo', 'export:embed', '--platform', 'android']},
    {env: {HAIPRO_FAST_TRANSFORM: 'swc'}, argv: ['node', 'expo', 'export', '--platform', 'android']},
    {env: {HAIPRO_NOXCTURNAL: '1'}, argv: ['node', 'expo', 'prebuild', '--platform', 'android']},
    {env: {HAIPRO_NOXCTURNAL: '1'}, argv: ['node', 'expo', 'start', '--dev', 'false']},
    {env: {HAIPRO_NOXCTURNAL: '1'}, argv: ['node', 'expo', 'start', '--dev=false']},
  ];

  for (const {env, argv} of prodCases) {
    assert.equal(isProductionInvocation(env, argv), true);
    const decision = resolveTransformMode({env, argv, appRoot: APP_ROOT});
    assert.equal(decision.mode, 'babel');
    assert.equal(decision.production, true);
    const config = {transformer: {babelTransformerPath: 'default-expo-babel'}};
    applyTransformMode(config, {env, argv, appRoot: APP_ROOT});
    assert.equal(config.transformer.unstable_noxcturnalTransformWorker, false);
    assert.equal(config.transformer.babelTransformerPath, 'default-expo-babel');
  }
});

test('dev default selects Noxcturnal and preserves Expo default babelTransformerPath', () => {
  const {getDefaultConfig} = require(resolveApp('expo/metro-config'));
  const config = getDefaultConfig(APP_ROOT);
  const stockBabelPath = config.transformer.babelTransformerPath;

  const decision = applyTransformMode(config, {env: {}, argv: ['node', 'expo', 'start'], appRoot: APP_ROOT});
  assert.equal(decision.mode, 'noxcturnal');
  assert.equal(decision.production, false);
  assert.equal(config.transformer.unstable_noxcturnalTransformWorker, true);
  assert.equal(config.transformer.babelTransformerPath, stockBabelPath, 'must not override default Expo babel transformer');
});

test('HAIPRO_FAST_TRANSFORM=swc selects M1.2 SWC transformer and disables Noxcturnal', () => {
  const config = {transformer: {babelTransformerPath: 'default-expo-babel'}};
  const decision = applyTransformMode(config, {
    env: {HAIPRO_FAST_TRANSFORM: 'swc'},
    argv: ['node', 'expo', 'start'],
    appRoot: APP_ROOT,
    resolve: id => `/resolved/${id}`,
  });
  assert.equal(decision.mode, 'swc');
  assert.equal(decision.explicit, true);
  assert.equal(config.transformer.unstable_noxcturnalTransformWorker, false);
  assert.equal(config.transformer.babelTransformerPath, path.join(__dirname, 'metro-fast-transformer.cjs'));
});

test('HAIPRO_FAST_TRANSFORM=0|babel and HAIPRO_NOXCTURNAL=0 select stock Babel in dev', () => {
  for (const env of [{HAIPRO_FAST_TRANSFORM: '0'}, {HAIPRO_FAST_TRANSFORM: 'babel'}, {HAIPRO_NOXCTURNAL: '0'}]) {
    const config = {transformer: {babelTransformerPath: 'default-expo-babel'}};
    const decision = applyTransformMode(config, {env, argv: ['node', 'expo', 'start'], appRoot: APP_ROOT});
    assert.equal(decision.mode, 'babel');
    assert.equal(config.transformer.unstable_noxcturnalTransformWorker, false);
    assert.equal(config.transformer.babelTransformerPath, 'default-expo-babel');
  }
});

test('explicit fast-track requests throw loudly at startup when native dependency is missing', () => {
  const missingResolve = id => { throw new Error(`Cannot find module '${id}'`); };

  assert.throws(
    () => resolveTransformMode({
      env: {HAIPRO_NOXCTURNAL: '1'},
      argv: ['node', 'expo', 'start'],
      appRoot: APP_ROOT,
      resolve: missingResolve,
    }),
    /Fast transform track "noxcturnal" was explicitly requested.*noxcturnal/,
  );

  assert.throws(
    () => resolveTransformMode({
      env: {HAIPRO_FAST_TRANSFORM: 'noxcturnal'},
      argv: ['node', 'expo', 'start'],
      appRoot: APP_ROOT,
      resolve: missingResolve,
    }),
    /Fast transform track "noxcturnal" was explicitly requested.*noxcturnal/,
  );

  assert.throws(
    () => resolveTransformMode({
      env: {HAIPRO_FAST_TRANSFORM: 'swc'},
      argv: ['node', 'expo', 'start'],
      appRoot: APP_ROOT,
      resolve: missingResolve,
    }),
    /Fast transform track "swc" was explicitly requested.*@swc\/core/,
  );
});

test('app.config.js wraps app.json and omits noxcturnalTransformWorker outside dev noxcturnal mode', () => {
  const prevNodeEnv = process.env.NODE_ENV;
  const prevCi = process.env.CI;
  const prevNox = process.env.HAIPRO_NOXCTURNAL;
  const prevFast = process.env.HAIPRO_FAST_TRANSFORM;
  try {
    delete process.env.NODE_ENV;
    delete process.env.CI;
    delete process.env.HAIPRO_NOXCTURNAL;
    delete process.env.HAIPRO_FAST_TRANSFORM;
    const devConfig = appConfigFn({config: staticAppJson.expo});
    assert.equal(devConfig.name, staticAppJson.expo.name);
    assert.equal(devConfig.experiments.autolinkingModuleResolution, true);
    assert.equal(devConfig.experiments.noxcturnalTransformWorker, true);

    process.env.NODE_ENV = 'production';
    const prodConfig = appConfigFn({config: staticAppJson.expo});
    assert.equal('noxcturnalTransformWorker' in prodConfig.experiments, false);
    assert.deepEqual(prodConfig.experiments, staticAppJson.expo.experiments);

    delete process.env.NODE_ENV;
    process.env.CI = '1';
    const ciConfig = appConfigFn({config: staticAppJson.expo});
    assert.equal('noxcturnalTransformWorker' in ciConfig.experiments, false);
    assert.deepEqual(ciConfig.experiments, staticAppJson.expo.experiments);
  } finally {
    if (prevNodeEnv === undefined) delete process.env.NODE_ENV; else process.env.NODE_ENV = prevNodeEnv;
    if (prevCi === undefined) delete process.env.CI; else process.env.CI = prevCi;
    if (prevNox === undefined) delete process.env.HAIPRO_NOXCTURNAL; else process.env.HAIPRO_NOXCTURNAL = prevNox;
    if (prevFast === undefined) delete process.env.HAIPRO_FAST_TRANSFORM; else process.env.HAIPRO_FAST_TRANSFORM = prevFast;
  }
});

test('real Expo 58 Noxcturnal transforms first-party TSX without custom-babel-transformer fallback', () => {
  const {getDefaultConfig} = require(resolveApp('expo/metro-config'));
  const {transformFileFullyWithNoxcturnalSync} = require(resolveApp('@expo/metro-config/build/transform-worker/noxcturnal/noxcturnal-transformer'));
  const config = getDefaultConfig(APP_ROOT);
  applyTransformMode(config, {env: {}, argv: ['node', 'expo', 'start'], appRoot: APP_ROOT});

  const file = 'src/components/ReplyMenu.tsx';
  const source = fs.readFileSync(path.join(APP_ROOT, file), 'utf8');
  const result = transformFileFullyWithNoxcturnalSync({
    filename: file,
    source,
    projectRoot: APP_ROOT,
    config: config.transformer,
    options: {
      dev: true,
      hot: true,
      minify: false,
      platform: 'android',
      type: 'module',
      experimentalImportSupport: true,
      unstable_transformProfile: 'hermes-stable',
      customTransformOptions: {engine: 'hermes', routerRoot: 'src/app', baseUrl: ''},
    },
    enableBabelRuntime: config.transformer.enableBabelRuntime,
    hasNonDefaultBabelConfig: false,
    isDefaultExpoTransformer: true,
  });

  assert.equal(result.status, 'complete', `Expected Noxcturnal complete, got ${result.status}: ${result.reason ?? ''}`);
  assert.match(result.result.code, /\$RefreshReg\$/);
});
