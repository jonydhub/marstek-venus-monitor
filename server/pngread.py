"""Minimal stdlib-only PNG reader for schedule images (untrusted input: bounded, fails cleanly).

Supports what oblenergo schedule images use: 8-bit greyscale, grey+alpha, RGB and RGBA, not
interlaced, all five scanline filters. Palette, 16-bit, interlaced and tRNS images are refused
with `PngError` instead of being misread. Transparent pixels are composited onto white (the page
they are shown on), with Pillow's rounding, so results match the reference parser's Pillow path.

The heavy per-pixel steps (Sub/Up unfiltering, alpha compositing, RGB→luminance) run as C-level
bytes/big-integer operations, so a 2020×530 image decodes in a fraction of a second.
"""
from __future__ import annotations

import struct
import sys
import zlib
from array import array
from itertools import accumulate

SIGNATURE = b"\x89PNG\r\n\x1a\n"
MAX_BYTES = 2 * 1024 * 1024  # a real schedule PNG is ~80–130 KB
MAX_PIXELS = 4_000_000
_CHANNELS = {0: 1, 2: 3, 4: 2, 6: 4}  # colour type -> samples per pixel (8-bit only)
_LOW = 0 if sys.byteorder == "little" else 3  # low byte of a native 32-bit array item
_U32 = next(code for code in "ILH" if array(code).itemsize == 4)


class PngError(ValueError):
    pass


def _lanes(n, value, width=4):
    """`value` repeated in n little-endian lanes of `width` bytes, as one int."""
    return int.from_bytes(value.to_bytes(width, "little") * n, "little")


def _spread(channel: bytes, width=4) -> int:
    """Bytes 0..255 into `width`-byte lanes of one int (C-speed slice assignment)."""
    buf = bytearray(len(channel) * width)
    buf[0::width] = channel
    return int.from_bytes(buf, "little")


def _gather(value: int, n: int, width=4) -> bytes:
    """Low byte of each lane back into bytes."""
    return value.to_bytes(n * width, "little")[0::width]


class Image:
    """Decoded RGB pixels: `rgb` (3 bytes per pixel, row-major) and `lum` (Pillow "L" luminance)."""

    __slots__ = ("width", "height", "rgb", "_lum")

    def __init__(self, width: int, height: int, rgb):
        if len(rgb) != width * height * 3:
            raise PngError("pixel buffer does not match the size")
        self.width, self.height, self.rgb = width, height, bytes(rgb)
        self._lum = None

    def pixel(self, x: int, y: int):
        i = (y * self.width + x) * 3
        return self.rgb[i], self.rgb[i + 1], self.rgb[i + 2]

    @property
    def lum(self) -> bytes:
        """Greyscale as Pillow's convert("L"): (19595 R + 38470 G + 7471 B + 0x8000) >> 16."""
        if self._lum is None:
            n = self.width * self.height
            total = (_spread(self.rgb[0::3]) * 19595 + _spread(self.rgb[1::3]) * 38470
                     + _spread(self.rgb[2::3]) * 7471 + _lanes(n, 0x8000))
            self._lum = _gather(total >> 16, n)
        return self._lum


def _unfilter(raw: bytes, width: int, height: int, bpp: int) -> bytes:
    stride = width * bpp
    if len(raw) != (stride + 1) * height:
        raise PngError("image data has the wrong length")
    out = bytearray(stride * height)
    prior = bytes(stride)
    mask_lo, mask_hi = _lanes(stride, 0x7F, 1), _lanes(stride, 0x80, 1)
    for y in range(height):
        start = y * (stride + 1)
        kind, line = raw[start], raw[start + 1:start + 1 + stride]
        if kind == 0:
            row = line
        elif kind == 1:  # Sub: running sum per channel; low byte of each 32-bit sum = mod 256
            row = bytearray(stride)
            for c in range(bpp):
                row[c::bpp] = array(_U32, accumulate(line[c::bpp])).tobytes()[_LOW::4]
        elif kind == 2:  # Up: bytewise add without carries (SWAR)
            a, b = int.from_bytes(line, "little"), int.from_bytes(prior, "little")
            row = (((a & mask_lo) + (b & mask_lo)) ^ ((a ^ b) & mask_hi)).to_bytes(stride, "little")
        elif kind == 3:  # Average
            row = bytearray(stride)
            for i in range(stride):
                left = row[i - bpp] if i >= bpp else 0
                row[i] = (line[i] + ((left + prior[i]) >> 1)) & 255
        elif kind == 4:  # Paeth
            row = bytearray(stride)
            for i in range(stride):
                a = row[i - bpp] if i >= bpp else 0
                b = prior[i]
                c = prior[i - bpp] if i >= bpp else 0
                p = a + b - c
                pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
                pred = a if pa <= pb and pa <= pc else (b if pb <= pc else c)
                row[i] = (line[i] + pred) & 255
        else:
            raise PngError(f"unknown scanline filter {kind}")
        out[y * stride:(y + 1) * stride] = row
        prior = row
    return bytes(out)


_BLEND = None


def _over_white(colour: bytes, alpha: bytes) -> bytes:
    """Pillow's paste-with-mask onto white: DIV255(255 * (255 - a) + c * a), DIV255 rounding.
    Only images with real transparency take this (slower, table-driven) path."""
    global _BLEND
    if _BLEND is None:
        table = bytearray(65536)
        for a in range(256):
            for c in range(256):
                t = 255 * (255 - a) + c * a + 128
                table[(a << 8) | c] = (((t >> 8) + t) >> 8) & 255
        _BLEND = bytes(table)
    blend = _BLEND
    return bytes(blend[(a << 8) | c] for c, a in zip(colour, alpha))


def decode_png(data: bytes, widths=None, heights=None, what="PNG") -> Image:
    """Decode an 8-bit grey/RGB(A) PNG. `widths`/`heights`: optional ranges the size must fall in,
    checked from the header before any pixel data is inflated."""
    if not isinstance(data, (bytes, bytearray)) or len(data) > MAX_BYTES:
        raise PngError(f"{what}: image is missing or over {MAX_BYTES} bytes")
    if data[:8] != SIGNATURE:
        raise PngError(f"{what}: not a PNG")
    pos, header, idat, ended = 8, None, [], False
    while pos + 8 <= len(data):
        length, kind = struct.unpack(">I4s", data[pos:pos + 8])
        body = data[pos + 8:pos + 8 + length]
        if len(body) != length or pos + 12 + length > len(data):
            raise PngError(f"{what}: truncated chunk")
        if zlib.crc32(data[pos + 4:pos + 8 + length]) != struct.unpack(">I", data[pos + 8 + length:pos + 12 + length])[0]:
            raise PngError(f"{what}: bad chunk checksum")
        pos += 12 + length
        if kind == b"IHDR":
            if length != 13 or header is not None:
                raise PngError(f"{what}: bad header")
            header = struct.unpack(">IIBBBBB", body)
            width, height, depth, colour, _compression, _filter, interlace = header
            if (widths is not None and width not in widths) or (heights is not None and height not in heights) \
                    or width < 1 or height < 1 or width * height > MAX_PIXELS:
                raise PngError(f"{what}: image is {width}×{height}, not a schedule size")
            if depth != 8 or colour not in _CHANNELS or interlace != 0:
                raise PngError(f"{what}: unsupported PNG format (depth {depth}, colour {colour}, interlace {interlace})")
        elif header is None:
            raise PngError(f"{what}: no header")
        elif kind == b"tRNS":
            raise PngError(f"{what}: transparency key colours are not supported")
        elif kind == b"IDAT":
            idat.append(body)
        elif kind == b"IEND":
            ended = True
            break
    if header is None or not idat or not ended:
        raise PngError(f"{what}: incomplete PNG")
    width, height, _depth, colour = header[:4]
    bpp = _CHANNELS[colour]
    expected = (width * bpp + 1) * height
    try:
        inflater = zlib.decompressobj()
        raw = inflater.decompress(b"".join(idat), expected + 1)  # bounded: no zip bombs
    except zlib.error as err:
        raise PngError(f"{what}: corrupt image data ({err})") from None
    if len(raw) != expected:
        raise PngError(f"{what}: image data has the wrong length")
    pixels = _unfilter(raw, width, height, bpp)
    n = width * height
    if colour in (0, 4):
        grey = pixels[0::bpp]
        if colour == 4 and grey and pixels[1::2].count(255) != n:
            grey = _over_white(grey, pixels[1::2])
        rgb = bytearray(n * 3)
        rgb[0::3] = rgb[1::3] = rgb[2::3] = grey
        return Image(width, height, rgb)
    if colour == 2:
        return Image(width, height, pixels)
    rgb = bytearray(n * 3)
    alpha = pixels[3::4]
    opaque = alpha.count(255) == n
    for c in range(3):
        channel = pixels[c::4]
        rgb[c::3] = channel if opaque else _over_white(channel, alpha)
    return Image(width, height, rgb)
