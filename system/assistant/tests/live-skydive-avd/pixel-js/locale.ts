// SPDX-License-Identifier: Apache-2.0
// The standalone QA shell has no Expo native services. Use the JS runtime's
// locale for the kit's localized labels.
export function useLocales() {
  const languageTag = Intl.DateTimeFormat().resolvedOptions().locale;
  return [{languageTag, languageCode: languageTag.split('-')[0]}];
}
