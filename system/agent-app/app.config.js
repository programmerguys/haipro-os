'use strict';
const {resolveTransformMode} = require('./scripts/metro-transform-mode.cjs');

/**
 * Dynamic Expo config wrapping static `app.json` (which remains the source of truth for
 * version/versionCode/plugins and ROM build checksums).
 *
 * Enables Expo 58's native Oxc transform worker (`experiments.noxcturnalTransformWorker`)
 * strictly for dev builds; production exports/prebuilds always stay on 100% stock Babel.
 */
module.exports = ({config}) => {
  const {mode} = resolveTransformMode({appRoot: __dirname});
  return {
    ...config,
    experiments: {
      ...(config.experiments ?? {}),
      noxcturnalTransformWorker: mode === 'noxcturnal',
    },
  };
};
