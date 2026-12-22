"""Optional one-pass feedback for an edit on a currently visible LiveKit canvas."""
import colorsys
import re


def _rgb(hex_color):
    return tuple(int(hex_color[i:i+2], 16) / 255 for i in (1, 3, 5))


def _lum(color):
    linear = [(x / 12.92 if x <= .04045 else ((x + .055) / 1.055)**2.4) for x in color]
    return sum(c * w for c, w in zip(linear, (.2126, .7152, .0722)))


def _contrast(a, b):
    hi, lo = sorted((_lum(a), _lum(b)), reverse=True)
    return (hi + .05) / (lo + .05)


def tint(color, background):
    fg, bg = _rgb(color), _rgb(background)
    if _contrast(fg, bg) >= 4.5:
        return None
    h, l, s = colorsys.rgb_to_hls(*fg)
    end = 1 if _lum(bg) < .18 else 0
    for i in range(1, 101):
        sample = colorsys.hls_to_rgb(h, l + (end - l) * i / 100, s)
        candidate = '#' + ''.join(f'{round(c*255):02X}' for c in sample)
        if _contrast(_rgb(candidate), bg) >= 5:
            return candidate
    return None


def review(base, request, background):
    """Inspect changed literal text colors only. Return a note, never mutate model output."""
    def check(candidate):
        if re.search(r'#[a-fA-F0-9]{3,8}\b', request):
            return None
        notes = []
        for i, row in enumerate(candidate.splitlines()):
            if row in base or not re.search(r'<(Metric|Label|Text)\b', row):
                continue
            for color in re.findall(r"""\bcolor\s*[:=]\s*["'](#[0-9A-Fa-f]{6})["']""", row):
                alt = tint(color, background)
                if alt:
                    if '<Focus ' in '\n'.join(candidate.splitlines()[:i]).split('</Focus>')[-1] and i < len(base.splitlines()):
                        notes.append(f'Hidden view. Restore original line {base.splitlines()[i].strip()} unless requested.')
                    else:
                        notes.append(f'{color} has poor contrast on {background}. Use {alt} for the same hue.')
                    notes.append('Use this unique full tag in find: ' + row.strip())
        if notes:
            if '<Focus ' in candidate:
                notes.append('The overview is visible. Undo any edits to elements inside hidden Focus unless the user also requested that view.')
            return ' '.join(dict.fromkeys(notes))
        return None
    return check
