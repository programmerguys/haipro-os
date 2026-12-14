const { withAndroidManifest, withAndroidStyles, withDangerousMod, withMainActivity, withMainApplication } = require('@expo/config-plugins');
const fs = require('node:fs/promises');
const path = require('node:path');

// Full conversations are a system surface. Keep explicit intents and deep links, and let
// package-only callers (including older lock screens) resolve the conversation before Live Lab.
function configureSystemConversation(app) {
  const activity = app?.activity?.find(({ $ }) =>
    $['android:name'] === '.MainActivity' || $['android:name'] === 'org.agentos.agent.MainActivity');
  if (!activity) throw new Error('Taku: expected the system conversation MainActivity.');
  activity.$['android:excludeFromRecents'] = 'true';
  const main = 'android.intent.action.MAIN';
  const launcher = 'android.intent.category.LAUNCHER';
  const info = 'android.intent.category.INFO';
  let registered = false;
  for (const filter of activity['intent-filter'] ?? []) {
    if (!filter.action?.some(({ $ }) => $['android:name'] === main)) continue;
    for (const category of filter.category ?? []) {
      const name = category.$['android:name'];
      if (name === launcher) category.$['android:name'] = info;
      if (name === launcher || name === info) registered = true;
    }
  }
  if (!registered) throw new Error('Taku: expected a MAIN entry for the system conversation.');
  return app;
}

function configureTranslucentThemes(styles) {
  // The launch and runtime themes must both keep the previous Activity available for blur.
  for (const name of ['AppTheme', 'Theme.App.SplashScreen']) {
    const theme = styles.resources.style?.find((style) => style.$.name === name);
    if (!theme) throw new Error(`Taku Agent: expected Android theme ${name}; review the Expo template.`);
    theme.item ??= [];
    for (const [attribute, value] of Object.entries({
      'android:windowIsTranslucent': 'true',
      'android:windowBackground': '@color/taku_conversation_background',
      'android:windowLightStatusBar': 'true',
    })) {
      const item = theme.item.find((item) => item.$.name === attribute);
      if (item) item._ = value;
      else theme.item.push({ $: { name: attribute }, _: value });
    }
  }
  return styles;
}

function configureConversationActivity(contents) {
  return configurePickerState(configureConversationRoutes(contents));
}

function configureConversationRoutes(contents) {
  const activity = 'class MainActivity : ReactActivity() {';
  const create = '  override fun onCreate(savedInstanceState: Bundle?) {';
  const initializeVoice = '    org.agentos.agent.home.assistant.AssistantSession.get(this)';
  const capture = '    ConversationDrafts.offer(intent.getStringExtra(ConversationDrafts.EXTRA_DRAFT))\n' +
    '    intent.removeExtra(ConversationDrafts.EXTRA_DRAFT)';
  if (!contents.includes('import android.os.Bundle') || !contents.includes(activity) || !contents.includes(create)) {
    throw new Error('Taku routes: expected Expo activity lifecycle hooks; review the generated template.');
  }
  if (contents.includes('PanelLaunchIntents.restore(')) {
    return contents.includes(initializeVoice) ? contents : contents.replace(create, `${create}\n${initializeVoice}`);
  }
  if (contents.includes('ConversationDrafts.offer(')) {
    const previous = `  override fun onNewIntent(intent: Intent) {\n${capture}\n` +
      '    if (!intent.getStringExtra(TakuAgentModule.EXTRA_THREAD_ID).isNullOrBlank()) setIntent(intent)\n' +
      '    super.onNewIntent(intent)\n  }\n';
    if (!contents.includes(previous) || !contents.includes(`${create}\n${capture}`)) {
      throw new Error('Taku routes: expected the previous draft lifecycle hooks.');
    }
    contents = contents.replace(previous, '').replace(`${create}\n${capture}`, create);
  } else {
    contents = contents.replace('import android.os.Bundle',
      'import android.os.Bundle\nimport android.content.Intent\nimport org.agentos.agent.bridge.ConversationDrafts\nimport org.agentos.agent.bridge.TakuAgentModule');
  }
  contents = contents.replace('import org.agentos.agent.bridge.TakuAgentModule',
    'import org.agentos.agent.bridge.TakuAgentModule\nimport org.agentos.agent.bridge.PanelLaunchIntents');
  contents = contents.replace(activity, `${activity}\n  override fun onNewIntent(intent: Intent) {\n${capture}\n` +
    '    if (!intent.getStringExtra(TakuAgentModule.EXTRA_THREAD_ID).isNullOrBlank()) {\n' +
    '      PanelLaunchIntents.prepare(intent)\n' +
    '      PanelLaunchIntents.discardConsumed(this, intent)\n' +
    '      setIntent(intent)\n' +
    '    } else if (intent.data != null || getIntent()?.data != null) {\n' +
    '      setIntent(intent)\n    }\n    super.onNewIntent(intent)\n  }\n\n' +
    '  override fun onSaveInstanceState(outState: Bundle) {\n' +
    '    PanelLaunchIntents.save(this, outState)\n    super.onSaveInstanceState(outState)\n  }\n');
  return contents.replace(create, `${create}\n${initializeVoice}\n    PanelLaunchIntents.restore(this, savedInstanceState)\n${capture}`);
}

function configurePickerState(contents) {
  if (contents.includes('ComposerPickerState.restore(')) return contents;
  if (!contents.includes('super.onCreate(null)')) {
    throw new Error('Taku picker: expected Expo null saved-state hook; review activity result restoration.');
  }
  // Expo intentionally does not restore React navigation fragments. Preserve the Android
  // result registry separately so external camera/document results survive process death.
  contents = contents.replace('import android.os.Bundle',
    'import android.os.Bundle\nimport org.agentos.agent.bridge.ComposerPickerState');
  contents = contents.replace('super.onCreate(null)',
    'ComposerPickerState.restore(this, savedInstanceState)\n    super.onCreate(null)');
  const save = '  override fun onSaveInstanceState(outState: Bundle) {';
  if (contents.includes(save)) return contents.replace(save, `${save}\n    ComposerPickerState.save(this, outState)`);
  // The conversation hook below creates onSaveInstanceState on first generation.
  return contents;
}

// Android also creates the Application in a bound isolated process. The evaluator
// must never boot Expo, initialize an RN host, or call the normal app lifecycle.
function configureIsolatedRuntime(contents) {
  const guard = 'if (android.os.Build.VERSION.SDK_INT >= 28 && android.os.Process.isIsolated()) return';
  contents = contents.split(`\n    ${guard}`).join('');
  for (const anchor of ['super.onCreate()', 'super.onConfigurationChanged(newConfig)']) {
    const target = `    ${anchor}`;
    if (!contents.includes(target) || contents.indexOf(target) !== contents.lastIndexOf(target)) {
      throw new Error('Taku isolated runtime: expected a unique Application lifecycle hook.');
    }
    // Always move the guard to the first line after super, even when another mod
    // regenerated the Android font block in between during an incremental build.
    contents = contents.replace(target, `${target}\n    ${guard}`);
  }
  return contents;
}

module.exports = function withTakuAgent(config) {
  config = withMainApplication(config, (result) => {
    if (result.modResults.language !== 'kt') throw new Error('Taku regions require a Kotlin Application.');
    result.modResults.contents = configureIsolatedRuntime(result.modResults.contents);
    return result;
  });
  config = withMainActivity(config, (result) => {
    if (result.modResults.language !== 'kt') throw new Error('Taku drafts require the Kotlin Expo activity template.');
    result.modResults.contents = configureConversationActivity(result.modResults.contents);
    return result;
  });
  config = withDangerousMod(config, ['android', async (result) => {
    // Keep the existing Taku Logo Kit adaptive icon, including monochrome support.
    const source = path.resolve(result.modRequest.projectRoot, '../assistant/res');
    const target = path.join(result.modRequest.platformProjectRoot, 'app/src/main/res');
    for (const relative of [
      'drawable/ic_launcher_foreground.xml', 'drawable/ic_launcher_monochrome.xml',
      'values/ic_launcher_background.xml',
      'mipmap-anydpi-v26/ic_launcher.xml', 'mipmap-anydpi-v26/ic_launcher_round.xml',
    ]) {
      await fs.mkdir(path.dirname(path.join(target, relative)), {recursive: true});
      await fs.copyFile(path.join(source, relative), path.join(target, relative));
    }
    return result;
  }]);
  config = withAndroidManifest(config, (result) => {
    const manifest = result.modResults.manifest;
    manifest.queries ??= [];
    if (!manifest.queries.length) manifest.queries.push({});
    manifest.queries[0].package ??= [];
    if (!manifest.queries[0].package.some((p) => p.$?.['android:name'] === 'org.agentos.assistant')) {
      manifest.queries[0].package.push({ $: { 'android:name': 'org.agentos.assistant' } });
    }
    const app = manifest.application?.[0];
    configureSystemConversation(app);
    app.$['android:allowBackup'] = 'false';
    app.$['android:usesCleartextTraffic'] = 'false';
    return result;
  });
  return withAndroidStyles(config, (result) => {
    result.modResults = configureTranslucentThemes(result.modResults);
    return result;
  });
};

module.exports._test = { configureTranslucentThemes, configureConversationActivity, configureSystemConversation, configureIsolatedRuntime };
