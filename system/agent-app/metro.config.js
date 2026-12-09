const path = require('path');
const { getDefaultConfig } = require('expo/metro-config');
const { applyHmrDebounce } = require('./scripts/metro-hmr-debounce.cjs');
const { applySplitBundle } = require('./scripts/split-bundle.cjs');
const { applyTransformMode } = require('./scripts/metro-transform-mode.cjs');
const config = getDefaultConfig(__dirname);
// Consume the pinned design team's token file; do not fork a second palette.
config.watchFolders = [path.resolve(__dirname, '../assistant/design-system')];
// Dev transform fast path (Fable 5.2 PR-4 / M1.2):
// - Dev default: Expo 58 built-in Noxcturnal (Oxc) worker, keeping default babelTransformerPath so
//   noxcturnal-transformer.js does not fall back via custom-babel-transformer.
// - Explicit fallback: HAIPRO_FAST_TRANSFORM=swc selects M1.2's SWC transformer.
// - Production builds (NODE_ENV=production, CI=1, export/export:embed, HAIPRO_SPLIT_LAYER) and
//   HAIPRO_FAST_TRANSFORM=0 / HAIPRO_NOXCTURNAL=0 always use 100% stock Expo Babel.
applyTransformMode(config, { appRoot: __dirname });
// Adaptive Metro HMR debounce: 0 ms on single-file saves, 8 ms coalescing window on bursts.
// HAIPRO_HMR_DEBOUNCE_MS=50 restores Metro's stock fixed 50 ms delay.
applyHmrDebounce({ appRoot: __dirname });
// Production two-layer split (M1.3): HAIPRO_SPLIT_LAYER=vendor|app serialises one layer with stable,
// layer-segmented module ids (scripts/build-split-hbc.cjs drives it). Unset: the APK bundle is unchanged.
applySplitBundle(config, { projectRoot: __dirname });
module.exports = config;
