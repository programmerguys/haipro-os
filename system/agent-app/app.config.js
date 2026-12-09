'use strict';
const {resolveTransformMode} = require('./scripts/metro-transform-mode.cjs');

/**
 * Dynamic Expo config wrapping static `app.json` (which remains the source of truth for
 * version/versionCode/plugins and ROM build checksums).
 *
 * Enables Expo 58's native Oxc transform worker (`experiments.noxcturnalTransformWorker`)
 * strictly for dev builds; in production/CI/babel/swc modes the key is omitted completely
 * so `experiments` matches `app.json` and passes `expo-doctor` schema validation.
 */
module.exports = ({config}) => {
  const {mode} = resolveTransformMode({appRoot: __dirname});
  if (mode !== 'noxcturnal') return config;
  return {
    ...config,
    experiments: {
      ...(config.experiments ?? {}),
      noxcturnalTransformWorker: true,
    },
  };
};
