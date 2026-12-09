#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""HPD1: deterministic binary delta for hot-bundle layers (HOT_RELOAD_EXECUTION_CONTRACT.md, M1.3).

bsdiff's model (copy-with-add from the old file, then literal "extra" bytes, then seek) with zlib
instead of bzip2, so the phone applies it with nothing but ``java.util.zip.Inflater``
(``HotBundleDelta.kt``). Hermes bytecode recompiled after a small source edit is mostly the old
file with shifted offsets and renumbered operands; the add stream turns those into runs of small
byte differences that deflate to almost nothing.

Layout (all integers little-endian)::

    magic      b"HPD1"
    old_size   u64      new_size  u64
    old_sha256 32 bytes new_sha256 32 bytes      # the patch is bound to one base and one result
    ctrl_len   u32      diff_len  u32   extra_len u32      # compressed stream sizes
    ctrl  = zlib(varint add_len, varint extra_len, zigzag-varint seek)*
    diff  = zlib(add bytes)    extra = zlib(literal bytes)

Apply: for each triple, ``new += (old[pos:pos+add] + diff) & 0xff``; ``pos += add``;
``new += extra``; ``pos += seek``. Output is identical for identical inputs (no timestamps, fixed
zlib level), so a patch can be rebuilt and compared byte for byte.
"""
import hashlib
import struct
import zlib

MAGIC = b"HPD1"
HEADER = struct.Struct("<4sQQ32s32sIII")
ZLIB_LEVEL = 9
BLOCK = 16           # seed length for the exact-match index
STRIDE = 4           # index every 4th old position; seeds are verified and extended both ways
GIVE_UP = 64         # stop extending a fuzzy match after this many bytes without improvement
# Mirrors HotBundleDelta.kt, so a patch the phone would refuse is refused here at publish time.
MAX_BUNDLE_BYTES = 64 * 1024 * 1024
MAX_CTRL_BYTES = 16 * 1024 * 1024


def ctrl_cap(new_size):
    """Inflated ctrl-stream cap: every triple after the first produces >= 1 byte; 4 bytes/byte + slack."""
    return min(4 * new_size + 64, MAX_CTRL_BYTES)


class PatchError(Exception):
    def __init__(self, code, detail=""):
        super().__init__(f"{code}: {detail}" if detail else code)
        self.code = code


def _varint(value, out):
    while True:
        byte = value & 0x7F
        value >>= 7
        if value:
            out.append(byte | 0x80)
        else:
            out.append(byte)
            return


def _zigzag(value):
    return (value << 1) if value >= 0 else ((-value << 1) - 1)


def _read_varint(data, pos):
    shift = result = 0
    while True:
        if pos >= len(data):
            raise PatchError("PATCH_CORRUPT", "truncated control stream")
        byte = data[pos]
        pos += 1
        result |= (byte & 0x7F) << shift
        if not byte & 0x80:
            return result, pos
        shift += 7
        if shift > 56:  # same 9-byte limit as HotBundleDelta.kt
            raise PatchError("PATCH_CORRUPT", "varint too long")


def _common_prefix(a, ai, b, bi, limit):
    """Length of the exact common run a[ai:] / b[bi:], up to limit, comparing in chunks."""
    n = 0
    step = 4096
    while n < limit:
        k = min(step, limit - n)
        if a[ai + n:ai + n + k] == b[bi + n:bi + n + k]:
            n += k
            continue
        if k <= 8:
            while n < limit and a[ai + n] == b[bi + n]:
                n += 1
            return n
        step = max(8, k // 8)
    return n


def _fuzzy_forward(old, op, new, np_, limit):
    """bsdiff's forward extension: longest prefix where matches outnumber mismatches."""
    best_len = score = best_score = 0
    i = 0
    while i < limit:
        run = _common_prefix(old, op + i, new, np_ + i, limit - i)
        if run:
            i += run
            score += run
            if 2 * score - i > 2 * best_score - best_len:
                best_score, best_len = score, i
            continue
        i += 1
        if i - best_len > GIVE_UP:
            break
    return best_len


def _fuzzy_backward(old, op, new, np_, limit):
    """Mirror of _fuzzy_forward going left from (op, np_), at most limit bytes."""
    best_len = score = best_score = 0
    for i in range(1, limit + 1):
        if old[op - i] == new[np_ - i]:
            score += 1
        if 2 * score - i > 2 * best_score - best_len:
            best_score, best_len = score, i
        elif i - best_len > GIVE_UP:
            break
    return best_len


def _index(old):
    table = {}
    for pos in range(0, len(old) - BLOCK + 1, STRIDE):
        table.setdefault(old[pos:pos + BLOCK], pos)
    return table


def _matches(old, new):
    """Yields (new_start, old_start, length) fuzzy matches in increasing new order."""
    table = _index(old)
    n_new, n_old = len(new), len(old)
    scan = 0
    last_new_end = 0
    diag = None  # old - new offset of the previous match: try continuing it first
    while scan + BLOCK <= n_new:
        op = None
        if diag is not None and 0 <= scan + diag and scan + diag + BLOCK <= n_old \
                and old[scan + diag:scan + diag + BLOCK] == new[scan:scan + BLOCK]:
            op = scan + diag
        else:
            # A seed hit at old position p for new position scan+k (k < STRIDE) still lines up.
            for k in range(STRIDE):
                if scan + k + BLOCK > n_new:
                    break
                hit = table.get(new[scan + k:scan + k + BLOCK])
                if hit is not None and hit - k >= 0:
                    op = hit - k
                    break
        if op is None:
            scan += 1
            continue
        back = _fuzzy_backward(old, op, new, scan, min(op, scan - last_new_end))
        start_new, start_old = scan - back, op - back
        length = back + _fuzzy_forward(old, op, new, scan, min(n_old - op, n_new - scan))
        if length < BLOCK:
            scan += 1
            continue
        yield start_new, start_old, length
        last_new_end = start_new + length
        diag = start_old - start_new
        scan = last_new_end


def diff(old, new):
    """Returns the HPD1 patch turning bytes ``old`` into bytes ``new``."""
    old, new = bytes(old), bytes(new)
    ctrl, add, extra = bytearray(), bytearray(), bytearray()
    new_pos = old_pos = 0
    pending = None  # (add_old_start, add_len, extra_start) of the triple being built
    for start_new, start_old, length in _matches(old, new):
        if pending is not None:
            a_old, a_len, e_start = pending
            _varint(a_len, ctrl)
            _varint(start_new - e_start, ctrl)
            extra += new[e_start:start_new]
            _varint(_zigzag(start_old - (a_old + a_len)), ctrl)
        elif start_new or start_old:
            # Leading literal bytes before the first match: an empty add, then extra, then seek.
            _varint(0, ctrl)
            _varint(start_new, ctrl)
            extra += new[:start_new]
            _varint(_zigzag(start_old), ctrl)
        add += bytes((new[start_new + i] - old[start_old + i]) & 0xFF for i in range(length))
        pending = (start_old, length, start_new + length)
        new_pos, old_pos = start_new + length, start_old + length
    if pending is not None:
        a_old, a_len, e_start = pending
        _varint(a_len, ctrl)
        _varint(len(new) - e_start, ctrl)
        extra += new[e_start:]
        _varint(0, ctrl)
    elif new:
        _varint(0, ctrl)
        _varint(len(new), ctrl)
        extra += new
        _varint(0, ctrl)
    del new_pos, old_pos
    streams = [zlib.compress(bytes(s), ZLIB_LEVEL) for s in (ctrl, add, extra)]
    header = HEADER.pack(MAGIC, len(old), len(new), hashlib.sha256(old).digest(), hashlib.sha256(new).digest(),
                         *(len(s) for s in streams))
    return header + b"".join(streams)


def header(patch):
    if len(patch) < HEADER.size:
        raise PatchError("PATCH_CORRUPT", "short header")
    magic, old_size, new_size, old_sha, new_sha, c, d, e = HEADER.unpack_from(patch)
    if magic != MAGIC:
        raise PatchError("PATCH_CORRUPT", "magic")
    if old_size > MAX_BUNDLE_BYTES or not 0 < new_size <= MAX_BUNDLE_BYTES:
        raise PatchError("PATCH_CORRUPT", "sizes")
    if HEADER.size + c + d + e != len(patch):
        raise PatchError("PATCH_CORRUPT", "stream lengths")
    return {"oldSize": old_size, "newSize": new_size, "oldSha256": old_sha.hex(), "newSha256": new_sha.hex(),
            "streams": (c, d, e)}


def _inflate(data, cap, what):
    decomp = zlib.decompressobj()
    try:
        out = decomp.decompress(data, cap + 1)
    except zlib.error as error:
        raise PatchError("PATCH_CORRUPT", f"{what}: {error}") from None
    # unused_data: bytes after the zlib trailer (the phone refuses them too, so must we).
    if len(out) > cap or decomp.unconsumed_tail or not decomp.eof or decomp.unused_data:
        raise PatchError("PATCH_CORRUPT", f"{what} stream size")
    return out


def apply(old, patch):
    """Rebuilds the new file; checks the base digest first and the result digest last."""
    old = bytes(old)
    info = header(patch)
    if len(old) != info["oldSize"] or hashlib.sha256(old).hexdigest() != info["oldSha256"]:
        raise PatchError("BASE_MISMATCH", "patch was made for another base")
    n_new = info["newSize"]
    c, d, e = info["streams"]
    pos = HEADER.size
    ctrl = _inflate(patch[pos:pos + c], ctrl_cap(n_new), "ctrl")
    add = _inflate(patch[pos + c:pos + c + d], n_new, "diff")
    extra = _inflate(patch[pos + c + d:pos + c + d + e], n_new, "extra")
    out = bytearray()
    cp = ap = ep = op = 0
    triples = 0
    while cp < len(ctrl):
        a_len, cp = _read_varint(ctrl, cp)
        e_len, cp = _read_varint(ctrl, cp)
        seek, cp = _read_varint(ctrl, cp)
        seek = (seek >> 1) ^ -(seek & 1)
        if a_len == 0 and e_len == 0 and triples:
            raise PatchError("PATCH_CORRUPT", "zero-progress control triple")
        triples += 1
        if a_len > n_new - len(out) or op + a_len > len(old) or ap + a_len > len(add):
            raise PatchError("PATCH_CORRUPT", "add out of range")
        out += bytes((old[op + i] + add[ap + i]) & 0xFF for i in range(a_len))
        op += a_len
        ap += a_len
        if e_len > n_new - len(out) or ep + e_len > len(extra):
            raise PatchError("PATCH_CORRUPT", "extra out of range")
        out += extra[ep:ep + e_len]
        ep += e_len
        op += seek
        if op < 0 or op > len(old):
            raise PatchError("PATCH_CORRUPT", "seek out of range")
    if len(out) != n_new or ap != len(add) or ep != len(extra):
        raise PatchError("PATCH_CORRUPT", "length")
    if hashlib.sha256(out).hexdigest() != info["newSha256"]:
        raise PatchError("RESULT_MISMATCH", "rebuilt bytes differ from the patch's target digest")
    return bytes(out)
