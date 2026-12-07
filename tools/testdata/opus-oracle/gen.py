"""Writes the deterministic golden inputs as interleaved s16le PCM.

Usage: python -I tools/testdata/opus-oracle/gen.py <vector dir> <name> <out.pcm>

Mirrors OpusEncoderGoldenTest.build, OpusCallGoldenTest.input and OpusMultistreamGoldenTest.build exactly
(integer operations only).
"""
import array
import math
import os
import sys

vec_dir, name, out_path = sys.argv[1], sys.argv[2], sys.argv[3]


def vector(n):
    a = array.array("h")
    with open(os.path.join(vec_dir, "testvector%02d.dec" % n), "rb") as f:
        a.frombytes(f.read())
    if sys.byteorder != "little":
        a.byteswap()
    return a


def take(a, div, channels, seconds):
    frames = len(a) // 2
    n = min(frames // div, seconds * 48000 // div)
    out = array.array("h", bytes(2 * n * channels))
    for i in range(n):
        j = i * div
        if channels == 1:
            out[i] = a[2 * j]
        else:
            out[2 * i] = a[2 * j]
            out[2 * i + 1] = a[2 * j + 1]
    return out


# Sources of the surround channels in Vorbis order: (vector, side, offset in frames).
SOURCES = [(7, 0, 0), (11, 0, 24000), (7, 1, 0), (11, 1, 72000), (3, 0, 0), (7, 0, 120000), (11, 0, 168000), (3, 1, 96000)]
LFE_INDEX = {6: 5, 7: 6, 8: 7}


def surround(channels, seconds, lfe=True):
    frames = seconds * 48000
    out = array.array("h", bytes(2 * frames * channels))
    cache = {}
    for c in range(channels):
        if lfe and LFE_INDEX.get(channels) == c:
            src = cache.setdefault(7, vector(7))
            n = len(src) // 2
            acc = 0
            window = []
            for i in range(frames):
                v = src[2 * (i % n)]
                window.append(v)
                acc += v
                if len(window) > 64:
                    acc -= window.pop(0)
                out[i * channels + c] = acc // 64
            continue
        v, side, offset = SOURCES[c]
        src = cache.setdefault(v, vector(v))
        n = len(src) // 2
        for i in range(frames):
            out[i * channels + c] = src[2 * ((i + offset) % n) + side]
    return out


def build(name):
    if name == "music48k":
        return take(vector(7), 1, 2, 10)
    if name == "speech16k":
        return take(vector(3), 3, 1, 10)
    if name == "speech8k":
        return take(vector(3), 6, 1, 10)
    if name == "speech12k":
        return take(vector(3), 4, 1, 10)
    if name == "speech24k":
        return take(vector(3), 2, 1, 10)
    if name == "speech48k":
        return take(vector(3), 1, 1, 10)
    if name == "speech16k_stereo":
        return take(vector(3), 3, 2, 10)
    if name == "music48k_mono":
        return take(vector(7), 1, 1, 10)
    if name == "gated16k":
        # speech16k with every other second silenced (OpusCallGoldenTest), so DTX engages
        speech = build("speech16k")
        return array.array("h", [0 if (i // 16000) % 2 == 1 else v for i, v in enumerate(speech)])
    if name == "mixed48k":
        return build("speech48k") + build("music48k_mono")
    if name == "mixed48k_stereo":
        speech = build("speech48k")
        doubled = array.array("h", bytes(4 * len(speech)))
        for i, v in enumerate(speech):
            doubled[2 * i] = v
            doubled[2 * i + 1] = v
        return doubled + build("music48k")
    if name == "alt48k":
        # five 2 s chunks alternating the left channel of vector 03 (speech) and vector 11 (music)
        speech, music = vector(3), vector(11)
        chunk = 48000 * 2
        out = array.array("h", bytes(2 * 5 * chunk))
        for k in range(5):
            source = speech if k % 2 == 0 else music
            for i in range(chunk):
                out[k * chunk + i] = source[2 * ((k * chunk + i) % (len(source) // 2))]
        return out
    if name == "alt16k":
        alt = build("alt48k")
        return array.array("h", [alt[3 * i] for i in range((len(alt) + 2) // 3)])
    if name == "alt48k_stereo":
        # right channel floor(-left / 2)
        alt = build("alt48k")
        out = array.array("h", bytes(4 * len(alt)))
        for i, v in enumerate(alt):
            out[2 * i] = v
            out[2 * i + 1] = (-v) // 2
        return out
    if name.startswith("quiet"):
        # quiet<channels>_<seconds>: the surround input 48 dB down (floor division by 256)
        parts = name[len("quiet"):].split("_")
        loud = surround(int(parts[0]), int(parts[1]))
        return array.array("h", [v // 256 for v in loud])
    if name.startswith("surround"):
        # surround<channels>_<seconds>[_nolfe]
        parts = name[len("surround"):].split("_")
        return surround(int(parts[0]), int(parts[1]), len(parts) < 3)
    if name.startswith("hf"):
        # hf<rate>_<channels>_<seconds> (vector 11, noise of +-1024) and hfspeech<rate>_<channels>_<seconds>
        # (vector 03, noise of +-64): the quality extension inputs, with content up to the Nyquist frequency
        speech = name.startswith("hfspeech")
        parts = name[len("hfspeech" if speech else "hf"):].split("_")
        return high_band(int(parts[0]), int(parts[1]), int(parts[2]), 3 if speech else 11, 0x7f if speech else 0x7ff)
    if name.startswith("amb"):
        # amb<channels>_<seconds>: channel c is vector 07, 11 or 03 (c % 3), side (c // 3) % 2, offset
        # 24000 * c frames, divided by 1 + isqrt(c) (floor division)
        parts = name[len("amb"):].split("_")
        return ambisonic(int(parts[0]), int(parts[1]))
    raise SystemExit("unknown input " + name)


def high_band(rate, channels, seconds, v, mask):
    # channel c takes side c % 2 of the vector, 37 * (c // 2) frames late; at 96 kHz every other sample is the mean
    # of its neighbours (floor division); a 32-bit LCG adds white noise of +-(mask + 1) / 2 to every sample
    src = vector(v)
    n = len(src) // 2
    frames = seconds * rate
    out = array.array("h", bytes(2 * frames * channels))
    seed = 1
    for i in range(frames):
        for c in range(channels):
            side = c % 2
            delay = 37 * (c // 2)
            if rate == 96000:
                j = i // 2 - delay
                a = src[2 * (j % n) + side]
                value = a if i % 2 == 0 else (a + src[2 * ((j + 1) % n) + side]) >> 1
            else:
                value = src[2 * ((i - delay) % n) + side]
            seed = (seed * 1103515245 + 12345) & 0xFFFFFFFF
            value += ((seed >> 16) & mask) - (mask + 1) // 2
            out[i * channels + c] = max(-32768, min(32767, value))
    return out


def ambisonic(channels, seconds):
    frames = seconds * 48000
    out = array.array("h", bytes(2 * frames * channels))
    cache = {}
    for c in range(channels):
        src = cache.setdefault((7, 11, 3)[c % 3], vector((7, 11, 3)[c % 3]))
        n = len(src) // 2
        side = (c // 3) % 2
        div = 1 + math.isqrt(c)
        for i in range(frames):
            out[i * channels + c] = src[2 * ((i + 24000 * c) % n) + side] // div
    return out


data = build(name)
if sys.byteorder != "little":
    data.byteswap()
with open(out_path, "wb") as f:
    f.write(data.tobytes())
