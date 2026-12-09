const { test } = require('node:test');
const assert = require('node:assert/strict');
const {
  configureProject, configureProperties, configureWrapper, configureDebugManifest, readTargetSdk, GRADLE_SHA256,
} = require('./withTakuBuildTools')._test;

test('keeps default SDK versions unless an override is explicit and removes stale experiment settings', () => {
  const original = [{ type: 'property', key: 'android.useAndroidX', value: 'true' }];
  const experiment = configureProperties(original, {
    TAKU_NDK_VERSION: '28.0.13004108', TAKU_CMAKE_VERSION: '3.31.6',
  });
  assert.equal(experiment.find((item) => item.key === 'taku.ndkVersion').value, '28.0.13004108');
  const target = { type: 'property', key: 'android.targetSdkVersion', value: '37' };
  assert.deepEqual(configureProperties(experiment, {}), [...original, target]);
  assert.throws(() => configureProperties(original, { TAKU_NDK_VERSION: '../ndk' }));
});

test('pins the official archive checksum and refuses a distribution change without review', () => {
  const template = 'distributionUrl=https\\://services.gradle.org/distributions/gradle-9.4.1-bin.zip\nnetworkTimeout=10000\n';
  const configured = configureWrapper(template);
  assert.ok(configured.includes(`distributionSha256Sum=${GRADLE_SHA256}`));
  assert.ok(configured.includes('networkTimeout=120000'));
  assert.equal(configureWrapper(configured), configured);
  assert.throws(() => configureWrapper(template.replace('9.4.1', '9.6.1')));
});

test('applies the root override before Expo resolves defaults and repeated prebuild is idempotent', () => {
  const template = 'buildscript { }\napply plugin: "expo-root-project"\n';
  const configured = configureProject(template);
  assert.ok(configured.indexOf('ext.ndkVersion = takuNdkVersion') < configured.indexOf('apply plugin: "expo-root-project"'));
  assert.equal(configureProject(configured), configured);
  assert.throws(() => configureProject('plugins { id("other") }'));
});

test('targets Android 17 (API 37) by default, TAKU_TARGET_SDK=36 rolls back, nothing else is accepted', () => {
  const props = (env) => configureProperties([], env).find((item) => item.key === 'android.targetSdkVersion').value;
  assert.equal(props({}), '37');
  assert.equal(props({ TAKU_TARGET_SDK: '36' }), '36');
  assert.equal(readTargetSdk(''), '37');
  for (const bad of ['35', '38', '37.0', 'latest', '3 7']) assert.throws(() => readTargetSdk(bad), /TAKU_TARGET_SDK/);
  // A previous prebuild's value is replaced, never duplicated.
  const twice = configureProperties(configureProperties([], { TAKU_TARGET_SDK: '36' }), {});
  assert.deepEqual(twice.filter((item) => item.key === 'android.targetSdkVersion').map((item) => item.value), ['37']);
});

test('declares ACCESS_LOCAL_NETWORK for Metro in the debug manifest only, idempotently', () => {
  const template = '<manifest xmlns:android="http://schemas.android.com/apk/res/android"\n    xmlns:tools="http://schemas.android.com/tools">\n\n    <uses-permission android:name="android.permission.SYSTEM_ALERT_WINDOW"/>\n</manifest>\n';
  const configured = configureDebugManifest(template);
  assert.match(configured, /<uses-permission android:name="android.permission.ACCESS_LOCAL_NETWORK"\/>/);
  assert.ok(configured.indexOf('ACCESS_LOCAL_NETWORK') > configured.indexOf('<manifest'));
  assert.equal(configureDebugManifest(configured), configured);
  assert.throws(() => configureDebugManifest('<resources/>'));
});
