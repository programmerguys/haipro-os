// SPDX-License-Identifier: Apache-2.0
/** Opaque hex colors have a known background. Leave platform/dynamic colors alone. */
function lightness(hex: unknown) {
  if (typeof hex !== 'string' || !/^#(?:[a-f0-9]{3}|[a-f0-9]{6})$/i.test(hex)) return null;
  const rgb = hex.length === 4 ? hex.slice(1).replace(/./g, c => c+c) : hex.slice(1);
  const [r,g,b] = [0,2,4].map(i => parseInt(rgb.slice(i,i+2), 16) / 255)
    .map(n => n <= .04045 ? n/12.92 : ((n+.055)/1.055)**2.4);
  return .2126*r + .7152*g + .0722*b;
}

export function readableInk(text: string, fill: unknown): string {
  const fg = lightness(text), bg = lightness(fill);
  if (fg == null || bg == null || (Math.max(fg,bg)+.05)/(Math.min(fg,bg)+.05) >= 4.5) return text;
  return (bg+.05)/.05 > 1.05/(bg+.05) ? '#000000' : '#FFFFFF';
}
