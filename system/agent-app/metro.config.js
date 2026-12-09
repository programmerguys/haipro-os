const path = require('path');
const { getDefaultConfig } = require('expo/metro-config');
const { applyHmrDebounce } = require('./scripts/metro-hmr-debounce.cjs');
const { applySplitBundle } = require('./scripts/split-bundle.cjs');
const config = getDefaultConfig(__dirname);
// Consume the pinned design team's token file; do not fork a second palette.
config.watchFolders = [path.resolve(__dirname, '../assistant/design-system')];
// Dev HMR fast path (docs/HOT_RELOAD_EXECUTION_CONTRACT.md, M1.2). Metro's graph, HMR protocol and
// transform worker stay as they are. The per-file transformer sends first-party dev sources through
// SWC and everything else (node_modules, production, Flow, worklets, ...) through Expo's Babel
// transformer; HAIPRO_FAST_TRANSFORM=0 restores pure Babel.
config.transformer.babelTransformerPath = require.resolve('./scripts/metro-fast-transformer.cjs');
// Metro batches HMR file changes for a fixed 50 ms; HAIPRO_HMR_DEBOUNCE_MS (default 8) replaces it.
applyHmrDebounce({ appRoot: __dirname });
// Production two-layer split (M1.3): HAIPRO_SPLIT_LAYER=vendor|app serialises one layer with stable,
// layer-segmented module ids (scripts/build-split-hbc.cjs drives it). Unset: the APK bundle is unchanged.
applySplitBundle(config, { projectRoot: __dirname });
module.exports = config;
