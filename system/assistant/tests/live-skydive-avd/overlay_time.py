"""Read the Android screenrecord --bugreport clock in 540 x 1212 QA frames.

The glyphs have a pale core and a dark outline. Matching only dark pixels or
deciding once per frame whether the background is bright fails on wallpaper
and transitions. Match each digit by its edges and its bright core instead.
The receive clock is used solely to resolve the date and reject implausible
readings. Unknown glyphs are missing measurements, never estimated times.
"""
from functools import lru_cache

import numpy as np


# Signs of the centre minus the mean of four neighbours two pixels away.
# For each digit, take the median response over its labelled 20x14 patches
# from the two rightmost columns (distinct horizontal sampling phases) in
# journey-03 and journey-06. Keep positive and negative responses above
# 52.5 levels in two bit planes. No screenshots or timestamps are stored.
_EDGES = (
    # Phase 1, digits 0 to 9.
    ("400a0008fe07181830c0c3110c443110c443110c443110c4c303060c1ce01f04004000"
     "1ee0c0c6019003838212084c211084c213084c211084c213087810c1400c80638703f0"),
    ("00000201f80f6010800600180060018006001800600180060018006003800e00000000"
     "0380e00402100800206081c202080020008002000800200080020008082000800000e0"),
    ("00001f01fe0e1c7831c0c003000c007003801c00e007003801c00c0070f9ffe0000000"
     "1860804400a00183061e001800410304182041820c106083041e206080020000000ffe"),
    ("00001c01fe0e1c783000c003000c00401f002c000c003000e7031e0c3ce03f00000000"
     "1ce1804400a001870212021801c1000840600080c1318203087820c1800d0063030730"),
    ("000001000e0048010008006001100c606181060c106009bc6000001800600180000000"
     "01f00c206001020c002001800c4023098c2c70a18380000008000fc30308042001003c"),
    ("00000001ff04001800600180c40017e061c183000c03100c43830e0c1ce01f00000000"
     "3ff8802400100043b118046610040008001030042038c013087820c1400d80638703f8"),
    ("200100087e23801c04602300486007e011c3030c063118c46181860c8c621f04004802"
     "0f70606300980643f21f08632006800e0418782130844211083810e1600cc061c703f8"),
    ("00000007ff800600300180c60231018806201000c00300080020008006001800000000"
     "7ffe00100000007f84063031808406301080c6021008402301880620108042019803c0"),
    ("400a0008fe071c183040c103060c80021f104c060c3030c463030c0c1cf03f08001002"
     "1ee0c0e6019003030212086810c16008c06600b0c1848213086820c0400d80638703f8"),
    ("00000c00fe07183830c0c3030c0c3030e0c38407e0061000c403001c1de07f00000000"
     "1ce0c0c601900283061e1848212084820e0800100020806601f800c100080040060770"),
    # Phase 2, digits 0 to 9.
    ("00080010fe071c18304043110c4411104443110c443110c44183060c0e601f04004802"
     "0ee0e0e200904303861b1844211084421108442110844211083850e1600cc061c303f8"),
    ("0000000018072000000600180460018006001800600180060018006001800600000000"
     "03c0798202100820207080c201080420108042010804201080420108042010806600f0"),
    ("00000e00fe071c3830c0c003000c007003800c006003801800c0060030f8cfe0000000"
     "1c60c06600f00183861a0848042101040c2061830c1820c3061c906080020004000ffe"),
    ("400c0000fe0f1c383000c023000c20400f0204080c00100c43010e0c1c703f08000000"
     "1ee0c0e600f041838513030c41e10008206000c0e130c421086c20e1c00d80638703f8"),
    ("040010008e002011008c002211888c602181860c083008dc2000000800601180000000"
     "01f80c203081820408302180846231098c2470f1c380020008004fc3010804200d803c"),
    ("00020000ff22000800200180c00003e061c183000403100443810e0c1c721f08004002"
     "1ffc801200480123b98c04321006000c0010384430384011083c60e1600cc061c303f8"),
    ("300100087e23881c00602100446003f010c10384061118446181860c0e701f04000800"
     "0f70602300880241b00f08630006000c0418382190844219083c10612004c031c381f8"),
    ("00008007ff8006003000c006003000c006001800c003000c0030008007001c00000000"
     "7ffc00000000003f8406301080860610108042030808402100840410104041008801c0"),
    ("400e0008fe071c183040c183060c80001f0044060c3010c46301860c1c721f08000000"
     "1ef0c06600d00103841b002850e12008c06200f0e186c611086c20e1400580338383f8"),
    ("00001f00fe071c3830c0e3038c0c3018e0c18407e0071800e003801c1de07f00000000"
     "0c60c04600900183860e086821b083c20e0400100020406701f800c1000c0060030230"),
)
_X = (np.array([1, 15, 36, 50, 72, 86, 107, 122, 136])[:, None, None]
      + np.arange(-1, 2)[None, :, None] + np.arange(14)).reshape(-1, 1, 14)
_Y = np.arange(9, 29)[None, :, None]
_DAY = 86_400_000_000_000
_MS = 1_000_000


def _normalize(patches):
    centered = patches.reshape(-1, 280).astype(np.float32)
    centered -= centered.mean(axis=1, keepdims=True)
    return centered / np.maximum(np.linalg.norm(centered, axis=1, keepdims=True), 1.e-8)


@lru_cache(maxsize=1)
def _masks():
    import frametime

    def decode(lines):
        return np.unpackbits(np.frombuffer(bytes.fromhex("".join(lines)), np.uint8))

    planes = decode(_EDGES).reshape(20, 2, 280).astype(np.float32)
    return _normalize(planes[:, 0] - planes[:, 1]), _normalize(decode(frametime._WHITE_DIGITS))


def _read(frame):
    if frame.ndim not in (2, 3) or frame.shape[0] < 31 or frame.shape[1] < 153:
        return None
    if frame.ndim == 3 and frame.shape[2] < 2:
        return None
    crop = frame[:31, :153]
    green = (crop if frame.ndim == 2 else crop[:, :, 1]).astype(np.float32)
    edges, cores = _masks()
    pixels = green[_Y, _X]
    # Unit-length normalization would otherwise turn nearly blank compression
    # residue into strong matches. The recorded clock has a sharp black rim.
    if np.ptp(pixels.reshape(9, -1), axis=1).min() < 72:
        return None
    local = pixels - 0.25 * (green[_Y - 2, _X] + green[_Y + 2, _X] +
                             green[_Y, np.maximum(_X - 2, 0)] + green[_Y, _X + 2])

    def match(patches, masks):
        # Search +/- one pixel. Collapse variants of a digit before computing
        # the margin to the runner-up, which must be a different digit.
        score = np.einsum("ij,kj->ik", _normalize(patches), masks)
        return score.reshape(9, -1, 10).max(axis=1)

    scores = np.maximum(match(local, edges), match(pixels, cores))
    ranked = np.sort(scores, axis=1)
    if (not np.isfinite(ranked).all() or ranked[:, -1].min() < .57 or
            (ranked[:, -1] - ranked[:, -2]).min() < .055):
        return None
    h, u, m, v, s, w, a, b, c = map(int, scores.argmax(axis=1))
    hour, minute, second = 10*h + u, 10*m + v, 10*s + w
    if hour >= 24 or minute >= 60 or second >= 60:
        return None
    return ((hour * 60 + minute) * 60 + second) * 1000 + 100*a + 10*b + c


def stamp(raw, recv, offset, error):
    """Return the painted time in host monotonic ns or None. QA device UTC+8."""
    local_ms = _read(raw)
    if local_ms is None or error < 0:
        return None
    utc = (local_ms - 8 * 3_600_000) * _MS
    days = (recv + offset - utc + _DAY // 2) // _DAY
    value = int(utc + days * _DAY - offset)
    if value > recv + error or value < recv - 1_500_000_000:
        return None
    return value
