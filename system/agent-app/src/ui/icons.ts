/** Bundled glyphs under `asset:feed/icons/` (modules/taku-home assets), shared by chat cards; `src` covers any other asset. */
export const ICONS = {
  sparkle: 'icons/sparkle-white.svg', 'sparkle-small': 'icons/sparkle-8.svg', locate: 'icons/locate.svg', list: 'icons/list.svg',
  lightning: 'icons/lightning-orange.svg', 'lightning-white': 'icons/lightning-white.svg', passenger: 'icons/passenger.svg',
  heart: 'icons/heart.svg', comment: 'icons/comment.svg', share: 'icons/share.svg', unlock: 'icons/unlock.svg',
  chevrons: 'icons/chevrons-fading.svg', sun: 'icons/sun-dots.svg', moon: 'icons/moon-dots.svg', play: 'icons/play-white.svg',
  check: 'icons/check.svg', clock: 'icons/clock.svg', map: 'icons/map.svg', checklist: 'icons/bulleted-list.svg',
  volume: 'icons/volume.svg', 'volume-off': 'icons/volume-off.svg', expand: 'icons/expand.svg', collapse: 'icons/collapse.svg',
  lamp: 'icons/lamp.svg', thermostat: 'icons/thermostat.svg', door: 'icons/door.svg', tv: 'icons/tv.svg', speaker: 'icons/speaker.svg',
} as const;
export type IconName = keyof typeof ICONS;
